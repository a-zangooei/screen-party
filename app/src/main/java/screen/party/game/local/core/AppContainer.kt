package screen.party.game.local.core

import android.content.Context
import screen.party.game.local.data.MatchHistoryRepository
import screen.party.game.local.data.MesclaDatabase
import screen.party.game.local.data.SettingsRepository
import screen.party.game.local.network.client.GameWebSocketClient
import screen.party.game.local.network.discovery.LocalDiscoveryManager
import screen.party.game.local.network.server.HostGameServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-scoped manual dependency container so the live Ktor server and WebSocket
 * client survive Activity configuration changes and shut down cleanly on final exit.
 *
 * Note: No foreground service is used because Mescla Local is a foreground tabletop party
 * game. Android may suspend or terminate the local host if the app stays backgrounded
 * or the screen turns off for an extended period.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val released = AtomicBoolean(false)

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

    fun isShutDown(): Boolean = released.get()

    /**
     * Non-blocking idempotent shutdown safe to invoke from Activity.onDestroy() when finishing.
     */
    fun shutdown() {
        if (!released.compareAndSet(false, true)) return
        discoveryManager.shutdown()
        feedbackManager.release()
        client.shutdownScope()
        scope.launch {
            try {
                hostServer.stop()
            } finally {
                hostServer.shutdownScope()
                scope.cancel()
            }
        }
    }

    /**
     * Suspending idempotent shutdown for deterministic teardown in tests.
     */
    suspend fun shutdownAndAwait() {
        if (!released.compareAndSet(false, true)) return
        discoveryManager.shutdown()
        feedbackManager.release()
        client.shutdownScope()
        try {
            hostServer.stop()
        } finally {
            hostServer.shutdownScope()
            scope.cancel()
        }
    }

    companion object {
        @Volatile
        private var instance: AppContainer? = null

        fun getInstance(context: Context): AppContainer {
            val current = instance
            if (current != null && !current.isShutDown()) return current
            return synchronized(this) {
                val existing = instance
                if (existing != null && !existing.isShutDown()) {
                    existing
                } else {
                    AppContainer(context.applicationContext).also { instance = it }
                }
            }
        }

        fun releaseInstance() {
            val toClose = synchronized(this) {
                val current = instance
                instance = null
                current
            }
            toClose?.shutdown()
        }
    }
}
