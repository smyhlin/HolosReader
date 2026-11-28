package com.holos.reader.remote

import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.NarrationPlan
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.OfflineStorageManager
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

internal enum class ReaderChapterArtifact(val nameOnServer: String, val maxBytes: Long) {
    WAV("chapter.wav", 256L * 1024 * 1024 + 44),
    INDEX("chapter.wav.idx", 256L * 1024),
    READY("chapter.wav.ready", 4096),
}

internal data class ReaderJobProgress(val completed: Int, val ready: Boolean, val terminal: Boolean)

internal class ReaderChapterJob(
    val chapterIndex: Int,
    blocks: List<ReaderBlock>,
    val speed: Float,
    capabilities: ReaderCapabilities,
    val offline: ReaderOfflineVoice,
) {
    val id = UUID.randomUUID().toString().replace("-", "")
    val path get() = "/v1/jobs/$id"
    val recipe get() = offline.voice.recipe
    val blockIds = blocks.map { it.index }
    val body: ByteArray
    val requestSha256: String

    init {
        require(chapterIndex >= 0 && speed in .5f..2.5f && blocks.size in 1..offline.maxBlocksPerChapter)
        require(blockIds.first() >= 0 && blockIds.zipWithNext().all { it.first < it.second })
        body = buildString {
            append("""{"config":{"recipe":${readerJsonQuote(recipe)},"speed":$speed},"chapters":[{"id":$chapterIndex,"blocks":[""")
            blocks.forEachIndexed { i, block ->
                if (i != 0) append(',')
                val segments = splitReaderChapterText(block.text, capabilities.maxTextCodePoints, offline.maxSegmentsPerBlock)
                append("""{"id":${block.index},""")
                if (segments.size == 1) append("\"text\":").append(readerJsonQuote(segments.first()))
                else segments.joinTo(this, prefix = "\"segments\":[", postfix = "]", separator = ",", transform = ::readerJsonQuote)
                append('}')
                // UTF-8 uses at least one byte per UTF-16 code unit for valid text.
                require(length <= offline.maxRequestBytes)
            }
            append("]}]}")
        }.toByteArray(Charsets.UTF_8)
        require(body.size <= offline.maxRequestBytes)
        requestSha256 = sha256(body)
    }
}

private fun splitReaderChapterText(text: String, maxPoints: Int, maxSegments: Int): List<String> {
    require(text.isNotBlank())
    val total = text.codePointCount(0, text.length)
    require(total.toLong() <= maxPoints.toLong() * maxSegments)
    val segments = ArrayList<String>()
    var start = 0
    var remaining = total
    while (remaining > 0) {
        val points = minOf(remaining, maxPoints)
        val end = text.offsetByCodePoints(start, points)
        text.substring(start, end).takeIf(String::isNotBlank)?.let(segments::add)
        remaining -= points
        start = end
    }
    return segments
}

internal fun ByteArray.readerHex(): String = joinToString("") { "%02x".format(it) }
private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).readerHex()

/** Private immutable generations within the same directory as the local audio cache. */
internal class ReaderChapterCache(
    private val directory: File,
    bookId: String,
    val chapterIndex: Int,
    origin: ReaderOrigin,
    val speed: Float,
    blocks: List<ReaderBlock>,
) {
    val spoken: List<ReaderBlock>
    private val prefix: String
    private val ids: List<Int>

    init {
        require(bookId.matches(Regex("[A-Za-z0-9_-]{1,128}")) && chapterIndex >= 0)
        val spokenIds = NarrationPlan.spokenBlockIds(blocks).toHashSet()
        spoken = blocks.filter { it.index in spokenIds }
        ids = spoken.map { it.index }
        val hash = MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            hash.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            hash.update(bytes)
        }
        add("reader-api-v1")
        add(origin.address)
        add(speed.toString())
        for (block in spoken) {
            add(block.index.toString())
            add(block.text)
        }
        prefix = "${bookId}_ch${chapterIndex}_${hash.digest().readerHex().take(40)}"
    }

    fun find(): File? {
        if (ids.isEmpty()) return null
        return directory.listFiles().orEmpty().asSequence()
            .filter { it.name.length == prefix.length + 40 + ".wav.ready".length &&
                it.name.startsWith(prefix) && it.name.endsWith(".wav.ready") }
            .sortedByDescending(File::lastModified)
            .map { File(directory, it.name.removeSuffix(".ready")) }
            .firstOrNull { OfflineAudioCache.validate(it, ids) != null }
    }

    fun publish(stagedWav: File, job: ReaderChapterJob, checkActive: () -> Unit): File {
        require(job.chapterIndex == chapterIndex && job.blockIds == ids && job.speed == speed)
        val validated = OfflineAudioCache.validate(stagedWav, ids) ?: error("Invalid server audio artifacts")
        require(validated.sampleRate == job.offline.voice.sampleRate)
        val pause = validated.sampleRate.toLong() * job.offline.pauseMs / 1000L
        var next = 0L
        for (entry in validated.entries) {
            require(entry.startSample == next)
            next = entry.startSample + entry.speechSamples + pause
        }
        require(validated.totalSamples == next)
        // A fresh path leaves the previous ready generation intact through any interruption.
        val generation = sha256((job.recipe + ":" + job.requestSha256 + ":" + job.id).toByteArray(Charsets.UTF_8)).take(40)
        val target = File(directory, "$prefix$generation.wav")
        val lease = OfflineStorageManager.acquireWrite(target) ?: error("Audio cache is in use")
        lease.use {
            val targetIndex = OfflineAudioCache.indexFileFor(target)
            val targetReady = OfflineAudioCache.readyFileFor(target)
            check(!target.exists() && !targetIndex.exists() && !targetReady.exists())
            var published = false
            try {
                checkActive()
                check(stagedWav.renameTo(target))
                check(OfflineAudioCache.indexFileFor(stagedWav).renameTo(targetIndex))
                checkActive()
                check(OfflineAudioCache.readyFileFor(stagedWav).renameTo(targetReady))
                published = true
            } finally {
                if (!published) {
                    targetReady.delete()
                    targetIndex.delete()
                    target.delete()
                }
            }
        }
        return target
    }

    fun stage(): File = Files.createTempDirectory(directory.toPath(), ".reader-audio-").toFile()
}

internal class ReaderChapterRender(private val api: ReaderApiV1) {
    enum class Phase { RENDERING, DOWNLOADING }

    fun render(
        cache: ReaderChapterCache,
        cancel: ReaderRequestCancellation,
        maySendText: () -> Boolean,
        progress: (Phase, Int, Int) -> Unit,
    ): File {
        val capabilities = api.discover(cancel)
        val offline = capabilities.offline ?: error("The server did not advertise Save Audio")
        val job = ReaderChapterJob(cache.chapterIndex, cache.spoken, cache.speed, capabilities, offline)
        val stage = cache.stage()
        var attempted = false
        try {
            check(maySendText())
            attempted = true
            retryTransient(cancel) { api.submit(job, cancel, maySendText) }
            val deadline = System.nanoTime() + 30L * 60L * 1_000_000_000L
            var completed = 0
            while (true) {
                cancel.check()
                check(maySendText())
                check(System.nanoTime() - deadline < 0) { "Server render timed out" }
                val state = retryTransient(cancel) { api.chapterProgress(job, cancel) }
                check(state.completed >= completed)
                completed = state.completed
                progress(Phase.RENDERING, completed, job.blockIds.size)
                if (state.ready) break
                check(!state.terminal) { "Server render stopped before the chapter was ready" }
                Thread.sleep(700)
            }
            for ((i, artifact) in ReaderChapterArtifact.entries.withIndex()) {
                cancel.check()
                check(maySendText())
                progress(Phase.DOWNLOADING, i, ReaderChapterArtifact.entries.size)
                retryTransient(cancel) {
                    api.downloadChapterArtifact(job, artifact, File(stage, artifact.nameOnServer), cancel)
                }
            }
            return cache.publish(File(stage, ReaderChapterArtifact.WAV.nameOnServer), job) {
                cancel.check()
                check(maySendText())
            }
        } finally {
            stage.deleteRecursively()
            if (attempted) release(job, cancelled = runCatching { cancel.check() }.isFailure)
        }
    }

    private fun release(job: ReaderChapterJob, cancelled: Boolean) {
        // Finishing and stopped jobs share DELETE. If the worker was rendering, it can
        // acknowledge asynchronously and a terminal job may still need releasing.
        val interrupted = Thread.interrupted()
        try {
            runCatching {
                api.release(job)
                if (cancelled) {
                    repeat(3) {
                        val progress = api.chapterProgress(job, ReaderRequestCancellation())
                        if (progress.terminal) {
                            api.release(job)
                            return@runCatching
                        }
                        Thread.sleep(200)
                    }
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun <T> retryTransient(cancel: ReaderRequestCancellation, action: () -> T): T {
        try {
            return action()
        } catch (error: ReaderApiException) {
            if (error.problem != ReaderApiProblem.NETWORK && error.problem != ReaderApiProblem.BUSY) throw error
            cancel.check()
            Thread.sleep(1000)
            cancel.check()
            return action()
        }
    }
}
