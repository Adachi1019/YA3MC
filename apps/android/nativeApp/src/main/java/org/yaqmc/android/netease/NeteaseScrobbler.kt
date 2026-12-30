package org.yaqmc.android.netease

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Tracks real NetEase playback duration per play session and uploads listening records
 * via Folia-Android's two-step clientlog `/api/feedback/weblog` (`startplay` + `play`).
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
        toFlush?.let(::dispatch)
    }

    fun onPlayingChanged(isPlaying: Boolean) {
        val now = clockMs()
        synchronized(lock) {
            val current = active ?: return
            if (isPlaying) {
                if (current.playingSinceMs == null) current.playingSinceMs = now
            } else {
                flushTimerLocked(current, now)
            }
        }
    }

    fun onTrackEnded() {
        val toFlush = synchronized(lock) {
            val current = active ?: return@synchronized null
            finalizePlayLocked(current, ended = true)
        }
        toFlush?.let(::dispatch)
    }

    fun onStop() {
        val toFlush = synchronized(lock) {
            val current = active
            active = null
            current?.let { finalizePlayLocked(it, ended = false) }
        }
        toFlush?.let(::dispatch)
    }

    private data class ReportRequest(
        val songId: Long,
        val playedSeconds: Long,
        val totalSeconds: Long?,
        val sourceId: String?,
        val source: String,
    )

    private fun finalizePlayLocked(play: ActivePlay, ended: Boolean): ReportRequest? {
        flushTimerLocked(play, clockMs())
        if (play.reported) return null
        val playedSec = play.accumulatedPlayingMs / 1000L
        val totalSec = play.durationSeconds
        val effectiveSec = when {
            ended && totalSec != null && totalSec > 0L -> maxOf(playedSec, totalSec)
            totalSec != null && totalSec > 0L -> minOf(playedSec, totalSec)
            else -> playedSec
        }
        val threshold = when {
            totalSec != null && totalSec in 1L..60L -> maxOf(5L, totalSec / 2L)
            else -> MIN_SCROBBLE_SECONDS
        }
        if (!ended && effectiveSec < threshold) return null
        if (effectiveSec < 5L) return null
        play.reported = true
        return ReportRequest(
            songId = play.songId,
            playedSeconds = effectiveSec,
            totalSeconds = totalSec,
            sourceId = play.sourceId,
            source = play.source,
        )
    }

    private fun flushTimerLocked(play: ActivePlay, now: Long) {
        val started = play.playingSinceMs ?: return
        val delta = (now - started).coerceAtLeast(0L)
        play.accumulatedPlayingMs += delta
        play.playingSinceMs = null
    }

    private fun dispatch(req: ReportRequest) {
        if (!isEnabled()) return
        if (!client.session.hasMusicU()) return
        scope.launch {
            client.reportListeningRecord(
                songId = req.songId,
                playedSeconds = req.playedSeconds,
                totalSeconds = req.totalSeconds,
                sourceId = req.sourceId,
                source = req.source,
            )
        }
    }

    companion object {
        const val MIN_SCROBBLE_SECONDS = 30L
    }
}
