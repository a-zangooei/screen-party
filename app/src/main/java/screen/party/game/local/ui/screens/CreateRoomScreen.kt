package screen.party.game.local.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import screen.party.game.local.R
import screen.party.game.local.ui.MesclaUiState
import screen.party.game.local.ui.components.LtrMonoText
import screen.party.game.local.ui.components.StatusPill
import screen.party.game.local.ui.theme.AccentAmber
import screen.party.game.local.ui.theme.AccentMint

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateRoomScreen(
    uiState: MesclaUiState,
    onBack: () -> Unit,
    onOpenLobby: () -> Unit,
    onRetryHost: () -> Unit
) {
    val context = LocalContext.current
    val room = uiState.room
    val qrBitmap = remember(uiState.qrPayload) {
        if (uiState.qrPayload.isNotBlank()) {
            screen.party.game.local.qr.QrBitmapGenerator.generate(uiState.qrPayload, 512)
        } else null
    }
    val copiedMsg = stringResource(R.string.common_copied)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.create_room_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("create_room_back")) {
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
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier.widthIn(max = 560.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                when {
                    uiState.isStartingHost -> {
                        Spacer(Modifier.height(48.dp))
                        CircularProgressIndicator()
                        Text(stringResource(R.string.create_room_starting))
                    }
                    uiState.hostError != null -> {
                        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Text(uiState.hostError, color = MaterialTheme.colorScheme.error)
                                Button(onClick = onRetryHost, modifier = Modifier.testTag("host_retry_button")) {
                                    Text(stringResource(R.string.common_retry))
                                }
                            }
                        }
                    }
                    room != null -> {
                        StatusPill(
                            label = if (uiState.isAdvertising) {
                                stringResource(R.string.create_room_nsd_active)
                            } else {
                                stringResource(R.string.create_room_nsd_fallback)
                            },
                            accent = if (uiState.isAdvertising) AccentMint else AccentAmber
                        )

                        // QR card
                        ElevatedCard(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(24.dp)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                if (qrBitmap != null) {
                                    Box(
                                        modifier = Modifier
                                            .size(220.dp)
                                            .clip(RoundedCornerShape(18.dp))
                                            .background(Color.White)
                                            .padding(12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Image(
                                            bitmap = qrBitmap.asImageBitmap(),
                                            contentDescription = stringResource(R.string.create_room_code_label),
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    }
                                }
                                Text(
                                    text = stringResource(R.string.create_room_qr_hint),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }

                        // Room code + IP:port details
                        ElevatedCard(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(22.dp)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column {
                                        Text(
                                            stringResource(R.string.create_room_code_label),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        LtrMonoText(text = room.roomCode, fontWeight = FontWeight.ExtraBold)
                                    }
                                    IconButton(
                                        onClick = {
                                            copyToClipboard(context, "Mescla Code", room.roomCode)
                                            Toast.makeText(context, copiedMsg, Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier.testTag("copy_room_code_button")
                                    ) {
                                        Icon(Icons.Rounded.ContentCopy, contentDescription = stringResource(R.string.common_copy))
                                    }
                                }

                                val address = "${room.hostIp}:${room.port}"
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column {
                                        Text(
                                            stringResource(R.string.create_room_address_label),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        LtrMonoText(text = address)
                                    }
                                    IconButton(
                                        onClick = {
                                            copyToClipboard(context, "Mescla IP", address)
                                            Toast.makeText(context, copiedMsg, Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier.testTag("copy_host_ip_button")
                                    ) {
                                        Icon(Icons.Rounded.ContentCopy, contentDescription = stringResource(R.string.common_copy))
                                    }
                                }
                            }
                        }

                        // Hotspot tip
                        ElevatedCard(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(18.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                Icon(Icons.Rounded.Wifi, contentDescription = null, tint = AccentAmber)
                                Text(
                                    text = stringResource(R.string.create_room_hotspot_tip),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Button(
                            onClick = onOpenLobby,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(58.dp)
                                .testTag("open_lobby_button"),
                            shape = RoundedCornerShape(18.dp)
                        ) {
                            Icon(Icons.Rounded.Groups, contentDescription = null)
                            Spacer(Modifier.size(8.dp))
                            Text(
                                stringResource(
                                    R.string.common_players_count,
                                    room.players.size,
                                    room.maxPlayers
                                ) + " • " + stringResource(R.string.create_room_open_lobby),
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText(label, text))
}
