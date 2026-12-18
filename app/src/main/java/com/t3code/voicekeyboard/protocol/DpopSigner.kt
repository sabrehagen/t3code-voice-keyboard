package com.t3code.voicekeyboard.protocol

import java.math.BigInteger
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec
import java.util.Base64
import java.util.UUID

/**
 * RFC 9449 DPoP proof signer using EC P-256 (ES256), wire-compatible with T3Code's
 * server verifier (`packages/shared/src/dpop.ts`) and mobile key format (`T3DpopKeys.kt`).
 *
 * Produces canonical low-S 64-byte compact `r||s` ECDSA signatures so `@noble/curves`
 * verifies every proof reliably.
 */
class DpopKeyMaterial(
    val privateScalar: ByteArray, // 32 bytes
    val publicUncompressed: ByteArray, // 65 bytes: 0x04 || x(32) || y(32)
) {
    init {
        require(privateScalar.size == SCALAR_BYTES) { "DPoP private scalar must be 32 bytes." }
        require(publicUncompressed.size == 1 + 2 * SCALAR_BYTES && publicUncompressed[0] == UNCOMPRESSED) {
            "DPoP public key must be 65-byte uncompressed P-256 point."
        }
    }

    val xBase64Url: String
        get() = base64UrlEncode(publicUncompressed.copyOfRange(1, 1 + SCALAR_BYTES))

    val yBase64Url: String
        get() = base64UrlEncode(publicUncompressed.copyOfRange(1 + SCALAR_BYTES, 1 + 2 * SCALAR_BYTES))

    /** RFC 7638 thumbprint over lexicographically ordered JWK members. */
    val thumbprint: String
        get() {
            val canonical = """{"crv":"P-256","kty":"EC","x":"$xBase64Url","y":"$yBase64Url"}"""
            return sha256Base64Url(canonical.toByteArray(StandardCharsets.UTF_8))
        }

    fun toEncodedString(): String =
        base64UrlEncode(privateScalar + publicUncompressed)

    fun createProof(
        method: String,
        url: String,
        accessToken: String? = null,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1_000L,
        jti: String = UUID.randomUUID().toString(),
    ): String {
        val htu = normalizeDpopHtu(url)
            ?: throw IllegalArgumentException("Invalid DPoP URL: $url")

        val headerJson =
            """{"typ":"dpop+jwt","alg":"ES256","jwk":{"kty":"EC","crv":"P-256","x":"$xBase64Url","y":"$yBase64Url"}}"""

        val athField = if (!accessToken.isNullOrEmpty()) {
            val ath = sha256Base64Url(accessToken.toByteArray(StandardCharsets.UTF_8))
            ""","ath":"$ath""""
        } else {
            ""
        }
        val payloadJson =
            """{"htm":"${method.uppercase()}","htu":"${escapeJson(htu)}","jti":"${escapeJson(jti)}","iat":$nowEpochSeconds$athField}"""

        val headerB64 = base64UrlEncode(headerJson.toByteArray(StandardCharsets.UTF_8))
        val payloadB64 = base64UrlEncode(payloadJson.toByteArray(StandardCharsets.UTF_8))
        val signingInput = "$headerB64.$payloadB64"
        val rawSig = signEs256(signingInput.toByteArray(StandardCharsets.UTF_8))
        return "$signingInput.${base64UrlEncode(rawSig)}"
    }

    internal fun signEs256(signingInput: ByteArray): ByteArray {
        val der = Signature.getInstance(SIGNATURE_ALGORITHM).run {
            initSign(toPrivateKey())
            update(signingInput)
            sign()
        }
        return derToCompactLowS(der)
    }

    private fun toPrivateKey(): PrivateKey =
        KeyFactory.getInstance("EC")
            .generatePrivate(ECPrivateKeySpec(BigInteger(1, privateScalar), curveSpec))

    companion object {
        private const val SCALAR_BYTES = 32
        private const val UNCOMPRESSED: Byte = 0x04
        private const val CURVE_NAME = "secp256r1"
        private const val SIGNATURE_ALGORITHM = "SHA256withECDSA"

        // secp256r1 (P-256) curve order n and half-order n/2 for canonical low-S normalization.
        private val P256_ORDER = BigInteger(
            "FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551",
            16,
        )
        private val P256_HALF_ORDER = P256_ORDER.shiftRight(1)

        private val curveSpec: ECParameterSpec by lazy {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec(CURVE_NAME))
            (kpg.generateKeyPair().public as ECPublicKey).params
        }

        fun generate(): DpopKeyMaterial {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec(CURVE_NAME))
            val pair = kpg.generateKeyPair()
            val priv = pair.private as ECPrivateKey
            val pub = pair.public as ECPublicKey
            val privateScalar = toFixedScalar(priv.s)
            val publicUncompressed = byteArrayOf(UNCOMPRESSED) +
                toFixedScalar(pub.w.affineX) +
                toFixedScalar(pub.w.affineY)
            return DpopKeyMaterial(privateScalar, publicUncompressed)
        }

        fun fromEncodedString(encoded: String): DpopKeyMaterial {
            val raw = base64UrlDecode(encoded)
            require(raw.size == SCALAR_BYTES + 1 + 2 * SCALAR_BYTES) {
                "Invalid encoded DPoP key length."
            }
            return DpopKeyMaterial(
                privateScalar = raw.copyOfRange(0, SCALAR_BYTES),
                publicUncompressed = raw.copyOfRange(SCALAR_BYTES, raw.size),
            )
        }

        /** Normalizes a URL for DPoP `htu` (strips query & fragment, normalizes default ports). */
        fun normalizeDpopHtu(url: String): String? {
            return runCatching {
                val uri = URI(url)
                val scheme = uri.scheme?.lowercase() ?: return null
                val host = uri.host?.lowercase() ?: return null
                val defaultPort = when (scheme) {
                    "http" -> 80
                    "https" -> 443
                    else -> -1
                }
                val port = if (uri.port == defaultPort) -1 else uri.port
                val formattedHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
                val authority = if (port != -1) "$formattedHost:$port" else formattedHost
                val path = uri.rawPath.takeUnless { it.isNullOrEmpty() } ?: "/"
                "$scheme://$authority$path"
            }.getOrNull()
        }

        /** Converts JCA DER `SEQUENCE { INTEGER r, INTEGER s }` to canonical low-S 64-byte `r||s`. */
        internal fun derToCompactLowS(der: ByteArray): ByteArray {
            var offset = 0
            fun expect(tag: Int) {
                require(offset < der.size && (der[offset++].toInt() and 0xff) == tag) {
                    "Malformed ECDSA DER signature."
                }
            }
            fun readLength(): Int {
                val first = der[offset++].toInt() and 0xff
                if (first < 0x80) return first
                var len = 0
                repeat(first and 0x7f) {
                    len = (len shl 8) or (der[offset++].toInt() and 0xff)
                }
                return len
            }
            fun readInteger(): BigInteger {
                expect(0x02)
                val len = readLength()
                val value = BigInteger(1, der.copyOfRange(offset, offset + len))
                offset += len
                return value
            }
            expect(0x30)
            readLength()
            val r = readInteger()
            var s = readInteger()
            if (s > P256_HALF_ORDER) {
                s = P256_ORDER.subtract(s)
            }
            return toFixedScalar(r) + toFixedScalar(s)
        }

        private fun toFixedScalar(value: BigInteger): ByteArray {
            val bytes = value.toByteArray()
            return when {
                bytes.size > SCALAR_BYTES -> bytes.copyOfRange(bytes.size - SCALAR_BYTES, bytes.size)
                bytes.size < SCALAR_BYTES -> ByteArray(SCALAR_BYTES - bytes.size) + bytes
                else -> bytes
            }
        }

        internal fun sha256Base64Url(data: ByteArray): String =
            base64UrlEncode(MessageDigest.getInstance("SHA-256").digest(data))

        internal fun base64UrlEncode(bytes: ByteArray): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        internal fun base64UrlDecode(value: String): ByteArray =
            Base64.getUrlDecoder().decode(value)

        private fun escapeJson(value: String): String = buildString(value.length) {
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }
    }
}
