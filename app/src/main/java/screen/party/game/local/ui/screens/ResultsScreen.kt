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
import androidx.compose.material.icons.rounded.EmojiEvents
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import screen.party.game.local.R
import screen.party.game.local.ui.MesclaUiState
import screen.party.game.local.ui.components.LtrMonoText
import screen.party.game.local.ui.components.PlayerSymbolBadge
import screen.party.game.local.ui.theme.AccentAmber

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResultsScreen(
    uiState: MesclaUiState,
    onReplay: () -> Unit,
    onReturnLobby: () -> Unit
) {
    val result = uiState.room?.lastResult ?: return
    val isHost = uiState.isHost
    val winnerNames = result.playerRows
        .filter { it.playerId in result.winnerPlayerIds }
        .joinToString(" • ") { it.name }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text(stringResource(R.string.results_title)) })
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 580.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Winner banner card
                ElevatedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Rounded.EmojiEvents,
                            contentDescription = null,
                            tint = AccentAmber,
                            modifier = Modifier.size(48.dp)
                        )
                        Text(
                            text = when {
                                result.isCooperative -> stringResource(R.string.results_coop_label)
                                result.winnerPlayerIds.size > 1 -> stringResource(R.string.results_tie_label)
                                else -> stringResource(R.string.results_winner_label)
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = if (result.isCooperative) "${result.sharedScore}" else winnerNames.ifBlank { "—" },
                            style = MaterialTheme.typography.headlineLarge,
                            fontWeight = FontWeight.ExtraBold,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (result.teamRows.isNotEmpty()) {
                        item {
                            Text(
                                stringResource(R.string.results_team_scores),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        itemsIndexed(result.teamRows) { _, team ->
                            ElevatedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(14.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text(
                                            stringResource(R.string.common_team_label, team.teamId),
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Text(
                                            team.memberNames.joinToString(", "),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    LtrMonoText(text = "${team.score}", fontWeight = FontWeight.ExtraBold)
                                }
                            }
                        }
                    }

                    item {
                        Text(
                            stringResource(R.string.results_individual_scores),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    itemsIndexed(result.playerRows) { index, row ->
                        ElevatedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Text(
                                        text = "#${index + 1}",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    PlayerSymbolBadge(
                                        slotIndex = row.slotIndex,
                                        size = 38.dp,
                                        showHighContrastRing = uiState.settings.highContrastSymbols
                                    )
                                    Column {
                                        Text(row.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                        if (row.secondaryStat.isNotBlank()) {
                                            Text(
                                                row.secondaryStat,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                                LtrMonoText(text = "${row.score}", fontWeight = FontWeight.ExtraBold)
                            }
                        }
                    }
                }

                if (isHost) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = onReturnLobby,
                            modifier = Modifier
                                .weight(1f)
                                .height(54.dp)
                                .testTag("results_lobby_button"),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Icon(Icons.Rounded.Groups, contentDescription = null)
                            Spacer(Modifier.size(6.dp))
                            Text(stringResource(R.string.results_back_lobby))
                        }
                        Button(
                            onClick = onReplay,
                            modifier = Modifier
                                .weight(1f)
                                .height(54.dp)
                                .testTag("results_replay_button"),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Icon(Icons.Rounded.Replay, contentDescription = null)
                            Spacer(Modifier.size(6.dp))
                            Text(stringResource(R.string.results_replay), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}
