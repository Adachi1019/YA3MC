package org.yaqmc.android.rear

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class RearDisplayPrefs(
    val showTranslation: Boolean = true,
    val keepScreenOn: Boolean = true,
    val stayOnAfterMainScreenOff: Boolean = true,
    val suppressOfficialSubscreen: Boolean = false,
    val hideFromRecents: Boolean = true,
    val autoStartOnPlay: Boolean = false,
    val officialSubscreenSuppressed: Boolean = false,
)

internal object RearDisplayPreferences {
    private const val PREFS_NAME = "ya3mc_rear_display"
    private const val KEY_SHOW_TRANSLATION = "show_translation"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
    private const val KEY_STAY_ON_MAIN_OFF = "stay_on_main_off"
    private const val KEY_SUPPRESS_OFFICIAL = "suppress_official"
    private const val KEY_HIDE_RECENTS = "hide_recents"
    private const val KEY_AUTO_START_ON_PLAY = "auto_start_on_play"
    private const val KEY_OFFICIAL_SUBSCREEN_SUPPRESSED = "official_subscreen_suppressed"

    private val _state = MutableStateFlow(RearDisplayPrefs())
    val state: StateFlow<RearDisplayPrefs> = _state.asStateFlow()
    @Volatile private var loaded = false

    fun load(context: Context): RearDisplayPrefs {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val value = RearDisplayPrefs(
            showTranslation = prefs.getBoolean(KEY_SHOW_TRANSLATION, true),
            keepScreenOn = prefs.getBoolean(KEY_KEEP_SCREEN_ON, true),
            stayOnAfterMainScreenOff = prefs.getBoolean(KEY_STAY_ON_MAIN_OFF, true),
            suppressOfficialSubscreen = prefs.getBoolean(KEY_SUPPRESS_OFFICIAL, false),
            hideFromRecents = prefs.getBoolean(KEY_HIDE_RECENTS, true),
            autoStartOnPlay = prefs.getBoolean(KEY_AUTO_START_ON_PLAY, false),
            officialSubscreenSuppressed = prefs.getBoolean(KEY_OFFICIAL_SUBSCREEN_SUPPRESSED, false),
        )
        loaded = true
        _state.value = value
        return value
    }

    fun current(context: Context): RearDisplayPrefs = if (loaded) _state.value else load(context)

    fun setOfficialSubscreenSuppressed(context: Context, suppressed: Boolean) {
        update(context) { it.copy(officialSubscreenSuppressed = suppressed) }
    }

    fun update(context: Context, transform: (RearDisplayPrefs) -> RearDisplayPrefs): RearDisplayPrefs {
        val next = transform(current(context))
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_SHOW_TRANSLATION, next.showTranslation)
            putBoolean(KEY_KEEP_SCREEN_ON, next.keepScreenOn)
            putBoolean(KEY_STAY_ON_MAIN_OFF, next.stayOnAfterMainScreenOff)
            putBoolean(KEY_SUPPRESS_OFFICIAL, next.suppressOfficialSubscreen)
            putBoolean(KEY_HIDE_RECENTS, next.hideFromRecents)
            putBoolean(KEY_AUTO_START_ON_PLAY, next.autoStartOnPlay)
            putBoolean(KEY_OFFICIAL_SUBSCREEN_SUPPRESSED, next.officialSubscreenSuppressed)
        }
        loaded = true
        _state.value = next
        return next
    }
}
