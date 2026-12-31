package com.shynivr.pico.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * Lightweight OkHttp + LruCache bitmap loader supporting Bearer auth for Shyni posters/backdrops.
 */
object ImageCache {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    suspend fun load(url: String?): Bitmap? {
        val u = url?.trim().orEmpty()
        if (u.isEmpty()) return null
        cache.get(u)?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val builder = Request.Builder().url(u)
                val base = PrefsStore.serverUrl
                val tok = ShyniApi.getCurrentToken()
                if (tok.isNotEmpty() && base.isNotEmpty() && u.startsWith(base)) {
                    builder.addHeader("Authorization", "Bearer $tok")
                    builder.addHeader("X-Device-Id", PrefsStore.deviceId)
                }
                ShyniApi.okHttp.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val bytes = resp.body?.bytes() ?: return@withContext null
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
                    cache.put(u, bmp)
                    bmp
                }
            }.getOrNull()
        }
    }
}
