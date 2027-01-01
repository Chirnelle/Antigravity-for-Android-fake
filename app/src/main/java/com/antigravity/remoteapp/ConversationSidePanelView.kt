package com.antigravity.remoteapp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * Antigravity Overview side panel (opened by swiping left in a conversation).
 * Layout order:
 *   1. Task progress (3D dot-sphere orb + live focus + % + segmented dot bar + phased checklist)
 *   2. Background tasks (active task pill + stop button + See all)
 *   3. Artifacts (auto-shown only when non-empty)
 *   4. Tool calls (collapsible header + live Elapsed timer + vertical timeline)
 */
class ConversationSidePanelView(context: Context) : FrameLayout(context) {
    var onClose: (() -> Unit)? = null
    var onOpenFile: ((String, String) -> Unit)? = null
    var onInsertMention: ((String) -> Unit)? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private val header = LinearLayout(context)
    private val navBtn = TextView(context)
    private val titleView = TextView(context)
    private val subtitleView = TextView(context)
    private val content = LinearLayout(context)
    private val scroll = ScrollView(context)

    private var topContentInsetPx = 0
    private var conversationId = ""
    private var cwd = ""
    private var screen = "overview" // "overview" | "background_tasks"
    private var lastOverviewJson: JSONObject? = null
    private var lastOverviewRaw: String = ""
    private var toolCallsExpanded = true
    private var lastAgentState: AgentOrbView.AgentState = AgentOrbView.AgentState.IDLE
    private var turnStartedAtMs: Long = 0L
    private var baseElapsedSec: Int = 0
    private var activeOrbView: AgentOrbView? = null
    private var elapsedLabelView: TextView? = null

    private var downX = 0f
    private var downY = 0f
    private var swiping = false

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (visibility != View.VISIBLE || conversationId.isBlank()) return
            fetchOverview()
            uiHandler.postDelayed(this, 1800L)
        }
    }

    private val elapsedRunnable = object : Runnable {
        override fun run() {
            if (visibility != View.VISIBLE) return
            updateElapsedLabel()
            if (lastAgentState == AgentOrbView.AgentState.RUNNING ||
                lastAgentState == AgentOrbView.AgentState.THINKING
            ) {
                uiHandler.postDelayed(this, 1000L)
            }
        }
    }

    init {
        setBackgroundColor(Color.WHITE)
        visibility = View.GONE
        clipChildren = false

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        header.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), topContentInsetPx + dp(8), dp(12), dp(12))
        }
        navBtn.apply {
            text = "←"
            textSize = 18f
            setTextColor(0xFF5F6368.toInt())
            setPadding(dp(8), dp(4), dp(12), dp(4))
            setOnClickListener { goBack() }
        }
        header.addView(navBtn)

        val titles = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleView.apply {
            text = "Overview"
            textSize = 18f
            setTextColor(0xFF202124.toInt())
            typeface = ShellFonts.medium(context)
        }
        subtitleView.apply {
            textSize = 12f
            setTextColor(0xFF5F6368.toInt())
            visibility = View.GONE
        }
        titles.addView(titleView)
        titles.addView(subtitleView)
        header.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header)

        root.addView(View(context).apply {
            setBackgroundColor(0xFFE8EAED.toInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(16), dp(14), dp(16), dp(36))
        scroll.isVerticalScrollBarEnabled = true
        scroll.isScrollbarFadingEnabled = true
        scroll.addView(content, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(root)
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
    private fun dpf(v: Float): Float = v * context.resources.displayMetrics.density

    fun setTopContentInset(px: Int) {
        topContentInsetPx = px.coerceAtLeast(0)
        header.setPadding(dp(12), topContentInsetPx + dp(8), dp(12), dp(12))
    }

    private fun tv(
        s: String,
        sp: Float,
        c: Int,
        bold: Boolean = false,
        singleLine: Boolean = false
    ): TextView = TextView(context).apply {
        text = s
        textSize = sp
        setTextColor(c)
        if (bold) typeface = ShellFonts.medium(context)
        includeFontPadding = false
        if (singleLine) {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
    }

    private fun pillDrawable(fill: Int, radiusDp: Float, strokeColor: Int = 0, strokeWidthPx: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpf(radiusDp)
            setColor(fill)
            if (strokeColor != 0 && strokeWidthPx > 0) setStroke(strokeWidthPx, strokeColor)
        }
    }

    private fun hairlineDivider(): View = View(context).apply {
        setBackgroundColor(0xFFF0F1F3.toInt())
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
            topMargin = dp(14)
            bottomMargin = dp(14)
        }
    }

    fun isOpen(): Boolean = visibility == View.VISIBLE && translationX < width * 0.6f

    fun open(cid: String, cwdPath: String = "") {
        conversationId = cid
        cwd = cwdPath
        screen = "overview"
        lastOverviewRaw = ""
        updateHeader()
        renderOverview(lastOverviewJson)
        visibility = View.VISIBLE
        translationX = resources.displayMetrics.widthPixels.toFloat()
        animate().cancel()
        animate().translationX(0f).setDuration(240).start()
        activeOrbView?.startAnimation()
        startPolling()
    }

    fun close() {
        stopPolling()
        activeOrbView?.stopAnimation()
        animate().cancel()
        animate()
            .translationX(resources.displayMetrics.widthPixels.toFloat())
            .setDuration(200)
            .withEndAction { visibility = View.GONE }
            .start()
        onClose?.invoke()
    }

    fun goBack(): Boolean {
        if (visibility != View.VISIBLE) return false
        if (screen == "background_tasks") {
            screen = "overview"
            updateHeader()
            renderOverview(lastOverviewJson)
            return true
        }
        close()
        return true
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopPolling()
        activeOrbView?.stopAnimation()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != View.VISIBLE) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                swiping = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downX
                val dy = ev.rawY - downY
                if (dx > dp(18) && dx > abs(dy) * 1.4f) {
                    swiping = true
                    return true
                }
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != View.VISIBLE) return false
        if (!swiping && ev.actionMasked != MotionEvent.ACTION_DOWN) return super.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val dx = (ev.rawX - downX).coerceAtLeast(0f)
                translationX = dx
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                swiping = false
                if (translationX > width * 0.25f) {
                    close()
                } else {
                    animate().translationX(0f).setDuration(160).start()
                }
                return true
            }
        }
        return true
    }

    private fun startPolling() {
        stopPolling()
        fetchOverview()
        uiHandler.postDelayed(pollRunnable, 1800L)
    }

    private fun stopPolling() {
        uiHandler.removeCallbacks(pollRunnable)
        uiHandler.removeCallbacks(elapsedRunnable)
    }

    private fun fetchOverview() {
        val cid = conversationId
        if (cid.isBlank()) return
        BridgeClient.requestConversationOverview(context, cid) { raw ->
            uiHandler.post {
                if (visibility != View.VISIBLE || cid != conversationId) return@post
                if (raw.isNullOrBlank()) {
                    if (lastOverviewJson == null) renderBridgeOffline()
                    return@post
                }
                val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return@post
                if (!obj.optBoolean("ok", false)) return@post
                lastOverviewJson = obj
                // Re-render only if payload changed (ignoring elapsedSec drift, which ticks locally)
                val sig = buildStableSig(obj)
                updateTimingFromJson(obj)
                if (sig != lastOverviewRaw) {
                    lastOverviewRaw = sig
                    if (screen == "overview") {
                        renderOverview(obj)
                    } else {
                        renderBackgroundTasksSubscreen(obj)
                    }
                } else {
                    updateElapsedLabel()
                }
            }
        }
    }

    private fun buildStableSig(obj: JSONObject): String {
        return listOf(
            obj.optString("agentState", ""),
            obj.optString("focus", ""),
            obj.optInt("doneSteps", 0).toString(),
            obj.optInt("totalSteps", 0).toString(),
            obj.optJSONArray("steps")?.toString().orEmpty(),
            obj.optJSONArray("backgroundTasks")?.toString().orEmpty(),
            obj.optJSONArray("artifacts")?.toString().orEmpty(),
            obj.optJSONArray("toolCalls")?.toString().orEmpty(),
            toolCallsExpanded.toString()
        ).joinToString("|")
    }

    private fun updateTimingFromJson(obj: JSONObject) {
        lastAgentState = parseAgentState(obj.optString("agentState", "idle"))
        turnStartedAtMs = obj.optLong("turnStartedAtMs", 0L)
        baseElapsedSec = obj.optInt("elapsedSec", 0)
        uiHandler.removeCallbacks(elapsedRunnable)
        if (visibility == View.VISIBLE &&
            (lastAgentState == AgentOrbView.AgentState.RUNNING || lastAgentState == AgentOrbView.AgentState.THINKING)
        ) {
            uiHandler.postDelayed(elapsedRunnable, 1000L)
        }
    }

    private fun updateHeader() {
        if (screen == "background_tasks") {
            navBtn.text = "←"
            titleView.text = "Background tasks"
        } else {
            navBtn.text = "←"
            titleView.text = "Overview"
        }
    }

    private fun parseAgentState(raw: String): AgentOrbView.AgentState = when (raw.lowercase()) {
        "running" -> AgentOrbView.AgentState.RUNNING
        "thinking" -> AgentOrbView.AgentState.THINKING
        "waiting" -> AgentOrbView.AgentState.WAITING
        "done" -> AgentOrbView.AgentState.DONE
        else -> AgentOrbView.AgentState.IDLE
    }

    private fun cleanLabel(raw: String): String {
        val s = raw.trim()
        return if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s.substring(1, s.length - 1).trim()
        } else {
            s.trim('"').trim()
        }
    }

    private fun formatElapsed(sec: Int): String {
        val s = sec.coerceAtLeast(0)
        val m = s / 60
        val r = s % 60
        return String.format("%d:%02d", m, r)
    }

    private fun currentElapsedSec(): Int {
        if ((lastAgentState == AgentOrbView.AgentState.RUNNING || lastAgentState == AgentOrbView.AgentState.THINKING) &&
            turnStartedAtMs > 0L
        ) {
            val live = ((System.currentTimeMillis() - turnStartedAtMs) / 1000L).toInt()
            if (live >= 0) return live
        }
        return baseElapsedSec
    }

    private fun updateElapsedLabel() {
        val view = elapsedLabelView ?: return
        val sec = currentElapsedSec()
        view.text = if (sec > 0) "Elapsed ${formatElapsed(sec)}" else ""
    }

    private fun renderBridgeOffline() {
        content.removeAllViews()
        activeOrbView = null
        elapsedLabelView = null
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = pillDrawable(0xFFF7F8FA.toInt(), 14f)
        }
        card.addView(tv("PC Bridge not connected", 14.5f, 0xFF202124.toInt(), bold = true))
        card.addView(tv("Connect PC Bridge to view live task progress, background tasks, and tool calls.", 13f, 0xFF5F6368.toInt()).apply {
            setPadding(0, dp(4), 0, 0)
        })
        content.addView(card)
    }

    private fun renderOverview(obj: JSONObject?) {
        content.removeAllViews()
        activeOrbView?.stopAnimation()
        activeOrbView = null
        elapsedLabelView = null

        val state = parseAgentState(obj?.optString("agentState", "idle").orEmpty())
        val focus = cleanLabel(obj?.optString("focus", "").orEmpty())
        val steps = obj?.optJSONArray("steps") ?: JSONArray()
        val doneSteps = obj?.optInt("doneSteps", 0) ?: 0
        val totalSteps = obj?.optInt("totalSteps", steps.length()) ?: steps.length()
        val progress = (obj?.optDouble("progress", 0.0) ?: 0.0).toFloat().coerceIn(0f, 1f)
        val bgTasks = obj?.optJSONArray("backgroundTasks") ?: JSONArray()
        val artifacts = obj?.optJSONArray("artifacts") ?: JSONArray()
        val toolCalls = obj?.optJSONArray("toolCalls") ?: JSONArray()

        // ============================================================
        // 1. TASK PROGRESS (Top section per user request)
        // ============================================================
        val tpHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tpHeader.addView(tv("Task progress", 13.5f, 0xFF5F6368.toInt(), bold = true))
        if (totalSteps > 0) {
            tpHeader.addView(tv("$doneSteps/$totalSteps", 12f, 0xFF1A73E8.toInt(), bold = true).apply {
                setPadding(dp(8), dp(2), dp(8), dp(2))
                background = pillDrawable(0xFFE8F0FE.toInt(), 999f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            })
        }
        content.addView(tpHeader, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) })

        // Status row: 3D Dot-Sphere Orb + Status/Focus text + %
        val statusRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val orb = AgentOrbView(context).apply {
            this.state = state
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) }
        }
        activeOrbView = orb
        if (visibility == View.VISIBLE) orb.startAnimation()
        statusRow.addView(orb)

        val statusTitle = when {
            focus.isNotBlank() && state == AgentOrbView.AgentState.RUNNING && !focus.startsWith("Running:", true) ->
                "Running: $focus"
            focus.isNotBlank() -> focus
            state == AgentOrbView.AgentState.RUNNING -> "Running task…"
            state == AgentOrbView.AgentState.THINKING -> "Thinking…"
            state == AgentOrbView.AgentState.WAITING -> "Waiting for input"
            state == AgentOrbView.AgentState.DONE -> "All steps completed"
            else -> if (obj == null) "Loading overview…" else "Idle"
        }
        statusRow.addView(
            tv(statusTitle, 15f, 0xFF202124.toInt(), bold = true, singleLine = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        )
        if (totalSteps > 0) {
            statusRow.addView(tv("${(progress * 100).toInt()}%", 13f, 0xFF5F6368.toInt(), bold = true))
        }
        content.addView(statusRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) })

        // Segmented dot progress bar
        val progressBar = SegmentedDotProgressView(context).apply {
            this.progress = when {
                totalSteps > 0 -> progress
                state == AgentOrbView.AgentState.DONE -> 1f
                else -> 0f
            }
        }
        content.addView(progressBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(14)
        ).apply { bottomMargin = dp(12) })

        // Phased plan checklist
        if (steps.length() > 0) {
            for (i in 0 until steps.length()) {
                val sObj = steps.optJSONObject(i) ?: continue
                val sTitle = cleanLabel(sObj.optString("title", ""))
                val sStatus = sObj.optString("status", "pending").lowercase()
                if (sTitle.isBlank()) continue
                content.addView(buildStepRow(sTitle, sStatus))
            }
        } else if (obj != null) {
            content.addView(tv("No phased plan for this session yet", 13f, 0xFF9AA0A6.toInt()).apply {
                setPadding(dp(2), dp(2), 0, dp(2))
            })
        }

        // ============================================================
        // 2. BACKGROUND TASKS (Second section, swapped below Task progress)
        // ============================================================
        content.addView(hairlineDivider())

        val bgHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bgHeader.addView(tv("Background tasks", 13.5f, 0xFF5F6368.toInt(), bold = true))
        if (bgTasks.length() > 0) {
            bgHeader.addView(tv(bgTasks.length().toString(), 11.5f, 0xFF5F6368.toInt(), bold = true).apply {
                setPadding(dp(7), dp(1), dp(7), dp(1))
                background = pillDrawable(0xFFF1F3F4.toInt(), 999f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            })
        }
        content.addView(bgHeader, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })

        if (bgTasks.length() > 0) {
            val firstTask = bgTasks.optJSONObject(0)
            if (firstTask != null) {
                content.addView(buildBackgroundTaskCard(firstTask))
            }
            val seeAll = tv("See all", 13.5f, 0xFF5F6368.toInt()).apply {
                setPadding(dp(4), dp(10), dp(12), dp(4))
                setOnClickListener {
                    screen = "background_tasks"
                    updateHeader()
                    renderBackgroundTasksSubscreen(lastOverviewJson)
                }
            }
            content.addView(seeAll)
        } else {
            content.addView(tv("No active background tasks", 13f, 0xFF9AA0A6.toInt()).apply {
                setPadding(dp(2), dp(2), 0, dp(2))
            })
        }

        // ============================================================
        // 3. ARTIFACTS (Auto-shown only when non-empty)
        // ============================================================
        if (artifacts.length() > 0) {
            content.addView(hairlineDivider())
            val artHeader = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            artHeader.addView(tv("Artifacts", 13.5f, 0xFF5F6368.toInt(), bold = true))
            artHeader.addView(tv(artifacts.length().toString(), 11.5f, 0xFF5F6368.toInt(), bold = true).apply {
                setPadding(dp(7), dp(1), dp(7), dp(1))
                background = pillDrawable(0xFFF1F3F4.toInt(), 999f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            })
            content.addView(artHeader, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) })

            for (i in 0 until artifacts.length()) {
                val a = artifacts.optJSONObject(i) ?: continue
                val aTitle = a.optString("title", a.optString("name", "Artifact"))
                val aName = a.optString("name", aTitle)
                val aPath = a.optString("path", "")
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    setOnClickListener {
                        if (aPath.isNotBlank()) onOpenFile?.invoke(aPath, aName)
                    }
                }
                row.addView(tv("📄", 14f, 0xFF5F6368.toInt()).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(22), ViewGroup.LayoutParams.WRAP_CONTENT)
                })
                row.addView(
                    tv(aTitle, 14.5f, 0xFF202124.toInt(), singleLine = true),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
                content.addView(row)
            }
        }

        // ============================================================
        // 4. TOOL CALLS (Bottom section with timeline + live Elapsed)
        // ============================================================
        content.addView(hairlineDivider())

        val tcHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val toggleBtn = tv(
            "Tool calls ${toolCalls.length()} ${if (toolCallsExpanded) "⌄" else "›"}",
            13.5f,
            0xFF202124.toInt(),
            bold = true
        ).apply {
            setPadding(0, dp(2), dp(12), dp(2))
            setOnClickListener {
                toolCallsExpanded = !toolCallsExpanded
                lastOverviewRaw = ""
                renderOverview(lastOverviewJson)
            }
        }
        tcHeader.addView(toggleBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val elView = tv("", 13f, 0xFF5F6368.toInt())
        elapsedLabelView = elView
        updateElapsedLabel()
        tcHeader.addView(elView)
        content.addView(tcHeader, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })

        if (toolCallsExpanded) {
            if (toolCalls.length() == 0) {
                content.addView(tv("No tool calls in current turn", 13f, 0xFF9AA0A6.toInt()).apply {
                    setPadding(dp(2), dp(4), 0, dp(4))
                })
            } else {
                for (i in 0 until toolCalls.length()) {
                    val tc = toolCalls.optJSONObject(i) ?: continue
                    content.addView(
                        buildToolCallRow(
                            label = cleanLabel(tc.optString("label", tc.optString("name", "tool"))),
                            status = tc.optString("status", "done").lowercase(),
                            durationSec = if (tc.isNull("durationSec")) null else tc.optDouble("durationSec", 0.0),
                            isFirst = (i == 0),
                            isLast = (i == toolCalls.length() - 1)
                        )
                    )
                }
            }
        }
    }

    private fun buildStepRow(title: String, status: String): View {
        val isActive = status == "in_progress"
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            if (isActive) {
                background = pillDrawable(0xFFF1F3F4.toInt(), 10f)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(3) }
        }

        val iconView: View = when (status) {
            "in_progress" -> StepSpinnerView(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(10) }
            }
            "done" -> tv("✓", 11f, 0xFF5F6368.toInt(), bold = true).apply {
                gravity = Gravity.CENTER
                background = pillDrawable(Color.TRANSPARENT, 999f, 0xFFBDC1C6.toInt(), dp(1).coerceAtLeast(1))
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(10) }
            }
            "failed" -> tv("✕", 11f, 0xFFC5221F.toInt(), bold = true).apply {
                gravity = Gravity.CENTER
                background = pillDrawable(0xFFFCE8E6.toInt(), 999f)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(10) }
            }
            "skipped" -> tv("–", 12f, 0xFF80868B.toInt()).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(10) }
            }
            else -> View(context).apply {
                background = pillDrawable(Color.TRANSPARENT, 999f, 0xFFBDC1C6.toInt(), dp(1).coerceAtLeast(1))
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(10) }
            }
        }
        row.addView(iconView)

        val textColor = when (status) {
            "in_progress" -> 0xFF202124.toInt()
            "failed" -> 0xFFC5221F.toInt()
            else -> 0xFF5F6368.toInt()
        }
        row.addView(
            tv(title, 14f, textColor, bold = isActive, singleLine = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        return row
    }

    private fun buildBackgroundTaskCard(task: JSONObject): View {
        val id = task.optString("id", "")
        val title = cleanLabel(task.optString("title", id.ifBlank { "Background task" }))
        val status = task.optString("status", "running").lowercase()
        val stoppable = task.optBoolean("stoppable", false) && status == "running"

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(10), dp(10))
            background = pillDrawable(0xFFF1F3F4.toInt(), 12f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        card.addView(tv(">_", 13f, 0xFF3C4043.toInt(), bold = true).apply {
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            }
        })
        card.addView(
            tv(title, 14.5f, 0xFF202124.toInt(), bold = (status == "running"), singleLine = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        )
        if (stoppable && id.isNotBlank()) {
            val stopBtn = tv("⏹", 14f, 0xFF5F6368.toInt()).apply {
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(4), dp(6), dp(4))
                setOnClickListener {
                    BridgeClient.requestStopSubagent(context, id) {
                        uiHandler.post {
                            Toast.makeText(context, "Stop requested", Toast.LENGTH_SHORT).show()
                            fetchOverview()
                        }
                    }
                }
            }
            card.addView(stopBtn)
        } else {
            val badgeText = when (status) {
                "running" -> "Running"
                "failed", "error" -> "Failed"
                else -> "Done"
            }
            val badgeColor = if (status == "running") 0xFF1A73E8.toInt() else 0xFF5F6368.toInt()
            card.addView(tv(badgeText, 12f, badgeColor, bold = (status == "running")))
        }
        return card
    }

    private fun renderBackgroundTasksSubscreen(obj: JSONObject?) {
        content.removeAllViews()
        activeOrbView?.stopAnimation()
        activeOrbView = null
        elapsedLabelView = null

        val bgTasks = obj?.optJSONArray("backgroundTasks") ?: JSONArray()
        if (bgTasks.length() == 0) {
            content.addView(tv("No background tasks", 14f, 0xFF5F6368.toInt()))
            return
        }
        for (i in 0 until bgTasks.length()) {
            val t = bgTasks.optJSONObject(i) ?: continue
            content.addView(buildBackgroundTaskCard(t))
        }
    }

    private fun buildToolCallRow(
        label: String,
        status: String,
        durationSec: Double?,
        isFirst: Boolean,
        isLast: Boolean
    ): View {
        val isRunning = status == "running"
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(34)
            )
        }

        row.addView(
            TimelineDotView(context, status = status, drawTop = !isFirst, drawBottom = !isLast),
            LinearLayout.LayoutParams(dp(22), ViewGroup.LayoutParams.MATCH_PARENT).apply { marginEnd = dp(8) }
        )

        row.addView(
            tv(
                label,
                14f,
                if (isRunning) 0xFF202124.toInt() else 0xFF3C4043.toInt(),
                bold = isRunning,
                singleLine = true
            ),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) }
        )

        val rightText = when {
            isRunning -> "Running"
            durationSec != null -> String.format("%.1fs", durationSec.coerceAtLeast(0.0))
            else -> ""
        }
        val rightColor = if (isRunning) 0xFF1A73E8.toInt() else 0xFF5F6368.toInt()
        row.addView(tv(rightText, 13f, rightColor, bold = isRunning))
        return row
    }

    private class TimelineDotView(
        context: Context,
        private val status: String,
        private val drawTop: Boolean,
        private val drawBottom: Boolean
    ) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE8EAED.toInt()
            strokeWidth = 1.5f * density
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val cy = height * 0.5f
            if (drawTop) canvas.drawLine(cx, 0f, cx, cy, linePaint)
            if (drawBottom) canvas.drawLine(cx, cy, cx, height.toFloat(), linePaint)
            when (status) {
                "running" -> {
                    dotPaint.color = 0xFFD2E3FC.toInt()
                    canvas.drawCircle(cx, cy, 7.5f * density, dotPaint)
                    dotPaint.color = 0xFF1A73E8.toInt()
                    canvas.drawCircle(cx, cy, 3.5f * density, dotPaint)
                }
                "error", "failed" -> {
                    dotPaint.color = 0xFFEA4335.toInt()
                    canvas.drawCircle(cx, cy, 3.5f * density, dotPaint)
                }
                else -> {
                    dotPaint.color = 0xFF34A853.toInt()
                    canvas.drawCircle(cx, cy, 3.5f * density, dotPaint)
                }
            }
        }
    }
}
