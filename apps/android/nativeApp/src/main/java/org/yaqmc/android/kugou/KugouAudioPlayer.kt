package org.yaqmc.android.kugou

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.yaqmc.android.core.CoreManager
import org.yaqmc.android.lyrics.DesktopLyricsController
import org.yaqmc.android.media.OptimizedAudioRenderersFactory
import org.yaqmc.android.media.PlaybackPersistence
import org.yaqmc.android.netease.NeteaseLocalStats
import org.yaqmc.android.netease.NeteaseShuffleOrder

/**
 * Self-contained Media3 ExoPlayer queue engine for KuGou Concept Edition tracks.
 *
 * Parity with [org.yaqmc.android.netease.NeteaseAudioPlayer] for background power efficiency:
 * - [OptimizedAudioRenderersFactory]: in-process ARM64 NEON Rust FLAC decoder + 1.5–2.5s PCM buffer
 * - 30–60s / 32MB burst-fill [DefaultLoadControl] so the radio can idle/sleep between bursts
 * - `experimentalSetDynamicSchedulingEnabled(true)` + DSP hardware Audio Offload + `WAKE_MODE_NONE`
 * - Gapless pre-resolve (5s after start) + pre-queue near end (15s remaining) to avoid Doze stalls
 * - Cached snapshot queue JSON (zero full-playlist rebuilds on 2s / 20s ticks)
 * - 2s foreground polling / 20s background calibration + 2-minute idle ExoPlayer release
 */
internal class KugouAudioPlayer(
    context: Context,
    private val client: KugouClient,
    private val scrobbler: KugouScrobbler,
    private val localStats: NeteaseLocalStats? = null,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val revision = AtomicLong(1L)
    private val queueVersion = AtomicLong(1L)

    private val queueCacheLock = Any()
    private var cachedQueueVer = -1L
    private var cachedQueueIndex = -1
    private var cachedOrderMode: String = "sequential"
    private var cachedQueueJson = JSONArray()
    private var cachedEntriesJson = JSONArray()
    private var cachedUpcomingJson = JSONArray()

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
    private var preQueuedResolved: KugouResolvedUrl? = null
    private var loadEpoch = 0L
    private var stallWatchStartPosMs: Long = -1L
    private var stallRecoveryAttempts: Int = 0
    private val playheadStallWatch = Runnable { checkPlayheadStall() }

    private val statsLock = Any()
    private var statsTrack: JSONObject? = null
    private var statsQuality: String = "automatic"
    private var statsAccumulatedMs: Long = 0L
    private var statsPlayingSinceMs: Long? = null

    private fun effectiveQuality(): String =
        overrideQuality?.takeIf(String::isNotBlank) ?: client.preferredQuality.ifBlank { "automatic" }

    private fun startStatsSession(track: JSONObject, quality: String) {
        flushStatsSession(completed = false)
        synchronized(statsLock) {
            statsTrack = track
            statsQuality = quality.ifBlank { "automatic" }
            statsAccumulatedMs = 0L
            statsPlayingSinceMs = null
        }
    }

    private fun setStatsPlaying(playing: Boolean) {
        val now = SystemClock.elapsedRealtime()
        synchronized(statsLock) {
            if (statsTrack == null) return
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
    }

    private fun flushStatsSession(completed: Boolean) {
        val recorder = localStats ?: return
        val now = SystemClock.elapsedRealtime()
        val captured: Triple<JSONObject, Long, String> = synchronized(statsLock) {
            val started = statsPlayingSinceMs
            if (started != null) {
                statsAccumulatedMs += (now - started).coerceAtLeast(0L)
                statsPlayingSinceMs = null
            }
            val track = statsTrack ?: return
            val listened = statsAccumulatedMs
            val q = currentResolved?.resolvedQuality?.takeIf(String::isNotBlank) ?: statsQuality
            statsTrack = null
            statsAccumulatedMs = 0L
            Triple(track, listened, q)
        }
        val (track, listened, q) = captured
        if (listened >= 5_000L || completed) {
            val rev = recorder.record(
                track = track,
                listenedMs = maxOf(listened, if (completed) 5_000L else listened),
                completed = completed,
                quality = q,
                providerId = KugouClient.PROVIDER_ID,
            )
            CoreManager.emitExternalEvent(
                "api://event",
                JSONObject()
                    .put("type", "statistics.changed")
                    .put("data", JSONObject().put("revision", rev))
                    .toString(),
            )
        }
    }

    private data class Entry(val id: String, val track: JSONObject)
    private data class CachedUrl(val resolved: KugouResolvedUrl, val fetchedAtMs: Long)

    private val shuffleOrder = NeteaseShuffleOrder()
    private val urlCacheLock = Any()
    private val urlCache = object : LinkedHashMap<String, CachedUrl>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedUrl>?): Boolean = size > URL_CACHE_MAX_ENTRIES
    }
    private val failedUrlCache = ConcurrentHashMap<String, Long>()
    private var triedBackupUrls: MutableSet<String> = mutableSetOf()
    private var entries: MutableList<Entry> = mutableListOf()
    private var currentIndex: Int = -1
    private var repeatMode: String = "off"
    private var orderMode: String = "sequential"
    private var volume: Float = 1.0f
    private var phase: String = "idle"
    @Volatile private var isPlaying: Boolean = false
    @Volatile private var playWhenReady: Boolean = false
    @Volatile private var positionMs: Long = 0L
    @Volatile private var lastPositionSampleElapsedMs: Long = 0L
    @Volatile private var durationMs: Long = 0L
    @Volatile private var pendingRestoreSeekMs: Long = 0L
    private var lastError: String? = null
    private var lastErrorCode: String = ""
    private var currentResolved: KugouResolvedUrl? = null
    private var overrideQuality: String? = null

    private val preResolveTask = Runnable { triggerPreResolveNextTrack() }
    private val preQueueTask = Runnable { triggerPreQueueNextTrack() }

    init {
        val (savedOrder, savedRepeat) = PlaybackPersistence.splitMode(PlaybackPersistence.loadMode(appContext))
        orderMode = savedOrder
        repeatMode = savedRepeat
    }

    private fun recordPositionMs(value: Long) {
        positionMs = value.coerceAtLeast(0L)
        lastPositionSampleElapsedMs = SystemClock.elapsedRealtime()
    }

    private fun runOnMainSync(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.postAtFrontOfQueue(block)
        }
    }

    private fun markQueueDirty() {
        queueVersion.incrementAndGet()
    }

    private fun currentEntryId(): String? = entries.getOrNull(currentIndex)?.id

    private fun orderedEntries(): List<Entry> {
        if (orderMode != "shuffle") return entries.toList()
        if (entries.isEmpty()) {
            shuffleOrder.clear()
            return emptyList()
        }
        shuffleOrder.syncWith(entries.map { it.id }, currentEntryId())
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

    private fun persistPlaybackState(positionOverride: Long? = null) {
        if (entries.isEmpty() || currentIndex !in entries.indices) return
        val pos = positionOverride ?: currentPositionOrNull() ?: positionMs
        PlaybackPersistence.saveLastPlayback(
            context = appContext,
            engine = "kugou",
            tracks = entries.map { it.track },
            currentIndex = currentIndex,
            positionMs = pos,
        )
    }

    private fun persistMode() {
        PlaybackPersistence.saveMode(appContext, PlaybackPersistence.deriveMode(orderMode, repeatMode))
    }

    fun restoreSavedState(queue: JSONArray, savedIndex: Int, savedPosMs: Long, mode: String): Boolean {
        if (queue.length() == 0) return false
        val owner = CoreManager.switchPlaybackEngine(CoreManager.PlaybackEngine.KUGOU)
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
        recordPositionMs(savedPosMs)
        pendingRestoreSeekMs = savedPosMs.coerceAtLeast(0L)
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

    private val progressTick = object : Runnable {
        override fun run() {
            val player = exoPlayer ?: return
            if (!active || !isPlaying || !CoreManager.isUiVisible) return
            recordPositionMs(player.currentPosition)
            val d = player.duration
            if (d != C.TIME_UNSET && d > 0L) durationMs = d
            emitSnapshot()
            mainHandler.postDelayed(this, POWER_SAVING_PROGRESS_MS)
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
        mainHandler.postDelayed(idleReleaseTick, IDLE_RELEASE_MS)
    }

    private fun cancelIdleRelease() {
        mainHandler.removeCallbacks(idleReleaseTick)
    }

    fun syncPositionNow() {
        mainHandler.post {
            mainHandler.removeCallbacks(progressTick)
            mainHandler.removeCallbacks(bgCalibrationTick)
            val player = exoPlayer ?: return@post
            if (!active || !isPlaying) return@post
            recordPositionMs(player.currentPosition)
            val d = player.duration
            if (d != C.TIME_UNSET && d > 0L) durationMs = d
            persistPlaybackState(positionMs)
            emitSnapshot()
            if (!CoreManager.isUiVisible) {
                mainHandler.postDelayed(bgCalibrationTick, BG_CALIBRATION_INTERVAL_MS)
            }
        }
    }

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
                mainHandler.postDelayed(progressTick, POWER_SAVING_PROGRESS_MS)
            }
        }
    }

    fun clearUrlCache() {
        synchronized(urlCacheLock) { urlCache.clear() }
        failedUrlCache.clear()
        mainHandler.post { invalidatePreQueuedNextItem() }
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
            base + (SystemClock.elapsedRealtime() - sampledAt).coerceAtLeast(0L)
        } else {
            base
        }
        val dur = durationMs
        return if (dur > 0L) extrapolated.coerceAtMost(dur) else extrapolated
    }

    @OptIn(UnstableApi::class)
    private fun ensurePlayer(): ExoPlayer {
        exoPlayer?.let { return it }
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("Android16-1070-${KugouCrypto.CONCEPT_CLIENT_VER}-130-0-KuGouConcept")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        // 30-60s / 32MB burst-fill lets lossless/Hi-Res FLAC fill once and idle the radio for 30s+.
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
        val mediaSourceFactory = DefaultMediaSourceFactory(httpFactory)
        val renderersFactory = OptimizedAudioRenderersFactory(appContext)
        return ExoPlayer.Builder(appContext, renderersFactory, mediaSourceFactory)
            .setLooper(Looper.getMainLooper())
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, false)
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
                player.repeatMode = if (repeatMode == "one") Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                player.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        if (!active) return
                        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
                            // Native ExoPlayer repeat-one loop: zero network, zero decoder teardown.
                            val entry = entries.getOrNull(currentIndex) ?: return
                            flushStatsSession(completed = true)
                            scrobbler.onTrackEnded()
                            val d = player.duration.takeIf { it != C.TIME_UNSET && it > 0L }
                                ?: entry.track.optLong("durationMs", 0L)
                            durationMs = d
                            recordPositionMs(0L)
                            persistPlaybackState(0L)
                            startStatsSession(entry.track, currentResolved?.resolvedQuality ?: effectiveQuality())
                            setStatsPlaying(player.isPlaying)
                            scrobbler.onTrackStart("${entry.id}:${++loadEpoch}", extractMixSongId(entry.track), d)
                            scrobbler.onPlayingChanged(player.isPlaying)
                            emitSnapshot()
                            return
                        }
                        if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) return
                        val nextEntryId = mediaItem?.localConfiguration?.tag as? String ?: return
                        if (nextEntryId != preQueuedEntryId) return
                        val nextIdx = entries.indexOfFirst { it.id == nextEntryId }
                        if (nextIdx < 0) {
                            preQueuedEntryId = null
                            preQueuedResolved = null
                            return
                        }
                        val nextResolved = preQueuedResolved
                        preQueuedEntryId = null
                        preQueuedResolved = null
                        triedBackupUrls.clear()
                        clearPrepareTimeout()
                        cancelPreResolve()
                        flushStatsSession(completed = true)
                        scrobbler.onTrackEnded()
                        currentIndex = nextIdx
                        overrideQuality = null
                        currentTrackRetried = false
                        consecutiveAutoSkipFailures = 0
                        currentResolved = nextResolved
                        lastErrorCode = ""
                        lastError = null
                        if (player.currentMediaItemIndex > 0) {
                            player.removeMediaItems(0, player.currentMediaItemIndex)
                        }
                        val entry = entries[currentIndex]
                        val d = player.duration.takeIf { it != C.TIME_UNSET && it > 0L }
                            ?: entry.track.optLong("durationMs", 0L)
                        durationMs = d
                        recordPositionMs(player.currentPosition)
                        persistPlaybackState(0L)
                        val mixSongId = extractMixSongId(entry.track)
                        startStatsSession(entry.track, nextResolved?.resolvedQuality ?: effectiveQuality())
                        scrobbler.onTrackStart("${entry.id}:${++loadEpoch}", mixSongId, d)
                        val nowPlaying = player.isPlaying
                        isPlaying = nowPlaying
                        setStatsPlaying(nowPlaying)
                        scrobbler.onPlayingChanged(nowPlaying)
                        phase = if (nowPlaying) "playing" else if (playWhenReady) "buffering" else "paused"
                        android.util.Log.i("KugouPlayer", "gapless auto-transition idx=$currentIndex title=${entry.track.optString("title")}")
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
                                // Avoid transient "paused" snapshot while playWhenReady is true.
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
                                preQueuedResolved = null
                                isPlaying = false
                                flushStatsSession(completed = true)
                                scrobbler.onTrackEnded()
                                mainHandler.removeCallbacks(progressTick)
                                mainHandler.removeCallbacks(bgCalibrationTick)
                                advanceAfterEnd()
                            }
                            Player.STATE_IDLE -> {
                                mainHandler.removeCallbacks(progressTick)
                                mainHandler.removeCallbacks(bgCalibrationTick)
                            }
                        }
                    }

                    override fun onIsPlayingChanged(playing: Boolean) {
                        if (!active) return
                        isPlaying = playing
                        setStatsPlaying(playing)
                        scrobbler.onPlayingChanged(playing)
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
                        android.util.Log.e("KugouPlayer", "ExoPlayer error code=${error.errorCode} url=${currentResolved?.url}", error)
                        clearPrepareTimeout()
                        cancelPlayheadStallWatch()
                        cancelPreResolve()
                        mainHandler.removeCallbacks(progressTick)
                        mainHandler.removeCallbacks(bgCalibrationTick)
                        val failedTag = player.currentMediaItem?.localConfiguration?.tag as? String
                        val failedOnAutoAdvance = failedTag != null && failedTag == preQueuedEntryId
                        if (failedOnAutoAdvance) {
                            val nextIdx = entries.indexOfFirst { it.id == failedTag }
                            val failedResolved = preQueuedResolved
                            if (nextIdx >= 0) {
                                flushStatsSession(completed = true)
                                scrobbler.onTrackEnded()
                                currentIndex = nextIdx
                                overrideQuality = null
                                currentTrackRetried = false
                                currentResolved = failedResolved
                                triedBackupUrls.clear()
                                recordPositionMs(0L)
                                startStatsSession(entries[nextIdx].track, failedResolved?.resolvedQuality ?: effectiveQuality())
                            }
                            preQueuedEntryId = null
                            preQueuedResolved = null
                        }
                        val entry = entries.getOrNull(currentIndex)
                        // KuGou-specific power win: fail over to backup CDN mirror locally before re-hitting gateway.
                        val currentRes = currentResolved
                        val nextBackup = currentRes?.backupUrls?.firstOrNull { it !in triedBackupUrls }
                        if (entry != null && playWhenReady && currentRes != null && nextBackup != null) {
                            triedBackupUrls += nextBackup
                            val swapped = currentRes.copy(url = nextBackup)
                            currentResolved = swapped
                            val resumePos = positionMs
                            android.util.Log.i("KugouPlayer", "CDN backup failover hash=${extractTrackHash(entry.track)}")
                            val item = MediaItem.Builder()
                                .setUri(Uri.parse(nextBackup))
                                .setMediaId(extractTrackHash(entry.track))
                                .setTag(entry.id)
                                .build()
                            cancelPlayheadStallWatch()
                            player.setMediaItem(item, resumePos.coerceAtLeast(0L))
                            player.prepare()
                            player.playWhenReady = true
                            schedulePrepareTimeout(loadEpoch)
                            schedulePlayheadStallWatch(resumePos)
                            return
                        }
                        if (entry != null && playWhenReady && !currentTrackRetried) {
                            val hash = extractTrackHash(entry.track)
                            removeUrlCacheForHash(hash)
                            currentTrackRetried = true
                            val retryEpoch = loadEpoch
                            val resumePos = positionMs
                            // Brief 350ms backoff avoids colliding with a half-closed socket right after Doze wake.
                            mainHandler.postDelayed({
                                if (retryEpoch == loadEpoch && active && playWhenReady) {
                                    loadCurrentTrack(
                                        startAtPositionMs = resumePos,
                                        autoPlay = true,
                                        isRetry = true,
                                        fromAutoAdvance = failedOnAutoAdvance,
                                    )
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
                                currentIndex = nextIdx
                                overrideQuality = null
                                loadCurrentTrack(0L, autoPlay = true, fromAutoAdvance = true)
                                return
                            }
                        }
                        isPlaying = false
                        playWhenReady = false
                        setStatsPlaying(false)
                        scrobbler.onPlayingChanged(false)
                        phase = "recoverable-error"
                        lastErrorCode = when (error.errorCode) {
                            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                            -> "network-failure"
                            else -> "streaming-failure"
                        }
                        lastError = error.localizedMessage ?: "播放失败"
                        emitSnapshot()
                    }
                })
                exoPlayer = player
            }
    }

    fun deactivate() {
        val currentOwner = CoreManager.activeEngineOwner
        if (currentOwner.engine == CoreManager.PlaybackEngine.KUGOU && currentOwner.generation == activeGeneration) {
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
        preQueuedResolved = null
        synchronized(urlCacheLock) { urlCache.clear() }
        failedUrlCache.clear()
        triedBackupUrls.clear()
        loadEpoch++
        flushStatsSession(completed = false)
        scrobbler.onStop()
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
            scheduleIdleRelease()
        }
    }

    fun playTracks(tracks: JSONArray, startAtId: String? = null, shuffle: Boolean? = null): JSONObject {
        val nextEntries = mutableListOf<Entry>()
        for (i in 0 until tracks.length()) {
            val track = tracks.optJSONObject(i) ?: continue
            nextEntries += Entry(UUID.randomUUID().toString(), track)
        }
        if (nextEntries.isEmpty()) return snapshot()
        val owner = CoreManager.switchPlaybackEngine(CoreManager.PlaybackEngine.KUGOU)
        active = true
        activeGeneration = owner.generation
        playWhenReady = true
        overrideQuality = null
        entries = nextEntries
        if (shuffle != null) {
            orderMode = if (shuffle) "shuffle" else "sequential"
            if (shuffle) repeatMode = "off"
            syncExoRepeatMode()
            persistMode()
        } else {
            val (savedOrder, savedRepeat) = PlaybackPersistence.splitMode(PlaybackPersistence.loadMode(appContext))
            orderMode = savedOrder
            repeatMode = savedRepeat
            syncExoRepeatMode()
        }
        if (orderMode == "shuffle") {
            val anchorId = if (!startAtId.isNullOrBlank()) {
                entries.firstOrNull { it.track.optString("id") == startAtId }?.id
            } else null
            shuffleOrder.rebuild(entries.map { it.id }, anchorId)
            val firstId = shuffleOrder.ids().firstOrNull()
            currentIndex = entries.indexOfFirst { it.id == firstId }.takeIf { it >= 0 } ?: 0
        } else {
            shuffleOrder.clear()
            currentIndex = if (!startAtId.isNullOrBlank()) {
                entries.indexOfFirst { it.track.optString("id") == startAtId }.takeIf { it >= 0 } ?: 0
            } else 0
        }
        markQueueDirty()
        pendingRestoreSeekMs = 0L
        recordPositionMs(0L)
        // Pause Rust Core playback cleanly and tear down idle AudioTrack/MediaCodec so it draws zero power.
        runCatching { CoreManager.invokeNativeDirect("player_pause") }
        CoreManager.audioBackend?.releaseIdleMedia()
        loadCurrentTrack(startAtPositionMs = 0L, autoPlay = true)
        return snapshot()
    }

    fun findTrackByHash(hash: String): JSONObject? {
        val target = hash.trim().lowercase(Locale.ROOT)
        if (target.isEmpty()) return null
        val snapshot = runCatching { entries.toList() }.getOrElse { return null }
        return snapshot.firstOrNull { extractTrackHash(it.track).lowercase(Locale.ROOT) == target }?.track
    }

    private fun extractTrackHash(track: JSONObject): String {
        val provider = track.optJSONObject("provider") ?: JSONObject()
        return provider.optString("trackId").ifBlank { track.optString("id") }
    }

    private fun extractMixSongId(track: JSONObject): Long {
        val provider = track.optJSONObject("provider") ?: JSONObject()
        val albumAudioId = provider.optLong("albumAudioId", provider.optLong("numericId", 0L))
        return provider.optLong("numericId", albumAudioId)
    }

    private fun getCachedUrl(hash: String, quality: String): KugouResolvedUrl? {
        val key = "$hash|$quality"
        synchronized(urlCacheLock) {
            val hit = urlCache[key] ?: return null
            if (System.currentTimeMillis() - hit.fetchedAtMs >= URL_CACHE_TTL_MS) {
                urlCache.remove(key)
                return null
            }
            return hit.resolved
        }
    }

    private fun isNegativeCached(hash: String, quality: String): Boolean {
        val key = "$hash|$quality"
        val failedAt = failedUrlCache[key] ?: return false
        if (System.currentTimeMillis() - failedAt >= NEGATIVE_CACHE_TTL_MS) {
            failedUrlCache.remove(key)
            return false
        }
        return true
    }

    private fun cacheUrl(hash: String, quality: String, resolved: KugouResolvedUrl) {
        if (resolved.url.isBlank() || resolved.isPreview) return
        val key = "$hash|$quality"
        failedUrlCache.remove(key)
        synchronized(urlCacheLock) { urlCache[key] = CachedUrl(resolved, System.currentTimeMillis()) }
    }

    private fun removeUrlCacheForHash(hash: String) {
        val prefix = "$hash|"
        synchronized(urlCacheLock) {
            urlCache.keys.filter { it.startsWith(prefix) }.forEach { urlCache.remove(it) }
        }
        failedUrlCache.keys.filter { it.startsWith(prefix) }.forEach { failedUrlCache.remove(it) }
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
            if (entry != null && !currentTrackRetried) {
                removeUrlCacheForHash(extractTrackHash(entry.track))
                currentTrackRetried = true
                loadCurrentTrack(startAtPositionMs = positionMs, autoPlay = true, isRetry = true)
                return@Runnable
            }
            isPlaying = false
            playWhenReady = false
            setStatsPlaying(false)
            scrobbler.onPlayingChanged(false)
            phase = "recoverable-error"
            lastErrorCode = "network-failure"
            lastError = "播放加载超时"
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
            android.util.Log.w("KugouPlayer", "playhead stalled at ${currentPos}ms; disabling offload & forcing seek flush recovery")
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
        val currentRes = currentResolved
        val nextBackup = currentRes?.backupUrls?.firstOrNull { it !in triedBackupUrls }
        if (currentRes != null && nextBackup != null) {
            triedBackupUrls += nextBackup
            currentResolved = currentRes.copy(url = nextBackup)
            android.util.Log.w("KugouPlayer", "playhead stalled again; failing over to backup CDN")
            val item = MediaItem.Builder()
                .setUri(Uri.parse(nextBackup))
                .setMediaId(extractTrackHash(entry.track))
                .setTag(entry.id)
                .build()
            player.setMediaItem(item, currentPos)
            player.prepare()
            player.playWhenReady = true
            schedulePrepareTimeout(loadEpoch)
            schedulePlayheadStallWatch(currentPos)
        } else if (!currentTrackRetried) {
            currentTrackRetried = true
            removeUrlCacheForHash(extractTrackHash(entry.track))
            android.util.Log.w("KugouPlayer", "playhead stalled again; reloading track")
            loadCurrentTrack(startAtPositionMs = currentPos, autoPlay = true, isRetry = true)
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
        preQueuedResolved = null
        mainHandler.removeCallbacks(preQueueTask)
        if (player != null) {
            val keepEnd = (player.currentMediaItemIndex + 1).coerceIn(0, player.mediaItemCount)
            if (player.mediaItemCount > keepEnd) {
                player.removeMediaItems(keepEnd, player.mediaItemCount)
            }
        }
        if (isPlaying) schedulePreResolveIfNeeded()
    }

    private fun preQueueIntoExoPlayer(entryId: String, hash: String, resolved: KugouResolvedUrl) {
        val player = exoPlayer ?: return
        if (!active || !isPlaying || repeatMode == "one") return
        val expectedNextId = entries.getOrNull(peekNextIndexForPreResolve())?.id ?: return
        if (expectedNextId != entryId) return
        val keepEnd = (player.currentMediaItemIndex + 1).coerceIn(0, player.mediaItemCount)
        if (player.mediaItemCount > keepEnd) {
            player.removeMediaItems(keepEnd, player.mediaItemCount)
        }
        val item = MediaItem.Builder()
            .setMediaId(hash)
            .setTag(entryId)
            .setUri(Uri.parse(resolved.url))
            .build()
        preQueuedEntryId = entryId
        preQueuedResolved = resolved
        player.addMediaItem(item)
    }

    private fun triggerPreQueueNextTrack() {
        if (!active || !isPlaying || repeatMode == "one" || preQueuedEntryId != null) return
        val nextIdx = peekNextIndexForPreResolve()
        val nextEntry = entries.getOrNull(nextIdx) ?: return
        val hash = extractTrackHash(nextEntry.track)
        if (hash.isBlank()) return
        val cached = getCachedUrl(hash, client.preferredQuality)
        if (cached != null && cached.url.isNotBlank()) {
            preQueueIntoExoPlayer(nextEntry.id, hash, cached)
        } else {
            triggerPreResolveNextTrack()
        }
    }

    private fun triggerPreResolveNextTrack() {
        if (!active || !isPlaying || repeatMode == "one") return
        val nextIdx = peekNextIndexForPreResolve()
        val nextEntry = entries.getOrNull(nextIdx) ?: return
        val provider = nextEntry.track.optJSONObject("provider") ?: JSONObject()
        val hash = extractTrackHash(nextEntry.track)
        if (hash.isBlank()) return
        val requestedQuality = client.preferredQuality
        if (getCachedUrl(hash, requestedQuality) != null) {
            schedulePreQueueNearEnd()
            return
        }
        val albumId = provider.optString("albumId").toLongOrNull() ?: 0L
        val albumAudioId = provider.optLong("albumAudioId", provider.optLong("numericId", 0L))
        if (isNegativeCached(hash, requestedQuality)) return
        preResolveJob?.cancel()
        val capturedEpoch = loadEpoch
        preResolveJob = scope.launch {
            val resolved = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
                runCatching {
                    withContext(Dispatchers.IO) {
                        client.resolveSongUrl(hash, albumId, albumAudioId, requestedQuality)
                    }
                }.getOrNull()
            }
            if (capturedEpoch != loadEpoch || !active) return@launch
            if (resolved != null && resolved.url.isNotBlank()) {
                cacheUrl(hash, requestedQuality, resolved)
                android.util.Log.i("KugouPlayer", "pre-resolved & pre-queuing next hash=$hash q=${resolved.resolvedQuality} backups=${resolved.backupUrls.size}")
                schedulePreQueueNearEnd()
            } else {
                failedUrlCache["$hash|$requestedQuality"] = System.currentTimeMillis()
            }
        }
    }

    private fun loadCurrentTrack(
        startAtPositionMs: Long,
        autoPlay: Boolean,
        qualityOverride: String? = null,
        isRetry: Boolean = false,
        fromAutoAdvance: Boolean = false,
    ) {
        val entry = entries.getOrNull(currentIndex) ?: return
        val track = entry.track
        val provider = track.optJSONObject("provider") ?: JSONObject()
        val hash = extractTrackHash(track)
        val albumId = provider.optString("albumId").toLongOrNull() ?: 0L
        val albumAudioId = provider.optLong("albumAudioId", provider.optLong("numericId", 0L))
        val mixSongId = extractMixSongId(track)
        val requestedQuality = qualityOverride ?: overrideQuality ?: client.preferredQuality
        val epoch = ++loadEpoch
        if (!isRetry) currentTrackRetried = false
        if (!fromAutoAdvance && !isRetry) consecutiveAutoSkipFailures = 0
        resolveJob?.cancel()
        cancelPlayheadStallWatch()
        cancelPreResolve()
        clearPrepareTimeout()
        preQueuedEntryId = null
        preQueuedResolved = null
        mainHandler.removeCallbacks(progressTick)
        mainHandler.removeCallbacks(bgCalibrationTick)

        phase = "loading"
        isPlaying = false
        playWhenReady = autoPlay
        lastError = null
        lastErrorCode = ""
        currentResolved = null
        triedBackupUrls.clear()
        durationMs = track.optLong("durationMs", 0L)
        recordPositionMs(startAtPositionMs)
        pendingRestoreSeekMs = 0L
        persistPlaybackState(positionMs)
        if (!isRetry) {
            flushStatsSession(completed = false)
            runOnMainSync {
                if (epoch != loadEpoch || !active) return@runOnMainSync
                exoPlayer?.pause()
            }
        }
        emitSnapshot()

        val cached = if (!isRetry) getCachedUrl(hash, requestedQuality) else null
        if (cached != null) {
            currentResolved = cached
            if (!isRetry) {
                startStatsSession(entry.track, cached.resolvedQuality)
                scrobbler.onTrackStart("${entry.id}:$epoch", mixSongId, durationMs)
            }
            runOnMainSync {
                if (epoch != loadEpoch || !active) return@runOnMainSync
                cancelIdleRelease()
                val player = ensurePlayer()
                val item = MediaItem.Builder()
                    .setUri(Uri.parse(cached.url))
                    .setMediaId(hash)
                    .setTag(entry.id)
                    .build()
                player.setMediaItem(item, startAtPositionMs.coerceAtLeast(0L))
                player.prepare()
                player.playWhenReady = autoPlay
                schedulePrepareTimeout(epoch)
                emitSnapshot()
            }
            return
        }

        resolveJob = scope.launch {
            val resolved = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
                runCatching {
                    withContext(Dispatchers.IO) {
                        client.resolveSongUrl(hash, albumId, albumAudioId, requestedQuality)
                    }
                }.onFailure { err ->
                    android.util.Log.w("KugouPlayer", "resolveSongUrl failed hash=$hash q=$requestedQuality: ${err.message}")
                }.getOrNull()
            }
            if (epoch != loadEpoch || !active) return@launch
            if (resolved == null || resolved.url.isBlank()) {
                failedUrlCache["$hash|$requestedQuality"] = System.currentTimeMillis()
                val canAutoSkip = fromAutoAdvance &&
                    client.session.hasLoginSession() &&
                    consecutiveAutoSkipFailures < MAX_CONSECUTIVE_AUTO_SKIPS
                if (canAutoSkip) {
                    val nextIdx = pickNextIndex(forceAdvance = false)
                    if (nextIdx >= 0 && nextIdx != currentIndex) {
                        consecutiveAutoSkipFailures++
                        currentIndex = nextIdx
                        overrideQuality = null
                        loadCurrentTrack(0L, autoPlay = true, fromAutoAdvance = true)
                        return@launch
                    }
                }
                flushStatsSession(completed = false)
                scrobbler.onStop()
                phase = "recoverable-error"
                playWhenReady = false
                lastErrorCode = "media-url-unavailable"
                lastError = "无法获取播放地址"
                emitSnapshot()
                return@launch
            }
            cancelIdleRelease()
            cacheUrl(hash, requestedQuality, resolved)
            currentResolved = resolved
            if (!isRetry) {
                startStatsSession(entry.track, resolved.resolvedQuality)
                scrobbler.onTrackStart("${entry.id}:$epoch", mixSongId, durationMs)
            }
            val player = ensurePlayer()
            val item = MediaItem.Builder()
                .setUri(Uri.parse(resolved.url))
                .setMediaId(hash)
                .setTag(entry.id)
                .build()
            player.setMediaItem(item, startAtPositionMs.coerceAtLeast(0L))
            player.prepare()
            player.playWhenReady = autoPlay
            schedulePrepareTimeout(epoch)
            emitSnapshot()
        }
    }

    fun play(): JSONObject {
        if (!active || entries.isEmpty()) return snapshot()
        playWhenReady = true
        runOnMainSync {
            val player = exoPlayer
            if (player != null && player.mediaItemCount > 0 && phase !in setOf("fatal-error", "recoverable-error", "ended")) {
                cancelIdleRelease()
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
                schedulePlayheadStallWatch(pos)
                emitSnapshot()
            } else if (currentIndex in entries.indices) {
                cancelIdleRelease()
                val recovering = phase in setOf("fatal-error", "recoverable-error")
                if (recovering) {
                    entries.getOrNull(currentIndex)?.let { removeUrlCacheForHash(extractTrackHash(it.track)) }
                }
                val seekTo = pendingRestoreSeekMs.takeIf { it > 0L } ?: positionMs
                pendingRestoreSeekMs = 0L
                loadCurrentTrack(seekTo, autoPlay = true)
            }
        }
        return snapshot()
    }

    fun pause(): JSONObject {
        playWhenReady = false
        isPlaying = false
        if (phase == "playing" || phase == "buffering") phase = "paused"
        runOnMainSync {
            val pos = exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: positionMs
            recordPositionMs(pos)
            exoPlayer?.let { p ->
                p.playWhenReady = false
                p.pause()
            }
            mainHandler.removeCallbacks(progressTick)
            mainHandler.removeCallbacks(bgCalibrationTick)
            cancelPlayheadStallWatch()
            cancelPreResolve()
            clearPrepareTimeout()
            scheduleIdleRelease()
            setStatsPlaying(false)
            scrobbler.onPlayingChanged(false)
            persistPlaybackState(pos)
            emitSnapshot()
        }
        return snapshot()
    }

    fun toggle(): JSONObject {
        val playing = isPlaying || (playWhenReady && phase in setOf("loading", "buffering"))
        return if (playing) pause() else play()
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
        preQueuedResolved = null
        loadEpoch++
        flushStatsSession(completed = false)
        scrobbler.onStop()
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
        preQueuedResolved = null
        loadEpoch++
        flushStatsSession(completed = false)
        scrobbler.onStop()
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

    fun next(): JSONObject {
        if (entries.isEmpty()) return snapshot()
        val nextIdx = pickNextIndex(forceAdvance = true)
        if (nextIdx >= 0) {
            currentIndex = nextIdx
            overrideQuality = null
            loadCurrentTrack(0L, autoPlay = true)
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
        loadCurrentTrack(0L, autoPlay = true)
        return snapshot()
    }

    fun seek(targetMs: Long): JSONObject {
        val target = targetMs.coerceAtLeast(0L)
        recordPositionMs(target)
        pendingRestoreSeekMs = target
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

    fun playEntry(entryId: String): JSONObject {
        val idx = entries.indexOfFirst { it.id == entryId }
        if (idx >= 0) {
            currentIndex = idx
            overrideQuality = null
            loadCurrentTrack(0L, autoPlay = true)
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
            loadCurrentTrack(0L, autoPlay = true)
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
                loadCurrentTrack(0L, autoPlay = true)
            }
            else -> {
                persistPlaybackState()
                mainHandler.post { invalidatePreQueuedNextItem() }
            }
        }
        return emitAndReturnSnapshot()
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
            val track = tracks.optJSONObject(i) ?: continue
            val entry = Entry(UUID.randomUUID().toString(), track)
            entries.add(entry)
            addedIds.add(entry.id)
        }
        if (orderMode == "shuffle" && addedIds.isNotEmpty()) {
            shuffleOrder.appendShuffled(addedIds, currentEntryId())
        }
        markQueueDirty()
        persistPlaybackState()
        mainHandler.post { invalidatePreQueuedNextItem() }
        return emitAndReturnSnapshot()
    }

    private fun syncExoRepeatMode() {
        runOnMainSync {
            exoPlayer?.repeatMode = if (repeatMode == "one") Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        }
    }

    fun setRepeat(mode: String): JSONObject {
        repeatMode = mode.takeIf { it in setOf("off", "one", "all") } ?: "off"
        if (repeatMode == "all" || repeatMode == "one") setOrderModeInternal("sequential")
        syncExoRepeatMode()
        persistMode()
        mainHandler.post { invalidatePreQueuedNextItem() }
        return emitAndReturnSnapshot()
    }

    fun setShuffle(enabled: Boolean): JSONObject {
        setOrderModeInternal(if (enabled) "shuffle" else "sequential")
        if (enabled) repeatMode = "off"
        syncExoRepeatMode()
        persistMode()
        mainHandler.post { invalidatePreQueuedNextItem() }
        return emitAndReturnSnapshot()
    }

    fun setPrimaryMode(mode: String): JSONObject {
        when (mode) {
            "repeat-one" -> {
                repeatMode = "one"
                setOrderModeInternal("sequential")
            }
            "repeat-all" -> {
                repeatMode = "all"
                setOrderModeInternal("sequential")
            }
            "shuffle" -> {
                repeatMode = "off"
                setOrderModeInternal("shuffle")
            }
            else -> {
                repeatMode = "off"
                setOrderModeInternal("sequential")
            }
        }
        syncExoRepeatMode()
        persistMode()
        mainHandler.post { invalidatePreQueuedNextItem() }
        return emitAndReturnSnapshot()
    }

    fun setVolume(value: Float): JSONObject {
        volume = value.coerceIn(0f, 1f)
        runOnMainSync { exoPlayer?.volume = volume }
        return emitAndReturnSnapshot()
    }

    fun setCurrentQuality(quality: String): JSONObject {
        overrideQuality = quality
        if (active && currentIndex in entries.indices) {
            val pos = currentPositionOrNull() ?: positionMs
            val autoPlay = playWhenReady
            loadCurrentTrack(pos, autoPlay, qualityOverride = quality)
        }
        return snapshot()
    }

    private fun pickNextIndex(forceAdvance: Boolean): Int {
        if (entries.isEmpty()) return -1
        if (orderMode == "shuffle") {
            if (entries.size == 1) return 0
            shuffleOrder.syncWith(entries.map { it.id }, currentEntryId())
            val nextId = shuffleOrder.nextAfter(currentEntryId(), allowWrap = true)
                ?: return -1
            markQueueDirty()
            return entries.indexOfFirst { it.id == nextId }
        }
        return when {
            currentIndex + 1 < entries.size -> currentIndex + 1
            else -> 0
        }
    }

    private fun advanceAfterEnd() {
        if (repeatMode == "one") {
            loadCurrentTrack(0L, autoPlay = true)
            return
        }
        val nextIdx = pickNextIndex(forceAdvance = false)
        if (nextIdx >= 0) {
            currentIndex = nextIdx
            overrideQuality = null
            playWhenReady = true
            loadCurrentTrack(0L, autoPlay = true, fromAutoAdvance = true)
        } else {
            phase = "ended"
            playWhenReady = false
            scheduleIdleRelease()
            emitSnapshot()
        }
    }

    fun snapshot(): JSONObject {
        val qVer: Long
        val queueJson: JSONArray
        val entriesJson: JSONArray
        val upcomingJson: JSONArray
        val resolvedIndex: Int
        val activeEntryId: String?
        val mode: String
        synchronized(queueCacheLock) {
            qVer = queueVersion.get()
            mode = orderMode
            activeEntryId = currentEntryId()
            val displayIndex = if (activeEntryId != null && mode == "shuffle") {
                shuffleOrder.ids().indexOf(activeEntryId)
            } else {
                currentIndex
            }
            if (cachedQueueVer == qVer && cachedQueueIndex == displayIndex && cachedOrderMode == mode) {
                queueJson = cachedQueueJson
                entriesJson = cachedEntriesJson
                upcomingJson = cachedUpcomingJson
                resolvedIndex = displayIndex
            } else {
                val ordered = orderedEntries()
                resolvedIndex = activeEntryId?.let { id -> ordered.indexOfFirst { it.id == id } } ?: -1
                queueJson = JSONArray()
                entriesJson = JSONArray()
                ordered.forEach { entry ->
                    queueJson.put(entry.track)
                    entriesJson.put(JSONObject().put("id", entry.id))
                }
                upcomingJson = JSONArray()
                if (resolvedIndex >= 0) {
                    for (i in (resolvedIndex + 1) until ordered.size) upcomingJson.put(ordered[i].id)
                }
                cachedQueueJson = queueJson
                cachedEntriesJson = entriesJson
                cachedUpcomingJson = upcomingJson
                cachedQueueVer = qVer
                cachedQueueIndex = resolvedIndex
                cachedOrderMode = mode
            }
        }
        val resolved = currentResolved
        val sourceSelection = JSONObject()
            .put("requestedQuality", resolved?.requestedQuality ?: overrideQuality ?: client.preferredQuality)
            .put("resolvedQuality", resolved?.resolvedQuality.orEmpty())
            .put("preview", resolved?.isPreview == true)
        val errorObj = if (phase.endsWith("error") && (lastErrorCode.isNotBlank() || !lastError.isNullOrBlank())) {
            JSONObject()
                .put("code", lastErrorCode.ifBlank { "streaming-failure" })
                .put("message", lastError.orEmpty())
                .put("retryable", true)
        } else JSONObject.NULL

        return JSONObject()
            .put("engine", "kugou")
            .put("engineGeneration", activeGeneration)
            .put("queueVersion", qVer)
            .put("snapshotRevision", revision.incrementAndGet())
            .put("sampledAtMs", System.currentTimeMillis())
            .put("queue", queueJson)
            .put("queueEntries", entriesJson)
            .put("upcomingQueueEntryIds", upcomingJson)
            .put("currentIndex", if (activeEntryId != null && resolvedIndex >= 0) resolvedIndex else JSONObject.NULL)
            .put("currentQueueEntryId", activeEntryId ?: JSONObject.NULL)
            .put("positionMs", currentPositionOrNull() ?: positionMs)
            .put("playbackDurationMs", if (durationMs > 0L) durationMs else JSONObject.NULL)
            .put("isPlaying", isPlaying)
            .put("playWhenReady", playWhenReady)
            .put("playbackState", phase)
            .put("repeat", repeatMode)
            .put("shuffle", orderMode == "shuffle")
            .put("playbackOrder", orderMode)
            .put("primaryPlaybackMode", PlaybackPersistence.deriveMode(orderMode, repeatMode))
            .put("volume", volume.toDouble())
            .put("isMuted", false)
            .put("sourceSelection", sourceSelection)
            .put("playbackError", errorObj)
    }

    private fun emitSnapshot() {
        CoreManager.emitExternalEvent("player://snapshot", snapshot().toString())
    }

    private fun emitAndReturnSnapshot(): JSONObject {
        val snap = snapshot()
        CoreManager.emitExternalEvent("player://snapshot", snap.toString())
        return snap
    }

    companion object {
        private const val POWER_SAVING_PROGRESS_MS = 2_000L
        private const val FIRST_BEAT_CALIBRATION_MS = 250L
        private const val BG_INITIAL_CALIBRATION_DELAY_MS = 1_500L
        private const val BG_CALIBRATION_INTERVAL_MS = 20_000L
        private const val IDLE_RELEASE_MS = 2 * 60_000L
        private const val PREPARE_TIMEOUT_MS = 15_000L
        private const val RESOLVE_TIMEOUT_MS = 12_000L
        private const val PRE_RESOLVE_DELAY_MS = 5_000L
        private const val PRE_QUEUE_LEAD_MS = 15_000L
        private const val URL_CACHE_TTL_MS = 25 * 60_000L
        private const val URL_CACHE_MAX_ENTRIES = 32
        private const val NEGATIVE_CACHE_TTL_MS = 2 * 60_000L
        private const val MAX_CONSECUTIVE_AUTO_SKIPS = 3
        private const val STALL_WATCH_DELAY_MS = 2_500L
    }
}
