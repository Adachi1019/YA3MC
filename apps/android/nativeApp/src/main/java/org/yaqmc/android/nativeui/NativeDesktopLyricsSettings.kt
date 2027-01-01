@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.yaqmc.android.nativeui

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.roundToInt
import org.yaqmc.android.R
import org.yaqmc.android.lyrics.DesktopLyricsController

@Composable
internal fun NativeDesktopLyricsSettings(model: NativeViewModel) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val preferences by model.preferences.collectAsStateWithLifecycle()
    val settings = preferences.desktopLyrics
    var hasPermission by remember { mutableStateOf(DesktopLyricsController.hasOverlayPermission(context)) }
    var hexDialogOpen by remember { mutableStateOf(false) }

    LaunchedEffect(context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            hasPermission = DesktopLyricsController.hasOverlayPermission(context)
            model.reloadDesktopLyricsFromStorage()
            DesktopLyricsController.setPreviewMode(context, true)
        }
    }

    DisposableEffect(context) {
        val prefs = context.getSharedPreferences("native-ui", Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == NativePreferenceStore.DESKTOP_LYRICS) {
                model.reloadDesktopLyricsFromStorage()
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            DesktopLyricsController.setPreviewMode(context, false)
        }
    }

    val update: (DesktopLyricsPreferences) -> Unit = { next ->
        model.setDesktopLyrics(next)
        DesktopLyricsController.onPreferencesChanged(context)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("desktop-lyrics-settings"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Live visual preview card
        item {
            DesktopLyricsPreviewCard(settings)
        }

        // Master switch & overlay permission status
        item {
            NativeSettingsGroup(stringResource(R.string.native_desktop_lyrics_section_status)) {
                if (!hasPermission) {
                    NativeSettingsBlock {
                        Text(
                            stringResource(R.string.native_desktop_lyrics_permission_needed),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Button(
                            onClick = {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}"),
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                runCatching { context.startActivity(intent) }
                            },
                            modifier = Modifier.fillMaxWidth().testTag("desktop-lyrics-grant-permission"),
                        ) {
                            Text(stringResource(R.string.native_desktop_lyrics_grant_permission))
                        }
                    }
                    NativeSettingsDivider()
                }
                NativeSwitchRow(
                    title = stringResource(R.string.native_desktop_lyrics_enable),
                    summary = stringResource(R.string.native_desktop_lyrics_enable_summary),
                    checked = settings.enabled && hasPermission,
                    onCheckedChange = { wantEnable ->
                        if (wantEnable && !DesktopLyricsController.hasOverlayPermission(context)) {
                            update(settings.copy(enabled = true))
                            val intent = Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}"),
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { context.startActivity(intent) }
                        } else {
                            hasPermission = DesktopLyricsController.hasOverlayPermission(context)
                            update(settings.copy(enabled = wantEnable))
                        }
                    },
                    tag = "desktop-lyrics-enable-switch",
                )
                NativeSettingsDivider()
                NativeSwitchRow(
                    title = stringResource(R.string.native_desktop_lyrics_translation),
                    summary = stringResource(R.string.native_desktop_lyrics_translation_summary),
                    checked = settings.showTranslation,
                    onCheckedChange = { update(settings.copy(showTranslation = it)) },
                    tag = "desktop-lyrics-translation-switch",
                )
                NativeSettingsDivider()
                NativeSwitchRow(
                    title = stringResource(R.string.native_desktop_lyrics_lock),
                    summary = stringResource(R.string.native_desktop_lyrics_lock_summary),
                    checked = settings.locked,
                    onCheckedChange = { update(settings.copy(locked = it)) },
                    tag = "desktop-lyrics-lock-switch",
                )
            }
        }

        // Color & appearance controls
        item {
            NativeSettingsGroup(stringResource(R.string.native_desktop_lyrics_section_color)) {
                NativeSettingsBlock {
                    Text(
                        stringResource(R.string.native_desktop_lyrics_text_color),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        DesktopLyricsPreferences.colorPresets.forEach { hex ->
                            val selected = settings.textColor.equals(hex, ignoreCase = true)
                            Surface(
                                onClick = { update(settings.copy(textColor = hex)) },
                                shape = CircleShape,
                                color = Color.Transparent,
                                border = if (selected) {
                                    BorderStroke(2.5.dp, MaterialTheme.colorScheme.primary)
                                } else {
                                    BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                                },
                                modifier = Modifier
                                    .size(44.dp)
                                    .testTag("desktop-lyrics-color-${hex.drop(1)}")
                                    .semantics { contentDescription = hex },
                            ) {
                                Box(
                                    Modifier.padding(3.dp).clip(CircleShape).background(nativeColor(hex)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (selected) {
                                        Icon(
                                            NativeIcons.Check,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                            tint = nativeColor(nativeForeground(hex)),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    NativeOutlinedButton(
                        onClick = { hexDialogOpen = true },
                        modifier = Modifier.testTag("desktop-lyrics-custom-color"),
                    ) {
                        Box(
                            Modifier
                                .size(18.dp)
                                .clip(MaterialTheme.shapes.extraSmall)
                                .background(nativeColor(settings.textColor)),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.native_desktop_lyrics_custom_color, settings.textColor))
                    }
                }
                NativeSettingsDivider()
                NativeSettingsBlock {
                    PreferenceSlider(
                        title = stringResource(R.string.native_desktop_lyrics_bg_opacity),
                        value = settings.backgroundAlpha,
                        range = 0f..0.85f,
                        label = "${(settings.backgroundAlpha * 100f).roundToInt()}%",
                        formatLabel = { "${(it * 100f).roundToInt()}%" },
                    ) { update(settings.copy(backgroundAlpha = it)) }
                }
                NativeSettingsDivider()
                NativeSettingsBlock {
                    PreferenceSlider(
                        title = stringResource(R.string.native_desktop_lyrics_font_size),
                        value = settings.fontSizeSp,
                        range = 13f..34f,
                        label = "${settings.fontSizeSp.roundToInt()} sp",
                        formatLabel = { "${it.roundToInt()} sp" },
                    ) { update(settings.copy(fontSizeSp = it)) }
                }
            }
        }

        // Position controls
        item {
            NativeSettingsGroup(stringResource(R.string.native_desktop_lyrics_section_position)) {
                NativeSettingsBlock {
                    PreferenceSlider(
                        title = stringResource(R.string.native_desktop_lyrics_pos_y),
                        value = settings.positionYPercent,
                        range = 0f..100f,
                        label = "${settings.positionYPercent.roundToInt()}%",
                        formatLabel = { "${it.roundToInt()}%" },
                    ) { update(settings.copy(positionYPercent = it)) }
                    PreferenceSlider(
                        title = stringResource(R.string.native_desktop_lyrics_pos_x),
                        value = settings.positionXPercent,
                        range = 0f..100f,
                        label = "${settings.positionXPercent.roundToInt()}%",
                        formatLabel = { "${it.roundToInt()}%" },
                    ) { update(settings.copy(positionXPercent = it)) }
                    Text(
                        stringResource(R.string.native_desktop_lyrics_drag_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NativeOutlinedButton(onClick = {
                            update(settings.copy(positionXPercent = 50f, positionYPercent = 4f))
                        }) { Text(stringResource(R.string.native_desktop_lyrics_pos_top)) }
                        NativeOutlinedButton(onClick = {
                            update(settings.copy(positionXPercent = 50f, positionYPercent = 50f))
                        }) { Text(stringResource(R.string.native_desktop_lyrics_pos_center)) }
                        NativeOutlinedButton(onClick = {
                            update(settings.copy(positionXPercent = 50f, positionYPercent = 90f))
                        }) { Text(stringResource(R.string.native_desktop_lyrics_pos_bottom)) }
                        NativeTextButton(onClick = {
                            update(settings.copy(positionXPercent = 50f, positionYPercent = 6f))
                        }) { Text(stringResource(R.string.native_reset)) }
                    }
                }
            }
        }

        item {
            NativeOutlinedButton(
                onClick = { update(DesktopLyricsPreferences(enabled = settings.enabled)) },
                modifier = Modifier.testTag("desktop-lyrics-reset-all"),
            ) {
                Text(stringResource(R.string.native_desktop_lyrics_reset))
            }
        }
    }

    if (hexDialogOpen) {
        var draft by remember(settings.textColor) { mutableStateOf(settings.textColor) }
        val valid = validNativeHex(draft)
        NativeAlertDialog(
            onDismissRequest = { hexDialogOpen = false },
            title = { Text(stringResource(R.string.native_desktop_lyrics_text_color)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it.take(9) },
                        singleLine = true,
                        label = { Text("#RRGGBB") },
                        isError = !valid,
                    )
                    if (valid) {
                        DesktopLyricsPreviewCard(settings.copy(textColor = nativeHex(draft)))
                    }
                }
            },
            confirmButton = {
                NativeTextButton(
                    enabled = valid,
                    onClick = {
                        update(settings.copy(textColor = nativeHex(draft)))
                        hexDialogOpen = false
                    },
                ) { Text(stringResource(R.string.native_confirm)) }
            },
            dismissButton = {
                NativeTextButton(onClick = { hexDialogOpen = false }) {
                    Text(stringResource(R.string.native_cancel))
                }
            },
        )
    }
}

@Composable
private fun DesktopLyricsPreviewCard(settings: DesktopLyricsPreferences) {
    val textColor = nativeColor(settings.textColor)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(104.dp)
            .clip(MaterialTheme.shapes.largeIncreased)
            .background(
                Brush.linearGradient(
                    listOf(Color(0xFF1F2937), Color(0xFF374151), Color(0xFF111827)),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.Black.copy(alpha = settings.backgroundAlpha))
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "♪ 桌面歌词样式预览",
                color = textColor,
                fontSize = settings.fontSizeSp.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (settings.showTranslation) {
                Text(
                    text = "Desktop Lyrics Live Preview",
                    color = textColor.copy(alpha = 0.85f),
                    fontSize = (settings.fontSizeSp * 0.72f).coerceAtLeast(11f).sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
