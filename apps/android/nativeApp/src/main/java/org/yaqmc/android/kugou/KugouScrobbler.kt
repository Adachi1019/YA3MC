package org.yaqmc.android.kugou

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Tracks real KuGou playback duration (ignoring pauses) and dispatches all official
 * Concept Edition play reports when enabled:
 * 1. CSCC real play events (`http://d.kugou.com/v2/post`, `start` + `end` with real duration)
 *    matching `md3Music/listen_report.rs` / `MakcRe/KuGouMusicApi/user_listen_report.js`
 * 2. Cloud play history (`/playhistory/youth/v1/upload_songs`, fallback `/playhistory/v1/upload_songs`)
 * 3. Concept Edition daily VIP listen task (`/youth/v2/report/listen_song`, cached per day on 130012)
 * 4. Listening duration & user grade sync (`http://userinfo.user.kugou.com/v2/get_grade_info`)
 *    matching `md3Music/user.rs` & `listening_grade_service.dart`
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
        var historyUploaded: Boolean = false,
        var reportedGradeSec: Long = 0L,
        var reported: Boolean = false,
    )

    private data class PauseCheckpoint(
        val mixSongId: Long,
        val uploadHistory: Boolean,
        val gradeDeltaSec: Long,
    )

    private data class EndReport(
        val mixSongId: Long,
        val playedMs: Long,
        val completed: Boolean,
        val uploadHistory: Boolean,
        val gradeDeltaSec: Long,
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
        var checkpoint: PauseCheckpoint? = null
        synchronized(lock) {
            val current = active ?: return
            if (isPlaying) {
                if (current.playingSinceMs == null) current.playingSinceMs = now
                if (!current.startSent) {
                    current.startSent = true
                    startMixId = current.mixSongId
                }
            } else {
                flushTimerLocked(current, now)
                // Checkpoint history & incremental grade seconds on pause so killing the app while
                // paused never loses listening time, while keeping the session open so resuming
                // and finishing the song still sends CSCC end("完整播放") and remaining duration.
                if (!current.reported) {
                    val playedSec = current.accumulatedPlayingMs / 1000L
                    val threshold = thresholdSeconds(current.durationSeconds)
                    val needHistory = !current.historyUploaded && playedSec >= threshold
                    val gradeDelta = (playedSec - current.reportedGradeSec).coerceAtLeast(0L)
                    val needGrade = gradeDelta >= threshold
                    if (needHistory || needGrade) {
                        if (needHistory) current.historyUploaded = true
                        if (needGrade) current.reportedGradeSec = playedSec
                        checkpoint = PauseCheckpoint(
                            mixSongId = current.mixSongId,
                            uploadHistory = needHistory,
                            gradeDeltaSec = if (needGrade) gradeDelta else 0L,
                        )
                    }
                }
            }
        }
        startMixId?.let(::dispatchStart)
        checkpoint?.let(::dispatchPauseCheckpoint)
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

    private fun thresholdSeconds(totalSec: Long?): Long = when {
        totalSec != null && totalSec in 1L..60L -> maxOf(5L, totalSec / 2L)
        else -> MIN_SCROBBLE_SECONDS
    }

    private fun finalizePlayLocked(play: ActivePlay, ended: Boolean): EndReport? {
        flushTimerLocked(play, clockMs())
        if (play.reported) return null
        val playedMs = play.accumulatedPlayingMs
        val playedSec = playedMs / 1000L
        val totalSec = play.durationSeconds
        val threshold = thresholdSeconds(totalSec)
        if (!ended && playedSec < threshold) return null
        if (playedSec < 5L) return null
        play.reported = true
        val needHistory = !play.historyUploaded
        play.historyUploaded = true
        val gradeDelta = (playedSec - play.reportedGradeSec).coerceAtLeast(0L)
        play.reportedGradeSec = maxOf(play.reportedGradeSec, playedSec)
        return EndReport(
            mixSongId = play.mixSongId,
            playedMs = playedMs,
            completed = ended || (totalSec != null && playedSec >= totalSec * 4 / 5),
            uploadHistory = needHistory,
            gradeDeltaSec = gradeDelta,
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

    private fun dispatchPauseCheckpoint(cp: PauseCheckpoint) {
        if (!isEnabled() || !client.session.hasLoginSession()) return
        scope.launch {
            val histOk = if (cp.uploadHistory) client.uploadPlayHistory(mixsongid = cp.mixSongId) else false
            val listenOk = if (cp.uploadHistory) client.reportYouthListenSong(mixsongid = cp.mixSongId) else false
            val gradeOk = if (cp.gradeDeltaSec > 0L) client.reportGradeDuration(cp.gradeDeltaSec) else false
            if (histOk || gradeOk) {
                client.lastScrobbleStatus = "reported"
                client.lastScrobbleError = ""
            }
            android.util.Log.i(
                "KugouScrobbler",
                "pause checkpoint mxid=${cp.mixSongId} histOk=$histOk listenOk=$listenOk gradeDelta=${cp.gradeDeltaSec}s gradeOk=$gradeOk",
            )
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
            var csccOk = client.reportCsccEnd(report.mixSongId, report.playedMs, report.completed)
            if (!csccOk) {
                delay(RETRY_BACKOFF_MS)
                csccOk = client.reportCsccEnd(report.mixSongId, report.playedMs, report.completed)
            }
            var histOk = !report.uploadHistory
            if (report.uploadHistory) {
                histOk = client.uploadPlayHistory(mixsongid = report.mixSongId)
                if (!histOk) {
                    delay(RETRY_BACKOFF_MS)
                    histOk = client.uploadPlayHistory(mixsongid = report.mixSongId)
                }
            }
            val listenOk = client.reportYouthListenSong(mixsongid = report.mixSongId)
            val gradeOk = if (report.gradeDeltaSec > 0L) client.reportGradeDuration(report.gradeDeltaSec) else false
            if (csccOk || histOk || gradeOk) {
                client.lastScrobbleStatus = "reported"
                client.lastScrobbleError = ""
            }
            android.util.Log.i(
                "KugouScrobbler",
                "reported mxid=${report.mixSongId} durMs=${report.playedMs} completed=${report.completed} csccOk=$csccOk historyOk=$histOk listenOk=$listenOk gradeDelta=${report.gradeDeltaSec}s gradeOk=$gradeOk status=${client.lastScrobbleStatus}",
            )
        }
    }

    companion object {
        const val MIN_SCROBBLE_SECONDS = 30L
        private const val RETRY_BACKOFF_MS = 1_500L
    }
}
