package screen.party.game.local.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import screen.party.game.local.R
import screen.party.game.local.domain.DuelBattlePhase
import screen.party.game.local.domain.EchoPlayerPhase
import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.GameSnapshot
import screen.party.game.local.domain.PlayerGameInput
import screen.party.game.local.domain.PlayerIdentity
import screen.party.game.local.domain.RoomPhase
import screen.party.game.local.engine.rush.visibleRushTargetsForDevice
import screen.party.game.local.network.client.ClientConnectionState
import screen.party.game.local.ui.MesclaUiState
import screen.party.game.local.ui.components.ConnectionDot
import screen.party.game.local.ui.components.LtrMonoText
import screen.party.game.local.ui.components.PlayerSymbolBadge
import screen.party.game.local.ui.components.playerOnColor
import screen.party.game.local.ui.components.playerTileColor
import screen.party.game.local.ui.theme.AccentAmber
import screen.party.game.local.ui.theme.AccentCoral
import screen.party.game.local.ui.theme.AccentCyan
import screen.party.game.local.ui.theme.AccentMint
import screen.party.game.local.ui.theme.AccentViolet
import screen.party.game.local.ui.theme.StatusDisconnected
import kotlin.math.ceil

@Composable
fun GamePlayScreen(
    uiState: MesclaUiState,
    onSendInput: (PlayerGameInput) -> Unit,
    onEndMatch: () -> Unit,
    onReturnHome: () -> Unit
) {
    val room = uiState.room
    val hostDisconnected = uiState.clientConnection is ClientConnectionState.HostDisconnected

    if (hostDisconnected || room == null) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.game_host_disconnected_title)) },
            text = { Text(stringResource(R.string.game_host_disconnected_body)) },
            confirmButton = {
                TextButton(onClick = onReturnHome, modifier = Modifier.testTag("host_lost_home_button")) {
                    Text(stringResource(R.string.game_return_home))
                }
            }
        )
        return
    }

    val localPlayer = room.players.find { it.id == uiState.localPlayerId } ?: room.players.first()
    val snapshot = room.gameState
    val isCoop = snapshot?.mode == GameModeId.HOLD
    val scoreDisplay = if (isCoop) {
        snapshot?.sharedScore ?: 0
    } else {
        snapshot?.scoresByPlayer?.get(localPlayer.id) ?: 0
    }
    val remainingSec = ceil((snapshot?.remainingMs ?: 0L) / 1000.0).toInt().coerceAtLeast(0)

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Minimal high-contrast status bar readable flat on a table
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        PlayerSymbolBadge(
                            slotIndex = localPlayer.slotIndex,
                            size = 38.dp,
                            showHighContrastRing = uiState.settings.highContrastSymbols
                        )
                        ConnectionDot(localPlayer.status)
                        Column {
                            Text(
                                text = stringResource(
                                    if (isCoop) R.string.game_shared_score_label else R.string.game_score_label
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            LtrMonoText(text = "$scoreDisplay", fontWeight = FontWeight.ExtraBold)
                        }
                    }

                    // Timer pill
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        LtrMonoText(
                            text = "${remainingSec}s",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            color = if (remainingSec <= 5 && room.phase == RoomPhase.PLAYING) {
                                StatusDisconnected
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            fontWeight = FontWeight.ExtraBold
                        )
                    }

                    if (uiState.isHost) {
                        IconButton(onClick = onEndMatch, modifier = Modifier.testTag("game_end_button")) {
                            Icon(
                                Icons.Rounded.Stop,
                                contentDescription = stringResource(R.string.game_end_match),
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    } else {
                        Spacer(Modifier.size(48.dp))
                    }
                }

                // Full-screen mode arena
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(12.dp)
                ) {
                    if (snapshot != null) {
                        when (snapshot.mode) {
                            GameModeId.RUSH -> RushArena(
                                snapshot = snapshot,
                                localDevicePlayerId = uiState.localPlayerId.orEmpty(),
                                players = room.players,
                                highContrast = uiState.settings.highContrastSymbols,
                                onTap = { targetId, ownerId ->
                                    onSendInput(PlayerGameInput.RushTap(targetId, ownerId))
                                }
                            )
                            GameModeId.HOLD -> HoldArena(
                                snapshot = snapshot,
                                localPlayer = localPlayer,
                                onHoldDown = { onSendInput(PlayerGameInput.HoldDown("hold_${localPlayer.id}")) },
                                onHoldUp = { onSendInput(PlayerGameInput.HoldUp("hold_${localPlayer.id}")) }
                            )
                            GameModeId.ECHO -> EchoArena(
                                snapshot = snapshot,
                                localPlayer = localPlayer,
                                onQuadrantTap = { q -> onSendInput(PlayerGameInput.EchoTap(q)) }
                            )
                            GameModeId.DUEL -> DuelArena(
                                snapshot = snapshot,
                                localPlayer = localPlayer,
                                players = room.players,
                                onDuelTap = { battleId -> onSendInput(PlayerGameInput.DuelTap(battleId)) }
                            )
                            else -> Unit
                        }
                    }
                }
            }

            // Synchronized countdown overlay
            if (room.phase == RoomPhase.COUNTDOWN) {
                val secs = ceil(room.countdownRemainingMs / 1000.0).toInt().coerceAtLeast(1)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background.copy(alpha = 0.88f)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.game_countdown_ready),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = "$secs",
                            fontSize = 96.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RushArena(
    snapshot: GameSnapshot,
    localDevicePlayerId: String,
    players: List<PlayerIdentity>,
    highContrast: Boolean,
    onTap: (String, String) -> Unit
) {
    val rush = snapshot.rush ?: return
    val targets = visibleRushTargetsForDevice(rush.activeTargets, localDevicePlayerId)
    val feedback = rush.lastFeedbackByPlayer[localDevicePlayerId]

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Live compact leaderboard strip
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            players.take(4).forEach { p ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = playerTileColor(p.slotIndex).copy(alpha = 0.18f),
                    modifier = Modifier.weight(1f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        PlayerSymbolBadge(p.slotIndex, size = 22.dp, showHighContrastRing = highContrast)
                        Text(
                            text = "${snapshot.scoresByPlayer[p.id] ?: 0}",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        // Giant tactile target tiles
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (targets.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = stringResource(R.string.rush_tap_target),
                        style = MaterialTheme.typography.displayMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                targets.forEach { target ->
                    val claimed = target.claimedByPlayerId != null
                    val tileBg = playerTileColor(target.ownerSlotIndex)
                    val tileFg = playerOnColor(target.ownerSlotIndex)
                    val scale by animateFloatAsState(
                        targetValue = if (claimed) 0.94f else 1f,
                        animationSpec = spring(),
                        label = "rush_scale"
                    )
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .scale(scale)
                            .clip(RoundedCornerShape(28.dp))
                            .clickable(enabled = !claimed) {
                                onTap(target.targetId, target.ownerPlayerId)
                            }
                            .testTag("rush_target_${target.targetId}"),
                        shape = RoundedCornerShape(28.dp),
                        color = if (claimed) tileBg.copy(alpha = 0.35f) else tileBg
                    ) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                PlayerSymbolBadge(
                                    slotIndex = target.ownerSlotIndex,
                                    size = 78.dp,
                                    showHighContrastRing = true
                                )
                                Text(
                                    text = if (claimed && target.claimedByPlayerId == localDevicePlayerId && feedback != null) {
                                        feedback
                                    } else {
                                        stringResource(R.string.rush_tap_target)
                                    },
                                    style = MaterialTheme.typography.headlineLarge,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = tileFg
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
private fun HoldArena(
    snapshot: GameSnapshot,
    localPlayer: PlayerIdentity,
    onHoldDown: () -> Unit,
    onHoldUp: () -> Unit
) {
    val hold = snapshot.hold ?: return
    val myActive = hold.activeHolds[localPlayer.id]
    val progress by animateFloatAsState(
        targetValue = myActive?.progress ?: 0f,
        animationSpec = spring(stiffness = 280f),
        label = "hold_progress"
    )
    val baseColor = playerTileColor(localPlayer.slotIndex)
    val activeCount = hold.activeHolds.size

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(32.dp))
            .background(baseColor.copy(alpha = if (myActive != null) 0.25f else 0.14f))
            .pointerInput(localPlayer.id) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    onHoldDown()
                    waitForUpOrCancellation()
                    onHoldUp()
                }
            }
            .testTag("hold_touch_pad"),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(260.dp)) {
            val stroke = 26.dp.toPx()
            val inset = stroke / 2f
            drawCircle(
                color = baseColor.copy(alpha = 0.24f),
                radius = (size.minDimension - stroke) / 2f,
                style = Stroke(width = stroke)
            )
            drawArc(
                color = baseColor,
                startAngle = -90f,
                sweepAngle = 360f * progress,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = Size(size.width - stroke, size.height - stroke),
                style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            PlayerSymbolBadge(slotIndex = localPlayer.slotIndex, size = 64.dp, showHighContrastRing = true)
            Text(
                text = stringResource(
                    if (myActive != null) R.string.hold_keep_holding else R.string.hold_press_instruction
                ),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                text = "×${hold.completedHoldsTotal}  •  $activeCount",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun EchoArena(
    snapshot: GameSnapshot,
    localPlayer: PlayerIdentity,
    onQuadrantTap: (Int) -> Unit
) {
    val echo = snapshot.echo ?: return
    val myState = echo.playerStates[localPlayer.id] ?: return
    val quadColors = listOf(AccentCoral, AccentCyan, AccentAmber, AccentViolet)

    val phaseText = when (myState.phase) {
        EchoPlayerPhase.WATCHING -> stringResource(R.string.echo_watch_phase)
        EchoPlayerPhase.INPUT -> stringResource(R.string.echo_repeat_phase)
        EchoPlayerPhase.SUCCESS -> stringResource(R.string.echo_success)
        EchoPlayerPhase.MISTAKE -> stringResource(R.string.echo_mistake)
    }

    // Keep quadrant positions strictly fixed in LTR so physical corners match across phones.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.echo_level_label, myState.level),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = if (echo.isReverse) {
                        "$phaseText • ${stringResource(R.string.echo_reverse_badge)}"
                    } else phaseText,
                    style = MaterialTheme.typography.titleMedium,
                    color = when (myState.phase) {
                        EchoPlayerPhase.SUCCESS -> AccentMint
                        EchoPlayerPhase.MISTAKE -> StatusDisconnected
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                for (row in 0..1) {
                    Row(modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        for (col in 0..1) {
                            val quad = row * 2 + col
                            val isLit = myState.phase == EchoPlayerPhase.WATCHING &&
                                myState.sequence.getOrNull(myState.showingIndex) == quad
                            val base = quadColors[quad]
                            val bg by animateColorAsState(
                                targetValue = if (isLit) base else base.copy(alpha = 0.28f),
                                label = "echo_quad_$quad"
                            )
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxSize()
                                    .clip(RoundedCornerShape(28.dp))
                                    .clickable(enabled = myState.phase == EchoPlayerPhase.INPUT) {
                                        onQuadrantTap(quad)
                                    }
                                    .testTag("echo_quadrant_$quad"),
                                shape = RoundedCornerShape(28.dp),
                                color = bg
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = "${quad + 1}",
                                        fontSize = 36.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = if (isLit) Color.White else MaterialTheme.colorScheme.onBackground.copy(alpha = 0.65f)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DuelArena(
    snapshot: GameSnapshot,
    localPlayer: PlayerIdentity,
    players: List<PlayerIdentity>,
    onDuelTap: (String) -> Unit
) {
    val duel = snapshot.duel ?: return
    val inBattle = localPlayer.id in duel.participantIds
    val falseStarted = localPlayer.id in duel.falseStartPlayerIds

    val arenaColor by animateColorAsState(
        targetValue = when {
            duel.phase == DuelBattlePhase.SIGNAL && inBattle && !falseStarted -> AccentMint
            duel.phase == DuelBattlePhase.WAITING && inBattle -> AccentAmber.copy(alpha = 0.26f)
            falseStarted -> StatusDisconnected.copy(alpha = 0.35f)
            else -> MaterialTheme.colorScheme.surfaceVariant
        },
        label = "duel_bg"
    )

    val centerText = when {
        !inBattle -> stringResource(R.string.duel_spectating)
        falseStarted -> stringResource(R.string.duel_false_start)
        duel.phase == DuelBattlePhase.WAITING -> stringResource(R.string.duel_wait_phase)
        duel.phase == DuelBattlePhase.SIGNAL -> stringResource(R.string.duel_go_phase)
        duel.phase == DuelBattlePhase.RESOLVED && duel.winnerPlayerId != null -> {
            val winner = players.find { it.id == duel.winnerPlayerId }?.name.orEmpty()
            "$winner\n" + stringResource(R.string.duel_won_ms, duel.winningReactionMs ?: 0L)
        }
        else -> stringResource(R.string.duel_spectating)
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(32.dp))
            .clickable(enabled = inBattle && !falseStarted && duel.phase != DuelBattlePhase.RESOLVED) {
                onDuelTap(duel.battleId)
            }
            .testTag("duel_tap_pad"),
        shape = RoundedCornerShape(32.dp),
        color = arenaColor
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.padding(24.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    duel.participantIds.forEach { pid ->
                        val p = players.find { it.id == pid } ?: return@forEach
                        PlayerSymbolBadge(p.slotIndex, size = 48.dp, showHighContrastRing = true)
                    }
                }
                Text(
                    text = centerText,
                    style = MaterialTheme.typography.displayMedium,
                    fontWeight = FontWeight.ExtraBold,
                    textAlign = TextAlign.Center,
                    color = if (duel.phase == DuelBattlePhase.SIGNAL && inBattle && !falseStarted) {
                        Color(0xFF062119)
                    } else {
                        MaterialTheme.colorScheme.onBackground
                    }
                )
            }
        }
    }
}
