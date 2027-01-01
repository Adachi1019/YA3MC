package org.yaqmc.android.netease

import android.content.Context
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.yaqmc.android.core.CoreManager
import org.yaqmc.android.media.PlaybackService
import org.yaqmc.android.nativeui.CoreFailure
import org.yaqmc.android.nativeui.NativeCore
import org.yaqmc.android.nativeui.NativeCoreApi
import org.yaqmc.android.nativeui.NativePreferenceStore
import org.yaqmc.android.qq.QqQrLoginRuntime

/**
 * Hybrid [NativeCoreApi] routing `providerId == "netease"` requests and active NetEase playback
 * to our pure-Kotlin NetEase client & Media3 player while delegating everything else to Rust Core.
 */
internal class NeteaseCoreBridge(
    context: Context,
    private val delegate: NativeCoreApi = NativeCore(context),
) : NativeCoreApi {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("native-ui", Context.MODE_PRIVATE)
    private val switchSerial = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var rustRepeatEnsured = false

    init {
        NeteaseRuntime.ensureInitialized(appContext)
        org.yaqmc.android.kugou.KugouRuntime.ensureInitialized(appContext)
        restoreLastPlaybackIfNeeded()
    }

    private fun restoreLastPlaybackIfNeeded() {
        if (player.active || kugouPlayer.active) return
        val saved = org.yaqmc.android.media.PlaybackPersistence.loadLastPlayback(appContext)
        when (saved?.engine) {
            "kugou" -> kugouPlayer.restoreSavedState(saved.queue, saved.currentIndex, saved.positionMs, saved.mode)
            "netease" -> player.restoreSavedState(saved.queue, saved.currentIndex, saved.positionMs, saved.mode)
            // Rust Core restores its own persisted queue with snapshot.repeat verbatim (no RepeatMode::All
            // compensation in bootstrap.rs/player.rs), so mark it unverified for the first Rust command.
            else -> rustRepeatEnsured = false
        }
    }

    /**
     * Enforces the app's unified 3-mode contract on Rust Core:
     * - `repeat-one` keeps `RepeatMode::One`.
     * - Both `sequential` and `shuffle` ALWAYS use `RepeatMode::All` so queues loop the full list.
     *
     * Necessary because Rust Core's `set_primary_playback_mode` forces `RepeatMode::Off` and
     * `bootstrap.rs -> PlayerService::restore` restores `snapshot.repeat` verbatim.
     */
    private suspend fun ensureRustRepeatAllIfNeeded(
        currentSnapshot: JSONObject? = null,
        forceCheck: Boolean = false,
        modeOverride: String? = null,
    ): JSONObject? {
        if (!forceCheck && rustRepeatEnsured) return currentSnapshot
        val mode = modeOverride ?: org.yaqmc.android.media.PlaybackPersistence.loadMode(appContext)
        val desiredRepeat = if (mode == "repeat-one") "one" else "all"
        val currentRepeat = currentSnapshot?.optString("repeat")?.takeIf(String::isNotBlank)
        if (currentRepeat == desiredRepeat) {
            rustRepeatEnsured = true
            return currentSnapshot
        }
        val fixed = runCatching {
            delegate.invoke("player_set_repeat", JSONObject().put("mode", desiredRepeat), false) as? JSONObject
        }.getOrNull()
        rustRepeatEnsured = fixed != null
        return fixed ?: currentSnapshot
    }

    private val client: NeteaseClient get() = NeteaseRuntime.client
    private val player: NeteaseAudioPlayer get() = NeteaseRuntime.player
    private val kugouClient get() = org.yaqmc.android.kugou.KugouRuntime.client
    private val kugouPlayer get() = org.yaqmc.android.kugou.KugouRuntime.player

    override suspend fun invoke(method: String, params: JSONObject, host: Boolean): Any? {
        val providerId = params.optString("providerId")
        val isNetease = providerId == NeteaseClient.PROVIDER_ID
        val isKugou = providerId == org.yaqmc.android.kugou.KugouClient.PROVIDER_ID

        // Intercept mode updates so playback mode always persists across restarts for every engine.
        when (method) {
            "player_set_primary_playback_mode" -> {
                org.yaqmc.android.media.PlaybackPersistence.saveMode(appContext, params.optString("mode", "sequential"))
            }
            "player_set_repeat" -> {
                val r = params.optString("mode", "off")
                val cur = org.yaqmc.android.media.PlaybackPersistence.loadMode(appContext)
                val mode = when (r) {
                    "one" -> "repeat-one"
                    // Preserve shuffle when enforcing/receiving repeat-all so shuffle never degrades to sequential.
                    "all" -> if (cur == "shuffle") "shuffle" else "repeat-all"
                    else -> if (cur == "shuffle") "shuffle" else "sequential"
                }
                org.yaqmc.android.media.PlaybackPersistence.saveMode(appContext, mode)
            }
            "player_set_shuffle" -> {
                val enabled = params.optBoolean("enabled", false)
                val cur = org.yaqmc.android.media.PlaybackPersistence.loadMode(appContext)
                val mode = if (enabled) "shuffle" else if (cur == "shuffle") "sequential" else cur
                org.yaqmc.android.media.PlaybackPersistence.saveMode(appContext, mode)
            }
        }

        // Switch ownership between NetEase, KuGou, and QQ Music playback engines cleanly.
        if (method == "player_play_tracks") {
            val mySwitch = switchSerial.incrementAndGet()
            val request = params.optJSONObject("request") ?: JSONObject()
            val tracks = request.optJSONArray("tracks") ?: JSONArray()
            val firstProvider = tracks.optJSONObject(0)?.optJSONObject("provider")?.optString("providerId").orEmpty()
            val savedMode = org.yaqmc.android.media.PlaybackPersistence.loadMode(appContext)
            if (firstProvider == NeteaseClient.PROVIDER_ID) {
                kugouPlayer.deactivate()
                preparePlaybackFocus(method)
                if (switchSerial.get() != mySwitch) return player.snapshot()
                val startAt = request.optString("startAtId").takeIf(String::isNotBlank)
                val shuffle = if (request.has("shuffle")) request.optBoolean("shuffle") else null
                return player.playTracks(tracks, startAt, shuffle)
            } else if (firstProvider == org.yaqmc.android.kugou.KugouClient.PROVIDER_ID) {
                player.deactivate()
                preparePlaybackFocus(method)
                if (switchSerial.get() != mySwitch) return kugouPlayer.snapshot()
                val startAt = request.optString("startAtId").takeIf(String::isNotBlank)
                val shuffle = if (request.has("shuffle")) request.optBoolean("shuffle") else null
                return kugouPlayer.playTracks(tracks, startAt, shuffle)
            } else {
                player.deactivate()
                kugouPlayer.deactivate()
                if (CoreManager.activeEngineOwner.engine != CoreManager.PlaybackEngine.RUST) {
                    CoreManager.switchPlaybackEngine(CoreManager.PlaybackEngine.RUST)
                }
                val result = delegate.invoke(method, params, host)
                if (switchSerial.get() != mySwitch) return result
                // Reapply playback mode on Rust Core, respecting an explicit request.shuffle flag
                // (e.g. clicking "Shuffle Play" on a playlist while savedMode was sequential).
                val explicitShuffle = if (request.has("shuffle")) request.optBoolean("shuffle") else null
                val effectiveMode = when {
                    explicitShuffle == true -> "shuffle"
                    explicitShuffle == false -> "sequential"
                    else -> savedMode
                }
                if (explicitShuffle != null) {
                    org.yaqmc.android.media.PlaybackPersistence.saveMode(appContext, effectiveMode)
                }
                val (o, r) = org.yaqmc.android.media.PlaybackPersistence.splitMode(effectiveMode)
                rustRepeatEnsured = false
                when {
                    r == "one" -> runCatching { delegate.invoke("player_set_primary_playback_mode", JSONObject().put("mode", "repeat-one"), false) }
                    o == "shuffle" -> {
                        runCatching { delegate.invoke("player_set_primary_playback_mode", JSONObject().put("mode", "shuffle"), false) }
                        runCatching { delegate.invoke("player_set_repeat", JSONObject().put("mode", "all"), false) }
                    }
                    else -> {
                        runCatching { delegate.invoke("player_set_primary_playback_mode", JSONObject().put("mode", "sequential"), false) }
                        runCatching { delegate.invoke("player_set_repeat", JSONObject().put("mode", "all"), false) }
                    }
                }
                rustRepeatEnsured = true
                return result
            }
        }
        if (method == "continuation_start") {
            switchSerial.incrementAndGet()
            player.deactivate()
            kugouPlayer.deactivate()
            if (CoreManager.activeEngineOwner.engine != CoreManager.PlaybackEngine.RUST) {
                CoreManager.switchPlaybackEngine(CoreManager.PlaybackEngine.RUST)
            }
            rustRepeatEnsured = false
            val result = delegate.invoke(method, params, host)
            ensureRustRepeatAllIfNeeded(forceCheck = true)
            return result
        }

        if (kugouPlayer.active) {
            if (PlaybackService.isPlaybackStartMethod(method)) {
                preparePlaybackFocus(method)
            }
            when (method) {
                "player_snapshot" -> return kugouPlayer.snapshot()
                "player_play" -> return kugouPlayer.play()
                "player_pause" -> return kugouPlayer.pause()
                "player_toggle" -> return kugouPlayer.toggle()
                "player_stop" -> return kugouPlayer.stop()
                "player_next" -> return kugouPlayer.next()
                "player_previous" -> return kugouPlayer.previous()
                "player_seek" -> return kugouPlayer.seek(params.optLong("positionMs", 0L))
                "player_play_queue_entry" -> return kugouPlayer.playEntry(params.optString("entryId"))
                "player_play_from_queue" -> return kugouPlayer.playFromQueue(params.optInt("index", 0))
                "player_play_next_queue_entry" -> return kugouPlayer.playNextEntry(params.optString("entryId"))
                "player_remove_queue_entry" -> return kugouPlayer.removeEntry(params.optString("entryId"))
                "player_reorder_queue_entry" -> return kugouPlayer.reorderEntry(params.optString("entryId"), params.optInt("targetIndex", 0))
                "player_set_repeat" -> return kugouPlayer.setRepeat(params.optString("mode", "off"))
                "player_set_shuffle" -> return kugouPlayer.setShuffle(params.optBoolean("enabled", false))
                "player_set_primary_playback_mode" -> return kugouPlayer.setPrimaryMode(params.optString("mode", "sequential"))
                "player_set_volume" -> return kugouPlayer.setVolume(params.optDouble("volume", 1.0).toFloat())
                "player_add_to_queue" -> {
                    val track = params.optJSONObject("track") ?: return kugouPlayer.snapshot()
                    val tProvider = track.optJSONObject("provider")?.optString("providerId").orEmpty()
                    if (tProvider != org.yaqmc.android.kugou.KugouClient.PROVIDER_ID) {
                        throw CoreFailure("queue.cross_provider", "暂不支持跨平台加入当前播放队列")
                    }
                    return kugouPlayer.addTrack(track)
                }
                "player_add_tracks_to_queue" -> {
                    val tracks = params.optJSONArray("tracks") ?: JSONArray()
                    if (tracks.length() == 0) return kugouPlayer.snapshot()
                    for (i in 0 until tracks.length()) {
                        val tProvider = tracks.optJSONObject(i)?.optJSONObject("provider")?.optString("providerId").orEmpty()
                        if (tProvider.isNotBlank() && tProvider != org.yaqmc.android.kugou.KugouClient.PROVIDER_ID) {
                            throw CoreFailure("queue.cross_provider", "暂不支持跨平台加入当前播放队列")
                        }
                    }
                    return kugouPlayer.addTracks(tracks)
                }
            }
        }

        if (player.active) {
            if (PlaybackService.isPlaybackStartMethod(method)) {
                preparePlaybackFocus(method)
            }
            when (method) {
                "player_snapshot" -> return player.snapshot()
                "player_play" -> return player.play()
                "player_pause" -> return player.pause()
                "player_toggle" -> return player.toggle()
                "player_stop" -> return player.stop()
                "player_next" -> return player.next()
                "player_previous" -> return player.previous()
                "player_seek" -> return player.seek(params.optLong("positionMs", 0L))
                "player_play_queue_entry" -> return player.playEntry(params.optString("entryId"))
                "player_play_from_queue" -> return player.playFromQueue(params.optInt("index", 0))
                "player_play_next_queue_entry" -> return player.playNextEntry(params.optString("entryId"))
                "player_remove_queue_entry" -> return player.removeEntry(params.optString("entryId"))
                "player_reorder_queue_entry" -> return player.reorderEntry(params.optString("entryId"), params.optInt("targetIndex", 0))
                "player_set_repeat" -> return player.setRepeat(params.optString("mode", "off"))
                "player_set_shuffle" -> return player.setShuffle(params.optBoolean("enabled", false))
                "player_set_primary_playback_mode" -> return player.setPrimaryMode(params.optString("mode", "sequential"))
                "player_set_volume" -> return player.setVolume(params.optDouble("volume", 1.0).toFloat())
                "player_add_to_queue" -> {
                    val track = params.optJSONObject("track") ?: return player.snapshot()
                    val tProvider = track.optJSONObject("provider")?.optString("providerId").orEmpty()
                    if (tProvider != NeteaseClient.PROVIDER_ID) {
                        throw CoreFailure("queue.cross_provider", "暂不支持跨平台加入当前播放队列")
                    }
                    return player.addTrack(track)
                }
                "player_add_tracks_to_queue" -> {
                    val tracks = params.optJSONArray("tracks") ?: JSONArray()
                    if (tracks.length() == 0) return player.snapshot()
                    for (i in 0 until tracks.length()) {
                        val tProvider = tracks.optJSONObject(i)?.optJSONObject("provider")?.optString("providerId").orEmpty()
                        if (tProvider.isNotBlank() && tProvider != NeteaseClient.PROVIDER_ID) {
                            throw CoreFailure("queue.cross_provider", "暂不支持跨平台加入当前播放队列")
                        }
                    }
                    return player.addTracks(tracks)
                }
            }
        }

        // Guard cross-provider queue additions when QQ Music (Rust Core) is the active player.
        if (!kugouPlayer.active && !player.active) {
            when (method) {
                "player_add_to_queue" -> {
                    val tProvider = params.optJSONObject("track")?.optJSONObject("provider")?.optString("providerId").orEmpty()
                    if (tProvider == NeteaseClient.PROVIDER_ID || tProvider == org.yaqmc.android.kugou.KugouClient.PROVIDER_ID) {
                        throw CoreFailure("queue.cross_provider", "暂不支持跨平台加入当前播放队列")
                    }
                }
                "player_add_tracks_to_queue" -> {
                    val tracks = params.optJSONArray("tracks") ?: JSONArray()
                    for (i in 0 until tracks.length()) {
                        val tProvider = tracks.optJSONObject(i)?.optJSONObject("provider")?.optString("providerId").orEmpty()
                        if (tProvider == NeteaseClient.PROVIDER_ID || tProvider == org.yaqmc.android.kugou.KugouClient.PROVIDER_ID) {
                            throw CoreFailure("queue.cross_provider", "暂不支持跨平台加入当前播放队列")
                        }
                    }
                }
            }
        }

        if (method == "statistics_snapshot") {
            val range = params.optString("range", "30-days")
            val base = (delegate.invoke(method, params, host) as? JSONObject) ?: JSONObject()
            return NeteaseRuntime.localStats.mergeInto(base, range)
        }
        if (method == "statistics_export_to") {
            val req = params.optJSONObject("request") ?: JSONObject()
            val range = req.optString("range", "30-days")
            val format = req.optString("format", "json").lowercase(java.util.Locale.ROOT)
            val path = req.optString("path")
            if (path.isBlank()) throw CoreFailure("statistics.export", "导出路径无效")
            val target = java.io.File(path)
            val rustResult = runCatching {
                delegate.invoke(method, params, true) as? JSONObject
            }.onFailure { err ->
                android.util.Log.w(
                    "StatsExport",
                    "rust export unavailable code=${(err as? CoreFailure)?.code} msg=${err.message}; using Kotlin export",
                )
            }.getOrNull()
            val baseSnapshot = runCatching {
                delegate.invoke("statistics_snapshot", JSONObject().put("range", range), false) as? JSONObject
            }.getOrNull() ?: JSONObject()
            val baseSnapshotsByRange = JSONObject().apply {
                listOf("7-days", "30-days", "365-days", "all-time").forEach { r ->
                    val snap = if (r == range) baseSnapshot else runCatching {
                        delegate.invoke("statistics_snapshot", JSONObject().put("range", r), false) as? JSONObject
                    }.getOrNull()
                    if (snap != null) put(r, snap)
                }
            }
            return if (rustResult != null && target.isFile) {
                NeteaseRuntime.localStats.mergeExportFile(
                    target = java.io.File(rustResult.optString("path").ifBlank { path }),
                    baseResult = rustResult,
                    range = range,
                    format = format,
                    baseSnapshot = baseSnapshot,
                )
            } else {
                NeteaseRuntime.localStats.writeStandaloneExport(
                    target = target,
                    baseSnapshot = baseSnapshot,
                    range = range,
                    format = format,
                    baseSnapshotsByRange = baseSnapshotsByRange,
                )
            }
        }
        if (method == "statistics_clear") {
            val result = delegate.invoke(method, params, host)
            NeteaseRuntime.localStats.clear()
            return result
        }

        if (isKugou) {
            return try {
                withContext(Dispatchers.IO) {
                    handleKugouMethod(method, params)
                }
            } catch (error: CoreFailure) {
                throw error
            } catch (error: Exception) {
                android.util.Log.e("KugouBridge", "method=$method failed", error)
                throw CoreFailure("kugou.error", error.message.orEmpty(), retryable = true)
            }
        }

        if (!isNetease) {
            if (method == "player_set_primary_playback_mode") {
                val requestedMode = params.optString("mode", "sequential")
                val primaryResult = delegate.invoke(method, params, host) as? JSONObject
                rustRepeatEnsured = false
                return if (requestedMode in setOf("sequential", "shuffle")) {
                    // Keep list looping enabled in both sequential and shuffle without a separate UI setting.
                    ensureRustRepeatAllIfNeeded(primaryResult, forceCheck = true, modeOverride = requestedMode)
                        ?: primaryResult
                } else {
                    rustRepeatEnsured = true
                    primaryResult
                }
            }
            if (method == "player_set_shuffle") {
                val shuffleResult = delegate.invoke(method, params, host) as? JSONObject
                val targetMode = if (params.optBoolean("enabled", false)) "shuffle" else "sequential"
                rustRepeatEnsured = false
                return ensureRustRepeatAllIfNeeded(shuffleResult, forceCheck = true, modeOverride = targetMode)
                    ?: shuffleResult
            }
            if (method == "player_set_repeat") {
                val requestedRepeat = params.optString("mode", "off")
                if (requestedRepeat == "off") {
                    // App's 3-mode UX always loops the full list in sequential/shuffle.
                    val fixed = delegate.invoke("player_set_repeat", JSONObject().put("mode", "all"), host)
                    rustRepeatEnsured = true
                    return fixed
                }
                val res = delegate.invoke(method, params, host)
                rustRepeatEnsured = true
                return res
            }
            if (method in setOf(
                    "player_snapshot",
                    "player_play",
                    "player_toggle",
                    "player_next",
                    "player_previous",
                    "player_play_queue_entry",
                    "player_play_from_queue",
                )
            ) {
                val res = delegate.invoke(method, params, host) as? JSONObject
                if (res != null && (!rustRepeatEnsured || method != "player_snapshot")) {
                    val expectedRepeat = if (org.yaqmc.android.media.PlaybackPersistence.loadMode(appContext) == "repeat-one") "one" else "all"
                    if (!rustRepeatEnsured || res.optString("repeat") != expectedRepeat) {
                        return ensureRustRepeatAllIfNeeded(res, forceCheck = true) ?: res
                    }
                }
                return res
            }
            if (providerId == "qqmusic") {
                val profileId = params.optString("profileId").ifBlank { "default" }
                val invokeRust: suspend (String, JSONObject, Boolean) -> JSONObject = { m, p, h ->
                    (delegate.invoke(m, p, h) as? JSONObject) ?: JSONObject()
                }
                when (method) {
                    "provider_account_snapshot" -> {
                        QqQrLoginRuntime.overlaySnapshot(providerId, profileId)?.let { return it }
                    }
                    "provider_auth_start" -> {
                        return if (!params.optBoolean("mobile", false)) {
                            QqQrLoginRuntime.start(providerId, profileId, invokeRust)
                        } else {
                            QqQrLoginRuntime.cancelAttempt(invokeRust, emitEvent = false)
                            delegate.invoke(method, params, host)
                        }
                    }
                    "provider_auth_refresh" -> {
                        if (QqQrLoginRuntime.hasOverlay(providerId, profileId)) {
                            return QqQrLoginRuntime.start(providerId, profileId, invokeRust)
                        }
                    }
                    "provider_auth_cancel" -> {
                        if (QqQrLoginRuntime.hasOverlay(providerId, profileId)) {
                            QqQrLoginRuntime.cancelAttempt(invokeRust, emitEvent = true)
                            return delegate.invoke("provider_account_snapshot", params, host)
                        }
                    }
                    "provider_auth_oauth_prepare", "provider_auth_phone_send" -> {
                        QqQrLoginRuntime.clear(emitEvent = false)
                    }
                    "provider_account_refresh", "provider_sign_out" -> {
                        QqQrLoginRuntime.cancelAttempt(invokeRust, emitEvent = false)
                    }
                }
            }
            return delegate.invoke(method, params, host)
        }

        return try {
            handleNeteaseMethod(method, params)
        } catch (error: CoreFailure) {
            throw error
        } catch (error: Exception) {
            throw CoreFailure("netease.error", error.message.orEmpty(), retryable = true)
        }
    }

    private suspend fun handleNeteaseMethod(method: String, params: JSONObject): Any? = when (method) {
        "provider_status" -> JSONObject()
            .put("providerId", NeteaseClient.PROVIDER_ID)
            .put("preferredQuality", client.preferredQuality)

        "provider_set_preferred_quality" -> {
            val quality = params.optString("quality", "automatic")
            client.preferredQuality = quality
            player.clearUrlCache()
            NativePreferenceStore.writeNeteasePreferredQuality(prefs, quality)
            JSONObject().put("preferredQuality", client.preferredQuality)
        }

        "provider_set_current_quality" -> {
            val quality = params.optString("quality", "automatic")
            player.setCurrentQuality(quality)
        }

        "provider_play_report" -> {
            if (params.has("enabled")) {
                val enabled = params.optBoolean("enabled", true)
                prefs.edit().putBoolean(NativePreferenceStore.NETEASE_PLAY_REPORT_ENABLED, enabled).apply()
            }
            val enabled = NativePreferenceStore.readNeteasePlayReportEnabled(prefs)
            JSONObject()
                .put("enabled", enabled)
                .put("reportStatus", client.lastScrobbleStatus)
                .put("lastErrorCode", client.lastScrobbleError)
        }

        "provider_account_snapshot" -> {
            if (client.session.hasLoginCookie() && !client.cachedLogin.loggedIn) {
                runCatching { client.getLoginInfo(forceRefresh = true) }
            }
            client.accountSnapshotJson()
        }

        "provider_account_refresh" -> {
            client.getLoginInfo(forceRefresh = true)
            val snap = client.accountSnapshotJson()
            CoreManager.emitExternalEvent("account://changed", snap.toString())
            snap
        }

        "provider_auth_start" -> {
            val snap = client.startQrLogin()
            CoreManager.emitExternalEvent("account://changed", snap.toString())
            NeteaseRuntime.startQrPolling()
            snap
        }

        "provider_auth_refresh" -> {
            val snap = client.startQrLogin()
            CoreManager.emitExternalEvent("account://changed", snap.toString())
            NeteaseRuntime.startQrPolling()
            snap
        }

        "provider_auth_cancel" -> {
            NeteaseRuntime.stopQrPolling()
            client.cancelQrLogin()
            val snap = client.accountSnapshotJson()
            CoreManager.emitExternalEvent("account://changed", snap.toString())
            snap
        }

        "provider_sign_out" -> {
            NeteaseRuntime.stopQrPolling()
            player.clearUrlCache()
            client.signOut()
            val snap = client.accountSnapshotJson()
            CoreManager.emitExternalEvent("account://changed", snap.toString())
            snap
        }

        "provider_search" -> client.search(
            query = params.optString("query"),
            kind = params.optString("kind", "song"),
            page = params.optInt("page", 1),
            limit = params.optInt("limit", 30),
        )

        "provider_song" -> client.songDetail(params.optString("id"))

        "provider_playlist" -> client.playlistDetail(params.optString("id"))

        "provider_account_playlists" -> client.userPlaylists(params.optInt("limit", 60))

        "provider_account_playlist_tracks" -> {
            val pl = params.optJSONObject("playlist") ?: JSONObject()
            val id = pl.optString("id").ifBlank { params.optString("id") }
            val cursor = if (params.isNull("cursor")) null else params.optString("cursor").takeIf(String::isNotBlank)
            val limit = params.optInt("limit", 50)
            client.playlistDetail(id, cursor = cursor, limit = limit)
        }

        "provider_favorite_songs" -> {
            val cursor = if (params.isNull("cursor")) null else params.optString("cursor").takeIf(String::isNotBlank)
            client.favoriteSongs(cursor = cursor, limit = params.optInt("limit", 50))
        }

        "provider_account_recently_played" -> client.recentlyPlayed(limit = 100)

        "provider_album" -> client.albumDetail(params.optString("id"))

        "provider_artist" -> client.artistDetail(params.optString("id"))

        "provider_artist_catalog" -> client.artistCatalog(
            id = params.optString("id"),
            kind = params.optString("kind", "song"),
            page = params.optInt("page", 1),
            limit = params.optInt("limit", 30),
        )

        "provider_lyrics" -> client.lyrics(params.optString("id"))

        "provider_comments" -> {
            val req = params.optJSONObject("request") ?: JSONObject()
            val cursor = if (req.isNull("cursor")) null else req.optString("cursor").takeIf(String::isNotBlank)
            client.comments(
                songId = req.optString("songId"),
                sort = req.optString("sort", "hot"),
                limit = req.optInt("limit", 20),
                cursor = cursor,
            )
        }

        "provider_comments_cancel" -> JSONObject()

        "provider_set_favorite" -> {
            val req = params.optJSONObject("request") ?: JSONObject()
            client.setSongFavorite(req.optString("trackId"), req.optBoolean("favorite", true))
        }

        "provider_add_playlist_track" -> {
            val req = params.optJSONObject("request") ?: JSONObject()
            client.mutatePlaylistTrack(req.optString("playlistId"), req.optString("trackId"), add = true)
        }

        "provider_remove_playlist_track" -> {
            val req = params.optJSONObject("request") ?: JSONObject()
            client.mutatePlaylistTrack(req.optString("playlistId"), req.optString("trackId"), add = false)
        }

        "provider_set_playlist_collected" -> {
            val req = params.optJSONObject("request") ?: JSONObject()
            client.collectPlaylist(req.optString("playlistId"), req.optBoolean("collected", true))
        }

        "provider_rename_playlist" -> {
            val req = params.optJSONObject("request") ?: JSONObject()
            client.renamePlaylist(req.optString("playlistId"), req.optString("title"))
        }

        "provider_delete_playlist" -> {
            val req = params.optJSONObject("request") ?: JSONObject()
            client.deletePlaylist(req.optString("playlistId"))
        }

        "catalog_share_song" -> {
            val id = params.optString("id")
            val song = client.songDetail(id)
            JSONObject()
                .put("providerId", NeteaseClient.PROVIDER_ID)
                .put("profileId", NeteaseClient.PROFILE_ID)
                .put("entityKind", "song")
                .put("entityId", id)
                .put("title", song.optString("title"))
                .put("canonicalHttpsUrl", "https://music.163.com/song?id=$id")
        }

        else -> delegate.invoke(method, params, false)
    }

    private suspend fun handleKugouMethod(method: String, params: JSONObject): Any? = when (method) {
        "provider_status" -> JSONObject()
            .put("providerId", org.yaqmc.android.kugou.KugouClient.PROVIDER_ID)
            .put("preferredQuality", kugouClient.preferredQuality)

        "provider_set_preferred_quality" -> {
            val quality = params.optString("quality", "automatic")
            kugouClient.preferredQuality = quality
            kugouPlayer.clearUrlCache()
            NativePreferenceStore.writeKugouPreferredQuality(prefs, quality)
            JSONObject().put("preferredQuality", kugouClient.preferredQuality)
        }

        "provider_set_current_quality" -> {
            val quality = params.optString("quality", "automatic")
            kugouPlayer.setCurrentQuality(quality)
        }

        "provider_play_report" -> {
            if (params.has("enabled")) {
                val enabled = params.optBoolean("enabled", true)
                prefs.edit().putBoolean(NativePreferenceStore.KUGOU_PLAY_REPORT_ENABLED, enabled).apply()
            }
            val enabled = NativePreferenceStore.readKugouPlayReportEnabled(prefs)
            JSONObject()
                .put("enabled", enabled)
                .put("reportStatus", kugouClient.lastScrobbleStatus)
                .put("lastErrorCode", kugouClient.lastScrobbleError)
        }

        "provider_account_snapshot" -> {
            if (kugouClient.session.hasLoginSession() && !kugouClient.cachedProfile.loggedIn) {
                runCatching { kugouClient.getUserInfo(forceRefresh = true) }
            }
            kugouClient.accountSnapshotJson()
        }

        "provider_account_refresh" -> {
            kugouClient.refreshToken()
            kugouClient.getUserInfo(forceRefresh = true)
            val snap = kugouClient.accountSnapshotJson()
            CoreManager.emitExternalEvent("account://changed", snap.toString())
            snap
        }

        "provider_auth_start", "provider_auth_refresh" -> {
            org.yaqmc.android.kugou.KugouRuntime.stopQrPolling()
            val snap = kugouClient.startQrLogin()
            CoreManager.emitExternalEvent("account://changed", snap.toString())
            org.yaqmc.android.kugou.KugouRuntime.startQrPolling()
            snap
        }

        "provider_auth_cancel" -> {
            org.yaqmc.android.kugou.KugouRuntime.stopQrPolling()
            kugouClient.cancelQrLogin()
            val snap = kugouClient.accountSnapshotJson()
            CoreManager.emitExternalEvent("account://changed", snap.toString())
            snap
        }

        "provider_sign_out" -> {
            org.yaqmc.android.kugou.KugouRuntime.stopQrPolling()
            kugouPlayer.clearUrlCache()
            kugouClient.signOut()
            val snap = kugouClient.accountSnapshotJson()
            CoreManager.emitExternalEvent("account://changed", snap.toString())
            snap
        }

        "provider_search" -> kugouClient.search(
            query = params.optString("query"),
            kind = params.optString("kind", "song"),
            page = params.optInt("page", 1),
            limit = params.optInt("limit", 30),
        )

        "provider_song" -> kugouClient.songDetail(params.optString("id"))

        "provider_playlist" -> kugouClient.playlistDetail(params.optString("id"))

        "provider_account_playlists" -> kugouClient.userPlaylists(params.optInt("limit", 50))

        "provider_account_playlist_tracks" -> {
            val pl = params.optJSONObject("playlist") ?: JSONObject()
            val id = pl.optString("id").ifBlank { params.optString("id") }
            val cursor = if (params.isNull("cursor")) null else params.optString("cursor").takeIf(String::isNotBlank)
            val limit = params.optInt("limit", 50)
            kugouClient.playlistDetail(id, cursor = cursor, limit = limit, summaryHint = pl.takeIf { it.length() > 0 })
        }

        "provider_favorite_songs" -> {
            val cursor = if (params.isNull("cursor")) null else params.optString("cursor").takeIf(String::isNotBlank)
            kugouClient.favoriteSongs(cursor = cursor, limit = params.optInt("limit", 50))
        }

        "provider_account_recently_played" -> kugouClient.recentlyPlayed()

        "provider_lyrics" -> kugouClient.lyrics(params.optString("id"))

        "provider_comments" -> {
            val req = params.optJSONObject("request") ?: JSONObject()
            val cursor = if (req.isNull("cursor")) null else req.optString("cursor").takeIf(String::isNotBlank)
            kugouClient.comments(
                mixsongid = req.optString("songId"),
                sort = req.optString("sort", "hot"),
                limit = req.optInt("limit", 20),
                cursor = cursor,
            )
        }

        "provider_comments_cancel" -> JSONObject()

        "provider_set_favorite" -> {
            val req = params.optJSONObject("request") ?: JSONObject()
            kugouClient.setSongFavorite(req.optString("trackId"), req.optBoolean("favorite", true))
        }

        "provider_add_playlist_track" -> {
            val req = params.optJSONObject("request") ?: JSONObject()
            kugouClient.mutatePlaylistTrack(req.optString("playlistId"), req.optString("trackId"), add = true)
        }

        "provider_remove_playlist_track" -> {
            val req = params.optJSONObject("request") ?: JSONObject()
            kugouClient.mutatePlaylistTrack(req.optString("playlistId"), req.optString("trackId"), add = false)
        }

        "provider_set_playlist_collected" -> {
            val req = params.optJSONObject("request") ?: JSONObject()
            kugouClient.collectPlaylist(req.optString("playlistId"), req.optBoolean("collected", true))
        }

        "provider_rename_playlist" -> {
            val req = params.optJSONObject("request") ?: JSONObject()
            kugouClient.renamePlaylist(req.optString("playlistId"), req.optString("title"))
        }

        "provider_delete_playlist" -> {
            val req = params.optJSONObject("request") ?: JSONObject()
            kugouClient.deletePlaylist(req.optString("playlistId"))
        }

        "catalog_share_song" -> {
            val id = params.optString("id")
            kugouClient.shareSong(id)
        }

        else -> delegate.invoke(method, params, false)
    }

    private suspend fun preparePlaybackFocus(method: String) {
        suspendCancellableCoroutine { continuation ->
            PlaybackService.prepareRendererPlayback(appContext, method) { allowed, _ ->
                if (!continuation.isActive) return@prepareRendererPlayback
                if (allowed) continuation.resume(Unit)
                else continuation.resumeWithException(CoreFailure("audio.focus", "无法获得音频焦点，请稍后重试"))
            }
        }
    }
}
