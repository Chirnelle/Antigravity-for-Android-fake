package com.antigravity.remoteapp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Choreographer
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

class AgentOrbView(context: Context) : View(context) {

    enum class AgentState { RUNNING, THINKING, WAITING, IDLE, DONE }

    var state: AgentState = AgentState.IDLE
        set(value) { field = value; invalidate() }

    private data class Pt(val x: Float, val y: Float, val z: Float)
    private data class Proj(val sx: Float, val sy: Float, val depth: Float, val idx: Int)

    private val pts: List<Pt> = run {
        val n = 72
        val off = 2f / n
        val inc = (Math.PI * (3.0 - Math.sqrt(5.0))).toFloat()
        (0 until n).map { i ->
            val y = i * off - 1f + off / 2f
            val r = Math.sqrt((1f - y * y).toDouble()).toFloat()
            val phi = i * inc
            Pt(r * cos(phi), y, r * sin(phi))
        }
    }

    private val dotMin = 0.9f.dp
    private val dotMax = 2.2f.dp
    private val sizeDp = 44f.dp

    private var rotY = 0f
    private var rotX = 0f
    private var lastNs = 0L
    private var pulse = 0f
    private var animating = false

    private val choreCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!animating) return
            val dt = if (lastNs == 0L) 0f else (frameTimeNanos - lastNs) / 1e9f
            lastNs = frameTimeNanos
            val speed = when (state) {
                AgentState.RUNNING -> 1.5f
                AgentState.THINKING -> 0.95f
                AgentState.WAITING -> 0.45f
                AgentState.IDLE, AgentState.DONE -> 0.18f
            }
            rotY += speed * dt
            pulse += dt
            rotX = 0.3f * sin(pulse * 0.7f)
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun startAnimation() {
        if (animating) return
        animating = true; lastNs = 0L
        Choreographer.getInstance().postFrameCallback(choreCallback)
    }

    fun stopAnimation() {
        if (!animating) return
        animating = false
        Choreographer.getInstance().removeFrameCallback(choreCallback)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); startAnimation() }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); stopAnimation() }
    override fun onVisibilityChanged(changed: View, v: Int) { if (v != VISIBLE) stopAnimation() else startAnimation() }

    override fun onMeasure(wms: Int, hms: Int) {
        super.onMeasure(wms, hms)
        val s = sizeDp.toInt()
        setMeasuredDimension(s, s)
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val projList = ArrayList<Proj>(pts.size)

    override fun onDraw(canvas: Canvas) {
        val w = width; val h = height
        val cx = w / 2f; val cy = h / 2f
        val scale = minOf(w, h) / 2.6f
        val cyR = cos(rotY); val syR = sin(rotY)
        val cxR = cos(rotX); val sxR = sin(rotX)
        val base = when (state) {
            AgentState.RUNNING -> 0x202124; AgentState.THINKING -> 0x3C4043
            else -> 0x5F6368
        }
        val accent = if (state == AgentState.RUNNING) 0x1A73E8 else if (state == AgentState.THINKING) 0x4285F4 else 0
        val breath = if (state == AgentState.RUNNING) 0.94f + 0.11f * (0.5f + 0.5f * sin(pulse * 4f))
                     else 1f
        projList.clear()
        for (i in pts.indices) {
            val p = pts[i]
            val xy = p.x * cyR - p.z * syR
            val zy1 = p.x * syR + p.z * cyR
            val yy = p.y * cxR - zy1 * sxR
            val zz = p.y * sxR + zy1 * cxR
            val persp = 2.6f / (2.6f - zz)
            projList.add(Proj(cx + xy * persp * scale * breath, cy + yy * persp * scale * breath, zz, i))
        }
        projList.sortByDescending { it.depth }
        for (p in projList) {
            val t = (p.depth + 1f) * 0.5f
            val r = dotMin + (dotMax - dotMin) * t
            val a = (0.16f + 0.79f * t).coerceIn(0f, 1f)
            val isAccent = (p.idx % 5 == 0) && (state == AgentState.RUNNING || state == AgentState.THINKING) && p.depth > 0f
            val col = if (isAccent) accent else base
            paint.color = col
            paint.alpha = (a * 255).toInt()
            canvas.drawCircle(p.sx, p.sy, r, paint)
        }
    }

    private val Float.dp get() = this * resources.displayMetrics.density
}

class SegmentedDotProgressView(context: Context) : View(context) {

    var progress: Float = 0f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }

    private val hDp = 14f.dp
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF1F3F4 }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE0E3E7 }
    private val dotOn = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x5F6368 }
    private val dotOff = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD2D6DC }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x202124 }
    private val dotR = 1.5f.dp

    override fun onMeasure(wms: Int, hms: Int) {
        super.onMeasure(wms, hms)
        setMeasuredDimension(MeasureSpec.getSize(wms), hDp.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val rad = h / 2f
        canvas.drawRoundRect(0f, 0f, w, h, rad, rad, trackPaint)
        val fw = w * progress
        if (fw > 0f) canvas.drawRoundRect(0f, 0f, fw, h, rad, rad, fillPaint)
        val n = 16; val pad = rad
        val avail = w - pad * 2; val step = if (n > 1) avail / (n - 1) else 0f
        for (i in 0 until n) {
            val dx = pad + i * step
            val filled = (dx <= fw)
            canvas.drawCircle(dx, rad, dotR, if (filled) dotOn else dotOff)
        }
        if (progress > 0f && progress < 1f) {
            val cw = 2.5f.dp; val chH = h * 0.62f; val cy0 = (h - chH) / 2f
            canvas.drawRoundRect(fw - cw / 2f, cy0, fw + cw / 2f, cy0 + chH, cw / 2f, cw / 2f, cursorPaint)
        }
    }

    private val Float.dp get() = this * resources.displayMetrics.density
}

class StepSpinnerView(context: Context) : View(context) {

    private val sDp = 16f.dp
    private val strokeW = 1.7f.dp
    private var angle = 0f
    private var lastNs = 0L
    private var animating = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x202124; style = Paint.Style.STROKE; strokeWidth = strokeW; strokeCap = Paint.Cap.ROUND }

    private val cb = object : Choreographer.FrameCallback {
        override fun doFrame(ns: Long) {
            if (!animating) return
            val dt = if (lastNs == 0L) 0f else (ns - lastNs) / 1e9f
            lastNs = ns
            angle = (angle + 360f * 2.2f * dt) % 360f
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun startAnimation() { if (!animating) { animating = true; lastNs = 0L; Choreographer.getInstance().postFrameCallback(cb) } }
    fun stopAnimation() { if (animating) { animating = false; Choreographer.getInstance().removeFrameCallback(cb) } }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); startAnimation() }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); stopAnimation() }
    override fun onVisibilityChanged(changed: View, v: Int) { if (v != VISIBLE) stopAnimation() else startAnimation() }

    override fun onMeasure(wms: Int, hms: Int) {
        super.onMeasure(wms, hms)
        val s = sDp.toInt(); setMeasuredDimension(s, s)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val r = (minOf(width, height) - strokeW) / 2f
        val sweep = 250f
        canvas.drawArc(cx - r, cy - r, cx + r, cy + r, angle, sweep, false, paint)
    }

    private val Float.dp get() = this * resources.displayMetrics.density
}
