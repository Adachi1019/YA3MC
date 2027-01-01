package org.yaqmc.android.nativeui

import org.json.JSONObject

internal data class DesktopLyricsPreferences(
    val enabled: Boolean = false,
    val textColor: String = "#FFFFFF",
    val backgroundAlpha: Float = 0.25f,
    val positionXPercent: Float = 50f,
    val positionYPercent: Float = 6f,
    val fontSizeSp: Float = 18f,
    val showTranslation: Boolean = true,
    val locked: Boolean = false,
) {
    fun normalized(): DesktopLyricsPreferences = copy(
        textColor = if (validNativeHex(textColor)) nativeHex(textColor) else "#FFFFFF",
        backgroundAlpha = backgroundAlpha.finiteOr(0.25f).coerceIn(0f, 0.85f),
        positionXPercent = positionXPercent.finiteOr(50f).coerceIn(0f, 100f),
        positionYPercent = positionYPercent.finiteOr(12f).coerceIn(0f, 100f),
        fontSizeSp = fontSizeSp.finiteOr(18f).coerceIn(13f, 34f),
    )

    fun json(): String = JSONObject()
        .put("version", 1)
        .put("enabled", enabled)
        .put("textColor", nativeHex(textColor))
        .put("backgroundAlpha", backgroundAlpha.toDouble())
        .put("positionXPercent", positionXPercent.toDouble())
        .put("positionYPercent", positionYPercent.toDouble())
        .put("fontSizeSp", fontSizeSp.toDouble())
        .put("showTranslation", showTranslation)
        .put("locked", locked)
        .toString()

    companion object {
        val colorPresets: List<String> = listOf(
            "#FFFFFF", // Pure White
            "#FFE082", // Warm Yellow
            "#69F0AE", // Mint Green
            "#40C4FF", // Sky Blue
            "#FF80AB", // Sakura Pink
            "#FFAB40", // Vibrant Orange
            "#EA80FC", // Lavender
            "#1A1A1A", // Charcoal Black
        )

        fun decode(source: String?): DesktopLyricsPreferences = runCatching {
            val value = JSONObject(source ?: "{}")
            DesktopLyricsPreferences(
                enabled = value.optBoolean("enabled", false),
                textColor = value.text("textColor", "#FFFFFF"),
                backgroundAlpha = value.optDouble("backgroundAlpha", 0.25).toFloat(),
                positionXPercent = value.optDouble("positionXPercent", 50.0).toFloat(),
                positionYPercent = value.optDouble("positionYPercent", 6.0).toFloat(),
                fontSizeSp = value.optDouble("fontSizeSp", 18.0).toFloat(),
                showTranslation = value.optBoolean("showTranslation", true),
                locked = value.optBoolean("locked", false),
            ).normalized()
        }.getOrDefault(DesktopLyricsPreferences())
    }
}
