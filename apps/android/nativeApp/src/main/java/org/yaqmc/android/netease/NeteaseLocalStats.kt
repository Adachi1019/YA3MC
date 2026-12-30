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
    private var sessions: MutableList<Session> = mutableListOf()
    private var importedBaseByRange: JSONObject = JSONObject()

    private data class Session(
        val providerId: String,
        val timestampMs: Long,
        val songId: String,
        val title: String,
        val subtitle: String,
        val artistId: String,
        val artistName: String,
        val albumId: String,
        val albumName: String,
        val listenedMs: Long,
        val completed: Boolean,
        val quality: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("providerId", providerId)
            .put("timestampMs", timestampMs)
            .put("songId", songId)
            .put("title", title)
            .put("subtitle", subtitle)
            .put("artistId", artistId)
            .put("artistName", artistName)
            .put("albumId", albumId)
            .put("albumName", albumName)
            .put("listenedMs", listenedMs)
            .put("completed", completed)
            .put("quality", quality)

        companion object {
            fun fromJson(o: JSONObject): Session? {
                val songId = o.optString("songId").trim()
                val listenedMs = o.optLong("listenedMs", 0L)
                val timestampMs = o.optLong("timestampMs", 0L)
                if (songId.isBlank() || listenedMs <= 0L || timestampMs <= 0L) return null
                val providerId = o.optString("providerId").trim().lowercase(Locale.ROOT).ifBlank { DEFAULT_PROVIDER_ID }
                return Session(
                    providerId = providerId,
                    timestampMs = timestampMs,
                    songId = songId,
                    title = o.optString("title"),
                    subtitle = o.optString("subtitle"),
                    artistId = o.optString("artistId"),
                    artistName = o.optString("artistName"),
                    albumId = o.optString("albumId"),
                    albumName = o.optString("albumName"),
                    listenedMs = listenedMs,
                    completed = o.optBoolean("completed", false),
                    quality = o.optString("quality", "automatic").ifBlank { "automatic" },
                )
            }
        }
    }

    init {
        load()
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
        val subtitle = listOf(artistNames, albumName).filter(String::isNotBlank).joinToString(" · ")

        val entry = Session(
            providerId = normalizedProvider,
            timestampMs = timestampMs,
            songId = songId,
            title = title,
            subtitle = subtitle,
            artistId = artistId,
            artistName = artistNames,
            albumId = albumId,
            albumName = albumName,
            listenedMs = listenedMs,
            completed = completed,
            quality = quality.ifBlank { "automatic" },
        )
        val newRev = synchronized(lock) {
            sessions.add(entry)
            if (sessions.size > MAX_SESSIONS) {
                sessions = sessions.takeLast(MAX_SESSIONS).toMutableList()
            }
            revision++
            persistLocked()
            revision
        }
        return newRev
    }

    fun clear() {
        val gen = synchronized(lock) {
            sessions.clear()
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

    fun mergeInto(base: JSONObject, range: String, nowMs: Long = System.currentTimeMillis()): JSONObject {
        val cutoff = rangeCutoffMs(range, nowMs)
        val (filtered, importedBase) = synchronized(lock) {
            val matched = sessions.filter { it.timestampMs >= cutoff }
            val imp = importedBaseByRange.optJSONObject(range)
                ?.let { JSONObject(it.toString()) }
                ?: if (range == "all-time") importedBaseByRange.optJSONObject("all-time")?.let { JSONObject(it.toString()) } else null
            matched to imp
        }
        val effectiveBase = if (importedBase != null && importedBase.optLong("recordCount") > 0L) {
            mergeSnapshots(base, importedBase)
        } else {
            base
        }
        if (filtered.isEmpty()) return effectiveBase

        val baseRecords = effectiveBase.optLong("recordCount").coerceAtLeast(0L)
        val baseListening = effectiveBase.optLong("qualifiedListeningMs").coerceAtLeast(0L)
        val basePlays = effectiveBase.optLong("qualifiedPlayCount").coerceAtLeast(0L)
        val baseCompleted = effectiveBase.optLong("completedCount").coerceAtLeast(0L)

        var neListening = 0L
        var nePlays = 0L
        var neCompleted = 0L

        val daily = linkedMapOf<Long, Long>()
        effectiveBase.optJSONArray("daily")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val rawDay = o.optLong("dayStartMs")
                if (rawDay <= 0L) continue
                // Normalize Rust Core's day bucket into local start-of-day so both providers merge into one bar per day.
                val day = startOfDayMs(rawDay)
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

        for (s in filtered) {
            neListening += s.listenedMs
            if (s.listenedMs >= QUALIFIED_PLAY_MS || s.completed) nePlays++
            if (s.completed) neCompleted++

            val dayStart = startOfDayMs(s.timestampMs)
            daily[dayStart] = (daily[dayStart] ?: 0L) + s.listenedMs

            val normalizedSongId = if (s.providerId == "kugou") s.songId.lowercase(Locale.ROOT) else s.songId
            val songKey = "${s.providerId}:$normalizedSongId"
            songs.getOrPut(songKey) { EntityAgg(s.songId, s.providerId, s.title, s.subtitle, 0L) }.ms += s.listenedMs

            if (s.artistName.isNotBlank()) {
                val aId = s.artistId.ifBlank { s.artistName }
                val artistKey = "${s.providerId}:$aId"
                artists.getOrPut(artistKey) { EntityAgg(aId, s.providerId, s.artistName, "", 0L) }.ms += s.listenedMs
            }
            if (s.albumName.isNotBlank()) {
                val albId = s.albumId.ifBlank { s.albumName }
                val albumKey = "${s.providerId}:$albId"
                albums.getOrPut(albumKey) { EntityAgg(albId, s.providerId, s.albumName, s.artistName, 0L) }.ms += s.listenedMs
            }

            qualities[s.quality] = (qualities[s.quality] ?: 0L) + s.listenedMs
            providers[s.providerId] = (providers[s.providerId] ?: 0L) + s.listenedMs
        }

        val totalPlays = basePlays + nePlays
        val totalCompleted = baseCompleted + neCompleted
        val skipRate = if (totalPlays > 0L) ((totalPlays - totalCompleted).coerceAtLeast(0L)).toDouble() / totalPlays.toDouble() else 0.0

        fun encodeEntities(map: Map<String, EntityAgg>): JSONArray = JSONArray().apply {
            map.values.sortedByDescending { it.ms }.take(20).forEach { e ->
                put(JSONObject()
                    .put("id", e.id)
                    .put("providerId", e.providerId)
                    .put("title", e.title)
                    .put("subtitle", e.subtitle)
                    .put("listenedMs", e.ms))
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
            put("recordCount", baseRecords + filtered.size)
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
            put(
                "databaseBytes",
                effectiveBase.optLong("databaseBytes") +
                    runCatching { file.length() }.getOrDefault(0L),
            )
        }
    }

    private fun mergeSnapshots(a: JSONObject, b: JSONObject): JSONObject {
        val daily = linkedMapOf<Long, Long>()
        fun addDaily(src: JSONObject) {
            src.optJSONArray("daily")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val rawDay = o.optLong("dayStartMs")
                    if (rawDay <= 0L) continue
                    val day = startOfDayMs(rawDay)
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
                    put(JSONObject()
                        .put("id", e.id)
                        .put("providerId", e.providerId)
                        .put("title", e.title)
                        .put("subtitle", e.subtitle)
                        .put("listenedMs", e.ms))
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
            put("databaseBytes", a.optLong("databaseBytes").coerceAtLeast(0L) + b.optLong("databaseBytes").coerceAtLeast(0L))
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
        val filtered = synchronized(lock) {
            sessions.filter { it.timestampMs >= cutoff }
        }
        val mergedStats = mergeInto(baseSnapshot, range, nowMs)
        val payload = when (format.lowercase(Locale.ROOT)) {
            "csv" -> buildString {
                append(CSV_HEADER)
                append('\n')
                append(buildCsvSummaryRow(mergedStats))
                filtered.forEachIndexed { idx, s ->
                    append('\n')
                    append(s.toCsvRow(idx))
                }
            }.toByteArray(Charsets.UTF_8)
            else -> {
                val exportedSessions = JSONArray()
                filtered.forEachIndexed { idx, s -> exportedSessions.put(s.toExportJson(idx)) }
                val root = JSONObject()
                    .put("schemaVersion", 2)
                    .put("range", range)
                    .put("statistics", mergedStats)
                    .put("sessions", exportedSessions)
                if (baseSnapshotsByRange != null && baseSnapshotsByRange.length() > 0) {
                    root.put("baseStatisticsByRange", baseSnapshotsByRange)
                }
                root.toString(2).toByteArray(Charsets.UTF_8)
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
            val existingKeys = sessions.mapTo(HashSet(sessions.size * 2)) {
                "${it.providerId}|${it.songId.lowercase(Locale.ROOT)}|${it.timestampMs}|${it.listenedMs}"
            }
            if (exportedSessions != null) {
                for (i in 0 until exportedSessions.length()) {
                    val o = exportedSessions.optJSONObject(i) ?: continue
                    val parsed = sessionFromExportJson(o) ?: continue
                    val key = "${parsed.providerId}|${parsed.songId.lowercase(Locale.ROOT)}|${parsed.timestampMs}|${parsed.listenedMs}"
                    if (existingKeys.add(key)) {
                        sessions.add(parsed)
                        importedCount++
                    }
                }
                sessions.sortBy { it.timestampMs }
                if (sessions.size > MAX_SESSIONS) {
                    sessions = sessions.takeLast(MAX_SESSIONS).toMutableList()
                }
            }
            if (byRange != null && byRange.length() > 0) {
                val clean = JSONObject()
                var baseRecords = 0L
                byRange.keys().forEach { k ->
                    val snap = byRange.optJSONObject(k) ?: return@forEach
                    if (snap.optLong("recordCount") > 0L) {
                        clean.put(k, snap)
                        if (k == "all-time" || baseRecords == 0L) {
                            baseRecords = maxOf(baseRecords, snap.optLong("recordCount"))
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

    private fun sessionFromExportJson(o: JSONObject): Session? {
        val providerId = o.optString("providerId").trim().lowercase(Locale.ROOT)
        if (providerId !in setOf("netease", "kugou")) return null
        val songId = o.optString("trackId").ifBlank { o.optString("songId") }.trim()
        val listenedMs = o.optLong("listenedMs", 0L)
        val timestampMs = o.optLong("endedAtMs", o.optLong("timestampMs", 0L))
        if (songId.isBlank() || listenedMs <= 0L || timestampMs <= 0L) return null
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
        val subtitle = listOf(artistNames, albumName).filter(String::isNotBlank).joinToString(" · ")
        val outcome = o.optString("outcome")
        val completed = outcome == "completed" || o.optBoolean("completed", false)
        val quality = o.optString("resolvedQuality")
            .ifBlank { o.optString("requestedQuality") }
            .ifBlank { o.optString("quality", "automatic") }
            .ifBlank { "automatic" }
        return Session(
            providerId = providerId,
            timestampMs = timestampMs,
            songId = songId,
            title = title,
            subtitle = subtitle,
            artistId = artistId,
            artistName = artistNames,
            albumId = albumId,
            albumName = albumName,
            listenedMs = listenedMs,
            completed = completed,
            quality = quality,
        )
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
        val filtered = synchronized(lock) {
            sessions.filter { it.timestampMs >= cutoff }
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
                    filtered.forEachIndexed { idx, s -> exportedSessions.put(s.toExportJson(idx)) }
                    doc.put("schemaVersion", doc.optInt("schemaVersion", 2))
                        .put("statistics", mergedStats)
                        .put("sessions", exportedSessions)
                    val payload = doc.toString(2).toByteArray(Charsets.UTF_8)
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
                    filtered.forEachIndexed { idx, s -> existingLines += s.toCsvRow(idx) }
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

    private fun Session.toExportJson(index: Int): JSONObject {
        val artistsArr = JSONArray()
        if (artistName.isNotBlank()) {
            artistName.split(" / ").filter(String::isNotBlank).forEach { name ->
                artistsArr.put(JSONObject().put("id", artistId).put("name", name))
            }
        }
        val display = JSONObject()
            .put("title", title)
            .put("albumId", albumId.ifBlank { JSONObject.NULL })
            .put("albumTitle", albumName)
            .put("artists", artistsArr)
        return JSONObject()
            .put("sessionId", "$providerId-$timestampMs-$index")
            .put("providerId", providerId)
            .put("profileId", "default")
            .put("trackId", songId)
            .put("display", display)
            .put("startedAtMs", (timestampMs - listenedMs).coerceAtLeast(0L))
            .put("endedAtMs", timestampMs)
            .put("listenedMs", listenedMs)
            .put("playableDurationMs", JSONObject.NULL)
            .put("outcome", if (completed) "completed" else "qualified")
            .put("sourceContext", "local")
            .put("requestedQuality", quality)
            .put("resolvedQuality", quality)
            .put("preview", false)
            .put("errorCode", JSONObject.NULL)
            .put("updatedAtMs", timestampMs)
    }

    private fun Session.toCsvRow(index: Int): String = listOf(
        "session",
        "$providerId-$timestampMs-$index",
        providerId,
        "default",
        songId,
        title,
        albumId,
        albumName,
        artistName,
        (timestampMs - listenedMs).coerceAtLeast(0L).toString(),
        timestampMs.toString(),
        listenedMs.toString(),
        "",
        if (completed) "completed" else "qualified",
        "local",
        quality,
        quality,
        "false",
        "",
        "",
        "",
        "",
        "",
        "",
    ).joinToString(",", transform = ::csvCell)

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

    private fun startOfDayMs(ts: Long): Long = Calendar.getInstance().apply {
        timeInMillis = ts
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun load() {
        synchronized(lock) {
            if (importedBaseFile.isFile) {
                runCatching { JSONObject(importedBaseFile.readText(Charsets.UTF_8)) }.getOrNull()?.let {
                    importedBaseByRange = it
                }
            }
            if (!file.isFile) return
            val arr = runCatching { JSONArray(file.readText()) }.getOrNull() ?: return
            sessions.clear()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let(Session::fromJson)?.let(sessions::add)
            }
            if (sessions.size > MAX_SESSIONS) {
                sessions = sessions.takeLast(MAX_SESSIONS).toMutableList()
            }
        }
    }

    private fun persistLocked() {
        val arr = JSONArray()
        sessions.forEach { arr.put(it.toJson()) }
        val payload = arr.toString()
        val gen = writeGeneration.incrementAndGet()
        writeExecutor.execute {
            if (writeGeneration.get() != gen) return@execute
            val tmp = File(file.parentFile, file.name + ".tmp")
            try {
                file.parentFile?.mkdirs()
                tmp.writeText(payload)
                if (writeGeneration.get() != gen) return@execute
                if (!tmp.renameTo(file)) {
                    file.writeText(payload)
                }
            } catch (_: Exception) {
                // Keep in-memory state intact on transient storage failure.
            } finally {
                if (tmp.exists()) runCatching { tmp.delete() }
            }
        }
    }

    companion object {
        private const val DEFAULT_PROVIDER_ID = "netease"
        private const val MIN_RECORD_MS = 5_000L
        private const val QUALIFIED_PLAY_MS = 5_000L
        private const val MAX_SESSIONS = 5_000
        private const val DAY_MS = 24L * 60L * 60L * 1000L
        private const val CSV_HEADER =
            "recordType,sessionId,providerId,profileId,trackId,title,albumId,albumTitle,artists,startedAtMs,endedAtMs,listenedMs,playableDurationMs,outcome,sourceContext,requestedQuality,resolvedQuality,preview,errorCode,qualifiedListeningMs,qualifiedPlayCount,completedCount,skippedCount,skipRate"
    }
}
