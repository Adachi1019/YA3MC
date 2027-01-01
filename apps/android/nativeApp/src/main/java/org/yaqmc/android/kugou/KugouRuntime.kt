package org.yaqmc.android.kugou

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.yaqmc.android.core.CoreManager
import org.yaqmc.android.nativeui.NativePreferenceStore
import org.yaqmc.android.netease.NeteaseLocalStats
import org.yaqmc.android.netease.NeteaseRuntime

/**
 * Process-wide holder for KuGou Concept Edition services (session, API client, scrobbler, ExoPlayer).
 */
internal object KugouRuntime {
    @Volatile private var initialized = false
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var session: KugouSessionStore
        private set
    lateinit var client: KugouClient
        private set
    lateinit var scrobbler: KugouScrobbler
        private set
    lateinit var player: KugouAudioPlayer
        private set

    private var qrPollJob: Job? = null

    fun ensureInitialized(context: Context, localStats: NeteaseLocalStats? = null) {
        if (initialized) return
        val appCtx = context.applicationContext
        val stats = localStats ?: run {
            NeteaseRuntime.ensureInitialized(appCtx)
            return
        }
        synchronized(lock) {
            if (initialized) return
            val prefs = appCtx.getSharedPreferences("native-ui", Context.MODE_PRIVATE)
            session = KugouSessionStore(AndroidKugouStorage(appCtx))
            client = KugouClient(session).apply {
                preferredQuality = NativePreferenceStore.readKugouPreferredQuality(prefs)
                restoreCachedProfile()
            }
            scrobbler = KugouScrobbler(
                client = client,
                isEnabled = { NativePreferenceStore.readKugouPlayReportEnabled(prefs) },
            )
            player = KugouAudioPlayer(
                context = appCtx,
                client = client,
                scrobbler = scrobbler,
                localStats = stats,
            )
            initialized = true
        }
    }

    fun startQrPolling() {
        qrPollJob?.cancel()
        val attemptKey = client.qrState.key
        if (attemptKey.isBlank()) return
        qrPollJob = scope.launch {
            var lastIntervalMs = 1_800L
            while (isActive) {
                delay(lastIntervalMs)
                if (client.qrState.key != attemptKey) break
                val snap = try {
                    val result = client.pollQrLogin(expectedKey = attemptKey)
                    lastIntervalMs = 1_800L
                    result
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    android.util.Log.w("KugouQr", "poll loop error: ${e.message}")
                    lastIntervalMs = 3_000L
                    continue
                }
                val state = snap.optString("state")
                val terminal = state in setOf("authenticated", "expired", "cancelled", "rejected")
                if (!terminal && client.qrState.key != attemptKey) break
                CoreManager.emitExternalEvent("account://changed", snap.toString())
                if (terminal) break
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
}
