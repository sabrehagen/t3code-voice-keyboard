package com.t3code.voicekeyboard.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object T3Json {
    val instance = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
}

@Serializable
data class EnvironmentPlatform(
    val os: String = "unknown",
    val arch: String = "other",
    val machine: String? = null,
)

@Serializable
data class EnvironmentCapabilities(
    val accessTokenRenewal: Boolean? = null,
    val sessionKeyPairing: Boolean? = null,
    val voiceTranscription: Boolean? = null,
    val cloudVoiceTranscription: Boolean? = null,
    val voicePcm16: Boolean? = null,
)

@Serializable
data class EnvironmentDescriptor(
    val environmentId: String,
    val label: String,
    val platform: EnvironmentPlatform = EnvironmentPlatform(),
    val serverVersion: String = "unknown",
    val orchestrationProtocolVersion: Int? = null,
    val capabilities: EnvironmentCapabilities = EnvironmentCapabilities(),
)

@Serializable
data class ServerAuthDescriptor(
    val policy: String = "remote-reachable",
    val bootstrapMethods: List<String> = emptyList(),
    val sessionMethods: List<String> = emptyList(),
)

@Serializable
data class AuthSessionState(
    val authenticated: Boolean,
    val auth: ServerAuthDescriptor = ServerAuthDescriptor(),
    val scopes: List<String>? = null,
    val permissions: List<String>? = null,
    val sessionMethod: String? = null,
    val sessionId: String? = null,
    val expiresAt: String? = null,
)

@Serializable
data class AuthAccessTokenResult(
    @SerialName("access_token") val accessToken: String,
    @SerialName("issued_token_type") val issuedTokenType: String = "",
    @SerialName("token_type") val tokenType: String, // "Bearer" or "DPoP"
    @SerialName("expires_in") val expiresIn: Double,
    val scope: String = "",
)

@Serializable
data class AuthWebSocketTicketResult(
    val ticket: String,
    val expiresAt: String,
)

@Serializable
data class SpeechGpuDevice(
    val id: String,
    val name: String,
)

@Serializable
data class EnvironmentSpeechStatus(
    val supported: Boolean,
    val reason: String? = null,
    val state: String? = null, // "missing-model" | "ready" | "transcribing"
    val modelId: String? = null,
    val model: String? = null,
    val size: Double? = null,
    val supportsStreaming: Boolean = false,
    val supportsBufferedStreaming: Boolean? = null,
    val supportsStreamPcm16: Boolean? = null,
    val supportsConcurrentPreparation: Boolean? = null,
    val supportsTranslation: Boolean = false,
    val languages: List<String>? = null,
    val supportsLanguageDetection: Boolean? = null,
    val acceleration: String? = null,
    val benchmarkTier: String? = null,
    val modelUnloadTimeout: String? = null,
    val modelLoadState: String? = null,
    val gpuDevices: List<SpeechGpuDevice> = emptyList(),
)

@Serializable
data class EnvironmentSpeechModel(
    val id: String,
    val name: String,
    val description: String = "",
    val size: Double = 0.0,
    val languages: List<String> = emptyList(),
    val supportsStreaming: Boolean = false,
    val supportsLanguageDetection: Boolean = false,
    val supportsTranslation: Boolean = false,
    val active: Boolean = false,
    val state: String = "downloadable",
)

@Serializable
data class EnvironmentSpeechModels(
    val models: List<EnvironmentSpeechModel> = emptyList(),
)

@Serializable
data class CloudSpeechKeys(
    val openai: Boolean = false,
    val xai: Boolean = false,
    val openrouter: Boolean? = null,
    val elevenlabs: Boolean? = null,
) {
    fun configuredProviders(): List<CloudSpeechProvider> = buildList {
        if (openai) add(CloudSpeechProvider.OPENAI)
        if (xai) add(CloudSpeechProvider.XAI)
        if (openrouter == true) add(CloudSpeechProvider.OPENROUTER)
        if (elevenlabs == true) add(CloudSpeechProvider.ELEVENLABS)
    }
}

enum class CloudSpeechProvider(val wireName: String, val displayName: String) {
    OPENAI("openai", "OpenAI"),
    XAI("xai", "Grok Voice (xAI)"),
    OPENROUTER("openrouter", "OpenRouter"),
    ELEVENLABS("elevenlabs", "ElevenLabs");

    companion object {
        fun fromWireName(value: String?): CloudSpeechProvider? =
            entries.firstOrNull { it.wireName == value }
    }
}

@Serializable
data class SpeechCustomWordEntry(
    val term: String,
    val aliases: List<String> = emptyList(),
)

@Serializable
data class SpeechTranscriptionOptions(
    val speechLanguage: String = "auto",
    val speechTranslateToEnglish: Boolean = false,
    val speechCustomWords: List<SpeechCustomWordEntry> = emptyList(),
    val speechHints: List<String>? = null,
    val speechRemoveFillerWords: Boolean = true,
    val speechCorrectionWord: String? = null,
    val speechSilenceFiltering: Boolean = true,
)

@Serializable
data class EnvironmentSpeechTranscriptionResult(
    val text: String,
)

@Serializable
data class SpeechPostProcessingPromptSettings(
    val mode: String = "default", // "default" | "custom"
    val customInstructions: String = "",
)

@Serializable
data class SpeechPostProcessingOptions(
    val speechCustomWords: List<SpeechCustomWordEntry> = emptyList(),
    val speechPostProcessingPrompt: SpeechPostProcessingPromptSettings = SpeechPostProcessingPromptSettings(),
    val speechCorrectionWord: String? = null,
)

@Serializable
data class SpeechDraftSelection(
    val start: Int,
    val end: Int,
)

@Serializable
data class SpeechDraftContext(
    val text: String,
    val selection: SpeechDraftSelection,
)

@Serializable
data class EnvironmentSpeechPostProcessingRequest(
    val options: SpeechPostProcessingOptions,
    val transcript: String,
    val draft: SpeechDraftContext,
)

@Serializable
data class EnvironmentSpeechPostProcessingResult(
    val text: String,
)

@Serializable
data class SpeechStreamStartCommand(
    val type: String = "start",
    val options: SpeechTranscriptionOptions,
    val audioEncoding: String? = null,
    val partialText: Boolean? = null,
)

@Serializable
data class SpeechStreamFinishCommand(
    val type: String = "finish",
)

@Serializable
data class SpeechStreamText(
    val committed: String = "",
    val tentative: String = "",
) {
    val combined: String
        get() = when {
            committed.isEmpty() -> tentative
            tentative.isEmpty() -> committed
            committed.endsWith(" ") || tentative.startsWith(" ") -> committed + tentative
            else -> "$committed $tentative"
        }
}

@Serializable
data class SpeechStreamEvent(
    val type: String,
    val revision: Int? = null,
    @SerialName("text") val textPayload: kotlinx.serialization.json.JsonElement? = null,
    val message: String? = null,
) {
    fun asStreamText(): SpeechStreamText? {
        val obj = textPayload as? kotlinx.serialization.json.JsonObject ?: return null
        return runCatching {
            T3Json.instance.decodeFromJsonElement(SpeechStreamText.serializer(), obj)
        }.getOrNull()
    }

    fun asFinishedText(): String? {
        val prim = textPayload as? kotlinx.serialization.json.JsonPrimitive ?: return null
        return if (prim.isString) prim.content else null
    }
}

@Serializable
data class T3ApiErrorBody(
    val code: String? = null,
    val reason: String? = null,
    val message: String? = null,
    val detail: String? = null,
    val provider: String? = null,
    val credentialFailureReason: String? = null,
    val dpopFailureReason: String? = null,
    val requiredScope: String? = null,
    val requiredPermission: String? = null,
)

object T3ProtocolConstants {
    const val SPEECH_STREAM_PATH = "/ws/voice"
    const val SPEECH_SAMPLE_RATE = 16_000
    const val SPEECH_STREAM_MAX_CHUNK_BYTES = SPEECH_SAMPLE_RATE * 4 // 64,000 bytes
    const val SPEECH_MAX_OPTIONS_BYTES = 300_000

    const val GRANT_TYPE_TOKEN_EXCHANGE = "urn:ietf:params:oauth:grant-type:token-exchange"
    const val TOKEN_TYPE_BOOTSTRAP = "urn:t3:params:oauth:token-type:environment-bootstrap"
    const val TOKEN_TYPE_ACCESS = "urn:ietf:params:oauth:token-type:access_token"
}
