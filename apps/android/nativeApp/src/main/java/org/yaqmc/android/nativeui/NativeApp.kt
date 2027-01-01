@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.yaqmc.android.nativeui

import android.app.Activity
import android.util.Base64
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.view.WindowCompat
import coil3.Image as CoilImage
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.compose.asPainter
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.transformations
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.yaqmc.android.AndroidStartupDiagnostics
import org.yaqmc.android.R
import org.yaqmc.android.rear.RearDisplayController

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NativeApp(model: NativeViewModel, login: (String) -> Unit, share: (Track, SongShareKind) -> Unit, reportDrawn: () -> Unit,
    startupDiagnostics: AndroidStartupDiagnostics? = null,
) {
    val preferences by model.preferences.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val localized = remember(context, configuration, preferences.language) { context.withNativeLanguage(preferences) }
    val density = LocalDensity.current
    // A configuration Context no longer points back to the Activity. Retain its picker registry.
    val activityResults = checkNotNull(LocalActivityResultRegistryOwner.current)
    CompositionLocalProvider(LocalNativeContext provides localized, LocalContext provides localized, LocalConfiguration provides localized.resources.configuration,
        LocalActivityResultRegistryOwner provides activityResults,
        LocalDensity provides Density(density.density, density.fontScale * preferences.appearance.fontScale / 100f)) {
        NativeShell(model, login, share, reportDrawn, startupDiagnostics)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalSharedTransitionApi::class)
@Composable
private fun NativeShell(model: NativeViewModel, login: (String) -> Unit, share: (Track, SongShareKind) -> Unit, reportDrawn: () -> Unit,
    startupDiagnostics: AndroidStartupDiagnostics?,
) {
    val context = LocalContext.current
    LaunchedEffect(context) { RearDisplayController.refreshStatus(context) }
    val preferences by model.preferences.collectAsStateWithLifecycle()
    val route by model.route.collectAsStateWithLifecycle()
    // The queue is a modal sheet over the page it was opened from.
    val queueHost = remember { mutableStateOf(NativeRoute()) }
    SideEffect { if (route.kind != "queue") queueHost.value = route }
    val pageRoute = if (route.kind == "queue") queueHost.value else route
    val selectedRoot by model.rootDestination.collectAsStateWithLifecycle()
    val message by model.message.collectAsStateWithLifecycle()
    val playlistSearch by model.playlistSearch.collectAsStateWithLifecycle()
    val accountAuthenticated by remember(model) {
        model.account.map { it.authenticated }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = model.account.value.authenticated)
    val artwork by remember(model) { model.player.map { it.current?.artwork }.distinctUntilChanged() }.collectAsStateWithLifecycle(initialValue = null)
    val playerActivelyPlaying by remember(model) {
        model.player.map { it.playing && it.phase == "playing" }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = model.player.value.playing && model.player.value.phase == "playing")
    var shareTrack by remember { mutableStateOf<Track?>(null) }
    val playerPager = rememberPagerState { 2 }
    val pageStates = rememberSaveableStateHolder()
    val savedPages = remember { linkedSetOf<String>() }
    var playerPresetLayout by rememberSaveable { mutableStateOf(false) }
    var playerOrigin by remember { mutableStateOf<NativeRoute?>(null) }
    val openShare: (Track) -> Unit = { shareTrack = it }
    val systemDark = isSystemInDarkTheme()
    val dark = preferences.isDark(systemDark)
    val view = LocalView.current
    val routeTransition = updateTransition(pageRoute, label = "listening-panels")
    // Unified adaptive refresh rate controller (60/90/120/144/145/165/240 Hz+ & LTPO):
    // boosts to the display's real max refresh rate during active lyric playback, page transitions,
    // and pager swipes/flings, then releases cleanly to system idle after a brief settle grace window.
    AdaptiveRefreshRateEffect(
        highMotionActive = {
            val onPlayer = pageRoute.kind == "player"
            val lyricsAnimating = onPlayer && playerActivelyPlaying &&
                (playerPresetLayout || playerPager.currentPage == 1 || playerPager.targetPage == 1)
            lyricsAnimating || routeTransition.isRunning || playerPager.isScrollInProgress
        },
    )
    // Pre-warm the tiny blurred player backdrop in Coil's memory cache when artwork changes so
    // tapping MiniPlayer -> NowPlaying hits RAM synchronously on frame 0 with zero decode hitch.
    LaunchedEffect(context, artwork, preferences.appearance.background) {
        val src = artwork?.takeIf(String::isNotBlank) ?: return@LaunchedEffect
        if (preferences.appearance.background in setOf("default", "artwork")) {
            val req = ImageRequest.Builder(context)
                .data(src)
                .size(128, 128)
                .memoryCacheKey("backdrop-blur:$src")
                .transformations(NativeLegacyBackdropBlur())
                .build()
            SingletonImageLoader.get(context).enqueue(req)
        }
    }
    val fromDepth = routeTransition.currentState.panelDepth
    val toDepth = pageRoute.panelDepth
    val coverSource = artwork
    val hasSharedArtwork = !artwork.isNullOrBlank() && !playerPresetLayout
    val linkedArtwork = hasSharedArtwork && isMiniPlayerTransition(routeTransition.currentState, pageRoute, playerOrigin)
    val movingCover = remember(context, coverSource, linkedArtwork) {
        coverSource?.takeIf { linkedArtwork }?.let {
            SingletonImageLoader.get(context).memoryCache?.get(MemoryCache.Key(it))?.image
        }
    }
    val shareArtworkOnRoute = hasSharedArtwork && (fromDepth == toDepth || movingCover != null)
    LaunchedEffect(routeTransition.currentState, pageRoute) {
        if (routeTransition.currentState == pageRoute && pageRoute == playerOrigin) playerOrigin = null
    }
    val sharedPlayerBackdrop = fromDepth > 0 && toDepth > 0
    val playerBackdrop = remember {
        movableContentOf<NativeAppearancePreferences, String?, Modifier> { settings, image, modifier ->
            PlayerBackdrop(settings, image, modifier)
        }
    }
    val homeArtworkViewport = remember(pageRoute, view, startupDiagnostics) {
        startupDiagnostics?.takeIf { pageRoute.kind == "home" && !it.homeArtworkDrawn }?.let { diagnostics ->
            HomeArtworkViewport(diagnostics) {
                model.route.value == pageRoute && routeTransition.currentState == pageRoute && !routeTransition.isRunning &&
                    view.isShown && view.windowVisibility == View.VISIBLE
            }
        }
    }
    val window = (view.context as? Activity)?.window
    SideEffect {
        if (window != null) WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
    val colors = remember(preferences.appearance, dark) { nativeColorScheme(preferences.appearance, dark) }
    val typography = remember(preferences.appearance.fontFamily) { nativeTypography(preferences.appearance.fontFamily) }
    val roots = nativeRootDestinations.map { it to titleFor(it).resolve() }
    val wide = LocalConfiguration.current.screenWidthDp >= 600
    BackHandler(route.kind != "library") { if (!model.back()) model.navigate(NativeRoute("library", providerId = route.providerId), root = true) }
    val activePlaylistSearchOnCurrentRoute = playlistSearch.active &&
        route.kind !in setOf("player", "queue") &&
        playlistSearch.pageKey == "${route.providerId}:${route.profileId}:${route.kind}:${route.id}"
    BackHandler(activePlaylistSearchOnCurrentRoute) { model.closePlaylistSearch() }
    MaterialExpressiveTheme(
        colorScheme = colors,
        motionScheme = MotionScheme.expressive(),
        typography = typography,
    ) {
        CompositionLocalProvider(LocalContentColor provides colors.onBackground) {
        val snack = remember { SnackbarHostState() }
        val messageText = message?.resolve()
        LaunchedEffect(messageText) { messageText?.let { snack.showSnackbar(it); model.dismissMessage() } }
        Box(Modifier.fillMaxSize()) {
        // Player and queue share a stationary artwork layer instead of blurring two covers during the transition.
        if (sharedPlayerBackdrop) playerBackdrop(preferences.appearance, artwork, Modifier.matchParentSize())
        else NativeBackdrop(preferences.appearance, artwork, Modifier.matchParentSize())
        SharedTransitionLayout(Modifier.fillMaxSize()) {
        val sharedScope = this
        routeTransition.AnimatedContent(modifier = Modifier.fillMaxSize(),
            contentKey = { it.panelDepth },
            transitionSpec = {
                val from = initialState.panelDepth
                val to = targetState.panelDepth
                (when {
                    movingCover != null && isMiniPlayerTransition(initialState, targetState, playerOrigin) -> {
                        val enter = fadeIn(tween(160, delayMillis = 70, easing = PageEnterEasing))
                        val exit = fadeOut(tween(70)) + ExitTransition.KeepUntilTransitionsFinished
                        enter togetherWith exit
                    }
                    to > from -> slideInVertically(tween(320)) { it } togetherWith
                        ExitTransition.KeepUntilTransitionsFinished
                    to < from -> EnterTransition.None togetherWith slideOutVertically(tween(240)) { it }
                    else -> EnterTransition.None togetherWith ExitTransition.None
                }).apply { targetContentZIndex = to.toFloat() }
            }) { destination ->
        val visibility = this
        val sharedArtwork: (@Composable (Track) -> Modifier)? = if (shareArtworkOnRoute) { track ->
            with(sharedScope) {
                Modifier.sharedElement(
                    sharedContentState = rememberSharedContentState("player-cover:${track.key}"),
                    animatedVisibilityScope = visibility,
                    boundsTransform = { _, _ -> tween(280) },
                )
            }
        } else null
        val playingPage = destination.kind == "player"
        val listeningPage = playingPage || destination.kind == "queue"
        val browsingPage = destination.kind !in nativeUtilityDestinations && !listeningPage
        val railVisible = wide && browsingPage
        val contentMaxWidth = nativePageContentMaxWidth(destination.kind)
        val pageKey = if (destination.kind == "search") "${destination.providerId}:${destination.profileId}:search:${destination.searchKind}" else "${destination.providerId}:${destination.profileId}:${destination.kind}:${destination.id}:${destination.tab}"
        LaunchedEffect(pageKey) {
            savedPages.remove(pageKey)
            savedPages += pageKey
            while (savedPages.size > 24) pageStates.removeState(savedPages.first().also { savedPages.remove(it) })
        }
        val surfaceTag = if (destination.kind == "player") Modifier.testTag("player-surface") else Modifier
        Box(Modifier.fillMaxSize().then(surfaceTag)) {
        if (!sharedPlayerBackdrop && listeningPage && destination.panelDepth == maxOf(fromDepth, toDepth)) {
            playerBackdrop(preferences.appearance, artwork, Modifier.matchParentSize())
        }
        val topBarState = key(pageKey) { rememberTopAppBarState() }
        val topBarScroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(topBarState)
        val destinationSearchKey = "${destination.providerId}:${destination.profileId}:${destination.kind}:${destination.id}"
        val canSearchPlaylist = isPlaylistSearchSupported(destination.kind) &&
            (destination.kind == "playlist" || accountAuthenticated)
        val playlistSearchOpen = canSearchPlaylist &&
            playlistSearch.active &&
            playlistSearch.pageKey == destinationSearchKey
        Scaffold(
            containerColor = Color.Transparent,
            snackbarHost = { SnackbarHost(snack) },
            topBar = {
                if (!playingPage) {
                    val topBarBackground = if (listeningPage) Color.Transparent else colors.background
                    val barColors = TopAppBarDefaults.topAppBarColors(containerColor = topBarBackground)
                    val navigationIcon: @Composable () -> Unit = {
                        if (playlistSearchOpen) IconButton(onClick = { model.closePlaylistSearch() }, modifier = Modifier.testTag("playlist-search-close")) {
                            Icon(NativeIcons.ArrowLeft, stringResource(R.string.native_search_in_playlist_close))
                        } else if (destination.kind !in roots.map { it.first }) IconButton(onClick = { if (!model.back()) model.navigate(NativeRoute("library", providerId = destination.providerId), true) }) {
                            Icon(NativeIcons.ArrowLeft, stringResource(R.string.native_back))
                        }
                    }
                    val barActions: @Composable RowScope.() -> Unit = {
                        if (destination.kind == "account") IconButton(onClick = { model.navigate(NativeRoute("settings", providerId = destination.providerId, profileId = destination.profileId)) }, modifier = Modifier.testTag("open-settings")) {
                            Icon(NativeIcons.Settings, stringResource(R.string.native_settings))
                        }
                        if (canSearchPlaylist && !playlistSearchOpen) IconButton(onClick = { model.openPlaylistSearch() }, modifier = Modifier.testTag("playlist-search-open")) {
                            Icon(NativeIcons.Search, stringResource(R.string.native_search_in_playlist))
                        }
                    }
                    Box(Modifier.fillMaxWidth().background(topBarBackground)
                        .padding(start = if (railVisible) NativeNavigationRailWidth else 0.dp),
                        contentAlignment = Alignment.TopCenter) {
                        Box(Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                            when {
                                destination.kind == "search" -> TopAppBar(colors = barColors, title = { SearchField(model, destination) }, navigationIcon = navigationIcon, actions = barActions)
                                playlistSearchOpen -> TopAppBar(
                                    colors = barColors,
                                    title = {
                                        PlaylistSearchField(
                                            query = playlistSearch.query,
                                            onQueryChange = model::updatePlaylistSearchQuery,
                                            pageKey = destinationSearchKey,
                                        )
                                    },
                                    navigationIcon = navigationIcon,
                                )
                                destination.kind in nativeBrowsingRoots -> TopAppBar(colors = barColors, title = { SearchEntry(model) }, navigationIcon = navigationIcon, actions = barActions)
                                else -> MediumFlexibleTopAppBar(
                                    title = { PageTitle(model, destination) },
                                    navigationIcon = navigationIcon,
                                    actions = barActions,
                                    colors = barColors,
                                    scrollBehavior = topBarScroll,
                                )
                            }
                        }
                    }
                }
            },
            bottomBar = {
                if (browsingPage) {
                    Column {
                        val playerBarContentModifier = Modifier
                            .padding(start = if (railVisible) NativeNavigationRailWidth else 0.dp)
                            .widthIn(max = contentMaxWidth)
                            .fillMaxWidth()
                        MiniPlayer(model, openShare, openPlayer = {
                            playerOrigin = destination
                            model.openPlayer()
                        }, sharedArtwork = sharedArtwork, movingCover = movingCover,
                            contentModifier = playerBarContentModifier)
                        if (!wide) ShortNavigationBar(containerColor = colors.surface) { roots.forEach { (kind, label) ->
                            ShortNavigationBarItem(selected = selectedRoot == kind, onClick = { model.selectRoot(kind) },
                                icon = { NavIcon(kind, label, selectedRoot == kind) }, label = { Text(label) }, modifier = Modifier.testTag("nav-$kind"))
                        } }
                    }
                }
            },
        ) { padding ->
            Row(Modifier.fillMaxSize().padding(padding).then(if (!playingPage && !playlistSearchOpen && destination.kind != "search" && destination.kind !in nativeBrowsingRoots) Modifier.nestedScroll(topBarScroll.nestedScrollConnection) else Modifier)) {
                if (railVisible) NavigationRail(Modifier.fillMaxHeight(), containerColor = colors.surface) { roots.forEach { (kind, label) ->
                    NavigationRailItem(selected = selectedRoot == kind, onClick = { model.selectRoot(kind) },
                        icon = { NavIcon(kind, label, selectedRoot == kind) }, label = { Text(label) }, modifier = Modifier.weight(1f, fill = false).testTag("nav-$kind"))
                } }
                val entrance = if (listeningPage) Modifier else Modifier.clipToBounds().then(pageEntrance(destination))
                Box(Modifier.weight(1f).fillMaxHeight().then(entrance), contentAlignment = Alignment.TopCenter) {
                    val pageModifier = if (listeningPage) Modifier.fillMaxSize()
                        else Modifier.widthIn(max = contentMaxWidth).fillMaxWidth().fillMaxHeight()
                    Box(pageModifier) {
                        pageStates.SaveableStateProvider(pageKey) {
                            when (destination.kind) {
                                "library" -> Library(model)
                                "account" -> Account(model, login)
                                "settings" -> Settings(model)
                                "comments" -> NativeComments(model, destination)
                                "storage-settings" -> StorageSettings(model)
                                "statistics" -> NativeStatistics(model)
                                "downloads" -> NativeDownloads(model)
                                "diagnostics" -> NativeDiagnostics(model)
                                "issue-report" -> NativeIssueReport(model)
                                "about" -> NativeAbout(model)
                                "lyric-settings" -> NativeLyricSettings(preferences.lyrics, model::setLyrics) { model.navigate(NativeRoute("lyric-presets")) }
                                "lyric-presets" -> NativeLyricPresets(preferences.lyricPresets, model::setLyricPresets)
                                "desktop-lyrics-settings" -> NativeDesktopLyricsSettings(model)
                                "rear-display-settings" -> NativeRearSettings(model)
                                "appearance-settings" -> NativeAppearanceSettings(preferences.appearance, dark, model::setAppearance,
                                    { model.setAppearance(NativeAppearancePreferences()); model.setTheme("system") }, model::notify,
                                    preferences.theme, model::setTheme)
                                "player" -> NowPlaying(
                                    model = model,
                                    share = openShare,
                                    pager = playerPager,
                                    presetLayout = playerPresetLayout,
                                    selectPresetLayout = { playerPresetLayout = it },
                                    sharedArtwork = sharedArtwork,
                                    movingCover = movingCover,
                                    transitionRunning = routeTransition.isRunning,
                                )
                                "mv" -> MvPage(model)
                                else -> Catalog(model, destination, openShare, reportDrawn,
                                    homeArtworkViewport = homeArtworkViewport?.takeIf { destination == pageRoute })
                            }
                        }
                    }
                }
            }
        }
        }
        }
        }
        }
        if (route.kind == "queue") QueueSheet(model, openShare, onDismiss = { if (!model.back()) model.navigate(NativeRoute("library", providerId = route.providerId), true) })
        AddToPlaylistDialog(model)
        shareTrack?.let { SongShareDialog(it, { shareTrack = null }, share) }
        }
    }
}

// The upstream YAQMC page and narrow-screen queue use this entrance curve.
private val PageEnterEasing = CubicBezierEasing(0.22f, 0.75f, 0.24f, 1f)

private val NativeRoute.panelDepth: Int
    get() = if (kind == "player") 1 else 0

private fun isMiniPlayerTransition(from: NativeRoute, to: NativeRoute, origin: NativeRoute?): Boolean =
    origin != null && (from == origin && to.kind == "player" || from.kind == "player" && to == origin)

@Composable
internal fun playerCoverImage(source: String): ImageRequest? {
    if (source.isBlank()) return null
    val context = LocalContext.current
    return remember(context, source) {
        ImageRequest.Builder(context).data(source)
            .memoryCacheKey(source)
            .placeholderMemoryCacheKey(source)
            .build()
    }
}

@Composable
private fun pageEntrance(route: NativeRoute): Modifier {
    // Search queries, provider tabs and data refreshes are updates within the same page.
    val page = listOf(route.kind, route.id, route.providerId, route.profileId)
    var shownPage by remember { mutableStateOf(page) }
    val progress = remember { Animatable(1f) }
    val durationScale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    LaunchedEffect(page) {
        if (shownPage != page) {
            val animate = durationScale?.scaleFactor != 0f
            progress.snapTo(if (animate) 0f else 1f)
            shownPage = page
            if (animate) progress.animateTo(1f, tween(180, easing = PageEnterEasing))
        }
    }
    // Read animation state in the layer to keep the current page's layout and scroll state intact.
    return Modifier.graphicsLayer {
        val fraction = when {
            durationScale?.scaleFactor == 0f -> 1f
            shownPage == page -> progress.value
            else -> 0f
        }
        alpha = 0.72f + 0.28f * fraction
        translationY = 4.dp.toPx() * (1f - fraction)
    }
}

@Composable
private fun PageTitle(model: NativeViewModel, route: NativeRoute) {
    val page by model.page.collectAsStateWithLifecycle()
    val queueCount by remember(model) { model.player.map { it.queue.size }.distinctUntilChanged() }.collectAsStateWithLifecycle(initialValue = 0)
    val title = when {
        route.kind == "queue" -> stringResource(R.string.native_queue_count, queueCount)
        route.kind !in nativeRootDestinations && route.kind !in nativeUtilityDestinations && page.loaded -> page.page.title.resolve()
        else -> titleFor(route.kind).resolve()
    }
    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("page-title"))
}

@Composable
private fun SearchEntry(model: NativeViewModel) {
    Row(
        Modifier.fillMaxWidth().padding(end = 8.dp)
            .clip(MaterialTheme.shapes.extraLarge)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable { model.search("") }
            .testTag("search-entry")
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(NativeIcons.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(12.dp))
        Text(stringResource(R.string.native_search_music), style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun NavIcon(kind: String, label: String, selected: Boolean) = Icon(when (kind) {
    "home" -> if (selected) NativeIcons.HouseFilled else NativeIcons.House
    "search" -> if (selected) NativeIcons.SearchFilled else NativeIcons.Search
    "library" -> if (selected) NativeIcons.HeartFilled else NativeIcons.Heart
    "account" -> if (selected) NativeIcons.UserFilled else NativeIcons.User
    else -> if (selected) NativeIcons.StarFilled else NativeIcons.Star
}, label)

@Composable
internal fun Artwork(source: Any?, modifier: Modifier = Modifier, homeArtworkViewport: HomeArtworkViewport? = null, movingCover: CoilImage? = null) {
    Box(modifier.clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        Icon(NativeIcons.Music, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
        val timing = if (homeArtworkViewport != null && source != null) remember(homeArtworkViewport, source) {
            homeArtworkViewport.takeUnless { it.complete }?.let(::HomeArtworkDraw)
        } else null
        if (movingCover != null) {
            val context = LocalContext.current
            val painter = remember(context, movingCover) { movingCover.asPainter(context) }
            Image(painter, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        } else if (timing == null) {
            AsyncImage(model = source, contentDescription = null, modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        } else key(timing) {
            // Coil's load callbacks and Compose's actual draw share this one image node.
            AsyncImage(model = source, contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize().onGloballyPositioned(timing::positioned)
                    .drawWithContent { drawContent(); timing.drawn() },
                onLoading = { timing.loading() }, onSuccess = { timing.success(it.result.dataSource) }, onError = { timing.failed() })
        }
    }
}

@Composable
internal fun OriginalVersionBadge(modifier: Modifier = Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.extraSmall,
        color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.14f), contentColor = MaterialTheme.colorScheme.tertiary) {
        Text(stringResource(R.string.native_track_original), Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
            style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
internal fun TrackRow(track: Track, model: NativeViewModel, share: (Track) -> Unit, homeArtworkViewport: HomeArtworkViewport? = null, enabled: Boolean = true, play: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable(enabled = enabled, onClick = play).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Artwork(track.artworkImage, Modifier.size(48.dp), homeArtworkViewport)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(track.title.ifBlank { stringResource(R.string.native_unknown_song) }, Modifier.weight(1f, fill = false),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (track.isOriginal) OriginalVersionBadge()
            }
            Text(track.subtitleLine,
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (track.subtitle.isNotBlank()) Text(track.subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(track.durationLabel, style = MaterialTheme.typography.labelSmall)
        if (enabled) TrackMenu(track, model, share)
    }
}

@Composable
private fun Account(model: NativeViewModel, login: (String) -> Unit) {
    val account by model.account.collectAsStateWithLifecycle()
    val busy by model.accountBusy.collectAsStateWithLifecycle()
    val phoneLogin by model.phoneLogin.collectAsStateWithLifecycle()
    val kugouSignIn by model.kugouSignIn.collectAsStateWithLifecycle()
    val route by model.route.collectAsStateWithLifecycle()
    val supportsAccount = route.providerId in nativeSupportedProviders
    LaunchedEffect(route.providerId, route.profileId) {
        model.refreshAccount()
        if (route.providerId == "kugou") model.refreshKugouSignInStatus()
    }
    var confirmSignOut by remember { mutableStateOf(false) }
    var profileMenu by remember { mutableStateOf(false) }
    var cookieDialog by remember { mutableStateOf(false) }
    var cookieDraft by remember { mutableStateOf("") }
    var kugouPhoneDialog by remember { mutableStateOf(false) }
    var kugouMobileDraft by remember { mutableStateOf("") }
    var kugouCodeDraft by remember { mutableStateOf("") }
    var kugouPhoneBusy by remember { mutableStateOf(false) }
    var kugouPhoneStatus by remember { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize().testTag("account-list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            ProviderSwitcher(route.providerId, model::selectProvider)
        }
        item {
            Box {
                Surface(onClick = { profileMenu = true }, modifier = Modifier.fillMaxWidth().testTag("account-profile"),
                    shape = MaterialTheme.shapes.largeIncreased,
                    color = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer) {
                    Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (account.avatar.isBlank()) Icon(NativeIcons.CircleUserRound, null, Modifier.size(64.dp))
                        else AsyncImage(account.avatar, null, Modifier.size(64.dp).clip(MaterialShapes.Circle.toShape()), contentScale = ContentScale.Crop)
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            Text(account.nickname.ifBlank { stringResource(R.string.native_guest) }, style = MaterialTheme.typography.titleLarge)
                            Text(accountLabel(account.state, account.upstreamCode), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                val profileActions = mutableListOf<Triple<String, ImageVector?, () -> Unit>>()
                profileActions += Triple(stringResource(R.string.native_refresh_account), NativeIcons.RefreshCw) { model.refreshAccountSession() }
                if (account.loginPending) profileActions += Triple(stringResource(R.string.native_cancel_login), NativeIcons.X) { model.cancelLogin() }
                if (account.authenticated) profileActions += Triple(stringResource(R.string.native_sign_out), NativeIcons.LogOut) { confirmSignOut = true }
                NativeMenuPopup(profileMenu, { profileMenu = false }) {
                    NativeMenuGroup(0, 1) {
                        profileActions.forEachIndexed { index, (label, icon, action) ->
                            NativeMenuItem(label, { profileMenu = false; action() }, index, profileActions.size,
                                leadingIcon = icon?.let { vector -> { Icon(vector, null, Modifier.size(MenuDefaults.LeadingIconSize)) } })
                        }
                    }
                }
            }
        }
        if (account.state != "authenticated") item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (route.providerId == "qqmusic") {
                    NativeButton(enabled = !busy && !account.loginPending, onClick = { login("qq") }) { Text(stringResource(R.string.native_qq_login)) }
                    NativeOutlinedButton(enabled = !busy && !account.loginPending, onClick = { login("qqmusic") }) { Text(stringResource(R.string.native_qqmusic_login)) }
                    NativeOutlinedButton(enabled = !busy && !account.loginPending, onClick = { login("wechat") }) { Text(stringResource(R.string.native_wechat_login)) }
                    NativeOutlinedButton(enabled = !busy && !account.loginPending, onClick = { model.openPhoneLogin() }) { Text(stringResource(R.string.native_phone_login)) }
                } else if (route.providerId == "netease") {
                    NativeButton(enabled = !busy && !account.loginPending, onClick = { model.startNeteaseQrLogin() },
                        modifier = Modifier.testTag("netease-qr-login")) { Text(stringResource(R.string.native_netease_qr_login)) }
                    NativeOutlinedButton(enabled = !busy && !account.loginPending, onClick = { cookieDraft = ""; cookieDialog = true },
                        modifier = Modifier.testTag("netease-cookie-login")) { Text(stringResource(R.string.native_netease_cookie_login)) }
                } else if (route.providerId == "kugou") {
                    NativeButton(enabled = !busy && !account.loginPending, onClick = { model.startKugouQrLogin() },
                        modifier = Modifier.testTag("kugou-qr-login")) { Text(stringResource(R.string.native_kugou_qr_login)) }
                    NativeOutlinedButton(enabled = !busy && !account.loginPending, onClick = {
                        kugouMobileDraft = ""; kugouCodeDraft = ""; kugouPhoneStatus = ""; kugouPhoneDialog = true
                    }, modifier = Modifier.testTag("kugou-phone-login")) { Text(stringResource(R.string.native_phone_login)) }
                    NativeOutlinedButton(enabled = !busy && !account.loginPending, onClick = { cookieDraft = ""; cookieDialog = true },
                        modifier = Modifier.testTag("kugou-cookie-login")) { Text(stringResource(R.string.native_kugou_cookie_login)) }
                }
            }
        }
        if (route.providerId == "kugou" && account.authenticated) item {
            NativeSettingsGroup(stringResource(R.string.native_kugou_vip_checkin_title)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp).testTag("kugou-vip-checkin-card"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(NativeIcons.StarFilled, null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            stringResource(
                                if (kugouSignIn.signedToday) R.string.native_kugou_vip_signed_today
                                else R.string.native_kugou_vip_unsigned_today
                            ),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        val detail = buildString {
                            if (kugouSignIn.lastMessage.isNotBlank()) append(kugouSignIn.lastMessage)
                            else append(stringResource(R.string.native_kugou_vip_checkin_summary))
                            kugouSignIn.monthSignedCount?.let { count ->
                                append(" · ")
                                append(stringResource(R.string.native_kugou_vip_month_count, count))
                            }
                        }
                        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    NativeButton(
                        enabled = !kugouSignIn.busy,
                        onClick = { model.claimKugouDailyVip() },
                        modifier = Modifier.testTag("kugou-vip-checkin-button"),
                    ) {
                        Text(stringResource(
                            if (kugouSignIn.busy) R.string.native_kugou_vip_checkin_busy
                            else if (kugouSignIn.signedToday) R.string.native_kugou_vip_checkin_retry
                            else R.string.native_kugou_vip_checkin_action
                        ))
                    }
                }
                if (kugouSignIn.busy) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        if (account.identity.isNotBlank() || account.entitlement != null) item { AccountMembership(account) }
        if (supportsAccount) item {
            NativeSettingsGroup {
                NativeSettingRow(stringResource(R.string.native_recent), tag = "account-recent") { model.openLibrary("recent") }
                NativeSettingsDivider()
                NativeSettingRow(stringResource(R.string.native_statistics), tag = "account-statistics") { model.navigate(NativeRoute("statistics", providerId = route.providerId, profileId = route.profileId)) }
            }
        }
        if (busy) item { LinearWavyProgressIndicator(Modifier.fillMaxWidth()) }
        if (account.qr.isNotBlank()) item {
            val qr = remember(account.qr) { runCatching { Base64.decode(account.qr.substringAfter(','), Base64.DEFAULT) }.getOrNull() }
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.largeIncreased,
                color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    AsyncImage(qr, stringResource(R.string.native_login_qr),
                        Modifier.size(220.dp).clip(MaterialTheme.shapes.large).background(Color.White).padding(8.dp))
                    Text(stringResource(when (route.providerId) {
                        "netease" -> R.string.native_netease_scan_hint
                        "kugou" -> R.string.native_kugou_scan_hint
                        else -> R.string.native_scan_hint
                    }), style = MaterialTheme.typography.bodyMedium)
                    account.expiresAt?.let {
                        val locale = LocalConfiguration.current.locales[0]
                        val expiry = remember(it, locale) {
                            java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT, locale).format(java.util.Date(it))
                        }
                        Text(stringResource(R.string.native_qr_expires, expiry),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (route.providerId == "qqmusic") {
                            NativeTextButton(enabled = !busy, onClick = { login("qqmusic") }) { Text(stringResource(R.string.native_open_official)) }
                        }
                        NativeTextButton(enabled = !busy, onClick = { model.refreshQr() }) { Text(stringResource(R.string.native_refresh_qr)) }
                    }
                }
            }
        }
    }
    if (confirmSignOut) Confirm(stringResource(R.string.native_confirm_sign_out), { confirmSignOut = false }) { model.signOut() }
    if (phoneLogin.open) PhoneLoginDialog(model, phoneLogin)
    if (cookieDialog) NativeAlertDialog(
        onDismissRequest = { cookieDialog = false },
        title = { Text(stringResource(if (route.providerId == "kugou") R.string.native_kugou_cookie_title else R.string.native_netease_cookie_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (route.providerId == "kugou") R.string.native_kugou_cookie_hint else R.string.native_netease_cookie_hint),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = cookieDraft,
                    onValueChange = { cookieDraft = it },
                    modifier = Modifier.fillMaxWidth().testTag(if (route.providerId == "kugou") "kugou-cookie-input" else "netease-cookie-input"),
                    placeholder = { Text(if (route.providerId == "kugou") "token=...; userid=..." else "MUSIC_U=...") },
                    minLines = 3,
                    maxLines = 6,
                )
            }
        },
        confirmButton = {
            val validCookie = if (route.providerId == "kugou") {
                (cookieDraft.contains("token=") && cookieDraft.contains("userid=")) || cookieDraft.contains("KuGoo=")
            } else {
                cookieDraft.contains("MUSIC_U=") || cookieDraft.contains("__csrf=")
            }
            NativeTextButton(
                enabled = validCookie,
                onClick = {
                    val value = cookieDraft
                    cookieDialog = false
                    if (route.providerId == "kugou") model.importKugouCookie(value) else model.importNeteaseCookie(value)
                },
            ) { Text(stringResource(R.string.native_confirm)) }
        },
        dismissButton = {
            NativeTextButton(onClick = { cookieDialog = false }) { Text(stringResource(R.string.native_cancel)) }
        },
    )
    if (kugouPhoneDialog) NativeAlertDialog(
        onDismissRequest = { if (!kugouPhoneBusy) kugouPhoneDialog = false },
        title = { Text(stringResource(R.string.native_kugou_phone_login_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = kugouMobileDraft,
                    onValueChange = { kugouMobileDraft = it.filter { c -> c in '0'..'9' }.take(15) },
                    label = { Text(stringResource(R.string.native_phone_number)) },
                    singleLine = true,
                    enabled = !kugouPhoneBusy,
                    modifier = Modifier.fillMaxWidth().testTag("kugou-phone-input"),
                )
                OutlinedTextField(
                    value = kugouCodeDraft,
                    onValueChange = { kugouCodeDraft = it.filter { c -> c in '0'..'9' }.take(8) },
                    label = { Text(stringResource(R.string.native_phone_verification_code)) },
                    singleLine = true,
                    enabled = !kugouPhoneBusy,
                    modifier = Modifier.fillMaxWidth().testTag("kugou-code-input"),
                )
                NativeOutlinedButton(
                    enabled = !kugouPhoneBusy && kugouMobileDraft.length >= 5,
                    onClick = {
                        kugouPhoneBusy = true
                        kugouPhoneStatus = ""
                        model.sendKugouSmsCode(kugouMobileDraft) { _, msg ->
                            kugouPhoneBusy = false
                            kugouPhoneStatus = msg
                        }
                    },
                    modifier = Modifier.testTag("kugou-send-code"),
                ) { Text(stringResource(R.string.native_phone_send_code)) }
                if (kugouPhoneStatus.isNotBlank()) {
                    Text(kugouPhoneStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (kugouPhoneBusy) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            NativeTextButton(
                enabled = !kugouPhoneBusy && kugouMobileDraft.length >= 5 && kugouCodeDraft.length >= 4,
                onClick = {
                    kugouPhoneBusy = true
                    kugouPhoneStatus = ""
                    model.loginKugouByPhone(kugouMobileDraft, kugouCodeDraft) { ok, msg ->
                        kugouPhoneBusy = false
                        kugouPhoneStatus = msg
                        if (ok) kugouPhoneDialog = false
                    }
                },
                modifier = Modifier.testTag("kugou-phone-submit"),
            ) { Text(stringResource(R.string.native_phone_submit)) }
        },
        dismissButton = {
            NativeTextButton(enabled = !kugouPhoneBusy, onClick = { kugouPhoneDialog = false }) { Text(stringResource(R.string.native_cancel)) }
        },
    )
}

@Composable
internal fun ProviderSwitcher(selectedProvider: String, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NativeToggleButton(
            checked = selectedProvider == "qqmusic",
            onCheckedChange = { if (it) onSelect("qqmusic") },
            modifier = Modifier.testTag("provider-qqmusic"),
        ) { Text(stringResource(R.string.native_provider_qqmusic)) }
        NativeToggleButton(
            checked = selectedProvider == "netease",
            onCheckedChange = { if (it) onSelect("netease") },
            modifier = Modifier.testTag("provider-netease"),
        ) { Text(stringResource(R.string.native_provider_netease)) }
        NativeToggleButton(
            checked = selectedProvider == "kugou",
            onCheckedChange = { if (it) onSelect("kugou") },
            modifier = Modifier.testTag("provider-kugou"),
        ) { Text(stringResource(R.string.native_provider_kugou)) }
    }
}

@Composable
internal fun Confirm(title: String, close: () -> Unit, confirm: () -> Unit) {
    NativeAlertDialog(onDismissRequest = close, title = { Text(title) }, confirmButton = { NativeTextButton(onClick = { close(); confirm() }) { Text(stringResource(R.string.native_confirm)) } }, dismissButton = { NativeTextButton(onClick = close) { Text(stringResource(R.string.native_cancel)) } })
}

@Composable
internal fun accountLabel(state: String, upstreamCode: Int? = null) = when (state) {
    "authenticated" -> stringResource(R.string.native_authenticated); "restoring-session" -> stringResource(R.string.native_restoring); "starting-login" -> stringResource(R.string.native_starting_login)
    "waiting-for-scan" -> stringResource(R.string.native_waiting_scan); "waiting-for-confirmation" -> stringResource(R.string.native_waiting_confirmation); "guest" -> stringResource(R.string.native_guest_mode)
    "session-expired", "reauthentication-required" -> stringResource(R.string.native_session_expired)
    "expired" -> stringResource(R.string.native_login_expired); "cancelled" -> stringResource(R.string.native_login_cancelled)
    "rejected" -> stringResource(R.string.native_login_rejected); "protocol-error" -> stringResource(if (upstreamCode == 20279) R.string.native_login_device_limit else R.string.native_login_protocol)
    "network-error" -> stringResource(R.string.native_login_network); "secure-store-unavailable" -> stringResource(R.string.native_secure_store); else -> stringResource(R.string.native_sign_in_again)
}
