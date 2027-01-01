package com.example.core

import android.content.Context
import com.example.data.MatchHistoryRepository
import com.example.data.MesclaDatabase
import com.example.data.SettingsRepository
import com.example.network.client.GameWebSocketClient
import com.example.network.discovery.LocalDiscoveryManager
import com.example.network.server.HostGameServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Simple manual dependency container scoped to the app process so live Ktor server
 * and WebSocket connections survive Activity rotation safely.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val clock: MonotonicClock = AndroidMonotonicClock()
    val settingsRepository = SettingsRepository(appContext)
    val matchHistoryRepository = MatchHistoryRepository(
        MesclaDatabase.getInstance(appContext).matchHistoryDao()
    )
    val discoveryManager = LocalDiscoveryManager(appContext)
    val feedbackManager = FeedbackManager(appContext)

    val hostServer = HostGameServer(
        clock = clock,
        onMatchFinished = { result ->
            scope.launch { matchHistoryRepository.record(result) }
        }
    )

    val client = GameWebSocketClient(clock = clock)
}
