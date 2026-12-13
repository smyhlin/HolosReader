package com.holos.reader.tts

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Strict, shared offline WAV + `.idx` + `.ready` cache publisher and validator (#20).
 * Both [TtsPlaybackController] and [com.holos.reader.ui.AudioSheetController] rely on
 * [validate] so incomplete, truncated, malformed, or partially published caches never show
 * "Ready" and never silently skip paragraphs.
 */
object OfflineAudioCache {

    data class BlockEntry(
        val blockIndex: Int,
        val startSample: Long,
        val speechSamples: Long,
    )

    data class ValidatedChapter(
        val wavFile: File,
        val sampleRate: Int,
        val totalSamples: Long,
        val entries: List<BlockEntry>,
        val contentDigest: String? = null,
        val baseRecipeHex: String? = null,
    )

    fun indexFileFor(wavFile: File): File = File(wavFile.path + ".idx")
    fun readyFileFor(wavFile: File): File = File(wavFile.path + ".ready")
    fun timingSidecarFileFor(wavFile: File): File = OfflineTimingSidecar.sidecarFileFor(wavFile)

    /**
     * Atomically commits a rendered generation: stages `.idx.part` and `.ready.part`, backs up any
     * existing valid generation, promotes `.wav.part`, `.idx.part`, and `.ready.part` (manifest LAST),
     * and rolls back to the prior generation on any failure so a previously valid local chapter
     * remains playable.
     */
    fun publishAtomically(
        tmpWav: File,
        entries: List<BlockEntry>,
        sampleRate: Int,
        dataBytes: Long,
        targetWav: File,
        contentDigest: String? = null,
        baseRecipeHex: String? = null,
        publishEligibility: () -> Boolean = { true },
    ): Boolean = publishAtomicallyInternal(
        tmpWav = tmpWav,
        entries = entries,
        sampleRate = sampleRate,
        dataBytes = dataBytes,
        targetWav = targetWav,
        contentDigest = contentDigest,
        baseRecipeHex = baseRecipeHex,
        publishEligibility = publishEligibility,
    )

    internal fun publishAtomicallyInternal(
        tmpWav: File,
        entries: List<BlockEntry>,
        sampleRate: Int,
        dataBytes: Long,
        targetWav: File,
        contentDigest: String? = null,
        baseRecipeHex: String? = null,
        publishEligibility: () -> Boolean = { true },
        writeTextFile: (File, String) -> Unit = { f, text -> f.writeText(text, Charsets.UTF_8) },
        moveFile: (File, File) -> Boolean = { src, dst -> src.renameTo(dst) },
    ): Boolean {
        val targetIdx = indexFileFor(targetWav)
        val targetReady = readyFileFor(targetWav)
        val tmpIdx = File(targetWav.path + ".idx.part")
        val tmpReady = File(targetWav.path + ".ready.part")

        fun cleanupTemps() {
            tmpWav.delete()
            tmpIdx.delete()
            tmpReady.delete()
        }

        if (!publishEligibility()) {
            cleanupTemps()
            return false
        }

        try {
            val sb = StringBuilder(entries.size * 24)
            for (e in entries) {
                sb.append(e.blockIndex).append('\t')
                    .append(e.startSample).append('\t')
                    .append(e.speechSamples).append('\n')
            }
            writeTextFile(tmpIdx, sb.toString())

            val manifest = buildString {
                append("version=2\n")
                append("sampleRate=").append(sampleRate).append('\n')
                append("dataBytes=").append(dataBytes).append('\n')
                append("blockCount=").append(entries.size).append('\n')
                if (!contentDigest.isNullOrBlank()) {
                    append("contentDigest=").append(contentDigest).append('\n')
                }
                if (!baseRecipeHex.isNullOrBlank()) {
                    append("baseRecipeHex=").append(baseRecipeHex.lowercase()).append('\n')
                }
            }
            writeTextFile(tmpReady, manifest)
        } catch (t: Throwable) {
            cleanupTemps()
            throw t
        }

        if (!publishEligibility()) {
            cleanupTemps()
            return false
        }

        val bakReady = File(targetWav.path + ".ready.bak")
        val bakWav = File(targetWav.path + ".bak")
        val bakIdx = File(targetWav.path + ".idx.bak")
        bakReady.delete()
        bakWav.delete()
        bakIdx.delete()

        var backedUpReady = false
        var backedUpWav = false
        var backedUpIdx = false
        var promotedWav = false
        var promotedIdx = false
        var promotedReady = false

        fun rollback() {
            if (promotedReady) targetReady.delete()
            if (promotedIdx) targetIdx.delete()
            if (promotedWav) targetWav.delete()
            if (backedUpWav && bakWav.exists()) bakWav.renameTo(targetWav)
            if (backedUpIdx && bakIdx.exists()) bakIdx.renameTo(targetIdx)
            if (backedUpReady && bakReady.exists()) bakReady.renameTo(targetReady)
            cleanupTemps()
        }

        // Move prior ready marker aside first so readers never observe a half-swapped generation.
        if (targetReady.exists()) {
            if (!moveFile(targetReady, bakReady)) {
                cleanupTemps()
                throw IllegalStateException("Atomic offline WAV/index/manifest publish failed")
            }
            backedUpReady = true
        }
        if (targetWav.exists()) {
            if (!moveFile(targetWav, bakWav)) {
                rollback()
                throw IllegalStateException("Atomic offline WAV/index/manifest publish failed")
            }
            backedUpWav = true
        }
        if (targetIdx.exists()) {
            if (!moveFile(targetIdx, bakIdx)) {
                rollback()
                throw IllegalStateException("Atomic offline WAV/index/manifest publish failed")
            }
            backedUpIdx = true
        }

        promotedWav = moveFile(tmpWav, targetWav)
        promotedIdx = promotedWav && moveFile(tmpIdx, targetIdx)
        promotedReady = promotedIdx && moveFile(tmpReady, targetReady)
        if (!promotedReady) {
            rollback()
            throw IllegalStateException("Atomic offline WAV/index/manifest publish failed")
        }

        bakReady.delete()
        bakWav.delete()
        bakIdx.delete()
        return true
    }

    /**
     * Strictly validates WAV RIFF/PCM16 header, data byte length, `.idx` syntax/ordering/bounds,
     * `.ready` manifest match, optional expected speakable block coverage, and optional chapter
     * content digest (#643).
     * Returns `null` on ANY inconsistency (never silently drops malformed rows).
     */
    fun validate(
        wavFile: File,
        expectedSpeakableBlockIds: List<Int>? = null,
        expectedContentDigest: String? = null,
    ): ValidatedChapter? {
        val idxFile = indexFileFor(wavFile)
        val readyFile = readyFileFor(wavFile)
        if (!wavFile.isFile || !idxFile.isFile || !readyFile.isFile) return null
        val fileLen = wavFile.length()
        if (fileLen <= 44L) return null

        val manifest = parseManifest(readyFile) ?: return null
        if (!expectedContentDigest.isNullOrBlank() && manifest.contentDigest != expectedContentDigest) {
            return null
        }
        val header = parseWavHeader(wavFile, fileLen) ?: return null
        if (header.sampleRate != manifest.sampleRate || header.dataBytes != manifest.dataBytes) return null

        val totalSamples = header.dataBytes / 2L
        if (totalSamples <= 0L) return null

        val entries = parseStrictIndex(idxFile, totalSamples) ?: return null
        if (entries.isEmpty() || entries.size != manifest.blockCount) return null

        if (expectedSpeakableBlockIds != null) {
            if (expectedSpeakableBlockIds.isEmpty()) return null
            if (entries.size != expectedSpeakableBlockIds.size) return null
            for (i in entries.indices) {
                if (entries[i].blockIndex != expectedSpeakableBlockIds[i]) return null
            }
        }

        return ValidatedChapter(
            wavFile = wavFile,
            sampleRate = header.sampleRate,
            totalSamples = totalSamples,
            entries = entries,
            contentDigest = manifest.contentDigest,
            baseRecipeHex = manifest.baseRecipeHex,
        )
    }

    private data class WavHeader(val sampleRate: Int, val dataBytes: Long)
    private data class ReadyManifest(
        val sampleRate: Int,
        val dataBytes: Long,
        val blockCount: Int,
        val contentDigest: String? = null,
        val baseRecipeHex: String? = null,
    )

    private fun parseManifest(file: File): ReadyManifest? {
        return try {
            val map = HashMap<String, String>()
            for (line in file.readLines(Charsets.UTF_8)) {
                val eq = line.indexOf('=')
                if (eq > 0) map[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
            if (map["version"] != "2") return null
            val sr = map["sampleRate"]?.toIntOrNull() ?: return null
            val db = map["dataBytes"]?.toLongOrNull() ?: return null
            val bc = map["blockCount"]?.toIntOrNull() ?: return null
            if (sr !in 8000..96000 || db <= 0L || bc <= 0) return null
            ReadyManifest(
                sampleRate = sr,
                dataBytes = db,
                blockCount = bc,
                contentDigest = map["contentDigest"]?.takeIf { it.isNotBlank() },
                baseRecipeHex = map["baseRecipeHex"]?.takeIf { it.isNotBlank() },
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun parseWavHeader(wavFile: File, fileLen: Long): WavHeader? {
        return try {
            RandomAccessFile(wavFile, "r").use { raf ->
                val hdr = ByteArray(44)
                if (raf.read(hdr) != 44) return null
                if (String(hdr, 0, 4, Charsets.US_ASCII) != "RIFF") return null
                if (String(hdr, 8, 4, Charsets.US_ASCII) != "WAVE") return null
                if (String(hdr, 12, 4, Charsets.US_ASCII) != "fmt ") return null
                if (String(hdr, 36, 4, Charsets.US_ASCII) != "data") return null
                val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                val audioFormat = bb.getShort(20).toInt() and 0xFFFF
                val channels = bb.getShort(22).toInt() and 0xFFFF
                val sampleRate = bb.getInt(24)
                val bitsPerSample = bb.getShort(34).toInt() and 0xFFFF
                val declaredDataBytes = bb.getInt(40).toLong() and 0xFFFFFFFFL
                val actualDataBytes = fileLen - 44L
                if (audioFormat != 1 || channels != 1 || bitsPerSample != 16) return null
                if (sampleRate !in 8000..96000) return null
                if (declaredDataBytes <= 0L || declaredDataBytes != actualDataBytes || (actualDataBytes and 1L) != 0L) {
                    return null
                }
                WavHeader(sampleRate, actualDataBytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseStrictIndex(idxFile: File, totalSamples: Long): List<BlockEntry>? {
        return try {
            val lines = idxFile.readLines(Charsets.UTF_8)
            val result = ArrayList<BlockEntry>(lines.size)
            var prevBlock = -1
            var prevEndSample = 0L
            for (raw in lines) {
                if (raw.isEmpty()) continue
                val parts = raw.split('\t')
                if (parts.size != 3) return null
                val b = parts[0].toIntOrNull() ?: return null
                val st = parts[1].toLongOrNull() ?: return null
                val sp = parts[2].toLongOrNull() ?: return null
                if (b < 0 || b <= prevBlock) return null
                if (st < prevEndSample || st < 0L || st >= totalSamples) return null
                if (sp <= 0L || sp > totalSamples - st) return null
                val endSample = st + sp
                result.add(BlockEntry(b, st, sp))
                prevBlock = b
                prevEndSample = endSample
            }
            result
        } catch (_: Exception) {
            null
        }
    }
}
