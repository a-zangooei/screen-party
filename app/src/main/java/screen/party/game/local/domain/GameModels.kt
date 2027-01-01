package screen.party.game.local.domain

import kotlinx.serialization.Serializable

/**
 * Canonical registry of all 13 mode slots.
 * Only the first 4 modes (RUSH, HOLD, ECHO, DUEL) are implemented in v1.
 * The remaining 9 slots remain reserved so future engines can plug in without
 * changing networking, serialization envelopes, or lobby architecture.
 */
@Serializable
enum class GameModeId(val implemented: Boolean) {
    RUSH(true),
    HOLD(true),
    ECHO(true),
    DUEL(true),
    RESERVED_5(false),
    RESERVED_6(false),
    RESERVED_7(false),
    RESERVED_8(false),
    RESERVED_9(false),
    RESERVED_10(false),
    RESERVED_11(false),
    RESERVED_12(false),
    RESERVED_13(false);

    companion object {
        val PLAYABLE: List<GameModeId> = entries.filter { it.implemented }
    }
}

@Serializable
enum class ConnectionStatus {
    CONNECTED,
    RECONNECTING,
    DISCONNECTED
}

@Serializable
enum class PlayerSymbol {
    CIRCLE,
    STAR,
    DIAMOND,
    HEXAGON,
    BOLT,
    HEART,
    TRIANGLE,
    CROWN,
    SHIELD,
    FLAME,
    MOON,
    SUN,
    LEAF,
    CLOVER,
    SPARK,
    CROSS
}

@Serializable
data class PlayerPaletteSlot(
    val slotIndex: Int,
    val colorArgb: Long,
    val onColorArgb: Long,
    val symbol: PlayerSymbol
)

/**
 * 16 distinct high-contrast player identities.
 * Every color is always paired with a unique geometric symbol for color-vision accessibility.
 */
object PlayerIdentityCatalog {
    const val MAX_PLAYERS: Int = 16

    val SLOTS: List<PlayerPaletteSlot> = listOf(
        PlayerPaletteSlot(0, 0xFFFF4D6DL, 0xFFFFFFFFL, PlayerSymbol.CIRCLE),
        PlayerPaletteSlot(1, 0xFF00B4D8L, 0xFF06131AL, PlayerSymbol.TRIANGLE),
        PlayerPaletteSlot(2, 0xFFFFB703L, 0xFF1F1600L, PlayerSymbol.DIAMOND),
        PlayerPaletteSlot(3, 0xFF06D6A0L, 0xFF041C16L, PlayerSymbol.STAR),
        PlayerPaletteSlot(4, 0xFF9B5DE5L, 0xFFFFFFFFL, PlayerSymbol.HEXAGON),
        PlayerPaletteSlot(5, 0xFFFF7B00L, 0xFF1F0D00L, PlayerSymbol.BOLT),
        PlayerPaletteSlot(6, 0xFF3A86FFL, 0xFFFFFFFFL, PlayerSymbol.SHIELD),
        PlayerPaletteSlot(7, 0xFFE63946L, 0xFFFFFFFFL, PlayerSymbol.HEART),
        PlayerPaletteSlot(8, 0xFF2EC4B6L, 0xFF051C1AL, PlayerSymbol.LEAF),
        PlayerPaletteSlot(9, 0xFFF15BB5L, 0xFF1F0416L, PlayerSymbol.CROWN),
        PlayerPaletteSlot(10, 0xFF8AC926L, 0xFF141F02L, PlayerSymbol.CLOVER),
        PlayerPaletteSlot(11, 0xFF6A4C93L, 0xFFFFFFFFL, PlayerSymbol.MOON),
        PlayerPaletteSlot(12, 0xFFFFCA3AL, 0xFF211900L, PlayerSymbol.SUN),
        PlayerPaletteSlot(13, 0xFF1982C4L, 0xFFFFFFFFL, PlayerSymbol.FLAME),
        PlayerPaletteSlot(14, 0xFFFF595EL, 0xFFFFFFFFL, PlayerSymbol.SPARK),
        PlayerPaletteSlot(15, 0xFF4CC9F0L, 0xFF041B24L, PlayerSymbol.CROSS)
    )

    fun slotFor(index: Int): PlayerPaletteSlot =
        SLOTS[index.coerceIn(0, SLOTS.lastIndex)]

    fun nextAvailableSlot(usedSlots: Set<Int>): Int? =
        (0 until MAX_PLAYERS).firstOrNull { it !in usedSlots }
}

@Serializable
data class PlayerIdentity(
    val id: String,
    val name: String,
    val slotIndex: Int,
    val teamId: Int = 0, // 0 = Solo / unassigned, 1..8 = team index
    val isHost: Boolean = false,
    val isReady: Boolean = false,
    val status: ConnectionStatus = ConnectionStatus.CONNECTED,
    val orderIndex: Int = 0
) {
    val palette: PlayerPaletteSlot get() = PlayerIdentityCatalog.slotFor(slotIndex)
}

@Serializable
data class RoomSnapshot(
    val roomId: String,
    val roomCode: String,
    val hostPlayerId: String,
    val hostIp: String,
    val port: Int,
    val selectedMode: GameModeId = GameModeId.RUSH,
    val maxPlayers: Int = PlayerIdentityCatalog.MAX_PLAYERS,
    val players: List<PlayerIdentity> = emptyList(),
    val phase: RoomPhase = RoomPhase.LOBBY,
    val countdownRemainingMs: Long = 0L,
    val matchId: String? = null,
    val modeConfig: ModeConfig = ModeConfig(),
    val gameState: GameSnapshot? = null,
    val lastResult: MatchResult? = null,
    val serverTimeMs: Long = 0L,
    val stateVersion: Long = 0L
)

@Serializable
enum class RoomPhase {
    LOBBY,
    COUNTDOWN,
    PLAYING,
    RESULTS,
    HOST_PAUSED
}

@Serializable
enum class SpeedOption { SLOW, NORMAL, FAST }

@Serializable
enum class DurationOption { SHORT, NORMAL, LONG }

@Serializable
enum class RushTargetOption { OWN_COLOR, OTHER_PLAYERS }

@Serializable
enum class EchoOrderOption { NORMAL, REVERSE }

/**
 * Mode settings with exact confirmed defaults preserved:
 * - Rush: playersPerTeam=1, target=OWN_COLOR, speed=NORMAL, duration=NORMAL
 * - Hold: holdDuration=NORMAL, duration=NORMAL
 * - Echo: startingSteps=3, sequenceOrder=NORMAL, speed=NORMAL
 * - Duel: playersPerTeam=1, playersPerBattle=2, speed=NORMAL, duration=NORMAL
 */
@Serializable
data class RushConfig(
    val playersPerTeam: Int = 1,
    val target: RushTargetOption = RushTargetOption.OWN_COLOR,
    val speed: SpeedOption = SpeedOption.NORMAL,
    val duration: DurationOption = DurationOption.NORMAL,
    // Provisional configurable scoring constants
    val validTapPoints: Int = 100,
    val invalidTapPenalty: Int = 25
)

@Serializable
data class HoldConfig(
    val holdDuration: DurationOption = DurationOption.NORMAL,
    val roundDuration: DurationOption = DurationOption.NORMAL,
    // Provisional configurable scoring constant
    val completedHoldPoints: Int = 100
)

@Serializable
data class EchoConfig(
    val startingSteps: Int = 3,
    val sequenceOrder: EchoOrderOption = EchoOrderOption.NORMAL,
    val speed: SpeedOption = SpeedOption.NORMAL,
    // Provisional configurable scoring / retry constants
    val pointsPerStepCleared: Int = 100,
    val allowRetryOnMistake: Boolean = true
)

@Serializable
data class DuelConfig(
    val playersPerTeam: Int = 1,
    val playersPerBattle: Int = 2,
    val speed: SpeedOption = SpeedOption.NORMAL,
    val duration: DurationOption = DurationOption.NORMAL,
    // Provisional configurable scoring constant
    val battleWinPoints: Int = 100
)

@Serializable
data class ModeConfig(
    val rush: RushConfig = RushConfig(),
    val hold: HoldConfig = HoldConfig(),
    val echo: EchoConfig = EchoConfig(),
    val duel: DuelConfig = DuelConfig()
)
