package com.example.engine.rush

import com.example.core.MonotonicClock
import com.example.domain.ConnectionStatus
import com.example.domain.DurationOption
import com.example.domain.GameModeId
import com.example.domain.GameSnapshot
import com.example.domain.MatchResult
import com.example.domain.ModeConfig
import com.example.domain.PlayerGameInput
import com.example.domain.PlayerIdentity
import com.example.domain.RushConfig
import com.example.domain.RushSnapshot
import com.example.domain.RushTarget
import com.example.domain.RushTargetOption
import com.example.domain.SpeedOption
import com.example.engine.EventDeduplicator
import com.example.engine.GameModeEngine
import com.example.engine.InputOutcome
import com.example.engine.buildSortedPlayerRows
import com.example.engine.buildTeamRows
import com.example.engine.buildTeamScores
import com.example.engine.computeTeamAssignments
import kotlin.random.Random

/**
 * Rush Mode — Provisional Configurable Rules:
 * - Round duration: Short=30s, Normal=60s (default), Long=90s
 * - Target lifetime: Slow=2400ms, Normal=1600ms (default), Fast=1000ms
 * - Valid tap: +100 pts (single claim lock per targetId)
 * - Invalid tap: -25 pts (floored at 0)
 * - Target rule: OWN_COLOR (default) or OTHER_PLAYERS
 * - Team mode: auto-groups if playersPerTeam > 1 and no manual teams are assigned.
 */
class RushEngine : GameModeEngine {
    override val modeId: GameModeId = GameModeId.RUSH

    private var matchId: String = ""
    private var roundId: Int = 1
    private var config: RushConfig = RushConfig()
    private var players: List<PlayerIdentity> = emptyList()
    private var connectedIds: MutableSet<String> = mutableSetOf()
    private var scores: MutableMap<String, Int> = mutableMapOf()
    private var invalidTaps: MutableMap<String, Int> = mutableMapOf()
    private var lastFeedback: MutableMap<String, String> = mutableMapOf()
    private var activeTargets: MutableList<RushTarget> = mutableListOf()
    private val claimedTargetIds: MutableSet<String> = mutableSetOf()
    private val dedup = EventDeduplicator()
    private var random: Random = Random(0L)

    private var startMs: Long = 0L
    private var durationMs: Long = 60_000L
    private var endMs: Long = 0L
    private var finished: Boolean = false
    private var targetCounter: Long = 0L

    override fun startMatch(
        matchId: String,
        players: List<PlayerIdentity>,
        config: ModeConfig,
        clock: MonotonicClock,
        seed: Long
    ) {
        this.matchId = matchId
        this.config = config.rush
        this.players = computeTeamAssignments(players, this.config.playersPerTeam)
        this.connectedIds = this.players
            .filter { it.status != ConnectionStatus.DISCONNECTED }
            .map { it.id }
            .toMutableSet()
        this.scores = this.players.associate { it.id to 0 }.toMutableMap()
        this.invalidTaps = this.players.associate { it.id to 0 }.toMutableMap()
        this.lastFeedback.clear()
        this.activeTargets.clear()
        this.claimedTargetIds.clear()
        this.dedup.clear()
        this.random = Random(if (seed == 0L) clock.nowMs() else seed)
        this.roundId += 1
        this.startMs = clock.nowMs()
        this.durationMs = when (this.config.duration) {
            DurationOption.SHORT -> 30_000L
            DurationOption.NORMAL -> 60_000L
            DurationOption.LONG -> 90_000L
        }
        this.endMs = startMs + durationMs
        this.finished = false
        this.targetCounter = 0L
        refillTargets(startMs)
    }

    override fun onTick(nowMs: Long): Boolean {
        if (finished) return false
        var changed = false

        val expired = activeTargets.filter { nowMs >= it.expiresAtMs || it.claimedByPlayerId != null && nowMs >= it.spawnedAtMs + 250L }
        if (expired.isNotEmpty()) {
            activeTargets.removeAll(expired.toSet())
            changed = true
        }

        if (nowMs >= endMs) {
            finished = true
            activeTargets.clear()
            return true
        }

        if (refillTargets(nowMs)) {
            changed = true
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
        if (finished || nowMs >= endMs) return InputOutcome(false, "match_finished")
        if (roundId != this.roundId) return InputOutcome(false, "stale_round")
        if (!dedup.checkAndMark(eventId)) return InputOutcome(false, "duplicate_event")
        if (input !is PlayerGameInput.RushTap) return InputOutcome(false, "wrong_input_type")
        val player = players.find { it.id == playerId } ?: return InputOutcome(false, "unknown_player")

        val target = activeTargets.find { it.targetId == input.targetId }
            ?: return InputOutcome(false, "target_missing")

        if (target.targetId in claimedTargetIds || target.claimedByPlayerId != null) {
            return InputOutcome(false, "already_claimed")
        }
        if (nowMs >= target.expiresAtMs) {
            return InputOutcome(false, "target_expired")
        }

        val isValid = when (config.target) {
            RushTargetOption.OWN_COLOR -> target.ownerPlayerId == player.id ||
                (player.teamId > 0 && target.ownerTeamId == player.teamId)
            RushTargetOption.OTHER_PLAYERS -> target.ownerPlayerId != player.id &&
                (player.teamId == 0 || target.ownerTeamId != player.teamId)
        }

        if (isValid) {
            claimedTargetIds.add(target.targetId)
            val idx = activeTargets.indexOfFirst { it.targetId == target.targetId }
            if (idx >= 0) {
                activeTargets[idx] = target.copy(claimedByPlayerId = player.id)
            }
            scores[player.id] = (scores[player.id] ?: 0) + config.validTapPoints
            lastFeedback[player.id] = "+${config.validTapPoints}"
            return InputOutcome(true, "hit", feedbackTag = "HIT")
        } else {
            val current = scores[player.id] ?: 0
            scores[player.id] = (current - config.invalidTapPenalty).coerceAtLeast(0)
            invalidTaps[player.id] = (invalidTaps[player.id] ?: 0) + 1
            lastFeedback[player.id] = "-${config.invalidTapPenalty}"
            return InputOutcome(false, "invalid_target", feedbackTag = "MISS")
        }
    }

    override fun onPlayerDisconnected(playerId: String, nowMs: Long) {
        connectedIds.remove(playerId)
        activeTargets.removeAll { it.hostDevicePlayerId == playerId }
    }

    override fun onPlayerReconnected(playerId: String, nowMs: Long) {
        if (players.any { it.id == playerId }) {
            connectedIds.add(playerId)
        }
    }

    override fun currentRoundId(): Int = roundId

    override fun isFinished(): Boolean = finished

    override fun snapshot(nowMs: Long): GameSnapshot {
        val remaining = (endMs - nowMs).coerceAtLeast(0L)
        val teamScores = buildTeamScores(players, scores)
        return GameSnapshot(
            mode = modeId,
            roundId = roundId,
            remainingMs = remaining,
            durationMs = durationMs,
            scoresByPlayer = scores.toMap(),
            scoresByTeam = teamScores,
            isFinished = finished,
            rush = RushSnapshot(
                activeTargets = activeTargets.toList(),
                invalidTapsByPlayer = invalidTaps.toMap(),
                lastFeedbackByPlayer = lastFeedback.toMap()
            )
        )
    }

    override fun buildResult(finishedAtEpochMs: Long): MatchResult {
        val teamScores = buildTeamScores(players, scores)
        val playerRows = buildSortedPlayerRows(players, scores) { pid ->
            val misses = invalidTaps[pid] ?: 0
            if (misses > 0) "×$misses" else ""
        }
        val teamRows = buildTeamRows(players, teamScores)

        val maxPlayerScore = scores.values.maxOrNull() ?: 0
        val winnerPlayers = if (players.isNotEmpty() && maxPlayerScore > 0) {
            players.filter { (scores[it.id] ?: 0) == maxPlayerScore }.let { tied ->
                val minMiss = tied.minOf { invalidTaps[it.id] ?: 0 }
                tied.filter { (invalidTaps[it.id] ?: 0) == minMiss }.map { it.id }
            }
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
            playerRows = playerRows,
            teamRows = teamRows,
            finishedAtEpochMs = finishedAtEpochMs,
            durationMs = durationMs
        )
    }

    override fun reset() {
        activeTargets.clear()
        claimedTargetIds.clear()
        dedup.clear()
        scores.clear()
        invalidTaps.clear()
        lastFeedback.clear()
        finished = false
    }

    override fun endEarly(nowMs: Long) {
        finished = true
        endMs = nowMs
        activeTargets.clear()
    }

    private fun targetLifetimeMs(): Long = when (config.speed) {
        SpeedOption.SLOW -> 2_400L
        SpeedOption.NORMAL -> 1_600L
        SpeedOption.FAST -> 1_000L
    }

    private fun refillTargets(nowMs: Long): Boolean {
        val eligible = players.filter { it.id in connectedIds }
        if (eligible.isEmpty()) return false

        val desiredCount = when {
            eligible.size <= 1 -> 1
            eligible.size <= 3 -> 2
            else -> 3
        }.coerceAtMost(eligible.size.coerceAtLeast(1))

        val unclaimedCount = activeTargets.count { it.claimedByPlayerId == null }
        if (unclaimedCount >= desiredCount) return false

        var added = false
        val lifetime = targetLifetimeMs()
        while (activeTargets.count { it.claimedByPlayerId == null } < desiredCount) {
            val hostDevice = eligible[random.nextInt(eligible.size)]
            val owner = when {
                config.target == RushTargetOption.OTHER_PLAYERS && eligible.size > 1 -> {
                    val others = eligible.filter { it.id != hostDevice.id }
                    if (others.isNotEmpty()) others[random.nextInt(others.size)] else hostDevice
                }
                else -> eligible[random.nextInt(eligible.size)]
            }
            targetCounter += 1
            activeTargets.add(
                RushTarget(
                    targetId = "rush_${roundId}_$targetCounter",
                    hostDevicePlayerId = hostDevice.id,
                    ownerPlayerId = owner.id,
                    ownerSlotIndex = owner.slotIndex,
                    ownerTeamId = owner.teamId,
                    spawnedAtMs = nowMs,
                    expiresAtMs = nowMs + lifetime
                )
            )
            added = true
        }
        return added
    }
}
