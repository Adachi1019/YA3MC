package org.yaqmc.android.media

import org.json.JSONObject
import org.yaqmc.android.core.CoreManager

/**
 * Pure ownership/isolation helpers shared by [CorePlayer], [NativeViewModel], and [LyriconOutput]
 * so late snapshots or audio clocks from an inactive playback engine can never corrupt state.
 */
internal fun shouldAcceptEngineSnapshot(
    state: JSONObject,
    owner: CoreManager.EngineOwner,
): Boolean {
    val engine = when (state.optString("engine")) {
        "netease" -> CoreManager.PlaybackEngine.NETEASE
        "kugou" -> CoreManager.PlaybackEngine.KUGOU
        else -> CoreManager.PlaybackEngine.RUST
    }
    if (engine != owner.engine) return false
    if (engine != CoreManager.PlaybackEngine.RUST && state.has("engineGeneration")) {
        return state.optLong("engineGeneration", -1L) == owner.generation
    }
    return true
}

internal fun shouldReuseNeteasePlaylistCache(
    engine: String,
    ownerGeneration: Long,
    playlistEngine: String,
    playlistGeneration: Long,
    playlistNotEmpty: Boolean,
    queueVersion: Long,
    lastQueueVersion: Long,
    nextIndex: Int,
    lastIndex: Int,
    nextDuration: Long?,
    lastDuration: Long?,
): Boolean = (engine == "netease" || engine == "kugou") &&
    playlistEngine == engine &&
    playlistGeneration == ownerGeneration &&
    playlistNotEmpty &&
    queueVersion >= 0L &&
    queueVersion == lastQueueVersion &&
    nextIndex == lastIndex &&
    nextDuration == lastDuration

internal fun shouldAcceptSnapshotRevision(
    engine: String,
    generation: Long,
    revision: Long,
    lastEngine: String,
    lastGeneration: Long,
    lastRevision: Long,
): Boolean {
    if (revision < 0L) return true
    if (engine != lastEngine || generation != lastGeneration) return true
    return revision >= lastRevision
}

/**
 * Decides whether [CorePlayer] must call `invalidateState()` and broadcast a MediaSession Binder
 * update to all system controllers. Always returns true on any structural/state change; during
 * steady-state playback only invalidates when position drifted >= 1s from elapsed-time extrapolation.
 */
internal fun shouldInvalidateMediaSession(
    hasPublishedBefore: Boolean,
    structuralChanged: Boolean,
    isPlaying: Boolean,
    nextPositionMs: Long,
    lastPublishedPositionMs: Long,
    elapsedSincePublishMs: Long,
    driftThresholdMs: Long = 1_000L,
): Boolean {
    if (!hasPublishedBefore || structuralChanged) return true
    if (!isPlaying) return nextPositionMs != lastPublishedPositionMs
    val expected = lastPublishedPositionMs + elapsedSincePublishMs.coerceAtLeast(0L)
    return kotlin.math.abs(nextPositionMs - expected) >= driftThresholdMs
}

internal fun selectEnginePositionMs(
    playlistEngine: String,
    neteasePositionMs: Long?,
    rustPositionMs: Long?,
    fallbackPositionMs: Long,
): Long = if (playlistEngine == "netease" || playlistEngine == "kugou") {
    neteasePositionMs ?: fallbackPositionMs
} else {
    rustPositionMs ?: fallbackPositionMs
}

/**
 * Reorders a snapshot's queue into `[earlier..., current, upcoming...]` traversal order so
 * `MediaSession.queue[activeIndex + 1]` (used by HyperLyrics Dynamic Island next-track preview,
 * lockscreen, Bluetooth AVRCP, and Android Auto) matches the real shuffled next song on Rust Core.
 */
internal fun projectQueueOrder(
    totalCount: Int,
    entryIds: List<String>,
    currentIndex: Int,
    upcomingIds: List<String>,
): Pair<List<Int>, Int> {
    if (totalCount <= 0) return emptyList<Int>() to -1
    val sequential = (0 until totalCount).toList()
    if (entryIds.size != totalCount || upcomingIds.isEmpty()) {
        return sequential to currentIndex.takeIf { it in 0 until totalCount }.let { it ?: -1 }
    }
    val idToIndex = HashMap<String, Int>(totalCount * 2)
    for (i in 0 until totalCount) {
        val id = entryIds[i]
        if (id.isBlank() || idToIndex.put(id, i) != null) {
            return sequential to currentIndex.takeIf { it in 0 until totalCount }.let { it ?: -1 }
        }
    }
    val validCurrent = currentIndex.takeIf { it in 0 until totalCount }
    val seen = HashSet<Int>(totalCount * 2)
    validCurrent?.let { seen.add(it) }
    val upcomingIndices = ArrayList<Int>(upcomingIds.size)
    for (id in upcomingIds) {
        val idx = idToIndex[id] ?: continue
        if (seen.add(idx)) upcomingIndices.add(idx)
    }
    if (upcomingIndices.isEmpty()) {
        return sequential to (validCurrent ?: -1)
    }
    val earlierIndices = ArrayList<Int>(totalCount - seen.size)
    for (i in 0 until totalCount) {
        if (i !in seen) earlierIndices.add(i)
    }
    val ordered = ArrayList<Int>(totalCount)
    ordered.addAll(earlierIndices)
    if (validCurrent != null) ordered.add(validCurrent)
    ordered.addAll(upcomingIndices)
    val mappedCurrent = if (validCurrent != null) earlierIndices.size else -1
    return ordered to mappedCurrent
}

/**
 * Zero-JSONObject-allocation gate for native Rust Core events arriving in background.
 * Suppresses high-frequency 1 Hz `player.position` / `lyrics://projection` / redundant
 * `player://snapshot` fan-out so CorePlayer, LyriconOutput, and YaqmcHooks do not parse
 * 100-300 KB queue JSON payloads every second while the app is backgrounded.
 */
internal class BackgroundRustEventFilter {
    private data class SnapshotSig(
        val playbackState: String,
        val isPlaying: String,
        val playWhenReady: String,
        val currentEntryId: String,
        val currentIndex: String,
        val durationMs: String,
        val repeat: String,
        val shuffle: String,
        val volume: String,
        val isMuted: String,
        val error: String,
        val resolvedQuality: String,
        val upcomingHead: String,
        val entriesHead: String,
        val entriesTail: String,
    )

    private var lastSig: SnapshotSig? = null
    private var lastJsonLen: Int = 0
    private var lastPositionMs: Long = 0L
    private var lastAtElapsedMs: Long = 0L

    @Synchronized
    fun reset() {
        lastSig = null
        lastJsonLen = 0
        lastPositionMs = 0L
        lastAtElapsedMs = 0L
    }

    @Synchronized
    fun shouldDispatch(
        isForeground: Boolean,
        activeEngine: CoreManager.PlaybackEngine,
        channel: String,
        json: String,
        nowElapsedMs: Long,
    ): Boolean {
        if (isForeground) {
            if (lastSig != null) reset()
            return true
        }
        if (channel == "lyrics://projection") return false
        if (channel == "api://event") {
            val type = extractToken(json, "\"type\":")
            if (type == "\"player.position\"" || type == "\"lyrics.line\"" || type == "\"lyrics.word\"") {
                return false
            }
            return true
        }
        if (channel != "player://snapshot") return true
        if (activeEngine != CoreManager.PlaybackEngine.RUST) return false

        val sig = SnapshotSig(
            playbackState = extractToken(json, "\"playbackState\":"),
            isPlaying = extractToken(json, "\"isPlaying\":"),
            playWhenReady = extractToken(json, "\"playWhenReady\":"),
            currentEntryId = extractToken(json, "\"currentQueueEntryId\":"),
            currentIndex = extractToken(json, "\"currentIndex\":"),
            durationMs = extractToken(json, "\"playbackDurationMs\":"),
            repeat = extractToken(json, "\"repeat\":"),
            shuffle = extractToken(json, "\"shuffle\":"),
            volume = extractToken(json, "\"volume\":"),
            isMuted = extractToken(json, "\"isMuted\":"),
            error = extractToken(json, "\"playbackError\":"),
            resolvedQuality = extractToken(json, "\"resolvedQuality\":"),
            upcomingHead = extractArrayHead(json, "\"upcomingQueueEntryIds\":", 48),
            entriesHead = extractArrayHead(json, "\"queueEntries\":", 48),
            entriesTail = extractArrayTail(json, "\"queueEntries\":", 48),
        )
        val positionMs = extractToken(json, "\"positionMs\":").toLongOrNull() ?: 0L
        val prev = lastSig
        if (prev != null && prev == sig && kotlin.math.abs(json.length - lastJsonLen) <= 8) {
            val jumped = if (sig.isPlaying == "true") {
                val expected = lastPositionMs + (nowElapsedMs - lastAtElapsedMs).coerceAtLeast(0L)
                kotlin.math.abs(positionMs - expected) >= POSITION_JUMP_THRESHOLD_MS
            } else {
                positionMs != lastPositionMs
            }
            if (!jumped) return false
        }
        lastSig = sig
        lastJsonLen = json.length
        lastPositionMs = positionMs
        lastAtElapsedMs = nowElapsedMs
        return true
    }

    private fun extractToken(json: String, marker: String): String {
        val idx = json.indexOf(marker)
        if (idx < 0) return ""
        var start = idx + marker.length
        val n = json.length
        while (start < n && json[start] == ' ') start++
        if (start >= n) return ""
        return when (json[start]) {
            '"' -> {
                var end = start + 1
                while (end < n) {
                    val ch = json[end]
                    if (ch == '\\') {
                        end += 2
                        continue
                    }
                    if (ch == '"') {
                        end++
                        break
                    }
                    end++
                }
                json.substring(start, end.coerceAtMost(n))
            }
            '{' -> {
                val end = (start + 64).coerceAtMost(n)
                json.substring(start, end)
            }
            else -> {
                var end = start
                while (end < n && json[end] !in charArrayOf(',', '}', ']', ' ', '\n', '\r')) end++
                json.substring(start, end)
            }
        }
    }

    private fun extractArrayHead(json: String, marker: String, maxLen: Int): String {
        val idx = json.indexOf(marker)
        if (idx < 0) return ""
        val start = idx + marker.length
        val close = json.indexOf(']', start)
        val end = if (close >= 0) minOf(close + 1, start + maxLen) else (start + maxLen).coerceAtMost(json.length)
        return json.substring(start, end)
    }

    private fun extractArrayTail(json: String, marker: String, len: Int): String {
        val idx = json.indexOf(marker)
        if (idx < 0) return ""
        val close = json.indexOf(']', idx + marker.length)
        if (close < 0) return ""
        val start = (close - len).coerceAtLeast(idx + marker.length)
        return json.substring(start, close)
    }

    private companion object {
        const val POSITION_JUMP_THRESHOLD_MS = 2_500L
    }
}
