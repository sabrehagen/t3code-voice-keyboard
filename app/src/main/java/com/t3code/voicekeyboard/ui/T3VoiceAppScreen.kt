package com.t3code.voicekeyboard.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.t3code.voicekeyboard.protocol.CloudSpeechKeys
import com.t3code.voicekeyboard.protocol.EnvironmentSpeechStatus
import com.t3code.voicekeyboard.protocol.LocalTextRule
import com.t3code.voicekeyboard.protocol.PairingTargetResolver
import com.t3code.voicekeyboard.protocol.PostProcessContext
import com.t3code.voicekeyboard.protocol.PostProcessHookConfig
import com.t3code.voicekeyboard.protocol.PostProcessingPipeline
import com.t3code.voicekeyboard.protocol.ServerProfile
import com.t3code.voicekeyboard.protocol.SpeechCustomWordEntry
import com.t3code.voicekeyboard.protocol.T3VoiceClient
import com.t3code.voicekeyboard.storage.AppSettings
import com.t3code.voicekeyboard.storage.SettingsStore
import com.t3code.voicekeyboard.storage.VoiceBackendEngine
import java.util.UUID
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun T3VoiceAppScreen(
    settingsStore: SettingsStore,
    voiceClient: T3VoiceClient,
    postProcessingPipeline: PostProcessingPipeline,
    hasMicPermission: Boolean,
    isImeEnabled: Boolean,
    incomingPairingText: String?,
    onConsumeIncomingPairingText: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onOpenImeSettings: () -> Unit,
    onShowImePicker: () -> Unit,
    onScanQrCode: () -> Unit,
) {
    val settings by settingsStore.settings.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                    ),
                    title = {
                        Column {
                            Text("T3 Voice Keyboard", fontWeight = FontWeight.SemiBold)
                            val sub = settings.activeServer?.let { "Backend: ${it.label}" }
                                ?: "No T3Code server connected"
                            Text(
                                text = sub,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        },
        bottomBar = {
            Column {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    tonalElevation = 0.dp,
                ) {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = { Icon(Icons.Default.Dns, contentDescription = null) },
                        label = { Text("Servers") },
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = { Icon(Icons.Default.AutoFixHigh, contentDescription = null) },
                        label = { Text("Hooks") },
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                        label = { Text("Voice") },
                    )
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            when (selectedTab) {
                0 -> ServersAndSetupTab(
                    settings = settings,
                    settingsStore = settingsStore,
                    voiceClient = voiceClient,
                    hasMicPermission = hasMicPermission,
                    isImeEnabled = isImeEnabled,
                    incomingPairingText = incomingPairingText,
                    onConsumeIncomingPairingText = onConsumeIncomingPairingText,
                    onRequestMicPermission = onRequestMicPermission,
                    onOpenImeSettings = onOpenImeSettings,
                    onShowImePicker = onShowImePicker,
                    onScanQrCode = onScanQrCode,
                )

                1 -> PostProcessingTab(
                    settings = settings,
                    settingsStore = settingsStore,
                    postProcessingPipeline = postProcessingPipeline,
                )

                2 -> VoiceAndKeyboardTab(
                    settings = settings,
                    settingsStore = settingsStore,
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ServersAndSetupTab(
    settings: AppSettings,
    settingsStore: SettingsStore,
    voiceClient: T3VoiceClient,
    hasMicPermission: Boolean,
    isImeEnabled: Boolean,
    incomingPairingText: String?,
    onConsumeIncomingPairingText: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onOpenImeSettings: () -> Unit,
    onShowImePicker: () -> Unit,
    onScanQrCode: () -> Unit,
) {
    val scope = rememberCoroutineScope()

    // Setup Checklist + Live Dictation Sandbox
    ZincCard(elevated = true) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Keyboard Setup", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

            SetupStepRow(
                title = "1. Microphone permission",
                done = hasMicPermission,
                actionLabel = if (hasMicPermission) "Granted" else "Grant",
                onAction = onRequestMicPermission,
            )
            SetupStepRow(
                title = "2. Enable T3 Voice Keyboard",
                done = isImeEnabled,
                actionLabel = if (isImeEnabled) "Enabled" else "Open Settings",
                onAction = onOpenImeSettings,
            )
            SetupStepRow(
                title = "3. Connect a T3Code server",
                done = settings.activeServer != null,
                actionLabel = if (settings.activeServer != null) "Connected" else "Pair below",
                enabled = false,
                onAction = {},
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = onShowImePicker) {
                    Icon(Icons.Default.Keyboard, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Switch Keyboard")
                }
            }

            var sandboxText by remember { mutableStateOf("") }
            OutlinedTextField(
                value = sandboxText,
                onValueChange = { sandboxText = it },
                label = { Text("Test dictation here (switch keyboard above)") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
                maxLines = 4,
            )
        }
    }

    // Connected Servers List
    if (settings.servers.isNotEmpty()) {
        var statusByServer by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
        var checkingServerId by remember { mutableStateOf<String?>(null) }

        ZincCard {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("T3Code Servers", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                settings.servers.forEachIndexed { idx, server ->
                    if (idx > 0) HorizontalDivider()
                    val isActive = server.id == settings.activeServer?.id
                    ServerProfileRow(
                        server = server,
                        isActive = isActive,
                        isChecking = checkingServerId == server.id,
                        statusSummary = statusByServer[server.id],
                        onSelect = { settingsStore.selectServer(server.id) },
                        onCheck = {
                            checkingServerId = server.id
                            scope.launch {
                                val summary = probeServerSummary(voiceClient, server)
                                statusByServer = statusByServer + (server.id to summary)
                                checkingServerId = null
                            }
                        },
                        onDelete = {
                            voiceClient.clearCachedCredentials(server.id)
                            settingsStore.removeServer(server.id)
                        },
                    )
                }
            }
        }
    }

    // Pair / Add Server Card
    var pairMode by remember { mutableIntStateOf(0) } // 0 = Pairing URL, 1 = Host + Code / Direct
    var pairingUrlInput by remember { mutableStateOf("") }
    var hostInput by remember { mutableStateOf("") }
    var codeInput by remember { mutableStateOf("") }
    var directTokenInput by remember { mutableStateOf("") }
    var showAdvancedToken by remember { mutableStateOf(false) }
    var pairingBusy by remember { mutableStateOf(false) }
    var pairingError by remember { mutableStateOf<String?>(null) }
    var pairingSuccess by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(incomingPairingText) {
        if (!incomingPairingText.isNullOrBlank()) {
            pairMode = 0
            pairingUrlInput = incomingPairingText
            pairingError = null
            onConsumeIncomingPairingText()
        }
    }

    ZincCard {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Add T3Code Server", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                OutlinedButton(onClick = onScanQrCode) {
                    Icon(Icons.Default.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Scan QR")
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = pairMode == 0,
                    onClick = { pairMode = 0 },
                    label = { Text("Pairing URL") },
                )
                FilterChip(
                    selected = pairMode == 1,
                    onClick = { pairMode = 1 },
                    label = { Text("Host & Code") },
                )
            }

            if (pairMode == 0) {
                OutlinedTextField(
                    value = pairingUrlInput,
                    onValueChange = { pairingUrlInput = it; pairingError = null },
                    label = { Text("T3Code Pairing URL") },
                    placeholder = { Text("t3code://pair?pairingUrl=... or http://host:3773/pair#token=...") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 4,
                )
            } else {
                OutlinedTextField(
                    value = hostInput,
                    onValueChange = { hostInput = it; pairingError = null },
                    label = { Text("Server URL") },
                    placeholder = { Text("http://100.x.y.z:3773 or https://my-t3.example.com") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = codeInput,
                    onValueChange = { codeInput = it; pairingError = null },
                    label = { Text("Pairing Code (leave blank if no-auth)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                TextButton(onClick = { showAdvancedToken = !showAdvancedToken }) {
                    Text(if (showAdvancedToken) "Hide Bearer Token" else "Or use existing Bearer token")
                }
                if (showAdvancedToken) {
                    OutlinedTextField(
                        value = directTokenInput,
                        onValueChange = { directTokenInput = it; pairingError = null },
                        label = { Text("Direct Bearer Access Token (optional)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }
            }

            if (pairingError != null) {
                Text(
                    text = pairingError!!,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (pairingSuccess != null) {
                Text(
                    text = pairingSuccess!!,
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Button(
                onClick = {
                    pairingBusy = true
                    pairingError = null
                    pairingSuccess = null
                    scope.launch {
                        runCatching {
                            val target = if (pairMode == 0) {
                                PairingTargetResolver.resolve(
                                    pairingUrl = pairingUrlInput,
                                    requireCredential = false,
                                )
                            } else {
                                PairingTargetResolver.resolve(
                                    host = hostInput,
                                    pairingCode = codeInput,
                                    requireCredential = false,
                                )
                            }
                            val profile = voiceClient.pairServer(
                                target = target,
                                directBearerToken = directTokenInput.takeIf { pairMode == 1 && it.isNotBlank() },
                            )
                            settingsStore.upsertServer(profile, makeActive = true)
                            val probe = probeServerSummary(voiceClient, profile)
                            "Paired with ${profile.label} (${profile.credentials.authMode.name}). $probe"
                        }.onSuccess { msg ->
                            pairingSuccess = msg
                            pairingUrlInput = ""
                            codeInput = ""
                            directTokenInput = ""
                        }.onFailure { err ->
                            pairingError = err.message ?: "Could not connect to server."
                        }
                        pairingBusy = false
                    }
                },
                enabled = !pairingBusy && (if (pairMode == 0) pairingUrlInput.isNotBlank() else hostInput.isNotBlank()),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (pairingBusy) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Connecting…")
                } else {
                    Text("Pair & Connect Server")
                }
            }
        }
    }
}

@Composable
private fun ServerProfileRow(
    server: ServerProfile,
    isActive: Boolean,
    isChecking: Boolean,
    statusSummary: String?,
    onSelect: () -> Unit,
    onCheck: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = isActive, onClick = onSelect)
            Column(modifier = Modifier.weight(1f)) {
                Text(server.label, fontWeight = FontWeight.Medium)
                Text(
                    text = "${server.httpBaseUrl} · ${server.credentials.authMode.name}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onCheck, enabled = !isChecking) {
                if (isChecking) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = "Test server status")
                }
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = "Remove server")
            }
        }
        if (statusSummary != null) {
            Text(
                text = statusSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 48.dp, bottom = 4.dp),
            )
        }
    }
}

@Composable
private fun SetupStepRow(
    title: String,
    done: Boolean,
    actionLabel: String,
    enabled: Boolean = true,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
            Icon(
                imageVector = if (done) Icons.Default.CheckCircle else Icons.Default.Mic,
                contentDescription = null,
                tint = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(title, style = MaterialTheme.typography.bodyMedium)
        }
        TextButton(onClick = onAction, enabled = enabled) {
            Text(actionLabel)
        }
    }
}

private suspend fun probeServerSummary(voiceClient: T3VoiceClient, server: ServerProfile): String {
    val status: EnvironmentSpeechStatus? = runCatching { voiceClient.getSpeechStatus(server) }.getOrNull()
    val cloudKeys: CloudSpeechKeys? = runCatching { voiceClient.getCloudKeys(server) }.getOrNull()
    val parts = mutableListOf<String>()
    if (status == null) {
        parts.add("Could not reach /api/voice/status")
    } else if (!status.supported) {
        parts.add("Local speech unsupported (${status.reason ?: "unavailable"})")
    } else {
        val streamLabel = if (status.supportsStreaming || status.supportsBufferedStreaming == true) "streaming" else "batch"
        parts.add("Model: ${status.model ?: status.modelId} (${status.state}, $streamLabel)")
    }
    val providers = cloudKeys?.configuredProviders().orEmpty()
    if (providers.isNotEmpty()) {
        parts.add("Cloud keys: ${providers.joinToString { it.displayName }}")
    }
    return parts.joinToString(" · ")
}

@Composable
private fun PostProcessingTab(
    settings: AppSettings,
    settingsStore: SettingsStore,
    postProcessingPipeline: PostProcessingPipeline,
) {
    val scope = rememberCoroutineScope()
    var showAddHookDialog by remember { mutableStateOf(false) }
    var showAddRuleDialog by remember { mutableStateOf(false) }

    // Pipeline Overview Card
    ZincCard(elevated = true) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Post-Processing Pipeline", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                text = "Transcripts flow in order: T3Code Speech → T3Code LLM Cleanup → External HTTP Hooks (e.g. Handy Hook Bridge) → On-Device Rules.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    // Stage 1: External HTTP Hooks (Handy / Custom Scripts)
    ZincCard {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("External Post-Processing Hooks", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "POST JSON {\"text\": \"...\"} to any hook service (such as hook-bridge wrapping Handy's hooks/transcription).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FilledTonalButton(onClick = { showAddHookDialog = true }) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Add")
                }
            }

            if (settings.postProcessHooks.isEmpty()) {
                Text(
                    text = "No external hooks configured. Run hook-bridge/t3-voice-hook-bridge.py on your machine to reuse Handy's scripts.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                settings.postProcessHooks.forEachIndexed { idx, hook ->
                    if (idx > 0) HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(hook.name.ifBlank { "Hook ${idx + 1}" }, fontWeight = FontWeight.Medium)
                            Text(
                                text = "${hook.url}${if (hook.failOpen) " · fail-open" else " · strict"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = hook.enabled,
                            onCheckedChange = { enabled ->
                                settingsStore.update { st ->
                                    st.copy(
                                        postProcessHooks = st.postProcessHooks.map {
                                            if (it.id == hook.id) it.copy(enabled = enabled) else it
                                        },
                                    )
                                }
                            },
                        )
                        IconButton(
                            onClick = {
                                settingsStore.update { st ->
                                    st.copy(postProcessHooks = st.postProcessHooks.filterNot { it.id == hook.id })
                                }
                            },
                        ) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete hook")
                        }
                    }
                }
            }
        }
    }

    // Stage 2: T3Code Built-in LLM Post-Processing
    ZincCard {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("T3Code Server LLM Cleanup", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "Calls POST /api/voice/post-process on your T3Code server before external hooks.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.enablePostProcessing,
                    onCheckedChange = { enabled ->
                        settingsStore.update { it.copy(enablePostProcessing = enabled) }
                    },
                )
            }

            if (settings.enablePostProcessing) {
                OutlinedTextField(
                    value = settings.correctionCueWord,
                    onValueChange = { word -> settingsStore.update { it.copy(correctionCueWord = word) } },
                    label = { Text("Spoken correction cue word (optional, e.g. sorry)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = settings.postProcessingCustomPrompt,
                    onValueChange = { prompt -> settingsStore.update { it.copy(postProcessingCustomPrompt = prompt) } },
                    label = { Text("Custom cleanup instructions (optional)") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 5,
                )
            }
        }
    }

    // Stage 3: On-Device Deterministic Rules
    ZincCard {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("On-Device Rules", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                FilledTonalButton(onClick = { showAddRuleDialog = true }) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Add Rule")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Lowercase sentence starts")
                    Text(
                        text = "Lowercases the first letter of each sentence (like Handy's post-transcribe.sh).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.lowercaseSentenceStarts,
                    onCheckedChange = { on -> settingsStore.update { it.copy(lowercaseSentenceStarts = on) } },
                )
            }

            settings.localTextRules.forEach { rule ->
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(rule.name.ifBlank { rule.pattern }, fontWeight = FontWeight.Medium)
                        Text(
                            text = "${if (rule.isRegex) "regex " else ""}\"${rule.pattern}\" → \"${rule.replacement}\"",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = rule.enabled,
                        onCheckedChange = { enabled ->
                            settingsStore.update { st ->
                                st.copy(
                                    localTextRules = st.localTextRules.map {
                                        if (it.id == rule.id) it.copy(enabled = enabled) else it
                                    },
                                )
                            }
                        },
                    )
                    IconButton(
                        onClick = {
                            settingsStore.update { st ->
                                st.copy(localTextRules = st.localTextRules.filterNot { it.id == rule.id })
                            }
                        },
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete rule")
                    }
                }
            }
        }
    }

    // Pipeline Live Tester Card
    var testInput by remember { mutableStateOf("Ask clawd about tilde slash dot config slash hermes") }
    var testOutput by remember { mutableStateOf<String?>(null) }
    var testWarnings by remember { mutableStateOf<List<String>>(emptyList()) }
    var testError by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }

    ZincCard {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Test Post-Processing Pipeline", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            OutlinedTextField(
                value = testInput,
                onValueChange = { testInput = it },
                label = { Text("Sample transcript") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
            )
            Button(
                onClick = {
                    testing = true
                    testError = null
                    testOutput = null
                    testWarnings = emptyList()
                    scope.launch {
                        runCatching {
                            postProcessingPipeline.run(
                                context = PostProcessContext(
                                    rawText = testInput,
                                    language = settings.language,
                                    serverLabel = settings.activeServer?.label.orEmpty(),
                                    targetPackage = "com.t3code.voicekeyboard",
                                ),
                                t3PostProcess = null,
                                externalHooks = settings.postProcessHooks,
                                localRules = settings.localTextRules,
                                lowercaseSentenceStarts = settings.lowercaseSentenceStarts,
                            )
                        }.onSuccess { result ->
                            testOutput = result.text
                            testWarnings = result.warnings
                        }.onFailure { err ->
                            testError = err.message ?: "Test failed."
                        }
                        testing = false
                    }
                },
                enabled = !testing && testInput.isNotBlank(),
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (testing) "Running…" else "Run Hooks & Rules Test")
            }
            if (testOutput != null) {
                Text("Result:", style = MaterialTheme.typography.labelMedium)
                Text(
                    text = testOutput!!,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            testWarnings.forEach { warn ->
                Text(warn, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            }
            if (testError != null) {
                Text(testError!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }

    if (showAddHookDialog) {
        AddExternalHookDialog(
            onDismiss = { showAddHookDialog = false },
            onSave = { hook ->
                settingsStore.update { st -> st.copy(postProcessHooks = st.postProcessHooks + hook) }
                showAddHookDialog = false
            },
        )
    }

    if (showAddRuleDialog) {
        AddLocalRuleDialog(
            onDismiss = { showAddRuleDialog = false },
            onSave = { rule ->
                settingsStore.update { st -> st.copy(localTextRules = st.localTextRules + rule) }
                showAddRuleDialog = false
            },
        )
    }
}

@Composable
private fun AddExternalHookDialog(
    onDismiss: () -> Unit,
    onSave: (PostProcessHookConfig) -> Unit,
) {
    var name by remember { mutableStateOf("Handy Hook") }
    var url by remember { mutableStateOf("http://") }
    var token by remember { mutableStateOf("") }
    var failOpen by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add External Hook") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Endpoint URL") },
                    placeholder = { Text("http://100.x.y.z:3884/post-process") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("Bearer Token (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Fail-open if unreachable", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = failOpen, onCheckedChange = { failOpen = it })
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        PostProcessHookConfig(
                            id = UUID.randomUUID().toString(),
                            name = name.trim().ifEmpty { "External Hook" },
                            url = url.trim(),
                            enabled = true,
                            bearerToken = token.trim(),
                            failOpen = failOpen,
                        ),
                    )
                },
                enabled = url.trim().startsWith("http://") || url.trim().startsWith("https://"),
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun AddLocalRuleDialog(
    onDismiss: () -> Unit,
    onSave: (LocalTextRule) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var pattern by remember { mutableStateOf("") }
    var replacement by remember { mutableStateOf("") }
    var isRegex by remember { mutableStateOf(false) }
    var ignoreCase by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add On-Device Rule") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Label (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = pattern,
                    onValueChange = { pattern = it },
                    label = { Text("Find pattern") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = replacement,
                    onValueChange = { replacement = it },
                    label = { Text("Replace with") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Use Regex")
                    Switch(checked = isRegex, onCheckedChange = { isRegex = it })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Case-insensitive")
                    Switch(checked = ignoreCase, onCheckedChange = { ignoreCase = it })
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        LocalTextRule(
                            id = UUID.randomUUID().toString(),
                            name = name.trim(),
                            pattern = pattern,
                            replacement = replacement,
                            isRegex = isRegex,
                            ignoreCase = ignoreCase,
                            enabled = true,
                        ),
                    )
                },
                enabled = pattern.isNotEmpty(),
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceAndKeyboardTab(
    settings: AppSettings,
    settingsStore: SettingsStore,
) {
    // Engine selector
    ZincCard {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Transcription Engine on Server", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            VoiceBackendEngine.entries.forEach { engine ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = settings.engine == engine,
                        onClick = { settingsStore.update { it.copy(engine = engine) } },
                    )
                    Text(engine.displayName())
                }
            }
            if (settings.engine == VoiceBackendEngine.CLOUD_OPENROUTER) {
                OutlinedTextField(
                    value = settings.openRouterModel,
                    onValueChange = { m -> settingsStore.update { it.copy(openRouterModel = m) } },
                    label = { Text("OpenRouter transcription model") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    // Recognition options
    ZincCard {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Recognition Options", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

            Text("Language", style = MaterialTheme.typography.labelLarge)
            val languages = listOf("auto", "en", "es", "fr", "de", "it", "pt", "ja", "ko", "zh", "ru", "nl")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                languages.forEach { lang ->
                    FilterChip(
                        selected = settings.language == lang,
                        onClick = { settingsStore.update { it.copy(language = lang) } },
                        label = { Text(if (lang == "auto") "Auto" else lang.uppercase()) },
                    )
                }
            }

            ToggleRow(
                title = "Live WebSocket streaming",
                subtitle = "Streams audio to /ws/voice when the server model supports it; falls back to batch automatically.",
                checked = settings.preferLiveStreaming,
                onCheckedChange = { on -> settingsStore.update { it.copy(preferLiveStreaming = on) } },
            )
            ToggleRow(
                title = "Inline live composing preview",
                subtitle = "Write live partial text directly into the active text box while speaking.",
                checked = settings.inlineComposingPreview,
                onCheckedChange = { on -> settingsStore.update { it.copy(inlineComposingPreview = on) } },
            )
            ToggleRow(
                title = "Remove filler words",
                subtitle = "Strip hesitation sounds like um/uh on the server.",
                checked = settings.removeFillerWords,
                onCheckedChange = { on -> settingsStore.update { it.copy(removeFillerWords = on) } },
            )
            ToggleRow(
                title = "Silence filtering",
                subtitle = "Filter silent segments before recognition.",
                checked = settings.silenceFiltering,
                onCheckedChange = { on -> settingsStore.update { it.copy(silenceFiltering = on) } },
            )
            ToggleRow(
                title = "Translate speech to English",
                subtitle = "When supported by the server's active model.",
                checked = settings.translateToEnglish,
                onCheckedChange = { on -> settingsStore.update { it.copy(translateToEnglish = on) } },
            )
        }
    }

    // Custom vocabulary dictionary
    var newTerm by remember { mutableStateOf("") }
    var newAliases by remember { mutableStateOf("") }
    ZincCard {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Custom Vocabulary", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                text = "Sent in speechCustomWords to steer recognition and apply spelling aliases on the T3Code server.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = newTerm,
                    onValueChange = { newTerm = it },
                    label = { Text("Term (e.g. Claude)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = newAliases,
                    onValueChange = { newAliases = it },
                    label = { Text("Aliases (comma-sep)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            FilledTonalButton(
                onClick = {
                    val term = newTerm.trim()
                    if (term.isNotEmpty()) {
                        val aliases = newAliases.split(',')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .take(8)
                        settingsStore.update { st ->
                            st.copy(customWords = st.customWords + SpeechCustomWordEntry(term, aliases))
                        }
                        newTerm = ""
                        newAliases = ""
                    }
                },
                enabled = newTerm.isNotBlank(),
            ) {
                Text("Add Word")
            }

            settings.customWords.forEachIndexed { index, entry ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val aliasSuffix = if (entry.aliases.isNotEmpty()) " (${entry.aliases.joinToString(", ")})" else ""
                    Text("${entry.term}$aliasSuffix", style = MaterialTheme.typography.bodyMedium)
                    IconButton(
                        onClick = {
                            settingsStore.update { st ->
                                st.copy(customWords = st.customWords.filterIndexed { i, _ -> i != index })
                            }
                        },
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete word")
                    }
                }
            }
        }
    }

    // Keyboard Behavior
    ZincCard {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Keyboard Behavior", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            ToggleRow(
                title = "Auto-insert space before dictation",
                subtitle = "Adds a leading space when dictating after existing text.",
                checked = settings.autoSpaceBeforeDictation,
                onCheckedChange = { on -> settingsStore.update { it.copy(autoSpaceBeforeDictation = on) } },
            )
            ToggleRow(
                title = "Auto-start recording on keyboard open",
                subtitle = "Start listening immediately when switching to T3 Voice Keyboard.",
                checked = settings.autoStartOnKeyboardOpen,
                onCheckedChange = { on -> settingsStore.update { it.copy(autoStartOnKeyboardOpen = on) } },
            )
            ToggleRow(
                title = "Auto-switch back after dictation",
                subtitle = "Return to your previous keyboard automatically after inserting text.",
                checked = settings.autoSwitchBackAfterDictation,
                onCheckedChange = { on -> settingsStore.update { it.copy(autoSwitchBackAfterDictation = on) } },
            )
            ToggleRow(
                title = "Haptic feedback",
                subtitle = "Subtle vibration on mic tap and utility keys.",
                checked = settings.hapticFeedback,
                onCheckedChange = { on -> settingsStore.update { it.copy(hapticFeedback = on) } },
            )
        }
    }
}

@Composable
private fun ZincCard(
    elevated: Boolean = false,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (elevated) {
                MaterialTheme.colorScheme.surfaceContainerHigh
            } else {
                MaterialTheme.colorScheme.surfaceContainer
            },
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        content()
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
