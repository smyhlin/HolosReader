package com.holos.reader.remote

import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.DatabaseErrorHandler
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.epub.AnnotationKind
import com.holos.reader.epub.BookAnnotation
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.EpubStreamingParser
import com.holos.reader.epub.PublicationLocatorResolver
import com.holos.reader.epub.SpineItem
import com.holos.reader.epub.SyncLocalStore
import com.holos.reader.ui.ReaderActivity
import java.io.File
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * End-to-end two-AVD instrumentation suite for opt-in cross-device sync (#195 / #27)
 * against a real local HolosReaderServer on port 18412.
 */
object ReaderSyncInstrumentedTests {

    private const val BOOK_TITLE = "C12 Sync Repeated Href"
    private const val BOOK_AUTHOR = "C12 Author"
    private const val ANCHOR_TEXT = "Repeated interlude body with occurrence-sensitive sync anchor."
    private const val NOTE1_SYNC_ID = "ann-c12-note-1"
    private const val NOTE2_SYNC_ID = "ann-c12-note-2"
    private const val NOTE3_SYNC_ID = "ann-c12-note-3"
    private const val NOTE3_EVENT_ID = "ev-c12-note-3-idempotent"
    private val longNote2 = "C12 Note Two Offline Edit A -24h: " + "ї".repeat(8_240) + " 😀 ФІНАЛ"

    private fun writeRepeatedHrefEpub(
        file: File,
        editionShift: Boolean,
    ) {
        file.parentFile?.mkdirs()
        val sharedParas = listOf(
            "Shared interlude heading.",
            "Shared interlude paragraph one.",
            "Shared interlude paragraph two.",
            "Shared interlude paragraph three.",
            "Shared interlude paragraph four.",
            ANCHOR_TEXT,
        ) + (1..24).map { "Trailing scrollable filler paragraph $it for C12 sync layout." }

        val files = if (!editionShift) {
            listOf(
                "ch0.xhtml" to listOf("Opening chapter paragraph zero.", "Opening chapter paragraph one."),
                "shared.xhtml" to sharedParas,
            )
        } else {
            listOf(
                "ch0.xhtml" to listOf("Opening chapter paragraph zero (Edition 2).", "Opening chapter paragraph one (Edition 2)."),
                "intro.xhtml" to listOf("Second edition foreword paragraph that shifts spine indices by +1."),
                "shared.xhtml" to sharedParas,
            )
        }
        val spineIndices = if (!editionShift) listOf(0, 1, 1) else listOf(0, 1, 2, 2)

        ZipOutputStream(file.outputStream()).use { zos ->
            val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            zos.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            })
            zos.write(mime)
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>""".toByteArray(Charsets.UTF_8),
            )
            zos.closeEntry()

            val manifest = files.indices.joinToString("\n") { i ->
                """<item id="f$i" href="${files[i].first}" media-type="application/xhtml+xml"/>"""
            }
            val spine = spineIndices.joinToString("\n") { idx -> """<itemref idref="f$idx"/>""" }
            zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:uuid:c12-sync-fixture-${if (editionShift) "ed2" else "ed1"}</dc:identifier>
    <dc:title>$BOOK_TITLE</dc:title>
    <dc:creator>$BOOK_AUTHOR</dc:creator>
    <dc:language>en</dc:language>
  </metadata>
  <manifest>$manifest</manifest>
  <spine>$spine</spine>
</package>""".toByteArray(Charsets.UTF_8),
            )
            zos.closeEntry()

            files.forEachIndexed { i, (href, paras) ->
                val body = paras.mapIndexed { pIdx, p -> """<p id="p${i}_$pIdx">$p</p>""" }.joinToString("\n")
                zos.putNextEntry(ZipEntry("OEBPS/$href"))
                zos.write(
                    """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Section $i</title></head><body>$body</body></html>""".toByteArray(Charsets.UTF_8),
                )
                zos.closeEntry()
            }
        }
    }

    fun foregroundReopenAndReconnectPullWithNoLocalEdits(instrumentation: Instrumentation) {
        val base = instrumentation.targetContext
        for (viaReconnect in listOf(false, true)) {
            val root = Files.createTempDirectory(base.cacheDir.toPath(), "foreground-sync-").toFile()
            val ctx = object : ContextWrapper(base) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                    super.getSharedPreferences("${root.name}-$name", mode)
                override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
                override fun getCacheDir(): File = root
                override fun getDatabasePath(name: String): File = File(root, "databases/$name").apply { parentFile?.mkdirs() }
                override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                    SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
                override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
                    SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, errorHandler)
                override fun getSystemService(name: String): Any? =
                    if (name == Context.CONNECTIVITY_SERVICE) null else super.getSystemService(name)
            }
            val timer = ScheduledThreadPoolExecutor(1)
            try {
                BookDatabase(ctx).use { db ->
                    val epub = File(root, "foreground.epub")
                    writeRepeatedHrefEpub(epub, editionShift = false)
                    val imported = db.importFromUri(android.net.Uri.fromFile(epub), epub.name)
                    val origin = ReaderOrigin.parse("https://sync.example.invalid")
                    val endpoint = ReaderServerSettings.Endpoint(origin, "fixture-token")
                    val caps = ReaderCapabilities(
                        2000, ReaderVoice("fixture", "recipe", "cpu", 24_000, true), offline = null,
                        sync = ReaderSyncCapability(1, "/v1/sync", "multi-owner-v1", 64, 262_144, ownerId = "fixture-owner"),
                    )
                    val settings = ReaderServerSettings(ctx)
                    check(settings.saveTested(endpoint, caps, settings.configured()))
                    check(settings.enableSync(endpoint))
                    val target = checkNotNull(ReaderSyncCoordinator.verifiedDestination(ctx))

                    val requests = mutableListOf<String>()
                    var latest = 1L
                    val notes = listOf("Initial note", "Update from another reader").mapIndexed { index, text ->
                        val seq = index + 1L
                        SyncRemoteEvent(
                            seq, "note-event-$seq", "other-reader", "Other reader", SyncEntityType.ANNOTATION,
                            "ann-foreground", imported.contentSha256, SyncWireCodec.editionGroupId(imported.title, imported.author),
                            SyncOp.UPSERT, seq, seq * 1000, seq * 1000,
                            SyncWireCodec.encodeAnnotationPayload("note", "#FDE047", text, "quote", 0, 1, 0, 5, null),
                        )
                    }
                    val transport = object : SyncTransport {
                        override fun verifiedOwnerMatches(): Boolean {
                            requests.add("status")
                            return true
                        }

                        override fun pullEvents(sinceSeq: Long, limit: Int): SyncPullResponse {
                            requests.add("pull:$sinceSeq:$limit")
                            val page = notes.filter { it.serverSeq > sinceSeq && it.serverSeq <= latest }
                            return SyncPullResponse(sinceSeq, latest, page.size > limit, page.take(limit))
                        }

                        override fun pushEvents(bodyJson: String): SyncPushResponse {
                            requests.add("push")
                            return SyncPushResponse(latest, emptyList())
                        }
                    }
                    fun coordinator(bookDb: BookDatabase, destination: VerifiedSyncDestination, current: () -> Boolean) =
                        ReaderSyncCoordinator.withBindingProvider(
                            "fixture-reader", "Fixture", SqliteSyncBookStore(bookDb),
                        ) { SyncTransportBinding(destination.scope, transport, current) }

                    check(coordinator(db, target) { true }.syncNow() is SyncRunResult.Synced)
                    check(SyncLocalStore.getLastServerSeq(db.readableDatabase, target.scope) == 1L)
                    check(db.listAnnotations(imported.id).single().noteText == "Initial note")
                    check(SyncLocalStore.listOutbox(db.readableDatabase, 1, target.scope).isEmpty())
                    requests.clear()

                    val queued = ArrayDeque<Runnable>()
                    val runner = ForegroundReadingSync(
                        { queued.addLast(it) }, timer, nowMs = { 10_000L },
                        createCoordinator = { _, bookDb, destination, current -> coordinator(bookDb, destination, current) },
                    )
                    val listener = runner.registerNetworkRetryCallback(ctx)
                    try {
                        latest = 2L
                        listener.networkReadinessChanged("network", online = false, validated = false)
                        check(queued.isEmpty() && requests.isEmpty()) { "An offline callback must not pull" }
                        if (viaReconnect) {
                            listener.networkReadinessChanged("network", online = true, validated = true)
                            listener.networkReadinessChanged("network", online = true, validated = true)
                        } else {
                            runner.retryPendingIfOnline(ctx)
                            runner.retryPendingIfOnline(ctx)
                        }
                        check(queued.size == 1)
                        queued.removeFirst().run()
                        check(requests == listOf("status", "pull:0:1", "pull:1:100")) { "Unexpected sync requests: $requests" }
                        check(db.listAnnotations(imported.id).single().noteText == "Update from another reader")
                        check(SyncLocalStore.getLastServerSeq(db.readableDatabase, target.scope) == 2L)
                        check(SyncLocalStore.listOutbox(db.readableDatabase, 1, target.scope).isEmpty())
                        check(queued.isEmpty() && timer.queue.isEmpty()) { "A successful refresh must not retry immediately" }

                        requests.clear()
                        runner.retryPendingIfOnline(ctx)
                        queued.removeFirst().run()
                        check(requests == listOf("status", "pull:1:1", "pull:2:100"))
                        check(queued.isEmpty() && timer.queue.isEmpty()) { "An empty pull must not start a polling loop" }

                        requests.clear()
                        runner.requestPending(ctx, target)
                        queued.removeFirst().run()
                        check(requests.isEmpty()) { "Outbox-only trigger must not poll when idle" }
                        runner.retryPendingIfOnline(ctx)
                        val replacement = ReaderServerSettings.Endpoint(
                            ReaderOrigin.parse("https://replacement.example.invalid"), "replacement-token",
                        )
                        check(settings.saveTested(replacement, caps, endpoint))
                        check(settings.enableSync(replacement))
                        queued.removeFirst().run()
                        check(requests.isEmpty()) { "A queued refresh must not follow a destination change" }

                        settings.disableSync()
                        runner.retryPendingIfOnline(ctx)
                        listener.networkReadinessChanged("new-network", online = true, validated = true)
                        check(queued.isEmpty() && requests.isEmpty()) { "Disabled sync must make no requests" }
                        check(settings.enableSync(replacement))
                    } finally {
                        runner.unregisterNetworkRetryCallback(listener)
                    }
                    runner.retryPendingIfOnline(ctx)
                    listener.networkReadinessChanged("background-network", online = true, validated = true)
                    check(queued.isEmpty() && requests.isEmpty()) { "Background sync must make no requests" }
                }
            } finally {
                timer.shutdownNow()
                base.deleteSharedPreferences("${root.name}-reader_server")
                base.deleteSharedPreferences("${root.name}-holos_reader_prefs")
                check(root.deleteRecursively())
            }
        }
    }

    private fun withIsolatedSyncContext(base: Context, prefix: String, action: (Context) -> Unit) {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), prefix).toFile()
        val ctx = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("${root.name}-$name", mode)
            override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
            override fun getCacheDir(): File = root
            override fun getDatabasePath(name: String): File = File(root, "databases/$name").apply { parentFile?.mkdirs() }
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, errorHandler)
        }
        try {
            action(ctx)
        } finally {
            base.deleteSharedPreferences("${root.name}-reader_server")
            base.deleteSharedPreferences("${root.name}-holos_reader_prefs")
            check(root.deleteRecursively())
        }
    }

    fun scopedEntityDeletionQueuesOnlyCommittedTombstones(instrumentation: Instrumentation) {
        withIsolatedSyncContext(instrumentation.targetContext, "sync-delete-") { ctx ->
            BookDatabase(ctx).use { db ->
                val epub = File(ctx.cacheDir, "deletion.epub")
                writeRepeatedHrefEpub(epub, editionShift = false)
                val book = db.importFromUri(android.net.Uri.fromFile(epub), epub.name)

                val origin = ReaderOrigin.parse("https://sync.example.invalid")
                val endpoint = ReaderServerSettings.Endpoint(origin, "fixture-token")
                val capability = ReaderSyncCapability(ownerScope = "multi-owner-v1", ownerId = "fixture-owner")
                val caps = ReaderCapabilities(
                    2000, ReaderVoice("fixture", "recipe", "cpu", 24_000, true), offline = null, sync = capability,
                )
                val settings = ReaderServerSettings(ctx)
                check(settings.saveTested(endpoint, caps, settings.configured()) && settings.enableSync(endpoint))
                val scope = ReaderSyncCoordinator.computeLogScope(origin.address, capability.ownerScope, capability.ownerId)
                val target = VerifiedSyncDestination(endpoint, scope, checkNotNull(capability.ownerId))
                val otherScope = ReaderSyncCoordinator.computeLogScope(origin.address, capability.ownerScope, "other-owner")

                verifyScopedDeletion(ctx, db, book, target, otherScope, SyncEntityType.BOOKMARK)
                verifyScopedDeletion(ctx, db, book, target, otherScope, SyncEntityType.ANNOTATION)
            }
        }
    }

    private fun capacityWriteBlocked(instrumentation: Instrumentation, originUrl: String, token: String) {
        fun sync(ctx: Context): SyncRunResult {
            val result = CompletableFuture<SyncRunResult>()
            ReaderSyncController.syncAsync(ctx) { result.complete(it) }
            return result.get(45, TimeUnit.SECONDS)
        }

        val base = instrumentation.targetContext
        withIsolatedSyncContext(base, "sync-capacity-writer-") { writer ->
            configureAndEnableSync(writer, originUrl, token)
            val scope = checkNotNull(ReaderSyncCoordinator.verifiedDestination(writer)).scope
            val epub = File(writer.cacheDir, "capacity.epub")
            writeRepeatedHrefEpub(epub, editionShift = false)
            BookDatabase(writer).use { db ->
                val imported = db.importFromUri(android.net.Uri.fromFile(epub), epub.name)
                val book = SyncBookRef(imported.id, imported.contentSha256, imported.title, imported.author, 0, 0)
                db.updateProgress(book.bookId, 0, 1)
                val queued = ReaderSyncCoordinator.forContext(writer, db).queuePositionUpdate(book, 0, 1)

                val blocked = sync(writer)
                check(blocked == SyncRunResult.WriteBlocked(pulled = 0, conflicts = 0, latestSeq = 0L)) {
                    "Expected the Reader sync callback to report blocked writes after pulling the empty log, got $blocked"
                }
                check(SyncLocalStore.listOutbox(db.readableDatabase, destinationScope = scope) == listOf(queued.copy(submitted = true))) {
                    "The rejected push must retain the original submitted event and payload"
                }
                check(db.getBook(book.bookId)?.lastBlockIndex == 1) { "The rejected push changed local reading progress" }

                val retryResult = sync(writer)
                val retry = retryResult as? SyncRunResult.Synced ?: error("Explicit retry did not sync: $retryResult")
                check(retry.applied == 1 && retry.duplicates == 0 && retry.conflicts == 0 && retry.latestSeq == 1L) {
                    "Expected the original event to be accepted once by the disposable Server, got $retry"
                }
                check(SyncLocalStore.listOutbox(db.readableDatabase, destinationScope = scope).isEmpty()) {
                    "Acknowledged retry left the event pending"
                }

                withIsolatedSyncContext(base, "sync-capacity-reader-") { reader ->
                    configureAndEnableSync(reader, originUrl, token)
                    BookDatabase(reader).use { readerDb ->
                        val readerBook = readerDb.importFromUri(android.net.Uri.fromFile(epub), epub.name)
                        val pullResult = sync(reader)
                        val pulled = pullResult as? SyncRunResult.Synced ?: error("Second Reader did not sync: $pullResult")
                        check(pulled.pulled == 1 && pulled.latestSeq == retry.latestSeq) { "Second Reader missed the retried event: $pulled" }
                        val progress = checkNotNull(readerDb.getBook(readerBook.id))
                        check(progress.lastChapterIndex == 0 && progress.lastBlockIndex == 1) {
                            "Second Reader did not apply the retried reading position"
                        }
                    }
                }
            }
        }
    }

    private fun verifyScopedDeletion(
        ctx: Context,
        db: BookDatabase,
        book: BookRecord,
        target: VerifiedSyncDestination,
        otherScope: String,
        type: SyncEntityType,
    ) {
        val sqlite = db.writableDatabase
        val table = when (type) {
            SyncEntityType.BOOKMARK -> "bookmarks"
            SyncEntityType.ANNOTATION -> "annotations"
            SyncEntityType.POSITION -> error("Positions have no deletable local row")
        }
        val syncId = "${type.wire}-bound"
        val revision = 7L
        fun addBound(scope: String, rev: Long): Long {
            val id = when (type) {
                SyncEntityType.BOOKMARK -> SyncLocalStore.upsertBookmarkBySyncId(
                    sqlite, syncId, book.id, 0, 0, "Bound bookmark", null, rev, 100L, scope,
                )
                SyncEntityType.ANNOTATION -> SyncLocalStore.upsertAnnotationBySyncId(
                    sqlite, syncId, book.id, AnnotationKind.NOTE, "#FDE047", "Bound note", "quote",
                    0, 0, 0, 5, null, rev, 100L, scope,
                )
                SyncEntityType.POSITION -> error("Positions have no deletable local row")
            }
            SyncLocalStore.recordScopedEntityRevision(sqlite, type, syncId, scope, rev, deleted = false)
            return id
        }
        fun localIds(database: SQLiteDatabase): Set<Long> =
            database.rawQuery("SELECT id FROM $table WHERE book_id = ?", arrayOf(book.id)).use { rows ->
                buildSet { while (rows.moveToNext()) add(rows.getLong(0)) }
            }

        val boundId = addBound(target.scope, revision)
        val otherId = addBound(otherScope, 29L)
        val unboundId = when (type) {
            SyncEntityType.BOOKMARK -> {
                db.addBookmark(book.id, 1, 0, "Local bookmark")
                checkNotNull(db.findBookmarkId(book.id, 1, 0))
            }
            SyncEntityType.ANNOTATION -> db.addAnnotation(BookAnnotation(
                bookId = book.id, kind = AnnotationKind.NOTE, noteText = "Local note", quote = "quote",
                spineIndex = 1, blockIndex = 0, startOffset = 0, endOffset = 5,
            ))
            SyncEntityType.POSITION -> error("Positions have no deletable local row")
        }

        // A queued edit must survive if the replacement tombstone and local deletion roll back.
        val coordinator = ReaderSyncCoordinator.forContext(ctx, db, target)
        val ref = SyncBookRef(
            book.id, checkNotNull(book.contentSha256), book.title, book.author, book.lastChapterIndex, book.lastBlockIndex,
        )
        val priorEdit = when (type) {
            SyncEntityType.BOOKMARK -> coordinator.queueBookmarkUpsert(ref, boundId, 0, 0, "Pending bookmark edit")
            SyncEntityType.ANNOTATION ->
                coordinator.queueAnnotationUpsert(ref, db.listAnnotations(book.id).single { it.id == boundId })
            SyncEntityType.POSITION -> error("Positions have no deletable local row")
        }
        fun outbox(database: SQLiteDatabase) = SyncLocalStore.listOutbox(database, destinationScope = target.scope).toSet()
        fun checkOutbox(database: SQLiteDatabase, expected: Set<SyncOutboxEvent>) {
            check(outbox(database) == expected && DatabaseUtils.queryNumEntries(database, "sync_outbox") == expected.size.toLong()) {
                "$type deletion changed the outbox outside the expected tombstone"
            }
        }
        val before = outbox(sqlite)
        check(priorEdit in before)
        var scheduled: SyncOutboxEvent? = null
        val deletion = ReaderSyncController.Deletion { appCtx, destination ->
            check(!sqlite.inTransaction()) { "$type sync was scheduled before deletion committed" }
            check(appCtx === ctx && destination.matches(target)) { "$type sync was scheduled for the wrong destination" }
            check(scheduled == null) { "$type sync was scheduled more than once" }
            SQLiteDatabase.openDatabase(sqlite.path, null, SQLiteDatabase.OPEN_READONLY).use { observer ->
                check(localIds(observer) == setOf(otherId)) { "$type committed the wrong local deletion" }
                val tombstone = outbox(observer).single { it.entityType == type }
                check(tombstone.op == SyncOp.DELETE && tombstone.payloadJson == "{}" && !tombstone.submitted &&
                    tombstone.destinationScope == target.scope && tombstone.syncId == syncId && tombstone.baseRevision == revision &&
                    tombstone.bookId == book.id && tombstone.bookSha256 == ref.contentSha256 &&
                    tombstone.editionGroupId == ref.editionGroupId
                ) { "Wrong $type tombstone: $tombstone" }
                checkOutbox(observer, before - priorEdit + tombstone)
                scheduled = tombstone
            }
        }
        val caller = ContextWrapper(ctx)
        fun delete(id: Long) = when (type) {
            SyncEntityType.BOOKMARK -> deletion.deleteBookmark(caller, db, book, id)
            SyncEntityType.ANNOTATION -> deletion.deleteAnnotation(caller, db, book, id)
            SyncEntityType.POSITION -> error("Positions have no deletable local row")
        }

        delete(unboundId)
        check(scheduled == null && localIds(sqlite) == setOf(boundId, otherId)) { "$type unbound deletion did not stay local" }
        checkOutbox(sqlite, before)

        // FAIL leaves statement writes intact until the surrounding transaction rolls them back.
        sqlite.execSQL(
            "CREATE TRIGGER reject_deletion AFTER DELETE ON $table WHEN OLD.id = $boundId " +
                "BEGIN SELECT RAISE(FAIL, 'fixture rejects deletion'); END",
        )
        val failure = runCatching { delete(boundId) }.exceptionOrNull()
        check(failure is SQLiteConstraintException && failure.message.orEmpty().contains("fixture rejects deletion")) {
            "Expected a SQLite deletion failure for $type, got $failure"
        }
        check(scheduled == null && localIds(sqlite) == setOf(boundId, otherId)) { "$type failed deletion changed local rows or scheduled sync" }
        checkOutbox(sqlite, before)

        sqlite.execSQL("DROP TRIGGER reject_deletion")
        delete(boundId)
        check(scheduled != null) { "$type successful deletion did not schedule its committed tombstone" }
    }

    private fun configureAndEnableSync(context: Context, originUrl: String, token: String) {
        val settings = ReaderServerSettings(context)
        val origin = ReaderOrigin.parse(originUrl)
        val endpoint = ReaderServerSettings.Endpoint(origin, token, confirmedPlainLan = false)
        val caps = ReaderApiV1(origin, token, context.applicationContext, false).discover()
        check(caps.sync != null) { "Server capabilities did not advertise sync" }
        val saved = settings.saveTested(endpoint, caps, settings.configured())
        check(saved) { "Failed to save tested sync endpoint" }
        check(settings.enableSync(endpoint)) { "Failed to enable sync opt-in" }
    }

    private fun findC12Book(db: BookDatabase): SyncBookRef {
        val book = db.listBooks().firstOrNull { it.title == BOOK_TITLE }
            ?: error("C12 test book not found in local database")
        return SyncBookRef(book.id, book.contentSha256, book.title, book.author, book.lastChapterIndex, book.lastBlockIndex)
    }

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) yieldAll(descendants(root.getChildAt(i)))
        }
    }

    fun runPhase(
        instrumentation: Instrumentation,
        phase: String,
        originUrl: String,
        token: String,
    ) {
        if (phase == "capacity_write_blocked") {
            capacityWriteBlocked(instrumentation, originUrl, token)
            return
        }
        val ctx = instrumentation.targetContext
        val db = BookDatabase(ctx)
        try {
            when (phase) {
                "unicode_device_label" -> {
                    val api = ReaderApiV1(ReaderOrigin.parse(originUrl), token, ctx.applicationContext, false)
                    check(api.discover().sync != null)
                    val id = java.util.UUID.randomUUID().toString()
                    val event = SyncOutboxEvent(
                        "ev-$id", SyncEntityType.ANNOTATION, "ann-$id", "book", "a".repeat(64),
                        "work:test|author", 0, SyncOp.UPSERT,
                        SyncWireCodec.encodeAnnotationPayload("note", "#FDE047", "Нотатка", "quote", 0, 1, 0, 5, null),
                        System.currentTimeMillis(),
                    )
                    val model = "К".repeat(60)
                    val batch = SyncWireCodec.encodePushBatch("fixture", "$model (API 35)", listOf(event))
                    val receipt = api.pushSyncEvents(batch) { true }.results.single()
                    check(receipt.status == "applied" && receipt.eventId == event.eventId && receipt.revision == 1L)
                    val saved = api.pullSyncEvents(receipt.serverSeq - 1, limit = 1) { true }.events.single()
                    check(saved.deviceLabel == "$model (API 35" && saved.eventId == event.eventId)
                    check(SyncWireCodec.parseJsonObject(saved.payloadJson) == SyncWireCodec.parseJsonObject(event.payloadJson))
                    check(api.pushSyncEvents(batch) { true }.results.single().status == "duplicate")
                }
                "off_zero_requests" -> {
                    val settings = ReaderServerSettings(ctx)
                    settings.disableSync()
                    check(settings.forSync() == null) { "Expected sync OFF initially" }
                    val epub = File(ctx.cacheDir, "c12_ed1.epub")
                    writeRepeatedHrefEpub(epub, editionShift = false)
                    val imported = db.importFromUri(android.net.Uri.fromFile(epub), epub.name)
                    val book = SyncBookRef(imported.id, imported.contentSha256, imported.title, imported.author, 0, 0)
                    val coord = ReaderSyncCoordinator.forContext(ctx, db)
                    coord.queuePositionUpdate(book, spineIndex = 1, blockIndex = 2)
                    val res = coord.syncNow()
                    check(res == SyncRunResult.Disabled) { "Expected SyncRunResult.Disabled when sync OFF, got $res" }
                }

                "a_stage" -> {
                    configureAndEnableSync(ctx, originUrl, token)
                    val book = db.listBooks().firstOrNull { it.title == BOOK_TITLE }?.let {
                        SyncBookRef(it.id, it.contentSha256, it.title, it.author, it.lastChapterIndex, it.lastBlockIndex)
                    } ?: run {
                        val epub = File(ctx.cacheDir, "c12_ed1.epub")
                        writeRepeatedHrefEpub(epub, editionShift = false)
                        val imported = db.importFromUri(android.net.Uri.fromFile(epub), epub.name)
                        SyncBookRef(imported.id, imported.contentSha256, imported.title, imported.author, 0, 0)
                    }

                    val spine = db.getAllSpineHrefs(book.bookId).mapIndexed { idx, href ->
                        SpineItem(idx, "s$idx", href, "application/xhtml+xml")
                    }
                    val blocks = java.util.zip.ZipFile(db.getBookFile(db.getBook(book.bookId)!!)).use { zip ->
                        EpubStreamingParser.parseChapterBlocks(zip, spine[2])
                    }
                    val loc = PublicationLocatorResolver.capture(
                        publicationId = book.bookId,
                        contentSha256 = book.contentSha256,
                        spine = spine,
                        spineIndex = 2,
                        blocks = blocks,
                        blockIndex = 5,
                        startOffset = 0,
                        endOffset = 30,
                    )
                    check(loc.hrefOccurrence == 1) { "Expected hrefOccurrence=1 on spine 2, got ${loc.hrefOccurrence}" }

                    // Clear any outbox item left from off_zero_requests phase before staging clean events.
                    SyncLocalStore.listOutbox(db.readableDatabase, 64).forEach {
                        SyncLocalStore.removeOutbox(db.writableDatabase, it.eventId)
                    }

                    val coord = ReaderSyncCoordinator.forContext(ctx, db)
                    val scope = checkNotNull(ReaderSyncCoordinator.verifiedDestination(ctx)).scope
                    val now = 1_733_100_000_000L
                    lateinit var note3Event: SyncOutboxEvent

                    // Upsert 3 notes with deterministic syncIds so both devices can reference them cleanly.
                    val notes = listOf(
                        Triple(NOTE1_SYNC_ID, "C12 Note One Initial", "ev-c12-note-1-init"),
                        Triple(NOTE2_SYNC_ID, "C12 Note Two Initial", "ev-c12-note-2-init"),
                        Triple(NOTE3_SYNC_ID, "C12 Visible Repeated Href Note", NOTE3_EVENT_ID),
                    )
                    for ((sid, text, evId) in notes) {
                        val rowId = SyncLocalStore.upsertAnnotationBySyncId(
                            db.writableDatabase, sid, book.bookId, AnnotationKind.NOTE, "#FDE047",
                            text, loc.quote, 2, 5, loc.startOffset, loc.endOffset, loc.toJson(), 0L, now, scope,
                        )
                        val ann = db.listAnnotations(book.bookId).first { it.id == rowId }
                        // Seed a locally generated binding under the verified test destination.
                        val ev = SyncOutboxEvent(
                            evId, SyncEntityType.ANNOTATION, sid, book.bookId, book.contentSha256, book.editionGroupId, 0L, SyncOp.UPSERT,
                            SyncWireCodec.encodeAnnotationPayload(
                                ann.kind.code, ann.colorHex, ann.noteText, ann.quote, 2, 5, loc.startOffset, loc.endOffset, loc.toJson(),
                            ),
                            now, destinationScope = scope,
                        )
                        SyncLocalStore.enqueueOutbox(db.writableDatabase, ev)
                        if (evId == NOTE3_EVENT_ID) note3Event = ev
                    }

                    db.addBookmark(book.bookId, 2, 5, ANCHOR_TEXT, loc.toJson())
                    val bmId = db.findBookmarkId(book.bookId, 2, 5) ?: error("Bookmark not found after add")
                    coord.queueBookmarkUpsert(book, bmId, 2, 5, ANCHOR_TEXT, loc, clientUpdatedAtMs = now)
                    db.updateProgress(book.bookId, 2, 5)
                    coord.queuePositionUpdate(book, 2, 5, loc, clientUpdatedAtMs = now)

                    val sync1 = coord.syncNow() as? SyncRunResult.Synced
                        ?: error("Expected Synced on a_stage")
                    check(sync1.applied == 5 && sync1.conflicts == 0) { "Unexpected a_stage result: $sync1" }

                    // Retry lost-response request (duplicate eventId idempotency check).
                    SyncLocalStore.enqueueOutbox(db.writableDatabase, note3Event.copy(submitted = true))
                    val dupRes = coord.syncNow() as? SyncRunResult.Synced
                        ?: error("Expected Synced on duplicate retry")
                    check(dupRes.duplicates == 1 && dupRes.applied == 0 && dupRes.latestSeq == sync1.latestSeq) {
                        "Duplicate retry failed idempotency: $dupRes vs $sync1"
                    }
                }

                "b_pull_and_order1_delete" -> {
                    configureAndEnableSync(ctx, originUrl, token)
                    val epub = File(ctx.cacheDir, "c12_ed2.epub")
                    writeRepeatedHrefEpub(epub, editionShift = true)
                    val imported = db.importFromUri(android.net.Uri.fromFile(epub), epub.name)
                    val book = SyncBookRef(imported.id, imported.contentSha256, imported.title, imported.author, 0, 0)

                    val coord = ReaderSyncCoordinator.forContext(ctx, db)
                    val scope = checkNotNull(ReaderSyncCoordinator.verifiedDestination(ctx)).scope
                    val pulled = coord.syncNow() as? SyncRunResult.Synced
                        ?: error("Expected Synced on b_pull")
                    check(pulled.pulled >= 5) { "Expected >=5 pulled events on B, got $pulled" }

                    // Verify second edition relocated spine 2 -> spine 3 (occ=1, NOT occ=0 at spine 2!)
                    val bBook = db.getBook(book.bookId)!!
                    check(bBook.lastChapterIndex == 3 && bBook.lastBlockIndex == 5) {
                        "Expected B position relocated to (3,5), got (${bBook.lastChapterIndex},${bBook.lastBlockIndex})"
                    }
                    val note3 = db.listAnnotations(book.bookId).firstOrNull { it.noteText == "C12 Visible Repeated Href Note" }
                        ?: error("Note 3 missing on B after pull")
                    check(note3.spineIndex == 3 && note3.blockIndex == 5 && note3.locator()?.hrefOccurrence == 1) {
                        "Note 3 wrong occurrence on B: spine=${note3.spineIndex}, block=${note3.blockIndex}, occ=${note3.locator()?.hrefOccurrence}"
                    }

                    // Order 1: B deletes Note 1 and pushes delete tombstone (rev 1 -> rev 2).
                    val note1 = db.listAnnotations(book.bookId).first { it.noteText == "C12 Note One Initial" }
                    ReaderSyncController.deleteAnnotation(ctx, db, bBook, note1.id)
                    check(db.listAnnotations(book.bookId).none { it.id == note1.id })
                    check(SyncLocalStore.listOutbox(db.readableDatabase, destinationScope = scope).single().let {
                        it.syncId == NOTE1_SYNC_ID && it.op == SyncOp.DELETE && it.baseRevision == 1L
                    }) { "Deleting the visible note must persist its scoped tombstone with the deletion" }
                    val pushDel = coord.syncNow() as? SyncRunResult.Synced
                        ?: error("Expected Synced on B delete push")
                    check(pushDel.applied == 1) { "Expected B delete applied, got $pushDel" }

                    // Order 2: B edits/moves Note 2 OFFLINE (do not push yet!) so A will reconnect first.
                    val note2 = db.listAnnotations(book.bookId).first { it.noteText == "C12 Note Two Initial" }
                    val movedNote2 = note2.copy(noteText = "C12 Note Two Moved By B", colorHex = "#86EFAC", blockIndex = 4, endOffset = 10)
                    SyncLocalStore.upsertAnnotationBySyncId(
                        db.writableDatabase, NOTE2_SYNC_ID, book.bookId, AnnotationKind.NOTE, "#86EFAC",
                        movedNote2.noteText, movedNote2.quote, 3, 4, 0, 10, movedNote2.locatorJson, 1L, 1_733_186_400_000L, scope,
                    )
                    coord.queueAnnotationUpsert(book, movedNote2, clientUpdatedAtMs = 1_733_186_400_000L)
                }

                "a_offline_and_reconnect" -> {
                    val book = findC12Book(db)
                    val coord = ReaderSyncCoordinator.forContext(ctx, db)

                    // Order 1: A edits Note 1 offline with +24h skewed clock (stale baseRevision=1 vs B's rev=2 delete).
                    val note1 = db.listAnnotations(book.bookId).first { it.noteText == "C12 Note One Initial" }
                    val updatedNote1 = note1.copy(noteText = "C12 Note One Offline Edit A +24h")
                    db.updateAnnotation(note1.id, note1.colorHex, updatedNote1.noteText)
                    coord.queueAnnotationUpsert(
                        book,
                        updatedNote1,
                        clientUpdatedAtMs = 1_733_186_400_000L,
                    )

                    // Order 2: A edits Note 2 offline with -24h skewed clock (baseRevision=1 -> commits rev=2 before B!).
                    val note2 = db.listAnnotations(book.bookId).first { it.noteText == "C12 Note Two Initial" }
                    val updatedNote2 = note2.copy(noteText = longNote2)
                    db.updateAnnotation(note2.id, note2.colorHex, updatedNote2.noteText)
                    coord.queueAnnotationUpsert(book, updatedNote2, clientUpdatedAtMs = 1_733_013_600_000L)

                    val rawRes = coord.syncNow()
                    val res = rawRes as? SyncRunResult.Synced
                        ?: error("Expected Synced on a_offline_and_reconnect, got $rawRes")
                    check(res.conflicts == 1 && res.applied == 1) {
                        "Expected 1 conflict (Note 1) + 1 applied (Note 2) on A, got $res"
                    }
                    // Note 1 must be tombstoned (not resurrected by +24h clock skew) & preserved in conflicts.
                    check(db.listAnnotations(book.bookId).none { it.noteText.contains("Note One") }) {
                        "Note 1 tombstone was resurrected on A!"
                    }
                    val conflicts = SyncLocalStore.listUnresolvedConflicts(db.readableDatabase)
                    check(conflicts.any { it.syncId == NOTE1_SYNC_ID && it.localJson.contains("Offline Edit A +24h") }) {
                        "Expected preserved conflict for Note 1 on A"
                    }
                }

                "b_reconnect_order2" -> {
                    val book = findC12Book(db)
                    val coord = ReaderSyncCoordinator.forContext(ctx, db)
                    val res = coord.syncNow() as? SyncRunResult.Synced
                        ?: error("Expected Synced on b_reconnect_order2")
                    check(res.conflicts == 1) { "Expected 1 conflict (Note 2) on B, got $res" }
                    // A's rev 2 edit (-24h clock) must be authoritative on B despite B's +24h clock!
                    val anns = db.listAnnotations(book.bookId)
                    val note2 = anns.firstOrNull { it.noteText == longNote2 }
                        ?: error("Expected A's complete rev 2 note after updating B's existing row")
                    val review = checkNotNull(ReaderSyncController.annotationConflict(ctx, db, note2))
                    check(review.remoteNoteText == longNote2 && review.localNoteText == "C12 Note Two Moved By B")
                    check(SyncConflictResolution.KEEP_BOTH in review.availableResolutions)
                    val conflicts = SyncLocalStore.listUnresolvedConflicts(db.readableDatabase)
                    check(conflicts.any { it.syncId == NOTE2_SYNC_ID && it.localJson.contains("Moved By B") }) {
                        "Expected preserved conflict for Note 2 on B"
                    }
                }

                "verify_ui_ed1", "verify_ui_ed2" -> {
                    val expectedSpine = if (phase == "verify_ui_ed1") 2 else 3
                    val book = findC12Book(db)
                    // Sync against the restarted server to verify continuity after server restart!
                    val coord = ReaderSyncCoordinator.forContext(ctx, db)
                    val syncAfterRestart = coord.syncNow() as? SyncRunResult.Synced
                        ?: error("Expected Synced after server restart")
                    check(syncAfterRestart.latestSeq >= 7L) { "Expected latestSeq >= 7 after restart, got $syncAfterRestart" }

                    val anns = db.listAnnotations(book.bookId)
                    check(anns.none { it.noteText.contains("Note One") }) { "Deleted Note 1 still present!" }
                    val note2 = anns.firstOrNull { it.noteText == longNote2 }
                        ?: error("Note 2 missing after relaunch: ${anns.map { it.noteText }}")
                    val note3 = anns.firstOrNull { it.noteText == "C12 Visible Repeated Href Note" }
                        ?: error("Note 3 missing after relaunch")
                    check(note2.spineIndex == expectedSpine && note2.blockIndex == 5) {
                        "Note 2 wrong jump target: (${note2.spineIndex},${note2.blockIndex}) expected ($expectedSpine,5)"
                    }
                    check(note3.spineIndex == expectedSpine && note3.blockIndex == 5 && note3.locator()?.hrefOccurrence == 1) {
                        "Note 3 wrong jump target: (${note3.spineIndex},${note3.blockIndex},occ=${note3.locator()?.hrefOccurrence})"
                    }

                    // Launch real ReaderActivity and verify visible anchor text at the synced jump target!
                    val intent = Intent(ctx, ReaderActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        putExtra("book_id", book.bookId)
                    }
                    val activity = instrumentation.startActivitySync(intent) as ReaderActivity
                    try {
                        val deadline = SystemClock.uptimeMillis() + 12_000L
                        var visibleMatch = false
                        while (SystemClock.uptimeMillis() < deadline && !visibleMatch) {
                            instrumentation.runOnMainSync {
                                val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                                if (list != null && list.childCount > 0) {
                                    for (i in 0 until list.childCount) {
                                        val txt = descendants(list.getChildAt(i))
                                            .filterIsInstance<TextView>()
                                            .joinToString(" ") { it.text.toString() }
                                        if (txt.contains(ANCHOR_TEXT)) {
                                            visibleMatch = true
                                            break
                                        }
                                    }
                                }
                            }
                            if (!visibleMatch) SystemClock.sleep(100L)
                        }
                        check(visibleMatch) { "Synced anchor text '$ANCHOR_TEXT' was not visible in ReaderActivity on $phase" }
                    } finally {
                        instrumentation.runOnMainSync { activity.finish() }
                    }
                }

                else -> error("Unknown c12SyncPhase: $phase")
            }
        } finally {
            db.close()
        }
    }

    /**
     * R660: Real SQLite BookDatabase + SyncLocalStore.onBookImportedCheckRehydrate must schedule
     * pending rehydration for scopes with pending annotation/bookmark outbox writes even when no
     * positive checkpoint exists (absent or explicit 0), without leaking to unrelated scopes/SHAs.
     */
    fun r660_sqliteImportHookQueuesRehydrationWithZeroOrAbsentCheckpoint(instrumentation: Instrumentation) {
        val ctx = instrumentation.targetContext
        val db = BookDatabase(ctx)
        val wdb = db.writableDatabase
        val shaTarget = "d".repeat(64)
        val shaOther = "e".repeat(64)
        val scopeTarget = "https://sync.example|r660-acct-1"
        val scopeOther = "https://sync.example|r660-acct-2"
        try {
            fun seedPendingOutbox(scope: String, sha: String) {
                SyncLocalStore.enqueueOutbox(
                    wdb,
                    SyncOutboxEvent(
                        eventId = "ev-r660-${System.nanoTime()}",
                        entityType = SyncEntityType.ANNOTATION,
                        syncId = "ann-r660-${System.nanoTime()}",
                        bookId = "book-r660",
                        bookSha256 = sha,
                        editionGroupId = "work:r660",
                        baseRevision = 0L,
                        op = SyncOp.UPSERT,
                        payloadJson = """{"kind":"NOTE","noteText":"offline"}""",
                        clientUpdatedAtMs = 100L,
                        createdAtMs = 100L,
                        destinationScope = scope,
                    ),
                )
            }

            // 1. Absent checkpoint + pending outbox -> schedules rehydration for scopeTarget only
            seedPendingOutbox(scopeTarget, shaTarget)
            SyncLocalStore.markBooksRemovedForSync(wdb, listOf(shaTarget))
            SyncLocalStore.onBookImportedCheckRehydrate(wdb, shaTarget)
            check(shaTarget in SyncLocalStore.listPendingBookRehydrationShas(wdb, scopeTarget)) {
                "R660 absent checkpoint must schedule pending rehydration"
            }
            check(SyncLocalStore.listPendingBookRehydrationShas(wdb, scopeOther).isEmpty()) {
                "R660 unrelated scope must not gain a rehydration marker"
            }
            check(shaOther !in SyncLocalStore.listPendingBookRehydrationShas(wdb, scopeTarget)) {
                "R660 unrelated SHA must not gain a rehydration marker"
            }
            SyncLocalStore.clearPendingBookRehydration(wdb, scopeTarget, shaTarget)

            // 2. Explicit zero checkpoint (last_server_seq = 0) + pending outbox -> schedules rehydration
            SyncLocalStore.setLastServerSeq(wdb, 0L, scopeTarget)
            SyncLocalStore.markBooksRemovedForSync(wdb, listOf(shaTarget))
            SyncLocalStore.onBookImportedCheckRehydrate(wdb, shaTarget)
            check(shaTarget in SyncLocalStore.listPendingBookRehydrationShas(wdb, scopeTarget)) {
                "R660 explicit zero checkpoint must schedule pending rehydration"
            }
            SyncLocalStore.clearPendingBookRehydration(wdb, scopeTarget, shaTarget)

            // 3. Positive checkpoint (last_server_seq = 1) with no outbox -> still schedules rehydration
            wdb.delete("sync_outbox", "destination_scope IN (?, ?)", arrayOf(scopeTarget, scopeOther))
            SyncLocalStore.setLastServerSeq(wdb, 1L, scopeTarget)
            SyncLocalStore.markBooksRemovedForSync(wdb, listOf(shaTarget))
            SyncLocalStore.onBookImportedCheckRehydrate(wdb, shaTarget)
            check(shaTarget in SyncLocalStore.listPendingBookRehydrationShas(wdb, scopeTarget)) {
                "R660 positive checkpoint must continue to schedule pending rehydration"
            }
        } finally {
            SyncLocalStore.clearPendingBookRehydration(wdb, scopeTarget, shaTarget)
            SyncLocalStore.clearPendingBookRehydration(wdb, scopeOther, shaTarget)
            wdb.delete("sync_outbox", "destination_scope IN (?, ?)", arrayOf(scopeTarget, scopeOther))
            wdb.delete("sync_state", "key IN (?, ?)", arrayOf("last_server_seq:$scopeTarget", "last_server_seq:$scopeOther"))
            db.close()
        }
    }
}
