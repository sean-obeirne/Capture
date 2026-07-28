package com.capture.app

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * All recording states Capture can be in.
 *
 * Using a sealed class means the UI can exhaustively handle every state in a
 * `when` expression – no "else" fall-through, no missed cases.
 */
sealed class RecordingState {
    /** Nothing happening yet (or the user reset after a session). */
    data object Idle : RecordingState()

    /** Microphone is live; speech recognizer is listening. */
    data object Recording : RecordingState()

    /**
     * User tapped Stop; we're waiting for the recognition engine to deliver its
     * final result. Shows a brief spinner in the UI.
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
 * **Why AndroidViewModel?**
 * We need the application [Context] to create a [SpeechRecognizer]. [AndroidViewModel]
 * gives us that without leaking an Activity reference.
 *
 * **How transcription works (no cloud, no login)**
 * Android's built-in [SpeechRecognizer] delegates to the device's ASR engine
 * (usually Google's on-device model). Setting [RecognizerIntent.EXTRA_PREFER_OFFLINE]
 * to `true` asks the engine to avoid the network. Partial results arrive while
 * the user is still speaking; the final result is delivered when recognition ends.
 *
 * **Important thread constraint**
 * [SpeechRecognizer] must be created and used on the **main thread**. Because
 * [viewModelScope] defaults to `Dispatchers.Main.immediate`, every coroutine
 * launched here already satisfies that requirement.
 */
class CaptureViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow<RecordingState>(RecordingState.Idle)
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    private val _elapsedSeconds = MutableStateFlow(0)
    val elapsedSeconds: StateFlow<Int> = _elapsedSeconds.asStateFlow()

    private var speechRecognizer: SpeechRecognizer? = null
    private var timerJob: Job? = null

    /** Accumulates partial recognition text while recording is in progress. */
    private var partialText = ""

    // ── Public API ──────────────────────────────────────────────────────────

    /**
     * Called when the user taps the Record button from [RecordingState.Idle].
     * Resets transient state then starts both the timer and the speech recognizer.
     */
    fun startRecording() {
        if (_state.value != RecordingState.Idle) return
        partialText = ""
        _elapsedSeconds.value = 0
        _state.value = RecordingState.Recording
        startTimer()
        startSpeechRecognizer()
    }

    /**
     * Called when the user taps the Stop button from [RecordingState.Recording].
     * Stops the timer and tells the recognizer to finalise its current segment.
     * The state advances to [RecordingState.Transcribing] and will move to
     * [RecordingState.Done] once [RecognitionListener.onResults] fires.
     */
    fun stopRecording() {
        if (_state.value != RecordingState.Recording) return
        timerJob?.cancel()
        _state.value = RecordingState.Transcribing
        speechRecognizer?.stopListening()
    }

    /**
     * Resets to [RecordingState.Idle] so the user can record again.
     * Cleans up any leftover recognizer or timer state.
     */
    fun reset() {
        timerJob?.cancel()
        speechRecognizer?.cancel()
        partialText = ""
        _elapsedSeconds.value = 0
        _state.value = RecordingState.Idle
    }

    // ── Internal helpers ────────────────────────────────────────────────────

    private fun startTimer() {
        timerJob = viewModelScope.launch {
            while (true) {
                delay(1_000)
                _elapsedSeconds.value++
            }
        }
    }

    private fun startSpeechRecognizer() {
        val context = getApplication<Application>()
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(captureListener)
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Extend silence thresholds so long pauses mid-sentence don't cut off recording.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 60_000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 60_000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 0L)
        }
        speechRecognizer?.startListening(intent)
    }

    private val captureListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onPartialResults(partialResults: Bundle?) {
            // Update our local copy of partial text; the UI reads it from state on Done.
            partialText = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull() ?: partialText
        }

        override fun onResults(results: Bundle?) {
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: partialText.takeIf { it.isNotBlank() }
                ?: "No speech detected."
            timerJob?.cancel()
            _state.value = RecordingState.Done(text)
        }

        override fun onError(error: Int) {
            val message = when (error) {
                SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
                SpeechRecognizer.ERROR_CLIENT -> "Client error – try again"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required"
                SpeechRecognizer.ERROR_NETWORK -> "Network error"
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network timeout"
                SpeechRecognizer.ERROR_NO_MATCH -> "No speech match found"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer is busy"
                SpeechRecognizer.ERROR_SERVER -> "Server error"
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected"
                else -> "Unknown error ($error)"
            }
            timerJob?.cancel()
            // If the user already tapped Stop we have partial text – show it.
            if (_state.value == RecordingState.Transcribing && partialText.isNotBlank()) {
                _state.value = RecordingState.Done(partialText)
            } else {
                _state.value = RecordingState.Error(message)
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        timerJob?.cancel()
        speechRecognizer?.destroy()
    }
}
