package com.t3code.voicekeyboard.protocol

import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString

/**
 * Live WebSocket speech transcription session matching T3Code's
 * `packages/client-runtime/src/voice-input/stream.ts` and `apps/server/src/speech/stream.ts`.
 *
 * Protocol:
 * 1. Connect to `ws(s)://<host>/ws/voice?wsTicket=<ticket>`
 * 2. Client sends JSON: `{"type":"start","options":...,"audioEncoding":"pcm16","partialText":true}`
 * 3. Server replies JSON: `{"type":"ready"}`
 * 4. Client sends binary PCM chunks (<= 64,000 bytes each), keeping at most 2 frames in flight
 * 5. Server replies JSON for each frame: `{"type":"update","revision":N,"text":{"committed":"...","tentative":"..."}}`
 * 6. Client sends JSON: `{"type":"finish"}` once all audio is sent
 * 7. Server replies JSON: `{"type":"finished","text":"..."}` and closes with code 1000
 */
class T3SpeechStreamSession(
    private val httpClient: OkHttpClient,
    private val wsUrl: String,
    private val options: SpeechTranscriptionOptions,
    private val audioEncoding: String = "pcm16", // "pcm16" or "float32"
    private val partialText: Boolean = true,
    private val onPartialText: (SpeechStreamText) -> Unit = {},
    private val onError: (Throwable) -> Unit = {},
    private val responseTimeoutMs: Long = 120_000L,
) {
    private val lock = Any()
    private val pendingChunks = ArrayDeque<ByteArray>()
    private var pendingBytes = 0
    private val inFlight = ArrayDeque<Int>()
    private var isReady = false
    private var finishing = false
    private var finishSent = false
    private var closed = false
    private var lastRevision = -1
    private var socket: WebSocket? = null
    private var timeoutFuture: ScheduledFuture<*>? = null

    private val finalResult = CompletableDeferred<String>()

    fun connect() {
        val request = Request.Builder().url(wsUrl).build()
        synchronized(lock) {
            if (closed) return
            armTimeoutLocked()
            socket = httpClient.newWebSocket(request, listener)
        }
    }

    /** Feeds 16 kHz mono signed 16-bit little-endian PCM bytes into the live stream. */
    fun feedPcm16(pcm16Le: ByteArray) {
        if (pcm16Le.isEmpty()) return
        val wireBytes = if (audioEncoding == "pcm16") {
            pcm16Le.copyOf()
        } else {
            SpeechPcmCodec.pcm16ToFloat32Le(pcm16Le)
        }
        synchronized(lock) {
            if (closed || finishing) return
            pendingChunks.addLast(wireBytes)
            pendingBytes += wireBytes.size
            pumpLocked()
        }
    }

    /** Signals end of recording, flushes pending audio, and awaits the final transcript. */
    suspend fun finish(): String {
        synchronized(lock) {
            if (!finishing) {
                finishing = true
                pumpLocked()
            }
        }
        return finalResult.await()
    }

    fun cancel() {
        fail(CancellationException("Voice transcription was cancelled."), notify = false)
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val startJson = T3Json.instance.encodeToString(
                SpeechStreamStartCommand.serializer(),
                SpeechStreamStartCommand(
                    type = "start",
                    options = options,
                    audioEncoding = if (audioEncoding == "pcm16") "pcm16" else null,
                    partialText = if (!partialText) false else null,
                ),
            )
            synchronized(lock) {
                if (closed) {
                    webSocket.close(1000, "Cancelled")
                    return
                }
                if (!webSocket.send(startJson)) {
                    failLocked(IOException("Could not start live transcription."), notify = true)
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val event = runCatching {
                T3Json.instance.decodeFromString(SpeechStreamEvent.serializer(), text)
            }.getOrElse { err ->
                fail(IOException("Invalid speech stream response.", err), notify = true)
                return
            }

            var partialToEmit: SpeechStreamText? = null
            var finishedText: String? = null
            var errorToEmit: Throwable? = null

            synchronized(lock) {
                if (closed) return
                when (event.type) {
                    "ready" -> {
                        if (isReady) {
                            errorToEmit = IOException("Unexpected duplicate ready event.")
                        } else {
                            isReady = true
                            clearTimeoutLocked()
                            pumpLocked()
                        }
                    }

                    "update" -> {
                        val rev = event.revision
                        if (inFlight.isEmpty() || rev == null || rev < lastRevision) {
                            errorToEmit = IOException("Unexpected speech stream update.")
                        } else {
                            lastRevision = rev
                            inFlight.removeFirst()
                            clearTimeoutLocked()
                            partialToEmit = event.asStreamText()
                            pumpLocked()
                            if (inFlight.isNotEmpty() || finishSent) {
                                armTimeoutLocked()
                            }
                        }
                    }

                    "finished" -> {
                        if (!finishSent) {
                            errorToEmit = IOException("Unexpected speech stream finish event.")
                        } else {
                            closed = true
                            clearTimeoutLocked()
                            pendingChunks.clear()
                            pendingBytes = 0
                            finishedText = event.asFinishedText().orEmpty()
                            webSocket.close(1000, "Done")
                        }
                    }

                    "error" -> {
                        errorToEmit = IOException(event.message ?: "Live transcription failed.")
                    }

                    else -> {
                        errorToEmit = IOException("Unknown speech stream event: ${event.type}")
                    }
                }
            }

            errorToEmit?.let { fail(it, notify = true); return }
            partialToEmit?.let { onPartialText(it) }
            finishedText?.let { finalResult.complete(it) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            fail(IOException("The voice connection closed. Please record again."), notify = true)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val detail = response?.let { " (HTTP ${it.code})" } ?: ""
            fail(IOException("Could not connect to live transcription$detail.", t), notify = true)
        }
    }

    private fun pumpLocked() {
        val ws = socket ?: return
        if (!isReady || closed || finishSent) return

        while (inFlight.size < MAX_IN_FLIGHT && pendingBytes > 0) {
            val chunk = takeChunkLocked() ?: break
            inFlight.addLast(chunk.size)
            if (!ws.send(chunk.toByteString(0, chunk.size))) {
                failLocked(IOException("Could not send microphone audio."), notify = true)
                return
            }
            armTimeoutLocked()
        }

        if (finishing && pendingBytes == 0) {
            finishSent = true
            val finishJson = T3Json.instance.encodeToString(
                SpeechStreamFinishCommand.serializer(),
                SpeechStreamFinishCommand(),
            )
            if (!ws.send(finishJson)) {
                failLocked(IOException("Could not finish live transcription."), notify = true)
                return
            }
            armTimeoutLocked()
        }
    }

    private fun takeChunkLocked(): ByteArray? {
        if (pendingBytes == 0) return null
        val maxBytes = T3ProtocolConstants.SPEECH_STREAM_MAX_CHUNK_BYTES
        val first = pendingChunks.peekFirst() ?: return null
        if (pendingChunks.size == 1 && first.size <= maxBytes) {
            pendingChunks.removeFirst()
            pendingBytes = 0
            return first
        }
        val size = minOf(pendingBytes, maxBytes)
        val out = ByteArray(size)
        var written = 0
        while (written < size && pendingChunks.isNotEmpty()) {
            val head = pendingChunks.peekFirst()!!
            val take = minOf(head.size, size - written)
            System.arraycopy(head, 0, out, written, take)
            written += take
            if (take == head.size) {
                pendingChunks.removeFirst()
            } else {
                pendingChunks.removeFirst()
                pendingChunks.addFirst(head.copyOfRange(take, head.size))
            }
        }
        pendingBytes -= written
        return out
    }

    private fun armTimeoutLocked() {
        clearTimeoutLocked()
        timeoutFuture = timeoutScheduler.schedule(
            {
                fail(IOException("Live transcription stopped responding."), notify = true)
            },
            responseTimeoutMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun clearTimeoutLocked() {
        timeoutFuture?.cancel(false)
        timeoutFuture = null
    }

    private fun fail(error: Throwable, notify: Boolean) {
        val shouldNotify = synchronized(lock) {
            failLocked(error, notify)
        }
        if (shouldNotify) {
            onError(error)
        }
    }

    private fun failLocked(error: Throwable, notify: Boolean): Boolean {
        if (closed) return false
        closed = true
        clearTimeoutLocked()
        pendingChunks.clear()
        pendingBytes = 0
        val ws = socket
        socket = null
        ws?.close(1000, "Closed")
        finalResult.completeExceptionally(error)
        return notify
    }

    companion object {
        private const val MAX_IN_FLIGHT = 2
        private val timeoutScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "t3-speech-stream-timeout").apply { isDaemon = true }
        }
    }
}
