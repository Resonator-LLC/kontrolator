//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  MainActivity.kt
//
//  Two screens: pick a far end, then point and control. The Control screen opens
//  only on a proven link, and closes when the link it is driving goes away — a
//  transport that is not the active one cannot pull the operator off a working
//  session.

package am.resonator.kontrolator

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import am.resonator.kontrolator.core.ControlLink
import am.resonator.kontrolator.core.LinkState
import am.resonator.kontrolator.ui.ConnectScreen
import am.resonator.kontrolator.ui.ControlScreen
import am.resonator.kontrolator.ui.ModelSheet
import am.resonator.kontrolator.core.pilotator.BackendConfig
import am.resonator.kontrolator.core.pilotator.HostedModel
import am.resonator.kontrolator.ui.KontrolatorTheme

class MainActivity : ComponentActivity() {

    private val container: AppContainer
        get() = (application as KontrolatorApplication).container

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            KontrolatorTheme {
                RootView(container)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Play requires purchases to be handled even when they completed while
        // the app was away (a pending payment that cleared, a crash between
        // buying and crediting). Asks Play first; kontrolator AI only if needed.
        if (container.pilotatorSettings.value.selected is BackendConfig.Hosted) {
            container.wallet.onAppResumed()
        }
    }

    override fun onStop() {
        super.onStop()
        // Backgrounding must not leave a key or button held on the target — the
        // operator cannot see the phone to fix it. (The HID link survives, held
        // by its foreground service; everything it was holding is released.)
        container.onAppBackgrounded()
    }
}

@Composable
private fun RootView(container: AppContainer) {
    val tcpState by container.tcp.state.collectAsState()
    val bleState by container.ble.state.collectAsState()
    val hidState by container.hid.state.collectAsState()

    var controlling by remember { mutableStateOf(false) }
    var activeLink by remember { mutableStateOf<ControlLink?>(null) }

    fun enter(link: ControlLink) {
        container.enterControl(link)
        activeLink = link
        controlling = true
    }

    LaunchedEffect(tcpState.isReady) { if (tcpState.isReady) enter(container.tcp) }
    LaunchedEffect(bleState.isReady) { if (bleState.isReady) enter(container.ble) }
    LaunchedEffect(hidState.isReady) { if (hidState.isReady) enter(container.hid) }

    // Close when the link the screen is driving gives up (idle or failed —
    // `retrying` keeps the screen up; the badge shows "reconnecting…").
    val activeState = when (activeLink) {
        container.tcp -> tcpState
        container.ble -> bleState
        container.hid -> hidState
        else -> null
    }
    LaunchedEffect(activeState) {
        if (controlling && (activeState is LinkState.Idle || activeState is LinkState.Failed)) {
            controlling = false
            container.leaveControl()
            activeLink = null
        }
    }

    val screenKey by container.pilotatorScreen.collectAsState()
    val autoApprove by container.autoApprove.collectAsState()
    val backends by container.pilotatorSettings.collectAsState()
    val hostedModels by container.hostedModels.collectAsState()
    val chosenModel by container.chosenModel.collectAsState()
    val hostedModelsError by container.hostedModelsError.collectAsState()
    val walletSheetRequested by container.walletSheetRequested.collectAsState()
    val input = container.input
    val pilotator = container.pilotator
    val link = activeLink
    if (controlling && input != null && pilotator != null && link != null) {
        LaunchedEffect(backends.selected.id) { container.refreshHostedModels() }
        ControlScreen(
            link = link,
            input = input,
            pilotator = pilotator,
            onCaptureReady = { container.frameCapture = it },
            screenKey = screenKey,
            fetchScenarios = { container.pilotatorScenarios() },
            onChooseScreen = container::chooseScreen,
            wallet = container.wallet,
            walletSheetRequested = walletSheetRequested,
            onWalletSheetShown = { container.walletSheetRequested.value = false },
            autoApprove = autoApprove.takeIf { BuildConfig.DEBUG },
            onToggleAutoApprove = { container.setAutoApprove(!autoApprove) },
            modelLabel = when (val b = backends.selected) {
                is BackendConfig.Https -> b.model
                // kontrolator AI has one model, chosen on the server: no pill
                // unless it ever offers a choice (its `models` list is empty today).
                is BackendConfig.Hosted -> HostedModel.label(hostedModels, chosenModel).takeIf { hostedModels.any { it.available } }
            },
            modelSheet = { close ->
                ModelSheet(
                    settings = backends,
                    models = hostedModels,
                    chosenModel = chosenModel,
                    error = hostedModelsError,
                    onRefresh = container::refreshHostedModels,
                    onChooseModel = container::chooseModel,
                    onSelectBackend = container::selectBackend,
                    onClose = close,
                )
            },
            onDisconnect = {
                controlling = false
                link.disconnect()
                container.leaveControl()
                activeLink = null
            },
        )
    } else {
        ConnectScreen(container)
    }
}
