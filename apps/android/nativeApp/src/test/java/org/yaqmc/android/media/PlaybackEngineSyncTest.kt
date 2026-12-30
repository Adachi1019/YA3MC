package org.yaqmc.android.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.json.JSONObject
import org.yaqmc.android.core.CoreManager.EngineOwner
import org.yaqmc.android.core.CoreManager.PlaybackEngine

class PlaybackEngineSyncTest {
    @Test
    fun `late rust snapshot is rejected after switching to netease`() {
        val rustOwner = EngineOwner(PlaybackEngine.RUST, 1L)
        val neteaseOwner = EngineOwner(PlaybackEngine.NETEASE, 2L)
        val lateRust = JSONObject().put("title", "千里之外")
        val currentNetease = JSONObject()
            .put("engine", "netease")
            .put("engineGeneration", 2L)
            .put("title", "那个女孩")
        val staleNetease = JSONObject()
            .put("engine", "netease")
            .put("engineGeneration", 1L)
            .put("title", "旧网易")

        assertTrue(shouldAcceptEngineSnapshot(lateRust, rustOwner))
        assertFalse(shouldAcceptEngineSnapshot(lateRust, neteaseOwner))
        assertTrue(shouldAcceptEngineSnapshot(currentNetease, neteaseOwner))
        assertFalse(shouldAcceptEngineSnapshot(staleNetease, neteaseOwner))
    }

    @Test
    fun `switching back to rust rejects netease snapshots and invalidates cache`() {
        val rustOwner = EngineOwner(PlaybackEngine.RUST, 3L)
        val neteaseSnap = JSONObject()
            .put("engine", "netease")
            .put("engineGeneration", 2L)
        val rustSnap = JSONObject().put("title", "千里之外")

        assertFalse(shouldAcceptEngineSnapshot(neteaseSnap, rustOwner))
        assertTrue(shouldAcceptEngineSnapshot(rustSnap, rustOwner))

        assertTrue(
            shouldReuseNeteasePlaylistCache(
                engine = "netease",
                ownerGeneration = 2L,
                playlistEngine = "netease",
                playlistGeneration = 2L,
                playlistNotEmpty = true,
                queueVersion = 5L,
                lastQueueVersion = 5L,
                nextIndex = 0,
                lastIndex = 0,
                nextDuration = 200_000L,
                lastDuration = 200_000L,
            ),
        )
        // Switching generation invalidates cached NetEase playlist even if queueVersion matches.
        assertFalse(
            shouldReuseNeteasePlaylistCache(
                engine = "netease",
                ownerGeneration = 4L,
                playlistEngine = "netease",
                playlistGeneration = 2L,
                playlistNotEmpty = true,
                queueVersion = 5L,
                lastQueueVersion = 5L,
                nextIndex = 0,
                lastIndex = 0,
                nextDuration = 200_000L,
                lastDuration = 200_000L,
            ),
        )
        // Switching from rust -> netease must rebuild playlist.
        assertFalse(
            shouldReuseNeteasePlaylistCache(
                engine = "netease",
                ownerGeneration = 2L,
                playlistEngine = "rust",
                playlistGeneration = 1L,
                playlistNotEmpty = true,
                queueVersion = 5L,
                lastQueueVersion = 5L,
                nextIndex = 0,
                lastIndex = 0,
                nextDuration = 200_000L,
                lastDuration = 200_000L,
            ),
        )
        // Rust engine never reuses NetEase cache.
        assertFalse(
            shouldReuseNeteasePlaylistCache(
                engine = "rust",
                ownerGeneration = 3L,
                playlistEngine = "netease",
                playlistGeneration = 2L,
                playlistNotEmpty = true,
                queueVersion = 5L,
                lastQueueVersion = 5L,
                nextIndex = 0,
                lastIndex = 0,
                nextDuration = 200_000L,
                lastDuration = 200_000L,
            ),
        )
    }

    @Test
    fun `shouldAcceptSnapshotRevision rejects stale out-of-order snapshots per engine generation`() {
        // Stale pause/play response (rev 100) arriving after newer event (rev 101) is dropped.
        assertFalse(shouldAcceptSnapshotRevision("netease", 2L, 100L, "netease", 2L, 101L))
        // Equal or newer revision is accepted.
        assertTrue(shouldAcceptSnapshotRevision("netease", 2L, 101L, "netease", 2L, 101L))
        assertTrue(shouldAcceptSnapshotRevision("netease", 2L, 102L, "netease", 2L, 101L))
        // Switching engine or generation resets the revision floor.
        assertTrue(shouldAcceptSnapshotRevision("rust", 3L, 5L, "netease", 2L, 101L))
        assertTrue(shouldAcceptSnapshotRevision("netease", 4L, 1L, "netease", 2L, 101L))
        // Snapshots without a revision remain accepted.
        assertTrue(shouldAcceptSnapshotRevision("rust", 3L, -1L, "rust", 3L, 50L))
    }

    @Test
    fun `shouldInvalidateMediaSession suppresses steady 1Hz position ticks but passes seeks and state changes`() {
        // First publish always invalidates.
        assertTrue(shouldInvalidateMediaSession(false, false, true, 0L, 0L, 0L))
        // Any structural/state/queue/pause change always invalidates immediately.
        assertTrue(shouldInvalidateMediaSession(true, true, true, 1_000L, 0L, 1_000L))
        // Steady 1Hz tick matching elapsed extrapolation does not spam Binder IPC.
        assertFalse(shouldInvalidateMediaSession(true, false, true, 11_020L, 10_000L, 1_000L))
        assertFalse(shouldInvalidateMediaSession(true, false, true, 10_950L, 10_000L, 1_000L))
        // Seek or drift >= 1s invalidates immediately.
        assertTrue(shouldInvalidateMediaSession(true, false, true, 45_000L, 10_000L, 1_000L))
        assertTrue(shouldInvalidateMediaSession(true, false, true, 12_100L, 10_000L, 1_000L))
        // While paused, unchanged position skips; seek while paused invalidates.
        assertFalse(shouldInvalidateMediaSession(true, false, false, 10_000L, 10_000L, 5_000L))
        assertTrue(shouldInvalidateMediaSession(true, false, false, 25_000L, 10_000L, 5_000L))
    }

    @Test
    fun `position clock strictly follows playlist engine`() {
        assertEquals(12_345L, selectEnginePositionMs("netease", 12_345L, 99_999L, 1_000L))
        assertEquals(99_999L, selectEnginePositionMs("rust", 12_345L, 99_999L, 1_000L))
        assertEquals(1_000L, selectEnginePositionMs("netease", null, 99_999L, 1_000L))
        assertEquals(1_000L, selectEnginePositionMs("rust", 12_345L, null, 1_000L))
    }

    @Test
    fun `projectQueueOrder reorders shuffled queue so MediaSession next matches upcoming`() {
        val entryIds = listOf("a", "b", "c", "d", "e")
        // Current song is index 2 ("c"), shuffled upcoming is e, a, d, played earlier is b.
        val (order, mappedCurrent) = projectQueueOrder(
            totalCount = 5,
            entryIds = entryIds,
            currentIndex = 2,
            upcomingIds = listOf("e", "a", "d"),
        )
        assertEquals(listOf(1, 2, 4, 0, 3), order)
        assertEquals(1, mappedCurrent)
        // Next track in MediaSession queue (mappedCurrent + 1) is index 4 ("e").
        assertEquals(4, order[mappedCurrent + 1])

        // Already sequential stays identity.
        val (seqOrder, seqCurrent) = projectQueueOrder(
            totalCount = 4,
            entryIds = listOf("a", "b", "c", "d"),
            currentIndex = 1,
            upcomingIds = listOf("c", "d"),
        )
        assertEquals(listOf(0, 1, 2, 3), seqOrder)
        assertEquals(1, seqCurrent)

        // Missing or duplicate IDs safely fall back to sequential order.
        val (fallbackOrder, fallbackCurrent) = projectQueueOrder(
            totalCount = 3,
            entryIds = listOf("a", "a", "c"),
            currentIndex = 1,
            upcomingIds = listOf("c"),
        )
        assertEquals(listOf(0, 1, 2), fallbackOrder)
        assertEquals(1, fallbackCurrent)
    }

    @Test
    fun `background rust event filter drops steady 1Hz ticks and projection but forwards changes and seeks`() {
        val filter = BackgroundRustEventFilter()
        fun snap(pos: Long, state: String = "playing", entry: String = "e1", repeat: String = "off"): String =
            """{"playbackState":"$state","isPlaying":${state == "playing"},"playWhenReady":${state == "playing"},"currentQueueEntryId":"$entry","currentIndex":0,"queue":[{"id":"s1"}],"queueEntries":[{"id":"$entry"}],"upcomingQueueEntryIds":[],"positionMs":$pos,"playbackDurationMs":200000,"repeat":"$repeat","shuffle":false,"volume":1.0,"isMuted":false}"""

        // Foreground always passes.
        assertTrue(filter.shouldDispatch(true, PlaybackEngine.RUST, "lyrics://projection", "{}", 1_000L))
        assertTrue(filter.shouldDispatch(true, PlaybackEngine.RUST, "api://event", """{"type":"player.position"}""", 1_000L))

        // Background drops lyrics projection & position/lyric api events, keeps sleep timer.
        assertFalse(filter.shouldDispatch(false, PlaybackEngine.RUST, "lyrics://projection", "{}", 1_000L))
        assertFalse(filter.shouldDispatch(false, PlaybackEngine.RUST, "api://event", """{"type":"player.position"}""", 1_000L))
        assertFalse(filter.shouldDispatch(false, PlaybackEngine.RUST, "api://event", """{"type":"lyrics.word"}""", 1_000L))
        assertTrue(filter.shouldDispatch(false, PlaybackEngine.RUST, "api://event", """{"type":"player.sleepTimerExpired"}""", 1_000L))

        // When NetEase owns playback, background Rust snapshots are dropped immediately.
        assertFalse(filter.shouldDispatch(false, PlaybackEngine.NETEASE, "player://snapshot", snap(10_000L), 1_000L))

        // First Rust snapshot emits; steady 1s tick is dropped; seek, repeat, and track change emit.
        assertTrue(filter.shouldDispatch(false, PlaybackEngine.RUST, "player://snapshot", snap(10_000L), 1_000L))
        assertFalse(filter.shouldDispatch(false, PlaybackEngine.RUST, "player://snapshot", snap(11_050L), 2_000L))
        assertTrue(filter.shouldDispatch(false, PlaybackEngine.RUST, "player://snapshot", snap(55_000L), 3_000L))
        assertTrue(filter.shouldDispatch(false, PlaybackEngine.RUST, "player://snapshot", snap(56_000L, repeat = "one"), 4_000L))
        assertTrue(filter.shouldDispatch(false, PlaybackEngine.RUST, "player://snapshot", snap(0L, entry = "e2", repeat = "one"), 5_000L))
    }
}
