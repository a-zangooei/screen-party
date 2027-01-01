package screen.party.game.local.engine.echo

import screen.party.game.local.core.MonotonicClock
import screen.party.game.local.domain.EchoConfig
import screen.party.game.local.domain.EchoOrderOption
import screen.party.game.local.domain.EchoPlayerPhase
import screen.party.game.local.domain.EchoPlayerState
import screen.party.game.local.domain.EchoSnapshot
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
import kotlin.random.Random

/**
 * Pluggable strategy so sequence generation or turn structure can change later
 * without touching the engine state machine or Compose UI.
 */
interface EchoSequenceStrategy {
    fun generateSequence(length: Int, level: Int, random: Random): List<Int>
}

class DefaultQuadrantSequenceStrategy : EchoSequenceStrategy {
    override fun generateSequence(length: Int, level: Int, random: Random): List<Int> {
        val result = mutableListOf<Int>()
        repeat(length) {
            result.add(random.nextInt(4))
        }
        return result
    }
}

/**
 * Echo Mode — Provisional Configurable Rules:
 * - 4 logical corners/quadrants (0..3)
 * - Starting steps: 2, 3 (default), 4
 * - Order: NORMAL (default) or REVERSE
 * - Speed: Slow=800ms, Normal=550ms (default), Fast=350ms per step
 * - Match duration: 75s fixed provisional round timer (or host endEarly)
 * - Simultaneous parallel player progression; clearing a level awards +100 * steps pts.
 * - Mistake shows feedback and replays the same sequence cleanly (allowRetryOnMistake=true).
 */
class EchoEngine(
    private val sequenceStrategy: EchoSequenceStrategy = DefaultQuadrantSequenceStrategy()
) : GameModeEngine {
    override val modeId: GameModeId = GameModeId.ECHO

    private var matchId: String = ""
    private var roundId: Int = 1
    private var config: EchoConfig = EchoConfig()
    private var players: List<PlayerIdentity> = emptyList()
    private var playerStates: MutableMap<String, EchoPlayerState> = mutableMapOf()
    private var scores: MutableMap<String, Int> = mutableMapOf()
    private val dedup = EventDeduplicator()
    private var seed: Long = 0L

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
        this.config = config.echo
        this.players = players
        this.seed = if (seed == 0L) clock.nowMs() else seed
        this.scores = players.associate { it.id to 0 }.toMutableMap()
        this.playerStates.clear()
        this.dedup.clear()
        this.roundId += 1

        val nowMs = clock.nowMs()
        this.durationMs = 75_000L
        this.endMs = nowMs + durationMs
        this.finished = false

        players.forEach { player ->
            playerStates[player.id] = createLevelState(player.id, level = 1, nowMs = nowMs)
        }
    }

    override fun onTick(nowMs: Long): Boolean {
        if (finished || matchId.isEmpty() || endMs <= 0L) return false
        var changed = false

        if (nowMs >= endMs) {
            finished = true
            return true
        }

        val stepMs = stepDurationMs()
        playerStates.keys.toList().forEach { playerId ->
            val st = playerStates[playerId] ?: return@forEach
            when (st.phase) {
                EchoPlayerPhase.WATCHING -> {
                    val elapsed = (nowMs - st.phaseChangedAtMs).coerceAtLeast(0L)
                    val stepIndex = (elapsed / stepMs).toInt()
                    if (stepIndex >= st.sequence.size) {
                        playerStates[playerId] = st.copy(
                            showingIndex = -1,
                            inputProgress = 0,
                            phase = EchoPlayerPhase.INPUT,
                            phaseChangedAtMs = nowMs
                        )
                        changed = true
                    } else if (stepIndex != st.showingIndex) {
                        playerStates[playerId] = st.copy(showingIndex = stepIndex)
                        changed = true
                    }
                }
                EchoPlayerPhase.SUCCESS -> {
                    if (nowMs >= st.phaseEndsAtMs) {
                        playerStates[playerId] = createLevelState(
                            playerId = playerId,
                            level = st.level + 1,
                            nowMs = nowMs,
                            completedSoFar = st.completedSequences
                        )
                        changed = true
                    }
                }
                EchoPlayerPhase.MISTAKE -> {
                    if (nowMs >= st.phaseEndsAtMs) {
                        val nextState = if (config.allowRetryOnMistake) {
                            st.copy(
                                showingIndex = 0,
                                inputProgress = 0,
                                phase = EchoPlayerPhase.WATCHING,
                                phaseChangedAtMs = nowMs,
                                phaseEndsAtMs = 0L
                            )
                        } else {
                            createLevelState(
                                playerId = playerId,
                                level = 1,
                                nowMs = nowMs,
                                completedSoFar = st.completedSequences
                            )
                        }
                        playerStates[playerId] = nextState
                        changed = true
                    }
                }
                EchoPlayerPhase.INPUT -> Unit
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
        if (finished || nowMs >= endMs) return InputOutcome(false, "match_finished")
        if (roundId != this.roundId) return InputOutcome(false, "stale_round")
        if (!dedup.checkAndMark(eventId)) return InputOutcome(false, "duplicate_event")
        if (input !is PlayerGameInput.EchoTap) return InputOutcome(false, "wrong_input_type")
        if (input.quadrant !in 0..3) return InputOutcome(false, "invalid_quadrant")

        val st = playerStates[playerId] ?: return InputOutcome(false, "unknown_player")
        if (st.phase != EchoPlayerPhase.INPUT) {
            return InputOutcome(false, "not_input_phase")
        }

        val expectedSequence = if (config.sequenceOrder == EchoOrderOption.REVERSE) {
            st.sequence.reversed()
        } else {
            st.sequence
        }

        val expectedQuadrant = expectedSequence.getOrNull(st.inputProgress)
            ?: return InputOutcome(false, "sequence_overflow")

        if (input.quadrant == expectedQuadrant) {
            val nextProgress = st.inputProgress + 1
            if (nextProgress >= expectedSequence.size) {
                val earned = st.sequence.size * config.pointsPerStepCleared
                scores[playerId] = (scores[playerId] ?: 0) + earned
                playerStates[playerId] = st.copy(
                    inputProgress = nextProgress,
                    phase = EchoPlayerPhase.SUCCESS,
                    phaseChangedAtMs = nowMs,
                    phaseEndsAtMs = nowMs + 750L,
                    completedSequences = st.completedSequences + 1
                )
                return InputOutcome(true, "sequence_cleared", feedbackTag = "ECHO_CLEAR")
            } else {
                playerStates[playerId] = st.copy(inputProgress = nextProgress)
                return InputOutcome(true, "step_ok", feedbackTag = "ECHO_STEP")
            }
        } else {
            playerStates[playerId] = st.copy(
                inputProgress = 0,
                phase = EchoPlayerPhase.MISTAKE,
                phaseChangedAtMs = nowMs,
                phaseEndsAtMs = nowMs + 850L
            )
            return InputOutcome(false, "wrong_quadrant", feedbackTag = "ECHO_MISS")
        }
    }

    override fun onPlayerDisconnected(playerId: String, nowMs: Long) {
        // Keep player's sequence & progress so reconnection resumes seamlessly.
    }

    override fun onPlayerReconnected(playerId: String, nowMs: Long) {
        val st = playerStates[playerId] ?: return
        if (st.phase == EchoPlayerPhase.WATCHING) {
            // Replay watch sequence from step 0 so returning player sees the full pattern.
            playerStates[playerId] = st.copy(
                showingIndex = 0,
                phaseChangedAtMs = nowMs
            )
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
        isFinished = finished,
        echo = EchoSnapshot(
            playerStates = playerStates.toMap(),
            isReverse = config.sequenceOrder == EchoOrderOption.REVERSE
        )
    )

    override fun buildResult(finishedAtEpochMs: Long): MatchResult {
        val playerRows = buildSortedPlayerRows(players, scores) { pid ->
            val cleared = playerStates[pid]?.completedSequences ?: 0
            "L$cleared"
        }
        val maxScore = scores.values.maxOrNull() ?: 0
        val winners = if (players.isNotEmpty() && maxScore > 0) {
            scores.filterValues { it == maxScore }.keys.toList()
        } else {
            emptyList()
        }
        return MatchResult(
            matchId = matchId,
            mode = modeId,
            isCooperative = false,
            winnerPlayerIds = winners,
            playerRows = playerRows,
            finishedAtEpochMs = finishedAtEpochMs,
            durationMs = durationMs
        )
    }

    override fun reset() {
        matchId = ""
        players = emptyList()
        playerStates.clear()
        scores.clear()
        dedup.clear()
        endMs = 0L
        finished = false
    }

    override fun endEarly(nowMs: Long) {
        finished = true
        endMs = nowMs
    }

    private fun createLevelState(
        playerId: String,
        level: Int,
        nowMs: Long,
        completedSoFar: Int = 0
    ): EchoPlayerState {
        val length = (config.startingSteps + level - 1).coerceAtLeast(2)
        // Reproducible per-level seed shared fairly across players.
        val seqRandom = Random(seed + (level * 7919L))
        val sequence = sequenceStrategy.generateSequence(length, level, seqRandom)
        return EchoPlayerState(
            playerId = playerId,
            level = level,
            sequence = sequence,
            showingIndex = 0,
            inputProgress = 0,
            phase = EchoPlayerPhase.WATCHING,
            phaseChangedAtMs = nowMs,
            phaseEndsAtMs = 0L,
            completedSequences = completedSoFar
        )
    }

    private fun stepDurationMs(): Long = when (config.speed) {
        SpeedOption.SLOW -> 800L
        SpeedOption.NORMAL -> 550L
        SpeedOption.FAST -> 350L
    }
}
