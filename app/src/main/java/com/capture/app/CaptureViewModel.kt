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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

/**
 * All recording states Capture can be in.
 *
 * Using a sealed class means the UI can exhaustively handle every state in a
 * `when` expression – no "else" fall-through, no missed cases.
 */
sealed class RecordingState {
    /** Nothing happening yet (or the user reset after a session). */
    data object Idle : RecordingState()

    /** Microphone is live; audio is being captured and transcribed on the fly. */
    data object Recording : RecordingState()

    /**
     * User tapped Stop; the final audio chunk is being transcribed. For long
     * sessions this is brief because most chunks were already done live.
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
 * **Why chunked live transcription?**
 * Whisper transcribes a finished clip in one pass, so naively running it over a
 * 30-minute recording at Stop would mean a very long wait. Instead we slice the
 * incoming audio into windows (cut at brief silences where possible) and feed
 * each finished window to Whisper *while recording continues*. On a modern phone
 * `small.en` runs faster than real time, so transcription keeps pace with
 * speech: by the time the user taps Stop only the final window remains, and the
 * transcript has been growing live on screen the whole time.
 *
 * **Pipeline**
 * 1. Load the bundled GGML model (`assets/models/ggml-small.en.bin`) once.
 * 2. An [AudioRecord] captures 16 kHz mono PCM. A producer loop accumulates it
 *    and cuts a chunk when it hits a silence (after a minimum length) or a hard
 *    maximum length, sending each chunk to a [Channel].
 * 3. A single consumer coroutine transcribes chunks in order and appends the
 *    text to [liveTranscript].
 * 4. On Stop we flush the final chunk, drain the consumer, and finalise.
 *
 * **Offline & private**: no network permission, no accounts.
 */
class CaptureViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow<RecordingState>(RecordingState.Idle)
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    private val _elapsedSeconds = MutableStateFlow(0)
    val elapsedSeconds: StateFlow<Int> = _elapsedSeconds.asStateFlow()

    /** Transcript so far, updated live as chunks are transcribed during recording. */
    private val _liveTranscript = MutableStateFlow("")
    val liveTranscript: StateFlow<String> = _liveTranscript.asStateFlow()

    private var whisperContext: WhisperContext? = null
    private var timerJob: Job? = null

    private var audioRecord: AudioRecord? = null
    private var producerJob: Job? = null
    private var consumerJob: Job? = null
    private var chunkChannel: Channel<FloatArray>? = null

    /** Running transcript builder; only the consumer coroutine writes to it. */
    private val transcriptBuilder = StringBuilder()

    /** Signals the producer loop to finish and flush its pending chunk. */
    @Volatile
    private var stopRequested = false

    /** Set if the user taps Record before the model has finished loading. */
    private var startWhenModelReady = false

    /** Guards against kicking off a second model load while one is in flight. */
    private var isLoadingModel = false

    init {
        loadModel()
    }

    // ── Public API ──────────────────────────────────────────────────────────

    fun startRecording() {
        if (_state.value == RecordingState.Recording ||
            _state.value == RecordingState.Transcribing
        ) return

        _elapsedSeconds.value = 0
        _liveTranscript.value = ""
        transcriptBuilder.setLength(0)

        if (whisperContext == null) {
            startWhenModelReady = true
            _state.value = RecordingState.Transcribing
            if (!isLoadingModel) loadModel()
            return
        }

        beginRecording()
    }

    /**
     * Called when the user taps Stop. Stops audio capture, flushes the final
     * chunk, waits for the consumer to finish transcribing, then finalises.
     */
    fun stopRecording() {
        if (_state.value != RecordingState.Recording) return
        timerJob?.cancel()
        _state.value = RecordingState.Transcribing

        viewModelScope.launch {
            finishCaptureAndDrain()
            val text = transcriptBuilder.toString().trim()
            _state.value = RecordingState.Done(text.ifBlank { "No speech detected." })
        }
    }

    /** Resets to [RecordingState.Idle] so the user can record again. */
    fun reset() {
        timerJob?.cancel()
        viewModelScope.launch {
            finishCaptureAndDrain()
            transcriptBuilder.setLength(0)
            _liveTranscript.value = ""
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
            val bufferSize = maxOf(minBuffer, SAMPLE_RATE)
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

            val channel = Channel<FloatArray>(Channel.UNLIMITED)
            chunkChannel = channel
            stopRequested = false
            audioRecord = recorder
            recorder.startRecording()

            startConsumer(channel)
            startProducer(recorder, channel, bufferSize)

            _state.value = RecordingState.Recording
            startTimer()
        } catch (e: Exception) {
            _state.value = RecordingState.Error("Couldn't start microphone: ${e.message}")
        }
    }

    /** Reads mic audio, cuts it into chunks at silences, and sends them onward. */
    private fun startProducer(recorder: AudioRecord, channel: Channel<FloatArray>, bufferSize: Int) {
        producerJob = viewModelScope.launch(Dispatchers.IO) {
            val readBuffer = ShortArray(bufferSize)
            var chunk = ArrayList<Short>(SAMPLE_RATE * MAX_CHUNK_SECONDS)

            while (!stopRequested) {
                val read = recorder.read(readBuffer, 0, readBuffer.size)
                if (read <= 0) continue

                for (i in 0 until read) chunk.add(readBuffer[i])

                val seconds = chunk.size / SAMPLE_RATE
                val silent = isSilent(readBuffer, read)
                val shouldCut = seconds >= MAX_CHUNK_SECONDS ||
                    (seconds >= MIN_CHUNK_SECONDS && silent)

                if (shouldCut) {
                    channel.trySend(toFloats(chunk))
                    chunk = ArrayList(SAMPLE_RATE * MAX_CHUNK_SECONDS)
                }
            }

            // Flush whatever is left when recording stops.
            if (chunk.isNotEmpty()) channel.trySend(toFloats(chunk))
            channel.close()
        }
    }

    /** Transcribes chunks in order, appending each result to the live transcript. */
    private fun startConsumer(channel: Channel<FloatArray>) {
        consumerJob = viewModelScope.launch(Dispatchers.Default) {
            for (samples in channel) {
                val ctx = whisperContext ?: continue
                val text = try {
                    sanitize(ctx.transcribeData(samples, printTimestamp = false))
                } catch (_: Exception) {
                    ""
                }
                if (text.isNotEmpty()) {
                    if (transcriptBuilder.isNotEmpty()) transcriptBuilder.append(' ')
                    transcriptBuilder.append(text)
                    val snapshot = transcriptBuilder.toString()
                    withContext(Dispatchers.Main) { _liveTranscript.value = snapshot }
                }
            }
        }
    }

    /** Stops the recorder and waits for producer + consumer to fully drain. */
    private suspend fun finishCaptureAndDrain() {
        stopRequested = true
        audioRecord?.let { runCatching { it.stop() } }
        producerJob?.join()
        consumerJob?.join()
        audioRecord?.release()
        audioRecord = null
        producerJob = null
        consumerJob = null
        chunkChannel = null
    }

    /** Removes Whisper's non-speech annotations (e.g. "[BLANK_AUDIO]", "[MUSIC]",
     *  "(silence)") that it emits for quiet or non-verbal chunks. */
    private fun sanitize(raw: String): String =
        raw.replace(NON_SPEECH_TAG, " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    /** True if the read buffer is quiet enough to be treated as a pause. */
    private fun isSilent(buffer: ShortArray, length: Int): Boolean {
        var sum = 0.0
        for (i in 0 until length) {
            val v = buffer[i] / 32768.0
            sum += v * v
        }
        val rms = sqrt(sum / length)
        return rms < SILENCE_RMS_THRESHOLD
    }

    private fun toFloats(chunk: List<Short>): FloatArray {
        val out = FloatArray(chunk.size)
        for (i in chunk.indices) out[i] = chunk[i] / 32768.0f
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
        stopRequested = true
        timerJob?.cancel()
        producerJob?.cancel()
        consumerJob?.cancel()
        chunkChannel?.close()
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

        /** Don't cut a chunk shorter than this, even on silence. */
        const val MIN_CHUNK_SECONDS = 5

        /** Hard cap on chunk length; forces a cut even mid-speech. */
        const val MAX_CHUNK_SECONDS = 12

        /** RMS below this (normalised 0..1) counts as a pause for chunk cutting. */
        const val SILENCE_RMS_THRESHOLD = 0.012

        /** Whisper's bracketed/parenthesised non-speech annotations to strip out. */
        val NON_SPEECH_TAG = Regex("[\\[(][^\\])]*[\\])]")

        /** Bundled model in `app/src/main/assets`. `base.en` is faster (better for
         *  live chunked use); swap to `models/ggml-small.en.bin` for higher accuracy. */
        const val MODEL_ASSET = "models/ggml-base.en.bin"
    }
}
