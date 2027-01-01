package screen.party.game.local.engine.rush

import screen.party.game.local.core.MonotonicClock
import screen.party.game.local.domain.ConnectionStatus
import screen.party.game.local.domain.DurationOption
import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.GameSnapshot
import screen.party.game.local.domain.MatchResult
import screen.party.game.local.domain.ModeConfig
import screen.party.game.local.domain.PlayerGameInput
import screen.party.game.local.domain.PlayerIdentity
import screen.party.game.local.domain.RushConfig
import screen.party.game.local.domain.RushSnapshot
import screen.party.game.local.domain.RushTarget
import screen.party.game.local.domain.RushTargetOption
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
 * Returns only the Rush targets assigned to be displayed on [devicePlayerId]'s phone.
 */
fun visibleRushTargetsForDevice(
    targets: List<RushTarget>,
    devicePlayerId: String
): List<RushTarget> {
    if (devicePlayerId.isBlank()) return emptyList()
    return targets.filter { it.hostDevicePlayerId == devicePlayerId }
}

/**
 * Rush Mode — Provisional Configurable Rules:
 * - Round duration: Short=30s, Normal=60s (default), Long=90s
 * - Target lifetime: Slow=2400ms, Normal=1600ms (default), Fast=1000ms
 * - Valid tap: +100 pts (single claim lock per targetId)
 * - Invalid tap: -25 pts (floored at 0)
 * - Target rule: OWN_COLOR (default) or OTHER_PLAYERS
 * - Team mode: auto-groups if playersPerTeam > 1 and no manual teams are assigned.
 *
 * Device target assignment model:
 * - Each connected device receives at most one unclaimed target at a time, keyed by
 *   `hostDevicePlayerId`, so all players (1..16) stay active without piling tiles onto one phone.
 * - Target owners are selected exclusively from currently connected players who make the target
 *   validly tappable by its host device under the active target/team rule.
 * - Note: Confirm against official MESCLA rules whether OWN_COLOR should also include non-scoring
 *   distractor tiles or cross-device reaching onto another player's phone.
 */
class RushEngine : GameModeEngine {
    companion object {
        const val CLAIM_FEEDBACK_MS: Long = 250L
    }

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
    private val claimedAtMs: MutableMap<String, Long> = mutableMapOf()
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
        this.claimedAtMs.clear()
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
        if (finished || matchId.isEmpty() || endMs <= 0L) return false
        var changed = false

        val expired = activeTargets.filter { target ->
            val claimTime = claimedAtMs[target.targetId]
            if (claimTime != null) {
                nowMs >= claimTime + CLAIM_FEEDBACK_MS
            } else {
                nowMs >= target.expiresAtMs
            }
        }
        if (expired.isNotEmpty()) {
            val expiredIds = expired.map { it.targetId }.toSet()
            activeTargets.removeAll { it.targetId in expiredIds }
            expiredIds.forEach { claimedAtMs.remove(it) }
            changed = true
        }

        if (nowMs >= endMs) {
            finished = true
            activeTargets.clear()
            claimedAtMs.clear()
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
        if (player.id !in connectedIds) return InputOutcome(false, "player_disconnected")

        val target = activeTargets.find { it.targetId == input.targetId }
            ?: return InputOutcome(false, "target_missing")

        if (target.targetId in claimedTargetIds || target.claimedByPlayerId != null) {
            return InputOutcome(false, "already_claimed")
        }
        if (nowMs >= target.expiresAtMs) {
            return InputOutcome(false, "target_expired")
        }

        val isValid = isTargetValidForPlayer(
            ownerPlayerId = target.ownerPlayerId,
            ownerTeamId = target.ownerTeamId,
            player = player
        )

        if (isValid) {
            if (target.hostDevicePlayerId != player.id) {
                return InputOutcome(false, "wrong_device")
            }
            claimedTargetIds.add(target.targetId)
            claimedAtMs[target.targetId] = nowMs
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
        val removedIds = activeTargets
            .filter { target ->
                target.hostDevicePlayerId == playerId ||
                    (target.claimedByPlayerId == null && target.ownerPlayerId == playerId)
            }
            .map { it.targetId }
            .toSet()
        if (removedIds.isNotEmpty()) {
            activeTargets.removeAll { it.targetId in removedIds }
            removedIds.forEach { claimedAtMs.remove(it) }
        }

        // Remove any unclaimed targets that no remaining connected host device can validly interact with.
        val remainingEligibleById = players
            .filter { it.id in connectedIds }
            .associateBy { it.id }
        val orphanedIds = activeTargets
            .filter { target ->
                if (target.claimedByPlayerId != null) return@filter false
                val hostPlayer = remainingEligibleById[target.hostDevicePlayerId] ?: return@filter true
                !isTargetValidForPlayer(target.ownerPlayerId, target.ownerTeamId, hostPlayer)
            }
            .map { it.targetId }
            .toSet()
        if (orphanedIds.isNotEmpty()) {
            activeTargets.removeAll { it.targetId in orphanedIds }
            orphanedIds.forEach { claimedAtMs.remove(it) }
        }
    }

    override fun onPlayerReconnected(playerId: String, nowMs: Long) {
        if (players.any { it.id == playerId }) {
            connectedIds.add(playerId)
            if (!finished && matchId.isNotEmpty() && nowMs < endMs) {
                refillTargets(nowMs)
            }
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
        matchId = ""
        activeTargets.clear()
        claimedTargetIds.clear()
        claimedAtMs.clear()
        dedup.clear()
        scores.clear()
        invalidTaps.clear()
        lastFeedback.clear()
        endMs = 0L
        finished = false
    }

    override fun endEarly(nowMs: Long) {
        finished = true
        endMs = nowMs
        activeTargets.clear()
        claimedAtMs.clear()
    }

    private fun targetLifetimeMs(): Long = when (config.speed) {
        SpeedOption.SLOW -> 2_400L
        SpeedOption.NORMAL -> 1_600L
        SpeedOption.FAST -> 1_000L
    }

    private fun isTargetValidForPlayer(
        ownerPlayerId: String,
        ownerTeamId: Int,
        player: PlayerIdentity
    ): Boolean = when (config.target) {
        RushTargetOption.OWN_COLOR ->
            ownerPlayerId == player.id ||
                (player.teamId > 0 && ownerTeamId == player.teamId)
        RushTargetOption.OTHER_PLAYERS ->
            ownerPlayerId != player.id &&
                (player.teamId == 0 || ownerTeamId != player.teamId)
    }

    private fun validOwnersForHost(
        hostDevice: PlayerIdentity,
        eligible: List<PlayerIdentity>
    ): List<PlayerIdentity> = eligible.filter { candidate ->
        isTargetValidForPlayer(candidate.id, candidate.teamId, hostDevice)
    }

    private fun refillTargets(nowMs: Long): Boolean {
        val eligible = players.filter { it.id in connectedIds }
        if (eligible.isEmpty()) return false

        // Keep at most one active target (unclaimed or in brief claim feedback) per device
        // so targets scale cleanly across 1..16 connected phones without piling onto one screen.
        val occupiedDeviceIds = activeTargets.map { it.hostDevicePlayerId }.toMutableSet()
        val availableDevices = eligible
            .filter { it.id !in occupiedDeviceIds }
            .shuffled(random)
        if (availableDevices.isEmpty()) return false

        var added = false
        val lifetime = targetLifetimeMs()
        for (hostDevice in availableDevices) {
            val validOwners = validOwnersForHost(hostDevice, eligible)
            // Never spawn a target that the intended device cannot validly tap
            // (e.g. OTHER_PLAYERS with only 1 player or all connected players on the same team).
            if (validOwners.isEmpty()) continue

            val owner = validOwners[random.nextInt(validOwners.size)]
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
            occupiedDeviceIds.add(hostDevice.id)
            added = true
        }
        return added
    }
}
