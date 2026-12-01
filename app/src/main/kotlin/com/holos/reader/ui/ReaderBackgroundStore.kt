package com.holos.reader.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import com.holos.reader.tts.ReaderPreferences
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Manages Reader-only background textures and app-private persisted local background images
 * with bounded decode, offline restart persistence, explicit removal, and solid-color fallback.
 */
object ReaderBackgroundStore {

    private const val DIR_NAME = "reader_backgrounds"
    private const val FILE_NAME = "reader_bg.jpg"
    private const val TEXTURE_SIZE_PX = 256

    sealed class ImportResult {
        data class Success(val path: String, val width: Int, val height: Int) : ImportResult()
        data class InvalidImage(val reason: String) : ImportResult()
        data class TooLarge(val reason: String) : ImportResult()
    }

    data class LoadedBackground(
        val mode: ReaderBackgroundMode,
        val bitmap: Bitmap? = null,
        val tiledDrawable: Drawable? = null,
    )

    private val textureCache = ConcurrentHashMap<ReaderBackgroundMode, Bitmap>()

    @Volatile
    private var cachedLocalPath: String? = null
    @Volatile
    private var cachedLocalMtime: Long = -1L
    @Volatile
    private var cachedLocalSize: Long = -1L
    @Volatile
    private var cachedLocalBitmap: Bitmap? = null

    fun storageFile(context: Context): File {
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, FILE_NAME)
    }

    fun hasValidStoredLocalImage(prefs: ReaderPreferences): Boolean {
        val path = prefs.readerBackgroundImagePath ?: return false
        val file = File(path)
        if (!file.exists() || !file.isFile) return false
        val len = file.length()
        if (len <= 0L || len > ReaderCustomPalettePolicy.MAX_IMPORT_BYTES) return false
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        return opts.outWidth > 0 && opts.outHeight > 0
    }

    fun importFromUri(context: Context, uri: Uri, prefs: ReaderPreferences): ImportResult {
        val bytes = try {
            context.contentResolver.openInputStream(uri)?.use { readBoundedBytes(it) }
        } catch (t: Throwable) {
            return ImportResult.InvalidImage(t.message ?: "Unable to read URI")
        } ?: return ImportResult.InvalidImage("Empty or unreadable image")

        if (bytes.isEmpty()) return ImportResult.InvalidImage("Empty file")
        if (bytes.size.toLong() > ReaderCustomPalettePolicy.MAX_IMPORT_BYTES) {
            return ImportResult.TooLarge("Image exceeds ${ReaderCustomPalettePolicy.MAX_IMPORT_BYTES / (1024 * 1024)} MB limit")
        }
        return importFromBytes(context, bytes, prefs)
    }

    fun importFromFile(context: Context, file: File, prefs: ReaderPreferences): ImportResult {
        if (!file.exists() || !file.isFile) return ImportResult.InvalidImage("File not found")
        val len = file.length()
        if (len <= 0L) return ImportResult.InvalidImage("Empty file")
        if (len > ReaderCustomPalettePolicy.MAX_IMPORT_BYTES) {
            return ImportResult.TooLarge("Image exceeds ${ReaderCustomPalettePolicy.MAX_IMPORT_BYTES / (1024 * 1024)} MB limit")
        }
        val bytes = try {
            file.inputStream().use { readBoundedBytes(it) }
        } catch (t: Throwable) {
            return ImportResult.InvalidImage(t.message ?: "Unable to read file")
        }
        if (bytes.isEmpty() || bytes.size.toLong() > ReaderCustomPalettePolicy.MAX_IMPORT_BYTES) {
            return ImportResult.TooLarge("Image exceeds size limit")
        }
        return importFromBytes(context, bytes, prefs)
    }

    fun importFromBytes(context: Context, bytes: ByteArray, prefs: ReaderPreferences): ImportResult {
        if (bytes.isEmpty()) return ImportResult.InvalidImage("Empty image data")
        if (bytes.size.toLong() > ReaderCustomPalettePolicy.MAX_IMPORT_BYTES) {
            return ImportResult.TooLarge("Image exceeds byte cap")
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return ImportResult.InvalidImage("Unsupported or corrupt image")
        }
        val totalPixels = bounds.outWidth.toLong() * bounds.outHeight.toLong()
        if (totalPixels > ReaderCustomPalettePolicy.MAX_SOURCE_PIXELS) {
            return ImportResult.TooLarge("Image dimensions exceed 64 MP limit")
        }

        val sampleSize = ReaderCustomPalettePolicy.computeSampleSize(
            bounds.outWidth,
            bounds.outHeight,
            ReaderCustomPalettePolicy.MAX_DECODE_DIMENSION_PX,
        )
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        } catch (_: OutOfMemoryError) {
            return ImportResult.TooLarge("Image too large to decode")
        } ?: return ImportResult.InvalidImage("Failed to decode image")

        val bounded = downscaleIfNeeded(decoded, ReaderCustomPalettePolicy.MAX_DECODE_DIMENSION_PX)
        if (bounded !== decoded) decoded.recycle()

        val dest = storageFile(context)
        val tmp = File(dest.parentFile, "$FILE_NAME.tmp")
        val finalW = bounded.width
        val finalH = bounded.height
        try {
            FileOutputStream(tmp).use { out ->
                val ok = bounded.compress(Bitmap.CompressFormat.JPEG, 88, out)
                out.flush()
                if (!ok) throw IllegalStateException("JPEG compression failed")
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            bounded.recycle()
            return ImportResult.InvalidImage(t.message ?: "Failed to save image")
        }

        synchronized(this) {
            cachedLocalPath = dest.absolutePath
            cachedLocalMtime = dest.lastModified()
            cachedLocalSize = dest.length()
            cachedLocalBitmap = bounded
        }
        prefs.readerThemeFollowsLibrary = false
        prefs.readerBackgroundImagePath = dest.absolutePath
        prefs.readerBackgroundMode = ReaderBackgroundMode.LOCAL_IMAGE.key
        return ImportResult.Success(dest.absolutePath, finalW, finalH)
    }

    fun removeLocalImage(context: Context, prefs: ReaderPreferences) {
        val prevPath = prefs.readerBackgroundImagePath
        prefs.readerBackgroundImagePath = null
        if (ReaderBackgroundMode.fromKey(prefs.readerBackgroundMode) == ReaderBackgroundMode.LOCAL_IMAGE) {
            prefs.readerBackgroundMode = ReaderBackgroundMode.NONE.key
        }
        synchronized(this) {
            cachedLocalPath = null
            cachedLocalMtime = -1L
            cachedLocalSize = -1L
            cachedLocalBitmap = null
        }
        runCatching {
            if (!prevPath.isNullOrBlank()) File(prevPath).delete()
            storageFile(context).delete()
        }
    }

    fun clearAllReaderBackgrounds(context: Context, prefs: ReaderPreferences) {
        removeLocalImage(context, prefs)
        prefs.readerBackgroundMode = ReaderBackgroundMode.NONE.key
        prefs.readerBackgroundDimming = ReaderCustomPalettePolicy.DEFAULT_DIMMING_PERCENT
    }

    /**
     * Loads the active Reader background (if enabled and valid). Returns null whenever mode is NONE
     * or a local image is missing/corrupt so the caller falls back cleanly to solid canvasBg.
     */
    fun loadActiveBackground(context: Context, prefs: ReaderPreferences): LoadedBackground? {
        val mode = prefs.effectiveReaderBackgroundMode
        return loadBackgroundForMode(context, mode, prefs.readerBackgroundImagePath)
    }

    fun loadBackgroundForMode(
        context: Context,
        mode: ReaderBackgroundMode,
        localImagePath: String?,
    ): LoadedBackground? {
        return when (mode) {
            ReaderBackgroundMode.NONE -> null
            ReaderBackgroundMode.TEXTURE_PAPER,
            ReaderBackgroundMode.TEXTURE_LINEN,
            ReaderBackgroundMode.TEXTURE_PARCHMENT -> {
                val bmp = textureCache.getOrPut(mode) { generateTextureBitmap(mode) }
                val drawable = BitmapDrawable(context.resources, bmp).apply {
                    setTileModeXY(Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
                }
                LoadedBackground(mode = mode, tiledDrawable = drawable)
            }
            ReaderBackgroundMode.LOCAL_IMAGE -> {
                val bmp = decodeStoredLocalImageBounded(localImagePath) ?: return null
                LoadedBackground(mode = mode, bitmap = bmp)
            }
        }
    }

    private fun decodeStoredLocalImageBounded(path: String?): Bitmap? {
        if (path.isNullOrBlank()) return null
        val file = File(path)
        if (!file.exists() || !file.isFile) return null
        val len = file.length()
        if (len <= 0L || len > ReaderCustomPalettePolicy.MAX_IMPORT_BYTES) return null
        val mtime = file.lastModified()

        synchronized(this) {
            val cached = cachedLocalBitmap
            if (cached != null && !cached.isRecycled &&
                cachedLocalPath == path && cachedLocalMtime == mtime && cachedLocalSize == len
            ) {
                return cached
            }
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if (bounds.outWidth.toLong() * bounds.outHeight.toLong() > ReaderCustomPalettePolicy.MAX_SOURCE_PIXELS) {
            return null
        }

        val sample = ReaderCustomPalettePolicy.computeSampleSize(
            bounds.outWidth,
            bounds.outHeight,
            ReaderCustomPalettePolicy.MAX_DECODE_DIMENSION_PX,
        )
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = try {
            BitmapFactory.decodeFile(path, opts)
        } catch (_: Throwable) {
            null
        } ?: return null

        val bounded = downscaleIfNeeded(decoded, ReaderCustomPalettePolicy.MAX_DECODE_DIMENSION_PX)
        if (bounded !== decoded) decoded.recycle()

        synchronized(this) {
            cachedLocalPath = path
            cachedLocalMtime = mtime
            cachedLocalSize = len
            cachedLocalBitmap = bounded
        }
        return bounded
    }

    private fun downscaleIfNeeded(src: Bitmap, maxDimPx: Int): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxDimPx) return src
        val scale = maxDimPx.toFloat() / longest.toFloat()
        val dstW = (src.width * scale).roundToInt().coerceAtLeast(1)
        val dstH = (src.height * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, dstW, dstH, true)
    }

    private fun readBoundedBytes(input: InputStream): ByteArray {
        val cap = ReaderCustomPalettePolicy.MAX_IMPORT_BYTES
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > cap) {
                return ByteArray((cap + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun generateTextureBitmap(mode: ReaderBackgroundMode): Bitmap {
        val size = TEXTURE_SIZE_PX
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        var seed = when (mode) {
            ReaderBackgroundMode.TEXTURE_PAPER -> 0x51A7F321L
            ReaderBackgroundMode.TEXTURE_LINEN -> 0x73B91E45L
            ReaderBackgroundMode.TEXTURE_PARCHMENT -> 0x91C4D82FL
            else -> 1L
        }
        fun nextRand(): Int {
            seed = seed * 6364136223846793005L + 1442695040888963407L
            return ((seed ushr 33) and 0x7FFFFFFFL).toInt()
        }

        when (mode) {
            ReaderBackgroundMode.TEXTURE_PAPER -> {
                canvas.drawColor(0xFFEAE3D2.toInt())
                for (i in 0 until 2400) {
                    val x = (nextRand() % size).toFloat()
                    val y = (nextRand() % size).toFloat()
                    val dark = (nextRand() and 1) == 0
                    paint.color = if (dark) 0x16524634 else 0x18FFFFFF
                    canvas.drawRect(x, y, x + 2f, y + 2f, paint)
                }
                paint.strokeWidth = 1f
                for (i in 0 until 120) {
                    val x = (nextRand() % size).toFloat()
                    val y = (nextRand() % size).toFloat()
                    val len = 6f + (nextRand() % 14)
                    paint.color = 0x124B3F2E
                    canvas.drawLine(x, y, x + len, y + 1f, paint)
                }
            }
            ReaderBackgroundMode.TEXTURE_LINEN -> {
                canvas.drawColor(0xFFE4E0D8.toInt())
                paint.strokeWidth = 1f
                var pos = 0
                while (pos < size) {
                    paint.color = if ((pos / 4) % 2 == 0) 0x16403B34 else 0x14FFFFFF
                    canvas.drawLine(0f, pos.toFloat(), size.toFloat(), pos.toFloat(), paint)
                    canvas.drawLine(pos.toFloat(), 0f, pos.toFloat(), size.toFloat(), paint)
                    pos += 4
                }
                for (i in 0 until 900) {
                    val x = (nextRand() % size).toFloat()
                    val y = (nextRand() % size).toFloat()
                    paint.color = 0x1038342E
                    canvas.drawPoint(x, y, paint)
                }
            }
            ReaderBackgroundMode.TEXTURE_PARCHMENT -> {
                canvas.drawColor(0xFFE7D7B8.toInt())
                for (i in 0 until 36) {
                    val cx = (nextRand() % size).toFloat()
                    val cy = (nextRand() % size).toFloat()
                    val r = 18f + (nextRand() % 38)
                    paint.color = if (i % 2 == 0) 0x128C6B3B else 0x12FFF7E4
                    canvas.drawCircle(cx, cy, r, paint)
                }
                for (i in 0 until 1600) {
                    val x = (nextRand() % size).toFloat()
                    val y = (nextRand() % size).toFloat()
                    paint.color = if ((nextRand() and 1) == 0) 0x14684D28 else 0x14FFF8EB
                    canvas.drawRect(x, y, x + 2f, y + 2f, paint)
                }
            }
            else -> Unit
        }
        return bmp
    }
}
