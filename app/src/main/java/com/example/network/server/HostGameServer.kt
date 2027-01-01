package com.example.network.server

import com.example.core.MonotonicClock
import com.example.domain.ConnectionStatus
import com.example.domain.GameModeId
import com.example.domain.MatchResult
import com.example.domain.ModeConfig
import com.example.domain.PlayerGameInput
import com.example.domain.PlayerIdentity
import com.example.domain.PlayerIdentityCatalog
import com.example.domain.RoomPhase
import com.example.domain.RoomSnapshot
import com.example.engine.GameModeEngine
import com.example.engine.GameModeRegistry
import com.example.network.protocol.ClientMessage
import com.example.network.protocol.DEFAULT_SERVER_PORT
import com.example.network.protocol.PROTOCOL_VERSION
import com.example.network.protocol.ServerMessage
import com.example.network.protocol.decodeClientMessage
import com.example.network.protocol.encodeServerMessage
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

/**
 * Authoritative Host WebSocket Server running Ktor CIO embedded engine.
 * Single source of truth for room membership, identities, clock sync, game rules, and scoring.
 */
class HostGameServer(
    private val clock: MonotonicClock,
    private val modeRegistry: GameModeRegistry = GameModeRegistry(),
    private val onMatchFinished: (MatchResult) -> Unit = {}
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var tickJob: Job? = null
    private var countdownJob: Job? = null
    private var watchdogJob: Job? = null

    private val sessionsByPlayerId = ConcurrentHashMap<String, ClientSession>()
    private val playerTokens = ConcurrentHashMap<String, String>() // token -> playerId
    private val lastHeartbeatMs = ConcurrentHashMap<String, Long>()
    private val lastClientSeq = ConcurrentHashMap<String, Long>()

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
        val socket: DefaultWebSocketServerSession
    )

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
            lastHeartbeatMs.clear()
            lastClientSeq.clear()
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

    suspend fun stop() {
        tickJob?.cancel()
        tickJob = null
        countdownJob?.cancel()
        countdownJob = null
        watchdogJob?.cancel()
        watchdogJob = null

        val closingJson = encodeServerMessage(ServerMessage.HostClosing("host_closed"))
        sessionsByPlayerId.values.toList().forEach { session ->
            runCatching {
                session.socket.send(Frame.Text(closingJson))
                session.socket.close(CloseReason(CloseReason.Codes.NORMAL, "Host closed room"))
            }
        }
        sessionsByPlayerId.clear()
        playerTokens.clear()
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
        playerTokens.entries.removeAll { it.value == playerId }
        lastHeartbeatMs.remove(playerId)
        lastClientSeq.remove(playerId)
        activeEngine?.onPlayerDisconnected(playerId, clock.nowMs())
        val session = sessionsByPlayerId.remove(playerId)
        if (session != null) {
            scope.launch {
                runCatching {
                    session.socket.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Removed by host"))
                }
            }
        }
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
                        val acceptResult = processJoinRequest(sessionId, socket, msg)
                        if (acceptResult != null) {
                            boundPlayerId = acceptResult.playerId
                            socket.send(Frame.Text(encodeServerMessage(acceptResult)))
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
                        val ack = mutex.withLock {
                            lastHeartbeatMs[pid] = clock.nowMs()
                            val engine = activeEngine
                            if (phase != RoomPhase.PLAYING || engine == null) {
                                ServerMessage.InputAck(msg.eventId, false, "not_playing")
                            } else {
                                val outcome = engine.onPlayerInput(
                                    eventId = msg.eventId,
                                    roundId = msg.roundId,
                                    playerId = pid,
                                    input = msg.input,
                                    nowMs = clock.nowMs()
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
                        }
                        runCatching { socket.send(Frame.Text(encodeServerMessage(ack))) }
                    }
                    is ClientMessage.Ping -> {
                        val pid = boundPlayerId
                        if (pid != null) {
                            lastHeartbeatMs[pid] = clock.nowMs()
                        }
                        val pong = ServerMessage.Pong(
                            clientSentAtMs = msg.clientSentAtMs,
                            serverNowMs = clock.nowMs()
                        )
                        runCatching { socket.send(Frame.Text(encodeServerMessage(pong))) }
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
    ): ServerMessage.JoinAccepted? {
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
            // Reconnection flow via session token (prevents duplicate ghost identities!)
            val existingPid = req.reconnectToken?.let { playerTokens[it] }
            if (existingPid != null) {
                val idx = players.indexOfFirst { it.id == existingPid }
                if (idx >= 0) {
                    val staleSession = sessionsByPlayerId.put(existingPid, ClientSession(sessionId, socket))
                    if (staleSession != null && staleSession.sessionId != sessionId) {
                        scope.launch {
                            runCatching {
                                staleSession.socket.close(CloseReason(CloseReason.Codes.NORMAL, "Replaced by reconnect"))
                            }
                        }
                    }
                    players[idx] = players[idx].copy(status = ConnectionStatus.CONNECTED)
                    lastHeartbeatMs[existingPid] = clock.nowMs()
                    activeEngine?.onPlayerReconnected(existingPid, clock.nowMs())
                    val snapshot = buildSnapshotLocked()
                    _roomState.value = snapshot
                    broadcastLocked(snapshot, excludePlayerId = existingPid)
                    return@withLock ServerMessage.JoinAccepted(
                        playerId = existingPid,
                        sessionToken = req.reconnectToken,
                        room = snapshot
                    )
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
            playerTokens[newToken] = newPlayerId
            sessionsByPlayerId[newPlayerId] = ClientSession(sessionId, socket)
            lastHeartbeatMs[newPlayerId] = clock.nowMs()
            lastClientSeq[newPlayerId] = 0L

            val snapshot = buildSnapshotLocked()
            _roomState.value = snapshot
            broadcastLocked(snapshot, excludePlayerId = newPlayerId)
            ServerMessage.JoinAccepted(
                playerId = newPlayerId,
                sessionToken = newToken,
                room = snapshot
            )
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
        sessionsByPlayerId.remove(playerId)
        lastHeartbeatMs.remove(playerId)

        if (explicitLeave && phase == RoomPhase.LOBBY) {
            players.removeAll { it.id == playerId }
            playerTokens.entries.removeAll { it.value == playerId }
            reindexPlayersLocked()
        } else {
            val idx = players.indexOfFirst { it.id == playerId }
            if (idx >= 0) {
                players[idx] = players[idx].copy(status = ConnectionStatus.DISCONNECTED)
            }
            activeEngine?.onPlayerDisconnected(playerId, clock.nowMs())
        }
        publishAndBroadcastLocked()
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                delay(4_000L)
                val now = clock.nowMs()
                mutex.withLock {
                    var changed = false
                    players.indices.forEach { idx ->
                        val p = players[idx]
                        if (p.isHost || p.status == ConnectionStatus.DISCONNECTED) return@forEach
                        val lastSeen = lastHeartbeatMs[p.id] ?: return@forEach
                        val age = now - lastSeen
                        if (age > 15_000L) {
                            players[idx] = p.copy(status = ConnectionStatus.DISCONNECTED)
                            activeEngine?.onPlayerDisconnected(p.id, now)
                            changed = true
                        } else if (age > 7_000L && p.status == ConnectionStatus.CONNECTED) {
                            players[idx] = p.copy(status = ConnectionStatus.RECONNECTING)
                            changed = true
                        }
                    }
                    if (changed) {
                        publishAndBroadcastLocked()
                    }
                }
            }
        }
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
            scope.launch {
                runCatching { session.socket.send(Frame.Text(payload)) }
            }
        }
    }

    private fun generateRoomCode(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return buildString {
            repeat(6) { append(alphabet[Random.nextInt(alphabet.length)]) }
        }
    }
}
