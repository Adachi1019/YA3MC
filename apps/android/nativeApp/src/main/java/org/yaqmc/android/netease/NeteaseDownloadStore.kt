package org.yaqmc.android.netease

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure-Kotlin offline download store for NetEase Cloud Music tracks.
 *
 * Files live under `filesDir/netease_downloads/<songId>.<ext>` using atomic `.tmp` writes
 * so playback never sees a truncated file. Metadata is persisted in `index.json`.
 */
internal class NeteaseDownloadStore(
    context: Context,
    private val client: NeteaseClient,
    private val http: OkHttpClient = defaultHttpClient(),
) {
    data class Entry(
        val songId: String,
        val fileName: String,
        val sizeBytes: Long,
        val quality: String,
        val level: String,
        val format: String,
        val br: Long,
        val downloadedAtMs: Long,
        val track: JSONObject,
    ) {
        val title: String get() = track.optString("title")
        val durationMs: Long get() = track.optLong("durationMs", 0L)
        val artists: String
            get() = track.optJSONArray("artists")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }
                    .joinToString(" / ")
            }.orEmpty()
        val artwork: String
            get() = track.optJSONObject("artwork")?.let { art ->
                art.optString("src").ifBlank { art.optString("url") }
            }.orEmpty()

        fun toJson(): JSONObject = JSONObject()
            .put("songId", songId)
            .put("fileName", fileName)
            .put("sizeBytes", sizeBytes)
            .put("quality", quality)
            .put("level", level)
            .put("format", format)
            .put("br", br)
            .put("downloadedAtMs", downloadedAtMs)
            .put("track", track)

        companion object {
            fun fromJson(obj: JSONObject): Entry? {
                val id = obj.optString("songId").trim()
                val fileName = obj.optString("fileName").trim()
                val track = obj.optJSONObject("track") ?: return null
                if (id.isBlank() || fileName.isBlank()) return null
                return Entry(
                    songId = id,
                    fileName = fileName,
                    sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                    quality = obj.optString("quality"),
                    level = obj.optString("level"),
                    format = obj.optString("format", "mp3"),
                    br = obj.optLong("br", 0L),
                    downloadedAtMs = obj.optLong("downloadedAtMs", 0L),
                    track = track,
                )
            }
        }
    }

    sealed interface Result {
        data class Downloaded(val entry: Entry) : Result
        data class Failed(val reason: String) : Result
    }

    data class BatchProgress(
        val completed: Int,
        val total: Int,
        val succeeded: Int,
        val skipped: Int,
        val failed: Int,
        val currentTitle: String,
    )

    private val dir = File(context.applicationContext.filesDir, "netease_downloads")
    private val indexFile = File(dir, "index.json")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val persistLock = Any()
    private var batchJob: Job? = null

    private val _entries = MutableStateFlow<Map<String, Entry>>(emptyMap())
    val entries: StateFlow<Map<String, Entry>> = _entries.asStateFlow()

    private val _downloadingIds = MutableStateFlow<Set<String>>(emptySet())
    val downloadingIds: StateFlow<Set<String>> = _downloadingIds.asStateFlow()

    private val _batchProgress = MutableStateFlow<BatchProgress?>(null)
    val batchProgress: StateFlow<BatchProgress?> = _batchProgress.asStateFlow()

    init {
        scope.launch { loadFromDisk() }
    }

    fun entry(songId: String): Entry? {
        val item = _entries.value[songId] ?: return null
        val file = File(dir, item.fileName)
        return if (file.isFile && file.length() > 0L) item else null
    }

    fun localFile(songId: String): File? {
        val item = _entries.value[songId] ?: return null
        val file = File(dir, item.fileName)
        return if (file.isFile && file.length() > 0L) file else null
    }

    fun totalBytes(): Long = _entries.value.values.sumOf { it.sizeBytes }

    fun sortedEntries(): List<Entry> = _entries.value.values.sortedByDescending { it.downloadedAtMs }

    fun startDownload(track: JSONObject, onComplete: (Result) -> Unit = {}) {
        val songId = track.optString("id").trim()
        if (songId.isBlank()) {
            onComplete(Result.Failed("无效的歌曲 ID"))
            return
        }
        val alreadyRunning = synchronized(lock) {
            if (songId in _downloadingIds.value) true else {
                _downloadingIds.update { it + songId }
                false
            }
        }
        if (alreadyRunning) return
        scope.launch {
            val result = runCatching { downloadBlocking(songId, track) }
                .getOrElse { Result.Failed(it.message.orEmpty().ifBlank { "下载失败" }) }
            synchronized(lock) { _downloadingIds.update { it - songId } }
            onComplete(result)
        }
    }

    /**
     * Downloads a list of NetEase tracks sequentially to avoid rate-limiting and CPU spikes.
     * Returns `(queuedCount, skippedCount)` immediately.
     */
    fun startBatchDownload(
        tracks: List<JSONObject>,
        onComplete: (BatchProgress) -> Unit = {},
    ): Pair<Int, Int> {
        val unique = linkedMapOf<String, JSONObject>()
        tracks.forEach { t ->
            val id = t.optString("id").trim()
            if (id.isNotBlank() && id !in unique) unique[id] = t
        }
        val toDownload = mutableListOf<JSONObject>()
        var skipped = 0
        unique.forEach { (id, t) ->
            if (entry(id) != null) skipped++ else toDownload += t
        }
        if (toDownload.isEmpty()) {
            return 0 to skipped
        }
        batchJob?.cancel()
        val total = toDownload.size
        batchJob = scope.launch {
            var completed = 0
            var succeeded = 0
            var failed = 0
            try {
                for ((idx, track) in toDownload.withIndex()) {
                    if (!isActive) break
                    val songId = track.optString("id").trim()
                    val title = track.optString("title").ifBlank { songId }
                    if (entry(songId) != null) {
                        skipped++
                        completed++
                        continue
                    }
                    _batchProgress.value = BatchProgress(completed, total, succeeded, skipped, failed, title)
                    val acquired = synchronized(lock) {
                        if (songId in _downloadingIds.value) false else {
                            _downloadingIds.update { it + songId }
                            true
                        }
                    }
                    if (!acquired) {
                        completed++
                        continue
                    }
                    val result = try {
                        runCatching { downloadBlocking(songId, track) }
                            .getOrElse { Result.Failed(it.message.orEmpty().ifBlank { "下载失败" }) }
                    } finally {
                        synchronized(lock) { _downloadingIds.update { it - songId } }
                    }
                    when (result) {
                        is Result.Downloaded -> succeeded++
                        is Result.Failed -> failed++
                    }
                    completed++
                    if (idx < toDownload.lastIndex && isActive) {
                        delay(150L)
                    }
                }
            } finally {
                val cancelled = !isActive
                val summary = BatchProgress(completed, total, succeeded, skipped, failed, "")
                _batchProgress.value = null
                if (!cancelled) {
                    onComplete(summary)
                }
            }
        }
        return total to skipped
    }

    fun cancelBatch() {
        batchJob?.cancel()
        batchJob = null
        _batchProgress.value = null
    }

    private suspend fun downloadBlocking(songId: String, track: JSONObject): Result {
        if (!dir.exists()) dir.mkdirs()
        val resolved = client.resolveSongUrl(songId, client.preferredQuality)
        val url = resolved.url
        if (url.isNullOrBlank()) {
            return Result.Failed(resolved.message.ifBlank { "无法获取下载地址" })
        }
        if (resolved.trial) {
            return Result.Failed("仅可试听，无法下载完整歌曲")
        }
        val ext = sanitizeExtension(resolved.format, url)
        val safeId = sanitizeFileName(songId)
        val fileName = "$safeId.$ext"
        val target = File(dir, fileName)
        val tmp = File(dir, "$fileName.tmp")
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", NeteaseClient.STREAM_USER_AGENT)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                return Result.Failed("下载失败 (HTTP ${resp.code})")
            }
            val body = resp.body ?: return Result.Failed("空响应")
            body.byteStream().use { input ->
                tmp.outputStream().buffered(32 * 1024).use { output ->
                    input.copyTo(output, bufferSize = 32 * 1024)
                }
            }
        }
        if (!tmp.isFile || tmp.length() <= 0L) {
            tmp.delete()
            return Result.Failed("下载文件为空")
        }
        // Replace any previous copy (for example after changing preferred quality).
        _entries.value[songId]?.let { old ->
            if (old.fileName != fileName) File(dir, old.fileName).delete()
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        val entry = Entry(
            songId = songId,
            fileName = fileName,
            sizeBytes = target.length(),
            quality = resolved.resolvedQuality,
            level = resolved.level,
            format = ext,
            br = resolved.br,
            downloadedAtMs = System.currentTimeMillis(),
            track = JSONObject(track.toString()),
        )
        synchronized(lock) {
            val next = _entries.value.toMutableMap().apply { put(songId, entry) }
            _entries.value = next
        }
        persistIndex()
        return Result.Downloaded(entry)
    }

    fun delete(songId: String) {
        val removed = synchronized(lock) {
            val next = _entries.value.toMutableMap()
            val item = next.remove(songId)
            _entries.value = next
            item
        } ?: return
        scope.launch {
            runCatching { File(dir, removed.fileName).delete() }
            persistIndex()
        }
    }

    fun clearAll() {
        val old = synchronized(lock) {
            val prev = _entries.value.values.toList()
            _entries.value = emptyMap()
            prev
        }
        scope.launch {
            old.forEach { runCatching { File(dir, it.fileName).delete() } }
            runCatching {
                dir.listFiles()?.forEach { file ->
                    if (file.name != indexFile.name) file.delete()
                }
            }
            persistIndex()
        }
    }

    private fun loadFromDisk() {
        if (!dir.exists()) return
        runCatching {
            dir.listFiles()?.forEach { file ->
                if (file.name.endsWith(".tmp")) file.delete()
            }
        }
        if (!indexFile.isFile) return
        val arr = runCatching { JSONArray(indexFile.readText()) }.getOrNull() ?: return
        val loaded = linkedMapOf<String, Entry>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val entry = Entry.fromJson(obj) ?: continue
            val file = File(dir, entry.fileName)
            if (file.isFile && file.length() > 0L) {
                loaded[entry.songId] = entry.copy(sizeBytes = file.length())
            }
        }
        synchronized(lock) {
            _entries.value = loaded
        }
    }

    private fun persistIndex() = synchronized(persistLock) {
        if (!dir.exists()) dir.mkdirs()
        val items = synchronized(lock) { _entries.value.values.toList() }
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        val payload = arr.toString()
        val tmp = File(dir, "index.json.tmp")
        runCatching {
            tmp.writeText(payload)
            if (!tmp.renameTo(indexFile)) {
                indexFile.writeText(payload)
                tmp.delete()
            }
        }
    }

    companion object {
        internal fun sanitizeFileName(raw: String): String =
            raw.replace(Regex("[^A-Za-z0-9_-]"), "_").trim('_').ifBlank { "track" }

        internal fun sanitizeExtension(format: String, url: String): String {
            val f = format.trim().lowercase()
            if (f in setOf("flac", "mp3", "m4a", "aac", "ogg", "wav", "ape")) return f
            val pathExt = url.substringBefore('?').substringAfterLast('.', "").lowercase()
            if (pathExt in setOf("flac", "mp3", "m4a", "aac", "ogg", "wav", "ape")) return pathExt
            return "mp3"
        }

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
