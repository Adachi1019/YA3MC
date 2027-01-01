package org.yaqmc.android.nativeui

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import androidx.core.content.edit
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class NativePreferences(
    val theme: String = "system", val language: String = "system", val lyrics: NativeLyricPreferences = NativeLyricPreferences(),
    val appearance: NativeAppearancePreferences = NativeAppearancePreferences(),
    val lyricPresets: NativeLyricPresetPreferences = NativeLyricPresetPreferences(),
    val allowConcurrentPlayback: Boolean = false,
    val lyriconEnabled: Boolean = false,
    val desktopLyrics: DesktopLyricsPreferences = DesktopLyricsPreferences(),
    val selectedProvider: String = "qqmusic",
    val neteasePlayReportEnabled: Boolean = true,
    val kugouPlayReportEnabled: Boolean = true,
) {
    fun isDark(systemDark: Boolean): Boolean = when (theme) {
        "light" -> false
        "dark" -> true
        else -> systemDark
    }

    fun toggledTheme(systemDark: Boolean): String = if (isDark(systemDark)) "light" else "dark"

    fun resolvedLanguage(systemLanguages: List<String>): String {
        if (language != "system") return language
        for (candidate in systemLanguages) {
            val locale = Locale.forLanguageTag(candidate.replace('_', '-'))
            if (locale.language == "zh") {
                val traditional = locale.script.equals("Hant", ignoreCase = true) ||
                    locale.country.uppercase(Locale.ROOT) in setOf("TW", "HK", "MO")
                if (!traditional) return "zh-CN"
            } else if (locale.language == "en") return "en-US"
        }
        return "en-US"
    }
}

/** Keeps the existing native-ui/theme value; each edit preserves unrelated preference keys. */
internal class NativePreferenceStore(private val storage: SharedPreferences) {
    private val _state = MutableStateFlow(NativePreferences(
        theme = normalizeTheme(read("theme")), language = normalizeLanguage(read("language")),
        lyrics = NativeLyricPreferences.decode(read("lyrics")),
        appearance = NativeAppearancePreferences.decode(read("appearance")),
        lyricPresets = NativeLyricPresetPreferences.decode(read("lyric-presets")),
        allowConcurrentPlayback = readAllowConcurrentPlayback(storage),
        lyriconEnabled = readLyriconEnabled(storage),
        desktopLyrics = DesktopLyricsPreferences.decode(read(DESKTOP_LYRICS)),
        selectedProvider = normalizeProvider(read(SELECTED_PROVIDER)),
        neteasePlayReportEnabled = readNeteasePlayReportEnabled(storage),
        kugouPlayReportEnabled = readKugouPlayReportEnabled(storage),
    ))
    val state = _state.asStateFlow()

    fun setSelectedProvider(value: String) {
        val normalized = normalizeProvider(value)
        storage.edit { putString(SELECTED_PROVIDER, normalized) }
        _state.value = _state.value.copy(selectedProvider = normalized)
    }

    fun setNeteasePlayReportEnabled(value: Boolean) {
        storage.edit { putBoolean(NETEASE_PLAY_REPORT_ENABLED, value) }
        _state.value = _state.value.copy(neteasePlayReportEnabled = value)
    }

    fun setKugouPlayReportEnabled(value: Boolean) {
        storage.edit { putBoolean(KUGOU_PLAY_REPORT_ENABLED, value) }
        _state.value = _state.value.copy(kugouPlayReportEnabled = value)
    }

    fun setAllowConcurrentPlayback(value: Boolean) {
        storage.edit { putBoolean(ALLOW_CONCURRENT_PLAYBACK, value) }
        _state.value = _state.value.copy(allowConcurrentPlayback = value)
    }

    fun setLyriconEnabled(value: Boolean) {
        storage.edit { putBoolean(LYRICON_ENABLED, value) }
        _state.value = _state.value.copy(lyriconEnabled = value)
    }

    fun setDesktopLyrics(value: DesktopLyricsPreferences) {
        val normalized = value.normalized()
        storage.edit { putString(DESKTOP_LYRICS, normalized.json()) }
        _state.value = _state.value.copy(desktopLyrics = normalized)
    }

    fun reloadDesktopLyricsFromStorage() {
        val decoded = DesktopLyricsPreferences.decode(read(DESKTOP_LYRICS))
        if (_state.value.desktopLyrics != decoded) {
            _state.value = _state.value.copy(desktopLyrics = decoded)
        }
    }

    fun setTheme(value: String) {
        val normalized = normalizeTheme(value)
        storage.edit { putString("theme", normalized) }
        _state.value = _state.value.copy(theme = normalized)
    }

    fun setLanguage(value: String) {
        val normalized = normalizeLanguage(value)
        storage.edit { putString("language", normalized) }
        _state.value = _state.value.copy(language = normalized)
    }

    fun setLyrics(value: NativeLyricPreferences) {
        val normalized = value.normalized()
        storage.edit { putString("lyrics", normalized.json()) }
        _state.value = _state.value.copy(lyrics = normalized)
    }

    fun setAppearance(value: NativeAppearancePreferences) {
        val normalized = value.normalized()
        storage.edit { putString("appearance", normalized.json()) }
        _state.value = _state.value.copy(appearance = normalized)
    }

    fun setLyricPresets(value: NativeLyricPresetPreferences) {
        val normalized = value.normalized()
        storage.edit { putString("lyric-presets", normalized.json()) }
        _state.value = _state.value.copy(lyricPresets = normalized)
    }

    private fun read(key: String): String? = try { storage.getString(key, null) } catch (_: ClassCastException) { null }

    companion object {
        const val ALLOW_CONCURRENT_PLAYBACK = "allow-concurrent-playback"
        const val LYRICON_ENABLED = "lyricon-enabled"
        const val DESKTOP_LYRICS = "desktop-lyrics"
        const val SELECTED_PROVIDER = "selected-provider"
        const val NETEASE_PLAY_REPORT_ENABLED = "netease-play-report-enabled"
        const val NETEASE_PREFERRED_QUALITY = "netease-preferred-quality"
        const val KUGOU_PLAY_REPORT_ENABLED = "kugou-play-report-enabled"
        const val KUGOU_PREFERRED_QUALITY = "kugou-preferred-quality"
        fun readAllowConcurrentPlayback(storage: SharedPreferences): Boolean =
            try { storage.getBoolean(ALLOW_CONCURRENT_PLAYBACK, false) } catch (_: ClassCastException) { false }

        fun readLyriconEnabled(storage: SharedPreferences): Boolean =
            try { storage.getBoolean(LYRICON_ENABLED, false) } catch (_: ClassCastException) { false }

        fun readNeteasePlayReportEnabled(storage: SharedPreferences): Boolean =
            try { storage.getBoolean(NETEASE_PLAY_REPORT_ENABLED, true) } catch (_: ClassCastException) { true }

        fun readKugouPlayReportEnabled(storage: SharedPreferences): Boolean =
            try { storage.getBoolean(KUGOU_PLAY_REPORT_ENABLED, true) } catch (_: ClassCastException) { true }

        fun readNeteasePreferredQuality(storage: SharedPreferences): String =
            try { storage.getString(NETEASE_PREFERRED_QUALITY, null) } catch (_: ClassCastException) { null }
                ?.takeIf { it in NativePlayback.qualities } ?: "automatic"

        fun writeNeteasePreferredQuality(storage: SharedPreferences, quality: String) {
            val normalized = quality.takeIf { it in NativePlayback.qualities } ?: "automatic"
            storage.edit { putString(NETEASE_PREFERRED_QUALITY, normalized) }
        }

        fun readKugouPreferredQuality(storage: SharedPreferences): String =
            try { storage.getString(KUGOU_PREFERRED_QUALITY, null) } catch (_: ClassCastException) { null }
                ?.takeIf { it in NativePlayback.qualities } ?: "automatic"

        fun writeKugouPreferredQuality(storage: SharedPreferences, quality: String) {
            val normalized = quality.takeIf { it in NativePlayback.qualities } ?: "automatic"
            storage.edit { putString(KUGOU_PREFERRED_QUALITY, normalized) }
        }

        private fun normalizeProvider(value: String?) = value?.takeIf { it in setOf("qqmusic", "netease", "kugou") } ?: "qqmusic"
        private fun normalizeTheme(value: String?) = value?.takeIf { it in setOf("system", "light", "dark") } ?: "system"
        private fun normalizeLanguage(value: String?) = value?.takeIf { it in setOf("system", "zh-CN", "en-US") } ?: "system"
    }
}

internal fun Context.withNativeLanguage(preference: NativePreferences): Context {
    val configuration = Configuration(resources.configuration)
    val languages = (0 until configuration.locales.size()).map { configuration.locales[it].toLanguageTag() }
    configuration.setLocale(Locale.forLanguageTag(preference.resolvedLanguage(languages)))
    return createConfigurationContext(configuration)
}
