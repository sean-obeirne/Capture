package com.capture.app

import android.annotation.SuppressLint
import android.app.Application
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.whispercpp.whisper.WhisperContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * All recording states Capture can be in.
 *
 * Using a sealed class means the UI can exhaustively handle every state in a
 * `when` expression – no "else" fall-through, no missed cases.
 */
sealed class RecordingState {
    /** Nothing happening yet (or the user reset after a session). */
    data object Idle : RecordingState()

    /** Microphone is live; raw audio is being captured. */
    data object Recording : RecordingState()

    /**
     * User tapped Stop (or the model is still loading). While recording is
     * finished, Whisper is now doing the real transcription work – this is a
     * genuine processing step, not a fake pause. Shows a spinner in the UI.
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
 * **Why Whisper (whisper.cpp) instead of Vosk / SpeechRecognizer?**
 * Whisper is a far more accurate on-device model and – unlike Vosk small – it
 * adds punctuation and capitalisation, so the output reads like real writing.
 * The trade-off is that Whisper is **not** a live/streaming recogniser: it
 * transcribes a finished audio clip in one pass. That suits Capture perfectly
 * ("tap, speak, tap, read"): we record raw microphone audio while the user
 * speaks, then run Whisper once when they stop.
 *
 * **Pipeline**
 * 1. On startup we load the bundled GGML model (`assets/models/ggml-small.en.bin`)
 *    into a native [WhisperContext] on a background thread.
 * 2. While recording, an [AudioRecord] captures 16 kHz mono PCM into memory.
 * 3. On stop we convert the PCM to normalised floats and hand it to Whisper,
 *    which returns the transcript.
 *
 * **Offline & private**: no network permission, no accounts. The model lives in
 * the APK and inference runs entirely on-device.
 */
class CaptureViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow<RecordingState>(RecordingState.Idle)
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    private val _elapsedSeconds = MutableStateFlow(0)
    val elapsedSeconds: StateFlow<Int> = _elapsedSeconds.asStateFlow()

    private var whisperContext: WhisperContext? = null
    private var timerJob: Job? = null

    private var audioRecord: AudioRecord? = null
    private var recordJob: Job? = null

    /** Captured PCM chunks for the current session (16-bit mono samples). */
    private val recordedChunks = mutableListOf<ShortArray>()

    /** Set if the user taps Record before the model has finished loading. */
    private var startWhenModelReady = false

    /** Guards against kicking off a second model load while one is in flight. */
    private var isLoadingModel = false

    init {
        loadModel()
    }

    // ── Public API ──────────────────────────────────────────────────────────

    /**
     * Called when the user taps the Record button from an idle-ish state.
     * If the model is still loading we show a spinner and start automatically
     * once it is ready; otherwise we begin capturing audio immediately.
     */
    fun startRecording() {
        if (_state.value == RecordingState.Recording ||
            _state.value == RecordingState.Transcribing
        ) return

        _elapsedSeconds.value = 0

        if (whisperContext == null) {
            startWhenModelReady = true
            _state.value = RecordingState.Transcribing
            if (!isLoadingModel) loadModel()
            return
        }

        beginRecording()
    }

    /**
     * Called when the user taps Stop while recording. Stops audio capture,
     * shows the transcribing spinner, then runs Whisper over the captured audio.
     */
    fun stopRecording() {
        if (_state.value != RecordingState.Recording) return
        timerJob?.cancel()
        _state.value = RecordingState.Transcribing
        transcribeCapturedAudio()
    }

    /** Resets to [RecordingState.Idle] so the user can record again. */
    fun reset() {
        timerJob?.cancel()
        viewModelScope.launch {
            stopAudioCapture()
            recordedChunks.clear()
            startWhenModelReady = false
            _elapsedSeconds.value = 0
            _state.value = RecordingState.Idle
        }
    }

    // ── Internal helpers ────────────────────────────────────────────────────

    private fun loadModel() {
        isLoadingModel = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val ctx = WhisperContext.createContextFromAsset(
                    getApplication<Application>().assets,
                    MODEL_ASSET,
                )
                withContext(Dispatchers.Main) {
                    whisperContext = ctx
                    isLoadingModel = false
                    if (startWhenModelReady) {
                        startWhenModelReady = false
                        beginRecording()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    isLoadingModel = false
                    startWhenModelReady = false
                    _state.value = RecordingState.Error(
                        "Couldn't load speech model: ${e.message}"
                    )
                }
            }
        }
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked in the UI before this runs.
    private fun beginRecording() {
        try {
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufferSize = maxOf(minBuffer, SAMPLE_RATE) // ~0.5s of headroom
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                _state.value = RecordingState.Error("Couldn't start microphone")
                return
            }

            recordedChunks.clear()
            audioRecord = recorder
            recorder.startRecording()

            recordJob = viewModelScope.launch(Dispatchers.IO) {
                val buffer = ShortArray(bufferSize)
                while (isActive) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) recordedChunks.add(buffer.copyOf(read))
                }
            }

            _state.value = RecordingState.Recording
            startTimer()
        } catch (e: Exception) {
            _state.value = RecordingState.Error("Couldn't start microphone: ${e.message}")
        }
    }

    /** Stops and releases the recorder and its read loop. */
    private suspend fun stopAudioCapture() {
        recordJob?.cancelAndJoin()
        recordJob = null
        audioRecord?.let { recorder ->
            runCatching {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            }
            recorder.release()
        }
        audioRecord = null
    }

    private fun transcribeCapturedAudio() {
        viewModelScope.launch {
            stopAudioCapture()
            val samples = flattenToFloats(recordedChunks)
            recordedChunks.clear()

            val context = whisperContext
            if (context == null) {
                _state.value = RecordingState.Error("Speech model not loaded")
                return@launch
            }
            if (samples.isEmpty()) {
                _state.value = RecordingState.Done("No speech detected.")
                return@launch
            }

            val transcript = try {
                context.transcribeData(samples, printTimestamp = false).trim()
            } catch (e: Exception) {
                _state.value = RecordingState.Error("Transcription failed: ${e.message}")
                return@launch
            }

            _state.value = RecordingState.Done(
                transcript.ifBlank { "No speech detected." }
            )
        }
    }

    /** Converts captured 16-bit PCM chunks into a single normalised float array. */
    private fun flattenToFloats(chunks: List<ShortArray>): FloatArray {
        val total = chunks.sumOf { it.size }
        val out = FloatArray(total)
        var i = 0
        for (chunk in chunks) {
            for (sample in chunk) {
                out[i++] = sample / 32768.0f
            }
        }
        return out
    }

    private fun startTimer() {
        timerJob = viewModelScope.launch {
            while (true) {
                delay(1_000)
                _elapsedSeconds.value++
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        timerJob?.cancel()
        recordJob?.cancel()
        audioRecord?.release()
        audioRecord = null
        val ctx = whisperContext
        whisperContext = null
        if (ctx != null) {
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch { ctx.release() }
        }
    }

    private companion object {
        /** Whisper models expect 16 kHz mono audio. */
        const val SAMPLE_RATE = 16_000

        /** Bundled model in `app/src/main/assets`. */
        const val MODEL_ASSET = "models/ggml-small.en.bin"
    }
}
