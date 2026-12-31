package org.yaqmc.android.nativeui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

internal data class DisplayModeSpec(
    val width: Int,
    val height: Int,
    val refreshRate: Float,
)

/**
 * Selects an adaptive refresh-rate target strictly from the current display's real supported modes
 * (never hardcoding 60/120/144/145/165 Hz tiers):
 * - When [highMotionActive] is false (paused, cover view, static screen), returns `0f` so LTPO /
 *   system adaptive refresh rate can immediately scale down to save power.
 * - When [highMotionActive] is true (playing synced lyrics / continuous motion), returns the
 *   highest refresh rate supported at the display's active physical resolution so 90/120/144/145/165/240 Hz
 *   panels stay smoothly synced without dropping mid-song to 60 Hz.
 */
internal fun selectAdaptiveTargetRefreshRate(
    supportedModes: List<DisplayModeSpec>,
    activeWidth: Int,
    activeHeight: Int,
    activeRefreshRate: Float,
    highMotionActive: Boolean,
): Float {
    if (!highMotionActive) return 0f
    val sameResolutionMax = supportedModes
        .asSequence()
        .filter {
            it.width == activeWidth &&
                it.height == activeHeight &&
                it.refreshRate.isFinite() &&
                it.refreshRate > 0f
        }
        .maxOfOrNull { it.refreshRate }
    val best = sameResolutionMax ?: activeRefreshRate.takeIf { it.isFinite() && it > 0f } ?: 0f
    // Standard 60 Hz panels need no explicit window hint.
    return if (best > 61f) best else 0f
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Suppress("DEPRECATION")
private fun Activity.currentDisplayCompat(): Display? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else windowManager.defaultDisplay

private fun applyAdaptiveRefreshRate(activity: Activity, view: View, targetHz: Float) {
    if (activity.isFinishing || activity.isDestroyed) return
    val window = activity.window ?: return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
        if (!window.frameRateBoostOnTouchEnabled) {
            window.frameRateBoostOnTouchEnabled = true
        }
    }
    val attrs = window.attributes
    if (abs(attrs.preferredRefreshRate - targetHz) > 0.05f) {
        attrs.preferredRefreshRate = targetHz
        runCatching { window.attributes = attrs }
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
        // On Android 15+ ARR, REQUESTED_FRAME_RATE_CATEGORY_HIGH may cap at 90 Hz on some devices;
        // request the display's real dynamic max Hz during active lyric motion, and revert to
        // CATEGORY_DEFAULT when paused/idle so LTPO & touch-velocity ARR handle power saving.
        val desiredViewRate = if (targetHz > 0f) targetHz else View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT
        if (abs(view.requestedFrameRate - desiredViewRate) > 0.05f) {
            runCatching { view.requestedFrameRate = desiredViewRate }
        }
    }
}

/**
 * Dynamically adapts the window & view refresh-rate hints to the current display's supported modes
 * (60 / 90 / 120 / 144 / 145 / 165 / 240 Hz, foldables, external displays, LTPO):
 * - Boosts immediately to the display's real maximum refresh rate during active lyric playback,
 *   page transitions, or pager swipes/flings.
 * - Holds a brief [releaseDelayMs] grace window after a gesture/transition ends so spring/fling
 *   tails never suffer a mid-animation Hz downshift, then releases back to `0f` / `CATEGORY_DEFAULT`
 *   so LTPO and system Smart FPS drop cleanly to save power.
 * - Reading [highMotionActive] via `snapshotFlow` ensures toggling high-motion state never
 *   triggers recomposition of the host screen.
 */
@Composable
internal fun AdaptiveRefreshRateEffect(
    highMotionActive: () -> Boolean,
    releaseDelayMs: Long = 400L,
) {
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val activity = remember(view) { view.context.findActivity() } ?: return
    var displayRevision by remember { mutableIntStateOf(0) }
    var started by remember(lifecycle) {
        mutableIntStateOf(if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) 1 else 0)
    }

    DisposableEffect(activity, lifecycle) {
        val displayManager = activity.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) { displayRevision++ }
            override fun onDisplayRemoved(displayId: Int) { displayRevision++ }
            override fun onDisplayChanged(displayId: Int) {
                val activeId = activity.currentDisplayCompat()?.displayId
                if (activeId == null || activeId == displayId) displayRevision++
            }
        }
        val lifecycleObserver = LifecycleEventObserver { _, _ ->
            started = if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) 1 else 0
        }
        lifecycle.addObserver(lifecycleObserver)
        displayManager?.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        onDispose {
            lifecycle.removeObserver(lifecycleObserver)
            displayManager?.unregisterDisplayListener(listener)
            applyAdaptiveRefreshRate(activity, view, 0f)
        }
    }

    LaunchedEffect(activity, view, started, displayRevision, releaseDelayMs) {
        if (started == 0) {
            applyAdaptiveRefreshRate(activity, view, 0f)
            return@LaunchedEffect
        }
        val display = activity.currentDisplayCompat()
        val activeMode = display?.mode
        val specs = display?.supportedModes?.map {
            DisplayModeSpec(it.physicalWidth, it.physicalHeight, it.refreshRate)
        }.orEmpty()
        val boostHz = if (activeMode != null) {
            selectAdaptiveTargetRefreshRate(
                supportedModes = specs,
                activeWidth = activeMode.physicalWidth,
                activeHeight = activeMode.physicalHeight,
                activeRefreshRate = activeMode.refreshRate,
                highMotionActive = true,
            )
        } else {
            0f
        }
        snapshotFlow { highMotionActive() }
            .distinctUntilChanged()
            .collectLatest { active ->
                if (active) {
                    applyAdaptiveRefreshRate(activity, view, boostHz)
                } else {
                    if (releaseDelayMs > 0L) delay(releaseDelayMs)
                    applyAdaptiveRefreshRate(activity, view, 0f)
                }
            }
    }
}
