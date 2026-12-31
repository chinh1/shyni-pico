package com.shynivr.pico.vr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint

/**
 * Renders Media3 subtitle cues onto a transparent ARGB bitmap displayed
 * as a comfortable-depth VR overlay quad slightly in front of the screen.
 */
class VrSubtitleRenderer(
    private val width: Int = 1280,
    private val height: Int = 196
) {
    val bitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 0, 0, 0) }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 44f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setShadowLayer(4f, 0f, 2f, Color.BLACK)
    }

    private var lastText: String = "\u0000"

    fun renderIfChanged(text: String, textSizeSp: Float = 44f): Bitmap? {
        val cleaned = text.trim()
        val key = "$textSizeSp|$cleaned"
        if (key == lastText) return null
        lastText = key

        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        if (cleaned.isEmpty()) return bitmap

        textPaint.textSize = textSizeSp.coerceIn(26f, 62f)
        val maxTextW = width - 96
        val layout = StaticLayout.Builder.obtain(cleaned, 0, cleaned.length, textPaint, maxTextW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(4f, 1.15f)
            .setMaxLines(3)
            .build()

        var maxLineW = 0f
        for (i in 0 until layout.lineCount) {
            maxLineW = maxOf(maxLineW, layout.getLineWidth(i))
        }
        val boxW = (maxLineW + 52f).coerceAtMost(width - 24f)
        val boxH = (layout.height + 26f).coerceAtMost(height - 12f)
        val left = (width - boxW) * 0.5f
        val top = height - boxH - 12f
        canvas.drawRoundRect(RectF(left, top, left + boxW, top + boxH), 16f, 16f, bgPaint)

        canvas.save()
        canvas.translate((width - maxTextW) * 0.5f, top + 13f)
        layout.draw(canvas)
        canvas.restore()
        return bitmap
    }
}
