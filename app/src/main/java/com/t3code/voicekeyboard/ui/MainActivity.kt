package com.t3code.voicekeyboard.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.t3code.voicekeyboard.T3VoiceApplication

class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_REQUEST_MIC = "com.t3code.voicekeyboard.EXTRA_REQUEST_MIC"
    }

    private val hasMicPermission = mutableStateOf(false)
    private val isImeEnabled = mutableStateOf(false)
    private val incomingPairingUrl = mutableStateOf<String?>(null)

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasMicPermission.value = granted
    }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents?.trim()
        if (!contents.isNullOrEmpty()) {
            incomingPairingUrl.value = contents
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        refreshSystemState()
        handleIntent(intent)

        val app = application as T3VoiceApplication
        setContent {
            val darkTheme = isSystemInDarkTheme()
            val colorScheme = if (darkTheme) {
                darkColorScheme(
                    primary = androidx.compose.ui.graphics.Color(0xFF38BDF8),
                    secondary = androidx.compose.ui.graphics.Color(0xFF818CF8),
                    background = androidx.compose.ui.graphics.Color(0xFF0B1120),
                    surface = androidx.compose.ui.graphics.Color(0xFF111827),
                    surfaceVariant = androidx.compose.ui.graphics.Color(0xFF1E293B),
                )
            } else {
                lightColorScheme(
                    primary = androidx.compose.ui.graphics.Color(0xFF0284C7),
                    secondary = androidx.compose.ui.graphics.Color(0xFF4F46E5),
                )
            }

            MaterialTheme(colorScheme = colorScheme) {
                T3VoiceAppScreen(
                    settingsStore = app.settingsStore,
                    voiceClient = app.voiceClient,
                    postProcessingPipeline = app.postProcessingPipeline,
                    hasMicPermission = hasMicPermission.value,
                    isImeEnabled = isImeEnabled.value,
                    incomingPairingText = incomingPairingUrl.value,
                    onConsumeIncomingPairingText = { incomingPairingUrl.value = null },
                    onRequestMicPermission = {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    onOpenImeSettings = {
                        startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                    },
                    onShowImePicker = {
                        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                        imm?.showInputMethodPicker()
                    },
                    onScanQrCode = {
                        val options = ScanOptions().apply {
                            setPrompt("Scan T3Code Pairing QR Code")
                            setBeepEnabled(false)
                            setOrientationLocked(false)
                            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        }
                        qrScanLauncher.launch(options)
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSystemState()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(EXTRA_REQUEST_MIC, false)) {
            if (!checkMicGranted()) {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
        if (intent.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
            if (!shared.isNullOrEmpty()) {
                incomingPairingUrl.value = shared
            }
        }
    }

    private fun refreshSystemState() {
        hasMicPermission.value = checkMicGranted()
        isImeEnabled.value = checkImeEnabled()
    }

    private fun checkMicGranted(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun checkImeEnabled(): Boolean {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return false
        return imm.enabledInputMethodList.any { it.packageName == packageName }
    }
}
