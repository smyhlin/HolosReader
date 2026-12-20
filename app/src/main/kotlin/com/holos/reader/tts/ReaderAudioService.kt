package com.holos.reader.tts

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.holos.reader.R
import com.holos.reader.epub.BookDatabase
import com.holos.reader.ui.AppStrings
import com.holos.reader.ui.ReaderActivity
import com.holos.reader.util.BitmapDecode

/**
 * Foreground Media Playback Service (pure framework Android, zero-AndroidX):
 * - Android 14/15 compliant 3-arg `registerReceiver(..., RECEIVER_NOT_EXPORTED)`
 * - Framework `MediaSession` + `Notification.MediaStyle` for lock-screen, Bluetooth & headset controls
 * - `AudioFocusRequest` handling (auto-pause on calls/other media, resume after transient loss)
 * - `PARTIAL_WAKE_LOCK` during active synthesis/playback so CPU doesn't throttle with screen off
 * - Carries `EXTRA_BOOK_ID` in notification PendingIntent so tapping always returns to the active book
 */
class ReaderAudioService : Service() {

    private var mediaSession: MediaSession? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                handleBecomingNoisy(
                    controller = snapshotOwnership()?.controller,
                    autoResume = focusAutoResume,
                    onReleaseWakeLock = ::releaseWakeLock,
                )
                updateMediaSessionState()
                updateNotification(currentTitle, currentSubtitle)
            }
        }
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        handleAudioFocusChange(
            focusChange = focusChange,
            controller = snapshotOwnership()?.controller,
            autoResume = focusAutoResume,
            onAcquireWakeLock = ::acquireWakeLock,
            onReleaseWakeLock = ::releaseWakeLock,
        )
        updateMediaSessionState()
        updateNotification(currentTitle, currentSubtitle)
    }

    private var isInForeground: Boolean = false

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        createChannel()
        audioManager = getSystemService(AudioManager::class.java)
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(noisyReceiver, filter)
        }
        initMediaSession()
    }

    private fun initMediaSession() {
        try {
            val session = MediaSession(this, "HolosReaderSession")
            session.setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    focusAutoResume.clear()
                    val ctrl = snapshotOwnership()?.controller
                    if (ctrl != null && ctrl.isPlaying && ctrl.isPaused) {
                        if (requestAudioFocus() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                            ctrl.resumeIfPaused()
                            acquireWakeLock()
                        } else {
                            ctrl.pauseIfPlaying()
                            releaseWakeLock()
                        }
                        updateMediaSessionState()
                        updateNotification(currentTitle, currentSubtitle)
                    }
                }

                override fun onPause() {
                    handleExplicitPause(
                        controller = snapshotOwnership()?.controller,
                        autoResume = focusAutoResume,
                        onReleaseWakeLock = ::releaseWakeLock,
                    )
                    updateMediaSessionState()
                    updateNotification(currentTitle, currentSubtitle)
                }

                override fun onStop() {
                    val binding = snapshotOwnership()
                    focusAutoResume.clear()
                    if (binding != null) {
                        dispatchStop(expectedOwnershipGeneration = binding.generation)
                    }
                    abandonAudioFocus()
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }

                override fun onSkipToNext() {
                    focusAutoResume.clear()
                    dispatchSkipNext()
                }

                override fun onSkipToPrevious() {
                    focusAutoResume.clear()
                    dispatchSkipPrev()
                }

                override fun onSeekTo(pos: Long) {
                    focusAutoResume.clear()
                    dispatchSeekToPosition(pos)
                }
            })
            session.isActive = true
            mediaSession = session
            activeSessionToken = session.sessionToken
        } catch (e: Exception) {
            Log.w(TAG, "MediaSession init failed", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_PAUSE -> {
                focusAutoResume.clear()
                val ctrl = snapshotOwnership()?.controller
                if (ctrl != null && ctrl.isPlaying) {
                    if (ctrl.isPaused) {
                        if (requestAudioFocus() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                            ctrl.resumeIfPaused()
                            acquireWakeLock()
                        } else {
                            releaseWakeLock()
                        }
                    } else {
                        ctrl.pauseIfPlaying()
                        releaseWakeLock()
                    }
                }
                updateMediaSessionState()
                updateNotification(currentTitle, currentSubtitle)
            }
            ACTION_PREV -> {
                focusAutoResume.clear()
                dispatchSkipPrev()
            }
            ACTION_NEXT -> {
                focusAutoResume.clear()
                dispatchSkipNext()
            }
            ACTION_REFRESH -> {
                if (intent.hasExtra(EXTRA_OWNERSHIP_GEN) &&
                    currentOwnershipGeneration() != intent.getLongExtra(EXTRA_OWNERSHIP_GEN, 0L)
                ) return START_NOT_STICKY
                intent.getStringExtra(EXTRA_TITLE)?.let { currentTitle = it }
                intent.getStringExtra(EXTRA_SUBTITLE)?.let { currentSubtitle = it }
                intent.getStringExtra(EXTRA_ALBUM)?.let { currentAlbum = it }
                if (intent.hasExtra(EXTRA_POS_MS)) currentPositionMs = intent.getLongExtra(EXTRA_POS_MS, currentPositionMs)
                if (intent.hasExtra(EXTRA_DUR_MS)) currentDurationMs = intent.getLongExtra(EXTRA_DUR_MS, currentDurationMs)
                if (intent.hasExtra(EXTRA_SPEED)) currentSpeed = intent.getFloatExtra(EXTRA_SPEED, currentSpeed)
                if (snapshotOwnership()?.controller?.isPaused == true) releaseWakeLock() else acquireWakeLock()
                updateMediaSessionMetadata(currentTitle, currentSubtitle)
                updateMediaSessionState()
                updateNotification(currentTitle, currentSubtitle)
            }
            ACTION_RESUME -> {
                focusAutoResume.clear()
                val ctrl = snapshotOwnership()?.controller
                if (ctrl != null && ctrl.isPlaying && ctrl.isPaused) {
                    if (requestAudioFocus() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                        ctrl.resumeIfPaused()
                        acquireWakeLock()
                    } else {
                        ctrl.pauseIfPlaying()
                        releaseWakeLock()
                    }
                    updateMediaSessionState()
                    updateNotification(currentTitle, currentSubtitle)
                }
            }
            ACTION_STOP -> {
                // On API 26-30, if startForegroundService() was called before stop arrived,
                // satisfy the startForeground() contract before tearing down the service to avoid
                // RemoteServiceException("Context.startForegroundService() did not then call Service.startForeground()").
                ensureForegroundIfPending()
                val expectedOwnerGen = if (intent.hasExtra(EXTRA_OWNERSHIP_GEN)) {
                    intent.getLongExtra(EXTRA_OWNERSHIP_GEN, 0L)
                } else null
                val expectedSessionGen = if (intent.hasExtra(EXTRA_SESSION_GEN)) {
                    intent.getLongExtra(EXTRA_SESSION_GEN, 0L)
                } else null
                val binding = snapshotOwnership()
                if (binding != null && !dispatchStop(
                        expectedOwnershipGeneration = expectedOwnerGen,
                        expectedSessionGeneration = expectedSessionGen,
                    )
                ) {
                    return START_NOT_STICKY
                }
                focusAutoResume.clear()
                abandonAudioFocus()
                releaseWakeLock()
                if (isInForeground) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    isInForeground = false
                }
                stopSelf()
            }
            else -> {
                val requestedOwnershipGen = intent?.getLongExtra(EXTRA_OWNERSHIP_GEN, 0L) ?: 0L
                if (requestedOwnershipGen > 0L && currentOwnershipGeneration() != requestedOwnershipGen) {
                    ensureForegroundIfPending()
                    return START_NOT_STICKY
                }
                focusAutoResume.clear()
                currentTitle = intent?.getStringExtra(EXTRA_TITLE) ?: "HolosReader"
                currentSubtitle = intent?.getStringExtra(EXTRA_SUBTITLE)
                    ?: AppStrings.t(this, "Озвучення книги…", "Reading aloud…")
                intent?.getStringExtra(EXTRA_ALBUM)?.let { currentAlbum = it }
                intent?.getStringExtra(EXTRA_BOOK_ID)?.let {
                    if (it != currentBookId) cachedCoverBitmap = null
                    currentBookId = it
                }
                if (intent?.hasExtra(EXTRA_POS_MS) == true) currentPositionMs = intent.getLongExtra(EXTRA_POS_MS, 0L)
                if (intent?.hasExtra(EXTRA_DUR_MS) == true) currentDurationMs = intent.getLongExtra(EXTRA_DUR_MS, 0L)
                if (intent?.hasExtra(EXTRA_SPEED) == true) currentSpeed = intent.getFloatExtra(EXTRA_SPEED, 1.0f)

                updateMediaSessionMetadata(currentTitle, currentSubtitle)
                val fgOk = promoteToForeground(buildNotification(currentTitle, currentSubtitle))
                if (!fgOk) {
                    stopSelf()
                }
                val sessionGen = intent?.getLongExtra(EXTRA_SESSION_GEN, 0L) ?: 0L
                val ownerSnapshot = snapshotOwnership()
                val ownerStillCurrent = requestedOwnershipGen == 0L || ownerSnapshot?.generation == requestedOwnershipGen
                val ownerCtrl = if (ownerStillCurrent) ownerSnapshot?.controller else null
                if (fgOk) {
                    if (requestAudioFocus() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                        acquireWakeLock()
                        if (sessionGen > 0L) {
                            ownerCtrl?.onAudioFocusGranted(sessionGen)
                        }
                    } else {
                        if (sessionGen > 0L) {
                            ownerCtrl?.onAudioFocusDenied(sessionGen)
                        } else {
                            ownerCtrl?.pauseIfPlaying()
                        }
                        releaseWakeLock()
                    }
                    updateMediaSessionState()
                    updateNotification(currentTitle, currentSubtitle)
                } else if (sessionGen > 0L) {
                    ownerCtrl?.onAudioFocusDenied(sessionGen)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun ensureForegroundIfPending() {
        if (pendingForegroundStart && !isInForeground) {
            promoteToForeground(buildNotification(currentTitle, currentSubtitle))
        }
    }

    private fun promoteToForeground(notif: Notification): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            pendingForegroundStart = false
            isInForeground = true
            true
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed", e)
            pendingForegroundStart = false
            false
        }
    }

    override fun onDestroy() {
        isServiceRunning = false
        pendingForegroundStart = false
        isInForeground = false
        try { unregisterReceiver(noisyReceiver) } catch (e: Exception) {
            Log.w(TAG, "unregisterReceiver failed", e)
        }
        abandonAudioFocus()
        releaseWakeLock()
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (e: Exception) {
            Log.w(TAG, "MediaSession release failed", e)
        }
        mediaSession = null
        activeSessionToken = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun requestAudioFocus(): Int {
        val am = audioManager ?: return AudioManager.AUDIOFOCUS_REQUEST_FAILED
        return try {
            if (focusRequest == null) {
                focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setOnAudioFocusChangeListener(focusChangeListener)
                    .build()
            }
            focusRequest?.let { am.requestAudioFocus(it) } ?: AudioManager.AUDIOFOCUS_REQUEST_FAILED
        } catch (e: Exception) {
            Log.w(TAG, "AudioFocus request failed", e)
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        try {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
        } catch (e: Exception) {
            Log.w(TAG, "AudioFocus abandon failed", e)
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HolosReader:TtsPlayback")?.apply {
                    setReferenceCounted(false)
                }
            }
            // Renew the 4h safety ceiling on playback refreshes (setReferenceCounted(false)) so long sessions never hit a gap.
            wakeLock?.acquire(4 * 60 * 60 * 1000L)
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock acquire failed", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock release failed", e)
        }
    }

    private fun loadCoverBitmap(): Bitmap? {
        cachedCoverBitmap?.let { return it }
        val bid = currentBookId ?: return null
        return try {
            val db = BookDatabase(this)
            val rec = db.getBook(bid) ?: return null
            val cf = db.getCoverFile(rec) ?: return null
            BitmapDecode.decodeFileBounded(cf.absolutePath, 256)?.also { cachedCoverBitmap = it }
        } catch (_: Exception) {
            null
        }
    }

    private fun updateMediaSessionMetadata(title: String, subtitle: String) {
        try {
            val mdBuilder = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, currentAlbum)
            if (currentDurationMs > 0L) {
                mdBuilder.putLong(MediaMetadata.METADATA_KEY_DURATION, currentDurationMs)
            }
            loadCoverBitmap()?.let { bmp ->
                mdBuilder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, bmp)
                mdBuilder.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, bmp)
            }
            mediaSession?.setMetadata(mdBuilder.build())
        } catch (e: Exception) {
            Log.w(TAG, "MediaMetadata update failed", e)
        }
    }

    private fun updateMediaSessionState() {
        try {
            val ctrl = activeController
            val stateCode = when {
                ctrl == null || !ctrl.isPlaying -> PlaybackState.STATE_STOPPED
                ctrl.isPaused -> PlaybackState.STATE_PAUSED
                else -> PlaybackState.STATE_PLAYING
            }
            val actions = PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_STOP or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_SEEK_TO
            val speed = if (stateCode == PlaybackState.STATE_PLAYING) currentSpeed else 0f
            val pos = if (currentDurationMs > 0L) currentPositionMs.coerceIn(0L, currentDurationMs) else 0L
            val ps = PlaybackState.Builder()
                .setActions(actions)
                .setState(stateCode, pos, speed)
                .build()
            mediaSession?.setPlaybackState(ps)
        } catch (e: Exception) {
            Log.w(TAG, "PlaybackState update failed", e)
        }
    }

    private fun updateNotification(title: String, subtitle: String) {
        val nm = getSystemService(NotificationManager::class.java)
        try {
            nm?.notify(NOTIF_ID, buildNotification(title, subtitle))
        } catch (e: Exception) {
            Log.w(TAG, "Notification notify failed", e)
        }
    }

    private fun buildNotification(title: String, subtitle: String): Notification {
        val binding = snapshotOwnership()
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, binding?.notificationTargetActivity ?: ReaderActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                currentBookId?.let { putExtra(ReaderActivity.EXTRA_BOOK_ID, it) }
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val prevIntent = PendingIntent.getService(
            this, 3,
            Intent(this, ReaderAudioService::class.java).setAction(ACTION_PREV),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pauseIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ReaderAudioService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val nextIntent = PendingIntent.getService(
            this, 4,
            Intent(this, ReaderAudioService::class.java).setAction(ACTION_NEXT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this, 2,
            Intent(this, ReaderAudioService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val paused = binding?.controller?.isPaused == true
        val prevLabel = AppStrings.t(this, "Назад", "Previous")
        val pauseLabel = if (paused) AppStrings.t(this, "Продовжити", "Resume") else AppStrings.t(this, "Пауза", "Pause")
        val nextLabel = AppStrings.t(this, "Далі", "Next")
        val pausedSub = AppStrings.t(this, "На паузі", "Paused")
        val stopLabel = AppStrings.t(this, "Стоп", "Stop")

        val prevIcon = Icon.createWithResource(this, R.drawable.ic_skip_prev)
        val pauseIcon = Icon.createWithResource(this, if (paused) R.drawable.ic_play else R.drawable.ic_pause)
        val nextIcon = Icon.createWithResource(this, R.drawable.ic_skip_next)
        val stopIcon = Icon.createWithResource(this, R.drawable.ic_stop)

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSmallIcon(R.drawable.ic_stat_holos)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(!paused)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(prevIcon, prevLabel, prevIntent).build())
            .addAction(Notification.Action.Builder(pauseIcon, pauseLabel, pauseIntent).build())
            .addAction(Notification.Action.Builder(nextIcon, nextLabel, nextIntent).build())

        loadCoverBitmap()?.let { builder.setLargeIcon(it) }

        mediaSession?.sessionToken?.let { token ->
            builder.setStyle(
                Notification.MediaStyle()
                    .setMediaSession(token)
                    .setShowActionsInCompactView(0, 1, 2)
            )
        }
        return builder.build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                AppStrings.t(this, "Озвучення книг HolosReader", "HolosReader Audio Playback"),
                NotificationManager.IMPORTANCE_LOW,
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    companion object {
        private const val TAG = "ReaderAudioService"
        private const val CHANNEL_ID = "holos_reader_audio"
        private const val NOTIF_ID = 7701
        const val ACTION_START = "com.holos.reader.ACTION_START"
        const val ACTION_TOGGLE_PAUSE = "com.holos.reader.ACTION_TOGGLE_PAUSE"
        const val ACTION_PREV = "com.holos.reader.ACTION_PREV"
        const val ACTION_NEXT = "com.holos.reader.ACTION_NEXT"
                const val ACTION_REFRESH = "com.holos.reader.ACTION_REFRESH"
        const val ACTION_RESUME = "com.holos.reader.ACTION_RESUME"
        const val ACTION_STOP = "com.holos.reader.ACTION_STOP"
        const val EXTRA_SESSION_GEN = "session_gen"
        const val EXTRA_OWNERSHIP_GEN = "ownership_gen"
        const val EXTRA_TITLE = "title"
        const val EXTRA_SUBTITLE = "subtitle"
        const val EXTRA_ALBUM = "album"
        const val EXTRA_BOOK_ID = "book_id"
        const val EXTRA_POS_MS = "pos_ms"
        const val EXTRA_DUR_MS = "dur_ms"
        const val EXTRA_SPEED = "speed"

        internal data class OwnershipBinding(
            val generation: Long,
            val controller: MediaPlaybackController,
            val notificationTargetActivity: Class<out android.app.Activity>?,
            val onSkipNext: (() -> Unit)?,
            val onSkipPrev: (() -> Unit)?,
            val onSeekFraction: ((Float) -> Unit)?,
            val onStop: (() -> Unit)?,
            val onRetire: (() -> Unit)?,
        )

        private val handoffLock = Any()
        private val ownershipLock = Any()
        private var ownershipGenerationCounter: Long = 0L
        private var activeHandoffGeneration: Long = 0L
        @Volatile
        private var ownershipBinding: OwnershipBinding? = null

        internal fun snapshotOwnership(): OwnershipBinding? =
            synchronized(ownershipLock) { ownershipBinding }

        internal fun currentOwnershipGeneration(): Long =
            synchronized(ownershipLock) { ownershipBinding?.generation ?: 0L }

        fun isCurrentOwner(owner: MediaPlaybackController?, expectedOwnershipGeneration: Long? = null): Boolean {
            if (owner == null) return false
            return synchronized(ownershipLock) {
                val cur = ownershipBinding ?: return@synchronized false
                cur.controller === owner &&
                    (expectedOwnershipGeneration == null || cur.generation == expectedOwnershipGeneration)
            }
        }

        /**
         * Serializes ownership transfer: retires any displaced controller first, then publishes
         * the new controller, transport callbacks, notification target, and generation together.
         * Never invokes external retirement hooks while holding [ownershipLock].
         */
        fun claimOwnership(
            controller: MediaPlaybackController,
            notificationTargetActivity: Class<out android.app.Activity>?,
            onSkipNext: (() -> Unit)? = null,
            onSkipPrev: (() -> Unit)? = null,
            onSeekFraction: ((Float) -> Unit)? = null,
            onStop: (() -> Unit)? = null,
            onRetire: (() -> Unit)? = null,
        ): Long = synchronized(handoffLock) {
            val displaced: OwnershipBinding?
            val handoffGen: Long
            synchronized(ownershipLock) {
                val current = ownershipBinding
                handoffGen = ++ownershipGenerationCounter
                activeHandoffGeneration = handoffGen
                displaced = if (current != null && current.controller !== controller) current else null
                if (displaced != null) {
                    focusAutoResume.clear()
                    currentDurationMs = 0L
                    currentPositionMs = 0L
                }
            }
            try {
                if (displaced != null) {
                    if (displaced.onRetire != null) {
                        displaced.onRetire.invoke()
                    } else {
                        displaced.controller.stop()
                    }
                }
            } finally {
                synchronized(ownershipLock) {
                    ownershipBinding = OwnershipBinding(
                        generation = handoffGen,
                        controller = controller,
                        notificationTargetActivity = notificationTargetActivity,
                        onSkipNext = onSkipNext,
                        onSkipPrev = onSkipPrev,
                        onSeekFraction = onSeekFraction,
                        onStop = onStop,
                        onRetire = onRetire,
                    )
                    if (activeHandoffGeneration == handoffGen) {
                        activeHandoffGeneration = 0L
                    }
                }
            }
            handoffGen
        }

        /**
         * Releases ownership atomically (controller, callbacks, and notification target together)
         * only when [owner] (and optional [expectedOwnershipGeneration]) still owns the service.
         */
        fun currentOwnershipGenerationIfOwner(owner: MediaPlaybackController?): Long {
            if (owner == null) return 0L
            return synchronized(ownershipLock) {
                val current = ownershipBinding ?: return@synchronized 0L
                if (current.controller === owner) current.generation else 0L
            }
        }

        fun releaseOwnershipIfOwner(
            owner: MediaPlaybackController?,
            expectedOwnershipGeneration: Long? = null,
        ): Boolean {
            if (owner == null) return false
            return synchronized(ownershipLock) {
                if (activeHandoffGeneration != 0L) return@synchronized false
                val current = ownershipBinding ?: return@synchronized false
                if (current.controller !== owner) return@synchronized false
                if (expectedOwnershipGeneration != null && current.generation != expectedOwnershipGeneration) {
                    return@synchronized false
                }
                ownershipBinding = null
                true
            }
        }

        internal fun dispatchSkipNext(): Boolean {
            val action = snapshotOwnership()?.onSkipNext ?: return false
            action.invoke()
            return true
        }

        internal fun dispatchSkipPrev(): Boolean {
            val action = snapshotOwnership()?.onSkipPrev ?: return false
            action.invoke()
            return true
        }

        internal fun dispatchSeekFraction(fraction: Float): Boolean {
            val action = snapshotOwnership()?.onSeekFraction ?: return false
            action.invoke(fraction.coerceIn(0f, 1f))
            return true
        }

        internal fun dispatchStop(
            expectedOwnershipGeneration: Long? = null,
            expectedSessionGeneration: Long? = null,
        ): Boolean {
            val binding = snapshotOwnership() ?: return false
            if (expectedOwnershipGeneration != null && binding.generation != expectedOwnershipGeneration) {
                return false
            }
            if (expectedSessionGeneration != null &&
                (binding.controller as? ReaderPlaybackController)?.currentSessionGeneration != expectedSessionGeneration
            ) {
                return false
            }
            val stopAction = binding.onStop
            if (stopAction != null) {
                stopAction.invoke()
            } else {
                binding.controller.stop()
            }
            return true
        }

        internal fun dispatchSeekToPosition(positionMs: Long): Boolean {
            val binding = snapshotOwnership() ?: return false
            val action = binding.onSeekFraction ?: return false
            val dur = currentDurationMs
            if (dur <= 0L) return false
            val frac = (positionMs.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
            action.invoke(frac)
            return true
        }

        var activeController: MediaPlaybackController?
            get() = synchronized(ownershipLock) { ownershipBinding?.controller }
            set(value) {
                synchronized(ownershipLock) {
                    if (value == null) {
                        ownershipBinding = null
                    } else {
                        val cur = ownershipBinding
                        val gen = ++ownershipGenerationCounter
                        ownershipBinding = OwnershipBinding(
                            generation = gen,
                            controller = value,
                            notificationTargetActivity = cur?.notificationTargetActivity,
                            onSkipNext = cur?.onSkipNext,
                            onSkipPrev = cur?.onSkipPrev,
                            onSeekFraction = cur?.onSeekFraction,
                            onStop = if (cur?.controller === value) cur.onStop else null,
                            onRetire = if (cur?.controller === value) cur.onRetire else null,
                        )
                    }
                }
            }

        var activeNotificationTargetActivity: Class<out android.app.Activity>?
            get() = synchronized(ownershipLock) { ownershipBinding?.notificationTargetActivity }
            set(value) {
                synchronized(ownershipLock) {
                    val cur = ownershipBinding ?: return@synchronized
                    ownershipBinding = cur.copy(notificationTargetActivity = value)
                }
            }

        @Volatile
        internal var activeSessionToken: MediaSession.Token? = null

        var onSkipNextAction: (() -> Unit)?
            get() = synchronized(ownershipLock) { ownershipBinding?.onSkipNext }
            set(value) {
                synchronized(ownershipLock) {
                    val cur = ownershipBinding ?: return@synchronized
                    ownershipBinding = cur.copy(onSkipNext = value)
                }
            }

        var onSkipPrevAction: (() -> Unit)?
            get() = synchronized(ownershipLock) { ownershipBinding?.onSkipPrev }
            set(value) {
                synchronized(ownershipLock) {
                    val cur = ownershipBinding ?: return@synchronized
                    ownershipBinding = cur.copy(onSkipPrev = value)
                }
            }

        var onSeekFractionAction: ((Float) -> Unit)?
            get() = synchronized(ownershipLock) { ownershipBinding?.onSeekFraction }
            set(value) {
                synchronized(ownershipLock) {
                    val cur = ownershipBinding ?: return@synchronized
                    ownershipBinding = cur.copy(onSeekFraction = value)
                }
            }
        @Volatile
        private var currentTitle: String = "HolosReader"
        @Volatile
        private var currentSubtitle: String = "Озвучення книги…"
        @Volatile
        private var currentAlbum: String = "HolosReader"
        @Volatile
        private var currentBookId: String? = null
        @Volatile
        private var cachedCoverBitmap: Bitmap? = null
        @Volatile
        private var currentPositionMs: Long = 0L
        @Volatile
        private var currentDurationMs: Long = 0L
        @Volatile
        private var currentSpeed: Float = 1.0f
        @Volatile
        internal var isServiceRunning: Boolean = false
        @Volatile
        internal var pendingForegroundStart: Boolean = false
        internal val focusAutoResume = AudioFocusAutoResumeState()

        fun clearPendingAutoResume() {
            focusAutoResume.clear()
        }

        fun start(
            context: Context,
            title: String,
            subtitle: String,
            bookId: String? = null,
            album: String? = null,
            positionMs: Long = 0L,
            durationMs: Long = 0L,
            speed: Float = 1.0f,
            sessionGen: Long = 0L,
            ownershipGen: Long = 0L,
        ) {
            val intent = Intent(context, ReaderAudioService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_SUBTITLE, subtitle)
                if (album != null) putExtra(EXTRA_ALBUM, album)
                if (bookId != null) putExtra(EXTRA_BOOK_ID, bookId)
                putExtra(EXTRA_POS_MS, positionMs)
                putExtra(EXTRA_DUR_MS, durationMs)
                putExtra(EXTRA_SPEED, speed)
                if (sessionGen > 0L) putExtra(EXTRA_SESSION_GEN, sessionGen)
                if (ownershipGen > 0L) putExtra(EXTRA_OWNERSHIP_GEN, ownershipGen)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    pendingForegroundStart = true
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                pendingForegroundStart = false
                Log.w(TAG, "Unable to start foreground service", e)
                if (sessionGen > 0L) {
                    val ownerSnapshot = snapshotOwnership()
                    if (ownershipGen == 0L || ownerSnapshot?.generation == ownershipGen) {
                        ownerSnapshot?.controller?.onAudioFocusDenied(sessionGen)
                    }
                }
            }
        }

        fun requestResume(context: Context) {
            val intent = Intent(context, ReaderAudioService::class.java).apply {
                action = ACTION_RESUME
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to request audio focus resume", e)
                snapshotOwnership()?.controller?.pauseIfPlaying()
            }
        }

        internal fun applyRefreshIfAllowed(
            title: String? = null,
            subtitle: String? = null,
            album: String? = null,
            positionMs: Long? = null,
            durationMs: Long? = null,
            speed: Float? = null,
            owner: MediaPlaybackController? = null,
            ownershipGen: Long = 0L,
        ): Boolean {
            if (owner != null && !isCurrentOwner(owner, ownershipGen.takeIf { it > 0L })) return false
            if (title != null) currentTitle = title
            if (subtitle != null) currentSubtitle = subtitle
            if (album != null) currentAlbum = album
            if (positionMs != null) currentPositionMs = positionMs
            if (durationMs != null) currentDurationMs = durationMs
            if (speed != null) currentSpeed = speed
            return true
        }

        fun refresh(
            context: Context,
            title: String? = null,
            subtitle: String? = null,
            album: String? = null,
            positionMs: Long? = null,
            durationMs: Long? = null,
            speed: Float? = null,
            owner: MediaPlaybackController? = null,
            ownershipGen: Long = 0L,
        ) {
            if (!applyRefreshIfAllowed(title, subtitle, album, positionMs, durationMs, speed, owner, ownershipGen)) return
            if (!isServiceRunning && !pendingForegroundStart) return
            try {
                val intent = Intent(context, ReaderAudioService::class.java).setAction(ACTION_REFRESH).apply {
                    if (title != null) putExtra(EXTRA_TITLE, title)
                    if (subtitle != null) putExtra(EXTRA_SUBTITLE, subtitle)
                    if (album != null) putExtra(EXTRA_ALBUM, album)
                    if (positionMs != null) putExtra(EXTRA_POS_MS, positionMs)
                    if (durationMs != null) putExtra(EXTRA_DUR_MS, durationMs)
                    if (speed != null) putExtra(EXTRA_SPEED, speed)
                    if (ownershipGen > 0L) putExtra(EXTRA_OWNERSHIP_GEN, ownershipGen)
                }
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to refresh foreground service", e)
            }
        }

        internal fun handleAudioFocusChange(
            focusChange: Int,
            controller: MediaPlaybackController?,
            autoResume: AudioFocusAutoResumeState,
            onAcquireWakeLock: () -> Unit,
            onReleaseWakeLock: () -> Unit,
        ) {
            when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    autoResume.clear()
                    controller?.pauseIfPlaying(immediate = true)
                    onReleaseWakeLock()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    if (autoResume.onTransientLoss(controller)) {
                        controller?.pauseIfPlaying(immediate = true)
                        onReleaseWakeLock()
                    }
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    if (autoResume.consumeIfEligible(controller)) {
                        if (controller?.resumeIfPaused() == true) {
                            onAcquireWakeLock()
                        }
                    }
                }
            }
        }

        internal fun handleExplicitPause(
            controller: MediaPlaybackController?,
            autoResume: AudioFocusAutoResumeState,
            onReleaseWakeLock: () -> Unit,
        ) {
            autoResume.clear()
            controller?.pauseIfPlaying()
            onReleaseWakeLock()
        }

        internal fun handleBecomingNoisy(
            controller: MediaPlaybackController?,
            autoResume: AudioFocusAutoResumeState,
            onReleaseWakeLock: () -> Unit,
        ) {
            autoResume.clear()
            controller?.pauseIfPlaying(immediate = true)
            onReleaseWakeLock()
        }

        internal fun shouldStopForOwner(owner: MediaPlaybackController?): Boolean {
            if (owner == null) return true
            return synchronized(ownershipLock) {
                if (activeHandoffGeneration != 0L) return@synchronized false
                val current = ownershipBinding
                current == null || current.controller === owner
            }
        }

        internal fun shouldStopForOwner(
            owner: MediaPlaybackController?,
            expectedGeneration: Long?,
            expectedOwnershipGeneration: Long? = null,
        ): Boolean {
            if (!shouldStopForOwner(owner)) return false
            if (expectedOwnershipGeneration != null) {
                val actualOwnershipGen = synchronized(ownershipLock) { ownershipBinding?.generation }
                if (actualOwnershipGen != null && actualOwnershipGen != expectedOwnershipGeneration) return false
            }
            if (expectedGeneration != null) {
                val actualGen = (owner as? ReaderPlaybackController)?.currentSessionGeneration
                if (actualGen != expectedGeneration) return false
            }
            return true
        }

        fun stopIfOwner(
            context: Context,
            owner: MediaPlaybackController?,
            expectedGeneration: Long? = null,
            expectedOwnershipGeneration: Long? = null,
        ) {
            if (!shouldStopForOwner(owner, expectedGeneration, expectedOwnershipGeneration)) return
            stopServiceForGeneration(context, expectedGeneration, expectedOwnershipGeneration)
        }

        fun stop(context: Context) = stopServiceForGeneration(context, null, null)

        private fun stopServiceForGeneration(
            context: Context,
            expectedGeneration: Long?,
            expectedOwnershipGeneration: Long?,
        ) {
            try {
                if (pendingForegroundStart) {
                    // Never call stopService() on API 26-30 while startForegroundService() is still pending;
                    // route through ACTION_STOP so onStartCommand satisfies startForeground() before stopping.
                    context.startService(Intent(context, ReaderAudioService::class.java).setAction(ACTION_STOP).apply {
                        if (expectedGeneration != null) putExtra(EXTRA_SESSION_GEN, expectedGeneration)
                        if (expectedOwnershipGeneration != null) putExtra(EXTRA_OWNERSHIP_GEN, expectedOwnershipGeneration)
                    })
                } else {
                    context.stopService(Intent(context, ReaderAudioService::class.java))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to stop foreground service", e)
            }
        }
    }
}

internal class AudioFocusAutoResumeState {
    private var pendingController: MediaPlaybackController? = null
    private var pendingGeneration: Long? = null

    val hasPendingAutoResume: Boolean
        @Synchronized get() = pendingController != null

    @Synchronized
    fun onTransientLoss(controller: MediaPlaybackController?): Boolean {
        if (controller == null || !controller.isPlaying || controller.isPaused) {
            return false
        }
        pendingController = controller
        pendingGeneration = (controller as? ReaderPlaybackController)?.currentSessionGeneration
        return true
    }

    @Synchronized
    fun consumeIfEligible(controller: MediaPlaybackController?): Boolean {
        val expectedController = pendingController ?: return false
        val expectedGen = pendingGeneration
        pendingController = null
        pendingGeneration = null
        if (controller == null || controller !== expectedController) return false
        if (!controller.isPlaying || !controller.isPaused) return false
        if (expectedGen != null) {
            val currentGen = (controller as? ReaderPlaybackController)?.currentSessionGeneration
            if (currentGen != expectedGen) return false
        }
        return true
    }

    @Synchronized
    fun clear() {
        pendingController = null
        pendingGeneration = null
    }
}
