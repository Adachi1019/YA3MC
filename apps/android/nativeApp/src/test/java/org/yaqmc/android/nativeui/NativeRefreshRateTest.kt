package org.yaqmc.android.nativeui

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeRefreshRateTest {

    @Test
    fun selectsHighestSameResolutionRefreshRateAcrossArbitraryPanels() {
        val panel145 = listOf(
            DisplayModeSpec(1260, 2800, 60f),
            DisplayModeSpec(1260, 2800, 90f),
            DisplayModeSpec(1260, 2800, 120f),
            DisplayModeSpec(1260, 2800, 145f),
            DisplayModeSpec(1080, 2400, 165f), // different resolution must be ignored
        )
        assertEquals(
            145f,
            selectAdaptiveTargetRefreshRate(panel145, 1260, 2800, 60f, highMotionActive = true),
            0.01f,
        )

        val panel165 = listOf(
            DisplayModeSpec(1280, 2772, 60f),
            DisplayModeSpec(1280, 2772, 120f),
            DisplayModeSpec(1280, 2772, 144.00002f),
            DisplayModeSpec(1280, 2772, 165f),
        )
        assertEquals(
            165f,
            selectAdaptiveTargetRefreshRate(panel165, 1280, 2772, 60f, highMotionActive = true),
            0.01f,
        )

        val panel240 = listOf(
            DisplayModeSpec(1080, 2400, 60f),
            DisplayModeSpec(1080, 2400, 240f),
        )
        assertEquals(
            240f,
            selectAdaptiveTargetRefreshRate(panel240, 1080, 2400, 120f, highMotionActive = true),
            0.01f,
        )
    }

    @Test
    fun releasesRefreshRateHintWhenIdleOrOn60HzDisplay() {
        val panel165 = listOf(
            DisplayModeSpec(1280, 2772, 60f),
            DisplayModeSpec(1280, 2772, 165f),
        )
        assertEquals(
            0f,
            selectAdaptiveTargetRefreshRate(panel165, 1280, 2772, 165f, highMotionActive = false),
            0.01f,
        )

        val panel60 = listOf(DisplayModeSpec(1080, 2400, 60.000004f))
        assertEquals(
            0f,
            selectAdaptiveTargetRefreshRate(panel60, 1080, 2400, 60f, highMotionActive = true),
            0.01f,
        )
    }
}
