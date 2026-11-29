package com.holos.reader.remote

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.ConnectivityManager
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.TtsPlaybackController
import com.holos.reader.ui.AppStrings
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Disposable two-phase acceptance: exported audio is produced at phase one, then actually sought with no default network. */
internal object ReaderExternalOfflineSeek {
    const val BOOK_ID = "synthetic_network_off_seek"
    const val CHAPTER = 4
    const val SPEED = 1.15f
    private const val NAMESPACE = "lab_reader_flash_offline_"
    val blocks = listOf(
        ReaderBlock(0, BlockType.PARAGRAPH, "Було 12 яблук. Дата 22.08.2025."),
        ReaderBlock(1, BlockType.IMAGE, "Синтетична ілюстрація"),
        ReaderBlock(2, BlockType.PARAGRAPH, "[СИСТЕМА] Нагорода: ранг FF, три монети."),
    )

    fun isolated(context: Context): Context = object : ContextWrapper(context) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            context.getSharedPreferences("$NAMESPACE$name", mode)
        override fun getFilesDir(): File = File(context.cacheDir, "reader-network-off-seek").apply { mkdirs() }
    }

    fun clear(context: Context) {
        context.deleteSharedPreferences("${NAMESPACE}reader_server")
        context.deleteSharedPreferences("${NAMESPACE}holos_reader_prefs")
        File(context.cacheDir, "reader-network-off-seek").deleteRecursively()
    }

    fun verify(context: Context) {
        val manager = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        check(manager.activeNetwork == null) { "Do not run this lab test until the disposable receiver has no default network" }
        val lab = isolated(context)
        val prefs = ReaderPreferences(lab)
        check(prefs.speechSpeed == SPEED)
        val settings = ReaderServerSettings(lab)
        val endpoint = checkNotNull(settings.forNarration())
        val plan = settings.remoteVoicePlan(endpoint)
        val flash = settings.flashSrFor(endpoint)
        val stored = ReaderChapterCache(TtsPlaybackController.offlineDir(lab), BOOK_ID, CHAPTER, endpoint.origin,
            SPEED, blocks, plan.takeIf { flash == null }, flash).find()
        val validated = checkNotNull(stored?.let { OfflineAudioCache.validate(it, listOf(0, 2)) })
        check(validated.entries[1].blockIndex == 2 && validated.entries[1].startSample > 0)
        val sawOffline = AtomicBoolean()
        val heardLaterBlock = AtomicBoolean()
        val wrongBlock = AtomicBoolean()
        val failure = AtomicReference<String>()
        val completed = CountDownLatch(1)
        val expectedOffline = AppStrings.t(lab, "Офлайн-аудіо…", "Offline audio…")
        try {
            TtsPlaybackController(lab).use { controller ->
                controller.listener = object : TtsPlaybackController.Listener {
                    override fun onPlaybackStateChanged(isPlaying: Boolean, isPaused: Boolean, statusText: String) {
                        if (isPlaying && statusText == expectedOffline) sawOffline.set(true)
                    }
                    override fun onActiveBlockChanged(blockIndex: Int) {
                        if (blockIndex == 2) heardLaterBlock.set(true) else wrongBlock.set(true)
                    }
                    override fun onChapterFinished(stopForSleepTimer: Boolean) { completed.countDown() }
                    override fun onError(message: String) { failure.set(message); completed.countDown() }
                }
                check(controller.startFrom(blocks, 2, requireFocusGrant = false, remoteCacheBook = BOOK_ID to CHAPTER) > 0)
                check(completed.await(18, TimeUnit.SECONDS)) { "Offline seek did not finish" }
                check(failure.get() == null && sawOffline.get() && heardLaterBlock.get() && !wrongBlock.get()) {
                    "Offline seek did not begin at the stored later block"
                }
                check(manager.activeNetwork == null)
                android.util.Log.i("HolosSeekLab",
                    "network=absent sample_rate=${validated.sampleRate} start_block=2 start_frame=${validated.entries[1].startSample}")
            }
        } finally {
            clear(context)
        }
    }
}
