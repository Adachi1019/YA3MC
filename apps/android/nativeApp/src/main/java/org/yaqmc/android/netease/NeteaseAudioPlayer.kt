package org.yaqmc.android.netease

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.yaqmc.android.core.CoreManager
import org.yaqmc.android.lyrics.DesktopLyricsController
import org.yaqmc.android.media.PlaybackPersistence

/**
 * Self-contained Media3 ExoPlayer queue engine for NetEase Cloud Music tracks.
 * Emits YAQMC-compatible `player://snapshot` events over [CoreManager.emitExternalEvent]
 * so the Compose UI, Media3 notification/lockscreen controls, and Lyricon all stay in sync.
 */
internal class NeteaseAudioPlayer(
    context: Context,
    private val client: NeteaseClient,
    private val scrobbler: NeteaseScrobbler,
    private val localStats: NeteaseLocalStats,
    private val downloads: NeteaseDownloadStore,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val revision = AtomicLong(1L)
    private val queueVersion = AtomicLong(1L)
    private var cachedQueueVer = -1L
    private var cachedQueueIndex = -1
    private var cachedOrderMode: String = "sequential"
    private var cachedQueueJson = JSONArray()
    private var cachedEntriesJson = JSONArray()
    private var cachedUpcomingJson = JSONArray()
    private val shuffleOrder = NeteaseShuffleOrder()

    private fun currentEntryId(): String? = entries.getOrNull(currentIndex)?.id

    private fun orderedEntries(): List<Entry> {
        if (orderMode != "shuffle") return entries.toList()
        if (entries.isEmpty()) {
            shuffleOrder.clear()
            return emptyList()
        }
        val ids = entries.map { it.id }
        shuffleOrder.syncWith(ids, currentEntryId())
        val byId = entries.associateBy { it.id }
        return shuffleOrder.ids().mapNotNull(byId::get)
    }

    private fun setOrderModeInternal(nextMode: String) {
        val normalized = if (nextMode == "shuffle") "shuffle" else "sequential"
        if (normalized == orderMode) {
            if (normalized == "shuffle" && entries.isNotEmpty() && shuffleOrder.isEmpty) {
                shuffleOrder.rebuild(entries.map { it.id }, currentEntryId())
                markQueueDirty()
            }
            return
        }
        orderMode = normalized
        if (normalized == "shuffle") {
            shuffleOrder.rebuild(entries.map { it.id }, currentEntryId())
        } else {
            shuffleOrder.clear()
        }
        markQueueDirty()
    }

    private fun markQueueDirty() {
        queueVersion.incrementAndGet()
    }

    @Volatile var active: Boolean = false
        private set
    @Volatile private var activeGeneration: Long = -1L

    private var exoPlayer: ExoPlayer? = null
    private var resolveJob: Job? = null
    private var preResolveJob: Job? = null
    private var prepareTimeoutTask: Runnable? = null
    private var currentTrackRetried: Boolean = false
    private var consecutiveAutoSkipFailures: Int = 0
    private var preQueuedEntryId: String? = null
    private var preQueuedSelection: NeteaseResolvedUrl? = null
    private var loadEpoch = 0L
    private var stallWatchStartPosMs: Long = -1L
    private var stallRecoveryAttempts: Int = 0
    private val playheadStallWatch = Runnable { checkPlayheadStall() }

    private data class CachedResolvedUrl(
        val songId: String,
        val quality: String,
        val resolved: NeteaseResolvedUrl,
        val fetchedAtMs: Long,
    )
    private val resolvedUrlCacheLock = Any()
    private val resolvedUrlCache = object : LinkedHashMap<String, CachedResolvedUrl>(URL_CACHE_MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedResolvedUrl>?): Boolean =
            size > URL_CACHE_MAX_ENTRIES
    }

    private val preResolveTask = Runnable { triggerPreResolveNextTrack() }
    private val preQueueTask = Runnable { triggerPreQueueNextTrack() }

    private data class Entry(val id: String, val track: JSONObject)

    private var entries: MutableList<Entry> = mutableListOf()
    private var currentIndex: Int = -1
    private var phase: String = "idle"
    @Volatile private var isPlaying: Boolean = false
    @Volatile private var positionMs: Long = 0L
    @Volatile private var lastPositionSampleElapsedMs: Long = 0L
    @Volatile private var durationMs: Long = 0L

    private fun recordPositionMs(value: Long) {
        positionMs = value.coerceAtLeast(0L)
        lastPositionSampleElapsedMs = android.os.SystemClock.elapsedRealtime()
    }
    private var repeatMode: String = "off" // off | one | all
    private var orderMode: String = "sequential" // sequential | shuffle
    @Volatile private var pendingRestoreSeekMs: Long = 0L

    init {
        val (savedOrder, savedRepeat) = PlaybackPersistence.splitMode(PlaybackPersistence.loadMode(appContext))
        orderMode = savedOrder
        repeatMode = savedRepeat
    }

    private fun persistPlaybackState(posOverride: Long? = null) {
        if (entries.isEmpty() || currentIndex !in entries.indices) return
        PlaybackPersistence.saveLastPlayback(
            context = appContext,
            engine = "netease",
            tracks = entries.map { it.track },
            currentIndex = currentIndex,
            positionMs = posOverride ?: positionMs,
        )
    }

    private fun persistMode() {
        PlaybackPersistence.saveMode(appContext, PlaybackPersistence.deriveMode(orderMode, repeatMode))
    }

    fun restoreSavedState(queue: JSONArray, savedIndex: Int, savedPositionMs: Long, mode: String): Boolean {
        if (queue.length() == 0) return false
        val owner = CoreManager.switchPlaybackEngine(CoreManager.PlaybackEngine.NETEASE)
        active = true
        activeGeneration = owner.generation
        val next = mutableListOf<Entry>()
        for (i in 0 until queue.length()) {
            val t = queue.optJSONObject(i) ?: continue
            next += Entry(UUID.randomUUID().toString(), t)
        }
        if (next.isEmpty()) return false
        entries = next
        currentIndex = savedIndex.coerceIn(0, entries.lastIndex)
        recordPositionMs(savedPositionMs)
        pendingRestoreSeekMs = savedPositionMs.coerceAtLeast(0L)
        durationMs = entries[currentIndex].track.optLong("durationMs", 0L)
        val (o, r) = PlaybackPersistence.splitMode(mode)
        orderMode = o
        repeatMode = r
        if (orderMode == "shuffle") {
            shuffleOrder.rebuild(entries.map { it.id }, currentEntryId())
        } else {
            shuffleOrder.clear()
        }
        phase = "paused"
        isPlaying = false
        playWhenReady = false
        markQueueDirty()
        emitSnapshot()
        return true
    }

    private val idleReleaseTick = Runnable {
        val player = exoPlayer ?: return@Runnable
        if (!isPlaying && phase in setOf("idle", "paused", "stopped", "ended")) {
            mainHandler.removeCallbacks(progressTick)
            mainHandler.removeCallbacks(bgCalibrationTick)
            player.release()
            exoPlayer = null
        }
    }

    private fun scheduleIdleRelease() {
        mainHandler.removeCallbacks(idleReleaseTick)
        mainHandler.postDelayed(idleReleaseTick, 2 * 60_000L)
    }

    private fun cancelIdleRelease() {
        mainHandler.removeCallbacks(idleReleaseTick)
    }
    private var volume: Float = 1f
    private var lastErrorCode: String = ""
    private var lastErrorMsg: String = ""
    private var lastSelection: NeteaseResolvedUrl? = null
    private var overrideQuality: String? = null
    private var playWhenReady: Boolean = false
    private var statsTrack: JSONObject? = null
    private var statsQuality: String = "automatic"
    private var statsAccumulatedMs: Long = 0L
    private var statsPlayingSinceMs: Long? = null

    private fun startStatsSession(track: JSONObject, quality: String) {
        flushStatsSession(completed = false)
        statsTrack = track
        statsQuality = quality
        statsAccumulatedMs = 0L
        statsPlayingSinceMs = null
    }

    private fun setStatsPlaying(playing: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (playing) {
            if (statsPlayingSinceMs == null) statsPlayingSinceMs = now
        } else {
            val started = statsPlayingSinceMs
            if (started != null) {
                statsAccumulatedMs += (now - started).coerceAtLeast(0L)
                statsPlayingSinceMs = null
            }
        }
    }

    private fun flushStatsSession(completed: Boolean) {
        setStatsPlaying(false)
        val track = statsTrack ?: return
        val listened = statsAccumulatedMs
        val q = lastSelection?.resolvedQuality?.takeIf(String::isNotBlank) ?: statsQuality
        statsTrack = null
        statsAccumulatedMs = 0L
        if (listened >= 5_000L || completed) {
            val rev = localStats.record(track, maxOf(listened, if (completed) 5_000L else listened), completed, q)
            CoreManager.emitExternalEvent(
                "api://event",
                JSONObject()
                    .put("type", "statistics.changed")
                    .put("data", JSONObject().put("revision", rev))
                    .toString(),
            )
        }
    }

    private val progressTick = object : Runnable {
        override fun run() {
            val player = exoPlayer ?: return
            if (!active || !isPlaying || !CoreManager.isUiVisible) return
            recordPositionMs(player.currentPosition)
            val d = player.duration
            if (d != C.TIME_UNSET && d > 0L) durationMs = d
            emitSnapshot()
            // Built-in power saving: LyricClock interpolates smoothly between samples.
            mainHandler.postDelayed(this, 2_000L)
        }
    }

    private val bgCalibrationTick = object : Runnable {
        override fun run() {
            val player = exoPlayer ?: return
            if (!active || !isPlaying || CoreManager.isUiVisible) return
            recordPositionMs(player.currentPosition)
            val d = player.duration
            if (d != C.TIME_UNSET && d > 0L) durationMs = d
            emitSnapshot()
            mainHandler.postDelayed(this, BG_CALIBRATION_INTERVAL_MS)
        }
    }

    /** Immediately syncs position without restarting foreground polling (used on background transition). */
    fun syncPositionNow() {
        mainHandler.post {
            mainHandler.removeCallbacks(progressTick)
            mainHandler.removeCallbacks(bgCalibrationTick)
            val player = exoPlayer ?: return@post
            if (!active || !isPlaying) return@post
            recordPositionMs(player.currentPosition)
            val d = player.duration
            if (d != C.TIME_UNSET && d > 0L) durationMs = d
            persistPlaybackState(player.currentPosition)
            emitSnapshot()
            if (!CoreManager.isUiVisible) {
                mainHandler.postDelayed(bgCalibrationTick, BG_CALIBRATION_INTERVAL_MS)
            }
        }
    }

    /** Immediately syncs position and resumes 1 Hz UI polling when returning to the foreground. */
    fun resumeProgressUpdates() {
        mainHandler.post {
            mainHandler.removeCallbacks(bgCalibrationTick)
            val player = exoPlayer ?: return@post
            if (!active || !isPlaying) return@post
            recordPositionMs(player.currentPosition)
            val d = player.duration
            if (d != C.TIME_UNSET && d > 0L) durationMs = d
            emitSnapshot()
            mainHandler.removeCallbacks(progressTick)
            if (CoreManager.isUiVisible) {
                mainHandler.postDelayed(progressTick, 2_000L)
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun ensurePlayer(): ExoPlayer {
        exoPlayer?.let { return it }
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        // 30-60s / 32MB buffer lets 96kHz Hi-Res FLAC burst-fill once and then idle the
        // loader/radio for 30s+ instead of thrashing against Media3's 12.5MB default cap.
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
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent(NeteaseClient.STREAM_USER_AGENT)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
        val mediaSourceFactory = DefaultMediaSourceFactory(DefaultDataSource.Factory(appContext, httpFactory))
        val renderersFactory = org.yaqmc.android.media.OptimizedAudioRenderersFactory(appContext)
        return ExoPlayer.Builder(appContext, renderersFactory, mediaSourceFactory)
            .setLooper(Looper.getMainLooper())
            .setLoadControl(loadControl)
            .setAudioAttributes(attrs, false)
            .setWakeMode(C.WAKE_MODE_NONE)
            .experimentalSetDynamicSchedulingEnabled(true)
            .build()
            .also { player ->
                // Enable DSP hardware audio offload + dynamic scheduling for minimal background CPU/power;
                // auto-disables offload dynamically if the stall watchdog ever catches a silent freeze.
                val offloadPreferences = TrackSelectionParameters.AudioOffloadPreferences.Builder()
                    .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED)
                    .setIsGaplessSupportRequired(false)
                    .setIsSpeedChangeSupportRequired(false)
                    .build()
                player.trackSelectionParameters = player.trackSelectionParameters
                    .buildUpon()
                    .setAudioOffloadPreferences(offloadPreferences)
                    .build()
                player.volume = volume
                player.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        if (!active) return
                        if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) return
                        val nextEntryId = mediaItem?.localConfiguration?.tag as? String ?: return
                        if (nextEntryId != preQueuedEntryId) return
                        val nextIdx = entries.indexOfFirst { it.id == nextEntryId }
                        if (nextIdx < 0) {
                            preQueuedEntryId = null
                            preQueuedSelection = null
                            return
                        }
                        val nextSelection = preQueuedSelection
                        preQueuedEntryId = null
                        preQueuedSelection = null
                        clearPrepareTimeout()
                        cancelPreResolve()
                        scrobbler.onTrackEnded()
                        flushStatsSession(completed = true)
                        currentIndex = nextIdx
                        overrideQuality = null
                        currentTrackRetried = false
                        consecutiveAutoSkipFailures = 0
                        lastSelection = nextSelection
                        lastErrorCode = ""
                        lastErrorMsg = ""
                        // Remove the completed previous item so current stays at index 0 and we can pre-queue the next one.
                        if (player.currentMediaItemIndex > 0) {
                            player.removeMediaItems(0, player.currentMediaItemIndex)
                        }
                        val entry = entries[currentIndex]
                        val songId = entry.track.optString("id")
                        val d = player.duration.takeIf { it != C.TIME_UNSET && it > 0L }
                            ?: entry.track.optLong("durationMs", 0L)
                        durationMs = d
                        recordPositionMs(player.currentPosition)
                        val requestedQuality = nextSelection?.requestedQuality ?: client.preferredQuality
                        persistPlaybackState(0L)
                        startStatsSession(entry.track, requestedQuality)
                        val albumId = entry.track.optJSONObject("album")?.optString("id").orEmpty()
                            .takeIf { it.isNotBlank() && it != "0" }
                        scrobbler.onTrackStart(
                            sessionToken = "${entry.id}:${++loadEpoch}",
                            songId = songId,
                            durationMs = d,
                            sourceId = albumId ?: songId,
                            source = if (albumId != null) "album" else "list",
                        )
                        val nowPlaying = player.isPlaying
                        isPlaying = nowPlaying
                        scrobbler.onPlayingChanged(nowPlaying)
                        setStatsPlaying(nowPlaying)
                        phase = if (nowPlaying) "playing" else if (playWhenReady) "buffering" else "paused"
                        logDebug("gapless auto-transition songId=$songId q=${nextSelection?.resolvedQuality.orEmpty()}")
                        if (nowPlaying) {
                            schedulePreResolveIfNeeded()
                            if (CoreManager.isUiVisible) {
                                mainHandler.removeCallbacks(progressTick)
                                mainHandler.postDelayed(progressTick, FIRST_BEAT_CALIBRATION_MS)
                            } else {
                                mainHandler.removeCallbacks(bgCalibrationTick)
                                mainHandler.postDelayed(bgCalibrationTick, BG_INITIAL_CALIBRATION_DELAY_MS)
                            }
                        }
                        emitSnapshot()
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (!active) return
                        when (playbackState) {
                            Player.STATE_BUFFERING -> {
                                phase = "buffering"
                                schedulePrepareTimeout(loadEpoch)
                                emitSnapshot()
                            }
                            Player.STATE_READY -> {
                                clearPrepareTimeout()
                                consecutiveAutoSkipFailures = 0
                                val prevDur = durationMs
                                val d = player.duration
                                if (d != C.TIME_UNSET && d > 0L) durationMs = d
                                recordPositionMs(player.currentPosition)
                                // Avoid a transient "paused" snapshot while playWhenReady is true, which
                                // would make PlaybackService drop WakeLock/AudioFocus mid-transition.
                                phase = if (player.isPlaying) "playing" else if (playWhenReady) "buffering" else "paused"
                                if (playWhenReady && !player.isPlaying) {
                                    schedulePlayheadStallWatch(player.currentPosition)
                                }
                                if (prevDur <= 0L && durationMs > 0L && player.isPlaying && preQueuedEntryId == null) {
                                    schedulePreResolveIfNeeded()
                                }
                                emitSnapshot()
                            }
                            Player.STATE_ENDED -> {
                                clearPrepareTimeout()
                                cancelPlayheadStallWatch()
                                cancelPreResolve()
                                preQueuedEntryId = null
                                preQueuedSelection = null
                                isPlaying = false
                                scrobbler.onTrackEnded()
                                flushStatsSession(completed = true)
                                mainHandler.removeCallbacks(progressTick)
                                onTrackEndedAutoAdvance()
                            }
                            Player.STATE_IDLE -> Unit
                        }
                    }

                    override fun onIsPlayingChanged(playing: Boolean) {
                        if (!active) return
                        isPlaying = playing
                        scrobbler.onPlayingChanged(playing)
                        setStatsPlaying(playing)
                        recordPositionMs(player.currentPosition)
                        DesktopLyricsController.onPlaybackStateChanged(playing)
                        if (playing) {
                            cancelIdleRelease()
                            clearPrepareTimeout()
                            phase = "playing"
                            mainHandler.removeCallbacks(progressTick)
                            mainHandler.removeCallbacks(bgCalibrationTick)
                            if (CoreManager.isUiVisible) {
                                mainHandler.postDelayed(progressTick, FIRST_BEAT_CALIBRATION_MS)
                            } else {
                                mainHandler.postDelayed(bgCalibrationTick, BG_INITIAL_CALIBRATION_DELAY_MS)
                            }
                            schedulePlayheadStallWatch(player.currentPosition)
                            schedulePreResolveIfNeeded()
                        } else if (phase == "playing" && !playWhenReady && player.playbackState != Player.STATE_ENDED) {
                            phase = "paused"
                            mainHandler.removeCallbacks(progressTick)
                            mainHandler.removeCallbacks(bgCalibrationTick)
                            cancelPlayheadStallWatch()
                            cancelPreResolve()
                            scheduleIdleRelease()
                        }
                        emitSnapshot()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (!active) return
                        clearPrepareTimeout()
                        cancelPlayheadStallWatch()
                        cancelPreResolve()
                        val failedTag = player.currentMediaItem?.localConfiguration?.tag as? String
                        val failedOnAutoAdvance = failedTag != null && failedTag == preQueuedEntryId
                        if (failedOnAutoAdvance) {
                            val nextIdx = entries.indexOfFirst { it.id == failedTag }
                            if (nextIdx >= 0) {
                                scrobbler.onTrackEnded()
                                flushStatsSession(completed = true)
                                currentIndex = nextIdx
                                overrideQuality = null
                                currentTrackRetried = false
                                recordPositionMs(0L)
                            }
                            preQueuedEntryId = null
                            preQueuedSelection = null
                        }
                        val entry = entries.getOrNull(currentIndex)
                        if (entry != null && playWhenReady && !currentTrackRetried) {
                            val songId = entry.track.optString("id")
                            removeCachedResolvedUrl(songId)
                            currentTrackRetried = true
                            val retryEpoch = loadEpoch
                            val resumePos = positionMs
                            logDebug("retry after player error songId=$songId code=${error.errorCode} msg=${error.message}")
                            // Brief 350ms backoff avoids colliding with a half-closed socket right after Doze wake.
                            mainHandler.postDelayed({
                                if (retryEpoch == loadEpoch && active && playWhenReady) {
                                    loadCurrentAndPlay(resumeAtMs = resumePos, isRetry = true, fromAutoAdvance = failedOnAutoAdvance)
                                }
                            }, 350L)
                            return
                        }
                        val isNetworkError = error.errorCode in setOf(
                            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                        )
                        if (playWhenReady && !isNetworkError && consecutiveAutoSkipFailures < MAX_CONSECUTIVE_AUTO_SKIPS) {
                            val nextIdx = pickNextIndex(forceAdvance = false)
                            if (nextIdx >= 0 && nextIdx != currentIndex) {
                                consecutiveAutoSkipFailures++
                                logDebug("auto-skip after player error songId=${entry?.track?.optString("id")} attempt=$consecutiveAutoSkipFailures")
                                currentIndex = nextIdx
                                overrideQuality = null
                                loadCurrentAndPlay(fromAutoAdvance = true)
                                return
                            }
                        }
                        isPlaying = false
                        playWhenReady = false
                        scrobbler.onPlayingChanged(false)
                        setStatsPlaying(false)
                        mainHandler.removeCallbacks(progressTick)
                        mainHandler.removeCallbacks(bgCalibrationTick)
                        cancelPlayheadStallWatch()
                        phase = "recoverable-error"
                        lastErrorCode = when (error.errorCode) {
                            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                            -> "network-failure"
                            else -> "media-open-failed"
                        }
                        lastErrorMsg = error.message.orEmpty()
                        emitSnapshot()
                    }
                })
                exoPlayer = player
            }
    }

    fun currentPositionOrNull(): Long? {
        if (!active) return null
        val player = exoPlayer
        if (player != null && Looper.myLooper() == Looper.getMainLooper()) {
            return player.currentPosition.coerceAtLeast(0L)
        }
        val base = positionMs.coerceAtLeast(0L)
        val sampledAt = lastPositionSampleElapsedMs
        val extrapolated = if (isPlaying && sampledAt > 0L) {
            base + (android.os.SystemClock.elapsedRealtime() - sampledAt).coerceAtLeast(0L)
        } else {
            base
        }
        val dur = durationMs
        return if (dur > 0L) extrapolated.coerceAtMost(dur) else extrapolated
    }

    fun playTracks(tracks: JSONArray, startAtId: String?, shuffle: Boolean?): JSONObject {
        val list = mutableListOf<Entry>()
        for (i in 0 until tracks.length()) {
            val t = tracks.optJSONObject(i) ?: continue
            list.add(Entry(UUID.randomUUID().toString(), t))
        }
        if (list.isEmpty()) return snapshot()
        // Claim ownership with a monotonic generation BEFORE pausing Rust Core so any late
        // audioPlay() or queued Rust snapshot is rejected immediately.
        val owner = CoreManager.switchPlaybackEngine(CoreManager.PlaybackEngine.NETEASE)
        activeGeneration = owner.generation
        if (shuffle != null) {
            orderMode = if (shuffle) "shuffle" else "sequential"
            if (shuffle) repeatMode = "off"
            persistMode()
        } else {
            val (savedOrder, savedRepeat) = PlaybackPersistence.splitMode(PlaybackPersistence.loadMode(appContext))
            orderMode = savedOrder
            repeatMode = savedRepeat
        }
        entries = list
        if (orderMode == "shuffle") {
            val anchorId = if (!startAtId.isNullOrBlank()) {
                list.firstOrNull { it.track.optString("id") == startAtId }?.id
            } else null
            shuffleOrder.rebuild(list.map { it.id }, anchorId)
            val firstId = shuffleOrder.ids().firstOrNull()
            currentIndex = list.indexOfFirst { it.id == firstId }.takeIf { it >= 0 } ?: 0
        } else {
            shuffleOrder.clear()
            currentIndex = if (!startAtId.isNullOrBlank()) {
                list.indexOfFirst { it.track.optString("id") == startAtId }.takeIf { it >= 0 } ?: 0
            } else 0
        }
        markQueueDirty()
        active = true
        playWhenReady = true
        overrideQuality = null
        // Pause Rust Core playback cleanly and tear down idle AudioTrack/MediaCodec if it was active.
        runCatching { CoreManager.invokeNativeDirect("player_pause") }
        CoreManager.audioBackend?.releaseIdleMedia()
        logDebug("playTracks count=${list.size} startIdx=$currentIndex gen=$activeGeneration")
        loadCurrentAndPlay()
        return snapshot()
    }

    fun addTrack(track: JSONObject): JSONObject {
        val entry = Entry(UUID.randomUUID().toString(), track)
        entries.add(entry)
        if (orderMode == "shuffle") shuffleOrder.appendShuffled(listOf(entry.id), currentEntryId())
        markQueueDirty()
        persistPlaybackState()
        mainHandler.post { invalidatePreQueuedNextItem() }
        return emitAndReturnSnapshot()
    }

    fun addTracks(tracks: JSONArray): JSONObject {
        val addedIds = mutableListOf<String>()
        for (i in 0 until tracks.length()) {
            tracks.optJSONObject(i)?.let {
                val entry = Entry(UUID.randomUUID().toString(), it)
                entries.add(entry)
                addedIds.add(entry.id)
            }
        }
        if (orderMode == "shuffle" && addedIds.isNotEmpty()) {
            shuffleOrder.appendShuffled(addedIds, currentEntryId())
        }
        markQueueDirty()
        persistPlaybackState()
        mainHandler.post { invalidatePreQueuedNextItem() }
        return emitAndReturnSnapshot()
    }

    fun toggle(): JSONObject = if (isPlaying || playWhenReady && phase in setOf("loading", "buffering")) pause() else play()

    private fun runOnMainSync(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.postAtFrontOfQueue(block)
        }
    }

    fun play(): JSONObject {
        if (!active || entries.isEmpty()) return snapshot()
        playWhenReady = true
        runOnMainSync {
            val player = exoPlayer
            if (player != null && player.currentMediaItem != null && phase !in setOf("fatal-error", "recoverable-error", "ended")) {
                val pos = player.currentPosition.coerceAtLeast(0L)
                recordPositionMs(pos)
                if (player.playbackState == Player.STATE_IDLE) {
                    player.prepare()
                } else if (player.playbackState == Player.STATE_READY && !player.isPlaying && player.playWhenReady) {
                    // Flush stalled AudioSink / stream position so tapping Play actually resumes.
                    player.seekTo(pos)
                    player.prepare()
                }
                phase = if (player.playbackState == Player.STATE_READY) {
                    isPlaying = true
                    "playing"
                } else {
                    "buffering"
                }
                player.play()
                cancelIdleRelease()
                schedulePlayheadStallWatch(pos)
                emitSnapshot()
            } else {
                cancelIdleRelease()
                val seekTo = pendingRestoreSeekMs
                pendingRestoreSeekMs = 0L
                loadCurrentAndPlay(resumeAtMs = seekTo)
            }
        }
        return snapshot()
    }

    fun pause(): JSONObject {
        playWhenReady = false
        isPlaying = false
        if (phase == "playing" || phase == "buffering") phase = "paused"
        runOnMainSync {
            mainHandler.removeCallbacks(progressTick)
            mainHandler.removeCallbacks(bgCalibrationTick)
            cancelPlayheadStallWatch()
            cancelPreResolve()
            clearPrepareTimeout()
            exoPlayer?.let { player ->
                recordPositionMs(player.currentPosition)
                player.pause()
            }
            persistPlaybackState(positionMs)
            scheduleIdleRelease()
            scrobbler.onPlayingChanged(false)
            setStatsPlaying(false)
            emitSnapshot()
        }
        return snapshot()
    }

    fun stop(): JSONObject {
        playWhenReady = false
        isPlaying = false
        phase = "stopped"
        recordPositionMs(0L)
        resolveJob?.cancel()
        cancelPlayheadStallWatch()
        cancelPreResolve()
        clearPrepareTimeout()
        preQueuedEntryId = null
        preQueuedSelection = null
        loadEpoch++
        scrobbler.onStop()
        flushStatsSession(completed = false)
        runOnMainSync {
            mainHandler.removeCallbacks(progressTick)
            mainHandler.removeCallbacks(bgCalibrationTick)
            exoPlayer?.let { p ->
                p.playWhenReady = false
                p.pause()
                p.stop()
                p.clearMediaItems()
            }
            scheduleIdleRelease()
            emitSnapshot()
        }
        return snapshot()
    }

    /** Synchronously silences and releases ExoPlayer when the task is swiped away. */
    fun stopImmediatelyForTaskRemoval() {
        val currentPos = currentPositionOrNull() ?: positionMs
        if (entries.isNotEmpty() && currentIndex in entries.indices) {
            persistPlaybackState(currentPos)
        }
        playWhenReady = false
        isPlaying = false
        phase = "stopped"
        resolveJob?.cancel()
        cancelPlayheadStallWatch()
        cancelPreResolve()
        clearPrepareTimeout()
        preQueuedEntryId = null
        preQueuedSelection = null
        loadEpoch++
        scrobbler.onStop()
        flushStatsSession(completed = false)
        runOnMainSync {
            mainHandler.removeCallbacks(progressTick)
            mainHandler.removeCallbacks(bgCalibrationTick)
            mainHandler.removeCallbacks(idleReleaseTick)
            exoPlayer?.let { p ->
                runCatching { p.volume = 0f }
                runCatching { p.playWhenReady = false }
                runCatching { p.pause() }
                runCatching { p.stop() }
                runCatching { p.clearMediaItems() }
                runCatching { p.release() }
            }
            exoPlayer = null
            emitSnapshot()
        }
    }

    fun deactivate() {
        val currentOwner = CoreManager.activeEngineOwner
        if (currentOwner.engine == CoreManager.PlaybackEngine.NETEASE && currentOwner.generation == activeGeneration) {
            CoreManager.switchPlaybackEngine(CoreManager.PlaybackEngine.RUST)
        }
        activeGeneration = -1L
        if (!active) return
        active = false
        playWhenReady = false
        resolveJob?.cancel()
        cancelPlayheadStallWatch()
        cancelPreResolve()
        clearPrepareTimeout()
        preQueuedEntryId = null
        preQueuedSelection = null
        clearResolvedUrlCache()
        loadEpoch++
        scrobbler.onStop()
        flushStatsSession(completed = false)
        runOnMainSync {
            mainHandler.removeCallbacks(progressTick)
            mainHandler.removeCallbacks(bgCalibrationTick)
            exoPlayer?.let { p ->
                p.playWhenReady = false
                p.pause()
                p.stop()
                p.clearMediaItems()
            }
            isPlaying = false
            phase = "idle"
        }
    }

    fun seek(posMs: Long): JSONObject {
        val target = posMs.coerceAtLeast(0L)
        recordPositionMs(target)
        runOnMainSync {
            exoPlayer?.seekTo(target)
            recordPositionMs(target)
            DesktopLyricsController.onSeek(target)
            if (isPlaying) {
                schedulePreResolveIfNeeded()
                if (CoreManager.isUiVisible) {
                    mainHandler.removeCallbacks(progressTick)
                    mainHandler.postDelayed(progressTick, FIRST_BEAT_CALIBRATION_MS)
                }
            }
            emitSnapshot()
        }
        return snapshot()
    }

    fun next(): JSONObject {
        if (entries.isEmpty()) return snapshot()
        val nextIdx = pickNextIndex(forceAdvance = true)
        if (nextIdx >= 0) {
            currentIndex = nextIdx
            overrideQuality = null
            playWhenReady = true
            loadCurrentAndPlay()
        }
        return snapshot()
    }

    fun previous(): JSONObject {
        if (entries.isEmpty()) return snapshot()
        if ((currentPositionOrNull() ?: positionMs) > 3_000L) {
            return seek(0L)
        }
        if (orderMode == "shuffle") {
            val prevId = shuffleOrder.previousBefore(currentEntryId(), allowWrap = true)
            if (prevId == null) return seek(0L)
            val prevIdx = entries.indexOfFirst { it.id == prevId }
            if (prevIdx >= 0) currentIndex = prevIdx
        } else {
            currentIndex = when {
                currentIndex > 0 -> currentIndex - 1
                else -> entries.lastIndex
            }
        }
        overrideQuality = null
        playWhenReady = true
        loadCurrentAndPlay()
        return snapshot()
    }

    fun playEntry(entryId: String): JSONObject {
        val idx = entries.indexOfFirst { it.id == entryId }
        if (idx >= 0) {
            currentIndex = idx
            overrideQuality = null
            playWhenReady = true
            loadCurrentAndPlay()
        }
        return snapshot()
    }

    fun playFromQueue(index: Int): JSONObject {
        val display = orderedEntries()
        val target = display.getOrNull(index) ?: return snapshot()
        val idx = entries.indexOfFirst { it.id == target.id }
        if (idx >= 0) {
            currentIndex = idx
            overrideQuality = null
            playWhenReady = true
            loadCurrentAndPlay()
        }
        return snapshot()
    }

    fun playNextEntry(entryId: String): JSONObject {
        val from = entries.indexOfFirst { it.id == entryId }
        if (from < 0 || from == currentIndex || currentIndex < 0) return snapshot()
        if (orderMode == "shuffle") {
            shuffleOrder.syncWith(entries.map { it.id }, currentEntryId())
            shuffleOrder.moveNextAfterCurrent(entryId, currentEntryId())
        } else {
            val item = entries.removeAt(from)
            val newCurrent = if (from < currentIndex) currentIndex - 1 else currentIndex
            currentIndex = newCurrent
            entries.add((currentIndex + 1).coerceAtMost(entries.size), item)
        }
        markQueueDirty()
        persistPlaybackState()
        mainHandler.post { invalidatePreQueuedNextItem() }
        return emitAndReturnSnapshot()
    }

    fun removeEntry(entryId: String): JSONObject {
        val idx = entries.indexOfFirst { it.id == entryId }
        if (idx < 0) return snapshot()
        val replacementId = if (idx == currentIndex && orderMode == "shuffle") {
            shuffleOrder.nextAfter(entryId, allowWrap = false)
                ?: shuffleOrder.previousBefore(entryId, allowWrap = false)
        } else null
        entries.removeAt(idx)
        shuffleOrder.remove(entryId)
        markQueueDirty()
        when {
            entries.isEmpty() -> {
                currentIndex = -1
                PlaybackPersistence.clearLastPlayback(appContext)
                stop()
            }
            idx < currentIndex -> {
                currentIndex--
                persistPlaybackState()
                mainHandler.post { invalidatePreQueuedNextItem() }
            }
            idx == currentIndex -> {
                currentIndex = replacementId?.let { id -> entries.indexOfFirst { it.id == id } }
                    ?.takeIf { it >= 0 }
                    ?: currentIndex.coerceAtMost(entries.lastIndex)
                loadCurrentAndPlay()
            }
            else -> {
                persistPlaybackState()
                mainHandler.post { invalidatePreQueuedNextItem() }
            }
        }
        emitSnapshot()
        return snapshot()
    }

    fun reorderEntry(entryId: String, targetIndex: Int): JSONObject {
        val from = entries.indexOfFirst { it.id == entryId }
        if (from < 0) return snapshot()
        if (orderMode == "shuffle") {
            shuffleOrder.syncWith(entries.map { it.id }, currentEntryId())
            shuffleOrder.moveToIndex(entryId, targetIndex)
        } else {
            val clampedTarget = targetIndex.coerceIn(0, entries.lastIndex)
            val currentId = entries.getOrNull(currentIndex)?.id
            val item = entries.removeAt(from)
            entries.add(clampedTarget, item)
            currentIndex = entries.indexOfFirst { it.id == currentId }
        }
        markQueueDirty()
        persistPlaybackState()
        mainHandler.post { invalidatePreQueuedNextItem() }
        return emitAndReturnSnapshot()
    }

    fun setRepeat(mode: String): JSONObject {
        repeatMode = mode.takeIf { it in setOf("off", "one", "all") } ?: "off"
        if (repeatMode == "all" || repeatMode == "one") setOrderModeInternal("sequential")
        persistMode()
        mainHandler.post { invalidatePreQueuedNextItem() }
        emitSnapshot()
        return snapshot()
    }

    fun setShuffle(enabled: Boolean): JSONObject {
        setOrderModeInternal(if (enabled) "shuffle" else "sequential")
        if (enabled) repeatMode = "off"
        persistMode()
        mainHandler.post { invalidatePreQueuedNextItem() }
        emitSnapshot()
        return snapshot()
    }

    fun setPrimaryMode(mode: String): JSONObject {
        when (mode) {
            "shuffle" -> {
                repeatMode = "off"
                setOrderModeInternal("shuffle")
            }
            "repeat-one" -> {
                repeatMode = "one"
                setOrderModeInternal("sequential")
            }
            "repeat-all" -> {
                repeatMode = "all"
                setOrderModeInternal("sequential")
            }
            else -> {
                repeatMode = "off"
                setOrderModeInternal("sequential")
            }
        }
        persistMode()
        mainHandler.post { invalidatePreQueuedNextItem() }
        emitSnapshot()
        return snapshot()
    }

    fun setVolume(vol: Float): JSONObject {
        volume = vol.coerceIn(0f, 1f)
        mainHandler.post { exoPlayer?.volume = volume }
        emitSnapshot()
        return snapshot()
    }

    fun setCurrentQuality(quality: String): JSONObject {
        overrideQuality = quality
        if (active && entries.getOrNull(currentIndex) != null) {
            val keepPos = positionMs
            loadCurrentAndPlay(resumeAtMs = keepPos)
        }
        return snapshot()
    }

    private fun onTrackEndedAutoAdvance() {
        if (repeatMode == "one") {
            loadCurrentAndPlay()
            return
        }
        val nextIdx = pickNextIndex(forceAdvance = false)
        if (nextIdx >= 0) {
            currentIndex = nextIdx
            overrideQuality = null
            playWhenReady = true
            loadCurrentAndPlay(fromAutoAdvance = true)
        } else {
            phase = "ended"
            playWhenReady = false
            emitSnapshot()
        }
    }

    private fun pickNextIndex(forceAdvance: Boolean): Int {
        if (entries.isEmpty()) return -1
        if (orderMode == "shuffle") {
            if (entries.size == 1) return 0
            shuffleOrder.syncWith(entries.map { it.id }, currentEntryId())
            val nextId = shuffleOrder.nextAfter(currentEntryId(), allowWrap = true)
                ?: return -1
            markQueueDirty() // Next cycle reshuffles order.
            return entries.indexOfFirst { it.id == nextId }
        }
        return when {
            currentIndex + 1 < entries.size -> currentIndex + 1
            else -> 0
        }
    }

    private fun clearPrepareTimeout() {
        prepareTimeoutTask?.let { mainHandler.removeCallbacks(it) }
        prepareTimeoutTask = null
    }

    private fun schedulePrepareTimeout(epoch: Long) {
        clearPrepareTimeout()
        val task = Runnable {
            if (epoch != loadEpoch || !active || !playWhenReady) return@Runnable
            if (phase !in setOf("loading", "buffering")) return@Runnable
            val entry = entries.getOrNull(currentIndex)
            if (entry != null && playWhenReady && !currentTrackRetried) {
                removeCachedResolvedUrl(entry.track.optString("id"))
                currentTrackRetried = true
                logDebug("retry after prepare timeout songId=${entry.track.optString("id")}")
                loadCurrentAndPlay(resumeAtMs = positionMs, isRetry = true)
                return@Runnable
            }
            isPlaying = false
            playWhenReady = false
            setStatsPlaying(false)
            scrobbler.onPlayingChanged(false)
            phase = "recoverable-error"
            lastErrorCode = "network-failure"
            lastErrorMsg = "播放加载超时"
            emitSnapshot()
        }
        prepareTimeoutTask = task
        mainHandler.postDelayed(task, PREPARE_TIMEOUT_MS)
    }

    private fun cancelPlayheadStallWatch() {
        mainHandler.removeCallbacks(playheadStallWatch)
        stallWatchStartPosMs = -1L
    }

    private fun schedulePlayheadStallWatch(startPosMs: Long) {
        mainHandler.removeCallbacks(playheadStallWatch)
        if (!active || !playWhenReady) return
        stallWatchStartPosMs = startPosMs.coerceAtLeast(0L)
        mainHandler.postDelayed(playheadStallWatch, STALL_WATCH_DELAY_MS)
    }

    private fun checkPlayheadStall() {
        val player = exoPlayer ?: return
        if (!active || !playWhenReady) return
        if (player.playbackState == Player.STATE_ENDED || player.playbackState == Player.STATE_IDLE) return
        val startPos = stallWatchStartPosMs
        val currentPos = player.currentPosition.coerceAtLeast(0L)
        if (startPos < 0L || currentPos != startPos) {
            stallRecoveryAttempts = 0
            stallWatchStartPosMs = -1L
            return
        }
        val entry = entries.getOrNull(currentIndex) ?: return
        if (stallRecoveryAttempts == 0) {
            stallRecoveryAttempts = 1
            logDebug("playhead stalled at ${currentPos}ms; disabling offload & forcing seek flush recovery")
            val disableOffload = TrackSelectionParameters.AudioOffloadPreferences.Builder()
                .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
                .build()
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .setAudioOffloadPreferences(disableOffload)
                .build()
            player.seekTo(currentPos)
            player.prepare()
            player.play()
            schedulePlayheadStallWatch(currentPos)
            return
        }
        stallRecoveryAttempts = 0
        if (!currentTrackRetried) {
            currentTrackRetried = true
            removeCachedResolvedUrl(entry.track.optString("id"))
            logDebug("playhead stalled again; reloading track")
            loadCurrentAndPlay(resumeAtMs = currentPos, isRetry = true)
        }
    }

    private fun cancelPreResolve() {
        mainHandler.removeCallbacks(preResolveTask)
        mainHandler.removeCallbacks(preQueueTask)
        preResolveJob?.cancel()
        preResolveJob = null
    }

    private fun peekNextIndexForPreResolve(): Int {
        if (entries.isEmpty() || repeatMode == "one") return -1
        if (orderMode == "shuffle") {
            if (entries.size == 1) return -1
            val ids = shuffleOrder.ids()
            val curId = currentEntryId() ?: return -1
            val pos = ids.indexOf(curId)
            val nextId = if (pos >= 0 && pos + 1 < ids.size) ids[pos + 1] else return -1
            return entries.indexOfFirst { it.id == nextId }
        }
        return when {
            currentIndex + 1 < entries.size -> currentIndex + 1
            entries.size > 1 -> 0
            else -> -1
        }
    }

    private fun schedulePreResolveIfNeeded() {
        mainHandler.removeCallbacks(preResolveTask)
        mainHandler.removeCallbacks(preQueueTask)
        if (!active || !isPlaying || repeatMode == "one") return
        if (preQueuedEntryId != null) return
        val dur = durationMs
        val pos = currentPositionOrNull() ?: positionMs
        val remainingMs = if (dur > 0L) (dur - pos).coerceAtLeast(0L) else Long.MAX_VALUE
        // Resolve only the next track's URL (2 KB JSON) 5s after start (or immediately if near the end)
        // so it's cached before Doze without downloading audio bytes early; ExoPlayer pre-queueing waits until the final 15s.
        val delayMs = if (remainingMs <= PRE_QUEUE_LEAD_MS + PRE_RESOLVE_DELAY_MS) 0L else PRE_RESOLVE_DELAY_MS
        mainHandler.postDelayed(preResolveTask, delayMs)
    }

    private fun schedulePreQueueNearEnd() {
        // Doze-safe: pre-queue immediately once next URL is resolved instead of relying on a
        // multi-minute Handler.postDelayed timer that HyperOS/Doze can defer past STATE_ENDED.
        // ExoPlayer's 60s DefaultLoadControl won't download track #2 bytes until track #1 nears completion.
        mainHandler.removeCallbacks(preQueueTask)
        triggerPreQueueNextTrack()
    }

    private fun invalidatePreQueuedNextItem() {
        val player = exoPlayer
        val nextIdx = peekNextIndexForPreResolve()
        val expectedNextId = entries.getOrNull(nextIdx)?.id
        if (preQueuedEntryId != null && preQueuedEntryId == expectedNextId && repeatMode != "one") {
            return
        }
        preQueuedEntryId = null
        preQueuedSelection = null
        mainHandler.removeCallbacks(preQueueTask)
        if (player != null) {
            val keepEnd = (player.currentMediaItemIndex + 1).coerceIn(0, player.mediaItemCount)
            if (player.mediaItemCount > keepEnd) {
                player.removeMediaItems(keepEnd, player.mediaItemCount)
            }
        }
        if (isPlaying) schedulePreResolveIfNeeded()
    }

    private fun preQueueIntoExoPlayer(entryId: String, songId: String, uri: Uri, selection: NeteaseResolvedUrl) {
        val player = exoPlayer ?: return
        if (!active || !isPlaying || repeatMode == "one") return
        val expectedNextId = entries.getOrNull(peekNextIndexForPreResolve())?.id ?: return
        if (expectedNextId != entryId) return
        val keepEnd = (player.currentMediaItemIndex + 1).coerceIn(0, player.mediaItemCount)
        if (player.mediaItemCount > keepEnd) {
            player.removeMediaItems(keepEnd, player.mediaItemCount)
        }
        val item = MediaItem.Builder()
            .setMediaId(songId)
            .setTag(entryId)
            .setUri(uri)
            .build()
        preQueuedEntryId = entryId
        preQueuedSelection = selection
        player.addMediaItem(item)
        logDebug("pre-queued next songId=$songId q=${selection.resolvedQuality}")
    }

    private fun triggerPreQueueNextTrack() {
        if (!active || !isPlaying || repeatMode == "one" || preQueuedEntryId != null) return
        val nextIdx = peekNextIndexForPreResolve()
        val nextEntry = entries.getOrNull(nextIdx) ?: return
        val nextSongId = nextEntry.track.optString("id")
        if (nextSongId.isBlank()) return
        val requestedQuality = client.preferredQuality
        val offlineEntry = downloads.entry(nextSongId)
        val offlineFile = offlineEntry?.let { downloads.localFile(nextSongId) }
        if (offlineEntry != null && offlineFile != null) {
            val localSel = NeteaseResolvedUrl(
                url = Uri.fromFile(offlineFile).toString(),
                playable = true,
                trial = false,
                requestedQuality = requestedQuality,
                resolvedQuality = offlineEntry.quality.ifBlank { requestedQuality },
                level = offlineEntry.level,
                format = offlineEntry.format,
                br = offlineEntry.br,
                code = 200,
                fee = 0,
                message = "",
                capabilities = JSONArray(),
            )
            preQueueIntoExoPlayer(nextEntry.id, nextSongId, Uri.fromFile(offlineFile), localSel)
            return
        }
        val cached = getCachedResolvedUrl(nextSongId, requestedQuality)
        if (cached != null && !cached.url.isNullOrBlank()) {
            preQueueIntoExoPlayer(nextEntry.id, nextSongId, Uri.parse(cached.url), cached)
        } else {
            // URL cache expired on a long track: re-resolve immediately so auto-advance stays seamless.
            triggerPreResolveNextTrack()
        }
    }

    private fun getCachedResolvedUrl(songId: String, quality: String): NeteaseResolvedUrl? =
        synchronized(resolvedUrlCacheLock) {
            val hit = resolvedUrlCache[songId] ?: return null
            val fresh = System.currentTimeMillis() - hit.fetchedAtMs < URL_CACHE_TTL_MS
            if (!fresh || hit.quality != quality) {
                resolvedUrlCache.remove(songId)
                return null
            }
            hit.resolved
        }

    private fun cacheResolvedUrl(songId: String, quality: String, resolved: NeteaseResolvedUrl) {
        if (!resolved.playable || resolved.trial || resolved.url.isNullOrBlank()) return
        synchronized(resolvedUrlCacheLock) {
            resolvedUrlCache[songId] = CachedResolvedUrl(songId, quality, resolved, System.currentTimeMillis())
        }
    }

    private fun removeCachedResolvedUrl(songId: String) {
        synchronized(resolvedUrlCacheLock) {
            resolvedUrlCache.remove(songId)
        }
    }

    private fun clearResolvedUrlCache() {
        synchronized(resolvedUrlCacheLock) {
            resolvedUrlCache.clear()
        }
    }

    private fun triggerPreResolveNextTrack() {
        if (!active || !isPlaying || repeatMode == "one") return
        val nextIdx = peekNextIndexForPreResolve()
        val nextEntry = entries.getOrNull(nextIdx) ?: return
        val nextSongId = nextEntry.track.optString("id")
        if (nextSongId.isBlank()) return
        val requestedQuality = client.preferredQuality
        if (downloads.entry(nextSongId)?.let { downloads.localFile(nextSongId) } != null ||
            getCachedResolvedUrl(nextSongId, requestedQuality) != null
        ) {
            schedulePreQueueNearEnd()
            return
        }
        preResolveJob?.cancel()
        val capturedEpoch = loadEpoch
        preResolveJob = scope.launch {
            val resolved = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
                runCatching { client.resolveSongUrl(nextSongId, requestedQuality) }.getOrNull()
            } ?: return@launch
            if (capturedEpoch != loadEpoch || !active) return@launch
            cacheResolvedUrl(nextSongId, requestedQuality, resolved)
            logDebug("pre-resolved next songId=$nextSongId ok=${resolved.playable && !resolved.url.isNullOrBlank()} q=${resolved.resolvedQuality}")
            if (resolved.playable && !resolved.url.isNullOrBlank()) {
                schedulePreQueueNearEnd()
            }
        }
    }

    fun clearUrlCache() {
        clearResolvedUrlCache()
        mainHandler.post { invalidatePreQueuedNextItem() }
    }

    private fun loadCurrentAndPlay(
        resumeAtMs: Long = 0L,
        isRetry: Boolean = false,
        fromAutoAdvance: Boolean = false,
    ) {
        val entry = entries.getOrNull(currentIndex) ?: return
        persistPlaybackState(resumeAtMs)
        val songId = entry.track.optString("id")
        val trackDuration = entry.track.optLong("durationMs", 0L)
        val epoch = ++loadEpoch
        if (!isRetry) currentTrackRetried = false
        if (!fromAutoAdvance && !isRetry) consecutiveAutoSkipFailures = 0
        resolveJob?.cancel()
        cancelPlayheadStallWatch()
        cancelPreResolve()
        clearPrepareTimeout()
        preQueuedEntryId = null
        preQueuedSelection = null
        mainHandler.removeCallbacks(progressTick)
        mainHandler.removeCallbacks(bgCalibrationTick)

        // Update phase BEFORE pausing the old player so onIsPlayingChanged(false) never emits a
        // spurious "paused" snapshot during track switching.
        phase = "loading"
        isPlaying = false
        recordPositionMs(resumeAtMs)
        durationMs = trackDuration
        lastErrorCode = ""
        lastErrorMsg = ""
        lastSelection = null
        if (!isRetry) {
            runOnMainSync {
                if (epoch != loadEpoch || !active) return@runOnMainSync
                exoPlayer?.pause()
            }
        }
        emitSnapshot()

        val requestedQuality = overrideQuality ?: client.preferredQuality
        if (!isRetry) {
            startStatsSession(entry.track, requestedQuality)
            val albumId = entry.track.optJSONObject("album")?.optString("id").orEmpty()
                .takeIf { it.isNotBlank() && it != "0" }
            scrobbler.onTrackStart(
                sessionToken = "${entry.id}:$epoch",
                songId = songId,
                durationMs = trackDuration,
                sourceId = albumId ?: songId,
                source = if (albumId != null) "album" else "list",
            )
        }

        val offlineEntry = downloads.entry(songId)
        val offlineFile = offlineEntry?.let { downloads.localFile(songId) }
        val useOffline = offlineEntry != null && offlineFile != null &&
            (overrideQuality == null || overrideQuality == offlineEntry.quality)
        if (useOffline) {
            val localSel = NeteaseResolvedUrl(
                url = Uri.fromFile(offlineFile).toString(),
                playable = true,
                trial = false,
                requestedQuality = requestedQuality,
                resolvedQuality = offlineEntry.quality.ifBlank { requestedQuality },
                level = offlineEntry.level,
                format = offlineEntry.format,
                br = offlineEntry.br,
                code = 200,
                fee = 0,
                message = "",
                capabilities = JSONArray(),
            )
            lastSelection = localSel
            logDebug("offline songId=$songId file=${offlineFile.name} quality=${localSel.resolvedQuality} br=${localSel.br}")
            runOnMainSync {
                if (epoch != loadEpoch || !active) return@runOnMainSync
                val player = ensurePlayer()
                player.setWakeMode(C.WAKE_MODE_NONE)
                val item = MediaItem.Builder()
                    .setMediaId(songId)
                    .setTag(entry.id)
                    .setUri(Uri.fromFile(offlineFile))
                    .build()
                player.setMediaItem(item)
                if (resumeAtMs > 0L) player.seekTo(resumeAtMs)
                player.prepare()
                if (playWhenReady) player.play()
                schedulePrepareTimeout(epoch)
                emitSnapshot()
            }
            return
        }

        val cachedResolved = if (!isRetry) getCachedResolvedUrl(songId, requestedQuality) else null
        if (cachedResolved != null && !cachedResolved.url.isNullOrBlank()) {
            lastSelection = cachedResolved
            logDebug("cache-hit songId=$songId q=${cachedResolved.resolvedQuality} br=${cachedResolved.br}")
            runOnMainSync {
                if (epoch != loadEpoch || !active) return@runOnMainSync
                val player = ensurePlayer()
                player.setWakeMode(C.WAKE_MODE_NONE)
                val item = MediaItem.Builder()
                    .setMediaId(songId)
                    .setTag(entry.id)
                    .setUri(Uri.parse(cachedResolved.url))
                    .build()
                player.setMediaItem(item)
                if (resumeAtMs > 0L) player.seekTo(resumeAtMs)
                player.prepare()
                if (playWhenReady) player.play()
                schedulePrepareTimeout(epoch)
                emitSnapshot()
            }
            return
        }

        resolveJob = scope.launch {
            val resolved = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
                runCatching {
                    client.resolveSongUrl(songId, requestedQuality)
                }.getOrElse {
                    NeteaseResolvedUrl(
                        url = null,
                        playable = false,
                        trial = false,
                        requestedQuality = requestedQuality,
                        resolvedQuality = "",
                        level = "",
                        format = "",
                        br = 0L,
                        code = -1,
                        fee = 0,
                        message = it.message.orEmpty(),
                        capabilities = JSONArray(),
                    )
                }
            } ?: NeteaseResolvedUrl(
                url = null,
                playable = false,
                trial = false,
                requestedQuality = requestedQuality,
                resolvedQuality = "",
                level = "",
                format = "",
                br = 0L,
                code = -1,
                fee = 0,
                message = "获取播放地址超时",
                capabilities = JSONArray(),
            )
            if (epoch != loadEpoch || !active) return@launch
            cacheResolvedUrl(songId, requestedQuality, resolved)
            lastSelection = resolved
            logDebug("resolved songId=$songId req=${resolved.requestedQuality} actualLevel=${resolved.level} resolved=${resolved.resolvedQuality} br=${resolved.br} fmt=${resolved.format} trial=${resolved.trial}")
            val url = resolved.url
            if (url.isNullOrBlank()) {
                val errCode = when {
                    !client.cachedLogin.loggedIn -> "authentication-expired"
                    resolved.fee == 1 || resolved.fee == 4 || resolved.fee == 8 -> "entitlement-insufficient"
                    resolved.code == 403 || resolved.code == 404 -> "track-unavailable"
                    resolved.code == -1 -> "network-failure"
                    else -> "media-url-unavailable"
                }
                val canAutoSkip = fromAutoAdvance &&
                    client.cachedLogin.loggedIn &&
                    errCode != "network-failure" &&
                    consecutiveAutoSkipFailures < MAX_CONSECUTIVE_AUTO_SKIPS
                if (canAutoSkip) {
                    val nextIdx = pickNextIndex(forceAdvance = false)
                    if (nextIdx >= 0 && nextIdx != currentIndex) {
                        consecutiveAutoSkipFailures++
                        logDebug("auto-skip unplayable songId=$songId code=$errCode attempt=$consecutiveAutoSkipFailures")
                        currentIndex = nextIdx
                        overrideQuality = null
                        loadCurrentAndPlay(fromAutoAdvance = true)
                        return@launch
                    }
                }
                phase = "recoverable-error"
                lastErrorCode = errCode
                lastErrorMsg = resolved.message
                playWhenReady = false
                emitSnapshot()
                return@launch
            }
            val player = ensurePlayer()
            // PlaybackService holds a single yaqmc:playback WakeLock (with 1.5s transition grace);
            // WAKE_MODE_NONE avoids a duplicate ExoPlayer:WakeLockManager and continuous WifiLock.
            player.setWakeMode(C.WAKE_MODE_NONE)
            val item = MediaItem.Builder()
                .setMediaId(songId)
                .setTag(entry.id)
                .setUri(Uri.parse(url))
                .build()
            player.setMediaItem(item)
            if (resumeAtMs > 0L) player.seekTo(resumeAtMs)
            player.prepare()
            if (playWhenReady) player.play()
            schedulePrepareTimeout(epoch)
            emitSnapshot()
        }
    }

    private fun logDebug(msg: String) {
        android.util.Log.i("YAQMC.NeteasePlayer", msg)
    }

    fun snapshot(): JSONObject {
        val qVer = queueVersion.get()
        val mode = orderMode
        val activeEntryId = currentEntryId()
        val displayIndex = if (activeEntryId != null && mode == "shuffle") {
            shuffleOrder.ids().indexOf(activeEntryId)
        } else {
            currentIndex
        }
        val queue: JSONArray
        val entryArr: JSONArray
        val upcoming: JSONArray
        val resolvedIndex: Int
        if (cachedQueueVer == qVer && cachedQueueIndex == displayIndex && cachedOrderMode == mode) {
            queue = cachedQueueJson
            entryArr = cachedEntriesJson
            upcoming = cachedUpcomingJson
            resolvedIndex = displayIndex
        } else {
            val snapshotEntries = orderedEntries()
            resolvedIndex = activeEntryId?.let { id -> snapshotEntries.indexOfFirst { it.id == id } } ?: -1
            queue = JSONArray()
            entryArr = JSONArray()
            snapshotEntries.forEach { e ->
                queue.put(e.track)
                entryArr.put(JSONObject().put("id", e.id))
            }
            upcoming = JSONArray()
            if (resolvedIndex >= 0) {
                for (i in (resolvedIndex + 1) until snapshotEntries.size) upcoming.put(snapshotEntries[i].id)
            }
            cachedQueueJson = queue
            cachedEntriesJson = entryArr
            cachedUpcomingJson = upcoming
            cachedQueueVer = qVer
            cachedQueueIndex = resolvedIndex
            cachedOrderMode = mode
        }
        val sel = lastSelection
        val selectionObj = JSONObject().apply {
            put("requestedQuality", sel?.requestedQuality ?: overrideQuality ?: client.preferredQuality)
            put("resolvedQuality", sel?.resolvedQuality.orEmpty())
            put("fallbackReason", "")
            put("preview", sel?.trial == true)
            if (sel != null) put("qualityCapabilities", sel.capabilities)
        }
        val errorObj = if (phase.endsWith("error") && (lastErrorCode.isNotBlank() || lastErrorMsg.isNotBlank())) {
            JSONObject()
                .put("code", lastErrorCode.ifBlank { "media-url-unavailable" })
                .put("message", lastErrorMsg)
                .put("retryable", true)
        } else JSONObject.NULL

        return JSONObject().apply {
            put("engine", "netease")
            put("engineGeneration", activeGeneration)
            put("queueVersion", qVer)
            put("snapshotRevision", revision.incrementAndGet())
            put("sampledAtMs", System.currentTimeMillis())
            put("queue", queue)
            put("queueEntries", entryArr)
            put("currentIndex", if (activeEntryId != null && resolvedIndex >= 0) resolvedIndex else JSONObject.NULL)
            activeEntryId?.let { put("currentQueueEntryId", it) }
            put("upcomingQueueEntryIds", upcoming)
            put("positionMs", currentPositionOrNull() ?: positionMs)
            put("playbackDurationMs", if (durationMs > 0L) durationMs else JSONObject.NULL)
            put("isPlaying", isPlaying)
            put("playWhenReady", playWhenReady)
            put("playbackState", phase)
            put("repeat", repeatMode)
            put("shuffle", orderMode == "shuffle")
            put("playbackOrder", orderMode)
            put("primaryPlaybackMode", PlaybackPersistence.deriveMode(orderMode, repeatMode))
            put("volume", volume.toDouble())
            put("isMuted", false)
            put("sourceSelection", selectionObj)
            put("playbackError", errorObj)
        }
    }

    private fun emitSnapshot() {
        CoreManager.emitExternalEvent("player://snapshot", snapshot().toString())
    }

    private fun emitAndReturnSnapshot(): JSONObject {
        val snap = snapshot()
        CoreManager.emitExternalEvent("player://snapshot", snap.toString())
        return snap
    }

    private companion object {
        const val PREPARE_TIMEOUT_MS = 15_000L
        const val RESOLVE_TIMEOUT_MS = 12_000L
        const val PRE_RESOLVE_DELAY_MS = 5_000L
        const val PRE_QUEUE_LEAD_MS = 15_000L
        const val URL_CACHE_TTL_MS = 10 * 60_000L
        const val URL_CACHE_MAX_ENTRIES = 32
        const val MAX_CONSECUTIVE_AUTO_SKIPS = 3
        const val BG_INITIAL_CALIBRATION_DELAY_MS = 1_500L
        const val BG_CALIBRATION_INTERVAL_MS = 20_000L
        const val FIRST_BEAT_CALIBRATION_MS = 250L
        const val STALL_WATCH_DELAY_MS = 2_500L
    }
}
