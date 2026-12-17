//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  ConnectScreen.kt
//
//  One list of every Bluetooth device this phone can drive, each with the icon
//  of its kind (2026-10-02, replacing the Bluetooth (Pi) / This phone tabs):
//    tentacles  — a Pi or Flipper bridge found over Bluetooth LE (Amendment 4)
//    computers  — paired hosts this phone drives itself, registered as a
//                 Bluetooth keyboard and trackpad (Android only)
//  plus Make discoverable for a computer that has never paired, and which
//  model answers the pilotator (the Model screen).
//
//  The Wi-Fi (TCP :8329) path is hidden in every build. TcpLink stays in core
//  for the bench harness and the emulator; nothing on this screen reaches it.
//
//  The probe result is shown in full — including the raw reply bytes — because
//  when this does not work the operator is standing next to a Pi wondering which
//  half is wrong.

package am.resonator.kontrolator.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import am.resonator.kontrolator.AppContainer
import am.resonator.kontrolator.Permissions
import am.resonator.kontrolator.Prefs
import am.resonator.kontrolator.Transport
import am.resonator.kontrolator.pilotator.HostedBackend
import am.resonator.kontrolator.BuildConfig
import am.resonator.kontrolator.core.BridgeInfo
import am.resonator.kontrolator.core.LinkState
import am.resonator.kontrolator.R
import am.resonator.kontrolator.core.DeviceKind
import kotlinx.coroutines.launch

@Composable
fun ConnectScreen(container: AppContainer) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val prefs by container.prefs.snapshot.collectAsState(
        initial = Prefs.Snapshot(Transport.BLE_BRIDGE, "localhost", "8329", null, null, "unknown"),
    )
    val pilotatorSettings by container.pilotatorSettings.collectAsState()
    var showsModels by remember { mutableStateOf(false) }
    var showsWallet by remember { mutableStateOf(false) }
    // The TCP transport is plaintext and dev-only (docs/ble-protocol.md A.1):
    // debug builds keep it for the bench harness and the emulator, release
    // builds never show it — and never honour a remembered choice of it.
    // Hidden in every build since 2026-09-15;
    // the remap below still turns a remembered TCP choice into Bluetooth.
    val allowsTcp = false
    var transport by remember(prefs.transport) {
        mutableStateOf(
            if (prefs.transport == Transport.TCP_BRIDGE && !allowsTcp) Transport.BLE_BRIDGE else prefs.transport,
        )
    }

    val tcpState by container.tcp.state.collectAsState()
    val bleState by container.ble.state.collectAsState()
    val hidState by container.hid.state.collectAsState()

    val state = when (transport) {
        Transport.BLE_BRIDGE -> bleState
        Transport.TCP_BRIDGE -> tcpState
        Transport.PHONE_HID -> hidState
    }
    val lastError by when (transport) {
        Transport.BLE_BRIDGE -> container.ble.lastError
        Transport.TCP_BRIDGE -> container.tcp.lastError
        Transport.PHONE_HID -> container.hid.lastError
    }.collectAsState()

    // Leaving a transport must not leave it holding the target.
    LaunchedEffect(transport) {
        when (transport) {
            Transport.BLE_BRIDGE -> {
                container.tcp.disconnect()
                container.hid.disconnect()
            }

            Transport.TCP_BRIDGE -> {
                container.ble.disconnect()
                container.ble.stopScanning()
                container.hid.disconnect()
            }

            // The scan keeps running: the list shows tentacles beside the
            // computers, whichever link was used last.
            Transport.PHONE_HID -> {
                container.tcp.disconnect()
                // Only a held bridge is let go: disconnect() also ends a scan,
                // which on launch cancelled the list's own tentacle search.
                val ble = container.ble.state.value
                if (ble != LinkState.Idle && ble != LinkState.Scanning) container.ble.disconnect()
            }
        }
    }

    // A Surface sets the content colour too: without it the headline and the
    // Model row's title drew as dark text on the dark background.
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
    Box(Modifier.fillMaxSize()) {
    Column(
        Modifier
            .fillMaxSize()
            // Edge-to-edge: without this the system bars (at the SIDE in
            // landscape) sat on top of the Connect buttons.
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)

        // One list combines tentacles found over Bluetooth LE and the
        // computers it can drive itself as a keyboard. Connecting picks the
        // link; the last one used is remembered for the Status below.
        DevicesPanel(container) { chosen ->
            transport = chosen
            scope.launch { container.prefs.setTransport(chosen) }
        }

        HorizontalDivider()
        StatusSection(state, lastError)

        HorizontalDivider()
        ModelRow(label = container.backendFor(pilotatorSettings.selected).label, onOpen = { showsModels = true })
        if (container.backendFor(pilotatorSettings.selected) is HostedBackend) {
            val walletInfo by container.wallet.info.collectAsState()
            WalletRow(
                label = walletInfo?.let { "${it.balance} left · ${it.codeGrouped}" } ?: "balance and wallet code",
                onOpen = { showsWallet = true },
            )
        }
    }
    if (showsModels) ModelScreen(container = container, onClose = { showsModels = false })
    if (showsWallet) WalletSheet(wallet = container.wallet, onClose = { showsWallet = false })
    }
    }
}

/** Turns left and the way into the wallet sheet. */
@Composable
private fun WalletRow(label: String, onOpen: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Turns · ½ turn per AI action", style = MaterialTheme.typography.titleSmall)
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("›", style = MaterialTheme.typography.titleLarge)
    }
}

/** Which model answers the pilotator, and the way into the Model screen. */
@Composable
private fun ModelRow(label: String, onOpen: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Model", style = MaterialTheme.typography.titleSmall)
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("›", style = MaterialTheme.typography.titleLarge)
    }
}

// MARK: Devices

private data class DeviceRow(
    val id: String,
    val name: String,
    val kind: DeviceKind,
    val detail: String,
    val transport: Transport,
)

/**
 * Every Bluetooth device this phone can drive, in one list: tentacles (a Pi
 * or Flipper bridge advertising the kontrolator service — nearest first) and
 * the paired computers, tablets and phones it can drive directly as a
 * keyboard and trackpad. Each row has the icon of its kind; tentacles carry
 * the kontrolator mark. Below the list, Make discoverable lets a computer
 * that has never paired find this phone.
 */
@Composable
private fun DevicesPanel(container: AppContainer, onChoose: (Transport) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val discovered by container.ble.discovered.collectAsState()
    val bleAvailability by container.ble.availability.collectAsState()
    val hidAvailability by container.hid.availability.collectAsState()
    val bleState by container.ble.state.collectAsState()
    val hidState by container.hid.state.collectAsState()
    /** The row whose Connect was tapped, so that row alone shows the progress. */
    var pending by remember { mutableStateOf<DeviceRow?>(null) }
    LaunchedEffect(bleState, hidState) {
        val state = when (pending?.transport) {
            Transport.BLE_BRIDGE -> bleState
            Transport.PHONE_HID -> hidState
            else -> null
        }
        if (state == LinkState.Idle || state is LinkState.Failed) pending = null
    }

    // Both links' permissions, asked once: the list needs the scan (tentacles)
    // and the bonded list (computers) before it can show anything.
    val wanted = remember { (Permissions.bleBridge + Permissions.phoneHid).distinct().toTypedArray() }
    var granted by remember { mutableStateOf(Permissions.allGranted(context, wanted)) }
    // True while the system dialog is up: "grant the permission" in red under a
    // dialog that is asking for it reads as an error before anyone answered.
    var awaitingAnswer by remember { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        awaitingAnswer = false
        granted = Permissions.allGranted(context, wanted)
        container.bleSession.refreshAvailability()
        container.hidSession.refreshAvailability()
        container.ble.startScanning()
    }
    LaunchedEffect(Unit) {
        if (!granted) {
            awaitingAnswer = true
            permissionLauncher.launch(wanted)
        } else if (!bleState.isReady) {
            container.ble.startScanning()
        }
    }

    val tentacles = discovered.map {
        DeviceRow(it.id, it.name, DeviceKind.TENTACLE, "tentacle · ${it.rssi} dBm", Transport.BLE_BRIDGE)
    }
    // A tentacle that is also paired as a classic device shows once, as a tentacle.
    val tentacleNames = discovered.map { it.name }.toSet()
    val computers = remember(granted, hidAvailability) { container.hid.bondedHosts }
        .filter { it.kind.drivable && it.name !in tentacleNames }
        .map { DeviceRow(it.id, it.name, it.kind, "${it.kind.label} · paired", Transport.PHONE_HID) }
    val rows = tentacles + computers
    /** Registered as a keyboard and waiting for a computer to pair, with no row's Connect behind it. */
    val discoverableWaiting = pending == null && hidState != LinkState.Idle && hidState !is LinkState.Failed && !hidState.isReady

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Make discoverable sits in the header, not under the list: with a few
        // paired devices the list is taller than the screen, and the way to add
        // a new computer must not scroll out of sight.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Devices", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            if (bleState == LinkState.Scanning) {
                CircularProgressIndicator(Modifier.width(16.dp).height(16.dp), strokeWidth = 2.dp)
                TextButton(onClick = { container.ble.stopScanning() }) { Text("Stop") }
            } else if (bleState == LinkState.Idle || bleState is LinkState.Failed) {
                TextButton(onClick = { container.ble.startScanning() }) { Text("Scan") }
            }
            Spacer(Modifier.width(4.dp))
            if (pending == null && discoverableWaiting) {
                TextButton(onClick = { container.hid.disconnect() }) { Text("Stop waiting") }
            } else {
                OutlinedButton(onClick = {
                    onChoose(Transport.PHONE_HID)
                    container.ble.disconnect()
                    container.hid.connect(null) // register and wait for the host
                    container.hid.requestDiscoverable()
                }) { Text("Make discoverable") }
            }
        }

        if (!awaitingAnswer) {
            (bleAvailability.problem ?: hidAvailability.problem)?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }

        if (rows.isEmpty()) {
            Text(
                if (bleState == LinkState.Scanning) "Looking for tentacles and paired computers…"
                else "Nothing yet. Turn on a tentacle, or make this phone discoverable and pair it from a computer.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        val pendingState = when (pending?.transport) {
            Transport.BLE_BRIDGE -> bleState
            Transport.PHONE_HID -> hidState
            else -> null
        }
        rows.forEach { row ->
            val state = if (row.transport == Transport.BLE_BRIDGE) bleState else hidState
            Card(Modifier.fillMaxWidth()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DeviceIcon(row.kind)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        // One line: host names rarely have spaces, and wrapping
                        // broke "theuser-XPS-15-9560" mid-word in portrait.
                        Text(row.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            row.detail,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val isTarget = pending?.id == row.id
                    if (isTarget && state is LinkState.Retrying) {
                        // The ladder keeps redialling a host that is off; the
                        // operator must be able to give up or pick another row.
                        TextButton(onClick = {
                            if (row.transport == Transport.BLE_BRIDGE) container.ble.disconnect()
                            else container.hid.disconnect()
                            pending = null
                        }) { Text("Stop") }
                    }
                    ConnectButton(
                        state = state,
                        isTarget = isTarget,
                        // Other rows lock only while a dial is in flight; a row that
                        // is retrying in the background must not hold them hostage.
                        busyElsewhere = pending != null && !isTarget && pendingState !is LinkState.Retrying,
                    ) {
                        pending = row
                        onChoose(row.transport)
                        when (row.transport) {
                            Transport.BLE_BRIDGE -> {
                                container.hid.disconnect()
                                scope.launch { container.prefs.setBleBridge(row.id) }
                                container.ble.connect(row.id)
                            }
                            else -> {
                                container.ble.disconnect()
                                container.ble.stopScanning()
                                scope.launch { container.prefs.setHidHost(row.id) }
                                container.hid.connect(row.id)
                            }
                        }
                    }
                }
            }
        }

        // Pairing a new computer: this phone becomes visible as a keyboard
        // called "kontrolator", and the computer pairs from its own settings.
        Text(
            if (discoverableWaiting) "Discoverable: on the computer, open Bluetooth settings and pair with “kontrolator” — it appears as a keyboard."
            else "New computer? Tap Make discoverable, then pair from the computer's Bluetooth settings — it will see “kontrolator” as a keyboard.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private val DeviceKind.label: String
    get() = when (this) {
        DeviceKind.TENTACLE -> "tentacle"
        DeviceKind.LAPTOP -> "computer"
        DeviceKind.DESKTOP -> "computer"
        DeviceKind.TABLET -> "tablet"
        DeviceKind.PHONE -> "phone"
        DeviceKind.TV -> "TV"
        DeviceKind.OTHER -> "device"
    }

/** The row's icon: the kontrolator mark for a tentacle, the device's shape otherwise. */
@Composable
private fun DeviceIcon(kind: DeviceKind) {
    val res = when (kind) {
        DeviceKind.TENTACLE -> R.drawable.ic_tentacle
        DeviceKind.LAPTOP -> R.drawable.ic_device_laptop
        DeviceKind.DESKTOP -> R.drawable.ic_device_desktop
        DeviceKind.TABLET -> R.drawable.ic_device_tablet
        DeviceKind.PHONE -> R.drawable.ic_device_phone
        DeviceKind.TV -> R.drawable.ic_device_tv
        DeviceKind.OTHER -> R.drawable.ic_device_bluetooth
    }
    Icon(
        painter = painterResource(res),
        contentDescription = kind.label,
        tint = if (kind == DeviceKind.TENTACLE) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(if (kind == DeviceKind.TENTACLE) 32.dp else 28.dp),
    )
}

// MARK: Connect button

/**
 * A Connect that answers the tap on the spot: a haptic tick, then the button
 * itself becomes the progress — "Connecting…" with a spinner, "Retrying…",
 * "Connected" — so the operator never wonders whether the press landed.
 * Rows other than the tapped one disable while a connection is in flight.
 */
@Composable
private fun ConnectButton(
    state: LinkState,
    isTarget: Boolean,
    busyElsewhere: Boolean,
    enabled: Boolean = true,
    onConnect: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val label = when {
        !isTarget -> "Connect"
        state == LinkState.Connecting || state == LinkState.Probing -> "Connecting…"
        state == LinkState.Scanning -> "Waiting…"
        state is LinkState.Retrying -> "Retrying…"
        state.isReady -> "Connected"
        else -> "Connect"
    }
    val inFlight = isTarget && label != "Connect" && label != "Connected"
    Button(
        enabled = enabled && !busyElsewhere && !inFlight && !(isTarget && state.isReady),
        onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            onConnect()
        },
    ) {
        if (inFlight) {
            CircularProgressIndicator(
                Modifier.width(16.dp).height(16.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(label)
    }
}

// MARK: Status

@Composable
private fun StatusSection(state: LinkState, lastError: String?) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Status", style = MaterialTheme.typography.titleSmall)
        Text(
            when (state) {
                LinkState.Idle -> "Not connected"
                LinkState.Scanning -> "Scanning / waiting…"
                LinkState.Connecting -> "Connecting…"
                LinkState.Probing -> "Probing (GET_INFO)…"
                is LinkState.Ready -> "Ready"
                is LinkState.Retrying -> "Retrying (attempt ${state.attempt}) — ${state.reason}"
                is LinkState.Failed -> "Failed"
            },
            color = when (state) {
                is LinkState.Ready -> MaterialTheme.colorScheme.primary
                is LinkState.Retrying, is LinkState.Failed -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )

        state.info?.let { info: BridgeInfo ->
            Text("Bridge: ${info.implementation.label}")
            Text(if (info.targetConnected) "Target: connected" else "Target: not connected")
            if (info.raw.isNotEmpty()) {
                Text(
                    "GET_INFO: ${info.hexReply}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!info.targetConnected) {
                Text(
                    "The bridge is up but no target has enumerated it. Input will go nowhere until the USB cable is in a target.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        if (lastError != null && !state.isReady) {
            Text(lastError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}
