package screen.party.game.local.engine

import screen.party.game.local.core.FakeMonotonicClock
import screen.party.game.local.data.MatchHistoryDao
import screen.party.game.local.data.MatchHistoryEntity
import screen.party.game.local.data.MatchHistoryRepository
import screen.party.game.local.domain.DurationOption
import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.HoldConfig
import screen.party.game.local.domain.MatchResult
import screen.party.game.local.domain.ModeConfig
import screen.party.game.local.domain.PlayerGameInput
import screen.party.game.local.domain.PlayerIdentity
import screen.party.game.local.domain.PlayerScoreRow
import screen.party.game.local.engine.hold.HoldEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LifecycleAndStateReliabilityUnitTest {

    private fun makePlayers(count: Int, teamIds: List<Int> = List(count) { 0 }): List<PlayerIdentity> =
        (0 until count).map { idx ->
            PlayerIdentity(
                id = "p_$idx",
                name = "Player $idx",
                slotIndex = idx,
                teamId = teamIds.getOrElse(idx) { 0 },
                isHost = idx == 0,
                isReady = true,
                orderIndex = idx
            )
        }

    @Test
    fun `hold validates tileId on HoldDown and HoldUp so stale or mismatched releases cannot end holds`() {
        val clock = FakeMonotonicClock(1_000L)
        val players = makePlayers(2)
        val engine = HoldEngine()
        engine.startMatch(
            "m_hold_val",
            players,
            ModeConfig(hold = HoldConfig(holdDuration = DurationOption.SHORT)),
            clock
        )

        // Blank tileId rejected
        val blankDown = engine.onPlayerInput("b_down", engine.currentRoundId(), "p_0", PlayerGameInput.HoldDown("   "), clock.nowMs())
        assertFalse(blankDown.accepted)
        assertEquals("invalid_tile_id", blankDown.reason)

        // Start holds for both players with distinct tileIds
        assertTrue(engine.onPlayerInput("p0_down", engine.currentRoundId(), "p_0", PlayerGameInput.HoldDown("tile_p0"), clock.nowMs()).accepted)
        assertTrue(engine.onPlayerInput("p1_down", engine.currentRoundId(), "p_1", PlayerGameInput.HoldDown("tile_p1"), clock.nowMs()).accepted)

        clock.advanceBy(500L)
        // p_0 sends mismatched/stale tileId ("tile_p1" or blank) -> MUST NOT cancel p_0's or p_1's hold!
        val mismatch = engine.onPlayerInput("p0_bad_up", engine.currentRoundId(), "p_0", PlayerGameInput.HoldUp("tile_p1"), clock.nowMs())
        assertFalse(mismatch.accepted)
        assertEquals("tile_mismatch", mismatch.reason)

        val blankUp = engine.onPlayerInput("p0_blank_up", engine.currentRoundId(), "p_0", PlayerGameInput.HoldUp(""), clock.nowMs())
        assertFalse(blankUp.accepted)
        assertEquals("tile_mismatch", blankUp.reason)

        val activeAfterMismatch = engine.snapshot(clock.nowMs()).hold!!.activeHolds
        assertTrue(activeAfterMismatch.containsKey("p_0"))
        assertTrue(activeAfterMismatch.containsKey("p_1"))

        // Matching HoldUp cancels only p_0's hold; p_1 keeps holding to completion
        val validCancel = engine.onPlayerInput("p0_ok_up", engine.currentRoundId(), "p_0", PlayerGameInput.HoldUp("tile_p0"), clock.nowMs())
        assertTrue(validCancel.accepted)
        assertEquals("hold_cancelled", validCancel.reason)
        assertFalse(engine.snapshot(clock.nowMs()).hold!!.activeHolds.containsKey("p_0"))
        assertTrue(engine.snapshot(clock.nowMs()).hold!!.activeHolds.containsKey("p_1"))

        // Disconnected player cannot start a new hold until reconnected
        engine.onPlayerDisconnected("p_0", clock.nowMs())
        val discDown = engine.onPlayerInput("p0_disc", engine.currentRoundId(), "p_0", PlayerGameInput.HoldDown("tile_p0"), clock.nowMs())
        assertFalse(discDown.accepted)
        assertEquals("player_disconnected", discDown.reason)

        engine.onPlayerReconnected("p_0", clock.nowMs())
        assertTrue(engine.onPlayerInput("p0_reconn_down", engine.currentRoundId(), "p_0", PlayerGameInput.HoldDown("tile_p0_2"), clock.nowMs()).accepted)

        // p_1 finishes hold cleanly
        clock.advanceBy(1_000L)
        engine.onTick(clock.nowMs())
        assertEquals(100, engine.snapshot(clock.nowMs()).sharedScore)

        // Reset clears match state and onTick returns false safely
        engine.reset()
        assertFalse(engine.onTick(clock.nowMs() + 100_000L))
    }

    @Test
    fun `computeTeamAssignments handles none full and partial manual assignments predictably`() {
        // playersPerTeam <= 1 leaves players untouched (including explicit manual teams)
        val solo = makePlayers(4, listOf(0, 2, 0, 0))
        assertEquals(listOf(0, 2, 0, 0), computeTeamAssignments(solo, 1).map { it.teamId })

        // All unassigned -> grouped evenly into teams 1, 1, 2, 2
        val none = makePlayers(4, listOf(0, 0, 0, 0))
        assertEquals(listOf(1, 1, 2, 2), computeTeamAssignments(none, 2).map { it.teamId })

        // All manually assigned -> preserved exactly
        val full = makePlayers(4, listOf(2, 1, 2, 1))
        assertEquals(listOf(2, 1, 2, 1), computeTeamAssignments(full, 2).map { it.teamId })

        // Partial manual (p_0 on Team 1, rest unassigned) -> fills Team 1 up to 2, then Team 2
        val partial1 = makePlayers(4, listOf(1, 0, 0, 0))
        assertEquals(listOf(1, 1, 2, 2), computeTeamAssignments(partial1, 2).map { it.teamId })

        // Partial manual (Team 1 already full, p_2/p_3 unassigned) -> p_2/p_3 go to Team 2
        val partialFullT1 = makePlayers(4, listOf(1, 1, 0, 0))
        assertEquals(listOf(1, 1, 2, 2), computeTeamAssignments(partialFullT1, 2).map { it.teamId })

        // Partial manual (only p_1 on Team 2) -> preserves p_1, fills lowest IDs without skipping Team 1
        val partialT2 = makePlayers(4, listOf(0, 2, 0, 0))
        assertEquals(listOf(1, 2, 1, 2), computeTeamAssignments(partialT2, 2).map { it.teamId })

        // Partial manual with over-capacity Team 1 (3 on Team 1 when playersPerTeam = 2)
        val overFull = makePlayers(4, listOf(1, 1, 1, 0))
        assertEquals(listOf(1, 1, 1, 2), computeTeamAssignments(overFull, 2).map { it.teamId })
    }

    @Test
    fun `match history repository skips blank matchId and ignores duplicate matchIds`() = runBlocking {
        val fakeDao = object : MatchHistoryDao {
            private val items = linkedMapOf<String, MatchHistoryEntity>()
            private val flow = MutableStateFlow<List<MatchHistoryEntity>>(emptyList())

            override fun observeHistory(): Flow<List<MatchHistoryEntity>> = flow

            override suspend fun insertMatch(entity: MatchHistoryEntity): Long {
                if (items.containsKey(entity.matchId)) return -1L
                items[entity.matchId] = entity
                flow.value = items.values.toList()
                return items.size.toLong()
            }

            override suspend fun clearAll() {
                items.clear()
                flow.value = emptyList()
            }
        }
        val repo = MatchHistoryRepository(fakeDao)
        val blank = MatchResult(matchId = "  ", mode = GameModeId.RUSH, isCooperative = false)
        assertFalse(repo.record(blank))

        val r1 = MatchResult(
            matchId = "m_unique_1",
            mode = GameModeId.HOLD,
            isCooperative = true,
            sharedScore = 300,
            playerRows = listOf(PlayerScoreRow("p0", "Host", 0, 0, 300)),
            durationMs = 60_000L,
            finishedAtEpochMs = 1_700_000_000_000L
        )
        assertTrue(repo.record(r1))
        // Duplicate with same matchId but different score must be ignored (no overwrite/duplication).
        assertFalse(repo.record(r1.copy(sharedScore = 999)))

        val stored = (fakeDao.observeHistory() as MutableStateFlow).value
        assertEquals(1, stored.size)
        assertEquals(300, stored.single().topScore)
    }
}
