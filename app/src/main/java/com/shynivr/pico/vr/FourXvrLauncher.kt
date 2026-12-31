package com.shynivr.pico.vr

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.shynivr.pico.data.ResolvedPlayback

/**
 * Direct one-tap launcher for 4XVR (including PICO installed package variants)
 * without showing an Android chooser dialog.
 */
object FourXvrLauncher {
    private val knownPackages = listOf(
        "com.Sanzaru.Wrath2",        // 4SVR 2.0.30 PICO build
        "cn.vr4p.pico4xvrplayer",    // Official 4XVR PICO
        "com.vr4p.pico4xvrplayer",
        "com.vr4p.xvrplayer"
    )
    private const val FILE_LOAD_ACTIVITY = "cn.vr4p.pico4xvrplayer.V4FileLoadActivity"

    fun buildIntent(context: Context, resolved: ResolvedPlayback): Intent {
        val pm = context.packageManager
        val base = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(resolved.streamUrl), "video/*")
            putExtra("title", resolved.title)
            if (resolved.startPositionMs > 0L) {
                putExtra("position", resolved.startPositionMs.toInt())
            }
            putExtra("return_result", true)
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

        // 1. Try explicit 4XVR V4FileLoadActivity on installed package (instant launch, zero chooser)
        for (pkg in knownPackages) {
            val installed = runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
            if (installed) {
                val explicit = Intent(base).apply {
                    component = ComponentName(pkg, FILE_LOAD_ACTIVITY)
                }
                if (explicit.resolveActivity(pm) != null) return explicit

                val pkgOnly = Intent(base).apply { setPackage(pkg) }
                if (pkgOnly.resolveActivity(pm) != null) return pkgOnly
            }
        }

        // 2. Fallback: system chooser only if 4XVR is not installed
        return Intent.createChooser(base, "4XVR이 설치되어 있지 않습니다")
    }
}
