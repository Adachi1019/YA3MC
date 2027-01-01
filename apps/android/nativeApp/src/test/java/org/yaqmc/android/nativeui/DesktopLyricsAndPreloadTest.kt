package org.yaqmc.android.nativeui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopLyricsPreferencesTest {
    @Test
    fun desktopLyricsDefaultsAndRoundTrip() {
        val defaults = DesktopLyricsPreferences()
        assertFalse(defaults.enabled)
        assertEquals("#FFFFFF", defaults.textColor)
        val updated = defaults.copy(
            enabled = true,
            textColor = "#40c4ff",
            backgroundAlpha = 0.6f,
            positionXPercent = 30f,
            positionYPercent = 75f,
            fontSizeSp = 24f,
            showTranslation = false,
            locked = true,
        )
        val decoded = DesktopLyricsPreferences.decode(updated.json())
        assertTrue(decoded.enabled)
        assertEquals("#40C4FF", decoded.textColor)
        assertEquals(0.6f, decoded.backgroundAlpha)
        assertEquals(30f, decoded.positionXPercent)
        assertEquals(75f, decoded.positionYPercent)
        assertEquals(24f, decoded.fontSizeSp)
        assertFalse(decoded.showTranslation)
        assertTrue(decoded.locked)
    }

    @Test
    fun desktopLyricsClampsOutOfRangeValues() {
        val normalized = DesktopLyricsPreferences(
            textColor = "not-a-color",
            backgroundAlpha = 99f,
            positionXPercent = -10f,
            positionYPercent = 150f,
            fontSizeSp = 100f,
        ).normalized()
        assertEquals("#FFFFFF", normalized.textColor)
        assertEquals(0.85f, normalized.backgroundAlpha)
        assertEquals(0f, normalized.positionXPercent)
        assertEquals(100f, normalized.positionYPercent)
        assertEquals(34f, normalized.fontSizeSp)
        val fallbackY = DesktopLyricsPreferences(positionYPercent = Float.NaN).normalized()
        assertEquals(6f, fallbackY.positionYPercent)
    }
}
