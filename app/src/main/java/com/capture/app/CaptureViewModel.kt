package com.capture.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService

/**
 * All recording states Capture can be in.
 *
 * Using a sealed class means the UI can exhaustively handle every state in a
 * `when` expression – no "else" fall-through, no missed cases.
 */
sealed class RecordingState {
    /** Nothing happening yet (or the user reset after a session). */
    data object Idle : RecordingState()

    /** Microphone is live; Vosk is transcribing continuously. */
    data object Recording : RecordingState()

    /**
     * User tapped Stop; we're waiting for Vosk to deliver its final result.
     * Shows a brief spinner in the UI.
     */
    data object Transcribing : RecordingState()

    /** Recognition complete – [transcript] holds the recognised text. */
    data class Done(val transcript: String) : RecordingState()

    /** Something went wrong; [message] describes the problem. */
    data class Error(val message: String) : RecordingState()
}

/**
 * [CaptureViewModel] owns all recording logic so the UI stays stateless.
 *
 * **Why Vosk instead of Android's SpeechRecognizer?**
 * Android's built-in [android.speech.SpeechRecognizer] is designed for short,
 * single-utterance commands. It auto-ends on silence, plays a system tone on
 * every restart, and drops audio between restarts – useless for continuous
 * dictation. Vosk is an offline streaming recogniser: it reads the microphone
 * continuously and emits results as you speak, with no beeps and no cloud.
 *
 * **How it works**
 * 1. On startup we unpack the bundled model from `assets/model-en-us` into the
 *    app's private storage (one-time copy) and load it into a [Model].
 * 2. [SpeechService] owns an `AudioRecord` at 16 kHz and streams frames into a
 *    [Recognizer]. As Vosk finalises each chunk it calls [onResult]; live
 *    guesses arrive via [onPartialResult]; the last chunk arrives via
 *    [onFinalResult] after [SpeechService.stop].
 * 3. We stitch every finalised chunk into [accumulatedText] so a long, pause-
 *    filled session comes out as one continuous transcript.
 *
 * **Offline & private**: no network permission, no accounts. The model lives in
 * the APK.
 */
class CaptureViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow<RecordingState>(RecordingState.Idle)
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    private val _elapsedSeconds = MutableStateFlow(0)
    val elapsedSeconds: StateFlow<Int> = _elapsedSeconds.asStateFlow()

    private var model: Model? = null
    private var speechService: SpeechService? = null
    private var timerJob: Job? = null

    /** Text finalised from previous chunks in the current recording session. */
    private var accumulatedText = ""

    /** Set if the user taps Record before the model has finished loading. */
    private var startWhenModelReady = false

    /** Guards against kicking off a second model unpack while one is in flight. */
    private var isLoadingModel = false

    init {
        loadModel()
    }

    // ── Public API ──────────────────────────────────────────────────────────

    /**
     * Called when the user taps the Record button from an idle-ish state.
     * If the model is still loading we remember the intent and start as soon as
     * it is ready; otherwise we begin listening immediately.
     */
    fun startRecording() {
        if (_state.value == RecordingState.Recording ||
            _state.value == RecordingState.Transcribing
        ) return

        accumulatedText = ""
        _elapsedSeconds.value = 0

        val loadedModel = model
        if (loadedModel == null) {
            // Model not ready yet – show a spinner and start automatically once it is.
            // If a previous load failed (or hasn't started), kick one off now so we
            // don't sit spinning forever.
            startWhenModelReady = true
            _state.value = RecordingState.Transcribing
            if (!isLoadingModel) loadModel()
            return
        }

        beginListening(loadedModel)
    }

    /**
     * Called when the user taps Stop while recording. Advances to
     * [RecordingState.Transcribing]; Vosk then delivers the final chunk via
     * [onFinalResult], which moves us to [RecordingState.Done].
     */
    fun stopRecording() {
        if (_state.value != RecordingState.Recording) return
        timerJob?.cancel()
        _state.value = RecordingState.Transcribing
        // stop() flushes the recogniser and triggers onFinalResult.
        speechService?.stop()
    }

    /** Resets to [RecordingState.Idle] so the user can record again. */
    fun reset() {
        timerJob?.cancel()
        speechService?.cancel()
        accumulatedText = ""
        startWhenModelReady = false
        _elapsedSeconds.value = 0
        _state.value = RecordingState.Idle
    }

    // ── Internal helpers ────────────────────────────────────────────────────

    private fun loadModel() {
        isLoadingModel = true
        StorageService.unpack(
            getApplication(),
            "model-en-us",
            "vosk-model",
            { unpacked ->
                isLoadingModel = false
                model = unpacked
                // If the user tapped Record while we were loading, start now.
                if (startWhenModelReady) {
                    startWhenModelReady = false
                    beginListening(unpacked)
                }
            },
            { exception ->
                isLoadingModel = false
                startWhenModelReady = false
                _state.value = RecordingState.Error(
                    "Couldn't load speech model: ${exception.message}"
                )
            },
        )
    }

    private fun beginListening(model: Model) {
        try {
            val recognizer = Recognizer(model, SAMPLE_RATE)
            val service = SpeechService(recognizer, SAMPLE_RATE)
            speechService = service
            service.startListening(recognitionListener)
            _state.value = RecordingState.Recording
            startTimer()
        } catch (e: Exception) {
            _state.value = RecordingState.Error("Couldn't start microphone: ${e.message}")
        }
    }

    private fun startTimer() {
        timerJob = viewModelScope.launch {
            while (true) {
                delay(1_000)
                _elapsedSeconds.value++
            }
        }
    }

    /** Joins committed text with [current], ignoring blank pieces. */
    private fun combined(current: String): String =
        listOf(accumulatedText, current).filter { it.isNotBlank() }.joinToString(" ").trim()

    /** Extracts the value of a JSON string field from a Vosk hypothesis. */
    private fun parseField(json: String?, field: String): String =
        try {
            if (json.isNullOrBlank()) "" else JSONObject(json).optString(field, "")
        } catch (_: Exception) {
            ""
        }

    private val recognitionListener = object : RecognitionListener {
        // A chunk was finalised (Vosk detected an internal pause). Bank it.
        override fun onResult(hypothesis: String?) {
            val text = parseField(hypothesis, "text")
            if (text.isNotBlank()) accumulatedText = combined(text)
        }

        // The full session's final chunk after stop(). Finish up.
        override fun onFinalResult(hypothesis: String?) {
            val text = parseField(hypothesis, "text")
            val finalText = combined(text).ifBlank { "No speech detected." }
            accumulatedText = ""
            timerJob?.cancel()
            speechService?.shutdown()
            speechService = null
            _state.value = RecordingState.Done(finalText)
        }

        // Live partial guesses – not shown in the UI, but available if needed later.
        override fun onPartialResult(hypothesis: String?) = Unit

        override fun onError(exception: Exception?) {
            timerJob?.cancel()
            speechService?.shutdown()
            speechService = null
            val kept = combined("")
            _state.value = if (kept.isNotBlank()) {
                accumulatedText = ""
                RecordingState.Done(kept)
            } else {
                RecordingState.Error("Recognition error: ${exception?.message ?: "unknown"}")
            }
        }

        override fun onTimeout() {
            // Treat as a stop request; finalise whatever we have.
            stopRecording()
        }
    }

    override fun onCleared() {
        super.onCleared()
        timerJob?.cancel()
        speechService?.shutdown()
        speechService = null
        model?.close()
        model = null
    }

    private companion object {
        /** Vosk small English model expects 16 kHz mono audio. */
        const val SAMPLE_RATE = 16_000.0f
    }
}
