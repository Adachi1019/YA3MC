package org.yaqmc.android.media

import android.content.Context
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

internal data class SavedPlaybackState(
    val engine: String,
    val queue: JSONArray,
    val currentIndex: Int,
    val positionMs: Long,
    val mode: String,
)

/**
 * Persists playback mode (sequential / shuffle / repeat-one / repeat-all) and the FULL
 * last-played queue, track, and position across app restarts.
 *
 * The queue is stored in a dedicated internal file (`filesDir/last_playback.json`) rather
 * than SharedPreferences so large playlists (1000+ tracks) persist without truncation and
 * without slowing down SharedPreferences reads. Writes happen only on meaningful transitions
 * (track change, pause, stop, background), never on periodic progress ticks.
 */
internal object PlaybackPersistence {
    private const val PREFS_NAME = "native-ui"
    private const val KEY_MODE = "persisted-playback-mode"
    private const val KEY_LEGACY_LAST_PLAYBACK = "persisted-last-playback"
    private const val FILE_NAME = "last_playback.json"
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val writeGeneration = AtomicLong(0L)

    val validModes = setOf("sequential", "shuffle", "repeat-one", "repeat-all")

    private fun stateFile(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    fun saveMode(context: Context, mode: String) {
        val normalized = mode.takeIf { it in validModes } ?: return
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, normalized)
            .apply()
    }

    fun loadMode(context: Context): String {
        val raw = runCatching {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_MODE, null)
        }.getOrNull()
        return raw?.takeIf { it in validModes } ?: "sequential"
    }

    fun deriveMode(orderMode: String, repeatMode: String): String = when {
        repeatMode == "all" -> "repeat-all"
        repeatMode == "one" -> "repeat-one"
        orderMode == "shuffle" -> "shuffle"
        else -> "sequential"
    }

    fun splitMode(mode: String): Pair<String, String> = when (mode) {
        "shuffle" -> "shuffle" to "off"
        "repeat-one" -> "sequential" to "one"
        "repeat-all" -> "sequential" to "all"
        else -> "sequential" to "off"
    }

    fun saveLastPlayback(
        context: Context,
        engine: String,
        tracks: List<JSONObject>,
        currentIndex: Int,
        positionMs: Long,
    ) {
        if (tracks.isEmpty() || currentIndex !in tracks.indices) return
        val appCtx = context.applicationContext
        val tracksSnapshot = tracks.toList()
        val pos = positionMs.coerceAtLeast(0L)
        val savedAt = System.currentTimeMillis()
        val gen = writeGeneration.incrementAndGet()
        ioExecutor.execute {
            if (writeGeneration.get() != gen) return@execute
            runCatching {
                val queue = JSONArray()
                tracksSnapshot.forEach { queue.put(it) }
                val payload = JSONObject()
                    .put("engine", engine)
                    .put("queue", queue)
                    .put("currentIndex", currentIndex)
                    .put("positionMs", pos)
                    .put("savedAtMs", savedAt)
                    .toString()
                val target = stateFile(appCtx)
                val tmp = File(appCtx.filesDir, "$FILE_NAME.tmp")
                tmp.writeText(payload, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(payload, Charsets.UTF_8)
                    tmp.delete()
                }
                // Drop legacy capped SharedPreferences entry if present.
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .remove(KEY_LEGACY_LAST_PLAYBACK)
                    .apply()
            }
        }
    }

    fun loadLastPlayback(context: Context): SavedPlaybackState? {
        val appCtx = context.applicationContext
        val raw = runCatching {
            val file = stateFile(appCtx)
            if (file.isFile) file.readText(Charsets.UTF_8)
            else appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LEGACY_LAST_PLAYBACK, null)
        }.getOrNull() ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            val engine = obj.optString("engine").takeIf { it in setOf("kugou", "netease", "rust") } ?: return null
            val queue = obj.optJSONArray("queue") ?: return null
            if (queue.length() == 0) return null
            val idx = obj.optInt("currentIndex", 0).coerceIn(0, queue.length() - 1)
            val pos = obj.optLong("positionMs", 0L).coerceAtLeast(0L)
            SavedPlaybackState(
                engine = engine,
                queue = queue,
                currentIndex = idx,
                positionMs = pos,
                mode = loadMode(appCtx),
            )
        }.getOrNull()
    }

    fun clearLastPlayback(context: Context) {
        val appCtx = context.applicationContext
        writeGeneration.incrementAndGet()
        ioExecutor.execute {
            runCatching { stateFile(appCtx).delete() }
            runCatching { File(appCtx.filesDir, "$FILE_NAME.tmp").delete() }
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_LEGACY_LAST_PLAYBACK)
                .apply()
        }
    }
}
