package org.yaqmc.android.rear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RearDisplayCommandsTest {
    private val sampleHyperOs4Stack = """
        RootTask id=3 bounds=[0,0][904,572] displayId=1 userId=0
         configuration={1.0 460mcc?mnc [zh_CN] ldltr sw203dp w321dp h203dp 450dpi}
          taskId=4: com.xiaomi.subscreencenter/com.xiaomi.subscreencenter.SubScreenLauncher bounds=[0,0][904,572] userId=0 visible=true
          taskId=88: org.ya3mc.android/org.yaqmc.android.rear.RearDisplayActivity bounds=[0,0][904,572] userId=0 visible=true

        RootTask id=56 bounds=[0,0][904,572] displayId=1 userId=0
          taskId=56: org.ya3mc.android/org.yaqmc.android.rear.RearDisplayActivity bounds=[0,0][904,572] userId=0 visible=true

        RootTask id=51 bounds=[0,0][1220,2656] displayId=0 userId=0
          taskId=51: org.ya3mc.android/org.yaqmc.android.MainActivity bounds=[0,0][1220,2656] userId=0 visible=true
    """.trimIndent()

    @Test
    fun parsesXiaomi17ProRearDisplayTaskAndRootTaskId() {
        val rear = RearDisplayCommands.findTaskOnDisplay(sampleHyperOs4Stack, 1, "RearDisplayActivity")
        assertNotNull(rear)
        assertEquals(56, rear!!.rootTaskId)
        assertEquals(56, rear.taskId)
        assertEquals(1, RearDisplayCommands.findDisplayIdForTask(sampleHyperOs4Stack, 88))
        assertEquals(0, RearDisplayCommands.findDisplayIdForTask(sampleHyperOs4Stack, 51))
        assertNull(RearDisplayCommands.findTaskOnDisplay(sampleHyperOs4Stack, 0, "RearDisplayActivity"))
    }

    @Test
    fun distinguishesSharedSubScreenLauncherStackFromExclusiveRearStack() {
        assertFalse(RearDisplayCommands.isRootTaskExclusiveTo(sampleHyperOs4Stack, 3, "RearDisplayActivity"))
        assertTrue(RearDisplayCommands.isRootTaskExclusiveTo(sampleHyperOs4Stack, 56, "RearDisplayActivity"))
        assertFalse(RearDisplayCommands.isRootTaskExclusiveTo(sampleHyperOs4Stack, 51, "RearDisplayActivity"))
    }

    @Test
    fun rearFrontierTrackerPreventsBackwardBounceExceptOnSeek() {
        val tracker = RearFrontierTracker()
        assertEquals(5.0f, tracker.advance(10_000L, 5.0f), 0.001f)
        // Small snapshot jitter (-150 ms) must never bounce the highlight backward.
        assertEquals(5.0f, tracker.advance(9_850L, 4.2f), 0.001f)
        assertEquals(6.5f, tracker.advance(10_300L, 6.5f), 0.001f)
        // Explicit seek back (> 600 ms) resets cleanly.
        assertEquals(2.0f, tracker.advance(8_000L, 2.0f), 0.001f)
    }

    @Test
    fun moveTaskPrefersHyperOsMoveStackFirst() {
        val candidates = RearDisplayCommands.moveTaskCandidates(taskId = 42, displayId = 1)
        assertEquals("am display move-stack 42 1", candidates.first())
    }

    @Test
    fun shouldRestoreOfficialSubscreenOnlyWhenNotProjectingAndSuppressed() {
        assertTrue(RearDisplayCommands.shouldRestoreOfficialSubscreen(persistedSuppressed = true, inMemorySuppressed = false, projecting = false, isXiaomi = true))
        assertTrue(RearDisplayCommands.shouldRestoreOfficialSubscreen(persistedSuppressed = false, inMemorySuppressed = true, projecting = false, isXiaomi = true))
        assertFalse(RearDisplayCommands.shouldRestoreOfficialSubscreen(persistedSuppressed = true, inMemorySuppressed = true, projecting = true, isXiaomi = true))
        assertFalse(RearDisplayCommands.shouldRestoreOfficialSubscreen(persistedSuppressed = false, inMemorySuppressed = false, projecting = false, isXiaomi = true))
        assertFalse(RearDisplayCommands.shouldRestoreOfficialSubscreen(persistedSuppressed = true, inMemorySuppressed = true, projecting = false, isXiaomi = false))
    }
}
