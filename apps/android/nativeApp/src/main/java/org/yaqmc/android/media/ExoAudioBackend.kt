package org.yaqmc.android.media

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import org.yaqmc.android.core.CoreManager
import org.yaqmc.android.lyrics.DesktopLyricsController

@OptIn(UnstableApi::class)
class ExoAudioBackend(context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dataSourceFactory = DefaultDataSource.Factory(context.applicationContext)
    private val exoPlayer: ExoPlayer
    @Volatile private var desiredVolume: Float = 1f

    private fun runOnMainNow(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.postAtFrontOfQueue(block)
        }
    }

    @Volatile var currentPositionMs: Long = 0L
        private set
    @Volatile var durationMs: Long = C.TIME_UNSET
        private set
    @Volatile var isPlaying: Boolean = false
        private set
    @Volatile var isBuffering: Boolean = false
        private set
    @Volatile var isEnded: Boolean = false
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile var errorKind: String? = null
        private set

    /** Stream id of the loaded source, sent with every state report (main-thread owned). */
    private var loadedStreamId: Long = 0L

    /**
     * Bumped on every load and stop from JNI/worker or main threads.
     *
     * Each callback and posted block captures the epoch it belongs to, so work
     * queued by a previous track (including a preceding `stop()`) cannot report
     * stale state or overwrite the current track's stream id.
     */
    private val loadEpoch = AtomicLong(0L)
    private var activeListener: Player.Listener? = null
    private var stallWatchStartPosMs: Long = -1L
    private var stallRecoveryAttempts: Int = 0
    private val playheadStallWatch = Runnable { checkPlayheadStall() }

    /**
     * Fails a load whose source never reaches READY or ERROR.
     *
     * Media3 reports neither success nor failure while a data source stalls, so
     * without an upper bound Core would sit in `buffering` forever after a
     * black-holed request. The runnable is replaced on every load and removed on
     * stop, and it re-checks the epoch before touching state.
     */
    private var prepareTimeoutTask: Runnable? = null

    private val progressUpdater = object : Runnable {
        override fun run() {
            if (!isPlaying || !CoreManager.isUiVisible) return
            currentPositionMs = exoPlayer.currentPosition
            val playerDuration = exoPlayer.duration
            if (playerDuration != C.TIME_UNSET) {
                durationMs = playerDuration
            }
            reportState()
            mainHandler.postDelayed(this, PROGRESS_UPDATE_INTERVAL_MS)
        }
    }

    /**
     * Ultra-low-frequency background position anchor (1.5s post-start calibration, then every 20s)
     * so HyperLyrics / Lyricon stays millisecond-synced after track transitions and AudioTrack
     * warmup with ~0.00% CPU overhead.
     */
    private val bgCalibrationUpdater = object : Runnable {
        override fun run() {
            if (!isPlaying || CoreManager.isUiVisible) return
            currentPositionMs = exoPlayer.currentPosition
            val playerDuration = exoPlayer.duration
            if (playerDuration != C.TIME_UNSET) {
                durationMs = playerDuration
            }
            reportState()
            mainHandler.postDelayed(this, BG_CALIBRATION_INTERVAL_MS)
        }
    }

    /** Immediately syncs position without restarting foreground polling (used on background transition). */
    fun syncPositionNow() {
        mainHandler.post {
            mainHandler.removeCallbacks(progressUpdater)
            mainHandler.removeCallbacks(bgCalibrationUpdater)
            if (!isPlaying) return@post
            currentPositionMs = exoPlayer.currentPosition
            val playerDuration = exoPlayer.duration
            if (playerDuration != C.TIME_UNSET) {
                durationMs = playerDuration
            }
            reportState()
            if (!CoreManager.isUiVisible) {
                mainHandler.postDelayed(bgCalibrationUpdater, BG_CALIBRATION_INTERVAL_MS)
            }
        }
    }

    /** Immediately syncs position and resumes 1 Hz UI polling after returning to the foreground. */
    fun resumeProgressUpdates() {
        mainHandler.post {
            mainHandler.removeCallbacks(bgCalibrationUpdater)
            if (!isPlaying) return@post
            currentPositionMs = exoPlayer.currentPosition
            val playerDuration = exoPlayer.duration
            if (playerDuration != C.TIME_UNSET) {
                durationMs = playerDuration
            }
            reportState()
            mainHandler.removeCallbacks(progressUpdater)
            if (CoreManager.isUiVisible) {
                mainHandler.postDelayed(progressUpdater, PROGRESS_UPDATE_INTERVAL_MS)
            }
        }
    }

    init {
        val appContext = context.applicationContext
        val yaqmcDataSourceFactory = NativeAudioDataSourceFactory(dataSourceFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(yaqmcDataSourceFactory)
        val renderersFactory = OptimizedAudioRenderersFactory(appContext)

        val attributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        // 30-60s / 32MB buffer lets lossless/Hi-Res FLAC burst-fill once and then idle the
        // loader for 30s+ instead of thrashing against Media3's 12.5MB default cap.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 30_000,
                /* maxBufferMs = */ 60_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 3_000,
            )
            .setTargetBufferBytes(32 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        exoPlayer = ExoPlayer.Builder(appContext, renderersFactory, mediaSourceFactory)
            .setLooper(Looper.getMainLooper())
            .setLoadControl(loadControl)
            .setAudioAttributes(attributes, /* handleAudioFocus = */ false)
            .setWakeMode(C.WAKE_MODE_NONE)
            .experimentalSetDynamicSchedulingEnabled(true)
            .build()

        // ExoPlayer only allows its configuration to be touched on its application (main) looper.
        mainHandler.post {
            // Enable Media3 Audio Offload + dynamic scheduling for minimal background CPU/power;
            // auto-disables offload dynamically if the stall watchdog ever catches a silent freeze.
            val offloadPreferences = TrackSelectionParameters.AudioOffloadPreferences.Builder()
                .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED)
                .setIsGaplessSupportRequired(false)
                .setIsSpeedChangeSupportRequired(false)
                .build()

            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                .buildUpon()
                .setAudioOffloadPreferences(offloadPreferences)
                .build()

            exoPlayer.addAudioOffloadListener(object : ExoPlayer.AudioOffloadListener {
                override fun onSleepingForOffloadChanged(isSleepingForOffload: Boolean) {
                    android.util.Log.i("YAQMC.Offload", "qq sleepingForOffload=$isSleepingForOffload")
                }
            })
        }
    }

    /**
     * Binds listener callbacks to the load epoch they belong to.
     *
     * Media3 dispatches state changes and errors on the main thread, so a
     * callback queued for the previous track can arrive after a new `load()`.
     * Each listener checks its own epoch and drops stale reports.
     */
    private fun attachListener(epoch: Long) {
        activeListener?.let { exoPlayer.removeListener(it) }
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (epoch != loadEpoch.get()) return
                if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                    clearPrepareTimeout()
                }
                isBuffering = playbackState == Player.STATE_BUFFERING
                isEnded = playbackState == Player.STATE_ENDED
                if (playbackState == Player.STATE_READY) {
                    val playerDuration = exoPlayer.duration
                    if (playerDuration != C.TIME_UNSET) {
                        durationMs = playerDuration
                    }
                }
                currentPositionMs = exoPlayer.currentPosition
                reportState()
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (epoch != loadEpoch.get()) return
                val playerDuration = exoPlayer.duration
                if (playerDuration != C.TIME_UNSET && playerDuration > 0L && playerDuration != durationMs) {
                    durationMs = playerDuration
                    currentPositionMs = exoPlayer.currentPosition
                    reportState()
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                if (epoch != loadEpoch.get()) return
                isPlaying = playing
                currentPositionMs = exoPlayer.currentPosition
                DesktopLyricsController.onPlaybackStateChanged(playing)
                reportState()
                mainHandler.removeCallbacks(progressUpdater)
                mainHandler.removeCallbacks(bgCalibrationUpdater)
                if (playing) {
                    if (CoreManager.isUiVisible) {
                        mainHandler.postDelayed(progressUpdater, FIRST_BEAT_CALIBRATION_MS)
                    } else {
                        mainHandler.postDelayed(bgCalibrationUpdater, BG_INITIAL_CALIBRATION_DELAY_MS)
                    }
                    schedulePlayheadStallWatch(exoPlayer.currentPosition)
                } else {
                    cancelPlayheadStallWatch()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (epoch != loadEpoch.get()) return
                clearPrepareTimeout()
                cancelPlayheadStallWatch()
                errorKind = classifyError(error)
                lastError = error.message
                isPlaying = false
                isBuffering = false
                reportState()
            }
        }
        activeListener = listener
        exoPlayer.addListener(listener)
    }

    private fun clearPrepareTimeout() {
        prepareTimeoutTask?.let { mainHandler.removeCallbacks(it) }
        prepareTimeoutTask = null
    }

    private fun schedulePrepareTimeout(epoch: Long) {
        clearPrepareTimeout()
        val timeout = Runnable {
            if (epoch != loadEpoch.get()) return@Runnable
            if (errorKind != null || isEnded) return@Runnable
            if (!isBuffering) return@Runnable
            errorKind = KIND_SOURCE
            lastError = "Media3 did not prepare the source within ${PREPARE_TIMEOUT_MS / 1_000}s"
            isBuffering = false
            isPlaying = false
            reportState()
        }
        prepareTimeoutTask = timeout
        mainHandler.postDelayed(timeout, PREPARE_TIMEOUT_MS)
    }

    private fun beginLoad(
        streamId: Long,
        durationHintMs: Long,
        configurePlayer: () -> Unit,
    ): Boolean {
        val epoch = loadEpoch.incrementAndGet()

        mainHandler.post {
            if (epoch != loadEpoch.get()) return@post
            clearPrepareTimeout()
            mainHandler.removeCallbacks(progressUpdater)
            mainHandler.removeCallbacks(bgCalibrationUpdater)
            loadedStreamId = streamId
            lastError = null
            errorKind = null

            isEnded = false
            isPlaying = false
            isBuffering = true
            currentPositionMs = 0L
            durationMs = if (durationHintMs > 0L) durationHintMs else C.TIME_UNSET

            attachListener(epoch)
            try {
                exoPlayer.volume = desiredVolume
                configurePlayer()
                exoPlayer.prepare()
                reportState()
                schedulePrepareTimeout(epoch)
            } catch (error: RuntimeException) {
                clearPrepareTimeout()
                errorKind = KIND_SOURCE
                lastError = sanitizePlaybackError(error)
                isBuffering = false
                isPlaying = false
                reportState()
            }
        }
        return true
    }

    fun load(streamId: Long, localPath: String?, format: String): Boolean {
        val mimeType = mimeTypeForFormat(format)
        val mediaItem = if (!localPath.isNullOrEmpty()) {
            MediaItem.Builder()
                .setUri(Uri.fromFile(File(localPath)))
                .setMimeType(mimeType)
                .build()
        } else {
            MediaItem.Builder()
                .setUri(Uri.parse("yaqmc-stream://stream/$streamId"))
                .setMimeType(mimeType)
                .build()
        }
        return beginLoad(streamId, C.TIME_UNSET) {
            // PlaybackService holds a single yaqmc:playback WakeLock (with 1.5s transition grace);
            // WAKE_MODE_NONE avoids a duplicate ExoPlayer:WakeLockManager and continuous WifiLock.
            exoPlayer.setWakeMode(C.WAKE_MODE_NONE)
            exoPlayer.setMediaItem(mediaItem)
        }
    }

    fun loadProtectedHls(
        streamId: Long,
        manifestUrl: String,
        licenseUrl: String,
        durationMs: Long,
    ): Boolean {
        val manifestUri = Uri.parse(manifestUrl)
        val licenseUri = Uri.parse(licenseUrl)
        if (!isLoopbackHttp(manifestUri) ||
            !isLoopbackHttp(licenseUri) ||
            manifestUri.authority != licenseUri.authority
        ) {
            return false
        }
        val mediaItem = MediaItem.Builder()
            .setUri(manifestUri)
            .setMimeType(MimeTypes.APPLICATION_M3U8)
            .build()
        return beginLoad(streamId, durationMs) {
            exoPlayer.setWakeMode(C.WAKE_MODE_NONE)
            val drmCallback = HttpMediaDrmCallback(licenseUrl, dataSourceFactory)
            val drmSessionManager = DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .build(drmCallback)
            val protectedSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
                .setDrmSessionManagerProvider { drmSessionManager }
            exoPlayer.setMediaSource(protectedSourceFactory.createMediaSource(mediaItem))
        }
    }
    private fun cancelPlayheadStallWatch() {
        mainHandler.removeCallbacks(playheadStallWatch)
        stallWatchStartPosMs = -1L
    }

    private fun schedulePlayheadStallWatch(startPosMs: Long) {
        mainHandler.removeCallbacks(playheadStallWatch)
        if (!exoPlayer.playWhenReady) return
        stallWatchStartPosMs = startPosMs.coerceAtLeast(0L)
        mainHandler.postDelayed(playheadStallWatch, STALL_WATCH_DELAY_MS)
    }

    private fun checkPlayheadStall() {
        if (!exoPlayer.playWhenReady || isEnded) return
        if (exoPlayer.playbackState == Player.STATE_ENDED || exoPlayer.playbackState == Player.STATE_IDLE) return
        val startPos = stallWatchStartPosMs
        val currentPos = exoPlayer.currentPosition.coerceAtLeast(0L)
        if (startPos < 0L || currentPos != startPos) {
            stallRecoveryAttempts = 0
            stallWatchStartPosMs = -1L
            return
        }
        if (stallRecoveryAttempts == 0) {
            stallRecoveryAttempts = 1
            android.util.Log.w("YAQMC.Offload", "qq playhead stalled at ${currentPos}ms; disabling offload & flushing")
            val disableOffload = TrackSelectionParameters.AudioOffloadPreferences.Builder()
                .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
                .build()
            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                .buildUpon()
                .setAudioOffloadPreferences(disableOffload)
                .build()
            exoPlayer.seekTo(currentPos)
            exoPlayer.prepare()
            exoPlayer.play()
            schedulePlayheadStallWatch(currentPos)
        } else {
            stallRecoveryAttempts = 0
        }
    }

    fun play() {
        runOnMainNow {
            if (CoreManager.activeEngineOwner.engine != CoreManager.PlaybackEngine.RUST) return@runOnMainNow
            exoPlayer.volume = desiredVolume
            val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
            if (exoPlayer.mediaItemCount > 0 && exoPlayer.playbackState == Player.STATE_IDLE) {
                exoPlayer.prepare()
            } else if (exoPlayer.playbackState == Player.STATE_READY && !exoPlayer.isPlaying && exoPlayer.playWhenReady) {
                exoPlayer.seekTo(pos)
                exoPlayer.prepare()
            }
            exoPlayer.play()
            schedulePlayheadStallWatch(pos)
        }
    }

    fun pause() {
        runOnMainNow {
            cancelPlayheadStallWatch()
            exoPlayer.playWhenReady = false
            exoPlayer.pause()
        }
    }

    fun stop() {
        val epoch = loadEpoch.incrementAndGet()
        runOnMainNow {
            if (epoch != loadEpoch.get()) return@runOnMainNow
            clearPrepareTimeout()
            cancelPlayheadStallWatch()
            mainHandler.removeCallbacks(progressUpdater)
            mainHandler.removeCallbacks(bgCalibrationUpdater)
            exoPlayer.playWhenReady = false
            exoPlayer.pause()
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
            activeListener?.let { exoPlayer.removeListener(it) }
            activeListener = null
            isPlaying = false
            isBuffering = false
            isEnded = false
            currentPositionMs = 0L
            durationMs = C.TIME_UNSET
            lastError = null
            errorKind = null
            reportState(clearDuration = true)
        }
    }

    /** Immediately mutes and tears down current playback without waiting on the message queue. */
    fun stopImmediately() {
        val epoch = loadEpoch.incrementAndGet()
        runOnMainNow {
            if (epoch != loadEpoch.get()) return@runOnMainNow
            clearPrepareTimeout()
            cancelPlayheadStallWatch()
            mainHandler.removeCallbacks(progressUpdater)
            mainHandler.removeCallbacks(bgCalibrationUpdater)
            runCatching { exoPlayer.volume = 0f }
            runCatching { exoPlayer.playWhenReady = false }
            runCatching { exoPlayer.pause() }
            runCatching { exoPlayer.stop() }
            runCatching { exoPlayer.clearMediaItems() }
            activeListener?.let { exoPlayer.removeListener(it) }
            activeListener = null
            isPlaying = false
            isBuffering = false
            isEnded = false
            currentPositionMs = 0L
            durationMs = C.TIME_UNSET
            lastError = null
            errorKind = null
            reportState(clearDuration = true)
        }
    }

    /**
     * Tears down the idle AudioTrack and MediaCodec threads when another engine takes over,
     * without emitting a Core snapshot that could disturb Rust's paused queue state.
     */
    fun releaseIdleMedia() {
        mainHandler.post {
            if (CoreManager.activeEngineOwner.engine == CoreManager.PlaybackEngine.RUST) return@post
            mainHandler.removeCallbacks(progressUpdater)
            mainHandler.removeCallbacks(bgCalibrationUpdater)
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
            isPlaying = false
            isBuffering = false
        }
    }

    /**
     * Precise playback position for animation-heavy Android UI.
     *
     * [currentPositionMs] is intentionally refreshed only at the Core reporting cadence
     * ([PROGRESS_UPDATE_INTERVAL_MS]). Native lyric rendering needs frame-level samples, but
     * increasing that reporting cadence would also increase Rust/JNI traffic. Call this from the
     * main thread (for example from Choreographer) to read Media3 directly without emitting a Core
     * state report.
     */
    @MainThread
    fun currentPositionForUiMs(): Long = exoPlayer.currentPosition.coerceAtLeast(0L)

    fun seek(positionMs: Long) {
        val epoch = loadEpoch.get()
        mainHandler.post {
            if (epoch != loadEpoch.get()) return@post
            exoPlayer.seekTo(positionMs)
            currentPositionMs = positionMs
            DesktopLyricsController.onSeek(positionMs)
            if (isPlaying && CoreManager.isUiVisible) {
                mainHandler.removeCallbacks(progressUpdater)
                mainHandler.postDelayed(progressUpdater, FIRST_BEAT_CALIBRATION_MS)
            }
            reportState()
        }
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        desiredVolume = clamped
        runOnMainNow {
            exoPlayer.volume = clamped
        }
    }

    fun release() {
        mainHandler.post {
            mainHandler.removeCallbacks(progressUpdater)
            mainHandler.removeCallbacks(bgCalibrationUpdater)
            exoPlayer.release()
        }
    }

    private fun reportState(clearDuration: Boolean = false) {
        CoreManager.reportAudioState(
            streamId = loadedStreamId,
            positionMs = currentPositionMs,
            durationMs = if (clearDuration || durationMs == C.TIME_UNSET) {
                DURATION_UNSET_SENTINEL
            } else {
                durationMs
            },
            isPlaying = isPlaying,
            isBuffering = isBuffering,
            isEnded = isEnded,
            errorKind = errorKind,
            error = lastError,
        )
    }

    /**
     * Maps a Media3 failure onto the source/output categories Core reacts to.
     *
     * `source-expired` is decided in Rust from the progressive monitor, which is
     * the only component that observes the upstream HTTP status.
     */
    private fun classifyError(error: PlaybackException): String = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> KIND_NETWORK

        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
        PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
        PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED -> KIND_SOURCE

        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> KIND_DECODER

        else -> KIND_OUTPUT
    }

    private fun isLoopbackHttp(uri: Uri): Boolean =
        uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port in 1..65535

    private fun sanitizePlaybackError(error: Throwable): String =
        error.message
            ?.replace(LOOPBACK_URL, "protected://local/")
            ?.take(512)
            ?: "Protected HLS playback failed"
    private fun mimeTypeForFormat(format: String): String = when (format.lowercase()) {
        "mp3" -> MimeTypes.AUDIO_MPEG
        "aac", "m4a" -> MimeTypes.AUDIO_AAC
        "flac" -> MimeTypes.AUDIO_FLAC
        "wav" -> MimeTypes.AUDIO_WAV
        else -> MimeTypes.AUDIO_UNKNOWN
    }

    companion object {
        private const val PROGRESS_UPDATE_INTERVAL_MS = 1_000L
        private const val FIRST_BEAT_CALIBRATION_MS = 250L
        private const val BG_INITIAL_CALIBRATION_DELAY_MS = 1_500L
        private const val BG_CALIBRATION_INTERVAL_MS = 20_000L
        /** Upper bound for a load that never reaches READY or ERROR. */
        private const val PREPARE_TIMEOUT_MS = 15_000L
        private const val STALL_WATCH_DELAY_MS = 2_500L

        /**
         * Sent to Rust when the duration is unknown.
         *
         * Rust clears its cached duration for negative values, which is how a
         * stop or a new load drops the previous track's duration.
         */
        private const val DURATION_UNSET_SENTINEL = -1L
        private const val KIND_NETWORK = "network"
        private const val KIND_SOURCE = "source"
        private const val KIND_DECODER = "decoder"
        private const val KIND_OUTPUT = "output"
        private val LOOPBACK_URL = Regex("http://127\\.0\\.0\\.1:\\d+/[0-9a-f]{64}/")
    }
}
