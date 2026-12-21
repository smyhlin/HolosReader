package com.holos.reader.epub

import com.holos.reader.util.BoundedJson
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigDecimal
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class BackupValidationException(message: String, cause: Throwable? = null) : IOException(message, cause)
class BackupCancelledException(message: String = "Restore cancelled") : IOException(message)

/**
 * Tracks an in-flight SAF portable backup export request across Activity recreation (#616).
 * Distinguishes an explicit unchecked request (`false`), an explicit checked request (`true`),
 * and a lost/uninitialized request (`null`) so a recreated Activity never silently downgrades
 * to metadata-only export.
 */
class PendingBackupExportState(initialIncludePublications: Boolean? = null) {
    var includePublications: Boolean? = initialIncludePublications
        private set

    sealed class Result {
        data class Proceed(val includePublications: Boolean) : Result()
        object Cancelled : Result()
        object LostRequiresRetry : Result()
    }

    fun start(includePublications: Boolean) {
        this.includePublications = includePublications
    }

    fun clear() {
        this.includePublications = null
    }

    fun consumeOnResult(resultOk: Boolean): Result {
        val saved = includePublications
        includePublications = null
        if (!resultOk) return Result.Cancelled
        return if (saved != null) Result.Proceed(saved) else Result.LostRequiresRetry
    }

    companion object {
        const val STATE_PRESENT_KEY = "library.backupExport.pending"
        const val STATE_INCLUDE_PUBS_KEY = "library.backupExport.includePublications"

        fun formatExportSummary(bookCount: Int, epubCount: Int, annotationCount: Int, english: Boolean): String =
            if (english) {
                "Backup saved: $bookCount books ($epubCount EPUBs), $annotationCount annotations"
            } else {
                "Збережено: $bookCount книг (EPUB: $epubCount), $annotationCount нотаток"
            }
    }
}

enum class RestoreMode {
    MERGE,
    REPLACE,
}

enum class RestoreItemStatus {
    CREATED,
    MERGED,
    UPDATED_FROM_BACKUP,
    KEPT_LOCAL_NEWER,
    CONFLICT_PRESERVED_BOTH,
    SKIPPED_DUPLICATE,
    SKIPPED_SYNC_DELETED,
    REATTACHED,
    DETACHED_NEEDS_EPUB,
}

data class RestoreItemOutcome(
    val entityType: String,
    val key: String,
    val status: RestoreItemStatus,
    val detail: String = "",
)

data class BackupBookEntry(
    val id: String,
    val contentSha256: String?,
    val title: String,
    val author: String,
    val description: String = "",
    val language: String = "uk",
    val fileName: String,
    val chapterCount: Int = 1,
    val lastChapterIndex: Int = 0,
    val lastBlockIndex: Int = 0,
    val status: ReadingStatus = ReadingStatus.UNREAD,
    val tags: String = "",
    val readingTimeSec: Long = 0L,
    val addedAtMs: Long = 0L,
    val lastReadAtMs: Long = 0L,
    val spineHrefs: List<String> = emptyList(),
    val sourceSha256: String? = null,
    val sourceCharset: String? = null,
    val audiobookCheckpoint: BackupAudiobookCheckpoint? = null,
)

/** R877: Scoped millisecond listening checkpoint for imported local audiobooks. */
data class BackupAudiobookCheckpoint(
    val globalPositionMs: Long,
    val chapterIndex: Int = 0,
    val trackIndex: Int = 0,
    val trackLocalMs: Long = -1L,
    val playbackSpeed: Float = 1.0f,
    val updatedAtMs: Long = 0L,
    val completed: Boolean = false,
)

data class BackupBookmarkEntry(
    val bookId: String,
    val bookContentSha256: String?,
    val chapterIndex: Int,
    val blockIndex: Int,
    val excerpt: String,
    val createdAtMs: Long,
    val locatorJson: String? = null,
)

/** Non-secret identity of a synced annotation within a verified server owner. */
data class BackupAnnotationSyncIdentity(val ownerScope: String, val syncId: String) {
    init {
        require(isValid(ownerScope, syncId))
    }

    companion object {
        internal fun of(ownerScope: String?, syncId: String?): BackupAnnotationSyncIdentity? =
            if (ownerScope != null && syncId != null && isValid(ownerScope, syncId)) {
                BackupAnnotationSyncIdentity(ownerScope, syncId)
            } else null

        private fun isValid(ownerScope: String, syncId: String): Boolean =
            ownerScope.length == 32 && ownerScope.all { it in '0'..'9' || it in 'a'..'f' } &&
                syncId.length in 1..128 && syncId.all { it in '!'..'~' }
    }
}

data class BackupAnnotationEntry(
    val bookId: String,
    val bookContentSha256: String?,
    val kind: AnnotationKind,
    val colorHex: String,
    val noteText: String,
    val quote: String,
    val spineIndex: Int,
    val blockIndex: Int,
    val startOffset: Int,
    val endOffset: Int,
    val locatorJson: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val syncIdentity: BackupAnnotationSyncIdentity? = null,
)

data class BackupActivityEntry(
    val dayKey: String,
    val seconds: Long,
    val pages: Long,
    val readingSeconds: Long? = null,
    val listeningSeconds: Long? = null,
)

data class BackupBookCollectionEntry(
    val collectionId: String,
    val bookId: String,
    val bookContentSha256: String? = null,
    val addedAtMs: Long = 0L,
)

data class BackupUserMetadataEntry(
    val bookId: String,
    val bookContentSha256: String? = null,
    val titleOverride: String? = null,
    val authorOverride: String? = null,
    val descriptionOverride: String? = null,
    val seriesName: String? = null,
    val seriesIndex: Double? = null,
    val seriesIndexCleared: Boolean = false,
    val importedSeriesName: String? = null,
    val importedSeriesIndex: Double? = null,
    val updatedAtMs: Long = 0L,
)

data class BackupPublicationRef(
    val bookId: String,
    val entryName: String,
    val sha256: String,
    val sizeBytes: Long,
)

data class BackupManifest(
    val schemaVersion: Int,
    val format: String,
    val createdAt: String,
    val appVersion: String,
    val includePublications: Boolean,
    val excluded: List<String>,
    val payloadSha256: String,
    val bookCount: Int,
    val bookmarkCount: Int,
    val annotationCount: Int,
    val activityDayCount: Int,
    val publications: Map<String, BackupPublicationRef>,
    val collectionCount: Int = 0,
    val userMetadataCount: Int = 0,
    val savedViewCount: Int = 0,
)

data class BackupPreview(
    val manifest: BackupManifest,
    val bookTitles: List<String>,
    val preferenceKeyCount: Int,
)

data class RestoreReport(
    val mode: RestoreMode,
    val booksCreated: Int,
    val booksMerged: Int,
    val booksReattached: Int,
    val booksDetached: Int,
    val bookmarksAdded: Int,
    val bookmarksSkippedDuplicate: Int,
    val annotationsAdded: Int,
    val annotationsUpdatedFromBackup: Int,
    val annotationsKeptLocalNewer: Int,
    val annotationsConflictPreserved: Int,
    val annotationsSkippedDuplicate: Int,
    val activityDaysMerged: Int,
    val preferencesRestored: Int,
    val outcomes: List<RestoreItemOutcome>,
    val collectionsRestored: Int = 0,
    val bookCollectionsRestored: Int = 0,
    val userMetadataRestored: Int = 0,
    val savedViewsRestored: Int = 0,
    val unlinkedAnnotationsRestored: Int = 0,
    val annotationsSkippedSyncDeleted: Int = 0,
)

interface LibraryBackupTxn {
    fun clearAllData()
    fun findBookBySha256OrId(contentSha256: String?, id: String): BackupBookEntry?
    fun insertBook(entry: BackupBookEntry)
    fun updateBook(entry: BackupBookEntry)
    fun hasPublicationFile(bookId: String): Boolean
    fun installPublicationBytes(bookId: String, fileName: String, epubBytes: ByteArray)
    fun installPublicationStream(
        bookId: String,
        fileName: String,
        expectedSizeBytes: Long,
        expectedSha256: String,
        openStream: () -> InputStream,
    ) {
        val md = MessageDigest.getInstance("SHA-256")
        val out = ByteArrayOutputStream(expectedSizeBytes.coerceIn(0L, 1_048_576L).toInt())
        val buf = ByteArray(65_536)
        var written = 0L
        openStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) {
                    written += n
                    if (expectedSizeBytes >= 0L && written > expectedSizeBytes) {
                        throw IOException("Publication stream exceeded expected size for $bookId")
                    }
                    md.update(buf, 0, n)
                    out.write(buf, 0, n)
                }
            }
        }
        val sha = PortableLibraryBackup.digestToHex(md.digest())
        if (written != expectedSizeBytes || !sha.equals(expectedSha256, ignoreCase = true)) {
            throw IOException("Publication stream verification failed for $bookId")
        }
        installPublicationBytes(bookId, fileName, out.toByteArray())
    }
    fun listBookmarksForBook(bookId: String): List<BackupBookmarkEntry>
    fun insertBookmark(bookId: String, entry: BackupBookmarkEntry)
    fun listUnlinkedAnnotationsForBook(bookId: String): List<BookAnnotation>
    fun matchSyncedAnnotation(identity: BackupAnnotationSyncIdentity): BookAnnotation?
    fun isSyncedAnnotationDeleted(identity: BackupAnnotationSyncIdentity): Boolean
    fun insertAnnotation(ann: BookAnnotation, syncIdentity: BackupAnnotationSyncIdentity?)
    fun updateAnnotation(ann: BookAnnotation)
    fun upsertReadingActivity(dayKey: String, seconds: Long, pages: Long, replace: Boolean)
    fun upsertReadingActivity(entry: BackupActivityEntry, replace: Boolean) {
        upsertReadingActivity(entry.dayKey, entry.seconds, entry.pages, replace)
    }
    fun stageSafePreferences(prefs: Map<String, Any>) {}
    fun listCollections(): List<LibraryCollection> = emptyList()
    fun upsertCollection(collection: LibraryCollection) {}
    fun addBookToCollection(collectionId: String, bookId: String, addedAtMs: Long) {}
    fun getUserMetadata(bookId: String): BookUserMetadata? = null
    fun upsertUserMetadata(meta: BookUserMetadata) {}
    fun listSavedViews(): List<SavedLibraryView> = emptyList()
    fun upsertSavedView(view: SavedLibraryView) {}
    /** R877: Stage remapped audiobook listening checkpoints to apply only after commit. */
    fun stageAudiobookCheckpoints(checkpoints: Map<String, BackupAudiobookCheckpoint>, replaceMode: Boolean) {}
}

interface LibraryBackupStore {
    fun snapshotBooks(): List<BackupBookEntry>
    fun snapshotBookmarks(): List<BackupBookmarkEntry>
    fun snapshotAnnotations(): List<BackupAnnotationEntry>
    fun snapshotReadingActivity(): List<BackupActivityEntry>
    fun snapshotSafePreferences(): Map<String, Any>
    fun snapshotCollections(): List<LibraryCollection> = emptyList()
    fun snapshotBookCollections(): List<BackupBookCollectionEntry> = emptyList()
    fun snapshotUserMetadata(): List<BackupUserMetadataEntry> = emptyList()
    fun snapshotSavedViews(): List<SavedLibraryView> = emptyList()
    fun readPublicationBytes(bookId: String): ByteArray?
    fun openPublicationStream(bookId: String): InputStream? =
        readPublicationBytes(bookId)?.inputStream()
    fun runInTransaction(block: (LibraryBackupTxn) -> Unit)
    fun applySafePreferences(prefs: Map<String, Any>)
}

/**
 * Portable library backup & transactional restore (#190).
 *
 * Archive layout (ZIP, schemaVersion = 2; v1 archives restore without sync identities):
 * - `manifest.json` (format, schemaVersion, createdAt, includePublications, excluded categories, SHA-256 checksums)
 * - `library.json` (books, bookmarks, annotations, readingActivity, allowlisted reader preferences)
 * - `publications/<bookId>.epub` (ONLY when explicitly opted-in via `includePublications = true`)
 *
 * Explicitly excluded from ordinary portable exports:
 * - `server_credentials_and_tokens` (`reader_server.xml`, Bearer tokens, private LAN URLs)
 * - `custom_voices_and_embeddings` (`custom_voices/` WAV/NPY/BIN speaker vectors)
 * - `offline_audio_cache` (`offline_chapters/` pre-rendered WAV/IDX)
 * - `onnx_models_and_dictionaries` (downloaded TTS/ONNX add-ons and G2P binaries)
 */
object PortableLibraryBackup {
    const val SCHEMA_VERSION = 2
    const val FORMAT_ID = "holos-library-backup"
    const val MANIFEST_ENTRY = "manifest.json"
    const val PAYLOAD_ENTRY = "library.json"
    internal const val MAX_JSON_BYTES = 16 * 1024 * 1024
    private const val MAX_INCLUDED_PUBLICATIONS = 10_000
    // Each v2 publication contributes an object and three values. Reserve space
    // for the manifest header, counts, exclusions and optional extension fields.
    private const val MAX_MANIFEST_JSON_VALUES = 4 * MAX_INCLUDED_PUBLICATIONS + 256
    // R876: Align JSON value cap with the 16 MiB uncompressed payload cap so valid large libraries round-trip.
    internal const val MAX_BACKUP_JSON_VALUES = 2_500_000
    private const val MAX_EPUB_BYTES = 256 * 1024 * 1024
    private const val STREAM_BUFFER_BYTES = 64 * 1024
    val DOCUMENTED_EXCLUSIONS: List<String> = listOf(
        "server_credentials_and_tokens",
        "custom_voices_and_embeddings",
        "offline_audio_cache",
        "onnx_models_and_dictionaries",
        "glossary_entries_and_facts",
        "vocabulary_cards_and_review_history",
    )

    val SAFE_PREFERENCE_KEYS: Set<String> = setOf(
        "app_language",
        "theme",
        "reader_theme_follows_library",
        "reader_theme_override",
        "font_sp",
        "font_weight",
        "font_family",
        "serif",
        "override_book_font",
        "bionic_reading",
        "para_margin_dp",
        "line_spacing",
        "letter_spacing",
        "text_indent_dp",
        "full_justify",
        "side_margin_dp",
        "show_header",
        "show_footer",
        "show_progress_bar",
        "screen_orientation",
        "speed",
        "tts_hl_gran",
        "tts_hl_style",
        "tts_hl_color",
        "highlight_dialogues",
        "dialogue_bg_enabled",
        "dialogue_bg_color",
        "dialogue_text_color",
        "dialogue_font_weight",
        "reading_ruler_enabled",
        "reading_ruler_line_count",
        "reading_ruler_color",
        "reading_ruler_opacity_pct",
        "reading_ruler_position_fraction",
        "invert_images_dark",
        "fullscreen_mode",
        "keep_screen_awake",
        "auto_chapter",
        "smart_resume",
        "chapter_pause",
        "chapter_tone",
        "haptic_feedback",
        "reduce_motion_enabled",
        "tap_zone_scroll_enabled",
        "chapter_swipe_enabled",
        "fullscreen_status_overlay_enabled",
        "reader_layout_mode",
        "eink_mode_enabled",
        "eink_volume_keys_inverted",
        "eink_static_controls_enabled",
        "vol_key_scroll",
        "reading_time_tracking_enabled",
        "reading_inactivity_timeout_sec",
        "reading_goal_daily_min",
        "reading_goal_weekly_min",
        "reading_stats_hide_streaks",
        "reading_stats_hide_goal_notifications",
        "dictionary_source_lang",
        "dictionary_target_lang",
        "dictionary_prefer_bilingual",
        "open_last",
    )

    private val FORBIDDEN_SECRET_PATTERNS = listOf(
        "token", "bearer", "secret", "password", "auth", "server_url", "lan_url", "custom_voice", "voice_embedding",
    )

    fun filterSafePreferences(raw: Map<String, Any?>): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        for ((k, v) in raw) {
            if (v == null) continue
            if (k !in SAFE_PREFERENCE_KEYS) continue
            if (FORBIDDEN_SECRET_PATTERNS.any { k.contains(it, ignoreCase = true) }) continue
            when (v) {
                is Boolean, is Int, is Long, is Float, is Double, is String -> out[k] = v
                is Number -> out[k] = v.toDouble()
            }
        }
        return out
    }

    fun exportArchive(
        store: LibraryBackupStore,
        output: OutputStream,
        includePublications: Boolean = false,
        appVersion: String = "5.1",
        createdAtMs: Long = System.currentTimeMillis(),
    ): BackupManifest {
        val books = store.snapshotBooks()
        val bookmarks = store.snapshotBookmarks()
        val annotations = store.snapshotAnnotations()
        val activity = store.snapshotReadingActivity()
        val safePrefs = filterSafePreferences(store.snapshotSafePreferences())
        val collections = store.snapshotCollections()
        val bookCollections = store.snapshotBookCollections()
        val userMetadata = store.snapshotUserMetadata()
        val savedViews = store.snapshotSavedViews()

        val payloadJson = serializePayload(
            books = books,
            bookmarks = bookmarks,
            annotations = annotations,
            activity = activity,
            preferences = safePrefs,
            collections = collections,
            bookCollections = bookCollections,
            userMetadata = userMetadata,
            savedViews = savedViews,
        )
        val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8)
        // R443: Enforce the same uncompressed restore byte cap at export time before writing any ZIP bytes.
        if (payloadBytes.size > MAX_JSON_BYTES) {
            throw IllegalArgumentException(
                "Backup metadata (${payloadBytes.size} bytes) exceeds the ${MAX_JSON_BYTES / (1024 * 1024)} MiB restore limit.",
            )
        }
        // R876: Enforce the same JSON value cap at export time before writing any ZIP bytes.
        try {
            BoundedJson(payloadJson, maxValues = MAX_BACKUP_JSON_VALUES).read()
        } catch (e: BackupValidationException) {
            throw IllegalArgumentException(
                "Backup metadata exceeds the $MAX_BACKUP_JSON_VALUES JSON value restore limit.",
                e,
            )
        }
        val payloadSha = sha256Hex(payloadBytes)

        val pubRefs = LinkedHashMap<String, BackupPublicationRef>()
        lateinit var manifest: BackupManifest

        // R459: Stream included EPUBs directly into the ZIP with a bounded buffer and hash
        // the exact bytes written; emit manifest.json after publications so its digests always
        // match the streamed archive entries without retaining EPUB byte arrays in heap.
        ZipOutputStream(output).use { zos ->
            zos.putNextEntry(ZipEntry(PAYLOAD_ENTRY))
            zos.write(payloadBytes)
            zos.closeEntry()

            if (includePublications) {
                val streamBuf = ByteArray(STREAM_BUFFER_BYTES)
                for (book in books) {
                    val safeId = sanitizeEntryId(book.id)
                    val stream = store.openPublicationStream(book.id) ?: continue
                    stream.use { input ->
                        val firstRead = input.read(streamBuf)
                        if (firstRead <= 0) return@use
                        if (pubRefs.size >= MAX_INCLUDED_PUBLICATIONS) {
                            throw IllegalArgumentException(
                                "A backup can include at most $MAX_INCLUDED_PUBLICATIONS EPUB files. " +
                                    "Export without EPUB files to back up library metadata.",
                            )
                        }
                        val entryName = "publications/$safeId.epub"
                        val md = MessageDigest.getInstance("SHA-256")
                        var totalBytes = 0L
                        zos.putNextEntry(ZipEntry(entryName))
                        var n = firstRead
                        while (n >= 0) {
                            if (n > 0) {
                                totalBytes += n
                                if (totalBytes > MAX_EPUB_BYTES.toLong()) {
                                    throw IllegalArgumentException(
                                        "Publication '${book.title}' ($totalBytes bytes) exceeds the ${MAX_EPUB_BYTES / (1024 * 1024)} MiB restore limit.",
                                    )
                                }
                                md.update(streamBuf, 0, n)
                                zos.write(streamBuf, 0, n)
                            }
                            n = input.read(streamBuf)
                        }
                        zos.closeEntry()
                        pubRefs[book.id] = BackupPublicationRef(
                            bookId = book.id,
                            entryName = entryName,
                            sha256 = digestToHex(md.digest()),
                            sizeBytes = totalBytes,
                        )
                    }
                }
            }

            manifest = BackupManifest(
                schemaVersion = SCHEMA_VERSION,
                format = FORMAT_ID,
                createdAt = isoUtc(createdAtMs),
                appVersion = appVersion,
                includePublications = includePublications,
                excluded = DOCUMENTED_EXCLUSIONS,
                payloadSha256 = payloadSha,
                bookCount = books.size,
                bookmarkCount = bookmarks.size,
                annotationCount = annotations.size,
                activityDayCount = activity.size,
                publications = pubRefs,
                collectionCount = collections.size,
                userMetadataCount = userMetadata.size,
                savedViewCount = savedViews.size,
            )
            val manifestBytes = serializeManifest(manifest).toByteArray(Charsets.UTF_8)
            if (manifestBytes.size > MAX_JSON_BYTES) {
                throw IllegalArgumentException(
                    "Backup manifest (${manifestBytes.size} bytes) exceeds the ${MAX_JSON_BYTES / (1024 * 1024)} MiB restore limit.",
                )
            }
            zos.putNextEntry(ZipEntry(MANIFEST_ENTRY))
            zos.write(manifestBytes)
            zos.closeEntry()
        }
        return manifest
    }

    private data class ParsedArchive(
        val manifest: BackupManifest,
        val books: List<BackupBookEntry>,
        val bookmarks: List<BackupBookmarkEntry>,
        val annotations: List<BackupAnnotationEntry>,
        val activity: List<BackupActivityEntry>,
        val preferences: Map<String, Any>,
        val collections: List<LibraryCollection> = emptyList(),
        val bookCollections: List<BackupBookCollectionEntry> = emptyList(),
        val userMetadata: List<BackupUserMetadataEntry> = emptyList(),
        val savedViews: List<SavedLibraryView> = emptyList(),
    )

    fun inspectArchive(archiveFile: File): BackupPreview {
        val parsed = readAndValidateArchive(archiveFile, isCancelled = { false })
        return BackupPreview(
            manifest = parsed.manifest,
            bookTitles = parsed.books.map { it.title },
            preferenceKeyCount = parsed.preferences.size,
        )
    }

    fun restoreArchive(
        store: LibraryBackupStore,
        archiveFile: File,
        mode: RestoreMode,
        restorePreferences: Boolean = true,
        isCancelled: () -> Boolean = { false },
    ): RestoreReport {
        if (isCancelled()) throw BackupCancelledException()
        val parsed = readAndValidateArchive(archiveFile, isCancelled = isCancelled)
        if (isCancelled()) throw BackupCancelledException()

        var booksCreated = 0
        var booksMerged = 0
        var booksReattached = 0
        var booksDetached = 0
        var bookmarksAdded = 0
        var bookmarksSkippedDuplicate = 0
        var annotationsAdded = 0
        var annotationsUpdatedFromBackup = 0
        var annotationsKeptLocalNewer = 0
        var annotationsConflictPreserved = 0
        var annotationsSkippedDuplicate = 0
        var unlinkedAnnotationsRestored = 0
        var annotationsSkippedSyncDeleted = 0
        var activityDaysMerged = 0
        var collectionsRestored = 0
        var bookCollectionsRestored = 0
        var userMetadataRestored = 0
        var savedViewsRestored = 0
        val outcomes = ArrayList<RestoreItemOutcome>()

        store.runInTransaction { txn ->
            if (isCancelled()) throw BackupCancelledException()
            val idMap = HashMap<String, String>()
            val shaMap = HashMap<String, String>()
            val remappedAudiobookCheckpoints = LinkedHashMap<String, BackupAudiobookCheckpoint>()
            val restoreZip = try {
                ZipFile(archiveFile)
            } catch (e: Exception) {
                throw BackupValidationException("Backup archive is corrupted or unreadable ZIP", e)
            }
            restoreZip.use { zf ->
                if (mode == RestoreMode.REPLACE) {
                    txn.clearAllData()
                }
                for (book in parsed.books) {
                    if (isCancelled()) throw BackupCancelledException()
                    val pubRef = parsed.manifest.publications[book.id]
                    // Older backups can omit the book hash even when they include the EPUB.
                    val incoming = if (book.contentSha256 == null && pubRef != null) {
                        book.copy(contentSha256 = pubRef.sha256.lowercase(Locale.US))
                    } else book
                    val existing = if (mode == RestoreMode.MERGE) {
                        txn.findBookBySha256OrId(incoming.contentSha256, incoming.id)
                    } else null
                    val targetId: String
                    if (existing == null) {
                        targetId = incoming.id
                        txn.insertBook(incoming)
                        booksCreated++
                        if (pubRef != null) {
                            installStreamedPublication(zf, txn, targetId, incoming.fileName, pubRef, isCancelled)
                            booksReattached++
                            outcomes.add(RestoreItemOutcome("book", incoming.title, RestoreItemStatus.REATTACHED, "created_with_epub"))
                        } else if (!txn.hasPublicationFile(targetId)) {
                            booksDetached++
                            outcomes.add(RestoreItemOutcome("book", incoming.title, RestoreItemStatus.DETACHED_NEEDS_EPUB, "metadata_restored"))
                        } else {
                            outcomes.add(RestoreItemOutcome("book", incoming.title, RestoreItemStatus.CREATED, "existing_local_epub"))
                        }
                    } else {
                        targetId = existing.id
                        val merged = mergeBook(existing, incoming)
                        txn.updateBook(merged)
                        booksMerged++
                        if (!txn.hasPublicationFile(targetId) && pubRef != null) {
                            installStreamedPublication(zf, txn, targetId, existing.fileName, pubRef, isCancelled)
                            booksReattached++
                            outcomes.add(RestoreItemOutcome("book", incoming.title, RestoreItemStatus.REATTACHED, "merged_and_reattached"))
                        } else {
                            outcomes.add(RestoreItemOutcome("book", incoming.title, RestoreItemStatus.MERGED, "progress_and_tags_merged"))
                        }
                    }
                    idMap[incoming.id] = targetId
                    if (!incoming.contentSha256.isNullOrBlank()) {
                        shaMap[incoming.contentSha256.lowercase(Locale.US)] = targetId
                    }
                    incoming.audiobookCheckpoint?.let { cp ->
                        remappedAudiobookCheckpoints[targetId] = cp
                    }
                }
            }

            val bmCache = HashMap<String, MutableList<BackupBookmarkEntry>>()
            for (bm in parsed.bookmarks) {
                if (isCancelled()) throw BackupCancelledException()
                val targetBookId = resolveTargetBookId(bm.bookId, bm.bookContentSha256, idMap, shaMap, txn) ?: continue
                val existingList = bmCache.getOrPut(targetBookId) { txn.listBookmarksForBook(targetBookId).toMutableList() }
                val dup = existingList.any {
                    it.chapterIndex == bm.chapterIndex && it.blockIndex == bm.blockIndex && it.excerpt == bm.excerpt
                }
                if (dup) {
                    bookmarksSkippedDuplicate++
                    outcomes.add(RestoreItemOutcome("bookmark", "$targetBookId:${bm.chapterIndex}:${bm.blockIndex}", RestoreItemStatus.SKIPPED_DUPLICATE))
                } else {
                    val remapped = bm.copy(
                        bookId = targetBookId,
                        locatorJson = remapLocatorPublicationId(bm.locatorJson, targetBookId),
                    )
                    txn.insertBookmark(targetBookId, remapped)
                    existingList.add(remapped)
                    bookmarksAdded++
                    outcomes.add(RestoreItemOutcome("bookmark", "$targetBookId:${bm.chapterIndex}:${bm.blockIndex}", RestoreItemStatus.CREATED))
                }
            }

            val unlinkedByBook = HashMap<String, MutableMap<BookAnnotation, Int>>()
            fun preserveUnlinked(ann: BookAnnotation): Boolean {
                val existing = unlinkedByBook.getOrPut(ann.bookId) {
                    txn.listUnlinkedAnnotationsForBook(ann.bookId)
                        .groupingBy { it.copy(id = 0L) }.eachCountTo(HashMap())
                }
                // Match only exact local copies, consuming each at most once. An anchor,
                // timestamp, or matching text alone cannot identify an unlinked annotation.
                val count = existing[ann] ?: 0
                if (count > 0) {
                    if (count == 1) existing.remove(ann) else existing[ann] = count - 1
                    return false
                }
                txn.insertAnnotation(ann, null)
                unlinkedAnnotationsRestored++
                return true
            }

            for (inc in parsed.annotations) {
                if (isCancelled()) throw BackupCancelledException()
                val bookId = resolveTargetBookId(inc.bookId, inc.bookContentSha256, idMap, shaMap, txn) ?: continue
                val key = "$bookId:${inc.spineIndex}:${inc.blockIndex}"
                val ann = BookAnnotation(
                    bookId = bookId,
                    kind = inc.kind,
                    colorHex = inc.colorHex,
                    noteText = inc.noteText,
                    quote = inc.quote,
                    spineIndex = inc.spineIndex,
                    blockIndex = inc.blockIndex,
                    startOffset = inc.startOffset,
                    endOffset = inc.endOffset,
                    locatorJson = remapLocatorPublicationId(inc.locatorJson, bookId),
                    createdAtMs = inc.createdAtMs,
                    updatedAtMs = inc.updatedAtMs,
                )
                val identity = inc.syncIdentity
                val status = if (identity == null) {
                    if (preserveUnlinked(ann)) {
                        annotationsAdded++
                        RestoreItemStatus.CREATED
                    } else {
                        annotationsSkippedDuplicate++
                        RestoreItemStatus.SKIPPED_DUPLICATE
                    }
                } else if (txn.isSyncedAnnotationDeleted(identity)) {
                    annotationsSkippedSyncDeleted++
                    RestoreItemStatus.SKIPPED_SYNC_DELETED
                } else {
                    val match = txn.matchSyncedAnnotation(identity)
                    when {
                        match == null -> {
                            txn.insertAnnotation(ann, identity)
                            annotationsAdded++
                            RestoreItemStatus.CREATED
                        }
                        match.copy(id = 0L) == ann -> {
                            annotationsSkippedDuplicate++
                            RestoreItemStatus.SKIPPED_DUPLICATE
                        }
                        match.bookId != bookId || match.updatedAtMs == ann.updatedAtMs -> {
                            if (preserveUnlinked(ann)) {
                                annotationsConflictPreserved++
                                RestoreItemStatus.CONFLICT_PRESERVED_BOTH
                            } else {
                                annotationsSkippedDuplicate++
                                RestoreItemStatus.SKIPPED_DUPLICATE
                            }
                        }
                        match.updatedAtMs > ann.updatedAtMs -> {
                            annotationsKeptLocalNewer++
                            RestoreItemStatus.KEPT_LOCAL_NEWER
                        }
                        else -> {
                            txn.updateAnnotation(ann.copy(id = match.id))
                            annotationsUpdatedFromBackup++
                            RestoreItemStatus.UPDATED_FROM_BACKUP
                        }
                    }
                }
                outcomes.add(RestoreItemOutcome("annotation", key, status))
            }

            for (act in parsed.activity) {
                if (isCancelled()) throw BackupCancelledException()
                txn.upsertReadingActivity(act, replace = (mode == RestoreMode.REPLACE))
                activityDaysMerged++
            }

            // Restore collections (#191, #626): reserve unambiguous ID matches before name fallback
            val collectionIdMap = HashMap<String, String>()
            if (mode == RestoreMode.REPLACE) {
                for (col in parsed.collections) {
                    if (isCancelled()) throw BackupCancelledException()
                    txn.upsertCollection(col)
                    collectionIdMap[col.id] = col.id
                    collectionsRestored++
                    outcomes.add(RestoreItemOutcome("collection", col.name, RestoreItemStatus.CREATED))
                }
            } else {
                val existingCollections = txn.listCollections()
                val existingColById = existingCollections.associateBy { it.id }.toMutableMap()
                val matchedLocalIds = HashSet<String>()
                val unmatchedIncoming = ArrayList<LibraryCollection>()

                // Pass 1: Match incoming collections by stable ID first so renamed collections
                // reserve their local record and cannot be hijacked by a new same-name collection.
                for (col in parsed.collections) {
                    if (isCancelled()) throw BackupCancelledException()
                    val idMatch = existingColById[col.id]
                    if (idMatch != null) {
                        collectionIdMap[col.id] = idMatch.id
                        matchedLocalIds.add(idMatch.id)
                        if (col.updatedAtMs > idMatch.updatedAtMs) {
                            val updated = idMatch.copy(name = col.name, updatedAtMs = col.updatedAtMs)
                            txn.upsertCollection(updated)
                            existingColById[idMatch.id] = updated
                            collectionsRestored++
                            outcomes.add(RestoreItemOutcome("collection", col.name, RestoreItemStatus.UPDATED_FROM_BACKUP))
                        } else {
                            outcomes.add(RestoreItemOutcome("collection", idMatch.name, RestoreItemStatus.MERGED))
                        }
                    } else {
                        unmatchedIncoming.add(col)
                    }
                }

                // Pass 2: Fall back to case-insensitive name matching only against remaining
                // unmatched local collections when the name resolves unambiguously.
                val unmatchedLocalByName = HashMap<String, MutableList<LibraryCollection>>()
                for (local in existingColById.values) {
                    if (local.id in matchedLocalIds) continue
                    val key = local.name.trim().lowercase(Locale.ROOT)
                    unmatchedLocalByName.getOrPut(key) { ArrayList() }.add(local)
                }
                for (col in unmatchedIncoming) {
                    if (isCancelled()) throw BackupCancelledException()
                    val key = col.name.trim().lowercase(Locale.ROOT)
                    val candidates = unmatchedLocalByName[key]
                    val nameMatch = if (candidates != null && candidates.size == 1) candidates[0] else null
                    if (nameMatch != null) {
                        collectionIdMap[col.id] = nameMatch.id
                        matchedLocalIds.add(nameMatch.id)
                        unmatchedLocalByName.remove(key)
                        if (col.updatedAtMs > nameMatch.updatedAtMs) {
                            val updated = nameMatch.copy(name = col.name, updatedAtMs = col.updatedAtMs)
                            txn.upsertCollection(updated)
                            existingColById[nameMatch.id] = updated
                            collectionsRestored++
                            outcomes.add(RestoreItemOutcome("collection", col.name, RestoreItemStatus.UPDATED_FROM_BACKUP))
                        } else {
                            outcomes.add(RestoreItemOutcome("collection", nameMatch.name, RestoreItemStatus.MERGED))
                        }
                    } else {
                        txn.upsertCollection(col)
                        collectionIdMap[col.id] = col.id
                        matchedLocalIds.add(col.id)
                        existingColById[col.id] = col
                        collectionsRestored++
                        outcomes.add(RestoreItemOutcome("collection", col.name, RestoreItemStatus.CREATED))
                    }
                }
            }

            // Restore book-collection memberships (#191)
            for (bc in parsed.bookCollections) {
                if (isCancelled()) throw BackupCancelledException()
                val targetColId = collectionIdMap[bc.collectionId] ?: continue
                val targetBookId = resolveTargetBookId(bc.bookId, bc.bookContentSha256, idMap, shaMap, txn) ?: continue
                txn.addBookToCollection(targetColId, targetBookId, bc.addedAtMs)
                bookCollectionsRestored++
            }

            // Restore separated user metadata (#191)
            for (um in parsed.userMetadata) {
                if (isCancelled()) throw BackupCancelledException()
                val targetBookId = resolveTargetBookId(um.bookId, um.bookContentSha256, idMap, shaMap, txn) ?: continue
                val incomingMeta = BookUserMetadata(
                    bookId = targetBookId,
                    titleOverride = um.titleOverride,
                    authorOverride = um.authorOverride,
                    descriptionOverride = um.descriptionOverride,
                    seriesName = um.seriesName,
                    seriesIndex = um.seriesIndex,
                    seriesIndexCleared = um.seriesIndexCleared,
                    importedSeriesName = um.importedSeriesName,
                    importedSeriesIndex = um.importedSeriesIndex,
                    updatedAtMs = um.updatedAtMs,
                )
                val localMeta = if (mode == RestoreMode.MERGE) txn.getUserMetadata(targetBookId) else null
                if (localMeta == null || mode == RestoreMode.REPLACE) {
                    txn.upsertUserMetadata(incomingMeta)
                    userMetadataRestored++
                    outcomes.add(RestoreItemOutcome("user_metadata", targetBookId, RestoreItemStatus.CREATED))
                } else if (incomingMeta.updatedAtMs > localMeta.updatedAtMs) {
                    val merged = incomingMeta.copy(
                        importedSeriesName = incomingMeta.importedSeriesName ?: localMeta.importedSeriesName,
                        importedSeriesIndex = incomingMeta.importedSeriesIndex ?: localMeta.importedSeriesIndex,
                    )
                    txn.upsertUserMetadata(merged)
                    userMetadataRestored++
                    outcomes.add(RestoreItemOutcome("user_metadata", targetBookId, RestoreItemStatus.UPDATED_FROM_BACKUP))
                } else {
                    val needsImportedBackfill =
                        (localMeta.importedSeriesName == null && incomingMeta.importedSeriesName != null) ||
                            (localMeta.importedSeriesIndex == null && incomingMeta.importedSeriesIndex != null)
                    if (needsImportedBackfill) {
                        txn.upsertUserMetadata(
                            localMeta.copy(
                                importedSeriesName = localMeta.importedSeriesName ?: incomingMeta.importedSeriesName,
                                importedSeriesIndex = localMeta.importedSeriesIndex ?: incomingMeta.importedSeriesIndex,
                            ),
                        )
                    }
                    val sameOverrides = localMeta.titleOverride == incomingMeta.titleOverride &&
                        localMeta.authorOverride == incomingMeta.authorOverride &&
                        localMeta.descriptionOverride == incomingMeta.descriptionOverride &&
                        localMeta.seriesName == incomingMeta.seriesName &&
                        localMeta.seriesIndex == incomingMeta.seriesIndex &&
                        localMeta.seriesIndexCleared == incomingMeta.seriesIndexCleared
                    val status = if (incomingMeta.updatedAtMs == localMeta.updatedAtMs && sameOverrides) {
                        RestoreItemStatus.SKIPPED_DUPLICATE
                    } else {
                        RestoreItemStatus.KEPT_LOCAL_NEWER
                    }
                    outcomes.add(RestoreItemOutcome("user_metadata", targetBookId, status))
                }
            }

            // Restore saved library views (#191, R878)
            val existingViews = if (mode == RestoreMode.MERGE) txn.listSavedViews() else emptyList()
            val existingViewsById = existingViews.associateBy { it.id }
            // R878: Reserve exact ID matches across the batch before falling back to an
            // unambiguous 1-to-1 unmatched name match so a renamed view cannot hijack another ID.
            val reservedLocalIds = if (mode == RestoreMode.MERGE) {
                parsed.savedViews.mapNotNull { existingViewsById[it.id]?.id }.toMutableSet()
            } else {
                mutableSetOf()
            }
            val unmatchedByName = if (mode == RestoreMode.MERGE) {
                existingViews
                    .filter { it.id !in reservedLocalIds }
                    .groupBy { it.name.trim().lowercase(Locale.ROOT) }
            } else {
                emptyMap()
            }
            for (sv in parsed.savedViews) {
                if (isCancelled()) throw BackupCancelledException()
                val mappedColId = sv.collectionId?.let { collectionIdMap[it] ?: it }
                val remapped = sv.copy(collectionId = mappedColId)
                val match = if (mode == RestoreMode.MERGE) {
                    existingViewsById[sv.id] ?: run {
                        val candidates = unmatchedByName[sv.name.trim().lowercase(Locale.ROOT)]
                            .orEmpty()
                            .filter { it.id !in reservedLocalIds }
                        if (candidates.size == 1) {
                            candidates[0].also { reservedLocalIds.add(it.id) }
                        } else {
                            null
                        }
                    }
                } else null
                if (match == null || mode == RestoreMode.REPLACE) {
                    txn.upsertSavedView(remapped)
                    savedViewsRestored++
                    outcomes.add(RestoreItemOutcome("saved_view", remapped.name, RestoreItemStatus.CREATED))
                } else if (remapped.updatedAtMs > match.updatedAtMs) {
                    txn.upsertSavedView(remapped.copy(id = match.id))
                    savedViewsRestored++
                    outcomes.add(RestoreItemOutcome("saved_view", remapped.name, RestoreItemStatus.UPDATED_FROM_BACKUP))
                } else {
                    outcomes.add(RestoreItemOutcome("saved_view", match.name, RestoreItemStatus.KEPT_LOCAL_NEWER))
                }
            }

            if (isCancelled()) throw BackupCancelledException()
            if (remappedAudiobookCheckpoints.isNotEmpty() || mode == RestoreMode.REPLACE) {
                txn.stageAudiobookCheckpoints(remappedAudiobookCheckpoints, replaceMode = mode == RestoreMode.REPLACE)
            }
            if (restorePreferences && parsed.preferences.isNotEmpty()) {
                txn.stageSafePreferences(parsed.preferences)
            }
        }

        val prefsCount = if (restorePreferences && parsed.preferences.isNotEmpty()) {
            store.applySafePreferences(parsed.preferences)
            outcomes.add(RestoreItemOutcome("preferences", "reader_prefs", RestoreItemStatus.UPDATED_FROM_BACKUP, "${parsed.preferences.size} keys"))
            parsed.preferences.size
        } else 0

        return RestoreReport(
            mode = mode,
            booksCreated = booksCreated,
            booksMerged = booksMerged,
            booksReattached = booksReattached,
            booksDetached = booksDetached,
            bookmarksAdded = bookmarksAdded,
            bookmarksSkippedDuplicate = bookmarksSkippedDuplicate,
            annotationsAdded = annotationsAdded,
            annotationsUpdatedFromBackup = annotationsUpdatedFromBackup,
            annotationsKeptLocalNewer = annotationsKeptLocalNewer,
            annotationsConflictPreserved = annotationsConflictPreserved,
            annotationsSkippedDuplicate = annotationsSkippedDuplicate,
            activityDaysMerged = activityDaysMerged,
            preferencesRestored = prefsCount,
            outcomes = outcomes,
            collectionsRestored = collectionsRestored,
            bookCollectionsRestored = bookCollectionsRestored,
            userMetadataRestored = userMetadataRestored,
            savedViewsRestored = savedViewsRestored,
            unlinkedAnnotationsRestored = unlinkedAnnotationsRestored,
            annotationsSkippedSyncDeleted = annotationsSkippedSyncDeleted,
        )
    }

    private fun resolveTargetBookId(
        bookId: String,
        contentSha256: String?,
        idMap: Map<String, String>,
        shaMap: Map<String, String>,
        txn: LibraryBackupTxn,
    ): String? {
        idMap[bookId]?.let { return it }
        if (!contentSha256.isNullOrBlank()) {
            shaMap[contentSha256.lowercase(Locale.US)]?.let { return it }
        }
        return txn.findBookBySha256OrId(contentSha256, bookId)?.id
    }

    private fun remapLocatorPublicationId(locatorJson: String?, targetBookId: String): String? {
        val loc = PublicationLocator.fromJson(locatorJson) ?: return locatorJson
        return if (loc.publicationId == targetBookId) locatorJson else loc.copy(publicationId = targetBookId).toJson()
    }

    private fun mergeBook(existing: BackupBookEntry, incoming: BackupBookEntry): BackupBookEntry {
        val useIncomingProgress = when {
            incoming.lastReadAtMs > existing.lastReadAtMs -> true
            incoming.lastReadAtMs < existing.lastReadAtMs -> false
            else -> (incoming.lastChapterIndex > existing.lastChapterIndex) ||
                (incoming.lastChapterIndex == existing.lastChapterIndex && incoming.lastBlockIndex > existing.lastBlockIndex)
        }
        val mergedTags = (existing.tags.split(',') + incoming.tags.split(','))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(", ")
        val mergedStatus = when {
            existing.status == ReadingStatus.FINISHED || incoming.status == ReadingStatus.FINISHED -> ReadingStatus.FINISHED
            existing.status == ReadingStatus.READING || incoming.status == ReadingStatus.READING -> ReadingStatus.READING
            else -> ReadingStatus.UNREAD
        }
        return existing.copy(
            lastChapterIndex = if (useIncomingProgress) incoming.lastChapterIndex else existing.lastChapterIndex,
            lastBlockIndex = if (useIncomingProgress) incoming.lastBlockIndex else existing.lastBlockIndex,
            lastReadAtMs = maxOf(existing.lastReadAtMs, incoming.lastReadAtMs),
            readingTimeSec = maxOf(existing.readingTimeSec, incoming.readingTimeSec),
            tags = mergedTags,
            status = mergedStatus,
            contentSha256 = existing.contentSha256 ?: incoming.contentSha256,
            sourceSha256 = existing.sourceSha256 ?: incoming.sourceSha256,
            sourceCharset = normalizeSourceCharset(existing.sourceCharset) ?: normalizeSourceCharset(incoming.sourceCharset),
        )
    }

    private fun normalizeSourceCharset(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return TxtImporter.resolveCanonicalCharset(trimmed) ?: trimmed
    }

    fun mergeDailyActivity(
        existing: BackupActivityEntry?,
        incoming: BackupActivityEntry,
        replace: Boolean,
    ): BackupActivityEntry {
        val inPages = incoming.pages.coerceAtLeast(0L)
        val inTotalRaw = incoming.seconds.coerceAtLeast(0L)
        val hasIncomingBreakdown = incoming.readingSeconds != null || incoming.listeningSeconds != null
        if (hasIncomingBreakdown) {
            val inListen = (incoming.listeningSeconds ?: 0L).coerceAtLeast(0L)
            val inReadRaw = (incoming.readingSeconds ?: 0L).coerceAtLeast(0L)
            val inRead = maxOf(inReadRaw, (inTotalRaw - inListen).coerceAtLeast(0L))
            val inTotal = inRead + inListen
            if (replace || existing == null) {
                return BackupActivityEntry(
                    dayKey = incoming.dayKey,
                    seconds = inTotal,
                    pages = inPages,
                    readingSeconds = inRead,
                    listeningSeconds = inListen,
                )
            }
            val locTotal = existing.seconds.coerceAtLeast(0L)
            val hasLocBreakdown = existing.readingSeconds != null || existing.listeningSeconds != null
            val locListen = if (hasLocBreakdown) (existing.listeningSeconds ?: 0L).coerceAtLeast(0L) else 0L
            val locRead = if (hasLocBreakdown) {
                maxOf((existing.readingSeconds ?: 0L).coerceAtLeast(0L), (locTotal - locListen).coerceAtLeast(0L))
            } else {
                locTotal
            }
            val mergedRead = maxOf(locRead, inRead)
            val mergedListen = maxOf(locListen, inListen)
            return BackupActivityEntry(
                dayKey = incoming.dayKey,
                seconds = mergedRead + mergedListen,
                pages = maxOf(existing.pages.coerceAtLeast(0L), inPages),
                readingSeconds = mergedRead,
                listeningSeconds = mergedListen,
            )
        }
        // Legacy archive without modality breakdown
        if (replace || existing == null) {
            return BackupActivityEntry(
                dayKey = incoming.dayKey,
                seconds = inTotalRaw,
                pages = inPages,
                readingSeconds = null,
                listeningSeconds = null,
            )
        }
        val locTotal = existing.seconds.coerceAtLeast(0L)
        val mergedTotal = maxOf(locTotal, inTotalRaw)
        val mergedPages = maxOf(existing.pages.coerceAtLeast(0L), inPages)
        val hasLocBreakdown = existing.readingSeconds != null || existing.listeningSeconds != null
        if (!hasLocBreakdown) {
            return BackupActivityEntry(
                dayKey = incoming.dayKey,
                seconds = mergedTotal,
                pages = mergedPages,
                readingSeconds = null,
                listeningSeconds = null,
            )
        }
        val locListen = (existing.listeningSeconds ?: 0L).coerceAtLeast(0L).coerceAtMost(mergedTotal)
        val mergedRead = (mergedTotal - locListen).coerceAtLeast(0L)
        return BackupActivityEntry(
            dayKey = incoming.dayKey,
            seconds = mergedTotal,
            pages = mergedPages,
            readingSeconds = mergedRead,
            listeningSeconds = locListen,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun readAndValidateArchive(
        archiveFile: File,
        isCancelled: () -> Boolean,
    ): ParsedArchive {
        if (!archiveFile.exists() || !archiveFile.isFile || archiveFile.length() == 0L) {
            throw BackupValidationException("Backup file is missing or empty")
        }
        val zip = try {
            ZipFile(archiveFile)
        } catch (e: Exception) {
            throw BackupValidationException("Backup archive is corrupted or unreadable ZIP", e)
        }
        zip.use { zf ->
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val name = entries.nextElement().name
                if (name.startsWith("/") || name.contains("..")) {
                    throw BackupValidationException("Unsafe archive entry path: $name")
                }
            }

            val manifestEntry = zf.getEntry(MANIFEST_ENTRY)
                ?: throw BackupValidationException("Backup archive is missing $MANIFEST_ENTRY")
            val payloadEntry = zf.getEntry(PAYLOAD_ENTRY)
                ?: throw BackupValidationException("Backup archive is missing $PAYLOAD_ENTRY")

            val manifestBytes = readZipEntryBounded(zf, manifestEntry, MAX_JSON_BYTES)
            val manifestRoot = try {
                BoundedJson(manifestBytes.toString(Charsets.UTF_8), maxValues = MAX_MANIFEST_JSON_VALUES).read()
            } catch (e: IllegalArgumentException) {
                throw BackupValidationException("Malformed $MANIFEST_ENTRY: ${e.message}", e)
            }
            val format = manifestRoot["format"] as? String
            if (format != FORMAT_ID) {
                throw BackupValidationException("Unexpected backup format: $format")
            }
            val manifestVersion = manifestRoot["schemaVersion"] as? BigDecimal
                ?: throw BackupValidationException("Missing or invalid schemaVersion in manifest")
            val version = try {
                manifestVersion.intValueExact()
            } catch (_: ArithmeticException) {
                throw BackupValidationException("Invalid backup schemaVersion: $manifestVersion")
            }
            if (version !in 1..SCHEMA_VERSION) {
                throw BackupValidationException("Unsupported backup schemaVersion: $version")
            }
            val expectedPayloadSha = manifestRoot["payloadSha256"] as? String
                ?: throw BackupValidationException("Missing payloadSha256 in manifest")
            val rawPubs = manifestRoot["publicationFiles"] as? Map<String, Any?> ?: emptyMap()
            if (rawPubs.size > MAX_INCLUDED_PUBLICATIONS) {
                throw BackupValidationException("A backup can include at most $MAX_INCLUDED_PUBLICATIONS EPUB files.")
            }
            val payloadBytes = readZipEntryBounded(zf, payloadEntry, MAX_JSON_BYTES)
            val actualPayloadSha = sha256Hex(payloadBytes)
            if (!expectedPayloadSha.equals(actualPayloadSha, ignoreCase = true)) {
                throw BackupValidationException("Backup payload checksum mismatch (partial or corrupted archive)")
            }

            val pubRefsMap = LinkedHashMap<String, BackupPublicationRef>()
            if (rawPubs.isNotEmpty()) {
                val streamBuf = ByteArray(STREAM_BUFFER_BYTES)
                for ((bookId, rawRef) in rawPubs) {
                    if (isCancelled()) throw BackupCancelledException()
                    val m = rawRef as? Map<String, Any?>
                        ?: throw BackupValidationException("Invalid publication entry metadata for $bookId")
                    val entryName = m["entryName"] as? String
                        ?: throw BackupValidationException("Missing entryName for publication $bookId")
                    val expectedSha = m["sha256"] as? String
                        ?: throw BackupValidationException("Missing sha256 for publication $bookId")
                    val expectedSize = (m["sizeBytes"] as? Number)?.toLong() ?: -1L
                    val zEntry = zf.getEntry(entryName)
                        ?: throw BackupValidationException("Partial archive: missing declared publication entry $entryName")
                    val (actualSize, actualSha) = validateZipEntryStreamBounded(
                        zf, zEntry, MAX_EPUB_BYTES.toLong(), streamBuf, isCancelled,
                    )
                    if (expectedSize >= 0L && actualSize != expectedSize) {
                        throw BackupValidationException("Publication size mismatch for $entryName")
                    }
                    if (!expectedSha.equals(actualSha, ignoreCase = true)) {
                        throw BackupValidationException("Publication checksum mismatch for $entryName")
                    }
                    pubRefsMap[bookId] = BackupPublicationRef(bookId, entryName, expectedSha, actualSize)
                }
            }
            val payloadRoot = try {
                BoundedJson(payloadBytes.toString(Charsets.UTF_8), maxValues = MAX_BACKUP_JSON_VALUES).read()
            } catch (e: Exception) {
                throw BackupValidationException("Malformed $PAYLOAD_ENTRY", e)
            }

            val books = parseBooks(payloadRoot["books"] as? List<Any?> ?: emptyList())
            val bookmarks = parseBookmarks(payloadRoot["bookmarks"] as? List<Any?> ?: emptyList())
            if (version >= 2 && (payloadRoot["schemaVersion"] as? BigDecimal)?.compareTo(manifestVersion) != 0) {
                throw BackupValidationException("Backup manifest and library schema versions do not match")
            }
            val annotations = parseAnnotations(payloadRoot["annotations"] as? List<Any?> ?: emptyList(), version)
            val activity = parseActivity(payloadRoot["readingActivity"] as? List<Any?> ?: emptyList())
            val rawPrefs = payloadRoot["preferences"] as? Map<String, Any?> ?: emptyMap()
            val safePrefs = filterSafePreferences(rawPrefs)
            val collections = parseCollections(payloadRoot["collections"] as? List<Any?> ?: emptyList())
            val bookCollections = parseBookCollections(payloadRoot["bookCollections"] as? List<Any?> ?: emptyList())
            val userMetadata = parseUserMetadata(payloadRoot["userMetadata"] as? List<Any?> ?: emptyList())
            val savedViews = parseSavedViews(payloadRoot["savedViews"] as? List<Any?> ?: emptyList())

            val counts = manifestRoot["counts"] as? Map<String, Any?> ?: emptyMap()
            val manifest = BackupManifest(
                schemaVersion = version,
                format = format,
                createdAt = (manifestRoot["createdAt"] as? String).orEmpty(),
                appVersion = (manifestRoot["appVersion"] as? String).orEmpty(),
                includePublications = (manifestRoot["includePublications"] as? Boolean) ?: false,
                excluded = (manifestRoot["excluded"] as? List<Any?>)?.mapNotNull { it as? String } ?: DOCUMENTED_EXCLUSIONS,
                payloadSha256 = expectedPayloadSha,
                bookCount = (counts["books"] as? Number)?.toInt() ?: books.size,
                bookmarkCount = (counts["bookmarks"] as? Number)?.toInt() ?: bookmarks.size,
                annotationCount = (counts["annotations"] as? Number)?.toInt() ?: annotations.size,
                activityDayCount = (counts["readingActivityDays"] as? Number)?.toInt() ?: activity.size,
                publications = pubRefsMap,
                collectionCount = (counts["collections"] as? Number)?.toInt() ?: collections.size,
                userMetadataCount = (counts["userMetadata"] as? Number)?.toInt() ?: userMetadata.size,
                savedViewCount = (counts["savedViews"] as? Number)?.toInt() ?: savedViews.size,
            )

            return ParsedArchive(
                manifest = manifest,
                books = books,
                bookmarks = bookmarks,
                annotations = annotations,
                activity = activity,
                preferences = safePrefs,
                collections = collections,
                bookCollections = bookCollections,
                userMetadata = userMetadata,
                savedViews = savedViews,
            )
        }
    }

    private fun readZipEntryBounded(zf: ZipFile, entry: ZipEntry, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        try {
            zf.getInputStream(entry).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) {
                        throw BackupValidationException("Archive entry ${entry.name} exceeds size limit")
                    }
                    out.write(buf, 0, n)
                }
            }
        } catch (e: BackupValidationException) {
            throw e
        } catch (e: Exception) {
            throw BackupValidationException("Failed to read archive entry ${entry.name}", e)
        }
        return out.toByteArray()
    }

    private fun validateZipEntryStreamBounded(
        zf: ZipFile,
        entry: ZipEntry,
        maxBytes: Long,
        buf: ByteArray,
        isCancelled: () -> Boolean,
    ): Pair<Long, String> {
        val md = MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
            zf.getInputStream(entry).use { input ->
                while (true) {
                    if (isCancelled()) throw BackupCancelledException()
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) {
                        throw BackupValidationException("Archive entry ${entry.name} exceeds size limit")
                    }
                    md.update(buf, 0, n)
                }
            }
        } catch (e: BackupCancelledException) {
            throw e
        } catch (e: BackupValidationException) {
            throw e
        } catch (e: Exception) {
            throw BackupValidationException("Failed to read archive entry ${entry.name}", e)
        }
        return total to digestToHex(md.digest())
    }

    private fun installStreamedPublication(
        zf: ZipFile,
        txn: LibraryBackupTxn,
        bookId: String,
        fileName: String,
        ref: BackupPublicationRef,
        isCancelled: () -> Boolean,
    ) {
        val zEntry = zf.getEntry(ref.entryName)
            ?: throw BackupValidationException("Partial archive: missing declared publication entry ${ref.entryName}")
        txn.installPublicationStream(bookId, fileName, ref.sizeBytes, ref.sha256) {
            val raw = zf.getInputStream(zEntry)
            object : InputStream() {
                private var totalRead = 0L
                override fun read(): Int {
                    if (isCancelled()) throw BackupCancelledException()
                    val b = raw.read()
                    if (b >= 0) {
                        totalRead++
                        if (totalRead > MAX_EPUB_BYTES.toLong()) {
                            throw BackupValidationException("Archive entry ${ref.entryName} exceeds size limit")
                        }
                    }
                    return b
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (isCancelled()) throw BackupCancelledException()
                    val n = raw.read(b, off, len)
                    if (n > 0) {
                        totalRead += n
                        if (totalRead > MAX_EPUB_BYTES.toLong()) {
                            throw BackupValidationException("Archive entry ${ref.entryName} exceeds size limit")
                        }
                    }
                    return n
                }
                override fun close() = raw.close()
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseBooks(raw: List<Any?>): List<BackupBookEntry> = raw.mapNotNull { item ->
        val m = item as? Map<String, Any?> ?: return@mapNotNull null
        val id = (m["id"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        BackupBookEntry(
            id = id,
            contentSha256 = (m["contentSha256"] as? String)?.takeIf { it.isNotBlank() },
            title = (m["title"] as? String).orEmpty(),
            author = (m["author"] as? String).orEmpty(),
            description = (m["description"] as? String).orEmpty(),
            language = (m["language"] as? String)?.ifBlank { "uk" } ?: "uk",
            fileName = (m["fileName"] as? String)?.ifBlank { "$id.epub" } ?: "$id.epub",
            chapterCount = (m["chapterCount"] as? Number)?.toInt()?.coerceAtLeast(1) ?: 1,
            lastChapterIndex = (m["lastChapterIndex"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0,
            lastBlockIndex = (m["lastBlockIndex"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0,
            status = ReadingStatus.fromCode(m["status"] as? String),
            tags = (m["tags"] as? String).orEmpty(),
            readingTimeSec = (m["readingTimeSec"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L,
            addedAtMs = (m["addedAtMs"] as? Number)?.toLong() ?: 0L,
            lastReadAtMs = (m["lastReadAtMs"] as? Number)?.toLong() ?: 0L,
            spineHrefs = (m["spineHrefs"] as? List<Any?>)?.mapNotNull { it as? String } ?: emptyList(),
            sourceSha256 = (m["sourceSha256"] as? String)?.takeIf { it.isNotBlank() },
            sourceCharset = normalizeSourceCharset(m["sourceCharset"] as? String),
            audiobookCheckpoint = parseAudiobookCheckpoint(m["audiobookCheckpoint"] as? Map<String, Any?>),
        )
    }

    private fun parseAudiobookCheckpoint(raw: Map<String, Any?>?): BackupAudiobookCheckpoint? {
        if (raw == null) return null
        val globalPos = (raw["globalPositionMs"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: return null
        val chapterIdx = (raw["chapterIndex"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0
        val trackIdx = (raw["trackIndex"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0
        val trackLocalMs = (raw["trackLocalMs"] as? Number)?.toLong() ?: -1L
        val speed = (raw["playbackSpeed"] as? Number)?.toFloat()?.takeIf { it.isFinite() && it > 0f } ?: 1.0f
        val updatedAtMs = (raw["updatedAtMs"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
        val completed = raw["completed"] as? Boolean ?: false
        return BackupAudiobookCheckpoint(
            globalPositionMs = globalPos,
            chapterIndex = chapterIdx,
            trackIndex = trackIdx,
            trackLocalMs = trackLocalMs,
            playbackSpeed = speed,
            updatedAtMs = updatedAtMs,
            completed = completed,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseBookmarks(raw: List<Any?>): List<BackupBookmarkEntry> = raw.mapNotNull { item ->
        val m = item as? Map<String, Any?> ?: return@mapNotNull null
        val bookId = (m["bookId"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        BackupBookmarkEntry(
            bookId = bookId,
            bookContentSha256 = (m["bookContentSha256"] as? String)?.takeIf { it.isNotBlank() },
            chapterIndex = (m["chapterIndex"] as? Number)?.toInt() ?: 0,
            blockIndex = (m["blockIndex"] as? Number)?.toInt() ?: 0,
            excerpt = (m["excerpt"] as? String).orEmpty(),
            createdAtMs = (m["createdAtMs"] as? Number)?.toLong() ?: 0L,
            locatorJson = (m["locatorJson"] as? String)?.takeIf { it.isNotBlank() },
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseAnnotations(raw: List<Any?>, schemaVersion: Int): List<BackupAnnotationEntry> {
        val seen = HashSet<BackupAnnotationSyncIdentity>()
        return raw.mapNotNull { item ->
            val m = item as? Map<String, Any?> ?: return@mapNotNull null
            val bookId = (m["bookId"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val created = (m["createdAtMs"] as? Number)?.toLong() ?: 0L
            val updated = (m["updatedAtMs"] as? Number)?.toLong() ?: created
            val identity = if (schemaVersion >= 2 && m.containsKey("syncIdentity")) {
                val data = m["syncIdentity"] as? Map<*, *>
                val parsed = BackupAnnotationSyncIdentity.of(data?.get("ownerScope") as? String, data?.get("syncId") as? String)
                    ?: throw BackupValidationException("Invalid annotation sync identity")
                if (!seen.add(parsed)) throw BackupValidationException("Duplicate annotation sync identity")
                parsed
            } else null
            BackupAnnotationEntry(
                bookId = bookId,
                bookContentSha256 = (m["bookContentSha256"] as? String)?.takeIf { it.isNotBlank() },
                kind = AnnotationKind.fromCode(m["kind"] as? String),
                colorHex = (m["colorHex"] as? String).let { spec -> AnnotationStyle.encode(spec.orEmpty(), AnnotationStyle.fromColorSpec(spec)) },
                noteText = (m["noteText"] as? String).orEmpty(),
                quote = (m["quote"] as? String).orEmpty(),
                spineIndex = (m["spineIndex"] as? Number)?.toInt() ?: 0,
                blockIndex = (m["blockIndex"] as? Number)?.toInt() ?: 0,
                startOffset = (m["startOffset"] as? Number)?.toInt() ?: 0,
                endOffset = (m["endOffset"] as? Number)?.toInt() ?: 0,
                locatorJson = (m["locatorJson"] as? String)?.takeIf { it.isNotBlank() },
                createdAtMs = created,
                updatedAtMs = updated,
                syncIdentity = identity,
            )
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseActivity(raw: List<Any?>): List<BackupActivityEntry> = raw.mapNotNull { item ->
        val m = item as? Map<String, Any?> ?: return@mapNotNull null
        val dayKey = (m["dayKey"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val readingSec = (m["readingSeconds"] as? Number)?.toLong()?.coerceAtLeast(0L)
        val listeningSec = (m["listeningSeconds"] as? Number)?.toLong()?.coerceAtLeast(0L)
        val rawSec = (m["seconds"] as? Number)?.toLong()?.coerceAtLeast(0L)
        val effectiveSec = rawSec ?: if (readingSec != null || listeningSec != null) {
            (readingSec ?: 0L) + (listeningSec ?: 0L)
        } else 0L
        BackupActivityEntry(
            dayKey = dayKey,
            seconds = effectiveSec,
            pages = (m["pages"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L,
            readingSeconds = readingSec,
            listeningSeconds = listeningSec,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseCollections(raw: List<Any?>): List<LibraryCollection> = raw.mapNotNull { item ->
        val m = item as? Map<String, Any?> ?: return@mapNotNull null
        val id = (m["id"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val name = (m["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val created = (m["createdAtMs"] as? Number)?.toLong() ?: 0L
        val updated = (m["updatedAtMs"] as? Number)?.toLong() ?: created
        LibraryCollection(id = id, name = name, createdAtMs = created, updatedAtMs = updated)
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseBookCollections(raw: List<Any?>): List<BackupBookCollectionEntry> = raw.mapNotNull { item ->
        val m = item as? Map<String, Any?> ?: return@mapNotNull null
        val cid = (m["collectionId"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val bid = (m["bookId"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        BackupBookCollectionEntry(
            collectionId = cid,
            bookId = bid,
            bookContentSha256 = (m["bookContentSha256"] as? String)?.takeIf { it.isNotBlank() },
            addedAtMs = (m["addedAtMs"] as? Number)?.toLong() ?: 0L,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseUserMetadata(raw: List<Any?>): List<BackupUserMetadataEntry> = raw.mapNotNull { item ->
        val m = item as? Map<String, Any?> ?: return@mapNotNull null
        val bid = (m["bookId"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        BackupUserMetadataEntry(
            bookId = bid,
            bookContentSha256 = (m["bookContentSha256"] as? String)?.takeIf { it.isNotBlank() },
            titleOverride = m["titleOverride"] as? String,
            authorOverride = m["authorOverride"] as? String,
            descriptionOverride = m["descriptionOverride"] as? String,
            seriesName = m["seriesName"] as? String,
            seriesIndex = (m["seriesIndex"] as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 },
            seriesIndexCleared = (m["seriesIndexCleared"] as? Boolean) ?: false,
            importedSeriesName = m["importedSeriesName"] as? String,
            importedSeriesIndex = (m["importedSeriesIndex"] as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 },
            updatedAtMs = (m["updatedAtMs"] as? Number)?.toLong() ?: 0L,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseSavedViews(raw: List<Any?>): List<SavedLibraryView> = raw.mapNotNull { item ->
        val m = item as? Map<String, Any?> ?: return@mapNotNull null
        val id = (m["id"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val name = (m["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val created = (m["createdAtMs"] as? Number)?.toLong() ?: 0L
        val updated = (m["updatedAtMs"] as? Number)?.toLong() ?: created
        SavedLibraryView(
            id = id,
            name = name,
            searchQuery = (m["searchQuery"] as? String).orEmpty(),
            statusFilter = (m["statusFilter"] as? String)?.ifBlank { "ALL" } ?: "ALL",
            collectionId = (m["collectionId"] as? String)?.takeIf { it.isNotBlank() },
            seriesFilter = (m["seriesFilter"] as? String)?.takeIf { it.isNotBlank() },
            sortBy = (m["sortBy"] as? String)?.ifBlank { LibrarySortMode.RECENT } ?: LibrarySortMode.RECENT,
            createdAtMs = created,
            updatedAtMs = updated,
        )
    }

    private fun serializeManifest(m: BackupManifest): String = buildString {
        append("{\n")
        append("  \"schemaVersion\": ").append(m.schemaVersion).append(",\n")
        append("  \"format\": ").append(jStr(m.format)).append(",\n")
        append("  \"createdAt\": ").append(jStr(m.createdAt)).append(",\n")
        append("  \"appVersion\": ").append(jStr(m.appVersion)).append(",\n")
        append("  \"includePublications\": ").append(m.includePublications).append(",\n")
        append("  \"payloadSha256\": ").append(jStr(m.payloadSha256)).append(",\n")
        append("  \"excluded\": [").append(m.excluded.joinToString(", ") { jStr(it) }).append("],\n")
        append("  \"counts\": {\n")
        append("    \"books\": ").append(m.bookCount).append(",\n")
        append("    \"bookmarks\": ").append(m.bookmarkCount).append(",\n")
        append("    \"annotations\": ").append(m.annotationCount).append(",\n")
        append("    \"readingActivityDays\": ").append(m.activityDayCount).append(",\n")
        append("    \"collections\": ").append(m.collectionCount).append(",\n")
        append("    \"userMetadata\": ").append(m.userMetadataCount).append(",\n")
        append("    \"savedViews\": ").append(m.savedViewCount).append(",\n")
        append("    \"publicationsIncluded\": ").append(m.publications.size).append("\n")
        append("  },\n")
        append("  \"publicationFiles\": {")
        var first = true
        for ((bookId, ref) in m.publications) {
            if (!first) append(',')
            first = false
            append("\n    ").append(jStr(bookId)).append(": {")
            append("\"entryName\": ").append(jStr(ref.entryName))
            append(", \"sha256\": ").append(jStr(ref.sha256))
            append(", \"sizeBytes\": ").append(ref.sizeBytes)
            append("}")
        }
        if (m.publications.isNotEmpty()) append("\n  ")
        append("}\n}\n")
    }

    private fun serializePayload(
        books: List<BackupBookEntry>,
        bookmarks: List<BackupBookmarkEntry>,
        annotations: List<BackupAnnotationEntry>,
        activity: List<BackupActivityEntry>,
        preferences: Map<String, Any>,
        collections: List<LibraryCollection> = emptyList(),
        bookCollections: List<BackupBookCollectionEntry> = emptyList(),
        userMetadata: List<BackupUserMetadataEntry> = emptyList(),
        savedViews: List<SavedLibraryView> = emptyList(),
    ): String = buildString {
        append("{\n  \"schemaVersion\": ").append(SCHEMA_VERSION).append(",\n")
        append("  \"books\": [")
        books.forEachIndexed { idx, b ->
            if (idx > 0) append(',')
            append("\n    {")
            append("\"id\": ").append(jStr(b.id))
            if (!b.contentSha256.isNullOrBlank()) append(", \"contentSha256\": ").append(jStr(b.contentSha256))
            append(", \"title\": ").append(jStr(b.title))
            append(", \"author\": ").append(jStr(b.author))
            append(", \"description\": ").append(jStr(b.description))
            append(", \"language\": ").append(jStr(b.language))
            append(", \"fileName\": ").append(jStr(b.fileName))
            append(", \"chapterCount\": ").append(b.chapterCount)
            append(", \"lastChapterIndex\": ").append(b.lastChapterIndex)
            append(", \"lastBlockIndex\": ").append(b.lastBlockIndex)
            append(", \"status\": ").append(jStr(b.status.code))
            append(", \"tags\": ").append(jStr(b.tags))
            append(", \"readingTimeSec\": ").append(b.readingTimeSec)
            append(", \"addedAtMs\": ").append(b.addedAtMs)
            append(", \"lastReadAtMs\": ").append(b.lastReadAtMs)
            append(", \"spineHrefs\": [").append(b.spineHrefs.joinToString(", ") { jStr(it) }).append("]")
            if (!b.sourceSha256.isNullOrBlank()) append(", \"sourceSha256\": ").append(jStr(b.sourceSha256))
            normalizeSourceCharset(b.sourceCharset)?.let { cs ->
                append(", \"sourceCharset\": ").append(jStr(cs))
            }
            b.audiobookCheckpoint?.let { cp ->
                append(", \"audiobookCheckpoint\": {")
                append("\"globalPositionMs\": ").append(cp.globalPositionMs.coerceAtLeast(0L))
                append(", \"chapterIndex\": ").append(cp.chapterIndex.coerceAtLeast(0))
                append(", \"trackIndex\": ").append(cp.trackIndex.coerceAtLeast(0))
                append(", \"trackLocalMs\": ").append(cp.trackLocalMs)
                append(", \"playbackSpeed\": ").append(cp.playbackSpeed)
                append(", \"updatedAtMs\": ").append(cp.updatedAtMs.coerceAtLeast(0L))
                append(", \"completed\": ").append(cp.completed)
                append("}")
            }
            append("}")
        }
        if (books.isNotEmpty()) append("\n  ")
        append("],\n  \"bookmarks\": [")
        bookmarks.forEachIndexed { idx, bm ->
            if (idx > 0) append(',')
            append("\n    {")
            append("\"bookId\": ").append(jStr(bm.bookId))
            if (!bm.bookContentSha256.isNullOrBlank()) append(", \"bookContentSha256\": ").append(jStr(bm.bookContentSha256))
            append(", \"chapterIndex\": ").append(bm.chapterIndex)
            append(", \"blockIndex\": ").append(bm.blockIndex)
            append(", \"excerpt\": ").append(jStr(bm.excerpt))
            append(", \"createdAtMs\": ").append(bm.createdAtMs)
            if (!bm.locatorJson.isNullOrBlank()) append(", \"locatorJson\": ").append(jStr(bm.locatorJson))
            append("}")
        }
        if (bookmarks.isNotEmpty()) append("\n  ")
        append("],\n  \"annotations\": [")
        annotations.forEachIndexed { idx, a ->
            if (idx > 0) append(',')
            append("\n    {")
            append("\"bookId\": ").append(jStr(a.bookId))
            if (!a.bookContentSha256.isNullOrBlank()) append(", \"bookContentSha256\": ").append(jStr(a.bookContentSha256))
            append(", \"kind\": ").append(jStr(a.kind.code))
            append(", \"colorHex\": ").append(jStr(a.colorHex))
            append(", \"noteText\": ").append(jStr(a.noteText))
            append(", \"quote\": ").append(jStr(a.quote))
            append(", \"spineIndex\": ").append(a.spineIndex)
            append(", \"blockIndex\": ").append(a.blockIndex)
            append(", \"startOffset\": ").append(a.startOffset)
            append(", \"endOffset\": ").append(a.endOffset)
            if (!a.locatorJson.isNullOrBlank()) append(", \"locatorJson\": ").append(jStr(a.locatorJson))
            append(", \"createdAtMs\": ").append(a.createdAtMs)
            append(", \"updatedAtMs\": ").append(a.updatedAtMs)
            a.syncIdentity?.let {
                append(", \"syncIdentity\": {\"ownerScope\": ").append(jStr(it.ownerScope))
                append(", \"syncId\": ").append(jStr(it.syncId)).append("}")
            }
            append("}")
        }
        if (annotations.isNotEmpty()) append("\n  ")
        append("],\n  \"readingActivity\": [")
        activity.forEachIndexed { idx, act ->
            if (idx > 0) append(',')
            append("\n    {\"dayKey\": ").append(jStr(act.dayKey))
            append(", \"seconds\": ").append(act.seconds)
            append(", \"pages\": ").append(act.pages)
            act.readingSeconds?.let { append(", \"readingSeconds\": ").append(it.coerceAtLeast(0L)) }
            act.listeningSeconds?.let { append(", \"listeningSeconds\": ").append(it.coerceAtLeast(0L)) }
            append("}")
        }
        if (activity.isNotEmpty()) append("\n  ")
        append("],\n  \"preferences\": {")
        var firstPref = true
        for ((k, v) in preferences) {
            if (!firstPref) append(',')
            firstPref = false
            append("\n    ").append(jStr(k)).append(": ")
            when (v) {
                is Boolean -> append(v)
                is Int, is Long -> append(v)
                is Float, is Double -> append(v)
                else -> append(jStr(v.toString()))
            }
        }
        if (preferences.isNotEmpty()) append("\n  ")
        append("},\n  \"collections\": [")
        collections.forEachIndexed { idx, col ->
            if (idx > 0) append(',')
            append("\n    {\"id\": ").append(jStr(col.id))
            append(", \"name\": ").append(jStr(col.name))
            append(", \"createdAtMs\": ").append(col.createdAtMs)
            append(", \"updatedAtMs\": ").append(col.updatedAtMs).append("}")
        }
        if (collections.isNotEmpty()) append("\n  ")
        append("],\n  \"bookCollections\": [")
        bookCollections.forEachIndexed { idx, bc ->
            if (idx > 0) append(',')
            append("\n    {\"collectionId\": ").append(jStr(bc.collectionId))
            append(", \"bookId\": ").append(jStr(bc.bookId))
            if (!bc.bookContentSha256.isNullOrBlank()) append(", \"bookContentSha256\": ").append(jStr(bc.bookContentSha256))
            append(", \"addedAtMs\": ").append(bc.addedAtMs).append("}")
        }
        if (bookCollections.isNotEmpty()) append("\n  ")
        append("],\n  \"userMetadata\": [")
        userMetadata.forEachIndexed { idx, um ->
            if (idx > 0) append(',')
            append("\n    {\"bookId\": ").append(jStr(um.bookId))
            if (!um.bookContentSha256.isNullOrBlank()) append(", \"bookContentSha256\": ").append(jStr(um.bookContentSha256))
            if (um.titleOverride != null) append(", \"titleOverride\": ").append(jStr(um.titleOverride))
            if (um.authorOverride != null) append(", \"authorOverride\": ").append(jStr(um.authorOverride))
            if (um.descriptionOverride != null) append(", \"descriptionOverride\": ").append(jStr(um.descriptionOverride))
            if (um.seriesName != null) append(", \"seriesName\": ").append(jStr(um.seriesName))
            if (um.seriesIndex != null) append(", \"seriesIndex\": ").append(um.seriesIndex)
            if (um.seriesIndexCleared) append(", \"seriesIndexCleared\": true")
            if (um.importedSeriesName != null) append(", \"importedSeriesName\": ").append(jStr(um.importedSeriesName))
            if (um.importedSeriesIndex != null) append(", \"importedSeriesIndex\": ").append(um.importedSeriesIndex)
            append(", \"updatedAtMs\": ").append(um.updatedAtMs).append("}")
        }
        if (userMetadata.isNotEmpty()) append("\n  ")
        append("],\n  \"savedViews\": [")
        savedViews.forEachIndexed { idx, sv ->
            if (idx > 0) append(',')
            append("\n    {\"id\": ").append(jStr(sv.id))
            append(", \"name\": ").append(jStr(sv.name))
            append(", \"searchQuery\": ").append(jStr(sv.searchQuery))
            append(", \"statusFilter\": ").append(jStr(sv.statusFilter))
            if (!sv.collectionId.isNullOrBlank()) append(", \"collectionId\": ").append(jStr(sv.collectionId))
            if (!sv.seriesFilter.isNullOrBlank()) append(", \"seriesFilter\": ").append(jStr(sv.seriesFilter))
            append(", \"sortBy\": ").append(jStr(sv.sortBy))
            append(", \"createdAtMs\": ").append(sv.createdAtMs)
            append(", \"updatedAtMs\": ").append(sv.updatedAtMs).append("}")
        }
        if (savedViews.isNotEmpty()) append("\n  ")
        append("]\n}\n")
    }

    private fun sanitizeEntryId(id: String): String =
        id.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "book" }

    internal fun serializeSafePreferencesJson(preferences: Map<String, Any>): String = buildString {
        val safe = filterSafePreferences(preferences)
        append('{')
        var first = true
        for ((k, v) in safe) {
            if (!first) append(',')
            first = false
            append(jStr(k)).append(':')
            when (v) {
                is Boolean -> append(v)
                is Int, is Long -> append(v)
                is Float, is Double -> append(v)
                else -> append(jStr(v.toString()))
            }
        }
        append('}')
    }

    internal fun parseSafePreferencesJson(json: String): Map<String, Any> {
        val parsed = BoundedJson(json).read()
        return filterSafePreferences(parsed)
    }

    internal fun sha256Hex(bytes: ByteArray): String =
        digestToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    internal fun digestToHex(digest: ByteArray): String {
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) hex.append(((b.toInt() ushr 4) and 0xF).toString(16)).append((b.toInt() and 0xF).toString(16))
        return hex.toString()
    }

    private fun isoUtc(ms: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(ms))
    }

    private fun jStr(v: String): String = buildString(v.length + 2) {
        append('"')
        for (ch in v) when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) append("\\u").append(ch.code.toString(16).padStart(4, '0')) else append(ch)
        }
        append('"')
    }
}
