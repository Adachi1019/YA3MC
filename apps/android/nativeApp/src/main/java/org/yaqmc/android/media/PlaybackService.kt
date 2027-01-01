package org.yaqmc.android.media

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import org.yaqmc.android.BuildConfig
import org.yaqmc.android.core.CoreManager
import org.yaqmc.android.kugou.KugouRuntime
import org.yaqmc.android.lyrics.DesktopLyricsController
import org.yaqmc.android.nativeui.NativePreferenceStore
import org.yaqmc.android.netease.NeteaseRuntime
import org.yaqmc.android.rear.RearDisplayController

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private var player: CorePlayer? = null
    private var focusRequest: AudioFocusRequest? = null
    private lateinit var audioManager: AudioManager
    private lateinit var wakeLock: PowerManager.WakeLock
    private val handler = Handler(Looper.getMainLooper())
    private val focusPolicy = AudioFocusPolicy()
    private var focusHeld = false
    private var noisyReceiverRegistered = false
    private var shuttingDown = false
    private var latestRepeatMode = "off"
    private lateinit var preferences: SharedPreferences
    private var stopModeMonitoring: (() -> Unit)? = null
    private var lyricon: LyriconOutput? = null
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            NativePreferenceStore.ALLOW_CONCURRENT_PLAYBACK -> handler.post { updateConcurrentPlayback() }
            NativePreferenceStore.LYRICON_ENABLED -> handler.post { updateLyricon() }
            NativePreferenceStore.DESKTOP_LYRICS -> {
                if (!shuttingDown) DesktopLyricsController.onPreferencesChanged(this)
            }
            "lyrics" -> handler.post {
                lyricon?.onLyricPreferencesChanged()
                if (!shuttingDown) DesktopLyricsController.onPreferencesChanged(this)
            }
        }
    }
    private val callPoll = object : Runnable {
        override fun run() {
            checkCallMode()
            if (shouldMonitorCalls()) handler.postDelayed(this, 500L)
        }
    }
    private val releaseResourcesTask = Runnable {
        if (shuttingDown || player?.hasPlaybackIntent() == true) return@Runnable
        updateWakeLock(false)
        abandonAudioFocus()
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (focusPolicy.allowConcurrentPlayback || shuttingDown || focusRequest == null) return@OnAudioFocusChangeListener
        if (BuildConfig.DEBUG) android.util.Log.d("YAQMCFocus", "change=$change playbackIntent=${player?.hasPlaybackIntent()}")
        val focusChange = when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> FocusChange.GAIN
            AudioManager.AUDIOFOCUS_LOSS -> FocusChange.LOSS
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> FocusChange.LOSS_TRANSIENT
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> FocusChange.LOSS_TRANSIENT_CAN_DUCK
            else -> null
        } ?: return@OnAudioFocusChangeListener
        if (focusChange == FocusChange.GAIN) focusHeld = true
        if (focusChange != FocusChange.GAIN) focusHeld = false
        applyFocusAction(
            focusPolicy.onFocusChange(
                focusChange,
                player?.hasPlaybackIntent() == true,
            ),
        )
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            applyFocusAction(
                focusPolicy.onBecomingNoisy(player?.hasPlaybackIntent() == true),
            )
            updateCallMonitoring()
        }
    }

    override fun onCreate() {
        super.onCreate()
        active = this
        audioManager = getSystemService(AudioManager::class.java)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "yaqmc:playback")
            .apply { setReferenceCounted(false) }
        player = CorePlayer(
            Looper.getMainLooper(),
            ::requestAudioFocus,
            onUserPause = ::noteUserPause,
            onUserPlay = focusPolicy::onUserPlay,
            onPlaybackResourcesChanged = ::updatePlaybackResources,
            onStopRequested = ::stopAfterCore,
            onUserStop = ::stopAllPlaybackAndSelf,
            onRepeatModeChanged = { mode ->
                latestRepeatMode = mode
                session?.setSessionExtras(Bundle().apply { putString("yaqmc.repeatMode", mode) })
            },
        )
        preferences = getSharedPreferences("native-ui", Context.MODE_PRIVATE)
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
        updateConcurrentPlayback()
        lyricon = LyriconOutput(this, preferences)
        updateLyricon()
        DesktopLyricsController.attach(this, preferences)
        val sessionBuilder = MediaSession.Builder(this, player!!)
            .setId("yaqmc")
            .setExtras(Bundle().apply { putString("yaqmc.repeatMode", latestRepeatMode) })
        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            sessionBuilder.setSessionActivity(PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
        // The UI invokes Core directly, so no service controller binds to register this session.
        session = sessionBuilder.build().also(::addSession)
        ContextCompat.registerReceiver(
            this,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_EXPORTED,
        )
        noisyReceiverRegistered = true
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Always stop playback immediately when the user swipes the app away from recents.
        stopAllPlaybackAndSelf(fromTaskRemoved = true)
    }

    override fun onDestroy() {
        stopAllPlaybackInternal(fromTaskRemoved = false, callStopSelf = false)
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        if (active === this) active = null
        if (noisyReceiverRegistered) {
            unregisterReceiver(noisyReceiver)
            noisyReceiverRegistered = false
        }
        session?.release()
        player?.close()
        player?.release()
        session = null
        player = null
        super.onDestroy()
    }

    private fun prepareForRendererCommand(method: String): Pair<Boolean, Boolean> {
        if (shuttingDown) return false to false
        val shouldStart = method != "player_toggle" || player?.hasPlaybackIntent() != true
        if (!shouldStart) { noteUserPause(); return true to false }
        if (!requestAudioFocus()) return false to false
        focusPolicy.onUserPlay()
        player?.noteExternalPlayRequest()
        return true to true
    }

    private fun cancelPreparedPlayback() {
        player?.cancelExternalPlayRequest()
        if (player?.hasPlaybackIntent() != true) abandonAudioFocus()
    }

    private fun requestAudioFocus(): Boolean {
        if (focusPolicy.allowConcurrentPlayback) {
            if (isCallMode(audioManager.mode)) return false
            return true
        }
        if (focusHeld && !focusPolicy.awaitingFocusGain) return true
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener(focusListener, handler)
                .setWillPauseWhenDucked(true)
                .build()
                .also { focusRequest = it }
            audioManager.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                focusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN,
            )
        }
        focusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return focusHeld
    }

    private fun abandonAudioFocus() {
        if (!focusHeld && focusRequest == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let(audioManager::abandonAudioFocusRequest)
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusListener)
        }
        focusRequest = null
        focusHeld = false
    }

    private fun applyFocusAction(action: FocusAction) {
        when (action) {
            FocusAction.PAUSE -> player?.pauseForSystem()
            FocusAction.RESUME -> player?.play()
            FocusAction.NONE -> Unit
        }
    }

    private fun updatePlaybackResources(held: Boolean) {
        updateCallMonitoring()
        handler.removeCallbacks(releaseResourcesTask)
        // Keep the request registered during a temporary interruption so Android can return GAIN.
        if (focusPolicy.awaitingFocusGain || focusPolicy.awaitingCallEnd) { updateWakeLock(false); return }
        if (held) {
            if (!focusHeld && !requestAudioFocus()) {
                player?.pauseForSystem()
                return
            }
            updateWakeLock(true)
            return
        }
        // Hold WakeLock and AudioFocus across rapid track-to-track transitions (ENDED -> LOADING)
        // so background auto-advance never drops focus or CPU wake mid-switch.
        handler.postDelayed(releaseResourcesTask, RESOURCE_RELEASE_GRACE_MS)
    }

    private fun noteUserPause() {
        focusPolicy.onUserPause()
        updateCallMonitoring()
        handler.removeCallbacks(releaseResourcesTask)
        if (player?.hasPlaybackIntent() != true) {
            updateWakeLock(false)
            abandonAudioFocus()
        }
    }

    private fun updateWakeLock(held: Boolean) {
        if (held && !wakeLock.isHeld) wakeLock.acquire()
        if (!held && wakeLock.isHeld) wakeLock.release()
    }

    private fun stopAfterCore() {
        stopAllPlaybackInternal(fromTaskRemoved = false, callStopSelf = true)
    }

    private fun stopAllPlaybackAndSelf(fromTaskRemoved: Boolean = false) {
        stopAllPlaybackInternal(fromTaskRemoved = fromTaskRemoved, callStopSelf = true)
    }

    private fun stopAllPlaybackInternal(fromTaskRemoved: Boolean, callStopSelf: Boolean) {
        if (shuttingDown) {
            if (callStopSelf) stopSelf()
            return
        }
        shuttingDown = true
        if (active === this) active = null
        handler.removeCallbacks(releaseResourcesTask)
        stopCallMonitoring()
        lyricon?.release()
        lyricon = null
        if (fromTaskRemoved) {
            DesktopLyricsController.release()
        } else {
            DesktopLyricsController.hideOnStop()
        }
        runCatching { RearDisplayController.restoreOfficialSubscreenIfNeeded(this, synchronous = fromTaskRemoved) }
        // Immediately silence and tear down every playback engine synchronously with zero IPC lag.
        runCatching { NeteaseRuntime.stopImmediatelyForTaskRemoval() }
        runCatching { KugouRuntime.stopImmediatelyForTaskRemoval() }
        runCatching { CoreManager.audioBackend?.stopImmediately() }
        if (CoreManager.isReady() && CoreManager.activeEngineOwner.engine == CoreManager.PlaybackEngine.RUST) {
            runCatching { CoreManager.invokeNativeDirect("player_stop") }
        }
        abandonAudioFocus()
        updateWakeLock(false)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        if (callStopSelf) {
            session?.let { s ->
                runCatching { removeSession(s) }
            }
            stopSelf()
        }
    }

    private fun updateLyricon() {
        if (shuttingDown) return
        lyricon?.setEnabled(NativePreferenceStore.readLyriconEnabled(preferences))
    }

    private fun updateConcurrentPlayback() {
        if (shuttingDown) return
        val enabled = NativePreferenceStore.readAllowConcurrentPlayback(preferences)
        if (enabled == focusPolicy.allowConcurrentPlayback) return
        focusPolicy.setAllowConcurrentPlayback(enabled)
        if (enabled) abandonAudioFocus()
        else if (player?.hasPlaybackIntent() == true && !requestAudioFocus()) player?.pauseForSystem()
        updateCallMonitoring()
    }

    private fun shouldMonitorCalls(): Boolean = !shuttingDown &&
        (focusPolicy.allowConcurrentPlayback && player?.hasPlaybackIntent() == true || focusPolicy.awaitingCallEnd)

    private fun updateCallMonitoring() {
        if (!shouldMonitorCalls()) { stopCallMonitoring(); return }
        if (stopModeMonitoring == null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val listener = AudioManager.OnModeChangedListener { checkCallMode() }
                audioManager.addOnModeChangedListener(ContextCompat.getMainExecutor(this), listener)
                stopModeMonitoring = { audioManager.removeOnModeChangedListener(listener) }
            } else {
                handler.postDelayed(callPoll, 500L)
                stopModeMonitoring = { handler.removeCallbacks(callPoll) }
            }
        }
        checkCallMode()
    }

    private fun checkCallMode() {
        if (shuttingDown) return
        applyFocusAction(focusPolicy.onCallStateChanged(isCallMode(audioManager.mode), player?.hasPlaybackIntent() == true))
        if (!shouldMonitorCalls()) stopCallMonitoring()
    }

    private fun stopCallMonitoring() {
        stopModeMonitoring?.invoke()
        stopModeMonitoring = null
    }

    private fun isCallMode(mode: Int): Boolean = mode == AudioManager.MODE_RINGTONE ||
        mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && mode == AudioManager.MODE_CALL_SCREENING) ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            (mode == AudioManager.MODE_CALL_REDIRECT || mode == AudioManager.MODE_COMMUNICATION_REDIRECT))

    companion object {
        private const val START_TIMEOUT_MS = 2_000L
        private const val RESOURCE_RELEASE_GRACE_MS = 8_000L
        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile private var active: PlaybackService? = null

        private val PLAYBACK_START_METHODS = setOf(
            "continuation_start",
            "player_play",
            "player_play_from_queue",
            "player_play_queue_entry",
            "player_play_tracks",
            "player_toggle",
        )

        fun ensureStarted(context: Context): Boolean = runCatching {
            context.applicationContext.startService(
                Intent(context.applicationContext, PlaybackService::class.java),
            )
            true
        }.getOrDefault(false)

        fun isPlaybackStartMethod(method: String): Boolean = method in PLAYBACK_START_METHODS

        fun prepareRendererPlayback(
            context: Context,
            method: String,
            callback: (allowed: Boolean, prepared: Boolean) -> Unit,
        ) {
            if (!ensureStarted(context)) {
                callback(false, false)
                return
            }
            val deadline = SystemClock.uptimeMillis() + START_TIMEOUT_MS
            mainHandler.post(object : Runnable {
                override fun run() {
                    val service = active
                    if (service != null) {
                        val (allowed, prepared) = service.prepareForRendererCommand(method)
                        callback(allowed, prepared)
                    } else if (SystemClock.uptimeMillis() < deadline) {
                        mainHandler.postDelayed(this, 20L)
                    } else {
                        callback(false, false)
                    }
                }
            })
        }

        fun cancelPreparedRendererPlayback() {
            mainHandler.post { active?.cancelPreparedPlayback() }
        }
    }
}
