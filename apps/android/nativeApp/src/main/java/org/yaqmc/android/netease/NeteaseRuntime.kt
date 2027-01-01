package org.yaqmc.android.netease

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.yaqmc.android.core.CoreManager
import org.yaqmc.android.nativeui.NativePreferenceStore

/**
 * Process-wide holder for NetEase Cloud Music services (session, API client, scrobbler, ExoPlayer).
 * Wires `CoreManager.externalCommandHandler` so lockscreen, notification, Bluetooth, and Lyricon
 * work seamlessly for NetEase tracks alongside QQ Music.
 */
internal object NeteaseRuntime {
    @Volatile private var initialized = false
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var session: NeteaseSessionStore
        private set
    lateinit var client: NeteaseClient
        private set
    lateinit var scrobbler: NeteaseScrobbler
        private set
    lateinit var localStats: NeteaseLocalStats
        private set
    lateinit var downloads: NeteaseDownloadStore
        private set
    lateinit var player: NeteaseAudioPlayer
        private set

    private var qrPollJob: Job? = null

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences("native-ui", Context.MODE_PRIVATE)
            session = NeteaseSessionStore(AndroidNeteaseStorage(appCtx))
            client = NeteaseClient(session).apply {
                preferredQuality = NativePreferenceStore.readNeteasePreferredQuality(prefs)
            }
            scrobbler = NeteaseScrobbler(
                client = client,
                isEnabled = { NativePreferenceStore.readNeteasePlayReportEnabled(prefs) },
            )
            localStats = NeteaseLocalStats(appCtx)
            downloads = NeteaseDownloadStore(appCtx, client)
            player = NeteaseAudioPlayer(appCtx, client, scrobbler, localStats, downloads)

            org.yaqmc.android.kugou.KugouRuntime.ensureInitialized(appCtx, localStats)

            CoreManager.externalPositionProvider = {
                when {
                    org.yaqmc.android.kugou.KugouRuntime.player.active ->
                        org.yaqmc.android.kugou.KugouRuntime.player.currentPositionOrNull()
                    player.active -> player.currentPositionOrNull()
                    else -> null
                }
            }
            CoreManager.onForegroundChanged = { foreground ->
                if (foreground) {
                    player.resumeProgressUpdates()
                    org.yaqmc.android.kugou.KugouRuntime.player.resumeProgressUpdates()
                } else {
                    player.syncPositionNow()
                    org.yaqmc.android.kugou.KugouRuntime.player.syncPositionNow()
                }
            }
            CoreManager.externalCommandHandler = { method, paramsJson, onResponse ->
                handleExternalCommand(method, paramsJson, onResponse)
            }
            initialized = true
        }
    }

    fun startQrPolling() {
        qrPollJob?.cancel()
        qrPollJob = scope.launch {
            while (isActive) {
                delay(2_000L)
                val snap = client.pollQrLogin()
                val state = snap.optString("state")
                CoreManager.emitExternalEvent("account://changed", snap.toString())
                if (state in setOf("authenticated", "expired", "cancelled", "rejected")) {
                    break
                }
            }
        }
    }

    fun stopQrPolling() {
        qrPollJob?.cancel()
        qrPollJob = null
    }

    fun stopImmediatelyForTaskRemoval() {
        if (!initialized) return
        player.stopImmediatelyForTaskRemoval()
    }

    private fun handleExternalCommand(
        method: String,
        paramsJson: String,
        onResponse: ((String) -> Unit)?,
    ): Boolean {
        val params = runCatching { JSONObject(paramsJson) }.getOrElse { JSONObject() }
        // Intercept NetEase / KuGou lyric fetches coming from LyriconOutput.
        if (method == "provider_lyrics" && params.optString("providerId") == org.yaqmc.android.kugou.KugouClient.PROVIDER_ID) {
            scope.launch {
                val envelope = runCatching {
                    val result = org.yaqmc.android.kugou.KugouRuntime.client.lyrics(params.optString("id"))
                    JSONObject().put("ok", true).put("result", result)
                }.getOrElse { err ->
                    JSONObject().put("ok", false).put(
                        "error",
                        JSONObject().put("code", "kugou.error").put("message", err.message.orEmpty()),
                    )
                }
                onResponse?.invoke(envelope.toString())
            }
            return true
        }
        if (method == "provider_lyrics" && params.optString("providerId") == NeteaseClient.PROVIDER_ID) {
            scope.launch {
                val envelope = runCatching {
                    val result = client.lyrics(params.optString("id"))
                    JSONObject().put("ok", true).put("result", result)
                }.getOrElse { err ->
                    JSONObject().put("ok", false).put(
                        "error",
                        JSONObject().put("code", "netease.error").put("message", err.message.orEmpty()),
                    )
                }
                onResponse?.invoke(envelope.toString())
            }
            return true
        }
        if (org.yaqmc.android.kugou.KugouRuntime.player.active) {
            val kp = org.yaqmc.android.kugou.KugouRuntime.player
            val result: JSONObject = when (method) {
                "player_snapshot" -> kp.snapshot()
                "player_play" -> kp.play()
                "player_pause" -> kp.pause()
                "player_toggle" -> kp.toggle()
                "player_stop" -> kp.stop()
                "player_next" -> kp.next()
                "player_previous" -> kp.previous()
                "player_seek" -> kp.seek(params.optLong("positionMs", 0L))
                "player_set_repeat" -> kp.setRepeat(params.optString("mode", "off"))
                "player_set_shuffle" -> kp.setShuffle(params.optBoolean("enabled", false))
                "player_set_primary_playback_mode" -> kp.setPrimaryMode(params.optString("mode", "sequential"))
                "player_set_volume" -> kp.setVolume(params.optDouble("volume", 1.0).toFloat())
                else -> return false
            }
            onResponse?.invoke(JSONObject().put("ok", true).put("result", result).toString())
            return true
        }
        if (!player.active) return false
        val result: JSONObject = when (method) {
            "player_snapshot" -> player.snapshot()
            "player_play" -> player.play()
            "player_pause" -> player.pause()
            "player_toggle" -> player.toggle()
            "player_stop" -> player.stop()
            "player_next" -> player.next()
            "player_previous" -> player.previous()
            "player_seek" -> player.seek(params.optLong("positionMs", 0L))
            "player_set_repeat" -> player.setRepeat(params.optString("mode", "off"))
            "player_set_shuffle" -> player.setShuffle(params.optBoolean("enabled", false))
            "player_set_primary_playback_mode" -> player.setPrimaryMode(params.optString("mode", "sequential"))
            "player_set_volume" -> player.setVolume(params.optDouble("volume", 1.0).toFloat())
            else -> return false
        }
        onResponse?.invoke(JSONObject().put("ok", true).put("result", result).toString())
        return true
    }
}
