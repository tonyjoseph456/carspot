package com.carspot.player.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

class ImageLoader(
    context: Context,
    private val httpClient: OkHttpClient
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diskDir = File(context.cacheDir, "img_cache").apply { mkdirs() }
    private val memoryCache = object : LruCache<String, Bitmap>(MAX_MEMORY_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun load(url: String?, target: ImageView, placeholderResId: Int) {
        target.setTag(url)
        if (url.isNullOrBlank()) {
            target.setImageResource(placeholderResId)
            return
        }

        memoryCache.get(url)?.let { cached ->
            target.setImageBitmap(cached)
            return
        }

        target.setImageResource(placeholderResId)
        scope.launch {
            val bitmap = fetchOrLoadFromDisk(url) ?: return@launch
            memoryCache.put(url, bitmap)
            withContext(Dispatchers.Main) {
                if (target.getTag() == url) {
                    target.setImageBitmap(bitmap)
                }
            }
        }
    }

    suspend fun loadBitmap(url: String?): Bitmap? = withContext(Dispatchers.IO) {
        if (url.isNullOrBlank()) return@withContext null
        memoryCache.get(url)?.let { return@withContext it }
        fetchOrLoadFromDisk(url)?.also { memoryCache.put(url, it) }
    }

    private fun fetchOrLoadFromDisk(url: String): Bitmap? {
        val file = File(diskDir, sha256(url))
        if (file.exists() && file.length() > 0) {
            decodeSampled(file.readBytes())?.let { return it }
        }
        return try {
            val req = Request.Builder().url(url).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                val bmp = decodeSampled(bytes) ?: return null
                runCatching {
                    FileOutputStream(file).use { it.write(bytes) }
                }
                bmp
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeSampled(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 512 || bounds.outHeight / sample > 512) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val MAX_MEMORY_BYTES = 16 * 1024 * 1024
    }
}
