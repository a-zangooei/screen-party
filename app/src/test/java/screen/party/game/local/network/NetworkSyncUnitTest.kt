package screen.party.game.local.network

import screen.party.game.local.core.JvmMonotonicClock
import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.RoomPhase
import screen.party.game.local.domain.RoomSnapshot
import screen.party.game.local.network.client.GameWebSocketClient
import screen.party.game.local.network.server.ClockSyncTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkSyncUnitTest {

    private fun makeSnapshot(
        roomId: String = "room_1",
        stateVersion: Long,
        selectedMode: GameModeId = GameModeId.RUSH,
        phase: RoomPhase = RoomPhase.LOBBY
    ): RoomSnapshot = RoomSnapshot(
        roomId = roomId,
        roomCode = "ABC123",
        hostPlayerId = "host_1",
        hostIp = "127.0.0.1",
        port = 8765,
        selectedMode = selectedMode,
        phase = phase,
        stateVersion = stateVersion
    )

    @Test
    fun `clock sync tracker prefers minimum RTT sample and rejects outliers`() {
        val tracker = ClockSyncTracker()
        val p1 = "p1"

        // Noisy high-RTT sample (RTT = 120ms, client clock ahead by +500ms -> offset = -500ms)
        val probe1 = tracker.issueProbe(p1, hostSentAtMs = 1_000L)
        val est1 = tracker.recordProbeReply(
            playerId = p1,
            probeId = probe1,
            echoedServerSentAtMs = 1_000L,
            clientTimeMs = 1_560L,
            hostReceivedAtMs = 1_120L
        )
        assertNotNull(est1)
        assertEquals(120L, est1!!.minRttMs)
        assertEquals(-500L, est1.offsetMs)

        // Cleaner low-RTT sample (RTT = 10ms, offset = -500ms -> host midpoint 2005, client 2505)
        val probe2 = tracker.issueProbe(p1, hostSentAtMs = 2_000L)
        val est2 = tracker.recordProbeReply(
            playerId = p1,
            probeId = probe2,
            echoedServerSentAtMs = 2_000L,
            clientTimeMs = 2_505L,
            hostReceivedAtMs = 2_010L
        )
        assertNotNull(est2)
        assertEquals(10L, est2!!.minRttMs)
        assertEquals(5L, est2.uncertaintyMs)
        assertEquals(-500L, est2.offsetMs)

        // Another noisy sample must NOT overwrite the better min-RTT sample
        val probe3 = tracker.issueProbe(p1, hostSentAtMs = 3_000L)
        val est3 = tracker.recordProbeReply(
            playerId = p1,
            probeId = probe3,
            echoedServerSentAtMs = 3_000L,
            clientTimeMs = 4_000L, // wildly skewed noisy sample
            hostReceivedAtMs = 3_250L
        )
        assertEquals(10L, est3!!.minRttMs)
        assertEquals(-500L, est3.offsetMs)

        // Extreme RTT outlier (> 400ms) is ignored
        val probe4 = tracker.issueProbe(p1, hostSentAtMs = 4_000L)
        val est4 = tracker.recordProbeReply(
            playerId = p1,
            probeId = probe4,
            echoedServerSentAtMs = 4_000L,
            clientTimeMs = 1_000L,
            hostReceivedAtMs = 4_600L
        )
        assertEquals(10L, est4!!.minRttMs)
        assertEquals(-500L, est4.offsetMs)
    }

    @Test
    fun `clock sync tracker rejects forged echoed timestamp and replayed probe`() {
        val tracker = ClockSyncTracker()
        val probeId = tracker.issueProbe("p1", hostSentAtMs = 1_000L)

        // Forged serverSentAtMs
        assertNull(
            tracker.recordProbeReply(
                playerId = "p1",
                probeId = probeId,
                echoedServerSentAtMs = 999L,
                clientTimeMs = 1_005L,
                hostReceivedAtMs = 1_010L
            )
        )

        // Replayed probeId (already consumed)
        assertNull(
            tracker.recordProbeReply(
                playerId = "p1",
                probeId = probeId,
                echoedServerSentAtMs = 1_000L,
                clientTimeMs = 1_005L,
                hostReceivedAtMs = 1_010L
            )
        )
    }

    @Test
    fun `clock sync tracker validates plausible timestamps and rejects implausible ones`() {
        val tracker = ClockSyncTracker()
        val p1 = "p1"

        // Before calibration -> fallback to receive time
        val uncal = tracker.validateEventTimestamp(p1, clientSentAtMs = 5_000L, receiveNowMs = 5_010L)
        assertTrue(uncal.usedFallback)
        assertEquals("no_sync_estimate", uncal.reason)
        assertEquals(5_010L, uncal.effectiveTimeMs)

        // Calibrate: hostSent=1000, hostRecv=1020 (RTT=20ms, midpoint=1010), clientTime=2010 -> offset = -1000
        val probe = tracker.issueProbe(p1, hostSentAtMs = 1_000L)
        tracker.recordProbeReply(p1, probe, echoedServerSentAtMs = 1_000L, clientTimeMs = 2_010L, hostReceivedAtMs = 1_020L)

        // Missing/zero timestamp -> fallback
        val missing = tracker.validateEventTimestamp(p1, clientSentAtMs = 0L, receiveNowMs = 5_000L)
        assertTrue(missing.usedFallback)
        assertEquals("missing_client_timestamp", missing.reason)
        assertEquals(5_000L, missing.effectiveTimeMs)

        // Valid plausible timestamp (clientSent=5990 -> estHost=4990, receive=5000, lag=10ms <= 55ms)
        val valid = tracker.validateEventTimestamp(
            playerId = p1,
            clientSentAtMs = 5_990L,
            receiveNowMs = 5_000L,
            minValidEventTimeMs = 4_900L
        )
        assertFalse(valid.usedFallback)
        assertEquals("validated_offset", valid.reason)
        assertEquals(4_990L, valid.effectiveTimeMs)

        // Future timestamp (clientSent=6200 -> estHost=5200 > 5020)
        val future = tracker.validateEventTimestamp(p1, clientSentAtMs = 6_200L, receiveNowMs = 5_000L)
        assertTrue(future.usedFallback)
        assertEquals("future_timestamp", future.reason)
        assertEquals(5_000L, future.effectiveTimeMs)

        // Implausibly stale timestamp (clientSent=5500 -> estHost=4500, lag=500ms > allowed 55ms)
        val stale = tracker.validateEventTimestamp(p1, clientSentAtMs = 5_500L, receiveNowMs = 5_000L)
        assertTrue(stale.usedFallback)
        assertEquals("stale_timestamp", stale.reason)
        assertEquals(5_000L, stale.effectiveTimeMs)

        // Pre-signal timestamp (within RTT bound of receiveNow, but earlier than signalShownAtMs)
        val beforeSignal = tracker.validateEventTimestamp(
            playerId = p1,
            clientSentAtMs = 5_980L, // estHost = 4980
            receiveNowMs = 5_000L,
            minValidEventTimeMs = 4_990L
        )
        assertTrue(beforeSignal.usedFallback)
        assertEquals("before_signal", beforeSignal.reason)
        assertEquals(5_000L, beforeSignal.effectiveTimeMs)
    }

    @Test
    fun `client rejects stale duplicates and missing versions and resets on new room`() {
        val client = GameWebSocketClient(JvmMonotonicClock())
        try {
            // First snapshot accepted
            assertTrue(client.applyRoomSnapshot(makeSnapshot(roomId = "r1", stateVersion = 5L), isJoinSnapshot = true))
            assertEquals(5L, client.roomState.value?.stateVersion)

            // Duplicate version safely ignored
            assertFalse(client.applyRoomSnapshot(makeSnapshot(roomId = "r1", stateVersion = 5L, selectedMode = GameModeId.ECHO)))
            assertEquals(GameModeId.RUSH, client.roomState.value?.selectedMode)
            assertEquals(1L, client.ignoredDuplicateSnapshotCount())

            // Stale version rejected
            assertFalse(client.applyRoomSnapshot(makeSnapshot(roomId = "r1", stateVersion = 4L, selectedMode = GameModeId.HOLD)))
            assertEquals(5L, client.roomState.value?.stateVersion)
            assertEquals(1L, client.rejectedStaleSnapshotCount())

            // Missing/zero version rejected after versioned state is active
            assertFalse(client.applyRoomSnapshot(makeSnapshot(roomId = "r1", stateVersion = 0L)))
            assertEquals(5L, client.roomState.value?.stateVersion)
            assertEquals(2L, client.rejectedStaleSnapshotCount())

            // Negative version rejected
            assertFalse(client.applyRoomSnapshot(makeSnapshot(roomId = "r1", stateVersion = -2L)))
            assertEquals(5L, client.roomState.value?.stateVersion)
            assertEquals(3L, client.rejectedStaleSnapshotCount())

            // Reconnect snapshot with equal version ignored safely (no regression)
            assertFalse(client.applyRoomSnapshot(makeSnapshot(roomId = "r1", stateVersion = 5L), isJoinSnapshot = true))
            assertEquals(5L, client.roomState.value?.stateVersion)

            // Reconnect snapshot with newer version accepted
            assertTrue(client.applyRoomSnapshot(makeSnapshot(roomId = "r1", stateVersion = 9L, phase = RoomPhase.PLAYING), isJoinSnapshot = true))
            assertEquals(9L, client.roomState.value?.stateVersion)
            assertEquals(RoomPhase.PLAYING, client.roomState.value?.phase)

            // New roomId resets version tracking so version 1 of new room is accepted
            assertTrue(client.applyRoomSnapshot(makeSnapshot(roomId = "r2", stateVersion = 1L, phase = RoomPhase.LOBBY), isJoinSnapshot = true))
            assertEquals("r2", client.roomState.value?.roomId)
            assertEquals(1L, client.roomState.value?.stateVersion)
        } finally {
            client.shutdownScope()
        }
    }
}
