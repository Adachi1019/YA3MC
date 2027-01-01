package org.yaqmc.android.netease

import android.content.Context
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists local listening statistics for ExoPlayer-backed providers (NetEase Cloud Music and
 * KuGou Concept Edition), and merges them into YAQMC Rust Core's `statistics_snapshot` response
 * so QQ Music, NetEase, and KuGou plays appear together in the Local Statistics screen.
 *
 * Memory & disk optimization:
 * - Track metadata is normalized into a deduplicated dictionary (`tracks`), eliminating repeated
 *   song/artist/album/subtitle Strings across plays of the same song.
 * - Each play session is stored in a compact 24-byte `CompactSession` (track index, timestamp,
 *   clamped Int duration, bit-packed completed + quality flags).
 * - On-disk storage uses a compact v2 tuple format (`~75-85%` smaller than verbose JSON) while
 *   remaining 100% backward-compatible with legacy v1 JSONArray files and v2 export/import JSON.
 */
internal class NeteaseLocalStats internal constructor(private val file: File) {
    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, "netease_local_stats.json"),
    )

    private val importedBaseFile = File(file.parentFile ?: file, "imported_base_stats.json")
    private val lock = Any()
    private val writeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "local-playback-stats").apply { isDaemon = true }
    }
    private val writeGeneration = AtomicLong(0L)
    private var revision: Long = 1L

    private data class TrackMeta(
        val providerCode: Byte,
        val songId: String,
        val title: String,
        val artistId: String,
        val artistName: String,
        val albumId: String,
        val albumName: String,
    ) {
        val providerId: String get() = decodeProvider(providerCode)
        val subtitle: String
            get() = when {
                artistName.isNotBlank() && albumName.isNotBlank() -> "$artistName · $albumName"
                artistName.isNotBlank() -> artistName
                else -> albumName
            }
    }

    private data class CompactSession(
        val trackIdx: Int,
        val timestampMs: Long,
        val listenedMs: Int,
        val flags: Byte,
    ) {
        val completed: Boolean get() = (flags.toInt() and 0x01) != 0
        val qualityCode: Int get() = (flags.toInt() ushr 1) and 0x0F
        val quality: String get() = decodeQuality(qualityCode)
    }

    private var tracks: MutableList<TrackMeta> = mutableListOf()
    private var trackIndexByKey: HashMap<String, Int> = HashMap()
    private var sessions: MutableList<CompactSession> = mutableListOf()
    private var importedBaseByRange: JSONObject = JSONObject()

    init {
        load()
    }

    private fun trackKey(providerCode: Byte, songId: String): String {
        val normId = if (providerCode == PROVIDER_KUGOU) songId.lowercase(Locale.ROOT) else songId
        return "$providerCode:$normId"
    }

    private fun internTrackLocked(
        providerId: String,
        songId: String,
        title: String,
        artistId: String,
        artistName: String,
        albumId: String,
        albumName: String,
    ): Int {
        val pCode = encodeProvider(providerId)
        val key = trackKey(pCode, songId)
        val existingIdx = trackIndexByKey[key]
        if (existingIdx != null) {
            val prev = tracks[existingIdx]
            // Enrich blank metadata if a later play has fuller artist/album info.
            if ((prev.title.isBlank() && title.isNotBlank()) ||
                (prev.artistName.isBlank() && artistName.isNotBlank()) ||
                (prev.albumName.isBlank() && albumName.isNotBlank())
            ) {
                tracks[existingIdx] = prev.copy(
                    title = prev.title.ifBlank { title },
                    artistId = prev.artistId.ifBlank { artistId },
                    artistName = prev.artistName.ifBlank { artistName },
                    albumId = prev.albumId.ifBlank { albumId },
                    albumName = prev.albumName.ifBlank { albumName },
                )
            }
            return existingIdx
        }
        val idx = tracks.size
        tracks.add(
            TrackMeta(
                providerCode = pCode,
                songId = songId,
                title = title,
                artistId = artistId,
                artistName = artistName,
                albumId = albumId,
                albumName = albumName,
            ),
        )
        trackIndexByKey[key] = idx
        return idx
    }

    private fun trimAndCompactLocked() {
        if (sessions.size <= MAX_SESSIONS) return
        sessions = sessions.takeLast(MAX_SESSIONS).toMutableList()
        // Reclaim TrackMeta entries no longer referenced by any retained session.
        val remap = IntArray(tracks.size) { -1 }
        val newTracks = ArrayList<TrackMeta>(minOf(tracks.size, sessions.size))
        val newIndex = HashMap<String, Int>(newTracks.size * 2)
        for (i in sessions.indices) {
            val s = sessions[i]
            var nextIdx = remap.getOrElse(s.trackIdx) { -1 }
            if (nextIdx < 0 && s.trackIdx in tracks.indices) {
                val meta = tracks[s.trackIdx]
                nextIdx = newTracks.size
                newTracks.add(meta)
                newIndex[trackKey(meta.providerCode, meta.songId)] = nextIdx
                remap[s.trackIdx] = nextIdx
            }
            if (nextIdx >= 0 && nextIdx != s.trackIdx) {
                sessions[i] = s.copy(trackIdx = nextIdx)
            }
        }
        tracks = newTracks
        trackIndexByKey = newIndex
    }

    fun record(
        track: JSONObject,
        listenedMs: Long,
        completed: Boolean,
        quality: String,
        timestampMs: Long = System.currentTimeMillis(),
        providerId: String = track.optJSONObject("provider")?.optString("providerId").orEmpty(),
    ): Long {
        if (listenedMs < MIN_RECORD_MS || timestampMs <= 0L) return revision
        val songId = track.optString("id").trim()
        if (songId.isBlank()) return revision
        val normalizedProvider = providerId.trim().lowercase(Locale.ROOT).ifBlank { DEFAULT_PROVIDER_ID }
        val title = track.optString("title").ifBlank { songId }
        val artists = track.optJSONArray("artists")
        val firstArtist = artists?.optJSONObject(0)
        val artistId = firstArtist?.optString("id").orEmpty()
        val artistNames = buildList {
            if (artists != null) {
                for (i in 0 until artists.length()) {
                    val name = artists.optJSONObject(i)?.optString("name").orEmpty()
                    if (name.isNotBlank()) add(name)
                }
            }
        }.joinToString(" / ")
        val album = track.optJSONObject("album")
        val albumId = album?.optString("id").orEmpty()
        val albumName = album?.optString("title").orEmpty()
        val flags = packFlags(completed, encodeQuality(quality))
        val clampedMs = listenedMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

        return synchronized(lock) {
            val idx = internTrackLocked(
                providerId = normalizedProvider,
                songId = songId,
                title = title,
                artistId = artistId,
                artistName = artistNames,
                albumId = albumId,
                albumName = albumName,
            )
            sessions.add(CompactSession(idx, timestampMs, clampedMs, flags))
            trimAndCompactLocked()
            revision++
            persistLocked()
            revision
        }
    }

    fun clear() {
        val gen = synchronized(lock) {
            sessions.clear()
            tracks.clear()
            trackIndexByKey.clear()
            importedBaseByRange = JSONObject()
            revision++
            writeGeneration.incrementAndGet()
        }
        writeExecutor.execute {
            if (writeGeneration.get() != gen) return@execute
            runCatching { file.delete() }
            runCatching { File(file.parentFile, file.name + ".tmp").delete() }
            runCatching { importedBaseFile.delete() }
            runCatching { File(importedBaseFile.parentFile, importedBaseFile.name + ".tmp").delete() }
        }
    }

    /** Returns count of deduplicated track entries currently in memory (for tests/diagnostics). */
    internal fun uniqueTrackCount(): Int = synchronized(lock) { tracks.size }

    fun mergeInto(base: JSONObject, range: String, nowMs: Long = System.currentTimeMillis()): JSONObject {
        val cutoff = rangeCutoffMs(range, nowMs)
        val (matchedTracks, matchedSessions, importedBase) = synchronized(lock) {
            val filtered = ArrayList<CompactSession>()
            for (s in sessions) {
                if (s.timestampMs >= cutoff && s.trackIdx in tracks.indices) filtered.add(s)
            }
            val trackSnap = if (filtered.isNotEmpty()) tracks.toList() else emptyList()
            val imp = importedBaseByRange.optJSONObject(range)
                ?.let { JSONObject(it.toString()) }
                ?: if (range == "all-time") importedBaseByRange.optJSONObject("all-time")?.let { JSONObject(it.toString()) } else null
            Triple(trackSnap, filtered, imp)
        }
        val effectiveBase = if (importedBase != null && importedBase.optLong("recordCount") > 0L) {
            mergeSnapshots(base, importedBase)
        } else {
            base
        }
        val extraBytes = runCatching { file.length() }.getOrDefault(0L) +
            runCatching { importedBaseFile.length() }.getOrDefault(0L)
        if (matchedSessions.isEmpty()) {
            return if (extraBytes > 0L) {
                JSONObject(effectiveBase.toString()).put(
                    "databaseBytes",
                    effectiveBase.optLong("databaseBytes") + extraBytes,
                )
            } else {
                effectiveBase
            }
        }

        val baseRecords = effectiveBase.optLong("recordCount").coerceAtLeast(0L)
        val baseListening = effectiveBase.optLong("qualifiedListeningMs").coerceAtLeast(0L)
        val basePlays = effectiveBase.optLong("qualifiedPlayCount").coerceAtLeast(0L)
        val baseCompleted = effectiveBase.optLong("completedCount").coerceAtLeast(0L)

        var neListening = 0L
        var nePlays = 0L
        var neCompleted = 0L

        val cal = Calendar.getInstance()
        fun fastStartOfDay(ts: Long): Long {
            cal.timeInMillis = ts
            cal.set(Calendar.HOUR_OF_DAY, 0)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            return cal.timeInMillis
        }

        val daily = linkedMapOf<Long, Long>()
        effectiveBase.optJSONArray("daily")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val rawDay = o.optLong("dayStartMs")
                if (rawDay <= 0L) continue
                val day = fastStartOfDay(rawDay)
                daily[day] = (daily[day] ?: 0L) + o.optLong("listenedMs").coerceAtLeast(0L)
            }
        }

        data class EntityAgg(val id: String, val providerId: String, val title: String, val subtitle: String, var ms: Long)

        fun readEntities(key: String): LinkedHashMap<String, EntityAgg> {
            val map = linkedMapOf<String, EntityAgg>()
            effectiveBase.optJSONArray(key)?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    val prov = o.optString("providerId")
                    val k = "$prov:$id"
                    map[k] = EntityAgg(id, prov, o.optString("title"), o.optString("subtitle"), o.optLong("listenedMs").coerceAtLeast(0L))
                }
            }
            return map
        }

        val songs = readEntities("topSongs")
        val artists = readEntities("topArtists")
        val albums = readEntities("topAlbums")

        fun readDims(key: String): LinkedHashMap<String, Long> {
            val map = linkedMapOf<String, Long>()
            effectiveBase.optJSONArray(key)?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val k = o.optString("key")
                    if (k.isNotBlank()) map[k] = (map[k] ?: 0L) + o.optLong("listenedMs").coerceAtLeast(0L)
                }
            }
            return map
        }

        val qualities = readDims("qualities")
        val providers = readDims("providers")

        for (s in matchedSessions) {
            val meta = matchedTracks.getOrNull(s.trackIdx) ?: continue
            val ms = s.listenedMs.toLong()
            neListening += ms
            if (ms >= QUALIFIED_PLAY_MS || s.completed) nePlays++
            if (s.completed) neCompleted++

            val dayStart = fastStartOfDay(s.timestampMs)
            daily[dayStart] = (daily[dayStart] ?: 0L) + ms

            val provId = meta.providerId
            val normalizedSongId = if (meta.providerCode == PROVIDER_KUGOU) meta.songId.lowercase(Locale.ROOT) else meta.songId
            val songKey = "$provId:$normalizedSongId"
            songs.getOrPut(songKey) { EntityAgg(meta.songId, provId, meta.title, meta.subtitle, 0L) }.ms += ms

            if (meta.artistName.isNotBlank()) {
                val aId = meta.artistId.ifBlank { meta.artistName }
                val artistKey = "$provId:$aId"
                artists.getOrPut(artistKey) { EntityAgg(aId, provId, meta.artistName, "", 0L) }.ms += ms
            }
            if (meta.albumName.isNotBlank()) {
                val albId = meta.albumId.ifBlank { meta.albumName }
                val albumKey = "$provId:$albId"
                albums.getOrPut(albumKey) { EntityAgg(albId, provId, meta.albumName, meta.artistName, 0L) }.ms += ms
            }

            val q = s.quality
            qualities[q] = (qualities[q] ?: 0L) + ms
            providers[provId] = (providers[provId] ?: 0L) + ms
        }

        val totalPlays = basePlays + nePlays
        val totalCompleted = baseCompleted + neCompleted
        val skipRate = if (totalPlays > 0L) ((totalPlays - totalCompleted).coerceAtLeast(0L)).toDouble() / totalPlays.toDouble() else 0.0

        fun encodeEntities(map: Map<String, EntityAgg>): JSONArray = JSONArray().apply {
            map.values.sortedByDescending { it.ms }.take(20).forEach { e ->
                put(
                    JSONObject()
                        .put("id", e.id)
                        .put("providerId", e.providerId)
                        .put("title", e.title)
                        .put("subtitle", e.subtitle)
                        .put("listenedMs", e.ms),
                )
            }
        }

        fun encodeDims(map: Map<String, Long>): JSONArray = JSONArray().apply {
            map.entries.sortedByDescending { it.value }.forEach { (k, v) ->
                put(JSONObject().put("key", k).put("listenedMs", v))
            }
        }

        val dailyArr = JSONArray().apply {
            daily.entries.sortedBy { it.key }.forEach { (day, ms) ->
                put(JSONObject().put("dayStartMs", day).put("listenedMs", ms))
            }
        }

        return JSONObject(effectiveBase.toString()).apply {
            put("recordCount", baseRecords + matchedSessions.size)
            put("qualifiedListeningMs", baseListening + neListening)
            put("qualifiedPlayCount", totalPlays)
            put("completedCount", totalCompleted)
            put("skipRate", skipRate)
            put("daily", dailyArr)
            put("topSongs", encodeEntities(songs))
            put("topArtists", encodeEntities(artists))
            put("topAlbums", encodeEntities(albums))
            put("qualities", encodeDims(qualities))
            put("providers", encodeDims(providers))
            put("databaseBytes", effectiveBase.optLong("databaseBytes") + extraBytes)
        }
    }

    private fun mergeSnapshots(a: JSONObject, b: JSONObject): JSONObject {
        val cal = Calendar.getInstance()
        fun fastStartOfDay(ts: Long): Long {
            cal.timeInMillis = ts
            cal.set(Calendar.HOUR_OF_DAY, 0)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            return cal.timeInMillis
        }

        val daily = linkedMapOf<Long, Long>()
        fun addDaily(src: JSONObject) {
            src.optJSONArray("daily")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val rawDay = o.optLong("dayStartMs")
                    if (rawDay <= 0L) continue
                    val day = fastStartOfDay(rawDay)
                    daily[day] = (daily[day] ?: 0L) + o.optLong("listenedMs").coerceAtLeast(0L)
                }
            }
        }
        addDaily(a)
        addDaily(b)

        data class EntityAgg(val id: String, val providerId: String, val title: String, val subtitle: String, var ms: Long)
        fun mergeEntities(key: String): JSONArray {
            val map = linkedMapOf<String, EntityAgg>()
            for (src in listOf(a, b)) {
                src.optJSONArray(key)?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id")
                        val prov = o.optString("providerId")
                        val k = "$prov:$id"
                        val prev = map[k]
                        if (prev == null) {
                            map[k] = EntityAgg(id, prov, o.optString("title"), o.optString("subtitle"), o.optLong("listenedMs").coerceAtLeast(0L))
                        } else {
                            prev.ms += o.optLong("listenedMs").coerceAtLeast(0L)
                        }
                    }
                }
            }
            return JSONArray().apply {
                map.values.sortedByDescending { it.ms }.take(20).forEach { e ->
                    put(
                        JSONObject()
                            .put("id", e.id)
                            .put("providerId", e.providerId)
                            .put("title", e.title)
                            .put("subtitle", e.subtitle)
                            .put("listenedMs", e.ms),
                    )
                }
            }
        }

        fun mergeDims(key: String): JSONArray {
            val map = linkedMapOf<String, Long>()
            for (src in listOf(a, b)) {
                src.optJSONArray(key)?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val k = o.optString("key")
                        if (k.isNotBlank()) map[k] = (map[k] ?: 0L) + o.optLong("listenedMs").coerceAtLeast(0L)
                    }
                }
            }
            return JSONArray().apply {
                map.entries.sortedByDescending { it.value }.forEach { (k, v) ->
                    put(JSONObject().put("key", k).put("listenedMs", v))
                }
            }
        }

        val plays = a.optLong("qualifiedPlayCount").coerceAtLeast(0L) + b.optLong("qualifiedPlayCount").coerceAtLeast(0L)
        val completed = a.optLong("completedCount").coerceAtLeast(0L) + b.optLong("completedCount").coerceAtLeast(0L)
        val skipRate = if (plays > 0L) ((plays - completed).coerceAtLeast(0L)).toDouble() / plays.toDouble() else 0.0
        val dailyArr = JSONArray().apply {
            daily.entries.sortedBy { it.key }.forEach { (day, ms) ->
                put(JSONObject().put("dayStartMs", day).put("listenedMs", ms))
            }
        }
        return JSONObject(a.toString()).apply {
            put("recordCount", a.optLong("recordCount").coerceAtLeast(0L) + b.optLong("recordCount").coerceAtLeast(0L))
            put("qualifiedListeningMs", a.optLong("qualifiedListeningMs").coerceAtLeast(0L) + b.optLong("qualifiedListeningMs").coerceAtLeast(0L))
            put("qualifiedPlayCount", plays)
            put("completedCount", completed)
            put("skipRate", skipRate)
            put("daily", dailyArr)
            put("topSongs", mergeEntities("topSongs"))
            put("topArtists", mergeEntities("topArtists"))
            put("topAlbums", mergeEntities("topAlbums"))
            put("qualities", mergeDims("qualities"))
            put("providers", mergeDims("providers"))
            // Keep live local DB bytes from `a` only; `b` is an imported JSON snapshot whose real
            // on-disk footprint is `importedBaseFile.length()` (already added via `extraBytes`),
            // not the uninstalled source app's historical SQLite database size.
            put("databaseBytes", a.optLong("databaseBytes").coerceAtLeast(0L))
        }
    }

    fun writeStandaloneExport(
        target: File,
        baseSnapshot: JSONObject,
        range: String,
        format: String,
        baseSnapshotsByRange: JSONObject? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): JSONObject {
        val cutoff = rangeCutoffMs(range, nowMs)
        val (trackSnap, filtered) = synchronized(lock) {
            tracks.toList() to sessions.filter { it.timestampMs >= cutoff && it.trackIdx in tracks.indices }
        }
        val mergedStats = mergeInto(baseSnapshot, range, nowMs)
        val payload = when (format.lowercase(Locale.ROOT)) {
            "csv" -> buildString {
                append(CSV_HEADER)
                append('\n')
                append(buildCsvSummaryRow(mergedStats))
                filtered.forEachIndexed { idx, s ->
                    val meta = trackSnap[s.trackIdx]
                    append('\n')
                    append(toCsvRow(meta, s, idx))
                }
            }.toByteArray(Charsets.UTF_8)
            else -> {
                val exportedSessions = JSONArray()
                filtered.forEachIndexed { idx, s -> exportedSessions.put(toExportJson(trackSnap[s.trackIdx], s, idx)) }
                val root = JSONObject()
                    .put("schemaVersion", 2)
                    .put("range", range)
                    .put("statistics", mergedStats)
                    .put("sessions", exportedSessions)
                if (baseSnapshotsByRange != null && baseSnapshotsByRange.length() > 0) {
                    root.put("baseStatisticsByRange", baseSnapshotsByRange)
                }
                root.toString().toByteArray(Charsets.UTF_8)
            }
        }
        writeFileAtomically(target, payload)
        return JSONObject()
            .put("path", target.absolutePath)
            .put("bytes", payload.size.toLong())
            .put("sessionCount", filtered.size.toLong())
    }

    fun importFromJson(rawJson: String): Long {
        val root = JSONObject(rawJson)
        val exportedSessions = root.optJSONArray("sessions")
        val byRange = root.optJSONObject("baseStatisticsByRange")
        if (exportedSessions == null && byRange == null) {
            throw IllegalArgumentException("无效的听歌记录 JSON 文件")
        }
        var importedCount = 0L
        var baseToPersist: String? = null
        synchronized(lock) {
            val existingKeys = HashSet<String>(sessions.size * 2)
            for (s in sessions) {
                val meta = tracks.getOrNull(s.trackIdx) ?: continue
                existingKeys.add("${meta.providerCode}|${meta.songId.lowercase(Locale.ROOT)}|${s.timestampMs}|${s.listenedMs}")
            }
            if (exportedSessions != null) {
                for (i in 0 until exportedSessions.length()) {
                    val o = exportedSessions.optJSONObject(i) ?: continue
                    if (importExportSessionLocked(o, existingKeys)) {
                        importedCount++
                    }
                }
                sessions.sortBy { it.timestampMs }
                trimAndCompactLocked()
            }
            if (byRange != null && byRange.length() > 0) {
                val clean = JSONObject()
                var baseRecords = 0L
                byRange.keys().forEach { k ->
                    val snap = byRange.optJSONObject(k) ?: return@forEach
                    if (snap.optLong("recordCount") > 0L) {
                        val stripped = JSONObject(snap.toString()).apply { remove("databaseBytes") }
                        clean.put(k, stripped)
                        if (k == "all-time" || baseRecords == 0L) {
                            baseRecords = maxOf(baseRecords, stripped.optLong("recordCount"))
                        }
                    }
                }
                if (clean.length() > 0) {
                    importedBaseByRange = clean
                    baseToPersist = clean.toString()
                    importedCount += baseRecords
                }
            }
            revision++
            persistLocked()
        }
        baseToPersist?.let { payload ->
            writeExecutor.execute {
                runCatching { writeFileAtomically(importedBaseFile, payload.toByteArray(Charsets.UTF_8)) }
            }
        }
        return importedCount
    }

    private fun importExportSessionLocked(o: JSONObject, existingKeys: HashSet<String>): Boolean {
        val providerId = o.optString("providerId").trim().lowercase(Locale.ROOT)
        if (providerId !in setOf("netease", "kugou")) return false
        val songId = o.optString("trackId").ifBlank { o.optString("songId") }.trim()
        val listenedMs = o.optLong("listenedMs", 0L)
        val timestampMs = o.optLong("endedAtMs", o.optLong("timestampMs", 0L))
        if (songId.isBlank() || listenedMs <= 0L || timestampMs <= 0L) return false
        val clampedMs = listenedMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val pCode = encodeProvider(providerId)
        val dedupKey = "$pCode|${songId.lowercase(Locale.ROOT)}|$timestampMs|$clampedMs"
        if (!existingKeys.add(dedupKey)) return false

        val display = o.optJSONObject("display")
        val title = display?.optString("title").orEmpty().ifBlank { o.optString("title").ifBlank { songId } }
        val albumId = display?.optString("albumId").orEmpty().ifBlank { o.optString("albumId") }.takeUnless { it == "null" }.orEmpty()
        val albumName = display?.optString("albumTitle").orEmpty().ifBlank { o.optString("albumName") }
        val artistsArr = display?.optJSONArray("artists")
        val artistId = artistsArr?.optJSONObject(0)?.optString("id").orEmpty().ifBlank { o.optString("artistId") }
        val artistNames = buildList {
            if (artistsArr != null) {
                for (i in 0 until artistsArr.length()) {
                    val name = artistsArr.optJSONObject(i)?.optString("name").orEmpty()
                    if (name.isNotBlank()) add(name)
                }
            }
        }.joinToString(" / ").ifBlank { o.optString("artistName") }
        val outcome = o.optString("outcome")
        val completed = outcome == "completed" || o.optBoolean("completed", false)
        val quality = o.optString("resolvedQuality")
            .ifBlank { o.optString("requestedQuality") }
            .ifBlank { o.optString("quality", "automatic") }
            .ifBlank { "automatic" }
        val idx = internTrackLocked(providerId, songId, title, artistId, artistNames, albumId, albumName)
        sessions.add(CompactSession(idx, timestampMs, clampedMs, packFlags(completed, encodeQuality(quality))))
        return true
    }

    fun mergeExportFile(
        target: File,
        baseResult: JSONObject,
        range: String,
        format: String,
        baseSnapshot: JSONObject? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): JSONObject {
        val cutoff = rangeCutoffMs(range, nowMs)
        val (trackSnap, filtered) = synchronized(lock) {
            tracks.toList() to sessions.filter { it.timestampMs >= cutoff && it.trackIdx in tracks.indices }
        }
        if (filtered.isEmpty() || !target.isFile) return baseResult

        val baseCount = baseResult.optLong("sessionCount", 0L).coerceAtLeast(0L)
        return runCatching {
            when (format.lowercase(Locale.ROOT)) {
                "json" -> {
                    val doc = JSONObject(target.readText(Charsets.UTF_8))
                    val baseStats = doc.optJSONObject("statistics") ?: JSONObject()
                    val mergedStats = mergeInto(baseStats, range, nowMs)
                    val exportedSessions = doc.optJSONArray("sessions") ?: JSONArray()
                    filtered.forEachIndexed { idx, s -> exportedSessions.put(toExportJson(trackSnap[s.trackIdx], s, idx)) }
                    doc.put("schemaVersion", doc.optInt("schemaVersion", 2))
                        .put("statistics", mergedStats)
                        .put("sessions", exportedSessions)
                    val payload = doc.toString().toByteArray(Charsets.UTF_8)
                    writeFileAtomically(target, payload)
                    JSONObject(baseResult.toString())
                        .put("path", target.absolutePath)
                        .put("bytes", payload.size.toLong())
                        .put("sessionCount", exportedSessions.length().toLong())
                }
                "csv" -> {
                    val existingLines = target.readLines(Charsets.UTF_8).toMutableList()
                    if (existingLines.isEmpty()) {
                        existingLines += CSV_HEADER
                    }
                    if (baseSnapshot != null) {
                        val merged = mergeInto(baseSnapshot, range, nowMs)
                        val summaryRow = buildCsvSummaryRow(merged)
                        if (existingLines.size >= 2 && existingLines[1].startsWith("summary,")) {
                            existingLines[1] = summaryRow
                        } else {
                            existingLines.add(1, summaryRow)
                        }
                    }
                    filtered.forEachIndexed { idx, s -> existingLines += toCsvRow(trackSnap[s.trackIdx], s, idx) }
                    val payload = existingLines.joinToString("\n").toByteArray(Charsets.UTF_8)
                    writeFileAtomically(target, payload)
                    JSONObject(baseResult.toString())
                        .put("path", target.absolutePath)
                        .put("bytes", payload.size.toLong())
                        .put("sessionCount", baseCount + filtered.size)
                }
                else -> baseResult
            }
        }.getOrDefault(baseResult)
    }

    private fun toExportJson(meta: TrackMeta, s: CompactSession, index: Int): JSONObject {
        val provId = meta.providerId
        val artistsArr = JSONArray()
        if (meta.artistName.isNotBlank()) {
            meta.artistName.split(" / ").filter(String::isNotBlank).forEach { name ->
                artistsArr.put(JSONObject().put("id", meta.artistId).put("name", name))
            }
        }
        val display = JSONObject()
            .put("title", meta.title)
            .put("albumId", meta.albumId.ifBlank { JSONObject.NULL })
            .put("albumTitle", meta.albumName)
            .put("artists", artistsArr)
        val q = s.quality
        return JSONObject()
            .put("sessionId", "$provId-${s.timestampMs}-$index")
            .put("providerId", provId)
            .put("profileId", "default")
            .put("trackId", meta.songId)
            .put("display", display)
            .put("startedAtMs", (s.timestampMs - s.listenedMs.toLong()).coerceAtLeast(0L))
            .put("endedAtMs", s.timestampMs)
            .put("listenedMs", s.listenedMs.toLong())
            .put("playableDurationMs", JSONObject.NULL)
            .put("outcome", if (s.completed) "completed" else "qualified")
            .put("sourceContext", "local")
            .put("requestedQuality", q)
            .put("resolvedQuality", q)
            .put("preview", false)
            .put("errorCode", JSONObject.NULL)
            .put("updatedAtMs", s.timestampMs)
    }

    private fun toCsvRow(meta: TrackMeta, s: CompactSession, index: Int): String {
        val provId = meta.providerId
        val q = s.quality
        return listOf(
            "session",
            "$provId-${s.timestampMs}-$index",
            provId,
            "default",
            meta.songId,
            meta.title,
            meta.albumId,
            meta.albumName,
            meta.artistName,
            (s.timestampMs - s.listenedMs.toLong()).coerceAtLeast(0L).toString(),
            s.timestampMs.toString(),
            s.listenedMs.toString(),
            "",
            if (s.completed) "completed" else "qualified",
            "local",
            q,
            q,
            "false",
            "",
            "",
            "",
            "",
            "",
            "",
        ).joinToString(",", transform = ::csvCell)
    }

    private fun buildCsvSummaryRow(snapshot: JSONObject): String {
        val plays = snapshot.optLong("qualifiedPlayCount").coerceAtLeast(0L)
        val completed = snapshot.optLong("completedCount").coerceAtLeast(0L)
        val skipped = (plays - completed).coerceAtLeast(0L)
        return listOf(
            "summary", "", "", "", "", "", "", "", "", "", "", "", "", "", "", "", "", "", "",
            snapshot.optLong("qualifiedListeningMs").coerceAtLeast(0L).toString(),
            plays.toString(),
            completed.toString(),
            skipped.toString(),
            snapshot.optDouble("skipRate", 0.0).takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)?.toString() ?: "0.0",
        ).joinToString(",", transform = ::csvCell)
    }

    private fun csvCell(value: String): String =
        if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + value.replace("\"", "\"\"") + "\""
        } else value

    private fun writeFileAtomically(target: File, payload: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            tmp.writeBytes(payload)
            if (!tmp.renameTo(target)) {
                target.writeBytes(payload)
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private fun rangeCutoffMs(range: String, nowMs: Long): Long = when (range) {
        "7-days" -> nowMs - 7L * DAY_MS
        "30-days" -> nowMs - 30L * DAY_MS
        "365-days" -> nowMs - 365L * DAY_MS
        else -> 0L
    }

    private fun load() {
        var migratedFromLegacy = false
        synchronized(lock) {
            if (importedBaseFile.isFile) {
                runCatching { JSONObject(importedBaseFile.readText(Charsets.UTF_8)) }.getOrNull()?.let { obj ->
                    var strippedAny = false
                    obj.keys().forEach { k ->
                        val snap = obj.optJSONObject(k)
                        if (snap != null && snap.has("databaseBytes")) {
                            snap.remove("databaseBytes")
                            strippedAny = true
                        }
                    }
                    importedBaseByRange = obj
                    if (strippedAny) {
                        val minified = obj.toString()
                        writeExecutor.execute {
                            runCatching { writeFileAtomically(importedBaseFile, minified.toByteArray(Charsets.UTF_8)) }
                        }
                    }
                }
            }
            if (!file.isFile) return
            val raw = runCatching { file.readText(Charsets.UTF_8).trim() }.getOrNull().orEmpty()
            if (raw.isEmpty()) return
            tracks.clear()
            trackIndexByKey.clear()
            sessions.clear()
            if (raw.startsWith("{")) {
                // Compact v2 normalized dictionary format.
                val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
                val tArr = root.optJSONArray("t")
                val sArr = root.optJSONArray("s")
                if (tArr != null) {
                    for (i in 0 until tArr.length()) {
                        val row = tArr.optJSONArray(i) ?: continue
                        val pCode = row.optInt(0, 0).toByte()
                        val songId = row.optString(1).trim()
                        if (songId.isBlank()) {
                            tracks.add(TrackMeta(pCode, "", "", "", "", "", ""))
                            continue
                        }
                        val meta = TrackMeta(
                            providerCode = pCode,
                            songId = songId,
                            title = row.optString(2),
                            artistId = row.optString(3),
                            artistName = row.optString(4),
                            albumId = row.optString(5),
                            albumName = row.optString(6),
                        )
                        trackIndexByKey[trackKey(pCode, songId)] = tracks.size
                        tracks.add(meta)
                    }
                }
                if (sArr != null) {
                    for (i in 0 until sArr.length()) {
                        val row = sArr.optJSONArray(i) ?: continue
                        val idx = row.optInt(0, -1)
                        val ts = row.optLong(1, 0L)
                        val ms = row.optLong(2, 0L)
                        if (idx !in tracks.indices || tracks[idx].songId.isBlank() || ts <= 0L || ms <= 0L) continue
                        val completed = row.optInt(3, 0) != 0
                        val qCode = row.optInt(4, 0)
                        sessions.add(
                            CompactSession(
                                trackIdx = idx,
                                timestampMs = ts,
                                listenedMs = ms.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                                flags = packFlags(completed, qCode),
                            ),
                        )
                    }
                }
            } else if (raw.startsWith("[")) {
                // Legacy v1 flat JSONArray format: normalize into deduplicated dictionary & auto-compact.
                val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val songId = o.optString("songId").trim()
                    val listenedMs = o.optLong("listenedMs", 0L)
                    val timestampMs = o.optLong("timestampMs", 0L)
                    if (songId.isBlank() || listenedMs <= 0L || timestampMs <= 0L) continue
                    val provId = o.optString("providerId").trim().lowercase(Locale.ROOT).ifBlank { DEFAULT_PROVIDER_ID }
                    val idx = internTrackLocked(
                        providerId = provId,
                        songId = songId,
                        title = o.optString("title"),
                        artistId = o.optString("artistId"),
                        artistName = o.optString("artistName"),
                        albumId = o.optString("albumId"),
                        albumName = o.optString("albumName"),
                    )
                    val flags = packFlags(
                        completed = o.optBoolean("completed", false),
                        qualityCode = encodeQuality(o.optString("quality", "automatic")),
                    )
                    sessions.add(
                        CompactSession(
                            trackIdx = idx,
                            timestampMs = timestampMs,
                            listenedMs = listenedMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                            flags = flags,
                        ),
                    )
                }
                migratedFromLegacy = true
            }
            trimAndCompactLocked()
            if (migratedFromLegacy && sessions.isNotEmpty()) {
                persistLocked()
            }
        }
    }

    /**
     * Synchronously drops unreferenced track metadata, rewrites `netease_local_stats.json` in
     * compact v2 tuple format, and removes stale temp files. Returns `(beforeBytes, afterBytes)`.
     */
    fun compactNow(): Pair<Long, Long> {
        val tmp = File(file.parentFile, file.name + ".tmp")
        val before = (if (file.isFile) file.length() else 0L) + (if (tmp.isFile) tmp.length() else 0L)
        val payload: String
        val shouldWrite: Boolean
        synchronized(lock) {
            val used = BooleanArray(tracks.size)
            for (s in sessions) {
                if (s.trackIdx in used.indices) used[s.trackIdx] = true
            }
            val nextTracks = mutableListOf<TrackMeta>()
            val nextIndexByKey = HashMap<String, Int>()
            val remap = IntArray(tracks.size) { -1 }
            for (i in tracks.indices) {
                if (!used[i]) continue
                val meta = tracks[i]
                remap[i] = nextTracks.size
                nextTracks.add(meta)
                nextIndexByKey[trackKey(meta.providerCode, meta.songId)] = remap[i]
            }
            val nextSessions = ArrayList<CompactSession>(sessions.size)
            for (s in sessions) {
                val mapped = if (s.trackIdx in remap.indices) remap[s.trackIdx] else -1
                if (mapped >= 0) nextSessions.add(s.copy(trackIdx = mapped))
            }
            tracks = nextTracks
            trackIndexByKey = nextIndexByKey
            sessions = nextSessions
            shouldWrite = nextSessions.isNotEmpty() || file.isFile
            writeGeneration.incrementAndGet()
            payload = serializeCompactV2(nextTracks, nextSessions)
        }
        try {
            if (shouldWrite) {
                file.parentFile?.mkdirs()
                tmp.writeText(payload, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(payload, Charsets.UTF_8)
                }
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
        val after = if (file.isFile) file.length() else 0L
        return before to after
    }

    private fun persistLocked() {
        val tracksSnap = tracks.toList()
        val sessionsSnap = sessions.toList()
        val gen = writeGeneration.incrementAndGet()
        writeExecutor.execute {
            if (writeGeneration.get() != gen) return@execute
            val payload = serializeCompactV2(tracksSnap, sessionsSnap)
            if (writeGeneration.get() != gen) return@execute
            val tmp = File(file.parentFile, file.name + ".tmp")
            try {
                file.parentFile?.mkdirs()
                tmp.writeText(payload, Charsets.UTF_8)
                if (writeGeneration.get() != gen) return@execute
                if (!tmp.renameTo(file)) {
                    file.writeText(payload, Charsets.UTF_8)
                }
            } catch (_: Exception) {
                // Keep in-memory state intact on transient storage failure.
            } finally {
                if (tmp.exists()) runCatching { tmp.delete() }
            }
        }
    }

    private fun serializeCompactV2(tracksSnap: List<TrackMeta>, sessionsSnap: List<CompactSession>): String {
        val sb = StringBuilder(tracksSnap.size * 64 + sessionsSnap.size * 26 + 32)
        sb.append("{\"v\":").append(COMPACT_SCHEMA_VERSION).append(",\"t\":[")
        for (i in tracksSnap.indices) {
            if (i > 0) sb.append(',')
            val m = tracksSnap[i]
            sb.append('[').append(m.providerCode.toInt()).append(',')
                .append(JSONObject.quote(m.songId)).append(',')
                .append(JSONObject.quote(m.title)).append(',')
                .append(JSONObject.quote(m.artistId)).append(',')
                .append(JSONObject.quote(m.artistName)).append(',')
                .append(JSONObject.quote(m.albumId)).append(',')
                .append(JSONObject.quote(m.albumName)).append(']')
        }
        sb.append("],\"s\":[")
        for (i in sessionsSnap.indices) {
            if (i > 0) sb.append(',')
            val s = sessionsSnap[i]
            sb.append('[').append(s.trackIdx).append(',')
                .append(s.timestampMs).append(',')
                .append(s.listenedMs).append(',')
                .append(if (s.completed) 1 else 0).append(',')
                .append(s.qualityCode).append(']')
        }
        sb.append("]}")
        return sb.toString()
    }

    companion object {
        private const val COMPACT_SCHEMA_VERSION = 2
        private const val DEFAULT_PROVIDER_ID = "netease"
        private const val PROVIDER_NETEASE: Byte = 0
        private const val PROVIDER_KUGOU: Byte = 1
        private const val PROVIDER_QQMUSIC: Byte = 2
        private const val MIN_RECORD_MS = 5_000L
        private const val QUALIFIED_PLAY_MS = 5_000L
        private const val MAX_SESSIONS = 5_000
        private const val DAY_MS = 24L * 60L * 60L * 1000L
        private const val CSV_HEADER =
            "recordType,sessionId,providerId,profileId,trackId,title,albumId,albumTitle,artists,startedAtMs,endedAtMs,listenedMs,playableDurationMs,outcome,sourceContext,requestedQuality,resolvedQuality,preview,errorCode,qualifiedListeningMs,qualifiedPlayCount,completedCount,skippedCount,skipRate"

        private val QUALITIES = arrayOf("automatic", "standard", "high", "lossless", "hi-res", "master")

        private fun encodeProvider(providerId: String): Byte = when {
            providerId.equals("kugou", ignoreCase = true) -> PROVIDER_KUGOU
            providerId.equals("qqmusic", ignoreCase = true) -> PROVIDER_QQMUSIC
            else -> PROVIDER_NETEASE
        }

        private fun decodeProvider(code: Byte): String = when (code) {
            PROVIDER_KUGOU -> "kugou"
            PROVIDER_QQMUSIC -> "qqmusic"
            else -> DEFAULT_PROVIDER_ID
        }

        private fun encodeQuality(quality: String): Int {
            val norm = quality.trim().lowercase(Locale.ROOT)
            val idx = QUALITIES.indexOf(norm)
            return if (idx >= 0) idx else 0
        }

        private fun decodeQuality(code: Int): String =
            QUALITIES.getOrElse(code) { "automatic" }

        private fun packFlags(completed: Boolean, qualityCode: Int): Byte =
            (((qualityCode and 0x0F) shl 1) or (if (completed) 1 else 0)).toByte()
    }
}
