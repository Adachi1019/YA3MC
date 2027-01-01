package org.yaqmc.android.rear

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.transformations
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.isActive
import org.yaqmc.android.core.CoreManager
import org.yaqmc.android.nativeui.LyricClock
import org.yaqmc.android.nativeui.LyricLine
import org.yaqmc.android.nativeui.LyricWordSpan
import org.yaqmc.android.nativeui.Lyrics
import org.yaqmc.android.nativeui.NativeIcons
import org.yaqmc.android.nativeui.NativeLegacyBackdropBlur
import org.yaqmc.android.nativeui.showLyricSecondary

/**
 * Dedicated native Jetpack Compose activity rendered on Xiaomi rear displays (`displayId = 1`,
 * e.g. Xiaomi 17 Pro 904x572 / Pro Max 976x596).
 *
 * Key design choices:
 * - Automatically avoids the left Leica camera bar via `DisplayCutout` (with 277px safe fallback)
 *   and absorbs accidental touches on the lens strip.
 * - Renders a balanced multi-line lyric stack (`prev` + `active progress-swept` + `translation/next`)
 *   with YA3MC-style 180ms-anticipated spring line-switch motion and feathered horizontal progress
 *   highlight sweep (exact word-level timestamps when available, proportional line sweep otherwise).
 * - Built-in rear-display power saving:
 *   - Caps rear display refresh rate to 60 Hz while playing (releases to system idle when paused)
 *     instead of pinning 120 Hz on a 2.7" secondary OLED panel.
 *   - Paces draw-only highlight ticks to ~30 fps with zero recomposition per frame and zero frame
 *     loop when paused.
 *   - Avoids GPU RenderEffect blur shaders per lyric item (uses crisp scale + alpha hierarchy).
 *   - Detaches `RearPlaybackHub` and clears `CoreManager.isRearDisplayVisible` immediately on
 *     `onStop()`, restoring full 20s background power saving across QQ Music / NetEase / KuGou.
 */
class RearDisplayActivity : ComponentActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var screenOffReceiverRegistered = false
    @Volatile private var lastRearWakeAtMs = 0L
    @Volatile private var suppressScreenOffWakeUntilMs = 0L

    private val wakeRearTask = Runnable {
        if (isFinishing || isDestroyed || RearDisplayController.status.value.busy) return@Runnable
        val prefs = RearDisplayPreferences.current(this)
        val p = RearPlaybackHub.player.value
        val playing = p.playing && p.phase == "playing"
        if (!prefs.keepScreenOn || !prefs.stayOnAfterMainScreenOff || !playing) return@Runnable
        val now = SystemClock.elapsedRealtime()
        if (now < suppressScreenOffWakeUntilMs) return@Runnable
        if (now - lastRearWakeAtMs < 1_500L) return@Runnable
        lastRearWakeAtMs = now
        val targetDisplayId = currentDisplayIdCompat().takeIf { it != Display.DEFAULT_DISPLAY }
            ?: RearDisplayController.status.value.rearDisplayId
        Thread({
            if (RearPrivilegedShell.activeChannel(forceRefresh = false) != "none") {
                RearPrivilegedShell.run(RearDisplayCommands.wakeDisplayCmd(targetDisplayId))
            }
        }, "ya3mc-rear-wake").apply { isDaemon = true }.start()
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_OFF) return
            if (SystemClock.elapsedRealtime() < suppressScreenOffWakeUntilMs) return
            if (RearDisplayController.status.value.busy) return
            val prefs = RearDisplayPreferences.current(this@RearDisplayActivity)
            if (!prefs.keepScreenOn || !prefs.stayOnAfterMainScreenOff) return
            val p = RearPlaybackHub.player.value
            if (!p.playing || p.phase != "playing") return
            // Minimize OFF->ON blink: wake rear display 1 almost immediately after ACTION_SCREEN_OFF
            // instead of waiting 280ms. (Zero-flash requires HyperOS system_server hook or using the
            // dedicated "sleep main screen" button which calls `cmd power sleep --display-id 0`.)
            mainHandler.removeCallbacks(wakeRearTask)
            mainHandler.postDelayed(wakeRearTask, 40L)
        }
    }

    private fun sleepMainScreenOnly() {
        // Suppress the ACTION_SCREEN_OFF re-wake handler for 2s since display 1 stays ON natively.
        suppressScreenOffWakeUntilMs = SystemClock.elapsedRealtime() + 2_000L
        Thread({
            if (RearPrivilegedShell.activeChannel(forceRefresh = false) != "none") {
                RearPrivilegedShell.run(RearDisplayCommands.sleepMainDisplayCmd())
            }
        }, "ya3mc-sleep-main").apply { isDaemon = true }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (handleCommand(intent)) return

        RearDisplayPreferences.load(this)
        RearDisplayController.onActivityAttached(this)
        configureWindow()
        applyRecentsVisibility()
        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        screenOffReceiverRegistered = true

        setContent {
            RearDisplayScreen(
                onSleepMainScreen = ::sleepMainScreenOnly,
                onExit = { RearDisplayController.stop(this) },
                onPlaybackPowerStateChanged = ::updatePlaybackPowerState,
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleCommand(intent)
    }

    override fun onStart() {
        super.onStart()
        RearPlaybackHub.attach(application)
        CoreManager.setRearDisplayVisible(true)
    }

    override fun onStop() {
        CoreManager.setRearDisplayVisible(false)
        RearPlaybackHub.detach()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(wakeRearTask)
        if (screenOffReceiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            screenOffReceiverRegistered = false
        }
        CoreManager.setRearDisplayVisible(false)
        RearPlaybackHub.detach()
        RearDisplayController.onActivityDetached(this)
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    internal fun currentDisplayIdCompat(): Int = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display?.displayId
        else windowManager.defaultDisplay?.displayId
    }.getOrNull() ?: Display.DEFAULT_DISPLAY

    private fun handleCommand(intent: Intent?): Boolean {
        if (intent?.getStringExtra(RearDisplayCommands.EXTRA_COMMAND) == RearDisplayCommands.COMMAND_FINISH) {
            finish()
            return true
        }
        return false
    }

    private fun configureWindow() {
        window.setBackgroundDrawable(ColorDrawable(AndroidColor.BLACK))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        val attrs = window.attributes
        // Follow system auto-brightness on the rear OLED panel without forcing dim/black.
        attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        attrs.preferredRefreshRate = 0f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        window.attributes = attrs
        applyImmersive()
    }

    private fun updatePlaybackPowerState(keepOn: Boolean, playing: Boolean) {
        if (keepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        // Cap rear display to 60 Hz while actively playing (saves OLED/GPU power vs 120 Hz)
        // and release back to system idle (0f) when paused.
        val targetHz = if (playing) REAR_PLAYING_MAX_HZ else 0f
        val attrs = window.attributes
        if (attrs.preferredRefreshRate != targetHz) {
            attrs.preferredRefreshRate = targetHz
            window.attributes = attrs
        }
    }

    @Suppress("DEPRECATION")
    private fun applyImmersive() {
        runCatching {
            val decor = window.decorView
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
                window.insetsController?.apply {
                    hide(WindowInsets.Type.systemBars())
                    systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                decor.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    )
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun applyRecentsVisibility() {
        runCatching {
            val hidden = RearDisplayPreferences.current(this).hideFromRecents
            val am = getSystemService(ActivityManager::class.java) ?: return
            am.appTasks.firstOrNull { it.taskInfo?.id == taskId }?.setExcludeFromRecents(hidden)
        }
    }
}

private const val LYRIC_LEAD_MS = 180L
private const val REAR_PLAYING_MAX_HZ = 60f
private const val REAR_HIGHLIGHT_FRAME_INTERVAL_NANOS = 33_000_000L // ~30 fps smooth sweep, low GPU draw power

@Composable
private fun RearDisplayScreen(
    onSleepMainScreen: () -> Unit,
    onExit: () -> Unit,
    onPlaybackPowerStateChanged: (keepOn: Boolean, playing: Boolean) -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val player by RearPlaybackHub.player.collectAsState()
    val lyrics by RearPlaybackHub.lyrics.collectAsState()
    val prefs by RearDisplayPreferences.state.collectAsState()

    val isPlaying = player.playing && player.phase == "playing"
    var openedGraceActive by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(45_000L)
        openedGraceActive = false
    }
    LaunchedEffect(prefs.keepScreenOn, isPlaying, openedGraceActive) {
        onPlaybackPowerStateChanged(prefs.keepScreenOn && (isPlaying || openedGraceActive), isPlaying)
    }

    // Vsync-aligned clock throttled to ~30 fps for highlight/progress draws while paused state
    // stops the frame loop completely (0% CPU/GPU). Spring line switches animate smoothly at 60 Hz.
    val livePosState = remember { mutableLongStateOf(player.position) }
    LaunchedEffect(player.current?.key, isPlaying, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!isPlaying) {
                livePosState.longValue = RearPlaybackHub.player.value.position
                return@repeatOnLifecycle
            }
            val clock = LyricClock()
            var anchorNanos = Long.MIN_VALUE
            var anchorWall = 0L
            var lastSampledAt = Long.MIN_VALUE
            var lastSamplePos = Long.MIN_VALUE
            var lastEmitNanos = Long.MIN_VALUE
            var lastProjectedMs = -1L
            while (isActive) {
                withFrameNanos { frameNanos ->
                    val cur = RearPlaybackHub.player.value
                    if (anchorNanos == Long.MIN_VALUE) {
                        anchorNanos = frameNanos
                        anchorWall = System.currentTimeMillis()
                        val age = if (cur.sampledAt > 0L) (anchorWall - cur.sampledAt).coerceIn(0L, 2_000L) else 0L
                        clock.reset(cur.position + age, frameNanos)
                        lastSampledAt = cur.sampledAt
                        lastSamplePos = cur.position
                        lastProjectedMs = -1L
                    } else if (cur.sampledAt != lastSampledAt || cur.position != lastSamplePos) {
                        val isExplicitSeekBack = lastSamplePos >= 0L && cur.position + 600L < lastSamplePos
                        lastSampledAt = cur.sampledAt
                        lastSamplePos = cur.position
                        val frameWall = anchorWall + (frameNanos - anchorNanos) / 1_000_000L
                        val age = if (cur.sampledAt > 0L) (frameWall - cur.sampledAt).coerceIn(0L, 2_000L) else 0L
                        if (isExplicitSeekBack) {
                            clock.reset(cur.position + age, frameNanos)
                            lastProjectedMs = -1L
                        } else {
                            clock.sync(cur.position, age, frameNanos)
                        }
                    }
                    if (lastEmitNanos == Long.MIN_VALUE || frameNanos - lastEmitNanos >= REAR_HIGHLIGHT_FRAME_INTERVAL_NANOS) {
                        lastEmitNanos = frameNanos
                        val rawProjected = clock.valueAt(frameNanos)
                        val clamped = if (cur.duration > 0L) rawProjected.coerceAtMost(cur.duration) else rawProjected
                        // Enforce strictly monotonic display clock between seeks so neither progress bar
                        // nor lyric highlight can ever bounce backward from AudioTrack/snapshot jitter.
                        val monotonic = if (lastProjectedMs >= 0L && clamped < lastProjectedMs) {
                            lastProjectedMs
                        } else {
                            clamped
                        }
                        lastProjectedMs = monotonic
                        livePosState.longValue = monotonic
                    }
                }
            }
        }
    }

    // Exact left camera cutout width (296px on Xiaomi 17 Pro; 277px safe fallback).
    val safeLeftPx = remember(view.rootWindowInsets) {
        val cutoutLeft = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            view.rootWindowInsets?.displayCutout?.safeInsetLeft ?: 0
        } else {
            0
        }
        val metrics = context.resources.displayMetrics
        val looksLikeXiaomiRear = metrics.widthPixels in 700..1200 && metrics.widthPixels > metrics.heightPixels
        when {
            cutoutLeft > 0 -> cutoutLeft
            looksLikeXiaomiRear -> RearDisplayCommands.FALLBACK_SAFE_LEFT_PX
            else -> 0
        }
    }
    val safeLeftDp = with(density) { safeLeftPx.toDp() }
    val track = player.current
    val artworkUrl = track?.artwork?.takeIf(String::isNotBlank)

    // Reuses YA3MC's pre-warmed 128px blurred backdrop in Coil RAM cache (zero extra decode cost).
    val blurredBackdrop = remember(context, artworkUrl) {
        artworkUrl?.let {
            ImageRequest.Builder(context)
                .data(it)
                .size(128, 128)
                .memoryCacheKey("backdrop-blur:$it")
                .placeholderMemoryCacheKey("backdrop-blur:$it")
                .transformations(NativeLegacyBackdropBlur())
                .build()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (blurredBackdrop != null) {
            AsyncImage(
                model = blurredBackdrop,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.44f),
                        0.45f to Color.Black.copy(alpha = 0.56f),
                        1f to Color.Black.copy(alpha = 0.80f),
                    ),
                ),
            )
        }

        Row(Modifier.fillMaxSize()) {
            // Left camera bar shield: absorbs accidental touches near the Leica lens island.
            if (safeLeftDp > 0.dp) {
                Box(
                    Modifier
                        .width(safeLeftDp)
                        .fillMaxHeight()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        ),
                )
            }

            // Right usable rear panel (~216 x 203 dp on Xiaomi 17 Pro).
            // Supports touch gestures: swipe up/down to exit back to stock rear launcher,
            // swipe left/right for next/previous track. Play/pause uses the dedicated button.
            val swipeThresholdPx = remember(density) { with(density) { 42.dp.toPx() } }
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .pointerInput(onExit, swipeThresholdPx) {
                        var totalX = 0f
                        var totalY = 0f
                        var handled = false
                        detectDragGestures(
                            onDragStart = {
                                totalX = 0f
                                totalY = 0f
                                handled = false
                            },
                            onDrag = { _, dragAmount ->
                                if (handled) return@detectDragGestures
                                totalX += dragAmount.x
                                totalY += dragAmount.y
                                val ax = abs(totalX)
                                val ay = abs(totalY)
                                if (ay > swipeThresholdPx && ay > ax * 1.35f) {
                                    handled = true
                                    onExit()
                                } else if (ax > swipeThresholdPx && ax > ay * 1.35f) {
                                    handled = true
                                    if (totalX < 0f) RearPlaybackHub.command("player_next")
                                    else RearPlaybackHub.command("player_previous")
                                }
                            },
                        )
                    }
                    .padding(start = 12.dp, end = 22.dp, top = 11.dp, bottom = 9.dp),
            ) {
                // Header: crisp mini artwork + title/artist + subtle exit pill
                Row(
                    Modifier.fillMaxWidth().height(30.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(30.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.White.copy(alpha = 0.14f))
                            .border(0.5.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (artworkUrl != null) {
                            AsyncImage(
                                model = artworkUrl,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Icon(NativeIcons.Music, null, Modifier.size(15.dp), tint = Color.White.copy(alpha = 0.78f))
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(0.5.dp)) {
                        Text(
                            text = track?.title?.ifBlank { "未在播放" } ?: "YA3MC",
                            color = Color.White,
                            fontSize = 12.5.sp,
                            lineHeight = 14.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val artist = track?.artists.orEmpty()
                        if (artist.isNotBlank()) {
                            Text(
                                text = artist,
                                color = Color.White.copy(alpha = 0.65f),
                                fontSize = 9.5.sp,
                                lineHeight = 11.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Spacer(Modifier.width(6.dp))
                    Box(
                        Modifier
                            .size(23.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.12f))
                            .clickable(onClick = onSleepMainScreen),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            NativeIcons.Bedtime,
                            contentDescription = "息屏主屏",
                            modifier = Modifier.size(12.5.dp),
                            tint = Color.White.copy(alpha = 0.85f),
                        )
                    }
                    Spacer(Modifier.width(5.dp))
                    Box(
                        Modifier
                            .size(23.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.12f))
                            .clickable(onClick = onExit),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            NativeIcons.X,
                            contentDescription = "关闭背屏",
                            modifier = Modifier.size(12.5.dp),
                            tint = Color.White.copy(alpha = 0.85f),
                        )
                    }
                }

                Spacer(Modifier.height(2.dp))

                // Center hero: continuous 3-4 line lyric stack filling the full ~96dp viewport
                // with YA3MC-style 180ms-anticipated spring line switches & feathered relative-progress sweep.
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    RearMultiLineLyrics(
                        lyrics = lyrics,
                        livePosState = livePosState,
                        showTranslation = prefs.showTranslation,
                        hasTrack = track != null,
                    )
                }

                Spacer(Modifier.height(2.dp))

                // Footer: slim progress bar with tabular timestamps + compact balanced transport controls
                RearProgressBar(
                    livePosState = livePosState,
                    durationMs = player.duration,
                )
                Spacer(Modifier.height(4.dp))
                Row(
                    Modifier.fillMaxWidth().height(33.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable { RearPlaybackHub.command("player_previous") },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(NativeIcons.SkipBack, "上一首", Modifier.size(19.dp), tint = Color.White.copy(alpha = 0.92f))
                    }
                    Box(
                        Modifier
                            .size(33.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.15f))
                            .border(0.75.dp, Color.White.copy(alpha = 0.24f), CircleShape)
                            .clickable { RearPlaybackHub.command("player_toggle") },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (player.playing) NativeIcons.Pause else NativeIcons.Play,
                            contentDescription = if (player.playing) "暂停" else "播放",
                            modifier = Modifier.size(19.dp),
                            tint = Color.White,
                        )
                    }
                    Box(
                        Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable { RearPlaybackHub.command("player_next") },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(NativeIcons.SkipForward, "下一首", Modifier.size(19.dp), tint = Color.White.copy(alpha = 0.92f))
                    }
                }
            }
        }
    }
}

private data class RearLyricWindow(
    val activeIdx: Int,
    val prevIdx: Int,
    val nextIdx: Int,
    val next2Idx: Int,
)

@Composable
private fun RearMultiLineLyrics(
    lyrics: Lyrics,
    livePosState: State<Long>,
    showTranslation: Boolean,
    hasTrack: Boolean,
) {
    // Filter to non-blank indices so prev/next slots never show empty lines.
    val visibleIndices = remember(lyrics) {
        lyrics.lines.indices.filter { lyrics.lines[it].text.isNotBlank() }
    }

    if (visibleIndices.isEmpty()) {
        Text(
            text = if (!hasTrack) "在主屏选择歌曲开始播放" else "纯音乐 / 暂无歌词",
            color = Color.White.copy(alpha = 0.72f),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        return
    }

    // Recompose ONLY when the active lyric index switches (with YA3MC's 180ms spring lead).
    val window by remember(lyrics, visibleIndices, livePosState) {
        derivedStateOf {
            if (!lyrics.synchronized) {
                RearLyricWindow(
                    activeIdx = -1,
                    prevIdx = -1,
                    nextIdx = visibleIndices.getOrNull(0) ?: -1,
                    next2Idx = visibleIndices.getOrNull(1) ?: -1,
                )
            } else {
                val rawActive = lyrics.activeIndex(livePosState.value, adjustment = LYRIC_LEAD_MS)
                val posInVisible = if (rawActive >= 0 && lyrics.lines[rawActive].text.isNotBlank()) {
                    visibleIndices.indexOf(rawActive)
                } else {
                    // During intro or interlude gaps, anchor to the last line that has already passed.
                    val now = lyrics.time(livePosState.value, adjustment = LYRIC_LEAD_MS)
                    visibleIndices.indexOfLast { (lyrics.lines[it].start ?: Long.MAX_VALUE) <= now }
                }
                when {
                    posInVisible >= 0 -> RearLyricWindow(
                        activeIdx = visibleIndices[posInVisible],
                        prevIdx = visibleIndices.getOrNull(posInVisible - 1) ?: -1,
                        nextIdx = visibleIndices.getOrNull(posInVisible + 1) ?: -1,
                        next2Idx = visibleIndices.getOrNull(posInVisible + 2) ?: -1,
                    )
                    else -> RearLyricWindow(
                        activeIdx = -1,
                        prevIdx = -1,
                        nextIdx = visibleIndices.getOrNull(0) ?: -1,
                        next2Idx = visibleIndices.getOrNull(1) ?: -1,
                    )
                }
            }
        }
    }

    // Subtle top/bottom cached DstIn edge fade so entering/exiting lines glide smoothly.
    val edgeFade = remember {
        Modifier
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithCache {
                val edgeHeight = (this.size.height * 0.12f).coerceAtLeast(8f)
                val topBrush = Brush.verticalGradient(
                    0f to Color.Transparent,
                    1f to Color.Black,
                    startY = 0f,
                    endY = edgeHeight,
                )
                val bottomBrush = Brush.verticalGradient(
                    0f to Color.Black,
                    1f to Color.Transparent,
                    startY = this.size.height - edgeHeight,
                    endY = this.size.height,
                )
                onDrawWithContent {
                    drawContent()
                    drawRect(brush = topBrush, size = Size(this.size.width, edgeHeight), blendMode = BlendMode.DstIn)
                    drawRect(
                        brush = bottomBrush,
                        topLeft = Offset(0f, this.size.height - edgeHeight),
                        size = Size(this.size.width, edgeHeight),
                        blendMode = BlendMode.DstIn,
                    )
                }
            }
    }

    val lineSpringOffset = spring<IntOffset>(
        dampingRatio = 0.80f,
        stiffness = Spring.StiffnessMediumLow,
    )
    val lineSpringFloat = spring<Float>(
        dampingRatio = 0.82f,
        stiffness = Spring.StiffnessMediumLow,
    )

    Box(Modifier.fillMaxSize().then(edgeFade), contentAlignment = Alignment.CenterStart) {
        AnimatedContent(
            targetState = window,
            transitionSpec = {
                val movingForward = targetState.activeIdx >= initialState.activeIdx &&
                    targetState.nextIdx >= initialState.nextIdx
                val dir = if (movingForward) 1 else -1
                (slideInVertically(lineSpringOffset) { fullHeight -> dir * (fullHeight / 3) } +
                    fadeIn(tween(220)) +
                    scaleIn(lineSpringFloat, initialScale = 0.94f)) togetherWith
                    (slideOutVertically(lineSpringOffset) { fullHeight -> -dir * (fullHeight / 3) } +
                        fadeOut(tween(150)) +
                        scaleOut(lineSpringFloat, targetScale = 0.94f))
            },
            label = "rear-amll-ribbon",
        ) { w ->
            val prevLine = lyrics.lines.getOrNull(w.prevIdx)
            val activeLine = lyrics.lines.getOrNull(w.activeIdx)
            val nextLine = lyrics.lines.getOrNull(w.nextIdx)
            val next2Line = lyrics.lines.getOrNull(w.next2Idx)
            val trans = activeLine?.translation.orEmpty()
            val hasTranslation = activeLine != null && showTranslation &&
                showLyricSecondary("auto", trans, activeLine.text, romanization = false)

            Column(
                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(3.5.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.Start,
            ) {
                if (activeLine != null) {
                    // 1. Previous line (dimmed context above)
                    if (prevLine != null) {
                        Text(
                            text = prevLine.text,
                            color = Color.White.copy(alpha = 0.34f),
                            fontSize = 11.sp,
                            lineHeight = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // 2. Active hero line with feathered relative-progress highlight sweep
                    RearProgressLyricText(
                        text = activeLine.text,
                        line = activeLine,
                        lineIndex = w.activeIdx,
                        lyrics = lyrics,
                        livePosState = livePosState,
                    )
                    // 3. Translation (if present) OR upcoming next line + peek line
                    if (hasTranslation) {
                        Text(
                            text = trans,
                            color = Color.White.copy(alpha = 0.72f),
                            fontSize = 10.sp,
                            lineHeight = 12.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (nextLine != null) {
                            Text(
                                text = nextLine.text,
                                color = Color.White.copy(alpha = 0.38f),
                                fontSize = 10.5.sp,
                                lineHeight = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        if (nextLine != null) {
                            Text(
                                text = nextLine.text,
                                color = Color.White.copy(alpha = 0.44f),
                                fontSize = 11.5.sp,
                                lineHeight = 14.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (prevLine == null && next2Line != null) {
                            // First line of song: show 2nd upcoming line so the rear screen stays balanced.
                            Text(
                                text = next2Line.text,
                                color = Color.White.copy(alpha = 0.26f),
                                fontSize = 10.5.sp,
                                lineHeight = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                } else {
                    // Song intro / unsynchronized lyrics: fill viewport with first 3 lines softly.
                    visibleIndices.take(3).forEachIndexed { i, idx ->
                        val line = lyrics.lines[idx]
                        Text(
                            text = line.text,
                            color = Color.White.copy(alpha = when (i) { 0 -> 0.80f; 1 -> 0.46f; else -> 0.28f }),
                            fontSize = when (i) { 0 -> 14.sp; 1 -> 11.5.sp; else -> 10.5.sp },
                            lineHeight = when (i) { 0 -> 17.5.sp; else -> 13.5.sp },
                            fontWeight = if (i == 0) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Draws the active lyric line with a smooth, GPU-composited horizontal progress highlight sweep:
 * - Uses exact word-level timestamps (`line.wordSpans()`) when available (QQ YRC / NetEase YRC / KuGou KRC).
 * - Falls back to proportional progress across `[start, end]` for standard line-synced LRC.
 * - Handles both single-line and 2-line wrapped lyrics seamlessly via `BlendMode.DstOut` feathered mask.
 * - Zero recomposition per frame (reads [livePosState] strictly in the draw phase).
 */
@Composable
private fun RearProgressLyricText(
    text: String,
    line: LyricLine,
    lineIndex: Int,
    lyrics: Lyrics,
    livePosState: State<Long>,
) {
    val wordSpans = remember(line) { line.wordSpans() }
    var textLayout by remember(text) { mutableStateOf<TextLayoutResult?>(null) }
    val frontierTracker = remember(lineIndex, text) { RearFrontierTracker() }
    val density = LocalDensity.current
    val featherPx = remember(density) { with(density) { 16.dp.toPx() } }

    val style = TextStyle(
        fontSize = 15.5.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.Bold,
    )

    Box(Modifier.fillMaxWidth()) {
        // Base dimmed lyric layer (un-sung portion)
        Text(
            text = text,
            style = style,
            color = Color.White.copy(alpha = 0.40f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { textLayout = it },
        )
        // Bright highlighted sung layer masked cleanly by relative progress in draw phase
        Text(
            text = text,
            style = style,
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithContent {
                    val layout = textLayout
                    val posMs = livePosState.value
                    val rawFrontier = computeCharFrontier(
                        text = text,
                        line = line,
                        lineIndex = lineIndex,
                        lyrics = lyrics,
                        wordSpans = wordSpans,
                        livePosMs = posMs,
                    )
                    // Per-line monotonic high-water mark (only resets on explicit seek backward > 600ms).
                    val charFrontier = frontierTracker.advance(posMs, rawFrontier)
                    drawContent()
                    if (layout == null) {
                        if (charFrontier <= 0f) {
                            drawRect(color = Color.Black, blendMode = BlendMode.DstOut)
                        }
                        return@drawWithContent
                    }
                    val lineCount = layout.lineCount
                    for (visualLine in 0 until lineCount) {
                        val lineStart = layout.getLineStart(visualLine)
                        val lineEnd = layout.getLineEnd(visualLine, visibleEnd = true)
                        val lineTop = layout.getLineTop(visualLine)
                        val lineBottom = layout.getLineBottom(visualLine)
                        val lineHeight = (lineBottom - lineTop).coerceAtLeast(1f)

                        when {
                            charFrontier >= lineEnd.toFloat() -> Unit
                            charFrontier <= lineStart.toFloat() -> {
                                drawRect(
                                    color = Color.Black,
                                    topLeft = Offset(0f, lineTop),
                                    size = Size(size.width, lineHeight),
                                    blendMode = BlendMode.DstOut,
                                )
                            }
                            else -> {
                                val frontierX = horizontalPositionForChar(
                                    layout = layout,
                                    charFrontier = charFrontier,
                                    visualLine = visualLine,
                                    lineStart = lineStart,
                                    lineEnd = lineEnd,
                                    textLength = text.length,
                                )
                                val fadeStart = (frontierX - featherPx * 0.65f).coerceAtLeast(0f)
                                val fadeEnd = (frontierX + featherPx * 0.35f).coerceAtMost(size.width)
                                if (fadeEnd > fadeStart) {
                                    drawRect(
                                        brush = Brush.horizontalGradient(
                                            0f to Color.Transparent,
                                            1f to Color.Black,
                                            startX = fadeStart,
                                            endX = fadeEnd,
                                        ),
                                        topLeft = Offset(fadeStart, lineTop),
                                        size = Size((fadeEnd - fadeStart).coerceAtLeast(1f), lineHeight),
                                        blendMode = BlendMode.DstOut,
                                    )
                                }
                                if (fadeEnd < size.width) {
                                    drawRect(
                                        color = Color.Black,
                                        topLeft = Offset(fadeEnd, lineTop),
                                        size = Size(size.width - fadeEnd, lineHeight),
                                        blendMode = BlendMode.DstOut,
                                    )
                                }
                            }
                        }
                    }
                },
        )
    }
}

/** Keeps the karaoke highlight frontier strictly non-decreasing within a line except on seek back. */
internal class RearFrontierTracker {
    private var maxFrontier = 0f
    private var lastPosMs = -1L

    fun advance(posMs: Long, candidate: Float): Float {
        if (lastPosMs >= 0L && posMs + 600L < lastPosMs) {
            maxFrontier = candidate
        } else if (candidate > maxFrontier) {
            maxFrontier = candidate
        }
        lastPosMs = posMs
        return maxFrontier
    }
}

private fun computeCharFrontier(
    text: String,
    line: LyricLine,
    lineIndex: Int,
    lyrics: Lyrics,
    wordSpans: List<LyricWordSpan>,
    livePosMs: Long,
): Float {
    if (text.isEmpty()) return 0f
    // Keep word/line highlight aligned cleanly with vocal onset (no premature sweep).
    val t = lyrics.time(livePosMs, adjustment = 0L)
    if (lyrics.wordSynchronized && wordSpans.isNotEmpty()) {
        var frontier = 0f
        for (span in wordSpans) {
            when {
                t >= span.word.end -> frontier = maxOf(frontier, span.end.toFloat())
                t >= span.word.start -> {
                    val wp = ((t - span.word.start).toFloat() / (span.word.end - span.word.start).coerceAtLeast(1L))
                        .coerceIn(0f, 1f)
                    frontier = maxOf(frontier, span.start + (span.end - span.start) * wp)
                }
            }
        }
        return frontier.coerceIn(0f, text.length.toFloat())
    }
    val start = line.start ?: return text.length.toFloat()
    val rawEnd = lyrics.end(lineIndex)
    val duration = if (rawEnd <= start || rawEnd == Long.MAX_VALUE) {
        (text.length * 260L).coerceIn(2_500L, 6_000L)
    } else {
        val cap = (text.length * 420L).coerceIn(3_500L, 12_000L)
        (rawEnd - start).coerceIn(400L, cap)
    }
    val progress = ((t - start).toFloat() / duration.toFloat()).coerceIn(0f, 1f)
    return progress * text.length
}

/**
 * Resolves the exact pixel X position of [charFrontier] inside a single wrapped [visualLine],
 * strictly clamped to `[lineStart, lineEnd]` so crossing a line-wrap boundary NEVER sweeps
 * backward from the right edge of line 1 to the left edge of line 2.
 */
internal fun horizontalPositionForChar(
    layout: TextLayoutResult,
    charFrontier: Float,
    visualLine: Int,
    lineStart: Int,
    lineEnd: Int,
    textLength: Int,
): Float {
    val lineLeft = layout.getLineLeft(visualLine)
    val lineRight = layout.getLineRight(visualLine)
    if (charFrontier <= lineStart.toFloat()) return lineLeft
    if (charFrontier >= lineEnd.toFloat()) return lineRight
    val safeStart = lineStart.coerceIn(0, textLength)
    val safeEnd = lineEnd.coerceIn(safeStart, textLength)
    val clamped = charFrontier.coerceIn(safeStart.toFloat(), safeEnd.toFloat())
    val lo = floor(clamped).toInt().coerceIn(safeStart, safeEnd)
    val hi = ceil(clamped).toInt().coerceIn(safeStart, safeEnd)
    if (lo >= safeEnd) return lineRight
    val frac = (clamped - lo).coerceIn(0f, 1f)
    val xLo = runCatching { layout.getHorizontalPosition(lo, usePrimaryDirection = true) }.getOrDefault(lineLeft)
    // For the character right at the wrap boundary (hi == safeEnd), use lineRight directly
    // because getHorizontalPosition(lineEnd) may map to X = 0 of the next visual line!
    val xHi = when {
        hi == lo -> xLo
        hi >= safeEnd -> lineRight
        else -> runCatching { layout.getHorizontalPosition(hi, usePrimaryDirection = true) }.getOrDefault(lineRight)
    }
    val resolvedEnd = if (xHi < xLo) lineRight else xHi
    return (xLo + (resolvedEnd - xLo) * frac).coerceIn(lineLeft, lineRight)
}

@Composable
private fun RearProgressBar(
    livePosState: State<Long>,
    durationMs: Long,
) {
    val elapsedSec by remember(livePosState) {
        derivedStateOf { (livePosState.value / 1_000L).coerceAtLeast(0L) }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(2.5.dp)
                .clip(CircleShape)
                .drawWithContent {
                    val fraction = if (durationMs > 0L) {
                        (livePosState.value.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    drawRect(color = Color.White.copy(alpha = 0.20f))
                    if (fraction > 0f) {
                        drawRect(
                            color = Color.White,
                            size = Size(width = size.width * fraction, height = size.height),
                        )
                    }
                },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                text = formatRearTime(elapsedSec * 1_000L),
                color = Color.White.copy(alpha = 0.56f),
                fontSize = 9.sp,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
            Text(
                text = if (durationMs > 0L) formatRearTime(durationMs) else "--:--",
                color = Color.White.copy(alpha = 0.56f),
                fontSize = 9.sp,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
        }
    }
}

private fun formatRearTime(ms: Long): String {
    val totalSec = (ms / 1_000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return String.format(Locale.US, "%d:%02d", min, sec)
}
