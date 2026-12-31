package com.shynivr.pico.player2d

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.shynivr.pico.MainActivity
import com.shynivr.pico.data.ResolvedPlayback
import com.shynivr.pico.data.ShyniApi
import com.shynivr.pico.ui.panel.ShyniVrTheme
import com.shynivr.pico.vr.VrPlayerActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class Player2DActivity : ComponentActivity() {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var exoPlayer: ExoPlayer? = null
    private var playback: ResolvedPlayback? = null
    private val errorText = mutableStateOf<String?>(null)
    private val resizeModeIdx = mutableIntStateOf(0)
    private val speedIdx = mutableIntStateOf(1)
    private val audioLabel = mutableStateOf("오디오")
    private val subLabel = mutableStateOf("자막")
    private var subsDisabled = false

    private val resizeModes = listOf(
        AspectRatioFrameLayout.RESIZE_MODE_FIT to "맞춤",
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM to "채우기",
        AspectRatioFrameLayout.RESIZE_MODE_FILL to "늘리기"
    )
    private val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

    @OptIn(UnstableApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val raw = intent.getStringExtra(MainActivity.EXTRA_PLAYBACK_JSON)
        val pb = raw?.let { runCatching { json.decodeFromString<ResolvedPlayback>(it) }.getOrNull() }
        if (pb == null) {
            finish()
            return
        }
        playback = pb

        val dsFactory = OkHttpDataSource.Factory(ShyniApi.okHttp)
            .setDefaultRequestProperties(pb.headers)

        // Enable Jellyfin Media3 FFmpeg audio decoder (AC3/EAC3/DTS/TrueHD/FLAC/AAC/Opus)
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

        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val causeMsg = error.cause?.message ?: error.message ?: error.errorCodeName
                errorText.value = "재생 오류 (${error.errorCodeName}): $causeMsg\nURL: ${pb.streamUrl.take(140)}"
            }

            override fun onTracksChanged(tracks: Tracks) {
                updateLabels(tracks)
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

        val mediaItem = MediaItem.Builder()
            .setUri(pb.streamUrl)
            .setSubtitleConfigurations(subs)
            .build()
        player.setMediaItem(mediaItem, pb.startPositionMs)
        player.prepare()
        player.playWhenReady = true

        lifecycleScope.launch {
            while (isActive) {
                delay(10_000L)
                reportState("playing")
            }
        }

        setContent {
            ShyniVrTheme {
                Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
                    AndroidView(
                        factory = { ctx ->
                            PlayerView(ctx).apply {
                                this.player = player
                                useController = true
                                keepScreenOn = true
                                resizeMode = resizeModes[resizeModeIdx.intValue].first
                            }
                        },
                        update = { view ->
                            view.resizeMode = resizeModes[resizeModeIdx.intValue].first
                        },
                        modifier = Modifier.fillMaxSize()
                    )

                    errorText.value?.let { msg ->
                        Box(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .background(Color(0xDD2A0E12))
                                .padding(24.dp)
                        ) {
                            Text(msg, color = Color(0xFFFFB4B4), fontSize = 14.sp)
                        }
                    }

                    Row(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .fillMaxWidth()
                            .background(Color(0x88080C14))
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(pb.title, color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f))
                        OutlinedButton(onClick = { cycleTrack(C.TRACK_TYPE_AUDIO) }) {
                            Text(audioLabel.value, fontSize = 12.sp)
                        }
                        OutlinedButton(onClick = { cycleTrack(C.TRACK_TYPE_TEXT) }) {
                            Text(subLabel.value, fontSize = 12.sp)
                        }
                        OutlinedButton(onClick = {
                            resizeModeIdx.intValue = (resizeModeIdx.intValue + 1) % resizeModes.size
                        }) {
                            Text(resizeModes[resizeModeIdx.intValue].second, fontSize = 12.sp)
                        }
                        OutlinedButton(onClick = {
                            speedIdx.intValue = (speedIdx.intValue + 1) % speeds.size
                            player.setPlaybackSpeed(speeds[speedIdx.intValue])
                        }) {
                            Text("${speeds[speedIdx.intValue]}x", fontSize = 12.sp)
                        }
                        Button(onClick = { switchToVr() }) {
                            Text("VR 극장", fontSize = 13.sp)
                        }
                        OutlinedButton(onClick = { openExternalPlayer() }) {
                            Text("외부앱", fontSize = 12.sp)
                        }
                        Spacer(Modifier.width(2.dp))
                        OutlinedButton(onClick = { finish() }) {
                            Text("닫기", fontSize = 12.sp)
                        }
                    }
                }

                DisposableEffect(Unit) {
                    onDispose {
                        reportState("stopped")
                        player.release()
                    }
                }
            }
        }
    }

    private fun updateLabels(tracks: Tracks) {
        var aud = "오디오"
        var sub = if (subsDisabled) "자막:OFF" else "자막"
        for (g in tracks.groups) {
            if (g.type == C.TRACK_TYPE_AUDIO && g.isSelected) {
                for (i in 0 until g.length) {
                    if (g.isTrackSelected(i)) {
                        val f = g.getTrackFormat(i)
                        val codec = f.sampleMimeType?.substringAfter("/")?.uppercase().orEmpty()
                        aud = "${f.language?.uppercase() ?: "AUD"} $codec".trim().take(12)
                    }
                }
            } else if (g.type == C.TRACK_TYPE_TEXT && g.isSelected && !subsDisabled) {
                for (i in 0 until g.length) {
                    if (g.isTrackSelected(i)) {
                        val f = g.getTrackFormat(i)
                        sub = (f.label ?: f.language?.uppercase() ?: "자막").take(10)
                    }
                }
            }
        }
        audioLabel.value = aud
        subLabel.value = sub
    }

    private fun cycleTrack(type: Int) {
        val p = exoPlayer ?: return
        val groups = p.currentTracks.groups.filter { it.type == type }
        val flat = groups.flatMap { g -> (0 until g.length).map { g to it } }
        if (flat.isEmpty()) return
        val cur = flat.indexOfFirst { (g, i) -> g.isTrackSelected(i) }
        if (type == C.TRACK_TYPE_TEXT && cur == flat.lastIndex && !subsDisabled) {
            subsDisabled = true
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            updateLabels(p.currentTracks)
            return
        }
        val next = if (subsDisabled || cur < 0) 0 else (cur + 1) % flat.size
        if (type == C.TRACK_TYPE_TEXT) subsDisabled = false
        val (g, idx) = flat[next]
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(type, false)
            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, listOf(idx)))
            .build()
        updateLabels(p.currentTracks)
    }

    private fun openExternalPlayer() {
        val pb = playback ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(pb.streamUrl), "video/*")
            putExtra("title", pb.title)
        }
        runCatching { startActivity(Intent.createChooser(intent, "외부 VR 플레이어 선택")) }
    }

    private fun switchToVr() {
        val pb = playback ?: return
        val pos = exoPlayer?.currentPosition ?: pb.startPositionMs
        startActivity(Intent(this, VrPlayerActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_PLAYBACK_JSON, json.encodeToString(pb.copy(startPositionMs = pos)))
        })
        finish()
    }

    private fun reportState(state: String) {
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
