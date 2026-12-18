package com.t3code.voicekeyboard.protocol

import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.KeyPairGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DpopSignerTest {
    @Test
    fun generatesPersistsAndSignsVerifiableLowSDpopProof() {
        val key = DpopKeyMaterial.generate()
        val roundTripped = DpopKeyMaterial.fromEncodedString(key.toEncodedString())
        assertEquals(key.thumbprint, roundTripped.thumbprint)
        assertEquals(key.xBase64Url, roundTripped.xBase64Url)
        assertEquals(key.yBase64Url, roundTripped.yBase64Url)

        val proof = roundTripped.createProof(
            method = "POST",
            url = "https://example.com:443/api/voice/transcribe?foo=bar#frag",
            accessToken = "tok-12345",
            nowEpochSeconds = 1_750_000_000L,
            jti = "test-jti-1",
        )
        val parts = proof.split(".")
        assertEquals(3, parts.size)

        val headerJson = String(DpopKeyMaterial.base64UrlDecode(parts[0]), StandardCharsets.UTF_8)
        val payloadJson = String(DpopKeyMaterial.base64UrlDecode(parts[1]), StandardCharsets.UTF_8)
        assertTrue(headerJson.contains("\"typ\":\"dpop+jwt\""))
        assertTrue(headerJson.contains("\"alg\":\"ES256\""))
        assertTrue(payloadJson.contains("\"htm\":\"POST\""))
        assertTrue(payloadJson.contains("\"htu\":\"https://example.com/api/voice/transcribe\""))
        assertTrue(payloadJson.contains("\"ath\":\"${DpopKeyMaterial.sha256Base64Url("tok-12345".toByteArray())}\""))

        val rawSig = DpopKeyMaterial.base64UrlDecode(parts[2])
        assertEquals(64, rawSig.size)

        // Verify low-S canonical form (required by @noble/curves on T3Code server)
        val p256HalfOrder = BigInteger(
            "FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551",
            16,
        ).shiftRight(1)
        val s = BigInteger(1, rawSig.copyOfRange(32, 64))
        assertTrue("Expected low-S canonical ECDSA signature", s <= p256HalfOrder)

        // Verify signature using JCA DER re-encoding
        val kpg = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val params = (kpg.generateKeyPair().public as ECPublicKey).params
        val x = BigInteger(1, roundTripped.publicUncompressed.copyOfRange(1, 33))
        val y = BigInteger(1, roundTripped.publicUncompressed.copyOfRange(33, 65))
        val pubKey = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
        val derSig = rawToDer(rawSig)
        val verified = Signature.getInstance("SHA256withECDSA").run {
            initVerify(pubKey)
            update("${parts[0]}.${parts[1]}".toByteArray(StandardCharsets.UTF_8))
            verify(derSig)
        }
        assertTrue("ES256 DPoP signature must verify", verified)
    }

    @Test
    fun normalizesDpopHtuStrippingQueryFragmentAndDefaultPort() {
        assertEquals(
            "https://host.local/oauth/token",
            DpopKeyMaterial.normalizeDpopHtu("https://HOST.local:443/oauth/token?a=1#b"),
        )
        assertEquals(
            "http://100.64.0.1:3773/api/voice/status",
            DpopKeyMaterial.normalizeDpopHtu("http://100.64.0.1:3773/api/voice/status?x=1"),
        )
    }

    private fun rawToDer(raw: ByteArray): ByteArray {
        fun encodeInt(bytes: ByteArray): ByteArray {
            val trimmed = BigInteger(1, bytes).toByteArray()
            return byteArrayOf(0x02, trimmed.size.toByte()) + trimmed
        }
        val r = encodeInt(raw.copyOfRange(0, 32))
        val s = encodeInt(raw.copyOfRange(32, 64))
        return byteArrayOf(0x30, (r.size + s.size).toByte()) + r + s
    }
}
