package org.yaqmc.android.kugou

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Tracks real KuGou playback duration (ignoring pauses) and dispatches all official
 * Concept Edition play reports when enabled:
 * 1. CSCC real play events (`http://d.kugou.com/v2/post`, `start` + `end` with real duration)
 *    matching `md3Music/listen_report.rs` / `MakcRe/KuGouMusicApi/user_listen_report.js`
 * 2. Cloud play history (`/playhistory/youth/v1/upload_songs`, fallback `/playhistory/v1/upload_songs`)
 * 3. Concept Edition daily VIP listen task (`/youth/v2/report/listen_song`, cached per day on 130012)
 */
internal class KugouScrobbler(
    private val client: KugouClient,
    private val isEnabled: () -> Boolean,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private data class ActivePlay(
        val sessionToken: String,
        val mixSongId: Long,
        val durationSeconds: Long?,
        var accumulatedPlayingMs: Long = 0L,
        var playingSinceMs: Long? = null,
        var startSent: Boolean = false,
        var reported: Boolean = false,
    )

    private data class EndReport(
        val mixSongId: Long,
        val playedMs: Long,
        val completed: Boolean,
    )

    private val lock = Any()
    private var active: ActivePlay? = null

    fun onTrackStart(sessionToken: String, mixSongId: Long, durationMs: Long) {
        if (mixSongId <= 0L) return
        val toFlush = synchronized(lock) {
            val prev = active
            active = ActivePlay(
                sessionToken = sessionToken,
                mixSongId = mixSongId,
                durationSeconds = (durationMs / 1000L).takeIf { it > 0L },
            )
            prev?.let { finalizePlayLocked(it, ended = false) }
        }
        toFlush?.let(::dispatchEnd)
    }

    fun onPlayingChanged(isPlaying: Boolean) {
        val now = clockMs()
        var startMixId: Long? = null
        val toFlush = synchronized(lock) {
            val current = active ?: return
            if (isPlaying) {
                if (current.playingSinceMs == null) current.playingSinceMs = now
                if (!current.startSent) {
                    current.startSent = true
                    startMixId = current.mixSongId
                }
                null
            } else {
                flushTimerLocked(current, now)
                // Report immediately on pause once threshold is met so closing the app doesn't lose it.
                finalizePlayLocked(current, ended = false)
            }
        }
        startMixId?.let(::dispatchStart)
        toFlush?.let(::dispatchEnd)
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

    private fun finalizePlayLocked(play: ActivePlay, ended: Boolean): EndReport? {
        flushTimerLocked(play, clockMs())
        if (play.reported) return null
        val playedMs = play.accumulatedPlayingMs
        val playedSec = playedMs / 1000L
        val totalSec = play.durationSeconds
        val threshold = when {
            totalSec != null && totalSec in 1L..60L -> maxOf(5L, totalSec / 2L)
            else -> MIN_SCROBBLE_SECONDS
        }
        if (!ended && playedSec < threshold) return null
        if (playedSec < 5L) return null
        play.reported = true
        return EndReport(
            mixSongId = play.mixSongId,
            playedMs = playedMs,
            completed = ended || (totalSec != null && playedSec >= totalSec * 4 / 5),
        )
    }

    private fun flushTimerLocked(play: ActivePlay, now: Long) {
        val started = play.playingSinceMs ?: return
        if (now > started) play.accumulatedPlayingMs += (now - started)
        play.playingSinceMs = null
    }

    private fun dispatchStart(mixSongId: Long) {
        if (!isEnabled() || !client.session.hasLoginSession()) return
        scope.launch {
            val ok = client.reportCsccStart(mixSongId)
            android.util.Log.i("KugouScrobbler", "cscc start mxid=$mixSongId ok=$ok")
        }
    }

    private fun dispatchEnd(report: EndReport) {
        if (!isEnabled() || !client.session.hasLoginSession()) {
            android.util.Log.i(
                "KugouScrobbler",
                "skip dispatch mxid=${report.mixSongId} enabled=${isEnabled()} loggedIn=${client.session.hasLoginSession()}",
            )
            return
        }
        scope.launch {
            val csccOk = client.reportCsccEnd(report.mixSongId, report.playedMs, report.completed)
            val histOk = client.uploadPlayHistory(mixsongid = report.mixSongId)
            val listenOk = client.reportYouthListenSong(mixsongid = report.mixSongId)
            if (csccOk && !histOk) {
                client.lastScrobbleStatus = "reported"
                client.lastScrobbleError = ""
            }
            android.util.Log.i(
                "KugouScrobbler",
                "reported mxid=${report.mixSongId} durMs=${report.playedMs} completed=${report.completed} csccOk=$csccOk historyOk=$histOk listenOk=$listenOk status=${client.lastScrobbleStatus}",
            )
        }
    }

    companion object {
        const val MIN_SCROBBLE_SECONDS = 30L
    }
}
