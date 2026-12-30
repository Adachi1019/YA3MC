@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.yaqmc.android.nativeui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.json.JSONArray
import org.json.JSONObject
import org.yaqmc.android.R
import org.yaqmc.android.netease.NeteaseDownloadStore
import org.yaqmc.android.netease.NeteaseRuntime

@Composable
internal fun NativeDownloads(model: NativeViewModel) {
    val context = LocalContext.current
    remember(context) { NeteaseRuntime.ensureInitialized(context) }
    val store = NeteaseRuntime.downloads
    val entriesMap by store.entries.collectAsStateWithLifecycle()
    val batchProgress by store.batchProgress.collectAsStateWithLifecycle()
    val items = remember(entriesMap) { entriesMap.values.sortedByDescending { it.downloadedAtMs } }
    val totalBytes = remember(items) { items.sumOf { it.sizeBytes } }
    var confirmClear by rememberSaveable { mutableStateOf(false) }

    fun playFrom(entry: NeteaseDownloadStore.Entry? = null) {
        if (items.isEmpty()) return
        val tracks = JSONArray().apply { items.forEach { put(it.track) } }
        val request = JSONObject().put("tracks", tracks)
        if (entry != null) request.put("startAtId", entry.songId)
        model.command("player_play_tracks", JSONObject().put("request", request))
        model.openPlayer()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("downloads-list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        batchProgress?.let { bp ->
            item("batch-progress") {
                NativeTonalSurface {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(R.string.native_batch_download_progress, (bp.completed + 1).coerceAtMost(bp.total), bp.total, bp.currentTitle),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        LinearProgressIndicator(
                            progress = { (bp.completed.toFloat() / bp.total.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(6.dp),
                        )
                        NativeTextButton(onClick = { store.cancelBatch() }, modifier = Modifier.testTag("downloads-cancel-batch")) {
                            Text(stringResource(R.string.native_batch_download_cancel))
                        }
                    }
                }
            }
        }
        item("summary") {
            NativeTonalSurface {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        stringResource(R.string.native_downloads_summary, items.size, readableBytes(totalBytes)),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (items.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            NativeButton(onClick = { playFrom() }, modifier = Modifier.testTag("downloads-play-all")) {
                                Icon(NativeIcons.Play, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.native_play_all))
                            }
                            NativeTextButton(onClick = { confirmClear = true }, modifier = Modifier.testTag("downloads-clear")) {
                                Text(stringResource(R.string.native_downloads_clear))
                            }
                        }
                    }
                }
            }
        }
        if (items.isEmpty()) {
            item("empty") {
                Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                    Text(
                        stringResource(R.string.native_downloads_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            items(items, key = { it.songId }) { entry ->
                val qualityText = stringResource(NativePlayback.qualityLabel(entry.quality.ifBlank { "standard" }, "netease"))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { playFrom(entry) }
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Artwork(entry.artwork, Modifier.size(48.dp))
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            entry.title.ifBlank { stringResource(R.string.native_unknown_song) },
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            listOf(entry.artists, qualityText, readableBytes(entry.sizeBytes))
                                .filter(String::isNotBlank)
                                .joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    NativeIconButton(
                        onClick = {
                            store.delete(entry.songId)
                            model.notify(R.string.native_download_deleted)
                        },
                        size = NativeIconButtonSize.Small,
                    ) {
                        Icon(NativeIcons.Trash2, stringResource(R.string.native_download_delete))
                    }
                }
            }
        }
    }
    if (confirmClear) {
        Confirm(stringResource(R.string.native_downloads_confirm_clear), { confirmClear = false }) {
            store.clearAll()
            model.notify(R.string.native_download_deleted)
        }
    }
}
