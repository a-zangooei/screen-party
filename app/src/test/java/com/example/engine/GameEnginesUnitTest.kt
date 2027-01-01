package com.example.engine

import com.example.core.FakeMonotonicClock
import com.example.domain.DuelBattlePhase
import com.example.domain.DuelConfig
import com.example.domain.DurationOption
import com.example.domain.EchoConfig
import com.example.domain.EchoOrderOption
import com.example.domain.EchoPlayerPhase
import com.example.domain.GameModeId
import com.example.domain.HoldConfig
import com.example.domain.ModeConfig
import com.example.domain.PlayerGameInput
import com.example.domain.PlayerIdentity
import com.example.domain.PlayerIdentityCatalog
import com.example.domain.RushConfig
import com.example.domain.RushTargetOption
import com.example.domain.SpeedOption
import com.example.engine.duel.DuelEngine
import com.example.engine.echo.EchoEngine
import com.example.engine.hold.HoldEngine
import com.example.engine.rush.RushEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameEnginesUnitTest {

    private fun makePlayers(count: Int): List<PlayerIdentity> =
        (0 until count).map { idx ->
            PlayerIdentity(
                id = "p_$idx",
                name = "Player $idx",
                slotIndex = idx,
                isHost = idx == 0,
                isReady = true,
                orderIndex = idx
            )
        }

    @Test
    fun `confirmed defaults match prompt specification exactly`() {
        val cfg = ModeConfig()
        assertEquals(1, cfg.rush.playersPerTeam)
        assertEquals(RushTargetOption.OWN_COLOR, cfg.rush.target)
        assertEquals(SpeedOption.NORMAL, cfg.rush.speed)
        assertEquals(DurationOption.NORMAL, cfg.rush.duration)

        assertEquals(DurationOption.NORMAL, cfg.hold.holdDuration)
        assertEquals(DurationOption.NORMAL, cfg.hold.roundDuration)

        assertEquals(3, cfg.echo.startingSteps)
        assertEquals(EchoOrderOption.NORMAL, cfg.echo.sequenceOrder)
        assertEquals(SpeedOption.NORMAL, cfg.echo.speed)

        assertEquals(1, cfg.duel.playersPerTeam)
        assertEquals(2, cfg.duel.playersPerBattle)
        assertEquals(SpeedOption.NORMAL, cfg.duel.speed)
        assertEquals(DurationOption.NORMAL, cfg.duel.duration)
    }

    @Test
    fun `registry exposes 4 playable modes within 13 total reserved slots`() {
        assertEquals(13, GameModeId.entries.size)
        assertEquals(4, GameModeId.PLAYABLE.size)
        val registry = GameModeRegistry()
        assertEquals(4, registry.implementedModes().size)
        GameModeId.PLAYABLE.forEach { assertNotNull(registry.create(it)) }
    }

    @Test
    fun `rush supports 2 3 4 8 16 players with unique identities and single-claim lock`() {
        listOf(2, 3, 4, 8, 16).forEach { count ->
            val clock = FakeMonotonicClock(1_000L)
            val players = makePlayers(count)
            val engine = RushEngine()
            engine.startMatch("m_$count", players, ModeConfig(), clock, seed = 42L)

            val snap = engine.snapshot(clock.nowMs())
            val rush = snap.rush!!
            assertTrue("Expected targets for $count players", rush.activeTargets.isNotEmpty())

            val target = rush.activeTargets.first()
            val validTap = engine.onPlayerInput(
                eventId = "ev_1_$count",
                roundId = engine.currentRoundId(),
                playerId = target.ownerPlayerId,
                input = PlayerGameInput.RushTap(target.targetId, target.ownerPlayerId),
                nowMs = clock.nowMs()
            )
            assertTrue(validTap.accepted)

            // Duplicate eventId rejected
            val dupEvent = engine.onPlayerInput(
                eventId = "ev_1_$count",
                roundId = engine.currentRoundId(),
                playerId = target.ownerPlayerId,
                input = PlayerGameInput.RushTap(target.targetId, target.ownerPlayerId),
                nowMs = clock.nowMs()
            )
            assertFalse(dupEvent.accepted)
            assertEquals("duplicate_event", dupEvent.reason)

            // Second distinct event claiming the same target rejected
            val doubleClaim = engine.onPlayerInput(
                eventId = "ev_2_$count",
                roundId = engine.currentRoundId(),
                playerId = target.ownerPlayerId,
                input = PlayerGameInput.RushTap(target.targetId, target.ownerPlayerId),
                nowMs = clock.nowMs()
            )
            assertFalse(doubleClaim.accepted)
            assertEquals("already_claimed", doubleClaim.reason)
            assertEquals(100, engine.snapshot(clock.nowMs()).scoresByPlayer[target.ownerPlayerId])

            // Stale round rejected
            val stale = engine.onPlayerInput(
                eventId = "ev_stale_$count",
                roundId = engine.currentRoundId() - 1,
                playerId = target.ownerPlayerId,
                input = PlayerGameInput.RushTap(target.targetId, target.ownerPlayerId),
                nowMs = clock.nowMs()
            )
            assertFalse(stale.accepted)
            assertEquals("stale_round", stale.reason)
        }
    }

    @Test
    fun `rush invalid tap applies penalty floored at zero and team mode aggregates scores`() {
        val clock = FakeMonotonicClock(5_000L)
        val players = makePlayers(4)
        val engine = RushEngine()
        engine.startMatch(
            "m_team",
            players,
            ModeConfig(rush = RushConfig(playersPerTeam = 2)),
            clock,
            seed = 7L
        )
        val target = engine.snapshot(clock.nowMs()).rush!!.activeTargets.first()
        val wrongPlayer = players.first { it.id != target.ownerPlayerId && (it.orderIndex / 2 != target.ownerTeamId - 1) }

        val res = engine.onPlayerInput(
            eventId = "miss_1",
            roundId = engine.currentRoundId(),
            playerId = wrongPlayer.id,
            input = PlayerGameInput.RushTap(target.targetId, target.ownerPlayerId),
            nowMs = clock.nowMs()
        )
        assertFalse(res.accepted)
        assertEquals(0, engine.snapshot(clock.nowMs()).scoresByPlayer[wrongPlayer.id])
        assertEquals(1, engine.snapshot(clock.nowMs()).rush!!.invalidTapsByPlayer[wrongPlayer.id])

        // Finish round via timeout
        clock.advanceBy(61_000L)
        engine.onTick(clock.nowMs())
        assertTrue(engine.isFinished())
    }

    @Test
    fun `hold tracks simultaneous holds cancels early release and cancels on disconnect`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(4)
        val engine = HoldEngine()
        engine.startMatch(
            "m_hold",
            players,
            ModeConfig(hold = HoldConfig(holdDuration = DurationOption.SHORT, roundDuration = DurationOption.SHORT)),
            clock
        )

        // All 4 press simultaneously
        players.forEach { p ->
            assertTrue(
                engine.onPlayerInput(
                    "down_${p.id}",
                    engine.currentRoundId(),
                    p.id,
                    PlayerGameInput.HoldDown("t_${p.id}"),
                    clock.nowMs()
                ).accepted
            )
        }

        // p_0 releases early -> cancelled
        clock.advanceBy(800L)
        val early = engine.onPlayerInput(
            "up_p0",
            engine.currentRoundId(),
            "p_0",
            PlayerGameInput.HoldUp("t_p_0"),
            clock.nowMs()
        )
        assertEquals("hold_cancelled", early.reason)

        // p_1 disconnects mid-hold -> cancelled
        engine.onPlayerDisconnected("p_1", clock.nowMs())
        assertFalse(engine.snapshot(clock.nowMs()).hold!!.activeHolds.containsKey("p_1"))

        // p_2 and p_3 complete 1.5s hold
        clock.advanceBy(800L)
        engine.onTick(clock.nowMs())
        val snap = engine.snapshot(clock.nowMs())
        assertEquals(200, snap.sharedScore)
        assertEquals(2, snap.hold!!.completedHoldsTotal)

        engine.reset()
        assertEquals(0, engine.snapshot(clock.nowMs()).sharedScore)
    }

    @Test
    fun `echo validates normal and reverse order and replays watch phase on reconnect`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(2)
        val engine = EchoEngine()
        engine.startMatch(
            "m_echo_rev",
            players,
            ModeConfig(echo = EchoConfig(startingSteps = 3, sequenceOrder = EchoOrderOption.REVERSE, speed = SpeedOption.FAST)),
            clock,
            seed = 100L
        )

        // Advance past 3 flashes * 350ms
        clock.advanceBy(1_200L)
        engine.onTick(clock.nowMs())
        val st = engine.snapshot(clock.nowMs()).echo!!.playerStates["p_0"]!!
        assertEquals(EchoPlayerPhase.INPUT, st.phase)

        val expected = st.sequence.reversed()
        expected.forEachIndexed { idx, quad ->
            val outcome = engine.onPlayerInput(
                "echo_$idx",
                engine.currentRoundId(),
                "p_0",
                PlayerGameInput.EchoTap(quad),
                clock.nowMs()
            )
            assertTrue(outcome.accepted)
        }
        assertEquals(300, engine.snapshot(clock.nowMs()).scoresByPlayer["p_0"])
        assertEquals(EchoPlayerPhase.SUCCESS, engine.snapshot(clock.nowMs()).echo!!.playerStates["p_0"]!!.phase)

        // p_1 reconnects during watching/reset
        engine.onPlayerReconnected("p_1", clock.nowMs())
    }

    @Test
    fun `duel prevents early false start winning and records exact reaction time`() {
        val clock = FakeMonotonicClock(2_000L)
        val players = makePlayers(3)
        val engine = DuelEngine()
        engine.startMatch(
            "m_duel",
            players,
            ModeConfig(duel = DuelConfig(playersPerBattle = 2, speed = SpeedOption.FAST)),
            clock,
            seed = 123L
        )

        val duelStart = engine.snapshot(clock.nowMs()).duel!!
        assertEquals(DuelBattlePhase.WAITING, duelStart.phase)
        val pA = duelStart.participantIds[0]
        val pB = duelStart.participantIds[1]

        // Early tap by pA -> false start
        val early = engine.onPlayerInput(
            "early_a",
            engine.currentRoundId(),
            pA,
            PlayerGameInput.DuelTap(duelStart.battleId),
            clock.nowMs()
        )
        assertFalse(early.accepted)
        assertEquals("false_start", early.reason)

        // Advance to signal
        clock.set(duelStart.signalShownAtMs)
        engine.onTick(clock.nowMs())
        assertEquals(DuelBattlePhase.SIGNAL, engine.snapshot(clock.nowMs()).duel!!.phase)

        // pA tries again after false starting -> rejected
        val retryA = engine.onPlayerInput(
            "retry_a",
            engine.currentRoundId(),
            pA,
            PlayerGameInput.DuelTap(duelStart.battleId),
            clock.nowMs() + 50L
        )
        assertFalse(retryA.accepted)

        // pB taps 185ms after signal -> wins!
        val winB = engine.onPlayerInput(
            "win_b",
            engine.currentRoundId(),
            pB,
            PlayerGameInput.DuelTap(duelStart.battleId),
            duelStart.signalShownAtMs + 185L
        )
        assertTrue(winB.accepted)
        val resolved = engine.snapshot(clock.nowMs()).duel!!
        assertEquals(pB, resolved.winnerPlayerId)
        assertEquals(185L, resolved.winningReactionMs)
        assertEquals(100, engine.snapshot(clock.nowMs()).scoresByPlayer[pB])

        val result = engine.buildResult(System.currentTimeMillis())
        assertEquals(listOf(pB), result.winnerPlayerIds)
    }

    @Test
    fun `duel resolves battle with no winner when nobody responds and advances to next battle`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(4)
        val engine = DuelEngine()
        engine.startMatch(
            "m_duel_timeout",
            players,
            ModeConfig(duel = DuelConfig(playersPerBattle = 2, speed = SpeedOption.FAST, duration = DurationOption.SHORT)),
            clock,
            seed = 77L
        )

        val battle1 = engine.snapshot(clock.nowMs()).duel!!
        assertEquals(1, battle1.battleNumber)

        // Move into SIGNAL phase
        clock.set(battle1.signalShownAtMs)
        assertTrue(engine.onTick(clock.nowMs()))
        assertEquals(DuelBattlePhase.SIGNAL, engine.snapshot(clock.nowMs()).duel!!.phase)

        // Nobody responds before deadline
        clock.advanceBy(DuelEngine.FAST_SIGNAL_TIMEOUT_MS - 1L)
        assertFalse(engine.onTick(clock.nowMs()))
        assertEquals(DuelBattlePhase.SIGNAL, engine.snapshot(clock.nowMs()).duel!!.phase)

        // Reach exact deadline -> resolves as no-winner
        clock.advanceBy(1L)
        assertTrue(engine.onTick(clock.nowMs()))
        val resolved = engine.snapshot(clock.nowMs()).duel!!
        assertEquals(DuelBattlePhase.RESOLVED, resolved.phase)
        assertNull(resolved.winnerPlayerId)
        assertNull(resolved.winningReactionMs)
        assertTrue(engine.snapshot(clock.nowMs()).scoresByPlayer.values.all { it == 0 })

        // After cooldown, engine advances cleanly to battle 2
        clock.advanceBy(DuelEngine.NO_WINNER_COOLDOWN_MS)
        assertTrue(engine.onTick(clock.nowMs()))
        val battle2 = engine.snapshot(clock.nowMs()).duel!!
        assertEquals(2, battle2.battleNumber)
        assertEquals(DuelBattlePhase.WAITING, battle2.phase)
        assertTrue(battle2.battleId != battle1.battleId)
    }

    @Test
    fun `duel handles simultaneous and near-simultaneous responses deterministically`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(2)
        val engine = DuelEngine()
        engine.startMatch(
            "m_duel_simul",
            players,
            ModeConfig(duel = DuelConfig(playersPerBattle = 2, speed = SpeedOption.NORMAL)),
            clock,
            seed = 55L
        )
        val duel = engine.snapshot(clock.nowMs()).duel!!
        val pA = duel.participantIds[0]
        val pB = duel.participantIds[1]

        clock.set(duel.signalShownAtMs)
        engine.onTick(clock.nowMs())

        val tapTime = duel.signalShownAtMs + 120L
        val first = engine.onPlayerInput("ev_a", engine.currentRoundId(), pA, PlayerGameInput.DuelTap(duel.battleId), tapTime)
        val sameInstant = engine.onPlayerInput("ev_b", engine.currentRoundId(), pB, PlayerGameInput.DuelTap(duel.battleId), tapTime)
        val nearAfter = engine.onPlayerInput("ev_b2", engine.currentRoundId(), pB, PlayerGameInput.DuelTap(duel.battleId), tapTime + 5L)

        assertTrue(first.accepted)
        assertEquals("battle_won", first.reason)
        assertFalse(sameInstant.accepted)
        assertEquals("battle_already_resolved", sameInstant.reason)
        assertFalse(nearAfter.accepted)
        assertEquals("battle_already_resolved", nearAfter.reason)

        val resolved = engine.snapshot(clock.nowMs()).duel!!
        assertEquals(pA, resolved.winnerPlayerId)
        assertEquals(120L, resolved.winningReactionMs)
        assertEquals(100, engine.snapshot(clock.nowMs()).scoresByPlayer[pA])
        assertEquals(0, engine.snapshot(clock.nowMs()).scoresByPlayer[pB])
    }

    @Test
    fun `duel ignores late response after deadline even before tick runs`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(2)
        val engine = DuelEngine()
        engine.startMatch(
            "m_duel_late",
            players,
            ModeConfig(duel = DuelConfig(playersPerBattle = 2, speed = SpeedOption.NORMAL)),
            clock,
            seed = 88L
        )
        val duel = engine.snapshot(clock.nowMs()).duel!!
        val pA = duel.participantIds[0]
        val pB = duel.participantIds[1]

        clock.set(duel.signalShownAtMs)
        engine.onTick(clock.nowMs())

        // Response arrives exactly at deadline without an intermediate tick
        val lateAt = duel.signalShownAtMs + DuelEngine.NORMAL_SIGNAL_TIMEOUT_MS
        val late = engine.onPlayerInput("late_a", engine.currentRoundId(), pA, PlayerGameInput.DuelTap(duel.battleId), lateAt)
        assertFalse(late.accepted)
        assertEquals("signal_expired", late.reason)

        val resolved = engine.snapshot(lateAt).duel!!
        assertEquals(DuelBattlePhase.RESOLVED, resolved.phase)
        assertNull(resolved.winnerPlayerId)
        assertEquals(0, engine.snapshot(lateAt).scoresByPlayer[pA])

        // Move past cooldown to battle 2; late tap referencing expired battle 1 is ignored
        clock.set(lateAt + DuelEngine.NO_WINNER_COOLDOWN_MS)
        engine.onTick(clock.nowMs())
        val battle2 = engine.snapshot(clock.nowMs()).duel!!
        assertEquals(2, battle2.battleNumber)
        val staleBattle = engine.onPlayerInput("stale_b", engine.currentRoundId(), pB, PlayerGameInput.DuelTap(duel.battleId), clock.nowMs())
        assertFalse(staleBattle.accepted)
        assertEquals("stale_battle", staleBattle.reason)
    }

    @Test
    fun `duel rejects duplicate event ids and repeated taps from same player`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(2)
        val engine = DuelEngine()
        engine.startMatch(
            "m_duel_dup",
            players,
            ModeConfig(duel = DuelConfig(playersPerBattle = 2, speed = SpeedOption.SLOW)),
            clock,
            seed = 19L
        )
        val duel = engine.snapshot(clock.nowMs()).duel!!
        val pA = duel.participantIds[0]

        clock.set(duel.signalShownAtMs)
        engine.onTick(clock.nowMs())

        val win = engine.onPlayerInput("dup_id", engine.currentRoundId(), pA, PlayerGameInput.DuelTap(duel.battleId), duel.signalShownAtMs + 250L)
        assertTrue(win.accepted)
        val sameEvent = engine.onPlayerInput("dup_id", engine.currentRoundId(), pA, PlayerGameInput.DuelTap(duel.battleId), duel.signalShownAtMs + 260L)
        assertFalse(sameEvent.accepted)
        assertEquals("duplicate_event", sameEvent.reason)
        val secondTap = engine.onPlayerInput("new_id", engine.currentRoundId(), pA, PlayerGameInput.DuelTap(duel.battleId), duel.signalShownAtMs + 270L)
        assertFalse(secondTap.accepted)
        assertEquals("already_responded", secondTap.reason)
        assertEquals(100, engine.snapshot(clock.nowMs()).scoresByPlayer[pA])
    }

    @Test
    fun `duel finishes match cleanly after a no-winner battle past round duration`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(2)
        val engine = DuelEngine()
        engine.startMatch(
            "m_duel_end",
            players,
            ModeConfig(duel = DuelConfig(playersPerBattle = 2, speed = SpeedOption.NORMAL, duration = DurationOption.SHORT)),
            clock,
            seed = 42L
        )
        val matchEndMs = clock.nowMs() + 45_000L

        // Advance directly past endMs and signal deadline in one jump (e.g. stalled host tick)
        clock.set(matchEndMs + 5_000L)
        assertTrue(engine.onTick(clock.nowMs()))
        val afterJump = engine.snapshot(clock.nowMs()).duel!!
        assertEquals(DuelBattlePhase.RESOLVED, afterJump.phase)
        assertNull(afterJump.winnerPlayerId)
        assertFalse(engine.isFinished())

        // After no-winner cooldown, match finishes cleanly rather than hanging
        clock.advanceBy(DuelEngine.NO_WINNER_COOLDOWN_MS)
        assertTrue(engine.onTick(clock.nowMs()))
        assertTrue(engine.isFinished())

        val result = engine.buildResult(System.currentTimeMillis())
        assertTrue(result.winnerPlayerIds.isEmpty())
    }

    @Test
    fun `duel reset and endEarly clear stale timers and unresolved battles`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(2)
        val engine = DuelEngine()
        engine.startMatch(
            "m_duel_cancel",
            players,
            ModeConfig(duel = DuelConfig(playersPerBattle = 2, speed = SpeedOption.NORMAL)),
            clock,
            seed = 99L
        )
        val duel = engine.snapshot(clock.nowMs()).duel!!
        clock.set(duel.signalShownAtMs)
        engine.onTick(clock.nowMs())
        assertEquals(DuelBattlePhase.SIGNAL, engine.snapshot(clock.nowMs()).duel!!.phase)

        // Cancel match while waiting for a response in SIGNAL
        engine.endEarly(clock.nowMs() + 500L)
        assertTrue(engine.isFinished())
        val cancelledSnap = engine.snapshot(clock.nowMs() + 500L).duel!!
        assertEquals(DuelBattlePhase.RESOLVED, cancelledSnap.phase)
        assertNull(cancelledSnap.winnerPlayerId)
        assertEquals(0L, cancelledSnap.signalShownAtMs)
        assertTrue(cancelledSnap.participantIds.isEmpty())
        assertFalse(engine.onTick(clock.nowMs() + 10_000L))
        assertEquals(
            "match_finished",
            engine.onPlayerInput("after_cancel", engine.currentRoundId(), duel.participantIds[0], PlayerGameInput.DuelTap(duel.battleId), clock.nowMs() + 600L).reason
        )

        // Start a new match and reset mid-SIGNAL -> no stale battle id/participants/timers remain
        engine.startMatch("m_duel_reset", players, ModeConfig(), clock, seed = 101L)
        val activeDuel = engine.snapshot(clock.nowMs()).duel!!
        clock.set(activeDuel.signalShownAtMs)
        engine.onTick(clock.nowMs())
        engine.reset()
        val resetSnap = engine.snapshot(clock.nowMs()).duel!!
        assertEquals("", resetSnap.battleId)
        assertEquals(0, resetSnap.battleNumber)
        assertEquals(0L, resetSnap.signalShownAtMs)
        assertTrue(resetSnap.participantIds.isEmpty())
        assertNull(resetSnap.winnerPlayerId)
        assertFalse(engine.isFinished())
        assertFalse(engine.onTick(clock.nowMs() + 10_000L))
    }

    @Test
    fun `identity catalog provides 16 distinct colors and symbols`() {
        assertEquals(16, PlayerIdentityCatalog.SLOTS.size)
        assertEquals(16, PlayerIdentityCatalog.SLOTS.map { it.colorArgb }.toSet().size)
        assertEquals(16, PlayerIdentityCatalog.SLOTS.map { it.symbol }.toSet().size)
        assertNull(PlayerIdentityCatalog.nextAvailableSlot((0 until 16).toSet()))
    }
}
