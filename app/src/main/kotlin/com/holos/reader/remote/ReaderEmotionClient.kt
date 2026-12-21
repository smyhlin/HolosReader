package com.holos.reader.remote

import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.util.BoundedJson
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

/** Guarded experiment: never called by ordinary Reader discovery, settings, Play, or Save. */
internal class ReaderEmotionClient(
    origin: ReaderOrigin, token: String, private val selected: ReaderEmotionProfile,
    private val artifactNanoTime: () -> Long = System::nanoTime,
    connect: (URI) -> HttpsURLConnection = { it.toURL().openConnection() as HttpsURLConnection },
) {
    init { require(!origin.isPrivateLanHttp && token.isNotBlank()) }
    private val api = ReaderApiV1(origin, token, connect = connect)
    @Volatile private var confirmed = false

    /** Profile mismatch or protocol disappearance fails closed and clears confirmation. */
    fun discover(cancel: ReaderRequestCancellation) {
        confirmed = false
        api.request("/v1/experiments/emotion", "application/json", null, cancel) { connection, input ->
            selected.confirm(json(connection, input, cancel)); cancel.check()
        }
        confirmed = true
    }

    /** Normal Reader must never probe the lab endpoint; only authenticated ordinary capabilities qualify. */
    fun discoverOrdinary(cancel: ReaderRequestCancellation): ReaderCapabilities {
        confirmed = false
        val caps = api.discover(cancel)
        if (!selected.matches(caps.emotion)) throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
        cancel.check()
        confirmed = true
        return caps
    }

    private fun verify(block: ReaderEmotionBlock) {
        emotionRequire(confirmed && selected.matches(block.profile))
    }

    fun play(
        block: ReaderEmotionBlock,
        cancel: ReaderRequestCancellation,
        mayContinue: () -> Boolean,
        mayDispatchRequest: (() -> Boolean)? = null,
        onPcm: (ByteArray) -> Unit,
    ): ReaderEmotionDecision {
        verify(block)
        val body = block.liveBody()
        var busyRetries = 0
        var emittedPcm = false
        while (true) {
            checkActive(cancel, mayContinue)
            if (mayDispatchRequest != null && !mayDispatchRequest()) {
                throw java.util.concurrent.CancellationException("cancelled")
            }
            try {
                return api.request(
                    "/v1/synthesize-prepared-block",
                    "audio/pcm",
                    body,
                    cancel,
                    maySendText = {
                        if (!mayContinue()) false
                        else mayDispatchRequest?.invoke() ?: true
                    },
                    readTimeoutMillis = 130_000,
                ) { connection, input ->
            fun header(name: String) = connection.getHeaderField(name)
            emotionRequire(connection.validEncoding() && connection.mime() == "audio/pcm" &&
                header("X-Holos-Text-Mode") == READER_PREPARED_TEXT_MODE &&
                header("X-Holos-Audio-Format") == "pcm_s16le" && header("X-Holos-Sample-Rate") == "24000" &&
                header("X-Holos-Channels") == "1" && header("X-Holos-Request-SHA256") == hashEmotion(body) &&
                header("X-Holos-Emotion-Recipe") == selected.recipe && header("X-Holos-Emotion-Version") == selected.version.toString())
            val decision = block.verifyDecision(header("X-Holos-Emotion-Block-Input-SHA256"),
                header("X-Holos-Emotion-Joined-Text-SHA256"), canonicalInteger(header("X-Holos-Emotion-Speed-Milli")),
                canonicalInteger(header("X-Holos-Emotion-Sentence-Pause-MS")), header("X-Holos-Emotion-Block-Decision-SHA256"))
            val cap = 24 * 1024 * 1024
            val length = header("Content-Length")?.let(::canonicalInteger)
            val transfer = header("Transfer-Encoding")
            emotionRequire(if (length == null) transfer.equals("chunked", true) else
                transfer == null && length in 2..cap && length % 2 == 0)
            val total = readPreparedEmotionPcmStream(
                input = input,
                length = length,
                cap = cap,
                cancel = cancel,
                mayContinue = mayContinue,
                onPcm = { chunk -> emittedPcm = true; onPcm(chunk) },
            )
            emotionRequire(total > 0 && (length == null || total == length))
            checkActive(cancel, mayContinue)
            decision
                }
            } catch (e: ReaderApiException) {
                cancel.check()
                if (!emittedPcm && e.problem == ReaderApiProblem.BUSY &&
                    busyRetries < ReaderApiV1.MAX_PRE_START_BUSY_RETRIES &&
                    mayContinue() && (mayDispatchRequest?.invoke() ?: true)
                ) {
                    busyRetries++
                    val waitSec = (e.retryAfterSeconds ?: 1).coerceIn(1, ReaderApiV1.MAX_PRE_START_RETRY_AFTER_S)
                    api.sleepCancellable(waitSec * 1000L, cancel)
                    continue
                }
                throw e
            }
        }
    }

    /** Retrying this same immutable job sends the exact same key and bytes. */
    fun submit(job: ReaderEmotionJob, cancel: ReaderRequestCancellation, mayContinue: () -> Boolean) {
        verify(job.first)
        api.request(job.path, "application/json", job.body(), cancel, mayContinue, method = "PUT", successCode = 202) { connection, input ->
            val metadata = json(connection, input, cancel)
            job.verifyIdentity(metadata)
            emotionRequire(metadata["id"] == job.id && terminalKeys.none(metadata::containsKey))
            checkActive(cancel, mayContinue)
        }
    }

    sealed interface Status {
        data class Processing(val completedBlocks: Int) : Status
        data class Stopped(val state: String, val failure: ReaderJobFailure? = null) : Status
        class Finished internal constructor(
            internal val owner: ReaderEmotionClient, internal val job: ReaderEmotionJob, val receipt: ReaderEmotionReady,
        ) : Status
    }

    fun progress(job: ReaderEmotionJob, cancel: ReaderRequestCancellation, mayContinue: () -> Boolean): Status {
        verify(job.first)
        checkActive(cancel, mayContinue)
        return api.request(job.path, "application/json", null, cancel) { connection, input ->
            val data = json(connection, input, cancel)
            checkActive(cancel, mayContinue)
            job.verifyIdentity(data)
            val completed = data.intField("completedBlocks")
            val state = data["state"] as? String
            emotionRequire(state in setOf("queued", "rendering", "ready", "failed", "cancelled") &&
                data.intField("totalBlocks") == job.blocks.size && completed in 0..job.blocks.size)
            val chapters = data.records("chapters")
            emotionRequire(chapters.size == job.chapters.size && chapters.zip(job.chapters).all { (meta, chapter) ->
                meta.intField("id") == chapter && meta["ready"] == (state == "ready")
            })
            if (state == "ready") {
                emotionRequire(completed == job.blocks.size)
                Status.Finished(this, job, job.verifyReady(data))
            } else {
                emotionRequire(terminalKeys.none(data::containsKey))
                if (state == "failed" || state == "cancelled") {
                    val rawFailure = (data["failureCode"] as? String)?.trim()?.ifEmpty { null }
                    val failure = if (state == "failed" && rawFailure != null) {
                        ReaderJobFailure.entries.firstOrNull { it.wireValue == rawFailure }
                    } else {
                        null
                    }
                    Status.Stopped(state, failure)
                } else {
                    Status.Processing(completed)
                }
            }
        }
    }

    /** Only the complete verified job generation is returned; staging is privately deleted on any failure. */
    fun download(
        finished: Status.Finished, directory: File, cancel: ReaderRequestCancellation,
        transfer: (ReaderChapterArtifact, () -> Unit) -> Unit = { _, download -> download() },
        beforeValidate: () -> Unit = {},
        mayContinue: () -> Boolean,
    ): File {
        val job = finished.job
        verify(job.first)
        emotionRequire(finished.owner === this && finished.receipt.request == job.requestHash && directory.isDirectory)
        checkActive(cancel, mayContinue)
        val stage = Files.createTempDirectory(directory.toPath(), ".emotion-stage-").toFile()
        try {
            val chapters = finished.receipt.chapters
            val targets = chapters.map { chapter ->
                checkActive(cancel, mayContinue)
                File(stage, chapter.chapter.toString()).also { emotionRequire(it.mkdir()) }
            }
            // Receipts use the wire enum order; fetch required metadata before taking the long WAV lease.
            for (type in readerRequiredArtifactOrder) {
                for (i in chapters.indices) {
                    checkActive(cancel, mayContinue)
                    val chapter = chapters[i]
                    transfer(type) {
                        val artifact = chapter.artifacts[type.ordinal]
                        downloadArtifact(job, chapter.chapter, artifact, File(targets[i], type.nameOnServer), cancel, mayContinue)
                    }
                }
            }
            beforeValidate()
            for ((i, chapter) in chapters.withIndex()) {
                val wav = File(targets[i], ReaderChapterArtifact.WAV.nameOnServer)
                validateWav(wav, job.blocks.filter { it.chapter == chapter.chapter }.map { it.block }, cancel, mayContinue)
            }
            val destination = File(directory, "emotion-${finished.receipt.sha256.take(16)}-${UUID.randomUUID()}")
            checkActive(cancel, mayContinue)
            Files.move(stage.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            try { checkActive(cancel, mayContinue) } catch (failure: Exception) {
                destination.deleteRecursively()
                throw failure
            }
            return destination
        } finally {
            stage.deleteRecursively()
        }
    }

    fun release(job: ReaderEmotionJob, cancel: ReaderRequestCancellation) {
        verify(job.first)
        api.request(job.path, "application/json", null, cancel, method = "DELETE", successCode = 202) { _, _ -> Unit }
    }

    private fun downloadArtifact(job: ReaderEmotionJob, chapter: Int, artifact: ReaderEmotionArtifact,
                                 file: File, cancel: ReaderRequestCancellation, mayContinue: () -> Boolean) {
        val mime = if (artifact.type == ReaderChapterArtifact.WAV) "audio/wav" else "text/plain"
        api.request(
            "${job.path}/chapters/$chapter/${artifact.type.nameOnServer}",
            mime,
            null,
            cancel,
            readTimeoutMillis = ReaderApiV1.ARTIFACT_DOWNLOAD_SOCKET_READ_TIMEOUT_MS,
        ) { connection, input ->
            emotionRequire(connection.mime() == mime && connection.validEncoding() &&
                canonicalInteger(connection.getHeaderField("Content-Length")) == artifact.bytes &&
                connection.getHeaderField("X-Holos-Content-SHA256") == artifact.sha256)
            val sha = MessageDigest.getInstance("SHA-256")
            val destination = try {
                FileOutputStream(file)
            } catch (failure: IOException) {
                throw ReaderLocalStorageException(failure)
            }
            destination.use { output ->
                var total = 0L
                readChecked(
                    input,
                    artifact.bytes,
                    cancel,
                    mayContinue,
                    duration = ReaderApiV1.ARTIFACT_DOWNLOAD_MAX_TOTAL_NS,
                    stallTimeoutNs = ReaderApiV1.ARTIFACT_DOWNLOAD_STALL_TIMEOUT_NS,
                    nanoTime = artifactNanoTime,
                ) { bytes, count ->
                    total += count
                    sha.update(bytes, 0, count)
                    try {
                        output.write(bytes, 0, count)
                    } catch (failure: IOException) {
                        throw ReaderLocalStorageException(failure)
                    }
                }
                if (total != artifact.bytes.toLong()) throw ReaderApiException(ReaderApiProblem.NETWORK)
                emotionRequire(sha.digest().readerHex() == artifact.sha256)
                try {
                    output.fd.sync()
                } catch (failure: IOException) {
                    throw ReaderLocalStorageException(failure)
                }
            }
        }
    }

    private fun validateWav(wav: File, blocks: List<Int>, cancel: ReaderRequestCancellation, mayContinue: () -> Boolean) {
        val data = OfflineAudioCache.validate(wav, blocks) ?: throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
        emotionRequire(data.sampleRate == EMOTION_LAB_RATE)
        var position = 0L
        RandomAccessFile(wav, "r").use { file ->
            val silence = ByteArray(EMOTION_LAB_BLOCK_PAUSE_FRAMES * 2)
            for (entry in data.entries) {
                checkActive(cancel, mayContinue)
                emotionRequire(entry.startSample == position)
                val next = position + entry.speechSamples
                emotionRequire(next + EMOTION_LAB_BLOCK_PAUSE_FRAMES <= data.totalSamples)
                file.seek(44L + 2L * next)
                file.readFully(silence)
                emotionRequire(silence.all { it == 0.toByte() })
                position = next + EMOTION_LAB_BLOCK_PAUSE_FRAMES
            }
        }
        emotionRequire(position == data.totalSamples)
    }

    private fun json(connection: HttpURLConnection, input: InputStream, cancel: ReaderRequestCancellation): Map<String, Any?> {
        val bound = 65536
        val rawLength = connection.getHeaderField("Content-Length")
        emotionRequire(connection.mime() == "application/json" && connection.validEncoding() &&
            (rawLength == null || canonicalInteger(rawLength) <= bound))
        val bytes = ByteArrayOutputStream()
        readChecked(input, bound, cancel, { true }, 12L * 1_000_000_000L) { data, count -> bytes.write(data, 0, count) }
        emotionRequire(rawLength == null || bytes.size() == canonicalInteger(rawLength))
        return try { BoundedJson(bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)).read() }
        catch (_: Exception) { throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE) }
    }
}

private val terminalKeys = setOf("emotionBlockDecisions", "emotionChapterReceipts", "pacingPlanSha256", "finalReceiptSha256")
private fun HttpURLConnection.mime() = getHeaderField("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
private fun HttpURLConnection.validEncoding() = getHeaderField("Content-Encoding").let { it == null || it.equals("identity", true) }
private fun canonicalInteger(value: String?): Int {
    val parsed = value?.toIntOrNull()
    emotionRequire(parsed != null && parsed >= 0 && parsed.toString() == value)
    return checkNotNull(parsed)
}

private fun checkActive(cancel: ReaderRequestCancellation, mayContinue: () -> Boolean) {
    cancel.check()
    if (!mayContinue()) throw ReaderApiException(ReaderApiProblem.PREPARED_UNAVAILABLE)
}

private fun readChecked(
    input: InputStream, limit: Int, cancel: ReaderRequestCancellation, mayContinue: () -> Boolean,
    duration: Long, stallTimeoutNs: Long = duration, nanoTime: () -> Long = System::nanoTime,
    each: (ByteArray, Int) -> Unit,
) {
    val bytes = ByteArray(8192)
    var read = 0L
    val started = nanoTime()
    var lastProgress = started
    fun checkDeadline(now: Long) {
        if (now - started >= duration || now - lastProgress >= stallTimeoutNs) {
            throw ReaderApiException(ReaderApiProblem.NETWORK)
        }
    }
    while (true) {
        checkActive(cancel, mayContinue)
        checkDeadline(nanoTime())
        val count = input.read(bytes)
        checkActive(cancel, mayContinue)
        val now = nanoTime()
        checkDeadline(now)
        if (count < 0) break
        read += count
        emotionRequire(read <= limit)
        if (count > 0) {
            lastProgress = now
            each(bytes, count)
        }
    }
}

/**
 * R849: Reads chunked/fixed PCM from the prepared emotion response while excluding local
 * playback-queue pause/backpressure time spent inside [onPcm] from the 5-minute active network budget.
 */
internal fun readPreparedEmotionPcmStream(
    input: java.io.InputStream,
    length: Int?,
    cap: Int,
    cancel: ReaderRequestCancellation,
    mayContinue: () -> Boolean,
    onPcm: (ByteArray) -> Unit,
    nanoClock: () -> Long = System::nanoTime,
    maxActiveNetworkNanos: Long = 5L * 60 * 1_000_000_000L,
): Int {
    val buffer = ByteArray(8192)
    var trailing = 0
    var total = 0
    var activeNetworkNanos = 0L
    while (true) {
        checkActive(cancel, mayContinue)
        emotionRequire(activeNetworkNanos <= maxActiveNetworkNanos)
        val readStart = nanoClock()
        val count = input.read(buffer, trailing, buffer.size - trailing)
        val readElapsed = (nanoClock() - readStart).coerceAtLeast(0L)
        activeNetworkNanos += readElapsed
        checkActive(cancel, mayContinue)
        emotionRequire(activeNetworkNanos <= maxActiveNetworkNanos)
        if (count < 0) break
        if (count == 0) continue
        total += count
        emotionRequire(total <= cap && (length == null || total <= length))
        val next = count + trailing
        val ready = next and -2
        if (ready != 0) onPcm(buffer.copyOf(ready))
        trailing = next - ready
        if (trailing != 0) buffer[0] = buffer[ready]
    }
    emotionRequire(total > 0 && trailing == 0 && (length == null || total == length))
    return total
}
