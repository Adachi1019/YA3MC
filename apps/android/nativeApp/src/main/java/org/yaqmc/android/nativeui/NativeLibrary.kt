package org.yaqmc.android.nativeui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.yaqmc.android.R

@Composable
internal fun Library(model: NativeViewModel) {
    val account by model.account.collectAsStateWithLifecycle()
    val route by model.route.collectAsStateWithLifecycle()
    val supportsAccount = route.providerId in nativeSupportedProviders
    LazyColumn(Modifier.fillMaxSize().testTag("library-list"), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { ProviderSwitcher(route.providerId, model::selectProvider) }
        if (supportsAccount && !account.authenticated) item { AccountLibraryNotice(account, model) }
        if (supportsAccount) item {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                LibraryCollection(stringResource(R.string.native_favorites), Modifier.weight(1f).fillMaxHeight(), featured = true,
                    open = { model.openLibrary("favorites") }) { Icon(NativeIcons.HeartFilled, null, Modifier.size(30.dp)) }
                LibraryCollection(stringResource(R.string.native_my_playlists), Modifier.weight(1f).fillMaxHeight(), featured = false,
                    open = { model.openLibrary("account-playlists") }) { Icon(NativeIcons.ListMusic, null, Modifier.size(30.dp)) }
            }
        }
        if (supportsAccount) item {
            NativeSettingsGroup {
                NativeSettingRow(stringResource(R.string.native_recent), tag = "library-recent") { model.openLibrary("recent") }
                if (route.providerId == "netease") {
                    NativeSettingsDivider()
                    NativeSettingRow(stringResource(R.string.native_downloads), tag = "library-downloads") {
                        model.navigate(NativeRoute("downloads", providerId = "netease", profileId = route.profileId))
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryCollection(title: String, modifier: Modifier, featured: Boolean, open: () -> Unit, icon: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = open, modifier = modifier.heightIn(min = 148.dp), shape = MaterialTheme.shapes.largeIncreased,
        color = if (featured) colors.primaryContainer else colors.secondaryContainer,
        contentColor = if (featured) colors.onPrimaryContainer else colors.onSecondaryContainer) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.SpaceBetween) {
            icon()
            Spacer(Modifier.height(24.dp))
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }
    }
}
