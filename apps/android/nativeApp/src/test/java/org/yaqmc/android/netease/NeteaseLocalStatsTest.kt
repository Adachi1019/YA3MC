package org.yaqmc.android.netease

import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NeteaseLocalStatsTest {
    private fun tempStatsFile(name: String) =
        Files.createTempDirectory("yaqmc-stats-test").resolve(name).toFile()

    private fun track(id: String, providerId: String, title: String, artist: String, album: String): JSONObject =
        JSONObject()
            .put("id", id)
            .put("title", title)
            .put("artists", JSONArray().put(JSONObject().put("id", "").put("name", artist)))
            .put("album", JSONObject().put("id", "").put("title", album))
            .put("provider", JSONObject().put("providerId", providerId))

    @Test
    fun recordsAndMergesKugouAndNeteaseSeparatelyAndDedupsKugouHashCase() {
        val file = tempStatsFile("stats.json")
        val now = System.currentTimeMillis()
        val stats = NeteaseLocalStats(file)

        stats.record(
            track = track("ABC123", "kugou", "晴天", "周杰伦", "叶惠美"),
            listenedMs = 60_000L,
            completed = true,
            quality = "lossless",
            timestampMs = now - 1_000L,
        )
        stats.record(
            track = track("abc123", "kugou", "晴天", "周杰伦", "叶惠美"),
            listenedMs = 40_000L,
            completed = false,
            quality = "high",
            timestampMs = now,
        )
        stats.record(
            track = track("9999", "netease", "夜曲", "周杰伦", "十一月的萧邦"),
            listenedMs = 30_000L,
            completed = true,
            quality = "lossless",
            timestampMs = now,
        )

        val base = JSONObject()
            .put("recordCount", 1)
            .put("qualifiedListeningMs", 20_000L)
            .put("qualifiedPlayCount", 1)
            .put("completedCount", 1)
            .put("daily", JSONArray().put(JSONObject().put("dayStartMs", now).put("listenedMs", 20_000L)))
            .put("providers", JSONArray().put(JSONObject().put("key", "qqmusic").put("listenedMs", 20_000L)))
            .put("qualities", JSONArray().put(JSONObject().put("key", "standard").put("listenedMs", 20_000L)))

        val merged = stats.mergeInto(base, "7-days", nowMs = now)
        assertEquals(4L, merged.getLong("recordCount"))
        assertEquals(150_000L, merged.getLong("qualifiedListeningMs"))
        assertEquals(4L, merged.getLong("qualifiedPlayCount"))
        assertEquals(3L, merged.getLong("completedCount"))
        assertEquals(1, merged.getJSONArray("daily").length())
        assertEquals(150_000L, merged.getJSONArray("daily").getJSONObject(0).getLong("listenedMs"))

        val providers = mutableMapOf<String, Long>()
        val provArr = merged.getJSONArray("providers")
        for (i in 0 until provArr.length()) {
            val o = provArr.getJSONObject(i)
            providers[o.getString("key")] = o.getLong("listenedMs")
        }
        assertEquals(100_000L, providers["kugou"])
        assertEquals(30_000L, providers["netease"])
        assertEquals(20_000L, providers["qqmusic"])

        val topSongs = merged.getJSONArray("topSongs")
        assertEquals(2, topSongs.length())
        assertEquals("kugou", topSongs.getJSONObject(0).getString("providerId"))
        assertEquals(100_000L, topSongs.getJSONObject(0).getLong("listenedMs"))
        assertEquals("netease", topSongs.getJSONObject(1).getString("providerId"))
        assertEquals(30_000L, topSongs.getJSONObject(1).getLong("listenedMs"))
    }

    @Test
    fun legacyRecordsDefaultToNeteaseAndInvalidTimestampsAreIgnored() {
        val file = tempStatsFile("legacy.json")
        val now = System.currentTimeMillis()
        file.writeText(
            JSONArray()
                .put(
                    JSONObject()
                        .put("timestampMs", now)
                        .put("songId", "42")
                        .put("title", "Legacy Song")
                        .put("listenedMs", 25_000L)
                        .put("completed", true)
                        .put("quality", "high"),
                )
                .put(
                    JSONObject()
                        .put("timestampMs", 0L)
                        .put("songId", "bad")
                        .put("title", "Ghost")
                        .put("listenedMs", 90_000L),
                )
                .toString(),
        )
        val stats = NeteaseLocalStats(file)
        val merged = stats.mergeInto(JSONObject(), "all-time", nowMs = now)
        assertEquals(1L, merged.getLong("recordCount"))
        assertEquals("netease", merged.getJSONArray("providers").getJSONObject(0).getString("key"))
        assertEquals(25_000L, merged.getLong("qualifiedListeningMs"))
    }

    @Test
    fun clearDoesNotResurrectPreviouslyQueuedWrites() {
        val file = tempStatsFile("clear.json")
        val now = System.currentTimeMillis()
        val stats = NeteaseLocalStats(file)
        repeat(20) { i ->
            stats.record(
                track = track("k$i", "kugou", "Song $i", "Artist", "Album"),
                listenedMs = 10_000L,
                completed = false,
                quality = "standard",
                timestampMs = now,
            )
        }
        stats.clear()
        // Wait briefly for the single-threaded write executor to drain.
        Thread.sleep(250L)
        val reloaded = NeteaseLocalStats(file)
        val merged = reloaded.mergeInto(JSONObject(), "all-time", nowMs = now)
        assertEquals(0L, merged.optLong("recordCount"))
        assertFalse(file.exists())
        assertTrue(merged.optJSONArray("providers") == null)
    }

    @Test
    fun mergeExportFileIncludesKugouAndNeteaseInJsonAndCsv() {
        val file = tempStatsFile("export-store.json")
        val now = System.currentTimeMillis()
        val stats = NeteaseLocalStats(file)
        stats.record(
            track = track("ABC1", "kugou", "晴天, Live", "周杰伦", "叶惠美"),
            listenedMs = 60_000L,
            completed = true,
            quality = "lossless",
            timestampMs = now,
        )
        stats.record(
            track = track("N1", "netease", "夜曲", "周杰伦", "十一月的萧邦"),
            listenedMs = 30_000L,
            completed = false,
            quality = "high",
            timestampMs = now,
        )

        val jsonOut = tempStatsFile("out.json")
        jsonOut.writeText(
            JSONObject()
                .put("schemaVersion", 2)
                .put("statistics", JSONObject().put("recordCount", 1).put("qualifiedListeningMs", 10_000L))
                .put("sessions", JSONArray().put(JSONObject().put("providerId", "qqmusic").put("trackId", "q1")))
                .toString(),
        )
        val jsonRes = stats.mergeExportFile(
            target = jsonOut,
            baseResult = JSONObject().put("path", jsonOut.absolutePath).put("bytes", jsonOut.length()).put("sessionCount", 1),
            range = "7-days",
            format = "json",
            nowMs = now,
        )
        assertEquals(3L, jsonRes.getLong("sessionCount"))
        val parsedJson = JSONObject(jsonOut.readText())
        assertEquals(3, parsedJson.getJSONArray("sessions").length())
        assertEquals(100_000L, parsedJson.getJSONObject("statistics").getLong("qualifiedListeningMs"))

        val csvOut = tempStatsFile("out.csv")
        csvOut.writeText(
            "recordType,sessionId,providerId,profileId,trackId,title,albumId,albumTitle,artists,startedAtMs,endedAtMs,listenedMs,playableDurationMs,outcome,sourceContext,requestedQuality,resolvedQuality,preview,errorCode,qualifiedListeningMs,qualifiedPlayCount,completedCount,skippedCount,skipRate\n" +
                "summary,,,,,,,,,,,,,,,,,,,10000,1,1,0,0\n" +
                "session,s1,qqmusic,default,q1,QSong,,,Artist,0,10000,10000,,completed,player,high,high,false,,,,,,",
        )
        val csvRes = stats.mergeExportFile(
            target = csvOut,
            baseResult = JSONObject().put("path", csvOut.absolutePath).put("bytes", csvOut.length()).put("sessionCount", 1),
            range = "7-days",
            format = "csv",
            baseSnapshot = JSONObject().put("qualifiedListeningMs", 10_000L).put("qualifiedPlayCount", 1L).put("completedCount", 1L),
            nowMs = now,
        )
        assertEquals(3L, csvRes.getLong("sessionCount"))
        val lines = csvOut.readLines()
        assertEquals(5, lines.size)
        assertTrue(lines[1].contains(",100000,3,2,1,"))
        assertTrue(lines[3].contains("\"晴天, Live\""))
    }

    @Test
    fun roundTripExportImportPreservesAllThreeProvidersAndIsIdempotent() {
        val srcFile = tempStatsFile("src.json")
        val dstFile = tempStatsFile("dst.json")
        val exportFile = tempStatsFile("migration.json")
        val now = System.currentTimeMillis()

        val src = NeteaseLocalStats(srcFile)
        src.record(track("NE1", "netease", "夜曲", "周杰伦", "十一月的萧邦"), 60_000L, true, "lossless", now - 10_000L)
        src.record(track("KG1", "kugou", "晴天", "周杰伦", "叶惠美"), 30_000L, false, "high", now - 5_000L)

        val qqBase = JSONObject()
            .put("recordCount", 2)
            .put("qualifiedListeningMs", 120_000L)
            .put("qualifiedPlayCount", 2)
            .put("completedCount", 2)
            .put("databaseBytes", 12_000_000L)
            .put("daily", JSONArray().put(JSONObject().put("dayStartMs", now).put("listenedMs", 120_000L)))
            .put("providers", JSONArray().put(JSONObject().put("key", "qqmusic").put("listenedMs", 120_000L)))
            .put("qualities", JSONArray().put(JSONObject().put("key", "lossless").put("listenedMs", 120_000L)))
        val byRange = JSONObject()
            .put("all-time", qqBase)
            .put("30-days", qqBase)
            .put("7-days", qqBase)

        src.writeStandaloneExport(exportFile, qqBase, "all-time", "json", baseSnapshotsByRange = byRange, nowMs = now)

        val dst = NeteaseLocalStats(dstFile)
        val raw = exportFile.readText(Charsets.UTF_8)
        dst.importFromJson(raw)
        // Re-importing the exact same file must be 100% idempotent (zero double-counting).
        dst.importFromJson(raw)

        val merged = dst.mergeInto(JSONObject(), "all-time", nowMs = now)
        assertEquals(4L, merged.getLong("recordCount"))
        assertEquals(210_000L, merged.getLong("qualifiedListeningMs"))
        assertEquals(4L, merged.getLong("qualifiedPlayCount"))
        assertEquals(3L, merged.getLong("completedCount"))
        assertEquals(1, merged.getJSONArray("daily").length())
        assertEquals(210_000L, merged.getJSONArray("daily").getJSONObject(0).getLong("listenedMs"))

        val providers = mutableMapOf<String, Long>()
        val provArr = merged.getJSONArray("providers")
        for (i in 0 until provArr.length()) {
            val o = provArr.getJSONObject(i)
            providers[o.getString("key")] = o.getLong("listenedMs")
        }
        assertEquals(120_000L, providers["qqmusic"])
        assertEquals(60_000L, providers["netease"])
        assertEquals(30_000L, providers["kugou"])
        // Imported historical databaseBytes (12 MB) from an external export must NOT inflate local storage size.
        assertTrue(merged.getLong("databaseBytes") < 100_000L)
    }

    @Test
    fun compactV2StorageDeduplicatesTrackMetadataAndShrinksOnDiskSize() {
        val file = tempStatsFile("compact.json")
        val now = System.currentTimeMillis()
        val stats = NeteaseLocalStats(file)
        repeat(100) { i ->
            stats.record(
                track = track("ABC123", "kugou", "这是一首很长的重复播放歌曲标题 (Live Version)", "周杰伦 / 合唱团", "十一月的萧邦特别纪念版"),
                listenedMs = 180_000L,
                completed = i % 2 == 0,
                quality = "lossless",
                timestampMs = now - (100 - i) * 1_000L,
            )
        }
        assertEquals(1, stats.uniqueTrackCount())
        Thread.sleep(250L)
        assertTrue(file.isFile)
        val raw = file.readText(Charsets.UTF_8)
        assertTrue(raw.startsWith("{"))
        // 100 verbose sessions used to exceed ~30 KB; compact v2 normalized format stays under ~4 KB!
        assertTrue("Expected compact file < 5000 bytes, got ${raw.length}", raw.length < 5_000)

        val reloaded = NeteaseLocalStats(file)
        assertEquals(1, reloaded.uniqueTrackCount())
        val merged = reloaded.mergeInto(JSONObject(), "7-days", nowMs = now)
        assertEquals(100L, merged.getLong("recordCount"))
        assertEquals(18_000_000L, merged.getLong("qualifiedListeningMs"))
        assertEquals(50L, merged.getLong("completedCount"))
    }
}
