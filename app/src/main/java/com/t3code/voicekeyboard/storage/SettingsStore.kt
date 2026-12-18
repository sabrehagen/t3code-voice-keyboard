package com.t3code.voicekeyboard.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.t3code.voicekeyboard.protocol.CloudSpeechProvider
import com.t3code.voicekeyboard.protocol.DpopKeyMaterial
import com.t3code.voicekeyboard.protocol.LocalTextRule
import com.t3code.voicekeyboard.protocol.PostProcessHookConfig
import com.t3code.voicekeyboard.protocol.ServerCredentials
import com.t3code.voicekeyboard.protocol.ServerProfile
import com.t3code.voicekeyboard.protocol.SpeechCustomWordEntry
import com.t3code.voicekeyboard.protocol.SpeechPostProcessingOptions
import com.t3code.voicekeyboard.protocol.SpeechPostProcessingPromptSettings
import com.t3code.voicekeyboard.protocol.SpeechTranscriptionOptions
import com.t3code.voicekeyboard.protocol.T3Json
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

@Serializable
enum class VoiceBackendEngine {
    SERVER_LOCAL,
    CLOUD_OPENAI,
    CLOUD_XAI,
    CLOUD_OPENROUTER,
    CLOUD_ELEVENLABS;

    fun toCloudProvider(): CloudSpeechProvider? = when (this) {
        SERVER_LOCAL -> null
        CLOUD_OPENAI -> CloudSpeechProvider.OPENAI
        CLOUD_XAI -> CloudSpeechProvider.XAI
        CLOUD_OPENROUTER -> CloudSpeechProvider.OPENROUTER
        CLOUD_ELEVENLABS -> CloudSpeechProvider.ELEVENLABS
    }

    fun displayName(): String = when (this) {
        SERVER_LOCAL -> "Server Local Model"
        CLOUD_OPENAI -> "OpenAI (via Server)"
        CLOUD_XAI -> "Grok Voice (via Server)"
        CLOUD_OPENROUTER -> "OpenRouter (via Server)"
        CLOUD_ELEVENLABS -> "ElevenLabs (via Server)"
    }
}

@Serializable
data class AppSettings(
    val settingsVersion: Int = CURRENT_SETTINGS_VERSION,
    val servers: List<ServerProfile> = emptyList(),
    val activeServerId: String? = null,
    val engine: VoiceBackendEngine = VoiceBackendEngine.SERVER_LOCAL,
    val openRouterModel: String = "openai/whisper-large-v3-turbo",
    val preferLiveStreaming: Boolean = true,
    val inlineComposingPreview: Boolean = false,
    val language: String = "auto",
    val translateToEnglish: Boolean = false,
    val removeFillerWords: Boolean = true,
    val silenceFiltering: Boolean = true,
    val enablePostProcessing: Boolean = false,
    val postProcessingCustomPrompt: String = "",
    val correctionCueWord: String = "",
    val postProcessHooks: List<PostProcessHookConfig> = emptyList(),
    val localTextRules: List<LocalTextRule> = emptyList(),
    val lowercaseSentenceStarts: Boolean = false,
    val customWords: List<SpeechCustomWordEntry> = emptyList(),
    val autoSpaceBeforeDictation: Boolean = true,
    val autoStartOnKeyboardOpen: Boolean = true,
    val autoSwitchBackAfterDictation: Boolean = false,
    val hapticFeedback: Boolean = true,
) {
    companion object {
        const val CURRENT_SETTINGS_VERSION = 2
    }
    val activeServer: ServerProfile?
        get() = servers.firstOrNull { it.id == activeServerId } ?: servers.firstOrNull()

    fun toTranscriptionOptions(): SpeechTranscriptionOptions = SpeechTranscriptionOptions(
        speechLanguage = language.ifBlank { "auto" },
        speechTranslateToEnglish = translateToEnglish,
        speechCustomWords = customWords,
        speechRemoveFillerWords = removeFillerWords,
        speechCorrectionWord = correctionCueWord.trim().takeIf { it.isNotEmpty() },
        speechSilenceFiltering = silenceFiltering,
    )

    fun toPostProcessingOptions(): SpeechPostProcessingOptions {
        val custom = postProcessingCustomPrompt.trim()
        return SpeechPostProcessingOptions(
            speechCustomWords = customWords,
            speechPostProcessingPrompt = if (custom.isNotEmpty()) {
                SpeechPostProcessingPromptSettings(mode = "custom", customInstructions = custom)
            } else {
                SpeechPostProcessingPromptSettings(mode = "default", customInstructions = "")
            },
            speechCorrectionWord = correctionCueWord.trim().takeIf { it.isNotEmpty() },
        )
    }
}

/**
 * Persists [AppSettings] and the device's DPoP P-256 keypair encrypted at rest using
 * an Android KeyStore AES-256-GCM key.
 */
class SettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val keyLock = Any()

    @Volatile private var cachedDpopKey: DpopKeyMaterial? = null

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    fun current(): AppSettings = _settings.value

    fun update(transform: (AppSettings) -> AppSettings) {
        synchronized(this) {
            val next = transform(_settings.value)
            saveSettings(next)
            _settings.value = next
        }
    }

    fun upsertServer(profile: ServerProfile, makeActive: Boolean = true) {
        update { state ->
            val filtered = state.servers.filterNot { it.id == profile.id }
            val updated = filtered + profile
            state.copy(
                servers = updated,
                activeServerId = if (makeActive || state.activeServerId == null) profile.id else state.activeServerId,
            )
        }
    }

    fun updateServerCredentials(serverId: String, credentials: ServerCredentials) {
        update { state ->
            state.copy(
                servers = state.servers.map { srv ->
                    if (srv.id == serverId) srv.copy(credentials = credentials) else srv
                },
            )
        }
    }

    fun removeServer(serverId: String) {
        update { state ->
            val remaining = state.servers.filterNot { it.id == serverId }
            val nextActive = if (state.activeServerId == serverId) {
                remaining.firstOrNull()?.id
            } else {
                state.activeServerId
            }
            state.copy(servers = remaining, activeServerId = nextActive)
        }
    }

    fun selectServer(serverId: String) {
        update { state ->
            if (state.servers.any { it.id == serverId }) {
                state.copy(activeServerId = serverId)
            } else {
                state
            }
        }
    }

    fun getOrCreateDpopKey(): DpopKeyMaterial {
        cachedDpopKey?.let { return it }
        synchronized(keyLock) {
            cachedDpopKey?.let { return it }
            val existing = readEncryptedString(KEY_DPOP_MATERIAL)?.let { encoded ->
                runCatching { DpopKeyMaterial.fromEncodedString(encoded) }.getOrNull()
            }
            if (existing != null) {
                cachedDpopKey = existing
                return existing
            }
            val generated = DpopKeyMaterial.generate()
            writeEncryptedString(KEY_DPOP_MATERIAL, generated.toEncodedString())
            cachedDpopKey = generated
            return generated
        }
    }

    private fun loadSettings(): AppSettings {
        val raw = readEncryptedString(KEY_SETTINGS_JSON) ?: return AppSettings()
        val decoded = runCatching {
            T3Json.instance.decodeFromString(AppSettings.serializer(), raw)
        }.getOrDefault(AppSettings())
        // Migrate v1 configs (where settingsVersion was absent and autoStart defaulted to false)
        if (!raw.contains("\"settingsVersion\"") || decoded.settingsVersion < AppSettings.CURRENT_SETTINGS_VERSION) {
            val migrated = decoded.copy(
                settingsVersion = AppSettings.CURRENT_SETTINGS_VERSION,
                autoStartOnKeyboardOpen = true,
            )
            saveSettings(migrated)
            return migrated
        }
        return decoded
    }

    private fun saveSettings(settings: AppSettings) {
        val json = T3Json.instance.encodeToString(AppSettings.serializer(), settings)
        writeEncryptedString(KEY_SETTINGS_JSON, json)
    }

    private fun readEncryptedString(prefKey: String): String? {
        val stored = prefs.getString(prefKey, null) ?: return null
        return runCatching {
            if (stored.startsWith(ENC_PREFIX)) {
                val parts = stored.removePrefix(ENC_PREFIX).split(":", limit = 2)
                if (parts.size != 2) return null
                val iv = Base64.decode(parts[0], Base64.NO_WRAP)
                val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)
                val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(128, iv))
                String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
            } else {
                stored
            }
        }.getOrNull()
    }

    private fun writeEncryptedString(prefKey: String, plaintext: String) {
        val encoded = runCatching {
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
            val ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            val ctB64 = Base64.encodeToString(
                cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8)),
                Base64.NO_WRAP,
            )
            "$ENC_PREFIX$ivB64:$ctB64"
        }.getOrElse {
            // Fallback only if KeyStore is unavailable on an unusual ROM
            plaintext
        }
        prefs.edit().putString(prefKey, encoded).apply()
    }

    private fun getOrCreateMasterKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(MASTER_KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                MASTER_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "t3_voice_keyboard_secure_prefs"
        private const val KEY_SETTINGS_JSON = "settings_v1"
        private const val KEY_DPOP_MATERIAL = "dpop_p256_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val MASTER_KEY_ALIAS = "t3_voice_keyboard_aes_master_v1"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val ENC_PREFIX = "enc1:"
    }
}
