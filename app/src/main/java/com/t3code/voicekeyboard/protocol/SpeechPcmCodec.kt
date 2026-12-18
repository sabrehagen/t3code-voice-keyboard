package com.t3code.voicekeyboard.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Exact binary wire codec matching T3Code's `packages/shared/src/speech.ts`.
 *
 * Frame layout for `POST /api/voice/transcribe` and `POST /api/voice/cloud/:provider/transcribe`:
 * - Bytes 0..3: uint32 little-endian = `metadataUtf8ByteLength | (pcm16 ? 0x80000000 : 0)`
 * - Bytes 4..(4 + metadataLen): UTF-8 JSON-encoded [SpeechTranscriptionOptions]
 * - Remaining bytes: 16 kHz mono little-endian PCM16 (if top bit set) or Float32 (if clear)
 */
object SpeechPcmCodec {
    private const val PCM16_FLAG: Long = 0x8000_0000L

    fun encodePcmRequest(
        pcm16Le: ByteArray,
        options: SpeechTranscriptionOptions,
        serverSupportsPcm16: Boolean,
    ): ByteArray {
        require(pcm16Le.size >= 2 && pcm16Le.size % 2 == 0) {
            "PCM16 audio must be non-empty and 16-bit aligned."
        }
        val metadataJson = T3Json.instance.encodeToString(SpeechTranscriptionOptions.serializer(), options)
        val metadataBytes = metadataJson.toByteArray(StandardCharsets.UTF_8)
        require(metadataBytes.size <= T3ProtocolConstants.SPEECH_MAX_OPTIONS_BYTES) {
            "Speech options exceed ${T3ProtocolConstants.SPEECH_MAX_OPTIONS_BYTES} bytes."
        }

        val audioBytes = if (serverSupportsPcm16) pcm16Le else pcm16ToFloat32Le(pcm16Le)
        val headerValue = metadataBytes.size.toLong() + if (serverSupportsPcm16) PCM16_FLAG else 0L

        val result = ByteArray(4 + metadataBytes.size + audioBytes.size)
        val buffer = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(headerValue.toInt())
        System.arraycopy(metadataBytes, 0, result, 4, metadataBytes.size)
        System.arraycopy(audioBytes, 0, result, 4 + metadataBytes.size, audioBytes.size)
        return result
    }

    data class DecodedPcmRequest(
        val options: SpeechTranscriptionOptions,
        val audioBytes: ByteArray,
        val encoding: String, // "pcm16" or "float32"
    )

    fun decodePcmRequest(body: ByteArray): DecodedPcmRequest {
        require(body.size >= 4) { "Missing speech options header." }
        val rawHeader = ByteBuffer.wrap(body, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFF_FFFFL
        val isPcm16 = rawHeader >= PCM16_FLAG
        val metadataLen = (if (isPcm16) rawHeader - PCM16_FLAG else rawHeader).toInt()
        require(metadataLen in 1..T3ProtocolConstants.SPEECH_MAX_OPTIONS_BYTES && 4 + metadataLen < body.size) {
            "Invalid speech options length: $metadataLen"
        }
        val metadataJson = String(body, 4, metadataLen, StandardCharsets.UTF_8)
        val options = T3Json.instance.decodeFromString(SpeechTranscriptionOptions.serializer(), metadataJson)
        val audio = body.copyOfRange(4 + metadataLen, body.size)
        if (isPcm16) {
            require(audio.size % 2 == 0) { "Invalid PCM16 audio length." }
        }
        return DecodedPcmRequest(
            options = options,
            audioBytes = audio,
            encoding = if (isPcm16) "pcm16" else "float32",
        )
    }

    /** Widens 16 kHz mono signed 16-bit little-endian PCM to IEEE 754 Float32 little-endian. */
    fun pcm16ToFloat32Le(pcm16Le: ByteArray): ByteArray {
        require(pcm16Le.size % 2 == 0) { "Invalid 16-bit PCM audio length." }
        val sampleCount = pcm16Le.size / 2
        val out = ByteArray(sampleCount * 4)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        var i = 0
        while (i < pcm16Le.size) {
            val lo = pcm16Le[i].toInt() and 0xFF
            val hi = pcm16Le[i + 1].toInt() shl 8
            val sample = (lo or hi).toShort()
            outBuf.putFloat(sample / 32768.0f)
            i += 2
        }
        return out
    }
}
