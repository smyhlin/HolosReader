package com.holos.reader.remote

import com.holos.reader.epub.ReaderBlock
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.tts.NarrationPlan
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.OfflineStorageManager
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.roundToInt

internal fun emotionSpeedMilli(speed: Float): Int {
    require(speed.isFinite() && speed in 0.5f..2.5f)
    return (speed * 1000f).roundToInt()
}

/** Standalone verified pace generations, never discoverable as ordinary remote or on-device audio. */
internal class ReaderEmotionCache(
    private val directory: File,
    bookId: String,
    val chapterIndex: Int,
    origin: ReaderOrigin,
    val baseSpeedMilli: Int,
    blocks: List<ReaderBlock>,
    val profile: ReaderEmotionProfile,
    val adaptivePlan: ReaderAdaptivePlan?,
    val primary: String,
    pronunciationRevision: String?,
) {
    val spoken: List<ReaderBlock>
    private val ids: List<Int>
    private val prefix: String

    init {
        require(bookId.matches(Regex("[A-Za-z0-9_-]{1,128}")) && chapterIndex >= 0 &&
            baseSpeedMilli in 500..2500 && !origin.isPrivateLanHttp)
        require(pronunciationRevision == null || pronunciationRevision.matches(Regex("[0-9a-f]{64}")))
        require(profile.acceptsSelection(adaptivePlan, primary))
        val spokenIds = NarrationPlan.spokenBlockIds(blocks).toHashSet()
        spoken = blocks.filter { it.index in spokenIds }
        ids = spoken.map { it.index }
        val hash = MessageDigest.getInstance("SHA-256")
        fun add(field: String) {
            val bytes = field.encodeToByteArray()
            hash.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            hash.update(bytes)
        }
        add("reader-emotion-cache-v1")
        add(READER_PREPARED_TEXT_MODE)
        add(EMOTION_READER_PREPARATION_REVISION)
        add(bookId)
        add(chapterIndex.toString())
        add(origin.address)
        add(baseSpeedMilli.toString())
        add(pronunciationRevision.orEmpty())
        add(profile.recipe)
        add(profile.voices.size.toString())
        for ((voice, recipe) in profile.voices.toSortedMap()) {
            add(voice)
            add(recipe)
        }
        add(primary)
        add(adaptivePlan?.encode().orEmpty())
        add(spoken.size.toString())
        for (block in spoken) {
            add(block.index.toString())
            add(block.text)
        }
        prefix = "${bookId}_ch${chapterIndex}_${hash.digest().readerHex()}"
    }

    fun find(): File? {
        if (ids.isEmpty()) return null
        return directory.listFiles().orEmpty().asSequence()
            .filter { it.name.startsWith(prefix) && it.name.length == prefix.length + 32 + ".wav.ready".length &&
                it.name.endsWith(".wav.ready") && it.name.substring(prefix.length, prefix.length + 32).all { char -> char in "0123456789abcdef" } }
            .sortedByDescending(File::lastModified)
            .map { File(directory, it.name.removeSuffix(".ready")) }
            .firstOrNull { isValid(it) }
    }

    fun stage(): File = Files.createTempDirectory(directory.toPath(), ".reader-emotion-").toFile()

    fun stageWithLease(): Pair<File, OfflineStorageManager.Lease> =
        OfflineStorageManager.createAndAcquireStagingDir(directory, ".reader-emotion-")

    fun publish(
        stagedWav: File,
        receiptHash: String,
        onCommit: (((() -> Unit) -> Boolean))? = null,
        checkActive: () -> Unit,
    ): File {
        require(receiptHash.matches(Regex("[0-9a-f]{64}")) && isValid(stagedWav))
        val generation = hashEmotion("$receiptHash:${UUID.randomUUID()}".encodeToByteArray()).take(32)
        val target = File(directory, "$prefix$generation.wav")
        val sourceFiles = listOf(stagedWav, OfflineAudioCache.indexFileFor(stagedWav), OfflineAudioCache.readyFileFor(stagedWav))
        val targets = listOf(target, OfflineAudioCache.indexFileFor(target), OfflineAudioCache.readyFileFor(target))
        val lease = OfflineStorageManager.acquireWrite(target) ?: throw IOException("Emotion cache in use")
        lease.use {
            if (targets.any { it.exists() }) throw IOException("Emotion cache generation already exists")
            val moved = mutableListOf<File>()
            try {
                // The ready sidecar is the visibility barrier for users, playback and storage.
                // Remote download verified all artifacts before this separate publication step.
                for ((idx, pair) in sourceFiles.zip(targets).withIndex()) {
                    val (src, dst) = pair
                    checkActive()
                    if (idx == targets.lastIndex && onCommit != null) {
                        if (!onCommit {
                            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE)
                            moved += dst
                        }) {
                            throw InterruptedIOException()
                        }
                    } else {
                        Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        moved += dst
                    }
                }
            } catch (failure: Exception) {
                for (dest in moved.asReversed()) dest.delete()
                throw failure
            }
        }
        return target
    }

    private fun isValid(wav: File): Boolean {
        val chapter = OfflineAudioCache.validate(wav, ids) ?: return false
        if (chapter.sampleRate != EMOTION_LAB_RATE) return false
        var next = 0L
        for (entry in chapter.entries) {
            if (entry.startSample != next) return false
            next += entry.speechSamples + EMOTION_LAB_BLOCK_PAUSE_FRAMES
        }
        return next == chapter.totalSamples
    }
}

internal class ReaderEmotionSave(
    private val client: ReaderEmotionClient,
    private val contextualStress: ReaderContextualStressSession? = null,
    private val transportPolicy: () -> LiveTransportPolicy = { LiveTransportPolicy.AUTOMATIC },
    private val networkCost: () -> NetworkCost = { NetworkCost.UNMETERED_WIFI },
    private val stressifier: () -> UkrainianStressifier,
) {
    private fun checkDataSaverForPcm() {
        val decision = ReaderOpusNegotiator.chooseLiveFormat(
            policy = transportPolicy(),
            serverSupportsOpus = false,
            deviceHasOpusDecoder = false,
            networkCost = networkCost(),
        )
        if (decision is LiveFormatDecision.Blocked) {
            throw ReaderApiException(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED)
        }
    }
    fun render(
        cache: ReaderEmotionCache,
        cancel: ReaderRequestCancellation,
        mayContinue: () -> Boolean,
        onCommit: (((() -> Unit) -> Boolean))? = null,
        progress: (ReaderChapterRender.Phase, Int, Int) -> Unit,
    ): File {
        var stage = ReaderSaveStage.DISCOVER
        var submitted: ReaderEmotionJob? = null
        var scratch: File? = null
        var scratchLease: OfflineStorageManager.Lease? = null
        fun stop(problem: ReaderSaveProblem, limit: Int = 0): Nothing = throw ReaderSaveException(stage, problem, limit)
        fun checkActive() {
            cancel.check()
            if (!mayContinue()) stop(ReaderSaveProblem.CONSENT)
        }
        try {
            checkActive()
            val caps = retry(cancel, ::checkActive) { client.discoverOrdinary(cancel) }
            val offline = caps.offline ?: stop(ReaderSaveProblem.NOT_ADVERTISED)
            contextualStress?.verify(caps)
            cache.adaptivePlan?.verify(caps, offline = false)
            cache.adaptivePlan?.verify(caps, offline = true)
            if (cache.adaptivePlan == null && (caps.live.voice != cache.primary || offline.voice.voice != cache.primary ||
                caps.live.recipe != cache.profile.voices[cache.primary] || offline.voice.recipe != cache.profile.voices[cache.primary])) {
                throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
            }
            // R381: Enforce Data Saver before preparing or submitting PCM-only emotion Save Audio jobs.
            checkDataSaverForPcm()
            stage = ReaderSaveStage.PREPARE
            val size = cache.spoken.size
            if (size == 0) stop(ReaderSaveProblem.EMPTY)
            if (size > 64) stop(ReaderSaveProblem.BLOCK_LIMIT, 64)
            val accents = stressifier()
            val job = ReaderEmotionJob(UUID.randomUUID().toString().replace("-", ""), cache.spoken.map { block ->
                checkActive()
                val resolve = contextualStress?.let { session ->
                    { parts: List<PreparedStressPart> ->
                        session.resolveParts(block.index, parts, caps.maxTextCodePoints, cancel, mayContinue)
                    }
                }
                ReaderEmotionBlock.prepareReaderBlock(cache.chapterIndex, block.index, cache.baseSpeedMilli, cache.profile,
                    block.text, cache.adaptivePlan, cache.primary, accents, caps.maxTextCodePoints, resolve)
            })
            stage = ReaderSaveStage.SUBMIT
            submitted = job
            retry(cancel, ::checkActive) { client.submit(job, cancel, mayContinue) }
            stage = ReaderSaveStage.POLL
            val deadline = System.nanoTime() + 30L * 60 * 1_000_000_000L
            var completed = 0
            val maxTransientPollFailures = 8
            var transientPollFailures = 0
            val ready = run {
                while (true) {
                    checkActive()
                    if (System.nanoTime() - deadline >= 0) stop(ReaderSaveProblem.TIMED_OUT)
                    val current = try {
                        client.progress(job, cancel, mayContinue).also { transientPollFailures = 0 }
                    } catch (error: ReaderApiException) {
                        if (error.httpStatus == 404) {
                            throw ReaderSaveException(stage, ReaderSaveProblem.JOB_LOST, api = error)
                        }
                        if ((error.problem == ReaderApiProblem.BUSY || error.problem == ReaderApiProblem.NETWORK) &&
                            ++transientPollFailures <= maxTransientPollFailures
                        ) {
                            val waitMs = if (error.problem == ReaderApiProblem.BUSY) {
                                ((error.retryAfterSeconds ?: 1).coerceIn(1, 5)) * 1000L
                            } else {
                                (1000L * transientPollFailures).coerceAtMost(5_000L)
                            }
                            cancel.check()
                            Thread.sleep(waitMs)
                            checkActive()
                            continue
                        }
                        throw error
                    }
                    when (current) {
                        is ReaderEmotionClient.Status.Finished -> return@run current
                        is ReaderEmotionClient.Status.Stopped -> stop(ReaderSaveProblem.JOB_STOPPED)
                        is ReaderEmotionClient.Status.Processing -> {
                            if (completed > current.completedBlocks) stop(ReaderSaveProblem.INVALID_ARTIFACT)
                            completed = current.completedBlocks
                            progress(ReaderChapterRender.Phase.RENDERING, completed, size)
                        }
                    }
                    Thread.sleep(700)
                }
                @Suppress("UNREACHABLE_CODE") error("Unreachable")
            }
            // R381 / R440: Recheck Data Saver before each uncompressed PCM WAV download attempt
            // and apply ordinary Save Audio retry/JOB_LOST recovery semantics.
            checkDataSaverForPcm()
            stage = ReaderSaveStage.WAV
            progress(ReaderChapterRender.Phase.DOWNLOADING, 0, ReaderChapterArtifact.entries.size)
            val (temporary, lease) = cache.stageWithLease()
            scratch = temporary
            scratchLease = lease
            val generation = run {
                val maxBusyRetries = 6
                val maxNetworkRetries = 2
                var busyAttempts = 0
                var netAttempts = 0
                while (true) {
                    checkActive()
                    checkDataSaverForPcm()
                    try {
                        return@run client.download(ready, temporary, cancel, mayContinue)
                    } catch (error: ReaderApiException) {
                        if (error.httpStatus == 404) {
                            throw ReaderSaveException(stage, ReaderSaveProblem.JOB_LOST, api = error)
                        }
                        if (error.problem == ReaderApiProblem.BUSY && ++busyAttempts <= maxBusyRetries) {
                            val waitMs = ((error.retryAfterSeconds ?: 1).coerceIn(1, 5)) * 1000L
                            cancel.check()
                            Thread.sleep(waitMs)
                            checkActive()
                            continue
                        }
                        if (error.problem == ReaderApiProblem.NETWORK && ++netAttempts <= maxNetworkRetries) {
                            cancel.check()
                            Thread.sleep(1000L)
                            checkActive()
                            continue
                        }
                        throw error
                    }
                }
                @Suppress("UNREACHABLE_CODE") error("Unreachable")
            }
            stage = ReaderSaveStage.PUBLISH
            val wav = File(File(generation, cache.chapterIndex.toString()), ReaderChapterArtifact.WAV.nameOnServer)
            val published = cache.publish(wav, ready.receipt.sha256, onCommit = onCommit, checkActive = ::checkActive)
            progress(ReaderChapterRender.Phase.DOWNLOADING, ReaderChapterArtifact.entries.size, ReaderChapterArtifact.entries.size)
            return published
        } catch (cancelled: InterruptedIOException) {
            throw cancelled
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        } catch (failure: Exception) {
            throw when {
                failure is ReaderSaveException -> failure
                !mayContinue() -> ReaderSaveException(stage, ReaderSaveProblem.CONSENT)
                failure is ReaderApiException -> ReaderSaveException(stage, ReaderSaveProblem.API, api = failure)
                failure is IOException -> ReaderSaveException(stage, ReaderSaveProblem.STORAGE)
                else -> ReaderSaveException(stage, ReaderSaveProblem.INVALID_CHAPTER)
            }
        } finally {
            try {
                scratch?.deleteRecursively()
            } finally {
                scratchLease?.close()
            }
            val interrupted = Thread.interrupted()
            try { submitted?.let { releasePreparedJob(client, it) } }
            finally { if (interrupted) Thread.currentThread().interrupt() }
        }
    }

    private fun <T> retry(cancel: ReaderRequestCancellation, checkActive: () -> Unit, action: () -> T): T {
        checkActive()
        return try {
            action()
        } catch (error: ReaderApiException) {
            if (error.problem !in setOf(ReaderApiProblem.BUSY, ReaderApiProblem.NETWORK)) throw error
            cancel.check()
            Thread.sleep(1000)
            checkActive()
            action()
        }
    }

    /** R440: Bounded cancel -> terminal poll -> final release retry loop so prepared jobs don't leak server slots. */
    private fun releasePreparedJob(client: ReaderEmotionClient, job: ReaderEmotionJob) {
        for (attempt in 0 until 3) {
            val released = runCatching {
                client.release(job, ReaderRequestCancellation())
                true
            }.getOrDefault(false)
            if (released) return
            if (attempt < 2) {
                runCatching { Thread.sleep(500L * (attempt + 1)) }
            }
        }
    }
}
