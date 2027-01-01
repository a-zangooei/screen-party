package screen.party.game.local.engine

import screen.party.game.local.core.FakeMonotonicClock
import screen.party.game.local.domain.DurationOption
import screen.party.game.local.domain.ModeConfig
import screen.party.game.local.domain.PlayerGameInput
import screen.party.game.local.domain.PlayerIdentity
import screen.party.game.local.domain.RushConfig
import screen.party.game.local.domain.RushTargetOption
import screen.party.game.local.domain.SpeedOption
import screen.party.game.local.engine.rush.RushEngine
import screen.party.game.local.engine.rush.visibleRushTargetsForDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RushEngineUnitTest {

    private fun makePlayers(count: Int, teamIdFn: (Int) -> Int = { 0 }): List<PlayerIdentity> =
        (0 until count).map { idx ->
            PlayerIdentity(
                id = "p_$idx",
                name = "Player $idx",
                slotIndex = idx,
                teamId = teamIdFn(idx),
                isHost = idx == 0,
                isReady = true,
                orderIndex = idx
            )
        }

    @Test
    fun `scales targets one per connected device and isolates visibility per device`() {
        listOf(2, 3, 4, 8, 16).forEach { count ->
            val clock = FakeMonotonicClock(1_000L)
            val players = makePlayers(count)
            val engine = RushEngine()
            engine.startMatch("m_scale_$count", players, ModeConfig(), clock, seed = 42L)

            val targets = engine.snapshot(clock.nowMs()).rush!!.activeTargets
            assertEquals("Expected one target per device for $count players", count, targets.size)
            assertEquals(
                "No two targets should pile onto the same device",
                count,
                targets.map { it.hostDevicePlayerId }.toSet().size
            )

            // Each device sees strictly its own assigned target.
            players.forEach { p ->
                val visible = visibleRushTargetsForDevice(targets, p.id)
                assertEquals(1, visible.size)
                assertEquals(p.id, visible.single().hostDevicePlayerId)
                assertEquals(p.id, visible.single().ownerPlayerId)
            }
            assertTrue(visibleRushTargetsForDevice(targets, "").isEmpty())
            assertTrue(visibleRushTargetsForDevice(targets, "unknown_device").isEmpty())
        }
    }

    @Test
    fun `own color and different team sizes keep all targets validly tappable and aggregate team scores`() {
        listOf(1, 2, 3, 4, 5).forEach { teamSize ->
            val clock = FakeMonotonicClock(2_000L)
            val totalPlayers = (teamSize * 2).coerceAtMost(10)
            val players = makePlayers(totalPlayers)
            val engine = RushEngine()
            engine.startMatch(
                "m_team_$teamSize",
                players,
                ModeConfig(rush = RushConfig(playersPerTeam = teamSize, target = RushTargetOption.OWN_COLOR)),
                clock,
                seed = 100L + teamSize
            )

            val snap = engine.snapshot(clock.nowMs())
            val targets = snap.rush!!.activeTargets
            assertEquals(totalPlayers, targets.size)

            // Every host device must be able to validly tap its own visible target.
            targets.forEachIndexed { idx, target ->
                val outcome = engine.onPlayerInput(
                    eventId = "team_${teamSize}_$idx",
                    roundId = engine.currentRoundId(),
                    playerId = target.hostDevicePlayerId,
                    input = PlayerGameInput.RushTap(target.targetId, target.ownerPlayerId),
                    nowMs = clock.nowMs()
                )
                assertTrue("Expected hit for teamSize=$teamSize target=$target, got $outcome", outcome.accepted)
            }

            if (teamSize > 1) {
                val after = engine.snapshot(clock.nowMs())
                assertEquals(teamSize * 100, after.scoresByTeam[1])
                assertEquals(teamSize * 100, after.scoresByTeam[2])
            }
        }
    }

    @Test
    fun `other players mode only assigns valid opponents and skips unplayable all-same-team setup`() {
        // Solo OTHER_PLAYERS (4 players) -> owner must always differ from host device
        val clock = FakeMonotonicClock(1_000L)
        val soloPlayers = makePlayers(4)
        val soloEngine = RushEngine()
        soloEngine.startMatch(
            "m_other_solo",
            soloPlayers,
            ModeConfig(rush = RushConfig(playersPerTeam = 1, target = RushTargetOption.OTHER_PLAYERS)),
            clock,
            seed = 7L
        )
        val soloTargets = soloEngine.snapshot(clock.nowMs()).rush!!.activeTargets
        assertEquals(4, soloTargets.size)
        soloTargets.forEach { target ->
            assertTrue(target.ownerPlayerId != target.hostDevicePlayerId)
            val hit = soloEngine.onPlayerInput(
                eventId = "other_hit_${target.targetId}",
                roundId = soloEngine.currentRoundId(),
                playerId = target.hostDevicePlayerId,
                input = PlayerGameInput.RushTap(target.targetId, target.ownerPlayerId),
                nowMs = clock.nowMs()
            )
            assertTrue(hit.accepted)
        }

        // Team OTHER_PLAYERS (2 teams of 2) -> owner must always belong to the opposing team
        val teamEngine = RushEngine()
        teamEngine.startMatch(
            "m_other_team",
            makePlayers(4),
            ModeConfig(rush = RushConfig(playersPerTeam = 2, target = RushTargetOption.OTHER_PLAYERS)),
            clock,
            seed = 9L
        )
        val teamTargets = teamEngine.snapshot(clock.nowMs()).rush!!.activeTargets
        assertEquals(4, teamTargets.size)
        teamTargets.forEach { target ->
            val hostTeam = (target.hostDevicePlayerId.removePrefix("p_").toInt() / 2) + 1
            assertTrue("Target owner team must differ from host team", target.ownerTeamId != hostTeam)
        }

        // All connected players on one single team in OTHER_PLAYERS -> no dead targets generated
        val singleTeamEngine = RushEngine()
        singleTeamEngine.startMatch(
            "m_other_single_team",
            makePlayers(4),
            ModeConfig(rush = RushConfig(playersPerTeam = 5, target = RushTargetOption.OTHER_PLAYERS)),
            clock,
            seed = 11L
        )
        assertTrue(singleTeamEngine.snapshot(clock.nowMs()).rush!!.activeTargets.isEmpty())

        // Single solo player in OTHER_PLAYERS -> no dead target generated
        val onePlayerEngine = RushEngine()
        onePlayerEngine.startMatch(
            "m_other_one_player",
            makePlayers(1),
            ModeConfig(rush = RushConfig(playersPerTeam = 1, target = RushTargetOption.OTHER_PLAYERS)),
            clock,
            seed = 13L
        )
        assertTrue(onePlayerEngine.snapshot(clock.nowMs()).rush!!.activeTargets.isEmpty())
    }

    @Test
    fun `speed and duration settings preserve expected lifetimes and round lengths`() {
        val speeds = listOf(
            SpeedOption.SLOW to 2_400L,
            SpeedOption.NORMAL to 1_600L,
            SpeedOption.FAST to 1_000L
        )
        speeds.forEach { (speed, expectedLifetime) ->
            val clock = FakeMonotonicClock(1_000L)
            val engine = RushEngine()
            engine.startMatch(
                "m_speed_$speed",
                makePlayers(2),
                ModeConfig(rush = RushConfig(speed = speed)),
                clock,
                seed = 3L
            )
            val t = engine.snapshot(clock.nowMs()).rush!!.activeTargets.first()
            assertEquals(expectedLifetime, t.expiresAtMs - t.spawnedAtMs)
        }

        val durations = listOf(
            DurationOption.SHORT to 30_000L,
            DurationOption.NORMAL to 60_000L,
            DurationOption.LONG to 90_000L
        )
        durations.forEach { (duration, expectedMs) ->
            val clock = FakeMonotonicClock(1_000L)
            val engine = RushEngine()
            engine.startMatch(
                "m_dur_$duration",
                makePlayers(2),
                ModeConfig(rush = RushConfig(duration = duration)),
                clock,
                seed = 5L
            )
            assertEquals(expectedMs, engine.snapshot(clock.nowMs()).durationMs)
        }
    }

    @Test
    fun `handles simultaneous taps duplicate events wrong device and claim feedback disappearance timing`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(4)
        val engine = RushEngine()
        engine.startMatch(
            "m_simul",
            players,
            ModeConfig(rush = RushConfig(playersPerTeam = 2, target = RushTargetOption.OWN_COLOR)),
            clock,
            seed = 21L
        )
        val target = engine.snapshot(clock.nowMs()).rush!!.activeTargets.first()
        val hostId = target.hostDevicePlayerId
        val hostTeam = (hostId.removePrefix("p_").toInt() / 2) + 1
        val teammate = players.first { it.id != hostId && (it.orderIndex / 2) + 1 == hostTeam }

        // Valid teammate tap sent from the WRONG device must be rejected.
        val wrongDevice = engine.onPlayerInput(
            eventId = "wrong_dev",
            roundId = engine.currentRoundId(),
            playerId = teammate.id,
            input = PlayerGameInput.RushTap(target.targetId, target.ownerPlayerId),
            nowMs = clock.nowMs()
        )
        assertFalse(wrongDevice.accepted)
        assertEquals("wrong_device", wrongDevice.reason)

        // Claim late in the target's lifetime (at +900ms of 1600ms) -> feedback still lasts CLAIM_FEEDBACK_MS (250ms)!
        val claimTime = clock.nowMs() + 900L
        clock.set(claimTime)
        val hit = engine.onPlayerInput(
            eventId = "hit_ev",
            roundId = engine.currentRoundId(),
            playerId = hostId,
            input = PlayerGameInput.RushTap(target.targetId, target.ownerPlayerId),
            nowMs = claimTime
        )
        assertTrue(hit.accepted)

        // Duplicate eventId rejected.
        val dup = engine.onPlayerInput(
            eventId = "hit_ev",
            roundId = engine.currentRoundId(),
            playerId = hostId,
            input = PlayerGameInput.RushTap(target.targetId, target.ownerPlayerId),
            nowMs = claimTime
        )
        assertFalse(dup.accepted)
        assertEquals("duplicate_event", dup.reason)

        // Simultaneous second distinct tap on the same target rejected.
        val secondClaim = engine.onPlayerInput(
            eventId = "hit_ev_2",
            roundId = engine.currentRoundId(),
            playerId = hostId,
            input = PlayerGameInput.RushTap(target.targetId, target.ownerPlayerId),
            nowMs = claimTime
        )
        assertFalse(secondClaim.accepted)
        assertEquals("already_claimed", secondClaim.reason)

        // Still visible at claimTime + 249ms.
        clock.set(claimTime + RushEngine.CLAIM_FEEDBACK_MS - 1L)
        assertFalse(engine.onTick(clock.nowMs()))
        assertTrue(engine.snapshot(clock.nowMs()).rush!!.activeTargets.any { it.targetId == target.targetId })

        // Disappears and refills at claimTime + 250ms.
        clock.set(claimTime + RushEngine.CLAIM_FEEDBACK_MS)
        assertTrue(engine.onTick(clock.nowMs()))
        val afterTargets = engine.snapshot(clock.nowMs()).rush!!.activeTargets
        assertFalse(afterTargets.any { it.targetId == target.targetId })
        assertEquals(1, visibleRushTargetsForDevice(afterTargets, hostId).size)
        assertEquals(100, engine.snapshot(clock.nowMs()).scoresByPlayer[hostId])
    }

    @Test
    fun `disconnect removes hosted owned and orphaned targets and reconnect preserves identity`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(2)
        val engine = RushEngine()
        engine.startMatch(
            "m_disc_other",
            players,
            ModeConfig(rush = RushConfig(playersPerTeam = 1, target = RushTargetOption.OTHER_PLAYERS)),
            clock,
            seed = 33L
        )
        assertEquals(2, engine.snapshot(clock.nowMs()).rush!!.activeTargets.size)

        // Score a point for p_0 first so we verify score persistence across reconnect.
        val p0Target = visibleRushTargetsForDevice(
            engine.snapshot(clock.nowMs()).rush!!.activeTargets,
            "p_0"
        ).single()
        assertTrue(
            engine.onPlayerInput(
                "score_p0",
                engine.currentRoundId(),
                "p_0",
                PlayerGameInput.RushTap(p0Target.targetId, p0Target.ownerPlayerId),
                clock.nowMs()
            ).accepted
        )

        // p_1 disconnects -> p_1's hosted target disappears immediately, zero unclaimed targets remain.
        // p_0's already-claimed feedback tile remains only until CLAIM_FEEDBACK_MS elapses.
        engine.onPlayerDisconnected("p_1", clock.nowMs() + 50L)
        val rightAfterDisconnect = engine.snapshot(clock.nowMs() + 50L).rush!!.activeTargets
        assertTrue(rightAfterDisconnect.none { it.hostDevicePlayerId == "p_1" })
        assertTrue(rightAfterDisconnect.none { it.claimedByPlayerId == null })

        // Disconnected player cannot submit taps.
        val discTap = engine.onPlayerInput(
            "disc_tap",
            engine.currentRoundId(),
            "p_1",
            PlayerGameInput.RushTap(p0Target.targetId, p0Target.ownerPlayerId),
            clock.nowMs() + 60L
        )
        assertFalse(discTap.accepted)
        assertEquals("player_disconnected", discTap.reason)

        // Advance past CLAIM_FEEDBACK_MS while p_1 is offline -> claimed tile clears and NO unplayable target spawns.
        clock.advanceBy(RushEngine.CLAIM_FEEDBACK_MS + 100L)
        engine.onTick(clock.nowMs())
        assertTrue(engine.snapshot(clock.nowMs()).rush!!.activeTargets.isEmpty())

        // p_1 reconnects -> identity & p_0 score preserved, valid targets refill immediately.
        engine.onPlayerReconnected("p_1", clock.nowMs())
        val afterReconnect = engine.snapshot(clock.nowMs())
        assertEquals(100, afterReconnect.scoresByPlayer["p_0"])
        assertEquals(2, afterReconnect.rush!!.activeTargets.size)
        assertEquals(1, visibleRushTargetsForDevice(afterReconnect.rush.activeTargets, "p_0").size)
        assertEquals(1, visibleRushTargetsForDevice(afterReconnect.rush.activeTargets, "p_1").size)
    }
}
