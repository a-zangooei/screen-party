package com.example.network.client

import com.example.core.MonotonicClock
import com.example.domain.PlayerGameInput
import com.example.domain.RoomSnapshot
import com.example.network.protocol.ClientMessage
import com.example.network.protocol.ServerMessage
import com.example.network.protocol.decodeServerMessage
import com.example.network.protocol.encodeClientMessage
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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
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
 * OkHttp WebSocket client with bounded exponential retry, session token recovery,
 * NTP-style clock offset estimation, and monotonic client sequence numbers.
 */
class GameWebSocketClient(
    private val clock: MonotonicClock
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // WebSocket stays open
        .pingInterval(10, TimeUnit.SECONDS)
        .build()

    private val seqCounter = AtomicLong(0L)
    private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var manualDisconnect: Boolean = false
    private var hostClosedGracefully: Boolean = false

    private var targetIp: String = ""
    private var targetPort: Int = 8765
    private var targetRoomCode: String = ""
    private var displayName: String = ""
    private var sessionToken: String? = null
    private var myPlayerId: String? = null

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

    fun connect(
        hostIp: String,
        port: Int,
        roomCode: String,
        displayName: String,
        existingToken: String? = null
    ) {
        manualDisconnect = false
        hostClosedGracefully = false
        reconnectJob?.cancel()
        targetIp = hostIp.trim()
        targetPort = port
        targetRoomCode = roomCode.trim()
        this.displayName = displayName.trim()
        sessionToken = existingToken
        _connectionState.value = ClientConnectionState.Connecting
        openSocket()
    }

    fun disconnect(sendLeave: Boolean = true) {
        manualDisconnect = true
        heartbeatJob?.cancel()
        reconnectJob?.cancel()
        if (sendLeave) {
            runCatching {
                webSocket?.send(encodeClientMessage(ClientMessage.Leave(nextSeq())))
            }
        }
        runCatching { webSocket?.close(1000, "Client left") }
        webSocket = null
        myPlayerId = null
        sessionToken = null
        _roomState.value = null
        _connectionState.value = ClientConnectionState.Idle
    }

    fun closeWithoutClearingSession() {
        // Used in tests to simulate an abrupt network drop before reconnect.
        heartbeatJob?.cancel()
        runCatching { webSocket?.cancel() }
        webSocket = null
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

    private fun openSocket() {
        runCatching { webSocket?.cancel() }
        val url = "ws://$targetIp:$targetPort/ws"
        val request = Request.Builder().url(url).build()

        webSocket = okHttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val joinMsg = ClientMessage.JoinRequest(
                    displayName = displayName,
                    roomCode = targetRoomCode,
                    reconnectToken = sessionToken,
                    clientSentAtMs = clock.nowMs()
                )
                webSocket.send(encodeClientMessage(joinMsg))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = decodeServerMessage(text) ?: return
                when (msg) {
                    is ServerMessage.JoinAccepted -> {
                        myPlayerId = msg.playerId
                        sessionToken = msg.sessionToken
                        _roomState.value = msg.room
                        _connectionState.value = ClientConnectionState.Connected(
                            playerId = msg.playerId,
                            hostIp = targetIp,
                            port = targetPort
                        )
                        startHeartbeat()
                    }
                    is ServerMessage.JoinRejected -> {
                        manualDisconnect = true
                        _connectionState.value = ClientConnectionState.Rejected(msg.reason)
                    }
                    is ServerMessage.StateUpdate -> {
                        _roomState.value = msg.room
                    }
                    is ServerMessage.InputAck -> {
                        _inputAcks.tryEmit(msg)
                    }
                    is ServerMessage.Pong -> {
                        val now = clock.nowMs()
                        val rtt = (now - msg.clientSentAtMs).coerceAtLeast(0L)
                        val estimatedServerNow = msg.serverNowMs + (rtt / 2L)
                        _clockOffsetMs.value = estimatedServerNow - now
                    }
                    is ServerMessage.HostClosing -> {
                        hostClosedGracefully = true
                        manualDisconnect = true
                        heartbeatJob?.cancel()
                        _connectionState.value = ClientConnectionState.HostDisconnected(msg.reason)
                    }
                    is ServerMessage.ErrorNotice -> Unit
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                heartbeatJob?.cancel()
                if (!manualDisconnect && !hostClosedGracefully) {
                    scheduleReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                heartbeatJob?.cancel()
                if (manualDisconnect || hostClosedGracefully) return
                if (sessionToken != null) {
                    scheduleReconnect()
                } else {
                    _connectionState.value = ClientConnectionState.Error(t.message ?: "connection_failed")
                }
            }
        })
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
        val backoffs = listOf(250L, 500L, 1_000L, 2_000L, 4_000L)
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            for ((index, waitMs) in backoffs.withIndex()) {
                if (manualDisconnect || hostClosedGracefully) return@launch
                _connectionState.value = ClientConnectionState.Reconnecting(
                    attempt = index + 1,
                    maxAttempts = backoffs.size
                )
                delay(waitMs)
                if (manualDisconnect || hostClosedGracefully) return@launch
                openSocket()
                delay(1_200L)
                if (_connectionState.value is ClientConnectionState.Connected) return@launch
            }
            if (!manualDisconnect) {
                _connectionState.value = ClientConnectionState.HostDisconnected("reconnect_timeout")
            }
        }
    }

    private fun send(message: ClientMessage): Boolean {
        val socket = webSocket ?: return false
        return runCatching { socket.send(encodeClientMessage(message)) }.getOrDefault(false)
    }

    private fun nextSeq(): Long = seqCounter.incrementAndGet()
}
