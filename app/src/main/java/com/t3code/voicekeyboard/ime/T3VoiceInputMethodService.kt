package com.t3code.voicekeyboard.ime

import android.Manifest
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.t3code.voicekeyboard.R
import com.t3code.voicekeyboard.T3VoiceApplication
import com.t3code.voicekeyboard.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Standalone Android Voice Input Method (IME) styled after Classic Google Voice Typing:
 * - Native Dark/Light palette with Material You accent tint on Android 12+
 * - Clean borderless top strip (status/live preview + undo/cancel/settings)
 * - Spacious center stage: Backspace | Centered Mic FAB with concentric voice halo | Enter/Send
 * - Clean bottom punctuation & space bar with proper nav-bar insets
 */
class T3VoiceInputMethodService : InputMethodService() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var controller: VoiceSessionController
    private var lastCommittedLength: Int = 0
    private var currentImeAction: Int = EditorInfo.IME_ACTION_NONE
    private var currentTargetPackage: String = ""
    private var keyboardWasHidden: Boolean = true
    private var lastMicVisualMode: Int = -1 // 0=idle, 1=recording, 2=processing

    // Views
    private var statusText: TextView? = null
    private var actionChip: TextView? = null
    private var undoOrCancelBtn: ImageButton? = null
    private var voiceHaloView: VoiceHaloView? = null
    private var micButton: ImageButton? = null
    private var micSpinner: ProgressBar? = null
    private var enterButton: ImageButton? = null

    // Theme colors (Google Voice native Dark / Light + Android 12+ Dynamic Color accent)
    private var surfaceBg = 0
    private var keyBg = 0
    private var sideKeyBg = 0
    private var micIdleBg = 0
    private var micIdleIcon = 0
    private var micActiveBg = 0
    private var micActiveIcon = 0
    private var primaryText = 0
    private var secondaryText = 0
    private var rippleColor = 0
    private var errorColor = 0

    // Hold-to-talk vs tap-to-toggle tracking
    private var micDownTimeMs: Long = 0L
    private var micStartedByDown = false

    // Backspace long-press repeat
    private val backspaceRepeat = object : Runnable {
        override fun run() {
            performBackspace()
            handler.postDelayed(this, 55L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val app = application as T3VoiceApplication
        controller = VoiceSessionController(
            context = this,
            settingsStore = app.settingsStore,
            voiceClient = app.voiceClient,
            postProcessingPipeline = app.postProcessingPipeline,
            onPartialPreview = { preview ->
                val settings = app.settingsStore.current()
                if (settings.inlineComposingPreview) {
                    currentInputConnection?.let { ic ->
                        if (preview.isEmpty()) {
                            ic.finishComposingText()
                        } else {
                            ic.setComposingText(preview, 1)
                        }
                    }
                }
            },
            onCommitTranscript = { text ->
                commitTranscriptToTarget(text)
            },
        )
    }

    override fun onCreateInputView(): View {
        resolveColors()
        lastMicVisualMode = -1
        val root = buildKeyboardView()

        val app = application as T3VoiceApplication
        uiScope.launch {
            controller.state.collect { state -> renderState(state) }
        }
        uiScope.launch {
            app.settingsStore.settings.collect {
                if (controller.state.value is VoiceKeyboardState.Idle) {
                    renderState(controller.state.value)
                }
            }
        }

        renderState(controller.state.value)
        return root
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        currentTargetPackage = info?.packageName.orEmpty()
        currentImeAction = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        updateEnterKeyDescription()

        controller.prewarmActiveServer()

        val app = application as T3VoiceApplication
        val settings = app.settingsStore.current()
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val shouldAutoStart = settings.autoStartOnKeyboardOpen &&
            (keyboardWasHidden || !restarting) &&
            settings.activeServer != null &&
            hasMic &&
            controller.state.value is VoiceKeyboardState.Idle
        keyboardWasHidden = false
        if (shouldAutoStart) {
            controller.startRecording(captureDraftSnapshot())
        }
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        keyboardWasHidden = true
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        keyboardWasHidden = true
        handler.removeCallbacks(backspaceRepeat)
        if (controller.state.value is VoiceKeyboardState.Recording) {
            controller.cancelRecordingOrProcessing()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        controller.destroy()
        uiScope.cancel()
    }

    private fun resolveColors() {
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

        if (isDark) {
            surfaceBg = 0xFF202124.toInt()
            keyBg = 0xFF303134.toInt()
            sideKeyBg = 0xFF303134.toInt()
            micIdleBg = 0xFF3C4043.toInt()
            micIdleIcon = 0xFFE8EAED.toInt()
            micActiveBg = dynamicAccentOr(0xFF8AB4F8.toInt(), dark = true)
            micActiveIcon = 0xFF202124.toInt()
            primaryText = 0xFFE8EAED.toInt()
            secondaryText = 0xFF9AA0A6.toInt()
            rippleColor = 0x33FFFFFF
            errorColor = 0xFFF28B82.toInt()
        } else {
            surfaceBg = 0xFFF1F3F4.toInt()
            keyBg = 0xFFFFFFFF.toInt()
            sideKeyBg = 0xFFE4E7EB.toInt()
            micIdleBg = 0xFFFFFFFF.toInt()
            micIdleIcon = dynamicAccentOr(0xFF1A73E8.toInt(), dark = false)
            micActiveBg = dynamicAccentOr(0xFF1A73E8.toInt(), dark = false)
            micActiveIcon = 0xFFFFFFFF.toInt()
            primaryText = 0xFF202124.toInt()
            secondaryText = 0xFF5F6368.toInt()
            rippleColor = 0x22000000
            errorColor = 0xFFD93025.toInt()
        }
    }

    private fun dynamicAccentOr(fallback: Int, dark: Boolean): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return fallback
        return runCatching {
            val resId = if (dark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600
            ContextCompat.getColor(this, resId)
        }.getOrDefault(fallback)
    }

    private fun buildKeyboardView(): LinearLayout {
        val padH = dp(12)
        val padTop = dp(8)
        val padBottom = dp(12)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setBackgroundColor(surfaceBg)
            setPadding(padH, padTop, padH, padBottom)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        // Lift IME cleanly above Android's navigation bar / system switcher bar
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            view.setPadding(padH, padTop, padH, padBottom + navBottom)
            insets
        }

        // 1. Clean Top Strip: subtle status/preview text on left, borderless icons on right
        val topStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(38),
            )
            setPadding(dp(4), 0, 0, 0)
        }

        val status = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(secondaryText)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            gravity = Gravity.CENTER_VERTICAL
        }
        statusText = status
        topStrip.addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val chip = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(micActiveBg)
            background = rippleRounded(0x00000000, dp(16).toFloat())
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = View.GONE
        }
        actionChip = chip
        topStrip.addView(chip, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dp(4) })

        val secondaryTopBtn = makeBorderlessIconButton(R.drawable.ic_close, "Cancel").apply {
            visibility = View.GONE
            setOnClickListener { handleTopSecondaryClick() }
        }
        undoOrCancelBtn = secondaryTopBtn
        topStrip.addView(secondaryTopBtn, LinearLayout.LayoutParams(dp(38), dp(38)))

        val settingsBtn = makeBorderlessIconButton(R.drawable.ic_settings, "Settings").apply {
            setOnClickListener {
                haptic(it)
                openCompanionSettings()
            }
        }
        topStrip.addView(settingsBtn, LinearLayout.LayoutParams(dp(38), dp(38)))
        container.addView(topStrip)

        // 2. Center Voice Stage (denser centered cluster): [ Enter ]   (( Mic FAB ))   [ Backspace ]
        val stage = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(118),
            )
            setPadding(dp(44), 0, dp(44), 0)
        }

        val halo = VoiceHaloView(this).apply {
            haloBaseColor = micActiveBg
            layoutParams = FrameLayout.LayoutParams(dp(124), dp(124), Gravity.CENTER)
        }
        voiceHaloView = halo
        stage.addView(halo)

        val micBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_mic)
            setColorFilter(micIdleIcon)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = rippleCircle(micIdleBg)
            contentDescription = "Dictate"
            elevation = dp(2).toFloat()
            setPadding(dp(17), dp(17), dp(17), dp(17))
            layoutParams = FrameLayout.LayoutParams(dp(66), dp(66), Gravity.CENTER)
            setOnTouchListener { view, event -> handleMicTouch(view, event) }
        }
        micButton = micBtn
        stage.addView(micBtn)

        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.GONE
            indeterminateTintList = ColorStateList.valueOf(micActiveBg)
            layoutParams = FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER)
        }
        micSpinner = spinner
        stage.addView(spinner)

        // Enter / Send on left of mic
        val enterBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_return)
            setColorFilter(primaryText)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = rippleCircle(sideKeyBg)
            contentDescription = "Enter"
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER_VERTICAL or Gravity.START)
            setOnClickListener {
                haptic(it)
                performEnterAction()
            }
        }
        enterButton = enterBtn
        stage.addView(enterBtn)

        // Backspace on right of mic (natural right-thumb reach, elevated clear of bottom-right corner)
        val backspaceBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_backspace)
            setColorFilter(primaryText)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = rippleCircle(sideKeyBg)
            contentDescription = "Backspace"
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER_VERTICAL or Gravity.END)
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        haptic(v)
                        performBackspace()
                        handler.removeCallbacks(backspaceRepeat)
                        handler.postDelayed(backspaceRepeat, 380L)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        handler.removeCallbacks(backspaceRepeat)
                        true
                    }
                    else -> false
                }
            }
        }
        stage.addView(backspaceBtn)

        container.addView(stage)

        // 3. Compact Centered Bottom Strip: [ space ] [ , ] [ . ] with generous symmetric side padding
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(42),
            ).apply {
                topMargin = dp(4)
            }
            setPadding(dp(56), 0, dp(56), 0)
        }

        val spaceKey = makeNativeKey("space", isSpace = true) {
            haptic(it)
            commitLiteral(" ")
        }
        bottomRow.addView(
            spaceKey,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                marginEnd = dp(8)
            },
        )

        val commaKey = makeNativeKey(",") {
            haptic(it)
            commitLiteral(", ")
        }
        bottomRow.addView(
            commaKey,
            LinearLayout.LayoutParams(dp(42), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                marginEnd = dp(8)
            },
        )

        val periodKey = makeNativeKey(".") {
            haptic(it)
            commitLiteral(". ")
        }
        bottomRow.addView(
            periodKey,
            LinearLayout.LayoutParams(dp(42), LinearLayout.LayoutParams.MATCH_PARENT),
        )

        container.addView(bottomRow)
        return container
    }

    private fun handleMicTouch(view: View, event: MotionEvent): Boolean {
        val currentState = controller.state.value
        if (currentState is VoiceKeyboardState.Processing) return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                haptic(view)
                view.animate().scaleX(0.93f).scaleY(0.93f).setDuration(80).start()
                micDownTimeMs = SystemClock.elapsedRealtime()
                if (currentState is VoiceKeyboardState.Recording) {
                    micStartedByDown = false
                    controller.stopAndTranscribe()
                } else {
                    micStartedByDown = true
                    controller.startRecording(captureDraftSnapshot())
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                view.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                val heldMs = SystemClock.elapsedRealtime() - micDownTimeMs
                if (micStartedByDown && heldMs >= 450L && controller.state.value is VoiceKeyboardState.Recording) {
                    haptic(view)
                    controller.stopAndTranscribe()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                view.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                return true
            }
        }
        return false
    }

    private fun handleTopSecondaryClick() {
        when (controller.state.value) {
            is VoiceKeyboardState.Recording, is VoiceKeyboardState.Processing -> {
                undoOrCancelBtn?.let { haptic(it) }
                controller.cancelRecordingOrProcessing()
            }
            else -> {
                if (lastCommittedLength > 0) {
                    undoOrCancelBtn?.let { haptic(it) }
                    currentInputConnection?.deleteSurroundingText(lastCommittedLength, 0)
                    lastCommittedLength = 0
                    renderState(controller.state.value)
                }
            }
        }
    }

    private fun renderState(state: VoiceKeyboardState) {
        val app = application as T3VoiceApplication
        val hasServer = app.settingsStore.current().activeServer != null

        when (state) {
            is VoiceKeyboardState.Idle -> {
                voiceHaloView?.setIdle()
                if (lastMicVisualMode != 0) {
                    lastMicVisualMode = 0
                    micSpinner?.visibility = View.GONE
                    micButton?.setImageResource(R.drawable.ic_mic)
                    micButton?.setColorFilter(micIdleIcon)
                    micButton?.background = rippleCircle(micIdleBg)
                    micButton?.isEnabled = true
                }

                statusText?.setTextColor(secondaryText)
                statusText?.text = when {
                    state.lastWarning != null -> state.lastWarning
                    !hasServer -> "Connect a T3Code server in Settings"
                    else -> "Tap to speak"
                }

                if (!hasServer) {
                    actionChip?.text = "Connect"
                    actionChip?.visibility = View.VISIBLE
                    actionChip?.setOnClickListener { openCompanionSettings() }
                } else {
                    actionChip?.visibility = View.GONE
                }

                if (lastCommittedLength > 0) {
                    undoOrCancelBtn?.setImageResource(R.drawable.ic_undo)
                    undoOrCancelBtn?.contentDescription = "Undo"
                    undoOrCancelBtn?.visibility = View.VISIBLE
                } else {
                    undoOrCancelBtn?.visibility = View.GONE
                }
            }

            is VoiceKeyboardState.Recording -> {
                voiceHaloView?.pushMeteringDb(state.meteringDb)
                if (lastMicVisualMode != 1) {
                    lastMicVisualMode = 1
                    micSpinner?.visibility = View.GONE
                    micButton?.setImageResource(R.drawable.ic_mic)
                    micButton?.setColorFilter(micActiveIcon)
                    micButton?.background = rippleCircle(micActiveBg)
                    micButton?.isEnabled = true
                }

                val sec = state.durationMs / 1000L
                val timer = String.format("%d:%02d", sec / 60, sec % 60)
                val preview = state.previewText
                statusText?.setTextColor(primaryText)
                statusText?.text = if (preview.isNotBlank()) preview else "Listening… $timer"

                actionChip?.visibility = View.GONE
                undoOrCancelBtn?.setImageResource(R.drawable.ic_close)
                undoOrCancelBtn?.contentDescription = "Cancel"
                undoOrCancelBtn?.visibility = View.VISIBLE
            }

            is VoiceKeyboardState.Processing -> {
                voiceHaloView?.setProcessing()
                if (lastMicVisualMode != 2) {
                    lastMicVisualMode = 2
                    micButton?.setImageDrawable(null)
                    micButton?.background = rippleCircle(micIdleBg)
                    micButton?.isEnabled = false
                    micSpinner?.visibility = View.VISIBLE
                }

                statusText?.setTextColor(primaryText)
                statusText?.text = if (state.partialPreview.isNotBlank()) {
                    "${state.stage} ${state.partialPreview}"
                } else {
                    state.stage
                }

                actionChip?.visibility = View.GONE
                undoOrCancelBtn?.setImageResource(R.drawable.ic_close)
                undoOrCancelBtn?.contentDescription = "Cancel"
                undoOrCancelBtn?.visibility = View.VISIBLE
            }

            is VoiceKeyboardState.Error -> {
                voiceHaloView?.setIdle()
                if (lastMicVisualMode != 0) {
                    lastMicVisualMode = 0
                    micSpinner?.visibility = View.GONE
                    micButton?.setImageResource(R.drawable.ic_mic)
                    micButton?.setColorFilter(micIdleIcon)
                    micButton?.background = rippleCircle(micIdleBg)
                    micButton?.isEnabled = true
                }

                statusText?.setTextColor(errorColor)
                statusText?.text = state.message
                undoOrCancelBtn?.visibility = View.GONE

                when {
                    state.needsMicPermission -> {
                        actionChip?.text = "Allow mic"
                        actionChip?.visibility = View.VISIBLE
                        actionChip?.setOnClickListener { openCompanionSettings(requestMic = true) }
                    }
                    state.needsServerSetup -> {
                        actionChip?.text = "Connect"
                        actionChip?.visibility = View.VISIBLE
                        actionChip?.setOnClickListener { openCompanionSettings() }
                    }
                    state.canRetry -> {
                        actionChip?.text = "Retry"
                        actionChip?.visibility = View.VISIBLE
                        actionChip?.setOnClickListener { controller.retryLastRecording() }
                    }
                    else -> {
                        actionChip?.visibility = View.GONE
                    }
                }
            }
        }
    }

    private fun captureDraftSnapshot(): DraftSnapshot {
        val ic = currentInputConnection ?: return DraftSnapshot(targetPackage = currentTargetPackage)
        val extracted = runCatching {
            ic.getExtractedText(ExtractedTextRequest(), 0)
        }.getOrNull()
        val text = extracted?.text?.toString().orEmpty()
        val start = (extracted?.selectionStart ?: 0).coerceIn(0, text.length)
        val end = (extracted?.selectionEnd ?: start).coerceIn(start, text.length)
        return DraftSnapshot(
            text = text,
            selectionStart = start,
            selectionEnd = end,
            targetPackage = currentTargetPackage,
        )
    }

    private fun commitTranscriptToTarget(rawText: String) {
        val ic = currentInputConnection ?: return
        val app = application as T3VoiceApplication
        val settings = app.settingsStore.current()

        ic.finishComposingText()

        var textToCommit = rawText
        if (settings.autoSpaceBeforeDictation && textToCommit.isNotEmpty() && !textToCommit[0].isWhitespace()) {
            val charBefore = ic.getTextBeforeCursor(1, 0)?.firstOrNull()
            if (charBefore != null && !charBefore.isWhitespace() && charBefore !in "([{\"'/") {
                textToCommit = " $textToCommit"
            }
        }

        ic.commitText(textToCommit, 1)
        lastCommittedLength = textToCommit.length

        if (settings.autoSwitchBackAfterDictation) {
            handler.postDelayed({ switchToPreviousKeyboard() }, 180L)
        }
    }

    private fun commitLiteral(text: String) {
        currentInputConnection?.commitText(text, 1)
        lastCommittedLength = 0
    }

    private fun performBackspace() {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            ic.deleteSurroundingText(1, 0)
        }
        lastCommittedLength = 0
    }

    private fun performEnterAction() {
        val ic = currentInputConnection ?: return
        val handled = when (currentImeAction) {
            EditorInfo.IME_ACTION_SEND,
            EditorInfo.IME_ACTION_SEARCH,
            EditorInfo.IME_ACTION_GO,
            EditorInfo.IME_ACTION_NEXT,
            EditorInfo.IME_ACTION_DONE,
            -> ic.performEditorAction(currentImeAction)
            else -> false
        }
        if (!handled) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        }
        lastCommittedLength = 0
    }

    private fun updateEnterKeyDescription() {
        enterButton?.contentDescription = when (currentImeAction) {
            EditorInfo.IME_ACTION_SEND -> "Send"
            EditorInfo.IME_ACTION_SEARCH -> "Search"
            EditorInfo.IME_ACTION_GO -> "Go"
            EditorInfo.IME_ACTION_NEXT -> "Next"
            EditorInfo.IME_ACTION_DONE -> "Done"
            else -> "Enter"
        }
    }

    private fun switchToPreviousKeyboard() {
        val switched = runCatching { switchToPreviousInputMethod() }.getOrDefault(false)
        if (!switched) {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showInputMethodPicker()
        }
    }

    private fun openCompanionSettings(requestMic: Boolean = false) {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
            if (requestMic) putExtra(MainActivity.EXTRA_REQUEST_MIC, true)
        }

        val launched = runCatching {
            val pi = PendingIntent.getActivity(
                this,
                if (requestMic) 1002 else 1001,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val options = ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                    )
                pi.send(this, 0, null, null, null, null, options.toBundle())
            } else {
                pi.send()
            }
            true
        }.getOrDefault(false)

        if (!launched) {
            runCatching { startActivity(intent) }
        }
        requestHideSelf(0)
    }

    private fun haptic(view: View) {
        val app = application as T3VoiceApplication
        if (app.settingsStore.current().hapticFeedback) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }

    private fun makeBorderlessIconButton(iconRes: Int, description: String): ImageButton =
        ImageButton(this).apply {
            setImageResource(iconRes)
            setColorFilter(secondaryText)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = rippleCircle(0x00000000)
            contentDescription = description
            setPadding(dp(9), dp(9), dp(9), dp(9))
        }

    private fun makeNativeKey(
        label: String,
        isSpace: Boolean = false,
        onClick: (View) -> Unit,
    ): TextView = TextView(this).apply {
        text = label
        setTextColor(if (isSpace) secondaryText else primaryText)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isSpace) 13f else 18f)
        gravity = Gravity.CENTER
        background = rippleRounded(keyBg, dp(8).toFloat())
        isClickable = true
        setOnClickListener(onClick)
    }

    private fun rippleRounded(fillColor: Int, cornerRadiusPx: Float): Drawable {
        val content = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fillColor)
            cornerRadius = cornerRadiusPx
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(0xFFFFFFFF.toInt())
            cornerRadius = cornerRadiusPx
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    private fun rippleCircle(fillColor: Int): Drawable {
        val content = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFFFFFFFF.toInt())
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()
}
