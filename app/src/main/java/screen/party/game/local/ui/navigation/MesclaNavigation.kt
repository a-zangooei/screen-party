package screen.party.game.local.ui.navigation

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.view.WindowManager
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import screen.party.game.local.data.ThemePreference
import screen.party.game.local.domain.RoomPhase
import screen.party.game.local.network.client.ClientConnectionState
import screen.party.game.local.ui.MesclaViewModel
import screen.party.game.local.ui.SessionRole
import screen.party.game.local.ui.screens.CreateRoomScreen
import screen.party.game.local.ui.screens.GameHistoryScreen
import screen.party.game.local.ui.screens.GamePlayScreen
import screen.party.game.local.ui.screens.GameSelectionScreen
import screen.party.game.local.ui.screens.HomeScreen
import screen.party.game.local.ui.screens.JoinRoomScreen
import screen.party.game.local.ui.screens.LobbyScreen
import screen.party.game.local.ui.screens.ResultsScreen
import screen.party.game.local.ui.screens.SettingsScreen
import screen.party.game.local.ui.theme.MesclaTheme
import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable object RouteHome
@Serializable object RouteCreateRoom
@Serializable object RouteJoinRoom
@Serializable object RouteLobby
@Serializable object RouteGameSelect
@Serializable object RouteGamePlay
@Serializable object RouteResults
@Serializable object RouteSettings
@Serializable object RouteHistory

@Composable
fun MesclaApp(viewModel: MesclaViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val baseContext = LocalContext.current
    val navController = rememberNavController()
    val currentEntry by navController.currentBackStackEntryAsState()
    val currentRoute = currentEntry?.destination?.route

    // Build locale-wrapped Context so Persian/English switches live without dropping WebSockets.
    val localizedContext = remember(uiState.settings.language, baseContext) {
        val locale = Locale.forLanguageTag(uiState.settings.language.tag)
        Locale.setDefault(locale)
        val config = Configuration(baseContext.resources.configuration).apply {
            setLocale(locale)
            setLayoutDirection(locale)
        }
        baseContext.createConfigurationContext(config)
    }

    val layoutDirection = if (uiState.settings.language.isRtl) {
        LayoutDirection.Rtl
    } else {
        LayoutDirection.Ltr
    }

    val isDark = when (uiState.settings.themePreference) {
        ThemePreference.DARK -> true
        ThemePreference.LIGHT -> false
        ThemePreference.SYSTEM -> isSystemInDarkTheme()
    }

    // Keep screen awake during Lobby hosting & active gameplay; optional brightness boost in games.
    val isInActiveGame = uiState.room?.phase == RoomPhase.PLAYING || uiState.room?.phase == RoomPhase.COUNTDOWN
    val keepAwake = uiState.role != SessionRole.NONE
    DisposableEffect(keepAwake, isInActiveGame, uiState.settings.boostBrightness) {
        val window = (baseContext as? Activity)?.window
        if (keepAwake) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val attrs = window?.attributes
        if (attrs != null) {
            attrs.screenBrightness = if (isInActiveGame && uiState.settings.boostBrightness) {
                0.92f
            } else {
                WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
            window.attributes = attrs
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Auto-navigate when client connects cleanly
    LaunchedEffect(uiState.clientConnection, currentRoute) {
        if (uiState.clientConnection is ClientConnectionState.Connected &&
            currentRoute == RouteJoinRoom::class.qualifiedName
        ) {
            navController.navigate(RouteLobby) {
                popUpTo(RouteHome)
                launchSingleTop = true
            }
        }
    }

    // Authoritative phase-driven navigation across Host and all Clients
    LaunchedEffect(uiState.room?.phase, currentRoute) {
        val phase = uiState.room?.phase ?: return@LaunchedEffect
        val homeName = RouteHome::class.qualifiedName
        when (phase) {
            RoomPhase.COUNTDOWN, RoomPhase.PLAYING -> {
                if (currentRoute != RouteGamePlay::class.qualifiedName) {
                    navController.navigate(RouteGamePlay) { launchSingleTop = true }
                }
            }
            RoomPhase.RESULTS -> {
                if (currentRoute != RouteResults::class.qualifiedName) {
                    navController.navigate(RouteResults) {
                        popUpTo(RouteLobby)
                        launchSingleTop = true
                    }
                }
            }
            RoomPhase.LOBBY -> {
                if (currentRoute == RouteGamePlay::class.qualifiedName ||
                    currentRoute == RouteResults::class.qualifiedName
                ) {
                    navController.popBackStack(RouteLobby, inclusive = false)
                }
            }
            RoomPhase.HOST_PAUSED -> {
                if (currentRoute == homeName) return@LaunchedEffect
            }
        }
    }

    CompositionLocalProvider(
        LocalContext provides localizedContext,
        LocalLayoutDirection provides layoutDirection
    ) {
        MesclaTheme(darkTheme = isDark) {
            NavHost(
                navController = navController,
                startDestination = RouteHome
            ) {
                composable<RouteHome> {
                    HomeScreen(
                        playerName = uiState.settings.playerName,
                        onPlayerNameChange = viewModel::setPlayerName,
                        onCreateRoom = {
                            viewModel.createRoom()
                            navController.navigate(RouteCreateRoom)
                        },
                        onJoinRoom = {
                            navController.navigate(RouteJoinRoom)
                        },
                        onOpenHistory = {
                            navController.navigate(RouteHistory)
                        },
                        onOpenSettings = {
                            navController.navigate(RouteSettings)
                        }
                    )
                }

                composable<RouteCreateRoom> {
                    CreateRoomScreen(
                        uiState = uiState,
                        onBack = {
                            if (uiState.room == null) {
                                viewModel.leaveOrCloseRoom()
                            }
                            navController.popBackStack()
                        },
                        onOpenLobby = {
                            navController.navigate(RouteLobby) {
                                launchSingleTop = true
                            }
                        },
                        onRetryHost = viewModel::createRoom
                    )
                }

                composable<RouteJoinRoom> {
                    JoinRoomScreen(
                        uiState = uiState,
                        onBack = {
                            viewModel.stopDiscovery()
                            viewModel.clearJoinError()
                            navController.popBackStack()
                        },
                        onStartDiscovery = viewModel::startDiscovery,
                        onStopDiscovery = viewModel::stopDiscovery,
                        onJoinManual = viewModel::joinRoom,
                        onQrScanned = viewModel::joinFromQrPayload
                    )
                }

                composable<RouteLobby> {
                    LobbyScreen(
                        uiState = uiState,
                        onLeave = {
                            viewModel.leaveOrCloseRoom()
                            navController.popBackStack(RouteHome, inclusive = false)
                        },
                        onShowQr = {
                            navController.navigate(RouteCreateRoom) { launchSingleTop = true }
                        },
                        onSelectGameMode = {
                            navController.navigate(RouteGameSelect) { launchSingleTop = true }
                        },
                        onStartMatch = viewModel::startMatch,
                        onToggleReady = viewModel::toggleReady,
                        onRenamePlayer = viewModel::renamePlayer,
                        onSetTeam = viewModel::setPlayerTeam,
                        onMovePlayer = viewModel::movePlayer,
                        onRemovePlayer = viewModel::removePlayer
                    )
                }

                composable<RouteGameSelect> {
                    GameSelectionScreen(
                        uiState = uiState,
                        onBack = { navController.popBackStack() },
                        onSelectMode = viewModel::selectMode,
                        onUpdateConfig = viewModel::updateModeConfig,
                        onStartMatch = {
                            viewModel.startMatch()
                        }
                    )
                }

                composable<RouteGamePlay> {
                    GamePlayScreen(
                        uiState = uiState,
                        onSendInput = viewModel::sendGameInput,
                        onEndMatch = viewModel::endOrCancelMatch,
                        onReturnHome = {
                            viewModel.leaveOrCloseRoom()
                            navController.popBackStack(RouteHome, inclusive = false)
                        }
                    )
                }

                composable<RouteResults> {
                    ResultsScreen(
                        uiState = uiState,
                        onReplay = viewModel::startMatch,
                        onReturnLobby = viewModel::returnToLobby
                    )
                }

                composable<RouteSettings> {
                    SettingsScreen(
                        settings = uiState.settings,
                        onBack = { navController.popBackStack() },
                        onLanguageChange = viewModel::setLanguage,
                        onThemeChange = viewModel::setTheme,
                        onSoundChange = viewModel::setSound,
                        onVibrationChange = viewModel::setVibration,
                        onBrightnessChange = viewModel::setBoostBrightness,
                        onHighContrastChange = viewModel::setHighContrastSymbols
                    )
                }

                composable<RouteHistory> {
                    GameHistoryScreen(
                        history = uiState.matchHistory,
                        onBack = { navController.popBackStack() },
                        onClearAll = viewModel::clearHistory
                    )
                }
            }
        }
    }
}
