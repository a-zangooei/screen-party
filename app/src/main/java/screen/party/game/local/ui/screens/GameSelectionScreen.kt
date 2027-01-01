package screen.party.game.local.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import screen.party.game.local.R
import screen.party.game.local.domain.DurationOption
import screen.party.game.local.domain.EchoOrderOption
import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.ModeConfig
import screen.party.game.local.domain.RushTargetOption
import screen.party.game.local.domain.SpeedOption
import screen.party.game.local.ui.MesclaUiState
import screen.party.game.local.ui.components.ModePreviewGraphic
import screen.party.game.local.ui.components.modeAccentColor

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GameSelectionScreen(
    uiState: MesclaUiState,
    onBack: () -> Unit,
    onSelectMode: (GameModeId) -> Unit,
    onUpdateConfig: (ModeConfig) -> Unit,
    onStartMatch: () -> Unit
) {
    val room = uiState.room ?: return
    val selected = room.selectedMode
    val config = room.modeConfig

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.modes_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("modes_back")) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier.widthIn(max = 580.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                GameModeId.PLAYABLE.forEach { mode ->
                    val isSelected = selected == mode
                    val accent = modeAccentColor(mode)
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectMode(mode) }
                            .testTag("mode_card_${mode.name.lowercase()}"),
                        shape = RoundedCornerShape(22.dp),
                        tonalElevation = if (isSelected) 6.dp else 2.dp,
                        border = BorderStroke(
                            width = if (isSelected) 2.5.dp else 1.dp,
                            color = if (isSelected) accent else MaterialTheme.colorScheme.outlineVariant
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            ModePreviewGraphic(mode = mode, modifier = Modifier.size(76.dp))
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = modeLabel(mode),
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = modeDescription(mode),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (isSelected) {
                                Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = accent)
                            }
                        }
                    }
                }

                // Active mode settings panel with exact confirmed defaults
                ElevatedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.modes_settings_title) + " • " + modeLabel(selected),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        when (selected) {
                            GameModeId.RUSH -> RushSettingsSection(config, onUpdateConfig)
                            GameModeId.HOLD -> HoldSettingsSection(config, onUpdateConfig)
                            GameModeId.ECHO -> EchoSettingsSection(config, onUpdateConfig)
                            GameModeId.DUEL -> DuelSettingsSection(config, onUpdateConfig)
                            else -> Unit
                        }
                    }
                }

                Text(
                    text = stringResource(R.string.modes_future_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Button(
                    onClick = onStartMatch,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(58.dp)
                        .testTag("modes_start_button"),
                    shape = RoundedCornerShape(18.dp)
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                    Spacer(Modifier.size(8.dp))
                    Text(stringResource(R.string.modes_apply_and_start), style = MaterialTheme.typography.titleMedium)
                }
                Spacer(Modifier.height(10.dp))
            }
        }
    }
}

@Composable
private fun modeDescription(mode: GameModeId): String = when (mode) {
    GameModeId.RUSH -> stringResource(R.string.mode_rush_desc)
    GameModeId.HOLD -> stringResource(R.string.mode_hold_desc)
    GameModeId.ECHO -> stringResource(R.string.mode_echo_desc)
    GameModeId.DUEL -> stringResource(R.string.mode_duel_desc)
    else -> ""
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RushSettingsSection(config: ModeConfig, onUpdate: (ModeConfig) -> Unit) {
    val rush = config.rush
    SettingRowLabel(stringResource(R.string.setting_players_per_team))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(1, 2, 3, 4, 5).forEach { count ->
            FilterChip(
                selected = rush.playersPerTeam == count,
                onClick = { onUpdate(config.copy(rush = rush.copy(playersPerTeam = count))) },
                label = { Text("$count") }
            )
        }
    }

    SettingRowLabel(stringResource(R.string.setting_target))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = rush.target == RushTargetOption.OWN_COLOR,
            onClick = { onUpdate(config.copy(rush = rush.copy(target = RushTargetOption.OWN_COLOR))) },
            label = { Text(stringResource(R.string.setting_target_own)) }
        )
        FilterChip(
            selected = rush.target == RushTargetOption.OTHER_PLAYERS,
            onClick = { onUpdate(config.copy(rush = rush.copy(target = RushTargetOption.OTHER_PLAYERS))) },
            label = { Text(stringResource(R.string.setting_target_others)) }
        )
    }

    SpeedChips(rush.speed) { onUpdate(config.copy(rush = rush.copy(speed = it))) }
    DurationChips(stringResource(R.string.setting_duration), rush.duration) {
        onUpdate(config.copy(rush = rush.copy(duration = it)))
    }
}

@Composable
private fun HoldSettingsSection(config: ModeConfig, onUpdate: (ModeConfig) -> Unit) {
    val hold = config.hold
    DurationChips(stringResource(R.string.setting_hold_duration), hold.holdDuration) {
        onUpdate(config.copy(hold = hold.copy(holdDuration = it)))
    }
    DurationChips(stringResource(R.string.setting_duration), hold.roundDuration) {
        onUpdate(config.copy(hold = hold.copy(roundDuration = it)))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EchoSettingsSection(config: ModeConfig, onUpdate: (ModeConfig) -> Unit) {
    val echo = config.echo
    SettingRowLabel(stringResource(R.string.setting_starting_steps))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(3, 2, 4).forEach { steps ->
            FilterChip(
                selected = echo.startingSteps == steps,
                onClick = { onUpdate(config.copy(echo = echo.copy(startingSteps = steps))) },
                label = { Text("$steps") }
            )
        }
    }
    SettingRowLabel(stringResource(R.string.setting_sequence_order))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = echo.sequenceOrder == EchoOrderOption.NORMAL,
            onClick = { onUpdate(config.copy(echo = echo.copy(sequenceOrder = EchoOrderOption.NORMAL))) },
            label = { Text(stringResource(R.string.setting_order_normal)) }
        )
        FilterChip(
            selected = echo.sequenceOrder == EchoOrderOption.REVERSE,
            onClick = { onUpdate(config.copy(echo = echo.copy(sequenceOrder = EchoOrderOption.REVERSE))) },
            label = { Text(stringResource(R.string.setting_order_reverse)) }
        )
    }
    SpeedChips(echo.speed) { onUpdate(config.copy(echo = echo.copy(speed = it))) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DuelSettingsSection(config: ModeConfig, onUpdate: (ModeConfig) -> Unit) {
    val duel = config.duel
    SettingRowLabel(stringResource(R.string.setting_players_per_team))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(1, 2, 3, 4, 5).forEach { count ->
            FilterChip(
                selected = duel.playersPerTeam == count,
                onClick = { onUpdate(config.copy(duel = duel.copy(playersPerTeam = count))) },
                label = { Text("$count") }
            )
        }
    }
    SettingRowLabel(stringResource(R.string.setting_players_per_battle))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(2, 3, 4).forEach { count ->
            FilterChip(
                selected = duel.playersPerBattle == count,
                onClick = { onUpdate(config.copy(duel = duel.copy(playersPerBattle = count))) },
                label = { Text("$count") }
            )
        }
    }
    SpeedChips(duel.speed) { onUpdate(config.copy(duel = duel.copy(speed = it))) }
    DurationChips(stringResource(R.string.setting_duration), duel.duration) {
        onUpdate(config.copy(duel = duel.copy(duration = it)))
    }
}

@Composable
private fun SettingRowLabel(label: String) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeedChips(selected: SpeedOption, onPick: (SpeedOption) -> Unit) {
    SettingRowLabel(stringResource(R.string.setting_speed))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            SpeedOption.NORMAL to R.string.setting_speed_normal,
            SpeedOption.SLOW to R.string.setting_speed_slow,
            SpeedOption.FAST to R.string.setting_speed_fast
        ).forEach { (opt, labelRes) ->
            FilterChip(
                selected = selected == opt,
                onClick = { onPick(opt) },
                label = { Text(stringResource(labelRes)) }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DurationChips(title: String, selected: DurationOption, onPick: (DurationOption) -> Unit) {
    SettingRowLabel(title)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            DurationOption.NORMAL to R.string.setting_duration_normal,
            DurationOption.SHORT to R.string.setting_duration_short,
            DurationOption.LONG to R.string.setting_duration_long
        ).forEach { (opt, labelRes) ->
            FilterChip(
                selected = selected == opt,
                onClick = { onPick(opt) },
                label = { Text(stringResource(labelRes)) }
            )
        }
    }
}
