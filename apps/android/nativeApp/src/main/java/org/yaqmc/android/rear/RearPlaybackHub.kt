package org.yaqmc.android.rear

import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.yaqmc.android.core.CoreManager
import org.yaqmc.android.media.shouldAcceptEngineSnapshot
import org.yaqmc.android.media.shouldAcceptSnapshotRevision
import org.yaqmc.android.nativeui.Lyrics
import org.yaqmc.android.nativeui.NativeModels
import org.yaqmc.android.nativeui.NativePlayback
import org.yaqmc.android.nativeui.PlayerState
import org.yaqmc.android.netease.NeteaseCoreBridge

/**
 * Process-wide live playback & lyrics bridge for [RearDisplayActivity].
 * Subscribes directly to [CoreManager] while the rear display is active so track switches,
 * lyrics + translations, and transport controls keep working across QQ Music, NetEase, and KuGou
 * even when the main screen (`display 0`) is locked or turned off.
 */
internal object RearPlaybackHub : CoreManager.Callback {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _player = MutableStateFlow(PlayerState())
    val player: StateFlow<PlayerState> = _player.asStateFlow()
    private val _lyrics = MutableStateFlow(Lyrics())
    val lyrics: StateFlow<Lyrics> = _lyrics.asStateFlow()

    @Volatile private var bridge: NeteaseCoreBridge? = null
    @Volatile private var attached = false
    @Volatile private var lastLyricsKey: Triple<String, String, String>? = null
    @Volatile private var lastSnapshotEngine: String = ""
    @Volatile private var lastSnapshotGeneration: Long = -1L
    @Volatile private var lastSnapshotRevision: Long = -1L
    private var lyricsJob: Job? = null

    fun attach(application: Application) {
        val core = bridge ?: NeteaseCoreBridge(application).also { bridge = it }
        if (!attached) {
            attached = true
            CoreManager.addCallback(this)
        }
        scope.launch {
            runCatching { core.objectResult("player_snapshot") }.getOrNull()?.let(::acceptSnapshot)
        }
    }

    fun detach() {
        if (attached) {
            attached = false
            CoreManager.removeCallback(this)
        }
        lyricsJob?.cancel()
        lyricsJob = null
    }

    fun command(method: String, params: JSONObject = JSONObject()) {
        val core = bridge ?: return
        scope.launch {
            val result = runCatching { core.invoke(method, params) }.getOrNull() as? JSONObject
            if (result != null && result.has("snapshotRevision")) {
                acceptSnapshot(result)
            }
        }
    }

    override fun onCoreResponse(id: Long, json: String) = Unit

    override fun onCoreEvent(sequence: Long, channel: String, json: String) {
        if (!attached || channel != "player://snapshot") return
        scope.launch {
            runCatching { JSONObject(json) }.getOrNull()?.let(::acceptSnapshot)
        }
    }

    private fun acceptSnapshot(value: JSONObject) {
        val owner = CoreManager.activeEngineOwner
        if (!shouldAcceptEngineSnapshot(value, owner)) return
        val engine = when (value.optString("engine")) {
            "netease" -> "netease"
            "kugou" -> "kugou"
            else -> "rust"
        }
        val rev = value.optLong("snapshotRevision", -1L)
        if (!shouldAcceptSnapshotRevision(
                engine = engine,
                generation = owner.generation,
                revision = rev,
                lastEngine = lastSnapshotEngine,
                lastGeneration = lastSnapshotGeneration,
                lastRevision = lastSnapshotRevision,
            )
        ) {
            return
        }
        if (rev >= 0L) {
            lastSnapshotEngine = engine
            lastSnapshotGeneration = owner.generation
            lastSnapshotRevision = rev
        }
        val decoded = NativePlayback.decode(value)
        _player.value = decoded
        val track = decoded.current
        val key = track?.let { Triple(it.providerId, it.profileId, it.id) }
        if (key != lastLyricsKey) {
            lastLyricsKey = key
            fetchLyrics(key)
        }
    }

    private fun fetchLyrics(key: Triple<String, String, String>?) {
        lyricsJob?.cancel()
        if (key == null) {
            _lyrics.value = Lyrics()
            return
        }
        val core = bridge ?: return
        _lyrics.value = Lyrics(songId = key.third)
        lyricsJob = scope.launch {
            try {
                val req = JSONObject()
                    .put("providerId", key.first)
                    .put("profileId", key.second)
                    .put("id", key.third)
                val doc = core.invoke("provider_lyrics", req) as? JSONObject ?: return@launch
                val parsed = withContext(Dispatchers.Default) { NativeModels.lyrics(doc) }
                if (lastLyricsKey == key) {
                    _lyrics.value = parsed
                }
            } catch (err: CancellationException) {
                throw err
            } catch (_: Exception) {
                // Keep rear display usable even if lyrics fail to fetch.
            }
        }
    }
}
