package com.ffassistant.sdk.ui

import android.Manifest
import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.content.Context
import android.graphics.Color
import android.animation.Animator
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.ffassistant.sdk.FfAssistant
import com.ffassistant.sdk.R
import com.ffassistant.sdk.data.ChatRepository
import com.ffassistant.sdk.data.AssistantLanguage
import com.ffassistant.sdk.databinding.ActivityChatBinding
import com.ffassistant.sdk.network.AssistantResult
import com.ffassistant.sdk.network.ChatMessage
import com.ffassistant.sdk.network.Feedback
import com.ffassistant.sdk.network.Sender
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.shape.RelativeCornerSize
import com.google.android.material.shape.ShapeAppearanceModel
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellableContinuation
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume

private const val VOICE_REQUEST_CODE = 701
private const val MAX_SUGGESTIONS = 5
private const val WELCOME_MESSAGE = "Hi there! I’m here to help with your Flying Flea support."
private const val SERVICE_REMINDER_QUESTION = "Why is the service reminder still showing?"
private const val CLOUD_CONNECTION_QUESTION = "Why is my vehicle not connecting to the cloud?"
private val DEFAULT_SUGGESTIONS = listOf(
    "Why is my map not working?",
    "Why am I not getting the OTP?",
    "Why does the app log me out automatically?",
    "Why is my vehicle data not syncing?",
    "Why does my Wi-Fi disconnect when I open the app?"
)

private const val PREFS = "ff_assistant_cache"
private const val KEY_DARK_MODE = "dark_mode_enabled"
private const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
private const val MAX_IMAGE_DIMENSION = 1280
private const val MAX_VIDEO_DURATION_MS = 30_000L
private const val VIDEO_FRAME_COUNT = 4
private const val STREAM_FRAME_DELAY_MS = 20L
private const val STREAM_CATCH_UP_DIVISOR = 5
private const val STREAM_MIN_CHARACTERS = 1
private const val STREAM_MAX_CHARACTERS = 12

private data class PreparedImage(
    val base64: String,
    val thumbnail: Bitmap,
    val previewLabel: String,
    val promptPrefix: String? = null
)

class ChatActivity : AppCompatActivity() {
    private lateinit var binding: ActivityChatBinding
    private lateinit var repository: ChatRepository
    private val messages = mutableListOf<ChatMessage>()
    private val submittingTicketIssues = mutableSetOf<String>()
    private var preparingTicketSummary = false
    private val streamHandler = Handler(Looper.getMainLooper())
    private val streamBuffer = StringBuilder()
    private val streamVisibleText = StringBuilder()
    private var activeStreamMessageId: String? = null
    private var streamFinalText: String? = null
    private var streamFinishContinuation: CancellableContinuation<Unit>? = null
    private var streamFrameScheduled = false
    private var streamFollowOutput = false
    private val streamFrame = object : Runnable {
        override fun run() {
            streamFrameScheduled = false
            val messageId = activeStreamMessageId ?: return
            repeat(streamCharactersPerFrame()) {
                if (streamBuffer.isEmpty()) return@repeat
                val codePoint = Character.codePointAt(streamBuffer, 0)
                streamVisibleText.appendCodePoint(codePoint)
                streamBuffer.delete(0, Character.charCount(codePoint))
            }
            val index = messages.indexOfFirst { it.id == messageId }
            if (index >= 0) {
                val visibleText = streamVisibleText.toString()
                messages[index] = messages[index].copy(text = visibleText)
                updateVisibleStreamingBubble(index, visibleText)
            }

            if (streamBuffer.isNotEmpty()) {
                scheduleStreamFrame()
            } else {
                val finalText = streamFinalText
                if (finalText != null) {
                    if (index >= 0) {
                        messages[index] = messages[index].copy(text = finalText)
                        adapter.notifyItemChanged(index)
                        scrollStreamingMessageToBottom(index)
                    }
                    streamFinishContinuation?.let { continuation ->
                        streamFinishContinuation = null
                        continuation.resume(Unit)
                    }
                    activeStreamMessageId = null
                    streamFinalText = null
                    streamVisibleText.clear()
                }
            }
        }
    }
    private lateinit var adapter: MessageAdapter
    private val quickSuggestions = mutableListOf<String>()
    private lateinit var selectedLanguage: AssistantLanguage
    private var selectedImage: PreparedImage? = null
    private var pendingPhotoFile: File? = null
    private var pendingVideoFile: File? = null
    private var pendingVideoUri: Uri? = null
    private val imagePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let(::prepareSelectedImage)
    }
    private val photoCapture = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val file = pendingPhotoFile
        val uri = file?.let(::contentUriFor)
        pendingPhotoFile = null
        if (success && uri != null) {
            prepareSelectedImage(uri, file)
        } else {
            file?.delete()
            Toast.makeText(this, R.string.media_capture_failed, Toast.LENGTH_SHORT).show()
        }
    }
    private val videoCapture = registerForActivityResult(object : ActivityResultContract<Uri, Boolean>() {
        override fun createIntent(context: Context, input: Uri): Intent =
            Intent(MediaStore.ACTION_VIDEO_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, input)
                putExtra(MediaStore.EXTRA_DURATION_LIMIT, (MAX_VIDEO_DURATION_MS / 1000).toInt())
                putExtra(MediaStore.EXTRA_VIDEO_QUALITY, 0)
                clipData = ClipData.newRawUri("Recorded video", input)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }

        override fun parseResult(resultCode: Int, intent: Intent?): Boolean = resultCode == RESULT_OK
    }) { success ->
        val file = pendingVideoFile
        val uri = pendingVideoUri
        pendingVideoFile = null
        pendingVideoUri = null
        if (success && file != null && uri != null && file.length() > 0) {
            prepareSelectedVideo(uri, file)
        } else {
            file?.delete()
            Toast.makeText(this, R.string.media_capture_failed, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyPersistedTheme()
        super.onCreate(savedInstanceState)
        binding = ActivityChatBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = ChatRepository(FfAssistant.context())
        selectedLanguage = repository.loadLanguage()
        adapter = MessageAdapter(messages, ::onFeedback, ::raiseTicket, ::submitQuestion) { issueId ->
            issueId != null && repository.issueTicketReference(repository.sessionId, issueId) != null
        }
        binding.messages.layoutManager = LinearLayoutManager(this)
        binding.messages.adapter = adapter
        binding.messages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    streamFollowOutput = false
                } else if (newState == RecyclerView.SCROLL_STATE_IDLE && !recyclerView.canScrollVertically(1)) {
                    streamFollowOutput = true
                }
            }
        })

        loadCurrentSession()

        quickSuggestions.clear()
        val cachedSuggestions = repository.loadSuggestions()
        quickSuggestions.addAll(
            (cachedSuggestions.ifEmpty { DEFAULT_SUGGESTIONS })
                .filterNot { it == SERVICE_REMINDER_QUESTION || it == CLOUD_CONNECTION_QUESTION }
                .take(MAX_SUGGESTIONS)
        )
        adapter.setSuggestions(quickSuggestions)

        binding.send.setOnClickListener { sendMessage() }
        binding.input.addTextChangedListener {
            updateComposerActions()
        }
        binding.backButton.setOnClickListener { finish() }
        binding.menuButton.setOnClickListener { showChatHistory() }
        binding.micButton.setOnClickListener { startVoiceInput() }
        binding.attachButton.setOnClickListener { showAttachmentOptions() }
        binding.removeImageButton.setOnClickListener { clearSelectedImage() }
        binding.voiceChatButton.setOnClickListener {
            startActivity(Intent(this, VoiceChatActivity::class.java))
        }
    }

    private fun startVoiceInput() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), VOICE_REQUEST_CODE)
            return
        }

        val voiceIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (selectedLanguage.locale.isNotEmpty()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, selectedLanguage.locale)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, selectedLanguage.locale)
            }
            putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.voice_input))
        }
        if (voiceIntent.resolveActivity(packageManager) == null) {
            Toast.makeText(this, R.string.voice_not_available, Toast.LENGTH_SHORT).show()
            return
        }
        startActivityForResult(voiceIntent, VOICE_REQUEST_CODE)
    }

    override fun onResume() {
        super.onResume()
        if (::repository.isInitialized && ::adapter.isInitialized && binding.loading.visibility != View.VISIBLE) {
            loadCurrentSession()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == VOICE_REQUEST_CODE && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startVoiceInput()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VOICE_REQUEST_CODE && resultCode == RESULT_OK) {
            data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.let {
                    binding.input.setText(it)
                    submitQuestion(it)
                }
        }
    }

    private fun applyPersistedTheme() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val darkMode = prefs.getBoolean(KEY_DARK_MODE, resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES)
        AppCompatDelegate.setDefaultNightMode(
            if (darkMode) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
    }

    private fun showOverflowMenu() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val isDark = AppCompatDelegate.getDefaultNightMode() == AppCompatDelegate.MODE_NIGHT_YES
        val dialog = BottomSheetDialog(this)
        val content = layoutInflater.inflate(R.layout.dialog_chat_menu, null)
        dialog.setContentView(content)
        dialog.window?.setNavigationBarColor(Color.TRANSPARENT)
        dialog.behavior.skipCollapsed = true
        dialog.behavior.isFitToContents = true
        dialog.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
            viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    viewTreeObserver.removeOnGlobalLayoutListener(this)
                    dialog.behavior.peekHeight = height
                    dialog.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
                }
            })
        }

        content.findViewById<View>(R.id.closeChatMenu).setOnClickListener { dialog.dismiss() }
        content.findViewById<View>(R.id.menuNewChat).apply {
            isEnabled = binding.loading.visibility != View.VISIBLE
            alpha = if (isEnabled) 1f else 0.5f
            setOnClickListener {
                dialog.dismiss()
                repository.createSession()
                loadCurrentSession()
            }
        }
        content.findViewById<View>(R.id.menuChatHistory).apply {
            isEnabled = binding.loading.visibility != View.VISIBLE
            alpha = if (isEnabled) 1f else 0.5f
            setOnClickListener {
                dialog.dismiss()
                showChatHistory()
            }
        }
        content.findViewById<View>(R.id.menuRaiseTicket).setOnClickListener {
            dialog.dismiss()
            raiseTicket(null)
        }
        content.findViewById<View>(R.id.menuLanguage).setOnClickListener {
            dialog.dismiss()
            showLanguagePicker()
        }
        content.findViewById<View>(R.id.menuClearChat).apply {
            isEnabled = binding.loading.visibility != View.VISIBLE
            alpha = if (isEnabled) 1f else 0.5f
            setOnClickListener {
                dialog.dismiss()
                confirmClearConversation()
            }
        }

        content.findViewById<TextView>(R.id.menuLanguageValue).text = selectedLanguage.label
        content.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.menuThemeSwitch).apply {
            isChecked = isDark
            setOnCheckedChangeListener { _, enabled ->
                prefs.edit().putBoolean(KEY_DARK_MODE, enabled).apply()
                dialog.dismiss()
                AppCompatDelegate.setDefaultNightMode(
                    if (enabled) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
                )
                recreate()
            }
        }
        dialog.show()
    }

    private fun showLanguagePicker() {
        LanguagePicker.show(
            this,
            selectedLanguage.code,
            onSelected = { selected ->
                selectedLanguage = selected
                repository.saveLanguage(selected)
            }
        )
    }

    private fun loadCurrentSession() {
        messages.clear()
        messages.addAll(repository.loadMessages())
        if (messages.isEmpty()) {
            val welcome = repository.assistantMessage(WELCOME_MESSAGE, -1)
            messages.add(welcome)
            repository.saveMessage(welcome)
        }
        adapter.notifyDataSetChanged()
        binding.messages.scrollToPosition(messages.lastIndex)
    }

    private fun showChatHistory() {
        val dialog = object : Dialog(this) {
            private var downX = 0f
            private var downY = 0f

            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { downX = event.rawX; downY = event.rawY }
                    MotionEvent.ACTION_UP -> {
                        val deltaX = event.rawX - downX
                        val deltaY = kotlin.math.abs(event.rawY - downY)
                        if (deltaX > 80 * resources.displayMetrics.density && deltaX > deltaY * 1.5f) {
                            dismiss()
                            return true
                        }
                    }
                }
                return super.dispatchTouchEvent(event)
            }
        }
        val content = layoutInflater.inflate(R.layout.dialog_session_panel, null)
        dialog.setContentView(content)
        val canSwitch = binding.loading.visibility != View.VISIBLE
        content.findViewById<View>(R.id.closeSessionPanel).setOnClickListener { dialog.dismiss() }
        content.findViewById<View>(R.id.sessionNewChat).apply {
            isEnabled = canSwitch
            alpha = if (canSwitch) 1f else 0.5f
            setOnClickListener {
                dialog.dismiss()
                repository.createSession()
                loadCurrentSession()
            }
        }
        content.findViewById<View>(R.id.sessionRaiseTicket).setOnClickListener {
            dialog.dismiss()
            raiseTicket(null)
        }
        content.findViewById<View>(R.id.sessionLanguage).setOnClickListener {
            dialog.dismiss()
            showLanguagePicker()
        }
        content.findViewById<TextView>(R.id.sessionLanguageValue).text = selectedLanguage.label
        content.findViewById<View>(R.id.sessionClearChat).apply {
            isEnabled = canSwitch
            alpha = if (canSwitch) 1f else 0.5f
            setOnClickListener {
                dialog.dismiss()
                confirmClearConversation()
            }
        }
        content.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.sessionThemeSwitch).apply {
            isChecked = AppCompatDelegate.getDefaultNightMode() == AppCompatDelegate.MODE_NIGHT_YES
            setOnCheckedChangeListener { _, enabled ->
                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_DARK_MODE, enabled).apply()
                dialog.dismiss()
                AppCompatDelegate.setDefaultNightMode(
                    if (enabled) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
                )
                recreate()
            }
        }
        val pinnedList = content.findViewById<LinearLayout>(R.id.pinnedSessionList)
        val recentList = content.findViewById<LinearLayout>(R.id.recentSessionList)
        val pinnedHeading = content.findViewById<View>(R.id.pinnedChatsHeading)
        val recentHeading = content.findViewById<View>(R.id.recentChatsHeading)
        val dateFormatter = java.text.DateFormat.getDateTimeInstance(
            java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT
        )

        fun renderSessions(sessions: List<com.ffassistant.sdk.data.ChatSession>) {
            pinnedList.removeAllViews()
            recentList.removeAllViews()
            val pinnedSessions = sessions.filter { it.pinned }
            val recentSessions = sessions.filterNot { it.pinned }
            pinnedHeading.visibility = if (pinnedSessions.isEmpty()) View.GONE else View.VISIBLE
            recentHeading.visibility = if (recentSessions.isEmpty()) View.GONE else View.VISIBLE
            content.findViewById<View>(R.id.sessionSearchEmpty).visibility = if (sessions.isEmpty()) View.VISIBLE else View.GONE

            fun addSessionRows(target: LinearLayout, sectionSessions: List<com.ffassistant.sdk.data.ChatSession>) {
                sectionSessions.forEach { session ->
            val row = layoutInflater.inflate(R.layout.item_session, target, false)
            row.findViewById<TextView>(R.id.sessionTitle).text = session.title
            row.findViewById<TextView>(R.id.sessionDate).text = dateFormatter.format(java.util.Date(session.updatedAt))
            row.findViewById<View>(R.id.sessionPinned).visibility = if (session.pinned) View.VISIBLE else View.GONE
            row.isActivated = session.id == repository.sessionId
            row.isEnabled = canSwitch
            row.alpha = if (canSwitch) 1f else 0.5f
            row.setOnClickListener {
                repository.selectSession(session.id)
                dialog.dismiss()
                loadCurrentSession()
            }
            row.findViewById<View>(R.id.sessionMore).apply {
                isEnabled = canSwitch
                contentDescription = getString(R.string.session_more_options, session.title)
                setOnClickListener { anchor ->
                    PopupMenu(this@ChatActivity, anchor).apply {
                        menu.add(if (session.pinned) R.string.unpin_chat else R.string.pin_chat).setOnMenuItemClickListener {
                            repository.setPinned(session.id, !session.pinned)
                            val query = content.findViewById<android.widget.EditText>(R.id.sessionSearch).text.toString().trim()
                            renderSessions(if (query.isEmpty()) repository.listSessions() else repository.searchSessions(query))
                            true
                        }
                        menu.add(R.string.rename_chat).setOnMenuItemClickListener {
                            dialog.dismiss()
                            showRenameSession(session.id, session.title)
                            true
                        }
                        menu.add(R.string.delete_chat).setOnMenuItemClickListener {
                            dialog.dismiss()
                            confirmDeleteSession(session.id, session.title)
                            true
                        }
                        show()
                    }
                }
            }
                                        target.addView(row)
                                }
                        }

                        addSessionRows(pinnedList, pinnedSessions)
                        addSessionRows(recentList, recentSessions)
        }
        renderSessions(repository.listSessions())
        val search = content.findViewById<android.widget.EditText>(R.id.sessionSearch)
        val options = content.findViewById<View>(R.id.sessionOptionsContent)
        content.findViewById<View>(R.id.searchSessionsButton).setOnClickListener {
            if (search.visibility == View.VISIBLE) {
                search.setText("")
                search.visibility = View.GONE
                options.visibility = View.VISIBLE
                (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .hideSoftInputFromWindow(search.windowToken, 0)
            } else {
                search.visibility = View.VISIBLE
                options.visibility = View.GONE
                search.requestFocus()
                (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .showSoftInput(search, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
        search.addTextChangedListener { text ->
            val query = text?.toString()?.trim().orEmpty()
            renderSessions(if (query.isEmpty()) repository.listSessions() else repository.searchSessions(query))
        }
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.END)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.45f)
        }
        dialog.show()
        val width = (resources.displayMetrics.widthPixels * 0.86f).toInt()
            .coerceAtMost((360 * resources.displayMetrics.density).toInt())
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    private fun showRenameSession(sessionId: String, currentTitle: String) {
        val input = android.widget.EditText(this).apply {
            setSingleLine()
            filters = arrayOf(android.text.InputFilter.LengthFilter(80))
            setText(currentTitle)
            selectAll()
        }
        val container = android.widget.FrameLayout(this).apply {
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.rename_chat).setView(container)
            .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.save, null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val title = input.text.toString().trim()
                if (title.isEmpty()) {
                    input.error = getString(R.string.chat_name_required)
                } else {
                    repository.renameSession(sessionId, title)
                    dialog.dismiss()
                    showChatHistory()
                }
            }
        }
        dialog.show()
    }

    private fun confirmDeleteSession(sessionId: String, title: String) {
        val content = layoutInflater.inflate(R.layout.dialog_delete_session, null)
        val dialog = AlertDialog.Builder(this).setView(content).create()
        content.findViewById<TextView>(R.id.deleteSessionName).text = title
        content.findViewById<View>(R.id.cancelDeleteSession).setOnClickListener { dialog.dismiss() }
        content.findViewById<View>(R.id.confirmDeleteSession).setOnClickListener {
            repository.deleteSession(sessionId)
            dialog.dismiss()
            loadCurrentSession()
        }
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        }
        dialog.show()
    }

    private fun confirmClearConversation() {
        AlertDialog.Builder(this)
            .setTitle(R.string.clear_chat_title)
            .setMessage(R.string.clear_chat_body)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                repository.clearMessages()
                messages.clear()
                val welcome = repository.assistantMessage(WELCOME_MESSAGE, -1)
                messages.add(welcome)
                repository.saveMessage(welcome)
                adapter.notifyDataSetChanged()
            }
            .show()
    }

    private fun submitQuestion(text: String) {
        val imageAttachment = selectedImage
        val trimmed = text.trim().ifEmpty {
            when {
                imageAttachment?.promptPrefix != null -> getString(R.string.video_question_default)
                imageAttachment != null -> getString(R.string.image_question_default)
                else -> ""
            }
        }
        if (trimmed.isEmpty() || binding.loading.visibility == View.VISIBLE) return
        val requestSessionId = repository.sessionId
        val requestText = imageAttachment?.promptPrefix?.let { "$it\nCustomer question: $trimmed" } ?: trimmed
        val simpleGreeting = isSimpleGreeting(trimmed)
        binding.loading.visibility = View.GONE
        binding.send.isEnabled = false
        binding.attachButton.isEnabled = false
        binding.removeImageButton.isEnabled = false
        binding.issueCheckStatus.visibility = if (simpleGreeting) View.GONE else View.VISIBLE

        lifecycleScope.launch {
            var accepted = false
            var issueId: String? = null
            var streamingBubbleId: String? = null
            try {
                if (!simpleGreeting) {
                    val decision = repository.resolveIssue(requestSessionId, trimmed)
                    if (decision.action == "clarify") binding.issueCheckStatus.visibility = View.GONE
                    issueId = chooseIssueForQuestion(requestSessionId, trimmed, decision)
                }
                if (!simpleGreeting && issueId == null) return@launch
                accepted = true
                val userMessage = repository.userMessage(trimmed, imageAttached = imageAttachment != null, issueId = issueId)
                messages += userMessage
                repository.saveMessage(userMessage, requestSessionId)
                adapter.notifyItemInserted(messages.lastIndex)
                binding.messages.scrollToPosition(messages.lastIndex)
                binding.input.setText("")

                val shouldStream = !simpleGreeting
                val streamingBubble = if (shouldStream) {
                    repository.assistantMessage("", 0, issueId).copy(isStreaming = true).also { bubble ->
                        streamingBubbleId = bubble.id
                        beginStreaming(bubble.id)
                        messages += bubble
                        adapter.notifyItemInserted(messages.lastIndex)
                        scrollStreamingMessageToBottom(messages.lastIndex)
                        binding.issueCheckStatus.visibility = View.GONE
                    }
                } else null

                val result = if (streamingBubble != null) {
                    repository.sendStreaming(
                        requestText,
                        selectedLanguage,
                        imageAttachment?.base64,
                        imageAttachment?.let { "image/jpeg" },
                        requestSessionId,
                        issueId,
                        onToken = { token -> appendStreamText(streamingBubble.id, token) }
                    )
                } else {
                    repository.send(
                        requestText,
                        selectedLanguage,
                        imageAttachment?.base64,
                        imageAttachment?.let { "image/jpeg" },
                        requestSessionId,
                        issueId
                    )
                }

                when (result) {
                    is AssistantResult.Success -> {
                        val body = result.value
                        if (streamingBubble != null) {
                            finishStreaming(streamingBubble.id, body.answer)
                            val index = messages.indexOfFirst { it.id == streamingBubble.id }
                            if (index >= 0) {
                                val finalMessage = streamingBubble.copy(
                                    text = body.answer,
                                    retrievedCount = body.retrieved_count,
                                    isStreaming = false
                                )
                                messages[index] = finalMessage
                                repository.saveMessage(finalMessage, requestSessionId)
                                adapter.notifyItemChanged(index)
                                scrollStreamingMessageToBottom(index)
                            }
                        } else {
                            val assistantMessage = repository.assistantMessage(body.answer, body.retrieved_count, issueId)
                            messages += assistantMessage
                            repository.saveMessage(assistantMessage, requestSessionId)
                            adapter.notifyItemInserted(messages.lastIndex)
                            binding.messages.scrollToPosition(messages.lastIndex)
                        }
                        updateSuggestions(body.suggestions)
                        lifecycleScope.launch { repository.updateAutomaticTitle(requestSessionId) }
                    }
                    is AssistantResult.Failure -> {
                        streamingBubble?.let { bubble ->
                            cancelStreaming(bubble.id)
                            removeStreamingBubble(bubble.id)
                            streamingBubbleId = null
                        }
                        val errorMessage = repository.assistantMessage(result.error.userMessage, 0, issueId)
                        messages += errorMessage
                        repository.saveMessage(errorMessage, requestSessionId)
                        adapter.notifyItemInserted(messages.lastIndex)
                        binding.messages.scrollToPosition(messages.lastIndex)
                    }
                }
            } catch (_: Exception) {
                if (accepted) {
                    streamingBubbleId?.let {
                        cancelStreaming(it)
                        removeStreamingBubble(it)
                    }
                    val errorMessage = repository.assistantMessage(getString(R.string.chat_retry_message), 0, issueId)
                    messages += errorMessage
                    repository.saveMessage(errorMessage, requestSessionId)
                    adapter.notifyItemInserted(messages.lastIndex)
                    binding.messages.scrollToPosition(messages.lastIndex)
                } else {
                    Toast.makeText(this@ChatActivity, R.string.issue_classification_failed, Toast.LENGTH_LONG).show()
                }
            } finally {
                binding.issueCheckStatus.visibility = View.GONE
                if (accepted && imageAttachment != null) clearSelectedImage()
                binding.loading.visibility = View.GONE
                binding.send.isEnabled = true
                binding.attachButton.isEnabled = true
                binding.removeImageButton.isEnabled = true
            }
        }
    }

    private fun beginStreaming(messageId: String) {
        streamHandler.removeCallbacks(streamFrame)
        streamBuffer.clear()
        streamVisibleText.clear()
        activeStreamMessageId = messageId
        streamFollowOutput = true
        streamFinalText = null
        streamFrameScheduled = false
    }

    private fun scrollStreamingMessageToBottom(index: Int) {
        if (!streamFollowOutput) return
        binding.messages.post {
            if (!streamFollowOutput) return@post
            val child = (binding.messages.layoutManager as? LinearLayoutManager)
                ?.findViewByPosition(index) ?: return@post
            val visibleBottom = binding.messages.height - binding.messages.paddingBottom
            val delta = child.bottom - visibleBottom
            if (delta != 0) binding.messages.scrollBy(0, delta)
        }
    }

    private fun updateVisibleStreamingBubble(index: Int, text: String) {
        val holder = binding.messages.findViewHolderForAdapterPosition(index)
        val textView = holder?.itemView?.findViewById<TextView>(R.id.messageText)
        if (holder == null || textView == null) {
            adapter.notifyItemChanged(index)
        } else {
            textView.text = text
            holder.itemView.requestLayout()
        }
        scrollStreamingMessageToBottom(index)
    }

    private fun appendStreamText(messageId: String, text: String) {
        streamHandler.post {
            if (activeStreamMessageId != messageId || text.isEmpty()) return@post
            streamBuffer.append(text)
            scheduleStreamFrame()
        }
    }

    private suspend fun finishStreaming(messageId: String, finalText: String) {
        suspendCancellableCoroutine<Unit> { continuation ->
            streamHandler.post {
                if (activeStreamMessageId != messageId) {
                    continuation.resume(Unit)
                    return@post
                }
                streamFinalText = finalText
                streamFinishContinuation = continuation
                continuation.invokeOnCancellation { streamHandler.post { cancelStreaming(messageId) } }
                scheduleStreamFrame()
            }
        }
    }

    private fun cancelStreaming(messageId: String) {
        if (activeStreamMessageId != messageId) return
        streamHandler.removeCallbacks(streamFrame)
        streamFrameScheduled = false
        streamFinishContinuation?.cancel()
        streamFinishContinuation = null
        activeStreamMessageId = null
        streamFinalText = null
        streamBuffer.clear()
        streamVisibleText.clear()
    }

    private fun scheduleStreamFrame() {
        if (streamFrameScheduled) return
        streamFrameScheduled = true
        streamHandler.postDelayed(streamFrame, STREAM_FRAME_DELAY_MS)
    }

    private fun streamCharactersPerFrame(): Int =
        (streamBuffer.length / STREAM_CATCH_UP_DIVISOR).coerceIn(STREAM_MIN_CHARACTERS, STREAM_MAX_CHARACTERS)

    private fun removeStreamingBubble(id: String) {
        val index = messages.indexOfFirst { it.id == id }
        if (index >= 0) {
            messages.removeAt(index)
            adapter.notifyItemRemoved(index)
        }
    }

    private fun updateSuggestions(suggestions: List<String>) {
        if (suggestions.isEmpty()) return
        quickSuggestions.clear()
        quickSuggestions.addAll(
            suggestions
                .filterNot { it == SERVICE_REMINDER_QUESTION || it == CLOUD_CONNECTION_QUESTION }
                .take(MAX_SUGGESTIONS)
        )
        repository.saveSuggestions(quickSuggestions)
        adapter.setSuggestions(quickSuggestions)
    }

    private fun isSimpleGreeting(text: String): Boolean = text.trim()
        .lowercase(java.util.Locale.ROOT)
        .trimEnd('.', '!', '?', ',') in setOf(
            "hi", "hello", "hey", "good morning", "good afternoon", "good evening"
        )

    private suspend fun chooseIssueForQuestion(
        sessionId: String,
        query: String,
        decision: com.ffassistant.sdk.data.IssueDecision
    ): String? = when (decision.action) {
        "new" -> {
            val issueId = decision.issueId ?: UUID.randomUUID().toString()
            repository.createIssue(sessionId, issueId, decision.title.ifBlank { query.trim().take(160) })
            issueId
        }
        "existing" -> decision.issueId?.also { repository.selectIssue(sessionId, it) }
        else -> suspendCancellableCoroutine { continuation ->
            val issues = repository.issues(sessionId)
            val content = layoutInflater.inflate(R.layout.dialog_issue_picker, null)
            val dialog = AlertDialog.Builder(this).setView(content).create()
            val choices = content.findViewById<LinearLayout>(R.id.issueChoices)
            issues.forEach { issue ->
                val row = layoutInflater.inflate(R.layout.item_issue_choice, choices, false)
                row.findViewById<TextView>(R.id.issueChoiceTitle).text = issue.title
                row.findViewById<TextView>(R.id.issueChoicePreview).text =
                    issue.lastUserMessage ?: issue.lastAssistantMessage ?: getString(R.string.issue_no_recent_message)
                row.setOnClickListener {
                    repository.selectIssue(sessionId, issue.id)
                    if (continuation.isActive) continuation.resume(issue.id)
                    dialog.dismiss()
                }
                choices.addView(row)
            }
            content.findViewById<View>(R.id.startNewIssueButton).setOnClickListener {
                val issueId = UUID.randomUUID().toString()
                repository.createIssue(sessionId, issueId, query.trim().take(160))
                if (continuation.isActive) continuation.resume(issueId)
                dialog.dismiss()
            }
            content.findViewById<View>(R.id.cancelIssueChoice).setOnClickListener {
                if (continuation.isActive) continuation.resume(null)
                dialog.dismiss()
            }
            dialog.setOnCancelListener { if (continuation.isActive) continuation.resume(null) }
            continuation.invokeOnCancellation { dialog.dismiss() }
            dialog.show()
            dialog.window?.apply {
                setBackgroundDrawableResource(android.R.color.transparent)
                setLayout(
                    (resources.displayMetrics.widthPixels * 0.9f).toInt(),
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
        }
    }

    private fun sendMessage() {
        submitQuestion(binding.input.text.toString())
    }

    private fun showAttachmentOptions() {
        val dialog = BottomSheetDialog(this)
        val content = layoutInflater.inflate(R.layout.dialog_attachment_picker, null)
        dialog.setContentView(content)
        dialog.window?.setNavigationBarColor(Color.TRANSPARENT)
        dialog.behavior.skipCollapsed = true
        dialog.behavior.isFitToContents = true
        dialog.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
            viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    viewTreeObserver.removeOnGlobalLayoutListener(this)
                    dialog.behavior.peekHeight = height
                    dialog.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
                }
            })
        }

        content.findViewById<View>(R.id.closeAttachmentPicker).setOnClickListener { dialog.dismiss() }
        content.findViewById<View>(R.id.attachmentChoosePhoto).setOnClickListener {
            dialog.dismiss()
            imagePicker.launch("image/*")
        }
        content.findViewById<View>(R.id.attachmentTakePhoto).setOnClickListener {
            dialog.dismiss()
            startPhotoCapture()
        }
        content.findViewById<View>(R.id.attachmentRecordVideo).setOnClickListener {
            dialog.dismiss()
            startVideoCapture()
        }
        dialog.show()
    }

    private fun createCaptureFile(extension: String): File {
        val directory = File(cacheDir, "camera_media").apply { mkdirs() }
        return File.createTempFile("ff_capture_", extension, directory)
    }

    private fun contentUriFor(file: File): Uri = FileProvider.getUriForFile(
        this,
        "$packageName.ffassistant.fileprovider",
        file
    )

    private fun startPhotoCapture() {
        runCatching {
            val file = createCaptureFile(".jpg")
            pendingPhotoFile = file
            photoCapture.launch(contentUriFor(file))
        }.onFailure { error ->
            pendingPhotoFile?.delete()
            pendingPhotoFile = null
            Log.e("FfAssistant", "Unable to launch photo capture", error)
            Toast.makeText(this, R.string.camera_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun startVideoCapture() {
        runCatching {
            val file = createCaptureFile(".mp4")
            val uri = contentUriFor(file)
            pendingVideoFile = file
            pendingVideoUri = uri
            videoCapture.launch(uri)
        }.onFailure { error ->
            pendingVideoFile?.delete()
            pendingVideoFile = null
            pendingVideoUri = null
            Log.e("FfAssistant", "Unable to launch video capture", error)
            Toast.makeText(this, R.string.camera_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun prepareSelectedImage(uri: Uri, captureFile: File? = null) {
        binding.attachButton.isEnabled = false
        lifecycleScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) { compressImage(uri) }
                setSelectedImage(prepared)
            } catch (error: Exception) {
                Log.e("FfAssistant", "Unable to prepare selected image: ${error.javaClass.simpleName}", error)
                Toast.makeText(this@ChatActivity, R.string.image_too_large, Toast.LENGTH_LONG).show()
            } finally {
                captureFile?.delete()
                binding.attachButton.isEnabled = true
            }
        }
    }

    private fun prepareSelectedVideo(uri: Uri, captureFile: File) {
        binding.attachButton.isEnabled = false
        lifecycleScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) { createVideoContactSheet(uri) }
                setSelectedImage(prepared)
            } catch (error: Exception) {
                Log.e("FfAssistant", "Unable to prepare recorded video", error)
                Toast.makeText(this@ChatActivity, R.string.video_too_large, Toast.LENGTH_LONG).show()
            } finally {
                captureFile.delete()
                binding.attachButton.isEnabled = true
            }
        }
    }

    private fun setSelectedImage(prepared: PreparedImage) {
        selectedImage?.thumbnail?.recycle()
        selectedImage = prepared
        binding.imagePreview.setImageBitmap(prepared.thumbnail)
        binding.imagePreview.contentDescription = prepared.previewLabel
        binding.imagePreviewLabel.text = prepared.previewLabel
        binding.imagePreviewContainer.visibility = View.VISIBLE
        updateComposerActions()
    }

    private fun compressImage(uri: Uri): PreparedImage {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Unable to open image")
        boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
        require(bounds.outWidth > 0 && bounds.outHeight > 0)

        var sampleSize = 1
        while (bounds.outWidth / sampleSize > MAX_IMAGE_DIMENSION * 2 ||
            bounds.outHeight / sampleSize > MAX_IMAGE_DIMENSION * 2
        ) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        var bitmap = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: throw IllegalArgumentException("Unable to decode image")

        val maxDimension = maxOf(bitmap.width, bitmap.height)
        if (maxDimension > MAX_IMAGE_DIMENSION) {
            val scale = MAX_IMAGE_DIMENSION.toFloat() / maxDimension
            val resized = Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true
            )
            if (resized !== bitmap) bitmap.recycle()
            bitmap = resized
        }

        val output = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output) || output.size() > MAX_IMAGE_BYTES) {
            bitmap.recycle()
            throw IllegalArgumentException("Image exceeds upload size limit")
        }
        val bytes = output.toByteArray()
        return preparedImageFromBitmap(bitmap, bytes)
    }

    private fun createVideoContactSheet(uri: Uri): PreparedImage {
        val retriever = MediaMetadataRetriever()
        val frames = mutableListOf<Bitmap>()
        try {
            retriever.setDataSource(this, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceAtMost(MAX_VIDEO_DURATION_MS)
                ?: throw IllegalArgumentException("Video duration unavailable")
            val sampleTimes = (0 until VIDEO_FRAME_COUNT).map { index ->
                (durationMs * index / VIDEO_FRAME_COUNT).coerceAtMost((durationMs - 1).coerceAtLeast(0))
            }.distinct()
            for (timeMs in sampleTimes) {
                retriever.getFrameAtTime(timeMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?.let(frames::add)
            }
            require(frames.isNotEmpty()) { "No video frames could be decoded" }
            val sheet = Bitmap.createBitmap(MAX_IMAGE_DIMENSION, MAX_IMAGE_DIMENSION * 9 / 16, Bitmap.Config.ARGB_8888)
            drawVideoFrames(sheet, frames)
            val encoded = encodeJpeg(sheet)
            return preparedImageFromBitmap(
                sheet,
                encoded,
                previewLabel = getString(R.string.attached_video_frames),
                promptPrefix = getString(R.string.video_frame_note)
            )
        } finally {
            frames.forEach(Bitmap::recycle)
            retriever.release()
        }
    }

    private fun drawVideoFrames(sheet: Bitmap, frames: List<Bitmap>) {
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.BLACK)
        val columns = if (frames.size == 1) 1 else 2
        val rows = (frames.size + columns - 1) / columns
        val cellWidth = sheet.width / columns
        val cellHeight = sheet.height / rows
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 24f
            setShadowLayer(3f, 1f, 1f, Color.BLACK)
        }
        frames.forEachIndexed { index, frame ->
            val left = (index % columns) * cellWidth
            val top = (index / columns) * cellHeight
            val sourceRatio = frame.width.toFloat() / frame.height
            val targetRatio = cellWidth.toFloat() / cellHeight
            val source = if (sourceRatio > targetRatio) {
                val cropWidth = (frame.height * targetRatio).toInt()
                val cropLeft = (frame.width - cropWidth) / 2
                Rect(cropLeft, 0, cropLeft + cropWidth, frame.height)
            } else {
                val cropHeight = (frame.width / targetRatio).toInt()
                val cropTop = (frame.height - cropHeight) / 2
                Rect(0, cropTop, frame.width, cropTop + cropHeight)
            }
            val destination = RectF(left.toFloat(), top.toFloat(), (left + cellWidth).toFloat(), (top + cellHeight).toFloat())
            canvas.drawBitmap(frame, source, destination, paint)
            canvas.drawText("Frame ${index + 1}", left + 12f, top + 32f, labelPaint)
        }
    }

    private fun encodeJpeg(bitmap: Bitmap): ByteArray {
        val output = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output) || output.size() > MAX_IMAGE_BYTES) {
            throw IllegalArgumentException("Video frame sheet exceeds upload size limit")
        }
        return output.toByteArray()
    }

    private fun preparedImageFromBitmap(
        bitmap: Bitmap,
        bytes: ByteArray = encodeJpeg(bitmap),
        previewLabel: String = getString(R.string.attached_image),
        promptPrefix: String? = null
    ): PreparedImage {
        val thumbnail = Bitmap.createScaledBitmap(bitmap, 96, 96, true)
        if (thumbnail !== bitmap) bitmap.recycle()
        return PreparedImage(
            Base64.encodeToString(bytes, Base64.NO_WRAP),
            thumbnail,
            previewLabel,
            promptPrefix
        )
    }

    private fun clearSelectedImage() {
        selectedImage?.thumbnail?.recycle()
        selectedImage = null
        binding.imagePreview.setImageDrawable(null)
        binding.imagePreviewLabel.text = getString(R.string.attached_image)
        binding.imagePreviewContainer.visibility = View.GONE
        updateComposerActions()
    }

    private fun updateComposerActions() {
        val showSend = !binding.input.text.isNullOrBlank() || selectedImage != null
        binding.voiceChatButton.visibility = if (showSend) View.GONE else View.VISIBLE
        binding.send.visibility = if (showSend) View.VISIBLE else View.GONE
    }

    override fun onDestroy() {
        selectedImage?.thumbnail?.recycle()
        selectedImage = null
        super.onDestroy()
    }

    private fun onFeedback(message: ChatMessage, feedback: Feedback) {
        val index = messages.indexOfFirst { it.id == message.id }
        if (index == -1) return
        val updated = message.copy(feedback = feedback)
        messages[index] = updated
        repository.updateMessage(updated)
        adapter.notifyItemChanged(index)
        if (feedback == Feedback.UP) {
            showRatingDialog()
        }
        // TODO: wire to your analytics/feedback endpoint once one exists;
        // the backend contract in this project doesn't define one yet.
    }

    private fun raiseTicket(message: ChatMessage?) {
        if (message == null) {
            showManualTicketDialog()
            return
        }
        val sessionId = repository.sessionId
        val messageIndex = messages.indexOfFirst { it.id == message.id }
        if (messageIndex < 0) return
        val targetIssueId = message.issueId ?: UUID.randomUUID().toString().also { newIssueId ->
            val questionIndex = if (messageIndex > 0) {
                (messageIndex - 1 downTo 0).firstOrNull { messages[it].sender == Sender.USER }
            } else null
            val issueTitle = questionIndex?.let { messages[it].text }?.take(160) ?: getString(R.string.ticket_default_title)
            repository.createIssue(sessionId, newIssueId, issueTitle)
            if (questionIndex != null) {
                val updatedQuestion = messages[questionIndex].copy(issueId = newIssueId)
                messages[questionIndex] = updatedQuestion
                repository.updateMessage(updatedQuestion, sessionId)
                adapter.notifyItemChanged(questionIndex)
            }
            val updatedAnswer = messages[messageIndex].copy(issueId = newIssueId)
            messages[messageIndex] = updatedAnswer
            repository.updateMessage(updatedAnswer, sessionId)
            adapter.notifyItemChanged(messageIndex)
        }
        val targetMessage = messages[messageIndex]
        repository.issueTicketReference(sessionId, targetIssueId)?.let {
            showTicketAlreadyRaised(it)
            return
        }
        if (preparingTicketSummary) return
        preparingTicketSummary = true
        lifecycleScope.launch {
            try {
                val draft = repository.createTicketDraft(sessionId, targetIssueId, targetMessage.id)
                repository.issueTicketReference(sessionId, targetIssueId)?.let {
                    showTicketAlreadyRaised(it)
                    return@launch
                }
                showChatTicketReview(sessionId, targetIssueId, draft)
            } catch (_: Exception) {
                Toast.makeText(this@ChatActivity, R.string.ticket_summary_failed, Toast.LENGTH_LONG).show()
            } finally {
                preparingTicketSummary = false
            }
        }
    }

    private fun showChatTicketReview(sessionId: String, issueId: String, draft: com.ffassistant.sdk.data.TicketDraft) {
        val content = layoutInflater.inflate(R.layout.dialog_ticket_review, null)
        val description = content.findViewById<android.widget.EditText>(R.id.ticketDescription)
        description.setText(draft.summary)
        description.setSelection(description.text.length)
        val dialog = AlertDialog.Builder(this)
            .setView(content)
            .create()
        content.findViewById<View>(R.id.cancelTicket).setOnClickListener { dialog.dismiss() }
        val submitButton = content.findViewById<MaterialButton>(R.id.submitTicket)
        submitButton.setOnClickListener {
            submitTicket(
                dialog = dialog,
                submitButton = submitButton,
                title = draft.title,
                description = description.text.toString().trim(),
                source = "chat",
                sessionId = sessionId,
                issueId = issueId
            )
        }
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92).toInt(),
            android.view.WindowManager.LayoutParams.WRAP_CONTENT
        )
    }

    private fun showTicketAlreadyRaised(referenceId: String) {
        Toast.makeText(this, getString(R.string.ticket_already_raised, referenceId), Toast.LENGTH_LONG).show()
    }

    private fun showManualTicketDialog() {
        val sessionId = repository.sessionId
        val issueId = repository.currentIssueId(sessionId) ?: UUID.randomUUID().toString().also {
            repository.createIssue(sessionId, it, getString(R.string.ticket_default_title))
        }
        repository.issueTicketReference(sessionId, issueId)?.let {
            showTicketAlreadyRaised(it)
            return
        }
        val content = layoutInflater.inflate(R.layout.dialog_ticket_manual, null)
        val title = content.findViewById<android.widget.EditText>(R.id.ticketTitle)
        val description = content.findViewById<android.widget.EditText>(R.id.ticketDescription)
        val dialog = AlertDialog.Builder(this)
            .setView(content)
            .create()

        content.findViewById<View>(R.id.cancelTicket).setOnClickListener { dialog.dismiss() }
        val submitButton = content.findViewById<MaterialButton>(R.id.submitTicket)
        submitButton.setOnClickListener {
            val issueTitle = title.text.toString().trim()
            val issueDescription = description.text.toString().trim()
            if (issueTitle.isEmpty()) {
                title.error = getString(R.string.ticket_title_required)
                title.requestFocus()
                return@setOnClickListener
            }
            if (issueDescription.isEmpty()) {
                description.error = getString(R.string.ticket_description_required)
                description.requestFocus()
                return@setOnClickListener
            }
                submitTicket(dialog, submitButton, issueTitle, issueDescription, "menu", sessionId, issueId)
        }

        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92).toInt(),
            android.view.WindowManager.LayoutParams.WRAP_CONTENT
        )
    }

    private fun submitTicket(
        dialog: AlertDialog,
        submitButton: MaterialButton,
        title: String,
        description: String,
        source: String,
        sessionId: String? = null,
        issueId: String? = null
    ) {
        if (submitButton.isEnabled.not()) return
        if (sessionId != null && issueId != null) {
            repository.issueTicketReference(sessionId, issueId)?.let {
                dialog.dismiss()
                showTicketAlreadyRaised(it)
                return
            }
                if (!submittingTicketIssues.add(issueId)) return
        }
        submitButton.isEnabled = false
        submitButton.text = getString(R.string.ticket_submitting)
        lifecycleScope.launch {
            try {
                when (val result = repository.createTicket(title, description, source, sessionId, issueId)) {
                    is AssistantResult.Success -> {
                        if (sessionId != null && issueId != null) {
                            repository.saveIssueTicketReference(sessionId, issueId, result.value.reference_id)
                        }
                        dialog.dismiss()
                        adapter.notifyDataSetChanged()
                        showTicketSuccess(result.value.reference_id)
                    }
                    is AssistantResult.Failure -> {
                        submitButton.isEnabled = true
                        submitButton.text = getString(R.string.raise_ticket)
                        Toast.makeText(this@ChatActivity, result.error.userMessage, Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                issueId?.let(submittingTicketIssues::remove)
            }
        }
    }

    private fun showTicketSuccess(referenceId: String) {
        val content = layoutInflater.inflate(R.layout.dialog_ticket_success, null)
        content.findViewById<TextView>(R.id.ticketReference).text = referenceId
        val dialog = AlertDialog.Builder(this)
            .setView(content)
            .create()
        content.findViewById<View>(R.id.copyTicketReference).setOnClickListener {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Ticket reference", referenceId))
            Toast.makeText(this, R.string.ticket_reference_copied, Toast.LENGTH_SHORT).show()
        }
        content.findViewById<View>(R.id.dismissTicket).setOnClickListener { dialog.dismiss() }
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92).toInt(),
            android.view.WindowManager.LayoutParams.WRAP_CONTENT
        )
    }

    private fun showRatingDialog() {
        val content = layoutInflater.inflate(R.layout.dialog_rating, null)
        val dialog = AlertDialog.Builder(this)
            .setView(content)
            .create()
        content.findViewById<View>(R.id.dismissRating).setOnClickListener { dialog.dismiss() }
        content.findViewById<View>(R.id.submitRating).setOnClickListener {
            val selected = content.findViewById<android.widget.RadioGroup>(R.id.ratingGroup)
                .checkedRadioButtonId
            if (selected == -1) {
                Toast.makeText(this, R.string.rating_required, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            dialog.dismiss()
            Toast.makeText(this, R.string.rating_thanks, Toast.LENGTH_SHORT).show()
        }
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92).toInt(),
            android.view.WindowManager.LayoutParams.WRAP_CONTENT
        )
    }
}

private const val VIEW_TYPE_USER = 0
private const val VIEW_TYPE_ASSISTANT = 1

private class MessageAdapter(
    private val items: List<ChatMessage>,
    private val onFeedback: (ChatMessage, Feedback) -> Unit,
    private val onRaiseTicket: (ChatMessage) -> Unit,
    private val onSuggestionClick: (String) -> Unit,
    private val hasTicketForIssue: (String?) -> Boolean
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var suggestions: List<String> = emptyList()
    private val typingAnimations = mutableMapOf<View, Animator>()

    fun setSuggestions(value: List<String>) {
        suggestions = value.take(MAX_SUGGESTIONS)
        notifyItemChanged(0)
    }

    class UserHolder(view: View) : RecyclerView.ViewHolder(view)
    class AssistantHolder(view: View) : RecyclerView.ViewHolder(view)

    override fun getItemViewType(position: Int): Int =
        if (items[position].sender == Sender.USER) VIEW_TYPE_USER else VIEW_TYPE_ASSISTANT

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_USER) {
            UserHolder(inflater.inflate(R.layout.item_message_user, parent, false))
        } else {
            val view = inflater.inflate(R.layout.item_message_assistant, parent, false)
            view.findViewById<ShapeableImageView>(R.id.assistantAvatar).shapeAppearanceModel =
                ShapeAppearanceModel.builder()
                    .setAllCornerSizes(RelativeCornerSize(0.5f))
                    .build()
            AssistantHolder(view)
        }
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val message = items[position]
        when (holder) {
            is UserHolder -> bindUser(holder, message)
            is AssistantHolder -> bindAssistant(holder, message)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        holder.itemView.findViewById<LinearLayout?>(R.id.typingIndicator)?.let(::stopTypingAnimation)
        super.onViewRecycled(holder)
    }

    private fun bindUser(holder: UserHolder, message: ChatMessage) {
        val card = holder.itemView.findViewById<MaterialCardView>(R.id.messageCard)
        val prefix = if (message.imageAttached) "${holder.itemView.context.getString(R.string.attached_image)}\n" else ""
        card.findViewById<TextView>(R.id.messageText).text = prefix + message.text
    }

    private fun bindAssistant(holder: AssistantHolder, message: ChatMessage) {
        val card = holder.itemView.findViewById<MaterialCardView>(R.id.messageCard)
        val textView = card.findViewById<TextView>(R.id.messageText)
        textView.text = message.text
        card.findViewById<LinearLayout>(R.id.feedbackRow).visibility =
            if (message.isStreaming || message.retrievedCount == -1) View.GONE else View.VISIBLE
        val typingIndicator = card.findViewById<LinearLayout>(R.id.typingIndicator)
        val waitingForFirstToken = message.isStreaming && message.text.isEmpty()
        typingIndicator.visibility = if (waitingForFirstToken) View.VISIBLE else View.GONE
        textView.visibility = if (waitingForFirstToken) View.GONE else View.VISIBLE
        if (waitingForFirstToken) startTypingAnimation(typingIndicator) else stopTypingAnimation(typingIndicator)

        val suggestionContainer = card.findViewById<LinearLayout>(R.id.quickSuggestionsContainer)
        suggestionContainer.removeAllViews()
        val showSuggestions = message.retrievedCount == -1 && suggestions.isNotEmpty()
        suggestionContainer.visibility = if (showSuggestions) View.VISIBLE else View.GONE
        if (showSuggestions) {
            suggestions.forEach { suggestion ->
                val chip = MaterialButton(holder.itemView.context).apply {
                    text = suggestion
                    isAllCaps = false
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                    minHeight = 0
                    minWidth = 0
                    setPadding(20, 12, 20, 12)
                    setBackgroundColor(context.getColor(R.color.ff_surface))
                    setTextColor(context.getColor(R.color.ff_ink))
                    strokeWidth = 1
                    strokeColor = context.getColorStateList(R.color.ff_line)
                    cornerRadius = 18
                    setOnClickListener { onSuggestionClick(suggestion) }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 8 }
                }
                suggestionContainer.addView(chip)
            }
        }

        val noAnswerBanner = card.findViewById<LinearLayout>(R.id.noAnswerBanner)
        val needsTicket = !message.isStreaming && message.feedback == Feedback.DOWN
        noAnswerBanner.visibility = if (needsTicket) View.VISIBLE else View.GONE
        val inlineRaiseTicket = card.findViewById<MaterialButton>(R.id.inlineRaiseTicket)
        val alreadyRaised = hasTicketForIssue(message.issueId)
        inlineRaiseTicket.isEnabled = !alreadyRaised && !message.isStreaming
        inlineRaiseTicket.setText(if (alreadyRaised) R.string.ticket_already_raised_label else R.string.raise_ticket)
        inlineRaiseTicket.setOnClickListener { if (!alreadyRaised) onRaiseTicket(message) }

        val thumbUp = card.findViewById<MaterialButton>(R.id.thumbUp)
        val thumbDown = card.findViewById<MaterialButton>(R.id.thumbDown)
        val feedbackPrompt = card.findViewById<TextView>(R.id.feedbackPrompt)

        when (message.feedback ?: Feedback.NONE) {
            Feedback.NONE -> {
                feedbackPrompt.setText(R.string.was_this_helpful)
                thumbUp.isEnabled = true
                thumbDown.isEnabled = true
            }
            else -> {
                    feedbackPrompt.setText(
                        if (message.feedback == Feedback.UP) R.string.feedback_thanks
                        else R.string.was_this_helpful
                    )
                thumbUp.isEnabled = false
                thumbDown.isEnabled = false
            }
        }

        thumbUp.setOnClickListener { onFeedback(message, Feedback.UP) }
        thumbDown.setOnClickListener { onFeedback(message, Feedback.DOWN) }
    }

    private fun startTypingAnimation(container: LinearLayout) {
        for (index in 0 until container.childCount) {
            val dot = container.getChildAt(index)
            if (typingAnimations[dot]?.isRunning == true) continue
            val animation = AnimatorSet().apply {
                playTogether(
                    ObjectAnimator.ofFloat(dot, View.ALPHA, 0.3f, 1f),
                    ObjectAnimator.ofFloat(dot, View.TRANSLATION_Y, 2f, -3f)
                )
                duration = 420L
                startDelay = index * 130L
                interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                childAnimations.forEach {
                    (it as ObjectAnimator).repeatCount = ObjectAnimator.INFINITE
                    (it as ObjectAnimator).repeatMode = ObjectAnimator.REVERSE
                }
            }
            typingAnimations[dot] = animation
            animation.start()
        }
    }

    private fun stopTypingAnimation(container: LinearLayout) {
        for (index in 0 until container.childCount) {
            val dot = container.getChildAt(index)
            typingAnimations.remove(dot)?.cancel()
            dot.alpha = 1f
            dot.translationY = 0f
        }
    }
}
