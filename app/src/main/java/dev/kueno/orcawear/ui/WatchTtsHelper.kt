package dev.kueno.orcawear.ui

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import dev.kueno.orcawear.model.VoiceLanguage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * Lazy wrapper around Android's built-in [TextToSpeech] for tap-to-read on bot
 * bubbles. The engine is only created when the user first taps a bubble, so
 * there is zero cold-start / memory overhead when TTS is never used.
 *
 * All methods are safe to call from the main thread; state is exposed via
 * [speakingMessageId] so the UI can highlight the bubble being read.
 */
class WatchTtsHelper(context: Context) {

    private val appContext = context.applicationContext

    private var tts: TextToSpeech? = null
    private var engineReady = false

    /** Speak request queued while the engine is still binding. */
    private var pendingRequest: PendingSpeak? = null

    private val _speakingMessageId = MutableStateFlow<String?>(null)
    val speakingMessageId: StateFlow<String?> = _speakingMessageId

    private data class PendingSpeak(
        val messageId: String,
        val text: String,
        val language: VoiceLanguage
    )

    private val utteranceListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            clearIfMatches(utteranceId)
        }

        override fun onError(utteranceId: String?) {
            clearIfMatches(utteranceId)
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            clearIfMatches(utteranceId)
        }

        private fun clearIfMatches(utteranceId: String?) {
            if (utteranceId != null && _speakingMessageId.value == utteranceId) {
                _speakingMessageId.value = null
            }
        }
    }

    /**
     * Toggles reading of a bot message. Tapping the message that is currently
     * being read stops playback immediately; otherwise the markdown is stripped
     * and the text is spoken (interrupting anything already playing).
     */
    @Synchronized
    fun toggleSpeak(messageId: String, rawText: String, language: VoiceLanguage) {
        if (_speakingMessageId.value == messageId) {
            stop()
            return
        }
        val spokenText = stripMarkdownForSpeech(rawText).trim()
        if (spokenText.isEmpty()) return

        val engine = tts
        if (engine == null) {
            // First tap ever: bind the engine lazily and queue the request.
            pendingRequest = PendingSpeak(messageId, spokenText, language)
            _speakingMessageId.value = messageId
            tts = TextToSpeech(appContext) { status -> onEngineReady(status) }
            return
        }
        if (!engineReady) {
            pendingRequest = PendingSpeak(messageId, spokenText, language)
            _speakingMessageId.value = messageId
            return
        }
        speakNow(engine, messageId, spokenText, language)
    }

    /** Stops playback (if any) and clears the speaking indicator. */
    @Synchronized
    fun stop() {
        pendingRequest = null
        tts?.stop()
        _speakingMessageId.value = null
    }

    /** Releases the engine entirely. Call from Activity.onDestroy(). */
    @Synchronized
    fun shutdown() {
        pendingRequest = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        engineReady = false
        _speakingMessageId.value = null
    }

    @Synchronized
    private fun onEngineReady(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            tts?.shutdown()
            tts = null
            engineReady = false
            pendingRequest = null
            _speakingMessageId.value = null
            return
        }
        engineReady = true
        tts?.setOnUtteranceProgressListener(utteranceListener)
        val pending = pendingRequest
        pendingRequest = null
        val engine = tts
        if (pending != null && engine != null) {
            speakNow(engine, pending.messageId, pending.text, pending.language)
        }
    }

    private fun speakNow(
        engine: TextToSpeech,
        messageId: String,
        text: String,
        language: VoiceLanguage
    ) {
        applyLocale(engine, language)
        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, messageId)
        if (result == TextToSpeech.ERROR) {
            if (_speakingMessageId.value == messageId) {
                _speakingMessageId.value = null
            }
        } else {
            _speakingMessageId.value = messageId
        }
    }

    /**
     * Applies the requested voice language, falling back to the system default
     * locale (and finally to whatever the engine already has) when the requested
     * locale's data is unavailable.
     */
    private fun applyLocale(engine: TextToSpeech, language: VoiceLanguage) {
        val target = when (language) {
            VoiceLanguage.ID -> Locale.forLanguageTag("id-ID")
            VoiceLanguage.EN -> Locale.US
            VoiceLanguage.AUTO -> Locale.getDefault()
        }
        if (engine.isLanguageAvailable(target) >= TextToSpeech.LANG_AVAILABLE) {
            engine.language = target
            return
        }
        val fallback = Locale.getDefault()
        if (fallback != target &&
            engine.isLanguageAvailable(fallback) >= TextToSpeech.LANG_AVAILABLE
        ) {
            engine.language = fallback
        }
    }
}
