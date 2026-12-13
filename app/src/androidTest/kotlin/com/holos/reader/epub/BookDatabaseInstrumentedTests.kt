package com.holos.reader.epub

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.SystemClock
import com.holos.reader.remote.ReaderCapabilities
import com.holos.reader.remote.ReaderOrigin
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.remote.ReaderSyncCapability
import com.holos.reader.remote.ReaderSyncCoordinator
import com.holos.reader.remote.ReaderVoice
import com.holos.reader.remote.SqliteSyncBookStore
import com.holos.reader.remote.SyncConflictRecord
import com.holos.reader.remote.SyncConflictResolution
import com.holos.reader.remote.SyncEntityType
import com.holos.reader.remote.SyncOp
import com.holos.reader.remote.SyncPullResponse
import com.holos.reader.remote.SyncPushResponse
import com.holos.reader.remote.SyncRemoteEvent
import com.holos.reader.remote.SyncTransport
import com.holos.reader.remote.SyncWireCodec
import com.holos.reader.tts.ProgressEvent
import com.holos.reader.web.FeedStore
import com.holos.reader.web.WebArticles
import com.holos.reader.web.WebFeeds
import com.holos.reader.web.WebImportException
import com.holos.reader.web.WebProblem
import com.holos.reader.ui.LibraryImportSession
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Real SQLite, ContentResolver and EPUB parser checks; all book data is synthetic and isolated. */
object BookDatabaseInstrumentedTests {
    data class Case(val name: String, val run: () -> Unit)

    fun cases(context: Context): List<Case> {
        fun case(name: String, body: (Fixture) -> Unit) = Case(name) { Fixture(context).use(body) }
        return listOf(
            case("validUriImportDeduplicatesAndIndexes", ::validUriImportDeduplicatesAndIndexes),
            case("reviewedWebArticleCreatesOneOfflineBookPerContent", ::reviewedWebArticleCreatesOneOfflineBookPerContent),
            case("feedFormatsAndReadStateSurviveRefreshAndRestart", ::feedFormatsAndReadStateSurviveRefreshAndRestart),
            case("malformedInputsLeaveTheLibraryUnchanged", ::malformedInputsLeaveTheLibraryUnchanged),
            case("cancellationDuringAcquiredCopyRemovesStaging", ::cancellationDuringAcquiredCopyRemovesStaging),
            case("batchCancellationIsDistinctFromFailure", ::batchCancellationIsDistinctFromFailure),
            case("detachedReimportPreservesIdentityAndProgress", ::detachedReimportPreservesIdentityAndProgress),
            case("explicitRelinkRejectsMismatchAndRestoresOriginal", ::explicitRelinkRejectsMismatchAndRestoresOriginal),
            case("concurrentIdenticalImportsCreateOneBook", ::concurrentIdenticalImportsCreateOneBook),
            case("freshAndUpgradedLibrariesKeepTheContentHashIndex", ::freshAndUpgradedLibrariesKeepTheContentHashIndex),
            case("version16SyncConflictsKeepLegacyDataAndPersistVerifiedDestination", ::version16SyncConflictsKeepLegacyDataAndPersistVerifiedDestination),
            case("syncConflictResolutionRollsBackWhenCopyCannotQueue", ::syncConflictResolutionRollsBackWhenCopyCannotQueue),
            case("version3ReimportRetainsBookPositionAndBookmark", ::version3ReimportRetainsBookPositionAndBookmark),
            case("sameLengthDifferentEpubDoesNotClaimLegacyIdentity", ::sameLengthDifferentEpubDoesNotClaimLegacyIdentity),
            case("detachedVersion3RelinkRequiresMatchingSpineAndConfirmation", ::detachedVersion3RelinkRequiresMatchingSpineAndConfirmation),
            case("reconcilesGeneratedTocWithoutChangingIdenticallyNamedAuthoredTitles", ::reconcilesGeneratedTocWithoutChangingIdenticallyNamedAuthoredTitles),
            case("v13ToV14ToV15AndFeedV1ToV2UpgradePreservesBookmarksNotesCollectionsAndFeeds", ::v13ToV14ToV15AndFeedV1ToV2UpgradePreservesBookmarksNotesCollectionsAndFeeds),
            case("scopedPositionStartsAtZeroAndRetainsSeparateRevisionsAfterReopen", ::scopedPositionStartsAtZeroAndRetainsSeparateRevisionsAfterReopen),
            case("ordinaryEpubImportReplaysDeferredNoteWithoutNetwork", ::ordinaryEpubImportReplaysDeferredNoteWithoutNetwork),
        )
    }

    private fun version16SyncConflictsKeepLegacyDataAndPersistVerifiedDestination(f: Fixture) {
        val book = f.importBook()
        val v16 = f.db.writableDatabase
        v16.execSQL("DROP TABLE sync_conflicts")
        v16.execSQL("DROP TABLE sync_scoped_position_revisions")
        v16.execSQL("DROP TABLE sync_scoped_entity_revisions")
        v16.execSQL("""
            CREATE TABLE sync_conflicts (
                id INTEGER PRIMARY KEY AUTOINCREMENT, entity_type TEXT NOT NULL,
                sync_id TEXT NOT NULL, book_id TEXT NOT NULL,
                local_json TEXT NOT NULL, remote_json TEXT NOT NULL,
                remote_device_label TEXT NOT NULL DEFAULT '',
                remote_updated_at_ms INTEGER NOT NULL DEFAULT 0,
                server_revision INTEGER NOT NULL DEFAULT 0,
                resolved INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL
            )
        """)
        v16.execSQL(
            """
            INSERT INTO sync_conflicts
                (entity_type, sync_id, book_id, local_json, remote_json, created_at_ms)
            VALUES ('annotation', 'ann-legacy', ?, ?, '{}', 1)
            """,
            arrayOf(book.id, """{"noteText":"Preserved local edit"}"""),
        )
        v16.version = 16
        f.reopenDatabase()

        val legacy = SyncLocalStore.listUnresolvedConflicts(f.db.readableDatabase).single()
        equal("ann-legacy", legacy.syncId, "Upgrade preserves unresolved conflict identity")
        ensure("Preserved local edit" in legacy.localJson, "Upgrade preserves unsent edit")
        val scope = ReaderSyncCoordinator.computeLogScope("https://fixture.invalid", "multi-owner-v1", "owner-a")
        equal(0L, SyncLocalStore.getPositionRevisionForSyncId(f.db.readableDatabase, "pos:fixture", scope),
            "Upgraded libraries have an empty position revision baseline for a verified destination")
        equal(0L, SyncLocalStore.getScopedEntityRevision(f.db.readableDatabase, SyncEntityType.ANNOTATION, legacy.syncId, scope),
            "A legacy conflict cannot establish a scoped annotation baseline")
        val inserted = SyncLocalStore.recordConflict(f.db.writableDatabase, legacy.copy(
            id = 0,
            syncId = "ann-scoped",
            destinationScope = scope,
        ))
        ensure(inserted > 0, "Scoped conflict writes must succeed after a v16 upgrade")

        f.reopenDatabase()
        val conflicts = SyncLocalStore.listUnresolvedConflicts(f.db.readableDatabase).associateBy { it.syncId }
        equal("default", conflicts.getValue("ann-legacy").destinationScope, "Upgrade does not infer legacy owner")
        equal(scope, conflicts.getValue("ann-scoped").destinationScope, "Verified destination survives restart")
    }

    private fun syncConflictResolutionRollsBackWhenCopyCannotQueue(f: Fixture) {
        val book = f.importBook()
        val scope = ReaderSyncCoordinator.computeLogScope("https://fixture.invalid", "multi-owner-v1", "owner-a")
        val otherScope = ReaderSyncCoordinator.computeLogScope("https://fixture.invalid", "multi-owner-v1", "owner-b")
        val syncId = "ann-shared"
        val conflictStore = SqliteSyncBookStore(f.db)
        conflictStore.upsertScopedAnnotation(
            scope, syncId, book.id, AnnotationKind.NOTE, "#FDE047", "Local edit", "Q", 0, 0, 0, 1, null, 1L, 100L,
        )
        conflictStore.upsertScopedAnnotation(
            otherScope, syncId, book.id, AnnotationKind.NOTE, "#FDE047", "Other owner's edit", "Q", 0, 0, 0, 1, null, 1L, 100L,
        )
        conflictStore.recordConflict(
            SyncConflictRecord(
                entityType = SyncEntityType.ANNOTATION,
                syncId = syncId,
                bookId = book.id,
                localJson = """{"op":"upsert","editionGroupId":"work:fixture","payload":{"kind":"note","noteText":"Local edit","quote":"Q","endOffset":1}}""",
                remoteJson = """{"deleted":true,"payload":{}}""",
                serverRevision = 2L,
                remoteUpdatedAtMs = 200L,
                destinationScope = scope,
            ),
        )
        fun noteFor(ownerScope: String, id: String): String? =
            f.db.readableDatabase.rawQuery(
                "SELECT note_text FROM annotations WHERE sync_owner_scope = ? AND sync_id = ?",
                arrayOf(ownerScope, id),
            ).use { if (it.moveToFirst()) it.getString(0) else null }

        fun tombstoneFor(ownerScope: String): Long = SyncLocalStore.getScopedEntityRevision(
            f.db.readableDatabase, SyncEntityType.ANNOTATION, syncId, ownerScope, deletedOnly = true,
        )

        val displayed = conflictStore.listUnresolvedConflicts().single()
        val transport = object : SyncTransport {
            override fun pushEvents(bodyJson: String): SyncPushResponse = error("Resolution must not send")
            override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse = error("Resolution must not send")
        }
        val coordinator = ReaderSyncCoordinator("dev-fixture", "Fixture", conflictStore, { scope }) { transport }
        f.db.writableDatabase.execSQL(
            "CREATE TRIGGER reject_copy BEFORE INSERT ON sync_outbox BEGIN SELECT RAISE(ABORT, 'fixture rejects copy'); END",
        )
        val failure = runCatching { coordinator.resolveConflict(displayed, SyncConflictResolution.KEEP_BOTH) }.exceptionOrNull()
        ensure(failure is SQLiteException, "Failed copy enqueue must surface a SQLite write failure")
        equal("Local edit", noteFor(scope, syncId), "Original annotation must survive rollback")
        equal(2, f.db.listAnnotations(book.id).size, "Failed resolution must not leave a copy")
        equal(0L, tombstoneFor(scope), "Tombstone must roll back")
        equal(displayed, conflictStore.listUnresolvedConflicts().single(), "Conflict must remain unresolved")
        ensure(conflictStore.listOutbox(64, scope).isEmpty(), "Failed resolution must not queue a copy")

        f.db.writableDatabase.execSQL("DROP TRIGGER reject_copy")
        f.reopenDatabase()
        val reopenedStore = SqliteSyncBookStore(f.db)
        val reopened = ReaderSyncCoordinator("dev-fixture", "Fixture", reopenedStore, { scope }) { transport }
        ensure(reopened.resolveConflict(displayed, SyncConflictResolution.KEEP_BOTH), "Persisted conflict must be retryable")
        ensure(!reopened.resolveConflict(displayed, SyncConflictResolution.KEEP_BOTH), "A stale card must not resolve twice")
        ensure(noteFor(scope, syncId) == null, "Accepting deletion removes the original annotation")
        equal(2L, tombstoneFor(scope), "Accepted tombstone revision persists")
        equal("Other owner's edit", noteFor(otherScope, syncId), "An identical sync ID in another log must be unaffected")
        equal(0L, tombstoneFor(otherScope), "Accepting deletion cannot create another owner's tombstone")
        val copy = reopenedStore.listOutbox(64, scope).single()
        equal(SyncOp.UPSERT, copy.op, "The local copy is a new upsert")
        ensure(copy.syncId != syncId, "The local copy must not resurrect the deleted sync identity")
        equal("Local edit", noteFor(scope, copy.syncId), "Original local text survives in the copy")
    }

    private fun reviewedWebArticleCreatesOneOfflineBookPerContent(f: Fixture) {
        val source = URI("https://example.invalid/novel?chapter=1")
        val html = """<html lang="en"><body><article><h1>Chapter</h1>
            <p>A long example paragraph makes it through extraction and into an offline book.</p>
            <p>Drop this paragraph from the review.</p></article></body></html>"""
        val article = WebArticles.parseHtml(html.byteInputStream(), source)
        val selected = article.blocks.dropLast(1)
        val (book, duplicate) = f.db.importReviewedArticle(article, "Edited chapter", selected)
        ensure(!duplicate, "The first article should create a book")
        val (same, again) = f.db.importReviewedArticle(article.copy(source = URI("https://alias.invalid/novel")), "Other title", selected)
        ensure(again && book.id == same.id, "Identical reviewed content must retain existing book identity")
        equal("Edited chapter", same.title, "Duplicate must not overwrite title")
        f.reopenDatabase()
        val epub = f.db.getBookFile(checkNotNull(f.db.getBook(book.id)))
        val spine = f.db.getSpineItem(book.id, 0) ?: error("Missing article spine")
        EpubSession(epub).use { session ->
            val text = checkNotNull(session.borrowZip { EpubStreamingParser.parseChapterWithAnchors(it, spine) })
                .blocks.joinToString(" ") { it.text }
            ensure("into an offline book" in text && "Drop this paragraph" !in text, "Offline EPUB must match the reviewed content")
        }
    }

    private fun feedFormatsAndReadStateSurviveRefreshAndRestart(f: Fixture) {
        val source = URI("https://example.invalid/feed")
        val rss = """<rss version="2.0" xmlns:content="http://purl.org/rss/1.0/modules/content/"><channel>
            <title>Sample</title><item><title>First</title><guid>a</guid>
            <content:encoded><![CDATA[<p>A saved feed paragraph.</p>]]></content:encoded></item>
            <item><title>Second</title><link>https://example.invalid/two</link></item></channel></rss>"""
        val atom = """<feed xmlns="http://www.w3.org/2005/Atom"><title>Sample Atom</title><entry><id>a</id>
            <title>First</title><content type="text">A feed paragraph.</content></entry></feed>"""
        val parsed = WebFeeds.parseDocument(rss.encodeToByteArray(), source, "application/rss+xml")
        val related = WebFeeds.parseDocument(atom.encodeToByteArray(), source, "application/atom+xml")
        equal(2, parsed.entries.size, "RSS entries")
        equal("A feed paragraph.", related.entries.single().body, "Atom text content")
        val declaration = """<!DOCTYPE rss [<!ENTITY x SYSTEM "https://example.invalid/entity">]>"""
        ensure(runCatching {
            WebFeeds.parseDocument((declaration + rss).encodeToByteArray(), source, "application/rss+xml")
        }.exceptionOrNull() is WebImportException, "External XML entity declarations must be rejected")
        FeedStore(f.testContext).use { store ->
            store.add(source, parsed)
            val feed = store.sources().single()
            val rows = store.entries(feed)
            equal(2, feed.unread, "New entries must stay unread after subscribe")
            store.saved(rows.first().ref)
            store.refreshFailed(feed, WebProblem.TIMEOUT)
            equal(2, store.entries(feed).size, "An unsuccessful refresh must preserve cached entries")
            store.refreshed(feed, parsed.copy(entries = parsed.entries.reversed()))
        }
        FeedStore(f.testContext).use { store ->
            val feed = store.sources().single()
            val entries = store.entries(feed)
            equal(listOf("Second", "First"), entries.map { it.title }, "Refresh keeps feed ordering")
            ensure(!entries.first().seen && entries.last().seen && entries.last().saved, "Restart must preserve seen and saved state")
            equal("A saved feed paragraph.", store.article(entries.last())?.blocks?.single()?.text, "Saved feed content remains locally readable")
            store.remove(feed)
            ensure(store.sources().isEmpty(), "Unsubscribe removes the feed")
        }
    }

    private fun scopedPositionStartsAtZeroAndRetainsSeparateRevisionsAfterReopen(f: Fixture) {
        val book = f.importBook()
        val syncId = "pos:sqlite-ci"
        val ownerA = com.holos.reader.remote.ReaderSyncCoordinator.computeLogScope(
            "https://a.example", "multi-owner-v1", "alice",
        )
        val ownerB = com.holos.reader.remote.ReaderSyncCoordinator.computeLogScope(
            "https://a.example", "multi-owner-v1", "bob",
        )
        val otherOrigin = com.holos.reader.remote.ReaderSyncCoordinator.computeLogScope(
            "https://b.example", "multi-owner-v1", "alice",
        )
        fun revision(scope: String) =
            SyncLocalStore.getPositionRevisionForSyncId(f.db.readableDatabase, syncId, scope)

        equal(0L, revision(ownerA), "An empty verified log starts at revision zero")
        SyncLocalStore.updatePositionRevisionForSyncId(f.db.writableDatabase, book.id, syncId, 3, null, ownerA)
        equal(0L, revision(ownerB), "A second owner cannot inherit the first owner's revision")
        equal(0L, revision(otherOrigin), "The same owner name on another origin is independent")
        SyncLocalStore.updatePositionRevisionForSyncId(f.db.writableDatabase, book.id, syncId, 1, null, ownerB)

        f.reopenDatabase()
        equal(3L, revision(ownerA), "Opening the original destination resumes its own revision")
        equal(1L, revision(ownerB), "Reopening SQLite preserves the second owner's revision")
        equal(0L, revision(otherOrigin), "Reopening SQLite does not create a baseline for a third destination")
    }

    private fun ordinaryEpubImportReplaysDeferredNoteWithoutNetwork(f: Fixture) {
        val origin = ReaderOrigin.parse("https://sync.example.invalid")
        val endpoint = ReaderServerSettings.Endpoint(origin, "fixture-token")
        val capability = ReaderSyncCapability(1, "/v1/sync", "multi-owner-v1", 64, 262_144, ownerId = "import-owner")
        val settings = ReaderServerSettings(f.testContext)
        val caps = ReaderCapabilities(
            maxTextCodePoints = 2000,
            live = ReaderVoice("fixture", "recipe", "cpu", 24_000, true),
            offline = null,
            sync = capability,
        )
        ensure(settings.saveTested(endpoint, caps, settings.configured()), "Could not store verified sync fixture")
        ensure(settings.enableSync(endpoint), "Could not enable sync for import fixture")

        val epub = f.epub("offline-import.epub", "Deferred note test")
        val digest = sha256(epub.readBytes())
        val scope = ReaderSyncCoordinator.computeLogScope(origin.address, capability.ownerScope, capability.ownerId)
        val edition = SyncWireCodec.editionGroupId("Deferred note test", "Synthetic Author")
        val first = SyncRemoteEvent(
            serverSeq = 1, eventId = "ev-ci-import", deviceId = "other-reader", deviceLabel = "Other Reader",
            entityType = SyncEntityType.ANNOTATION, syncId = "ann-ci-import", bookSha256 = digest,
            editionGroupId = edition, op = SyncOp.UPSERT, revision = 1, clientUpdatedAtMs = 1_000,
            serverReceivedAtMs = 1_000,
            payloadJson = SyncWireCodec.encodeAnnotationPayload(
                "note", "#FDE047", "A note from the deferred log", "Synthetic", 0, 0, 0, 9, null,
            ),
        )
        SyncLocalStore.saveDeferredEvent(f.db.writableDatabase, scope, first)

        val book = f.db.importFromUri(Uri.fromFile(epub), epub.name)
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        while (SyncLocalStore.listDeferredEventsForBook(f.db.readableDatabase, scope, digest, edition).isNotEmpty() &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            SystemClock.sleep(20)
        }
        equal("A note from the deferred log", f.db.listAnnotations(book.id).singleOrNull()?.noteText,
            "The production import callback must replay the stored note on an unreachable server")
    }

    private fun v13ToV14ToV15AndFeedV1ToV2UpgradePreservesBookmarksNotesCollectionsAndFeeds(f: Fixture) {
        // 1. Seed a full library state: book, progress, bookmark, annotation/note, collection, user metadata, saved view
        val book = f.importBook()
        f.db.updateProgress(book.id, 1, 3, addSeconds = 95L, event = ProgressEvent.CHECKPOINT, recordedAtMs = 1_710_000_000_000L)
        f.db.addBookmark(book.id, 1, 3, "Chapter 2 bookmark excerpt")
        val bmId = f.db.listBookmarks(book.id).single().id
        val annId = f.db.addAnnotation(
            BookAnnotation(
                bookId = book.id,
                kind = AnnotationKind.NOTE,
                colorHex = "#FDE047",
                noteText = "Preserved migration note",
                quote = "Синтетичний абзац 3",
                spineIndex = 1,
                blockIndex = 3,
                startOffset = 0,
                endOffset = 10,
            ),
        )
        val col = f.db.createCollection("Sci-Fi Favorites")
        f.db.addBooksToCollection(col.id, listOf(book.id))
        f.db.updateBookUserMetadata(
            bookId = book.id,
            titleOverride = null,
            authorOverride = null,
            descriptionOverride = null,
            seriesName = "Migration Series",
            seriesIndex = 1.0,
        )
        val savedView = f.db.saveLibraryView(
            SavedLibraryView(
                id = "view-migration-1",
                name = "Series Reading",
                collectionId = col.id,
            ),
        )

        // 2. Simulate upgrading from a v13 database (drop v14/v15 tables, set user_version = 13) -> v15
        val sqlite = f.db.writableDatabase
        for (tbl in listOf("vocabulary_entries", "glossary_facts", "glossary_entries", "sync_state", "sync_outbox", "sync_conflicts")) {
            sqlite.execSQL("DROP TABLE IF EXISTS $tbl")
        }
        sqlite.version = 13
        f.reopenDatabase()
        equal(19, f.db.readableDatabase.version, "v13 database must upgrade to current schema (v19)")

        // Verify all v13 user data survived the v13 -> v15 upgrade
        val afterV13 = checkNotNull(f.db.getBook(book.id))
        equal(1, afterV13.lastChapterIndex, "v13->v15 chapter progress")
        equal(3, afterV13.lastBlockIndex, "v13->v15 block progress")
        val bmsAfterV13 = f.db.listBookmarks(book.id)
        equal(1, bmsAfterV13.size, "v13->v15 bookmark count")
        equal(bmId, bmsAfterV13.single().id, "v13->v15 bookmark id")
        equal("Chapter 2 bookmark excerpt", bmsAfterV13.single().excerpt, "v13->v15 bookmark excerpt")
        val annsAfterV13 = f.db.listAnnotations(book.id)
        equal(1, annsAfterV13.size, "v13->v15 annotation count")
        equal(annId, annsAfterV13.single().id, "v13->v15 annotation id")
        equal("Preserved migration note", annsAfterV13.single().noteText, "v13->v15 note text")
        equal(listOf(col.id), f.db.listCollections().map { it.id }, "v13->v15 collections")
        equal(listOf(col.id), f.db.listCollectionIdsForBook(book.id), "v13->v15 book_collections")
        equal("Migration Series", f.db.getUserMetadata(book.id)?.seriesName, "v13->v15 user metadata")
        equal(listOf(savedView.id), f.db.listSavedViews().map { it.id }, "v13->v15 saved views")

        // 3. Seed v14 tables (vocabulary_entries + glossary_entries) and simulate v14 -> v15 upgrade
        val db14 = f.db.writableDatabase
        db14.execSQL(
            """INSERT INTO vocabulary_entries(book_id, edition_key, surface_form, lemma, definition, created_at, updated_at)
               VALUES(?, ?, ?, ?, ?, ?, ?)""",
            arrayOf<Any>(book.id, "ed-1", "світанок", "світанок", "dawn", 1_710_000_000_000L, 1_710_000_000_000L),
        )
        db14.execSQL(
            """INSERT INTO glossary_entries(book_id, edition_key, canonical_name, category, created_at, updated_at)
               VALUES(?, ?, ?, ?, ?, ?)""",
            arrayOf<Any>(book.id, "ed-1", "Тарас", "CHARACTER", 1_710_000_000_000L, 1_710_000_000_000L),
        )
        for (tbl in listOf("sync_state", "sync_outbox", "sync_conflicts")) {
            db14.execSQL("DROP TABLE IF EXISTS $tbl")
        }
        db14.version = 14
        f.reopenDatabase()
        equal(19, f.db.readableDatabase.version, "v14 database must upgrade to current schema (v19)")
        equal(1L, f.count("vocabulary_entries"), "v14->v15 vocabulary entry survived")
        equal(1L, f.count("glossary_entries"), "v14->v15 glossary entry survived")
        equal(0L, f.count("sync_outbox"), "v15 sync_outbox table created")
        equal(0L, f.count("sync_conflicts"), "v15 sync_conflicts table created")
        equal(0L, f.count("sync_state"), "v15 sync_state table created")

        // Verify v15 sync columns exist on books, bookmarks, annotations
        fun colsOf(table: String): Set<String> = f.db.readableDatabase.rawQuery("PRAGMA table_info($table)", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(1)) }
        }
        ensure("sync_position_revision" in colsOf("books") && "sync_position_locator_json" in colsOf("books"), "v15 books sync columns")
        ensure("sync_id" in colsOf("bookmarks") && "sync_revision" in colsOf("bookmarks"), "v15 bookmarks sync columns")
        ensure("sync_id" in colsOf("annotations") && "sync_revision" in colsOf("annotations"), "v15 annotations sync columns")

        // 4. Verify FeedStore v1 -> v2 upgrade preserves sources, entries, and read/saved/failed state
        val feedDbFile = f.testContext.getDatabasePath("reader_feeds_v1_upgrade.db")
        feedDbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(feedDbFile, null).use { v1 ->
            v1.execSQL("""
                CREATE TABLE sources (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    url TEXT NOT NULL UNIQUE,
                    title TEXT NOT NULL,
                    checked_at INTEGER NOT NULL,
                    error TEXT,
                    etag TEXT,
                    modified TEXT
                )
            """)
            v1.execSQL("""
                CREATE TABLE entries (
                    source_id INTEGER NOT NULL REFERENCES sources(id) ON DELETE CASCADE,
                    entry_key TEXT NOT NULL,
                    url TEXT,
                    title TEXT NOT NULL,
                    summary TEXT NOT NULL,
                    body TEXT,
                    html INTEGER NOT NULL,
                    language TEXT NOT NULL,
                    refreshed INTEGER NOT NULL,
                    rank INTEGER NOT NULL,
                    seen INTEGER NOT NULL DEFAULT 0,
                    saved INTEGER NOT NULL DEFAULT 0,
                    failed INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (source_id, entry_key)
                )
            """)
            v1.execSQL("INSERT INTO sources(id, url, title, checked_at) VALUES(1, 'https://example.invalid/serial', 'Legacy Serial', 1710000000000)")
            v1.execSQL("INSERT INTO entries(source_id, entry_key, url, title, summary, body, html, language, refreshed, rank, seen, saved, failed) VALUES(1, 'ch1', 'https://example.invalid/ch1', 'Ch 1', 'S1', '<p>Body 1</p>', 1, 'uk', 1710000000000, 1, 1, 1, 0)")
            v1.execSQL("INSERT INTO entries(source_id, entry_key, url, title, summary, body, html, language, refreshed, rank, seen, saved, failed) VALUES(1, 'ch2', 'https://example.invalid/ch2', 'Ch 2', 'S2', '<p>Body 2</p>', 1, 'uk', 1710000000000, 2, 1, 0, 0)")
            v1.execSQL("INSERT INTO entries(source_id, entry_key, url, title, summary, body, html, language, refreshed, rank, seen, saved, failed) VALUES(1, 'ch3', 'https://example.invalid/ch3', 'Ch 3', 'S3', '<p>Body 3</p>', 1, 'uk', 1710000000000, 3, 0, 0, 1)")
            v1.execSQL("INSERT INTO entries(source_id, entry_key, url, title, summary, body, html, language, refreshed, rank, seen, saved, failed) VALUES(1, 'ch4', 'https://example.invalid/ch4', 'Ch 4', 'S4', '<p>Body 4</p>', 1, 'uk', 1710000000000, 4, 0, 0, 0)")
            v1.version = 1
        }
        FeedStore(f.testContext, "reader_feeds_v1_upgrade.db").use { upgradedFeed ->
            equal(3, upgradedFeed.readableDatabase.version, "FeedStore v1 must upgrade to current schema (v3)")
            val source = upgradedFeed.sources().single()
            equal("Legacy Serial", source.title, "FeedStore v1->v2 source title")
            val entries = upgradedFeed.entries(source)
            equal(listOf("Ch 1", "Ch 2", "Ch 3", "Ch 4"), entries.map { it.title }, "FeedStore v1->v2 entry order preserved")
            ensure(entries[0].saved && entries[0].seen, "FeedStore v1->v2 saved entry preserved")
            ensure(entries[1].seen && !entries[1].saved, "FeedStore v1->v2 seen entry preserved")
            ensure(entries[2].failed, "FeedStore v1->v2 failed entry preserved")
            ensure(!entries[3].seen && !entries[3].saved && !entries[3].failed, "FeedStore v1->v2 unread entry preserved")
        }
    }
    private fun reconcilesGeneratedTocWithoutChangingIdenticallyNamedAuthoredTitles(f: Fixture) {
        fun import(authored: Boolean): BookRecord {
            val bytes = epubBytes(title = if (authored) "Authored" else "Generated", authoredFallbackLabels = authored,
                navigation = authored)
            return ByteArrayInputStream(bytes).use { f.db.importAcquiredEpub(it, "chapter.epub") }
        }
        val authored = import(true)
        val generated = import(false)
        val sqlite = f.db.writableDatabase
        sqlite.execSQL("UPDATE books SET parser_version=3")
        sqlite.execSQL("UPDATE toc SET title='Розділ ' || (spine_idx+1) WHERE book_id=?", arrayOf(generated.id))
        for (book in listOf(authored, generated)) f.db.reconcileTocTitles(checkNotNull(f.db.getBook(book.id)))

        equal(listOf("Розділ 1", "Розділ 2"), f.db.queryToc(authored.id, generatedPrefix = "Chapter ").map { it.title },
            "Authored titles that look like fallback labels must remain unchanged")
        equal(listOf("Chapter 1", "Chapter 2"), f.db.queryToc(generated.id, generatedPrefix = "Chapter ").map { it.title },
            "Legacy spine fallback labels should be localized")
        equal(listOf("Chapter 2"), f.db.queryToc(generated.id, "Chapter 2", "Chapter ").map { it.title },
            "Search should use the displayed fallback label")
        equal(null, f.db.getChapterTitle(generated.id, 0), "Reader must generate the localized chapter heading")
        equal("Розділ 1", f.db.getChapterTitle(authored.id, 0), "Reader must preserve the authored heading")
    }

    private fun validUriImportDeduplicatesAndIndexes(f: Fixture) {
        val source = f.epub("source.epub")
        val first = f.db.importFromUri(Uri.fromFile(source), "source.epub")
        val renamed = File(f.sources, "renamed.epub").apply { writeBytes(source.readBytes()) }
        val duplicate = f.db.importFromUri(Uri.fromFile(renamed), "renamed.epub")
        equal(first.id, duplicate.id, "Content identity must survive a filename change")
        equal("Regression Novel", first.title, "Package metadata title")
        equal("Synthetic Author", first.author, "Package metadata author")
        equal(2, first.chapterCount, "Chapter count")
        equal(sha256(source.readBytes()), first.contentSha256, "Content digest")
        equal(listOf("OEBPS/one.xhtml", "OEBPS/two.xhtml"), f.db.getAllSpineHrefs(first.id), "Ordered spine")
        equal(listOf("First", "Second"), f.db.queryToc(first.id).map { it.title }, "Indexed table of contents")
        equal(1L, f.count("books"), "Duplicate import must not create a row")
        equal(2L, f.count("spine"), "Duplicate import must not duplicate spine rows")
        equal(2L, f.count("toc"), "Duplicate import must not duplicate TOC rows")
        ensure(source.readBytes().contentEquals(f.db.getBookFile(first).readBytes()), "Imported EPUB bytes changed")
        f.assertLibraryFiles(1)
    }

    private fun malformedInputsLeaveTheLibraryUnchanged(f: Fixture) {
        val good = f.importBook()
        val before = f.db.getBook(good.id)
        val candidates = listOf(ByteArray(0), "not an EPUB".toByteArray(), epubBytes(emptySpine = true))
        for (candidate in candidates) {
            val error = runCatching {
                ByteArrayInputStream(candidate).use { f.db.importAcquiredEpub(it, "broken.epub") }
            }.exceptionOrNull()
            ensure(error != null, "Malformed/empty EPUB was accepted")
            equal(before, f.db.getBook(good.id), "A malformed import changed the existing book")
            equal(1L, f.count("books"), "Malformed import left a database row")
            equal(2L, f.count("spine"), "Malformed import left spine rows")
            f.assertLibraryFiles(1)
        }
    }

    private fun cancellationDuringAcquiredCopyRemovesStaging(f: Fixture) {
        val existing = f.importBook()
        val input = PausingInputStream(epubBytes("Cancelled Novel"))
        val outcome = AtomicReference<Throwable?>()
        val finished = CountDownLatch(1)
        val worker = Thread({
            try {
                input.use { f.db.importAcquiredEpub(it, "cancelled.epub") }
            } catch (error: Throwable) {
                outcome.set(error)
            } finally {
                Thread.interrupted()
                finished.countDown()
            }
        }, "ImportCancellationRegression")
        try {
            worker.start()
            ensure(input.blocked.await(5, TimeUnit.SECONDS), "Import did not reach the blocked copy")
            ensure(f.books.listFiles().orEmpty().any { it.name.endsWith(".part") && it.length() > 0 }, "Test must interrupt an actual staged copy")
            worker.interrupt()
            input.release.countDown()
            ensure(finished.await(5, TimeUnit.SECONDS), "Cancelled import did not finish")
            ensure(outcome.get() is InterruptedIOException, "Cancellation must remain cancellation, got ${outcome.get()?.javaClass?.simpleName}")
            equal(listOf(existing.id), f.db.listBooks().map { it.id }, "Cancelled import changed library membership")
            equal(2L, f.count("spine"), "Cancelled import left indexed content")
            f.assertLibraryFiles(1)
        } finally {
            worker.interrupt()
            input.release.countDown()
            worker.join(5_000)
        }
    }

    private fun batchCancellationIsDistinctFromFailure(f: Fixture) {
        val result = BookDatabase.BatchImportResult()
        val valid = f.epub("valid.epub")
        val bad = File(f.sources, "bad.epub").apply { writeText("invalid ZIP") }
        f.db.importBatchFile(Uri.fromFile(valid), valid.name, result)
        f.db.importBatchFile(Uri.fromFile(valid), valid.name, result)
        f.db.importBatchFile(Uri.fromFile(bad), bad.name, result)
        equal(1, result.added, "New import count")
        equal(1, result.duplicates, "Duplicate count")
        equal(1, result.failed, "Malformed import count")
        ensure(!result.cancelled, "A malformed file must not cancel the batch")
        val failuresBefore = result.failureDetails.toList()
        val worker = Thread {
            Thread.currentThread().interrupt()
            try {
                f.db.importBatchFile(Uri.fromFile(valid), "cancelled.epub", result)
            } finally {
                Thread.interrupted()
            }
        }
        worker.start()
        worker.join(5_000)
        ensure(!worker.isAlive, "Interrupted batch import did not finish")
        ensure(result.cancelled, "Interrupted batch did not report cancellation")
        equal(3, result.processed, "Cancellation must not count as another processed file")
        equal(1, result.failed, "Cancellation must not count as a failure")
        equal(failuresBefore, result.failureDetails, "Cancellation polluted failure details")
        f.assertLibraryFiles(1)
    }

    private fun detachedReimportPreservesIdentityAndProgress(f: Fixture) {
        val source = f.epub("original.epub")
        val original = f.db.importFromUri(Uri.fromFile(source), source.name)
        f.recordProgress(original)
        val saved = f.db.getBook(original.id)
        val bookmarks = f.db.listBookmarks(original.id)
        ensure(f.db.getBookFile(original).delete(), "Could not detach the synthetic book")
        ensure(f.db.isDetached(original), "Synthetic book must be detached")
        val result = BookDatabase.BatchImportResult()
        f.db.importBatchFile(Uri.fromFile(source), source.name, result)
        equal(1, result.reattached, "Exact reimport must be reported as reattachment")
        equal(0, result.added, "Reattachment must not be reported as a new book")
        equal(saved, f.db.getBook(original.id), "Reattachment changed identity/progress/metadata")
        equal(bookmarks, f.db.listBookmarks(original.id), "Reattachment lost bookmarks")
        ensure(!f.db.isDetached(original), "Original book file was not restored")
        ensure(source.readBytes().contentEquals(f.db.getBookFile(original).readBytes()), "Restored file differs")
        f.assertLibraryFiles(1)
    }

    private fun explicitRelinkRejectsMismatchAndRestoresOriginal(f: Fixture) {
        val source = f.epub("original.epub")
        val different = f.epub("other.epub", "Different Novel")
        val original = f.db.importFromUri(Uri.fromFile(source), source.name)
        f.recordProgress(original)
        val saved = f.db.getBook(original.id)
        val bookmarks = f.db.listBookmarks(original.id)
        ensure(f.db.getBookFile(original).delete(), "Could not detach the synthetic book")
        ensure(runCatching { f.db.relinkBookFile(original.id, Uri.fromFile(different), confirmedLegacy = true) }.isFailure, "Relink accepted a different EPUB")
        equal(saved, f.db.getBook(original.id), "Rejected relink changed progress")
        ensure(f.db.isDetached(original), "Rejected relink published the wrong file")
        f.assertLibraryFiles(0)
        val restored = f.db.relinkBookFile(original.id, Uri.fromFile(source))
        equal(saved, restored, "Relink changed the existing book record")
        equal(bookmarks, f.db.listBookmarks(original.id), "Relink lost bookmarks")
        ensure(source.readBytes().contentEquals(f.db.getBookFile(restored).readBytes()), "Relink did not restore the original EPUB")
        equal(1L, f.count("books"), "Relink created a second book")
        f.assertLibraryFiles(1)
    }

    private fun concurrentIdenticalImportsCreateOneBook(f: Fixture) {
        val payload = epubBytes()
        val start = CountDownLatch(1)
        val ids = arrayOfNulls<String>(2)
        val errors = arrayOfNulls<Throwable>(2)
        val workers = (0..1).map { index ->
            Thread({
                try {
                    start.await()
                    ids[index] = ByteArrayInputStream(payload).use { f.db.importAcquiredEpub(it, "copy-$index.epub").id }
                } catch (error: Throwable) {
                    errors[index] = error
                }
            }, "ConcurrentImport-$index")
        }
        try {
            workers.forEach { it.start() }
            start.countDown()
            workers.forEach { it.join(10_000) }
            ensure(workers.none { it.isAlive }, "Concurrent imports did not finish")
            errors.filterNotNull().firstOrNull()?.let { throw AssertionError("Concurrent import failed", it) }
            ensure(ids.all { it != null }, "An import produced no book")
            equal(ids[0], ids[1], "Concurrent identical imports created different identities")
            equal(1L, f.count("books"), "Concurrent imports duplicated database rows")
            equal(2L, f.count("spine"), "Concurrent imports duplicated spine rows")
            equal(2L, f.count("toc"), "Concurrent imports duplicated TOC rows")
            f.assertLibraryFiles(1)
        } finally {
            start.countDown()
            workers.forEach { if (it.isAlive) it.interrupt() }
            workers.forEach { it.join(5_000) }
        }
    }

    private fun freshAndUpgradedLibrariesKeepTheContentHashIndex(f: Fixture) {
        fun assertHashIndex() {
            val columns = f.db.readableDatabase.rawQuery("PRAGMA index_info(idx_books_sha256)", null).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
                }
            }
            equal(listOf("content_sha256"), columns, "Content identity index must exist on the correct column")
            val plan = f.db.readableDatabase.rawQuery(
                "EXPLAIN QUERY PLAN SELECT id FROM books WHERE content_sha256=?",
                arrayOf("synthetic-checksum"),
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("detail")))
                }.joinToString(" ")
            }
            ensure(plan.contains("idx_books_sha256"), "Dedup query must use the content hash index: $plan")
        }

        assertHashIndex()
        val currentVersion = f.db.readableDatabase.version
        ensure(currentVersion >= 7, "Content hash index repair requires schema version 7 or later")
        val book = f.importBook()
        f.recordProgress(book)
        val saved = f.db.getBook(book.id)
        val bookmarks = f.db.listBookmarks(book.id)
        f.db.writableDatabase.execSQL("DROP INDEX idx_books_sha256")
        f.db.writableDatabase.version = 6
        f.reopenDatabase()
        equal(currentVersion, f.db.readableDatabase.version, "Legacy version 6 did not migrate")
        assertHashIndex()
        equal(saved, f.db.getBook(book.id), "Index migration changed the existing book or reading progress")
        equal(bookmarks, f.db.listBookmarks(book.id), "Index migration changed bookmarks")
        equal(1L, f.count("books"), "Index migration changed library membership")
        f.assertLibraryFiles(1)
    }

    private fun version3ReimportRetainsBookPositionAndBookmark(f: Fixture) {
        val source = f.epub("original.epub")
        f.seedVersion3Library(source)
        ensure(f.db.readableDatabase.version >= 7, "Legacy schema 3 did not upgrade")
        val saved = checkNotNull(f.db.getBook("old-book"))
        val bookmarks = f.db.listBookmarks(saved.id)
        equal(1, saved.lastChapterIndex, "Legacy chapter")
        equal(4, saved.lastBlockIndex, "Legacy block")
        equal(1, bookmarks.size, "Legacy bookmark")
        equal(null, saved.contentSha256, "The upgraded row must start without a digest")

        val renamed = File(f.sources, "renamed.epub").apply { writeBytes(source.readBytes()) }
        val result = BookDatabase.BatchImportResult()
        f.db.importBatchFile(Uri.fromFile(renamed), renamed.name, result)
        equal(1, result.duplicates, "The first repeated import must reuse the legacy row")
        equal(0, result.added, "No second book should be created")
        val contentHash = sha256(source.readBytes())
        equal(saved.copy(contentSha256 = contentHash), f.db.getBook(saved.id), "Only the legacy digest may change")
        equal(bookmarks, f.db.listBookmarks(saved.id), "The bookmark must stay on the original book")
        equal(1L, f.count("books"), "The library must keep one book")
        equal(2L, f.count("spine"), "The legacy spine must stay attached")
        equal(2L, f.count("toc"), "The legacy TOC must stay attached")
        ensure(source.readBytes().contentEquals(f.db.getBookFile(saved).readBytes()), "Original bytes changed")
        f.assertLibraryFiles(1)
    }

    private fun sameLengthDifferentEpubDoesNotClaimLegacyIdentity(f: Fixture) {
        val source = File(f.sources, "original.epub").apply { writeBytes(epubBytes(zipComment = "one")) }
        f.seedVersion3Library(source)
        val legacy = checkNotNull(f.db.getBook("old-book"))
        val differentBytes = epubBytes(zipComment = "two")
        equal(source.length(), differentBytes.size.toLong(), "Fixture must have the same file length")
        ensure(!source.readBytes().contentEquals(differentBytes), "Fixture must contain different bytes")
        val imported = ByteArrayInputStream(differentBytes).use { f.db.importAcquiredEpub(it, "other.epub") }
        ensure(imported.id != legacy.id, "Same file length must not be mistaken for matching contents")
        equal(legacy, f.db.getBook(legacy.id), "Different content must not modify the legacy row")
        equal(2L, f.count("books"), "Different EPUBs must retain separate entries")
        f.assertLibraryFiles(2)
    }

    private fun detachedVersion3RelinkRequiresMatchingSpineAndConfirmation(f: Fixture) {
        f.seedVersion3Library(source = null)
        val saved = checkNotNull(f.db.getBook("old-book"))
        val bookmarks = f.db.listBookmarks(saved.id)
        val spine = f.db.getAllSpineHrefs(saved.id)
        equal(listOf("OEBPS/one.xhtml", "OEBPS/two.xhtml"), spine, "Legacy indexed spine order")
        equal(1, saved.lastChapterIndex, "Legacy chapter")
        equal(4, saved.lastBlockIndex, "Legacy block")
        equal(1, bookmarks.size, "The legacy test must have a bookmark")
        equal(null, saved.contentSha256, "The legacy test must start without a checksum")
        ensure(f.db.isDetached(saved), "The legacy test must start without a local EPUB")

        val original = f.epub("original.epub")
        val reversed = File(f.sources, "reversed.epub").apply { writeBytes(epubBytes(reversedSpine = true)) }
        val samePaths = File(f.sources, "different-text.epub").apply { writeBytes(epubBytes(changedText = true)) }
        equal(spine.reversed(), EpubStreamingParser.parsePackage(reversed).spine.map { it.href }, "Wrong EPUB must have a valid reversed spine")
        equal(spine, EpubStreamingParser.parsePackage(samePaths).spine.map { it.href }, "Control EPUB must share the original spine")
        ensure(!samePaths.readBytes().contentEquals(original.readBytes()), "Control EPUB must contain different bytes")

        fun assertRejected(outcome: LibraryImportSession.Outcome, reason: String) {
            ensure(outcome.error?.contains(reason) == true && outcome.book == null, "Expected $reason, got ${outcome.error}")
            equal(saved, f.db.getBook(saved.id), "Rejected relink changed saved metadata, digest or position")
            equal(bookmarks, f.db.listBookmarks(saved.id), "Rejected relink changed bookmarks")
            equal(spine, f.db.getAllSpineHrefs(saved.id), "Rejected relink changed indexed chapter paths")
            f.assertLibraryFiles(0)
        }

        val session = f.newImportSession()
        try {
            assertRejected(awaitRelink(session, saved.id, reversed, confirmedLegacy = true), "spine mismatch")
            assertRejected(awaitRelink(session, saved.id, samePaths, confirmedLegacy = false), "confirmation required")
            val restored = awaitRelink(session, saved.id, original, confirmedLegacy = true)
            equal(null, restored.error, "Original relink failed")
            val relinkedSha = sha256(original.readBytes())
            val verifiedRecord = saved.copy(contentSha256 = relinkedSha, sourceSha256 = relinkedSha)
            equal(verifiedRecord, restored.book, "Relink must return the same identity with its new digest")
            equal(verifiedRecord, f.db.getBook(saved.id), "Relink must preserve the original record")
            equal(bookmarks, f.db.listBookmarks(saved.id), "Relink must preserve the original bookmark")
            equal(spine, f.db.getAllSpineHrefs(saved.id), "Relink must keep the existing spine")
            equal(1L, f.count("books"), "Relink must not create a second book")
            ensure(original.readBytes().contentEquals(f.db.getBookFile(saved).readBytes()), "Relink must restore the original bytes")
            f.assertLibraryFiles(1)
        } finally {
            session.close()
        }
    }

    private fun awaitRelink(
        session: LibraryImportSession,
        bookId: String,
        source: File,
        confirmedLegacy: Boolean,
    ): LibraryImportSession.Outcome {
        val completed = CountDownLatch(1)
        session.attach { if (it.outcome != null) completed.countDown() }
        try {
            ensure(session.relink(bookId, Uri.fromFile(source), confirmedLegacy), "Relink attempt was not admitted")
            ensure(completed.await(10, TimeUnit.SECONDS), "Relink attempt did not finish")
            return checkNotNull(session.consumeOutcome())
        } finally {
            session.detach()
        }
    }

    private class Fixture(base: Context) : Closeable {
        val root = File(base.cacheDir, "import-regression-${UUID.randomUUID()}").apply { mkdirs() }
        private val isolated = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences("${root.name}-$name", mode)
            override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
            override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
            override fun getDatabasePath(name: String): File = File(root, "databases/$name").apply { parentFile?.mkdirs() }
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, errorHandler)
            override fun deleteDatabase(name: String): Boolean = SQLiteDatabase.deleteDatabase(getDatabasePath(name))
        }
        var db = BookDatabase(isolated)
            private set
        val books = File(isolated.filesDir, "books")
        val sources = File(root, "sources").apply { mkdirs() }

        fun epub(name: String, title: String = "Regression Novel"): File =
            File(sources, name).apply { writeBytes(epubBytes(title)) }

        val testContext: Context get() = isolated

        fun newImportSession() = LibraryImportSession(isolated)

        fun seedVersion3Library(source: File?) {
            db.close()
            books.mkdirs()
            source?.copyTo(File(books, "old-book.epub"))
            SQLiteDatabase.openOrCreateDatabase(isolated.getDatabasePath("holos_reader.db"), null).use { legacy ->
                // Columns and defaults from v5.1.3. In particular, books has no content_sha256.
                legacy.execSQL("""
                    CREATE TABLE books (
                      id TEXT PRIMARY KEY, file_name TEXT NOT NULL, title TEXT NOT NULL,
                      author TEXT NOT NULL, description TEXT NOT NULL DEFAULT '', language TEXT NOT NULL,
                      cover_file TEXT, chapter_count INTEGER NOT NULL, last_chapter INTEGER NOT NULL DEFAULT 0,
                      last_block INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'UNREAD',
                      tags TEXT NOT NULL DEFAULT '', reading_time_sec INTEGER NOT NULL DEFAULT 0,
                      added_at INTEGER NOT NULL, last_read_at INTEGER NOT NULL DEFAULT 0
                    )
                """.trimIndent())
                legacy.execSQL("""
                    CREATE TABLE spine (
                      book_id TEXT NOT NULL, idx INTEGER NOT NULL, item_id TEXT NOT NULL, href TEXT NOT NULL,
                      media_type TEXT NOT NULL, PRIMARY KEY (book_id, idx)
                    )
                """.trimIndent())
                legacy.execSQL("""
                    CREATE TABLE toc (
                      book_id TEXT NOT NULL, ord INTEGER NOT NULL, title TEXT NOT NULL, href TEXT NOT NULL,
                      spine_idx INTEGER NOT NULL, depth INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (book_id, ord)
                    )
                """.trimIndent())
                legacy.execSQL("""
                    CREATE TABLE bookmarks (
                      id INTEGER PRIMARY KEY AUTOINCREMENT, book_id TEXT NOT NULL, chapter_idx INTEGER NOT NULL,
                      block_idx INTEGER NOT NULL, excerpt TEXT NOT NULL, created_at INTEGER NOT NULL
                    )
                """.trimIndent())
                legacy.execSQL("CREATE INDEX idx_toc_spine ON toc(book_id, spine_idx)")
                legacy.execSQL("CREATE INDEX idx_bm_book ON bookmarks(book_id)")
                legacy.execSQL("""
                    CREATE TABLE reading_activity (
                      day_key TEXT PRIMARY KEY, seconds INTEGER NOT NULL DEFAULT 0, pages INTEGER NOT NULL DEFAULT 0
                    )
                """.trimIndent())
                legacy.execSQL("""
                    INSERT INTO books (id, file_name, title, author, language, chapter_count, last_chapter,
                      last_block, status, tags, reading_time_sec, added_at, last_read_at)
                    VALUES ('old-book','old-book.epub','Regression Novel','Synthetic Author','en',2,1,4,
                      'READING','legacy',37,1000,2000)
                """.trimIndent())
                legacy.execSQL("""
                    INSERT INTO spine VALUES
                      ('old-book',0,'first','OEBPS/one.xhtml','application/xhtml+xml'),
                      ('old-book',1,'second','OEBPS/two.xhtml','application/xhtml+xml')
                """.trimIndent())
                legacy.execSQL("""
                    INSERT INTO toc VALUES
                      ('old-book',0,'First','OEBPS/one.xhtml',0,0),
                      ('old-book',1,'Second','OEBPS/two.xhtml',1,0)
                """.trimIndent())
                legacy.execSQL("INSERT INTO bookmarks VALUES (1,'old-book',1,4,'Legacy bookmark',1500)")
                legacy.version = 3
            }
            db = BookDatabase(isolated)
        }

        fun reopenDatabase() {
            db.close()
            db = BookDatabase(isolated)
        }

        fun importBook(): BookRecord {
            val source = epub("existing.epub")
            return db.importFromUri(Uri.fromFile(source), source.name)
        }

        fun recordProgress(book: BookRecord) {
            db.updateProgress(book.id, 1, 4, addSeconds = 37L, event = ProgressEvent.CHECKPOINT, recordedAtMs = 1_700_000_000_000L)
            db.addBookmark(book.id, 1, 4, "Synthetic bookmark")
        }

        fun count(table: String): Long = db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use {
            it.moveToFirst()
            it.getLong(0)
        }

        fun assertLibraryFiles(expectedBooks: Int) {
            val files = books.listFiles().orEmpty()
            equal(expectedBooks, files.count { it.name.endsWith(".epub") }, "Stored EPUB count")
            ensure(files.none { it.name.endsWith(".part") }, "An abandoned partial EPUB remains")
            ensure(File(isolated.filesDir, "covers").listFiles().orEmpty().isEmpty(), "Cover/staging debris remains")
        }

        override fun close() {
            db.close()
            isolated.deleteSharedPreferences("${root.name}-reader_server")
            ensure(root.deleteRecursively(), "Could not remove isolated regression data")
        }
    }

    /** The read returns after interruption so the production loop must observe the interrupt itself. */
    private class PausingInputStream(private val bytes: ByteArray) : InputStream() {
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        private var offset = 0
        private var readCount = 0
        override fun read(): Int = error("The import should use bounded bulk reads")
        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (readCount++ == 1) {
                blocked.countDown()
                try {
                    ensure(release.await(5, TimeUnit.SECONDS), "Copy was never released")
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            if (offset >= bytes.size) return -1
            val count = minOf(len, 64, bytes.size - offset)
            bytes.copyInto(buffer, off, offset, offset + count)
            offset += count
            return count
        }
    }

    private fun equal(expected: Any?, actual: Any?, message: String) {
        if (expected != actual) throw AssertionError("$message: expected <$expected>, got <$actual>")
    }

    private fun ensure(condition: Boolean, message: String) {
        if (!condition) throw AssertionError(message)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Independent EPUB fixture, deliberately not produced by the app's EPUB builder. */
    private fun epubBytes(
        title: String = "Regression Novel",
        emptySpine: Boolean = false,
        zipComment: String = "",
        reversedSpine: Boolean = false,
        changedText: Boolean = false,
        authoredFallbackLabels: Boolean = false,
        navigation: Boolean = true,
    ): ByteArray {
        val result = ByteArrayOutputStream()
        ZipOutputStream(result).use { zip ->
            zip.setComment(zipComment)
            fun entry(name: String, text: String, stored: Boolean = false) {
                val bytes = text.toByteArray(Charsets.UTF_8)
                zip.putNextEntry(ZipEntry(name).apply {
                    time = 0L
                    if (stored) {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        compressedSize = size
                        crc = CRC32().apply { update(bytes) }.value
                    }
                })
                zip.write(bytes)
                zip.closeEntry()
            }
            entry("mimetype", "application/epub+zip", stored = true)
            entry("META-INF/container.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
            """.trimIndent())
            val ids = listOf("one", "two").let { if (reversedSpine) it.reversed() else it }
            val spine = if (emptySpine) "" else ids.joinToString("") { "<itemref idref=\"$it\"/>" }
            entry("OEBPS/content.opf", """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="uid">urn:holos:regression:fixture</dc:identifier>
                    <dc:title>$title</dc:title><dc:creator>Synthetic Author</dc:creator><dc:language>uk</dc:language>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="one" href="one.xhtml" media-type="application/xhtml+xml"/>
                    <item id="two" href="two.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>$spine</spine>
                </package>
            """.trimIndent())
            val first = if (authoredFallbackLabels) "Розділ 1" else "First"
            val second = if (authoredFallbackLabels) "Розділ 2" else "Second"
            if (navigation) entry("OEBPS/nav.xhtml", """
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                  <body><nav epub:type="toc"><ol>
                    <li><a href="one.xhtml">$first</a></li><li><a href="two.xhtml">$second</a></li>
                  </ol></nav></body>
                </html>
            """.trimIndent())
            for (chapter in listOf("one", "two")) {
                val text = if (changedText) "Інша редакція" else "Синтетичний абзац"
                val paragraphs = (0..7).joinToString("") { "<p>$text $it для перевірки імпорту.</p>" }
                entry("OEBPS/$chapter.xhtml", """
                    <html xmlns="http://www.w3.org/1999/xhtml"><head><title>$chapter</title></head>
                    <body><h1>$chapter</h1>$paragraphs</body></html>
                """.trimIndent())
            }
        }
        return result.toByteArray()
    }
}
