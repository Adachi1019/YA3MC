package org.yaqmc.android.nativeui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import org.yaqmc.android.BuildConfig
import org.yaqmc.android.update.AndroidUpdateChecker
import org.yaqmc.android.update.AndroidUpdateResult
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.yaqmc.android.core.CoreManager
import org.yaqmc.android.core.MobileLoginOwner
import org.yaqmc.android.core.MobileLoginPolicy
import org.yaqmc.android.R
import org.yaqmc.android.AndroidDiagnosticUploader
import org.yaqmc.android.DIAGNOSTIC_DESCRIPTION_MAX_BYTES
import org.yaqmc.android.DiagnosticUploadHttpError
import org.yaqmc.android.androidSupportDetails
import org.yaqmc.android.androidSupportText

internal data class NativeRoute(val kind: String = "library", val id: String = "", val query: String = "", val searchKind: String = "song", val playlist: String = "", val tab: String = "top", val providerId: String = "qqmusic", val profileId: String = "default")
private val NativeRoute.usesQqHome: Boolean
    get() = providerId == "qqmusic" && (kind == "home" || (kind == "search" && query.isBlank()))
private data class NativeRootState(val route: NativeRoute, val backStack: List<NativeRoute>)
internal data class PageState(val page: CatalogPage = CatalogPage(titleFor("library")), val loading: Boolean = false, val error: NativeText? = null, val loadingMore: Boolean = false, val moreError: NativeText? = null, val loaded: Boolean = false)
internal data class PlaylistSearchState(val pageKey: String = "", val active: Boolean = false, val query: String = "")

private val AccountUi.restoreNeedsRetry: Boolean
    get() = state == "secure-store-unavailable" || (state == "network-error" && attempt.isBlank())

/** Session restore is stuck in progress; a manual home refresh must ask Core to confirm the final account state. */
private val AccountUi.restoreStalled: Boolean
    get() = state == "restoring-session"

/** Account facts that can change personalized home content. Revision alone is a publish counter. */
private fun AccountUi.homeContentKey(): String = listOf(
    state, identity, nickname, avatar, entitlement?.toString().orEmpty(),
).joinToString("\u0000")

internal class NativeViewModel(application: Application, val core: NativeCoreApi,
    private val checkUpdate: () -> AndroidUpdateResult = {
        AndroidUpdateChecker(BuildConfig.VERSION_NAME.substringBefore("-native-")).check()
    },
    private val uploadDiagnostics: suspend (File, String, (Int) -> Unit) -> String = AndroidDiagnosticUploader()::submit,
) : AndroidViewModel(application), CoreManager.Callback {
    constructor(application: Application) : this(application, org.yaqmc.android.netease.NeteaseCoreBridge(application))
    private val preferenceStore = NativePreferenceStore(application.getSharedPreferences("native-ui", 0))
    val preferences = preferenceStore.state
    private val initialProvider = preferenceStore.state.value.selectedProvider
    private val _route = MutableStateFlow(NativeRoute(kind = "library", providerId = initialProvider))
    val route = _route.asStateFlow()
    private val _selectedRoot = MutableStateFlow("library")
    val rootDestination = _selectedRoot.asStateFlow()
    private val rootStates = mutableMapOf<String, NativeRootState>()
    private val _page = MutableStateFlow(PageState())
    val page = _page.asStateFlow()
    private val _playlistSearch = MutableStateFlow(PlaylistSearchState())
    val playlistSearch = _playlistSearch.asStateFlow()
    private val _player = MutableStateFlow(PlayerState())
    val player = _player.asStateFlow()
    private val _lyrics = MutableStateFlow(Lyrics())
    val lyrics = _lyrics.asStateFlow()
    private val _account = MutableStateFlow(AccountUi())
    val account = _account.asStateFlow()
    private val _message = MutableStateFlow<NativeText?>(null)
    val message = _message.asStateFlow()
    private val _qqQuality = MutableStateFlow("automatic")
    private var qqQualityRevision = 0L
    val qqQuality = _qqQuality.asStateFlow()
    private val _neteaseQuality = MutableStateFlow("automatic")
    private var neteaseQualityRevision = 0L
    val neteaseQuality = _neteaseQuality.asStateFlow()
    private val _kugouQuality = MutableStateFlow("automatic")
    private var kugouQualityRevision = 0L
    val kugouQuality = _kugouQuality.asStateFlow()
    val quality = _qqQuality.asStateFlow()
    private val _qualityBusy = MutableStateFlow(false)
    val qualityBusy = _qualityBusy.asStateFlow()
    private val _preparingCard = MutableStateFlow<String?>(null)
    val preparingCard = _preparingCard.asStateFlow()
    private val _failedCard = MutableStateFlow<Pair<String, NativeText>?>(null)
    val failedCard = _failedCard.asStateFlow()
    private var preparingCardJob: Job? = null
    private var preparationSerial = 0L
    private var queueExpandSerial = 0L
    private var queueExpandJob: Job? = null
    private val _preparingPage = MutableStateFlow(false)
    val preparingPage = _preparingPage.asStateFlow()
    private val _failedPagePlayback = MutableStateFlow<Pair<Boolean, NativeText>?>(null)
    val failedPagePlayback = _failedPagePlayback.asStateFlow()
    private val _queueBusy = MutableStateFlow(false)
    val queueBusy = _queueBusy.asStateFlow()
    private var continuationNotificationRevision = 0L
    private val _statistics = MutableStateFlow(NativeStatisticsState())
    val statistics = _statistics.asStateFlow()
    private val _officialStatistics = MutableStateFlow(NativeOfficialStatisticsState())
    val officialStatistics = _officialStatistics.asStateFlow()
    private var officialStatisticsJob: Job? = null
    private val _qqPlayReport = MutableStateFlow(NativePlayReportState())
    val qqPlayReport = _qqPlayReport.asStateFlow()
    private val _neteasePlayReport = MutableStateFlow(NativePlayReportState())
    val neteasePlayReport = _neteasePlayReport.asStateFlow()
    private val _kugouPlayReport = MutableStateFlow(NativePlayReportState())
    val kugouPlayReport = _kugouPlayReport.asStateFlow()
    private val _kugouSignIn = MutableStateFlow(KugouSignInUiState())
    val kugouSignIn = _kugouSignIn.asStateFlow()
    private val _diagnostics = MutableStateFlow(NativeDiagnosticsState())
    val diagnostics = _diagnostics.asStateFlow()
    private val _diagnosticUpload = MutableStateFlow(NativeDiagnosticUploadState())
    val diagnosticUpload = _diagnosticUpload.asStateFlow()
    private var diagnosticUploadAttempt: DiagnosticUploadAttempt? = null
    private val _updateState = MutableStateFlow(NativeUpdateState())
    val updateState = _updateState.asStateFlow()
    private val _issueState = MutableStateFlow(NativeIssueState())
    val issueState = _issueState.asStateFlow()
    private var statisticsJob: Job? = null
    private var statisticsRefreshJob: Job? = null
    private var lastStatisticsRevision = 0L
    private val _cache = MutableStateFlow<NativeCacheStats?>(null)
    val cache = _cache.asStateFlow()
    private val _cacheBusy = MutableStateFlow(false)
    val cacheBusy = _cacheBusy.asStateFlow()
    private val _cacheError = MutableStateFlow(false)
    val cacheError = _cacheError.asStateFlow()
    private val backStack = mutableListOf<NativeRoute>()
    private var pageJob: Job? = null
    private var pageNumber = 1
    private val pageCache = linkedMapOf<NativeRoute, Pair<CatalogPage, Int>>()
    private val catalog = NativeCatalogRepository { method, params -> core.objectResult(method, params) }
    private val _discoverTab = MutableStateFlow("featured")
    val discoverTab = _discoverTab.asStateFlow()
    private val _favorites = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val favorites = _favorites.asStateFlow()
    private val _pendingFavorites = MutableStateFlow<Set<String>>(emptySet())
    val pendingFavorites = _pendingFavorites.asStateFlow()
    private val _playlistSummaries = MutableStateFlow<Map<String, JSONObject>>(emptyMap())
    val playlistSummaries = _playlistSummaries.asStateFlow()
    private val _pendingPlaylists = MutableStateFlow<Set<String>>(emptySet())
    val pendingPlaylists = _pendingPlaylists.asStateFlow()
    private val _playlistErrors = MutableStateFlow<Map<String, NativeText>>(emptyMap())
    val playlistErrors = _playlistErrors.asStateFlow()
    private val _picker = MutableStateFlow<PlaylistPickerState?>(null)
    val picker = _picker.asStateFlow()
    private var pickerJob: Job? = null
    private val _accountBusy = MutableStateFlow(false)
    val accountBusy = _accountBusy.asStateFlow()
    private val _phoneLogin = MutableStateFlow(PhoneLoginUi())
    val phoneLogin = _phoneLogin.asStateFlow()
    private val snapshots = Channel<String>(Channel.CONFLATED)
    private var observing = false
    private var foregroundSync: Job? = null
    private var oauthAttempt: String? = null
    private var oauthScope: Pair<String, String>? = null
    private var accountJob: Job? = null
    private var revalidationJob: Job? = null
    private var favoriteAuthorityJob: Job? = null
    private var favoriteAuthorityRevision: Long? = null
    private var favoriteMutationSerial = 0L
    private val favoriteMutationVersions = mutableMapOf<String, Long>()
    private var lastAccountRefreshAt = -60_000L
    private var lastQueueJson = ""
    private var lastQueueEntryIds = emptyList<String>()
    private var lastCurrentTrackJson = ""
    private var lastQueue = emptyList<Track>()
    private var lastPlayerEngine = ""
    private var lastNeteaseQueueVersion = -1L
    private var accountScope = initialProvider to "default"

    private fun provider(id: String = route.value.providerId, profileId: String = if (id == route.value.providerId) route.value.profileId else "default") =
        JSONObject().put("providerId", id).put("profileId", profileId)
    private fun scopedRoute(kind: String, id: String = "") = NativeRoute(kind, id, providerId = route.value.providerId, profileId = route.value.profileId)
    private fun rootKey(kind: String) = if (route.value.providerId == "qqmusic" && route.value.profileId == "default") kind else "${route.value.providerId}:${route.value.profileId}:$kind"
    fun openLibrary(kind: String) = navigate(scopedRoute(kind))
    fun openTrack(track: Track) = navigate(NativeRoute("song", track.id, providerId = track.providerId, profileId = track.profileId))
    fun openPlayer() = navigate(NativeRoute("player", providerId = player.value.current?.providerId ?: route.value.providerId, profileId = player.value.current?.profileId ?: route.value.profileId))
    fun openQueue() = navigate(NativeRoute("queue", providerId = player.value.current?.providerId ?: route.value.providerId, profileId = player.value.current?.profileId ?: route.value.profileId))

    private fun playlistSearchKey(target: NativeRoute = _route.value): String =
        "${target.providerId}:${target.profileId}:${target.kind}:${target.id}"

    private fun resetPlaylistSearchIfLeaving(next: NativeRoute) {
        if (next.kind in setOf("player", "queue")) return
        val current = _playlistSearch.value
        if (current.active && current.pageKey != playlistSearchKey(next)) {
            _playlistSearch.value = PlaylistSearchState()
        }
    }

    fun openPlaylistSearch() {
        val currentRoute = _route.value
        if (!isPlaylistSearchSupported(currentRoute.kind)) return
        val key = playlistSearchKey(currentRoute)
        val existing = _playlistSearch.value
        _playlistSearch.value = PlaylistSearchState(
            pageKey = key,
            active = true,
            query = if (existing.pageKey == key) existing.query else "",
        )
    }

    fun updatePlaylistSearchQuery(query: String) {
        val currentRoute = _route.value
        val key = playlistSearchKey(currentRoute)
        val existing = _playlistSearch.value
        if (!existing.active || existing.pageKey != key) return
        if (existing.query != query) {
            _playlistSearch.value = existing.copy(query = query)
        }
    }

    fun closePlaylistSearch() {
        if (_playlistSearch.value.active || _playlistSearch.value.query.isNotEmpty()) {
            _playlistSearch.value = PlaylistSearchState()
        }
    }

    init {
        viewModelScope.launch {
            route.map { it.providerId to it.profileId }.distinctUntilChanged().drop(1).collectLatest { (providerId, profileId) ->
                _account.value = AccountUi(providerId = providerId, profileId = profileId)
                _phoneLogin.value = PhoneLoginUi()
                _favorites.value = emptyMap(); _playlistSummaries.value = emptyMap(); closePicker()
                runCatching { refreshAccount() }
            }
        }
        viewModelScope.launch(Dispatchers.Default) {
            for (json in snapshots) runCatching { acceptPlayer(JSONObject(json)) }
        }
        viewModelScope.launch {
            player.map { it.current?.let { track -> Triple(track.providerId, track.profileId, track.id) } }.distinctUntilChanged().collectLatest { key ->
                _lyrics.value = Lyrics()
                try {
                    if (key != null) {
                    val document = core.invoke("provider_lyrics", provider(key.first, key.second).put("id", key.third)) as? JSONObject
                    if (document != null) {
                        _lyrics.value = withContext(Dispatchers.Default) { NativeModels.lyrics(document) }
                    }
                    }
                } catch (error: CancellationException) { throw error }
                catch (_: Exception) { /* Lyrics are optional; keep playback usable on a lyrics failure. */ }
            }
        }
        load()
    }

    fun observe() {
        if (observing) return
        observing = true
        CoreManager.addCallback(this)
        // Events can be missed or their pending refresh cancelled while stopped.
        if (route.value.kind == "statistics") loadStatistics(quiet = true)
        foregroundSync = viewModelScope.launch {
            launch { syncInBackground("player_snapshot") { snapshots.trySend(core.objectResult("player_snapshot").toString()) } }
            launch {
                syncInBackground("provider_account_snapshot") {
                    val before = account.value
                    refreshAccount()
                    refreshHomeForAccountChange(before)
                }
                startAccountRevalidation()
                if (route.value.kind in setOf("favorites", "recent", "account-playlists", "account-playlist")) load(refresh = true)
            }
            launch { syncInBackground("continuation_snapshot") { acceptContinuation(core.objectResult("continuation_snapshot")) } }
        }
    }

    fun stopObserving() {
        observing = false
        CoreManager.removeCallback(this)
        foregroundSync?.cancel()
        accountJob?.cancel()
        revalidationJob?.cancel()
        statisticsRefreshJob?.cancel()
    }

    override fun onCleared() {
        stopObserving()
        discardDiagnosticUpload()
        snapshots.close()
        super.onCleared()
    }

    override fun onCoreResponse(id: Long, json: String) = Unit
    override fun onCoreEvent(sequence: Long, channel: String, json: String) {
        when (channel) {
            "player://snapshot" -> snapshots.trySend(json)
            "api://event" -> viewModelScope.launch {
                runCatching { JSONObject(json) }.getOrNull()?.let { event ->
                    when (event.text("type")) {
                        "continuation.changed" -> event.optJSONObject("data")?.let(::acceptContinuation)
                        "statistics.changed" -> onStatisticsChanged(event.optJSONObject("data")?.optLong("revision") ?: 0L)
                    }
                }
            }
            "account://changed" -> {
                val eventProvider = runCatching { JSONObject(json).optString("providerId") }.getOrNull().orEmpty()
                if (eventProvider.isNotBlank() && eventProvider != route.value.providerId) return
                viewModelScope.launch {
                    accountJob?.cancel()
                    accountJob = launch {
                        syncInBackground("provider_account_snapshot") {
                            val before = account.value
                            refreshAccount()
                            if (before.revision != account.value.revision || before.state != account.value.state) {
                                pageCache.clear()
                                officialStatisticsJob?.cancel()
                                _officialStatistics.value = NativeOfficialStatisticsState()
                                if (route.value.kind in setOf("favorites", "recent", "account-playlists", "account-playlist")) load(refresh = true)
                            }
                            refreshHomeForAccountChange(before)
                            if (observing && !before.restoreNeedsRetry && account.value.restoreNeedsRetry) {
                                lastAccountRefreshAt = android.os.SystemClock.elapsedRealtime()
                                startAccountRevalidation()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun onStatisticsChanged(revision: Long) {
        if (revision <= lastStatisticsRevision) return
        lastStatisticsRevision = revision
        if (_route.value.kind != "statistics" || _statistics.value.clearing) return
        statisticsRefreshJob?.cancel()
        statisticsRefreshJob = viewModelScope.launch {
            // Repeated playback checkpoints should not trigger a Core query per event.
            delay(250)
            if (_route.value.kind == "statistics" && !_statistics.value.clearing) loadStatistics(quiet = true)
        }
    }

    private fun acceptPlayer(value: JSONObject) {
        val owner = CoreManager.activeEngineOwner
        if (!org.yaqmc.android.media.shouldAcceptEngineSnapshot(value, owner)) return
        val engine = when (value.optString("engine")) {
            "netease" -> "netease"
            "kugou" -> "kugou"
            else -> "rust"
        }
        val revision = value.optLong("snapshotRevision", -1)
        val previous = _player.value
        // QQ Music (Rust Core) and NetEase (ExoPlayer) maintain independent snapshotRevision counters.
        if (engine == lastPlayerEngine) {
            if (revision >= 0 && previous.revision > revision) return
            if (revision == previous.revision && value.optLong("sampledAtMs") > 0 && value.optLong("sampledAtMs") < previous.sampledAt) return
        }
        val switchedEngine = engine != lastPlayerEngine
        lastPlayerEngine = engine
        val qVer = if (engine == "netease" || engine == "kugou") value.optLong("queueVersion", -1L) else -1L
        val rawQueueArr = value.optJSONArray("queue")
        val queueLen = rawQueueArr?.length() ?: 0
        val rawEntries = value.optJSONArray("queueEntries")
        val fastEntryIds = if (!switchedEngine && rawEntries != null && rawEntries.length() == queueLen && queueLen > 0) {
            List(queueLen) { rawEntries.optJSONObject(it)?.text("id").orEmpty() }
                .takeIf { ids -> ids.all(String::isNotBlank) }
        } else null
        val currentEntryId = value.text("currentQueueEntryId")
        val fastCurrentIndex = if (fastEntryIds != null && currentEntryId.isNotBlank()) {
            fastEntryIds.indexOf(currentEntryId)
        } else if (value.isNull("currentIndex")) {
            -1
        } else {
            value.optInt("currentIndex", -1)
        }
        val currentTrackJson = rawQueueArr?.optJSONObject(fastCurrentIndex)?.toString().orEmpty()
        val queueUnchanged: Boolean
        if ((engine == "netease" || engine == "kugou") && qVer >= 0L && !switchedEngine && qVer == lastNeteaseQueueVersion && lastQueue.isNotEmpty()) {
            // Queue unchanged on pure position tick: skip re-serializing/parsing the entire queue JSON.
            queueUnchanged = true
        } else if (
            fastEntryIds != null &&
            fastEntryIds == lastQueueEntryIds &&
            lastQueue.size == queueLen &&
            currentTrackJson == lastCurrentTrackJson
        ) {
            // Authoritative queueEntries and active track metadata unchanged: avoid 100KB+ JSONArray.toString().
            queueUnchanged = true
        } else {
            queueUnchanged = false
            val rawQueue = rawQueueArr?.toString().orEmpty()
            if (switchedEngine || rawQueue != lastQueueJson) {
                lastQueue = NativeModels.tracks(rawQueueArr)
                lastQueueJson = rawQueue
            }
            lastQueueEntryIds = fastEntryIds ?: emptyList()
            lastCurrentTrackJson = currentTrackJson
            if (engine == "netease" || engine == "kugou") lastNeteaseQueueVersion = qVer
        }
        // Zero-allocation fast path for pure playback progress ticks: reuse previous queue/entry lists
        // so downstream distinctUntilChanged() checks finish in O(1) reference equality.
        if (queueUnchanged && !switchedEngine && previous.queue === lastQueue) {
            val playing = value.optBoolean("isPlaying")
            val phase = value.text("playbackState", "idle")
            val repeat = value.text("repeat", "off")
            val order = value.text("playbackOrder", if (value.optBoolean("shuffle")) "shuffle" else "sequential")
            val mode = value.text("primaryPlaybackMode", if (repeat == "one") "repeat-one" else order)
            val sel = value.optJSONObject("sourceSelection")
            val err = value.optJSONObject("playbackError")
            val idx = if (previous.entryIds.isNotEmpty() && currentEntryId.isNotBlank()) {
                previous.entryIds.indexOf(currentEntryId)
            } else if (value.isNull("currentIndex")) {
                -1
            } else {
                value.optInt("currentIndex", -1)
            }
            val upcomingArr = value.optJSONArray("upcomingQueueEntryIds")
            val sameUpcoming = upcomingArr == null || (
                upcomingArr.length() == previous.upcomingIds.size &&
                    (0 until upcomingArr.length()).all { upcomingArr.optString(it) == previous.upcomingIds[it] }
                )
            val sameState = sameUpcoming &&
                idx == previous.currentIndex &&
                playing == previous.playing &&
                phase == previous.phase &&
                repeat == previous.repeat &&
                order == previous.order &&
                mode == previous.mode &&
                sel?.text("requestedQuality").orEmpty() == previous.selection.requested &&
                sel?.text("resolvedQuality").orEmpty() == previous.selection.resolved &&
                sel?.text("fallbackReason").orEmpty() == previous.selection.fallback &&
                (sel?.optBoolean("preview") == true) == previous.selection.preview &&
                err?.text("code").orEmpty() == previous.errorCode &&
                err?.text("message")?.takeIf(String::isNotBlank) == previous.error &&
                (err?.optBoolean("retryable") == true) == previous.retryable
            if (sameState) {
                val pos = value.optLong("positionMs").coerceAtLeast(0L)
                val dur = (if (value.isNull("playbackDurationMs")) previous.queue.getOrNull(idx)?.duration ?: 0L
                    else value.optLong("playbackDurationMs")).coerceAtLeast(0L)
                val sampledAt = value.optLong("sampledAtMs")
                _player.value = previous.copy(
                    position = pos,
                    duration = dur,
                    revision = revision,
                    sampledAt = sampledAt,
                )
                return
            }
        }
        _player.value = NativePlayback.decode(value, lastQueue)
    }

    private fun acceptContinuation(value: JSONObject) {
        val revision = value.optLong("notificationRevision")
        if (revision <= continuationNotificationRevision) return
        continuationNotificationRevision = revision
        if (value.text("terminalReason") == "provider-error") notify(R.string.native_continuation_stopped)
    }

    fun navigate(next: NativeRoute, root: Boolean = false) {
        if (next == _route.value && !root) return
        cancelPlaybackPreparation()
        resetPlaylistSearchIfLeaving(next)
        val nextRoot = selectedRoot(next.kind).takeIf { it in nativeRootDestinations }
        if (nextRoot != null && nextRoot != _selectedRoot.value) {
            rootStates[rootKey(_selectedRoot.value)] = NativeRootState(_route.value, backStack.toList())
        }
        if (nextRoot != null) _selectedRoot.value = nextRoot
        if (root) backStack.clear() else backStack += _route.value
        _route.value = next
        if (next.kind != "statistics") statisticsRefreshJob?.cancel()
        pageNumber = 1
        load()
    }

    fun selectRoot(kind: String) {
        if (kind !in nativeRootDestinations) return
        if (kind == _selectedRoot.value) {
            if (_route.value.kind != kind) navigate(backStack.firstOrNull { it.kind == kind } ?: scopedRoute(kind), root = true)
            return
        }
        cancelPlaybackPreparation()
        rootStates[rootKey(_selectedRoot.value)] = NativeRootState(_route.value, backStack.toList())
        val saved = rootStates[rootKey(kind)]
        _selectedRoot.value = kind
        backStack.clear()
        if (saved != null) backStack += saved.backStack
        val nextRoute = saved?.route ?: scopedRoute(kind)
        resetPlaylistSearchIfLeaving(nextRoute)
        _route.value = nextRoute
        if (_route.value.kind != "statistics") statisticsRefreshJob?.cancel()
        pageNumber = 1
        load()
    }

    fun back(): Boolean {
        val previous = backStack.removeLastOrNull() ?: return false
        cancelPlaybackPreparation()
        resetPlaylistSearchIfLeaving(previous)
        _route.value = previous
        selectedRoot(previous.kind).takeIf { it in nativeRootDestinations }?.let { _selectedRoot.value = it }
        pageNumber = 1
        load()
        return true
    }

    fun open(item: CatalogItem) {
        if (item.externalUrl != null) return
        val kind = item.navigationKind
        val id = item.navigationId
        navigate(NativeRoute(kind, id,
            playlist = if (kind == "account-playlist") item.json.toString() else "",
            providerId = item.providerId.ifBlank { route.value.providerId }, profileId = item.profileId))
    }

    fun open(context: Context, item: CatalogItem) {
        val url = item.externalUrl
        if (url == null) {
            open(item)
            return
        }
        try { openQqMusicUrl(context, url) }
        catch (_: Exception) { _message.value = NativeText(R.string.native_action_failed) }
    }

    fun search(query: String, kind: String = _route.value.searchKind) {
        val next = NativeRoute("search", query = query.trim(), searchKind = kind, providerId = route.value.providerId, profileId = route.value.profileId)
        if (next == _route.value) return
        if (_route.value.kind == "search") {
            // Replacing the query or category on the search page must not grow the back stack.
            cancelPlaybackPreparation()
            _route.value = next
            pageNumber = 1
            load()
            return
        }
        navigate(next)
    }

    fun artistTab(tab: String) {
        if (_route.value.kind != "artist" || tab !in setOf("top", "song", "album", "mv") || tab == _route.value.tab) return
        cancelPlaybackPreparation()
        _route.value = _route.value.copy(tab = tab)
        load()
    }

    fun selectDiscoverTab(tab: String) { _discoverTab.value = tab }

    private fun refreshHomeForAccountChange(before: AccountUi) {
        if (route.value.kind != "home" && !route.value.usesQqHome) return
        val after = account.value
        if (after.state in setOf("restoring-session", "starting-login", "waiting-for-scan", "waiting-for-confirmation")) return
        val resolvedRestoreFailure = before.restoreNeedsRetry && !after.restoreNeedsRetry && after.state != "restoring-session"
        // provider_home itself waits for session restore, so the restored result does not
        // need a second build when the account snapshot catches up.
        if (before.state == "restoring-session" && !resolvedRestoreFailure) return
        // Same reasoning for the default snapshot that precedes the first restore result,
        // unless the account identity changed while that request was still in flight.
        if (pageJob?.isActive == true && (before.revision == 0L || before.restoreNeedsRetry) &&
            before.homeContentKey() == after.homeContentKey()) return
        if (resolvedRestoreFailure || before.homeContentKey() != after.homeContentKey()) {
            pageCache.remove(route.value)
            load(keepContent = !before.authenticated)
        }
    }

    fun load(refresh: Boolean = false, more: Boolean = false, keepContent: Boolean = false) {
        if (more && (_page.value.loading || _page.value.loadingMore || !_page.value.page.hasMore)) return
        if (refresh && _preparingPage.value) cancelPlaybackPreparation()
        pageJob?.cancel()
        val target = _route.value
        if (target.kind in nativeUtilityDestinations || target.kind in setOf("account", "library", "player", "queue")) return
        if (target.usesQqHome && accountScope != (target.providerId to target.profileId)) pageCache.remove(target)
        val cached = if (!refresh && !more) pageCache[target] else null
        if (cached != null) {
            pageNumber = cached.second
            _page.value = PageState(page = cached.first, loaded = true)
            // Discover may have expired in Core while its page remains in memory.
            if (target.kind != "discover") return
        }
        val old = _page.value
        val oldPage = old.page
        if (!more) pageNumber = 1
        _page.value = when {
            more -> old.copy(loadingMore = true, moreError = null)
            (refresh || keepContent || cached != null) && old.loaded -> old.copy(loading = true, error = null, loadingMore = false, moreError = null)
            else -> PageState(CatalogPage(titleFor(target.kind)), loading = true)
        }
        pageJob = viewModelScope.launch {
            try {
                val accountPage = target.kind in setOf("favorites", "recent", "account-playlists", "account-playlist")
                if (accountPage) {
                    val beforeRevision = account.value.revision
                    refreshAccount()
                    if (more && beforeRevision != account.value.revision) { load(refresh = true); return@launch }
                    if (!account.value.authenticated) {
                        _page.value = PageState(CatalogPage(titleFor(target.kind)), loaded = true)
                        return@launch
                    }
                    if (!account.value.canRead(target.kind)) throw CoreFailure("unsupported-operation", "")
                }
                val revision = account.value.revision
                val favoriteVersion = favoriteMutationSerial
                val number = if (more) pageNumber + 1 else 1
                if (refresh && target.usesQqHome) {
                    refreshAccount()
                    if (account.value.restoreNeedsRetry || account.value.restoreStalled) {
                        lastAccountRefreshAt = android.os.SystemClock.elapsedRealtime()
                        val refreshError = try {
                            core.invoke("provider_account_refresh", provider(target.providerId, target.profileId))
                            null
                        } catch (error: CoreFailure) {
                            error
                        }
                        refreshAccount()
                        if (refreshError != null && account.value.restoreNeedsRetry) throw refreshError
                    }
                }
                val result = try {
                    catalog.load(target, refresh, number, if (more) oldPage.cursor else null)
                } catch (error: CoreFailure) {
                    if (target.kind != "home" || refresh || more || !error.retryable) throw error
                    logBackgroundFailure("provider_home", error)
                    delay(400)
                    catalog.load(target, refresh = false, number = 1, cursor = null)
                }
                currentCoroutineContext().ensureActive()
                if (_route.value != target) return@launch
                if (accountPage && revision != account.value.revision) {
                    load(refresh = true)
                    return@launch
                }
                val accountEnvelope = if (target.kind == "account-playlist") result.raw.optJSONObject("tracks") else result.raw
                if (accountPage && accountEnvelope != null && accountEnvelope.has("authRevision") && accountEnvelope.optLong("authRevision") != revision) {
                    throw CoreFailure("authentication-expired", "")
                }
                // Stale account cursors cannot be safely continued.
                val safe = if (result.stale) result.copy(hasMore = false, cursor = null) else result
                val merged = if (more) NativeModels.merge(oldPage, safe) else safe
                _page.value = PageState(merged, loaded = true)
                pageNumber = number
                pageCache[target] = merged to number
                if (pageCache.size > 12) pageCache.remove(pageCache.keys.first())
                if (target.kind == "favorites") {
                    val seen = merged.tracks.map { it.key }.toSet()
                    fun preserveFavorite(key: String) = key in _pendingFavorites.value || (favoriteMutationVersions[key] ?: 0) > favoriteVersion
                    _favorites.value = (if (merged.hasMore) _favorites.value else _favorites.value.mapValues { (key, value) -> if (preserveFavorite(key)) value else key in seen }) +
                        result.tracks.filter { !preserveFavorite(it.key) }.associate { it.key to true }
                }
                if (target.kind == "account-playlists") projectPlaylists(result.sections.flatMap { it.cards })
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (target.kind == "home") logBackgroundFailure("provider_home", error)
                if (_route.value == target) _page.value = when {
                    more -> _page.value.copy(loadingMore = false, moreError = errorText(error, R.string.native_load_failed))
                    !refresh && (target.kind == "home" || target.usesQqHome) && keepContent && _page.value.loaded -> _page.value.copy(loading = false)
                    else -> _page.value.copy(loading = false, error = errorText(error, R.string.native_load_failed))
                }
            }
        }
    }

    fun command(method: String, params: JSONObject = JSONObject()): Job {
        if (org.yaqmc.android.media.PlaybackService.isPlaybackStartMethod(method) || method in setOf("player_pause", "player_stop")) {
            cancelPlaybackPreparation()
        }
        if (shouldCancelQueueExpansion(method)) cancelQueueExpansion()
        return action { executeCommand(method, params) }
    }

    fun setPlaybackMode(mode: String) {
        org.yaqmc.android.media.PlaybackPersistence.saveMode(getApplication(), mode)
        if (mode == "repeat-all") command("player_set_repeat", JSONObject().put("mode", "all"))
        else if (mode in setOf("sequential", "shuffle", "repeat-one")) command("player_set_primary_playback_mode", JSONObject().put("mode", mode))
    }

    private suspend fun executeCommand(method: String, params: JSONObject) {
        val result = core.invoke(method, params)
        if (result is JSONObject && result.has("queue")) snapshots.trySend(result.toString())
        if (method == "continuation_start") {
            if (result is JSONObject) acceptContinuation(result)
            snapshots.trySend(core.objectResult("player_snapshot").toString())
        }
    }

    fun playQueueEntry(id: String) {
        val entry = player.value.entries.find { it.id == id } ?: return
        if (player.value.authoritative) command("player_play_queue_entry", JSONObject().put("entryId", id))
        else command("player_play_from_queue", JSONObject().put("index", entry.index))
    }

    fun playNextQueueEntry(id: String) = editQueue("player_play_next_queue_entry", id)
    fun removeQueueEntry(id: String) = editQueue("player_remove_queue_entry", id)
    fun moveQueueEntry(id: String, targetId: String) {
        if (id != targetId) editQueue("player_reorder_queue_entry", id, targetId)
    }

    private fun editQueue(method: String, id: String, targetId: String? = null) {
        val state = player.value
        if (_queueBusy.value || !state.authoritative || id !in state.entryIds) return
        val params = JSONObject().put("entryId", id)
        if (targetId != null) {
            val target = state.entryIds.indexOf(targetId)
            if (target < 0) return
            params.put("targetIndex", target)
        }
        if (method == "player_play_next_queue_entry" && (state.currentEntry?.id == id || state.current == null)) return
        _queueBusy.value = true
        action {
            try { snapshots.trySend(core.objectResult(method, params).toString()) }
            finally { _queueBusy.value = false }
        }
    }

    fun play(tracks: List<Track>, start: Track? = tracks.firstOrNull(), shuffle: Boolean? = null, continuation: String? = null): Job? {
        if (tracks.isEmpty()) return null
        cancelPlaybackPreparation()
        cancelQueueExpansion()
        return action { startTracks(tracks, start, shuffle, continuation) }
    }

    fun cancelPlaybackPreparation() {
        ++preparationSerial
        preparingCardJob?.cancel()
        preparingCardJob = null
        _preparingCard.value = null
        _failedCard.value = null
        _preparingPage.value = false
        _failedPagePlayback.value = null
    }

    private fun cancelQueueExpansion() {
        ++queueExpandSerial
        queueExpandJob?.cancel()
        queueExpandJob = null
    }

    fun playPage(tracks: List<Track>, shuffle: Boolean) {
        val target = route.value
        if (target.kind !in setOf("favorites", "account-playlist", "playlist")) { play(tracks, shuffle = shuffle); return }
        if (_preparingPage.value) return
        cancelPlaybackPreparation()
        cancelQueueExpansion()
        val serial = preparationSerial
        _preparingPage.value = true
        preparingCardJob = action {
            try {
                val all = completePlaybackTracks(target)
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (all.isEmpty()) notify(R.string.native_empty)
                else startTracks(all, shuffle = shuffle)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (serial == preparationSerial) _failedPagePlayback.value = shuffle to errorText(error, R.string.native_playlist_play_failed)
            } finally {
                if (serial == preparationSerial) _preparingPage.value = false
            }
        }
    }

    /** Queues every NetEase track across all pages of the current list (not just the first 50). */
    fun batchDownloadPage(visibleTracks: List<Track>) {
        val target = route.value
        val store = org.yaqmc.android.netease.NeteaseRuntime.apply { ensureInitialized(getApplication()) }.downloads
        val needsFullFetch = target.providerId == "netease" &&
            target.kind in setOf("favorites", "account-playlist", "playlist")
        action {
            val allTracks = if (needsFullFetch) {
                notify(R.string.native_batch_download_loading)
                runCatching { completePlaybackTracks(target) }.getOrElse { visibleTracks }
            } else {
                visibleTracks
            }
            val neteaseTracks = allTracks.filter { it.providerId == "netease" }.map { it.json }
            if (neteaseTracks.isEmpty()) {
                notify(R.string.native_empty)
                return@action
            }
            val (queued, skipped) = store.startBatchDownload(neteaseTracks) { summary ->
                notify(R.string.native_batch_download_done, summary.succeeded, summary.failed)
            }
            if (queued == 0) notify(R.string.native_batch_download_all_done)
            else notify(R.string.native_batch_download_queued, queued, skipped)
        }
    }

    private suspend fun completePlaybackTracks(target: NativeRoute): List<Track> {
        val accountPage = target.kind in setOf("favorites", "account-playlist")
        if (accountPage) {
            if (!account.value.authenticated) throw CoreFailure("authentication-expired", "")
            if (!account.value.canRead(target.kind)) throw CoreFailure("unsupported-operation", "")
        }
        val revision = account.value.revision
        val tracks = catalog.playbackTracks(target, if (accountPage) revision else null)
        if (accountPage) {
            refreshAccount()
            if (revision != account.value.revision || !account.value.authenticated) throw CoreFailure("authentication-expired", "")
        }
        return tracks
    }

    private suspend fun startTracks(tracks: List<Track>, start: Track? = tracks.firstOrNull(), shuffle: Boolean? = null, continuation: String? = null) {
        val request = JSONObject().put("tracks", JSONArray(tracks.map { it.json })).put("startAtId", start?.id)
        if (continuation != null) {
            request.put("providerId", start?.providerId ?: route.value.providerId).put("kind", continuation)
            if (continuation == "radar" && start != null) request.put("seedTrackIds", JSONArray(listOf(start.id)))
            executeCommand("continuation_start", JSONObject().put("request", request))
        } else {
            shuffle?.let { request.put("shuffle", it) }
            executeCommand("player_play_tracks", JSONObject().put("request", request))
        }
    }

    fun playCard(item: CatalogItem) {
        if (_preparingCard.value == item.playbackKey) return
        cancelPlaybackPreparation()
        cancelQueueExpansion()
        val serial = preparationSerial
        val source = NativeRoute(item.kind, item.id, providerId = item.providerId.ifBlank { route.value.providerId }, profileId = item.profileId)
        _preparingCard.value = item.playbackKey
        preparingCardJob = action {
            try {
                val tracks = when {
                    item.kind == "account-playlist" -> completePlaybackTracks(source.copy(playlist = item.json.toString()))
                    item.previewOnly -> completePlaybackTracks(source)
                    item.json.optJSONArray("tracks") != null -> {
                        val embedded = NativeModels.detail(item.kind, item.json).tracks
                        val expectedTotal = item.json.optInt("trackCount", item.json.optInt("songCount", 0))
                        if (item.kind == "playlist" && expectedTotal > embedded.size) {
                            completePlaybackTracks(source)
                        } else {
                            embedded
                        }
                    }
                    else -> completePlaybackTracks(source)
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (tracks.isEmpty()) notify(R.string.native_empty)
                else startTracks(tracks, continuation = item.continuation)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (serial == preparationSerial) _failedCard.value = item.playbackKey to errorText(error, R.string.native_action_failed)
            } finally {
                if (serial == preparationSerial) _preparingCard.value = null
            }
        }
    }

    fun playTrack(tracks: List<Track>, track: Track, continuation: String? = null) {
        val current = player.value.current
        if (current?.key == track.key) {
            command("player_toggle")
            return
        }
        val target = route.value
        val currentPage = _page.value.page
        val needsFullQueue = shouldExpandPlaylistQueue(
            continuation = continuation,
            routeKind = target.kind,
            hasMore = currentPage.hasMore,
            loadedCount = tracks.size,
            total = currentPage.total,
        )
        cancelPlaybackPreparation()
        cancelQueueExpansion()
        val serial = queueExpandSerial
        val previousKey = current?.key
        val list = if (continuation != null) tracks.drop(tracks.indexOf(track).coerceAtLeast(0)) else tracks
        queueExpandJob = action {
            // 1. Start playback immediately with zero delay before music plays.
            startTracks(list, track, continuation = continuation)
            if (!needsFullQueue) {
                Log.i(
                    "YAQMC.Queue",
                    "skip expand kind=${target.kind} provider=${target.providerId} cont=${continuation != null} hasMore=${currentPage.hasMore} loaded=${tracks.size} total=${currentPage.total} stale=${currentPage.stale}",
                )
                return@action
            }
            Log.i(
                "YAQMC.Queue",
                "start expand kind=${target.kind} provider=${target.providerId} hasMore=${currentPage.hasMore} loaded=${list.size} total=${currentPage.total} stale=${currentPage.stale}",
            )
            // 2. Seamlessly fetch all remaining pages (e.g. songs 51/101..300+) and append them
            //    even if the user opens the player/queue sheet or switches tabs while loading.
            val all = try {
                completePlaybackTracks(target)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val detail = (error as? CoreFailure)?.let { "${it.code}:${it.message}" } ?: "${error.javaClass.simpleName}:${error.message}"
                Log.w("YAQMC.Queue", "expand failed kind=${target.kind} provider=${target.providerId} error=$detail")
                return@action
            }
            if (serial != queueExpandSerial) {
                Log.i("YAQMC.Queue", "expand discarded (stale serial) kind=${target.kind}")
                return@action
            }
            val existingKeys = list.mapTo(hashSetOf()) { it.key }
            val missing = missingPlaylistTracks(list, all)
            if (missing.isEmpty()) {
                Log.i("YAQMC.Queue", "expand complete: no missing tracks (all=${all.size}, existing=${list.size})")
                return@action
            }
            val activeKey = player.value.current?.key
            if (activeKey != null && activeKey != previousKey && activeKey !in existingKeys) {
                Log.i("YAQMC.Queue", "expand discarded (track switched) active=$activeKey")
                return@action
            }
            val result = try {
                core.invoke(
                    "player_add_tracks_to_queue",
                    JSONObject().put("tracks", JSONArray(missing.map { it.json })),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val detail = (error as? CoreFailure)?.let { "${it.code}:${it.message}" } ?: "${error.javaClass.simpleName}:${error.message}"
                Log.w("YAQMC.Queue", "add_tracks failed kind=${target.kind} missing=${missing.size} error=$detail")
                return@action
            }
            if (result is JSONObject && result.has("queue")) {
                snapshots.trySend(result.toString())
                Log.i(
                    "YAQMC.Queue",
                    "expand applied kind=${target.kind} provider=${target.providerId} added=${missing.size} queueSize=${result.optJSONArray("queue")?.length()}",
                )
            } else {
                Log.w("YAQMC.Queue", "add_tracks returned no queue kind=${target.kind} missing=${missing.size} resultType=${result?.javaClass?.simpleName}")
            }
        }
    }

    fun addTracks(tracks: List<Track>) {
        if (tracks.isNotEmpty()) command("player_add_tracks_to_queue", JSONObject().put("tracks", JSONArray(tracks.map { it.json })))
    }

    fun favorite(track: Track) {
        if (!account.value.authenticated) { navigate(NativeRoute("account", providerId = track.providerId, profileId = track.profileId)); return }
        if (!account.value.canFavorite(track) || track.key in _pendingFavorites.value) return
        val desired = !(_favorites.value[track.key] ?: track.favorite)
        val revision = account.value.revision
        favoriteMutationVersions[track.key] = ++favoriteMutationSerial
        _pendingFavorites.value += track.key
        action {
            try {
                val result = core.objectResult("provider_set_favorite", provider(track.providerId, track.profileId).put("request", JSONObject()
                    .put("trackId", track.id).put("favorite", desired).put("clientOperationId", UUID.randomUUID().toString())))
                if (!account.value.owns(track) || revision != account.value.revision || result.optLong("authRevision", -1) != revision) return@action
                if (result.text("status") !in setOf("applied", "reconciled")) {
                    pageCache.clear()
                    if (route.value.kind == "favorites") load(refresh = true)
                    throw CoreFailure(if (result.text("status") == "outcome-unknown") "native.mutation.unknown" else "native.mutation.rejected", "")
                }
                _favorites.value = _favorites.value + (track.key to result.optBoolean("favorite"))
                pageCache.clear()
                _message.value = NativeText(if (result.optBoolean("favorite")) R.string.native_favorited else R.string.native_unfavorited)
                if (route.value.kind == "favorites") load(refresh = true)
            } finally { _pendingFavorites.value -= track.key }
        }
    }

    private fun projectPlaylists(items: List<CatalogItem>) {
        _playlistSummaries.value = _playlistSummaries.value + items.associate { it.id to it.json }
    }

    fun openPicker(track: Track) {
        if (!account.value.authenticated) { navigate(NativeRoute("account", providerId = track.providerId, profileId = track.profileId)); return }
        if (!account.value.canWrite(track)) return
        pickerJob?.cancel()
        _playlistErrors.value = emptyMap()
        _picker.value = PlaylistPickerState(track)
        loadPicker(reset = true)
    }

    fun closePicker() { pickerJob?.cancel(); _picker.value = null }

    fun loadPicker(reset: Boolean = false) {
        val before = _picker.value ?: return
        if (!reset && (before.loading || before.cursor == null)) return
        pickerJob?.cancel()
        _picker.value = before.copy(loading = true, error = null)
        val revision = account.value.revision
        pickerJob = viewModelScope.launch {
            try {
                val result = catalog.load(NativeRoute("account-playlists", providerId = before.track.providerId, profileId = before.track.profileId), reset, 1, if (reset) null else before.cursor)
                if (_picker.value?.track?.key != before.track.key || revision != account.value.revision) return@launch
                if (result.raw.has("authRevision") && result.raw.optLong("authRevision") != revision) throw CoreFailure("authentication-expired", "")
                val cards = result.sections.flatMap { it.cards }
                projectPlaylists(cards)
                _picker.value = before.copy(playlists = ((if (reset) emptyList() else before.playlists) + cards).distinctBy { it.id }
                    .filter { it.json.text("ownership") == "owned" && it.json.canEdit("canAddTracks") },
                    cursor = if (result.stale) null else result.cursor, loaded = true, loading = false, stale = result.stale)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { _picker.value = before.copy(loading = false, error = errorText(error, R.string.native_load_failed)) }
        }
    }

    fun mutatePlaylist(operation: String, summary: JSONObject, track: Track? = null, title: String? = null, collected: Boolean? = null) {
        if (!account.value.authenticated) { navigate(scopedRoute("account")); return }
        val scope = account.value.providerId to account.value.profileId
        if (scope != (route.value.providerId to route.value.profileId)) return
        val id = summary.text("id")
        val projected = _playlistSummaries.value[id] ?: summary
        val capability = when (operation) { "rename" -> "canRename"; "delete" -> "canDelete"; "add" -> "canAddTracks"; "remove" -> "canRemoveTracks"; else -> null }
        if (id.isBlank() || id in _pendingPlaylists.value || !account.value.capabilities.optBoolean("playlistWrite")) return
        if (capability != null && !projected.canEdit(capability)) return
        if (operation == "rename" && (title == null || !validPlaylistTitle(title))) return
        if (operation in setOf("add", "remove") && (track == null || !account.value.canWrite(track))) return
        if (operation == "collect" && projected.text("ownership") == "owned") return
        val method = when (operation) {
            "rename" -> "provider_rename_playlist"; "delete" -> "provider_delete_playlist"
            "add" -> "provider_add_playlist_track"; "remove" -> "provider_remove_playlist_track"
            "collect" -> "provider_set_playlist_collected"; else -> return
        }
        val revision = account.value.revision
        _pendingPlaylists.value += id
        _playlistErrors.value -= id
        action {
            try {
                val request = JSONObject().put("playlistId", id).put("clientOperationId", UUID.randomUUID().toString())
                title?.let { request.put("title", it.trim()) }
                track?.let { request.put("trackId", it.id) }
                collected?.let { request.put("collected", it) }
                val result = core.objectResult(method, provider(scope.first, scope.second).put("request", request))
                if (scope != (account.value.providerId to account.value.profileId) || revision != account.value.revision || result.optLong("authRevision", -1) != revision) return@action
                pageCache.clear()
                if (result.text("status") !in setOf("applied", "reconciled")) {
                    if (route.value.id == id) load(refresh = true)
                    throw CoreFailure(if (result.text("status") == "outcome-unknown") "native.mutation.unknown" else "native.mutation.rejected", "")
                }
                result.optJSONObject("playlist")?.let { _playlistSummaries.value = _playlistSummaries.value + (id to it) }
                if (operation == "collect") {
                    val updated = JSONObject((_playlistSummaries.value[id] ?: projected).toString())
                    updated.put("ownership", if (collected == true) "collected" else "")
                    _playlistSummaries.value = _playlistSummaries.value + (id to updated)
                }
                _message.value = NativeText(R.string.native_mutation_applied)
                if (operation == "add" && _picker.value?.track?.key == track?.key) closePicker()
                if (operation == "delete") {
                    _playlistSummaries.value -= id
                    if (route.value.id == id && !back()) navigate(scopedRoute("account-playlists"))
                } else if (route.value.id == id) {
                    result.optJSONObject("playlist")?.let { updated ->
                        if (route.value.kind == "account-playlist") _route.value = route.value.copy(playlist = updated.toString())
                    }
                    load(refresh = true)
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (scope != (account.value.providerId to account.value.profileId)) return@action
                if (revision == account.value.revision) _playlistErrors.value += id to errorText(error, R.string.native_action_failed)
                throw error
            } finally { _pendingPlaylists.value -= id }
        }
    }

    suspend fun loadSettingsQuality() {
        val qqRev = qqQualityRevision
        val neRev = neteaseQualityRevision
        val kgRev = kugouQualityRevision
        syncInBackground("provider_status") {
            runCatching {
                core.objectResult("provider_status", provider("qqmusic", "default"))
            }.onSuccess { status ->
                if (qqRev == qqQualityRevision) _qqQuality.value = status.text("preferredQuality", "automatic")
            }
            runCatching {
                core.objectResult("provider_status", provider("netease", "default"))
            }.onSuccess { status ->
                if (neRev == neteaseQualityRevision) _neteaseQuality.value = status.text("preferredQuality", "automatic")
            }
            runCatching {
                core.objectResult("provider_status", provider("kugou", "default"))
            }.onSuccess { status ->
                if (kgRev == kugouQualityRevision) _kugouQuality.value = status.text("preferredQuality", "automatic")
            }
        }
    }

    fun loadPlayReport(quiet: Boolean = false) {
        loadProviderPlayReport("qqmusic", _qqPlayReport, quiet)
        loadProviderPlayReport("netease", _neteasePlayReport, quiet)
        loadProviderPlayReport("kugou", _kugouPlayReport, quiet)
    }

    private fun loadProviderPlayReport(
        providerId: String,
        target: MutableStateFlow<NativePlayReportState>,
        quiet: Boolean,
    ) {
        val current = target.value
        if (current.busy || (current.loading && quiet)) return
        target.value = current.copy(loading = true, error = false, supported = true)
        viewModelScope.launch {
            try {
                val result = core.objectResult("provider_play_report", provider(providerId, "default"))
                target.value = NativePlayReportState.parse(result)
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                target.value = target.value.copy(loading = false, error = true)
            }
        }
    }

    fun setPlayReport(enabled: Boolean, providerId: String = route.value.providerId) {
        val target = when (providerId) {
            "netease" -> _neteasePlayReport
            "kugou" -> _kugouPlayReport
            "qqmusic" -> _qqPlayReport
            else -> return
        }
        if (target.value.busy) return
        target.value = target.value.copy(busy = true, error = false)
        viewModelScope.launch {
            try {
                val result = core.objectResult("provider_play_report", provider(providerId, "default").put("enabled", enabled))
                if (providerId == "netease") preferenceStore.setNeteasePlayReportEnabled(enabled)
                if (providerId == "kugou") preferenceStore.setKugouPlayReportEnabled(enabled)
                target.value = NativePlayReportState.parse(result)
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                target.value = target.value.copy(busy = false, error = true)
            }
        }
    }

    fun selectProvider(providerId: String) {
        if (providerId !in nativeSupportedProviders) return
        if (providerId == route.value.providerId && preferenceStore.state.value.selectedProvider == providerId) return
        preferenceStore.setSelectedProvider(providerId)
        cancelPlaybackPreparation()
        cancelQueueExpansion()
        closePlaylistSearch()
        backStack.clear()
        rootStates.clear()
        pageCache.clear()
        val targetKind = if (route.value.kind in nativeRootDestinations) route.value.kind else "library"
        _selectedRoot.value = targetKind
        _route.value = NativeRoute(kind = targetKind, providerId = providerId, profileId = "default")
        _account.value = AccountUi(providerId = providerId, profileId = "default")
        _favorites.value = emptyMap()
        _playlistSummaries.value = emptyMap()
        closePicker()
        action {
            refreshAccount()
            loadPlayReport(quiet = true)
            if (targetKind !in setOf("library", "account")) load(refresh = true)
        }
    }

    fun startNeteaseQrLogin() = accountAction {
        if (route.value.providerId != "netease") return@accountAction
        core.objectResult("provider_auth_start", provider("netease", "default"), host = true)
        refreshAccount()
    }

    fun importNeteaseCookie(rawCookie: String) = accountAction {
        if (route.value.providerId != "netease") return@accountAction
        org.yaqmc.android.netease.NeteaseRuntime.ensureInitialized(getApplication())
        val snap = org.yaqmc.android.netease.NeteaseRuntime.client.importCookie(rawCookie)
        org.yaqmc.android.core.CoreManager.emitExternalEvent("account://changed", snap.toString())
        refreshAccount()
        pageCache.clear()
        _message.value = NativeText(R.string.native_netease_cookie_imported)
    }

    fun startKugouQrLogin() = accountAction {
        if (route.value.providerId != "kugou") return@accountAction
        core.objectResult("provider_auth_start", provider("kugou", "default"), host = true)
        refreshAccount()
    }

    fun importKugouCookie(rawCookie: String) = accountAction {
        if (route.value.providerId != "kugou") return@accountAction
        org.yaqmc.android.kugou.KugouRuntime.ensureInitialized(getApplication())
        org.yaqmc.android.kugou.KugouRuntime.stopQrPolling()
        val snap = kotlinx.coroutines.withContext(Dispatchers.IO) {
            org.yaqmc.android.kugou.KugouRuntime.client.importCookie(rawCookie)
        }
        org.yaqmc.android.core.CoreManager.emitExternalEvent("account://changed", snap.toString())
        refreshAccount()
        pageCache.clear()
        _message.value = NativeText(R.string.native_kugou_cookie_imported)
    }

    fun sendKugouSmsCode(mobile: String, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch {
            org.yaqmc.android.kugou.KugouRuntime.ensureInitialized(getApplication())
            val outcome = runCatching {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    org.yaqmc.android.kugou.KugouRuntime.client.sendSmsCode(mobile)
                }
            }
            if (outcome.isSuccess) onResult(true, getApplication<Application>().getString(R.string.native_phone_code_sent))
            else onResult(false, outcome.exceptionOrNull()?.message.orEmpty().ifBlank { getApplication<Application>().getString(R.string.native_login_protocol) })
        }
    }

    fun loginKugouByPhone(mobile: String, code: String, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch {
            org.yaqmc.android.kugou.KugouRuntime.ensureInitialized(getApplication())
            val outcome = runCatching {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    org.yaqmc.android.kugou.KugouRuntime.client.loginByCellphone(mobile, code)
                }
            }
            if (outcome.isSuccess) {
                org.yaqmc.android.kugou.KugouRuntime.stopQrPolling()
                val snap = outcome.getOrThrow()
                org.yaqmc.android.core.CoreManager.emitExternalEvent("account://changed", snap.toString())
                refreshAccount()
                pageCache.clear()
                onResult(true, getApplication<Application>().getString(R.string.native_authenticated))
            } else {
                onResult(false, outcome.exceptionOrNull()?.message.orEmpty().ifBlank { getApplication<Application>().getString(R.string.native_login_protocol) })
            }
        }
    }

    fun refreshKugouSignInStatus() {
        org.yaqmc.android.kugou.KugouRuntime.ensureInitialized(getApplication())
        val client = org.yaqmc.android.kugou.KugouRuntime.client
        val signedToday = client.isSignedToday()
        _kugouSignIn.value = _kugouSignIn.value.copy(
            signedToday = signedToday,
            lastMessage = client.lastSignInStatus?.message.orEmpty().ifBlank { _kugouSignIn.value.lastMessage },
        )
    }

    fun claimKugouDailyVip() {
        if (_kugouSignIn.value.busy) return
        _kugouSignIn.value = _kugouSignIn.value.copy(busy = true, lastMessage = "")
        viewModelScope.launch {
            org.yaqmc.android.kugou.KugouRuntime.ensureInitialized(getApplication())
            val result = kotlinx.coroutines.withContext(Dispatchers.IO) {
                org.yaqmc.android.kugou.KugouRuntime.client.claimAndUpgradeDailyVip()
            }
            _kugouSignIn.value = KugouSignInUiState(
                busy = false,
                signedToday = result.success || org.yaqmc.android.kugou.KugouRuntime.client.isSignedToday(),
                success = result.success,
                monthSignedCount = result.monthSignedCount ?: _kugouSignIn.value.monthSignedCount,
                lastMessage = result.message,
            )
            _message.value = NativeText(result.message)
            if (result.success) {
                refreshAccount()
            }
        }
    }

    fun changeQuality(value: String, current: Boolean = false, providerId: String? = null) {
        if (_qualityBusy.value || value !in NativePlayback.qualities) return
        val state = player.value
        val currentTrack = state.current
        if (current && (currentTrack == null || state.selection.capabilities.any { it.quality == value && it.unavailable })) return
        val targetProvider = if (current) currentTrack!!.providerId else (providerId ?: route.value.providerId)
        val targetProfile = if (current) currentTrack!!.profileId else "default"
        _qualityBusy.value = true
        action {
            try {
                val identity = provider(targetProvider, targetProfile)
                val result = core.objectResult(if (current) "provider_set_current_quality" else "provider_set_preferred_quality", identity.put("quality", value))
                if (current) snapshots.trySend(result.toString()) else {
                    val saved = result.text("preferredQuality", value)
                    when (targetProvider) {
                        "netease" -> {
                            neteaseQualityRevision++
                            _neteaseQuality.value = saved
                        }
                        "kugou" -> {
                            kugouQualityRevision++
                            _kugouQuality.value = saved
                        }
                        else -> {
                            qqQualityRevision++
                            _qqQuality.value = saved
                        }
                    }
                }
            } finally { _qualityBusy.value = false }
        }
    }

    fun setTheme(value: String) = preferenceStore.setTheme(value)
    fun setLanguage(value: String) = preferenceStore.setLanguage(value)
    fun setAllowConcurrentPlayback(value: Boolean) = preferenceStore.setAllowConcurrentPlayback(value)
    fun setLyriconEnabled(value: Boolean) = preferenceStore.setLyriconEnabled(value)
    fun setDesktopLyrics(value: DesktopLyricsPreferences) = preferenceStore.setDesktopLyrics(value)
    fun reloadDesktopLyricsFromStorage() = preferenceStore.reloadDesktopLyricsFromStorage()
    fun setLyrics(value: NativeLyricPreferences) = preferenceStore.setLyrics(value)
    fun setAppearance(value: NativeAppearancePreferences) = preferenceStore.setAppearance(value)
    fun setLyricPresets(value: NativeLyricPresetPreferences) = preferenceStore.setLyricPresets(value)
    fun localizedString(resource: Int): String = getApplication<Application>().withNativeLanguage(preferences.value).getString(resource)
    fun dismissMessage() { _message.value = null }
    fun notify(resource: Int) { _message.value = NativeText(resource) }
    fun notify(resource: Int, vararg args: Any) { _message.value = NativeText(resource, *args) }
    fun notify(text: NativeText) { _message.value = text }

    suspend fun refreshAccount() {
        val scope = route.value.providerId to route.value.profileId
        val value = core.objectResult("provider_account_snapshot", provider(scope.first, scope.second))
        if (scope != (route.value.providerId to route.value.profileId)) return
        val next = AccountUi.parse(value)
        val previous = _account.value
        if (accountScope != scope || next.revision != previous.revision || next.authenticated != previous.authenticated || next.identity != previous.identity) {
            cancelPlaybackPreparation()
            cancelQueueExpansion()
            favoriteAuthorityJob?.cancel()
            favoriteAuthorityRevision = null
            favoriteMutationVersions.clear()
            pageCache.clear()
            _favorites.value = emptyMap()
            _playlistSummaries.value = emptyMap()
            _playlistErrors.value = emptyMap()
            closePicker()
            if (route.value.kind in setOf("favorites", "recent", "account-playlists", "account-playlist")) {
                _page.value = PageState(CatalogPage(titleFor(route.value.kind)), loading = true)
            }
        }
        _account.value = next
        accountScope = scope
        syncPhoneLoginAttempt(next)
        if (scope.first == "qqmusic") MobileLoginOwner.adopt(value, "qqmusic")
        hydrateFavorites()
    }

    private fun hydrateFavorites() {
        val snapshot = account.value
        if (!snapshot.authenticated || !snapshot.canRead("favorites") || favoriteAuthorityRevision == snapshot.revision || favoriteAuthorityJob?.isActive == true) return
        favoriteAuthorityJob = viewModelScope.launch {
            try {
                val version = favoriteMutationSerial
                val source = NativeRoute("favorites", providerId = snapshot.providerId, profileId = snapshot.profileId)
                val page = catalog.load(source, false, 1, null)
                if (account.value.revision != snapshot.revision || !account.value.authenticated || page.raw.optLong("authRevision", -1) != snapshot.revision) return@launch
                _favorites.value += page.tracks.filter { it.key !in _pendingFavorites.value && (favoriteMutationVersions[it.key] ?: 0) <= version }.associate { it.key to true }
                favoriteAuthorityRevision = snapshot.revision
                if (route.value.kind != "favorites" && favoriteMutationSerial == version) pageCache.putIfAbsent(source, page.copy(hasMore = page.hasMore && !page.stale) to 1)
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { /* Keep catalog playback available; the library still exposes retry. */ }
        }
    }

    private fun startAccountRevalidation() {
        revalidationJob?.cancel()
        revalidationJob = viewModelScope.launch {
            var restoreRetry = 0
            while (observing) {
                val snapshot = account.value
                val retry = snapshot.restoreNeedsRetry
                val now = android.os.SystemClock.elapsedRealtime()
                if (!_accountBusy.value && (snapshot.authenticated || retry) && now - lastAccountRefreshAt >= if (retry) 5_000 else 60_000) {
                    accountAction { syncInBackground("provider_account_refresh") { revalidateAccount(background = true) } }?.join()
                }
                val stillRetry = account.value.restoreNeedsRetry
                if (stillRetry) delay(listOf(5_000L, 15_000L, 30_000L, 60_000L)[restoreRetry.coerceAtMost(3)].also { restoreRetry++ })
                else { restoreRetry = 0; delay(5 * 60_000L) }
            }
        }
    }

    fun openPhoneLogin() {
        if (_phoneLogin.value.open) return
        _phoneLogin.value = PhoneLoginUi(open = true, countryCode = _phoneLogin.value.countryCode.ifBlank { "86" })
    }

    fun dismissPhoneLogin() {
        val state = _phoneLogin.value
        if (state.busy) return
        val attempt = state.attemptId
        _phoneLogin.value = PhoneLoginUi()
        if (attempt.isNotBlank()) cancelPhoneAttempt(attempt)
    }

    fun changePhoneNumber() {
        val state = _phoneLogin.value
        if (state.busy) return
        val attempt = state.attemptId
        _phoneLogin.update { it.copy(attemptId = "", code = "", expiresAtMs = null, resendAtMs = null,
            securityUrl = "", securityAutoLaunch = false, securityAutoLaunchUsed = false,
            notice = null, error = null) }
        if (attempt.isNotBlank()) cancelPhoneAttempt(attempt)
    }

    fun consumePhoneSecurityAutoLaunch() {
        _phoneLogin.update {
            if (!it.securityAutoLaunch && it.securityAutoLaunchUsed) it
            else it.copy(securityAutoLaunch = false, securityAutoLaunchUsed = true)
        }
    }

    fun clearPhoneSecurityAutoLaunch() {
        _phoneLogin.update { it.copy(securityAutoLaunch = false) }
    }

    private fun cancelPhoneAttempt(attempt: String) {
        viewModelScope.launch {
            runCatching { core.invoke("provider_auth_cancel", provider().put("attemptId", attempt), host = true) }
            runCatching { refreshAccount() }
        }
    }

    fun updatePhoneCountryCode(value: String) {
        val countryCode = phoneDigits(value, 3)
        _phoneLogin.update {
            if (it.countryCode == countryCode) it.copy(error = null)
            else it.copy(countryCode = countryCode, error = null, securityUrl = "",
                securityAutoLaunch = false, securityAutoLaunchUsed = false)
        }
    }

    fun updatePhoneNumber(value: String) {
        val phone = phoneDigits(value, 20)
        _phoneLogin.update {
            if (it.phone == phone) it.copy(error = null)
            else it.copy(phone = phone, error = null, securityUrl = "",
                securityAutoLaunch = false, securityAutoLaunchUsed = false)
        }
    }
    fun updatePhoneCode(value: String) { _phoneLogin.update { it.copy(code = phoneDigits(value, 8), error = null) } }

    fun sendPhoneLoginCode() {
        val state = _phoneLogin.value
        val now = android.os.SystemClock.elapsedRealtime()
        if (_accountBusy.value || state.busy || !state.validPhone || (state.resendAtMs ?: 0L) > now) return
        val phone = state.normalizedPhone
        val country = state.normalizedCountryCode ?: return
        val scope = route.value.providerId to route.value.profileId
        _accountBusy.value = true
        _phoneLogin.update { it.copy(sending = true, verifying = false, error = null, notice = null, securityUrl = "") }
        viewModelScope.launch {
            try {
                val result = core.objectResult("provider_auth_phone_send",
                    provider(scope.first, scope.second).put("phone", phone).put("countryCode", country), host = true)
                when (result.text("status")) {
                    "sent" -> {
                        val attempt = result.text("attemptId")
                        if (attempt.isBlank()) throw CoreFailure("core.protocol", "")
                        _phoneLogin.update {
                            it.copy(sending = false, countryCode = country.toString(), phone = phone, attemptId = attempt,
                                expiresAtMs = if (result.isNull("expiresAtMs")) null else result.optLong("expiresAtMs"),
                                resendAtMs = android.os.SystemClock.elapsedRealtime() + PHONE_RESEND_INTERVAL_MS,
                                notice = NativeText(R.string.native_phone_code_sent), error = null)
                        }
                    }
                    "captcha-required" -> {
                        val securityUrl = safePhoneSecurityUrl(result.text("securityUrl")).orEmpty()
                        _phoneLogin.update {
                            it.copy(sending = false, securityUrl = securityUrl,
                                securityAutoLaunch = securityUrl.isNotBlank() && !it.securityAutoLaunchUsed,
                                error = NativeText(R.string.native_phone_captcha_required))
                        }
                    }
                    "frequency-limited" -> {
                        _phoneLogin.update { it.copy(sending = false, attemptId = "", expiresAtMs = null,
                            resendAtMs = android.os.SystemClock.elapsedRealtime() + PHONE_RATE_LIMIT_COOLDOWN_MS,
                            error = NativeText(R.string.native_phone_rate_limited)) }
                    }
                    else -> throw CoreFailure("core.protocol", "")
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                _phoneLogin.update { it.copy(attemptId = "", expiresAtMs = null, error = phoneLoginErrorText(error)) }
            } finally {
                _accountBusy.value = false
                _phoneLogin.update { it.copy(sending = false) }
            }
            runCatching { refreshAccount() }
        }
    }

    fun verifyPhoneLoginCode() {
        val state = _phoneLogin.value
        if (_accountBusy.value || state.busy || !state.hasAttempt || !state.validCode) return
        val attempt = state.attemptId
        val code = phoneDigits(state.code, 8)
        val scope = route.value.providerId to route.value.profileId
        _accountBusy.value = true
        _phoneLogin.update { it.copy(verifying = true, sending = false, error = null, notice = null) }
        viewModelScope.launch {
            try {
                core.invoke("provider_auth_phone_verify",
                    provider(scope.first, scope.second).put("attemptId", attempt).put("authCode", code), host = true)
                _phoneLogin.value = PhoneLoginUi(countryCode = state.countryCode)
                refreshAccount()
                pageCache.clear()
                load(refresh = true)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                val keep = phoneAttemptKeepsRetries(error)
                _phoneLogin.update { it.copy(verifying = false, attemptId = if (keep) it.attemptId else "",
                    expiresAtMs = if (keep) it.expiresAtMs else null, error = phoneLoginErrorText(error)) }
                if (!keep) runCatching { refreshAccount() }
            } finally {
                _accountBusy.value = false
                _phoneLogin.update { it.copy(verifying = false) }
            }
        }
    }

    private fun syncPhoneLoginAttempt(account: AccountUi) {
        val current = _phoneLogin.value
        if (!current.open) return
        if (account.authenticated) {
            _phoneLogin.value = PhoneLoginUi(countryCode = current.countryCode)
            return
        }
        if (current.attemptId.isBlank() || account.attempt == current.attemptId) return
        _phoneLogin.update {
            it.copy(attemptId = "", expiresAtMs = null,
                error = it.error ?: when (account.state) {
                    "expired" -> NativeText(R.string.native_phone_attempt_expired)
                    "cancelled" -> NativeText(R.string.native_login_cancelled)
                    "protocol-error" -> if (account.upstreamCode == 20279) NativeText(R.string.native_login_device_limit) else null
                    else -> null
                })
        }
    }

    fun startLogin(method: String, oauth: (JSONObject) -> Unit, mobile: (String) -> Unit) = accountAction {
        val scope = route.value.providerId to route.value.profileId
        when {
            MobileLoginPolicy.shouldUseQrLogin(scope.first, method) -> {
                val snapshot = core.objectResult("provider_auth_start",
                    provider(scope.first, scope.second).put("mobile", false), host = true)
                MobileLoginOwner.adopt(snapshot, scope.first)
                refreshAccount()
            }
            MobileLoginPolicy.shouldUseQqMusicApp(scope.first, method) -> {
                var snapshot = core.objectResult("provider_account_snapshot", provider(scope.first, scope.second))
                if (snapshot.text("state") !in MobileLoginLeaseRegistryStates) snapshot = core.objectResult("provider_auth_start", provider(scope.first, scope.second).put("mobile", true), host = true)
                MobileLoginOwner.adopt(snapshot, scope.first)
                MobileLoginPolicy.validateLaunchUrl(snapshot.text("launchUrl"))?.let { mobile(it.authorizationUrl) }
                refreshAccount()
            }
            else -> {
                val prepared = core.objectResult("provider_auth_oauth_prepare", provider(scope.first, scope.second).put("methodId", method), host = true)
                oauthAttempt = prepared.text("attemptId").takeIf(String::isNotBlank)
                oauthScope = scope
                if (oauthAttempt == null) throw CoreFailure("native.login.invalid", "")
                refreshAccount()
                try { oauth(prepared) } catch (error: Exception) { finishOAuth(null); throw error }
            }
        }
    }

    fun finishOAuth(callback: String?, cookies: String? = null) = action {
        val attempt = oauthAttempt ?: return@action
        oauthAttempt = null
        val scope = oauthScope ?: (route.value.providerId to route.value.profileId)
        oauthScope = null
        val params = provider(scope.first, scope.second).put("attemptId", attempt)
        if (cookies != null) params.put("browserSessionCookies", JSONArray(cookies))
        if (callback == null) core.invoke("provider_auth_oauth_cancel", params, host = true)
        else core.invoke("provider_auth_oauth_complete", params.put("callbackUrl", callback), host = true)
        refreshAccount()
        pageCache.clear()
        load(refresh = true)
    }

    fun cancelLogin() = accountAction {
        val attempt = _account.value.attempt
        if (attempt.isNotBlank()) core.invoke("provider_auth_cancel", provider().put("attemptId", attempt), host = true)
        refreshAccount()
    }

    fun refreshQr() = accountAction {
        val attempt = account.value.attempt
        if (attempt.isNotBlank()) {
            val scope = route.value.providerId to route.value.profileId
            val snapshot = core.objectResult("provider_auth_refresh", provider(scope.first, scope.second).put("attemptId", attempt), host = true)
            if (scope.first == "qqmusic") MobileLoginOwner.adopt(snapshot, scope.first)
        }
        refreshAccount()
    }

    fun signOut() = accountAction {
        core.invoke("provider_sign_out", provider())
        refreshAccount()
        pageCache.clear()
        load(refresh = route.value.kind != "home")
    }

    fun previewIssue(category: String, summary: String, description: String) {
        if (category !in setOf("bug", "playback", "provider", "lyrics", "ui", "other") ||
            summary.isBlank() || _issueState.value.busy) return
        val draftKey = listOf(category, summary, description).joinToString("\u0000")
        _issueState.value = NativeIssueState(draftKey = draftKey, busy = true)
        action {
            try {
                val details = withContext(Dispatchers.IO) { androidSupportDetails(getApplication<Application>()) }
                val result = core.objectResult("issue_reporter_preview", JSONObject()
                    .put("draft", JSONObject().put("category", category)
                        .put("summary", summary).put("description", description))
                    .put("request", JSONObject())
                    .put("hostDetails", androidSupportText(details)))
                val title = brandIssueReportText(result.text("title"))
                val body = brandIssueReportText(result.text("body"))
                val (issueUrl, tooLong) = buildProjectIssueUrl(title, body)
                _issueState.value = NativeIssueState(draftKey = draftKey, preview = NativeIssuePreview(
                    title, body, issueUrl, tooLong || result.optBoolean("tooLongForBrowser")))
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { _issueState.value = NativeIssueState(draftKey = draftKey, error = true) }
        }
    }

    fun copyIssueReport(context: Context, openWebsite: Boolean = false) {
        val preview = _issueState.value.preview ?: return
        if (_issueState.value.busy) return
        notify(copyFeedbackReport(context, preview.text, openWebsite))
    }

    fun openIssuePreview(context: Context) {
        val preview = _issueState.value.preview ?: return
        if (_issueState.value.busy) return
        val url = if (preview.tooLong) GITHUB_ISSUES else preview.url
        _issueState.value = _issueState.value.copy(busy = true)
        action {
            try {
                if (!isProjectIssueUrl(url)) throw CoreFailure("core.protocol", "")
                if (preview.tooLong) {
                    notify(copyFeedbackReport(context, preview.text, openWebsite = true))
                    return@action
                }
                try {
                    openProjectUrl(context, url)
                } catch (_: Exception) {
                    val copied = copyFeedbackReport(context, preview.text, openWebsite = false)
                    notify(if (copied == R.string.native_issue_copied) R.string.native_issue_browser_unavailable else copied)
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { _message.value = errorText(error, R.string.native_issue_failed) }
            finally { _issueState.value = _issueState.value.copy(busy = false) }
        }
    }

    fun loadDiagnostics() {
        if (_diagnostics.value.busy || _diagnostics.value.loading) return
        _diagnostics.value = _diagnostics.value.copy(loading = true, error = false)
        action {
            try {
                val details = withContext(Dispatchers.IO) { androidSupportDetails(getApplication<Application>()) }
                val systemExit = details.optJSONObject("lastAbnormalExit")?.let {
                    NativeAbnormalExit(it.getString("reason"), it.getLong("time"))
                }
                val managedExit = details.optJSONObject("lastManagedCrash")?.optLong("time")?.takeIf { it > 0 }?.let {
                    NativeAbnormalExit("java-crash", it)
                }
                val lastExit = listOfNotNull(systemExit, managedExit).maxByOrNull { it.timeMs }
                _diagnostics.value = _diagnostics.value.copy(lastExit = lastExit)
                val result = core.objectResult("diagnostics_snapshot", JSONObject().put("request", JSONObject()))
                val errors = result.optJSONArray("recentErrors").objects().takeLast(20).map {
                    listOf(it.text("domain"), it.text("code"), it.text("message")).filter(String::isNotBlank).joinToString(" · ")
                }
                _diagnostics.value = NativeDiagnosticsState(
                    logLevel = result.text("logLevel", "info"), recentErrors = errors, lastExit = lastExit,
                )
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { _diagnostics.value = _diagnostics.value.copy(loading = false, error = true) }
        }
    }

    fun setDiagnosticsLevel(level: String) {
        if (NativeLogDetail.entries.none { it.key == level } || _diagnostics.value.busy || _diagnostics.value.loading) return
        if (_diagnostics.value.logLevel == level && !_diagnostics.value.error) return
        _diagnostics.value = _diagnostics.value.copy(busy = true)
        action {
            try {
                val applied = core.invoke("diagnostics_set_log_level", JSONObject().put("level", level))
                if (applied != level) throw CoreFailure("core.protocol", "")
                _diagnostics.value = _diagnostics.value.copy(logLevel = level)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                _message.value = errorText(error, R.string.native_action_failed)
            }
            finally { _diagnostics.value = _diagnostics.value.copy(busy = false) }
        }
    }

    fun clearDiagnosticLogs() {
        if (_diagnostics.value.busy || _diagnostics.value.loading) return
        _diagnostics.value = _diagnostics.value.copy(busy = true)
        action {
            try {
                val result = core.invoke("diagnostics_clear_logs")
                val deleted = (result as? Number)?.toLong()
                _message.value = if (deleted == null) NativeText(R.string.native_diag_logs_cleared)
                    else NativeText(R.string.native_diag_logs_cleared_count, deleted)
                _diagnostics.value = _diagnostics.value.copy(busy = false)
                loadDiagnostics()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                _diagnostics.value = _diagnostics.value.copy(busy = false)
                _message.value = errorText(error, R.string.native_action_failed)
            }
        }
    }

    fun shareDiagnosticBundle(context: Context) {
        if (_diagnostics.value.busy || _diagnostics.value.loading) return
        _diagnostics.value = _diagnostics.value.copy(busy = true)
        action {
            try {
                val directory = File(getApplication<Application>().cacheDir, "diagnostics")
                val file = File(directory, "YA3MC-diagnostics-" + System.currentTimeMillis() + ".zip")
                val target = exportDiagnosticBundle(file)
                val uri = FileProvider.getUriForFile(context, context.packageName + ".diagnostics", target)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(send, localizedString(R.string.native_diag_export))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { _message.value = NativeText(R.string.native_diag_export_failed) }
            finally { _diagnostics.value = _diagnostics.value.copy(busy = false) }
        }
    }

    private data class DiagnosticUploadAttempt(
        val id: String, val description: String, val file: File, val exported: Boolean = false,
    )

    private suspend fun exportDiagnosticBundle(file: File, description: String = ""): File {
        val details = withContext(Dispatchers.IO) {
            file.parentFile?.mkdirs()
            androidSupportDetails(getApplication<Application>())
        }
        val request = JSONObject().put("includeLogs", true).put("overrideUnresolved", false)
            .put("hostPayload", details)
        if (description.isNotEmpty()) request.put("description", description)
        val result = core.objectResult("diagnostics_export_bundle_to", JSONObject()
            .put("path", file.absolutePath).put("request", request), host = true)
        return withContext(Dispatchers.IO) {
            val target = File(result.text("path")).canonicalFile
            if (target != file.canonicalFile || !target.isFile || target.length() == 0L) {
                throw CoreFailure("core.protocol", "")
            }
            target
        }
    }

    fun submitDiagnosticBundle(description: String) {
        if (_diagnosticUpload.value.busy || _diagnostics.value.busy || _diagnostics.value.loading) return
        val normalized = description.trim()
        if (normalized.toByteArray(Charsets.UTF_8).size > DIAGNOSTIC_DESCRIPTION_MAX_BYTES) return
        discardDiagnosticUpload()
        val id = UUID.randomUUID().toString()
        val directory = File(getApplication<Application>().cacheDir, "diagnostic-uploads")
        val attempt = DiagnosticUploadAttempt(id, normalized, File(directory, "$id.zip"))
        diagnosticUploadAttempt = attempt
        runDiagnosticUpload(attempt)
    }

    fun retryDiagnosticBundle() {
        if (_diagnosticUpload.value.busy || !_diagnosticUpload.value.canRetry || _diagnostics.value.busy || _diagnostics.value.loading) return
        diagnosticUploadAttempt?.let(::runDiagnosticUpload)
    }

    private fun discardDiagnosticUpload() {
        diagnosticUploadAttempt?.file?.delete()
        diagnosticUploadAttempt = null
    }

    private fun runDiagnosticUpload(attempt: DiagnosticUploadAttempt) {
        _diagnosticUpload.value = NativeDiagnosticUploadState(preparing = true)
        action {
            try {
                if (attempt.exported) {
                    if (!withContext(Dispatchers.IO) { attempt.file.isFile }) {
                        discardDiagnosticUpload()
                        _diagnosticUpload.value = NativeDiagnosticUploadState(error = R.string.native_diag_upload_missing)
                        return@action
                    }
                } else {
                    withContext(Dispatchers.IO) {
                        // Files from a terminated upload process are private cache entries.
                        attempt.file.parentFile?.listFiles()?.forEach {
                            if (it != attempt.file && it.isFile && it.extension == "zip") it.delete()
                        }
                    }
                    exportDiagnosticBundle(attempt.file, attempt.description)
                    diagnosticUploadAttempt = attempt.copy(exported = true)
                }
                _diagnosticUpload.value = NativeDiagnosticUploadState(progress = 0)
                val receipt = withContext(Dispatchers.IO) {
                    uploadDiagnostics(attempt.file, attempt.id) { progress ->
                        _diagnosticUpload.update { current ->
                            if (current.progress != null) current.copy(progress = progress) else current
                        }
                    }
                }
                discardDiagnosticUpload()
                _diagnosticUpload.value = NativeDiagnosticUploadState(receipt = receipt)
            } catch (error: CancellationException) {
                discardDiagnosticUpload()
                _diagnosticUpload.value = NativeDiagnosticUploadState()
                throw error
            } catch (error: Exception) {
                val exported = diagnosticUploadAttempt?.exported == true
                val status = (error as? DiagnosticUploadHttpError)?.status
                val serverUnavailable = status != null && status in 500..599
                val canRetry = status == null || status == 408 || status == 429 || serverUnavailable
                if (!canRetry) discardDiagnosticUpload()
                val message = when {
                    !exported -> R.string.native_diag_export_failed
                    status == 413 || status == 414 -> R.string.native_diag_upload_too_large
                    status == 429 -> R.string.native_diag_upload_rate_limit
                    serverUnavailable -> R.string.native_diag_upload_server_unavailable
                    status == null || status == 408 -> R.string.native_diag_upload_failed
                    else -> R.string.native_diag_upload_rejected
                }
                _diagnosticUpload.value = NativeDiagnosticUploadState(error = message, canRetry = canRetry)
            }
        }
    }

    fun checkForUpdates() {
        if (_updateState.value.loading) return
        _updateState.value = NativeUpdateState(loading = true)
        action {
            val result = withContext(Dispatchers.IO) { checkUpdate() }
            _updateState.value = when (result) {
                is AndroidUpdateResult.Available -> NativeUpdateState(
                    checked = true, availableVersion = result.release.versionName,
                    releaseUrl = result.release.releaseUrl, notes = result.release.notes)
                AndroidUpdateResult.NotAvailable -> NativeUpdateState(checked = true)
                is AndroidUpdateResult.Error -> NativeUpdateState(checked = true, error = true)
            }
        }
    }

    fun openProjectLink(context: Context, url: String) = action {
        try { openProjectUrl(context, url) }
        catch (_: Exception) { _message.value = NativeText(R.string.native_action_failed) }
    }

    fun loadStatistics(range: String = _statistics.value.range, quiet: Boolean = false) {
        if (range !in setOf("7-days", "30-days", "365-days", "all-time") || _statistics.value.clearing) return
        statisticsJob?.cancel()
        // Different ranges must not display stale numbers under the newly selected label.
        val previous = _statistics.value
        val snapshot = previous.snapshot.takeIf { previous.range == range }
        _statistics.value = NativeStatisticsState(range, snapshot, loading = !quiet || snapshot == null)
        statisticsJob = viewModelScope.launch {
            try {
                val result = core.objectResult("statistics_snapshot", JSONObject().put("range", range))
                _statistics.value = NativeStatisticsState(range, NativeStatisticsSnapshot.parse(result))
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                _statistics.value = _statistics.value.copy(loading = false, error = true)
            }
        }
    }

    fun loadOfficialStatistics(force: Boolean = false) {
        val account = _account.value
        if (!account.authenticated || account.providerId != "qqmusic") return
        val current = _officialStatistics.value
        if (current.loading) return
        if (!force && current.data != null) return
        officialStatisticsJob?.cancel()
        _officialStatistics.value = current.copy(loading = current.data == null, refreshing = current.data != null)
        officialStatisticsJob = viewModelScope.launch {
            try {
                val result = core.objectResult("qqmusic_account_listening_statistics")
                _officialStatistics.value = NativeOfficialStatisticsState(data = result)
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                _officialStatistics.value = _officialStatistics.value.copy(loading = false, refreshing = false, error = true)
            }
        }
    }

    fun loadOfficialStatisticsDetail(card: JSONObject, force: Boolean = false) {
        val id = card.text("id")
        val cmd = card.optLong("cmd")
        if (id.isBlank() || cmd == 0L) return
        val state = _officialStatistics.value
        val previous = state.details[id]
        if (previous?.loading == true || (!force && previous?.data != null)) return
        _officialStatistics.value = state.copy(details = state.details + (id to OfficialStatisticsDetailState(loading = true)))
        viewModelScope.launch {
            try {
                val params = JSONObject().put("cmd", cmd).put("tjReport", card.text("tjReport"))
                if (!card.isNull("ext")) params.put("ext", card.opt("ext"))
                val result = core.objectResult("qqmusic_account_listening_statistics_detail", params)
                val latest = _officialStatistics.value
                _officialStatistics.value = latest.copy(details = latest.details + (id to OfficialStatisticsDetailState(data = result)))
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                val latest = _officialStatistics.value
                _officialStatistics.value = latest.copy(details = latest.details + (id to OfficialStatisticsDetailState(error = true)))
            }
        }
    }

    fun exportStatistics(format: String, context: Context) {
        if (format !in setOf("json", "csv")) return
        val current = _statistics.value
        if (current.exporting != null || current.clearing) return
        val range = current.range
        val directory = File(getApplication<Application>().cacheDir, "statistics").apply { mkdirs() }
        val file = File(directory, "YA3MC-statistics-$range.$format")
        _statistics.value = current.copy(exporting = format)
        viewModelScope.launch {
            try {
                val result = core.objectResult("statistics_export_to", JSONObject().put("request",
                    JSONObject().put("range", range).put("format", format).put("path", file.absolutePath)), host = true)
                val target = File(result.text("path").ifBlank { file.absolutePath })
                _message.value = NativeText(R.string.native_stats_exported_count, result.optLong("sessionCount"))
                if (target.isFile) {
                    val uri = FileProvider.getUriForFile(context, context.packageName + ".diagnostics", target)
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = if (format == "json") "application/json" else "text/csv"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(send, localizedString(R.string.native_stats_export)).apply {
                        if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(chooser)
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                android.util.Log.e(
                    "StatsExport",
                    "export failed format=$format code=${(error as? CoreFailure)?.code} msg=${error.message}",
                    error,
                )
                _message.value = errorText(error, R.string.native_stats_export_failed)
            } finally {
                _statistics.value = _statistics.value.copy(exporting = null)
            }
        }
    }

    fun importStatistics(uri: android.net.Uri, context: Context) {
        val current = _statistics.value
        if (current.exporting != null || current.clearing) return
        _statistics.value = current.copy(exporting = "import")
        viewModelScope.launch {
            try {
                org.yaqmc.android.netease.NeteaseRuntime.ensureInitialized(getApplication())
                val raw = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: throw IllegalStateException("无法读取所选文件")
                }
                val imported = withContext(Dispatchers.IO) {
                    org.yaqmc.android.netease.NeteaseRuntime.localStats.importFromJson(raw)
                }
                _message.value = NativeText(R.string.native_stats_imported_count, imported)
                loadStatistics()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                android.util.Log.e("StatsExport", "import failed: ${error.message}", error)
                _message.value = NativeText(R.string.native_stats_import_failed)
            } finally {
                _statistics.value = _statistics.value.copy(exporting = null)
            }
        }
    }

    fun compactStatistics(context: Context) {
        if (_statistics.value.clearing || _statistics.value.exporting != null) return
        _statistics.value = _statistics.value.copy(exporting = "compact")
        viewModelScope.launch {
            try {
                val (dbResult, localPair) = withContext(Dispatchers.IO) {
                    val db = org.yaqmc.android.core.LocalDatabaseCompactor.compactNow(context)
                    val local = org.yaqmc.android.netease.NeteaseRuntime.let {
                        it.ensureInitialized(context)
                        it.localStats.compactNow()
                    }
                    db to local
                }
                val totalBefore = dbResult.beforeBytes + localPair.first
                val totalAfter = dbResult.afterBytes + localPair.second
                val totalSaved = (totalBefore - totalAfter).coerceAtLeast(0L)
                _statistics.value = _statistics.value.copy(exporting = null)
                _message.value = when {
                    dbResult.scheduledOnRestart -> NativeText(
                        R.string.native_stats_compact_deferred,
                        readableBytes(totalSaved),
                    )
                    totalSaved > 0L -> NativeText(
                        R.string.native_stats_compact_done,
                        readableBytes(totalSaved),
                        readableBytes(totalAfter),
                    )
                    else -> NativeText(
                        R.string.native_stats_compact_already_small,
                        readableBytes(totalAfter),
                    )
                }
                loadStatistics(quiet = true)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                _statistics.value = _statistics.value.copy(exporting = null)
                _message.value = NativeText(R.string.native_action_failed)
            }
        }
    }

    fun clearStatistics() {
        if (_statistics.value.clearing) return
        statisticsRefreshJob?.cancel()
        statisticsJob?.cancel()
        _statistics.value = _statistics.value.copy(clearing = true, loading = false)
        viewModelScope.launch {
            try {
                val result = core.objectResult("statistics_clear")
                lastStatisticsRevision = maxOf(lastStatisticsRevision, result.optLong("revision"))
                _statistics.value = _statistics.value.copy(clearing = false, snapshot = null)
                _message.value = NativeText(R.string.native_stats_cleared_count, result.optLong("deletedSessions"))
                loadStatistics()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                _statistics.value = _statistics.value.copy(clearing = false, error = true)
                _message.value = errorText(error, R.string.native_action_failed)
            }
        }
    }

    fun cacheStats(clear: Boolean = false) {
        if (_cacheBusy.value) return
        _cacheBusy.value = true
        _cacheError.value = false
        viewModelScope.launch {
            try {
                _cache.value = NativeCacheStats.parse(core.objectResult(if (clear) "app_clear_cache" else "app_cache_stats"))
                if (clear) _message.value = NativeText(R.string.native_cache_cleared)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                _cacheError.value = true
                _message.value = errorText(error, R.string.native_action_failed)
            }
            finally { _cacheBusy.value = false }
        }
    }

    fun refreshAccountSession() = accountAction { revalidateAccount(background = false) }

    private suspend fun revalidateAccount(background: Boolean) {
        lastAccountRefreshAt = android.os.SystemClock.elapsedRealtime()
        val before = account.value
        val scope = route.value.providerId to route.value.profileId
        if (background) {
            syncInBackground("provider_account_refresh") { core.invoke("provider_account_refresh", provider(scope.first, scope.second)) }
        } else {
            core.invoke("provider_account_refresh", provider(scope.first, scope.second))
        }
        if (scope != (route.value.providerId to route.value.profileId)) return
        refreshAccount()
        val home = route.value.kind == "home" || route.value.usesQqHome
        if (home) {
            if (before.authenticated != account.value.authenticated || before.identity != account.value.identity ||
                (before.restoreNeedsRetry && !account.value.restoreNeedsRetry)) {
                refreshHomeForAccountChange(before)
                return
            }
            if (background || (before.authenticated && pageJob?.isActive == true && page.value.loaded)) return
        }
        pageCache.clear()
        if (route.value.kind !in setOf("account", "settings", "library")) {
            load(refresh = !home, keepContent = home)
        }
    }

    private fun accountAction(block: suspend () -> Unit): Job? {
        if (_accountBusy.value) return null
        _accountBusy.value = true
        return action { try { block() } finally { _accountBusy.value = false } }
    }

    fun action(block: suspend () -> Unit): Job = viewModelScope.launch {
        try { block() }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) { _message.value = errorText(error, R.string.native_action_failed) }
    }

    private suspend fun <T> syncInBackground(request: String, block: suspend () -> T): T? {
        return try { block() }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) { logBackgroundFailure(request, error); null }
    }

    private fun logBackgroundFailure(request: String, error: Exception) {
        val code = when (val code = (error as? CoreFailure)?.code) {
            "core.protocol", "core.command_error", "core.unavailable", "core.timeout", "host.denied", "timeout" -> code
            null -> "unexpected"
            else -> "request-failed"
        }
        val message = "$request · $code"
        Log.w("YaqmcSync", message)
        viewModelScope.launch {
            try {
                core.invoke("diagnostics_log_frontend", JSONObject().put("entries", JSONArray().put(JSONObject()
                    .put("level", "warn").put("target", "android.sync").put("message", message))))
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { /* Logcat already contains the failure. */ }
        }
    }

    private fun errorText(error: Exception, fallback: Int): NativeText {
        if ((error as? CoreFailure)?.code == "queue.cross_provider") {
            return NativeText(error.message?.takeIf(String::isNotBlank) ?: "暂不支持跨平台加入当前播放队列")
        }
        val resource = when ((error as? CoreFailure)?.code) {
            "favorite.failed" -> R.string.native_favorite_unconfirmed
            "timeout" -> R.string.native_timeout
            "unsupported-operation" -> R.string.native_not_supported
            "authentication-expired" -> R.string.native_session_expired
            "native.mutation.unknown" -> R.string.native_mutation_unknown
            "native.mutation.rejected" -> R.string.native_mutation_rejected
            "native.login.invalid" -> R.string.native_login_invalid
            "native.login.config" -> R.string.native_login_config_invalid
            "native.create.unconfirmed" -> R.string.native_create_unconfirmed
            "core.protocol" -> R.string.native_request_failed
            "audio.focus" -> R.string.native_audio_focus
            "native.share.invalid" -> R.string.native_share_unavailable
            "native.share.public" -> R.string.native_share_public_unavailable
            "native.playlist.incomplete" -> R.string.native_playlist_play_failed
            else -> null
        }
        return NativeText(resource ?: fallback)
    }

    companion object {
        private const val PHONE_RESEND_INTERVAL_MS = 60_000L
        private const val PHONE_RATE_LIMIT_COOLDOWN_MS = 30_000L
        private val MobileLoginLeaseRegistryStates = setOf("starting-login", "waiting-for-scan", "waiting-for-confirmation")
        fun provider(id: String = "qqmusic") = JSONObject().put("providerId", id)
    }
}
