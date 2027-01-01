package screen.party.game.local.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ExitToApp
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import screen.party.game.local.R
import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.PlayerIdentity
import screen.party.game.local.ui.MesclaUiState
import screen.party.game.local.ui.components.ConnectionDot
import screen.party.game.local.ui.components.LtrMonoText
import screen.party.game.local.ui.components.PlayerSymbolBadge
import screen.party.game.local.ui.components.StatusPill
import screen.party.game.local.ui.components.modeAccentColor
import screen.party.game.local.ui.theme.AccentMint

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LobbyScreen(
    uiState: MesclaUiState,
    onLeave: () -> Unit,
    onShowQr: () -> Unit,
    onSelectGameMode: () -> Unit,
    onStartMatch: () -> Unit,
    onToggleReady: () -> Unit,
    onRenamePlayer: (String, String) -> Unit,
    onSetTeam: (String, Int) -> Unit,
    onMovePlayer: (String, Int) -> Unit,
    onRemovePlayer: (String) -> Unit
) {
    val room = uiState.room ?: return
    val isHost = uiState.isHost
    var editingPlayer by remember { mutableStateOf<PlayerIdentity?>(null) }
    var renameDraft by remember { mutableStateOf("") }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(R.string.lobby_title))
                        LtrMonoText(text = room.roomCode, color = MaterialTheme.colorScheme.primary)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onLeave, modifier = Modifier.testTag("lobby_leave_button")) {
                        Icon(Icons.AutoMirrored.Rounded.ExitToApp, contentDescription = stringResource(R.string.lobby_leave_room))
                    }
                },
                actions = {
                    if (isHost) {
                        IconButton(onClick = onShowQr, modifier = Modifier.testTag("lobby_qr_button")) {
                            Icon(Icons.Rounded.QrCode2, contentDescription = stringResource(R.string.lobby_host_qr_btn))
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 18.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 600.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Summary header card
                ElevatedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = stringResource(R.string.common_players_count, room.players.size, room.maxPlayers),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = stringResource(R.string.lobby_min_players_hint),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        StatusPill(
                            label = modeLabel(room.selectedMode),
                            accent = modeAccentColor(room.selectedMode)
                        )
                    }
                }

                // Player list
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    itemsIndexed(room.players, key = { _, p -> p.id }) { index, player ->
                        PlayerLobbyCard(
                            player = player,
                            isMe = player.id == uiState.localPlayerId,
                            isHostViewing = isHost,
                            canMoveUp = index > 0,
                            canMoveDown = index < room.players.lastIndex,
                            highContrast = uiState.settings.highContrastSymbols,
                            onRename = {
                                renameDraft = player.name
                                editingPlayer = player
                            },
                            onCycleTeam = {
                                val nextTeam = if (player.teamId >= 4) 0 else player.teamId + 1
                                onSetTeam(player.id, nextTeam)
                            },
                            onMoveUp = { onMovePlayer(player.id, -1) },
                            onMoveDown = { onMovePlayer(player.id, +1) },
                            onRemove = { onRemovePlayer(player.id) }
                        )
                    }
                }

                // Bottom actions
                if (isHost) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = onSelectGameMode,
                            modifier = Modifier
                                .weight(1f)
                                .height(54.dp)
                                .testTag("lobby_select_mode_button"),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Icon(Icons.Rounded.SportsEsports, contentDescription = null)
                            Spacer(Modifier.size(6.dp))
                            Text(stringResource(R.string.lobby_select_game))
                        }
                        Button(
                            onClick = onStartMatch,
                            modifier = Modifier
                                .weight(1f)
                                .height(54.dp)
                                .testTag("lobby_start_match_button"),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                            Spacer(Modifier.size(6.dp))
                            Text(stringResource(R.string.lobby_start_match), fontWeight = FontWeight.Bold)
                        }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.lobby_waiting_host),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterHorizontally)
                        )
                        FilledTonalButton(
                            onClick = onToggleReady,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                                .testTag("lobby_toggle_ready_button"),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Icon(Icons.Rounded.CheckCircle, contentDescription = null)
                            Spacer(Modifier.size(8.dp))
                            Text(stringResource(R.string.lobby_toggle_ready))
                        }
                    }
                }
            }
        }
    }

    editingPlayer?.let { target ->
        AlertDialog(
            onDismissRequest = { editingPlayer = null },
            title = { Text(stringResource(R.string.lobby_rename_player)) },
            text = {
                OutlinedTextField(
                    value = renameDraft,
                    onValueChange = { renameDraft = it.take(20) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRenamePlayer(target.id, renameDraft)
                        editingPlayer = null
                    }
                ) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = {
                TextButton(onClick = { editingPlayer = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
private fun PlayerLobbyCard(
    player: PlayerIdentity,
    isMe: Boolean,
    isHostViewing: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    highContrast: Boolean,
    onRename: () -> Unit,
    onCycleTeam: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                PlayerSymbolBadge(
                    slotIndex = player.slotIndex,
                    size = 46.dp,
                    showHighContrastRing = highContrast
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = player.name + if (isMe) " •" else "",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        ConnectionDot(player.status)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (player.isHost) {
                            Text(
                                text = stringResource(R.string.common_host_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Text(
                            text = if (player.teamId > 0) {
                                stringResource(R.string.common_team_label, player.teamId)
                            } else {
                                stringResource(R.string.common_no_team)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stringResource(
                                if (player.isReady) R.string.common_ready else R.string.common_not_ready
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (player.isReady) AccentMint else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (isHostViewing || isMe) {
                    IconButton(onClick = onRename) {
                        Icon(Icons.Rounded.Edit, contentDescription = stringResource(R.string.lobby_rename_player))
                    }
                }
            }

            if (isHostViewing) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = player.teamId > 0,
                        onClick = onCycleTeam,
                        label = {
                            Text(
                                if (player.teamId > 0) {
                                    stringResource(R.string.common_team_label, player.teamId)
                                } else {
                                    stringResource(R.string.common_no_team)
                                }
                            )
                        },
                        leadingIcon = {
                            Icon(Icons.Rounded.Groups, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                    )
                    Row {
                        IconButton(onClick = onMoveUp, enabled = canMoveUp) {
                            Icon(Icons.Rounded.ArrowUpward, contentDescription = stringResource(R.string.lobby_move_up))
                        }
                        IconButton(onClick = onMoveDown, enabled = canMoveDown) {
                            Icon(Icons.Rounded.ArrowDownward, contentDescription = stringResource(R.string.lobby_move_down))
                        }
                        if (!player.isHost) {
                            IconButton(onClick = onRemove) {
                                Icon(
                                    Icons.Rounded.DeleteOutline,
                                    contentDescription = stringResource(R.string.lobby_remove_player),
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun modeLabel(mode: GameModeId): String = when (mode) {
    GameModeId.RUSH -> stringResource(R.string.mode_rush_name)
    GameModeId.HOLD -> stringResource(R.string.mode_hold_name)
    GameModeId.ECHO -> stringResource(R.string.mode_echo_name)
    GameModeId.DUEL -> stringResource(R.string.mode_duel_name)
    else -> mode.name
}
