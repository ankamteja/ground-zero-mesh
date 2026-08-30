package org.groundzero.mesh.app.sensors

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/**
 * Speaking instead of typing, in both directions.
 *
 * ### Why this exists at all
 *
 * A person under a slab does not type. Neither does a responder in gloves at three in the
 * morning holding a torch. Any part of this system that requires a keyboard is a part that
 * fails at exactly the moment it is needed, which is why the victim screen has one control
 * and no text field, and why the advisor can be asked out loud.
 *
 * ### Offline, or it does not count
 *
 * [RecognizerIntent.EXTRA_PREFER_OFFLINE] is set on every request. Android's default
 * recogniser will happily go to a server, and a system whose premise is that infrastructure
 * is gone must not have its input path quietly depend on one. Where an offline language pack
 * is not installed the recogniser returns `ERROR_NO_MATCH` or an unavailability error and
 * [listen] reports that honestly — the caller shows the failure rather than hanging on a
 * request that will never return.
 *
 * Text-to-speech has no such problem: Android's engine is on-device and has been for years.
 *
 * **Not verified on hardware.** No Android device in this environment; see `TODO.md`.
 */
class VoiceBridge(context: Context) {

    private val appContext = context.applicationContext

    @Volatile private var recognizer: SpeechRecognizer? = null
    @Volatile private var speaker: TextToSpeech? = null
    @Volatile private var speakerReady = false

    /** True when this device has a recogniser at all. Some do not. */
    fun canListen(): Boolean = SpeechRecognizer.isRecognitionAvailable(appContext)

    /**
     * Listen once and report what was heard.
     *
     * Must be called from the main thread — [SpeechRecognizer] enforces that itself, and
     * failing it produces a crash inside the platform rather than a clear error here.
     *
     * @param onResult the recognised text, or null with a reason in [onError].
     */
    fun listen(onResult: (String) -> Unit, onError: (String) -> Unit) {
        if (!canListen()) {
            onError("this device has no speech recogniser")
            return
        }
        stopListening()

        val instance = SpeechRecognizer.createSpeechRecognizer(appContext)
        recognizer = instance

        instance.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val heard = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                stopListening()
                if (heard.isNullOrEmpty()) onError("nothing was recognised") else onResult(heard)
            }

            override fun onError(error: Int) {
                stopListening()
                onError(describe(error))
            }

            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }

        runCatching { instance.startListening(intent) }.onFailure {
            stopListening()
            onError(it.message ?: "the recogniser refused to start")
        }
    }

    fun stopListening() {
        val instance = recognizer
        recognizer = null
        runCatching { instance?.cancel() }
        runCatching { instance?.destroy() }
    }

    /**
     * Read text aloud.
     *
     * Queued rather than flushed when [interrupt] is false, so a second advisory does not cut
     * off the first mid-sentence — a responder who hears half of one instruction and half of
     * the next has been actively misinformed.
     */
    fun speak(text: String, interrupt: Boolean = true) {
        if (text.isBlank()) return
        val existing = speaker
        if (existing != null && speakerReady) {
            existing.speak(text, if (interrupt) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, UTTERANCE_ID)
            return
        }
        // First use: the engine takes a moment to initialise, so the text is spoken from the
        // init callback rather than dropped.
        speaker = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                speakerReady = true
                speaker?.language = Locale.getDefault()
                speaker?.speak(text, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_ID)
            } else {
                Log.w(TAG, "no text-to-speech engine on this device — advisories stay on screen only")
            }
        }
    }

    fun stopSpeaking() {
        runCatching { speaker?.stop() }
    }

    fun shutdown() {
        stopListening()
        runCatching { speaker?.stop() }
        runCatching { speaker?.shutdown() }
        speaker = null
        speakerReady = false
    }

    /**
     * Platform error codes as sentences.
     *
     * [SpeechRecognizer.ERROR_NO_MATCH] on an offline request usually means the language pack
     * is not installed rather than that nothing was said, and saying so is the difference
     * between a user tapping again forever and one who installs the pack.
     */
    private fun describe(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "the microphone could not be read"
        SpeechRecognizer.ERROR_CLIENT -> "the recogniser failed to start"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "microphone permission is not granted"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "the recogniser wanted a network — install an offline language pack"
        SpeechRecognizer.ERROR_NO_MATCH ->
            "nothing recognised — if this repeats offline, the offline language pack is missing"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "the recogniser is already listening"
        SpeechRecognizer.ERROR_SERVER -> "the recognition service failed"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no speech was heard"
        else -> "speech recognition failed ($error)"
    }

    companion object {
        private const val TAG = "VoiceBridge"
        private const val UTTERANCE_ID = "mesh-advisory"
    }
}
