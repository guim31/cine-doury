package fr.guim.cinedoury.tv

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.tv.material3.Text
import coil3.SingletonImageLoader
import fr.guim.cinedoury.core.data.Profile
import fr.guim.cinedoury.core.data.SessionManager
import fr.guim.cinedoury.core.data.StartupTarget
import fr.guim.cinedoury.core.data.quick.QuickActions
import fr.guim.cinedoury.core.designsystem.component.LocalSharedElements
import fr.guim.cinedoury.core.designsystem.component.LocalUserGestures
import fr.guim.cinedoury.core.designsystem.component.SharedElements
import fr.guim.cinedoury.core.designsystem.component.UserGestures
import fr.guim.cinedoury.core.designsystem.component.Wordmark
import fr.guim.cinedoury.core.designsystem.theme.CineMotion
import fr.guim.cinedoury.core.designsystem.theme.CineSpacing
import fr.guim.cinedoury.core.designsystem.theme.CineTheme
import fr.guim.cinedoury.core.designsystem.theme.ThemeVariant
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.LibraryId
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.PlaybackRequest
import fr.guim.cinedoury.core.model.RemoteTrailer
import fr.guim.cinedoury.core.source.GestureLog
import fr.guim.cinedoury.core.ui.LocalQuickActions
import fr.guim.cinedoury.core.ui.RailTarget
import fr.guim.cinedoury.core.ui.avatarSource
import fr.guim.cinedoury.feature.auth.AddressMode
import fr.guim.cinedoury.feature.auth.AddressRoute
import fr.guim.cinedoury.feature.auth.PasswordRoute
import fr.guim.cinedoury.feature.auth.PinPurpose
import fr.guim.cinedoury.feature.auth.PinRoute
import fr.guim.cinedoury.feature.auth.ProfilesRoute
import fr.guim.cinedoury.feature.auth.QuickConnectRoute
import fr.guim.cinedoury.feature.auth.ServerSearchRoute
import fr.guim.cinedoury.feature.auth.UnreachableScreen
import fr.guim.cinedoury.feature.auth.WelcomeScreen
import fr.guim.cinedoury.feature.details.DetailsNavigation
import fr.guim.cinedoury.feature.details.DetailsRoute
import fr.guim.cinedoury.feature.home.HomeNavigation
import fr.guim.cinedoury.feature.home.HomeRoute
import fr.guim.cinedoury.feature.home.HomeSettingsRoute
import fr.guim.cinedoury.feature.library.LibraryNavigation
import fr.guim.cinedoury.feature.library.LibraryRoute
import fr.guim.cinedoury.feature.manage.DeletionPin
import fr.guim.cinedoury.feature.manage.IdentifyRoute
import fr.guim.cinedoury.feature.manage.ImagesRoute
import fr.guim.cinedoury.feature.manage.LocalDeletionPin
import fr.guim.cinedoury.feature.manage.ProblemsRoute
import fr.guim.cinedoury.feature.player.DeviceProfileRoute
import fr.guim.cinedoury.feature.player.PlayerRoute
import fr.guim.cinedoury.feature.search.SearchNavigation
import fr.guim.cinedoury.feature.search.SearchRoute
import fr.guim.cinedoury.feature.search.SeerrSettingsRoute
import fr.guim.cinedoury.feature.settings.DeviceNameRoute
import fr.guim.cinedoury.feature.settings.DiagnosticRoute
import fr.guim.cinedoury.feature.settings.LogsScreen
import fr.guim.cinedoury.feature.settings.SettingsNavigation
import fr.guim.cinedoury.feature.settings.SettingsPageRoute
import fr.guim.cinedoury.feature.settings.SettingsRoute
import fr.guim.cinedoury.feature.settings.SettingsSection
import fr.guim.cinedoury.feature.update.UpdateRepository
import fr.guim.cinedoury.feature.update.UpdateRoute
import fr.guim.cinedoury.tv.catalog.CatalogScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.koin.core.context.GlobalContext
import android.view.KeyEvent as NativeKeyEvent
import fr.guim.cinedoury.core.ui.R as UiR

/**
 * The app: one screen at a time from the [navigator]'s back stack, each with its own view models
 * and saved state. « Retour » goes back one screen.
 */
@Composable
fun CineApp(
    variant: ThemeVariant,
    onToggleVariant: () -> Unit,
    showCatalog: Boolean,
    navigator: Navigator = remember { Navigator(Route.Startup) },
    sessions: SessionManager = koinInject(),
) {
    val voiceRequests = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
    // Each key, for the rail to tell a gesture from a focus given back (1.0.0, I and J).
    val gestures = remember { UserGestures() }
    val onSearchKey: (SearchKey) -> Unit = { key ->
        val route = navigator.current.route
        val allowed =
            searchable(route) || route is Route.Search || route is Route.Details || route is Route.Library
        when {
            !allowed -> Unit
            route is Route.Search && key == SearchKey.Voice -> voiceRequests.tryEmit(Unit)
            else -> navigator.openSearch(voice = key == SearchKey.Voice)
        }
    }
    // The update, proposed once the home is shown, at most once a day (SPEC.md § 4.18).
    val onHome = navigator.current.route == Route.Home
    LaunchedEffect(onHome) {
        if (!onHome) return@LaunchedEffect
        val updates = GlobalContext.getOrNull()?.getOrNull<UpdateRepository>() ?: return@LaunchedEffect
        if (updates.checkAtStart() && navigator.current.route == Route.Home) navigator.push(Route.Update)
    }
    val quickActions = remember { GlobalContext.getOrNull()?.getOrNull<QuickActions>() }
    // The PIN of the open profile, typed again before files are deleted (S4).
    val deletionPin = remember { GlobalContext.getOrNull()?.getOrNull<DeletionPin>() }
    val saveable = rememberSaveableStateHolder()
    navigator.onRemoved = { saveable.removeState(it.id) }
    // The activity goes (or is made again: the navigator with it): the view models of its screens too (Y).
    DisposableEffect(navigator) { onDispose { navigator.clear() } }
    val reduced = CineTheme.reducedMotion
    BackHandler(enabled = navigator.canGoBack) { navigator.pop() }
    // Opening a details screen is the one animated change of screen (`UI.md` § 7): the poster flies to
    // its place in 250 ms while the screens cross-fade. The new screen takes the focus at once, so the
    // animation never holds the remote back; every other change is instant.
    // The « Recherche » keys of the remote, from any screen (`SPEC.md` § 4.12): no screen uses them.
    SharedTransitionLayout(
        Modifier.onPreviewKeyEvent { event ->
            gestures.mark()
            // Each key of the remote, for `ci/couch-gestures.sh` (silent in normal use, `GestureLog`).
            if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) {
                GestureLog.mark("key ${NativeKeyEvent.keyCodeToString(event.nativeKeyEvent.keyCode)}")
            }
            val key = searchKey(event.nativeKeyEvent.keyCode) ?: return@onPreviewKeyEvent false
            if (event.type == KeyEventType.KeyUp) onSearchKey(key)
            true
        },
    ) {
        AnimatedContent(
            targetState = navigator.current,
            transitionSpec = {
                if (targetState.route is Route.Details && targetState.id > initialState.id && !reduced) {
                    fadeIn(CineMotion.fade(CineMotion.DETAIL_OPEN_MILLIS)) togetherWith
                        fadeOut(CineMotion.fade(CineMotion.DETAIL_OPEN_MILLIS))
                } else {
                    EnterTransition.None togetherWith ExitTransition.None
                }
            },
            contentKey = { it.id },
            label = "screens",
        ) { entry ->
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides entry,
                LocalUserGestures provides gestures,
                // « Vu » and favourites from the menu of a card (essai réel 5).
                LocalQuickActions provides quickActions,
                LocalDeletionPin provides deletionPin,
                // Kept for the screen: it remembers which of its cards had the focus last.
                LocalSharedElements provides
                    remember { SharedElements(this@SharedTransitionLayout, this@AnimatedContent) },
            ) {
                saveable.SaveableStateProvider(entry.id) {
                    Screen(entry.route, navigator, sessions, variant, onToggleVariant, showCatalog, voiceRequests)
                }
                // Its view models stay until it has left the composition (Y).
                DisposableEffect(entry) {
                    entry.shown()
                    onDispose { entry.hidden() }
                }
                // Its first frame is drawn: the end of its opening (`OpeningTrace`).
                LaunchedEffect(entry.id) {
                    withFrameNanos { }
                    OpeningTrace.end(entry)
                    GestureLog.mark("screen ${entry.route.name}")
                }
            }
        }
    }
}

@Composable
private fun Screen(
    route: Route,
    navigator: Navigator,
    sessions: SessionManager,
    variant: ThemeVariant,
    onToggleVariant: () -> Unit,
    showCatalog: Boolean,
    voiceRequests: Flow<Unit>,
) {
    when (route) {
        Route.Startup -> {
            StartupScreen(sessions) { target ->
                if (target is StartupTarget.Pin) {
                    // « Retour » on the PIN of the last profile leads to the other profiles.
                    navigator.replaceAll(Route.Profiles)
                    navigator.push(Route.Pin(target.profile, PinPurpose.Unlock))
                } else {
                    navigator.replaceAll(target.toRoute())
                }
            }
        }

        Route.Welcome -> {
            WelcomeScreen(onStart = { navigator.push(Route.ServerSearch) })
        }

        Route.ServerSearch -> {
            ServerSearchRoute(
                onConnected = { navigator.push(Route.Profiles) },
                onEnterAddress = { navigator.push(Route.Address(AddressMode.Add)) },
            )
        }

        is Route.Address -> {
            AddressRoute(
                mode = route.mode,
                onDone = {
                    if (route.mode == AddressMode.Add) navigator.replaceTop(Route.Profiles) else navigator.pop()
                },
            )
        }

        is Route.Unreachable -> {
            UnreachableScreen(
                serverName = route.server?.name ?: stringResource(UiR.string.brand_name),
                error = route.error,
                onRetry = { navigator.replaceAll(Route.Startup) },
                onChangeServer = { navigator.replaceAll(Route.ServerSearch) },
            )
        }

        else -> {
            SessionScreen(route, navigator, sessions, variant, onToggleVariant, showCatalog, voiceRequests)
        }
    }
}

/** The screens once a server is in use: profiles, sign-in, PIN, home, settings. */
@Composable
private fun SessionScreen(
    route: Route,
    navigator: Navigator,
    sessions: SessionManager,
    variant: ThemeVariant,
    onToggleVariant: () -> Unit,
    showCatalog: Boolean,
    voiceRequests: Flow<Unit>,
) {
    val home = { navigator.replaceAll(Route.Home) }
    when (route) {
        Route.Profiles -> {
            ProfilesRoute(
                onOpened = home,
                onSignIn = { username -> navigator.push(Route.QuickConnect(username)) },
                onPin = { profile -> navigator.push(Route.Pin(profile, PinPurpose.Unlock)) },
                onPassword = { navigator.push(Route.Password(null)) },
            )
        }

        is Route.QuickConnect -> {
            QuickConnectRoute(
                username = route.username,
                onSignedIn = home,
                onUsePassword = { instead ->
                    val password = Route.Password(route.username)
                    if (instead) navigator.replaceTop(password) else navigator.push(password)
                },
            )
        }

        is Route.Password -> {
            PasswordRoute(username = route.username, onSignedIn = home)
        }

        is Route.Pin -> {
            PinRoute(
                profile = route.profile,
                purpose = route.purpose,
                avatar = sessions.avatarSource(route.profile.user),
                onDone = { if (route.purpose == PinPurpose.Unlock) home() else navigator.pop() },
            )
        }

        Route.Home -> {
            HomeRoute(navigation = homeNavigation(navigator, sessions, LocalActivity.current))
        }

        is Route.Library -> {
            LibraryRoute(route.id, navigation = libraryNavigation(navigator, sessions))
        }

        Route.HomeSettings -> {
            HomeSettingsRoute()
        }

        is Route.Search -> {
            SearchRoute(
                navigation = searchNavigation(navigator, sessions),
                voiceAtStart = route.voice,
                voiceRequests = voiceRequests,
            )
        }

        Route.SeerrSettings -> {
            SeerrSettingsRoute()
        }

        is Route.Details -> {
            DetailsRoute(route.item, route.season, navigation = detailsNavigation(navigator, LocalContext.current))
        }

        is Route.Player -> {
            PlayerRoute(
                request = route.request,
                onClose = { navigator.pop() },
                onSessionEnded = { navigator.replaceAll(Route.Profiles) },
            )
        }

        is Route.Identify -> {
            IdentifyRoute(route.item, onDone = { navigator.pop() })
        }

        is Route.Images -> {
            ImagesRoute(route.item, onDone = { navigator.pop() })
        }

        is Route.Problems -> {
            ProblemsRoute(route.library, route.name, onIdentify = { navigator.push(Route.Identify(it)) })
        }

        Route.Settings -> {
            SettingsRoute(navigation = settingsNavigation(navigator, LocalContext.current, koinInject()))
        }

        is Route.SettingsPage -> {
            SettingsPageRoute(
                section = route.section,
                navigation = settingsNavigation(navigator, LocalContext.current, koinInject()),
                showDebug = showCatalog,
            )
        }

        Route.DeviceName -> {
            DeviceNameRoute(onDone = { navigator.pop() })
        }

        Route.Update -> {
            UpdateRoute(onClose = { navigator.pop() })
        }

        Route.Logs -> {
            LogsScreen()
        }

        Route.Report -> {
            DiagnosticRoute()
        }

        Route.DeviceProfile -> {
            DeviceProfileRoute(onBack = { navigator.pop() })
        }

        Route.Catalog -> {
            CatalogScreen(variant = variant, onToggleVariant = onToggleVariant)
        }

        // The routes before a server is in use are drawn by Screen.
        else -> {}
    }
}

/** The « Recherche » keys of the remote (`SPEC.md` § 4.12). */
enum class SearchKey {
    /** « Recherche » (`KEYCODE_SEARCH`): the search screen. */
    Search,

    /** The voice key, when the system lets the app have it: the search, listening. */
    Voice,
}

private fun searchKey(keyCode: Int): SearchKey? =
    when (keyCode) {
        android.view.KeyEvent.KEYCODE_SEARCH -> SearchKey.Search

        // Most TVs keep the voice key for their assistant; when it reaches the app, the search listens.
        android.view.KeyEvent.KEYCODE_VOICE_ASSIST -> SearchKey.Voice

        else -> null
    }

/** The screens a « Recherche » key leads from: the navigation screens, never the player or sign-in. */
private val SEARCHABLE_FROM = setOf(Route.Home, Route.Settings, Route.HomeSettings)

/** Whether a « Recherche » key leads from [route] (a page of settings is a navigation screen too). */
private fun searchable(route: Route) = route in SEARCHABLE_FROM || route is Route.SettingsPage

/** The rail, from any navigation screen: one screen per destination, « Retour » goes home. */
private fun Navigator.navigate(
    target: RailTarget,
    sessions: SessionManager,
) {
    when (target) {
        RailTarget.Home -> {
            popTo { it == Route.Home }
        }

        RailTarget.Search -> {
            openSearch(voice = false)
        }

        is RailTarget.Library -> {
            val route = Route.Library(target.id)
            when {
                current.route == route -> Unit
                current.route is Route.Library -> replaceTop(route)
                else -> push(route)
            }
        }

        RailTarget.Profiles -> {
            sessions.leaveProfile()
            replaceAll(Route.Profiles)
        }

        RailTarget.Settings -> {
            push(Route.Settings)
        }
    }
}

/**
 * The search, from anywhere a session is open (`SPEC.md` § 4.12): the one already in the stack (its
 * query and results kept), else a new one.
 */
internal fun Navigator.openSearch(voice: Boolean) {
    if (current.route is Route.Search) return
    if (!popTo { it is Route.Search }) push(Route.Search(voice))
}

private fun searchNavigation(
    navigator: Navigator,
    sessions: SessionManager,
) = object : SearchNavigation {
    override fun navigate(target: RailTarget) = navigator.navigate(target, sessions)

    override fun open(item: MediaItem) = navigator.push(Route.Details(item))

    override fun play(request: PlaybackRequest) = navigator.push(Route.Player(request))

    override fun openSeries(
        series: MediaItem,
        season: ItemId?,
    ) = navigator.push(Route.Details(series, season))

    override fun sessionEnded() = navigator.replaceAll(Route.Profiles)
}

private fun homeNavigation(
    navigator: Navigator,
    sessions: SessionManager,
    activity: Activity?,
) = object : HomeNavigation {
    override fun navigate(target: RailTarget) = navigator.navigate(target, sessions)

    override fun open(item: MediaItem) = navigator.push(Route.Details(item))

    override fun play(item: MediaItem) = navigator.push(Route.Player(PlaybackRequest(item)))

    override fun play(request: PlaybackRequest) = navigator.push(Route.Player(request))

    override fun openSeries(
        series: MediaItem,
        season: ItemId?,
    ) = navigator.push(Route.Details(series, season))

    override fun customize() = navigator.push(Route.HomeSettings)

    override fun quit() {
        activity?.finish()
    }

    override fun sessionEnded() = navigator.replaceAll(Route.Profiles)
}

private fun libraryNavigation(
    navigator: Navigator,
    sessions: SessionManager,
) = object : LibraryNavigation {
    override fun navigate(target: RailTarget) = navigator.navigate(target, sessions)

    override fun open(item: MediaItem) = navigator.push(Route.Details(item))

    override fun play(request: PlaybackRequest) = navigator.push(Route.Player(request))

    override fun openSeries(
        series: MediaItem,
        season: ItemId?,
    ) = navigator.push(Route.Details(series, season))

    override fun problems(
        library: LibraryId,
        name: String,
    ) = navigator.push(Route.Problems(library, name))

    override fun sessionEnded() = navigator.replaceAll(Route.Profiles)
}

private fun detailsNavigation(
    navigator: Navigator,
    context: Context,
) = object : DetailsNavigation {
    override fun open(item: MediaItem) = navigator.push(Route.Details(item))

    override fun play(request: PlaybackRequest) = navigator.push(Route.Player(request))

    override fun openSeries(
        series: MediaItem,
        season: ItemId?,
    ) = navigator.push(Route.Details(series, season))

    override fun openTrailer(url: String) = openTrailerApp(context, url)

    override fun identify(item: MediaItem) = navigator.push(Route.Identify(item))

    override fun images(item: MediaItem) = navigator.push(Route.Images(item))

    override fun close() {
        navigator.pop()
    }

    override fun sessionEnded() = navigator.replaceAll(Route.Profiles)
}

/**
 * A trailer on the web, in the YouTube app of the TV (`FONCTIONNALITES.md` § 4): its own link first,
 * then the web address, which the system gives to whatever can open it.
 */
private fun openTrailerApp(
    context: Context,
    url: String,
) {
    val youTube = RemoteTrailer(url).youTubeId?.let { Intent(Intent.ACTION_VIEW, "vnd.youtube:$it".toUri()) }
    val web = Intent(Intent.ACTION_VIEW, url.toUri())
    for (intent in listOfNotNull(youTube, web)) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: ActivityNotFoundException) {
            // No app for this link: the next one.
        }
    }
}

private fun settingsNavigation(
    navigator: Navigator,
    context: Context,
    updates: UpdateRepository,
) = object : SettingsNavigation {
    override fun page(section: SettingsSection) = navigator.push(Route.SettingsPage(section))

    override fun customizeHome() = navigator.push(Route.HomeSettings)

    override fun pin(
        profile: Profile,
        remove: Boolean,
    ) = navigator.push(Route.Pin(profile, if (remove) PinPurpose.Remove else PinPurpose.Create))

    override fun address(remote: Boolean) =
        navigator.push(Route.Address(if (remote) AddressMode.EditRemote else AddressMode.EditLocal))

    override fun seerr() = navigator.push(Route.SeerrSettings)

    override fun deviceName() = navigator.push(Route.DeviceName)

    override fun checkUpdate() {
        updates.check()
        navigator.push(Route.Update)
    }

    override fun logs() = navigator.push(Route.Logs)

    override fun report() = navigator.push(Route.Report)

    /** The memory at once; the disk off the main thread (audit de l'interface: a pause of the remote). */
    override fun clearImageCache() {
        val images = SingletonImageLoader.get(context)
        images.memoryCache?.clear()
        CoroutineScope(Dispatchers.IO).launch { images.diskCache?.clear() }
    }

    override fun catalog() = navigator.push(Route.Catalog)

    override fun deviceProfile() = navigator.push(Route.DeviceProfile)

    override fun profileClosed() = navigator.replaceAll(Route.Profiles)

    override fun serverForgotten() = navigator.replaceAll(Route.Welcome)
}

private fun StartupTarget.toRoute(): Route =
    when (this) {
        StartupTarget.NoServer -> Route.Welcome
        is StartupTarget.Unreachable -> Route.Unreachable(server, error)
        is StartupTarget.Failed -> Route.Unreachable(null, error)
        StartupTarget.Profiles -> Route.Profiles
        is StartupTarget.Pin -> Route.Pin(profile, PinPurpose.Unlock)
        StartupTarget.Home -> Route.Home
    }

/**
 * While the saved server is reached (local address, then remote): the name of the app and one
 * line, never a black screen (`FONCTIONNALITES.md` § 13).
 */
@Composable
fun StartupScreen(
    sessions: SessionManager,
    onTarget: (StartupTarget) -> Unit,
) {
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(CineTheme.colors.background),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CineSpacing.s),
        ) {
            Wordmark(stringResource(UiR.string.brand_name), large = true)
            Text(
                text = stringResource(R.string.startup_connecting),
                style = CineTheme.typography.body,
                color = CineTheme.colors.text2,
            )
        }
    }
    LaunchedEffect(Unit) { onTarget(sessions.start()) }
}
