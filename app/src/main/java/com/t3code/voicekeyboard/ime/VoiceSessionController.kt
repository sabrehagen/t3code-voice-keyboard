package com.t3code.voicekeyboard.ime

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.t3code.voicekeyboard.audio.PcmAudioRecorder
import com.t3code.voicekeyboard.protocol.EnvironmentSpeechStatus
import com.t3code.voicekeyboard.protocol.PostProcessContext
import com.t3code.voicekeyboard.protocol.PostProcessingPipeline
import com.t3code.voicekeyboard.protocol.ServerProfile
import com.t3code.voicekeyboard.protocol.SpeechStreamText
import com.t3code.voicekeyboard.protocol.T3SpeechStreamSession
import com.t3code.voicekeyboard.protocol.T3VoiceClient
import com.t3code.voicekeyboard.storage.AppSettings
import com.t3code.voicekeyboard.storage.SettingsStore
import com.t3code.voicekeyboard.storage.VoiceBackendEngine
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed class VoiceKeyboardState {
    data class Idle(
        val statusHint: String = "Tap or hold mic to dictate",
        val lastWarning: String? = null,
    ) : VoiceKeyboardState()

    data class Recording(
        val durationMs: Long = 0L,
        val meteringDb: Double = -160.0,
        val isStreaming: Boolean = false,
        val committedText: String = "",
        val tentativeText: String = "",
    ) : VoiceKeyboardState() {
        val previewText: String
            get() = SpeechStreamText(committedText, tentativeText).combined
    }

    data class Processing(
        val stage: String = "Transcribing…",
        val partialPreview: String = "",
    ) : VoiceKeyboardState()

    data class Error(
        val message: String,
        val canRetry: Boolean = false,
        val needsMicPermission: Boolean = false,
        val needsServerSetup: Boolean = false,
    ) : VoiceKeyboardState()
}

data class DraftSnapshot(
    val text: String = "",
    val selectionStart: Int = 0,
    val selectionEnd: Int = 0,
    val targetPackage: String = "",
)

/**
 * Coordinates microphone capture, optional live WebSocket streaming (`/ws/voice`),
 * automatic batch fallback (`/api/voice/transcribe` or `/api/voice/cloud/:provider/transcribe`),
 * and the extensible [PostProcessingPipeline] (T3 LLM + external hooks like Handy + local rules).
 */
class VoiceSessionController(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val voiceClient: T3VoiceClient,
    private val postProcessingPipeline: PostProcessingPipeline,
    private val onPartialPreview: (String) -> Unit,
    private val onCommitTranscript: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recorder = PcmAudioRecorder()

    private val _state = MutableStateFlow<VoiceKeyboardState>(VoiceKeyboardState.Idle())
    val state: StateFlow<VoiceKeyboardState> = _state.asStateFlow()

    @Volatile private var cachedStatusServerId: String? = null
    @Volatile private var cachedSpeechStatus: EnvironmentSpeechStatus? = null
    @Volatile private var lastPrewarmElapsedMs: Long = 0L
    @Volatile private var lastPrewarmServerId: String? = null

    private var activeStream: T3SpeechStreamSession? = null
    private var streamConnectJob: Job? = null
    private var processingJob: Job? = null
    private var streamFailed = false
    private val preStreamLock = Any()
    private val preStreamBuffer = ByteArrayOutputStream()
    private var streamAttached = false

    @Volatile private var lastRecordedPcm: ByteArray? = null
    @Volatile private var lastDraftSnapshot: DraftSnapshot = DraftSnapshot()

    fun cachedModelName(serverId: String?): String? {
        if (serverId == null || serverId != cachedStatusServerId) return null
        return cachedSpeechStatus?.model
    }

    /** Opportunistically fetches speech status and prewarms the server's local model on keyboard open. */
    fun prewarmActiveServer() {
        val settings = settingsStore.current()
        val server = settings.activeServer ?: return
        if (settings.engine != VoiceBackendEngine.SERVER_LOCAL) return

        val now = SystemClock.elapsedRealtime()
        if (lastPrewarmServerId == server.id && now - lastPrewarmElapsedMs < PREWARM_INTERVAL_MS) {
            return
        }
        lastPrewarmServerId = server.id
        lastPrewarmElapsedMs = now

        scope.launch {
            runCatching {
                val status = voiceClient.getSpeechStatus(server)
                cachedStatusServerId = server.id
                cachedSpeechStatus = status
                if (
                    status.supported &&
                    status.supportsConcurrentPreparation == true &&
                    status.state != "missing-model" &&
                    status.modelUnloadTimeout != "immediately"
                ) {
                    voiceClient.prepareModel(server)
                }
            }.onFailure {
                // Allow retry sooner if prewarm failed while server was waking up
                if (lastPrewarmServerId == server.id) {
                    lastPrewarmElapsedMs = 0L
                }
            }
        }
    }

    fun startRecording(draft: DraftSnapshot) {
        if (recorder.isRecording || processingJob?.isActive == true) return

        val hasMic = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            _state.value = VoiceKeyboardState.Error(
                message = "Microphone permission is required for voice input.",
                needsMicPermission = true,
            )
            return
        }

        val settings = settingsStore.current()
        val server = settings.activeServer
        if (server == null) {
            _state.value = VoiceKeyboardState.Error(
                message = "Connect a T3Code server first.",
                needsServerSetup = true,
            )
            return
        }

        lastDraftSnapshot = draft
        streamFailed = false
        streamAttached = false
        synchronized(preStreamLock) { preStreamBuffer.reset() }
        activeStream?.cancel()
        activeStream = null
        streamConnectJob?.cancel()

        _state.value = VoiceKeyboardState.Recording()

        val shouldTryStream = settings.engine == VoiceBackendEngine.SERVER_LOCAL && settings.preferLiveStreaming
        if (shouldTryStream) {
            streamConnectJob = scope.launch {
                tryOpenLiveStream(server, settings)
            }
        }

        recorder.start(
            scope = scope,
            onChunk = { pcm16Chunk, db, durationMs ->
                val currentStream = synchronized(preStreamLock) {
                    if (streamAttached && !streamFailed) {
                        activeStream
                    } else if (shouldTryStream && !streamFailed) {
                        preStreamBuffer.write(pcm16Chunk)
                        null
                    } else {
                        null
                    }
                }
                currentStream?.feedPcm16(pcm16Chunk)

                val prev = _state.value
                if (prev is VoiceKeyboardState.Recording) {
                    _state.value = prev.copy(
                        durationMs = durationMs,
                        meteringDb = db,
                        isStreaming = streamAttached && !streamFailed,
                    )
                }
            },
            onFinished = { pcmResult ->
                handleRecordingFinished(pcmResult, server, settings)
            },
        )
    }

    fun stopAndTranscribe() {
        if (!recorder.isRecording) return
        val preview = (_state.value as? VoiceKeyboardState.Recording)?.previewText.orEmpty()
        _state.value = VoiceKeyboardState.Processing(
            stage = "Transcribing…",
            partialPreview = preview,
        )
        recorder.stop()
    }

    fun cancelRecordingOrProcessing() {
        recorder.cancel()
        streamConnectJob?.cancel()
        streamConnectJob = null
        activeStream?.cancel()
        activeStream = null
        processingJob?.cancel()
        processingJob = null
        synchronized(preStreamLock) { preStreamBuffer.reset() }
        streamAttached = false
        onPartialPreview("")
        _state.value = VoiceKeyboardState.Idle()
    }

    fun retryLastRecording() {
        val pcm = lastRecordedPcm ?: return
        val settings = settingsStore.current()
        val server = settings.activeServer ?: run {
            _state.value = VoiceKeyboardState.Error(
                message = "Connect a T3Code server first.",
                needsServerSetup = true,
            )
            return
        }
        processingJob?.cancel()
        processingJob = scope.launch {
            transcribeAndPostProcessBatch(pcm, server, settings)
        }
    }

    fun clearError() {
        if (_state.value is VoiceKeyboardState.Error) {
            _state.value = VoiceKeyboardState.Idle()
        }
    }

    fun destroy() {
        cancelRecordingOrProcessing()
        scope.cancel()
    }

    private suspend fun tryOpenLiveStream(server: ServerProfile, settings: AppSettings) {
        val status = runCatching {
            if (cachedStatusServerId == server.id && cachedSpeechStatus != null) {
                cachedSpeechStatus!!
            } else {
                voiceClient.getSpeechStatus(server).also {
                    cachedStatusServerId = server.id
                    cachedSpeechStatus = it
                }
            }
        }.getOrNull()

        if (status == null || !status.supported || status.state == "missing-model") {
            streamFailed = true
            return
        }
        val canStream = status.supportsStreaming || status.supportsBufferedStreaming == true
        if (!canStream) {
            streamFailed = true
            return
        }

        val options = settings.toTranscriptionOptions()
        try {
            val session = voiceClient.openSpeechStream(
                profile = server,
                options = options,
                supportsStreamPcm16 = status.supportsStreamPcm16 == true,
                partialText = true,
                onPartialText = { text ->
                    scope.launch {
                        val current = _state.value
                        if (current is VoiceKeyboardState.Recording) {
                            val updated = current.copy(
                                isStreaming = true,
                                committedText = text.committed,
                                tentativeText = text.tentative,
                            )
                            _state.value = updated
                            onPartialPreview(updated.previewText)
                        }
                    }
                },
                onError = {
                    // Mark stream failed so we transparently fall back to batch upload using full PCM buffer
                    synchronized(preStreamLock) {
                        streamFailed = true
                        streamAttached = false
                    }
                },
            )
            synchronized(preStreamLock) {
                if (!recorder.isRecording || streamFailed) {
                    session.cancel()
                    return
                }
                activeStream = session
                streamAttached = true
                val buffered = preStreamBuffer.toByteArray()
                preStreamBuffer.reset()
                if (buffered.isNotEmpty()) {
                    session.feedPcm16(buffered)
                }
            }
        } catch (_: Throwable) {
            synchronized(preStreamLock) {
                streamFailed = true
                streamAttached = false
                preStreamBuffer.reset()
            }
        }
    }

    private fun handleRecordingFinished(
        pcmResult: Result<ByteArray>,
        server: ServerProfile,
        settings: AppSettings,
    ) {
        streamConnectJob?.cancel()
        streamConnectJob = null

        val pcmBytes = pcmResult.getOrElse { err ->
            activeStream?.cancel()
            activeStream = null
            if (err is CancellationException) {
                _state.value = VoiceKeyboardState.Idle()
            } else {
                _state.value = VoiceKeyboardState.Error(
                    message = err.message ?: "Microphone capture failed.",
                    canRetry = false,
                )
            }
            return
        }

        if (pcmBytes.size < MIN_AUDIO_BYTES) {
            activeStream?.cancel()
            activeStream = null
            onPartialPreview("")
            _state.value = VoiceKeyboardState.Idle(statusHint = "Recording too short — hold or tap longer")
            return
        }

        lastRecordedPcm = pcmBytes
        val liveSession = synchronized(preStreamLock) {
            val s = if (streamAttached && !streamFailed) activeStream else null
            activeStream = null
            streamAttached = false
            preStreamBuffer.reset()
            s
        }

        processingJob = scope.launch {
            val rawTranscript: String = if (liveSession != null) {
                try {
                    liveSession.finish()
                } catch (_: Throwable) {
                    // Live stream failed — fall back cleanly to HTTP batch transcription!
                    _state.value = VoiceKeyboardState.Processing(stage = "Uploading audio…")
                    runCatching {
                        transcribeBatchRaw(pcmBytes, server, settings)
                    }.getOrElse { err ->
                        handleTranscriptionFailure(err)
                        return@launch
                    }
                }
            } else {
                runCatching {
                    transcribeBatchRaw(pcmBytes, server, settings)
                }.getOrElse { err ->
                    handleTranscriptionFailure(err)
                    return@launch
                }
            }

            runPostProcessingAndCommit(rawTranscript, server, settings)
        }
    }

    private suspend fun transcribeAndPostProcessBatch(
        pcmBytes: ByteArray,
        server: ServerProfile,
        settings: AppSettings,
    ) {
        _state.value = VoiceKeyboardState.Processing(stage = "Transcribing…")
        val rawTranscript = runCatching {
            transcribeBatchRaw(pcmBytes, server, settings)
        }.getOrElse { err ->
            handleTranscriptionFailure(err)
            return
        }
        runPostProcessingAndCommit(rawTranscript, server, settings)
    }

    private suspend fun transcribeBatchRaw(
        pcmBytes: ByteArray,
        server: ServerProfile,
        settings: AppSettings,
    ): String {
        val options = settings.toTranscriptionOptions()
        val cloudProvider = settings.engine.toCloudProvider()
        return if (cloudProvider != null) {
            val model = if (settings.engine == VoiceBackendEngine.CLOUD_OPENROUTER) {
                settings.openRouterModel.trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
            voiceClient.transcribeCloud(
                profile = server,
                provider = cloudProvider,
                pcm16Le = pcmBytes,
                options = options,
                model = model,
            )
        } else {
            voiceClient.transcribeLocal(
                profile = server,
                pcm16Le = pcmBytes,
                options = options,
            )
        }
    }

    private suspend fun runPostProcessingAndCommit(
        rawTranscript: String,
        server: ServerProfile,
        settings: AppSettings,
    ) {
        if (rawTranscript.isBlank()) {
            onPartialPreview("")
            _state.value = VoiceKeyboardState.Idle(statusHint = "No speech detected")
            return
        }

        val hasPostSteps = settings.enablePostProcessing ||
            settings.postProcessHooks.any { it.enabled && it.url.isNotBlank() } ||
            settings.localTextRules.any { it.enabled && it.pattern.isNotEmpty() } ||
            settings.lowercaseSentenceStarts

        if (hasPostSteps) {
            _state.value = VoiceKeyboardState.Processing(
                stage = "Post-processing…",
                partialPreview = rawTranscript,
            )
        }

        val draft = lastDraftSnapshot
        val outcome = runCatching {
            postProcessingPipeline.run(
                context = PostProcessContext(
                    rawText = rawTranscript,
                    language = settings.language,
                    serverLabel = server.label,
                    targetPackage = draft.targetPackage,
                    draftText = draft.text,
                    selectionStart = draft.selectionStart,
                    selectionEnd = draft.selectionEnd,
                ),
                t3PostProcess = if (settings.enablePostProcessing) {
                    { current ->
                        voiceClient.postProcessTranscript(
                            profile = server,
                            transcript = current,
                            options = settings.toPostProcessingOptions(),
                            draftText = draft.text,
                            selectionStart = draft.selectionStart,
                            selectionEnd = draft.selectionEnd,
                        )
                    }
                } else {
                    null
                },
                externalHooks = settings.postProcessHooks,
                localRules = settings.localTextRules,
                lowercaseSentenceStarts = settings.lowercaseSentenceStarts,
            )
        }.getOrElse { err ->
            handleTranscriptionFailure(err)
            return
        }

        onPartialPreview("")
        if (outcome.text.isNotEmpty()) {
            onCommitTranscript(outcome.text)
        }
        val warning = outcome.warnings.firstOrNull()
        _state.value = VoiceKeyboardState.Idle(
            statusHint = "Tap or hold mic to dictate",
            lastWarning = warning,
        )
    }

    private fun handleTranscriptionFailure(err: Throwable) {
        if (err is CancellationException) {
            _state.value = VoiceKeyboardState.Idle()
            return
        }
        onPartialPreview("")
        _state.value = VoiceKeyboardState.Error(
            message = err.message ?: "Transcription failed. Check your server connection.",
            canRetry = lastRecordedPcm != null,
        )
    }

    companion object {
        // Require at least ~150 ms of audio (4,800 bytes at 32,000 B/s)
        private const val MIN_AUDIO_BYTES = 4_800
        private const val PREWARM_INTERVAL_MS = 2 * 60_000L
    }
}
