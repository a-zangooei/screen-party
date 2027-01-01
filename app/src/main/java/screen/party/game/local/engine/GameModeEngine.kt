package screen.party.game.local.engine

import screen.party.game.local.core.MonotonicClock
import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.GameSnapshot
import screen.party.game.local.domain.MatchResult
import screen.party.game.local.domain.ModeConfig
import screen.party.game.local.domain.PlayerGameInput
import screen.party.game.local.domain.PlayerIdentity
import screen.party.game.local.domain.PlayerScoreRow
import screen.party.game.local.domain.TeamScoreRow
import screen.party.game.local.engine.duel.DuelEngine
import screen.party.game.local.engine.echo.EchoEngine
import screen.party.game.local.engine.hold.HoldEngine
import screen.party.game.local.engine.rush.RushEngine

/**
 * Result of host processing a single player input event.
 */
data class InputOutcome(
    val accepted: Boolean,
    val reason: String,
    val feedbackTag: String? = null
)

/**
 * Bounded idempotency cache rejecting duplicate eventIds and stale roundIds.
 */
class EventDeduplicator(private val maxRemembered: Int = 2048) {
    private val seen = LinkedHashSet<String>()

    fun checkAndMark(eventId: String): Boolean {
        if (eventId.isBlank() || seen.contains(eventId)) return false
        seen.add(eventId)
        if (seen.size > maxRemembered) {
            val iterator = seen.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        return true
    }

    fun clear() {
        seen.clear()
    }
}

/**
 * Common interface every game mode (current 4 + 9 future modes) must implement.
 * Zero Android UI imports — runs authoritatively on the host and tests directly on JVM.
 */
interface GameModeEngine {
    val modeId: GameModeId
    val isCooperative: Boolean get() = false

    fun startMatch(
        matchId: String,
        players: List<PlayerIdentity>,
        config: ModeConfig,
        clock: MonotonicClock,
        seed: Long = 0L
    )

    fun onTick(nowMs: Long): Boolean

    fun onPlayerInput(
        eventId: String,
        roundId: Int,
        playerId: String,
        input: PlayerGameInput,
        nowMs: Long
    ): InputOutcome

    fun onPlayerDisconnected(playerId: String, nowMs: Long)

    fun onPlayerReconnected(playerId: String, nowMs: Long)

    fun currentRoundId(): Int

    fun isFinished(): Boolean

    fun snapshot(nowMs: Long): GameSnapshot

    fun buildResult(finishedAtEpochMs: Long): MatchResult

    fun reset()

    fun endEarly(nowMs: Long)
}

/**
 * Registry pattern allowing future modes 5..13 to plug in without changing
 * host networking, serialization envelopes, or lobby code.
 */
class GameModeRegistry {
    private val factories: Map<GameModeId, () -> GameModeEngine> = mapOf(
        GameModeId.RUSH to { RushEngine() },
        GameModeId.HOLD to { HoldEngine() },
        GameModeId.ECHO to { EchoEngine() },
        GameModeId.DUEL to { DuelEngine() }
    )

    fun create(modeId: GameModeId): GameModeEngine {
        val factory = factories[modeId]
            ?: error("Game mode $modeId is reserved and not implemented yet")
        return factory()
    }

    fun implementedModes(): List<GameModeId> = factories.keys.toList()
}

internal fun buildTeamScores(
    players: List<PlayerIdentity>,
    playerScores: Map<String, Int>
): Map<Int, Int> {
    val teams = players.filter { it.teamId > 0 }.groupBy { it.teamId }
    return teams.mapValues { (_, members) ->
        members.sumOf { playerScores[it.id] ?: 0 }
    }
}

internal fun buildTeamRows(
    players: List<PlayerIdentity>,
    teamScores: Map<Int, Int>
): List<TeamScoreRow> {
    return players
        .filter { it.teamId > 0 }
        .groupBy { it.teamId }
        .entries
        .sortedByDescending { teamScores[it.key] ?: 0 }
        .map { (teamId, members) ->
            TeamScoreRow(
                teamId = teamId,
                score = teamScores[teamId] ?: 0,
                memberNames = members.map { it.name }
            )
        }
}

internal fun buildSortedPlayerRows(
    players: List<PlayerIdentity>,
    playerScores: Map<String, Int>,
    secondaryStats: (String) -> String = { "" }
): List<PlayerScoreRow> {
    return players
        .sortedByDescending { playerScores[it.id] ?: 0 }
        .map { player ->
            PlayerScoreRow(
                playerId = player.id,
                name = player.name,
                slotIndex = player.slotIndex,
                teamId = player.teamId,
                score = playerScores[player.id] ?: 0,
                secondaryStat = secondaryStats(player.id)
            )
        }
}

internal fun computeTeamAssignments(
    players: List<PlayerIdentity>,
    playersPerTeam: Int
): List<PlayerIdentity> {
    if (playersPerTeam <= 1) return players

    val maxTeamId = 8
    val teamCounts = mutableMapOf<Int, Int>()
    players.forEach { player ->
        if (player.teamId > 0) {
            teamCounts[player.teamId] = (teamCounts[player.teamId] ?: 0) + 1
        }
    }

    return players.map { player ->
        if (player.teamId > 0) {
            player
        } else {
            val targetTeam = (1..maxTeamId).firstOrNull { (teamCounts[it] ?: 0) < playersPerTeam }
                ?: (1..maxTeamId).minBy { teamCounts[it] ?: 0 }
            teamCounts[targetTeam] = (teamCounts[targetTeam] ?: 0) + 1
            player.copy(teamId = targetTeam)
        }
    }
}
