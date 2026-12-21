package com.holos.reader.tts

import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Per-book offline audio storage inventory and safe, generation-aware cache pruning (#53).
 * Groups `.wav`, `.idx`, `.ready`, and `.part` sidecars into logical chapter generations,
 * distinguishes valid current renders from stale/malformed caches, and skips files actively
 * in use by playback or offline rendering.
 */
object OfflineStorageManager {

    private val CACHE_FILE_RE = Regex("""^(.+)_ch(\d+)_([0-9a-fA-F]+)\.wav(?:\.(?:idx|ready|part|idx\.part|ready\.part|timing\.v1\.json|timing\.v1\.json\.part))?$""")
    private val REMOTE_STAGING_DIR_PREFIXES = listOf(".reader-audio-", ".reader-emotion-")

    private val lock = Any()
    private val storageMutationGen = AtomicLong(0L)

    fun mutationGeneration(): Long = storageMutationGen.get()
    private val readers = HashMap<String, Int>()
    private val writers = HashSet<String>()
    private val activeStagingDirs = HashSet<String>()

    /**
     * Valid server-saved generations (ReaderChapterCache 80-hex and ReaderEmotionCache 72-hex)
     * carry server-side recipe/generation digests distinct from the local on-device recipe hash (#401).
     */
    internal fun isServerSavedGeneration(recipeHex: String): Boolean = recipeHex.length >= 72

    fun acquireStagingDir(dir: File): Lease = synchronized(lock) {
        val path = dir.absolutePath
        activeStagingDirs.add(path)
        Lease { synchronized(lock) { activeStagingDirs.remove(path) } }
    }

    /**
     * R407: Atomically creates a staging directory and registers its active lease under [lock]
     * so concurrent `pruneStale` / `reclaimAbandonedStaging` calls can never delete an in-flight
     * Save Audio or Emotion Save staging directory.
     */
    fun createAndAcquireStagingDir(parent: File, prefix: String): Pair<File, Lease> = synchronized(lock) {
        parent.mkdirs()
        val dir = java.nio.file.Files.createTempDirectory(parent.toPath(), prefix).toFile()
        val path = dir.absolutePath
        activeStagingDirs.add(path)
        dir to Lease { synchronized(lock) { activeStagingDirs.remove(path) } }
    }

    /**
     * Reclaims abandoned `.reader-audio-*` and `.reader-emotion-*` staging directories left behind
     * by killed remote Save Audio launchers, without touching active writers or published generations (#391).
     */
    fun reclaimAbandonedStaging(
        directories: List<File>,
        protectedDirPaths: Set<String> = emptySet(),
    ): DeletionResult {
        var freed = 0L
        var deleted = 0
        var skipped = 0
        var failed = 0
        for (parent in directories) {
            val entries = parent.listFiles() ?: continue
            for (child in entries) {
                if (!child.isDirectory) continue
                if (REMOTE_STAGING_DIR_PREFIXES.none { child.name.startsWith(it) }) continue
                val path = child.absolutePath
                val isActive = synchronized(lock) { path in activeStagingDirs || path in protectedDirPaths }
                if (isActive) {
                    skipped++
                    continue
                }
                val bytes = dirSizeBytes(child)
                if (child.deleteRecursively()) {
                    freed += bytes
                    deleted++
                } else {
                    failed++
                }
            }
        }
        if (deleted > 0) {
            storageMutationGen.incrementAndGet()
        }
        return DeletionResult(freed, deleted, skipped, failed)
    }

    private fun dirSizeBytes(dir: File): Long {
        var total = 0L
        dir.walkTopDown().forEach { f -> if (f.isFile) total += f.length() }
        return total
    }

    class Lease internal constructor(private val release: () -> Unit) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) release()
        }
    }

    fun acquireRead(wavFile: File): Lease? = synchronized(lock) {
        val path = wavFile.absolutePath
        if (path in writers) return@synchronized null
        readers[path] = (readers[path] ?: 0) + 1
        Lease {
            synchronized(lock) {
                val count = readers.getValue(path)
                if (count == 1) readers.remove(path) else readers[path] = count - 1
            }
        }
    }

    fun acquireWrite(wavFile: File): Lease? = synchronized(lock) {
        val path = wavFile.absolutePath
        if (path in readers || !writers.add(path)) return@synchronized null
        Lease { synchronized(lock) { writers.remove(path) } }
    }

    data class GenerationGroup(
        val bookId: String,
        val chapterIndex: Int,
        val recipeHex: String,
        val wavFile: File,
        val files: List<File>,
        val totalBytes: Long,
        val isValid: Boolean,
        val isCurrentRecipe: Boolean,
        val lastModified: Long,
    )

    data class BookStorageSummary(
        val bookId: String,
        val totalBytes: Long,
        val validChapterCount: Int,
        val validBytes: Long,
        val staleBytes: Long,
        val generations: List<GenerationGroup>,
    )

    data class DeletionResult(
        val freedBytes: Long,
        val deletedFiles: Int,
        val skippedActiveFiles: Int,
        val failedFiles: Int,
    )

    internal data class ServerEquivalenceKey(
        val bookId: String,
        val chapterIndex: Int,
        val prefixHex: String,
        val offlineVoice: String,
        val offlineRecipe: String,
        val offlineSampleRate: String,
        val sampleRate: Int,
        val totalSamples: Long,
        val entriesDigest: String,
    )

    internal fun readReadyProfileTriple(readyFile: File): Triple<String, String, String> = runCatching {
        val map = HashMap<String, String>()
        for (line in readyFile.readLines(Charsets.UTF_8)) {
            val eq = line.indexOf('=')
            if (eq > 0) map[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
        }
        Triple(
            map["offlineVoice"]?.trim().orEmpty(),
            map["offlineRecipe"]?.trim().orEmpty(),
            map["offlineSampleRate"]?.trim().orEmpty(),
        )
    }.getOrDefault(Triple("", "", ""))

    private fun serverEquivalenceKey(
        group: GenerationGroup,
        validated: OfflineAudioCache.ValidatedChapter,
    ): ServerEquivalenceKey? {
        if (group.recipeHex.length != 80 && group.recipeHex.length != 72) return null
        val (voice, recipe, rate) = readReadyProfileTriple(OfflineAudioCache.readyFileFor(group.wavFile))
        val entriesDigest = validated.entries.joinToString(";") { "${it.blockIndex}:${it.startSample}:${it.speechSamples}" }
        return ServerEquivalenceKey(
            bookId = group.bookId,
            chapterIndex = group.chapterIndex,
            prefixHex = group.recipeHex.substring(0, 40),
            offlineVoice = voice,
            offlineRecipe = recipe,
            offlineSampleRate = rate,
            sampleRate = validated.sampleRate,
            totalSamples = validated.totalSamples,
            entriesDigest = entriesDigest,
        )
    }

    private fun findSupersededServerDuplicates(
        groups: List<GenerationGroup>,
        validatedByWav: Map<String, OfflineAudioCache.ValidatedChapter>,
    ): Set<String> {
        val byKey = LinkedHashMap<ServerEquivalenceKey, MutableList<GenerationGroup>>()
        for (g in groups) {
            if (!g.isValid || !g.isCurrentRecipe) continue
            val validated = validatedByWav[g.wavFile.absolutePath] ?: continue
            val key = serverEquivalenceKey(g, validated) ?: continue
            byKey.getOrPut(key) { ArrayList(2) }.add(g)
        }
        val superseded = HashSet<String>()
        for (candidates in byKey.values) {
            if (candidates.size < 2) continue
            val ordered = candidates.sortedWith(
                compareByDescending<GenerationGroup> { it.lastModified }
                    .thenByDescending { it.wavFile.name },
            )
            var hasSidecarWinner = OfflineAudioCache.timingSidecarFileFor(ordered.first().wavFile).isFile
            for (older in ordered.drop(1)) {
                val olderHasSidecar = OfflineAudioCache.timingSidecarFileFor(older.wavFile).isFile
                if (!olderHasSidecar || hasSidecarWinner) {
                    superseded.add(older.wavFile.absolutePath)
                } else {
                    hasSidecarWinner = true
                }
            }
        }
        return superseded
    }

    /**
     * Retires older equivalent server-saved generations sharing the same [prefix], recorded single-voice
     * profile triple, validated sample layout, and sidecar coverage after a new generation commits (#788).
     * Active leased copies are skipped cleanly and remain reclaimable by [pruneStale] once released.
     */
    internal fun retireEquivalentServerDuplicates(
        publishedWav: File,
        prefix: String,
        expectedProfile: Triple<String, String, String>,
        validated: OfflineAudioCache.ValidatedChapter,
        ids: List<Int>,
    ): DeletionResult {
        val parent = publishedWav.parentFile ?: return DeletionResult(0L, 0, 0, 0)
        val newHasSidecar = OfflineAudioCache.timingSidecarFileFor(publishedWav).isFile
        val expectedEntriesDigest = validated.entries.joinToString(";") { "${it.blockIndex}:${it.startSample}:${it.speechSamples}" }
        val siblings = parent.listFiles().orEmpty().filter { f ->
            f.isFile &&
                f.name.length == prefix.length + 40 + ".wav.ready".length &&
                f.name.startsWith(prefix) &&
                f.name.endsWith(".wav.ready") &&
                f.name.substring(prefix.length, prefix.length + 40).all { it in "0123456789abcdefABCDEF" }
        }
        var freed = 0L
        var deleted = 0
        var skipped = 0
        var failed = 0
        for (marker in siblings) {
            val oldWav = File(parent, marker.name.removeSuffix(".ready"))
            if (oldWav.absolutePath == publishedWav.absolutePath) continue
            val lease = acquireWrite(oldWav)
            if (lease == null) {
                skipped += listOfNotNull(
                    oldWav.takeIf { it.isFile },
                    OfflineAudioCache.indexFileFor(oldWav).takeIf { it.isFile },
                    marker.takeIf { it.isFile },
                    OfflineAudioCache.timingSidecarFileFor(oldWav).takeIf { it.isFile },
                ).size
                continue
            }
            lease.use {
                val oldValidated = OfflineAudioCache.validate(oldWav, ids) ?: return@use
                if (readReadyProfileTriple(marker) != expectedProfile) return@use
                if (oldValidated.sampleRate != validated.sampleRate ||
                    oldValidated.totalSamples != validated.totalSamples
                ) return@use
                val oldEntriesDigest = oldValidated.entries.joinToString(";") { "${it.blockIndex}:${it.startSample}:${it.speechSamples}" }
                if (oldEntriesDigest != expectedEntriesDigest) return@use
                val oldSidecar = OfflineAudioCache.timingSidecarFileFor(oldWav)
                if (oldSidecar.isFile && !newHasSidecar) return@use
                val files = listOfNotNull(
                    oldWav.takeIf { it.isFile },
                    OfflineAudioCache.indexFileFor(oldWav).takeIf { it.isFile },
                    marker.takeIf { it.isFile },
                    oldSidecar.takeIf { it.isFile },
                )
                for (f in files) {
                    val len = f.length()
                    if (f.delete()) {
                        freed += len
                        deleted++
                    } else {
                        failed++
                    }
                }
            }
        }
        return DeletionResult(freed, deleted, skipped, failed)
    }

    internal fun isCurrentGeneration(
        recipeHex: String,
        validated: OfflineAudioCache.ValidatedChapter?,
        currentRecipeHex: String?,
        currentRecipe: AudioCacheRecipe? = null,
    ): Boolean {
        val baseHex = currentRecipeHex ?: currentRecipe?.cacheKeyHex()
        if (baseHex == null) return true
        if (recipeHex.equals(baseHex, ignoreCase = true)) return true
        if (validated != null && isServerSavedGeneration(recipeHex)) return true
        if (validated != null) {
            val manifestBase = validated.baseRecipeHex
            if (!manifestBase.isNullOrBlank()) {
                return manifestBase.equals(baseHex, ignoreCase = true)
            }
            val contentDigest = validated.contentDigest
            if (!contentDigest.isNullOrBlank() && currentRecipe != null) {
                val expectedChapterHex = currentRecipe.copy(chapterContentDigest = contentDigest).cacheKeyHex()
                if (recipeHex.equals(expectedChapterHex, ignoreCase = true)) return true
            }
        }
        return false
    }

    fun scan(
        directories: List<File>,
        currentRecipeHex: String? = null,
        currentRecipe: AudioCacheRecipe? = null,
    ): List<BookStorageSummary> {
        val grouped = LinkedHashMap<String, MutableList<File>>()
        val orphans = ArrayList<File>()

        for (dir in directories) {
            val list = dir.listFiles() ?: continue
            for (f in list) {
                if (!f.isFile) continue
                val m = CACHE_FILE_RE.matchEntire(f.name)
                if (m != null) {
                    val baseWavPath = File(dir, "${m.groupValues[1]}_ch${m.groupValues[2]}_${m.groupValues[3]}.wav").absolutePath
                    grouped.getOrPut(baseWavPath) { ArrayList(4) }.add(f)
                } else {
                    orphans.add(f)
                }
            }
        }

        val byBook = LinkedHashMap<String, MutableList<GenerationGroup>>()
        val validatedByWav = HashMap<String, OfflineAudioCache.ValidatedChapter>()
        for ((wavPath, files) in grouped) {
            val wavFile = File(wavPath)
            val m = CACHE_FILE_RE.matchEntire(wavFile.name) ?: continue
            val bookId = m.groupValues[1]
            val chIdx = m.groupValues[2].toIntOrNull() ?: -1
            val recipeHex = m.groupValues[3].lowercase()
            val validated = OfflineAudioCache.validate(wavFile)
            if (validated != null) validatedByWav[wavFile.absolutePath] = validated
            val valid = validated != null
            val isCurrent = isCurrentGeneration(recipeHex, validated, currentRecipeHex, currentRecipe)
            val bytes = files.sumOf { it.length() }
            val mtime = files.maxOfOrNull { it.lastModified() } ?: 0L
            byBook.getOrPut(bookId) { ArrayList() }.add(
                GenerationGroup(
                    bookId = bookId,
                    chapterIndex = chIdx,
                    recipeHex = recipeHex,
                    wavFile = wavFile,
                    files = files,
                    totalBytes = bytes,
                    isValid = valid,
                    isCurrentRecipe = isCurrent,
                    lastModified = mtime,
                )
            )
        }

        val supersededPaths = findSupersededServerDuplicates(byBook.values.flatten(), validatedByWav)
        if (supersededPaths.isNotEmpty()) {
            for (list in byBook.values) {
                for (i in list.indices) {
                    if (list[i].wavFile.absolutePath in supersededPaths) {
                        list[i] = list[i].copy(isCurrentRecipe = false)
                    }
                }
            }
        }

        if (orphans.isNotEmpty()) {
            val bytes = orphans.sumOf { it.length() }
            val mtime = orphans.maxOfOrNull { it.lastModified() } ?: 0L
            byBook.getOrPut("__orphan__") { ArrayList() }.add(
                GenerationGroup(
                    bookId = "__orphan__",
                    chapterIndex = -1,
                    recipeHex = "",
                    wavFile = orphans.first(),
                    files = orphans,
                    totalBytes = bytes,
                    isValid = false,
                    isCurrentRecipe = false,
                    lastModified = mtime,
                )
            )
        }

        return byBook.map { (bookId, gens) ->
            var validBytes = 0L
            var staleBytes = 0L
            val validChapters = HashSet<Int>()
            for (g in gens) {
                if (g.isValid && g.isCurrentRecipe) {
                    validBytes += g.totalBytes
                    if (g.chapterIndex >= 0) validChapters.add(g.chapterIndex)
                } else {
                    staleBytes += g.totalBytes
                }
            }
            BookStorageSummary(
                bookId = bookId,
                totalBytes = validBytes + staleBytes,
                validChapterCount = validChapters.size,
                validBytes = validBytes,
                staleBytes = staleBytes,
                generations = gens.sortedBy { it.chapterIndex },
            )
        }.sortedByDescending { it.totalBytes }
    }

    fun deleteBook(
        directories: List<File>,
        bookId: String,
        protectedWavPaths: Set<String> = emptySet(),
        deleter: (File) -> Boolean = { it.delete() },
    ): DeletionResult {
        val summary = scan(directories).firstOrNull { it.bookId == bookId }
            ?: return DeletionResult(0L, 0, 0, 0)
        return deleteGenerations(summary.generations, protectedWavPaths, deleter)
    }

    /**
     * Prunes stale/invalid generations (never touching valid current-recipe chapters).
     * If [maxStaleBytes] > 0, prunes oldest stale generations until stale bytes <= [maxStaleBytes].
     */
    fun pruneStale(
        directories: List<File>,
        currentRecipeHex: String? = null,
        maxStaleBytes: Long = 0L,
        protectedWavPaths: Set<String> = emptySet(),
        deleter: (File) -> Boolean = { it.delete() },
        currentRecipe: AudioCacheRecipe? = null,
    ): DeletionResult {
        val allStale = scan(directories, currentRecipeHex, currentRecipe)
            .flatMap { it.generations }
            .filter { !it.isValid || !it.isCurrentRecipe }
            .sortedBy { it.lastModified }

        val stagingCleanup = reclaimAbandonedStaging(directories)
        if (maxStaleBytes <= 0L) {
            val genRes = deleteGenerations(
                allStale, protectedWavPaths, deleter,
                preserveNewlyValid = true,
                currentRecipeHex = currentRecipeHex,
                currentRecipe = currentRecipe,
            )
            return DeletionResult(
                freedBytes = genRes.freedBytes + stagingCleanup.freedBytes,
                deletedFiles = genRes.deletedFiles + stagingCleanup.deletedFiles,
                skippedActiveFiles = genRes.skippedActiveFiles + stagingCleanup.skippedActiveFiles,
                failedFiles = genRes.failedFiles + stagingCleanup.failedFiles,
            )
        }

        var remainingStale = allStale.sumOf { it.totalBytes }
        val toDelete = ArrayList<GenerationGroup>()
        for (g in allStale) {
            if (remainingStale <= maxStaleBytes) break
            toDelete.add(g)
            remainingStale -= g.totalBytes
        }
        val genRes = deleteGenerations(
            toDelete, protectedWavPaths, deleter,
            preserveNewlyValid = true,
            currentRecipeHex = currentRecipeHex,
            currentRecipe = currentRecipe,
        )
        return DeletionResult(
            freedBytes = genRes.freedBytes + stagingCleanup.freedBytes,
            deletedFiles = genRes.deletedFiles + stagingCleanup.deletedFiles,
            skippedActiveFiles = genRes.skippedActiveFiles + stagingCleanup.skippedActiveFiles,
            failedFiles = genRes.failedFiles + stagingCleanup.failedFiles,
        )
    }

    fun clearAll(
        directories: List<File>,
        protectedWavPaths: Set<String> = emptySet(),
        deleter: (File) -> Boolean = { it.delete() },
    ): DeletionResult {
        val allGens = scan(directories).flatMap { it.generations }
        return deleteGenerations(allGens, protectedWavPaths, deleter)
    }

    private fun deleteGenerations(
        generations: List<GenerationGroup>,
        protectedWavPaths: Set<String>,
        deleter: (File) -> Boolean,
        preserveNewlyValid: Boolean = false,
        currentRecipeHex: String? = null,
        currentRecipe: AudioCacheRecipe? = null,
    ): DeletionResult {
        var freed = 0L
        var deleted = 0
        var skipped = 0
        var failed = 0
        for (g in generations) {
            synchronized(lock) {
                val path = g.wavFile.absolutePath
                if (path in readers || path in writers || path in protectedWavPaths) {
                    skipped += g.files.size
                    return@synchronized
                }
                if (preserveNewlyValid) {
                    val fresh = OfflineAudioCache.validate(g.wavFile)
                    if (fresh != null) {
                        val stillCurrent = if (isServerSavedGeneration(g.recipeHex)) {
                            val parent = g.wavFile.parentFile
                            if (parent != null) {
                                scan(listOf(parent), currentRecipeHex, currentRecipe)
                                    .flatMap { it.generations }
                                    .firstOrNull { it.wavFile.absolutePath == g.wavFile.absolutePath }
                                    ?.isCurrentRecipe == true
                            } else {
                                g.isCurrentRecipe
                            }
                        } else {
                            g.isCurrentRecipe || isCurrentGeneration(g.recipeHex, fresh, currentRecipeHex, currentRecipe)
                        }
                        if (stillCurrent) return@synchronized
                    }
                }
                for (f in g.files) {
                    val len = f.length()
                    if (deleter(f)) {
                        freed += len
                        deleted++
                    } else {
                        failed++
                    }
                }
            }
        }
        return DeletionResult(freed, deleted, skipped, failed)
    }
}
