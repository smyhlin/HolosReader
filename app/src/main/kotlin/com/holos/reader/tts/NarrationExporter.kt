package com.holos.reader.tts

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToLong

/**
 * Exports verified offline narration chapters as a portable, tagged `.m4b` audiobook (#224).
 *
 * Design guarantees:
 * - **Non-destructive read snapshot**: acquires [OfflineStorageManager.acquireRead] leases on every
 *   exported chapter WAV and validates each with [OfflineAudioCache.validate] before encoding.
 *   Leases stay held until encoding finishes so cache pruning or writers cannot mutate the generation.
 *   Original `.wav`, `.wav.idx`, and `.wav.ready` files are opened strictly read-only.
 * - **Fail-closed on unready chapters**: if any requested chapter is missing, invalid, or locked
 *   for writing, export fails cleanly before producing output.
 * - **Smallest interoperable format**: single-file AAC-LC `.m4b` (~64 kbps mono, ~6x smaller than
 *   24 kHz PCM WAV) with `M4B ` brand, Nero `chpl` chapter table (preserving exact order, repeated
 *   titles, and exact timestamps), standard iTunes tags, and `com.holos.reader` metadata atoms
 *   recording `holos_export_scope` (`chapter` vs `book`), `holos_audio_kind=generated_tts` (#214/#207),
 *   `holos_timeline_mode=sequential` (Server #40), `holos_export_profile`, and `holos_effective_voices`.
 * - **Explicit cancellation & low-storage cleanup**: stages locally, verifies space, checks
 *   cancellation on every chunk, removes staging files in `finally`, and deletes/truncates any
 *   incomplete SAF destination document on cancellation or write failure (including ENOSPC).
 */
object NarrationExporter {

    const val MIME_TYPE_M4B = "audio/mp4"
    const val DEFAULT_BITRATE_BPS = 64_000
    private const val STAGING_HEADROOM_BYTES = 256L * 1024L

    enum class ExportScope(val wireValue: String) {
        CHAPTER("chapter"),
        BOOK("book"),
    }

    enum class ExportProblem {
        NO_CHAPTERS,
        CHAPTER_NOT_READY,
        CACHE_IN_USE,
        INSUFFICIENT_STORAGE,
        TOO_MANY_CHAPTERS,
        ENCODER_UNAVAILABLE,
        ENCODE_FAILED,
        OUTPUT_OPEN_FAILED,
        OUTPUT_WRITE_FAILED,
    }

    data class ExportChapterSpec(
        val chapterIndex: Int,
        val title: String,
        val wavFile: File,
        val expectedSpeakableBlockIds: List<Int>? = null,
        val expectedContentDigest: String? = null,
    )

    data class ExportProfile(
        val engineMode: String,
        val modelId: String,
        val speechSpeed: Float,
        val effectiveVoices: Map<String, String>,
        val addons: List<String> = emptyList(),
        val recipeSummary: String = "",
    ) {
        fun profileTag(): String = buildString {
            append("mode=").append(engineMode)
            append(";model=").append(modelId)
            append(";speed=").append(String.format(Locale.US, "%.2f", speechSpeed))
            if (addons.isNotEmpty()) append(";addons=").append(addons.sorted().joinToString(","))
            if (recipeSummary.isNotBlank()) append(";recipe=").append(recipeSummary)
        }

        fun effectiveVoicesTag(): String =
            if (effectiveVoices.isEmpty()) "narrator=default"
            else effectiveVoices.entries.joinToString(";") { (role, voice) -> "$role=$voice" }
    }

    data class ExportRequest(
        val bookId: String,
        val bookTitle: String,
        val bookAuthor: String = "",
        val scope: ExportScope,
        val chapters: List<ExportChapterSpec>,
        val profile: ExportProfile,
        val bitrateBps: Int = DEFAULT_BITRATE_BPS,
    )

    data class ExportedChapterBoundary(
        val orderIndex: Int,
        val chapterIndex: Int,
        val title: String,
        val startMs: Long,
        val endMs: Long,
        val durationMs: Long,
        val sampleCount: Long,
        val sampleRate: Int,
    )

    sealed class ExportResult {
        data class Success(
            val scope: ExportScope,
            val chapters: List<ExportedChapterBoundary>,
            val totalDurationMs: Long,
            val outputBytes: Long,
            val sampleRate: Int,
            val mimeType: String = MIME_TYPE_M4B,
            val profileTag: String,
            val effectiveVoicesTag: String,
        ) : ExportResult()

        data class Cancelled(
            val completedChapters: Int,
            val totalChapters: Int,
            val incompleteOutputCleanedUp: Boolean,
        ) : ExportResult()

        data class Failed(
            val problem: ExportProblem,
            val message: String,
            val failedChapterIndex: Int? = null,
            val incompleteOutputCleanedUp: Boolean = true,
        ) : ExportResult()
    }

    data class Progress(
        val completedChapters: Int,
        val totalChapters: Int,
        val currentChapterTitle: String,
        val phase: Phase,
    ) {
        enum class Phase { ENCODING, PACKAGING, WRITING }
    }

    interface ExportDestination {
        fun openOutputStream(): OutputStream
        fun cleanupIncomplete(): Boolean
        fun availableBytes(): Long? = null
    }

    class FileExportDestination(
        private val file: File,
        private val simulatedAvailableBytes: Long? = null,
    ) : ExportDestination {
        override fun openOutputStream(): OutputStream = file.outputStream()
        override fun cleanupIncomplete(): Boolean = !file.exists() || file.delete()
        override fun availableBytes(): Long? = simulatedAvailableBytes ?: file.parentFile?.usableSpace
    }

    class SafExportDestination(
        context: Context,
        private val uri: Uri,
    ) : ExportDestination {
        private val resolver = context.applicationContext.contentResolver

        override fun openOutputStream(): OutputStream =
            resolver.openOutputStream(uri, "w")
                ?: throw IOException("Could not open SAF destination stream")

        override fun cleanupIncomplete(): Boolean {
            val deleted = runCatching { DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false)
            if (deleted) return true
            return runCatching {
                val stream = resolver.openOutputStream(uri, "wt") ?: return@runCatching false
                stream.use { /* truncate to 0 bytes */ }
                true
            }.getOrDefault(false)
        }
    }

    data class ValidatedChapterInput(
        val spec: ExportChapterSpec,
        val validated: OfflineAudioCache.ValidatedChapter,
    )

    data class EncodedAudioResult(
        val sampleRate: Int,
        val totalSamples: Long,
        val boundaries: List<ExportedChapterBoundary>,
    )

    interface ChapterAudioEncoder {
        fun encodeToMp4(
            chapters: List<ValidatedChapterInput>,
            outputMp4: File,
            bitrateBps: Int,
            cancelled: AtomicBoolean,
            onChapterProgress: (completedChapters: Int, currentTitle: String) -> Unit,
        ): EncodedAudioResult
    }

    class ExportCancelledException(val completedChapters: Int) : RuntimeException("Export cancelled")

    /**
     * Executes a full verified export from cached WAV chapters into [destination].
     */
    fun export(
        request: ExportRequest,
        destination: ExportDestination,
        stagingDir: File,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        encoder: ChapterAudioEncoder = AndroidAacM4bEncoder(),
        stagingSpaceProvider: (File) -> Long = { it.usableSpace },
        onProgress: (Progress) -> Unit = {},
    ): ExportResult {
        if (request.chapters.isEmpty()) {
            destination.cleanupIncomplete()
            return ExportResult.Failed(ExportProblem.NO_CHAPTERS, "No chapters selected for export")
        }
        // R397: Nero chpl v1 stores chapter count in 1 byte (max 255). Fail cleanly at preflight
        // instead of silently truncating chapter markers while advertising 256+ completed chapters.
        if (request.chapters.size > Mp4M4bMetadata.MAX_CHPL_CHAPTERS) {
            val cleaned = destination.cleanupIncomplete()
            return ExportResult.Failed(
                problem = ExportProblem.TOO_MANY_CHAPTERS,
                message = "M4B export supports at most ${Mp4M4bMetadata.MAX_CHPL_CHAPTERS} chapters per file (requested ${request.chapters.size})",
                incompleteOutputCleanedUp = cleaned,
            )
        }
        if (cancelled.get()) {
            val cleaned = destination.cleanupIncomplete()
            return ExportResult.Cancelled(0, request.chapters.size, cleaned)
        }

        val leases = ArrayList<OfflineStorageManager.Lease>(request.chapters.size)
        var rawMp4: File? = null
        var taggedM4b: File? = null
        var destinationOpened = false

        try {
            // 1. Acquire read leases & strictly validate every requested chapter in original order.
            val validatedInputs = ArrayList<ValidatedChapterInput>(request.chapters.size)
            for (spec in request.chapters) {
                if (cancelled.get()) {
                    val cleaned = destination.cleanupIncomplete()
                    return ExportResult.Cancelled(0, request.chapters.size, cleaned)
                }
                val lease = OfflineStorageManager.acquireRead(spec.wavFile)
                if (lease == null) {
                    val cleaned = destination.cleanupIncomplete()
                    return ExportResult.Failed(
                        problem = ExportProblem.CACHE_IN_USE,
                        message = "Chapter ${spec.chapterIndex + 1} audio cache is currently in use",
                        failedChapterIndex = spec.chapterIndex,
                        incompleteOutputCleanedUp = cleaned,
                    )
                }
                leases.add(lease)

                val validated = OfflineAudioCache.validate(
                    spec.wavFile,
                    spec.expectedSpeakableBlockIds,
                    spec.expectedContentDigest,
                )
                if (validated == null) {
                    val cleaned = destination.cleanupIncomplete()
                    return ExportResult.Failed(
                        problem = ExportProblem.CHAPTER_NOT_READY,
                        message = "Chapter ${spec.chapterIndex + 1} (${spec.title}) is missing or not ready",
                        failedChapterIndex = spec.chapterIndex,
                        incompleteOutputCleanedUp = cleaned,
                    )
                }
                validatedInputs.add(ValidatedChapterInput(spec, validated))
            }

            // 2. Estimate output size & verify sufficient storage before encoding.
            val totalDurationSec = validatedInputs.sumOf {
                it.validated.totalSamples.toDouble() / it.validated.sampleRate.toDouble()
            }
            val estimatedM4bBytes = ((totalDurationSec * request.bitrateBps.toDouble() / 8.0).roundToLong())
                .coerceAtLeast(16_384L) + 65_536L
            // Staging needs space for both raw MP4 and tagged M4B simultaneously.
            val requiredStagingBytes = estimatedM4bBytes * 2L + STAGING_HEADROOM_BYTES
            if (!stagingDir.exists()) stagingDir.mkdirs()
            val stagingFree = stagingSpaceProvider(stagingDir)
            if (stagingFree < requiredStagingBytes) {
                val cleaned = destination.cleanupIncomplete()
                return ExportResult.Failed(
                    problem = ExportProblem.INSUFFICIENT_STORAGE,
                    message = "Insufficient staging storage (need ~${requiredStagingBytes / 1024} KiB, available ${stagingFree / 1024} KiB)",
                    incompleteOutputCleanedUp = cleaned,
                )
            }
            val destFree = destination.availableBytes()
            if (destFree != null && destFree < estimatedM4bBytes) {
                val cleaned = destination.cleanupIncomplete()
                return ExportResult.Failed(
                    problem = ExportProblem.INSUFFICIENT_STORAGE,
                    message = "Insufficient destination storage (need ~${estimatedM4bBytes / 1024} KiB, available ${destFree / 1024} KiB)",
                    incompleteOutputCleanedUp = cleaned,
                )
            }

            // 3. Encode concatenated chapters to staged MP4 while holding read leases.
            rawMp4 = File.createTempFile("holos-export-raw-", ".mp4", stagingDir)
            taggedM4b = File.createTempFile("holos-export-m4b-", ".m4b", stagingDir)

            val encoded = encoder.encodeToMp4(
                chapters = validatedInputs,
                outputMp4 = rawMp4,
                bitrateBps = request.bitrateBps,
                cancelled = cancelled,
            ) { completed, currentTitle ->
                onProgress(Progress(completed, request.chapters.size, currentTitle, Progress.Phase.ENCODING))
            }

            if (cancelled.get()) {
                val cleaned = destination.cleanupIncomplete()
                return ExportResult.Cancelled(encoded.boundaries.size, request.chapters.size, cleaned)
            }

            // 4. Package M4B metadata & chapter marks (`ftyp` M4B, `chpl`, `meta/ilst`).
            onProgress(Progress(request.chapters.size, request.chapters.size, request.bookTitle, Progress.Phase.PACKAGING))
            if (cancelled.get()) {
                val cleaned = destination.cleanupIncomplete()
                return ExportResult.Cancelled(encoded.boundaries.size, request.chapters.size, cleaned)
            }
            val profileTag = request.profile.profileTag()
            val voicesTag = request.profile.effectiveVoicesTag()
            val totalDurationMs = encoded.boundaries.lastOrNull()?.endMs ?: 0L
            val displayTitle = when (request.scope) {
                ExportScope.CHAPTER -> {
                    val chTitle = encoded.boundaries.firstOrNull()?.title.orEmpty()
                    if (chTitle.isNotBlank() && chTitle != request.bookTitle) "${request.bookTitle} — $chTitle"
                    else request.bookTitle
                }
                ExportScope.BOOK -> request.bookTitle
            }
            val commentText = buildString {
                append("Generated TTS narration (HolosReader) · scope=").append(request.scope.wireValue)
                append(" · profile=").append(profileTag)
                append(" · voices=").append(voicesTag)
            }
            val chapterMarks = encoded.boundaries.map { b ->
                Mp4M4bMetadata.ChapterMark(
                    startTime100ns = b.startMs * 10_000L,
                    title = b.title,
                )
            }
            val freeformTags = linkedMapOf(
                "holos_audio_kind" to "generated_tts",
                "holos_timeline_mode" to "sequential",
                "holos_export_scope" to request.scope.wireValue,
                "holos_export_profile" to profileTag,
                "holos_effective_voices" to voicesTag,
                "holos_chapter_count" to encoded.boundaries.size.toString(),
                "holos_source_chapters" to encoded.boundaries.joinToString(",") { it.chapterIndex.toString() },
                "holos_duration_ms" to totalDurationMs.toString(),
                "holos_sample_rate" to encoded.sampleRate.toString(),
            )
            Mp4M4bMetadata.writeMetadata(
                inputMp4 = rawMp4,
                outputM4b = taggedM4b,
                spec = Mp4M4bMetadata.MetadataSpec(
                    title = displayTitle.ifBlank { "HolosReader Audiobook" },
                    artist = request.bookAuthor.ifBlank { "HolosReader" },
                    album = request.bookTitle.ifBlank { "HolosReader Audiobook" },
                    comment = commentText,
                    encoder = "HolosReader",
                    chapters = chapterMarks,
                    freeformTags = freeformTags,
                ),
                cancelled = cancelled,
            )
            if (cancelled.get()) {
                val cleaned = destination.cleanupIncomplete()
                return ExportResult.Cancelled(encoded.boundaries.size, request.chapters.size, cleaned)
            }

            // 5. Verify exact destination space before writing final M4B bytes.
            val finalSize = taggedM4b.length()
            val destFreeAfterEncode = destination.availableBytes()
            if (destFreeAfterEncode != null && destFreeAfterEncode < finalSize) {
                val cleaned = destination.cleanupIncomplete()
                return ExportResult.Failed(
                    problem = ExportProblem.INSUFFICIENT_STORAGE,
                    message = "Insufficient destination storage for final M4B ($finalSize bytes needed, $destFreeAfterEncode available)",
                    incompleteOutputCleanedUp = cleaned,
                )
            }

            if (cancelled.get()) {
                val cleaned = destination.cleanupIncomplete()
                return ExportResult.Cancelled(encoded.boundaries.size, request.chapters.size, cleaned)
            }
            // 6. Stream staged M4B to SAF/file destination with per-chunk cancellation check.
            onProgress(Progress(request.chapters.size, request.chapters.size, request.bookTitle, Progress.Phase.WRITING))
            if (cancelled.get()) {
                val cleaned = destination.cleanupIncomplete()
                return ExportResult.Cancelled(encoded.boundaries.size, request.chapters.size, cleaned)
            }
            val outStream = try {
                destination.openOutputStream().also { destinationOpened = true }
            } catch (e: IOException) {
                val cleaned = destination.cleanupIncomplete()
                return ExportResult.Failed(
                    problem = if (isNoSpaceError(e)) ExportProblem.INSUFFICIENT_STORAGE else ExportProblem.OUTPUT_OPEN_FAILED,
                    message = e.message ?: "Could not open export destination",
                    incompleteOutputCleanedUp = cleaned,
                )
            }

            var written = 0L
            try {
                outStream.use { out ->
                    taggedM4b.inputStream().buffered(65536).use { input ->
                        val buf = ByteArray(65536)
                        while (true) {
                            if (cancelled.get()) {
                                throw ExportCancelledException(request.chapters.size)
                            }
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            written += n
                        }
                        out.flush()
                    }
                }
            } catch (c: ExportCancelledException) {
                val cleaned = destination.cleanupIncomplete()
                return ExportResult.Cancelled(c.completedChapters, request.chapters.size, cleaned)
            } catch (e: IOException) {
                val cleaned = destination.cleanupIncomplete()
                return ExportResult.Failed(
                    problem = if (isNoSpaceError(e)) ExportProblem.INSUFFICIENT_STORAGE else ExportProblem.OUTPUT_WRITE_FAILED,
                    message = e.message ?: "Failed writing exported audiobook",
                    incompleteOutputCleanedUp = cleaned,
                )
            }

            return ExportResult.Success(
                scope = request.scope,
                chapters = encoded.boundaries,
                totalDurationMs = totalDurationMs,
                outputBytes = written,
                sampleRate = encoded.sampleRate,
                mimeType = MIME_TYPE_M4B,
                profileTag = profileTag,
                effectiveVoicesTag = voicesTag,
            )
        } catch (c: ExportCancelledException) {
            val cleaned = destination.cleanupIncomplete()
            return ExportResult.Cancelled(c.completedChapters, request.chapters.size, cleaned)
        } catch (e: IllegalStateException) {
            val cleaned = destination.cleanupIncomplete()
            return ExportResult.Failed(
                problem = ExportProblem.ENCODER_UNAVAILABLE,
                message = e.message ?: "Audio encoder unavailable",
                incompleteOutputCleanedUp = cleaned,
            )
        } catch (e: Exception) {
            val cleaned = if (destinationOpened) destination.cleanupIncomplete() else destination.cleanupIncomplete()
            return ExportResult.Failed(
                problem = if (isNoSpaceError(e)) ExportProblem.INSUFFICIENT_STORAGE else ExportProblem.ENCODE_FAILED,
                message = e.message ?: e.javaClass.simpleName,
                incompleteOutputCleanedUp = cleaned,
            )
        } finally {
            rawMp4?.delete()
            taggedM4b?.delete()
            for (lease in leases) {
                runCatching { lease.close() }
            }
        }
    }

    fun suggestedFileName(
        bookTitle: String,
        scope: ExportScope,
        chapterIndex: Int = 0,
        chapterTitle: String = "",
    ): String {
        val safeBook = sanitizeFileComponent(bookTitle).ifBlank { "holos-book" }
        return when (scope) {
            ExportScope.CHAPTER -> {
                val safeCh = sanitizeFileComponent(chapterTitle)
                if (safeCh.isNotBlank()) "${safeBook}_ch${chapterIndex + 1}_${safeCh}.m4b"
                else "${safeBook}_ch${chapterIndex + 1}.m4b"
            }
            ExportScope.BOOK -> "${safeBook}_audiobook.m4b"
        }
    }

    fun resolveOnDeviceProfile(context: Context, prefs: ReaderPreferences): ExportProfile {
        val snapshot = TtsPlaybackController.resolveOfflineSnapshot(context, prefs)
        val voices = LinkedHashMap<String, String>()
        if (snapshot.adaptiveVoicesEnabled) {
            val plan = AdaptiveVoicePlan.capture(context, prefs)
            voices["narrator"] = plan.assignments[VoiceRole.NARRATOR]?.voice?.takeIf { it.isNotBlank() }
                ?: snapshot.selectedVoice?.takeIf { it.isNotBlank() } ?: "default"
            plan.assignments[VoiceRole.SYSTEM]?.voice?.takeIf { it.isNotBlank() }
                ?.let { voices["system"] = it }
                ?: snapshot.systemVoice?.takeIf { it.isNotBlank() }?.let { voices["system"] = it }
            plan.assignments[VoiceRole.DIALOGUE]?.voice?.takeIf { it.isNotBlank() }
                ?.let { voices["dialogue"] = it }
                ?: snapshot.dialogueVoice?.takeIf { it.isNotBlank() }?.let { voices["dialogue"] = it }
        } else {
            voices["narrator"] = snapshot.selectedVoice?.takeIf { it.isNotBlank() } ?: "default"
        }
        val addons = ArrayList<String>()
        if (snapshot.flashSrActive) addons.add("flashsr")
        if (snapshot.emotionActive) addons.add("emotion")
        if (snapshot.contextualStressActive) addons.add("contextual_stress")
        return ExportProfile(
            engineMode = "on_device",
            modelId = snapshot.effectiveModelId,
            speechSpeed = snapshot.speechSpeed,
            effectiveVoices = voices,
            addons = addons,
            recipeSummary = snapshot.recipe.cacheKeyHex(),
        )
    }

    internal fun sanitizeFileComponent(raw: String, maxLen: Int = 40): String =
        raw.trim()
            .replace(Regex("""[\\/:*?"<>|\s]+"""), "_")
            .trim('_')
            .take(maxLen)

    private fun isNoSpaceError(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            val msg = cur.message?.lowercase(Locale.US).orEmpty()
            if ("enospc" in msg || "no space" in msg || "not enough space" in msg || "disk full" in msg) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    /**
     * Android `MediaCodec` (AAC-LC) + `MediaMuxer` (MP4) encoder for verified PCM16 WAV chapters.
     */
    class AndroidAacM4bEncoder : ChapterAudioEncoder {
        override fun encodeToMp4(
            chapters: List<ValidatedChapterInput>,
            outputMp4: File,
            bitrateBps: Int,
            cancelled: AtomicBoolean,
            onChapterProgress: (completedChapters: Int, currentTitle: String) -> Unit,
        ): EncodedAudioResult {
            val targetSampleRate = selectTargetSampleRate(chapters.map { it.validated.sampleRate })
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, targetSampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32768)
            }

            val codec = try {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            } catch (e: Exception) {
                throw IllegalStateException("AAC encoder unavailable: ${e.message}", e)
            }
            val muxer = MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            var codecStarted = false
            var muxerStarted = false
            var trackIndex = -1
            var wroteAnySamples = false
            var lastMuxPtsUs = 0L
            val bufferInfo = MediaCodec.BufferInfo()
            val boundaries = ArrayList<ExportedChapterBoundary>(chapters.size)

            fun drainEncoder(endOfStream: Boolean) {
                while (true) {
                    val outIdx = codec.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) return
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (muxerStarted) throw IOException("Encoder output format changed twice")
                            trackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                        outIdx >= 0 -> {
                            val encodedBuf = codec.getOutputBuffer(outIdx)
                            if (encodedBuf != null && bufferInfo.size > 0 &&
                                (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                            ) {
                                if (!muxerStarted) {
                                    trackIndex = muxer.addTrack(codec.outputFormat)
                                    muxer.start()
                                    muxerStarted = true
                                }
                                encodedBuf.position(bufferInfo.offset)
                                encodedBuf.limit(bufferInfo.offset + bufferInfo.size)
                                if (bufferInfo.presentationTimeUs < lastMuxPtsUs) {
                                    bufferInfo.presentationTimeUs = lastMuxPtsUs
                                } else {
                                    lastMuxPtsUs = bufferInfo.presentationTimeUs
                                }
                                muxer.writeSampleData(trackIndex, encodedBuf, bufferInfo)
                                wroteAnySamples = true
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                return
                            }
                        }
                    }
                }
            }

            var totalSamplesFed = 0L

            fun feedPcmBytes(pcmBytes: ByteArray, byteCount: Int, completedChapters: Int) {
                var offset = 0
                while (offset < byteCount) {
                    if (cancelled.get()) throw ExportCancelledException(completedChapters)
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx < 0) {
                        drainEncoder(endOfStream = false)
                        continue
                    }
                    val inputBuf = codec.getInputBuffer(inIdx) ?: continue
                    inputBuf.clear()
                    val chunkBytes = minOf(inputBuf.capacity() and 1.inv(), byteCount - offset)
                    inputBuf.put(pcmBytes, offset, chunkBytes)
                    val ptsUs = totalSamplesFed * 1_000_000L / targetSampleRate
                    codec.queueInputBuffer(inIdx, 0, chunkBytes, ptsUs, 0)
                    totalSamplesFed += (chunkBytes / 2).toLong()
                    offset += chunkBytes
                    drainEncoder(endOfStream = false)
                }
            }

            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                codecStarted = true

                val readBuf = ByteArray(16384)
                for ((orderIdx, item) in chapters.withIndex()) {
                    if (cancelled.get()) throw ExportCancelledException(orderIdx)
                    onChapterProgress(orderIdx, item.spec.title)

                    val startSample = totalSamplesFed
                    val srcRate = item.validated.sampleRate
                    var remainingBytes = item.validated.totalSamples * 2L

                    RandomAccessFile(item.validated.wavFile, "r").use { raf ->
                        raf.seek(44L)
                        while (remainingBytes > 0L) {
                            if (cancelled.get()) throw ExportCancelledException(orderIdx)
                            val toRead = minOf(remainingBytes, readBuf.size.toLong()).toInt() and 1.inv()
                            val n = raf.read(readBuf, 0, toRead)
                            if (n <= 0 || (n and 1) != 0) {
                                throw IOException("Premature EOF reading chapter ${item.spec.chapterIndex}")
                            }
                            if (srcRate == targetSampleRate) {
                                feedPcmBytes(readBuf, n, orderIdx)
                            } else {
                                val resampled = resampleMonoPcm16(readBuf, n, srcRate, targetSampleRate)
                                feedPcmBytes(resampled, resampled.size, orderIdx)
                            }
                            remainingBytes -= n
                        }
                    }

                    val endSample = totalSamplesFed
                    val startMs = startSample * 1000L / targetSampleRate
                    val endMs = endSample * 1000L / targetSampleRate
                    boundaries.add(
                        ExportedChapterBoundary(
                            orderIndex = orderIdx,
                            chapterIndex = item.spec.chapterIndex,
                            title = item.spec.title,
                            startMs = startMs,
                            endMs = endMs,
                            durationMs = (endMs - startMs).coerceAtLeast(0L),
                            sampleCount = endSample - startSample,
                            sampleRate = targetSampleRate,
                        )
                    )
                    onChapterProgress(orderIdx + 1, item.spec.title)
                }

                // Signal end of stream and drain remaining AAC frames.
                var eosQueued = false
                while (!eosQueued) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val ptsUs = totalSamplesFed * 1_000_000L / targetSampleRate
                        codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosQueued = true
                    } else {
                        drainEncoder(endOfStream = false)
                    }
                }
                drainEncoder(endOfStream = true)

                return EncodedAudioResult(
                    sampleRate = targetSampleRate,
                    totalSamples = totalSamplesFed,
                    boundaries = boundaries,
                )
            } finally {
                if (codecStarted) runCatching { codec.stop() }
                runCatching { codec.release() }
                if (muxerStarted && wroteAnySamples) runCatching { muxer.stop() }
                runCatching { muxer.release() }
            }
        }

        private fun selectTargetSampleRate(rates: List<Int>): Int {
            val supportedAacRates = intArrayOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
            val maxRate = rates.maxOrNull() ?: 24000
            return supportedAacRates.minByOrNull { kotlin.math.abs(it - maxRate) } ?: 24000
        }

        private fun resampleMonoPcm16(srcBytes: ByteArray, byteCount: Int, srcRate: Int, dstRate: Int): ByteArray {
            val srcSamples = byteCount / 2
            if (srcSamples == 0) return ByteArray(0)
            val dstSamples = ((srcSamples.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
            val srcBb = ByteBuffer.wrap(srcBytes, 0, byteCount).order(ByteOrder.LITTLE_ENDIAN)
            val dst = ByteArray(dstSamples * 2)
            val dstBb = ByteBuffer.wrap(dst).order(ByteOrder.LITTLE_ENDIAN)
            val ratio = srcRate.toDouble() / dstRate.toDouble()
            for (i in 0 until dstSamples) {
                val pos = i * ratio
                val idx0 = pos.toInt().coerceIn(0, srcSamples - 1)
                val idx1 = (idx0 + 1).coerceAtMost(srcSamples - 1)
                val frac = pos - idx0
                val s0 = srcBb.getShort(idx0 * 2).toInt()
                val s1 = srcBb.getShort(idx1 * 2).toInt()
                val sample = (s0 + (s1 - s0) * frac).toInt().coerceIn(-32768, 32767)
                dstBb.putShort(i * 2, sample.toShort())
            }
            return dst
        }
    }
}
