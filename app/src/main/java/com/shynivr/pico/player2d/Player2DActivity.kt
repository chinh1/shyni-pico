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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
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
    private val errorText = androidx.compose.runtime.mutableStateOf<String?>(null)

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
        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dsFactory))
            .build()
        exoPlayer = player

        player.addListener(object : androidx.media3.common.Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                val causeMsg = error.cause?.message ?: error.message ?: error.errorCodeName
                errorText.value = "재생 오류 (${error.errorCodeName}): $causeMsg\nURL: ${pb.streamUrl.take(140)}"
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
                            }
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
                            Text(msg, color = Color(0xFFFFB4B4))
                        }
                    }

                    Row(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .fillMaxWidth()
                            .background(Color(0x66000000))
                            .padding(horizontal = 18.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(pb.title, color = Color.White, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(12.dp))
                        Button(onClick = { switchToVr() }) {
                            Text("VR 극장으로 전환")
                        }
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(onClick = { finish() }) {
                            Text("닫기")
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

    private fun switchToVr() {
        val pb = playback ?: return
        val pos = exoPlayer?.currentPosition ?: pb.startPositionMs
        val updated = pb.copy(startPositionMs = pos)
        startActivity(Intent(this, VrPlayerActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_PLAYBACK_JSON, json.encodeToString(updated))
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
