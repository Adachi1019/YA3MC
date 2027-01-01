@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.yaqmc.android.nativeui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.roundToInt
import org.yaqmc.android.R
import org.yaqmc.android.rear.RearDisplayController
import org.yaqmc.android.rear.RearDisplayPreferences
import org.yaqmc.android.rear.RearPrivilegedShell

@Composable
internal fun NativeRearSettings(model: NativeViewModel) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val status by RearDisplayController.status.collectAsStateWithLifecycle()
    val prefs by RearDisplayPreferences.state.collectAsStateWithLifecycle()

    LaunchedEffect(context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            RearDisplayController.refreshStatus(context, forceProbe = true)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("rear-settings-list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            NativeSettingsGroup(stringResource(R.string.native_rear_display_section_status)) {
                NativeSettingsBlock {
                    val displaySummary = if (status.hasRearDisplay) {
                        val hz = status.refreshRate.roundToInt()
                        "displayId=${status.rearDisplayId} · ${status.widthPx}×${status.heightPx}" +
                            if (hz > 0) " · ${hz}Hz" else ""
                    } else {
                        stringResource(R.string.native_rear_display_not_found)
                    }
                    val channelLabel = when (status.channel) {
                        "root" -> "Root (KernelSU / Magisk)"
                        "shizuku" -> "Shizuku"
                        else -> if (status.shizukuAlive) "Shizuku（待授权）" else "未授权（需 Root 或 Shizuku）"
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = if (status.projecting) {
                                stringResource(R.string.native_rear_display_projecting)
                            } else if (status.hasRearDisplay) {
                                stringResource(R.string.native_rear_display_ready, status.widthPx, status.heightPx)
                            } else {
                                stringResource(R.string.native_rear_display_not_found)
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (status.projecting) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "屏幕信息：$displaySummary",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "提权通道：$channelLabel",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (status.message.isNotBlank()) {
                            Text(
                                text = status.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = {
                                RearDisplayController.toggle(context) { _, msg ->
                                    if (msg.isNotBlank()) model.notify(NativeText(msg))
                                }
                            },
                            enabled = !status.busy,
                            colors = if (status.projecting) {
                                ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                )
                            } else {
                                ButtonDefaults.buttonColors()
                            },
                            modifier = Modifier.weight(1f).testTag("rear-toggle-button"),
                        ) {
                            Text(
                                stringResource(
                                    if (status.projecting) R.string.native_rear_display_stop
                                    else R.string.native_rear_display_start,
                                ),
                            )
                        }
                        OutlinedButton(
                            onClick = { RearDisplayController.refreshStatus(context, forceProbe = true) },
                            enabled = !status.busy,
                        ) {
                            Text(stringResource(R.string.native_rear_display_refresh))
                        }
                    }

                    if (status.channel == "none" && status.shizukuAlive) {
                        FilledTonalButton(
                            onClick = {
                                if (!RearPrivilegedShell.requestShizukuPermission()) {
                                    model.notify(NativeText("Shizuku 授权请求失败，请检查 Shizuku 服务状态"))
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.native_rear_display_grant_shizuku))
                        }
                    }
                }
            }
        }

        item {
            NativeSettingsGroup(stringResource(R.string.native_rear_display_section_options)) {
                NativeSwitchRow(
                    title = stringResource(R.string.native_rear_display_translation),
                    summary = stringResource(R.string.native_rear_display_translation_summary),
                    checked = prefs.showTranslation,
                    onCheckedChange = { enabled ->
                        RearDisplayPreferences.update(context) { it.copy(showTranslation = enabled) }
                    },
                    tag = "rear-opt-translation",
                )
                NativeSettingsDivider()
                NativeSwitchRow(
                    title = stringResource(R.string.native_rear_display_keep_on),
                    summary = stringResource(R.string.native_rear_display_keep_on_summary),
                    checked = prefs.keepScreenOn,
                    onCheckedChange = { enabled ->
                        RearDisplayPreferences.update(context) { it.copy(keepScreenOn = enabled) }
                    },
                    tag = "rear-opt-keep-on",
                )
                NativeSettingsDivider()
                NativeSwitchRow(
                    title = stringResource(R.string.native_rear_display_stay_on_main_off),
                    summary = stringResource(R.string.native_rear_display_stay_on_main_off_summary),
                    checked = prefs.stayOnAfterMainScreenOff,
                    onCheckedChange = { enabled ->
                        RearDisplayPreferences.update(context) { it.copy(stayOnAfterMainScreenOff = enabled) }
                    },
                    enabled = prefs.keepScreenOn,
                    tag = "rear-opt-stay-on-main-off",
                )
                NativeSettingsDivider()
                NativeSwitchRow(
                    title = stringResource(R.string.native_rear_display_suppress_official),
                    summary = stringResource(R.string.native_rear_display_suppress_official_summary),
                    checked = prefs.suppressOfficialSubscreen,
                    onCheckedChange = { enabled ->
                        RearDisplayPreferences.update(context) { it.copy(suppressOfficialSubscreen = enabled) }
                        if (!enabled) {
                            RearDisplayController.restoreOfficialSubscreenIfNeeded(context, force = true)
                        }
                    },
                    tag = "rear-opt-suppress",
                )
                NativeSettingsDivider()
                NativeSwitchRow(
                    title = stringResource(R.string.native_rear_display_auto_start),
                    summary = stringResource(R.string.native_rear_display_auto_start_summary),
                    checked = prefs.autoStartOnPlay,
                    onCheckedChange = { enabled ->
                        RearDisplayPreferences.update(context) { it.copy(autoStartOnPlay = enabled) }
                        RearDisplayController.syncAutoStartListener(context)
                    },
                    tag = "rear-opt-auto-start",
                )
                NativeSettingsDivider()
                NativeSwitchRow(
                    title = stringResource(R.string.native_rear_display_hide_recents),
                    summary = stringResource(R.string.native_rear_display_hide_recents_summary),
                    checked = prefs.hideFromRecents,
                    onCheckedChange = { enabled ->
                        RearDisplayPreferences.update(context) { it.copy(hideFromRecents = enabled) }
                    },
                    tag = "rear-opt-hide-recents",
                )
            }
        }

        item {
            NativeTonalSurface {
                Text(
                    text = stringResource(R.string.native_rear_display_tip),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
    }
}
