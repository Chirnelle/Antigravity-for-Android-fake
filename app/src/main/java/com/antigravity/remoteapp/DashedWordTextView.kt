package com.antigravity.remoteapp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.widget.TextView

/** TextView that draws a dashed underline beneath the last occurrence of [dashedWord]. */
internal class DashedWordTextView(context: Context) : TextView(context) {
    var dashedWord: String? = null

    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = context.resources.displayMetrics.density * 1.4f
        pathEffect = DashPathEffect(
            floatArrayOf(
                context.resources.displayMetrics.density * 3f,
                context.resources.displayMetrics.density * 2.5f
            ), 0f
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val word = dashedWord?.takeIf { it.isNotEmpty() } ?: return
        val full = text?.toString() ?: return
        val start = full.lastIndexOf(word)
        if (start < 0) return
        val l = layout ?: return
        val line = l.getLineForOffset(start)
        val x1 = l.getPrimaryHorizontal(start) + totalPaddingLeft
        val x2 = l.getPrimaryHorizontal(start + word.length) + totalPaddingLeft
        val y = l.getLineBaseline(line) + totalPaddingTop + context.resources.displayMetrics.density * 3f
        dashPaint.color = currentTextColor
        canvas.drawLine(minOf(x1, x2), y, maxOf(x1, x2), y, dashPaint)
    }
}
