package screen.party.game.local.network.client

import screen.party.game.local.core.MonotonicClock
import screen.party.game.local.domain.PlayerGameInput
import screen.party.game.local.domain.RoomSnapshot
import screen.party.game.local.network.protocol.ClientMessage
import screen.party.game.local.network.protocol.ServerMessage
import screen.party.game.local.network.protocol.decodeServerMessage
import screen.party.game.local.network.protocol.encodeClientMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

sealed interface ClientConnectionState {
    data object Idle : ClientConnectionState
    data object Connecting : ClientConnectionState
    data class Connected(val playerId: String, val hostIp: String, val port: Int) : ClientConnectionState
    data class Reconnecting(val attempt: Int, val maxAttempts: Int) : ClientConnectionState
    data class Rejected(val reason: String) : ClientConnectionState
    data class HostDisconnected(val reason: String) : ClientConnectionState
    data class Error(val message: String) : ClientConnectionState
}

/**
 * OkHttp WebSocket client with bounded retry (including pre-token initial joins via
 * idempotent joinRequestId), session token recovery, monotonic stateVersion validation,
 * min-RTT clock offset estimation, and monotonic client sequence numbers.
 */
class GameWebSocketClient(
    private val clock: MonotonicClock,
    private val retryBackoffsMs: List<Long> = DEFAULT_RETRY_BACKOFFS_MS,
    private val attemptTimeoutMs: Long = DEFAULT_ATTEMPT_TIMEOUT_MS
) {
    companion object {
        val DEFAULT_RETRY_BACKOFFS_MS: List<Long> = listOf(250L, 500L, 1_000L, 2_000L, 4_000L)
        const val DEFAULT_ATTEMPT_TIMEOUT_MS: Long = 1_500L
        private const val MAX_CLOCK_SAMPLES: Int = 8
        private const val MAX_VALID_RTT_MS: Long = 400L
    }

    private data class ClientClockSample(
        val rttMs: Long,
        val offsetMs: Long,
        val recordedAtMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // WebSocket stays open
        .pingInterval(10, TimeUnit.SECONDS)
        .build()

    private val seqCounter = AtomicLong(0L)
    private val socketEpoch = AtomicLong(0L)
    private val stateLock = Any()
    private val clockLock = Any()
    private val clockSamples = ArrayDeque<ClientClockSample>()

    @Volatile private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    @Volatile private var manualDisconnect: Boolean = false
    @Volatile private var hostClosedGracefully: Boolean = false
    @Volatile private var everConnected: Boolean = false
    @Volatile private var lastFailureMessage: String? = null
    @Volatile private var activeAttemptOutcome: CompletableDeferred<Boolean>? = null

    private var targetIp: String = ""
    private var targetPort: Int = 8765
    private var targetRoomCode: String = ""
    private var displayName: String = ""
    @Volatile private var sessionToken: String? = null
    @Volatile private var myPlayerId: String? = null
    @Volatile private var joinRequestId: String = ""

    private var currentRoomId: String? = null
    private var lastAcceptedStateVersion: Long = 0L
    @Volatile private var rejectedStaleCount: Long = 0L
    @Volatile private var ignoredDuplicateCount: Long = 0L

    private val _connectionState = MutableStateFlow<ClientConnectionState>(ClientConnectionState.Idle)
    val connectionState: StateFlow<ClientConnectionState> = _connectionState.asStateFlow()

    private val _roomState = MutableStateFlow<RoomSnapshot?>(null)
    val roomState: StateFlow<RoomSnapshot?> = _roomState.asStateFlow()

    private val _inputAcks = MutableSharedFlow<ServerMessage.InputAck>(extraBufferCapacity = 64)
    val inputAcks: SharedFlow<ServerMessage.InputAck> = _inputAcks.asSharedFlow()

    private val _clockOffsetMs = MutableStateFlow(0L)
    val clockOffsetMs: StateFlow<Long> = _clockOffsetMs.asStateFlow()

    fun playerId(): String? = myPlayerId

    fun sessionToken(): String? = sessionToken

    internal fun rejectedStaleSnapshotCount(): Long = rejectedStaleCount

    internal fun ignoredDuplicateSnapshotCount(): Long = ignoredDuplicateCount

    /**
     * Validates and applies an incoming [RoomSnapshot] using monotonic per-room state versions.
     *
     * Rules:
     * - Different `roomId`: treated as a new room; resets version tracking and accepts if `stateVersion >= 0`.
     * - Same `roomId` with `stateVersion <= 0`: rejected if a versioned snapshot (`> 0`) has already been applied.
     * - Same `roomId` with `stateVersion < lastAcceptedStateVersion`: stale snapshot rejected.
     * - Same `roomId` with `stateVersion == lastAcceptedStateVersion`: duplicate safely ignored.
     * - Same `roomId` with `stateVersion > lastAcceptedStateVersion`: accepted and applied.
     *
     * @return true if `_roomState` was updated, false if rejected or ignored as duplicate.
     */
    internal fun applyRoomSnapshot(incoming: RoomSnapshot, isJoinSnapshot: Boolean = false): Boolean {
        synchronized(stateLock) {
            if (incoming.stateVersion < 0L) {
                rejectedStaleCount += 1L
                return false
            }

            if (incoming.roomId != currentRoomId) {
                currentRoomId = incoming.roomId
                lastAcceptedStateVersion = incoming.stateVersion.coerceAtLeast(0L)
                _roomState.value = incoming
                return true
            }

            if (incoming.stateVersion <= 0L) {
                if (lastAcceptedStateVersion > 0L) {
                    rejectedStaleCount += 1L
                    return false
                }
                // Both current and incoming are unversioned (legacy 0): ignore exact duplicates.
                if (_roomState.value == incoming) {
                    ignoredDuplicateCount += 1L
                    return false
                }
                _roomState.value = incoming
                return true
            }

            if (incoming.stateVersion < lastAcceptedStateVersion) {
                rejectedStaleCount += 1L
                return false
            }

            if (incoming.stateVersion == lastAcceptedStateVersion) {
                ignoredDuplicateCount += 1L
                return false
            }

            lastAcceptedStateVersion = incoming.stateVersion
            _roomState.value = incoming
            return true
        }
    }

    fun connect(
        hostIp: String,
        port: Int,
        roomCode: String,
        displayName: String,
        existingToken: String? = null
    ) {
        val nextIp = hostIp.trim()
        val nextRoomCode = roomCode.trim()
        val isFreshTarget = existingToken == null ||
            nextIp != targetIp ||
            port != targetPort ||
            !nextRoomCode.equals(targetRoomCode, ignoreCase = true)

        manualDisconnect = false
        hostClosedGracefully = false
        reconnectJob?.cancel()
        activeAttemptOutcome?.cancel()
        activeAttemptOutcome = null
        targetIp = nextIp
        targetPort = port
        targetRoomCode = nextRoomCode
        this.displayName = displayName.trim()
        sessionToken = existingToken
        lastFailureMessage = null

        if (isFreshTarget) {
            everConnected = false
            joinRequestId = UUID.randomUUID().toString()
            synchronized(stateLock) {
                currentRoomId = null
                lastAcceptedStateVersion = 0L
                rejectedStaleCount = 0L
                ignoredDuplicateCount = 0L
            }
            synchronized(clockLock) {
                clockSamples.clear()
                _clockOffsetMs.value = 0L
            }
            _roomState.value = null
        } else if (joinRequestId.isBlank()) {
            joinRequestId = UUID.randomUUID().toString()
        }

        _connectionState.value = ClientConnectionState.Connecting
        openSocket()
    }

    fun disconnect(sendLeave: Boolean = true) {
        manualDisconnect = true
        socketEpoch.incrementAndGet()
        heartbeatJob?.cancel()
        reconnectJob?.cancel()
        activeAttemptOutcome?.cancel()
        activeAttemptOutcome = null
        val socketToClose = webSocket
        webSocket = null
        if (sendLeave && socketToClose != null) {
            runCatching {
                socketToClose.send(encodeClientMessage(ClientMessage.Leave(nextSeq())))
            }
        }
        runCatching { socketToClose?.close(1000, "Client left") }
        myPlayerId = null
        sessionToken = null
        joinRequestId = ""
        everConnected = false
        lastFailureMessage = null
        synchronized(stateLock) {
            currentRoomId = null
            lastAcceptedStateVersion = 0L
        }
        synchronized(clockLock) {
            clockSamples.clear()
            _clockOffsetMs.value = 0L
        }
        _roomState.value = null
        _connectionState.value = ClientConnectionState.Idle
    }

    fun closeWithoutClearingSession() {
        // Used in tests to simulate an abrupt network drop before reconnect.
        socketEpoch.incrementAndGet()
        heartbeatJob?.cancel()
        val socketToDrop = webSocket
        webSocket = null
        runCatching { socketToDrop?.cancel() }
    }

    fun sendSetReady(ready: Boolean): Boolean =
        send(ClientMessage.SetReady(ready = ready, seq = nextSeq()))

    fun sendRename(newName: String): Boolean =
        send(ClientMessage.RenameSelf(newName = newName, seq = nextSeq()))

    fun sendGameInput(
        roundId: Int,
        input: PlayerGameInput,
        eventId: String = UUID.randomUUID().toString()
    ): Boolean = send(
        ClientMessage.GameInput(
            eventId = eventId,
            roundId = roundId,
            seq = nextSeq(),
            clientSentAtMs = clock.nowMs(),
            input = input
        )
    )

    fun shutdownScope() {
        disconnect(sendLeave = false)
        okHttp.dispatcher.executorService.shutdown()
        scope.cancel()
    }

    private fun openSocket(attemptOutcome: CompletableDeferred<Boolean>? = null) {
        val thisEpoch = socketEpoch.incrementAndGet()
        val previous = webSocket
        webSocket = null
        runCatching { previous?.cancel() }

        val url = "ws://$targetIp:$targetPort/ws"
        val request = Request.Builder().url(url).build()

        val createdSocket = okHttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (thisEpoch != socketEpoch.get()) return
                val joinMsg = ClientMessage.JoinRequest(
                    displayName = displayName,
                    roomCode = targetRoomCode,
                    reconnectToken = sessionToken,
                    clientSentAtMs = clock.nowMs(),
                    joinRequestId = joinRequestId
                )
                webSocket.send(encodeClientMessage(joinMsg))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (thisEpoch != socketEpoch.get()) return
                val msg = decodeServerMessage(text) ?: return
                when (msg) {
                    is ServerMessage.JoinAccepted -> {
                        myPlayerId = msg.playerId
                        sessionToken = msg.sessionToken
                        everConnected = true
                        lastFailureMessage = null
                        applyRoomSnapshot(msg.room, isJoinSnapshot = true)
                        _connectionState.value = ClientConnectionState.Connected(
                            playerId = msg.playerId,
                            hostIp = targetIp,
                            port = targetPort
                        )
                        attemptOutcome?.complete(true)
                        startHeartbeat()
                    }
                    is ServerMessage.JoinRejected -> {
                        manualDisconnect = true
                        heartbeatJob?.cancel()
                        reconnectJob?.cancel()
                        if (msg.reason == "session_expired") {
                            sessionToken = null
                            myPlayerId = null
                            everConnected = false
                        }
                        _connectionState.value = ClientConnectionState.Rejected(msg.reason)
                        attemptOutcome?.complete(false)
                    }
                    is ServerMessage.StateUpdate -> {
                        applyRoomSnapshot(msg.room, isJoinSnapshot = false)
                    }
                    is ServerMessage.InputAck -> {
                        _inputAcks.tryEmit(msg)
                    }
                    is ServerMessage.Pong -> {
                        recordPongSample(msg.clientSentAtMs, msg.serverNowMs, clock.nowMs())
                    }
                    is ServerMessage.SyncProbe -> {
                        send(
                            ClientMessage.SyncProbeReply(
                                probeId = msg.probeId,
                                serverSentAtMs = msg.serverSentAtMs,
                                clientTimeMs = clock.nowMs()
                            )
                        )
                    }
                    is ServerMessage.HostClosing -> {
                        hostClosedGracefully = true
                        manualDisconnect = true
                        heartbeatJob?.cancel()
                        reconnectJob?.cancel()
                        _connectionState.value = ClientConnectionState.HostDisconnected(msg.reason)
                        attemptOutcome?.complete(false)
                    }
                    is ServerMessage.ErrorNotice -> Unit
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (thisEpoch != socketEpoch.get()) return
                heartbeatJob?.cancel()
                attemptOutcome?.complete(false)
                if (!manualDisconnect && !hostClosedGracefully) {
                    scheduleReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (thisEpoch != socketEpoch.get()) return
                heartbeatJob?.cancel()
                lastFailureMessage = t.message ?: "connection_failed"
                attemptOutcome?.complete(false)
                if (manualDisconnect || hostClosedGracefully) return
                // Safe bounded retry even before receiving sessionToken; joinRequestId makes joins idempotent.
                scheduleReconnect()
            }
        })
        if (thisEpoch == socketEpoch.get()) {
            webSocket = createdSocket
        } else {
            runCatching { createdSocket.cancel() }
        }
    }

    private fun recordPongSample(clientSentAtMs: Long, serverNowMs: Long, receivedAtMs: Long) {
        val rtt = receivedAtMs - clientSentAtMs
        if (rtt < 0L || rtt > MAX_VALID_RTT_MS) return
        val estimatedServerNow = serverNowMs + (rtt / 2L)
        val offset = estimatedServerNow - receivedAtMs
        synchronized(clockLock) {
            clockSamples.addLast(ClientClockSample(rttMs = rtt, offsetMs = offset, recordedAtMs = receivedAtMs))
            while (clockSamples.size > MAX_CLOCK_SAMPLES) {
                clockSamples.removeFirst()
            }
            var best: ClientClockSample? = null
            for (sample in clockSamples) {
                if (best == null || sample.rttMs < best.rttMs ||
                    (sample.rttMs == best.rttMs && sample.recordedAtMs >= best.recordedAtMs)
                ) {
                    best = sample
                }
            }
            if (best != null) {
                _clockOffsetMs.value = best.offsetMs
            }
        }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(3_000L)
                send(ClientMessage.Ping(clientSentAtMs = clock.nowMs(), seq = nextSeq()))
            }
        }
    }

    private fun scheduleReconnect() {
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            for ((index, waitMs) in retryBackoffsMs.withIndex()) {
                if (manualDisconnect || hostClosedGracefully) return@launch
                _connectionState.value = ClientConnectionState.Reconnecting(
                    attempt = index + 1,
                    maxAttempts = retryBackoffsMs.size
                )
                delay(waitMs)
                if (manualDisconnect || hostClosedGracefully) return@launch
                val attempt = CompletableDeferred<Boolean>()
                activeAttemptOutcome = attempt
                openSocket(attempt)
                val connected = withTimeoutOrNull(attemptTimeoutMs) { attempt.await() } ?: false
                if (activeAttemptOutcome === attempt) {
                    activeAttemptOutcome = null
                }
                if (connected || _connectionState.value is ClientConnectionState.Connected) return@launch
                if (manualDisconnect || hostClosedGracefully) return@launch
            }
            if (!manualDisconnect && !hostClosedGracefully) {
                if (everConnected) {
                    _connectionState.value = ClientConnectionState.HostDisconnected("reconnect_timeout")
                } else {
                    _connectionState.value = ClientConnectionState.Error(lastFailureMessage ?: "connection_failed")
                }
            }
        }
    }

    private fun send(message: ClientMessage): Boolean {
        val socket = webSocket ?: return false
        return runCatching { socket.send(encodeClientMessage(message)) }.getOrDefault(false)
    }

    private fun nextSeq(): Long = seqCounter.incrementAndGet()
}
