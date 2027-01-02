package com.shynivr.pico.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Fire-and-forget playback progress reporter with an application-wide scope.
 * Unlike lifecycleScope, requests started here still complete while an activity
 * is being destroyed, so the final "paused"/"stopped" position is not lost.
 */
object PlaybackReporter {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun report(
        playback: ResolvedPlayback?,
        positionMs: Long,
        durationMs: Long,
        state: String
    ) {
        val pb = playback ?: return
        if (pb.itemId <= 0 || pb.serverBaseUrl.isBlank() || pb.authToken.isBlank()) return
        val dur = if (durationMs > 0L) durationMs else pb.durationMs
        scope.launch {
            runCatching {
                ShyniApi.reportProgress(
                    serverBaseUrl = pb.serverBaseUrl,
                    authToken = pb.authToken,
                    deviceId = pb.deviceId,
                    itemId = pb.itemId,
                    libraryId = pb.libraryId,
                    partId = pb.partId,
                    positionMs = positionMs,
                    durationMs = dur,
                    state = state,
                    spoilerToken = pb.spoilerToken
                )
            }
        }
    }
}
