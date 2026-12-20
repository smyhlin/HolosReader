package com.holos.reader.remote

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.holos.reader.R
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.HolosEngineHolder
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.TtsPlaybackController
import com.holos.reader.ui.AppStrings
import com.holos.reader.ui.ReaderActivity

/**
 * Foreground dataSync service that owns remote chapter Save Audio end-to-end
 * (transport, polling, download, validation, atomic publish, and cancellation)
 * so remote saves survive Activity recreation and backgrounding.
 */
class RemoteSaveService : Service() {
    internal data class Request(
        val bookId: String,
        val chapterIndex: Int,
        val title: String,
        val blocks: List<ReaderBlock>,
        val speed: Float,
        val endpoint: ReaderServerSettings.Endpoint,
        val adaptivePlan: ReaderAdaptivePlan?,
        val flashSr: ReaderFlashSrProfile?,
        val emotion: ReaderEmotionProfile?,
        val primary: String?,
        val contextualStress: ReaderContextualStressProfile?,
        val narrationControl: ReaderNarrationControl? = null,
        val singleVoiceProfile: ReaderSingleVoiceProfile? = null,
    )

    private data class ActiveRun(
        val handle: RemoteSaveHandle,
        val request: Request,
    )

    private var foregroundReady = false
    private var lastStartId = 0
    private var ownedRun: ActiveRun? = null
    private var workerThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        service = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_CANCEL) {
            intent.getStringExtra(EXTRA_OPERATION_ID)?.let(::cancelActive)
            if (ownedRun == null && pendingRun == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (ownedRun != null) return START_NOT_STICKY
        val run = pendingRun
        val initial = coordinator.status
        if (run == null || initial == null || !initial.running || initial.operationId != run.handle.operationId) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        createChannel()
        try {
            startForeground(NOTIFICATION_ID, notification(initial), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (error: RuntimeException) {
            pendingRun = null
            val message = error.localizedMessage ?: text("Не вдалося почати збереження аудіо", "Could not start audio save")
            coordinator.finish(run.handle.operationId, RemoteSaveTerminal.FAILED, message)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        notifications.cancel(RESULT_NOTIFICATION_ID)
        foregroundReady = true
        launchWorker(run)
        return START_NOT_STICKY
    }

    private fun launchWorker(run: ActiveRun) {
        ownedRun = run
        workerThread = Thread({ executeRemoteSave(run) }, "HolosRemoteSave").apply { start() }
    }

    private fun executeRemoteSave(run: ActiveRun) {
        val handle = run.handle
        val req = run.request
        val appContext = applicationContext
        var lastNotificationMs = -500L
        var lastPhase: RemoteSavePhase? = null
        val result = runCatching {
            val settings = ReaderServerSettings(appContext)
            if (settings.needsFlashSrChoice(req.endpoint)) {
                throw ReaderSaveException(
                    ReaderSaveStage.DISCOVER,
                    ReaderSaveProblem.API,
                    api = ReaderApiException(ReaderApiProblem.RECIPE_CHANGED),
                )
            }
            if (settings.needsExplicitSingleVoice(req.endpoint)) {
                throw ReaderSaveException(
                    ReaderSaveStage.DISCOVER,
                    ReaderSaveProblem.API,
                    api = ReaderApiException(ReaderApiProblem.ADAPTIVE_UNAVAILABLE),
                )
            }
            if (settings.needsNarrationControlsChoice(req.endpoint)) {
                throw ReaderSaveException(
                    ReaderSaveStage.DISCOVER,
                    ReaderSaveProblem.API,
                    api = ReaderApiException(ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE),
                )
            }
            fun permissionAllowed(): Boolean = settings.isAllowed(req.endpoint)
            fun configMatches(): Boolean =
                settings.remoteVoicePlan(req.endpoint) == req.adaptivePlan &&
                    settings.flashSrFor(req.endpoint) == req.flashSr &&
                    !settings.needsFlashSrChoice(req.endpoint) &&
                    settings.emotionWasRequested(req.endpoint) == (req.emotion != null) &&
                    settings.emotionFor(req.endpoint) == req.emotion &&
                    settings.contextualStressMatches(req.endpoint, req.contextualStress) &&
                    settings.narrationControlMatches(req.endpoint, req.narrationControl) &&
                    (req.singleVoiceProfile == null || settings.verifiedSingleVoiceProfile(req.endpoint) == req.singleVoiceProfile) &&
                    (req.emotion == null || settings.overview()?.voice?.name == req.primary)
            fun stillAllowed(): Boolean = handle.canCommit {
                permissionAllowed() && configMatches()
            }
            if (!stillAllowed()) {
                handle.cancellation.check()
                val problem = if (permissionAllowed()) ReaderSaveProblem.SETTINGS_CHANGED else ReaderSaveProblem.CONSENT
                throw ReaderSaveException(ReaderSaveStage.DISCOVER, problem)
            }
            val pronunciations = HolosEngineHolder.getRemotePronunciations(appContext)
            val directory = TtsPlaybackController.offlineDir(appContext)
            val stressifier by lazy { HolosEngineHolder.getRemoteStressifier(appContext, pronunciations) }
            val progress: (ReaderChapterRender.Phase, Int, Int) -> Unit = { phase, done, total ->
                handle.cancellation.check()
                val mappedPhase = when (phase) {
                    ReaderChapterRender.Phase.RENDERING -> RemoteSavePhase.RENDERING
                    ReaderChapterRender.Phase.DOWNLOADING -> RemoteSavePhase.DOWNLOADING
                }
                val message = when (phase) {
                    ReaderChapterRender.Phase.RENDERING ->
                        AppStrings.t(appContext, "Сервер готує аудіо ($done/$total)…", "Server rendering ($done/$total)…")
                    ReaderChapterRender.Phase.DOWNLOADING ->
                        AppStrings.t(appContext, "Завантаження аудіо ($done/$total)…", "Downloading audio ($done/$total)…")
                }
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - lastNotificationMs
                val shouldNotify = mappedPhase != lastPhase ||
                    (mappedPhase == RemoteSavePhase.DOWNLOADING && done > 0) ||
                    done >= total ||
                    elapsed >= 400L
                if (shouldNotify) {
                    lastNotificationMs = now
                    lastPhase = mappedPhase
                }
                val delayMs = if (!shouldNotify) (400L - elapsed).coerceAtLeast(1L) else 0L
                main.post {
                    val updated = coordinator.updateProgress(handle.operationId, mappedPhase, done, total, message)
                    if (updated != null && foregroundReady && ownedRun === run) {
                        if (shouldNotify) {
                            postNotification(NOTIFICATION_ID, updated)
                        } else {
                            main.postDelayed({
                                val latest = coordinator.status
                                if (latest != null && latest.operationId == handle.operationId &&
                                    latest.phase == mappedPhase && foregroundReady && ownedRun === run
                                ) {
                                    postNotification(NOTIFICATION_ID, latest)
                                }
                            }, delayMs)
                        }
                    }
                }
            }
            val api = ReaderApiV1(req.endpoint.origin, req.endpoint.token, appContext, req.endpoint.confirmedPlainLan)
            val contextualSession = req.contextualStress?.let { ReaderContextualStressSession(api, it) { stressifier } }
            val revision = contextualPronunciationRevision(pronunciations.revision, req.contextualStress)
            if (req.emotion != null && !req.emotion.paragraphPacing) {
                if (req.narrationControl?.isActive == true) {
                    throw ReaderSaveException(
                        ReaderSaveStage.PREPARE,
                        ReaderSaveProblem.API,
                        api = ReaderApiException(ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE),
                    )
                }
                val cache = ReaderEmotionCache(
                    directory,
                    req.bookId,
                    req.chapterIndex,
                    req.endpoint.origin,
                    emotionSpeedMilli(req.speed),
                    req.blocks,
                    req.emotion,
                    req.adaptivePlan,
                    requireNotNull(req.primary),
                    revision,
                )
                try {
                    ReaderEmotionSave(
                        ReaderEmotionClient(req.endpoint.origin, requireNotNull(req.endpoint.token), req.emotion),
                        contextualSession,
                        transportPolicy = { settings.liveTransportPolicy() },
                        networkCost = { api.networkCost() },
                    ) { stressifier }.render(
                        cache, handle.cancellation, ::stillAllowed,
                        onCommit = { publishReady -> handle.commitWith(::stillAllowed, publishReady) },
                        progress = progress,
                    )
                } catch (failure: ReaderSaveException) {
                    if (failure.stage == ReaderSaveStage.DISCOVER &&
                        (failure.api?.errorCode == "emotion_recipe_changed" ||
                            failure.api?.problem == ReaderApiProblem.EMOTION_UNAVAILABLE) &&
                        stillAllowed()
                    ) {
                        settings.markEmotionChanged(req.endpoint, req.emotion)
                    }
                    throw failure
                }
            } else {
                val cache = ReaderChapterCache(
                    directory,
                    req.bookId,
                    req.chapterIndex,
                    req.endpoint.origin,
                    req.speed,
                    req.blocks,
                    req.adaptivePlan.takeIf { req.flashSr == null },
                    req.flashSr,
                    revision,
                    emotionPacing = req.emotion?.takeIf { it.paragraphPacing },
                    narrationControl = req.narrationControl,
                    singleVoiceProfile = req.singleVoiceProfile,
                )
                ReaderChapterRender(api, collectDiagnostics = true, contextualStress = contextualSession) {
                    stressifier.stressify(it)
                }.render(
                    cache, handle.cancellation, ::stillAllowed,
                    onCommit = { publishReady -> handle.commitWith(::stillAllowed, publishReady) },
                    progress = progress,
                )
            }
        }
        val normalizedResult = result.recoverCatching { err ->
            if (err is ReaderSaveException && err.problem == ReaderSaveProblem.CONSENT) {
                val settings = ReaderServerSettings(appContext)
                if (settings.isAllowed(req.endpoint)) {
                    throw ReaderSaveException(err.stage, ReaderSaveProblem.SETTINGS_CHANGED, err.limit, err.api, err.jobFailure)
                }
            }
            throw err
        }
        main.post { finishRun(run, normalizedResult) }
    }

    private fun finishRun(run: ActiveRun, result: Result<*>) {
        val handle = run.handle
        if (ownedRun === run) {
            ownedRun = null
            workerThread = null
        }
        if (pendingRun === run) {
            pendingRun = null
        }
        val finished = coordinator.finishWorker(handle, result) { outcome, failure ->
            when (outcome) {
                RemoteSaveTerminal.SUCCEEDED ->
                    text("Аудіо розділу збережено на пристрої", "Chapter audio saved on this device")
                RemoteSaveTerminal.CANCELLED ->
                    text("Збереження скасовано", "Save cancelled")
                RemoteSaveTerminal.TIMED_OUT ->
                    text("Час фонового збереження вичерпано. Спробуйте ще раз.", "Background save timed out. Try again.")
                RemoteSaveTerminal.FAILED ->
                    errorMessage(this, failure, run.request.emotion != null)
            }
        }
        if (ownedRun == null && pendingRun == null) {
            foregroundReady = false
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        if (finished != null && !finished.presentedByUi && !finished.suppressed) {
            postNotification(RESULT_NOTIFICATION_ID, finished.status)
        } else if (finished?.suppressed == true) {
            notifications.cancel(RESULT_NOTIFICATION_ID)
        }
        if (ownedRun == null && pendingRun == null) {
            stopSelf(lastStartId)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        foregroundReady = false
        val run = ownedRun
        ownedRun = null
        val thread = workerThread
        workerThread = null
        if (run != null && pendingRun === run) {
            pendingRun = null
        }
        val timeoutMessage = text(
            "Час фонового збереження вичерпано. Спробуйте ще раз.",
            "Background save timed out. Try again.",
        )
        val finished = run?.let { coordinator.timeoutActive(it.handle.operationId, timeoutMessage) }
        if (finished != null) thread?.interrupt()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (finished != null && !finished.presentedByUi && !finished.suppressed) {
            postNotification(RESULT_NOTIFICATION_ID, finished.status)
        } else if (finished?.suppressed == true) {
            notifications.cancel(RESULT_NOTIFICATION_ID)
        }
        stopSelf()
    }

    override fun onDestroy() {
        foregroundReady = false
        val run = ownedRun
        ownedRun = null
        val thread = workerThread
        workerThread = null
        if (run != null) {
            if (pendingRun === run) pendingRun = null
            if (run.handle.requestCancel(byUser = false)) {
                coordinator.finish(
                    run.handle.operationId,
                    RemoteSaveTerminal.CANCELLED,
                    text("Збереження скасовано", "Save cancelled"),
                )
            }
            if (!run.handle.committed.get()) thread?.interrupt()
        }
        if (service === this) service = null
        super.onDestroy()
    }

    private val notifications get() = requireNotNull(getSystemService(NotificationManager::class.java))
    private fun text(uk: String, en: String) = AppStrings.t(this, uk, en)

    private fun createChannel() {
        notifications.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                text("Збереження аудіо з сервера", "Remote chapter audio save"),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { lockscreenVisibility = Notification.VISIBILITY_PUBLIC },
        )
    }

    private fun notification(status: RemoteSaveStatus): Notification {
        val openIntent = Intent(this, ReaderActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            data = Uri.parse("holos-remote-save-open:${Uri.encode(status.operationId)}")
            if (status.bookId.isNotBlank()) putExtra(ReaderActivity.EXTRA_BOOK_ID, status.bookId)
            putExtra(EXTRA_REMOTE_SAVE_CHAPTER_INDEX, status.chapterIndex)
            putExtra(EXTRA_OPERATION_ID, status.operationId)
        }
        val open = PendingIntent.getActivity(
            this,
            REQUEST_CODE_OPEN,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(status.title)
            .setContentText(status.message)
            .setStyle(Notification.BigTextStyle().bigText(status.message))
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(status.running)
            .setAutoCancel(!status.running)
            .apply {
                if (status.running) {
                    setProgress(100, status.percent ?: 0, status.percent == null)
                }
                if (status.running && !status.cancelling) {
                    val cancelIntent = Intent(this@RemoteSaveService, RemoteSaveService::class.java)
                        .setAction(ACTION_CANCEL)
                        .setData(Uri.parse("holos-remote-save:${Uri.encode(status.operationId)}"))
                        .putExtra(EXTRA_OPERATION_ID, status.operationId)
                    val cancel = PendingIntent.getService(
                        this@RemoteSaveService,
                        REQUEST_CODE_CANCEL,
                        cancelIntent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    addAction(
                        Notification.Action.Builder(
                            Icon.createWithResource(this@RemoteSaveService, R.drawable.ic_close),
                            text("Зупинити", "Stop"),
                            cancel,
                        ).build(),
                    )
                }
            }
            .build()
    }

    private fun postNotification(id: Int, status: RemoteSaveStatus) {
        if (Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            notifications.notify(id, notification(status))
        }
    }

    companion object {
        internal const val ACTION_CANCEL = "com.holos.reader.action.CANCEL_REMOTE_SAVE"
        internal const val EXTRA_OPERATION_ID = "operation_id"
        internal const val EXTRA_REMOTE_SAVE_CHAPTER_INDEX = "remote_save_chapter_index"
        private const val CHANNEL_ID = "remote_chapter_save"
        private const val NOTIFICATION_ID = 4301
        private const val RESULT_NOTIFICATION_ID = 4302
        private const val REQUEST_CODE_OPEN = 430
        private const val REQUEST_CODE_CANCEL = 431

        private val main = Handler(Looper.getMainLooper())
        private val coordinator = RemoteSaveCoordinator()
        private var application: Context? = null
        private var service: RemoteSaveService? = null
        @Volatile
        private var pendingRun: ActiveRun? = null

        internal val status: RemoteSaveStatus? get() = coordinator.status
        internal val completedRevision: Long get() = coordinator.completedRevision

        internal fun isRunning(): Boolean = coordinator.activeHandle != null

        internal fun observe(
            listener: (RemoteSaveStatus?) -> Unit,
            onTerminal: ((RemoteSaveStatus) -> Boolean)? = null,
        ) = coordinator.observe(listener, onTerminal)

        internal fun removeObserver(listener: (RemoteSaveStatus?) -> Unit) =
            coordinator.removeObserver(listener)

        internal fun markResultPresented(operationId: String) {
            coordinator.markResultPresented(operationId)
            application?.getSystemService(NotificationManager::class.java)?.cancel(RESULT_NOTIFICATION_ID)
        }

        internal fun start(context: Context, request: Request, permissionHost: Activity? = null): String? {
            val appContext = context.applicationContext
            application = appContext
            val handle = coordinator.start(
                bookId = request.bookId,
                chapterIndex = request.chapterIndex,
                title = request.title,
                initialMessage = AppStrings.t(appContext, "Підключення до сервера…", "Connecting to the server…"),
                emotion = request.emotion != null,
            ) ?: return null
            val run = ActiveRun(handle, request)
            pendingRun = run
            try {
                appContext.startForegroundService(Intent(appContext, RemoteSaveService::class.java))
            } catch (error: RuntimeException) {
                if (pendingRun === run) pendingRun = null
                coordinator.finish(
                    handle.operationId,
                    RemoteSaveTerminal.FAILED,
                    error.localizedMessage ?: AppStrings.t(appContext, "Не вдалося почати збереження аудіо", "Could not start audio save"),
                )
                return null
            }
            if (permissionHost != null &&
                Build.VERSION.SDK_INT >= 33 &&
                permissionHost.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !ReaderPreferences(appContext).modelDownloadNotificationPermissionAsked
            ) {
                ReaderPreferences(appContext).modelDownloadNotificationPermissionAsked = true
                permissionHost.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 430)
            }
            return handle.operationId
        }

        /**
         * Serializes book deletion against in-flight Save Audio final publication per book (#803).
         * Cancels/suppresses matching active saves and clears stale notifications after DB deletion commits.
         */
        internal fun <T> withBooksDeleted(
            bookIds: Collection<String>,
            action: (markDeleted: () -> Unit) -> T,
        ): T = coordinator.withBooksDeleted(
            bookIds = bookIds,
            onInvalidated = { inv ->
                val activeService = service
                val handle = inv.cancelledHandle
                val manager = application?.getSystemService(NotificationManager::class.java)
                if (handle != null && activeService?.ownedRun?.handle === handle) {
                    activeService.workerThread?.interrupt()
                    manager?.cancel(NOTIFICATION_ID)
                }
                if (inv.clearedStatus != null) {
                    manager?.cancel(RESULT_NOTIFICATION_ID)
                }
            },
            action = action,
        )

        /** Cancels the active remote save only if [expectedOperationId] matches the running operation. */
        internal fun cancelActive(expectedOperationId: String): Boolean {
            val context = application
            val cancellingMessage = if (context != null) {
                AppStrings.t(context, "Зупинка генерації…", "Stopping generation…")
            } else {
                "Stopping generation…"
            }
            val handle = coordinator.cancelActive(expectedOperationId, cancellingMessage) ?: return false
            val activeService = service
            if (activeService?.ownedRun?.handle === handle) {
                activeService.workerThread?.interrupt()
                coordinator.status?.let { activeService.postNotification(NOTIFICATION_ID, it) }
            }
            return true
        }

        internal fun errorMessage(context: Context, failure: ReaderSaveException?, emotion: Boolean = false): String =
            formatRemoteSaveErrorMessage(AppStrings.isEnglish(context), failure, emotion)

        internal fun errorMessage(english: Boolean, failure: ReaderSaveException?, emotion: Boolean = false): String =
            formatRemoteSaveErrorMessage(english, failure, emotion)
    }
}

internal fun formatRemoteSaveErrorMessage(
    english: Boolean,
    failure: ReaderSaveException?,
    emotion: Boolean = false,
): String {
    fun tr(uk: String, en: String) = if (english) en else uk
    val apiProblem = failure?.api?.problem
    val typedAvailability = apiProblem in setOf(
        ReaderApiProblem.ADAPTIVE_UNAVAILABLE,
        ReaderApiProblem.PRIVATE_VOICE_UNAVAILABLE,
        ReaderApiProblem.AUDIO_ADDON_UNAVAILABLE,
        ReaderApiProblem.NO_SPEECH,
        ReaderApiProblem.EMOTION_UNAVAILABLE,
        ReaderApiProblem.CONTEXTUAL_STRESS_UNAVAILABLE,
        ReaderApiProblem.INCOMPATIBLE,
    )
    if (emotion && !typedAvailability && (failure?.api?.httpStatus in setOf(413, 422) ||
            apiProblem == ReaderApiProblem.PREPARATION_FAILED ||
            failure?.problem == ReaderSaveProblem.INVALID_CHAPTER)
    ) {
        return tr(
            "Розділ не відповідає лімітам модуляції темпу. Змініть режим у налаштуваннях і спробуйте ще раз.",
            "This chapter does not fit Emotion Pacing’s limits. Change the mode in settings and try again.",
        )
    }
    if (emotion && failure?.stage == ReaderSaveStage.DISCOVER &&
        (failure.api?.problem == ReaderApiProblem.INCOMPATIBLE ||
            (failure.api?.problem == ReaderApiProblem.RECIPE_CHANGED && failure.api.errorCode == "emotion_recipe_changed"))
    ) {
        return tr(
            "Сервер не підтвердив модуляцію темпу. Перевірте підключення або вимкніть цей режим у налаштуваннях.",
            "The server did not confirm Emotion Pacing. Retest the connection or turn it off in settings.",
        )
    }
    if (failure?.stage == ReaderSaveStage.DISCOVER && failure.api?.problem == ReaderApiProblem.RECIPE_CHANGED) {
        return tr(
            "Профіль офлайн-голосу сервера змінився. Протестуйте підключення в налаштуваннях сервера й повторіть збереження.",
            "The server's offline voice profile changed. Retest the connection in Server settings and try saving again.",
        )
    }
    return when (failure?.problem) {
        ReaderSaveProblem.NOT_ADVERTISED ->
            tr("Сервер не пропонує збереження аудіо. Перевірте токен і налаштування сервера.", "The server does not offer Save Audio. Check its access token and settings.")
        ReaderSaveProblem.EMPTY ->
            tr("У розділі немає тексту для озвучення.", "This chapter has no text to narrate.")
        ReaderSaveProblem.BLOCK_LIMIT ->
            tr("Забагато абзаців для сервера. Ліміт: ${failure.limit}.", "Too many paragraphs for the server. Limit: ${failure.limit}.")
        ReaderSaveProblem.SEGMENT_LIMIT ->
            tr("Абзац перевищує ліміт сервера: ${failure.limit} фрагментів.", "A paragraph exceeds the server limit of ${failure.limit} segments.")
        ReaderSaveProblem.BYTE_LIMIT ->
            tr("Розділ перевищує ліміт сервера: ${failure.limit} байтів.", "The chapter exceeds the server limit of ${failure.limit} bytes.")
        ReaderSaveProblem.CONSENT ->
            tr("Увімкніть віддалене озвучення для цього сервера й повторіть.", "Enable remote narration for this server and try again.")
        ReaderSaveProblem.SETTINGS_CHANGED ->
            tr("Налаштування озвучення змінилися під час збереження. Повторіть збереження.", "Narration settings changed during save. Try saving again.")
        ReaderSaveProblem.TIMED_OUT ->
            tr("Сервер не завершив озвучення розділу. Перевірте сервер і повторіть.", "The server did not finish the chapter. Check the server and try again.")
        ReaderSaveProblem.JOB_STOPPED -> when (failure.jobFailure) {
            ReaderJobFailure.STAGE_UNAVAILABLE ->
                tr(
                    "Тимчасове сховище сервера недоступне. Перевірте вільне місце та права на сервері.",
                    "The server’s temporary job storage is unavailable. Check server storage and permissions.",
                )
            ReaderJobFailure.EMOTION_PACING_FAILED ->
                tr(
                    "Модель динамічних емоцій не завершила обробку. Повторіть або вимкніть її в налаштуваннях.",
                    "The Dynamic Emotions model could not finish. Retry or turn it off in Settings.",
                )
            ReaderJobFailure.EMOTION_RECEIPT_FAILED ->
                tr(
                    "Не вдалося підтвердити результат динамічних емоцій на сервері. Повторіть або вимкніть їх у налаштуваннях.",
                    "The server could not verify the Dynamic Emotions output. Retry or turn it off in Settings.",
                )
            ReaderJobFailure.NO_SPEECH ->
                tr("Модель сервера не змогла озвучити розділ. Перевірте вибраний голос.", "The server model produced no speech. Check the selected voice.")
            ReaderJobFailure.OUTPUT_LIMIT ->
                tr("Аудіо перевищило ліміт сервера.", "The audio exceeded the server’s output limit.")
            ReaderJobFailure.ARTIFACT_WRITE_FAILED, ReaderJobFailure.ARTIFACT_PUBLISH_FAILED ->
                tr("Сервер не записав аудіо. Перевірте вільне місце на сервері.", "The server could not write the audio. Check its free storage.")
            else ->
                tr("Сервер не завершив озвучення розділу. Перевірте сервер і повторіть.", "The server did not finish the chapter. Check the server and try again.")
        }
        ReaderSaveProblem.JOB_LOST ->
            tr("Завдання озвучення на сервері втрачено або воно застаріло. Повторіть збереження.", "The server Save Audio job expired or was lost after a restart. Save the chapter again.")
        ReaderSaveProblem.INVALID_ARTIFACT ->
            tr("Не вдалося перевірити отримане аудіо. Повторіть збереження.", "The downloaded audio did not pass validation. Try saving again.")
        ReaderSaveProblem.STORAGE ->
            tr("Не вдалося записати аудіо. Перевірте вільне місце.", "Could not write the audio. Check free storage.")
        ReaderSaveProblem.API -> when (failure.api?.problem) {
            ReaderApiProblem.AUTHENTICATION ->
                tr("Сервер відмовив у доступі. Перевірте токен і дозволи.", "Server access denied. Check the access token and permissions.")
            ReaderApiProblem.TLS, ReaderApiProblem.REDIRECT ->
                tr("Не вдалося перевірити адресу HTTPS. Відкрийте налаштування сервера.", "The HTTPS origin could not be verified. Open the server settings.")
            ReaderApiProblem.CONTEXTUAL_STRESS_UNAVAILABLE, ReaderApiProblem.CONTEXTUAL_STRESS_REJECTED ->
                tr(
                    "Не вдалося перевірити контекстні наголоси. Перевірте сервер або вимкніть режим.",
                    "Could not verify Contextual Stress. Test the connection or turn it off in settings.",
                )
            ReaderApiProblem.EMOTION_UNAVAILABLE ->
                tr(
                    "Динамічні емоції недоступні на сервері. Перевірте сервер або вимкніть їх у налаштуваннях.",
                    "Dynamic Emotions is unavailable on this server. Test the connection or turn it off in settings.",
                )
            ReaderApiProblem.PRIVATE_VOICE_UNAVAILABLE ->
                tr(
                    "Вибраний власний голос більше недоступний на сервері. Оновіть каталог сервера й виберіть заміну.",
                    "The selected private voice is no longer available on the server. Refresh the server catalog and choose a replacement.",
                )
            ReaderApiProblem.AUDIO_ADDON_UNAVAILABLE ->
                tr(
                    "Модуль FlashSR недоступний на сервері. Перевірте з’єднання із сервером або вимкніть FlashSR у налаштуваннях.",
                    "FlashSR is unavailable on the server. Retest the server or disable FlashSR in Settings.",
                )
            ReaderApiProblem.NO_SPEECH ->
                tr(
                    "Модель сервера не змогла озвучити розділ. Перевірте вибраний голос.",
                    "The server model produced no speech. Check the selected voice.",
                )
            ReaderApiProblem.RECIPE_CHANGED ->
                tr("Рецепт сервера змінився. Перевірте сервер перед повтором.", "The server recipe changed. Check the server before retrying.")
            ReaderApiProblem.JOB_SPOOL_UNAVAILABLE ->
                tr("Тимчасове сховище сервера недоступне. Перевірте вільне місце та права на сервері.", "The server’s temporary job storage is unavailable. Check server storage and permissions.")
            ReaderApiProblem.BUSY ->
                tr("Сервер зайнятий. Спробуйте пізніше.", "The server is busy. Try again later.")
            ReaderApiProblem.DIRECT_LAN_REQUIRED ->
                tr(
                    "Сервер без HTTPS потребує тієї самої локальної мережі Wi-Fi або Ethernet.",
                    "A server without HTTPS requires the same local Wi-Fi or Ethernet network.",
                )
            ReaderApiProblem.LAN_POLICY_DENIED ->
                tr(
                    "Android не дозволив пряме з’єднання. Якщо можливо, використайте довірену HTTPS-адресу.",
                    "Android did not allow the direct connection. Use the server’s trusted HTTPS address if reachable.",
                )
            ReaderApiProblem.NETWORK ->
                tr("З’єднання з сервером перервано. Перевірте мережу й повторіть.", "The server connection was interrupted. Check the network and try again.")
            ReaderApiProblem.PREPARED_UNAVAILABLE ->
                tr("Сервер не підтримує збереження підготовленого тексту Reader. Оновіть сервер.", "The server does not support prepared Reader text for Save Audio. Update the server.")
            ReaderApiProblem.PREPARATION_FAILED ->
                tr("Не вдалося підготувати текст. Перевірте словник наголосів.", "Could not prepare the text. Check the pronunciation dictionary.")
            ReaderApiProblem.ADAPTIVE_UNAVAILABLE ->
                tr("Адаптивні голоси недоступні для збереження на сервері. Вимкніть їх або виберіть локальне озвучення.", "Adaptive voices are unavailable for server Save Audio. Turn them off or use on-device narration.")
            ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE ->
                tr("Сервер не підтримує вибрані параметри дикції. Перевірте сервер або скиньте їх у налаштуваннях.", "The server does not support the selected narration controls. Check the server or reset them in Settings.")
            ReaderApiProblem.NARRATION_CONTROLS_INVALID ->
                tr("Параметри дикції виходять за межі сервера. Перевірте налаштування озвучення.", "Narration controls are outside the server limits. Review narration settings.")
            ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED ->
                tr(
                    "Завантаження заблоковано режимом економії трафіку в мобільній мережі. Підключіться до Wi-Fi або змініть політику трафіку.",
                    "Blocked by Data Saver on a metered network. Connect to Wi-Fi or adjust your Data Saver policy.",
                )
            else -> when {
                failure.api?.httpStatus == 413 ->
                    tr("Сервер відхилив завеликий розділ.", "The server rejected a chapter that was too large.")
                failure.stage in setOf(ReaderSaveStage.WAV, ReaderSaveStage.INDEX, ReaderSaveStage.READY) ->
                    tr("Сервер не надав перевірені файли аудіо. Повторіть збереження.", "The server did not return verifiable audio files. Try saving again.")
                else ->
                    tr("Сервер відхилив запит на збереження. Перевірте сумісність Reader API.", "The server rejected Save Audio. Check Reader API compatibility.")
            }
        }
        ReaderSaveProblem.INVALID_CHAPTER, null ->
            tr("Не вдалося підготувати розділ до збереження.", "Could not prepare this chapter for saving.")
    }
}
