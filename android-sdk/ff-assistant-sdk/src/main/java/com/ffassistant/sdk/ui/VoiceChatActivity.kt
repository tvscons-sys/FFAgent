package com.ffassistant.sdk.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.RecognitionListener
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.Animation
import android.view.animation.ScaleAnimation
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.ffassistant.sdk.FfAssistant
import com.ffassistant.sdk.R
import com.ffassistant.sdk.data.AssistantLanguage
import com.ffassistant.sdk.data.ChatRepository
import com.ffassistant.sdk.network.AssistantResult
import kotlinx.coroutines.launch
import java.util.Locale

private const val VOICE_PERMISSION_REQUEST = 702

class VoiceChatActivity : AppCompatActivity() {
    private lateinit var repository: ChatRepository
    private lateinit var language: AssistantLanguage
    private lateinit var status: TextView
    private lateinit var languageButton: TextView
    private lateinit var pauseButton: ImageButton
    private lateinit var endButton: ImageButton
    private lateinit var closeButton: ImageButton
    private lateinit var waveViews: List<View>
    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var ttsReady = false
    private var listening = false
    private var paused = false
    private var waitingForAnswer = false
    private var ending = false
    private var speaking = false
    private var resumeSpeaking = false
    private var currentAnswer: String? = null
    private var speechOffset = 0
    private var speechChunkStart = 0
    private var speechChunkEnd = 0
    private var speechTurnId = 0
    private val handler = Handler(Looper.getMainLooper())

    private val restartListening = Runnable {
        if (!ending && !paused && !waitingForAnswer) startListening()
    }
    private val enableControls = Runnable {
        pauseButton.isEnabled = true
        endButton.isEnabled = true
        closeButton.isEnabled = true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_voice_chat)
        repository = ChatRepository(FfAssistant.context())
        language = repository.loadLanguage()
        status = findViewById(R.id.voiceStatus)
        languageButton = findViewById(R.id.voiceLanguage)
        updateLanguageLabel()
        pauseButton = findViewById(R.id.pauseVoice)
        endButton = findViewById(R.id.endVoice)
        closeButton = findViewById(R.id.closeVoiceChat)
        pauseButton.isEnabled = false
        endButton.isEnabled = false
        closeButton.isEnabled = false
        handler.postDelayed(enableControls, 1200)
        waveViews = listOf(
            findViewById(R.id.waveOne),
            findViewById(R.id.waveTwo),
            findViewById(R.id.waveThree),
            findViewById(R.id.waveFour),
            findViewById(R.id.waveFive)
        )

        closeButton.setOnClickListener { finishVoiceChat() }
        endButton.setOnClickListener { finishVoiceChat() }
        pauseButton.setOnClickListener { togglePause() }
        languageButton.setOnClickListener { showLanguagePicker() }

        textToSpeech = TextToSpeech(this) { result ->
            ttsReady = result == TextToSpeech.SUCCESS
            if (!ttsReady) {
                showUnavailable(getString(R.string.tts_unavailable))
                return@TextToSpeech
            }
            textToSpeech?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    runOnUiThread {
                        speaking = true
                        setStatus(R.string.voice_speaking)
                        setWaveActive(true)
                    }
                }

                override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        speechOffset = (speechChunkStart + start).coerceAtMost(speechChunkEnd)
                    }
                }

                override fun onDone(utteranceId: String?) {
                    runOnUiThread {
                        speaking = false
                        if (!ending && !paused) {
                            speechOffset = speechChunkEnd
                            speakNextChunk()
                        }
                    }
                }

                @Deprecated("Deprecated by Android")
                override fun onError(utteranceId: String?) {
                    runOnUiThread {
                        speaking = false
                        if (!ending && !paused) {
                            waitingForAnswer = false
                            currentAnswer = null
                            handler.post(restartListening)
                        }
                    }
                }
            })
            setTtsLanguage()
            requestMicrophoneAndStart()
        }
    }

    private fun requestMicrophoneAndStart() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), VOICE_PERMISSION_REQUEST)
        } else {
            initializeRecognizerAndListen()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != VOICE_PERMISSION_REQUEST) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            initializeRecognizerAndListen()
        } else {
            showUnavailable(getString(R.string.voice_permission_required))
        }
    }

    private fun setTtsLanguage(): Boolean {
        val selectedLocale = language.locale.takeIf { it.isNotEmpty() }
            ?.let(Locale::forLanguageTag) ?: Locale.getDefault()
        val result = textToSpeech?.setLanguage(selectedLocale) ?: TextToSpeech.LANG_NOT_SUPPORTED
        return result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED
    }

    private fun updateLanguageLabel() {
        languageButton.text = language.label
    }

    private fun showLanguagePicker() {
        if (waitingForAnswer || speaking) return
        speechRecognizer?.cancel()
        listening = false
        setWaveActive(false)
        LanguagePicker.show(
            this,
            language.code,
            onSelected = { selected ->
                language = selected
                repository.saveLanguage(language)
                updateLanguageLabel()
                if (!setTtsLanguage()) setStatus(R.string.tts_unavailable)
            },
            onDismiss = { restartRecognitionForSelectedLanguage() }
        )
    }

    private fun restartRecognitionForSelectedLanguage() {
        if (paused || ending) return
        handler.removeCallbacks(restartListening)
        speechRecognizer?.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null
        initializeRecognizerAndListen()
    }

    private fun initializeRecognizerAndListen() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showUnavailable(getString(R.string.voice_unavailable))
            return
        }
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    listening = true
                    setStatus(R.string.voice_listening)
                    setWaveActive(true)
                }

                override fun onBeginningOfSpeech() {
                    setWaveActive(true)
                }

                override fun onRmsChanged(rmsdB: Float) {
                    val scale = (1f + (rmsdB.coerceIn(0f, 10f) / 35f)).coerceAtMost(1.3f)
                    findViewById<View>(R.id.voiceOrb).scaleX = scale
                    findViewById<View>(R.id.voiceOrb).scaleY = scale
                }

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    listening = false
                    setWaveActive(false)
                    if (!waitingForAnswer && !paused) setStatus(R.string.voice_thinking)
                }

                override fun onError(error: Int) {
                    listening = false
                    setWaveActive(false)
                    if (ending || paused || waitingForAnswer) return
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        handler.postDelayed(restartListening, 500)
                    } else {
                        showUnavailable(getString(R.string.voice_unavailable))
                    }
                }

                override fun onResults(results: Bundle?) {
                    listening = false
                    val query = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (query.isBlank() || ending || paused) {
                        if (!ending && !paused) handler.postDelayed(restartListening, 350)
                        return
                    }
                    setStatus(R.string.voice_thinking)
                    sendVoiceTurn(query)
                }

                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
        }
        startListening()
    }

    private fun startListening() {
        if (ending || paused || waitingForAnswer) return
        val recognizer = speechRecognizer ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (language.locale.isNotEmpty()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, language.locale)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language.locale)
            }
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        runCatching { recognizer.startListening(intent) }
            .onFailure { showUnavailable(getString(R.string.voice_unavailable)) }
    }

    private fun sendVoiceTurn(query: String) {
        waitingForAnswer = true
        val requestSessionId = repository.sessionId
        repository.saveMessage(repository.userMessage(query), requestSessionId)
        lifecycleScope.launch {
            when (val result = repository.send(query, language, sessionId = requestSessionId)) {
                is AssistantResult.Success -> {
                    val response = result.value
                    repository.saveMessage(
                        repository.assistantMessage(response.answer, response.retrieved_count),
                        requestSessionId
                    )
                    lifecycleScope.launch { repository.updateAutomaticTitle(requestSessionId) }
                    val spokenLanguage = AssistantLanguage.fromCode(response.language)
                    val selectedLocale = spokenLanguage.locale.takeIf { it.isNotEmpty() }
                        ?.let(Locale::forLanguageTag) ?: Locale.getDefault()
                    val languageResult = textToSpeech?.setLanguage(selectedLocale)
                    if (!ttsReady || languageResult == TextToSpeech.LANG_MISSING_DATA ||
                        languageResult == TextToSpeech.LANG_NOT_SUPPORTED
                    ) {
                        waitingForAnswer = false
                        showUnavailable(getString(R.string.tts_unavailable))
                        return@launch
                    }
                    currentAnswer = response.answer
                    speechOffset = 0
                    speechTurnId++
                    if (paused) {
                        resumeSpeaking = true
                        setStatus(R.string.voice_paused)
                    } else {
                        speakNextChunk()
                    }
                }
                is AssistantResult.Failure -> {
                    repository.saveMessage(repository.assistantMessage(result.error.userMessage, 0), requestSessionId)
                    waitingForAnswer = false
                    status.text = result.error.userMessage
                    handler.postDelayed(restartListening, 1800)
                }
            }
        }
    }

    private fun togglePause() {
        if (ending) return
        paused = !paused
        if (paused) {
            resumeSpeaking = speaking || currentAnswer != null || waitingForAnswer
            handler.removeCallbacks(restartListening)
            speechRecognizer?.cancel()
            listening = false
            setWaveActive(false)
            setStatus(R.string.voice_paused)
            if (speaking) textToSpeech?.stop()
            speaking = false
            pauseButton.setImageResource(R.drawable.ic_voice_resume)
            pauseButton.contentDescription = getString(R.string.resume_voice)
        } else {
            pauseButton.setImageResource(R.drawable.ic_voice_pause)
            pauseButton.contentDescription = getString(R.string.pause_voice)
            val shouldResumeSpeech = resumeSpeaking
            resumeSpeaking = false
            if (shouldResumeSpeech && currentAnswer != null) {
                speakNextChunk()
            } else if (waitingForAnswer) {
                setStatus(R.string.voice_thinking)
            } else {
                waitingForAnswer = false
                startListening()
            }
        }
    }

    private fun speakNextChunk() {
        val answer = currentAnswer ?: return
        if (ending || paused) return
        if (speechOffset >= answer.length) {
            currentAnswer = null
            waitingForAnswer = false
            speaking = false
            setWaveActive(false)
            handler.postDelayed(restartListening, 350)
            return
        }

        speechChunkStart = speechOffset
        speechChunkEnd = findSpeechChunkEnd(answer, speechChunkStart)
        val chunk = answer.substring(speechChunkStart, speechChunkEnd).trim()
        val utteranceId = "voice-turn-$speechTurnId-$speechChunkStart"
        val result = textToSpeech?.speak(chunk, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            ?: TextToSpeech.ERROR
        if (result == TextToSpeech.ERROR) {
            currentAnswer = null
            waitingForAnswer = false
            speaking = false
            showUnavailable(getString(R.string.tts_unavailable))
        } else {
            setStatus(R.string.voice_speaking)
            setWaveActive(true)
        }
    }

    private fun findSpeechChunkEnd(text: String, start: Int): Int {
        val maxEnd = (start + 140).coerceAtMost(text.length)
        if (maxEnd == text.length) return maxEnd
        val sentenceEnd = text.lastIndexOfAny(charArrayOf('.', '!', '?', '\n'), maxEnd - 1)
        if (sentenceEnd >= start + 48) return sentenceEnd + 1
        val wordEnd = text.lastIndexOf(' ', maxEnd)
        return if (wordEnd > start) wordEnd else maxEnd
    }

    private fun showUnavailable(message: String) {
        status.text = message
        listening = false
        setWaveActive(false)
    }

    private fun setStatus(messageId: Int) {
        status.setText(messageId)
    }

    private fun setWaveActive(active: Boolean) {
        val targetAlpha = if (active) 1f else 0.62f
        waveViews.forEachIndexed { index, view ->
            view.animate().alpha(targetAlpha).setDuration(180).start()
            if (active) {
                val animation = ScaleAnimation(
                    1f, 1f, 0.55f, 1.25f,
                    Animation.RELATIVE_TO_SELF, 0.5f,
                    Animation.RELATIVE_TO_SELF, 0.5f
                ).apply {
                    duration = 500L + index * 90L
                    repeatMode = Animation.REVERSE
                    repeatCount = Animation.INFINITE
                    interpolator = AccelerateDecelerateInterpolator()
                }
                view.startAnimation(animation)
            } else {
                view.clearAnimation()
                view.scaleY = 1f
            }
        }
        findViewById<View>(R.id.voiceOrb).animate()
            .scaleX(if (active) 1.04f else 1f)
            .scaleY(if (active) 1.04f else 1f)
            .setDuration(220)
            .start()
    }

    private fun finishVoiceChat() {
        if (ending) return
        ending = true
        releaseVoiceServices()
        finish()
    }

    private fun releaseVoiceServices() {
        handler.removeCallbacksAndMessages(null)
        speechRecognizer?.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null
        textToSpeech?.stop()
        textToSpeech?.shutdown()
        textToSpeech = null
    }

    override fun onDestroy() {
        if (!ending) {
            ending = true
            releaseVoiceServices()
        }
        super.onDestroy()
    }
}
