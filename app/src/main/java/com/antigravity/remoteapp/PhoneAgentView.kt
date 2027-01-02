package com.antigravity.remoteapp

import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.SweepGradient
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Colorful Antigravity orb with a white 4-point sparkle and jelly press physics. */
class AntigravityJellyIconView(context: Context) : View(context) {
    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sparklePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val sparklePath = Path()
    private var animator: ValueAnimator? = null
    private val colors = intArrayOf(
        0xFF4285F4.toInt(), 0xFF8E44AD.toInt(), 0xFFEA4335.toInt(),
        0xFFFBBC04.toInt(), 0xFF34A853.toInt(), 0xFF4285F4.toInt()
    )

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        orbPaint.shader = SweepGradient(w / 2f, h / 2f, colors, null)
        buildSparkle(w / 2f, h / 2f, min(w, h) * 0.26f)
    }

    private fun buildSparkle(cx: Float, cy: Float, r: Float) {
        sparklePath.reset()
        for (i in 0 until 8) {
            val angle = Math.toRadians((i * 45 - 90).toDouble())
            val rad = if (i % 2 == 0) r else r * 0.30f
            val x = cx + (cos(angle) * rad).toFloat()
            val y = cy + (sin(angle) * rad).toFloat()
            if (i == 0) sparklePath.moveTo(x, y) else sparklePath.lineTo(x, y)
        }
        sparklePath.close()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) * 0.44f
        canvas.drawCircle(cx, cy, radius, orbPaint)
        if (!sparklePath.isEmpty) canvas.drawPath(sparklePath, sparklePaint)
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                animator?.cancel()
                animate().cancel()
                animate().scaleX(0.84f).scaleY(0.84f).setDuration(90).start()
                return true
            }
            android.view.MotionEvent.ACTION_UP -> {
                performClick()
                springBack()
                return true
            }
            android.view.MotionEvent.ACTION_CANCEL -> {
                springBack()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun springBack() {
        animate().cancel()
        animate().scaleX(1f).scaleY(1f).setDuration(320)
            .setInterpolator(OvershootInterpolator(2.6f)).start()
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                val wobble = (1f - t) * 7f
                rotation = sin(t * Math.PI * 4).toFloat() * wobble
            }
            start()
        }
    }
}

/** Native Phone Agent chat subpage: jelly header, chat bubbles, tool pills and capsule composer. */
class PhoneAgentView(context: Context, hostBridge: PhoneAgentHostBridge? = null) :
    ShellSubPageView(context, "Phone Agent") {

    var onOpenSettings: (() -> Unit)? = null
    var onCloseAgent: (() -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val llmClient = PhoneAgentLlmClient(context, PhoneAgentEngine(context, hostBridge))
    private val history = ArrayList<PhoneAgentChatMessage>()
    private val messageColumn = LinearLayout(context)
    private val chatScroll = ScrollView(context)
    private val inputField = EditText(context)
    private val sendButton = TextView(context)
    private val statusPill = TextView(context)
    private val modelBadge = TextView(context)
    private var running = false
    private var pendingConfirm: CountDownLatch? = null
    private var confirmDialog: AlertDialog? = null

    private fun dp(v: Int) = context.shellDp(v)

    init {
        scrollView.visibility = View.GONE
        buildTopBar()
        buildChat()
        buildComposer()
        refreshHeaderState()
        resetConversation()
    }

    // ---- Header -------------------------------------------------------------

    private fun buildTopBar() {
        topBar.removeAllViews()
        topBar.gravity = Gravity.CENTER_VERTICAL
        val back = ImageView(context).apply {
            setImageResource(R.drawable.ic_arrow_back)
            setColorFilter(palette.text)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener { onBack?.invoke() }
        }
        val jelly = AntigravityJellyIconView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            setOnClickListener { showAgentMenu(this) }
        }
        val center = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(jelly)
        }
        modelBadge.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = ShellFonts.medium(context)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { onOpenSettings?.invoke() }
        }
        topBar.addView(back)
        topBar.addView(center)
        topBar.addView(modelBadge)
    }

    private fun showAgentMenu(anchor: View) {
        PopupMenu(context, anchor).apply {
            menu.add("Model & API Settings")
            menu.add("Permissions & Whitelist")
            menu.add("Clear Conversation")
            menu.add("Close Phone Agent")
            setOnMenuItemClickListener { item ->
                when (item?.title?.toString()) {
                    "Model & API Settings", "Permissions & Whitelist" -> onOpenSettings?.invoke()
                    "Clear Conversation" -> resetConversation()
                    "Close Phone Agent" -> onCloseAgent?.invoke()
                }
                true
            }
        }.show()
    }

    fun refreshHeaderState() {
        val hasKey = PhoneAgentConfig.hasApiKey(context)
        modelBadge.text = if (hasKey) PhoneAgentConfig.getModel(context) else "Set API Key"
        modelBadge.background = shellRoundedBg(
            if (hasKey) palette.surfaceAlt else palette.accentContainer, dp(14).toFloat()
        )
        modelBadge.setTextColor(if (hasKey) palette.textSecondary else palette.accent)
    }

    // ---- Chat surface -------------------------------------------------------

    private fun buildChat() {
        messageColumn.orientation = LinearLayout.VERTICAL
        messageColumn.setPadding(dp(14), dp(10), dp(14), dp(14))
        statusPill.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(0xFF5A6675.toInt())
            background = shellRoundedBg(0xFFEEF2F7.toInt(), dp(14).toFloat())
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
        }
        chatScroll.isFillViewport = false
        chatScroll.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        chatScroll.addView(
            messageColumn,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        addView(chatScroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        messageColumn.addView(statusPill)
    }

    private fun appendRow(view: View) {
        val index = (messageColumn.childCount - 1).coerceAtLeast(0)
        messageColumn.addView(view, index)
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun bubbleRow(view: View, gravity: Int) {
        val row = LinearLayout(context).apply {
            this.gravity = gravity
            setPadding(0, dp(4), 0, dp(4))
        }
        row.addView(view)
        appendRow(row)
    }

    private fun addUserBubble(text: String) {
        val bubble = TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(0xFF0B1F3A.toInt())
            typeface = ShellFonts.regular(context)
            background = shellRoundedBg(0xFFD3E3FD.toInt(), dp(18).toFloat())
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxWidth = (resources.displayMetrics.widthPixels * 0.76f).toInt()
        }
        bubbleRow(bubble, Gravity.END)
    }

    private fun addAssistantBubble(text: String) {
        val bubble = TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(palette.text)
            typeface = ShellFonts.regular(context)
            setTextIsSelectable(true)
            background = shellRoundedBg(palette.surface, dp(20).toFloat(), 0xFFE3E8EF.toInt(), dp(1))
            setPadding(dp(14), dp(11), dp(14), dp(11))
            maxWidth = (resources.displayMetrics.widthPixels * 0.82f).toInt()
        }
        bubbleRow(bubble, Gravity.START)
    }

    private fun addToolPill(label: String) {
        val pill = TextView(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(0xFF5A6675.toInt())
            typeface = ShellFonts.regular(context)
            background = shellRoundedBg(0xFFEEF2F7.toInt(), dp(14).toFloat())
            setPadding(dp(12), dp(6), dp(12), dp(6))
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        bubbleRow(pill, Gravity.START)
    }

    private fun addGuidanceBubble() {
        val disabled = !PhoneAgentConfig.isEnabled(context)
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = shellRoundedBg(palette.surface, dp(20).toFloat(), 0xFFE3E8EF.toInt(), dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        card.addView(TextView(context).apply {
            text = if (disabled) {
                "Phone Agent is turned off right now. Enable it to let me check your phone's status, set timers and more."
            } else {
                "I need a model API key before I can help. Add your Gemini or OpenAI-compatible key in Phone Agent settings."
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(palette.text)
            typeface = ShellFonts.regular(context)
        })
        card.addView(TextView(context).apply {
            text = "Open Phone Agent Settings"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(palette.accent)
            typeface = ShellFonts.medium(context)
            setPadding(0, dp(10), 0, 0)
            isClickable = true
            setOnClickListener { onOpenSettings?.invoke() }
        })
        bubbleRow(card, Gravity.START)
    }
    private fun addErrorBubble(message: String) {
        val bubble = TextView(context).apply {
            text = message
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(0xFFB3261E.toInt())
            typeface = ShellFonts.regular(context)
            background = shellRoundedBg(0xFFFCEEEE.toInt(), dp(14).toFloat())
            setPadding(dp(12), dp(8), dp(12), dp(8))
            maxWidth = (resources.displayMetrics.widthPixels * 0.82f).toInt()
        }
        bubbleRow(bubble, Gravity.START)
    }

    // ---- Composer -----------------------------------------------------------

    private fun buildComposer() {
        val capsule = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shellRoundedBg(palette.surface, dp(26).toFloat(), 0xFFDADCE0.toInt(), dp(1))
            setPadding(dp(10), dp(4), dp(6), dp(4))
        }
        inputField.apply {
            hint = "Ask Phone Agent\u2026"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(palette.text)
            setHintTextColor(0xFF9AA0A6.toInt())
            typeface = ShellFonts.regular(context)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 1
            maxLines = 4
            background = null
            setPadding(dp(8), dp(10), dp(8), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        sendButton.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = ShellFonts.medium(context)
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { if (running) stopIfRunning() else sendCurrentInput() }
        }
        capsule.addView(inputField)
        capsule.addView(sendButton)
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
            background = shellRoundedBg(palette.background, dp(28).toFloat())
            addView(
                capsule,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        addView(bar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        updateComposerState()
    }

    private fun updateComposerState() {
        if (running) {
            sendButton.text = "Stop"
            sendButton.setTextColor(Color.WHITE)
            sendButton.background = shellRoundedBg(0xFF202124.toInt(), dp(20).toFloat())
        } else {
            sendButton.text = "Send"
            sendButton.setTextColor(Color.WHITE)
            sendButton.background = shellRoundedBg(palette.accent, dp(20).toFloat())
        }
    }

    // ---- Conversation lifecycle ---------------------------------------------

    private fun resetConversation() {
        if (running) stopIfRunning()
        history.clear()
        messageColumn.removeAllViews()
        statusPill.visibility = View.GONE
        messageColumn.addView(statusPill)
        inputField.setText("")
        buildWelcome()
        updateComposerState()
    }

    private fun buildWelcome() {
        addAssistantBubble("What can I do with your Phone?")
        val prompts = listOf(
            "Check my device status",
            "Set a timer for 5 minutes",
            "Show my recent conversations",
            "List my authorized files"
        )
        val wrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(4))
        }
        var i = 0
        while (i < prompts.size) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, dp(8))
            }
            for (col in 0 until 2) {
                val index = i + col
                if (index >= prompts.size) break
                val prompt = prompts[index]
                val chip = TextView(context).apply {
                    text = prompt
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTextColor(palette.accent)
                    typeface = ShellFonts.medium(context)
                    gravity = Gravity.CENTER
                    background = shellRoundedBg(
                        palette.surface, dp(16).toFloat(), 0xFFDADCE0.toInt(), dp(1)
                    )
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    isClickable = true
                    setOnClickListener { submitPrompt(prompt) }
                }
                row.addView(
                    chip,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (col == 0) marginEnd = dp(8)
                    }
                )
            }
            wrap.addView(row)
            i += 2
        }
        appendRow(wrap)
        if (!PhoneAgentConfig.isEnabled(context) || !PhoneAgentConfig.hasApiKey(context)) {
            addGuidanceBubble()
        }
    }

    private fun submitPrompt(prompt: String) {
        if (running) return
        inputField.setText(prompt)
        sendCurrentInput()
    }

    // ---- Sending / stopping -------------------------------------------------

    fun stopIfRunning() {
        if (!running) return
        running = false
        llmClient.cancelCurrentRun()
        pendingConfirm?.countDown()
        pendingConfirm = null
        confirmDialog?.let { d -> runCatching { d.dismiss() } }
        confirmDialog = null
        statusPill.visibility = View.GONE
        updateComposerState()
    }

    private fun sendCurrentInput() {
        if (running) return
        val text = inputField.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        inputField.setText("")
        addUserBubble(text)
        val priorHistory = ArrayList(history)
        history.add(PhoneAgentChatMessage("user", text))
        running = true
        updateComposerState()
        statusPill.text = "Thinking\u2026"
        statusPill.visibility = View.VISIBLE
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
        llmClient.runTurn(priorHistory, text, buildCallbacks())
    }

    private fun buildCallbacks(): PhoneAgentRunCallbacks = object : PhoneAgentRunCallbacks {

        override fun onStatus(text: String) {
            mainHandler.post {
                if (!running) return@post
                statusPill.text = text
                statusPill.visibility = View.VISIBLE
            }
        }

        override fun onToolCallStart(name: String, argsSummary: String) {
            mainHandler.post {
                if (!running) return@post
                val trimmed = argsSummary.trim()
                val argsPart = if (trimmed.isEmpty() || trimmed == "{}") {
                    ""
                } else {
                    "(" + (if (trimmed.length > 72) trimmed.take(72) + "\u2026" else trimmed) + ")"
                }
                addToolPill(name + argsPart)
            }
        }

        override fun onToolCallResult(name: String, result: PhoneToolResult) {
            mainHandler.post {
                if (!running) return@post
                val suffix = if (result.ok) "\u2713 done" else "\u2715 " + result.outcome.lowercase()
                addToolPill("$name $suffix")
            }
        }

        override fun onConfirmAction(title: String, message: String): Boolean {
            val latch = CountDownLatch(1)
            val approved = AtomicBoolean(false)
            pendingConfirm = latch
            mainHandler.post {
                showConfirmDialog(title, message) { value ->
                    approved.set(value)
                    latch.countDown()
                }
            }
            return try {
                val completed = latch.await(120, TimeUnit.SECONDS)
                if (pendingConfirm === latch) pendingConfirm = null
                completed && approved.get()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }

        override fun onAssistantMessage(text: String) {
            mainHandler.post {
                if (!running) return@post
                statusPill.visibility = View.GONE
                history.add(PhoneAgentChatMessage("assistant", text))
                addAssistantBubble(text)
            }
        }

        override fun onError(message: String) {
            mainHandler.post {
                if (!running) return@post
                statusPill.visibility = View.GONE
                addErrorBubble(message)
            }
        }

        override fun onFinished() {
            mainHandler.post {
                running = false
                pendingConfirm = null
                confirmDialog?.let { d -> runCatching { d.dismiss() } }
                confirmDialog = null
                statusPill.visibility = View.GONE
                updateComposerState()
            }
        }
    }

    private fun showConfirmDialog(title: String, message: String, onResult: (Boolean) -> Unit) {
        val answered = AtomicBoolean(false)
        val finish: (Boolean) -> Unit = { value ->
            if (answered.compareAndSet(false, true)) onResult(value)
        }
        val activity = context as? android.app.Activity
        if (activity == null || activity.isFinishing) {
            finish(false)
            return
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Allow") { d, _ ->
                runCatching { d.dismiss() }
                finish(true)
            }
            .setNegativeButton("Deny") { d, _ ->
                runCatching { d.dismiss() }
                finish(false)
            }
            .setOnCancelListener { finish(false) }
            .create()
        confirmDialog = dialog
        runCatching { dialog.show() }.onFailure { finish(false) }
    }

    override fun onDetachedFromWindow() {
        stopIfRunning()
        super.onDetachedFromWindow()
    }
}

