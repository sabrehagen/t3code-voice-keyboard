package com.t3code.voicekeyboard.protocol

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

data class ResolvedPairingTarget(
    val httpBaseUrl: String,
    val wsBaseUrl: String,
    val credential: String?,
)

class PairingTargetException(message: String) : IllegalArgumentException(message)

/**
 * Resolves T3Code pairing links, app deep links (`t3code://pair?pairingUrl=...`),
 * hosted pairing links (`?host=...&token=...`), direct pairing URLs (`https://host/pair#token=...`),
 * or manual host + pairing code inputs into normalized HTTP & WebSocket base URLs.
 */
object PairingTargetResolver {
    private val APP_LINK_SCHEME = Regex("^t3code(?:-[a-z]+)?$", RegexOption.IGNORE_CASE)
    private val SCHEME_PREFIX = Regex("^[a-zA-Z][a-zA-Z\\d+.-]*://")
    private val SUPPORTED_SCHEMES = setOf("http", "https", "ws", "wss")

    /** Extracts the inner pairingUrl from a `t3code://pair?pairingUrl=...` link if present. */
    fun unwrapAppLink(rawInput: String): String {
        val trimmed = rawInput.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
        val scheme = uri.scheme ?: return trimmed
        if (!APP_LINK_SCHEME.matches(scheme)) return trimmed
        if (!uri.host.equals("pair", ignoreCase = true)) return trimmed
        val path = uri.rawPath.orEmpty()
        if (path.isNotEmpty() && path != "/") return trimmed
        val params = parseQueryParams(uri.rawQuery)
        val inner = params["pairingUrl"]?.trim()
        return if (!inner.isNullOrEmpty()) inner else trimmed
    }

    /**
     * Resolves either a pairing URL (including `t3code://pair?...` QR payloads)
     * OR a manual host + optional pairing code.
     */
    fun resolve(
        pairingUrl: String? = null,
        host: String? = null,
        pairingCode: String? = null,
        requireCredential: Boolean = true,
    ): ResolvedPairingTarget {
        val rawPairingUrl = pairingUrl?.trim().orEmpty()
        if (rawPairingUrl.isNotEmpty()) {
            val unwrapped = unwrapAppLink(rawPairingUrl)
            val uri = parseStrictUri(unwrapped, "Pairing URL is invalid.")
            val scheme = uri.scheme?.lowercase()
            if (scheme !in SUPPORTED_SCHEMES) {
                throw PairingTargetException("Unsupported pairing URL scheme: ${uri.scheme ?: "none"}.")
            }

            val queryParams = parseQueryParams(uri.rawQuery)
            val hashParams = parseQueryParams(uri.rawFragment)
            val token = hashParams["token"]?.trim().takeUnless { it.isNullOrEmpty() }
                ?: queryParams["token"]?.trim().takeUnless { it.isNullOrEmpty() }

            val hostedHost = queryParams["host"]?.trim().takeUnless { it.isNullOrEmpty() }
            if (hostedHost != null && token != null) {
                val backendUri = normalizeBackendUri(hostedHost)
                return ResolvedPairingTarget(
                    httpBaseUrl = toHttpBaseUrl(backendUri),
                    wsBaseUrl = toWsBaseUrl(backendUri),
                    credential = token,
                )
            }

            if (requireCredential && token.isNullOrEmpty()) {
                throw PairingTargetException("Pairing URL is missing its token.")
            }

            return ResolvedPairingTarget(
                httpBaseUrl = toHttpBaseUrl(uri),
                wsBaseUrl = toWsBaseUrl(uri),
                credential = token,
            )
        }

        val rawHost = host?.trim().orEmpty()
        if (rawHost.isEmpty()) {
            throw PairingTargetException("Enter a T3Code server URL.")
        }
        val normalizedHost = normalizeBackendUri(rawHost)
        val code = pairingCode?.trim().takeUnless { it.isNullOrEmpty() }
        if (requireCredential && code == null) {
            throw PairingTargetException("Enter a pairing code.")
        }

        return ResolvedPairingTarget(
            httpBaseUrl = toHttpBaseUrl(normalizedHost),
            wsBaseUrl = toWsBaseUrl(normalizedHost),
            credential = code,
        )
    }

    fun normalizeHttpBaseUrl(rawHost: String): String =
        toHttpBaseUrl(normalizeBackendUri(rawHost))

    fun deriveWsBaseUrl(httpBaseUrl: String): String =
        toWsBaseUrl(normalizeBackendUri(httpBaseUrl))

    private fun normalizeBackendUri(rawValue: String): URI {
        val trimmed = rawValue.trim()
        if (trimmed.isEmpty()) {
            throw PairingTargetException("Enter a T3Code server URL.")
        }
        val withoutLeadingSlashes = trimmed.trimStart('/')
        val withScheme = if (SCHEME_PREFIX.containsMatchIn(withoutLeadingSlashes)) {
            withoutLeadingSlashes
        } else {
            // Default local/LAN/Tailscale hosts with explicit port or IP to http or https cleanly:
            // Match T3Code's remote.ts behavior (default to https:// unless user specified http://).
            "https://$withoutLeadingSlashes"
        }
        val uri = parseStrictUri(withScheme, "Server URL is invalid.")
        val scheme = uri.scheme?.lowercase()
        if (scheme !in SUPPORTED_SCHEMES || uri.host.isNullOrBlank()) {
            throw PairingTargetException("Server URL is invalid.")
        }
        return uri
    }

    private fun parseStrictUri(value: String, errorMessage: String): URI {
        val uri = runCatching { URI(value) }.getOrNull()
            ?: throw PairingTargetException(errorMessage)
        if (uri.host.isNullOrBlank()) {
            throw PairingTargetException(errorMessage)
        }
        return uri
    }

    private fun toHttpBaseUrl(uri: URI): String {
        val scheme = when (uri.scheme?.lowercase()) {
            "ws", "http" -> "http"
            else -> "https"
        }
        val authority = buildAuthority(uri, scheme)
        return "$scheme://$authority"
    }

    private fun toWsBaseUrl(uri: URI): String {
        val scheme = when (uri.scheme?.lowercase()) {
            "ws", "http" -> "ws"
            else -> "wss"
        }
        val authority = buildAuthority(uri, scheme)
        return "$scheme://$authority"
    }

    private fun buildAuthority(uri: URI, normalizedScheme: String): String {
        val host = uri.host!!
        val formattedHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
        val defaultPort = when (normalizedScheme) {
            "http", "ws" -> 80
            "https", "wss" -> 443
            else -> -1
        }
        val port = uri.port
        return if (port != -1 && port != defaultPort) {
            "$formattedHost:$port"
        } else {
            formattedHost
        }
    }

    private fun parseQueryParams(raw: String?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
            val rawValue = if (idx >= 0) pair.substring(idx + 1) else ""
            val key = decodeComponent(rawKey)
            val value = decodeComponent(rawValue)
            if (key.isNotEmpty() && key !in result) {
                result[key] = value
            }
        }
        return result
    }

    private fun decodeComponent(value: String): String =
        runCatching { URLDecoder.decode(value, StandardCharsets.UTF_8.name()) }.getOrDefault(value)
}
