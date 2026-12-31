package com.shynivr.pico.vr

import android.content.Intent
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.shynivr.pico.MainActivity
import com.shynivr.pico.data.PrefsStore
import com.shynivr.pico.data.ResolvedPlayback
import com.shynivr.pico.data.ShyniApi
import com.shynivr.pico.data.VrPreferences
import com.shynivr.pico.data.VrProjection
import com.shynivr.pico.data.VrStereoMode
import com.shynivr.pico.player2d.Player2DActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dedicated immersive OpenXR VR theater player activity for PICO 4 & PICO 4 Ultra.
 * Runs Media3 ExoPlayer decoding into a zero-copy SurfaceTexture mapped onto OpenXR
 * stereo geometry (Flat / Curved / 180° / 360° with Mono / SBS / OU packing),
 * paired with a separate VR-only floating control panel and subtitle overlay quad.
 */
class VrPlayerActivity : ComponentActivity(), NativeXrBridge.Listener {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val texMatrix = FloatArray(16)
    private val newFrameAvailable = AtomicBoolean(false)

    private lateinit var bridge: NativeXrBridge
    private val panelRenderer = VrControlPanelRenderer()
    private val subtitleRenderer = VrSubtitleRenderer()

    private var exoPlayer: ExoPlayer? = null
    private var videoTexture: SurfaceTexture? = null
    private var videoSurface: Surface? = null

    private var playback: ResolvedPlayback? = null
    private var vrPrefs: VrPreferences = VrPreferences()

    private var projection: VrProjection = VrProjection.CURVED
    private var stereo: VrStereoMode = VrStereoMode.MONO
    private var panelVisible: Boolean = true
    private var lastHoverU = 0f
    private var lastHoverV = 0f
    private var lastHovered = false
    private var lastPanelDrawMs = 0L
    private var currentSubtitleText = ""
    private var fallbackTriggered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val raw = intent.getStringExtra(MainActivity.EXTRA_PLAYBACK_JSON)
        val pb = raw?.let { runCatching { json.decodeFromString<ResolvedPlayback>(it) }.getOrNull() }
        if (pb == null) {
            Toast.makeText(this, "재생 정보가 없습니다.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        playback = pb
        vrPrefs = PrefsStore.loadVrPrefs()
        projection = if (pb.detectedProjection != VrProjection.CURVED) pb.detectedProjection else VrProjection.fromId(vrPrefs.projectionId)
        stereo = if (pb.detectedStereo != VrStereoMode.MONO) pb.detectedStereo else VrStereoMode.fromId(vrPrefs.stereoId)

        if (!NativeXrBridge.loaded) {
            fallbackTo2D("OpenXR 네이티브 라이브러리를 불러올 수 없어 2D 창으로 전환합니다.")
            return
        }

        bridge = NativeXrBridge(this)
        pushConfigToNative()
        renderAndUploadPanel(force = true)
        bridge.start(this)

        lifecycleScope.launch {
            while (isActive) {
                delay(500L)
                if (panelVisible) {
                    renderAndUploadPanel(force = false)
                }
            }
        }
        lifecycleScope.launch {
            while (isActive) {
                delay(10_000L)
                reportProgress("playing")
            }
        }
    }

    override fun onDestroy() {
        reportProgress("stopped")
        runCatching { exoPlayer?.release() }
        exoPlayer = null
        runCatching { videoSurface?.release() }
        videoSurface = null
        runCatching { videoTexture?.release() }
        videoTexture = null
        if (::bridge.isInitialized) {
            runCatching { bridge.stop() }
        }
        super.onDestroy()
    }

    // ---- NativeXrBridge.Listener (invoked from native OpenXR render thread) ----

    override fun onCreateVideoSurface(textureId: Int) {
        val st = SurfaceTexture(textureId).apply {
            setOnFrameAvailableListener { newFrameAvailable.set(true) }
        }
        videoTexture = st
        val surf = Surface(st)
        videoSurface = surf
        mainHandler.post { initExoPlayer(surf) }
    }

    override fun onUpdateVideoFrame() {
        val st = videoTexture ?: return
        if (newFrameAvailable.compareAndSet(true, false)) {
            runCatching {
                st.updateTexImage()
                st.getTransformMatrix(texMatrix)
                bridge.setVideoTexMatrix(texMatrix)
            }
        }
    }

    override fun onPanelPointer(u: Float, v: Float, hovered: Boolean, clicked: Boolean) {
        val moved = hovered != lastHovered ||
            (hovered && (kotlin.math.abs(u - lastHoverU) > 0.008f || kotlin.math.abs(v - lastHoverV) > 0.008f))
        lastHoverU = u
        lastHoverV = v
        lastHovered = hovered
        if (clicked && hovered) {
            mainHandler.post { handlePanelClick(u, v) }
        } else if (moved) {
            val now = System.currentTimeMillis()
            if (now - lastPanelDrawMs > 32L) {
                lastPanelDrawMs = now
                mainHandler.post { renderAndUploadPanel(force = true) }
            }
        }
    }

    override fun onControllerAction(action: Int) {
        mainHandler.post {
            when (action) {
                NativeXrBridge.ACTION_PLAY_PAUSE -> togglePlayPause()
                NativeXrBridge.ACTION_TOGGLE_PANEL -> {
                    panelVisible = !panelVisible
                    pushConfigToNative()
                    if (panelVisible) renderAndUploadPanel(force = true)
                }
                NativeXrBridge.ACTION_SEEK_BACK -> seekRelative(-15_000L)
                NativeXrBridge.ACTION_SEEK_FORWARD -> seekRelative(15_000L)
                NativeXrBridge.ACTION_RECENTER -> bridge.recenter()
            }
        }
    }

    override fun onXrInitFailed(reason: String) {
        mainHandler.post { fallbackTo2D(reason) }
    }

    // ---- ExoPlayer setup ----

    @OptIn(UnstableApi::class)
    private fun initExoPlayer(surface: Surface) {
        val pb = playback ?: return
        val dsFactory = OkHttpDataSource.Factory(ShyniApi.okHttp)
            .setDefaultRequestProperties(pb.headers)
        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dsFactory))
            .build()
        exoPlayer = player

        player.setVideoSurface(surface)
        player.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                updateVideoAspectForStereo()
            }

            override fun onCues(cueGroup: CueGroup) {
                val txt = cueGroup.cues.mapNotNull { it.text?.toString() }.joinToString("\n")
                currentSubtitleText = txt
                subtitleRenderer.renderIfChanged(txt, vrPrefs.subtitleSizeSp + 10f)?.let { bmp ->
                    bridge.uploadSubtitleBitmap(bmp)
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                renderAndUploadPanel(force = true)
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                val causeMsg = error.cause?.message ?: error.message ?: error.errorCodeName
                Toast.makeText(
                    this@VrPlayerActivity,
                    "VR 재생 오류 (${error.errorCodeName}): $causeMsg",
                    Toast.LENGTH_LONG
                ).show()
                fallbackTo2D("VR 재생 오류 (${error.errorCodeName}): $causeMsg")
            }
        })

        val subs = pb.subtitles.mapNotNull { sub ->
            val u = sub.url ?: return@mapNotNull null
            val mime = when (sub.format?.lowercase()) {
                "srt" -> MimeTypes.APPLICATION_SUBRIP
                "ass", "ssa" -> MimeTypes.TEXT_SSA
                else -> MimeTypes.TEXT_VTT
            }
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(u))
                .setMimeType(mime)
                .setLanguage(sub.language)
                .setLabel(sub.label)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
        }

        val item = MediaItem.Builder()
            .setUri(pb.streamUrl)
            .setSubtitleConfigurations(subs)
            .build()
        player.setMediaItem(item, pb.startPositionMs)
        player.prepare()
        player.playWhenReady = true
        renderAndUploadPanel(force = true)
    }

    // ---- VR Panel interaction ----

    private fun currentPanelState(): VrControlPanelRenderer.PanelState {
        val p = exoPlayer
        return VrControlPanelRenderer.PanelState(
            title = playback?.title.orEmpty(),
            isPlaying = p?.isPlaying ?: true,
            positionMs = p?.currentPosition ?: 0L,
            durationMs = p?.duration?.takeIf { it > 0L } ?: (playback?.durationMs ?: 0L),
            projection = projection,
            stereo = stereo,
            scale = vrPrefs.screenScale,
            distance = vrPrefs.screenDistance,
            heightOffset = vrPrefs.screenHeightOffset,
            curvature = vrPrefs.curvature,
            pointerU = lastHoverU,
            pointerV = lastHoverV,
            pointerHover = lastHovered
        )
    }

    private fun renderAndUploadPanel(force: Boolean) {
        if (!::bridge.isInitialized) return
        if (!force && !panelVisible) return
        val bmp = panelRenderer.render(currentPanelState())
        bridge.uploadPanelBitmap(bmp)
    }

    private fun handlePanelClick(u: Float, v: Float) {
        val event = panelRenderer.hitTest(u, v, currentPanelState()) ?: return
        when (event) {
            is VrControlPanelRenderer.UiEvent.SeekTo -> {
                val dur = exoPlayer?.duration?.takeIf { it > 0L } ?: return
                exoPlayer?.seekTo((dur * event.fraction).toLong())
            }
            VrControlPanelRenderer.UiEvent.TogglePlayPause -> togglePlayPause()
            VrControlPanelRenderer.UiEvent.SeekBack -> seekRelative(-15_000L)
            VrControlPanelRenderer.UiEvent.SeekForward -> seekRelative(15_000L)
            VrControlPanelRenderer.UiEvent.Recenter -> bridge.recenter()
            VrControlPanelRenderer.UiEvent.HidePanel -> {
                panelVisible = false
                pushConfigToNative()
            }
            VrControlPanelRenderer.UiEvent.ExitTo2D -> {
                fallbackTo2D(null)
                return
            }
            is VrControlPanelRenderer.UiEvent.SetProjection -> {
                projection = event.mode
                vrPrefs = vrPrefs.copy(projectionId = projection.id)
                PrefsStore.saveVrPrefs(vrPrefs)
                pushConfigToNative()
            }
            is VrControlPanelRenderer.UiEvent.SetStereo -> {
                stereo = event.mode
                vrPrefs = vrPrefs.copy(stereoId = stereo.id)
                PrefsStore.saveVrPrefs(vrPrefs)
                updateVideoAspectForStereo()
                pushConfigToNative()
            }
            is VrControlPanelRenderer.UiEvent.AdjustScale -> {
                vrPrefs = vrPrefs.copy(screenScale = (vrPrefs.screenScale + event.delta).coerceIn(0.5f, 2.4f))
                PrefsStore.saveVrPrefs(vrPrefs)
                pushConfigToNative()
            }
            is VrControlPanelRenderer.UiEvent.AdjustDistance -> {
                vrPrefs = vrPrefs.copy(screenDistance = (vrPrefs.screenDistance + event.delta).coerceIn(1.2f, 8.0f))
                PrefsStore.saveVrPrefs(vrPrefs)
                pushConfigToNative()
            }
            is VrControlPanelRenderer.UiEvent.AdjustHeight -> {
                vrPrefs = vrPrefs.copy(screenHeightOffset = (vrPrefs.screenHeightOffset + event.delta).coerceIn(-1.2f, 1.2f))
                PrefsStore.saveVrPrefs(vrPrefs)
                pushConfigToNative()
            }
            is VrControlPanelRenderer.UiEvent.AdjustCurve -> {
                vrPrefs = vrPrefs.copy(curvature = (vrPrefs.curvature + event.delta).coerceIn(0.0f, 1.0f))
                PrefsStore.saveVrPrefs(vrPrefs)
                pushConfigToNative()
            }
        }
        renderAndUploadPanel(force = true)
    }

    private fun updateVideoAspectForStereo() {
        val vs = exoPlayer?.videoSize ?: return
        if (vs.width <= 0 || vs.height <= 0) return
        val rawAspect = (vs.width * vs.pixelWidthHeightRatio) / vs.height
        val adjusted = when (stereo) {
            VrStereoMode.SBS, VrStereoMode.SBS_SWAP -> if (rawAspect > 2.6f) rawAspect * 0.5f else rawAspect
            VrStereoMode.OU, VrStereoMode.OU_SWAP -> if (rawAspect < 1.2f) rawAspect * 2.0f else rawAspect
            VrStereoMode.MONO -> rawAspect
        }
        bridge.setVideoAspect(adjusted)
    }

    private fun pushConfigToNative() {
        if (!::bridge.isInitialized) return
        bridge.setConfig(
            projection = projection.id,
            stereo = stereo.id,
            distance = vrPrefs.screenDistance,
            scale = vrPrefs.screenScale,
            heightOffset = vrPrefs.screenHeightOffset,
            curvature = vrPrefs.curvature,
            cinemaDim = vrPrefs.cinemaDimLevel,
            panelVisible = panelVisible
        )
    }

    private fun togglePlayPause() {
        val p = exoPlayer ?: return
        if (p.isPlaying) p.pause() else p.play()
        renderAndUploadPanel(force = true)
    }

    private fun seekRelative(deltaMs: Long) {
        val p = exoPlayer ?: return
        val dur = p.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
        p.seekTo((p.currentPosition + deltaMs).coerceIn(0L, dur))
        renderAndUploadPanel(force = true)
    }

    private fun fallbackTo2D(toastMessage: String?) {
        if (fallbackTriggered) return
        fallbackTriggered = true
        if (!toastMessage.isNullOrBlank()) {
            Toast.makeText(this, toastMessage, Toast.LENGTH_LONG).show()
        }
        val pb = playback
        if (pb != null) {
            val pos = exoPlayer?.currentPosition ?: pb.startPositionMs
            startActivity(Intent(this, Player2DActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_PLAYBACK_JSON, json.encodeToString(pb.copy(startPositionMs = pos)))
            })
        }
        finish()
    }

    private fun reportProgress(state: String) {
        val pb = playback ?: return
        val p = exoPlayer ?: return
        if (pb.itemId <= 0 || pb.serverBaseUrl.isBlank()) return
        val pos = p.currentPosition
        val dur = p.duration.takeIf { it > 0 } ?: pb.durationMs
        lifecycleScope.launch {
            ShyniApi.reportProgress(
                serverBaseUrl = pb.serverBaseUrl,
                authToken = pb.authToken,
                deviceId = pb.deviceId,
                itemId = pb.itemId,
                libraryId = pb.libraryId,
                partId = pb.partId,
                positionMs = pos,
                durationMs = dur,
                state = if (p.isPlaying && state == "playing") "playing" else if (state == "stopped") "stopped" else "paused"
            )
        }
    }
}
