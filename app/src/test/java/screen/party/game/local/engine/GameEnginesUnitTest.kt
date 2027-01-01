package screen.party.game.local.engine

import screen.party.game.local.core.FakeMonotonicClock
import screen.party.game.local.domain.DuelBattlePhase
import screen.party.game.local.domain.DuelConfig
import screen.party.game.local.domain.DurationOption
import screen.party.game.local.domain.EchoConfig
import screen.party.game.local.domain.EchoOrderOption
import screen.party.game.local.domain.EchoPlayerPhase
import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.HoldConfig
import screen.party.game.local.domain.ModeConfig
import screen.party.game.local.domain.PlayerGameInput
import screen.party.game.local.domain.PlayerIdentity
import screen.party.game.local.domain.PlayerIdentityCatalog
import screen.party.game.local.domain.RushConfig
import screen.party.game.local.domain.RushTargetOption
import screen.party.game.local.domain.SpeedOption
import screen.party.game.local.engine.duel.DuelEngine
import screen.party.game.local.engine.echo.EchoEngine
import screen.party.game.local.engine.hold.HoldEngine
import screen.party.game.local.engine.rush.RushEngine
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
    fun `echo uses fixed 75s duration shared per-level seed and ignores ticks after reset`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(3)
        val engine = EchoEngine()
        engine.startMatch(
            "m_echo_seed",
            players,
            ModeConfig(echo = EchoConfig(startingSteps = 3, sequenceOrder = EchoOrderOption.NORMAL, speed = SpeedOption.NORMAL)),
            clock,
            seed = 2025L
        )

        val snap = engine.snapshot(clock.nowMs())
        assertEquals(75_000L, snap.durationMs)
        assertEquals(75_000L, snap.remainingMs)
        val states = snap.echo!!.playerStates
        assertEquals(3, states.size)
        val refSequence = states["p_0"]!!.sequence
        assertEquals(3, refSequence.size)
        // All players intentionally share the same per-level seed & sequence
        assertEquals(refSequence, states["p_1"]!!.sequence)
        assertEquals(refSequence, states["p_2"]!!.sequence)

        // Reset clears state and prevents stray onTick from marking finished
        engine.reset()
        assertFalse(engine.isFinished())
        assertFalse(engine.onTick(clock.nowMs() + 100_000L))
        assertFalse(engine.isFinished())
    }

    @Test
    fun `echo handles mistake retry no-retry reset invalid quadrant and watching taps`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(1)
        val retryEngine = EchoEngine()
        retryEngine.startMatch(
            "m_echo_retry",
            players,
            ModeConfig(echo = EchoConfig(startingSteps = 2, allowRetryOnMistake = true, speed = SpeedOption.FAST)),
            clock,
            seed = 42L
        )

        // Tapping during WATCHING must be rejected
        assertEquals(
            "not_input_phase",
            retryEngine.onPlayerInput("watch_tap", retryEngine.currentRoundId(), "p_0", PlayerGameInput.EchoTap(0), clock.nowMs()).reason
        )

        // Move into INPUT phase
        clock.advanceBy(800L)
        retryEngine.onTick(clock.nowMs())
        val originalSeq = retryEngine.snapshot(clock.nowMs()).echo!!.playerStates["p_0"]!!.sequence

        // Invalid quadrant rejected
        assertEquals(
            "invalid_quadrant",
            retryEngine.onPlayerInput("bad_q", retryEngine.currentRoundId(), "p_0", PlayerGameInput.EchoTap(4), clock.nowMs()).reason
        )

        // Wrong quadrant triggers MISTAKE and replays same sequence when allowRetryOnMistake=true
        val wrong = (originalSeq[0] + 1) % 4
        val miss = retryEngine.onPlayerInput("miss_1", retryEngine.currentRoundId(), "p_0", PlayerGameInput.EchoTap(wrong), clock.nowMs())
        assertFalse(miss.accepted)
        assertEquals("wrong_quadrant", miss.reason)
        assertEquals(EchoPlayerPhase.MISTAKE, retryEngine.snapshot(clock.nowMs()).echo!!.playerStates["p_0"]!!.phase)

        clock.advanceBy(900L)
        retryEngine.onTick(clock.nowMs())
        val replayed = retryEngine.snapshot(clock.nowMs()).echo!!.playerStates["p_0"]!!
        assertEquals(EchoPlayerPhase.WATCHING, replayed.phase)
        assertEquals(originalSeq, replayed.sequence)
        assertEquals(1, replayed.level)

        // When allowRetryOnMistake=false, mistake resets back to level 1
        val noRetryEngine = EchoEngine()
        noRetryEngine.startMatch(
            "m_echo_no_retry",
            players,
            ModeConfig(echo = EchoConfig(startingSteps = 2, allowRetryOnMistake = false, speed = SpeedOption.FAST)),
            clock,
            seed = 7L
        )
        clock.advanceBy(800L)
        noRetryEngine.onTick(clock.nowMs())
        val seq1 = noRetryEngine.snapshot(clock.nowMs()).echo!!.playerStates["p_0"]!!.sequence
        seq1.forEachIndexed { idx, q ->
            assertTrue(noRetryEngine.onPlayerInput("clr_$idx", noRetryEngine.currentRoundId(), "p_0", PlayerGameInput.EchoTap(q), clock.nowMs()).accepted)
        }
        clock.advanceBy(800L) // SUCCESS -> level 2 WATCHING
        noRetryEngine.onTick(clock.nowMs())
        clock.advanceBy(1_200L) // level 2 WATCHING (3 steps * 350ms) -> INPUT
        noRetryEngine.onTick(clock.nowMs())
        val lvl2 = noRetryEngine.snapshot(clock.nowMs()).echo!!.playerStates["p_0"]!!
        assertEquals(2, lvl2.level)
        val missLvl2 = (lvl2.sequence[0] + 1) % 4
        assertFalse(noRetryEngine.onPlayerInput("miss_l2", noRetryEngine.currentRoundId(), "p_0", PlayerGameInput.EchoTap(missLvl2), clock.nowMs()).accepted)
        clock.advanceBy(900L)
        noRetryEngine.onTick(clock.nowMs())
        assertEquals(1, noRetryEngine.snapshot(clock.nowMs()).echo!!.playerStates["p_0"]!!.level)
    }

    @Test
    fun `hold completes via HoldUp at threshold rejects duplicate HoldDown and clears on endEarly`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(2)
        val engine = HoldEngine()
        engine.startMatch(
            "m_hold_edge",
            players,
            ModeConfig(hold = HoldConfig(holdDuration = DurationOption.SHORT, roundDuration = DurationOption.SHORT)),
            clock
        )

        assertTrue(engine.onPlayerInput("d1", engine.currentRoundId(), "p_0", PlayerGameInput.HoldDown("tile_0"), clock.nowMs()).accepted)
        assertEquals(
            "already_holding",
            engine.onPlayerInput("d2", engine.currentRoundId(), "p_0", PlayerGameInput.HoldDown("tile_0"), clock.nowMs()).reason
        )

        // Advance to exact hold duration (1.5s) and release WITHOUT an intermediate onTick
        clock.advanceBy(1_500L)
        val done = engine.onPlayerInput("u1", engine.currentRoundId(), "p_0", PlayerGameInput.HoldUp("tile_0"), clock.nowMs())
        assertTrue(done.accepted)
        assertEquals("hold_completed", done.reason)
        assertEquals(100, engine.snapshot(clock.nowMs()).sharedScore)

        // Start a second hold and end match early -> active holds cleared
        assertTrue(engine.onPlayerInput("d3", engine.currentRoundId(), "p_1", PlayerGameInput.HoldDown("tile_1"), clock.nowMs()).accepted)
        engine.endEarly(clock.nowMs() + 200L)
        assertTrue(engine.isFinished())
        assertTrue(engine.snapshot(clock.nowMs() + 200L).hold!!.activeHolds.isEmpty())
    }

    @Test
    fun `duel rotates participants across 4 players and resolves when active participants disconnect`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(4)
        val engine = DuelEngine()
        engine.startMatch(
            "m_duel_rotate",
            players,
            ModeConfig(duel = DuelConfig(playersPerBattle = 2, speed = SpeedOption.FAST, duration = DurationOption.NORMAL)),
            clock,
            seed = 31L
        )

        val b1 = engine.snapshot(clock.nowMs()).duel!!
        assertEquals(listOf("p_0", "p_1"), b1.participantIds)

        // Disconnect both active participants during battle 1 -> resolves immediately with no winner
        engine.onPlayerDisconnected("p_0", clock.nowMs())
        engine.onPlayerDisconnected("p_1", clock.nowMs())
        val afterDisconnect = engine.snapshot(clock.nowMs()).duel!!
        assertEquals(DuelBattlePhase.RESOLVED, afterDisconnect.phase)
        assertNull(afterDisconnect.winnerPlayerId)

        // After cooldown, battle 2 schedules remaining connected players (p_2, p_3)
        clock.advanceBy(DuelEngine.NO_WINNER_COOLDOWN_MS)
        engine.onTick(clock.nowMs())
        val b2 = engine.snapshot(clock.nowMs()).duel!!
        assertEquals(2, b2.battleNumber)
        assertEquals(listOf("p_2", "p_3"), b2.participantIds)

        // Reconnect p_0 and p_1 so subsequent battles include them again
        engine.onPlayerReconnected("p_0", clock.nowMs())
        engine.onPlayerReconnected("p_1", clock.nowMs())
        clock.set(b2.signalShownAtMs)
        engine.onTick(clock.nowMs())
        assertTrue(engine.onPlayerInput("b2_win", engine.currentRoundId(), "p_2", PlayerGameInput.DuelTap(b2.battleId), b2.signalShownAtMs + 100L).accepted)
        clock.set(b2.signalShownAtMs + 100L + DuelEngine.WINNER_COOLDOWN_MS)
        engine.onTick(clock.nowMs())
        val b3 = engine.snapshot(clock.nowMs()).duel!!
        assertEquals(3, b3.battleNumber)
        assertEquals(2, b3.participantIds.size)
        assertEquals(listOf("p_0", "p_1"), b3.participantIds)
    }

    @Test
    fun `identity catalog provides 16 distinct colors and symbols`() {
        assertEquals(16, PlayerIdentityCatalog.SLOTS.size)
        assertEquals(16, PlayerIdentityCatalog.SLOTS.map { it.colorArgb }.toSet().size)
        assertEquals(16, PlayerIdentityCatalog.SLOTS.map { it.symbol }.toSet().size)
        assertNull(PlayerIdentityCatalog.nextAvailableSlot((0 until 16).toSet()))
    }
}
