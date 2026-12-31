package com.shynivr.pico.vr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.shynivr.pico.data.VrProjection
import com.shynivr.pico.data.VrStereoMode

/**
 * Renders the dedicated VR-only floating control panel into a crisp RGBA bitmap
 * and handles controller laser-pointer (u, v) hover & click hit-testing.
 */
class VrControlPanelRenderer(
    private val width: Int = 1280,
    private val height: Int = 566
) {
    sealed class UiEvent {
        data class SeekTo(val fraction: Float) : UiEvent()
        data object TogglePlayPause : UiEvent()
        data object SeekBack : UiEvent()
        data object SeekForward : UiEvent()
        data object Recenter : UiEvent()
        data object HidePanel : UiEvent()
        data object ExitTo2D : UiEvent()
        data class SetProjection(val mode: VrProjection) : UiEvent()
        data class SetStereo(val mode: VrStereoMode) : UiEvent()
        data class AdjustScale(val delta: Float) : UiEvent()
        data class AdjustDistance(val delta: Float) : UiEvent()
        data class AdjustHeight(val delta: Float) : UiEvent()
        data class AdjustCurve(val delta: Float) : UiEvent()
    }

    data class PanelState(
        val title: String = "",
        val isPlaying: Boolean = true,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val projection: VrProjection = VrProjection.CURVED,
        val stereo: VrStereoMode = VrStereoMode.MONO,
        val scale: Float = 1.0f,
        val distance: Float = 3.2f,
        val heightOffset: Float = 0.0f,
        val curvature: Float = 0.45f,
        val pointerU: Float = 0f,
        val pointerV: Float = 0f,
        val pointerHover: Boolean = false
    )

    private data class HitButton(
        val id: String,
        val rect: RectF,
        val label: String,
        val active: Boolean = false,
        val accent: Boolean = false,
        val danger: Boolean = false,
        val event: UiEvent
    )

    val bitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val seekBarRect = RectF(46f, 108f, width - 46f, 152f)
    private var buttons: List<HitButton> = emptyList()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(238, 12, 16, 26) }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 62, 92, 130)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val btnStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(172, 190, 218)
        textSize = 24f
    }
    private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 25f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(42, 52, 72) }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(79, 195, 247) }
    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(120, 224, 255)
        style = Paint.Style.FILL
    }

    private fun buildButtons(st: PanelState): List<HitButton> {
        val list = mutableListOf<HitButton>()

        // Top-right Exit button
        list += HitButton("exit", RectF(width - 210f, 24f, width - 38f, 80f), "2D로 나가기", danger = true, event = UiEvent.ExitTo2D)

        // Row 1: playback controls
        val r1y = 196f
        val r1h = 68f
        list += HitButton("back", RectF(46f, r1y, 246f, r1y + r1h), "◀◀ 15초", event = UiEvent.SeekBack)
        list += HitButton("play", RectF(266f, r1y, 586f, r1y + r1h), if (st.isPlaying) "❚❚ 일시정지" else "▶ 재생", accent = true, event = UiEvent.TogglePlayPause)
        list += HitButton("fwd", RectF(606f, r1y, 806f, r1y + r1h), "15초 ▶▶", event = UiEvent.SeekForward)
        list += HitButton("recenter", RectF(826f, r1y, 1026f, r1y + r1h), "정면 재설정", event = UiEvent.Recenter)
        list += HitButton("hide", RectF(1046f, r1y, width - 46f, r1y + r1h), "패널 숨김", event = UiEvent.HidePanel)

        // Row 2: Projection mode
        val r2y = 290f
        val r2h = 60f
        var x = 180f
        VrProjection.entries.forEach { proj ->
            val w = 152f
            list += HitButton("proj_${proj.id}", RectF(x, r2y, x + w, r2y + r2h), proj.label, active = st.projection == proj, event = UiEvent.SetProjection(proj))
            x += w + 14f
        }

        // Row 3: Stereo mode
        val r3y = 370f
        val r3h = 60f
        x = 180f
        VrStereoMode.entries.forEach { stereo ->
            val w = 178f
            list += HitButton("stereo_${stereo.id}", RectF(x, r3y, x + w, r3y + r3h), stereo.label, active = st.stereo == stereo, event = UiEvent.SetStereo(stereo))
            x += w + 14f
        }

        // Row 4: Theater adjustments (Size / Distance / Height / Curvature)
        val r4y = 456f
        val r4h = 64f
        fun addAdjust(group: String, startX: Float, label: String, onMinus: UiEvent, onPlus: UiEvent) {
            list += HitButton("${group}_m", RectF(startX, r4y, startX + 76f, r4y + r4h), "−", event = onMinus)
            list += HitButton("${group}_p", RectF(startX + 196f, r4y, startX + 272f, r4y + r4h), "+", event = onPlus)
            // label drawn separately in render()
            @Suppress("UNUSED_EXPRESSION") label
        }
        addAdjust("scale", 46f, "크기", UiEvent.AdjustScale(-0.15f), UiEvent.AdjustScale(0.15f))
        addAdjust("dist", 352f, "거리", UiEvent.AdjustDistance(-0.35f), UiEvent.AdjustDistance(0.35f))
        addAdjust("height", 658f, "높이", UiEvent.AdjustHeight(-0.15f), UiEvent.AdjustHeight(0.15f))
        addAdjust("curve", 964f, "곡률", UiEvent.AdjustCurve(-0.15f), UiEvent.AdjustCurve(0.15f))

        return list
    }

    fun hitTest(u: Float, v: Float, state: PanelState): UiEvent? {
        val px = u * width
        val py = v * height
        if (seekBarRect.contains(px, py)) {
            val frac = ((px - seekBarRect.left) / seekBarRect.width()).coerceIn(0f, 1f)
            return UiEvent.SeekTo(frac)
        }
        for (btn in buttons.ifEmpty { buildButtons(state) }) {
            if (btn.rect.contains(px, py)) return btn.event
        }
        return null
    }

    fun render(st: PanelState): Bitmap {
        buttons = buildButtons(st)
        canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)

        // Outer rounded card
        val card = RectF(6f, 6f, width - 6f, height - 6f)
        canvas.drawRoundRect(card, 32f, 32f, bgPaint)
        canvas.drawRoundRect(card, 32f, 32f, borderPaint)

        // Title & time
        val safeTitle = if (st.title.length > 36) st.title.take(35) + "…" else st.title
        canvas.drawText(safeTitle, 46f, 64f, titlePaint)
        val timeText = "${formatMs(st.positionMs)}  /  ${formatMs(st.durationMs)}"
        val timePaint = Paint(labelPaint).apply { textAlign = Paint.Align.RIGHT; color = Color.rgb(120, 200, 240) }
        canvas.drawText(timeText, width - 236f, 62f, timePaint)

        // Seek bar
        val barRect = RectF(46f, 122f, width - 46f, 138f)
        canvas.drawRoundRect(barRect, 8f, 8f, trackPaint)
        val frac = if (st.durationMs > 0) (st.positionMs.toFloat() / st.durationMs).coerceIn(0f, 1f) else 0f
        val fillRight = barRect.left + barRect.width() * frac
        canvas.drawRoundRect(RectF(barRect.left, barRect.top, fillRight, barRect.bottom), 8f, 8f, fillPaint)
        canvas.drawCircle(fillRight, barRect.centerY(), 14f, fillPaint)

        // Row labels
        canvas.drawText("투영 방식", 46f, 328f, labelPaint)
        canvas.drawText("입체(3D)", 46f, 408f, labelPaint)

        // Buttons with hover state
        val px = st.pointerU * width
        val py = st.pointerV * height
        for (b in buttons) {
            val hovered = st.pointerHover && b.rect.contains(px, py)
            btnPaint.color = when {
                b.danger -> if (hovered) Color.rgb(210, 72, 72) else Color.rgb(112, 42, 48)
                b.accent -> if (hovered) Color.rgb(112, 214, 255) else Color.rgb(52, 168, 224)
                b.active -> if (hovered) Color.rgb(74, 148, 210) else Color.rgb(42, 112, 174)
                else -> if (hovered) Color.rgb(64, 78, 108) else Color.rgb(30, 38, 56)
            }
            btnStrokePaint.color = if (hovered) Color.rgb(140, 230, 255) else Color.argb(120, 90, 120, 160)
            canvas.drawRoundRect(b.rect, 14f, 14f, btnPaint)
            canvas.drawRoundRect(b.rect, 14f, 14f, btnStrokePaint)
            btnTextPaint.color = if (b.accent) Color.rgb(6, 20, 34) else Color.WHITE
            val textY = b.rect.centerY() - (btnTextPaint.descent() + btnTextPaint.ascent()) / 2f
            canvas.drawText(b.label, b.rect.centerX(), textY, btnTextPaint)
        }

        // Adjustment readouts between - and + buttons
        val valPaint = Paint(btnTextPaint).apply { textSize = 22f; color = Color.rgb(224, 236, 255) }
        fun drawReadout(centerX: Float, name: String, value: String) {
            canvas.drawText(name, centerX, 480f, valPaint)
            canvas.drawText(value, centerX, 509f, valPaint)
        }
        drawReadout(182f, "크기", String.format("%.1fx", st.scale))
        drawReadout(488f, "거리", String.format("%.1fm", st.distance))
        drawReadout(794f, "높이", String.format("%+.1fm", st.heightOffset))
        drawReadout(1100f, "곡률", "${(st.curvature * 100).toInt()}%")

        // Pointer reticle
        if (st.pointerHover) {
            canvas.drawCircle(px, py, 10f, reticlePaint)
        }
        return bitmap
    }

    private fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}
