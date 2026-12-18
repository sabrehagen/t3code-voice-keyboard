package com.t3code.voicekeyboard.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import kotlin.math.log10
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Captures 16 kHz mono signed 16-bit little-endian PCM directly from Android's microphone
 * using `VOICE_RECOGNITION` audio source (matching T3Code's `LiveVoiceRecorder.kt`).
 *
 * Delivers real-time ~100 ms chunks (3,200 bytes) to [onChunk] for live WebSocket streaming
 * AND retains the full PCM16 buffer so batch uploads, fallback from streaming, or user retry
 * all work seamlessly without re-recording.
 */
class PcmAudioRecorder {
    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val BYTES_PER_SECOND = SAMPLE_RATE_HZ * 2 // 32,000 B/s
        private const val CHUNK_BYTES = 1_600 // 50 ms of 16 kHz mono PCM16 for snappy voice metering
        private const val MAX_RECORDING_BYTES = BYTES_PER_SECOND * 60 * 15 // 15 minutes cap
    }

    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var captureJob: Job? = null
    @Volatile private var stopping = false
    @Volatile private var cancelled = false

    private val bufferLock = Any()
    private val captured = ByteArrayOutputStream(BYTES_PER_SECOND * 10)

    @Volatile var isRecording: Boolean = false
        private set

    @Volatile var durationMillis: Long = 0L
        private set

    @Volatile var meteringDb: Double = -160.0
        private set

    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        onChunk: (pcm16Chunk: ByteArray, meteringDb: Double, durationMs: Long) -> Unit,
        onFinished: (Result<ByteArray>) -> Unit,
    ) {
        check(!isRecording) { "Already recording." }
        stopping = false
        cancelled = false
        durationMillis = 0L
        meteringDb = -160.0
        synchronized(bufferLock) { captured.reset() }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            onFinished(Result.failure(IllegalStateException("Microphone audio format is not supported.")))
            return
        }
        val bufferSize = maxOf(BYTES_PER_SECOND, minBuf * 2)

        val recorder = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .build()
        } catch (err: Throwable) {
            onFinished(Result.failure(IllegalStateException("Could not initialize microphone: ${err.message}", err)))
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            onFinished(Result.failure(IllegalStateException("Microphone could not be prepared.")))
            return
        }

        audioRecord = recorder
        isRecording = true

        captureJob = scope.launch(Dispatchers.IO) {
            val result = runCatching {
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    error("Microphone failed to start recording.")
                }

                val chunk = ByteArray(CHUNK_BYTES)
                var totalBytes = 0L
                while (isActive && !cancelled) {
                    val readMode = if (stopping) AudioRecord.READ_NON_BLOCKING else AudioRecord.READ_BLOCKING
                    val read = recorder.read(chunk, 0, chunk.size, readMode)
                    if (read < 0) {
                        error("Microphone read error ($read).")
                    }
                    if (read == 0) {
                        if (stopping) break
                        continue
                    }
                    val validBytes = read - (read % 2)
                    if (validBytes <= 0) continue

                    val copy = chunk.copyOf(validBytes)
                    synchronized(bufferLock) {
                        if (captured.size() + validBytes <= MAX_RECORDING_BYTES) {
                            captured.write(copy)
                        } else {
                            stopping = true
                        }
                    }
                    totalBytes += validBytes
                    val duration = (totalBytes * 1000L) / BYTES_PER_SECOND
                    val db = computeRmsDb(copy)
                    durationMillis = duration
                    meteringDb = db
                    onChunk(copy, db, duration)

                    if (stopping && validBytes < chunk.size) {
                        break
                    }
                }

                if (cancelled) {
                    throw CancellationException("Recording cancelled.")
                }

                synchronized(bufferLock) { captured.toByteArray() }
            }

            releaseRecorder(recorder)
            isRecording = false
            onFinished(result)
        }
    }

    /** Stops recording gracefully so any remaining buffered audio drains and [onFinished] fires. */
    fun stop() {
        stopping = true
        runCatching {
            audioRecord?.let { rec ->
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            }
        }
    }

    /** Immediately cancels recording and discards captured audio. */
    fun cancel() {
        cancelled = true
        stopping = true
        runCatching {
            audioRecord?.let { rec ->
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            }
        }
        captureJob?.cancel()
        captureJob = null
        isRecording = false
    }

    private fun releaseRecorder(recorder: AudioRecord) {
        runCatching {
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                recorder.stop()
            }
        }
        runCatching { recorder.release() }
        if (audioRecord === recorder) {
            audioRecord = null
        }
    }

    private fun computeRmsDb(pcm16Le: ByteArray): Double {
        var sumSquares = 0.0
        var count = 0
        var i = 0
        while (i + 1 < pcm16Le.size) {
            val sample = ((pcm16Le[i].toInt() and 0xFF) or (pcm16Le[i + 1].toInt() shl 8)).toShort()
            val normalized = sample / 32768.0
            sumSquares += normalized * normalized
            count++
            i += 2
        }
        if (count == 0 || sumSquares <= 0.0) return -160.0
        val rms = sqrt(sumSquares / count)
        return 20.0 * log10(rms)
    }
}
