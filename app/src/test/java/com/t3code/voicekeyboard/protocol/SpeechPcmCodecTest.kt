package com.t3code.voicekeyboard.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechPcmCodecTest {
    @Test
    fun encodesAndDecodesPcm16RequestWithTopBitSet() {
        val pcm16 = byteArrayOf(0x00, 0x40, 0x00, 0xC0.toByte()) // +16384, -16384
        val options = SpeechTranscriptionOptions(
            speechLanguage = "en",
            speechTranslateToEnglish = false,
            speechCustomWords = listOf(SpeechCustomWordEntry("Claude", listOf("clawd"))),
            speechRemoveFillerWords = true,
            speechSilenceFiltering = true,
        )

        val encoded = SpeechPcmCodec.encodePcmRequest(pcm16, options, serverSupportsPcm16 = true)
        val decoded = SpeechPcmCodec.decodePcmRequest(encoded)

        assertEquals("pcm16", decoded.encoding)
        assertEquals("en", decoded.options.speechLanguage)
        assertEquals("Claude", decoded.options.speechCustomWords.first().term)
        assertArrayEquals(pcm16, decoded.audioBytes)
    }

    @Test
    fun widensPcm16ToFloat32ForOlderServers() {
        val pcm16 = byteArrayOf(0x00, 0x40, 0x00, 0x80.toByte()) // +16384 (+0.5f), -32768 (-1.0f)
        val options = SpeechTranscriptionOptions()

        val encoded = SpeechPcmCodec.encodePcmRequest(pcm16, options, serverSupportsPcm16 = false)
        val decoded = SpeechPcmCodec.decodePcmRequest(encoded)

        assertEquals("float32", decoded.encoding)
        assertEquals(8, decoded.audioBytes.size)
        val buf = ByteBuffer.wrap(decoded.audioBytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0.5f, buf.float, 0.0001f)
        assertEquals(-1.0f, buf.float, 0.0001f)
    }
}
