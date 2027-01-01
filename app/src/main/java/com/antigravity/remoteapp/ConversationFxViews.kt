package com.antigravity.remoteapp

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import kotlin.math.min

/**
 * Soft blue halo hugging the composer card's left, right and bottom edges; the top edge is
 * smoothly suppressed by a gradient mask. Blurred strokes follow the card's rounded outline and
 * DST_IN gradient masks fade the halo at view boundaries so no straight clipping lines appear.
 */
class ComposerGlowView(context: Context) : View(context) {
    var cardInsetPx: Float = ConvStyle.px(context, 3f)
    var radiusPx: Float = ConvStyle.px(context, 28f)
    var bottomGapPx: Float = ConvStyle.px(context, 24f)
    var cardTopPx: Float = ConvStyle.px(context, 4f)

    private val topShadowPaints = listOf(
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = ConvStyle.px(context, 7f)
            color = 0x185F6B7A
            maskFilter = BlurMaskFilter(ConvStyle.px(context, 9f), BlurMaskFilter.Blur.NORMAL)
        },
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = ConvStyle.px(context, 2.4f)
            color = 0x225F6B7A
            maskFilter = BlurMaskFilter(ConvStyle.px(context, 3.5f), BlurMaskFilter.Blur.NORMAL)
        }
    )
    private val glowPaints = listOf(
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = ConvStyle.px(context, 13f)
            color = 0x283186FF.toInt()
            maskFilter = BlurMaskFilter(ConvStyle.px(context, 15f), BlurMaskFilter.Blur.NORMAL)
        },
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = ConvStyle.px(context, 7.5f)
            color = 0x583A8DFF.toInt()
            maskFilter = BlurMaskFilter(ConvStyle.px(context, 11f), BlurMaskFilter.Blur.NORMAL)
        },
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = ConvStyle.px(context, 2.4f)
            color = 0x725CA8FF.toInt()
            maskFilter = BlurMaskFilter(ConvStyle.px(context, 4.2f), BlurMaskFilter.Blur.NORMAL)
        }
    )
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private val cardRect = RectF()
    private val cardPath = Path()

    init {
        setWillNotDraw(false)
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cardBottom = h - bottomGapPx
        if (cardBottom <= cardTopPx + radiusPx * 0.5f) return

        cardRect.set(cardInsetPx, cardTopPx, w - cardInsetPx, cardBottom)
        cardPath.reset()
        cardPath.addRoundRect(cardRect, radiusPx, radiusPx, Path.Direction.CW)

        // 1) Top cool-neutral shadow: tapers smoothly downward into the side corners so it never
        // terminates abruptly or muddies the lower blue glow.
        val shadowCount = canvas.saveLayer(0f, 0f, w, h, null)
        for (paint in topShadowPaints) {
            canvas.drawPath(cardPath, paint)
        }
        val shadowStart = cardTopPx - ConvStyle.px(context, 4f)
        val shadowEnd = cardTopPx + radiusPx * 1.65f
        maskPaint.shader = LinearGradient(
            0f, shadowStart, 0f, shadowEnd,
            intArrayOf(0xFFFFFFFF.toInt(), 0xCCFFFFFF.toInt(), 0x55FFFFFF, 0x14FFFFFF, 0x00000000),
            floatArrayOf(0f, 0.28f, 0.58f, 0.82f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, maskPaint)
        canvas.restoreToCount(shadowCount)

        // 2) Bottom & side blue glow: tapers smoothly upward into the top corners (outer wider glow
        // fades out earlier than inner tight glow, creating a narrowing taper into the shadow zone).
        val count = canvas.saveLayer(0f, 0f, w, h, null)
        for ((idx, paint) in glowPaints.withIndex()) {
            val layer = canvas.saveLayer(0f, 0f, w, h, null)
            canvas.drawPath(cardPath, paint)
            val topStart = cardTopPx + radiusPx * (if (idx == 0) 0.42f else if (idx == 1) 0.24f else 0.08f)
            val topFull = cardTopPx + radiusPx * (if (idx == 0) 1.75f else if (idx == 1) 1.45f else 1.10f)
            maskPaint.shader = LinearGradient(
                0f, topStart, 0f, topFull,
                intArrayOf(0x00000000, 0x1AFFFFFF, 0x66FFFFFF, 0xCCFFFFFF.toInt(), 0xFFFFFFFF.toInt()),
                floatArrayOf(0f, 0.25f, 0.55f, 0.82f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, maskPaint)
            canvas.restoreToCount(layer)
        }

        val sideFade = ConvStyle.px(context, 5f)
        maskPaint.shader = LinearGradient(
            0f, 0f, sideFade, 0f,
            0x00000000, 0xFFFFFFFF.toInt(), Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, maskPaint)

        maskPaint.shader = LinearGradient(
            w, 0f, w - sideFade, 0f,
            0x00000000, 0xFFFFFFFF.toInt(), Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, maskPaint)

        val bottomFade = ConvStyle.px(context, 8f)
        maskPaint.shader = LinearGradient(
            0f, h, 0f, h - bottomFade,
            0x00000000, 0xFFFFFFFF.toInt(), Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, maskPaint)

        canvas.restoreToCount(count)
    }
}

/**
 * Soft, restrained shadow leaking just outside the composer card's rounded top edge and upper
 * corner arcs. Drawn behind the opaque white card; concentric rounded strokes outside the card
 * boundary follow the corner curvature instead of a straight rectangular gradient.
 */
class TopEdgeShadowView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    var cardInsetPx: Float = ConvStyle.px(context, 3f)
    var cardTopPx: Float = ConvStyle.px(context, 8f)
    var radiusPx: Float = ConvStyle.px(context, 28f)
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        // Restrict to the top edge + upper corner curvature only (below that is the side wall).
        canvas.save()
        canvas.clipRect(0f, 0f, width.toFloat(), cardTopPx + radiusPx)
        val left = cardInsetPx
        val right = width.toFloat() - cardInsetPx
        val bottom = height.toFloat() + radiusPx * 2f
        val layers = intArrayOf(
            0x24000000, 0x1A000000, 0x12000000, 0x0B000000, 0x06000000, 0x03000000
        )
        val step = ConvStyle.px(context, 0.72f)
        val maxOutset = step * 4.7f
        for (i in layers.indices) {
            val outset = (step * (i + 0.55f)).coerceAtMost(maxOutset)
            paint.color = layers[i]
            paint.strokeWidth = step * 1.65f
            rect.set(left - outset, cardTopPx - outset, right + outset, bottom + outset)
            val r = radiusPx + outset
            canvas.drawRoundRect(rect, r, r, paint)
        }
        canvas.restore()
    }
}

/** Circular pull-to-load ring: tracks pull progress and spins while older messages load. */
class PullLoadRingView(context: Context) : View(context) {
    private val stroke = ConvStyle.px(context, 2.2f)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeCap = Paint.Cap.ROUND
        color = 0xFFD7DDE7.toInt()
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeCap = Paint.Cap.ROUND
        color = ConvStyle.ACCENT
    }
    private var progress = 0f
    private var spinning = false
    private var spinStartedAt = 0L

    init {
        layoutParams = android.widget.FrameLayout.LayoutParams(
            ConvStyle.dp(context, 32f), ConvStyle.dp(context, 32f),
            android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
        )
        visibility = View.GONE
    }

    fun setPullProgress(value: Float) {
        val next = value.coerceIn(0f, 1f)
        if (next == progress) return
        progress = next
        invalidate()
    }

    fun startSpin() {
        spinning = true
        spinStartedAt = SystemClock.uptimeMillis()
        invalidate()
    }

    fun stopSpin() {
        spinning = false
        invalidate()
    }

    fun resetRing() {
        spinning = false
        progress = 0f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) / 2f - stroke
        if (radius <= 0f) return
        canvas.drawCircle(cx, cy, radius, trackPaint)
        if (spinning) {
            val angle = ((SystemClock.uptimeMillis() - spinStartedAt) * 0.38f) % 360f
            canvas.drawArc(cx - radius, cy - radius, cx + radius, cy + radius, angle, 285f, false, arcPaint)
            postInvalidateOnAnimation()
        } else if (progress > 0.02f) {
            canvas.drawArc(cx - radius, cy - radius, cx + radius, cy + radius, -90f, 285f * progress, false, arcPaint)
        }
    }
}
