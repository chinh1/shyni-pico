package com.shynivr.pico.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.shynivr.pico.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

data class UpdateInfo(
    val versionName: String,
    val tagName: String,
    val downloadUrl: String,
    val notes: String,
    val sizeBytes: Long,
    val hasUpdate: Boolean
)

/**
 * In-app updater that checks GitHub Releases for chinh1/shyni-pico,
 * downloads ShyniVR.apk into cache, and triggers Android's package installer.
 */
object AppUpdater {
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/chinh1/shyni-pico/releases/latest"

    suspend fun checkLatest(): UpdateInfo = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(LATEST_RELEASE_API)
            .addHeader("Accept", "application/vnd.github+json")
            .addHeader("User-Agent", "ShyniVR/${BuildConfig.VERSION_NAME}")
            .build()

        ShyniApi.okHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw ApiException("업데이트 확인 실패 (HTTP ${resp.code})")
            }
            val body = resp.body?.string().orEmpty()
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").trim()
            val remoteVer = tag.removePrefix("v").removePrefix("V").trim()
            val notes = json.optString("body", "").trim()

            var dlUrl = ""
            var sizeBytes = 0L
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        dlUrl = a.optString("browser_download_url", "")
                        sizeBytes = a.optLong("size", 0L)
                        if (name.equals("ShyniVR.apk", ignoreCase = true)) break
                    }
                }
            }
            if (dlUrl.isBlank()) {
                dlUrl = "https://github.com/chinh1/shyni-pico/releases/latest/download/ShyniVR.apk"
            }

            UpdateInfo(
                versionName = remoteVer.ifBlank { tag },
                tagName = tag,
                downloadUrl = dlUrl,
                notes = notes,
                sizeBytes = sizeBytes,
                hasUpdate = isNewer(remoteVer, BuildConfig.VERSION_NAME)
            )
        }
    }

    suspend fun downloadApk(
        context: Context,
        info: UpdateInfo,
        onProgress: (Float) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        // Clean previous update APK files
        dir.listFiles()?.forEach { it.delete() }
        val outFile = File(dir, "ShyniVR-update.apk")

        val req = Request.Builder()
            .url(info.downloadUrl)
            .addHeader("User-Agent", "ShyniVR/${BuildConfig.VERSION_NAME}")
            .build()

        ShyniApi.okHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw ApiException("APK 다운로드 실패 (HTTP ${resp.code})")
            }
            val body = resp.body ?: throw ApiException("빈 다운로드 응답")
            val total = if (body.contentLength() > 0L) body.contentLength() else info.sizeBytes
            var readTotal = 0L
            val buf = ByteArray(16 * 1024)
            body.byteStream().use { input ->
                FileOutputStream(outFile).use { output ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        readTotal += n
                        if (total > 0L) {
                            onProgress((readTotal.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        }
        onProgress(1f)
        outFile
    }

    fun installApk(context: Context, apkFile: File): Boolean {
        // On Android 8+ (PICO 4 API 29 & 4 Ultra API 34), request "Install unknown apps" permission if needed
        if (!context.packageManager.canRequestPackageInstalls()) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(settingsIntent)
            return false
        }

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return true
    }

    private fun isNewer(remote: String, current: String): Boolean {
        val r = remote.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val c = current.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(r.size, c.size)
        for (i in 0 until maxLen) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }
}
