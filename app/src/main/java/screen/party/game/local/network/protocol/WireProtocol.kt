package screen.party.game.local.network.protocol

import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.ModeConfig
import screen.party.game.local.domain.PlayerGameInput
import screen.party.game.local.domain.RoomSnapshot
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

const val PROTOCOL_VERSION: Int = 1
const val DEFAULT_SERVER_PORT: Int = 8765
const val NSD_SERVICE_TYPE: String = "_mescla._tcp."

val MesclaJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    classDiscriminator = "kind"
}

@Serializable
sealed interface ClientMessage {
    @Serializable
    data class JoinRequest(
        val protocolVersion: Int = PROTOCOL_VERSION,
        val displayName: String,
        val roomCode: String = "",
        val reconnectToken: String? = null,
        val clientSentAtMs: Long = 0L,
        val joinRequestId: String = ""
    ) : ClientMessage

    @Serializable
    data class SetReady(
        val ready: Boolean,
        val seq: Long
    ) : ClientMessage

    @Serializable
    data class RenameSelf(
        val newName: String,
        val seq: Long
    ) : ClientMessage

    @Serializable
    data class GameInput(
        val eventId: String,
        val roundId: Int,
        val seq: Long,
        val clientSentAtMs: Long,
        val input: PlayerGameInput
    ) : ClientMessage

    @Serializable
    data class Ping(
        val clientSentAtMs: Long,
        val seq: Long
    ) : ClientMessage

    @Serializable
    data class SyncProbeReply(
        val probeId: Long,
        val serverSentAtMs: Long,
        val clientTimeMs: Long
    ) : ClientMessage

    @Serializable
    data class Leave(
        val seq: Long = 0L
    ) : ClientMessage
}

@Serializable
sealed interface ServerMessage {
    @Serializable
    data class JoinAccepted(
        val protocolVersion: Int = PROTOCOL_VERSION,
        val playerId: String,
        val sessionToken: String,
        val room: RoomSnapshot
    ) : ServerMessage

    @Serializable
    data class JoinRejected(
        val reason: String
    ) : ServerMessage

    @Serializable
    data class StateUpdate(
        val room: RoomSnapshot
    ) : ServerMessage

    @Serializable
    data class InputAck(
        val eventId: String,
        val accepted: Boolean,
        val reason: String,
        val feedbackTag: String? = null
    ) : ServerMessage

    @Serializable
    data class Pong(
        val clientSentAtMs: Long,
        val serverNowMs: Long
    ) : ServerMessage

    @Serializable
    data class SyncProbe(
        val probeId: Long,
        val serverSentAtMs: Long
    ) : ServerMessage

    @Serializable
    data class ErrorNotice(
        val code: String,
        val message: String
    ) : ServerMessage

    @Serializable
    data class HostClosing(
        val reason: String
    ) : ServerMessage
}

fun encodeClientMessage(msg: ClientMessage): String =
    MesclaJson.encodeToString(ClientMessage.serializer(), msg)

fun decodeClientMessage(raw: String): ClientMessage? =
    runCatching { MesclaJson.decodeFromString(ClientMessage.serializer(), raw) }.getOrNull()

fun encodeServerMessage(msg: ServerMessage): String =
    MesclaJson.encodeToString(ServerMessage.serializer(), msg)

fun decodeServerMessage(raw: String): ServerMessage? =
    runCatching { MesclaJson.decodeFromString(ServerMessage.serializer(), raw) }.getOrNull()

/**
 * Offline QR payload helper: mescla://join?ip=192.168.1.42&port=8765&code=ABC123
 */
data class RoomJoinInfo(
    val hostIp: String,
    val port: Int,
    val roomCode: String
)

object RoomQrCodec {
    fun encode(info: RoomJoinInfo): String {
        val ip = URLEncoder.encode(info.hostIp, "UTF-8")
        val code = URLEncoder.encode(info.roomCode, "UTF-8")
        return "mescla://join?ip=$ip&port=${info.port}&code=$code"
    }

    fun decode(raw: String): RoomJoinInfo? {
        val trimmed = raw.trim()
        // Support URI format
        if (trimmed.startsWith("mescla://", ignoreCase = true)) {
            return runCatching {
                val uri = URI(trimmed)
                val params = (uri.rawQuery ?: "").split("&")
                    .mapNotNull { part ->
                        val eq = part.indexOf('=')
                        if (eq <= 0) null else {
                            URLDecoder.decode(part.substring(0, eq), "UTF-8") to
                                URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                        }
                    }.toMap()
                val ip = params["ip"]?.takeIf { isValidHostOrIp(it) } ?: return null
                val port = params["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                val code = params["code"]?.trim().orEmpty()
                RoomJoinInfo(ip, port, code)
            }.getOrNull()
        }
        // Fallback: ip:port
        val parts = trimmed.split(":")
        if (parts.size == 2 && isValidHostOrIp(parts[0])) {
            val port = parts[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return RoomJoinInfo(parts[0].trim(), port, "")
        }
        return null
    }

    fun isValidHostOrIp(value: String): Boolean {
        val v = value.trim()
        if (v.isEmpty()) return false
        if (v.equals("localhost", ignoreCase = true)) return true
        val octets = v.split(".")
        if (octets.size == 4 && octets.all { it.toIntOrNull() in 0..255 }) return true
        return false
    }
}

data class HostRoomSettingsUpdate(
    val selectedMode: GameModeId? = null,
    val modeConfig: ModeConfig? = null
)
