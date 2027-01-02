package com.shynivr.pico.vr

import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.media.AudioManager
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
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.shynivr.pico.MainActivity
import com.shynivr.pico.data.PlaybackReporter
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
 * Dedicated immersive OpenXR VR theater player for PICO 4 & PICO 4 Ultra.
 * Uses FFmpeg audio decoding (AC3/EAC3/DTS/TrueHD/FLAC/AAC/Opus),
 * 1.25x supersampled GL_RGBA8 OpenXR swapchains, CAS-style video sharpening,
 * ambient cinema dome + stage bounce glow, and a 1440×680 glass VR control panel.
 */
class VrPlayerActivity : ComponentActivity(), NativeXrBridge.Listener {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val texMatrix = FloatArray(16)
    private val newFrameAvailable = AtomicBoolean(false)

    private lateinit var bridge: NativeXrBridge
    private lateinit var audioManager: AudioManager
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
    private var exiting = false
    private var lastHoverU = 0f
    private var lastHoverV = 0f
    private var lastHovered = false
    private var lastPanelDrawMs = 0L
    private var lastSeekDragMs = 0L
    private var lastPanelState: VrControlPanelRenderer.PanelState? = null
    private var resumeOnXrActive = false
    private var fallbackTriggered = false

    private var currentSpeedIndex = 1 // 1.0f
    private val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    private val dimPresets = listOf(0.2f, 0.5f, 0.78f, 1.0f)
    private val sharpPresets = listOf(0.0f, 0.25f, 0.45f, 0.7f)

    private var audioTrackLabel = "오디오: 자동"
    private var subtitleTrackLabel = "자막: 자동"
    private var subtitlesDisabled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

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
        bridge.setSharpness(vrPrefs.sharpness)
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
                if (exoPlayer?.isPlaying == true) {
                    reportProgress("playing")
                }
            }
        }
    }

    override fun onDestroy() {
        runCatching { reportProgress("stopped") }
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

    // ---- NativeXrBridge.Listener (native OpenXR render thread) ----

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

    override fun onPanelPointer(u: Float, v: Float, hovered: Boolean, clicked: Boolean, pressed: Boolean) {
        val moved = hovered != lastHovered ||
            (hovered && (kotlin.math.abs(u - lastHoverU) > 0.006f || kotlin.math.abs(v - lastHoverV) > 0.006f))
        lastHoverU = u
        lastHoverV = v
        lastHovered = hovered
        if (clicked && hovered) {
            mainHandler.post { handlePanelClick(u, v) }
        } else if (moved) {
            val now = System.currentTimeMillis()
            if (now - lastPanelDrawMs > 28L) {
                lastPanelDrawMs = now
                mainHandler.post { renderAndUploadPanel(force = true) }
            }
        }
        // Trigger held down and moving over the seek bar = drag-to-scrub.
        if (pressed && hovered) {
            val now = System.currentTimeMillis()
            if (now - lastSeekDragMs > 90L) {
                lastSeekDragMs = now
                mainHandler.post { dragSeekTo(u, v) }
            }
        }
    }

    private fun dragSeekTo(u: Float, v: Float) {
        val frac = panelRenderer.seekFraction(u, v) ?: return
        val dur = exoPlayer?.duration?.takeIf { it > 0L } ?: return
        exoPlayer?.seekTo((dur * frac).toLong())
        renderAndUploadPanel(force = true)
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
                NativeXrBridge.ACTION_VOL_UP -> adjustVolume(1)
                NativeXrBridge.ACTION_VOL_DOWN -> adjustVolume(-1)
                NativeXrBridge.ACTION_SCALE_UP -> adjustScale(0.15f)
                NativeXrBridge.ACTION_SCALE_DOWN -> adjustScale(-0.15f)
                NativeXrBridge.ACTION_BACK -> exitVrPlayer()
            }
        }
    }

    /**
     * B button / back: closes the VR player completely and returns to the previous
     * screen (the 2D panel activity), releasing playback and stopping the XR session.
     */
    private fun exitVrPlayer() {
        if (exiting) return
        exiting = true
        runCatching { exoPlayer?.pause() }
        runCatching { bridge.stop() }
        finish()
    }

    override fun onXrInitFailed(reason: String) {
        mainHandler.post { fallbackTo2D(reason) }
    }

    override fun onXrSessionActive(active: Boolean) {
        // The OpenXR session stops when the headset is removed or the system menu takes focus.
        // Pause playback so audio does not keep playing in the background, then resume on return.
        mainHandler.post {
            val p = exoPlayer ?: return@post
            if (!active) {
                if (p.isPlaying) {
                    resumeOnXrActive = true
                    p.pause()
                }
            } else if (resumeOnXrActive) {
                resumeOnXrActive = false
                p.play()
            }
            renderAndUploadPanel(force = true)
        }
    }

    // ---- ExoPlayer + FFmpeg Audio Extension ----

    @OptIn(UnstableApi::class)
    private fun initExoPlayer(surface: Surface) {
        val pb = playback ?: return
        val dsFactory = OkHttpDataSource.Factory(ShyniApi.okHttp)
            .setDefaultRequestProperties(pb.headers)

        // Enable Jellyfin Media3 FFmpeg audio extension (AC3 / EAC3 / DTS / TrueHD / FLAC / AAC / Opus)
        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dsFactory))
            .setAudioAttributes(audioAttrs, true)
            .build()
        player.volume = 1.0f
        exoPlayer = player

        player.setVideoSurface(surface)
        player.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                updateVideoSizeAndAspect()
            }

            override fun onTracksChanged(tracks: Tracks) {
                updateTrackLabels(tracks)
                renderAndUploadPanel(force = true)
            }

            override fun onCues(cueGroup: CueGroup) {
                val txt = if (subtitlesDisabled) "" else cueGroup.cues.mapNotNull { it.text?.toString() }.joinToString("\n")
                subtitleRenderer.renderIfChanged(txt, vrPrefs.subtitleSizeSp + 10f)?.let { bmp ->
                    bridge.uploadSubtitleBitmap(bmp)
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                renderAndUploadPanel(force = true)
                if (!isPlaying && player.playbackState == Player.STATE_READY) {
                    reportProgress("paused")
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val causeMsg = error.cause?.message ?: error.message ?: error.errorCodeName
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

    private fun updateTrackLabels(tracks: Tracks) {
        var selAudio: String? = null
        var selSub: String? = null
        for (group in tracks.groups) {
            if (group.type == C.TRACK_TYPE_AUDIO && group.isSelected) {
                for (i in 0 until group.length) {
                    if (group.isTrackSelected(i)) {
                        val fmt = group.getTrackFormat(i)
                        val lang = fmt.language?.uppercase() ?: "AUD"
                        val codec = fmt.sampleMimeType?.substringAfter("/")?.uppercase().orEmpty()
                        selAudio = "오디오: $lang $codec".trim()
                    }
                }
            } else if (group.type == C.TRACK_TYPE_TEXT && group.isSelected) {
                for (i in 0 until group.length) {
                    if (group.isTrackSelected(i)) {
                        val fmt = group.getTrackFormat(i)
                        val lang = fmt.label ?: fmt.language?.uppercase() ?: "자막"
                        selSub = "자막: $lang"
                    }
                }
            }
        }
        audioTrackLabel = selAudio ?: "오디오: 없음"
        subtitleTrackLabel = if (subtitlesDisabled) "자막: OFF" else (selSub ?: "자막: 없음")
    }

    private fun cycleTrack(type: Int) {
        val p = exoPlayer ?: return
        val groups = p.currentTracks.groups.filter { it.type == type }
        if (groups.isEmpty()) {
            if (type == C.TRACK_TYPE_TEXT) {
                subtitlesDisabled = !subtitlesDisabled
                updateTrackLabels(p.currentTracks)
            }
            return
        }
        val flat = mutableListOf<Pair<Tracks.Group, Int>>()
        for (g in groups) {
            for (i in 0 until g.length) flat += g to i
        }
        val curIdx = flat.indexOfFirst { (g, i) -> g.isTrackSelected(i) }

        if (type == C.TRACK_TYPE_TEXT && curIdx == flat.lastIndex && !subtitlesDisabled) {
            subtitlesDisabled = true
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            subtitleRenderer.renderIfChanged("", vrPrefs.subtitleSizeSp + 10f)?.let { bridge.uploadSubtitleBitmap(it) }
            updateTrackLabels(p.currentTracks)
            return
        }

        val nextIdx = if (subtitlesDisabled || curIdx < 0) 0 else (curIdx + 1) % flat.size
        subtitlesDisabled = if (type == C.TRACK_TYPE_TEXT) false else subtitlesDisabled
        val (targetGroup, trackIdx) = flat[nextIdx]
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(type, false)
            .setOverrideForType(TrackSelectionOverride(targetGroup.mediaTrackGroup, listOf(trackIdx)))
            .build()
        updateTrackLabels(p.currentTracks)
    }

    private fun currentVolumePercent(): Int {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        return ((cur.toFloat() / max) * 100f).toInt().coerceIn(0, 100)
    }

    private fun adjustVolume(step: Int) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val next = (cur + step).coerceIn(0, max)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
        renderAndUploadPanel(force = true)
    }

    private fun adjustScale(delta: Float) {
        vrPrefs = vrPrefs.copy(screenScale = (vrPrefs.screenScale + delta).coerceIn(0.4f, 3.5f))
        PrefsStore.saveVrPrefs(vrPrefs)
        pushConfigToNative()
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
            volumePercent = currentVolumePercent(),
            audioLabel = audioTrackLabel,
            subtitleLabel = subtitleTrackLabel,
            speed = speeds[currentSpeedIndex],
            cinemaDim = vrPrefs.cinemaDimLevel,
            sharpness = vrPrefs.sharpness,
            projection = projection,
            stereo = stereo,
            scale = vrPrefs.screenScale,
            distance = vrPrefs.screenDistance,
            heightOffset = vrPrefs.screenHeightOffset,
            curvature = vrPrefs.curvature,
            passthrough = vrPrefs.passthrough,
            lockToHead = vrPrefs.lockToHead,
            pointerU = lastHoverU,
            pointerV = lastHoverV,
            pointerHover = lastHovered
        )
    }

    private fun renderAndUploadPanel(force: Boolean) {
        if (!::bridge.isInitialized) return
        if (!force && !panelVisible) return
        val state = currentPanelState()
        // The periodic 500 ms refresh skips redraw/upload when nothing changed.
        if (!force && state == lastPanelState) return
        lastPanelState = state
        val bmp = panelRenderer.render(state)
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
            VrControlPanelRenderer.UiEvent.VolDown -> adjustVolume(-1)
            VrControlPanelRenderer.UiEvent.VolUp -> adjustVolume(1)
            VrControlPanelRenderer.UiEvent.CycleAudioTrack -> cycleTrack(C.TRACK_TYPE_AUDIO)
            VrControlPanelRenderer.UiEvent.CycleSubtitle -> cycleTrack(C.TRACK_TYPE_TEXT)
            VrControlPanelRenderer.UiEvent.CycleSpeed -> {
                currentSpeedIndex = (currentSpeedIndex + 1) % speeds.size
                exoPlayer?.setPlaybackSpeed(speeds[currentSpeedIndex])
            }
            VrControlPanelRenderer.UiEvent.CycleDim -> {
                val idx = dimPresets.indexOfFirst { kotlin.math.abs(it - vrPrefs.cinemaDimLevel) < 0.08f }
                vrPrefs = vrPrefs.copy(cinemaDimLevel = dimPresets[(idx + 1) % dimPresets.size])
                PrefsStore.saveVrPrefs(vrPrefs)
                pushConfigToNative()
            }
            VrControlPanelRenderer.UiEvent.CycleSharpness -> {
                val idx = sharpPresets.indexOfFirst { kotlin.math.abs(it - vrPrefs.sharpness) < 0.08f }
                vrPrefs = vrPrefs.copy(sharpness = sharpPresets[(idx + 1) % sharpPresets.size])
                PrefsStore.saveVrPrefs(vrPrefs)
                bridge.setSharpness(vrPrefs.sharpness)
            }
            VrControlPanelRenderer.UiEvent.TogglePassthrough -> {
                vrPrefs = vrPrefs.copy(passthrough = !vrPrefs.passthrough)
                PrefsStore.saveVrPrefs(vrPrefs)
                pushConfigToNative()
            }
            VrControlPanelRenderer.UiEvent.ToggleLockToHead -> {
                vrPrefs = vrPrefs.copy(lockToHead = !vrPrefs.lockToHead)
                PrefsStore.saveVrPrefs(vrPrefs)
                pushConfigToNative()
            }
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
                updateVideoSizeAndAspect()
                pushConfigToNative()
            }
            is VrControlPanelRenderer.UiEvent.AdjustScale -> adjustScale(event.delta)
            is VrControlPanelRenderer.UiEvent.AdjustDistance -> {
                vrPrefs = vrPrefs.copy(screenDistance = (vrPrefs.screenDistance + event.delta).coerceIn(1.0f, 10.0f))
                PrefsStore.saveVrPrefs(vrPrefs)
                pushConfigToNative()
            }
            is VrControlPanelRenderer.UiEvent.AdjustHeight -> {
                vrPrefs = vrPrefs.copy(screenHeightOffset = (vrPrefs.screenHeightOffset + event.delta).coerceIn(-1.5f, 1.5f))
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

    private fun updateVideoSizeAndAspect() {
        val vs = exoPlayer?.videoSize ?: return
        if (vs.width <= 0 || vs.height <= 0) return
        val rawAspect = (vs.width * vs.pixelWidthHeightRatio) / vs.height
        val adjusted = when (stereo) {
            VrStereoMode.SBS, VrStereoMode.SBS_SWAP -> if (rawAspect > 2.6f) rawAspect * 0.5f else rawAspect
            VrStereoMode.OU, VrStereoMode.OU_SWAP -> if (rawAspect < 1.2f) rawAspect * 2.0f else rawAspect
            VrStereoMode.MONO -> rawAspect
        }
        bridge.setVideoSize(vs.width, vs.height, adjusted)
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
            panelVisible = panelVisible,
            passthrough = vrPrefs.passthrough,
            lockToHead = vrPrefs.lockToHead,
            subtitleMargin = vrPrefs.subtitleBottomMargin,
            tiltDeg = vrPrefs.screenTiltDeg,
            saturation = vrPrefs.saturation,
            colorTemp = vrPrefs.colorTemp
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
        val dur = p.duration.takeIf { it > 0 } ?: pb.durationMs
        PlaybackReporter.report(pb, p.currentPosition, dur, state)
    }
}
