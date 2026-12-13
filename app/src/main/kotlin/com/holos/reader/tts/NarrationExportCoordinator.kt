package com.holos.reader.tts

import com.holos.reader.epub.ParsedChapter
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.remote.ReaderAdaptivePlan
import com.holos.reader.remote.ReaderContextualStressProfile
import com.holos.reader.remote.ReaderEmotionProfile
import com.holos.reader.remote.ReaderFlashSrProfile
import com.holos.reader.remote.ReaderSingleVoiceProfile
import com.holos.reader.remote.isPrivateServerVoice
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID

/**
 * Pure-Kotlin planning, remote metadata resolution, and pending-request persistence for M4B narration export.
 */
internal object NarrationExportCoordinator {

    const val REMOTE_ENGINE_MODE = "remote-server"
    const val REMOTE_MODEL_ID = "holos-server"
    const val PRIVATE_VOICE_LABEL = "private_voice"
    const val UNKNOWN_VOICE_LABEL = "unknown"

    fun sanitizePublicServerVoice(voiceId: String?): String {
        val trimmed = voiceId?.trim().orEmpty()
        if (trimmed.isEmpty()) return UNKNOWN_VOICE_LABEL
        if (isPrivateServerVoice(trimmed)) return PRIVATE_VOICE_LABEL
        return trimmed
    }

    /**
     * Builds a shareable [NarrationExporter.ExportProfile] strictly from the verified remote
     * narration selection — never copying local on-device voices/addons, server URLs, or private voice IDs.
     */
    fun resolveRemoteProfile(
        speechSpeed: Float,
        adaptivePlan: ReaderAdaptivePlan?,
        singleVoice: ReaderSingleVoiceProfile?,
        overviewVoiceName: String?,
        flashSr: ReaderFlashSrProfile?,
        emotion: ReaderEmotionProfile?,
        contextualStress: ReaderContextualStressProfile?,
    ): NarrationExporter.ExportProfile {
        val voices = LinkedHashMap<String, String>()
        if (adaptivePlan != null) {
            voices["narrator"] = sanitizePublicServerVoice(adaptivePlan.voiceIds.getOrNull(0))
            if (!adaptivePlan.isSingle) {
                adaptivePlan.voiceIds.getOrNull(1)?.takeIf { it.isNotBlank() }?.let {
                    voices["system"] = sanitizePublicServerVoice(it)
                }
                adaptivePlan.voiceIds.getOrNull(2)?.takeIf { it.isNotBlank() }?.let {
                    voices["dialogue"] = sanitizePublicServerVoice(it)
                }
            }
        } else if (singleVoice != null) {
            voices["narrator"] = sanitizePublicServerVoice(singleVoice.voiceId)
        } else if (!overviewVoiceName.isNullOrBlank()) {
            voices["narrator"] = sanitizePublicServerVoice(overviewVoiceName)
        } else {
            voices["narrator"] = UNKNOWN_VOICE_LABEL
        }

        val addons = ArrayList<String>()
        if (flashSr != null) addons.add("flashsr")
        if (emotion != null) addons.add("emotion")
        if (contextualStress != null) addons.add("contextual_stress")

        val recipeSummary = when {
            adaptivePlan != null -> {
                if (adaptivePlan.voiceIds.any(::isPrivateServerVoice)) "private-plan"
                else adaptivePlan.offlineRecipe
            }
            singleVoice != null -> {
                if (isPrivateServerVoice(singleVoice.voiceId)) "private-plan"
                else singleVoice.recipe
            }
            else -> UNKNOWN_VOICE_LABEL
        }

        return NarrationExporter.ExportProfile(
            engineMode = REMOTE_ENGINE_MODE,
            modelId = REMOTE_MODEL_ID,
            speechSpeed = speechSpeed,
            effectiveVoices = voices,
            addons = addons,
            recipeSummary = recipeSummary,
        )
    }

    enum class ChapterExportReadiness {
        READY,
        SILENT,
        MISSING_AUDIO,
        UNREADABLE,
    }

    data class ChapterExportAssessment(
        val chapterIndex: Int,
        val title: String,
        val readiness: ChapterExportReadiness,
        val spec: NarrationExporter.ExportChapterSpec?,
    )

    data class FullBookExportPlan(
        val totalSpineItems: Int,
        val assessments: List<ChapterExportAssessment>,
        val readySpecs: List<NarrationExporter.ExportChapterSpec>,
        val silentIndices: List<Int>,
        val missingAudioIndices: List<Int>,
        val unreadableIndices: List<Int>,
    ) {
        val speakableCount: Int get() = totalSpineItems - silentIndices.size
        val isAllSilent: Boolean
            get() = totalSpineItems > 0 && silentIndices.size == totalSpineItems && unreadableIndices.isEmpty()
        val exceedsChapterLimit: Boolean
            get() = readySpecs.size > Mp4M4bMetadata.MAX_CHPL_CHAPTERS
        val canExportFullBook: Boolean
            get() = readySpecs.isNotEmpty() &&
                missingAudioIndices.isEmpty() &&
                unreadableIndices.isEmpty() &&
                !exceedsChapterLimit
    }

    fun assessChapter(
        chapterIndex: Int,
        title: String,
        parsed: ParsedChapter?,
        parseFailed: Boolean,
        isRemote: Boolean,
        resolveWav: (List<ReaderBlock>) -> File,
    ): ChapterExportAssessment {
        if (parseFailed || parsed == null || parsed.missingResource) {
            return ChapterExportAssessment(
                chapterIndex = chapterIndex,
                title = title,
                readiness = ChapterExportReadiness.UNREADABLE,
                spec = null,
            )
        }
        val spokenIds = NarrationPlan.spokenBlockIds(parsed.blocks)
        if (spokenIds.isEmpty()) {
            return ChapterExportAssessment(
                chapterIndex = chapterIndex,
                title = title,
                readiness = ChapterExportReadiness.SILENT,
                spec = null,
            )
        }
        val wavFile = resolveWav(parsed.blocks)
        val expectedDigest = if (isRemote) {
            null
        } else {
            AudioCacheRecipe.chapterContentDigest(parsed.blocks).takeIf { it.isNotEmpty() }
        }
        val spec = NarrationExporter.ExportChapterSpec(
            chapterIndex = chapterIndex,
            title = title,
            wavFile = wavFile,
            expectedSpeakableBlockIds = spokenIds,
            expectedContentDigest = expectedDigest,
        )
        val valid = OfflineAudioCache.validate(
            spec.wavFile,
            spec.expectedSpeakableBlockIds,
            spec.expectedContentDigest,
        ) != null
        return ChapterExportAssessment(
            chapterIndex = chapterIndex,
            title = title,
            readiness = if (valid) ChapterExportReadiness.READY else ChapterExportReadiness.MISSING_AUDIO,
            spec = spec,
        )
    }

    /**
     * Evaluates full-book export readiness with a single ordered spine query ([spineHrefsProvider])
     * and preserves source chapter indices while filtering out confirmed silent covers/dividers.
     */
    fun planFullBook(
        totalChapters: Int,
        currentChapterIndex: Int,
        currentChapterBlocks: List<ReaderBlock>,
        spineHrefsProvider: () -> List<String>,
        chapterParser: (index: Int, href: String) -> ParsedChapter?,
        titleForChapter: (Int) -> String,
        isRemote: Boolean,
        resolveWav: (index: Int, blocks: List<ReaderBlock>) -> File,
    ): FullBookExportPlan {
        val spineHrefs = spineHrefsProvider()
        val assessments = ArrayList<ChapterExportAssessment>(totalChapters)
        val readySpecs = ArrayList<NarrationExporter.ExportChapterSpec>(totalChapters)
        val silentIndices = ArrayList<Int>()
        val missingAudioIndices = ArrayList<Int>()
        val unreadableIndices = ArrayList<Int>()

        for (idx in 0 until totalChapters) {
            var parseFailed = false
            val parsed = if (idx == currentChapterIndex) {
                ParsedChapter(
                    blocks = currentChapterBlocks,
                    anchorToBlock = emptyMap(),
                    missingResource = false,
                )
            } else {
                val href = spineHrefs.getOrNull(idx)
                if (href == null) {
                    parseFailed = true
                    null
                } else {
                    try {
                        chapterParser(idx, href)
                    } catch (_: Exception) {
                        parseFailed = true
                        null
                    }
                }
            }
            val assessment = assessChapter(
                chapterIndex = idx,
                title = titleForChapter(idx),
                parsed = parsed,
                parseFailed = parseFailed,
                isRemote = isRemote,
                resolveWav = { blocks -> resolveWav(idx, blocks) },
            )
            assessments.add(assessment)
            when (assessment.readiness) {
                ChapterExportReadiness.READY -> assessment.spec?.let(readySpecs::add)
                ChapterExportReadiness.SILENT -> silentIndices.add(idx)
                ChapterExportReadiness.MISSING_AUDIO -> missingAudioIndices.add(idx)
                ChapterExportReadiness.UNREADABLE -> unreadableIndices.add(idx)
            }
        }

        return FullBookExportPlan(
            totalSpineItems = totalChapters,
            assessments = assessments,
            readySpecs = readySpecs,
            silentIndices = silentIndices,
            missingAudioIndices = missingAudioIndices,
            unreadableIndices = unreadableIndices,
        )
    }

    /**
     * App-private durable store for a pending M4B export request across Activity recreation.
     * Each saved request is keyed by a small UUID string suitable for `Bundle` state and
     * consumed at most once.
     */
    class PendingExportStore(
        private val dir: File,
        private val maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
        private val clockMs: () -> Long = System::currentTimeMillis,
    ) {
        fun save(request: NarrationExporter.ExportRequest): String {
            if (!dir.exists()) dir.mkdirs()
            pruneExpired()
            val key = UUID.randomUUID().toString()
            val target = fileForKey(key) ?: error("Invalid generated key")
            val tmp = File(dir, "$key.tmp")
            DataOutputStream(BufferedOutputStream(tmp.outputStream())).use { out ->
                out.writeUTF(MAGIC_V1)
                out.writeUTF(request.bookId)
                out.writeUTF(request.bookTitle)
                out.writeUTF(request.bookAuthor)
                out.writeUTF(request.scope.name)
                out.writeInt(request.bitrateBps)

                out.writeUTF(request.profile.engineMode)
                out.writeUTF(request.profile.modelId)
                out.writeFloat(request.profile.speechSpeed)
                out.writeUTF(request.profile.recipeSummary)
                out.writeInt(request.profile.effectiveVoices.size)
                for ((role, voice) in request.profile.effectiveVoices) {
                    out.writeUTF(role)
                    out.writeUTF(voice)
                }
                out.writeInt(request.profile.addons.size)
                for (addon in request.profile.addons) {
                    out.writeUTF(addon)
                }

                out.writeInt(request.chapters.size)
                for (ch in request.chapters) {
                    out.writeInt(ch.chapterIndex)
                    out.writeUTF(ch.title)
                    out.writeUTF(ch.wavFile.absolutePath)
                    val ids = ch.expectedSpeakableBlockIds
                    if (ids == null) {
                        out.writeInt(-1)
                    } else {
                        out.writeInt(ids.size)
                        for (id in ids) out.writeInt(id)
                    }
                    val digest = ch.expectedContentDigest
                    if (digest == null) {
                        out.writeBoolean(false)
                    } else {
                        out.writeBoolean(true)
                        out.writeUTF(digest)
                    }
                }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            return key
        }

        fun consume(key: String?): NarrationExporter.ExportRequest? {
            val file = fileForKey(key) ?: return null
            if (!file.exists() || !file.isFile) return null
            return try {
                if (clockMs() - file.lastModified() > maxAgeMs) return null
                DataInputStream(BufferedInputStream(file.inputStream())).use { inp ->
                    if (inp.readUTF() != MAGIC_V1) return null
                    val bookId = inp.readUTF()
                    val bookTitle = inp.readUTF()
                    val bookAuthor = inp.readUTF()
                    val scope = NarrationExporter.ExportScope.valueOf(inp.readUTF())
                    val bitrateBps = inp.readInt()

                    val engineMode = inp.readUTF()
                    val modelId = inp.readUTF()
                    val speechSpeed = inp.readFloat()
                    val recipeSummary = inp.readUTF()
                    val voiceCount = inp.readInt().coerceIn(0, 64)
                    val voices = LinkedHashMap<String, String>(voiceCount)
                    repeat(voiceCount) {
                        val role = inp.readUTF()
                        val voice = inp.readUTF()
                        voices[role] = voice
                    }
                    val addonCount = inp.readInt().coerceIn(0, 64)
                    val addons = ArrayList<String>(addonCount)
                    repeat(addonCount) {
                        addons.add(inp.readUTF())
                    }
                    val profile = NarrationExporter.ExportProfile(
                        engineMode = engineMode,
                        modelId = modelId,
                        speechSpeed = speechSpeed,
                        effectiveVoices = voices,
                        addons = addons,
                        recipeSummary = recipeSummary,
                    )

                    val chapterCount = inp.readInt().coerceIn(0, 100_000)
                    val chapters = ArrayList<NarrationExporter.ExportChapterSpec>(chapterCount)
                    repeat(chapterCount) {
                        val chIdx = inp.readInt()
                        val chTitle = inp.readUTF()
                        val wavPath = inp.readUTF()
                        val idCount = inp.readInt()
                        val ids = if (idCount < 0) null else List(idCount.coerceAtMost(1_000_000)) { inp.readInt() }
                        val hasDigest = inp.readBoolean()
                        val digest = if (hasDigest) inp.readUTF() else null
                        chapters.add(
                            NarrationExporter.ExportChapterSpec(
                                chapterIndex = chIdx,
                                title = chTitle,
                                wavFile = File(wavPath),
                                expectedSpeakableBlockIds = ids,
                                expectedContentDigest = digest,
                            ),
                        )
                    }
                    NarrationExporter.ExportRequest(
                        bookId = bookId,
                        bookTitle = bookTitle,
                        bookAuthor = bookAuthor,
                        scope = scope,
                        chapters = chapters,
                        profile = profile,
                        bitrateBps = bitrateBps,
                    )
                }
            } catch (_: Exception) {
                null
            } finally {
                file.delete()
            }
        }

        fun discard(key: String?) {
            fileForKey(key)?.delete()
        }

        private fun fileForKey(key: String?): File? {
            if (key.isNullOrBlank()) return null
            if (!key.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }) return null
            return File(dir, "$key.bin")
        }

        private fun pruneExpired() {
            val cutoff = clockMs() - maxAgeMs
            dir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.endsWith(".bin") || f.name.endsWith(".tmp")) && f.lastModified() < cutoff) {
                    f.delete()
                }
            }
        }

        companion object {
            private const val MAGIC_V1 = "HNEX0001"
            private const val DEFAULT_MAX_AGE_MS = 24L * 60L * 60L * 1000L
        }
    }
}
