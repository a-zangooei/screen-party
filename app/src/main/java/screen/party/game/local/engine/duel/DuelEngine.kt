package screen.party.game.local.engine.duel

import screen.party.game.local.core.MonotonicClock
import screen.party.game.local.domain.ConnectionStatus
import screen.party.game.local.domain.DuelBattlePhase
import screen.party.game.local.domain.DuelConfig
import screen.party.game.local.domain.DuelSnapshot
import screen.party.game.local.domain.DurationOption
import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.GameSnapshot
import screen.party.game.local.domain.MatchResult
import screen.party.game.local.domain.ModeConfig
import screen.party.game.local.domain.PlayerGameInput
import screen.party.game.local.domain.PlayerIdentity
import screen.party.game.local.domain.SpeedOption
import screen.party.game.local.engine.EventDeduplicator
import screen.party.game.local.engine.GameModeEngine
import screen.party.game.local.engine.InputOutcome
import screen.party.game.local.engine.buildSortedPlayerRows
import screen.party.game.local.engine.buildTeamRows
import screen.party.game.local.engine.buildTeamScores
import screen.party.game.local.engine.computeTeamAssignments
import kotlin.random.Random

/**
 * Pluggable battle selection & tournament pairing logic separated from UI.
 */
interface DuelBattleScheduler {
    fun selectParticipants(
        eligible: List<PlayerIdentity>,
        requestedCount: Int,
        battleNumber: Int
    ): List<PlayerIdentity>
}

class RoundRobinDuelScheduler : DuelBattleScheduler {
    override fun selectParticipants(
        eligible: List<PlayerIdentity>,
        requestedCount: Int,
        battleNumber: Int
    ): List<PlayerIdentity> {
        if (eligible.isEmpty()) return emptyList()
        val count = requestedCount.coerceIn(1, eligible.size)
        if (eligible.size == 1) return eligible
        val start = ((battleNumber - 1) * count) % eligible.size
        val picked = mutableListOf<PlayerIdentity>()
        var idx = 0
        while (picked.size < count && idx < eligible.size) {
            val candidate = eligible[(start + idx) % eligible.size]
            if (candidate.id !in picked.map { it.id }) {
                picked.add(candidate)
            }
            idx += 1
        }
        return picked
    }
}

/**
 * Duel Mode — Provisional Configurable Rules:
 * - Players per team: 1 (default), 2..5
 * - Players per battle: 2 (default), 3, 4 (clamped to connected count)
 * - Random wait: Slow 2.0-4.5s, Normal 1.4-3.4s, Fast 0.9-2.2s
 * - Signal response deadline: Slow 4.0s, Normal 3.0s, Fast 2.0s
 * - Round duration: Short=45s, Normal=75s (default), Long=120s
 * - Early tap = false start (eliminated for this battle, cannot win).
 * - Fastest valid post-signal tap wins battle (+100 pts) and records monotonic reaction ms.
 * - If nobody responds before the signal deadline, the battle resolves with no winner.
 * - Multiple taps by same participant in same battle are rejected.
 */
class DuelEngine(
    private val scheduler: DuelBattleScheduler = RoundRobinDuelScheduler()
) : GameModeEngine {
    companion object {
        const val NO_WINNER_COOLDOWN_MS: Long = 1_400L
        const val WINNER_COOLDOWN_MS: Long = 1_600L
        const val SLOW_SIGNAL_TIMEOUT_MS: Long = 4_000L
        const val NORMAL_SIGNAL_TIMEOUT_MS: Long = 3_000L
        const val FAST_SIGNAL_TIMEOUT_MS: Long = 2_000L
    }

    override val modeId: GameModeId = GameModeId.DUEL

    private var matchId: String = ""
    private var roundId: Int = 1
    private var config: DuelConfig = DuelConfig()
    private var players: List<PlayerIdentity> = emptyList()
    private var connectedIds: MutableSet<String> = mutableSetOf()
    private var scores: MutableMap<String, Int> = mutableMapOf()
    private var bestReactionMs: MutableMap<String, Long> = mutableMapOf()
    private val dedup = EventDeduplicator()
    private var random: Random = Random(0L)

    private var battleId: String = ""
    private var battleNumber: Int = 0
    private var participants: List<String> = emptyList()
    private var battlePhase: DuelBattlePhase = DuelBattlePhase.WAITING
    private var signalAtMs: Long = 0L
    private var signalDeadlineMs: Long = 0L
    private var nextBattleAtMs: Long = 0L
    private var falseStarts: MutableSet<String> = mutableSetOf()
    private var respondedInBattle: MutableSet<String> = mutableSetOf()
    private var battleWinnerId: String? = null
    private var winningReactionMs: Long? = null
    private var targetSlotIndex: Int = 0

    private var durationMs: Long = 75_000L
    private var endMs: Long = 0L
    private var finished: Boolean = false

    override fun startMatch(
        matchId: String,
        players: List<PlayerIdentity>,
        config: ModeConfig,
        clock: MonotonicClock,
        seed: Long
    ) {
        this.matchId = matchId
        this.config = config.duel
        this.players = computeTeamAssignments(players, this.config.playersPerTeam)
        this.connectedIds = this.players
            .filter { it.status != ConnectionStatus.DISCONNECTED }
            .map { it.id }
            .toMutableSet()
        this.scores = this.players.associate { it.id to 0 }.toMutableMap()
        this.bestReactionMs.clear()
        this.dedup.clear()
        this.random = Random(if (seed == 0L) clock.nowMs() else seed)
        this.roundId += 1
        this.battleId = ""
        this.battleNumber = 0
        this.participants = emptyList()
        this.falseStarts.clear()
        this.respondedInBattle.clear()
        this.battleWinnerId = null
        this.winningReactionMs = null
        this.signalAtMs = 0L
        this.signalDeadlineMs = 0L
        this.nextBattleAtMs = 0L
        this.durationMs = when (this.config.duration) {
            DurationOption.SHORT -> 45_000L
            DurationOption.NORMAL -> 75_000L
            DurationOption.LONG -> 120_000L
        }
        val nowMs = clock.nowMs()
        this.endMs = nowMs + durationMs
        this.finished = false
        startNextBattle(nowMs)
    }

    override fun onTick(nowMs: Long): Boolean {
        if (finished || matchId.isEmpty() || endMs <= 0L) return false
        var changed = false

        when (battlePhase) {
            DuelBattlePhase.WAITING -> {
                if (participants.isNotEmpty() && falseStarts.containsAll(participants)) {
                    resolveNoWinner(nowMs)
                    changed = true
                } else if (signalAtMs > 0L && nowMs >= signalAtMs) {
                    battlePhase = DuelBattlePhase.SIGNAL
                    changed = true
                    // If the tick jumped past the entire signal window, resolve immediately.
                    if (signalDeadlineMs > 0L && nowMs >= signalDeadlineMs) {
                        resolveNoWinner(nowMs)
                    }
                } else if (nowMs >= endMs) {
                    finishMatch(nowMs)
                    changed = true
                }
            }
            DuelBattlePhase.SIGNAL -> {
                val allEliminated = participants.isNotEmpty() && falseStarts.containsAll(participants)
                val deadlineReached = signalDeadlineMs > 0L && nowMs >= signalDeadlineMs
                if (allEliminated || deadlineReached) {
                    resolveNoWinner(nowMs)
                    changed = true
                }
            }
            DuelBattlePhase.RESOLVED -> {
                if (nextBattleAtMs > 0L && nowMs >= nextBattleAtMs) {
                    if (nowMs >= endMs) {
                        finishMatch(nowMs)
                    } else {
                        startNextBattle(nowMs)
                    }
                    changed = true
                }
            }
        }

        return changed
    }

    override fun onPlayerInput(
        eventId: String,
        roundId: Int,
        playerId: String,
        input: PlayerGameInput,
        nowMs: Long
    ): InputOutcome {
        if (finished) return InputOutcome(false, "match_finished")
        if (roundId != this.roundId) return InputOutcome(false, "stale_round")
        if (!dedup.checkAndMark(eventId)) return InputOutcome(false, "duplicate_event")
        if (input !is PlayerGameInput.DuelTap) return InputOutcome(false, "wrong_input_type")
        if (battleId.isEmpty() || input.battleId != battleId) return InputOutcome(false, "stale_battle")
        if (playerId !in participants) return InputOutcome(false, "not_in_battle")
        if (playerId in respondedInBattle) return InputOutcome(false, "already_responded")

        return when (battlePhase) {
            DuelBattlePhase.WAITING -> {
                falseStarts.add(playerId)
                respondedInBattle.add(playerId)
                if (falseStarts.containsAll(participants)) {
                    resolveNoWinner(nowMs)
                }
                InputOutcome(false, "false_start", feedbackTag = "EARLY")
            }
            DuelBattlePhase.SIGNAL -> {
                if (playerId in falseStarts) return InputOutcome(false, "false_started_player")
                if (battleWinnerId != null) return InputOutcome(false, "battle_already_resolved")
                if (signalDeadlineMs > 0L && nowMs >= signalDeadlineMs) {
                    resolveNoWinner(nowMs)
                    return InputOutcome(false, "signal_expired")
                }
                respondedInBattle.add(playerId)
                val reaction = (nowMs - signalAtMs).coerceAtLeast(0L)
                battleWinnerId = playerId
                winningReactionMs = reaction
                scores[playerId] = (scores[playerId] ?: 0) + config.battleWinPoints
                val prevBest = bestReactionMs[playerId]
                if (prevBest == null || reaction < prevBest) {
                    bestReactionMs[playerId] = reaction
                }
                battlePhase = DuelBattlePhase.RESOLVED
                signalDeadlineMs = 0L
                nextBattleAtMs = nowMs + WINNER_COOLDOWN_MS
                InputOutcome(true, "battle_won", feedbackTag = "DUEL_WIN")
            }
            DuelBattlePhase.RESOLVED -> InputOutcome(false, "battle_already_resolved")
        }
    }

    override fun onPlayerDisconnected(playerId: String, nowMs: Long) {
        connectedIds.remove(playerId)
        if (finished) return
        if (playerId in participants && battlePhase != DuelBattlePhase.RESOLVED) {
            respondedInBattle.add(playerId)
            falseStarts.add(playerId)
            if (participants.isNotEmpty() && falseStarts.containsAll(participants)) {
                resolveNoWinner(nowMs)
            }
        }
    }

    override fun onPlayerReconnected(playerId: String, nowMs: Long) {
        if (players.any { it.id == playerId }) {
            connectedIds.add(playerId)
        }
    }

    override fun currentRoundId(): Int = roundId

    override fun isFinished(): Boolean = finished

    override fun snapshot(nowMs: Long): GameSnapshot = GameSnapshot(
        mode = modeId,
        roundId = roundId,
        remainingMs = (endMs - nowMs).coerceAtLeast(0L),
        durationMs = durationMs,
        scoresByPlayer = scores.toMap(),
        scoresByTeam = buildTeamScores(players, scores),
        isFinished = finished,
        duel = DuelSnapshot(
            battleId = battleId,
            battleNumber = battleNumber,
            participantIds = participants,
            phase = battlePhase,
            signalShownAtMs = signalAtMs,
            falseStartPlayerIds = falseStarts.toSet(),
            winnerPlayerId = battleWinnerId,
            winningReactionMs = winningReactionMs,
            targetSlotIndex = targetSlotIndex
        )
    )

    override fun buildResult(finishedAtEpochMs: Long): MatchResult {
        val teamScores = buildTeamScores(players, scores)
        val rows = buildSortedPlayerRows(players, scores) { pid ->
            bestReactionMs[pid]?.let { "${it}ms" } ?: ""
        }
        val teamRows = buildTeamRows(players, teamScores)
        val maxPlayerScore = scores.values.maxOrNull() ?: 0
        val winnerPlayers = if (players.isNotEmpty() && maxPlayerScore > 0) {
            scores.filterValues { it == maxPlayerScore }.keys.toList()
        } else {
            emptyList()
        }
        val maxTeamScore = teamScores.values.maxOrNull() ?: 0
        val winnerTeams = if (teamScores.isNotEmpty() && maxTeamScore > 0) {
            teamScores.filterValues { it == maxTeamScore }.keys.toList()
        } else {
            emptyList()
        }
        return MatchResult(
            matchId = matchId,
            mode = modeId,
            isCooperative = false,
            winnerPlayerIds = winnerPlayers,
            winnerTeamIds = winnerTeams,
            playerRows = rows,
            teamRows = teamRows,
            finishedAtEpochMs = finishedAtEpochMs,
            durationMs = durationMs
        )
    }

    override fun reset() {
        matchId = ""
        battleId = ""
        battleNumber = 0
        participants = emptyList()
        battlePhase = DuelBattlePhase.WAITING
        signalAtMs = 0L
        signalDeadlineMs = 0L
        nextBattleAtMs = 0L
        targetSlotIndex = 0
        players = emptyList()
        connectedIds.clear()
        scores.clear()
        bestReactionMs.clear()
        falseStarts.clear()
        respondedInBattle.clear()
        dedup.clear()
        battleWinnerId = null
        winningReactionMs = null
        endMs = 0L
        finished = false
    }

    override fun endEarly(nowMs: Long) {
        if (battlePhase != DuelBattlePhase.RESOLVED) {
            battleWinnerId = null
            winningReactionMs = null
        }
        finished = true
        endMs = nowMs
        battlePhase = DuelBattlePhase.RESOLVED
        signalAtMs = 0L
        signalDeadlineMs = 0L
        nextBattleAtMs = 0L
        participants = emptyList()
        falseStarts.clear()
        respondedInBattle.clear()
    }

    private fun resolveNoWinner(nowMs: Long) {
        battleWinnerId = null
        winningReactionMs = null
        battlePhase = DuelBattlePhase.RESOLVED
        signalDeadlineMs = 0L
        nextBattleAtMs = nowMs + NO_WINNER_COOLDOWN_MS
    }

    private fun finishMatch(nowMs: Long) {
        finished = true
        endMs = endMs.coerceAtMost(nowMs)
        signalAtMs = 0L
        signalDeadlineMs = 0L
        nextBattleAtMs = 0L
        battlePhase = DuelBattlePhase.RESOLVED
    }

    private fun startNextBattle(nowMs: Long) {
        val eligible = players.filter { it.id in connectedIds }
        if (eligible.isEmpty() || nowMs >= endMs) {
            finishMatch(nowMs)
            return
        }
        battleNumber += 1
        battleId = "duel_${roundId}_$battleNumber"
        val picked = scheduler.selectParticipants(eligible, config.playersPerBattle, battleNumber)
        participants = picked.map { it.id }
        falseStarts.clear()
        respondedInBattle.clear()
        battleWinnerId = null
        winningReactionMs = null
        targetSlotIndex = picked.first().slotIndex
        battlePhase = DuelBattlePhase.WAITING
        signalAtMs = nowMs + randomWaitMs()
        signalDeadlineMs = signalAtMs + signalResponseTimeoutMs()
        nextBattleAtMs = 0L
    }

    private fun signalResponseTimeoutMs(): Long = when (config.speed) {
        SpeedOption.SLOW -> SLOW_SIGNAL_TIMEOUT_MS
        SpeedOption.NORMAL -> NORMAL_SIGNAL_TIMEOUT_MS
        SpeedOption.FAST -> FAST_SIGNAL_TIMEOUT_MS
    }

    private fun randomWaitMs(): Long = when (config.speed) {
        SpeedOption.SLOW -> random.nextLong(2_000L, 4_500L)
        SpeedOption.NORMAL -> random.nextLong(1_400L, 3_400L)
        SpeedOption.FAST -> random.nextLong(900L, 2_200L)
    }
}
