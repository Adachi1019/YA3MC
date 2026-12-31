@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.yaqmc.android.nativeui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.yaqmc.android.BuildConfig
import java.net.URI
import java.net.URLEncoder
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.yaqmc.android.R
import org.yaqmc.android.YaqmcApplication
import org.yaqmc.android.androidSupportDetails
import org.yaqmc.android.androidSupportText

internal enum class NativeLogDetail(val label: Int) {
    INFO(R.string.native_diag_info),
    DEBUG(R.string.native_diag_debug),
    TRACE(R.string.native_diag_trace),
    WARN(R.string.native_diag_warn),
    ERROR(R.string.native_diag_error);

    val key: String get() = name.lowercase()
}

internal data class NativeAbnormalExit(val reason: String, val timeMs: Long)

internal data class NativeDiagnosticsState(
    val logLevel: String = "info", val recentErrors: List<String> = emptyList(),
    val lastExit: NativeAbnormalExit? = null,
    val loading: Boolean = false, val busy: Boolean = false, val error: Boolean = false,
)
internal data class NativeDiagnosticUploadState(
    val preparing: Boolean = false, val progress: Int? = null,
    val receipt: String? = null, val error: Int? = null, val canRetry: Boolean = false,
) {
    val busy: Boolean get() = preparing || progress != null
}
internal data class NativeUpdateState(
    val loading: Boolean = false, val checked: Boolean = false,
    val availableVersion: String = "", val releaseUrl: String = "",
    val notes: String = "", val error: Boolean = false,
)

/** Only fixed HTTPS project links and the validated update-checker URL may be opened. */
internal fun openProjectUrl(context: Context, url: String) {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
        .addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

internal fun openQqMusicUrl(context: Context, url: String) {
    require(isAllowedQqMusicHttpsUrl(url)) { "Unsupported QQ Music external URL" }
    openProjectUrl(context, url)
}

internal const val GITHUB_ISSUES = "${BuildConfig.YA3MC_REPO_URL}/issues/new"
internal const val FEEDBACK_URL = GITHUB_ISSUES
private const val ISSUE_URL_MAX_LENGTH = 7_500

internal fun buildProjectIssueUrl(
    title: String,
    body: String,
    repoUrl: String = BuildConfig.YA3MC_REPO_URL,
): Pair<String, Boolean> {
    val base = "${repoUrl.trimEnd('/')}/issues/new"
    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    val url = "$base?title=${encode(title)}&body=${encode(body)}"
    return url to (url.length > ISSUE_URL_MAX_LENGTH)
}

internal fun isProjectIssueUrl(
    value: String,
    slug: String = BuildConfig.YA3MC_REPO_SLUG,
): Boolean = runCatching {
    val uri = URI(value)
    uri.scheme.equals("https", ignoreCase = true) &&
        uri.host.equals("github.com", ignoreCase = true) &&
        uri.userInfo == null &&
        uri.port == -1 &&
        uri.path == "/$slug/issues/new"
}.getOrDefault(false)

/** Replaces upstream YAQMC brand strings from the prebuilt Rust core while preserving org.yaqmc.* stack traces. */
internal fun brandIssueReportText(
    value: String,
    repoUrl: String = BuildConfig.YA3MC_REPO_URL,
): String = value
    .replace("https://github.com/YAQMC/YAQMC-Android", repoUrl)
    .replace("https://github.com/YAQMC/YAQMC", repoUrl)
    .replace("YAQMC Issue Reporter", "YA3MC Issue Reporter")
    .replace("YAQMC diagnostics snapshot", "YA3MC diagnostics snapshot")
    .replace("- YAQMC:", "- YA3MC:")
    .replace("YAQMC to fit", "YA3MC to fit")
    .replace("[YAQMC]", "[YA3MC]")

internal fun copyFeedbackReport(context: Context, report: String, openWebsite: Boolean): Int {
    try {
        val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
        val clip = ClipData.newPlainText(context.getString(R.string.native_issue_preview), report)
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        clipboard.setPrimaryClip(clip)
    } catch (_: Exception) {
        return R.string.native_issue_copy_failed
    }
    if (!openWebsite) return R.string.native_issue_copied
    return try {
        openProjectUrl(context, FEEDBACK_URL)
        R.string.native_issue_paste_on_site
    } catch (_: Exception) {
        R.string.native_issue_browser_unavailable
    }
}

@Composable
internal fun NativeDiagnostics(model: NativeViewModel) {
    val state by model.diagnostics.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var confirmClear by remember { mutableStateOf(false) }
    val idle = !state.busy && !state.loading
    LaunchedEffect(Unit) { model.loadDiagnostics() }
    LazyColumn(Modifier.fillMaxSize().testTag("diagnostics-list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (state.loading || state.busy) item { LinearWavyProgressIndicator(Modifier.fillMaxWidth()) }
        if (state.error) item {
            Column(Modifier.padding(horizontal = 4.dp)) {
                Text(stringResource(R.string.native_load_failed), color = MaterialTheme.colorScheme.error)
                NativeTextButton(onClick = model::loadDiagnostics, enabled = idle) { Text(stringResource(R.string.native_refresh)) }
            }
        }
        item {
            NativeSettingsGroup {
                NativeSettingsBlock {
                    NativeButton(onClick = { model.navigate(NativeRoute("issue-report")) }) {
                        Text(stringResource(R.string.native_diag_report_issue))
                    }
                    NativeOutlinedButton(onClick = { model.openProjectLink(context, GITHUB_ISSUES) }) {
                        Text(stringResource(R.string.native_issue_site_direct))
                    }
                }
            }
        }
        item {
            NativeSettingsGroup(stringResource(R.string.native_diag_log_level)) {
                NativeSettingsBlock {
                    Text(stringResource(R.string.native_diag_log_hint), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NativeLogDetail.entries.forEach { detail ->
                            NativeToggleButton(checked = state.logLevel == detail.key, onCheckedChange = { model.setDiagnosticsLevel(detail.key) },
                                enabled = idle, modifier = Modifier.testTag("diagnostics-level-" + detail.key)) { Text(stringResource(detail.label)) }
                        }
                    }
                }
                NativeSettingsDivider()
                NativeSettingsBlock {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NativeOutlinedButton(onClick = { model.shareDiagnosticBundle(context) }, enabled = idle) {
                            Text(stringResource(R.string.native_diag_export))
                        }
                        NativeOutlinedButton(onClick = { confirmClear = true }, enabled = idle) {
                            Text(stringResource(R.string.native_diag_clear_logs))
                        }
                    }
                }
            }
        }
        item {
            NativeSettingsGroup(stringResource(R.string.native_diag_recent_errors)) {
                state.lastExit?.let { exit ->
                    val reason = when (exit.reason) {
                        "native-crash" -> R.string.native_diag_exit_native_crash
                        "anr" -> R.string.native_diag_exit_anr
                        "initialization-failure" -> R.string.native_diag_exit_startup
                        else -> R.string.native_diag_exit_crash
                    }
                    val locale = LocalConfiguration.current.locales[0]
                    val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date(exit.timeMs))
                    NativeSettingsBlock {
                        Text(stringResource(R.string.native_diag_last_exit, stringResource(reason), time),
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (state.lastExit != null && state.recentErrors.isNotEmpty()) NativeSettingsDivider()
                if (state.recentErrors.isNotEmpty()) NativeSettingsBlock {
                    state.recentErrors.forEach { error -> Text(error, style = MaterialTheme.typography.bodySmall) }
                }
                if (state.recentErrors.isEmpty() && state.lastExit == null && !state.loading && !state.error) {
                    NativeSettingsBlock { Text(stringResource(R.string.native_diag_no_errors)) }
                }
            }
        }
    }
    if (confirmClear) Confirm(stringResource(R.string.native_diag_confirm_clear_logs),
        close = { confirmClear = false }) { model.clearDiagnosticLogs() }
}

@Composable
internal fun NativeAbout(model: NativeViewModel) {
    val update by model.updateState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(Unit) { model.checkForUpdates() }
    LazyColumn(Modifier.fillMaxSize().testTag("about-list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            NativeSettingsGroup {
                NativeSettingsBlock {
                    Text(stringResource(R.string.app_name) + " · " + BuildConfig.VERSION_NAME, style = MaterialTheme.typography.titleLarge)
                    Text(stringResource(R.string.native_about_build, BuildConfig.YAQMC_BUILD_COMMIT.take(12)),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(stringResource(R.string.native_about_platform, Build.VERSION.RELEASE,
                        Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.firstOrNull() ?: "-"),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item {
            NativeSettingsGroup {
                if (update.loading) NativeSettingsBlock { LinearWavyProgressIndicator(Modifier.fillMaxWidth()) }
                NativeSettingsBlock {
                    if (update.checked) {
                        val result = when {
                            update.error -> stringResource(R.string.native_update_failed)
                            update.availableVersion.isNotBlank() -> stringResource(R.string.native_update_available, update.availableVersion)
                            else -> stringResource(R.string.native_update_latest)
                        }
                        Text(result, modifier = Modifier.testTag("update-status"))
                    }
                    NativeOutlinedButton(onClick = model::checkForUpdates, enabled = !update.loading) {
                        Text(stringResource(R.string.native_update_check))
                    }
                }
                if (update.releaseUrl.isNotBlank()) {
                    NativeSettingsDivider()
                    NativeSettingsBlock {
                        NativeButton(onClick = { model.openProjectLink(context, update.releaseUrl) }) {
                            Text(stringResource(R.string.native_update_open_release))
                        }
                        if (update.notes.isNotBlank()) Text(update.notes, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                NativeSettingsDivider()
                NativeSettingsBlock {
                    NativeTextButton(onClick = {
                        model.openProjectLink(context, BuildConfig.YA3MC_REPO_URL)
                    }) { Text(stringResource(R.string.native_about_repository)) }
                }
            }
        }
    }

}


internal data class NativeIssuePreview(
    val title: String, val body: String, val url: String, val tooLong: Boolean,
) {
    val text: String get() = "$title\n\n$body"
}
internal data class NativeIssueState(
    val draftKey: String = "", val preview: NativeIssuePreview? = null,
    val busy: Boolean = false, val error: Boolean = false,
)

@Composable
private fun FeedbackLogLevel(model: NativeViewModel) {
    val diagnostics by model.diagnostics.collectAsStateWithLifecycle()
    val selected = NativeLogDetail.entries.firstOrNull { it.key == diagnostics.logLevel } ?: NativeLogDetail.INFO
    val idle = !diagnostics.loading && !diagnostics.busy
    var expanded by remember { mutableStateOf(false) }
    Box {
        NativeOutlinedButton(onClick = { expanded = true }, enabled = idle, modifier = Modifier.testTag("feedback-log-level")) {
            Text(stringResource(R.string.native_issue_log_detail, stringResource(selected.label)))
        }
        NativeMenuPopup(expanded, { expanded = false }) {
            NativeMenuGroup(0, 1) {
                NativeLogDetail.entries.forEachIndexed { index, detail ->
                    NativeMenuItem(stringResource(detail.label), {
                        expanded = false
                        model.setDiagnosticsLevel(detail.key)
                    }, index, NativeLogDetail.entries.size, modifier = Modifier.testTag("feedback-level-${detail.key}"))
                }
            }
        }
    }
}

@Composable
internal fun NativeIssueReport(model: NativeViewModel) {
    val state by model.issueState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(Unit) { model.loadDiagnostics() }
    var category by rememberSaveable { mutableStateOf("bug") }
    var summary by rememberSaveable { mutableStateOf("") }
    var description by rememberSaveable { mutableStateOf("") }
    val key = listOf(category, summary, description).joinToString("\u0000")
    val preview = state.preview?.takeIf { state.draftKey == key }
    val categoryLabels = listOf("bug" to R.string.native_issue_bug,
        "playback" to R.string.native_issue_playback, "provider" to R.string.native_issue_provider,
        "lyrics" to R.string.native_issue_lyrics, "ui" to R.string.native_issue_ui,
        "other" to R.string.native_issue_other)
    LazyColumn(Modifier.fillMaxSize().testTag("issue-report-list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { NativeTextButton(onClick = { model.openProjectLink(context, GITHUB_ISSUES) }) {
            Text(stringResource(R.string.native_issue_site_direct))
        } }
        item { FeedbackLogLevel(model) }
        item { NativeSettingsGroup {
            NativeSettingsBlock { FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                categoryLabels.forEach { (value, label) ->
                    NativeToggleButton(checked = category == value, onCheckedChange = { category = value }) { Text(stringResource(label)) }
                }
            } }
            NativeSettingsDivider()
            NativeSettingsBlock {
                OutlinedTextField(summary, { summary = it }, Modifier.fillMaxWidth(),
                    singleLine = true, label = { Text(stringResource(R.string.native_issue_summary)) })
                OutlinedTextField(description, { description = it }, Modifier.fillMaxWidth(),
                    minLines = 4, maxLines = 8, label = { Text(stringResource(R.string.native_issue_description)) })
            }
        } }
        if (state.busy) item { LinearWavyProgressIndicator(Modifier.fillMaxWidth()) }
        if (state.error) item { Text(stringResource(R.string.native_issue_failed),
            color = MaterialTheme.colorScheme.error) }
        item { NativeOutlinedButton(
            onClick = { model.previewIssue(category, summary, description) },
            enabled = summary.isNotBlank() && !state.busy) {
            Text(stringResource(R.string.native_issue_preview))
        } }
        if (preview != null) {
            item { NativeTonalSurface {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(preview.title, style = MaterialTheme.typography.titleMedium)
                    Text(preview.body, style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.native_issue_site_hint), style = MaterialTheme.typography.bodyMedium)
                }
            } }
            item { NativeButton(onClick = { model.openIssuePreview(context) }, enabled = !state.busy) {
                Text(stringResource(if (preview.tooLong) R.string.native_issue_copy_github else R.string.native_issue_open))
            } }
            item { NativeOutlinedButton(onClick = { model.copyIssueReport(context) }, enabled = !state.busy) {
                Text(stringResource(R.string.native_issue_copy))
            } }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun NativeStartupFailure(app: YaqmcApplication, retry: () -> Unit) {
    val base = LocalContext.current
    val context = remember(base) {
        val preferences = NativePreferenceStore(app.getSharedPreferences("native-ui", Context.MODE_PRIVATE)).state.value
        base.withNativeLanguage(preferences)
    }
    CompositionLocalProvider(LocalContext provides context) {
        val report by produceState<String?>(null, app) {
            val details = withContext(Dispatchers.IO) { androidSupportDetails(app) }
            value = "YA3MC ${BuildConfig.VERSION_NAME} · ${BuildConfig.YAQMC_BUILD_COMMIT}\n\n${androidSupportText(details)}"
        }
        var status by remember { mutableStateOf<Int?>(null) }
        MaterialExpressiveTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
            motionScheme = MotionScheme.expressive()) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(stringResource(R.string.native_startup_failure_title), style = MaterialTheme.typography.headlineSmall)
                    Text(stringResource(R.string.native_startup_failure_hint))
                    report?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    NativeButton(onClick = retry) { Text(stringResource(R.string.native_retry)) }
                    NativeOutlinedButton(onClick = {
                        report?.let { status = copyFeedbackReport(context, it, openWebsite = true) }
                    }, enabled = report != null) { Text(stringResource(R.string.native_issue_open_site)) }
                    NativeTextButton(onClick = {
                        report?.let { status = copyFeedbackReport(context, it, openWebsite = false) }
                    }, enabled = report != null) { Text(stringResource(R.string.native_issue_copy)) }
                    status?.let { Text(stringResource(it)) }
                }
            }
        }
    }
}
