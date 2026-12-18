package com.t3code.voicekeyboard.protocol

import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable
enum class ServerAuthMode {
    DPOP,
    BEARER,
    NONE,
}

@Serializable
data class ServerCredentials(
    val authMode: ServerAuthMode = ServerAuthMode.NONE,
    val accessToken: String = "",
    val expiresAtEpochMs: Long? = null,
)

@Serializable
data class ServerProfile(
    val id: String,
    val environmentId: String = "",
    val label: String,
    val httpBaseUrl: String,
    val wsBaseUrl: String,
    val credentials: ServerCredentials = ServerCredentials(),
    val voicePcm16: Boolean = true,
    val accessTokenRenewal: Boolean = false,
    val serverVersion: String = "",
    val platformOs: String = "",
)

class T3ApiException(
    val statusCode: Int,
    val reason: String? = null,
    override val message: String,
    val isAuthFailure: Boolean = false,
) : IOException(message)

/**
 * HTTP + Auth client for a T3Code environment server's voice endpoints.
 *
 * Implements:
 * - Discovery: `GET /.well-known/t3/environment`
 * - Session check: `GET /api/auth/session`
 * - Pairing exchange & silent DPoP renewal: `POST /oauth/token`
 * - Media WebSocket ticket minting: `POST /api/auth/websocket-ticket/media` (with 404 fallback)
 * - Voice status, models, cloud keys, prewarm: `/api/voice/...`
 * - Batch transcription (local & cloud): `POST /api/voice/transcribe`, `POST /api/voice/cloud/:provider/transcribe`
 * - Optional LLM transcript cleanup: `POST /api/voice/post-process`
 */
class T3VoiceClient(
    private val dpopKeyProvider: () -> DpopKeyMaterial,
    private val onCredentialsUpdated: (serverId: String, credentials: ServerCredentials) -> Unit = { _, _ -> },
    baseHttpClient: OkHttpClient? = null,
) {
    private val httpClient: OkHttpClient = (baseHttpClient ?: OkHttpClient.Builder().build())
        .newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val shortTimeoutClient: OkHttpClient = httpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val renewalMutex = Mutex()
    private val liveCredentials = mutableMapOf<String, ServerCredentials>()

    fun clearCachedCredentials(serverId: String) {
        synchronized(liveCredentials) { liveCredentials.remove(serverId) }
    }

    suspend fun fetchDescriptor(httpBaseUrl: String): EnvironmentDescriptor = withContext(Dispatchers.IO) {
        val url = endpointUrl(httpBaseUrl, "/.well-known/t3/environment")
        val req = Request.Builder().url(url).get().build()
        executeJson(shortTimeoutClient, req) { body ->
            T3Json.instance.decodeFromString(EnvironmentDescriptor.serializer(), body)
        }
    }

    suspend fun checkSession(
        httpBaseUrl: String,
        credentials: ServerCredentials = ServerCredentials(),
    ): AuthSessionState = withContext(Dispatchers.IO) {
        val url = endpointUrl(httpBaseUrl, "/api/auth/session")
        val builder = Request.Builder().url(url).get()
        applyAuthHeaders(builder, "GET", url, credentials)
        executeJson(shortTimeoutClient, builder.build()) { body ->
            T3Json.instance.decodeFromString(AuthSessionState.serializer(), body)
        }
    }

    /**
     * Pairs with a T3Code server using a pairing URL / pairing code, or connects directly if the
     * server has `unsafe-no-auth` enabled and no pairing code is supplied.
     */
    suspend fun pairServer(
        target: ResolvedPairingTarget,
        directBearerToken: String? = null,
        clientLabel: String = "T3 Voice Keyboard",
    ): ServerProfile = withContext(Dispatchers.IO) {
        val descriptor = fetchDescriptor(target.httpBaseUrl)

        val credentials: ServerCredentials = when {
            !directBearerToken.isNullOrBlank() -> {
                val candidate = ServerCredentials(
                    authMode = ServerAuthMode.BEARER,
                    accessToken = directBearerToken.trim(),
                )
                val session = checkSession(target.httpBaseUrl, candidate)
                if (!session.authenticated) {
                    throw T3ApiException(
                        statusCode = 401,
                        reason = "invalid_credential",
                        message = "The server rejected that access token.",
                        isAuthFailure = true,
                    )
                }
                candidate
            }

            !target.credential.isNullOrBlank() -> {
                val useDpop = descriptor.capabilities.accessTokenRenewal == true
                val exchanged = exchangeToken(
                    httpBaseUrl = target.httpBaseUrl,
                    subjectToken = target.credential,
                    subjectTokenType = T3ProtocolConstants.TOKEN_TYPE_BOOTSTRAP,
                    clientLabel = clientLabel,
                    useDpop = useDpop,
                )
                val isDpop = exchanged.tokenType.equals("DPoP", ignoreCase = true)
                ServerCredentials(
                    authMode = if (isDpop) ServerAuthMode.DPOP else ServerAuthMode.BEARER,
                    accessToken = exchanged.accessToken,
                    expiresAtEpochMs = if (isDpop) {
                        System.currentTimeMillis() + (exchanged.expiresIn * 1_000.0).toLong()
                    } else {
                        null
                    },
                )
            }

            else -> {
                val session = checkSession(target.httpBaseUrl, ServerCredentials(ServerAuthMode.NONE))
                if (!session.authenticated) {
                    throw T3ApiException(
                        statusCode = 401,
                        reason = "missing_credential",
                        message = "This server requires authentication. Paste a T3Code pairing URL or enter a pairing code.",
                        isAuthFailure = true,
                    )
                }
                ServerCredentials(authMode = ServerAuthMode.NONE)
            }
        }

        val profileId = "${descriptor.environmentId}:${target.httpBaseUrl}"
        synchronized(liveCredentials) {
            liveCredentials[profileId] = credentials
        }

        ServerProfile(
            id = profileId,
            environmentId = descriptor.environmentId,
            label = descriptor.label,
            httpBaseUrl = target.httpBaseUrl,
            wsBaseUrl = target.wsBaseUrl,
            credentials = credentials,
            voicePcm16 = descriptor.capabilities.voicePcm16 == true,
            accessTokenRenewal = descriptor.capabilities.accessTokenRenewal == true,
            serverVersion = descriptor.serverVersion,
            platformOs = descriptor.platform.os,
        )
    }

    suspend fun getSpeechStatus(profile: ServerProfile): EnvironmentSpeechStatus =
        executeAuthenticated(profile, "GET", "/api/voice/status", shortTimeoutClient) { req ->
            executeJson(shortTimeoutClient, req) { body ->
                T3Json.instance.decodeFromString(EnvironmentSpeechStatus.serializer(), body)
            }
        }

    suspend fun getSpeechModels(profile: ServerProfile): EnvironmentSpeechModels =
        executeAuthenticated(profile, "GET", "/api/voice/models", shortTimeoutClient) { req ->
            executeJson(shortTimeoutClient, req) { body ->
                T3Json.instance.decodeFromString(EnvironmentSpeechModels.serializer(), body)
            }
        }

    suspend fun getCloudKeys(profile: ServerProfile): CloudSpeechKeys =
        executeAuthenticated(profile, "GET", "/api/voice/cloud/keys", shortTimeoutClient) { req ->
            executeJson(shortTimeoutClient, req) { body ->
                T3Json.instance.decodeFromString(CloudSpeechKeys.serializer(), body)
            }
        }

    suspend fun prepareModel(profile: ServerProfile) {
        executeAuthenticated(
            profile = profile,
            method = "POST",
            path = "/api/voice/models/prepare",
            client = httpClient,
            bodyBuilder = { ByteArray(0).toRequestBody(JSON_MEDIA_TYPE) },
        ) { req ->
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw parseApiError(resp.code, resp.body?.string().orEmpty())
                }
            }
        }
    }

    /**
     * Mints a WebSocket ticket for `/ws/voice` (`POST /api/auth/websocket-ticket/media`),
     * automatically falling back to `POST /api/auth/websocket-ticket` on older servers (404).
     */
    suspend fun getSpeechStreamUrl(profile: ServerProfile): String {
        val ticket = try {
            executeAuthenticated(
                profile = profile,
                method = "POST",
                path = "/api/auth/websocket-ticket/media",
                client = shortTimeoutClient,
                bodyBuilder = { ByteArray(0).toRequestBody(null) },
            ) { req ->
                executeJson(shortTimeoutClient, req) { body ->
                    T3Json.instance.decodeFromString(AuthWebSocketTicketResult.serializer(), body)
                }
            }
        } catch (err: T3ApiException) {
            if (err.statusCode != 404) throw err
            executeAuthenticated(
                profile = profile,
                method = "POST",
                path = "/api/auth/websocket-ticket",
                client = shortTimeoutClient,
                bodyBuilder = { ByteArray(0).toRequestBody(null) },
            ) { req ->
                executeJson(shortTimeoutClient, req) { body ->
                    T3Json.instance.decodeFromString(AuthWebSocketTicketResult.serializer(), body)
                }
            }
        }

        val encodedTicket = URLEncoder.encode(ticket.ticket, StandardCharsets.UTF_8.name())
        return "${profile.wsBaseUrl.trimEnd('/')}${T3ProtocolConstants.SPEECH_STREAM_PATH}?wsTicket=$encodedTicket"
    }

    /**
     * Opens a live WebSocket streaming session (`/ws/voice`) on the T3Code server.
     */
    suspend fun openSpeechStream(
        profile: ServerProfile,
        options: SpeechTranscriptionOptions,
        supportsStreamPcm16: Boolean,
        partialText: Boolean = true,
        onPartialText: (SpeechStreamText) -> Unit,
        onError: (Throwable) -> Unit,
    ): T3SpeechStreamSession {
        val wsUrl = getSpeechStreamUrl(profile)
        val audioEncoding = if (supportsStreamPcm16) "pcm16" else "float32"
        return T3SpeechStreamSession(
            httpClient = httpClient,
            wsUrl = wsUrl,
            options = options,
            audioEncoding = audioEncoding,
            partialText = partialText,
            onPartialText = onPartialText,
            onError = onError,
        ).also { it.connect() }
    }

    /**
     * Transcribes 16 kHz mono PCM16 audio via the T3Code server's local speech model
     * (`POST /api/voice/transcribe`).
     */
    suspend fun transcribeLocal(
        profile: ServerProfile,
        pcm16Le: ByteArray,
        options: SpeechTranscriptionOptions,
    ): String {
        val payload = SpeechPcmCodec.encodePcmRequest(
            pcm16Le = pcm16Le,
            options = options,
            serverSupportsPcm16 = profile.voicePcm16,
        )
        val result = executeAuthenticated(
            profile = profile,
            method = "POST",
            path = "/api/voice/transcribe",
            client = httpClient,
            bodyBuilder = { payload.toRequestBody(OCTET_STREAM_MEDIA_TYPE) },
        ) { req ->
            executeJson(httpClient, req) { body ->
                T3Json.instance.decodeFromString(EnvironmentSpeechTranscriptionResult.serializer(), body)
            }
        }
        return result.text
    }

    /**
     * Transcribes 16 kHz mono PCM16 audio via a cloud speech provider configured on the T3Code
     * server (`POST /api/voice/cloud/:provider/transcribe`).
     */
    suspend fun transcribeCloud(
        profile: ServerProfile,
        provider: CloudSpeechProvider,
        pcm16Le: ByteArray,
        options: SpeechTranscriptionOptions,
        model: String? = null,
    ): String {
        val payload = SpeechPcmCodec.encodePcmRequest(
            pcm16Le = pcm16Le,
            options = options,
            serverSupportsPcm16 = profile.voicePcm16,
        )
        val query = if (!model.isNullOrBlank()) {
            "?model=${URLEncoder.encode(model.trim(), StandardCharsets.UTF_8.name())}"
        } else {
            ""
        }
        val result = executeAuthenticated(
            profile = profile,
            method = "POST",
            path = "/api/voice/cloud/${provider.wireName}/transcribe$query",
            client = httpClient,
            bodyBuilder = { payload.toRequestBody(OCTET_STREAM_MEDIA_TYPE) },
        ) { req ->
            executeJson(httpClient, req) { body ->
                T3Json.instance.decodeFromString(EnvironmentSpeechTranscriptionResult.serializer(), body)
            }
        }
        return result.text
    }

    /**
     * Runs the T3Code server's LLM transcript cleanup (`POST /api/voice/post-process`).
     */
    suspend fun postProcessTranscript(
        profile: ServerProfile,
        transcript: String,
        options: SpeechPostProcessingOptions,
        draftText: String = "",
        selectionStart: Int = 0,
        selectionEnd: Int = 0,
    ): String {
        val requestObj = EnvironmentSpeechPostProcessingRequest(
            options = options,
            transcript = transcript,
            draft = SpeechDraftContext(
                text = draftText,
                selection = SpeechDraftSelection(start = selectionStart, end = selectionEnd),
            ),
        )
        val jsonBody = T3Json.instance.encodeToString(
            EnvironmentSpeechPostProcessingRequest.serializer(),
            requestObj,
        )
        val result = executeAuthenticated(
            profile = profile,
            method = "POST",
            path = "/api/voice/post-process",
            client = httpClient,
            bodyBuilder = { jsonBody.toRequestBody(JSON_MEDIA_TYPE) },
        ) { req ->
            executeJson(httpClient, req) { body ->
                T3Json.instance.decodeFromString(EnvironmentSpeechPostProcessingResult.serializer(), body)
            }
        }
        return result.text
    }

    private suspend fun <T> executeAuthenticated(
        profile: ServerProfile,
        method: String,
        path: String,
        client: OkHttpClient,
        bodyBuilder: (() -> okhttp3.RequestBody)? = null,
        block: (Request) -> T,
    ): T = withContext(Dispatchers.IO) {
        var creds = getEffectiveCredentials(profile)
        if (shouldPreemptivelyRenew(creds)) {
            creds = tryRenewDpop(profile, creds) ?: creds
        }

        val url = endpointUrl(profile.httpBaseUrl, path)
        try {
            val req = buildRequest(method, url, creds, bodyBuilder)
            block(req)
        } catch (err: T3ApiException) {
            if (err.statusCode == 401 && creds.authMode == ServerAuthMode.DPOP && creds.accessToken.isNotBlank()) {
                val renewed = tryRenewDpop(profile, creds)
                if (renewed != null) {
                    val retryReq = buildRequest(method, url, renewed, bodyBuilder)
                    return@withContext block(retryReq)
                }
            }
            throw err
        }
    }

    private fun buildRequest(
        method: String,
        url: String,
        credentials: ServerCredentials,
        bodyBuilder: (() -> okhttp3.RequestBody)?,
    ): Request {
        val builder = Request.Builder().url(url)
        when (method.uppercase()) {
            "GET" -> builder.get()
            "POST" -> builder.post(bodyBuilder?.invoke() ?: ByteArray(0).toRequestBody(null))
            else -> builder.method(method.uppercase(), bodyBuilder?.invoke())
        }
        applyAuthHeaders(builder, method, url, credentials)
        return builder.build()
    }

    private fun applyAuthHeaders(
        builder: Request.Builder,
        method: String,
        url: String,
        credentials: ServerCredentials,
    ) {
        when (credentials.authMode) {
            ServerAuthMode.NONE -> Unit
            ServerAuthMode.BEARER -> {
                if (credentials.accessToken.isNotBlank()) {
                    builder.header("Authorization", "Bearer ${credentials.accessToken}")
                }
            }
            ServerAuthMode.DPOP -> {
                if (credentials.accessToken.isNotBlank()) {
                    val proof = dpopKeyProvider().createProof(
                        method = method,
                        url = url,
                        accessToken = credentials.accessToken,
                    )
                    builder.header("Authorization", "DPoP ${credentials.accessToken}")
                    builder.header("DPoP", proof)
                }
            }
        }
    }

    private fun getEffectiveCredentials(profile: ServerProfile): ServerCredentials {
        return synchronized(liveCredentials) {
            liveCredentials[profile.id] ?: profile.credentials
        }
    }

    private fun shouldPreemptivelyRenew(credentials: ServerCredentials): Boolean {
        if (credentials.authMode != ServerAuthMode.DPOP || credentials.accessToken.isBlank()) return false
        val expiresAt = credentials.expiresAtEpochMs ?: return false
        return System.currentTimeMillis() >= expiresAt - RENEWAL_LEAD_MS
    }

    private suspend fun tryRenewDpop(
        profile: ServerProfile,
        failedCredentials: ServerCredentials,
    ): ServerCredentials? = renewalMutex.withLock {
        val current = getEffectiveCredentials(profile)
        if (current.accessToken != failedCredentials.accessToken && !shouldPreemptivelyRenew(current)) {
            return@withLock current
        }
        val exchanged = runCatching {
            exchangeToken(
                httpBaseUrl = profile.httpBaseUrl,
                subjectToken = current.accessToken,
                subjectTokenType = T3ProtocolConstants.TOKEN_TYPE_ACCESS,
                clientLabel = null,
                useDpop = true,
            )
        }.getOrNull() ?: return@withLock null

        val renewed = ServerCredentials(
            authMode = ServerAuthMode.DPOP,
            accessToken = exchanged.accessToken,
            expiresAtEpochMs = System.currentTimeMillis() + (exchanged.expiresIn * 1_000.0).toLong(),
        )
        synchronized(liveCredentials) {
            liveCredentials[profile.id] = renewed
        }
        onCredentialsUpdated(profile.id, renewed)
        renewed
    }

    private fun exchangeToken(
        httpBaseUrl: String,
        subjectToken: String,
        subjectTokenType: String,
        clientLabel: String?,
        useDpop: Boolean,
    ): AuthAccessTokenResult {
        val url = endpointUrl(httpBaseUrl, "/oauth/token")
        val fields = linkedMapOf(
            "grant_type" to T3ProtocolConstants.GRANT_TYPE_TOKEN_EXCHANGE,
            "subject_token" to subjectToken,
            "subject_token_type" to subjectTokenType,
            "requested_token_type" to T3ProtocolConstants.TOKEN_TYPE_ACCESS,
        )
        if (!clientLabel.isNullOrBlank()) {
            fields["client_label"] = clientLabel
            fields["client_device_type"] = "mobile"
            fields["client_os"] = "Android"
        }
        val formEncoded = fields.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, StandardCharsets.UTF_8.name())}=${URLEncoder.encode(v, StandardCharsets.UTF_8.name())}"
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .post(formEncoded.toRequestBody(FORM_MEDIA_TYPE))
        if (useDpop) {
            val proof = dpopKeyProvider().createProof(method = "POST", url = url)
            reqBuilder.header("DPoP", proof)
        }
        return executeJson(shortTimeoutClient, reqBuilder.build()) { body ->
            T3Json.instance.decodeFromString(AuthAccessTokenResult.serializer(), body)
        }
    }

    private fun <T> executeJson(client: OkHttpClient, request: Request, decode: (String) -> T): T {
        client.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw parseApiError(response.code, rawBody)
            }
            return try {
                decode(rawBody)
            } catch (err: Exception) {
                throw T3ApiException(
                    statusCode = response.code,
                    reason = "decode_error",
                    message = "Unexpected response from T3Code server.",
                )
            }
        }
    }

    private fun parseApiError(statusCode: Int, rawBody: String): T3ApiException {
        val parsed = runCatching {
            T3Json.instance.decodeFromString(T3ApiErrorBody.serializer(), rawBody)
        }.getOrNull()

        val reason = parsed?.credentialFailureReason ?: parsed?.reason ?: parsed?.code
        val message = when {
            statusCode == 401 -> when (parsed?.credentialFailureReason) {
                "session_revoked" -> "This device was revoked on the T3Code server. Pair again in Settings."
                "session_expired" -> "Your session expired. Pair again in Settings."
                else -> "Authentication failed (401). Pair again in Settings."
            }
            statusCode == 403 -> when (parsed?.code) {
                "connect_approval_pending" -> "This device is waiting for approval on the T3Code host."
                "insufficient_scope" -> "This token lacks permission (${parsed.requiredPermission ?: parsed.requiredScope ?: "orchestration:operate"})."
                else -> parsed?.message ?: "Access denied by T3Code server (403)."
            }
            parsed?.reason == "speech_unavailable" -> "Voice transcription is not available on this T3Code server."
            parsed?.reason == "speech_busy" -> "The server's speech model is busy downloading or switching. Try again shortly."
            parsed?.reason == "invalid_audio" -> "The recording was too short or invalid."
            parsed?.reason == "invalid_command" -> "No speech model is installed or active on the T3Code server. Select one in T3Code Settings → Voice."
            parsed?.provider != null && parsed.reason != null -> formatCloudSpeechError(parsed.provider, parsed.reason)
            !parsed?.detail.isNullOrBlank() -> parsed!!.detail!!
            !parsed?.message.isNullOrBlank() -> parsed!!.message!!
            statusCode in 300..399 -> "Server returned an unexpected redirect ($statusCode). Check the server URL."
            else -> "T3Code server returned HTTP $statusCode."
        }
        return T3ApiException(
            statusCode = statusCode,
            reason = reason,
            message = message,
            isAuthFailure = statusCode == 401,
        )
    }

    private fun formatCloudSpeechError(provider: String, reason: String): String {
        val name = CloudSpeechProvider.fromWireName(provider)?.displayName ?: provider
        return when (reason) {
            "missing-key" -> "Add your $name API key in T3Code Settings → Voice."
            "rejected-key" -> "$name rejected the API key configured on the server."
            "rate-limit" -> "$name rate limit reached on the server."
            "model-unavailable" -> "Selected model is unavailable on $name."
            "unreadable-key" -> "Unlock the secret vault on the T3Code server to read the $name key."
            else -> "$name couldn't transcribe this recording. Try again."
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded; charset=utf-8".toMediaType()
        private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()
        private const val RENEWAL_LEAD_MS = 2 * 60_000L

        fun endpointUrl(httpBaseUrl: String, path: String): String {
            val base = httpBaseUrl.trimEnd('/')
            val normalizedPath = if (path.startsWith('/')) path else "/$path"
            return "$base$normalizedPath"
        }
    }
}
