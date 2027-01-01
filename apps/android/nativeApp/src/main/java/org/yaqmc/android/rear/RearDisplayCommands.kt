package org.yaqmc.android.rear

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.Log
import android.view.Display

internal data class RearDisplayInfo(
    val displayId: Int,
    val widthPx: Int,
    val heightPx: Int,
    val refreshRate: Float,
)

internal data class RearTaskRef(
    val rootTaskId: Int,
    val taskId: Int,
)

/**
 * Display discovery, shell command builders, and `am stack list` parser for Xiaomi HyperOS
 * rear displays (e.g. Xiaomi 17 Pro / 17 Pro Max `displayId = 1`).
 */
internal object RearDisplayCommands {
    private const val TAG = "Ya3mcRearCmd"
    const val DEFAULT_REAR_DISPLAY_ID = 1
    const val MAIN_DISPLAY_ID = 0
    /** Fallback left camera-cutout width (px) on Xiaomi 17 Pro / Pro Max rear panels. */
    const val FALLBACK_SAFE_LEFT_PX = 277
    const val EXTRA_COMMAND = "ya3mc.rear.cmd"
    const val COMMAND_FINISH = "finish"

    const val OFFICIAL_SUBSCREEN_PACKAGE = "com.xiaomi.subscreencenter"
    const val OFFICIAL_SUBSCREEN_LAUNCHER = "$OFFICIAL_SUBSCREEN_PACKAGE/.SubScreenLauncher"

    private val ROOT_TASK_DISPLAY = Regex("""RootTask id=\d+.*displayId=(\d+)""")
    private val ROOT_TASK_ID = Regex("""RootTask id=(\d+)""")
    private val ANY_DISPLAY = Regex("""displayId=(\d+)""")
    private val TASK_ID_PATTERN = Regex("""taskId=(\d+):\s*(\S+)""")

    private const val VERIFY_ATTEMPTS = 12
    private const val VERIFY_INTERVAL_MS = 60L

    fun findRearDisplay(context: Context): RearDisplayInfo? {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return null
        val candidates = dm.displays.filter { it.displayId != Display.DEFAULT_DISPLAY }
        if (candidates.isEmpty()) return null
        // Prefer displayId == 1 (Xiaomi built-in rear screen), otherwise the first presentation secondary display.
        val chosen = candidates.firstOrNull { it.displayId == DEFAULT_REAR_DISPLAY_ID }
            ?: candidates.firstOrNull { (it.flags and Display.FLAG_PRESENTATION) != 0 }
            ?: candidates.first()
        val mode = chosen.mode
        return RearDisplayInfo(
            displayId = chosen.displayId,
            widthPx = mode?.physicalWidth ?: 904,
            heightPx = mode?.physicalHeight ?: 572,
            refreshRate = mode?.refreshRate ?: chosen.refreshRate,
        )
    }

    fun isXiaomiDevice(): Boolean {
        val brand = Build.BRAND.orEmpty()
        val mfg = Build.MANUFACTURER.orEmpty()
        return brand.equals("xiaomi", ignoreCase = true) ||
            brand.equals("redmi", ignoreCase = true) ||
            brand.equals("poco", ignoreCase = true) ||
            mfg.equals("xiaomi", ignoreCase = true)
    }

    fun directLaunchCmd(displayId: Int, component: String): String =
        "am start --display $displayId -n $component"

    fun placeholderLaunchCmd(component: String): String =
        "am start --display $MAIN_DISPLAY_ID -n $component"

    fun finishCmd(displayId: Int, component: String): String =
        "am start --display $displayId -n $component --es $EXTRA_COMMAND $COMMAND_FINISH"

    /** Wakes ONLY the specified secondary display (PowerGroup 1) without lighting main display 0. */
    fun wakeDisplayCmd(displayId: Int): String =
        "input -d $displayId keyevent 224"

    /** Sleeps ONLY main display 0 (PowerGroup 0) so rear display 1 stays ON with zero flash. */
    fun sleepMainDisplayCmd(): String =
        "cmd power sleep --display-id $MAIN_DISPLAY_ID"

    fun suppressOfficialSubscreenCmd(): String =
        "pm disable-user --user 0 $OFFICIAL_SUBSCREEN_PACKAGE; am force-stop $OFFICIAL_SUBSCREEN_PACKAGE"

    fun restoreOfficialSubscreenCmd(displayId: Int = DEFAULT_REAR_DISPLAY_ID): String =
        "pm enable $OFFICIAL_SUBSCREEN_PACKAGE; pm enable $OFFICIAL_SUBSCREEN_LAUNCHER; am start --display $displayId --activity-reorder-to-front -n $OFFICIAL_SUBSCREEN_LAUNCHER"

    fun bringOfficialSubscreenToFrontCmd(displayId: Int = DEFAULT_REAR_DISPLAY_ID): String =
        "am start --display $displayId --activity-reorder-to-front -n $OFFICIAL_SUBSCREEN_LAUNCHER"

    fun shouldRestoreOfficialSubscreen(
        persistedSuppressed: Boolean,
        inMemorySuppressed: Boolean,
        projecting: Boolean,
        isXiaomi: Boolean,
    ): Boolean = isXiaomi && !projecting && (persistedSuppressed || inMemorySuppressed)

    fun captureStackList(): String? = RearPrivilegedShell.capture("am stack list")

    fun findTaskOnDisplay(stackList: String?, displayId: Int, componentGrep: String): RearTaskRef? {
        if (stackList.isNullOrBlank()) return null
        var rootTaskId = -1
        var inTargetDisplay = false
        var found: RearTaskRef? = null
        for (rawLine in stackList.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("RootTask")) {
                val parsedDisplay = parseDisplayId(line)
                inTargetDisplay = parsedDisplay == displayId
                rootTaskId = if (inTargetDisplay) parseRootTaskId(line) else -1
                continue
            }
            if (!inTargetDisplay) continue
            val match = TASK_ID_PATTERN.find(line) ?: continue
            val taskId = match.groupValues[1].toIntOrNull() ?: continue
            val component = match.groupValues[2]
            if (componentGrep.isEmpty() || component.contains(componentGrep)) {
                found = RearTaskRef(rootTaskId = rootTaskId, taskId = taskId)
            }
        }
        return found
    }

    fun findDisplayIdForTask(stackList: String?, taskId: Int): Int {
        if (stackList.isNullOrBlank() || taskId <= 0) return -1
        var currentDisplayId = -1
        for (rawLine in stackList.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("RootTask")) {
                currentDisplayId = parseDisplayId(line)
                continue
            }
            if (currentDisplayId < 0) continue
            val match = TASK_ID_PATTERN.find(line) ?: continue
            if (match.groupValues[1].toIntOrNull() == taskId) {
                return currentDisplayId
            }
        }
        return -1
    }

    internal fun moveTaskCandidates(taskId: Int, displayId: Int): List<String> = listOf(
        // HyperOS / Android 17 exposes `am display move-stack` (not `am task move-task-to-display`).
        "am display move-stack $taskId $displayId",
        "am task move-task-to-display $taskId $displayId",
        "service call activity_task 50 i32 $taskId i32 $displayId",
    )

    fun moveTaskToDisplay(taskId: Int, displayId: Int): Boolean {
        if (taskId <= 0) return false
        for (cmd in moveTaskCandidates(taskId, displayId)) {
            val out = RearPrivilegedShell.capture(cmd)
            if (out != null && out.contains("unknown command", ignoreCase = true)) {
                continue
            }
            if (waitUntil { findDisplayIdForTask(captureStackList(), taskId) == displayId }) {
                Log.i(TAG, "moveTaskToDisplay ok: $cmd")
                return true
            }
        }
        return false
    }

    /** Returns true only when every task inside [rootTaskId] matches [componentGrep]. */
    fun isRootTaskExclusiveTo(stackList: String?, rootTaskId: Int, componentGrep: String): Boolean {
        if (stackList.isNullOrBlank() || rootTaskId <= 0 || componentGrep.isBlank()) return false
        var inTargetStack = false
        var matched = 0
        for (rawLine in stackList.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("RootTask")) {
                inTargetStack = parseRootTaskId(line) == rootTaskId
                continue
            }
            if (!inTargetStack) continue
            val match = TASK_ID_PATTERN.find(line) ?: continue
            val component = match.groupValues[2]
            if (!component.contains(componentGrep)) return false
            matched++
        }
        return matched > 0
    }

    fun removeTaskOnDisplay(stackList: String?, displayId: Int, componentGrep: String): Boolean {
        val ref = findTaskOnDisplay(stackList, displayId, componentGrep) ?: return false
        // Prefer removing the specific task so we never tear down a shared SubScreenLauncher stack.
        if (ref.taskId > 0) {
            RearPrivilegedShell.run("am task remove ${ref.taskId}")
            if (waitUntil { findTaskOnDisplay(captureStackList(), displayId, componentGrep) == null }) {
                return true
            }
        }
        if (ref.rootTaskId > 0 && isRootTaskExclusiveTo(stackList, ref.rootTaskId, componentGrep)) {
            RearPrivilegedShell.run("am stack remove ${ref.rootTaskId}")
            if (waitUntil { findTaskOnDisplay(captureStackList(), displayId, componentGrep) == null }) {
                return true
            }
        }
        return false
    }

    private fun parseDisplayId(line: String): Int {
        val m = ROOT_TASK_DISPLAY.find(line) ?: ANY_DISPLAY.find(line) ?: return -1
        return m.groupValues[1].toIntOrNull() ?: -1
    }

    private fun parseRootTaskId(line: String): Int {
        val m = ROOT_TASK_ID.find(line) ?: return -1
        return m.groupValues[1].toIntOrNull() ?: -1
    }

    private fun waitUntil(condition: () -> Boolean): Boolean {
        repeat(VERIFY_ATTEMPTS) {
            if (condition()) return true
            try {
                Thread.sleep(VERIFY_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return condition()
    }
}
