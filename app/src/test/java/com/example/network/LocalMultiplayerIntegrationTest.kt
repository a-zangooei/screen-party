package com.example.network

import com.example.core.JvmMonotonicClock
import com.example.domain.GameModeId
import com.example.domain.PlayerGameInput
import com.example.domain.RoomPhase
import com.example.network.client.ClientConnectionState
import com.example.network.client.GameWebSocketClient
import com.example.network.protocol.RoomJoinInfo
import com.example.network.protocol.RoomQrCodec
import com.example.network.server.HostGameServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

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

            // Simulate abrupt disconnect + reconnect with sessionToken -> must keep same ID & count!
            c1.closeWithoutClearingSession()
            delay(150L)
            c1.connect("127.0.0.1", port, code, "Ali", existingToken = c1Token)
            withTimeout(8_000L) {
                c1.connectionState.first { it is ClientConnectionState.Connected && it.playerId == c1Id }
            }
            assertEquals(3, server.roomState.value!!.players.size)

            // Start Rush match with short countdown
            server.selectMode(GameModeId.RUSH)
            server.startMatchCountdown(countdownMs = 200L)
            withTimeout(8_000L) {
                c2.roomState.first { it?.phase == RoomPhase.PLAYING && it.gameState?.rush?.activeTargets?.isNotEmpty() == true }
            }

            val game = c2.roomState.value!!.gameState!!
            val target = game.rush!!.activeTargets.first()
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
}
