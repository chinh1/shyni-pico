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
 * High-DPI (1440×680) VR floating control panel renderer.
 *
 * Two pages with large, easy-to-hit laser targets:
 *   Page 0 (재생): seek bar, transport, volume, recenter, hide, audio/subtitle/speed/dim
 *   Page 1 (화면·3D): projection, stereo 3D, lock-to-head, passthrough, geometry steppers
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
        data object TogglePassthrough : UiEvent()
        data object ToggleLockToHead : UiEvent()
        data object Recenter : UiEvent()
        data object HidePanel : UiEvent()
        data object ExitTo2D : UiEvent()
        data class SwitchPage(val page: Int) : UiEvent()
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
        val projection: VrProjection = VrProjection.CURVED,
        val stereo: VrStereoMode = VrStereoMode.MONO,
        val scale: Float = 1.25f,
        val distance: Float = 3.0f,
        val heightOffset: Float = 0.0f,
        val curvature: Float = 0.38f,
        val passthrough: Boolean = false,
        val lockToHead: Boolean = false,
        val page: Int = 0,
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
        val big: Boolean = false,
        val event: UiEvent
    )

    val bitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val seekBarRect = RectF(48f, 124f, width - 48f, 146f)
    private var buttons: List<HitButton> = emptyList()
    private var currentPage = 0

    // Shared layout rects
    private val tabMainRect = RectF(1004f, 20f, 1192f, 86f)
    private val tabSettingsRect = RectF(1204f, 20f, 1392f, 86f)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, 0f, height.toFloat(),
            Color.argb(238, 13, 18, 28),
            Color.argb(244, 7, 10, 17),
            Shader.TileMode.CLAMP
        )
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 78, 128, 184)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val panelBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 20, 30, 48)
    }
    private val panelBoxStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 96, 130, 178)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(60, 120, 155, 200)
        strokeWidth = 2f
    }
    private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val btnStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 38f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val sectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(120, 190, 245)
        textSize = 23f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(120, 214, 255)
        textSize = 30f
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val readoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(232, 242, 255)
        textSize = 32f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val smallLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(150, 176, 210)
        textSize = 23f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val tipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 150, 174, 208)
        textSize = 21f
        textAlign = Paint.Align.CENTER
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(38, 50, 74) }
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
    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(184, 242, 255) }

    private fun buildButtons(st: PanelState): List<HitButton> {
        val list = mutableListOf<HitButton>()

        // Top-right page tabs (always visible)
        list += HitButton("tab_main", RectF(tabMainRect), "재생", active = st.page == 0, event = UiEvent.SwitchPage(0))
        list += HitButton("tab_settings", RectF(tabSettingsRect), "화면·3D", active = st.page == 1, event = UiEvent.SwitchPage(1))

        if (st.page == 0) {
            // Transport row
            val ty = 186f
            val tb = ty + 106f
            list += HitButton("back", RectF(48f, ty, 292f, tb), "◀◀ 15초", event = UiEvent.SeekBack)
            list += HitButton(
                "play", RectF(308f, ty, 700f, tb),
                if (st.isPlaying) "❚❚ 일시정지" else "▶ 재생",
                accent = true, big = true, event = UiEvent.TogglePlayPause
            )
            list += HitButton("fwd", RectF(716f, ty, 960f, tb), "15초 ▶▶", event = UiEvent.SeekForward)
            list += HitButton("settings", RectF(976f, ty, 1180f, tb), "설정", event = UiEvent.SwitchPage(1))
            list += HitButton("exit", RectF(1196f, ty, 1392f, tb), "나가기", danger = true, event = UiEvent.ExitTo2D)

            // Volume + recenter + hide
            val vy = 316f
            val vb = vy + 104f
            list += HitButton("vol_m", RectF(48f, vy, 200f, vb), "−", big = true, event = UiEvent.VolDown)
            list += HitButton("vol_p", RectF(480f, vy, 632f, vb), "+", big = true, event = UiEvent.VolUp)
            list += HitButton("recenter", RectF(668f, vy, 980f, vb), "정면 재설정", event = UiEvent.Recenter)
            list += HitButton("hide", RectF(1004f, vy, 1392f, vb), "패널 숨기기", event = UiEvent.HidePanel)

            // Quick toggles
            val qy = 444f
            val qb = qy + 112f
            val dimLbl = when {
                st.cinemaDim >= 0.9f -> "조명: 암흑"
                st.cinemaDim >= 0.6f -> "조명: 어둡게"
                st.cinemaDim >= 0.3f -> "조명: 보통"
                else -> "조명: 밝게"
            }
            list += HitButton("audio", RectF(48f, qy, 480f, qb), st.audioLabel, event = UiEvent.CycleAudioTrack)
            list += HitButton("sub", RectF(496f, qy, 928f, qb), st.subtitleLabel, event = UiEvent.CycleSubtitle)
            list += HitButton("speed", RectF(944f, qy, 1168f, qb), "배속 ${st.speed}x", event = UiEvent.CycleSpeed)
            list += HitButton("dim", RectF(1184f, qy, 1392f, qb), dimLbl, event = UiEvent.CycleDim)
        } else {
            // Projection tiles
            val pw = (1344f - 4f * 12f) / 5f
            run {
                var x = 48f
                VrProjection.entries.forEach { proj ->
                    list += HitButton(
                        "proj_${proj.id}", RectF(x, 150f, x + pw, 246f), proj.label,
                        active = st.projection == proj, event = UiEvent.SetProjection(proj)
                    )
                    x += pw + 12f
                }
            }
            // Stereo 3D tiles
            run {
                var x = 48f
                VrStereoMode.entries.forEach { stereo ->
                    list += HitButton(
                        "stereo_${stereo.id}", RectF(x, 294f, x + pw, 390f), stereo.label,
                        active = st.stereo == stereo, event = UiEvent.SetStereo(stereo)
                    )
                    x += pw + 12f
                }
            }
            // Toggles
            list += HitButton(
                "lock_head", RectF(48f, 410f, 708f, 506f),
                if (st.lockToHead) "화면 고정  ON" else "화면 고정  OFF",
                active = st.lockToHead, event = UiEvent.ToggleLockToHead
            )
            list += HitButton(
                "passthrough", RectF(732f, 410f, 1392f, 506f),
                if (st.passthrough) "패스스루  ON" else "패스스루  OFF",
                active = st.passthrough, event = UiEvent.TogglePassthrough
            )
            // Geometry steppers
            val boxW = (1344f - 3f * 12f) / 4f
            val gy = 522f
            val gh = 120f
            fun addAdjust(group: String, index: Int, onMinus: UiEvent, onPlus: UiEvent) {
                val x = 48f + index * (boxW + 12f)
                list += HitButton("${group}_m", RectF(x + 10f, gy + 48f, x + 84f, gy + gh - 10f), "−", big = true, event = onMinus)
                list += HitButton("${group}_p", RectF(x + boxW - 84f, gy + 48f, x + boxW - 10f, gy + gh - 10f), "+", big = true, event = onPlus)
            }
            addAdjust("scale", 0, UiEvent.AdjustScale(-0.15f), UiEvent.AdjustScale(0.15f))
            addAdjust("dist", 1, UiEvent.AdjustDistance(-0.3f), UiEvent.AdjustDistance(0.3f))
            addAdjust("height", 2, UiEvent.AdjustHeight(-0.1f), UiEvent.AdjustHeight(0.1f))
            addAdjust("curve", 3, UiEvent.AdjustCurve(-0.1f), UiEvent.AdjustCurve(0.1f))
        }
        return list
    }

    /** Returns the seek fraction (0..1) if the main page seek bar is under the pointer, else null. */
    fun seekFraction(u: Float, v: Float): Float? {
        if (currentPage != 0) return null
        val px = u * width
        val py = v * height
        val touchArea = RectF(seekBarRect.left, seekBarRect.top - 30f, seekBarRect.right, seekBarRect.bottom + 30f)
        if (!touchArea.contains(px, py)) return null
        return ((px - seekBarRect.left) / seekBarRect.width()).coerceIn(0f, 1f)
    }

    fun hitTest(u: Float, v: Float, state: PanelState): UiEvent? {
        val px = u * width
        val py = v * height
        if (state.page == 0 && seekBarRect.contains(px, py)) {
            val frac = ((px - seekBarRect.left) / seekBarRect.width()).coerceIn(0f, 1f)
            return UiEvent.SeekTo(frac)
        }
        val rect = RectF(seekBarRect.left, seekBarRect.top - 30f, seekBarRect.right, seekBarRect.bottom + 30f)
        if (state.page == 0 && rect.contains(px, py)) {
            val frac = ((px - seekBarRect.left) / seekBarRect.width()).coerceIn(0f, 1f)
            return UiEvent.SeekTo(frac)
        }
        for (btn in buttons.ifEmpty { buildButtons(state) }) {
            if (btn.rect.contains(px, py)) return btn.event
        }
        return null
    }

    private fun drawFittedText(text: String, cx: Float, baseline: Float, paint: Paint, maxWidth: Float, baseSize: Float) {
        paint.textSize = baseSize
        val w = paint.measureText(text)
        if (w > maxWidth && w > 0f) {
            paint.textSize = (baseSize * maxWidth / w).coerceAtLeast(16f)
        }
        canvas.drawText(text, cx, baseline, paint)
    }

    fun render(st: PanelState): Bitmap {
        currentPage = st.page
        buttons = buildButtons(st)
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        // Glass card background & crisp rim
        val card = RectF(6f, 6f, width - 6f, height - 6f)
        canvas.drawRoundRect(card, 38f, 38f, bgPaint)
        canvas.drawRoundRect(card, 38f, 38f, borderPaint)

        // Header: title (left) + time (main page) + tabs (right)
        titlePaint.textAlign = Paint.Align.LEFT
        titlePaint.textSize = 38f
        val rawTitle = if (st.page == 0) st.title.ifBlank { "재생 중" } else "화면 · 3D 설정"
        val maxTitleW = if (st.page == 0) 590f else 900f
        val title = if (titlePaint.measureText(rawTitle) > maxTitleW) {
            var cut = rawTitle
            while (cut.length > 1 && titlePaint.measureText("$cut…") > maxTitleW) cut = cut.dropLast(1)
            "$cut…"
        } else rawTitle
        canvas.drawText(title, 48f, 68f, titlePaint)
        if (st.page == 0) {
            canvas.drawText("${formatMs(st.positionMs)} / ${formatMs(st.durationMs)}", 986f, 66f, timePaint)
        }

        if (st.page == 0) {
            // Seek bar
            val barRect = seekBarRect
            canvas.drawRoundRect(barRect, 11f, 11f, trackPaint)
            val frac = if (st.durationMs > 0) (st.positionMs.toFloat() / st.durationMs).coerceIn(0f, 1f) else 0f
            val fillRight = (barRect.left + barRect.width() * frac).coerceAtLeast(barRect.left + 16f)
            canvas.drawRoundRect(RectF(barRect.left, barRect.top, fillRight, barRect.bottom), 11f, 11f, fillPaint)
            canvas.drawCircle(fillRight, barRect.centerY(), 20f, thumbPaint)

            // Volume readout between - / + buttons
            readoutPaint.textSize = 32f
            canvas.drawText("볼륨 ${st.volumePercent}%", 340f, 391f, readoutPaint)

            // Footer tip
            tipPaint.textSize = 21f
            canvas.drawText(
                "A/X 재생·정지  ·  B 뒤로가기  ·  Y 패널  ·  좌스틱 볼륨/시크  ·  우스틱 크기/시크  ·  스퀴즈 리센터",
                width * 0.5f, 650f, tipPaint
            )
        } else {
            canvas.drawText("투영", 48f, 140f, sectionPaint)
            canvas.drawText("입체 3D", 48f, 284f, sectionPaint)
            canvas.drawText("화면 옵션", 48f, 400f, sectionPaint)
            canvas.drawText("화면 조정", 48f, 512f, sectionPaint)

            // Geometry group boxes + labels + values
            val boxW = (1344f - 3f * 12f) / 4f
            val gy = 522f
            val gh = 120f
            val labels = listOf("화면 크기", "거리", "높이", "곡률")
            val values = listOf(
                String.format("%.2fx", st.scale),
                String.format("%.1fm", st.distance),
                String.format("%+.2fm", st.heightOffset),
                "${(st.curvature * 100).toInt()}%"
            )
            for (i in 0..3) {
                val x = 48f + i * (boxW + 12f)
                val box = RectF(x, gy, x + boxW, gy + gh)
                canvas.drawRoundRect(box, 20f, 20f, panelBoxPaint)
                canvas.drawRoundRect(box, 20f, 20f, panelBoxStroke)
                smallLabelPaint.textSize = 23f
                canvas.drawText(labels[i], x + boxW / 2f, gy + 34f, smallLabelPaint)
                readoutPaint.textSize = 32f
                drawFittedText(values[i], x + boxW / 2f, gy + 94f, readoutPaint, boxW - 180f, 32f)
            }
            tipPaint.textSize = 20f
            canvas.drawText(
                "우스틱↑↓ 크기  ·  좌스틱↑↓ 볼륨  ·  좌/우 스틱←→ 시크  ·  스퀴즈/우스틱 클릭 리센터  ·  B 나가기",
                width * 0.5f, 668f, tipPaint
            )
        }

        // Buttons with hover highlights
        val px = st.pointerU * width
        val py = st.pointerV * height
        for (b in buttons) {
            val hovered = st.pointerHover && b.rect.contains(px, py)
            btnPaint.color = when {
                b.danger -> if (hovered) Color.rgb(228, 78, 82) else Color.rgb(118, 40, 46)
                b.accent -> if (hovered) Color.rgb(134, 228, 255) else Color.rgb(56, 189, 248)
                b.active -> if (hovered) Color.rgb(92, 164, 234) else Color.rgb(42, 116, 190)
                else -> if (hovered) Color.rgb(66, 86, 122) else Color.rgb(26, 36, 56)
            }
            btnStrokePaint.color = if (hovered) Color.rgb(160, 238, 255) else Color.argb(110, 96, 130, 178)
            canvas.drawRoundRect(b.rect, 20f, 20f, btnPaint)
            canvas.drawRoundRect(b.rect, 20f, 20f, btnStrokePaint)
            btnTextPaint.color = if (b.accent) Color.rgb(5, 20, 34) else Color.WHITE
            val baseSize = when {
                b.big -> 40f
                b.id.startsWith("tab_") -> 26f
                b.id.startsWith("proj_") || b.id.startsWith("stereo_") -> 27f
                b.id.endsWith("_m") || b.id.endsWith("_p") -> 40f
                else -> 30f
            }
            val textY = b.rect.centerY() - (btnTextPaint.descent() + btnTextPaint.ascent()) / 2f
            drawFittedText(b.label, b.rect.centerX(), textY, btnTextPaint, b.rect.width() - 22f, baseSize)
        }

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
