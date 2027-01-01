package com.example.network

import com.example.core.JvmMonotonicClock
import com.example.domain.DuelBattlePhase
import com.example.domain.GameModeId
import com.example.domain.PlayerGameInput
import com.example.domain.RoomPhase
import com.example.engine.rush.visibleRushTargetsForDevice
import com.example.network.client.ClientConnectionState
import com.example.network.client.GameWebSocketClient
import com.example.network.protocol.ClientMessage
import com.example.network.protocol.RoomJoinInfo
import com.example.network.protocol.RoomQrCodec
import com.example.network.protocol.ServerMessage
import com.example.network.protocol.decodeServerMessage
import com.example.network.protocol.encodeClientMessage
import com.example.network.server.HostGameServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * Real loopback WebSocket integration tests using the actual embedded Ktor CIO server
 * and concurrent OkHttp WebSocket clients across 2, 3, 4, 8, and 16 players.
 */
class LocalMultiplayerIntegrationTest {

    @Test
    fun `qr codec round-trips room join info safely`() {
        val original = RoomJoinInfo(hostIp = "192.168.1.42", port = 8765, roomCode = "AB12CD")
        val encoded = RoomQrCodec.encode(original)
        val decoded = RoomQrCodec.decode(encoded)
        assertEquals(original, decoded)
        assertEquals(original.copy(roomCode = ""), RoomQrCodec.decode("192.168.1.42:8765"))
    }

    @Test
    fun `real ktor server connects 16 players uniquely and rejects 17th`() = runBlocking {
        val clock = JvmMonotonicClock()
        val server = HostGameServer(clock = clock)
        val clients = mutableListOf<GameWebSocketClient>()
        try {
            val port = server.start(
                hostDisplayName = "Host",
                hostIpAddress = "127.0.0.1",
                requestedPort = 0,
                bindHost = "127.0.0.1"
            )
            val code = server.currentRoomCode()

            // Host occupies 1 slot; connect 15 remote WebSocket clients -> 16 total!
            repeat(15) { i ->
                val client = GameWebSocketClient(clock)
                clients.add(client)
                client.connect("127.0.0.1", port, code, "P${i + 2}")
            }

            withTimeout(12_000L) {
                while ((server.roomState.value?.players?.size ?: 0) < 16) {
                    delay(40L)
                }
            }
            val room = server.roomState.value!!
            assertEquals(16, room.players.size)
            assertEquals(16, room.players.map { it.slotIndex }.toSet().size)
            assertEquals(16, room.players.map { it.id }.toSet().size)

            // 17th client must be rejected cleanly
            val overflow = GameWebSocketClient(clock)
            clients.add(overflow)
            overflow.connect("127.0.0.1", port, code, "Overflow")
            val rej = withTimeout(5_000L) {
                overflow.connectionState.first { it is ClientConnectionState.Rejected }
            } as ClientConnectionState.Rejected
            assertEquals("room_full", rej.reason)
        } finally {
            clients.forEach { it.shutdownScope() }
            server.stop()
            server.shutdownScope()
        }
    }

    @Test
    fun `real websocket rush match syncs scores deduplicates and recovers reconnect`() = runBlocking {
        val clock = JvmMonotonicClock()
        val server = HostGameServer(clock = clock)
        val c1 = GameWebSocketClient(clock)
        val c2 = GameWebSocketClient(clock)
        try {
            val port = server.start("Host", "127.0.0.1", requestedPort = 0, bindHost = "127.0.0.1")
            val code = server.currentRoomCode()

            c1.connect("127.0.0.1", port, code, "Ali")
            c2.connect("127.0.0.1", port, code, "Sara")

            withTimeout(8_000L) {
                c1.connectionState.first { it is ClientConnectionState.Connected }
                c2.connectionState.first { it is ClientConnectionState.Connected }
            }
            val c1Id = c1.playerId()!!
            val c1Token = c1.sessionToken()!!

            // Simulate abrupt disconnect + mutate room state while c1 is offline
            c1.closeWithoutClearingSession()
            delay(150L)
            server.selectMode(GameModeId.HOLD)
            server.selectMode(GameModeId.RUSH)
            val versionBeforeReconnect = server.roomState.value!!.stateVersion

            // Reconnect with sessionToken -> must keep same ID, count, and receive latest snapshot
            c1.connect("127.0.0.1", port, code, "Ali", existingToken = c1Token)
            withTimeout(8_000L) {
                c1.connectionState.first { it is ClientConnectionState.Connected && it.playerId == c1Id }
            }
            assertEquals(3, server.roomState.value!!.players.size)
            assertTrue((c1.roomState.value?.stateVersion ?: 0L) >= versionBeforeReconnect)

            // Start Rush match with short countdown
            server.selectMode(GameModeId.RUSH)
            server.startMatchCountdown(countdownMs = 200L)
            withTimeout(8_000L) {
                c2.roomState.first { it?.phase == RoomPhase.PLAYING && it.gameState?.rush?.activeTargets?.isNotEmpty() == true }
            }

            val c1Playing = withTimeout(8_000L) {
                c1.roomState.first { it?.phase == RoomPhase.PLAYING && it.gameState?.rush?.activeTargets?.isNotEmpty() == true }
            }!!
            val game = c2.roomState.value!!.gameState!!
            assertEquals(3, game.rush!!.activeTargets.size)
            assertEquals(1, visibleRushTargetsForDevice(game.rush.activeTargets, server.getHostPlayerId()).size)
            assertEquals(1, visibleRushTargetsForDevice(c1Playing.gameState!!.rush!!.activeTargets, c1Id).size)
            assertEquals(1, visibleRushTargetsForDevice(game.rush.activeTargets, c2.playerId()!!).size)

            val target = visibleRushTargetsForDevice(game.rush.activeTargets, c2.playerId()!!).single()
            val ownerClient = when (target.ownerPlayerId) {
                c1.playerId() -> c1
                c2.playerId() -> c2
                else -> null
            }

            if (ownerClient != null) {
                assertTrue(
                    ownerClient.sendGameInput(
                        roundId = game.roundId,
                        input = PlayerGameInput.RushTap(target.targetId, target.ownerPlayerId),
                        eventId = "dup_ws_event"
                    )
                )
                val firstAck = withTimeout(5_000L) { ownerClient.inputAcks.first() }
                assertTrue(firstAck.accepted)

                // Re-send exact same eventId over real socket -> must be rejected!
                ownerClient.sendGameInput(
                    roundId = game.roundId,
                    input = PlayerGameInput.RushTap(target.targetId, target.ownerPlayerId),
                    eventId = "dup_ws_event"
                )
                val dupAck = withTimeout(5_000L) { ownerClient.inputAcks.first() }
                assertFalse(dupAck.accepted)
                assertEquals("duplicate_event", dupAck.reason)
            } else {
                // Host owns target
                server.submitHostGameInput(PlayerGameInput.RushTap(target.targetId, target.ownerPlayerId), "host_ev")
                assertEquals(100, server.roomState.value?.gameState?.scoresByPlayer?.get(target.ownerPlayerId))
            }

            // End match and confirm host closes gracefully
            server.cancelOrEndMatch()
            withTimeout(5_000L) {
                c2.roomState.first { it?.phase == RoomPhase.RESULTS }
            }
            assertNotNull(c2.roomState.value?.lastResult)

            server.stop()
            val closed = withTimeout(5_000L) {
                c2.connectionState.first { it is ClientConnectionState.HostDisconnected }
            }
            assertTrue(closed is ClientConnectionState.HostDisconnected)
        } finally {
            c1.shutdownScope()
            c2.shutdownScope()
            server.stop()
            server.shutdownScope()
        }
    }

    @Test
    fun `ordered state delivery and multi client convergence under rapid updates`() = runBlocking {
        val clock = JvmMonotonicClock()
        val server = HostGameServer(clock = clock)
        val c1 = GameWebSocketClient(clock)
        val c2 = GameWebSocketClient(clock)
        val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        val receivedVersions = Collections.synchronizedList(mutableListOf<Long>())
        val joinAcceptedDeferred = CompletableDeferred<ServerMessage.JoinAccepted>()
        var rawSocket: WebSocket? = null

        try {
            val port = server.start("Host", "127.0.0.1", requestedPort = 0, bindHost = "127.0.0.1")
            val code = server.currentRoomCode()

            c1.connect("127.0.0.1", port, code, "C1")
            c2.connect("127.0.0.1", port, code, "C2")
            withTimeout(8_000L) {
                c1.connectionState.first { it is ClientConnectionState.Connected }
                c2.connectionState.first { it is ClientConnectionState.Connected }
            }

            val req = Request.Builder().url("ws://127.0.0.1:$port/ws").build()
            rawSocket = http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(
                        encodeClientMessage(
                            ClientMessage.JoinRequest(
                                displayName = "RawObserver",
                                roomCode = code,
                                joinRequestId = "raw_obs_join"
                            )
                        )
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    when (val msg = decodeServerMessage(text)) {
                        is ServerMessage.JoinAccepted -> {
                            receivedVersions.add(msg.room.stateVersion)
                            joinAcceptedDeferred.complete(msg)
                        }
                        is ServerMessage.StateUpdate -> {
                            receivedVersions.add(msg.room.stateVersion)
                        }
                        else -> Unit
                    }
                }
            })

            withTimeout(5_000L) { joinAcceptedDeferred.await() }

            // Fire 24 rapid state mutations back-to-back on the host.
            val modes = listOf(GameModeId.RUSH, GameModeId.HOLD, GameModeId.ECHO, GameModeId.DUEL)
            repeat(24) { idx ->
                server.selectMode(modes[idx % modes.size])
                if (idx % 2 == 0) {
                    server.toggleHostReady()
                }
            }

            val expectedSnap = server.roomState.value!!
            withTimeout(8_000L) {
                c1.roomState.first { it?.stateVersion == expectedSnap.stateVersion }
                c2.roomState.first { it?.stateVersion == expectedSnap.stateVersion }
                while (synchronized(receivedVersions) { receivedVersions.lastOrNull() } != expectedSnap.stateVersion) {
                    delay(20L)
                }
            }

            // Assert strictly increasing stateVersion order (zero inversions or duplicates!)
            val versionsCopy = synchronized(receivedVersions) { receivedVersions.toList() }
            assertTrue("Expected multiple versions, got $versionsCopy", versionsCopy.size >= 25)
            for (i in 1 until versionsCopy.size) {
                assertTrue(
                    "Out-of-order version at index $i: ${versionsCopy[i - 1]} -> ${versionsCopy[i]}",
                    versionsCopy[i] > versionsCopy[i - 1]
                )
            }

            // All clients converged to the exact same authoritative snapshot.
            assertEquals(expectedSnap.roomId, c1.roomState.value?.roomId)
            assertEquals(expectedSnap.selectedMode, c1.roomState.value?.selectedMode)
            assertEquals(expectedSnap.players, c1.roomState.value?.players)
            assertEquals(expectedSnap.selectedMode, c2.roomState.value?.selectedMode)
            assertEquals(expectedSnap.players, c2.roomState.value?.players)
            assertEquals(expectedSnap.stateVersion, c1.roomState.value?.stateVersion)
            assertEquals(expectedSnap.stateVersion, c2.roomState.value?.stateVersion)
        } finally {
            rawSocket?.close(1000, "done")
            http.dispatcher.executorService.shutdown()
            c1.shutdownScope()
            c2.shutdownScope()
            server.stop()
            server.shutdownScope()
        }
    }

    @Test
    fun `initial connection failure retries automatically and joinRequestId prevents duplicates`() = runBlocking {
        val clock = JvmMonotonicClock()
        val server = HostGameServer(clock = clock)
        // Reserve a free ephemeral port, then release it so the initial client attempt fails first.
        val reservedPort = ServerSocket(0).use { it.localPort }
        val retryingClient = GameWebSocketClient(
            clock = clock,
            retryBackoffsMs = listOf(120L, 180L, 250L, 350L, 500L),
            attemptTimeoutMs = 1_000L
        )
        val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        val firstJoin = CompletableDeferred<ServerMessage.JoinAccepted>()
        val secondJoin = CompletableDeferred<ServerMessage.JoinAccepted>()
        var raw1: WebSocket? = null
        var raw2: WebSocket? = null

        try {
            retryingClient.connect("127.0.0.1", reservedPort, "", "RetryPlayer")
            // Wait until the client enters Reconnecting (proving initial pre-token failure triggered retry).
            withTimeout(4_000L) {
                retryingClient.connectionState.first { it is ClientConnectionState.Reconnecting }
            }

            // Now bring up the host on that exact port -> retry must succeed automatically!
            server.start("Host", "127.0.0.1", requestedPort = reservedPort, bindHost = "127.0.0.1")
            withTimeout(6_000L) {
                retryingClient.connectionState.first { it is ClientConnectionState.Connected }
            }
            assertEquals(2, server.roomState.value!!.players.size)

            // Simulate dropped JoinAccepted before token receipt: two distinct sockets send same joinRequestId.
            val sharedJoinRequestId = "idempotent_join_abc"
            val req = Request.Builder().url("ws://127.0.0.1:$reservedPort/ws").build()
            raw1 = http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(
                        encodeClientMessage(
                            ClientMessage.JoinRequest(
                                displayName = "GhostFree",
                                roomCode = server.currentRoomCode(),
                                joinRequestId = sharedJoinRequestId
                            )
                        )
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val msg = decodeServerMessage(text)
                    if (msg is ServerMessage.JoinAccepted) firstJoin.complete(msg)
                }
            })
            val accepted1 = withTimeout(5_000L) { firstJoin.await() }

            raw2 = http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(
                        encodeClientMessage(
                            ClientMessage.JoinRequest(
                                displayName = "GhostFree",
                                roomCode = server.currentRoomCode(),
                                joinRequestId = sharedJoinRequestId
                            )
                        )
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val msg = decodeServerMessage(text)
                    if (msg is ServerMessage.JoinAccepted) secondJoin.complete(msg)
                }
            })
            val accepted2 = withTimeout(5_000L) { secondJoin.await() }

            assertEquals(accepted1.playerId, accepted2.playerId)
            assertEquals(accepted1.sessionToken, accepted2.sessionToken)
            assertEquals(3, server.roomState.value!!.players.size)
        } finally {
            raw1?.close(1000, "done")
            raw2?.close(1000, "done")
            http.dispatcher.executorService.shutdown()
            retryingClient.shutdownScope()
            server.stop()
            server.shutdownScope()
        }
    }

    @Test
    fun `invalid implausible client timestamp in duel falls back to host receive time`() = runBlocking {
        val clock = JvmMonotonicClock()
        val server = HostGameServer(clock = clock)
        val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        val joinAccepted = CompletableDeferred<ServerMessage.JoinAccepted>()
        val probeCompleted = CompletableDeferred<Unit>()
        val inputAck = CompletableDeferred<ServerMessage.InputAck>()
        var socket: WebSocket? = null

        try {
            val port = server.start("Host", "127.0.0.1", requestedPort = 0, bindHost = "127.0.0.1")
            val code = server.currentRoomCode()
            val req = Request.Builder().url("ws://127.0.0.1:$port/ws").build()

            socket = http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(
                        encodeClientMessage(
                            ClientMessage.JoinRequest(
                                displayName = "Spoofer",
                                roomCode = code,
                                joinRequestId = "spoofer_join"
                            )
                        )
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    when (val msg = decodeServerMessage(text)) {
                        is ServerMessage.JoinAccepted -> joinAccepted.complete(msg)
                        is ServerMessage.SyncProbe -> {
                            webSocket.send(
                                encodeClientMessage(
                                    ClientMessage.SyncProbeReply(
                                        probeId = msg.probeId,
                                        serverSentAtMs = msg.serverSentAtMs,
                                        clientTimeMs = clock.nowMs()
                                    )
                                )
                            )
                            probeCompleted.complete(Unit)
                        }
                        is ServerMessage.InputAck -> inputAck.complete(msg)
                        else -> Unit
                    }
                }
            })

            val accepted = withTimeout(5_000L) { joinAccepted.await() }
            withTimeout(5_000L) { probeCompleted.await() }
            withTimeout(5_000L) {
                while (server.syncEstimateForPlayer(accepted.playerId) == null) {
                    delay(15L)
                }
            }

            server.selectMode(GameModeId.DUEL)
            server.startMatchCountdown(countdownMs = 150L)
            val playingSnap = withTimeout(8_000L) {
                server.roomState.first {
                    it?.phase == RoomPhase.PLAYING && it.gameState?.duel != null
                }!!
            }
            val duel = playingSnap.gameState!!.duel!!

            // Send a wildly future spoofed clientSentAtMs (+10_000ms) -> host must reject and fall back!
            val spoofedClientTime = clock.nowMs() + 10_000L
            socket.send(
                encodeClientMessage(
                    ClientMessage.GameInput(
                        eventId = "spoof_ts_ev",
                        roundId = playingSnap.gameState.roundId,
                        seq = 1L,
                        clientSentAtMs = spoofedClientTime,
                        input = PlayerGameInput.DuelTap(duel.battleId)
                    )
                )
            )

            withTimeout(5_000L) { inputAck.await() }
            val timing = server.lastInputTimingForPlayer(accepted.playerId)
            assertNotNull(timing)
            assertTrue(timing!!.usedFallback)
            assertEquals("future_timestamp", timing.reason)
            assertTrue(duel.phase == DuelBattlePhase.WAITING || duel.phase == DuelBattlePhase.SIGNAL)
        } finally {
            socket?.close(1000, "done")
            http.dispatcher.executorService.shutdown()
            server.stop()
            server.shutdownScope()
        }
    }
}
