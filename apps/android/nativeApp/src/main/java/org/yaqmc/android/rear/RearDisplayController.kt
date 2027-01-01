package org.yaqmc.android.rear

import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import org.yaqmc.android.core.CoreManager
import rikka.shizuku.Shizuku

internal data class RearDisplayStatus(
    val hasRearDisplay: Boolean = false,
    val rearDisplayId: Int = RearDisplayCommands.DEFAULT_REAR_DISPLAY_ID,
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    val refreshRate: Float = 0f,
    val channel: String = "none", // "root" | "shizuku" | "none"
    val shizukuAlive: Boolean = false,
    val projecting: Boolean = false,
    val busy: Boolean = false,
    val message: String = "",
)

/**
 * Coordinates starting, stopping, and monitoring YA3MC's Xiaomi rear display (`displayId = 1`).
 * Supports Root (KernelSU/Magisk), Shizuku, and best-effort standard Android secondary-display launch.
 */
internal object RearDisplayController {
    private const val TAG = "Ya3mcRearCtrl"
    private const val DIRECT_VERIFY_ATTEMPTS = 25
    private const val DIRECT_VERIFY_INTERVAL_MS = 25L
    private const val PLACEHOLDER_POLL_ATTEMPTS = 35
    private const val PLACEHOLDER_POLL_INTERVAL_MS = 40L
    private const val MOVE_CONFIRM_ATTEMPTS = 25
    private const val MOVE_CONFIRM_INTERVAL_MS = 40L
    private const val CLEAR_CONFIRM_ATTEMPTS = 18
    private const val CLEAR_CONFIRM_INTERVAL_MS = 60L

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ya3mc-rear-controller").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _status = MutableStateFlow(RearDisplayStatus())
    val status: StateFlow<RearDisplayStatus> = _status.asStateFlow()

    @Volatile private var activeActivityRef: WeakReference<RearDisplayActivity>? = null
    @Volatile private var suppressedOfficialSubscreen = false
    @Volatile private var shizukuListenerRegistered = false
    @Volatile private var autoStartAppContext: Context? = null
    @Volatile private var lastAutoStartPlaying = false
    @Volatile private var userDismissedCurrentPlaySession = false

    private val autoStartCallback = object : CoreManager.Callback {
        override fun onCoreResponse(id: Long, json: String) = Unit
        override fun onCoreEvent(sequence: Long, channel: String, json: String) {
            if (channel != "player://snapshot") return
            val appCtx = autoStartAppContext ?: return
            if (!RearDisplayPreferences.current(appCtx).autoStartOnPlay) return
            val playing = runCatching {
                val obj = JSONObject(json)
                val isPlaying = obj.optBoolean("isPlaying", obj.optBoolean("playing", false))
                val state = obj.optString("playbackState", obj.optString("phase", "idle"))
                isPlaying && state == "playing"
            }.getOrDefault(false)
            val wasPlaying = lastAutoStartPlaying
            lastAutoStartPlaying = playing
            if (!playing) {
                userDismissedCurrentPlaySession = false
                return
            }
            if (!wasPlaying && !userDismissedCurrentPlaySession && !_status.value.projecting && !_status.value.busy) {
                start(appCtx)
            }
        }
    }

    /** Attaches or detaches the zero-overhead auto-projection listener based on user preference. */
    fun syncAutoStartListener(context: Context) {
        val appCtx = context.applicationContext
        val enabled = RearDisplayPreferences.current(appCtx).autoStartOnPlay
        if (enabled) {
            if (autoStartAppContext == null) {
                autoStartAppContext = appCtx
                CoreManager.addCallback(autoStartCallback)
            }
        } else if (autoStartAppContext != null) {
            CoreManager.removeCallback(autoStartCallback)
            autoStartAppContext = null
            lastAutoStartPlaying = false
            userDismissedCurrentPlaySession = false
        }
    }

    fun onActivityAttached(activity: RearDisplayActivity) {
        activeActivityRef = WeakReference(activity)
        _status.update { it.copy(projecting = true) }
    }

    fun onActivityDetached(activity: RearDisplayActivity) {
        if (activeActivityRef?.get() !== activity) return
        activeActivityRef = null
        // Ignore configuration-change recreation so we neither flicker projecting=false nor restore SubScreenLauncher.
        if (activity.isChangingConfigurations) return
        _status.update { it.copy(projecting = false) }
        // Do not race against an active start()/stop() transition that owns the suppress flag.
        if (_status.value.busy) return
        val appCtx = activity.applicationContext
        val wasSuppressed = RearDisplayCommands.shouldRestoreOfficialSubscreen(
            persistedSuppressed = RearDisplayPreferences.current(appCtx).officialSubscreenSuppressed,
            inMemorySuppressed = suppressedOfficialSubscreen,
            projecting = false,
            isXiaomi = RearDisplayCommands.isXiaomiDevice(),
        )
        if (wasSuppressed) {
            val displayId = _status.value.rearDisplayId
            suppressedOfficialSubscreen = false
            RearDisplayPreferences.setOfficialSubscreenSuppressed(appCtx, false)
            executor.execute {
                RearPrivilegedShell.run(RearDisplayCommands.restoreOfficialSubscreenCmd(displayId))
            }
        }
    }

    /** Safely re-enables Xiaomi's official rear screen if a prior session left it disabled. */
    fun restoreOfficialSubscreenIfNeeded(
        context: Context,
        force: Boolean = false,
        synchronous: Boolean = false,
    ) {
        val appCtx = context.applicationContext
        val prefs = RearDisplayPreferences.current(appCtx)
        val shouldRestore = force || RearDisplayCommands.shouldRestoreOfficialSubscreen(
            persistedSuppressed = prefs.officialSubscreenSuppressed,
            inMemorySuppressed = suppressedOfficialSubscreen,
            projecting = false,
            isXiaomi = RearDisplayCommands.isXiaomiDevice(),
        )
        if (!shouldRestore || !RearDisplayCommands.isXiaomiDevice()) return
        val displayId = _status.value.rearDisplayId
        suppressedOfficialSubscreen = false
        RearDisplayPreferences.setOfficialSubscreenSuppressed(appCtx, false)
        val action = Runnable {
            if (RearPrivilegedShell.activeChannel(forceRefresh = false) != "none") {
                RearPrivilegedShell.run(RearDisplayCommands.restoreOfficialSubscreenCmd(displayId))
            }
        }
        if (synchronous) {
            val latch = java.util.concurrent.CountDownLatch(1)
            executor.execute {
                try {
                    action.run()
                } finally {
                    latch.countDown()
                }
            }
            runCatching { latch.await(2_500L, java.util.concurrent.TimeUnit.MILLISECONDS) }
        } else {
            executor.execute(action)
        }
    }

    fun ensureShizukuListener(context: Context) {
        if (shizukuListenerRegistered) return
        val appCtx = context.applicationContext
        runCatching {
            Shizuku.addRequestPermissionResultListener { requestCode, _ ->
                if (requestCode == RearPrivilegedShell.SHIZUKU_PERMISSION_REQUEST_CODE) {
                    refreshStatus(appCtx, forceProbe = true)
                }
            }
            shizukuListenerRegistered = true
        }
    }

    fun refreshStatus(context: Context, forceProbe: Boolean = false) {
        val appCtx = context.applicationContext
        ensureShizukuListener(appCtx)
        RearDisplayPreferences.load(appCtx)
        syncAutoStartListener(appCtx)
        executor.execute {
            val info = RearDisplayCommands.findRearDisplay(appCtx)
            val channel = RearPrivilegedShell.activeChannel(forceRefresh = forceProbe)
            val shizukuAlive = RearPrivilegedShell.isShizukuBinderAlive()
            val displayId = info?.displayId ?: RearDisplayCommands.DEFAULT_REAR_DISPLAY_ID
            val activeLive = activeActivityRef?.get()?.let { !it.isFinishing && !it.isDestroyed } == true
            val projecting = activeLive || (
                channel != "none" &&
                    RearDisplayCommands.findTaskOnDisplay(
                        RearDisplayCommands.captureStackList(),
                        displayId,
                        RearDisplayActivity::class.java.simpleName,
                    ) != null
                )
            // Self-heal: if a previous crash/swipe-kill left Xiaomi's official rear launcher disabled
            // while nothing is projecting, immediately re-enable it so the rear screen never stays black.
            val persistedSuppressed = RearDisplayPreferences.current(appCtx).officialSubscreenSuppressed
            if (channel != "none" && RearDisplayCommands.shouldRestoreOfficialSubscreen(
                    persistedSuppressed = persistedSuppressed,
                    inMemorySuppressed = suppressedOfficialSubscreen,
                    projecting = projecting,
                    isXiaomi = RearDisplayCommands.isXiaomiDevice(),
                )
            ) {
                suppressedOfficialSubscreen = false
                RearDisplayPreferences.setOfficialSubscreenSuppressed(appCtx, false)
                RearPrivilegedShell.run(RearDisplayCommands.restoreOfficialSubscreenCmd(displayId))
            }
            _status.update { prev ->
                prev.copy(
                    hasRearDisplay = info != null,
                    rearDisplayId = displayId,
                    widthPx = info?.widthPx ?: 0,
                    heightPx = info?.heightPx ?: 0,
                    refreshRate = info?.refreshRate ?: 0f,
                    channel = channel,
                    shizukuAlive = shizukuAlive,
                    projecting = projecting,
                )
            }
        }
    }

    fun toggle(context: Context, onResult: ((Boolean, String) -> Unit)? = null) {
        if (_status.value.busy) return
        val currentlyProjecting = _status.value.projecting ||
            (activeActivityRef?.get()?.let { !it.isFinishing && !it.isDestroyed } == true)
        if (currentlyProjecting) {
            stop(context, onResult)
        } else {
            start(context, onResult)
        }
    }

    fun start(context: Context, onResult: ((Boolean, String) -> Unit)? = null) {
        if (_status.value.busy) return
        val appCtx = context.applicationContext
        userDismissedCurrentPlaySession = false
        ensureShizukuListener(appCtx)
        val prefs = RearDisplayPreferences.current(appCtx)
        _status.update { it.copy(busy = true) }

        executor.execute {
            val info = RearDisplayCommands.findRearDisplay(appCtx)
            val displayId = info?.displayId ?: RearDisplayCommands.DEFAULT_REAR_DISPLAY_ID
            val component = "${appCtx.packageName}/${RearDisplayActivity::class.java.name}"
            val channel = RearPrivilegedShell.activeChannel(forceRefresh = false)

            if (info == null && channel == "none") {
                finishOp(false, "未检测到可用背屏", projecting = false, onResult = onResult)
                return@execute
            }

            if (channel != "none") {
                var ok = tryDirectLaunch(displayId, component)
                var usedPlaceholder = false
                if (!ok) {
                    Log.d(TAG, "direct launch failed on display=$displayId, trying placeholder + move")
                    ok = tryPlaceholderMove(displayId, component)
                    usedPlaceholder = ok
                }
                if (ok) {
                    if (prefs.suppressOfficialSubscreen && RearDisplayCommands.isXiaomiDevice()) {
                        suppressedOfficialSubscreen = true
                        RearDisplayPreferences.setOfficialSubscreenSuppressed(appCtx, true)
                        RearPrivilegedShell.run(RearDisplayCommands.suppressOfficialSubscreenCmd())
                        // Re-launch once so Activity's turnScreenOn lights the rear panel back up if HyperOS dimmed it.
                        RearPrivilegedShell.run(RearDisplayCommands.directLaunchCmd(displayId, component))
                    }
                    // Explicitly wake ONLY the rear display so launching while display 1 is asleep never shows black.
                    RearPrivilegedShell.run(RearDisplayCommands.wakeDisplayCmd(displayId))
                    val msg = if (usedPlaceholder) "已通过迁屏投射到背屏" else "已开启背屏显示"
                    finishOp(true, msg, projecting = true, onResult = onResult)
                } else {
                    if (suppressedOfficialSubscreen || RearDisplayPreferences.current(appCtx).officialSubscreenSuppressed) {
                        suppressedOfficialSubscreen = false
                        RearDisplayPreferences.setOfficialSubscreenSuppressed(appCtx, false)
                        RearPrivilegedShell.run(RearDisplayCommands.restoreOfficialSubscreenCmd(displayId))
                    }
                    finishOp(false, "背屏启动失败，请确认已授权 Root 或 Shizuku", projecting = false, onResult = onResult)
                }
                return@execute
            }

            // Best-effort standard Android secondary-display launch (zero-privilege fallback).
            val standardOk = runCatching {
                val intent = Intent(appCtx, RearDisplayActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                }
                val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
                appCtx.startActivity(intent, options)
                true
            }.getOrDefault(false)

            if (standardOk) {
                sleepQuietly(350L)
                val landed = activeActivityRef?.get()?.let {
                    !it.isFinishing && !it.isDestroyed && it.currentDisplayIdCompat() == displayId
                } == true
                if (landed) {
                    finishOp(true, "已开启背屏显示", projecting = true, onResult = onResult)
                } else {
                    // HyperOS routed it to main screen or blocked it without Root/Shizuku.
                    activeActivityRef?.get()?.let { act ->
                        if (act.currentDisplayIdCompat() != displayId) {
                            mainHandler.post { act.finish() }
                        }
                    }
                    finishOp(
                        false,
                        "澎湃 OS 限制普通应用直投背屏，请授予 KernelSU/Magisk Root 或启动 Shizuku 后重试",
                        projecting = false,
                        onResult = onResult,
                    )
                }
            } else {
                finishOp(
                    false,
                    "需要 Root 或 Shizuku 权限以投射到小米背屏",
                    projecting = false,
                    onResult = onResult,
                )
            }
        }
    }

    fun stop(context: Context, onResult: ((Boolean, String) -> Unit)? = null) {
        if (_status.value.busy) return
        val appCtx = context.applicationContext
        userDismissedCurrentPlaySession = true
        _status.update { it.copy(busy = true) }
        executor.execute {
            val displayId = _status.value.rearDisplayId
            val component = "${appCtx.packageName}/${RearDisplayActivity::class.java.name}"
            val channel = RearPrivilegedShell.activeChannel(forceRefresh = false)
            val wasSuppressed = suppressedOfficialSubscreen ||
                RearDisplayPreferences.current(appCtx).officialSubscreenSuppressed
            suppressedOfficialSubscreen = false
            RearDisplayPreferences.setOfficialSubscreenSuppressed(appCtx, false)

            // Restore Xiaomi's official rear home screen FIRST before finishing RearDisplayActivity,
            // otherwise any stale task underneath on displayId=1 (e.g. Camera) flashes into focus!
            if (channel != "none") {
                if (wasSuppressed) {
                    RearPrivilegedShell.run(RearDisplayCommands.restoreOfficialSubscreenCmd(displayId))
                    sleepQuietly(180L)
                } else if (RearDisplayCommands.isXiaomiDevice()) {
                    RearPrivilegedShell.run(RearDisplayCommands.bringOfficialSubscreenToFrontCmd(displayId))
                    sleepQuietly(120L)
                }
                activeActivityRef?.get()?.let { act ->
                    mainHandler.post { runCatching { act.finish() } }
                }
                val stackList = RearDisplayCommands.captureStackList()
                val removed = RearDisplayCommands.removeTaskOnDisplay(
                    stackList,
                    displayId,
                    RearDisplayActivity::class.java.simpleName,
                )
                if (!removed) {
                    RearPrivilegedShell.run(RearDisplayCommands.finishCmd(displayId, component))
                    waitForCleared(displayId)
                }
            } else {
                activeActivityRef?.get()?.let { act ->
                    mainHandler.post { runCatching { act.finish() } }
                }
            }
            finishOp(true, "已关闭背屏显示", projecting = false, onResult = onResult)
        }
    }

    private fun tryDirectLaunch(displayId: Int, component: String): Boolean {
        RearPrivilegedShell.run(RearDisplayCommands.directLaunchCmd(displayId, component))
        return waitForLanding(displayId, DIRECT_VERIFY_ATTEMPTS, DIRECT_VERIFY_INTERVAL_MS)
    }

    private fun tryPlaceholderMove(displayId: Int, component: String): Boolean {
        RearPrivilegedShell.run(RearDisplayCommands.placeholderLaunchCmd(component))
        val grep = RearDisplayActivity::class.java.simpleName
        var taskId = -1
        repeat(PLACEHOLDER_POLL_ATTEMPTS) {
            val ref = RearDisplayCommands.findTaskOnDisplay(
                RearDisplayCommands.captureStackList(),
                RearDisplayCommands.MAIN_DISPLAY_ID,
                grep,
            )
            if (ref != null && ref.taskId > 0) {
                taskId = ref.taskId
                return@repeat
            }
            sleepQuietly(PLACEHOLDER_POLL_INTERVAL_MS)
        }
        if (taskId <= 0) return false
        if (!RearDisplayCommands.moveTaskToDisplay(taskId, displayId)) return false
        return waitForLanding(displayId, MOVE_CONFIRM_ATTEMPTS, MOVE_CONFIRM_INTERVAL_MS)
    }

    private fun waitForLanding(displayId: Int, attempts: Int, intervalMs: Long): Boolean {
        val grep = RearDisplayActivity::class.java.simpleName
        repeat(attempts) {
            val ref = RearDisplayCommands.findTaskOnDisplay(
                RearDisplayCommands.captureStackList(),
                displayId,
                grep,
            )
            if (ref != null && ref.taskId > 0) return true
            sleepQuietly(intervalMs)
        }
        return false
    }

    private fun waitForCleared(displayId: Int): Boolean {
        val grep = RearDisplayActivity::class.java.simpleName
        repeat(CLEAR_CONFIRM_ATTEMPTS) {
            if (RearDisplayCommands.findTaskOnDisplay(RearDisplayCommands.captureStackList(), displayId, grep) == null) {
                return true
            }
            sleepQuietly(CLEAR_CONFIRM_INTERVAL_MS)
        }
        return false
    }

    private fun finishOp(
        success: Boolean,
        message: String,
        projecting: Boolean,
        onResult: ((Boolean, String) -> Unit)?,
    ) {
        _status.update {
            it.copy(
                busy = false,
                projecting = projecting,
                message = message,
            )
        }
        if (onResult != null) {
            mainHandler.post { onResult(success, message) }
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}

class RearDisplayControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when {
            action.endsWith(".rear.START") -> RearDisplayController.start(context)
            action.endsWith(".rear.STOP") -> RearDisplayController.stop(context)
            action.endsWith(".rear.TOGGLE") -> RearDisplayController.toggle(context)
        }
    }
}
