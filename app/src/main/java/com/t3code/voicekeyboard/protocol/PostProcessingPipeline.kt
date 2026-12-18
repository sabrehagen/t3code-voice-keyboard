package com.t3code.voicekeyboard.protocol

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable
data class PostProcessHookConfig(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val bearerToken: String = "",
    val timeoutMs: Long = 5_000L,
    val failOpen: Boolean = true,
)

@Serializable
data class LocalTextRule(
    val id: String,
    val name: String,
    val pattern: String,
    val replacement: String,
    val isRegex: Boolean = false,
    val ignoreCase: Boolean = true,
    val enabled: Boolean = true,
)

@Serializable
data class ExternalHookRequestPayload(
    val text: String,
    val rawText: String,
    val language: String = "auto",
    val serverLabel: String = "",
    val targetPackage: String = "",
    val stage: String = "post-transcribe",
)

@Serializable
data class ExternalHookResponsePayload(
    val text: String,
    val appliedHooks: List<String>? = null,
)

data class PostProcessContext(
    val rawText: String,
    val language: String = "auto",
    val serverLabel: String = "",
    val targetPackage: String = "",
    val draftText: String = "",
    val selectionStart: Int = 0,
    val selectionEnd: Int = 0,
)

data class PostProcessResult(
    val text: String,
    val warnings: List<String> = emptyList(),
)

/**
 * Composable, extensible post-processing pipeline applied to transcripts produced by T3Code:
 *
 * 1. Optional T3Code server LLM cleanup (`POST /api/voice/post-process`)
 * 2. Ordered external HTTP post-processing webhooks (e.g. `t3-voice-hook-bridge` wrapping
 *    Handy's `~/.local/share/com.pais.handy/hooks/transcription` or any custom script/service)
 * 3. On-device deterministic rules (custom find/replace or regex rules + optional sentence-start lowercasing)
 */
class PostProcessingPipeline(
    baseHttpClient: OkHttpClient? = null,
) {
    private val httpClient: OkHttpClient = (baseHttpClient ?: OkHttpClient.Builder().build())
        .newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    suspend fun run(
        context: PostProcessContext,
        t3PostProcess: (suspend (currentText: String) -> String)? = null,
        externalHooks: List<PostProcessHookConfig> = emptyList(),
        localRules: List<LocalTextRule> = emptyList(),
        lowercaseSentenceStarts: Boolean = false,
    ): PostProcessResult {
        var current = context.rawText
        if (current.isEmpty()) return PostProcessResult(current)

        val warnings = mutableListOf<String>()

        if (t3PostProcess != null) {
            current = t3PostProcess(current)
        }

        for (hook in externalHooks) {
            if (!hook.enabled || hook.url.isBlank()) continue
            try {
                current = callExternalHook(hook, current, context)
            } catch (err: Throwable) {
                if (hook.failOpen) {
                    warnings.add("${hook.name.ifBlank { "Hook" }} skipped: ${err.message ?: "failed"}")
                } else {
                    throw IOException(
                        "Post-processing hook '${hook.name.ifBlank { hook.url }}' failed: ${err.message}",
                        err,
                    )
                }
            }
        }

        current = applyLocalRules(current, localRules)
        if (lowercaseSentenceStarts) {
            current = lowercaseSentenceStarts(current)
        }

        return PostProcessResult(text = current, warnings = warnings)
    }

    suspend fun testExternalHook(
        hook: PostProcessHookConfig,
        sampleText: String,
    ): String = callExternalHook(
        hook = hook,
        currentText = sampleText,
        context = PostProcessContext(
            rawText = sampleText,
            language = "auto",
            serverLabel = "test",
            targetPackage = "com.t3code.voicekeyboard",
        ),
    )

    private suspend fun callExternalHook(
        hook: PostProcessHookConfig,
        currentText: String,
        context: PostProcessContext,
    ): String = withContext(Dispatchers.IO) {
        val timeout = hook.timeoutMs.coerceIn(500L, 60_000L)
        val client = httpClient.newBuilder()
            .connectTimeout(timeout, TimeUnit.MILLISECONDS)
            .readTimeout(timeout, TimeUnit.MILLISECONDS)
            .writeTimeout(timeout, TimeUnit.MILLISECONDS)
            .build()

        val payload = ExternalHookRequestPayload(
            text = currentText,
            rawText = context.rawText,
            language = context.language,
            serverLabel = context.serverLabel,
            targetPackage = context.targetPackage,
        )
        val jsonBody = T3Json.instance.encodeToString(ExternalHookRequestPayload.serializer(), payload)
        val reqBuilder = Request.Builder()
            .url(hook.url.trim())
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json, text/plain")

        val token = hook.bearerToken.trim()
        if (token.isNotEmpty()) {
            val headerVal = if (token.contains(' ')) token else "Bearer $token"
            reqBuilder.header("Authorization", headerVal)
        }

        client.newCall(reqBuilder.build()).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}${if (rawBody.isNotBlank()) ": ${rawBody.take(160)}" else ""}")
            }
            val contentType = response.header("Content-Type").orEmpty().lowercase()
            if (contentType.contains("application/json") || rawBody.trimStart().startsWith("{")) {
                val decoded = runCatching {
                    T3Json.instance.decodeFromString(ExternalHookResponsePayload.serializer(), rawBody)
                }.getOrNull()
                if (decoded != null) return@withContext decoded.text
            }
            rawBody
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun applyLocalRules(input: String, rules: List<LocalTextRule>): String {
            var current = input
            for (rule in rules) {
                if (!rule.enabled || rule.pattern.isEmpty()) continue
                current = if (rule.isRegex) {
                    val options = if (rule.ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
                    runCatching { Regex(rule.pattern, options).replace(current, rule.replacement) }
                        .getOrDefault(current)
                } else {
                    current.replace(rule.pattern, rule.replacement, ignoreCase = rule.ignoreCase)
                }
            }
            return current
        }

        /**
         * Lowercases the first ASCII letter of each sentence (after start-of-text or `. `, `! `, `? `),
         * matching Handy's `post-transcribe.sh` transform.
         */
        fun lowercaseSentenceStarts(input: String): String {
            if (input.isEmpty()) return input
            val sb = StringBuilder(input.length)
            var sentenceStart = true
            for (i in input.indices) {
                val ch = input[i]
                if (sentenceStart && ch in 'A'..'Z') {
                    sb.append(ch.lowercaseChar())
                    sentenceStart = false
                } else if (sentenceStart && ch in 'a'..'z') {
                    sb.append(ch)
                    sentenceStart = false
                } else {
                    sb.append(ch)
                }
                if ((ch == '.' || ch == '!' || ch == '?') && i + 1 < input.length && input[i + 1] == ' ') {
                    sentenceStart = true
                }
            }
            return sb.toString()
        }
    }
}
