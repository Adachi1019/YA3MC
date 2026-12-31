package org.yaqmc.android.netease

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Tracks real NetEase playback duration per play session and uploads listening records
 * via two-phase clientlog `/api/feedback/weblog`:
 * - `startplay` dispatched when audio actually starts playing
 * - `play` dispatched on track end/switch/stop with real elapsed duration & `playend`/`ui` end type
 */
internal class NeteaseScrobbler(
    private val client: NeteaseClient,
    private val isEnabled: () -> Boolean,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private data class ActivePlay(
        val sessionToken: String,
        val songId: Long,
        val durationSeconds: Long?,
        val sourceId: String?,
        val source: String,
        var accumulatedPlayingMs: Long = 0L,
        var playingSinceMs: Long? = null,
        var startSent: Boolean = false,
        var reported: Boolean = false,
    )

    private val lock = Any()
    private var active: ActivePlay? = null

    fun onTrackStart(
        sessionToken: String,
        songId: String,
        durationMs: Long,
        sourceId: String? = null,
        source: String = "list",
    ) {
        val numericId = songId.toLongOrNull() ?: return
        if (numericId <= 0L) return
        val toFlush = synchronized(lock) {
            val prev = active
            active = ActivePlay(
                sessionToken = sessionToken,
                songId = numericId,
                durationSeconds = (durationMs / 1000L).takeIf { it > 0L },
                sourceId = sourceId?.takeIf(String::isNotBlank),
                source = source.ifBlank { "list" },
            )
            prev?.let { finalizePlayLocked(it, ended = false) }
        }
        toFlush?.let(::dispatchEnd)
    }

    fun onPlayingChanged(isPlaying: Boolean) {
        val now = clockMs()
        var startReq: StartRequest? = null
        synchronized(lock) {
            val current = active ?: return
            if (isPlaying) {
                if (current.playingSinceMs == null) current.playingSinceMs = now
                if (!current.startSent) {
                    current.startSent = true
                    startReq = StartRequest(current.songId, current.sourceId)
                }
            } else {
                flushTimerLocked(current, now)
            }
        }
        startReq?.let(::dispatchStart)
    }

    fun onTrackEnded() {
        val toFlush = synchronized(lock) {
            val current = active ?: return@synchronized null
            finalizePlayLocked(current, ended = true)
        }
        toFlush?.let(::dispatchEnd)
    }

    fun onStop() {
        val toFlush = synchronized(lock) {
            val current = active
            active = null
            current?.let { finalizePlayLocked(it, ended = false) }
        }
        toFlush?.let(::dispatchEnd)
    }

    private data class StartRequest(
        val songId: Long,
        val sourceId: String?,
    )

    private data class ReportRequest(
        val songId: Long,
        val playedSeconds: Long,
        val totalSeconds: Long?,
        val sourceId: String?,
        val source: String,
        val completed: Boolean,
        val startAlreadySent: Boolean,
    )

    private fun finalizePlayLocked(play: ActivePlay, ended: Boolean): ReportRequest? {
        flushTimerLocked(play, clockMs())
        if (play.reported) return null
        val playedSec = play.accumulatedPlayingMs / 1000L
        val totalSec = play.durationSeconds
        val threshold = when {
            totalSec != null && totalSec in 1L..60L -> maxOf(5L, totalSec / 2L)
            else -> MIN_SCROBBLE_SECONDS
        }
        if (!ended && playedSec < threshold) return null
        if (playedSec < 5L) return null
        val effectiveSec = when {
            ended && totalSec != null && totalSec > 0L && playedSec >= threshold -> maxOf(playedSec, totalSec)
            totalSec != null && totalSec > 0L -> minOf(playedSec, totalSec)
            else -> playedSec
        }
        val completed = ended || (totalSec != null && totalSec > 0L && playedSec >= totalSec * 4 / 5)
        play.reported = true
        return ReportRequest(
            songId = play.songId,
            playedSeconds = effectiveSec,
            totalSeconds = totalSec,
            sourceId = play.sourceId,
            source = play.source,
            completed = completed,
            startAlreadySent = play.startSent,
        )
    }

    private fun flushTimerLocked(play: ActivePlay, now: Long) {
        val started = play.playingSinceMs ?: return
        val delta = (now - started).coerceAtLeast(0L)
        play.accumulatedPlayingMs += delta
        play.playingSinceMs = null
    }

    private fun dispatchStart(req: StartRequest) {
        if (!isEnabled() || !client.session.hasMusicU()) return
        scope.launch {
            client.reportStartPlay(songId = req.songId, sourceId = req.sourceId)
        }
    }

    private fun dispatchEnd(req: ReportRequest) {
        if (!isEnabled() || !client.session.hasMusicU()) return
        scope.launch {
            var ok = client.reportListeningRecord(
                songId = req.songId,
                playedSeconds = req.playedSeconds,
                totalSeconds = req.totalSeconds,
                sourceId = req.sourceId,
                source = req.source,
                completed = req.completed,
                skipStartPlay = req.startAlreadySent,
            )
            if (!ok && client.lastScrobbleError.let { it.contains("HTTP 5") || it.contains("timeout", true) || it.contains("Unable to resolve", true) }) {
                delay(RETRY_BACKOFF_MS)
                client.reportListeningRecord(
                    songId = req.songId,
                    playedSeconds = req.playedSeconds,
                    totalSeconds = req.totalSeconds,
                    sourceId = req.sourceId,
                    source = req.source,
                    completed = req.completed,
                    skipStartPlay = req.startAlreadySent,
                )
            }
        }
    }

    companion object {
        const val MIN_SCROBBLE_SECONDS = 30L
        private const val RETRY_BACKOFF_MS = 1_500L
    }
}
