package screen.party.game.local.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import screen.party.game.local.core.AppContainer
import screen.party.game.local.data.AppLanguage
import screen.party.game.local.data.MatchHistoryEntity
import screen.party.game.local.data.ThemePreference
import screen.party.game.local.data.UserSettings
import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.ModeConfig
import screen.party.game.local.domain.PlayerGameInput
import screen.party.game.local.domain.RoomPhase
import screen.party.game.local.domain.RoomSnapshot
import screen.party.game.local.network.client.ClientConnectionState
import screen.party.game.local.network.discovery.DiscoveredRoom
import screen.party.game.local.network.protocol.DEFAULT_SERVER_PORT
import screen.party.game.local.network.protocol.RoomJoinInfo
import screen.party.game.local.network.protocol.RoomQrCodec
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class SessionRole { NONE, HOST, CLIENT }

data class MesclaUiState(
    val role: SessionRole = SessionRole.NONE,
    val localPlayerId: String? = null,
    val room: RoomSnapshot? = null,
    val hostIp: String = "127.0.0.1",
    val hostPort: Int = DEFAULT_SERVER_PORT,
    val isStartingHost: Boolean = false,
    val hostError: String? = null,
    val isAdvertising: Boolean = false,
    val isBrowsing: Boolean = false,
    val discoveredRooms: List<DiscoveredRoom> = emptyList(),
    val clientConnection: ClientConnectionState = ClientConnectionState.Idle,
    val joinError: String? = null,
    val settings: UserSettings = UserSettings(),
    val matchHistory: List<MatchHistoryEntity> = emptyList()
) {
    val isHost: Boolean get() = role == SessionRole.HOST
    val qrPayload: String
        get() = room?.let {
            RoomQrCodec.encode(RoomJoinInfo(it.hostIp, it.port, it.roomCode))
        }.orEmpty()
}

class MesclaViewModel(private val container: AppContainer) : ViewModel() {
    private val _role = MutableStateFlow(SessionRole.NONE)
    private val _isStartingHost = MutableStateFlow(false)
    private val _hostError = MutableStateFlow<String?>(null)
    private val _joinError = MutableStateFlow<String?>(null)
    private val _hostIp = MutableStateFlow(container.discoveryManager.resolveLocalIpv4Address())

    private val _feedbackEvents = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val feedbackEvents: SharedFlow<String> = _feedbackEvents.asSharedFlow()

    private val recordedClientMatchIds = linkedSetOf<String>()

    private val settingsFlow = container.settingsRepository.settingsFlow
    private val historyFlow = container.matchHistoryRepository.history

    val uiState: StateFlow<MesclaUiState> = combine(
        combine(_role, _isStartingHost, _hostError, _joinError, _hostIp) { r, starting, herr, jerr, ip ->
            HostMeta(r, starting, herr, jerr, ip)
        },
        combine(
            container.hostServer.roomState,
            container.client.roomState,
            container.client.connectionState,
            container.discoveryManager.discoveredRooms,
            container.discoveryManager.isAdvertising
        ) { hostRoom, clientRoom, clientConn, discovered, adv ->
            NetMeta(hostRoom, clientRoom, clientConn, discovered, adv)
        },
        combine(
            container.discoveryManager.isBrowsing,
            settingsFlow,
            historyFlow
        ) { browsing, settings, history ->
            Triple(browsing, settings, history)
        }
    ) { hostMeta, netMeta, (browsing, settings, history) ->
        val activeRoom = when (hostMeta.role) {
            SessionRole.HOST -> netMeta.hostRoom
            SessionRole.CLIENT -> netMeta.clientRoom
            SessionRole.NONE -> null
        }
        val myId = when (hostMeta.role) {
            SessionRole.HOST -> container.hostServer.getHostPlayerId()
            SessionRole.CLIENT -> container.client.playerId()
            SessionRole.NONE -> null
        }
        MesclaUiState(
            role = hostMeta.role,
            localPlayerId = myId,
            room = activeRoom,
            hostIp = hostMeta.hostIp,
            hostPort = activeRoom?.port ?: DEFAULT_SERVER_PORT,
            isStartingHost = hostMeta.isStartingHost,
            hostError = hostMeta.hostError,
            isAdvertising = netMeta.isAdvertising,
            isBrowsing = browsing,
            discoveredRooms = netMeta.discoveredRooms,
            clientConnection = netMeta.clientConnection,
            joinError = hostMeta.joinError,
            settings = settings,
            matchHistory = history
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = MesclaUiState(hostIp = _hostIp.value)
    )

    init {
        viewModelScope.launch {
            container.hostServer.hostFeedback.collect { tag ->
                if (tag != null) {
                    emitFeedback(tag)
                    container.hostServer.consumeHostFeedback()
                }
            }
        }
        viewModelScope.launch {
            container.client.inputAcks.collect { ack ->
                if (ack.feedbackTag != null) {
                    emitFeedback(ack.feedbackTag)
                }
            }
        }
        viewModelScope.launch {
            container.client.roomState.collect { room ->
                if (_role.value != SessionRole.CLIENT || room == null) return@collect
                if (room.phase != RoomPhase.RESULTS) return@collect
                val result = room.lastResult ?: return@collect
                if (result.matchId.isBlank()) return@collect
                val shouldRecord = synchronized(recordedClientMatchIds) {
                    if (recordedClientMatchIds.contains(result.matchId)) {
                        false
                    } else {
                        recordedClientMatchIds.add(result.matchId)
                        while (recordedClientMatchIds.size > 128) {
                            val it = recordedClientMatchIds.iterator()
                            if (it.hasNext()) {
                                it.next()
                                it.remove()
                            }
                        }
                        true
                    }
                }
                if (shouldRecord) {
                    container.matchHistoryRepository.record(result)
                }
            }
        }
    }

    private fun emitFeedback(tag: String) {
        val s = uiState.value.settings
        when (tag) {
            "HIT", "HOLD_COMPLETE", "ECHO_CLEAR", "DUEL_WIN" ->
                container.feedbackManager.tapSuccess(s.soundEnabled, s.vibrationEnabled)
            "MISS", "ECHO_MISS", "EARLY" ->
                container.feedbackManager.tapError(s.soundEnabled, s.vibrationEnabled)
            "HOLD_START", "ECHO_STEP" ->
                container.feedbackManager.subtleTick(s.soundEnabled, s.vibrationEnabled)
        }
        _feedbackEvents.tryEmit(tag)
    }

    // ---- Host Room Lifecycle ----

    fun createRoom() {
        viewModelScope.launch {
            _isStartingHost.value = true
            _hostError.value = null
            _joinError.value = null
            container.client.disconnect(sendLeave = false)
            container.discoveryManager.stopBrowsing()

            val ip = container.discoveryManager.resolveLocalIpv4Address()
            _hostIp.value = ip
            val name = uiState.value.settings.playerName.ifBlank {
                if (uiState.value.settings.language == AppLanguage.PERSIAN) "میزبان" else "Host"
            }
            val result = runCatching {
                container.hostServer.start(
                    hostDisplayName = name,
                    hostIpAddress = ip,
                    requestedPort = DEFAULT_SERVER_PORT
                )
            }
            result.onSuccess { port ->
                _role.value = SessionRole.HOST
                container.discoveryManager.startAdvertising(container.hostServer.currentRoomCode(), port)
            }.onFailure { err ->
                // Retry on ephemeral port if 8765 is already bound on the device
                val fallback = runCatching {
                    container.hostServer.start(
                        hostDisplayName = name,
                        hostIpAddress = ip,
                        requestedPort = 0
                    )
                }
                fallback.onSuccess { port ->
                    _role.value = SessionRole.HOST
                    container.discoveryManager.startAdvertising(container.hostServer.currentRoomCode(), port)
                }.onFailure {
                    _hostError.value = err.message ?: "server_start_failed"
                }
            }
            _isStartingHost.value = false
        }
    }

    fun leaveOrCloseRoom() {
        viewModelScope.launch {
            container.discoveryManager.stopAdvertising()
            container.discoveryManager.stopBrowsing()
            when (_role.value) {
                SessionRole.HOST -> container.hostServer.stop()
                SessionRole.CLIENT -> container.client.disconnect(sendLeave = true)
                SessionRole.NONE -> Unit
            }
            _role.value = SessionRole.NONE
            _joinError.value = null
            _hostError.value = null
        }
    }

    // ---- Client Discovery & Join ----

    fun startDiscovery() {
        container.discoveryManager.startBrowsing()
    }

    fun stopDiscovery() {
        container.discoveryManager.stopBrowsing()
    }

    fun joinRoom(hostIp: String, port: Int, roomCode: String = "") {
        val cleanIp = hostIp.trim()
        if (!RoomQrCodec.isValidHostOrIp(cleanIp) || port !in 1..65535) {
            _joinError.value = "invalid_ip"
            return
        }
        viewModelScope.launch {
            _joinError.value = null
            container.hostServer.stop()
            container.discoveryManager.stopAdvertising()
            val name = uiState.value.settings.playerName.ifBlank {
                if (uiState.value.settings.language == AppLanguage.PERSIAN) "بازیکن" else "Player"
            }
            _role.value = SessionRole.CLIENT
            container.client.connect(
                hostIp = cleanIp,
                port = port,
                roomCode = roomCode.trim(),
                displayName = name
            )
        }
    }

    fun joinFromQrPayload(raw: String): Boolean {
        val info = RoomQrCodec.decode(raw) ?: run {
            _joinError.value = "invalid_qr"
            return false
        }
        stopDiscovery()
        joinRoom(info.hostIp, info.port, info.roomCode)
        return true
    }

    fun clearJoinError() {
        _joinError.value = null
    }

    // ---- Lobby Controls ----

    fun toggleReady() {
        when (_role.value) {
            SessionRole.HOST -> viewModelScope.launch { container.hostServer.toggleHostReady() }
            SessionRole.CLIENT -> {
                val me = uiState.value.room?.players?.find { it.id == uiState.value.localPlayerId }
                container.client.sendSetReady(!(me?.isReady ?: false))
            }
            SessionRole.NONE -> Unit
        }
    }

    fun renamePlayer(playerId: String, newName: String) {
        if (_role.value == SessionRole.HOST) {
            viewModelScope.launch { container.hostServer.renamePlayer(playerId, newName) }
        } else if (playerId == uiState.value.localPlayerId) {
            container.client.sendRename(newName)
        }
    }

    fun setPlayerTeam(playerId: String, teamId: Int) {
        if (_role.value == SessionRole.HOST) {
            viewModelScope.launch { container.hostServer.setPlayerTeam(playerId, teamId) }
        }
    }

    fun movePlayer(playerId: String, delta: Int) {
        if (_role.value == SessionRole.HOST) {
            viewModelScope.launch { container.hostServer.movePlayer(playerId, delta) }
        }
    }

    fun removePlayer(playerId: String) {
        if (_role.value == SessionRole.HOST) {
            viewModelScope.launch { container.hostServer.removePlayer(playerId) }
        }
    }

    fun selectMode(modeId: GameModeId) {
        if (_role.value == SessionRole.HOST) {
            viewModelScope.launch { container.hostServer.selectMode(modeId) }
        }
    }

    fun updateModeConfig(config: ModeConfig) {
        if (_role.value == SessionRole.HOST) {
            viewModelScope.launch { container.hostServer.updateModeConfig(config) }
        }
    }

    fun startMatch() {
        if (_role.value == SessionRole.HOST) {
            viewModelScope.launch { container.hostServer.startMatchCountdown(3_000L) }
        }
    }

    fun endOrCancelMatch() {
        if (_role.value == SessionRole.HOST) {
            viewModelScope.launch { container.hostServer.cancelOrEndMatch() }
        }
    }

    fun returnToLobby() {
        if (_role.value == SessionRole.HOST) {
            viewModelScope.launch { container.hostServer.returnToLobby() }
        }
    }

    // ---- Active Gameplay Input ----

    fun sendGameInput(input: PlayerGameInput) {
        val room = uiState.value.room ?: return
        val roundId = room.gameState?.roundId ?: return
        if (room.phase != RoomPhase.PLAYING) return

        when (_role.value) {
            SessionRole.HOST -> viewModelScope.launch {
                container.hostServer.submitHostGameInput(input)
            }
            SessionRole.CLIENT -> {
                container.client.sendGameInput(roundId = roundId, input = input)
            }
            SessionRole.NONE -> Unit
        }
    }

    // ---- Settings & History ----

    fun setLanguage(language: AppLanguage) = viewModelScope.launch {
        container.settingsRepository.setLanguage(language)
    }

    fun setTheme(theme: ThemePreference) = viewModelScope.launch {
        container.settingsRepository.setTheme(theme)
    }

    fun setSound(enabled: Boolean) = viewModelScope.launch {
        container.settingsRepository.setSound(enabled)
    }

    fun setVibration(enabled: Boolean) = viewModelScope.launch {
        container.settingsRepository.setVibration(enabled)
    }

    fun setBoostBrightness(enabled: Boolean) = viewModelScope.launch {
        container.settingsRepository.setBoostBrightness(enabled)
    }

    fun setHighContrastSymbols(enabled: Boolean) = viewModelScope.launch {
        container.settingsRepository.setHighContrastSymbols(enabled)
    }

    fun setPlayerName(name: String) = viewModelScope.launch {
        container.settingsRepository.setPlayerName(name)
    }

    fun clearHistory() = viewModelScope.launch {
        container.matchHistoryRepository.clearAll()
    }

    private data class HostMeta(
        val role: SessionRole,
        val isStartingHost: Boolean,
        val hostError: String?,
        val joinError: String?,
        val hostIp: String
    )

    private data class NetMeta(
        val hostRoom: RoomSnapshot?,
        val clientRoom: RoomSnapshot?,
        val clientConnection: ClientConnectionState,
        val discoveredRooms: List<DiscoveredRoom>,
        val isAdvertising: Boolean
    )

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return MesclaViewModel(container) as T
        }
    }
}
