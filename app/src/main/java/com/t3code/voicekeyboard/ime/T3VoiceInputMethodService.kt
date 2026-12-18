package com.t3code.voicekeyboard.ime

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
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
 * Standalone Android Voice Input Method (IME) backed by a T3Code server and extensible
 * post-processing pipeline (T3 LLM + external hooks such as Handy + local rules).
 */
class T3VoiceInputMethodService : InputMethodService() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var controller: VoiceSessionController
    private var lastCommittedLength: Int = 0
    private var currentImeAction: Int = EditorInfo.IME_ACTION_NONE
    private var currentTargetPackage: String = ""

    // Views
    private var rootLayout: LinearLayout? = null
    private var serverPillText: TextView? = null
    private var serverStatusDot: View? = null
    private var pipelineBadgeText: TextView? = null
    private var statusPreviewText: TextView? = null
    private var actionChipButton: TextView? = null
    private var waveformView: WaveformView? = null
    private var leftSecondaryButton: ImageButton? = null
    private var micButton: ImageButton? = null
    private var micSpinner: ProgressBar? = null
    private var rightSecondaryButton: ImageButton? = null
    private var enterKeyButton: ImageButton? = null

    // Theme colors
    private var surfaceBg = 0
    private var keyBg = 0
    private var keyPressedBg = 0
    private var primaryText = 0
    private var secondaryText = 0
    private var accentColor = 0
    private var recordingRed = 0xFFEF4444.toInt()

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
        val root = buildKeyboardView()
        rootLayout = root

        val app = application as T3VoiceApplication
        uiScope.launch {
            controller.state.collect { state -> renderState(state) }
        }
        uiScope.launch {
            app.settingsStore.settings.collect { renderServerHeader() }
        }

        renderServerHeader()
        renderState(controller.state.value)
        return root
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        currentTargetPackage = info?.packageName.orEmpty()
        currentImeAction = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        updateEnterKeyDescription()
        renderServerHeader()

        controller.prewarmActiveServer()

        val app = application as T3VoiceApplication
        val settings = app.settingsStore.current()
        if (settings.autoStartOnKeyboardOpen && !restarting && controller.state.value is VoiceKeyboardState.Idle) {
            controller.startRecording(captureDraftSnapshot())
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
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
            surfaceBg = 0xFF0F172A.toInt()
            keyBg = 0xFF1E293B.toInt()
            keyPressedBg = 0xFF334155.toInt()
            primaryText = 0xFFF8FAFC.toInt()
            secondaryText = 0xFF94A3B8.toInt()
            accentColor = 0xFF38BDF8.toInt()
        } else {
            surfaceBg = 0xFFF1F5F9.toInt()
            keyBg = 0xFFFFFFFF.toInt()
            keyPressedBg = 0xFFE2E8F0.toInt()
            primaryText = 0xFF0F172A.toInt()
            secondaryText = 0xFF475569.toInt()
            accentColor = 0xFF0284C7.toInt()
        }
    }

    private fun buildKeyboardView(): LinearLayout {
        val basePadH = dp(12)
        val basePadTop = dp(10)
        val basePadBottom = dp(14)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surfaceBg)
            setPadding(basePadH, basePadTop, basePadH, basePadBottom)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        // Keep keyboard controls clear of Android's bottom navigation bar and IME switcher area
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            view.setPadding(basePadH, basePadTop, basePadH, basePadBottom + navBottom)
            insets
        }

        // 1. Header bar: Server status pill + Pipeline badge + Settings icon
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val serverPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedDrawable(keyBg, dp(16).toFloat())
            setPadding(dp(10), dp(6), dp(12), dp(6))
            isClickable = true
            setOnClickListener { cycleOrOpenServerSettings() }
        }

        val dot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(8)
            }
            background = circleDrawable(0xFF22C55E.toInt())
        }
        serverStatusDot = dot

        val serverText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(primaryText)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        serverPillText = serverText

        serverPill.addView(dot)
        serverPill.addView(serverText)

        val pillParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        }
        headerRow.addView(serverPill, pillParams)

        val hookBadge = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(accentColor)
            background = roundedDrawable(keyBg, dp(12).toFloat())
            setPadding(dp(8), dp(5), dp(8), dp(5))
            visibility = View.GONE
            setOnClickListener { openCompanionSettings() }
        }
        pipelineBadgeText = hookBadge
        headerRow.addView(
            hookBadge,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) },
        )

        val settingsBtn = makeIconKey(R.drawable.ic_settings, "Settings", dp(40)) {
            haptic(it)
            openCompanionSettings()
        }
        headerRow.addView(
            settingsBtn,
            LinearLayout.LayoutParams(dp(40), dp(40)),
        )
        container.addView(headerRow)

        // 2. Status / Live Transcript Preview Row
        val previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(6)
            }
            minimumHeight = dp(38)
        }

        val previewText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(secondaryText)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.START
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(8), dp(2))
        }
        statusPreviewText = previewText
        previewRow.addView(
            previewText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )

        val actionChip = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(0xFFFFFFFF.toInt())
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            background = roundedDrawable(accentColor, dp(14).toFloat())
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
        }
        actionChipButton = actionChip
        previewRow.addView(actionChip)
        container.addView(previewRow)

        // 3. Waveform visualizer strip
        val waveform = WaveformView(this).apply {
            idleColor = if (secondaryText == 0xFF94A3B8.toInt()) 0xFF334155.toInt() else 0xFFCBD5E1.toInt()
            activeColor = recordingRed
            processingColor = accentColor
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(36),
            ).apply {
                bottomMargin = dp(10)
            }
        }
        waveformView = waveform
        container.addView(waveform)

        // 4. Center Hero Voice Control Row (Cancel/Undo | Big Mic Button | Done/Retry)
        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(12)
            }
        }

        val leftBtn = makeCircleIconButton(R.drawable.ic_undo, "Undo", dp(48), keyBg, primaryText).apply {
            visibility = View.INVISIBLE
            setOnClickListener { handleLeftSecondaryClick() }
        }
        leftSecondaryButton = leftBtn
        heroRow.addView(
            leftBtn,
            LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(24) },
        )

        // Mic button container (overlaps spinner when processing)
        val micContainer = android.widget.FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(74), dp(74))
        }

        val micBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_mic)
            setColorFilter(0xFFFFFFFF.toInt())
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = circleDrawable(accentColor)
            contentDescription = "Dictate"
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setOnTouchListener { view, event -> handleMicTouch(view, event) }
        }
        micButton = micBtn

        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.GONE
            layoutParams = android.widget.FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER)
        }
        micSpinner = spinner

        micContainer.addView(micBtn)
        micContainer.addView(spinner)
        heroRow.addView(micContainer)

        val rightBtn = makeCircleIconButton(R.drawable.ic_retry, "Retry", dp(48), keyBg, primaryText).apply {
            visibility = View.INVISIBLE
            setOnClickListener { handleRightSecondaryClick() }
        }
        rightSecondaryButton = rightBtn
        heroRow.addView(
            rightBtn,
            LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(24) },
        )
        container.addView(heroRow)

        // 5. Bottom Utility Key Row:
        //    - No redundant bottom-left globe icon (Android already renders the system IME switcher)
        //    - Enter & Backspace positioned on the left, with right-side clearance so Android's
        //      bottom-right floating globe overlay never obstructs Enter or Delete!
        val keyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(46),
            )
            setPadding(0, 0, dp(48), 0)
        }

        val enterBtn = makeIconKey(R.drawable.ic_return, "Enter", dp(44)) {
            haptic(it)
            performEnterAction()
        }.apply {
            background = roundedDrawable(accentColor, dp(10).toFloat())
            setColorFilter(0xFFFFFFFF.toInt())
        }
        enterKeyButton = enterBtn
        keyRow.addView(enterBtn, keyParams(weight = 0f, widthDp = 52, endMarginDp = 6))

        val backspaceBtn = makeIconKey(R.drawable.ic_backspace, "Backspace", dp(44)) { }.apply {
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        haptic(v)
                        performBackspace()
                        handler.removeCallbacks(backspaceRepeat)
                        handler.postDelayed(backspaceRepeat, 380L)
                        v.background = roundedDrawable(keyPressedBg, dp(10).toFloat())
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        handler.removeCallbacks(backspaceRepeat)
                        v.background = roundedDrawable(keyBg, dp(10).toFloat())
                        true
                    }
                    else -> false
                }
            }
        }
        keyRow.addView(backspaceBtn, keyParams(weight = 0f, widthDp = 50, endMarginDp = 6))

        val commaBtn = makeTextKey(",") {
            haptic(it)
            commitLiteral(", ")
        }
        keyRow.addView(commaBtn, keyParams(weight = 0f, widthDp = 40, endMarginDp = 6))

        val spaceBtn = makeTextKey("space") {
            haptic(it)
            commitLiteral(" ")
        }
        keyRow.addView(spaceBtn, keyParams(weight = 1f, widthDp = 0, endMarginDp = 6))

        val periodBtn = makeTextKey(".") {
            haptic(it)
            commitLiteral(". ")
        }
        keyRow.addView(periodBtn, keyParams(weight = 0f, widthDp = 40, endMarginDp = 0))

        container.addView(keyRow)
        return container
    }

    private fun handleMicTouch(view: View, event: MotionEvent): Boolean {
        val currentState = controller.state.value
        if (currentState is VoiceKeyboardState.Processing) return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                haptic(view)
                view.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start()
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
                // Hold-to-talk: if held >= 450 ms, releasing stops and transcribes immediately.
                // Quick tap (< 450 ms): stays recording until tapped again!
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

    private fun handleLeftSecondaryClick() {
        when (controller.state.value) {
            is VoiceKeyboardState.Recording, is VoiceKeyboardState.Processing -> {
                leftSecondaryButton?.let { haptic(it) }
                controller.cancelRecordingOrProcessing()
            }
            else -> {
                if (lastCommittedLength > 0) {
                    leftSecondaryButton?.let { haptic(it) }
                    currentInputConnection?.deleteSurroundingText(lastCommittedLength, 0)
                    lastCommittedLength = 0
                    renderState(controller.state.value)
                }
            }
        }
    }

    private fun handleRightSecondaryClick() {
        when (val st = controller.state.value) {
            is VoiceKeyboardState.Error -> {
                if (st.canRetry) {
                    rightSecondaryButton?.let { haptic(it) }
                    controller.retryLastRecording()
                }
            }
            else -> Unit
        }
    }

    private fun renderServerHeader() {
        val app = application as T3VoiceApplication
        val settings = app.settingsStore.current()
        val server = settings.activeServer

        if (server == null) {
            serverStatusDot?.background = circleDrawable(0xFFF59E0B.toInt())
            serverPillText?.text = "Tap to connect a T3Code server"
        } else {
            serverStatusDot?.background = circleDrawable(0xFF22C55E.toInt())
            val modelSuffix = controller.cachedModelName(server.id)?.let { " · $it" }
                ?: if (settings.engine.toCloudProvider() != null) " · ${settings.engine.toCloudProvider()!!.displayName}" else ""
            serverPillText?.text = "${server.label}$modelSuffix"
        }

        val hookCount = settings.postProcessHooks.count { it.enabled && it.url.isNotBlank() }
        val localCount = settings.localTextRules.count { it.enabled && it.pattern.isNotEmpty() } +
            if (settings.lowercaseSentenceStarts) 1 else 0
        val totalPost = hookCount + localCount + if (settings.enablePostProcessing) 1 else 0

        if (totalPost > 0) {
            pipelineBadgeText?.visibility = View.VISIBLE
            pipelineBadgeText?.text = when {
                hookCount > 0 -> "+$hookCount hook${if (hookCount == 1) "" else "s"}"
                settings.enablePostProcessing -> "+LLM"
                else -> "+$localCount rule${if (localCount == 1) "" else "s"}"
            }
        } else {
            pipelineBadgeText?.visibility = View.GONE
        }
    }

    private fun renderState(state: VoiceKeyboardState) {
        when (state) {
            is VoiceKeyboardState.Idle -> {
                waveformView?.setIdle()
                micSpinner?.visibility = View.GONE
                micButton?.setImageResource(R.drawable.ic_mic)
                micButton?.background = circleDrawable(accentColor)
                micButton?.isEnabled = true

                statusPreviewText?.setTextColor(secondaryText)
                statusPreviewText?.text = state.lastWarning ?: state.statusHint
                actionChipButton?.visibility = View.GONE

                if (lastCommittedLength > 0) {
                    leftSecondaryButton?.setImageResource(R.drawable.ic_undo)
                    leftSecondaryButton?.contentDescription = "Undo last dictation"
                    leftSecondaryButton?.visibility = View.VISIBLE
                } else {
                    leftSecondaryButton?.visibility = View.INVISIBLE
                }
                rightSecondaryButton?.visibility = View.INVISIBLE
            }

            is VoiceKeyboardState.Recording -> {
                waveformView?.pushMeteringDb(state.meteringDb)
                micSpinner?.visibility = View.GONE
                micButton?.setImageResource(R.drawable.ic_stop)
                micButton?.background = circleDrawable(recordingRed)
                micButton?.isEnabled = true

                val sec = state.durationMs / 1000L
                val timer = String.format("%d:%02d", sec / 60, sec % 60)
                val preview = state.previewText
                statusPreviewText?.setTextColor(primaryText)
                statusPreviewText?.text = if (preview.isNotBlank()) {
                    preview
                } else if (state.isStreaming) {
                    "Listening (live) · $timer"
                } else {
                    "Listening · $timer"
                }
                actionChipButton?.visibility = View.GONE

                leftSecondaryButton?.setImageResource(R.drawable.ic_close)
                leftSecondaryButton?.contentDescription = "Cancel recording"
                leftSecondaryButton?.visibility = View.VISIBLE
                rightSecondaryButton?.visibility = View.INVISIBLE
            }

            is VoiceKeyboardState.Processing -> {
                waveformView?.setProcessing()
                micButton?.setImageDrawable(null)
                micButton?.background = circleDrawable(keyBg)
                micButton?.isEnabled = false
                micSpinner?.visibility = View.VISIBLE

                statusPreviewText?.setTextColor(accentColor)
                statusPreviewText?.text = if (state.partialPreview.isNotBlank()) {
                    "${state.stage} ${state.partialPreview}"
                } else {
                    state.stage
                }
                actionChipButton?.visibility = View.GONE

                leftSecondaryButton?.setImageResource(R.drawable.ic_close)
                leftSecondaryButton?.contentDescription = "Cancel"
                leftSecondaryButton?.visibility = View.VISIBLE
                rightSecondaryButton?.visibility = View.INVISIBLE
            }

            is VoiceKeyboardState.Error -> {
                waveformView?.setIdle()
                micSpinner?.visibility = View.GONE
                micButton?.setImageResource(R.drawable.ic_mic)
                micButton?.background = circleDrawable(accentColor)
                micButton?.isEnabled = true

                statusPreviewText?.setTextColor(recordingRed)
                statusPreviewText?.text = state.message

                when {
                    state.needsMicPermission -> {
                        actionChipButton?.text = "Grant Mic"
                        actionChipButton?.visibility = View.VISIBLE
                        actionChipButton?.setOnClickListener { openCompanionSettings(requestMic = true) }
                    }
                    state.needsServerSetup -> {
                        actionChipButton?.text = "Connect"
                        actionChipButton?.visibility = View.VISIBLE
                        actionChipButton?.setOnClickListener { openCompanionSettings() }
                    }
                    state.canRetry -> {
                        actionChipButton?.text = "Retry"
                        actionChipButton?.visibility = View.VISIBLE
                        actionChipButton?.setOnClickListener { controller.retryLastRecording() }
                    }
                    else -> {
                        actionChipButton?.visibility = View.GONE
                    }
                }

                leftSecondaryButton?.visibility = View.INVISIBLE
                if (state.canRetry) {
                    rightSecondaryButton?.setImageResource(R.drawable.ic_retry)
                    rightSecondaryButton?.visibility = View.VISIBLE
                } else {
                    rightSecondaryButton?.visibility = View.INVISIBLE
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
        enterKeyButton?.contentDescription = when (currentImeAction) {
            EditorInfo.IME_ACTION_SEND -> "Send"
            EditorInfo.IME_ACTION_SEARCH -> "Search"
            EditorInfo.IME_ACTION_GO -> "Go"
            EditorInfo.IME_ACTION_NEXT -> "Next"
            EditorInfo.IME_ACTION_DONE -> "Done"
            else -> "Enter"
        }
    }

    private fun cycleOrOpenServerSettings() {
        val app = application as T3VoiceApplication
        val settings = app.settingsStore.current()
        if (settings.servers.size > 1) {
            val idx = settings.servers.indexOfFirst { it.id == settings.activeServerId }
            val next = settings.servers[(idx + 1) % settings.servers.size]
            app.settingsStore.selectServer(next.id)
            controller.prewarmActiveServer()
        } else {
            openCompanionSettings()
        }
    }

    private fun switchToPreviousKeyboard() {
        val switched = runCatching { switchToPreviousInputMethod() }.getOrDefault(false)
        if (!switched) {
            showKeyboardPicker()
        }
    }

    private fun showKeyboardPicker() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showInputMethodPicker()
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

        // Android 14+ restricts direct Service.startActivity(); use PendingIntent with
        // explicit background-activity-start opt-in so tapping the cog works reliably on all ROMs.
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

    private fun makeIconKey(
        iconRes: Int,
        description: String,
        sizePx: Int,
        onClick: (View) -> Unit,
    ): ImageButton = ImageButton(this).apply {
        setImageResource(iconRes)
        setColorFilter(primaryText)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        background = roundedDrawable(keyBg, dp(10).toFloat())
        contentDescription = description
        minimumWidth = sizePx
        minimumHeight = sizePx
        setPadding(dp(8), dp(8), dp(8), dp(8))
        setOnClickListener(onClick)
    }

    private fun makeCircleIconButton(
        iconRes: Int,
        description: String,
        sizePx: Int,
        bgColor: Int,
        tintColor: Int,
    ): ImageButton = ImageButton(this).apply {
        setImageResource(iconRes)
        setColorFilter(tintColor)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        background = circleDrawable(bgColor)
        contentDescription = description
        minimumWidth = sizePx
        minimumHeight = sizePx
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }

    private fun makeTextKey(label: String, onClick: (View) -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(primaryText)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (label.length == 1) 18f else 13f)
        gravity = Gravity.CENTER
        background = roundedDrawable(keyBg, dp(10).toFloat())
        isClickable = true
        setOnClickListener(onClick)
    }

    private fun keyParams(
        weight: Float,
        widthDp: Int,
        endMarginDp: Int,
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        if (weight > 0f) 0 else dp(widthDp),
        LinearLayout.LayoutParams.MATCH_PARENT,
        weight,
    ).apply {
        if (endMarginDp > 0) marginEnd = dp(endMarginDp)
    }

    private fun roundedDrawable(color: Int, cornerRadiusPx: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = cornerRadiusPx
        }

    private fun circleDrawable(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()
}
