package screen.party.game.local.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import screen.party.game.local.R
import screen.party.game.local.network.client.ClientConnectionState
import screen.party.game.local.network.protocol.DEFAULT_SERVER_PORT
import screen.party.game.local.qr.OfflineQrAnalyzer
import screen.party.game.local.ui.MesclaUiState
import screen.party.game.local.ui.components.LtrMonoText
import screen.party.game.local.ui.theme.AccentAmber
import screen.party.game.local.ui.theme.AccentCyan
import java.util.concurrent.Executors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JoinRoomScreen(
    uiState: MesclaUiState,
    onBack: () -> Unit,
    onStartDiscovery: () -> Unit,
    onStopDiscovery: () -> Unit,
    onJoinManual: (String, Int, String) -> Unit,
    onQrScanned: (String) -> Boolean
) {
    val context = LocalContext.current
    var ipInput by remember { mutableStateOf("192.168.") }
    var portInput by remember { mutableStateOf(DEFAULT_SERVER_PORT.toString()) }
    var codeInput by remember { mutableStateOf("") }
    var showScanner by remember { mutableStateOf(false) }
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        if (granted) showScanner = true
    }

    LaunchedEffect(Unit) { onStartDiscovery() }
    DisposableEffect(Unit) {
        onDispose { onStopDiscovery() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.join_room_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("join_room_back")) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    IconButton(onClick = onStartDiscovery, modifier = Modifier.testTag("refresh_discovery_button")) {
                        Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.common_retry))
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
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // QR scanner section
                FilledTonalButton(
                    onClick = {
                        if (showScanner) {
                            showScanner = false
                        } else if (hasCameraPermission) {
                            showScanner = true
                        } else {
                            permissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .testTag("scan_qr_button"),
                    shape = RoundedCornerShape(18.dp)
                ) {
                    Icon(
                        if (showScanner) Icons.Rounded.Close else Icons.Rounded.QrCodeScanner,
                        contentDescription = null
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(
                        stringResource(
                            if (showScanner) R.string.join_room_stop_scan else R.string.join_room_scan_qr
                        )
                    )
                }

                if (showScanner && hasCameraPermission) {
                    QrCameraPreviewBox(
                        onCodeDetected = { raw ->
                            if (onQrScanned(raw)) {
                                showScanner = false
                            }
                        }
                    )
                }

                // Connection status banner
                when (val conn = uiState.clientConnection) {
                    is ClientConnectionState.Connecting -> {
                        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
                                Text(stringResource(R.string.join_room_connecting))
                            }
                        }
                    }
                    is ClientConnectionState.Error -> {
                        ErrorInfoCard(stringResource(R.string.join_room_isolation_hint))
                    }
                    is ClientConnectionState.Rejected -> {
                        ErrorInfoCard(conn.reason)
                    }
                    else -> Unit
                }

                if (uiState.joinError != null) {
                    ErrorInfoCard(stringResource(R.string.join_room_error_invalid_ip))
                }

                // Discovered rooms (NSD/mDNS)
                Text(
                    text = stringResource(R.string.join_room_discovered_title),
                    style = MaterialTheme.typography.titleMedium
                )
                if (uiState.discoveredRooms.isEmpty()) {
                    ElevatedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            if (uiState.isBrowsing) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Rounded.Lan, contentDescription = null, tint = AccentCyan)
                            }
                            Text(
                                text = stringResource(
                                    if (uiState.isBrowsing) R.string.join_room_discovering else R.string.join_room_no_rooms
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    uiState.discoveredRooms.forEach { room ->
                        ElevatedCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onJoinManual(room.hostIp, room.port, room.roomCode) }
                                .testTag("discovered_room_${room.roomCode}"),
                            shape = RoundedCornerShape(18.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column {
                                    Text(room.serviceName, style = MaterialTheme.typography.titleMedium)
                                    LtrMonoText(
                                        text = "${room.hostIp}:${room.port}",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Icon(Icons.Rounded.Lan, contentDescription = null, tint = AccentCyan)
                            }
                        }
                    }
                }

                // Manual fallback entry
                Text(
                    text = stringResource(R.string.join_room_manual_title),
                    style = MaterialTheme.typography.titleMedium
                )
                ElevatedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedTextField(
                                value = ipInput,
                                onValueChange = { ipInput = it },
                                label = { Text(stringResource(R.string.join_room_ip_label)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                modifier = Modifier
                                    .weight(1.7f)
                                    .testTag("manual_ip_input")
                            )
                            OutlinedTextField(
                                value = portInput,
                                onValueChange = { portInput = it.filter(Char::isDigit).take(5) },
                                label = { Text(stringResource(R.string.join_room_port_label)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("manual_port_input")
                            )
                        }
                        OutlinedTextField(
                            value = codeInput,
                            onValueChange = { codeInput = it.uppercase().take(6) },
                            label = { Text(stringResource(R.string.join_room_code_optional)) },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("manual_code_input")
                        )
                        Button(
                            onClick = {
                                val port = portInput.toIntOrNull() ?: DEFAULT_SERVER_PORT
                                onJoinManual(ipInput, port, codeInput)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                                .testTag("manual_connect_button"),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Text(stringResource(R.string.join_room_connect_btn), style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ErrorInfoCard(text: String) {
    ElevatedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
        Row(
            modifier = Modifier.padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = AccentAmber)
            Text(text = text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun QrCameraPreviewBox(onCodeDetected: (String) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
    val qrAnalyzer = remember { OfflineQrAnalyzer(onCodeDetected) }

    DisposableEffect(Unit) {
        onDispose {
            analyzerExecutor.shutdown()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(240.dp)
            .clip(RoundedCornerShape(22.dp))
    ) {
        AndroidView(
            factory = { ctx ->
                val previewView = PreviewView(ctx)
                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                cameraProviderFuture.addListener({
                    runCatching {
                        val cameraProvider = cameraProviderFuture.get()
                        val preview = Preview.Builder().build().also {
                            it.surfaceProvider = previewView.surfaceProvider
                        }
                        val analysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                            .also { it.setAnalyzer(analyzerExecutor, qrAnalyzer) }
                        cameraProvider.unbindAll()
                        cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            analysis
                        )
                    }
                }, ContextCompat.getMainExecutor(ctx))
                previewView
            },
            modifier = Modifier.fillMaxSize()
        )
    }
}
