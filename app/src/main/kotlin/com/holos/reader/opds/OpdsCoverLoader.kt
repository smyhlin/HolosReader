package com.holos.reader.opds

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal data class OpdsCoverBinding(
    val url: URI?,
    val revision: String,
    val memoryKey: String?,
    val diskKey: String?,
)

internal fun opdsArtworkRevision(entry: OpdsEntry, undatedRefreshToken: String? = null): String {
    val updated = entry.updated?.trim()?.takeIf { it.isNotEmpty() }
    return if (updated != null) {
        "updated:$updated"
    } else {
        "undated:${undatedRefreshToken.orEmpty()}"
    }
}

internal class OpdsCoverLoader(
    context: Context,
) {
    private val diskDir = File(context.cacheDir, "opds_covers").apply { mkdirs() }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(3) { runnable ->
        Thread(runnable, "HolosOpdsCover").apply { isDaemon = true }
    }
    private val activeRequests = Collections.newSetFromMap(ConcurrentHashMap<OpdsRequest, Boolean>())
    private val failedUrls = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val shutdownFlag = AtomicBoolean(false)

    private val memoryCache = object : LruCache<String, Bitmap>(MAX_MEMORY_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    fun clearFailedCache() {
        failedUrls.clear()
    }

    fun loadEntryCover(
        imageView: ImageView,
        entry: OpdsEntry,
        detail: Boolean,
        client: OpdsClient,
        targetWidthPx: Int,
        targetHeightPx: Int,
        undatedRefreshToken: String? = null,
        onBitmap: (ImageView, Bitmap) -> Unit,
        onPlaceholder: (ImageView) -> Unit,
    ) {
        val binding = resolveCoverBinding(
            entry = entry,
            detail = detail,
            client = client,
            targetWidthPx = targetWidthPx,
            targetHeightPx = targetHeightPx,
            undatedRefreshToken = undatedRefreshToken,
        )
        loadInto(
            imageView = imageView,
            url = binding.url,
            client = client,
            targetWidthPx = targetWidthPx,
            targetHeightPx = targetHeightPx,
            onBitmap = onBitmap,
            onPlaceholder = onPlaceholder,
            revision = binding.revision,
        )
    }

    fun loadInto(
        imageView: ImageView,
        url: URI?,
        client: OpdsClient,
        targetWidthPx: Int,
        targetHeightPx: Int,
        onBitmap: (ImageView, Bitmap) -> Unit,
        onPlaceholder: (ImageView) -> Unit,
        revision: String? = null,
    ) {
        val namespace = client.privateArtworkScope
        val tagValue = url?.let { cacheKey(it, targetWidthPx, targetHeightPx, namespace, revision) }
        imageView.tag = tagValue
        if (url == null || shutdownFlag.get()) {
            onPlaceholder(imageView)
            return
        }
        val key = checkNotNull(tagValue)
        val cached = memoryCache.get(key)
        if (cached != null && !cached.isRecycled) {
            onBitmap(imageView, cached)
            return
        }
        onPlaceholder(imageView)
        if (failedUrls.contains(tagValue)) return

        val request = OpdsRequest()
        activeRequests.add(request)
        try {
            executor.execute {
                try {
                    if (shutdownFlag.get() || request.isCancelled()) return@execute
                    val bitmap = loadOrFetchBitmap(url, client, request, targetWidthPx, targetHeightPx, revision)
                    if (bitmap != null && !shutdownFlag.get()) {
                        memoryCache.put(key, bitmap)
                        mainHandler.post {
                            if (shouldApplyBitmap(imageView.tag, tagValue, shutdownFlag.get(), bitmap.isRecycled)) {
                                onBitmap(imageView, bitmap)
                            }
                        }
                    } else if (!shutdownFlag.get() && !request.isCancelled()) {
                        failedUrls.add(tagValue)
                    }
                } catch (_: Throwable) {
                    if (!shutdownFlag.get() && !request.isCancelled()) {
                        failedUrls.add(tagValue)
                    }
                } finally {
                    activeRequests.remove(request)
                }
            }
        } catch (_: Throwable) {
            activeRequests.remove(request)
        }
    }

    fun shutdown() {
        if (!shutdownFlag.compareAndSet(false, true)) return
        activeRequests.forEach { it.cancel() }
        activeRequests.clear()
        executor.shutdownNow()
        memoryCache.evictAll()
    }

    private fun loadOrFetchBitmap(
        url: URI,
        client: OpdsClient,
        request: OpdsRequest,
        targetWidthPx: Int,
        targetHeightPx: Int,
        revision: String? = null,
    ): Bitmap? {
        val diskFile = publicDiskCacheFile(diskDir, url, client, revision)
        if (diskFile != null && diskFile.isFile && diskFile.length() in 1L..MAX_COVER_BYTES) {
            val bytes = runCatching { diskFile.readBytes() }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) {
                val decoded = decodeBounded(bytes, targetWidthPx, targetHeightPx)
                if (decoded != null) {
                    runCatching { diskFile.setLastModified(System.currentTimeMillis()) }
                    return decoded
                } else {
                    runCatching { diskFile.delete() }
                }
            }
        }
        // OpdsClient.fetchImageBytes enforces HTTPS, redirect limits, timeouts, byte cap,
        // and same-origin Basic Auth (never leaks credentials to cross-origin URLs).
        val bytes = client.fetchImageBytes(url, request, MAX_COVER_BYTES)
        if (bytes.isEmpty()) return null
        val decoded = decodeBounded(bytes, targetWidthPx, targetHeightPx) ?: return null
        if (diskFile != null) writeDiskCache(diskFile, bytes)
        return decoded
    }

    private fun writeDiskCache(target: File, bytes: ByteArray) {
        runCatching {
            if (!diskDir.exists()) diskDir.mkdirs()
            val tmp = File.createTempFile("cover-", ".tmp", diskDir)
            try {
                tmp.writeBytes(bytes)
                if (tmp.renameTo(target)) pruneDiskCacheIfNeeded()
            } finally {
                tmp.delete()
            }
        }
    }

    private fun pruneDiskCacheIfNeeded() {
        val files = diskDir.listFiles()?.filter { it.isFile && it.name.endsWith(".img") } ?: return
        var totalBytes = files.sumOf { it.length() }
        if (files.size <= MAX_DISK_FILES && totalBytes <= MAX_DISK_BYTES) return
        val oldestFirst = files.sortedBy { it.lastModified() }
        var remaining = oldestFirst.size
        for (file in oldestFirst) {
            if (remaining <= MAX_DISK_FILES && totalBytes <= MAX_DISK_BYTES) break
            val len = file.length()
            if (file.delete()) {
                totalBytes -= len
                remaining--
            }
        }
    }

    companion object {
        private const val MAX_MEMORY_BYTES = 6 * 1024 * 1024 // 6 MB
        private const val MAX_COVER_BYTES = 8L * 1024 * 1024 // 8 MB
        private const val MAX_DISK_BYTES = 20L * 1024 * 1024 // 20 MB
        private const val MAX_DISK_FILES = 200

        // R355: Include entry revision so same-URL cover updates invalidate memory, disk, and recycled-row tags.
        internal fun cacheKey(url: URI, w: Int, h: Int, privateScope: String?, revision: String? = null): String =
            "${privateScope.orEmpty()}|${url.toASCIIString()}|${revision.orEmpty()}|${w}x${h}"

        internal fun diskCacheKey(url: URI, revision: String? = null): String =
            "public-v3|${url.toASCIIString()}|${revision.orEmpty()}"

        internal fun resolveCoverBinding(
            entry: OpdsEntry,
            detail: Boolean,
            client: OpdsClient,
            targetWidthPx: Int,
            targetHeightPx: Int,
            undatedRefreshToken: String? = null,
        ): OpdsCoverBinding {
            val url = if (detail) entry.detailCover else entry.cover
            val revision = opdsArtworkRevision(entry, undatedRefreshToken)
            val memoryKey = url?.let { cacheKey(it, targetWidthPx, targetHeightPx, client.privateArtworkScope, revision) }
            val diskKey = if (url != null && client.privateArtworkScope == null) diskCacheKey(url, revision) else null
            return OpdsCoverBinding(url = url, revision = revision, memoryKey = memoryKey, diskKey = diskKey)
        }

        internal fun shouldApplyBitmap(
            currentTag: Any?,
            requestTag: String?,
            isShutdown: Boolean,
            isRecycled: Boolean,
        ): Boolean = !isShutdown && requestTag != null && currentTag == requestTag && !isRecycled

        internal fun publicDiskCacheFile(diskDir: File, url: URI, client: OpdsClient, revision: String? = null): File? =
            if (client.privateArtworkScope == null) {
                File(diskDir, sha256Hex(diskCacheKey(url, revision)) + ".img")
            } else {
                null
            }

        internal fun readOrFetchBytes(
            diskDir: File,
            url: URI,
            client: OpdsClient,
            request: OpdsRequest,
            revision: String? = null,
        ): ByteArray? {
            val diskFile = publicDiskCacheFile(diskDir, url, client, revision)
            if (diskFile != null && diskFile.isFile && diskFile.length() in 1L..MAX_COVER_BYTES) {
                val cached = runCatching { diskFile.readBytes() }.getOrNull()
                if (cached != null && cached.isNotEmpty()) {
                    runCatching { diskFile.setLastModified(System.currentTimeMillis()) }
                    return cached
                }
            }
            return fetchAndCachePublicBytes(diskDir, url, client, request, revision) { target, bytes ->
                runCatching {
                    if (!diskDir.exists()) diskDir.mkdirs()
                    target.writeBytes(bytes)
                }
            }
        }

        private fun fetchAndCachePublicBytes(
            diskDir: File,
            url: URI,
            client: OpdsClient,
            request: OpdsRequest,
            revision: String? = null,
            writeDisk: (File, ByteArray) -> Unit,
        ): ByteArray? {
            // OpdsClient.fetchImageBytes enforces HTTPS, redirect limits, timeouts, byte cap,
            // and same-origin Basic Auth (never leaks credentials to cross-origin URLs).
            val bytes = client.fetchImageBytes(url, request, MAX_COVER_BYTES)
            if (bytes.isEmpty()) return null
            val diskFile = publicDiskCacheFile(diskDir, url, client, revision)
            if (diskFile != null) writeDisk(diskFile, bytes)
            return bytes
        }

        private fun sha256Hex(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return buildString(digest.size * 2) {
                for (b in digest) {
                    val v = b.toInt() and 0xFF
                    append(HEX[v ushr 4])
                    append(HEX[v and 0x0F])
                }
            }
        }

        private val HEX = "0123456789abcdef".toCharArray()

        internal fun computeInSampleSize(srcWidth: Int, srcHeight: Int, reqWidth: Int, reqHeight: Int): Int {
            if (srcWidth <= 0 || srcHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) return 1
            var inSampleSize = 1
            if (srcHeight > reqHeight || srcWidth > reqWidth) {
                val halfHeight = srcHeight / 2
                val halfWidth = srcWidth / 2
                while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                    inSampleSize *= 2
                }
            }
            return inSampleSize.coerceAtLeast(1)
        }

        private fun decodeBounded(bytes: ByteArray, targetWidthPx: Int, targetHeightPx: Int): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(
                    bounds.outWidth,
                    bounds.outHeight,
                    targetWidthPx.coerceAtLeast(96),
                    targetHeightPx.coerceAtLeast(140),
                )
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }
    }
}
