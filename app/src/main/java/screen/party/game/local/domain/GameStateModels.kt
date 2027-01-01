package screen.party.game.local.domain

import kotlinx.serialization.Serializable

/**
 * Authoritative client-to-host interaction intents.
 * Notice: NO score, winner, or state-mutation fields exist here.
 */
@Serializable
sealed interface PlayerGameInput {
    @Serializable
    data class RushTap(val targetId: String, val tileOwnerId: String) : PlayerGameInput

    @Serializable
    data class HoldDown(val tileId: String) : PlayerGameInput

    @Serializable
    data class HoldUp(val tileId: String) : PlayerGameInput

    @Serializable
    data class EchoTap(val quadrant: Int) : PlayerGameInput

    @Serializable
    data class DuelTap(val battleId: String) : PlayerGameInput
}

/**
 * Authoritative mode-specific snapshots broadcast from host to all clients.
 */
@Serializable
data class RushTarget(
    val targetId: String,
    val hostDevicePlayerId: String, // Which phone displays this target tile
    val ownerPlayerId: String,      // Whose color/symbol this target belongs to
    val ownerSlotIndex: Int,
    val ownerTeamId: Int,
    val spawnedAtMs: Long,
    val expiresAtMs: Long,
    val claimedByPlayerId: String? = null
)

@Serializable
data class RushSnapshot(
    val activeTargets: List<RushTarget> = emptyList(),
    val invalidTapsByPlayer: Map<String, Int> = emptyMap(),
    val lastFeedbackByPlayer: Map<String, String> = emptyMap()
)

@Serializable
data class ActiveHold(
    val playerId: String,
    val tileId: String,
    val startedAtMs: Long,
    val targetDurationMs: Long,
    val progress: Float
)

@Serializable
data class HoldSnapshot(
    val sharedScore: Int = 0,
    val completedHoldsTotal: Int = 0,
    val contributionsByPlayer: Map<String, Int> = emptyMap(),
    val activeHolds: Map<String, ActiveHold> = emptyMap(),
    val holdDurationMs: Long = 2500L,
    val lastCompletedPlayerId: String? = null
)

@Serializable
enum class EchoPlayerPhase {
    WATCHING,
    INPUT,
    SUCCESS,
    MISTAKE
}

@Serializable
data class EchoPlayerState(
    val playerId: String,
    val level: Int = 1,
    val sequence: List<Int> = emptyList(),
    val showingIndex: Int = -1,
    val inputProgress: Int = 0,
    val phase: EchoPlayerPhase = EchoPlayerPhase.WATCHING,
    val phaseChangedAtMs: Long = 0L,
    val phaseEndsAtMs: Long = 0L,
    val completedSequences: Int = 0
)

@Serializable
data class EchoSnapshot(
    val playerStates: Map<String, EchoPlayerState> = emptyMap(),
    val isReverse: Boolean = false
)

@Serializable
enum class DuelBattlePhase {
    WAITING,
    SIGNAL,
    RESOLVED
}

@Serializable
data class DuelSnapshot(
    val battleId: String = "",
    val battleNumber: Int = 0,
    val participantIds: List<String> = emptyList(),
    val phase: DuelBattlePhase = DuelBattlePhase.WAITING,
    val signalShownAtMs: Long = 0L,
    val falseStartPlayerIds: Set<String> = emptySet(),
    val winnerPlayerId: String? = null,
    val winningReactionMs: Long? = null,
    val targetSlotIndex: Int = 0
)

@Serializable
data class GameSnapshot(
    val mode: GameModeId,
    val roundId: Int,
    val remainingMs: Long,
    val durationMs: Long,
    val scoresByPlayer: Map<String, Int> = emptyMap(),
    val scoresByTeam: Map<Int, Int> = emptyMap(),
    val sharedScore: Int = 0,
    val isFinished: Boolean = false,
    val rush: RushSnapshot? = null,
    val hold: HoldSnapshot? = null,
    val echo: EchoSnapshot? = null,
    val duel: DuelSnapshot? = null
)

@Serializable
data class PlayerScoreRow(
    val playerId: String,
    val name: String,
    val slotIndex: Int,
    val teamId: Int,
    val score: Int,
    val secondaryStat: String = ""
)

@Serializable
data class TeamScoreRow(
    val teamId: Int,
    val score: Int,
    val memberNames: List<String>
)

@Serializable
data class MatchResult(
    val matchId: String,
    val mode: GameModeId,
    val isCooperative: Boolean,
    val sharedScore: Int = 0,
    val winnerPlayerIds: List<String> = emptyList(),
    val winnerTeamIds: List<Int> = emptyList(),
    val playerRows: List<PlayerScoreRow> = emptyList(),
    val teamRows: List<TeamScoreRow> = emptyList(),
    val finishedAtEpochMs: Long = 0L,
    val durationMs: Long = 0L
)
