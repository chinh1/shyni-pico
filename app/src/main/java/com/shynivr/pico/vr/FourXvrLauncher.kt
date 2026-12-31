package com.shynivr.pico.vr

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.shynivr.pico.data.PrefsStore
import com.shynivr.pico.data.ResolvedPlayback

data class ExternalPlayerTarget(
    val packageName: String,
    val activityName: String,
    val label: String,
    val is4xvrMatch: Boolean
)

/**
 * Direct one-tap launcher for 4XVR / 4SVR (including repackaged/clone package names).
 * Priority:
 *   1. User-pinned player in Settings (PrefsStore)
 *   2. Any installed video player activity matching V4FileLoadActivity / vr4p / 4xvr / 4svr / xvr / wrath2
 *   3. Known 4XVR package names
 *   4. System chooser fallback
 */
object FourXvrLauncher {
    private val knownPackages = listOf(
        "com.Sanzaru.Wrath2",
        "cn.vr4p.pico4xvrplayer",
        "com.vr4p.pico4xvrplayer",
        "com.vr4p.xvrplayer"
    )
    private const val FILE_LOAD_ACTIVITY = "cn.vr4p.pico4xvrplayer.V4FileLoadActivity"

    fun listVideoPlayers(context: Context): List<ExternalPlayerTarget> {
        val pm = context.packageManager
        val probe = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse("https://example.com/video.mp4"), "video/*")
        }
        val found = mutableListOf<ExternalPlayerTarget>()
        val seen = mutableSetOf<String>()

        fun addCandidate(pkg: String, act: String, label: String) {
            if (pkg == context.packageName) return
            val key = "$pkg/$act"
            if (!seen.add(key)) return
            val hay = "$pkg $act $label".lowercase()
            val match = hay.contains("v4fileloadactivity") ||
                hay.contains("vr4p") ||
                hay.contains("4xvr") ||
                hay.contains("4svr") ||
                hay.contains("wrath2") ||
                pkg in knownPackages
            found += ExternalPlayerTarget(pkg, act, label.ifBlank { pkg }, match)
        }

        val resolved = runCatching {
            pm.queryIntentActivities(probe, PackageManager.MATCH_ALL)
        }.getOrDefault(emptyList())

        for (ri in resolved) {
            val ai = ri.activityInfo ?: continue
            val lbl = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(ai.packageName)
            addCandidate(ai.packageName, ai.name, lbl)
        }

        // Also check explicit known packages in case queryIntentActivities filtered them
        for (pkg in knownPackages) {
            val explicit = Intent(probe).apply { component = ComponentName(pkg, FILE_LOAD_ACTIVITY) }
            val info = runCatching { explicit.resolveActivityInfo(pm, 0) }.getOrNull()
            if (info != null) {
                val lbl = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
                addCandidate(info.packageName, info.name, lbl)
            }
        }

        return found.sortedWith(compareByDescending<ExternalPlayerTarget> { it.is4xvrMatch }.thenBy { it.label })
    }

    fun buildIntent(context: Context, resolved: ResolvedPlayback): Intent {
        val pm = context.packageManager
        val base = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(resolved.streamUrl), "video/*")
            putExtra("title", resolved.title)
            if (resolved.startPositionMs > 0L) {
                putExtra("position", resolved.startPositionMs.toInt())
            }
            putExtra("return_result", true)
            putExtra("finish_on_stop", true)
            val subs = resolved.subtitles.filter { !it.url.isNullOrBlank() }
            if (subs.isNotEmpty()) {
                putExtra("subs", subs.map { Uri.parse(it.url) }.toTypedArray())
                putExtra("subs.name", subs.map { it.label }.toTypedArray())
            }
            if (resolved.authToken.isNotBlank()) {
                putExtra(
                    "headers",
                    arrayOf(
                        "Authorization: Bearer ${resolved.authToken}",
                        "X-Device-Id: ${resolved.deviceId}"
                    )
                )
            }
        }

        // 1. User-pinned player in Settings
        val savedPkg = PrefsStore.preferredPlayerPkg
        val savedAct = PrefsStore.preferredPlayerActivity
        if (savedPkg.isNotBlank() && savedAct.isNotBlank()) {
            val pinned = Intent(base).apply { component = ComponentName(savedPkg, savedAct) }
            if (pinned.resolveActivity(pm) != null) return pinned
        }

        // 2. Auto-detect any 4XVR / 4SVR variant (works even for repackaged package names!)
        val candidates = listVideoPlayers(context)
        val best4xvr = candidates.firstOrNull { it.is4xvrMatch }
        if (best4xvr != null) {
            val direct = Intent(base).apply {
                component = ComponentName(best4xvr.packageName, best4xvr.activityName)
            }
            if (direct.resolveActivity(pm) != null) return direct
        }

        // 3. Fallback chooser only if no 4XVR target could be matched
        return Intent.createChooser(base, "연결할 VR 플레이어 선택")
    }
}
