package com.ffassistant.sdk.ui

import android.Manifest
import android.app.AlertDialog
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
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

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
        adapter = MessageAdapter(messages, ::onFeedback, ::raiseTicket, ::submitQuestion)
        binding.messages.layoutManager = LinearLayoutManager(this)
        binding.messages.adapter = adapter

        val cachedMessages = repository.loadMessages()
        if (cachedMessages.isNotEmpty()) {
            messages.addAll(cachedMessages)
            adapter.notifyDataSetChanged()
        } else {
            val welcome = repository.assistantMessage(WELCOME_MESSAGE, -1)
            messages.add(welcome)
            repository.saveMessage(welcome)
            adapter.notifyItemInserted(messages.lastIndex)
        }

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
        binding.menuButton.setOnClickListener { showOverflowMenu() }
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
        content.findViewById<View>(R.id.menuRaiseTicket).setOnClickListener {
            dialog.dismiss()
            raiseTicket(null)
        }
        content.findViewById<View>(R.id.menuLanguage).setOnClickListener {
            dialog.dismiss()
            showLanguagePicker()
        }
        content.findViewById<View>(R.id.menuClearChat).setOnClickListener {
            dialog.dismiss()
            confirmClearConversation()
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
        val requestText = imageAttachment?.promptPrefix?.let { "$it\nCustomer question: $trimmed" } ?: trimmed

        val userMessage = repository.userMessage(trimmed, imageAttached = imageAttachment != null)
        messages += userMessage
        repository.saveMessage(userMessage)
        adapter.notifyItemInserted(messages.lastIndex)
        binding.messages.scrollToPosition(messages.lastIndex)
        binding.input.setText("")
        binding.loading.visibility = View.VISIBLE
        binding.send.isEnabled = false
        binding.attachButton.isEnabled = false
        binding.removeImageButton.isEnabled = false

        lifecycleScope.launch {
            try {
                val result = repository.send(
                    requestText,
                    selectedLanguage,
                    imageAttachment?.base64,
                    imageAttachment?.let { "image/jpeg" }
                )
                val responseText: String
                val retrievedCount: Int
                val suggestions: List<String>

                when (result) {
                    is AssistantResult.Success -> {
                        val body = result.value
                        responseText = body.answer
                        retrievedCount = body.retrieved_count
                        suggestions = body.suggestions
                    }
                    is AssistantResult.Failure -> {
                        responseText = result.error.userMessage
                        retrievedCount = 0
                        suggestions = emptyList()
                    }
                }

                if (suggestions.isNotEmpty()) {
                    quickSuggestions.clear()
                    quickSuggestions.addAll(
                        suggestions
                            .filterNot { it == SERVICE_REMINDER_QUESTION || it == CLOUD_CONNECTION_QUESTION }
                            .take(MAX_SUGGESTIONS)
                    )
                    repository.saveSuggestions(quickSuggestions)
                    adapter.setSuggestions(quickSuggestions)
                }

                val assistantMessage = repository.assistantMessage(responseText, retrievedCount)
                messages += assistantMessage
                repository.saveMessage(assistantMessage)
                adapter.notifyItemInserted(messages.lastIndex)
                binding.messages.scrollToPosition(messages.lastIndex)
            } catch (_: Exception) {
                val errorMessage = repository.assistantMessage(getString(R.string.chat_retry_message), 0)
                messages += errorMessage
                repository.saveMessage(errorMessage)
                adapter.notifyItemInserted(messages.lastIndex)
                binding.messages.scrollToPosition(messages.lastIndex)
            } finally {
                if (imageAttachment != null) clearSelectedImage()
                binding.loading.visibility = View.GONE
                binding.send.isEnabled = true
                binding.attachButton.isEnabled = true
                binding.removeImageButton.isEnabled = true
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
        val assistantIndex = message?.let { selected ->
            messages.indexOfFirst { item -> item.id == selected.id }
        } ?: -1
        val userQuestion = if (assistantIndex > 0) {
            messages.subList(0, assistantIndex)
                .lastOrNull { it.sender == Sender.USER }
                ?.text
        } else {
            messages.lastOrNull { it.sender == Sender.USER }?.text
        }
        val answer = message?.text
            ?: messages.lastOrNull { it.sender == Sender.ASSISTANT }?.text
            ?: getString(R.string.ticket_default_summary)
        val summary = listOfNotNull(
            userQuestion?.let { "Question: $it" },
            "Assistant response: $answer"
        ).joinToString("\n\n")
        val content = layoutInflater.inflate(R.layout.dialog_ticket_review, null)
        val description = content.findViewById<android.widget.EditText>(R.id.ticketDescription)
        description.setText(summary)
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
                title = userQuestion ?: getString(R.string.ticket_default_title),
                description = description.text.toString().trim(),
                source = "chat"
            )
        }
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92).toInt(),
            android.view.WindowManager.LayoutParams.WRAP_CONTENT
        )
    }

    private fun showManualTicketDialog() {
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
            submitTicket(dialog, submitButton, issueTitle, issueDescription, "menu")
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
        source: String
    ) {
        if (submitButton.isEnabled.not()) return
        submitButton.isEnabled = false
        submitButton.text = getString(R.string.ticket_submitting)
        lifecycleScope.launch {
            when (val result = repository.createTicket(title, description, source)) {
                is AssistantResult.Success -> {
                    dialog.dismiss()
                    showTicketSuccess(result.value.reference_id)
                }
                is AssistantResult.Failure -> {
                    submitButton.isEnabled = true
                    submitButton.text = getString(R.string.raise_ticket)
                    Toast.makeText(this@ChatActivity, result.error.userMessage, Toast.LENGTH_LONG).show()
                }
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
    private val onSuggestionClick: (String) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var suggestions: List<String> = emptyList()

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
            AssistantHolder(inflater.inflate(R.layout.item_message_assistant, parent, false))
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

    private fun bindUser(holder: UserHolder, message: ChatMessage) {
        val card = holder.itemView as MaterialCardView
        val prefix = if (message.imageAttached) "${holder.itemView.context.getString(R.string.attached_image)}\n" else ""
        card.findViewById<TextView>(R.id.messageText).text = prefix + message.text
    }

    private fun bindAssistant(holder: AssistantHolder, message: ChatMessage) {
        val card = holder.itemView as MaterialCardView
        val textView = card.findViewById<TextView>(R.id.messageText)
        textView.text = message.text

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
            val needsTicket = message.retrievedCount >= 0 && message.feedback == Feedback.DOWN
            noAnswerBanner.visibility = if (needsTicket) View.VISIBLE else View.GONE
            if (needsTicket) {
            card.findViewById<MaterialButton>(R.id.inlineRaiseTicket).setOnClickListener {
                onRaiseTicket(message)
            }
        }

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
}
