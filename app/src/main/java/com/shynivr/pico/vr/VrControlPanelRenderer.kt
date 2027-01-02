package com.shynivr.pico.vr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.shynivr.pico.data.VrProjection
import com.shynivr.pico.data.VrStereoMode

/**
 * High-DPI (1440×680) glassmorphic VR floating control panel renderer.
 * Supports laser-pointer hover glow & click hit-testing across:
 *   - Playback + interactive seek bar + Volume (- / +)
 *   - Audio track cycling, Subtitle cycling, Playback speed, Theater dim, Sharpness
 *   - Projection modes (Flat / Curved / 180° / 360° / Fisheye 180°) & Stereo modes (2D / SBS / OU / Swaps)
 *   - Screen geometry (Size / Distance / Height / Curvature), passthrough, lock-to-head
 */
class VrControlPanelRenderer(
    private val width: Int = 1440,
    private val height: Int = 680
) {
    sealed class UiEvent {
        data class SeekTo(val fraction: Float) : UiEvent()
        data object TogglePlayPause : UiEvent()
        data object SeekBack : UiEvent()
        data object SeekForward : UiEvent()
        data object VolDown : UiEvent()
        data object VolUp : UiEvent()
        data object CycleAudioTrack : UiEvent()
        data object CycleSubtitle : UiEvent()
        data object CycleSpeed : UiEvent()
        data object CycleDim : UiEvent()
        data object CycleSharpness : UiEvent()
        data object TogglePassthrough : UiEvent()
        data object ToggleLockToHead : UiEvent()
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
        val volumePercent: Int = 80,
        val audioLabel: String = "오디오",
        val subtitleLabel: String = "자막: 자동",
        val speed: Float = 1.0f,
        val cinemaDim: Float = 0.65f,
        val sharpness: Float = 0.35f,
        val projection: VrProjection = VrProjection.CURVED,
        val stereo: VrStereoMode = VrStereoMode.MONO,
        val scale: Float = 1.25f,
        val distance: Float = 3.0f,
        val heightOffset: Float = 0.0f,
        val curvature: Float = 0.38f,
        val passthrough: Boolean = false,
        val lockToHead: Boolean = false,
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
    private val seekBarRect = RectF(48f, 108f, width - 48f, 162f)
    private var buttons: List<HitButton> = emptyList()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, 0f, height.toFloat(),
            Color.argb(242, 18, 24, 38),
            Color.argb(246, 9, 13, 22),
            Shader.TileMode.CLAMP
        )
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 82, 138, 198)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 120, 155, 200)
        strokeWidth = 2f
    }
    private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val btnStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 36f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(168, 192, 224)
        textSize = 23f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(112, 212, 255)
        textSize = 26f
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 24f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val readoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(228, 240, 255)
        textSize = 22f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(42, 54, 78) }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            48f, 0f, width - 48f, 0f,
            Color.rgb(56, 189, 248),
            Color.rgb(129, 140, 248),
            Shader.TileMode.CLAMP
        )
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val reticleGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(110, 79, 195, 247) }
    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(180, 240, 255) }

    private fun buildButtons(st: PanelState): List<HitButton> {
        val list = mutableListOf<HitButton>()

        // Top-right Exit button + Passthrough toggle
        list += HitButton("exit", RectF(width - 216f, 26f, width - 44f, 84f), "2D 나가기", danger = true, event = UiEvent.ExitTo2D)
        list += HitButton(
            "passthrough",
            RectF(width - 456f, 26f, width - 228f, 84f),
            if (st.passthrough) "패스스루 ON" else "패스스루 OFF",
            active = st.passthrough,
            event = UiEvent.TogglePassthrough
        )

        // Row 1: Playback + Volume + Recenter + Hide
        val r1y = 186f
        val r1h = 72f
        list += HitButton("back", RectF(48f, r1y, 212f, r1y + r1h), "◀◀ 15초", event = UiEvent.SeekBack)
        list += HitButton("play", RectF(228f, r1y, 496f, r1y + r1h), if (st.isPlaying) "❚❚ 일시정지" else "▶ 재생", accent = true, event = UiEvent.TogglePlayPause)
        list += HitButton("fwd", RectF(512f, r1y, 676f, r1y + r1h), "15초 ▶▶", event = UiEvent.SeekForward)
        list += HitButton("vol_m", RectF(696f, r1y, 774f, r1y + r1h), "🔉−", event = UiEvent.VolDown)
        list += HitButton("vol_p", RectF(874f, r1y, 952f, r1y + r1h), "🔊+", event = UiEvent.VolUp)
        list += HitButton("recenter", RectF(972f, r1y, 1184f, r1y + r1h), "정면 재설정", event = UiEvent.Recenter)
        list += HitButton("hide", RectF(1200f, r1y, width - 48f, r1y + r1h), "패널 숨김", event = UiEvent.HidePanel)

        // Row 2: Audio / Subtitle / Speed / Dim / Sharpness
        val r2y = 284f
        val r2h = 64f
        val dimLbl = when {
            st.cinemaDim >= 0.9f -> "조명: 암흑"
            st.cinemaDim >= 0.6f -> "조명: 어둡게"
            st.cinemaDim >= 0.3f -> "조명: 보통"
            else -> "조명: 밝게"
        }
        val sharpLbl = "선명도: ${(st.sharpness * 100).toInt()}%"
        list += HitButton("audio", RectF(48f, r2y, 376f, r2y + r2h), st.audioLabel.take(18), event = UiEvent.CycleAudioTrack)
        list += HitButton("sub", RectF(392f, r2y, 720f, r2y + r2h), st.subtitleLabel.take(18), event = UiEvent.CycleSubtitle)
        list += HitButton("speed", RectF(736f, r2y, 932f, r2y + r2h), "배속 ${st.speed}x", event = UiEvent.CycleSpeed)
        list += HitButton("dim", RectF(948f, r2y, 1164f, r2y + r2h), dimLbl, event = UiEvent.CycleDim)
        list += HitButton("sharp", RectF(1180f, r2y, width - 48f, r2y + r2h), sharpLbl, event = UiEvent.CycleSharpness)

        // Row 3: Projection
        val r3y = 382f
        val r3h = 62f
        var x = 170f
        VrProjection.entries.forEach { proj ->
            val w = 236f
            list += HitButton("proj_${proj.id}", RectF(x, r3y, x + w, r3y + r3h), proj.label, active = st.projection == proj, event = UiEvent.SetProjection(proj))
            x += w + 10f
        }

        // Row 4: Stereo 3D
        val r4y = 460f
        val r4h = 62f
        x = 186f
        VrStereoMode.entries.forEach { stereo ->
            val w = 186f
            list += HitButton("stereo_${stereo.id}", RectF(x, r4y, x + w, r4y + r4h), stereo.label, active = st.stereo == stereo, event = UiEvent.SetStereo(stereo))
            x += w + 10f
        }
        list += HitButton(
            "lock_head",
            RectF(1170f, r4y, width - 48f, r4y + r4h),
            if (st.lockToHead) "화면 고정 ON" else "화면 고정 OFF",
            active = st.lockToHead,
            event = UiEvent.ToggleLockToHead
        )

        // Row 5: Geometry adjustments (unmistakable steps!)
        val r5y = 556f
        val r5h = 74f
        fun addAdjust(group: String, startX: Float, onMinus: UiEvent, onPlus: UiEvent) {
            list += HitButton("${group}_m", RectF(startX, r5y, startX + 86f, r5y + r5h), "−", event = onMinus)
            list += HitButton("${group}_p", RectF(startX + 224f, r5y, startX + 310f, r5y + r5h), "+", event = onPlus)
        }
        addAdjust("scale", 48f, UiEvent.AdjustScale(-0.25f), UiEvent.AdjustScale(0.25f))
        addAdjust("dist", 392f, UiEvent.AdjustDistance(-0.5f), UiEvent.AdjustDistance(0.5f))
        addAdjust("height", 736f, UiEvent.AdjustHeight(-0.2f), UiEvent.AdjustHeight(0.2f))
        addAdjust("curve", 1080f, UiEvent.AdjustCurve(-0.15f), UiEvent.AdjustCurve(0.15f))

        return list
    }

    /** Returns the seek fraction (0..1) if the panel point lies on the seek bar, else null. */
    fun seekFraction(u: Float, v: Float): Float? {
        val px = u * width
        val py = v * height
        val touchArea = RectF(seekBarRect.left, seekBarRect.top - 26f, seekBarRect.right, seekBarRect.bottom + 26f)
        if (!touchArea.contains(px, py)) return null
        return ((px - seekBarRect.left) / seekBarRect.width()).coerceIn(0f, 1f)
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
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        // Glass card background & crisp rim
        val card = RectF(6f, 6f, width - 6f, height - 6f)
        canvas.drawRoundRect(card, 36f, 36f, bgPaint)
        canvas.drawRoundRect(card, 36f, 36f, borderPaint)

        // Header
        // Time readout is right-aligned at x = width - 486, so the 36sp title gets ~16 chars.
        val safeTitle = if (st.title.length > 17) st.title.take(16) + "…" else st.title
        canvas.drawText(safeTitle, 48f, 66f, titlePaint)
        canvas.drawText("${formatMs(st.positionMs)}  /  ${formatMs(st.durationMs)}", width - 486f, 64f, timePaint)

        // Seek bar
        val barRect = RectF(48f, 126f, width - 48f, 144f)
        canvas.drawRoundRect(barRect, 9f, 9f, trackPaint)
        val frac = if (st.durationMs > 0) (st.positionMs.toFloat() / st.durationMs).coerceIn(0f, 1f) else 0f
        val fillRight = (barRect.left + barRect.width() * frac).coerceAtLeast(barRect.left + 12f)
        canvas.drawRoundRect(RectF(barRect.left, barRect.top, fillRight, barRect.bottom), 9f, 9f, fillPaint)
        canvas.drawCircle(fillRight, barRect.centerY(), 16f, thumbPaint)

        // Volume readout between -/+ buttons
        canvas.drawText("볼륨", 824f, 216f, readoutPaint)
        canvas.drawText("${st.volumePercent}%", 824f, 246f, readoutPaint)

        // Subtle divider before VR mode controls
        canvas.drawLine(48f, 365f, width - 48f, 365f, dividerPaint)
        canvas.drawText("투영 방식", 48f, 421f, labelPaint)
        canvas.drawText("입체 (3D)", 48f, 499f, labelPaint)

        // Buttons with hover highlights
        val px = st.pointerU * width
        val py = st.pointerV * height
        for (b in buttons) {
            val hovered = st.pointerHover && b.rect.contains(px, py)
            btnPaint.color = when {
                b.danger -> if (hovered) Color.rgb(228, 78, 82) else Color.rgb(122, 42, 48)
                b.accent -> if (hovered) Color.rgb(126, 224, 255) else Color.rgb(56, 189, 248)
                b.active -> if (hovered) Color.rgb(86, 158, 228) else Color.rgb(44, 118, 190)
                else -> if (hovered) Color.rgb(66, 84, 118) else Color.rgb(28, 38, 58)
            }
            btnStrokePaint.color = if (hovered) Color.rgb(156, 236, 255) else Color.argb(110, 96, 130, 178)
            canvas.drawRoundRect(b.rect, 16f, 16f, btnPaint)
            canvas.drawRoundRect(b.rect, 16f, 16f, btnStrokePaint)
            btnTextPaint.color = if (b.accent) Color.rgb(5, 20, 34) else Color.WHITE
            val textY = b.rect.centerY() - (btnTextPaint.descent() + btnTextPaint.ascent()) / 2f
            canvas.drawText(b.label, b.rect.centerX(), textY, btnTextPaint)
        }

        // Geometry readouts
        fun drawReadout(cx: Float, label: String, value: String) {
            canvas.drawText(label, cx, 586f, readoutPaint)
            canvas.drawText(value, cx, 616f, readoutPaint)
        }
        drawReadout(203f, "크기 (우 스틱↑↓)", String.format("%.2fx", st.scale))
        drawReadout(547f, "거리", String.format("%.1fm", st.distance))
        drawReadout(891f, "높이", String.format("%+.1fm", st.heightOffset))
        drawReadout(1235f, "곡률", "${(st.curvature * 100).toInt()}%")

        // Soft glowing footer tip
        val tipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(150, 148, 172, 206)
            textSize = 18f
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("좌 스틱↑↓ 볼륨  ·  우 스틱↑↓ 크기  ·  좌/우 ±15초  ·  A/X 재생·정지  ·  B 나가기  ·  Y 패널  ·  그립 리센터", width * 0.5f, 658f, tipPaint)

        // Glowing reticle
        if (st.pointerHover) {
            canvas.drawCircle(px, py, 20f, reticleGlowPaint)
            canvas.drawCircle(px, py, 8f, reticlePaint)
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
