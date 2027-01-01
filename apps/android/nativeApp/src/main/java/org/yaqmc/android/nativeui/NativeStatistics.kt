@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.yaqmc.android.nativeui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject
import org.yaqmc.android.R

internal data class StatisticsEntity(val id: String, val providerId: String, val title: String, val subtitle: String, val listenedMs: Long)
internal data class StatisticsDimension(val label: String, val listenedMs: Long)
internal data class StatisticsDay(val startMs: Long, val listenedMs: Long)
internal data class NativeStatisticsSnapshot(
    val recordCount: Long, val listeningMs: Long, val playCount: Long, val completed: Long,
    val skipRate: Double, val databaseBytes: Long, val daily: List<StatisticsDay>,
    val songs: List<StatisticsEntity>, val artists: List<StatisticsEntity>, val albums: List<StatisticsEntity>,
    val qualities: List<StatisticsDimension>, val providers: List<StatisticsDimension>,
) {
    companion object {
        fun parse(json: JSONObject): NativeStatisticsSnapshot {
            fun entities(key: String) = json.optJSONArray(key).objects().map { row ->
                StatisticsEntity(row.text("id"), row.text("providerId"), row.text("title"),
                    row.text("subtitle"), row.optLong("listenedMs").coerceAtLeast(0))
            }
            fun dimensions(key: String) = json.optJSONArray(key).objects().map { row ->
                StatisticsDimension(row.text("key"), row.optLong("listenedMs").coerceAtLeast(0))
            }
            return NativeStatisticsSnapshot(
                json.optLong("recordCount").coerceAtLeast(0),
                json.optLong("qualifiedListeningMs").coerceAtLeast(0),
                json.optLong("qualifiedPlayCount").coerceAtLeast(0),
                json.optLong("completedCount").coerceAtLeast(0),
                json.optDouble("skipRate", 0.0).takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.0,
                json.optLong("databaseBytes").coerceAtLeast(0),
                json.optJSONArray("daily").objects()
                    .map { day ->
                        StatisticsDay(day.optLong("dayStartMs").coerceAtLeast(0L), day.optLong("listenedMs").coerceAtLeast(0))
                    }
                    .groupBy { it.startMs }
                    .map { (startMs, rows) -> StatisticsDay(startMs, rows.sumOf { it.listenedMs }) }
                    .sortedBy { it.startMs },
                entities("topSongs"), entities("topArtists"), entities("topAlbums"),
                dimensions("qualities"), dimensions("providers"),
            )
        }
    }
}
internal data class NativeStatisticsState(
    val range: String = "30-days", val snapshot: NativeStatisticsSnapshot? = null,
    val loading: Boolean = false, val clearing: Boolean = false, val error: Boolean = false,
    val exporting: String? = null,
)

@Composable
internal fun NativeStatistics(model: NativeViewModel) {
    val account by model.account.collectAsStateWithLifecycle()
    val showOfficial = account.providerId == "qqmusic"
    var section by rememberSaveable { mutableStateOf("local") }
    LaunchedEffect(showOfficial) {
        if (!showOfficial && section == "official") section = "local"
    }
    Column(Modifier.fillMaxSize()) {
        if (showOfficial) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NativeToggleButton(section == "local", { section = "local" },
                    modifier = Modifier.testTag("statistics-section-local")) { Text(stringResource(R.string.native_stats_local)) }
                NativeToggleButton(section == "official", { section = "official" },
                    modifier = Modifier.testTag("statistics-section-official")) { Text(stringResource(R.string.native_stats_official)) }
            }
        }
        if (showOfficial && section == "official") OfficialStatistics(model) else LocalStatistics(model)
    }
}

@Composable
private fun LocalStatistics(model: NativeViewModel) {
    val state by model.statistics.collectAsStateWithLifecycle()
    val configuration = LocalConfiguration.current
    val locale = remember(configuration) {
        if (configuration.locales.isEmpty) Locale.getDefault() else configuration.locales[0]
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importStatistics(uri, context)
    }
    val trendListState = rememberLazyListState()
    var confirmClear by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { model.loadStatistics() }
    val ranges = listOf("7-days" to R.string.native_stats_7_days,
        "30-days" to R.string.native_stats_30_days, "365-days" to R.string.native_stats_365_days,
        "all-time" to R.string.native_stats_all_time)
    LazyColumn(Modifier.fillMaxSize().testTag("statistics-list"),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ranges.forEach { (range, label) ->
                NativeToggleButton(checked = state.range == range, onCheckedChange = { model.loadStatistics(range) },
                    enabled = !state.clearing, modifier = Modifier.testTag("statistics-" + range)) { Text(stringResource(label)) }
            }
        } }
        if (state.loading) item { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { LoadingIndicator(Modifier.size(48.dp)) } }
        if (state.error) item { Column {
            Text(stringResource(R.string.native_load_failed), color = MaterialTheme.colorScheme.error)
            NativeTextButton(onClick = { model.loadStatistics() }) { Text(stringResource(R.string.native_refresh)) }
        } }
        val snapshot = state.snapshot
        if (snapshot != null) {
            item { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                StatisticMetricCard(R.string.native_stats_listening, listeningDuration(snapshot.listeningMs), Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatisticMetricCard(R.string.native_stats_completed, snapshot.completed.toString(), Modifier.weight(1f))
                    StatisticMetricCard(R.string.native_stats_plays, snapshot.playCount.toString(), Modifier.weight(1f))
                }
            } }
            if (snapshot.recordCount == 0L) item {
                StatisticsCard {
                    Text(stringResource(R.string.native_stats_empty), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("statistics-empty"))
                }
            } else {
                val validDaily = snapshot.daily.filter { it.startMs > 0L }
                if (validDaily.isNotEmpty()) {
                    val max = validDaily.maxOf { it.listenedMs }.coerceAtLeast(1)
                    val reversedDaily = validDaily.asReversed()
                    val latestDayMs = validDaily.lastOrNull()?.startMs
                    item { StatisticsSectionTitle(R.string.native_stats_trend) }
                    item { StatisticsCard(contentPadding = PaddingValues(vertical = 14.dp)) {
                        LaunchedEffect(state.range, latestDayMs) {
                            trendListState.scrollToItem(0)
                        }
                        LazyRow(
                            state = trendListState,
                            modifier = Modifier.fillMaxWidth().testTag("statistics-trend"),
                            reverseLayout = true,
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = if (reversedDaily.size <= 5) Arrangement.SpaceEvenly
                                else Arrangement.spacedBy(8.dp),
                        ) {
                            items(reversedDaily, key = { it.startMs }) { day -> TrendBar(day, max, locale) }
                        }
                    } }
                }
                if (snapshot.songs.isNotEmpty()) {
                    item { StatisticsSectionTitle(R.string.native_top_songs) }
                    item { StatisticsEntityCard(snapshot.songs, "song", model) }
                }
                if (snapshot.artists.isNotEmpty()) {
                    item { StatisticsSectionTitle(R.string.native_stats_artists) }
                    item { StatisticsEntityCard(snapshot.artists, "artist", model) }
                }
                if (snapshot.albums.isNotEmpty()) {
                    item { StatisticsSectionTitle(R.string.native_stats_albums) }
                    item { StatisticsEntityCard(snapshot.albums, "album", model) }
                }
                if (snapshot.qualities.isNotEmpty()) {
                    item { StatisticsSectionTitle(R.string.native_stats_qualities) }
                    item { StatisticsDimensionsCard(snapshot.qualities, quality = true) }
                }
                if (snapshot.providers.isNotEmpty()) {
                    item { StatisticsSectionTitle(R.string.native_stats_providers) }
                    item { StatisticsDimensionsCard(snapshot.providers, quality = false) }
                }
            }
            item { StatisticsCard {
                Text(stringResource(R.string.native_stats_storage, readableBytes(snapshot.databaseBytes)),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("json" to R.string.native_stats_export_json, "csv" to R.string.native_stats_export_csv).forEach { (format, label) ->
                        NativeOutlinedButton(enabled = state.exporting == null && !state.clearing,
                            onClick = { model.exportStatistics(format, context) }, modifier = Modifier.testTag("statistics-export-$format")) {
                            Text(stringResource(if (state.exporting == format) R.string.native_stats_exporting else label))
                        }
                    }
                    NativeOutlinedButton(enabled = state.exporting == null && !state.clearing,
                        onClick = { importLauncher.launch(arrayOf("application/json", "text/*", "*/*")) },
                        modifier = Modifier.testTag("statistics-import-json")) {
                        Text(stringResource(if (state.exporting == "import") R.string.native_stats_importing else R.string.native_stats_import_json))
                    }
                    NativeOutlinedButton(enabled = state.exporting == null && !state.clearing,
                        onClick = { model.compactStatistics(context) },
                        modifier = Modifier.testTag("statistics-compact")) {
                        Text(stringResource(if (state.exporting == "compact") R.string.native_stats_compacting else R.string.native_stats_compact))
                    }
                    NativeOutlinedButton(enabled = !state.clearing && state.exporting == null, onClick = { confirmClear = true }) {
                        Text(stringResource(R.string.native_stats_clear), color = MaterialTheme.colorScheme.error)
                    }
                }
            } }
        }
    }
    if (confirmClear) Confirm(stringResource(R.string.native_stats_confirm_clear),
        close = { confirmClear = false }) { model.clearStatistics() }
}

@Composable
internal fun StatisticsSectionTitle(title: Int) {
    NativeSectionTitle(stringResource(title), Modifier.padding(top = 4.dp))
}

@Composable
internal fun StatisticsCard(modifier: Modifier = Modifier, contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit) {
    NativeTonalSurface(modifier) { Column(Modifier.padding(contentPadding), content = content) }
}

@Composable
private fun StatisticMetricCard(label: Int, value: String, modifier: Modifier = Modifier) {
    Surface(modifier = modifier, shape = MaterialTheme.shapes.largeIncreased, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(label), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun TrendBar(day: StatisticsDay, max: Long, locale: Locale) {
    val dateLabel = remember(day.startMs, locale) {
        DateFormat.getDateInstance(DateFormat.SHORT, locale).format(Date(day.startMs))
    }
    Column(Modifier.width(76.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.height(96.dp).fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
            Box(Modifier.width(24.dp).fillMaxHeight((day.listenedMs.toFloat() / max.toFloat()).coerceIn(0.03f, 1f))
                .clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                .background(MaterialTheme.colorScheme.primary))
        }
        Text(dateLabel,
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        Text(compactListeningDuration(day.listenedMs),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun StatisticsEntityCard(items: List<StatisticsEntity>, kind: String, model: NativeViewModel) {
    NativeTonalSurface {
        items.forEachIndexed { index, item ->
            if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            StatisticEntry(index, item, kind, model)
        }
    }
}

@Composable
private fun StatisticEntry(index: Int, item: StatisticsEntity, kind: String, model: NativeViewModel) {
    val enabled = item.providerId in nativeSupportedProviders &&
        item.id.isNotBlank() &&
        !(item.providerId == "kugou" && kind != "song")
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { model.navigate(NativeRoute(kind, item.id, providerId = item.providerId)) }
        .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text((index + 1).toString(), modifier = Modifier.width(26.dp), style = MaterialTheme.typography.labelLarge,
            color = if (index < 3) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            Text(item.title.ifBlank { item.id }, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (item.subtitle.isNotBlank()) Text(item.subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(listeningDuration(item.listenedMs), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun StatisticsDimensionsCard(items: List<StatisticsDimension>, quality: Boolean) {
    val max = items.maxOf { it.listenedMs }.coerceAtLeast(1)
    StatisticsCard {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            items.forEach { item ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(if (quality) stringResource(NativePlayback.qualityLabel(item.label.ifBlank { "unknown" }))
                            else when (item.label) {
                                "qqmusic" -> stringResource(R.string.native_stats_qqmusic)
                                "netease" -> stringResource(R.string.native_stats_netease)
                                "kugou" -> stringResource(R.string.native_stats_kugou)
                                else -> item.label.ifBlank { stringResource(R.string.native_unknown) }
                            })
                        Text(listeningDuration(item.listenedMs), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    LinearProgressIndicator(progress = { (item.listenedMs.toFloat() / max.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(6.dp))
                }
            }
        }
    }
}
@Composable
private fun listeningDuration(value: Long): String {
    val seconds = value.coerceAtLeast(0) / 1000
    val hours = seconds / 3600
    val minutes = (seconds / 60) % 60
    return if (hours > 0) stringResource(R.string.native_stats_duration_hours, hours, minutes)
        else stringResource(R.string.native_stats_duration_minutes, minutes, seconds % 60)
}
@Composable
private fun compactListeningDuration(value: Long): String {
    val seconds = value.coerceAtLeast(0) / 1000
    val hours = seconds / 3600
    val minutes = (seconds / 60) % 60
    return if (hours > 0) stringResource(R.string.native_stats_trend_hours, hours, minutes)
        else stringResource(R.string.native_stats_trend_minutes, minutes, seconds % 60)
}
internal fun readableBytes(value: Long): String {
    val safe = value.coerceAtLeast(0).toDouble()
    return when {
        safe >= 1024 * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f GB", safe / (1024 * 1024 * 1024))
        safe >= 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", safe / (1024 * 1024))
        safe >= 1024 -> String.format(Locale.ROOT, "%.1f KB", safe / 1024)
        else -> safe.toLong().toString() + " B"
    }
}
