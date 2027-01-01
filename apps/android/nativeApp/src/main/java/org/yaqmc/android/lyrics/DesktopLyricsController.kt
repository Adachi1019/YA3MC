package org.yaqmc.android.lyrics

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import org.yaqmc.android.core.CoreManager
import org.yaqmc.android.media.shouldAcceptEngineSnapshot
import org.yaqmc.android.media.shouldAcceptSnapshotRevision
import org.yaqmc.android.nativeui.DesktopLyricsPreferences
import org.yaqmc.android.nativeui.Lyrics
import org.yaqmc.android.nativeui.NativeLyricPreferences
import org.yaqmc.android.nativeui.NativeModels
import org.yaqmc.android.nativeui.NativePreferenceStore
import org.yaqmc.android.nativeui.nativeHex
import org.yaqmc.android.nativeui.objects
import org.yaqmc.android.nativeui.text

/**
 * Floating desktop lyrics overlay (`TYPE_APPLICATION_OVERLAY`).
 *
 * Design priorities:
 * - Zero polling while paused, stopped, screen off, or hidden (schedules exact next-line wakeups).
 * - Direct touch drag to reposition when unlocked; full touch pass-through (`FLAG_NOT_TOUCHABLE`)
 *   when locked so gaming and browsing underneath remain unobstructed.
 * - Live preview text while the user is inside the Desktop Lyrics settings page even when paused.
 * - Immediately torn down when playback stops or the app is swiped away from recents.
 */
internal object DesktopLyricsController : CoreManager.Callback {
    private const val DESKTOP_LYRIC_LEAD_MS = 120L
    private const val FIRST_BEAT_CALIBRATION_MS = 180L
    private const val MIN_LINE_WAIT_MS = 8L
    private const val MAX_LINE_WAIT_MS = 1_500L
    private const val OFFLOAD_QUANTIZE_EXTRAPOLATE_MS = 250L

    private val mainHandler: Handler = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        Handler.createAsync(Looper.getMainLooper())
    } else {
        Handler(Looper.getMainLooper())
    }
    private val lyricsRequestSerial = AtomicLong(0L)

    @Volatile private var appContext: Context? = null
    private var preferences: SharedPreferences? = null
    private var windowManager: WindowManager? = null
    private var powerManager: PowerManager? = null

    private var attachedToCore = false
    private var screenReceiverRegistered = false
    private var screenOn = true
    private var previewModeActive = false

    @Volatile private var desktopPrefs = DesktopLyricsPreferences()
    @Volatile private var lyricPrefs = NativeLyricPreferences()

    private var rootView: FrameLayout? = null
    private var containerView: LinearLayout? = null
    private var primaryLineView: TextView? = null
    private var translationLineView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var bgDrawable: GradientDrawable? = null
    private var viewAdded = false
    private var dragging = false

    private var activeTrackKey: String? = null
    private var activeTrackTitle: String = ""
    private var activeTrackArtist: String = ""
    private var activeLyrics: Lyrics? = null
    private var activeLyricsHasTranslation: Boolean = false
    private var lastSyncedLineText: String = ""
    private var lastSyncedTranslationText: String = ""
    private var isPlaying = false
    private var isStopped = true
    private var lastAnchorPosMs = 0L
    private var lastAnchorElapsedMs = 0L
    private var lastLiveSampleMs = -1L
    private var lastLiveSampleElapsedMs = 0L
    private var needsBeatCalibration = false
    private var lastEngine = ""
    private var lastSnapshotEngine = ""
    private var lastSnapshotGeneration = -1L
    private var lastSnapshotRevision = -1L

    private var displayedPrimaryText: String? = null
    private var displayedTranslationText: String? = null
    private var lastAppliedStyleKey: String? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    mainHandler.removeCallbacks(lineTick)
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    refreshOverlayAndSchedule()
                }
            }
        }
    }

    private val lineTick = Runnable {
        val pos = currentPlaybackPositionMs()
        updateDisplayedLyricLine(positionOverrideMs = pos)
        scheduleNextLineTick(positionOverrideMs = pos)
    }

    fun attach(context: Context, prefs: SharedPreferences) {
        val ctx = context.applicationContext
        appContext = ctx
        preferences = prefs
        windowManager = ctx.getSystemService(WindowManager::class.java)
        powerManager = ctx.getSystemService(PowerManager::class.java)
        screenOn = powerManager?.isInteractive ?: true
        desktopPrefs = DesktopLyricsPreferences.decode(prefs.getString(NativePreferenceStore.DESKTOP_LYRICS, null))
        lyricPrefs = NativeLyricPreferences.decode(prefs.getString("lyrics", null))
        runOnMainNow { syncAttachmentState() }
    }

    private fun runOnMainNow(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.postAtFrontOfQueue(block)
        }
    }

    fun onPreferencesChanged(context: Context) {
        val ctx = context.applicationContext
        if (appContext == null) {
            attach(ctx, ctx.getSharedPreferences("native-ui", Context.MODE_PRIVATE))
            return
        }
        val prefs = preferences ?: return
        runOnMainNow {
            desktopPrefs = DesktopLyricsPreferences.decode(prefs.getString(NativePreferenceStore.DESKTOP_LYRICS, null))
            lyricPrefs = NativeLyricPreferences.decode(prefs.getString("lyrics", null))
            syncAttachmentState()
            applyStyleAndPosition()
            refreshOverlayAndSchedule()
        }
    }

    fun setPreviewMode(context: Context, active: Boolean) {
        val ctx = context.applicationContext
        if (appContext == null) {
            attach(ctx, ctx.getSharedPreferences("native-ui", Context.MODE_PRIVATE))
        }
        mainHandler.post {
            previewModeActive = active
            syncAttachmentState()
            refreshOverlayAndSchedule()
        }
    }

    fun hasOverlayPermission(context: Context): Boolean =
        Settings.canDrawOverlays(context.applicationContext)

    /** Immediately hides the overlay and detaches callbacks (used on task removal / stop). */
    fun release() {
        runOnMainNow {
            mainHandler.removeCallbacks(lineTick)
            detachScreenReceiver()
            detachCore()
            removeOverlayView()
            resetTrackState()
            previewModeActive = false
        }
    }

    /** Hides overlay on stop without unregistering preferences so restarting play re-shows it. */
    fun hideOnStop() {
        val block = Runnable {
            isPlaying = false
            isStopped = true
            needsBeatCalibration = false
            resetLiveClock()
            mainHandler.removeCallbacks(lineTick)
            if (!previewModeActive) {
                removeOverlayView()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) block.run() else mainHandler.postAtFrontOfQueue(block)
    }

    /** Direct zero-IPC hook called by all 3 audio engines right after a seek. */
    fun onSeek(positionMs: Long) {
        if (!desktopPrefs.enabled) return
        val clamped = positionMs.coerceAtLeast(0L)
        runOnMainNow {
            if (!desktopPrefs.enabled || !viewAdded) return@runOnMainNow
            lastAnchorPosMs = clamped
            lastAnchorElapsedMs = SystemClock.elapsedRealtime()
            resetLiveClock()
            lastSyncedLineText = ""
            lastSyncedTranslationText = ""
            needsBeatCalibration = isPlaying
            val seekPos = (clamped + lyricPrefs.timingOffsetMs).coerceAtLeast(0L)
            updateDisplayedLyricLine(positionOverrideMs = seekPos)
            scheduleNextLineTick(positionOverrideMs = seekPos)
        }
    }

    /** Direct zero-IPC hook called by all 3 audio engines when `ExoPlayer.onIsPlayingChanged` fires. */
    fun onPlaybackStateChanged(playing: Boolean) {
        if (!desktopPrefs.enabled) return
        runOnMainNow {
            if (!desktopPrefs.enabled) return@runOnMainNow
            val changed = isPlaying != playing
            isPlaying = playing
            if (playing) isStopped = false
            resetLiveClock()
            if (playing) {
                needsBeatCalibration = true
            } else {
                needsBeatCalibration = false
            }
            if (changed || playing) {
                refreshOverlayAndSchedule(forceStyle = false)
            }
        }
    }

    private fun resetLiveClock() {
        lastLiveSampleMs = -1L
        lastLiveSampleElapsedMs = 0L
    }

    private fun syncAttachmentState() {
        val ctx = appContext ?: return
        val shouldRun = desktopPrefs.enabled && hasOverlayPermission(ctx)
        if (shouldRun) {
            if (!attachedToCore) {
                attachedToCore = true
                CoreManager.addCallback(this)
                requestSnapshot()
            }
            registerScreenReceiver()
            refreshOverlayAndSchedule()
        } else {
            mainHandler.removeCallbacks(lineTick)
            detachScreenReceiver()
            detachCore()
            removeOverlayView()
        }
    }

    private fun detachCore() {
        if (attachedToCore) {
            attachedToCore = false
            CoreManager.removeCallback(this)
        }
    }

    private fun registerScreenReceiver() {
        val ctx = appContext ?: return
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(ctx, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiverRegistered = true
    }

    private fun detachScreenReceiver() {
        val ctx = appContext ?: return
        if (!screenReceiverRegistered) return
        runCatching { ctx.unregisterReceiver(screenReceiver) }
        screenReceiverRegistered = false
    }

    private fun requestSnapshot() {
        runCatching {
            CoreManager.invoke("player_snapshot", "{}", onResponse = { json ->
                val result = runCatching { JSONObject(json).optJSONObject("result") }.getOrNull()
                if (result != null) mainHandler.post { handleSnapshot(result) }
            })
        }
    }

    override fun onCoreResponse(id: Long, json: String) = Unit

    override fun onCoreEvent(sequence: Long, channel: String, json: String) {
        if (!desktopPrefs.enabled || channel != "player://snapshot") return
        val snapshot = runCatching { JSONObject(json) }.getOrNull() ?: return
        runOnMainNow { handleSnapshot(snapshot) }
    }

    private fun handleSnapshot(snapshot: JSONObject) {
        val owner = CoreManager.activeEngineOwner
        if (!shouldAcceptEngineSnapshot(snapshot, owner)) return
        val engine = when (snapshot.optString("engine")) {
            "netease" -> "netease"
            "kugou" -> "kugou"
            else -> "rust"
        }
        val rev = snapshot.optLong("snapshotRevision", -1L)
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
        lastEngine = engine
        val prevPlaying = isPlaying
        val prevStopped = isStopped
        val phase = snapshot.text("playbackState", "idle")
        isPlaying = phase == "playing"
        isStopped = phase in setOf("idle", "stopped", "ended")
        lastAnchorPosMs = snapshot.optLong("positionMs", 0L).coerceAtLeast(0L)
        lastAnchorElapsedMs = SystemClock.elapsedRealtime()

        val queue = snapshot.optJSONArray("queue")
        val track = queue?.let { q -> q.optJSONObject(currentIndex(snapshot, q)) }
        if (track == null) {
            activeTrackKey = null
            activeTrackTitle = ""
            activeTrackArtist = ""
            activeLyrics = null
            lyricsRequestSerial.incrementAndGet()
            refreshOverlayAndSchedule()
            return
        }
        val key = trackKey(track)
        val stateChanged = (prevPlaying != isPlaying) || (prevStopped != isStopped)
        if (key != activeTrackKey) {
            resetLiveClock()
            needsBeatCalibration = isPlaying
            beginTrack(key, track)
            refreshOverlayAndSchedule(forceStyle = false)
        } else if (stateChanged) {
            resetLiveClock()
            needsBeatCalibration = isPlaying
            refreshOverlayAndSchedule(forceStyle = false)
        } else if (viewAdded && isPlaying && screenOn) {
            // Steady-state snapshot (e.g. 20s anchor sync): update lyric line only if drifted, zero relayout IPC.
            resetLiveClock()
            updateDisplayedLyricLine()
            scheduleNextLineTick()
        }
    }

    private fun currentIndex(snapshot: JSONObject, queue: JSONArray): Int {
        val count = queue.length()
        val entries = snapshot.optJSONArray("queueEntries")
        val currentId = snapshot.text("currentQueueEntryId")
        if (entries != null && currentId.isNotEmpty()) {
            for (index in 0 until minOf(entries.length(), count)) {
                if (entries.optJSONObject(index)?.text("id") == currentId) return index
            }
        }
        val index = if (snapshot.isNull("currentIndex")) -1 else snapshot.optInt("currentIndex", -1)
        return index.takeIf { it in 0 until count } ?: -1
    }

    private fun trackProvider(track: JSONObject): Pair<String, String> {
        val p = track.optJSONObject("provider")
        return (p?.text("providerId", "qqmusic") ?: "qqmusic") to (p?.text("profileId", "default") ?: "default")
    }

    private fun trackKey(track: JSONObject): String {
        val (providerId, profileId) = trackProvider(track)
        return "$providerId\u0000$profileId\u0000${track.text("id")}"
    }

    private fun beginTrack(key: String, track: JSONObject) {
        activeTrackKey = key
        activeTrackTitle = track.text("title")
        activeTrackArtist = track.optJSONArray("artists")?.objects().orEmpty()
            .map { it.text("name") }
            .filter(String::isNotBlank)
            .joinToString(", ")
        activeLyrics = null
        lastSyncedLineText = ""
        lastSyncedTranslationText = ""
        val serial = lyricsRequestSerial.incrementAndGet()
        val (providerId, profileId) = trackProvider(track)
        val id = track.text("id")
        if (id.isEmpty()) return
        runCatching {
            CoreManager.invoke(
                "provider_lyrics",
                JSONObject().put("providerId", providerId).put("profileId", profileId).put("id", id).toString(),
                onResponse = { response ->
                    val doc = runCatching {
                        JSONObject(response).takeIf { it.optBoolean("ok") }?.optJSONObject("result")
                    }.getOrNull()
                    if (doc != null) {
                        val parsed = runCatching { NativeModels.lyrics(doc) }.getOrNull()
                        if (parsed != null) {
                            runOnMainNow {
                                if (serial == lyricsRequestSerial.get()) {
                                    activeLyrics = parsed
                                    activeLyricsHasTranslation = parsed.lines.any { it.translation.isNotBlank() }
                                    needsBeatCalibration = isPlaying
                                    refreshOverlayAndSchedule(forceStyle = false)
                                }
                            }
                        }
                    }
                },
            )
        }
    }

    private fun resetTrackState() {
        activeTrackKey = null
        activeTrackTitle = ""
        activeTrackArtist = ""
        activeLyrics = null
        activeLyricsHasTranslation = false
        lastSyncedLineText = ""
        lastSyncedTranslationText = ""
        isPlaying = false
        isStopped = true
        needsBeatCalibration = false
        resetLiveClock()
        lastSnapshotEngine = ""
        lastSnapshotGeneration = -1L
        lastSnapshotRevision = -1L
        displayedPrimaryText = null
        displayedTranslationText = null
        lastAppliedStyleKey = null
        lyricsRequestSerial.incrementAndGet()
    }

    private fun currentPlaybackPositionMs(): Long {
        val nowElapsed = SystemClock.elapsedRealtime()
        val live = when (lastEngine) {
            "netease", "kugou" -> CoreManager.externalPositionProvider?.invoke()
            else -> CoreManager.audioBackend?.currentPositionForUiMs()
        }
        val base = if (live != null) {
            if (isPlaying) {
                val prev = lastLiveSampleMs
                val dt = (nowElapsed - lastLiveSampleElapsedMs).coerceAtLeast(0L)
                if (prev >= 0L && live == prev && dt in 1L..OFFLOAD_QUANTIZE_EXTRAPOLATE_MS) {
                    // Smooth over brief AudioOffload / AudioTrack.getTimestamp() step quantization.
                    prev + dt
                } else {
                    lastLiveSampleMs = live
                    lastLiveSampleElapsedMs = nowElapsed
                    live
                }
            } else {
                lastLiveSampleMs = live
                lastLiveSampleElapsedMs = nowElapsed
                live
            }
        } else if (isPlaying && lastAnchorElapsedMs > 0L) {
            lastAnchorPosMs + (nowElapsed - lastAnchorElapsedMs).coerceAtLeast(0L)
        } else {
            lastAnchorPosMs
        }
        return (base + lyricPrefs.timingOffsetMs).coerceAtLeast(0L)
    }

    private fun refreshOverlayAndSchedule(forceStyle: Boolean = true) {
        val ctx = appContext ?: return
        mainHandler.removeCallbacks(lineTick)
        val canShow = desktopPrefs.enabled && hasOverlayPermission(ctx) &&
            (previewModeActive || !isStopped)
        if (!canShow) {
            removeOverlayView()
            return
        }
        val newlyAdded = !viewAdded || containerView == null
        ensureOverlayView(ctx)
        if (forceStyle || newlyAdded) {
            applyStyleAndPosition()
        }
        updateDisplayedLyricLine()
        scheduleNextLineTick()
    }

    private fun updateDisplayedLyricLine(positionOverrideMs: Long? = null) {
        val primaryView = primaryLineView ?: return
        val translationView = translationLineView ?: return

        val primaryText: String
        val translationText: String
        val lyrics = activeLyrics
        if (previewModeActive && (isStopped || activeTrackTitle.isBlank())) {
            primaryText = "♪ 桌面歌词预览 · 拖动调整位置"
            translationText = if (desktopPrefs.showTranslation) "Desktop Lyrics Preview" else ""
        } else if (lyrics != null && lyrics.synchronized && lyrics.lines.isNotEmpty()) {
            val pos = positionOverrideMs ?: currentPlaybackPositionMs()
            val idx = lyrics.activeIndex(pos, adjustment = DESKTOP_LYRIC_LEAD_MS)
            val line = if (idx >= 0) lyrics.lines[idx] else null
            if (line != null && line.text.isNotBlank()) {
                primaryText = line.text
                translationText = if (desktopPrefs.showTranslation) line.translation.trim() else ""
                lastSyncedLineText = primaryText
                lastSyncedTranslationText = translationText
            } else if (lastSyncedLineText.isNotBlank() && isPlaying) {
                // Keep showing the previous line during short inter-line gaps instead of flashing title/artist.
                primaryText = lastSyncedLineText
                translationText = if (desktopPrefs.showTranslation) lastSyncedTranslationText else ""
            } else {
                primaryText = activeTrackTitle.ifBlank { "YA3MC" }
                translationText = if (desktopPrefs.showTranslation) activeTrackArtist else ""
            }
        } else {
            primaryText = activeTrackTitle.ifBlank { "YA3MC" }
            translationText = if (desktopPrefs.showTranslation) activeTrackArtist else ""
        }

        if (primaryText != displayedPrimaryText) {
            displayedPrimaryText = primaryText
            // Direct swap avoids 160ms multi-frame overlay animations that wake RenderThread/SurfaceFlinger.
            primaryView.text = primaryText
        }
        val showSub = translationText.isNotBlank()
        if (translationText != displayedTranslationText) {
            displayedTranslationText = translationText
            translationView.text = if (showSub) translationText else " "
        }
        val reserveTranslationSlot = desktopPrefs.showTranslation && (activeLyricsHasTranslation || previewModeActive)
        translationView.visibility = when {
            showSub -> View.VISIBLE
            reserveTranslationSlot -> View.INVISIBLE
            else -> View.GONE
        }
    }

    private fun scheduleNextLineTick(positionOverrideMs: Long? = null) {
        mainHandler.removeCallbacks(lineTick)
        if (!viewAdded || !isPlaying || !screenOn) return
        val lyrics = activeLyrics ?: return
        if (!lyrics.synchronized || lyrics.lines.isEmpty()) return
        val pos = positionOverrideMs ?: currentPlaybackPositionMs()
        val adjustedTime = lyrics.time(pos, adjustment = DESKTOP_LYRIC_LEAD_MS)
        var nextBoundary = Long.MAX_VALUE
        if (lyrics.synchronized && lyrics.lines.isNotEmpty()) {
            val idx = lyrics.activeIndex(pos, adjustment = DESKTOP_LYRIC_LEAD_MS)
            val line = if (idx >= 0) lyrics.lines[idx] else null
            // Find the true minimum upcoming line start (handles unsorted/duplicate timestamps).
            for (i in lyrics.lines.indices) {
                val start = lyrics.lines[i].start ?: continue
                if (start > adjustedTime && start < nextBoundary) {
                    nextBoundary = start
                }
            }
            if (line != null) {
                val end = lyrics.end(idx)
                if (end in (adjustedTime + 1)..nextBoundary) {
                    nextBoundary = end
                }
            }
        }
        val rawDelayMs = if (nextBoundary == Long.MAX_VALUE) {
            MAX_LINE_WAIT_MS
        } else {
            // Wake cleanly on the exact anticipated timestamp (zero polling, async handler).
            (nextBoundary - adjustedTime).coerceIn(MIN_LINE_WAIT_MS, MAX_LINE_WAIT_MS)
        }
        val delayMs = if (needsBeatCalibration) {
            needsBeatCalibration = false
            minOf(rawDelayMs, FIRST_BEAT_CALIBRATION_MS)
        } else {
            rawDelayMs
        }
        mainHandler.postDelayed(lineTick, delayMs)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureOverlayView(context: Context) {
        if (viewAdded && rootView != null && containerView != null) return
        val wm = windowManager ?: return
        val density = context.resources.displayMetrics.density
        val padH = (16f * density).roundToInt()
        val padV = (8f * density).roundToInt()
        val radius = 14f * density

        val bg = GradientDrawable().apply {
            cornerRadius = radius
            setColor(computeBgColor(desktopPrefs.backgroundAlpha))
        }
        bgDrawable = bg

        val primary = TextView(context).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            includeFontPadding = false
        }
        val sub = TextView(context).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            visibility = View.GONE
            setPadding(0, (2f * density).roundToInt(), 0, 0)
        }
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = bg
            setPadding(padH, padV, padH, padV)
            addView(primary, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            addView(sub, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
        // Transparent outer host lets locked mode stay fixed-width (zero WindowManager Binder IPC
        // on every line change) while the inner pill still hugs the lyric text tightly.
        val root = FrameLayout(context).apply {
            addView(pill, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ))
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            buildWindowFlags(desktopPrefs.locked),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        root.setOnTouchListener { v, event ->
            if (desktopPrefs.locked) return@setOnTouchListener false
            val lp = layoutParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = true
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val (screenW, screenH) = screenDimensions(context)
                    val (topInset, bottomInset) = safeVerticalInsets(context)
                    val viewW = v.width.coerceAtLeast(1)
                    val viewH = v.height.coerceAtLeast(1)
                    val minY = topInset
                    val maxY = (screenH - bottomInset - viewH).coerceAtLeast(minY)
                    val nextX = (startX + (event.rawX - downRawX).roundToInt()).coerceIn(0, (screenW - viewW).coerceAtLeast(0))
                    val nextY = (startY + (event.rawY - downRawY).roundToInt()).coerceIn(minY, maxY)
                    lp.x = nextX
                    lp.y = nextY
                    runCatching { wm.updateViewLayout(root, lp) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    val (screenW, screenH) = screenDimensions(context)
                    val (topInset, bottomInset) = safeVerticalInsets(context)
                    val minY = topInset
                    val maxY = (screenH - bottomInset - v.height).coerceAtLeast(minY)
                    val maxX = (screenW - v.width).coerceAtLeast(1)
                    val spanY = (maxY - minY).coerceAtLeast(1)
                    val pctX = (lp.x * 100f / maxX).coerceIn(0f, 100f)
                    val pctY = ((lp.y - minY) * 100f / spanY).coerceIn(0f, 100f)
                    persistPosition(context, pctX, pctY)
                    true
                }
                else -> false
            }
        }

        root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (!dragging && ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop))) {
                applyPositionOnly()
            }
        }

        rootView = root
        containerView = pill
        primaryLineView = primary
        translationLineView = sub
        layoutParams = params

        runCatching {
            wm.addView(root, params)
            viewAdded = true
            applyStyleAndPosition()
        }.onFailure {
            viewAdded = false
            rootView = null
            containerView = null
            primaryLineView = null
            translationLineView = null
            layoutParams = null
        }
    }

    private fun applyStyleAndPosition() {
        val root = rootView ?: return
        val container = containerView ?: return
        val primary = primaryLineView ?: return
        val sub = translationLineView ?: return
        val params = layoutParams ?: return
        val wm = windowManager ?: return
        val ctx = appContext ?: return
        if (!viewAdded) return

        val styleKey = "${desktopPrefs.textColor}|${desktopPrefs.backgroundAlpha}|${desktopPrefs.fontSizeSp}|${desktopPrefs.showTranslation}|${desktopPrefs.locked}|${desktopPrefs.positionXPercent}|${desktopPrefs.positionYPercent}"
        if (styleKey == lastAppliedStyleKey && !dragging) return
        lastAppliedStyleKey = styleKey

        val textColor = runCatching { Color.parseColor(nativeHex(desktopPrefs.textColor)) }.getOrDefault(Color.WHITE)
        val darkText = isColorDark(textColor)
        val maxW = (screenDimensions(ctx).first * 0.92f).roundToInt()

        primary.maxWidth = maxW
        primary.setTextSize(TypedValue.COMPLEX_UNIT_SP, desktopPrefs.fontSizeSp)
        primary.setTextColor(textColor)
        // Never apply a white stroke/glow halo around text; only use a subtle dark shadow on bright text with no pill.
        if (!darkText && desktopPrefs.backgroundAlpha < 0.08f) {
            primary.setShadowLayer(2.5f, 0f, 1f, Color.argb(120, 0, 0, 0))
        } else {
            primary.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        }

        sub.maxWidth = maxW
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, (desktopPrefs.fontSizeSp * 0.72f).coerceAtLeast(11f))
        sub.setTextColor(Color.argb(220, Color.red(textColor), Color.green(textColor), Color.blue(textColor)))
        if (!darkText && desktopPrefs.backgroundAlpha < 0.08f) {
            sub.setShadowLayer(2f, 0f, 1f, Color.argb(110, 0, 0, 0))
        } else {
            sub.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        }
        val reserveTranslationSlot = desktopPrefs.showTranslation && (activeLyricsHasTranslation || previewModeActive)
        sub.visibility = when {
            desktopPrefs.showTranslation && !displayedTranslationText.isNullOrBlank() -> View.VISIBLE
            reserveTranslationSlot -> View.INVISIBLE
            else -> View.GONE
        }

        if (desktopPrefs.backgroundAlpha <= 0.01f) {
            container.background = null
        } else {
            val bg = bgDrawable ?: GradientDrawable().apply {
                cornerRadius = 14f * ctx.resources.displayMetrics.density
            }.also { bgDrawable = it }
            bg.setColor(computeBgColor(desktopPrefs.backgroundAlpha))
            if (container.background !== bg) container.background = bg
        }
        params.flags = buildWindowFlags(desktopPrefs.locked)
        val (screenW, screenH) = screenDimensions(ctx)
        // Locked mode keeps the transparent outer window fixed-width for BOTH transparent and pill
        // modes so line-length changes NEVER incur a cross-process WindowManager.updateViewLayout() IPC.
        val useFixedWidth = desktopPrefs.locked
        val horizGravity = when {
            !useFixedWidth -> Gravity.CENTER_HORIZONTAL
            desktopPrefs.positionXPercent < 33f -> Gravity.START
            desktopPrefs.positionXPercent > 67f -> Gravity.END
            else -> Gravity.CENTER_HORIZONTAL
        }
        (container.layoutParams as? FrameLayout.LayoutParams)?.let { flp ->
            flp.gravity = Gravity.CENTER_VERTICAL or horizGravity
            container.layoutParams = flp
        }
        container.gravity = Gravity.CENTER_VERTICAL or horizGravity
        primary.gravity = horizGravity
        sub.gravity = horizGravity
        params.width = if (useFixedWidth) maxW else WindowManager.LayoutParams.WRAP_CONTENT
        primary.invalidate()
        sub.invalidate()
        container.invalidate()

        if (!dragging) {
            val (topInset, bottomInset) = safeVerticalInsets(ctx)
            val estW = if (useFixedWidth) maxW else (root.width.takeIf { it > 0 } ?: (maxW * 0.6f).roundToInt())
            val estH = root.height.takeIf { it > 0 } ?: (desktopPrefs.fontSizeSp * ctx.resources.displayMetrics.density * 2.2f).roundToInt()
            val minY = topInset
            val maxY = (screenH - bottomInset - estH).coerceAtLeast(minY)
            params.x = if (useFixedWidth) {
                ((screenW - maxW) / 2).coerceAtLeast(0)
            } else {
                ((screenW - estW).coerceAtLeast(0) * desktopPrefs.positionXPercent / 100f).roundToInt()
            }
            params.y = (minY + (maxY - minY) * desktopPrefs.positionYPercent / 100f).roundToInt()
        }

        runCatching { wm.updateViewLayout(root, params) }
    }

    private fun applyPositionOnly() {
        val root = rootView ?: return
        val params = layoutParams ?: return
        val wm = windowManager ?: return
        val ctx = appContext ?: return
        if (!viewAdded || dragging) return
        // Locked mode aligns the pill locally inside the fixed-width root with zero Binder IPC.
        if (desktopPrefs.locked) return
        val (screenW, screenH) = screenDimensions(ctx)
        val (topInset, bottomInset) = safeVerticalInsets(ctx)
        val minY = topInset
        val maxY = (screenH - bottomInset - root.height).coerceAtLeast(minY)
        val nextX = ((screenW - root.width).coerceAtLeast(0) * desktopPrefs.positionXPercent / 100f).roundToInt()
        val nextY = (minY + (maxY - minY) * desktopPrefs.positionYPercent / 100f).roundToInt()
        if (nextX == params.x && nextY == params.y) return
        params.x = nextX
        params.y = nextY
        runCatching { wm.updateViewLayout(root, params) }
    }

    private fun removeOverlayView() {
        val root = rootView
        val wm = windowManager
        if (viewAdded && root != null && wm != null) {
            runCatching { wm.removeViewImmediate(root) }
        }
        viewAdded = false
        rootView = null
        containerView = null
        primaryLineView = null
        translationLineView = null
        layoutParams = null
        bgDrawable = null
        dragging = false
        displayedPrimaryText = null
        displayedTranslationText = null
        lastAppliedStyleKey = null
    }

    private fun persistPosition(context: Context, pctX: Float, pctY: Float) {
        val updated = desktopPrefs.copy(positionXPercent = pctX, positionYPercent = pctY).normalized()
        desktopPrefs = updated
        context.applicationContext.getSharedPreferences("native-ui", Context.MODE_PRIVATE)
            .edit { putString(NativePreferenceStore.DESKTOP_LYRICS, updated.json()) }
    }

    private fun buildWindowFlags(locked: Boolean): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (locked) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return flags
    }

    private fun computeBgColor(alpha: Float): Int =
        Color.argb((alpha.coerceIn(0f, 0.85f) * 255f).roundToInt(), 0, 0, 0)

    private fun isColorDark(color: Int): Boolean {
        val luminance = (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255.0
        return luminance < 0.45
    }

    private fun screenDimensions(context: Context): Pair<Int, Int> {
        val wm = windowManager ?: return 1080 to 2400
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = context.resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun safeVerticalInsets(context: Context): Pair<Int, Int> {
        val pad = (8f * context.resources.displayMetrics.density).roundToInt()
        val wm = windowManager ?: return pad to pad
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.navigationBars(),
            )
            (insets.top + pad) to (insets.bottom + pad)
        } else {
            val statusRes = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            val top = if (statusRes > 0) context.resources.getDimensionPixelSize(statusRes) else 0
            val navRes = context.resources.getIdentifier("navigation_bar_height", "dimen", "android")
            val bottom = if (navRes > 0) context.resources.getDimensionPixelSize(navRes) else 0
            (top + pad) to (bottom + pad)
        }
    }
}
