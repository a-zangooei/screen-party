package screen.party.game.local.engine.hold

import screen.party.game.local.core.MonotonicClock
import screen.party.game.local.domain.ActiveHold
import screen.party.game.local.domain.ConnectionStatus
import screen.party.game.local.domain.DurationOption
import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.GameSnapshot
import screen.party.game.local.domain.HoldConfig
import screen.party.game.local.domain.HoldSnapshot
import screen.party.game.local.domain.MatchResult
import screen.party.game.local.domain.ModeConfig
import screen.party.game.local.domain.PlayerGameInput
import screen.party.game.local.domain.PlayerIdentity
import screen.party.game.local.engine.EventDeduplicator
import screen.party.game.local.engine.GameModeEngine
import screen.party.game.local.engine.InputOutcome
import screen.party.game.local.engine.buildSortedPlayerRows

/**
 * Hold Mode — Provisional Configurable Rules (Cooperative):
 * - Hold duration: Short=1.5s, Normal=2.5s (default), Long=4.0s
 * - Round duration: Short=30s, Normal=60s (default), Long=90s
 * - Touch down starts monotonic progress timer; touch up early cancels with 0 pts.
 * - Completing a hold awards +100 pts to the single shared score.
 * - Disconnect during an active hold immediately cancels that hold.
 */
class HoldEngine : GameModeEngine {
    override val modeId: GameModeId = GameModeId.HOLD
    override val isCooperative: Boolean = true

    private var matchId: String = ""
    private var roundId: Int = 1
    private var config: HoldConfig = HoldConfig()
    private var players: List<PlayerIdentity> = emptyList()
    private var connectedIds: MutableSet<String> = mutableSetOf()
    private var activeHoldStarts: MutableMap<String, Pair<String, Long>> = mutableMapOf()
    private var contributions: MutableMap<String, Int> = mutableMapOf()
    private var playerScores: MutableMap<String, Int> = mutableMapOf()
    private var sharedScore: Int = 0
    private var completedHoldsTotal: Int = 0
    private var lastCompletedPlayerId: String? = null
    private val dedup = EventDeduplicator()

    private var durationMs: Long = 60_000L
    private var holdDurationMs: Long = 2_500L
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
        this.config = config.hold
        this.players = players
        this.connectedIds = players
            .filter { it.status != ConnectionStatus.DISCONNECTED }
            .map { it.id }
            .toMutableSet()
        this.activeHoldStarts.clear()
        this.contributions = players.associate { it.id to 0 }.toMutableMap()
        this.playerScores = players.associate { it.id to 0 }.toMutableMap()
        this.sharedScore = 0
        this.completedHoldsTotal = 0
        this.lastCompletedPlayerId = null
        this.dedup.clear()
        this.roundId += 1

        this.holdDurationMs = when (this.config.holdDuration) {
            DurationOption.SHORT -> 1_500L
            DurationOption.NORMAL -> 2_500L
            DurationOption.LONG -> 4_000L
        }
        this.durationMs = when (this.config.roundDuration) {
            DurationOption.SHORT -> 30_000L
            DurationOption.NORMAL -> 60_000L
            DurationOption.LONG -> 90_000L
        }
        this.endMs = clock.nowMs() + durationMs
        this.finished = false
    }

    override fun onTick(nowMs: Long): Boolean {
        if (finished || matchId.isEmpty() || endMs <= 0L) return false
        var changed = false

        val completed = activeHoldStarts.entries
            .filter { nowMs - it.value.second >= holdDurationMs }
            .map { it.key }

        if (completed.isNotEmpty()) {
            completed.forEach { playerId ->
                activeHoldStarts.remove(playerId)
                sharedScore += config.completedHoldPoints
                completedHoldsTotal += 1
                contributions[playerId] = (contributions[playerId] ?: 0) + 1
                playerScores[playerId] = (playerScores[playerId] ?: 0) + config.completedHoldPoints
                lastCompletedPlayerId = playerId
            }
            changed = true
        }

        if (nowMs >= endMs) {
            finished = true
            activeHoldStarts.clear()
            return true
        }

        // Smoothly broadcast progress updates while anyone is holding
        if (activeHoldStarts.isNotEmpty()) changed = true
        return changed
    }

    override fun onPlayerInput(
        eventId: String,
        roundId: Int,
        playerId: String,
        input: PlayerGameInput,
        nowMs: Long
    ): InputOutcome {
        if (finished || nowMs >= endMs) return InputOutcome(false, "match_finished")
        if (roundId != this.roundId) return InputOutcome(false, "stale_round")
        if (!dedup.checkAndMark(eventId)) return InputOutcome(false, "duplicate_event")
        if (players.none { it.id == playerId }) return InputOutcome(false, "unknown_player")
        if (playerId !in connectedIds) return InputOutcome(false, "player_disconnected")

        return when (input) {
            is PlayerGameInput.HoldDown -> {
                if (input.tileId.isBlank()) {
                    InputOutcome(false, "invalid_tile_id")
                } else if (activeHoldStarts.containsKey(playerId)) {
                    InputOutcome(false, "already_holding")
                } else {
                    activeHoldStarts[playerId] = input.tileId to nowMs
                    InputOutcome(true, "hold_started", feedbackTag = "HOLD_START")
                }
            }
            is PlayerGameInput.HoldUp -> {
                val started = activeHoldStarts[playerId]
                    ?: return InputOutcome(false, "no_active_hold")
                if (input.tileId.isBlank() || input.tileId != started.first) {
                    return InputOutcome(false, "tile_mismatch")
                }
                activeHoldStarts.remove(playerId)
                val elapsed = nowMs - started.second
                if (elapsed >= holdDurationMs) {
                    sharedScore += config.completedHoldPoints
                    completedHoldsTotal += 1
                    contributions[playerId] = (contributions[playerId] ?: 0) + 1
                    playerScores[playerId] = (playerScores[playerId] ?: 0) + config.completedHoldPoints
                    lastCompletedPlayerId = playerId
                    InputOutcome(true, "hold_completed", feedbackTag = "HOLD_COMPLETE")
                } else {
                    InputOutcome(true, "hold_cancelled", feedbackTag = "HOLD_CANCEL")
                }
            }
            else -> InputOutcome(false, "wrong_input_type")
        }
    }

    override fun onPlayerDisconnected(playerId: String, nowMs: Long) {
        connectedIds.remove(playerId)
        activeHoldStarts.remove(playerId)
    }

    override fun onPlayerReconnected(playerId: String, nowMs: Long) {
        if (players.any { it.id == playerId }) {
            connectedIds.add(playerId)
        }
        // Active hold was cancelled on disconnect; player can immediately start a new hold.
    }

    override fun currentRoundId(): Int = roundId

    override fun isFinished(): Boolean = finished

    override fun snapshot(nowMs: Long): GameSnapshot {
        val activeMap = activeHoldStarts.mapValues { (playerId, pair) ->
            val progress = ((nowMs - pair.second).toFloat() / holdDurationMs.toFloat()).coerceIn(0f, 1f)
            ActiveHold(
                playerId = playerId,
                tileId = pair.first,
                startedAtMs = pair.second,
                targetDurationMs = holdDurationMs,
                progress = progress
            )
        }
        return GameSnapshot(
            mode = modeId,
            roundId = roundId,
            remainingMs = (endMs - nowMs).coerceAtLeast(0L),
            durationMs = durationMs,
            scoresByPlayer = playerScores.toMap(),
            sharedScore = sharedScore,
            isFinished = finished,
            hold = HoldSnapshot(
                sharedScore = sharedScore,
                completedHoldsTotal = completedHoldsTotal,
                contributionsByPlayer = contributions.toMap(),
                activeHolds = activeMap,
                holdDurationMs = holdDurationMs,
                lastCompletedPlayerId = lastCompletedPlayerId
            )
        )
    }

    override fun buildResult(finishedAtEpochMs: Long): MatchResult {
        val rows = buildSortedPlayerRows(players, playerScores) { pid ->
            "×${contributions[pid] ?: 0}"
        }
        return MatchResult(
            matchId = matchId,
            mode = modeId,
            isCooperative = true,
            sharedScore = sharedScore,
            winnerPlayerIds = players.map { it.id },
            playerRows = rows,
            finishedAtEpochMs = finishedAtEpochMs,
            durationMs = durationMs
        )
    }

    override fun reset() {
        matchId = ""
        connectedIds.clear()
        activeHoldStarts.clear()
        contributions.clear()
        playerScores.clear()
        dedup.clear()
        sharedScore = 0
        completedHoldsTotal = 0
        lastCompletedPlayerId = null
        endMs = 0L
        finished = false
    }

    override fun endEarly(nowMs: Long) {
        finished = true
        endMs = nowMs
        activeHoldStarts.clear()
    }
}
