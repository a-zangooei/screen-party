package screen.party.game.local.network.server

import screen.party.game.local.core.MonotonicClock
import screen.party.game.local.domain.ConnectionStatus
import screen.party.game.local.domain.DuelBattlePhase
import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.MatchResult
import screen.party.game.local.domain.ModeConfig
import screen.party.game.local.domain.PlayerGameInput
import screen.party.game.local.domain.PlayerIdentity
import screen.party.game.local.domain.PlayerIdentityCatalog
import screen.party.game.local.domain.RoomPhase
import screen.party.game.local.domain.RoomSnapshot
import screen.party.game.local.engine.GameModeEngine
import screen.party.game.local.engine.GameModeRegistry
import screen.party.game.local.network.protocol.ClientMessage
import screen.party.game.local.network.protocol.DEFAULT_SERVER_PORT
import screen.party.game.local.network.protocol.PROTOCOL_VERSION
import screen.party.game.local.network.protocol.ServerMessage
import screen.party.game.local.network.protocol.decodeClientMessage
import screen.party.game.local.network.protocol.encodeServerMessage
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

/**
 * Authoritative Host WebSocket Server running Ktor CIO embedded engine.
 * Single source of truth for room membership, identities, clock sync, game rules, and scoring.
 */
class HostGameServer(
    private val clock: MonotonicClock,
    private val modeRegistry: GameModeRegistry = GameModeRegistry(),
    private val sessionExpiryMs: Long = DEFAULT_SESSION_EXPIRY_MS,
    private val onMatchFinished: (MatchResult) -> Unit = {}
) {
    companion object {
        const val DEFAULT_SESSION_EXPIRY_MS: Long = 120_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var tickJob: Job? = null
    private var countdownJob: Job? = null
    private var watchdogJob: Job? = null

    private val sessionsByPlayerId = ConcurrentHashMap<String, ClientSession>()
    private val playerTokens = ConcurrentHashMap<String, String>() // token -> playerId
    private val joinRequestIdToToken = ConcurrentHashMap<String, String>() // joinRequestId -> token
    private val disconnectedAtMs = ConcurrentHashMap<String, Long>() // playerId -> disconnect monotonic ms
    private val lastHeartbeatMs = ConcurrentHashMap<String, Long>()
    private val lastClientSeq = ConcurrentHashMap<String, Long>()
    private val clockSync = ClockSyncTracker()
    private val lastInputTimingByPlayer = ConcurrentHashMap<String, ClockSyncTracker.TimestampValidationResult>()

    private var roomId: String = ""
    private var roomCode: String = ""
    private var hostPlayerId: String = ""
    private var hostIp: String = "127.0.0.1"
    private var boundPort: Int = DEFAULT_SERVER_PORT
    private var selectedMode: GameModeId = GameModeId.RUSH
    private var modeConfig: ModeConfig = ModeConfig()
    private var phase: RoomPhase = RoomPhase.LOBBY
    private var countdownRemainingMs: Long = 0L
    private var currentMatchId: String? = null
    private var activeEngine: GameModeEngine? = null
    private var lastResult: MatchResult? = null
    private var stateVersion: Long = 0L
    private var players: MutableList<PlayerIdentity> = mutableListOf()

    private val _roomState = MutableStateFlow<RoomSnapshot?>(null)
    val roomState: StateFlow<RoomSnapshot?> = _roomState.asStateFlow()

    private val _hostFeedback = MutableStateFlow<String?>(null)
    val hostFeedback: StateFlow<String?> = _hostFeedback.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private class ClientSession(
        val sessionId: String,
        val socket: DefaultWebSocketServerSession,
        private val scope: CoroutineScope
    ) {
        private val outbound = Channel<String>(capacity = 256)
        private val closed = AtomicBoolean(false)
        private val senderJob: Job = scope.launch {
            try {
                for (payload in outbound) {
                    socket.send(Frame.Text(payload))
                }
            } catch (_: Exception) {
                // Socket dropped or send failed; departure cleanup handles session state.
            } finally {
                closed.set(true)
            }
        }

        fun enqueue(payload: String): Boolean {
            if (closed.get()) return false
            val sent = outbound.trySend(payload).isSuccess
            if (!sent && !closed.get()) {
                // Bounded queue overflow on a stalled client: close so client reconnects cleanly
                // and receives a fresh authoritative snapshot with no silent version gaps.
                close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Slow consumer"))
            }
            return sent
        }

        suspend fun closeAfterFlush(finalPayload: String?, reason: CloseReason, timeoutMs: Long = 300L) {
            if (!closed.compareAndSet(false, true)) return
            if (finalPayload != null) {
                outbound.trySend(finalPayload)
            }
            outbound.close()
            withTimeoutOrNull(timeoutMs) { senderJob.join() }
            runCatching { socket.close(reason) }
            senderJob.cancel()
        }

        fun close(reason: CloseReason? = null) {
            if (!closed.compareAndSet(false, true)) return
            outbound.close()
            scope.launch {
                if (reason != null) {
                    runCatching { socket.close(reason) }
                } else {
                    runCatching { socket.close() }
                }
                senderJob.cancel()
            }
        }
    }

    suspend fun start(
        hostDisplayName: String,
        hostIpAddress: String,
        requestedPort: Int = DEFAULT_SERVER_PORT,
        bindHost: String = "0.0.0.0"
    ): Int {
        stop()
        mutex.withLock {
            roomId = UUID.randomUUID().toString()
            roomCode = generateRoomCode()
            hostIp = hostIpAddress
            hostPlayerId = "p_host_${UUID.randomUUID().toString().take(8)}"
            selectedMode = GameModeId.RUSH
            modeConfig = ModeConfig()
            phase = RoomPhase.LOBBY
            countdownRemainingMs = 0L
            currentMatchId = null
            activeEngine = null
            lastResult = null
            stateVersion = 1L
            players = mutableListOf(
                PlayerIdentity(
                    id = hostPlayerId,
                    name = hostDisplayName.ifBlank { "میزبان" },
                    slotIndex = 0,
                    teamId = 0,
                    isHost = true,
                    isReady = true,
                    status = ConnectionStatus.CONNECTED,
                    orderIndex = 0
                )
            )
            sessionsByPlayerId.clear()
            playerTokens.clear()
            joinRequestIdToToken.clear()
            disconnectedAtMs.clear()
            lastHeartbeatMs.clear()
            lastClientSeq.clear()
            clockSync.clear()
            lastInputTimingByPlayer.clear()
        }

        val engine = embeddedServer(CIO, port = requestedPort, host = bindHost) {
            install(WebSockets) {
                pingPeriod = 10.seconds
                timeout = 20.seconds
                maxFrameSize = 128 * 1024L
                masking = false
            }
            routing {
                webSocket("/ws") {
                    handleClientConnection(this)
                }
            }
        }
        engine.start(wait = false)
        server = engine

        // Resolve actual ephemeral port if requestedPort == 0
        val resolvedConnectors = engine.engine.resolvedConnectors()
        boundPort = resolvedConnectors.firstOrNull()?.port ?: requestedPort
        _isRunning.value = true

        publishAndBroadcast()
        startWatchdog()
        return boundPort
    }

    fun actualPort(): Int = boundPort

    fun currentRoomCode(): String = roomCode

    fun getHostPlayerId(): String = hostPlayerId

    internal fun syncEstimateForPlayer(playerId: String): ClockSyncTracker.SyncEstimate? =
        clockSync.estimateFor(playerId, clock.nowMs())

    internal fun lastInputTimingForPlayer(playerId: String): ClockSyncTracker.TimestampValidationResult? =
        lastInputTimingByPlayer[playerId]

    suspend fun stop() {
        tickJob?.cancel()
        tickJob = null
        countdownJob?.cancel()
        countdownJob = null
        watchdogJob?.cancel()
        watchdogJob = null

        val closingJson = encodeServerMessage(ServerMessage.HostClosing("host_closed"))
        val reason = CloseReason(CloseReason.Codes.NORMAL, "Host closed room")
        sessionsByPlayerId.values.toList().forEach { session ->
            runCatching {
                session.closeAfterFlush(closingJson, reason)
            }
        }
        sessionsByPlayerId.clear()
        playerTokens.clear()
        joinRequestIdToToken.clear()
        disconnectedAtMs.clear()
        clockSync.clear()
        lastInputTimingByPlayer.clear()
        runCatching { server?.stop(150, 300) }
        server = null
        _isRunning.value = false
        _roomState.value = null
    }

    fun shutdownScope() {
        scope.cancel()
    }

    // ---- Host UI Controls (authoritative) ----

    suspend fun selectMode(modeId: GameModeId) = mutex.withLock {
        if (!modeId.implemented || phase == RoomPhase.PLAYING) return@withLock
        selectedMode = modeId
        publishAndBroadcastLocked()
    }

    suspend fun updateModeConfig(newConfig: ModeConfig) = mutex.withLock {
        modeConfig = newConfig
        publishAndBroadcastLocked()
    }

    suspend fun renamePlayer(playerId: String, newName: String) = mutex.withLock {
        val clean = newName.trim().take(20)
        if (clean.isEmpty()) return@withLock
        val idx = players.indexOfFirst { it.id == playerId }
        if (idx >= 0) {
            players[idx] = players[idx].copy(name = clean)
            publishAndBroadcastLocked()
        }
    }

    suspend fun setPlayerTeam(playerId: String, teamId: Int) = mutex.withLock {
        val idx = players.indexOfFirst { it.id == playerId }
        if (idx >= 0) {
            players[idx] = players[idx].copy(teamId = teamId.coerceIn(0, 8))
            publishAndBroadcastLocked()
        }
    }

    suspend fun removePlayer(playerId: String) = mutex.withLock {
        if (playerId == hostPlayerId) return@withLock
        val removed = players.removeAll { it.id == playerId }
        if (!removed) return@withLock
        reindexPlayersLocked()
        clearTokensForPlayerLocked(playerId)
        disconnectedAtMs.remove(playerId)
        lastHeartbeatMs.remove(playerId)
        lastClientSeq.remove(playerId)
        clockSync.removePlayer(playerId)
        lastInputTimingByPlayer.remove(playerId)
        activeEngine?.onPlayerDisconnected(playerId, clock.nowMs())
        sessionsByPlayerId.remove(playerId)
            ?.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Removed by host"))
        publishAndBroadcastLocked()
    }

    suspend fun movePlayer(playerId: String, delta: Int) = mutex.withLock {
        val idx = players.indexOfFirst { it.id == playerId }
        val target = (idx + delta).coerceIn(0, players.lastIndex)
        if (idx >= 0 && target != idx) {
            val item = players.removeAt(idx)
            players.add(target, item)
            reindexPlayersLocked()
            publishAndBroadcastLocked()
        }
    }

    suspend fun toggleHostReady() = mutex.withLock {
        val idx = players.indexOfFirst { it.id == hostPlayerId }
        if (idx >= 0) {
            players[idx] = players[idx].copy(isReady = !players[idx].isReady)
            publishAndBroadcastLocked()
        }
    }

    suspend fun startMatchCountdown(countdownMs: Long = 3_000L) {
        val canStart = mutex.withLock {
            if (players.isEmpty() || phase == RoomPhase.PLAYING || phase == RoomPhase.COUNTDOWN) return@withLock false
            phase = RoomPhase.COUNTDOWN
            countdownRemainingMs = countdownMs
            lastResult = null
            publishAndBroadcastLocked()
            true
        }
        if (!canStart) return

        countdownJob?.cancel()
        countdownJob = scope.launch {
            var remaining = countdownMs
            val stepMs = 250L
            while (remaining > 0L && isActive) {
                delay(stepMs.coerceAtMost(remaining))
                remaining = (remaining - stepMs).coerceAtLeast(0L)
                mutex.withLock {
                    if (phase != RoomPhase.COUNTDOWN) return@launch
                    countdownRemainingMs = remaining
                    publishAndBroadcastLocked()
                }
            }
            beginActiveMatch()
        }
    }

    suspend fun cancelOrEndMatch() = mutex.withLock {
        countdownJob?.cancel()
        countdownJob = null
        tickJob?.cancel()
        tickJob = null
        if (phase == RoomPhase.PLAYING && activeEngine != null) {
            activeEngine?.endEarly(clock.nowMs())
            finalizeMatchLocked()
        } else {
            phase = RoomPhase.LOBBY
            countdownRemainingMs = 0L
            activeEngine?.reset()
            activeEngine = null
            publishAndBroadcastLocked()
        }
    }

    suspend fun returnToLobby() = mutex.withLock {
        countdownJob?.cancel()
        tickJob?.cancel()
        phase = RoomPhase.LOBBY
        countdownRemainingMs = 0L
        activeEngine?.reset()
        activeEngine = null
        publishAndBroadcastLocked()
    }

    suspend fun submitHostGameInput(input: PlayerGameInput, eventId: String = UUID.randomUUID().toString()) {
        val outcome = mutex.withLock {
            val engine = activeEngine ?: return@withLock null
            if (phase != RoomPhase.PLAYING) return@withLock null
            val res = engine.onPlayerInput(
                eventId = eventId,
                roundId = engine.currentRoundId(),
                playerId = hostPlayerId,
                input = input,
                nowMs = clock.nowMs()
            )
            if (engine.isFinished()) {
                finalizeMatchLocked()
            } else {
                publishAndBroadcastLocked()
            }
            res
        }
        if (outcome?.feedbackTag != null) {
            _hostFeedback.value = outcome.feedbackTag
        }
    }

    fun consumeHostFeedback() {
        _hostFeedback.value = null
    }

    // ---- Internal Match Orchestration ----

    private suspend fun beginActiveMatch() {
        mutex.withLock {
            if (phase != RoomPhase.COUNTDOWN) return@withLock
            val engine = modeRegistry.create(selectedMode)
            val matchId = "m_${UUID.randomUUID().toString().take(8)}"
            currentMatchId = matchId
            engine.startMatch(
                matchId = matchId,
                players = players.toList(),
                config = modeConfig,
                clock = clock,
                seed = Random.nextLong()
            )
            activeEngine = engine
            phase = RoomPhase.PLAYING
            countdownRemainingMs = 0L
            publishAndBroadcastLocked()
        }

        tickJob?.cancel()
        tickJob = scope.launch {
            while (isActive) {
                delay(80L)
                mutex.withLock {
                    val engine = activeEngine ?: return@launch
                    if (phase != RoomPhase.PLAYING) return@launch
                    val now = clock.nowMs()
                    val changed = engine.onTick(now)
                    if (engine.isFinished()) {
                        finalizeMatchLocked()
                        return@launch
                    } else if (changed) {
                        publishAndBroadcastLocked()
                    }
                }
            }
        }
    }

    private fun finalizeMatchLocked() {
        val engine = activeEngine ?: return
        val result = engine.buildResult(System.currentTimeMillis())
        lastResult = result
        phase = RoomPhase.RESULTS
        tickJob?.cancel()
        tickJob = null
        publishAndBroadcastLocked()
        scope.launch { onMatchFinished(result) }
    }

    // ---- WebSocket Client Session Handling ----

    private suspend fun handleClientConnection(socket: DefaultWebSocketServerSession) {
        val sessionId = UUID.randomUUID().toString()
        var boundPlayerId: String? = null

        try {
            for (frame in socket.incoming) {
                if (frame !is Frame.Text) continue
                val msg = decodeClientMessage(frame.readText()) ?: continue

                when (msg) {
                    is ClientMessage.JoinRequest -> {
                        val acceptedPlayerId = processJoinRequest(sessionId, socket, msg)
                        if (acceptedPlayerId != null) {
                            boundPlayerId = acceptedPlayerId
                        }
                    }
                    is ClientMessage.SetReady -> {
                        val pid = boundPlayerId ?: continue
                        mutex.withLock {
                            if (!checkSeqLocked(pid, msg.seq)) return@withLock
                            val idx = players.indexOfFirst { it.id == pid }
                            if (idx >= 0) {
                                players[idx] = players[idx].copy(isReady = msg.ready)
                                lastHeartbeatMs[pid] = clock.nowMs()
                                publishAndBroadcastLocked()
                            }
                        }
                    }
                    is ClientMessage.RenameSelf -> {
                        val pid = boundPlayerId ?: continue
                        mutex.withLock {
                            if (!checkSeqLocked(pid, msg.seq)) return@withLock
                            val clean = msg.newName.trim().take(20)
                            val idx = players.indexOfFirst { it.id == pid }
                            if (idx >= 0 && clean.isNotEmpty()) {
                                players[idx] = players[idx].copy(name = clean)
                                lastHeartbeatMs[pid] = clock.nowMs()
                                publishAndBroadcastLocked()
                            }
                        }
                    }
                    is ClientMessage.GameInput -> {
                        val pid = boundPlayerId ?: continue
                        mutex.withLock {
                            val receiveNowMs = clock.nowMs()
                            lastHeartbeatMs[pid] = receiveNowMs
                            val engine = activeEngine
                            val ack = if (phase != RoomPhase.PLAYING || engine == null) {
                                ServerMessage.InputAck(msg.eventId, false, "not_playing")
                            } else {
                                val minValidEventTimeMs = if (selectedMode == GameModeId.DUEL) {
                                    val duelSnap = engine.snapshot(receiveNowMs).duel
                                    if (duelSnap?.phase == DuelBattlePhase.SIGNAL && duelSnap.signalShownAtMs > 0L) {
                                        duelSnap.signalShownAtMs
                                    } else {
                                        null
                                    }
                                } else {
                                    null
                                }
                                val timing = clockSync.validateEventTimestamp(
                                    playerId = pid,
                                    clientSentAtMs = msg.clientSentAtMs,
                                    receiveNowMs = receiveNowMs,
                                    minValidEventTimeMs = minValidEventTimeMs
                                )
                                lastInputTimingByPlayer[pid] = timing

                                val outcome = engine.onPlayerInput(
                                    eventId = msg.eventId,
                                    roundId = msg.roundId,
                                    playerId = pid,
                                    input = msg.input,
                                    nowMs = timing.effectiveTimeMs
                                )
                                if (engine.isFinished()) {
                                    finalizeMatchLocked()
                                } else {
                                    publishAndBroadcastLocked()
                                }
                                ServerMessage.InputAck(
                                    eventId = msg.eventId,
                                    accepted = outcome.accepted,
                                    reason = outcome.reason,
                                    feedbackTag = outcome.feedbackTag
                                )
                            }
                            enqueueToPlayer(pid, ack)
                        }
                    }
                    is ClientMessage.Ping -> {
                        val pid = boundPlayerId
                        val serverNow = clock.nowMs()
                        val pong = ServerMessage.Pong(
                            clientSentAtMs = msg.clientSentAtMs,
                            serverNowMs = serverNow
                        )
                        if (pid != null) {
                            lastHeartbeatMs[pid] = serverNow
                            enqueueToPlayer(pid, pong)
                        } else {
                            runCatching { socket.send(Frame.Text(encodeServerMessage(pong))) }
                        }
                    }
                    is ClientMessage.SyncProbeReply -> {
                        val pid = boundPlayerId ?: continue
                        val receivedAtMs = clock.nowMs()
                        lastHeartbeatMs[pid] = receivedAtMs
                        clockSync.recordProbeReply(
                            playerId = pid,
                            probeId = msg.probeId,
                            echoedServerSentAtMs = msg.serverSentAtMs,
                            clientTimeMs = msg.clientTimeMs,
                            hostReceivedAtMs = receivedAtMs
                        )
                    }
                    is ClientMessage.Leave -> {
                        val pid = boundPlayerId ?: continue
                        handlePlayerDeparture(pid, sessionId, explicitLeave = true)
                        boundPlayerId = null
                        break
                    }
                }
            }
        } catch (_: Exception) {
            // Socket dropped unexpectedly; handled in finally.
        } finally {
            val pid = boundPlayerId
            if (pid != null) {
                handlePlayerDeparture(pid, sessionId, explicitLeave = false)
            }
        }
    }

    private suspend fun processJoinRequest(
        sessionId: String,
        socket: DefaultWebSocketServerSession,
        req: ClientMessage.JoinRequest
    ): String? {
        if (req.protocolVersion != PROTOCOL_VERSION) {
            runCatching {
                socket.send(Frame.Text(encodeServerMessage(ServerMessage.JoinRejected("protocol_mismatch"))))
                socket.close()
            }
            return null
        }

        if (req.roomCode.isNotBlank() && !req.roomCode.equals(roomCode, ignoreCase = true)) {
            runCatching {
                socket.send(Frame.Text(encodeServerMessage(ServerMessage.JoinRejected("invalid_room_code"))))
                socket.close()
            }
            return null
        }

        return mutex.withLock {
            val now = clock.nowMs()
            val pruned = pruneExpiredSessionsLocked(now)
            if (pruned) {
                publishAndBroadcastLocked()
            }

            // Explicit expired-session check: if client presents a reconnectToken that is unknown,
            // removed, from an earlier room, or past sessionExpiryMs, reject explicitly instead of
            // silently creating a duplicate/ghost player identity.
            if (!req.reconnectToken.isNullOrBlank()) {
                val tokenOwner = playerTokens[req.reconnectToken]
                val ownerStillExists = tokenOwner != null && players.any { it.id == tokenOwner }
                if (tokenOwner == null || !ownerStillExists) {
                    scope.launch {
                        runCatching {
                            socket.send(Frame.Text(encodeServerMessage(ServerMessage.JoinRejected("session_expired"))))
                            socket.close()
                        }
                    }
                    return@withLock null
                }
            }

            // Reconnection via session token OR idempotent initial retry via joinRequestId.
            // Prevents duplicate ghost players if an initial JoinAccepted was lost in transit.
            val recoveredToken = when {
                !req.reconnectToken.isNullOrBlank() && playerTokens.containsKey(req.reconnectToken) -> req.reconnectToken
                req.joinRequestId.isNotBlank() -> joinRequestIdToToken[req.joinRequestId]?.takeIf { playerTokens.containsKey(it) }
                else -> null
            }
            val existingPid = recoveredToken?.let { playerTokens[it] }
            if (existingPid != null) {
                val idx = players.indexOfFirst { it.id == existingPid }
                if (idx >= 0) {
                    val current = sessionsByPlayerId[existingPid]
                    val session = if (current != null && current.sessionId == sessionId) {
                        current
                    } else {
                        val next = ClientSession(sessionId, socket, scope)
                        val stale = sessionsByPlayerId.put(existingPid, next)
                        if (stale != null && stale.sessionId != sessionId) {
                            stale.close(CloseReason(CloseReason.Codes.NORMAL, "Replaced by reconnect"))
                        }
                        next
                    }
                    if (req.joinRequestId.isNotBlank()) {
                        joinRequestIdToToken[req.joinRequestId] = recoveredToken
                    }
                    disconnectedAtMs.remove(existingPid)
                    players[idx] = players[idx].copy(status = ConnectionStatus.CONNECTED)
                    lastHeartbeatMs[existingPid] = now
                    activeEngine?.onPlayerReconnected(existingPid, now)
                    val snapshot = buildSnapshotLocked()
                    _roomState.value = snapshot
                    // Enqueue JoinAccepted BEFORE any subsequent StateUpdate can be sent on this session.
                    session.enqueue(
                        encodeServerMessage(
                            ServerMessage.JoinAccepted(
                                playerId = existingPid,
                                sessionToken = recoveredToken,
                                room = snapshot
                            )
                        )
                    )
                    sendSyncProbeLocked(existingPid, session, now)
                    broadcastLocked(snapshot, excludePlayerId = existingPid)
                    return@withLock existingPid
                }
            }

            if (players.size >= PlayerIdentityCatalog.MAX_PLAYERS) {
                scope.launch {
                    runCatching {
                        socket.send(Frame.Text(encodeServerMessage(ServerMessage.JoinRejected("room_full"))))
                        socket.close()
                    }
                }
                return@withLock null
            }

            val usedSlots = players.map { it.slotIndex }.toSet()
            val slot = PlayerIdentityCatalog.nextAvailableSlot(usedSlots) ?: run {
                scope.launch {
                    runCatching {
                        socket.send(Frame.Text(encodeServerMessage(ServerMessage.JoinRejected("room_full"))))
                        socket.close()
                    }
                }
                return@withLock null
            }

            val newPlayerId = "p_${UUID.randomUUID().toString().take(8)}"
            val newToken = UUID.randomUUID().toString()
            val safeName = req.displayName.trim().take(20).ifEmpty { "بازیکن ${players.size + 1}" }

            players.add(
                PlayerIdentity(
                    id = newPlayerId,
                    name = safeName,
                    slotIndex = slot,
                    teamId = 0,
                    isHost = false,
                    isReady = false,
                    status = ConnectionStatus.CONNECTED,
                    orderIndex = players.size
                )
            )
            val newSession = ClientSession(sessionId, socket, scope)
            playerTokens[newToken] = newPlayerId
            if (req.joinRequestId.isNotBlank()) {
                joinRequestIdToToken[req.joinRequestId] = newToken
            }
            sessionsByPlayerId[newPlayerId] = newSession
            lastHeartbeatMs[newPlayerId] = now
            lastClientSeq[newPlayerId] = 0L

            val snapshot = buildSnapshotLocked()
            _roomState.value = snapshot
            // Enqueue JoinAccepted inside mutex so it is strictly the first frame on the new FIFO channel.
            newSession.enqueue(
                encodeServerMessage(
                    ServerMessage.JoinAccepted(
                        playerId = newPlayerId,
                        sessionToken = newToken,
                        room = snapshot
                    )
                )
            )
            sendSyncProbeLocked(newPlayerId, newSession, now)
            broadcastLocked(snapshot, excludePlayerId = newPlayerId)
            newPlayerId
        }
    }

    private suspend fun handlePlayerDeparture(
        playerId: String,
        sessionId: String,
        explicitLeave: Boolean
    ) = mutex.withLock {
        val currentSession = sessionsByPlayerId[playerId]
        // Ignore stale socket close callbacks after a reconnect replaced the session.
        if (currentSession != null && currentSession.sessionId != sessionId) return@withLock
        sessionsByPlayerId.remove(playerId)?.close()
        lastHeartbeatMs.remove(playerId)

        if (explicitLeave && phase == RoomPhase.LOBBY) {
            players.removeAll { it.id == playerId }
            clearTokensForPlayerLocked(playerId)
            disconnectedAtMs.remove(playerId)
            lastClientSeq.remove(playerId)
            clockSync.removePlayer(playerId)
            lastInputTimingByPlayer.remove(playerId)
            reindexPlayersLocked()
        } else {
            val now = clock.nowMs()
            val idx = players.indexOfFirst { it.id == playerId }
            if (idx >= 0) {
                players[idx] = players[idx].copy(status = ConnectionStatus.DISCONNECTED)
                disconnectedAtMs[playerId] = now
            }
            activeEngine?.onPlayerDisconnected(playerId, now)
        }
        publishAndBroadcastLocked()
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                delay(2_500L)
                val now = clock.nowMs()
                mutex.withLock {
                    var changed = pruneExpiredSessionsLocked(now)
                    players.indices.forEach { idx ->
                        val p = players[idx]
                        if (p.isHost || p.status == ConnectionStatus.DISCONNECTED) return@forEach
                        val lastSeen = lastHeartbeatMs[p.id] ?: return@forEach
                        val age = now - lastSeen
                        if (age > 15_000L) {
                            players[idx] = p.copy(status = ConnectionStatus.DISCONNECTED)
                            disconnectedAtMs[p.id] = now
                            activeEngine?.onPlayerDisconnected(p.id, now)
                            changed = true
                        } else if (age > 7_000L && p.status == ConnectionStatus.CONNECTED) {
                            players[idx] = p.copy(status = ConnectionStatus.RECONNECTING)
                            changed = true
                        }
                    }
                    // Periodically issue host-controlled clock sync probes to all active sessions.
                    sessionsByPlayerId.forEach { (pid, session) ->
                        sendSyncProbeLocked(pid, session, now)
                    }
                    if (changed) {
                        publishAndBroadcastLocked()
                    }
                }
            }
        }
    }

    private fun pruneExpiredSessionsLocked(nowMs: Long): Boolean {
        if (sessionExpiryMs <= 0L || disconnectedAtMs.isEmpty()) return false
        val expiredIds = disconnectedAtMs.entries
            .filter { (pid, disconnectedAt) ->
                pid != hostPlayerId && !sessionsByPlayerId.containsKey(pid) && (nowMs - disconnectedAt >= sessionExpiryMs)
            }
            .map { it.key }
            .toSet()
        if (expiredIds.isEmpty()) return false

        expiredIds.forEach { pid ->
            disconnectedAtMs.remove(pid)
            clearTokensForPlayerLocked(pid)
            lastHeartbeatMs.remove(pid)
            lastClientSeq.remove(pid)
            clockSync.removePlayer(pid)
            lastInputTimingByPlayer.remove(pid)
        }
        // In LOBBY, remove expired player slot so it can be reused.
        // During PLAYING/RESULTS, keep player row for scoreboard history while invalidating token.
        val removedFromLobby = if (phase == RoomPhase.LOBBY) {
            players.removeAll { it.id in expiredIds }.also { if (it) reindexPlayersLocked() }
        } else {
            false
        }
        return removedFromLobby
    }

    private fun clearTokensForPlayerLocked(playerId: String) {
        val removedTokens = playerTokens.entries
            .filter { it.value == playerId }
            .map { it.key }
            .toSet()
        removedTokens.forEach { playerTokens.remove(it) }
        joinRequestIdToToken.entries.removeAll { it.value in removedTokens }
    }

    private fun sendSyncProbeLocked(playerId: String, session: ClientSession, nowMs: Long) {
        val probeId = clockSync.issueProbe(playerId, nowMs)
        session.enqueue(
            encodeServerMessage(
                ServerMessage.SyncProbe(
                    probeId = probeId,
                    serverSentAtMs = nowMs
                )
            )
        )
    }

    private fun enqueueToPlayer(playerId: String, message: ServerMessage) {
        sessionsByPlayerId[playerId]?.enqueue(encodeServerMessage(message))
    }

    private fun checkSeqLocked(playerId: String, seq: Long): Boolean {
        val prev = lastClientSeq[playerId] ?: 0L
        if (seq <= prev && seq > 0L) return false
        if (seq > prev) lastClientSeq[playerId] = seq
        return true
    }

    private fun reindexPlayersLocked() {
        players = players.mapIndexed { idx, p -> p.copy(orderIndex = idx) }.toMutableList()
    }

    private fun buildSnapshotLocked(): RoomSnapshot {
        stateVersion += 1L
        val now = clock.nowMs()
        return RoomSnapshot(
            roomId = roomId,
            roomCode = roomCode,
            hostPlayerId = hostPlayerId,
            hostIp = hostIp,
            port = boundPort,
            selectedMode = selectedMode,
            maxPlayers = PlayerIdentityCatalog.MAX_PLAYERS,
            players = players.toList(),
            phase = phase,
            countdownRemainingMs = countdownRemainingMs,
            matchId = currentMatchId,
            modeConfig = modeConfig,
            gameState = activeEngine?.snapshot(now),
            lastResult = lastResult,
            serverTimeMs = now,
            stateVersion = stateVersion
        )
    }

    private suspend fun publishAndBroadcast() = mutex.withLock {
        publishAndBroadcastLocked()
    }

    private fun publishAndBroadcastLocked() {
        val snap = buildSnapshotLocked()
        _roomState.value = snap
        broadcastLocked(snap)
    }

    private fun broadcastLocked(snapshot: RoomSnapshot, excludePlayerId: String? = null) {
        val payload = encodeServerMessage(ServerMessage.StateUpdate(snapshot))
        sessionsByPlayerId.forEach { (pid, session) ->
            if (pid == excludePlayerId) return@forEach
            session.enqueue(payload)
        }
    }

    private fun generateRoomCode(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return buildString {
            repeat(6) { append(alphabet[Random.nextInt(alphabet.length)]) }
        }
    }
}
