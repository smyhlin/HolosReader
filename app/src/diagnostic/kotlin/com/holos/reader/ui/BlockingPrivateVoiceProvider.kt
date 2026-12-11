package com.holos.reader.ui

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

/** Non-exported Diagnostic fixture for a document provider that stalls in open or read. */
class BlockingPrivateVoiceProvider : ContentProvider() {
    internal enum class Stall { OPEN, READ, NONE }

    internal class Gate(val wav: File, val stall: Stall) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        lateinit var worker: Thread
    }

    companion object {
        @Volatile internal var gate: Gate? = null
    }

    override fun onCreate(): Boolean = true
    override fun getType(uri: Uri): String = "audio/wav"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val attempt = gate ?: throw FileNotFoundException()
        if (mode != "r" || uri.lastPathSegment != attempt.wav.name) throw FileNotFoundException()
        attempt.worker = Thread.currentThread()
        when (attempt.stall) {
            Stall.OPEN -> {
                attempt.entered.countDown()
                check(attempt.release.await(20, SECONDS))
            }
            Stall.READ -> {
                val handler = HandlerThread("BlockingPrivateVoiceRead").apply { start() }
                try {
                    return checkNotNull(context?.getSystemService(StorageManager::class.java)).openProxyFileDescriptor(
                        ParcelFileDescriptor.MODE_READ_ONLY,
                        object : ProxyFileDescriptorCallback() {
                            override fun onGetSize(): Long = attempt.wav.length()
                            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                                attempt.entered.countDown()
                                check(attempt.release.await(20, SECONDS))
                                throw ErrnoException("controlled read failure", OsConstants.EIO)
                            }
                            override fun onRelease() { handler.quitSafely() }
                        },
                        Handler(handler.looper),
                    )
                } catch (t: Throwable) {
                    handler.quitSafely()
                    throw t
                }
            }
            Stall.NONE -> attempt.entered.countDown()
        }
        return ParcelFileDescriptor.open(attempt.wav, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
