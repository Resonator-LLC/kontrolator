//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  ControlScreen.kt
//
//  Point the phone at the target's monitor; the whole screen is both the video
//  feed and the trackpad. Chrome is kept to the edges — the middle of the screen
//  is the thing the operator is actually looking at.

package am.resonator.kontrolator.ui

import am.resonator.kontrolator.core.pilotator.Turns
import android.app.Activity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.windowInsetsPadding
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import am.resonator.kontrolator.Permissions
import am.resonator.kontrolator.billing.WalletStore
import am.resonator.kontrolator.pilotator.PilotatorController
import am.resonator.kontrolator.core.pilotator.Scenario
import am.resonator.kontrolator.pilotator.FrameCapture
import am.resonator.kontrolator.core.CH9329
import am.resonator.kontrolator.core.ControlLink
import am.resonator.kontrolator.core.InputCoordinator
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun ControlScreen(
    link: ControlLink,
    input: InputCoordinator,
    pilotator: PilotatorController,
    onCaptureReady: (FrameCapture?) -> Unit,
    onDisconnect: () -> Unit,
    /** Which prompt the pilotator is using — the skill key for this screen. */
    screenKey: String = Scenario.UNKNOWN,
    fetchScenarios: suspend () -> Result<List<Scenario>> = { Result.success(emptyList()) },
    onChooseScreen: (String) -> Unit = {},
    /** The wallet, when the selected model has one; null hides the balance and the sheet. */
    wallet: WalletStore? = null,
    /** True when a turn was refused for an empty wallet: the sheet opens and [onWalletSheetShown] clears it. */
    walletSheetRequested: Boolean = false,
    onWalletSheetShown: () -> Unit = {},
    /** Auto-approve on/off, or null where it is not offered (release builds). */
    autoApprove: Boolean? = null,
    onToggleAutoApprove: () -> Unit = {},
    /** What the model pill says ("Claude Sonnet 5", "auto"); null hides it. */
    modelLabel: String? = null,
    /** The model picker, drawn over the screen while open. */
    modelSheet: @Composable (onClose: () -> Unit) -> Unit = {},
) {
    val context = LocalContext.current
    var showsModel by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val walletInfo by (wallet?.info ?: remember { kotlinx.coroutines.flow.MutableStateFlow(null) }).collectAsState()
    var showsWallet by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(walletSheetRequested) {
        if (walletSheetRequested) {
            showsWallet = true
            onWalletSheetShown()
        }
    }
    // The balance badge should be right from the first turn, not after it.
    LaunchedEffect(wallet) { if (wallet != null && wallet.available && wallet.info.value == null) wallet.refresh() }

    // The status bar is hidden while controlling (a swipe from the top shows
    // it for a moment): in landscape it doubled the height of the top bar,
    // and every pixel here is either the target's screen or the touchpad.
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.context as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.statusBars())
        onDispose { controller?.show(WindowInsetsCompat.Type.statusBars()) }
    }

    val linkState by link.state.collectAsState()
    val bridgeStatus by link.bridgeStatus.collectAsState()
    val framesSent by link.framesSent.collectAsState()
    val latched by input.latchedModifiers.collectAsState()
    val pilotatorState by pilotator.state.collectAsState()
    val handsFree by pilotator.handsFree.collectAsState()
    val snapshot by pilotator.snapshot.collectAsState()
    val transcript by pilotator.transcript.collectAsState()
    val taskStep by pilotator.taskStep.collectAsState()

    // The mic is asked for on first use, and the action that needed it runs
    // as soon as it is granted.
    var afterMic by remember { mutableStateOf<(() -> Unit)?>(null) }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) afterMic?.invoke()
        afterMic = null
    }
    fun withMic(action: () -> Unit) {
        if (Permissions.allGranted(context, Permissions.microphone)) {
            action()
        } else {
            afterMic = action
            micLauncher.launch(Permissions.microphone.single())
        }
    }

    var activeCamera by remember { mutableStateOf<FrameCapture?>(null) }
    var cameraGranted by remember {
        mutableStateOf(Permissions.allGranted(context, Permissions.camera))
    }
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { cameraGranted = it }
    LaunchedEffect(Unit) {
        if (!cameraGranted) cameraLauncher.launch(Permissions.camera.single())
    }

    var isKeyboardUp by remember { mutableStateOf(false) }
    // CHAT: the camera and the pilotator. KVM: the camera off, the whole glass a
    // touchpad, the key row and soft keyboard — driving the target by hand.
    // Two modes rather than a trackpad laid over the conversation, because a
    // trackpad that shares the screen with the pilotator swallows the touches
    // meant for it, and an agent must not press keys while a person does.
    var mode by rememberSaveable { mutableStateOf(ControlMode.CHAT) }
    val kvm = mode == ControlMode.KVM
    var showsPrompts by remember { mutableStateOf(false) }
    var showsPerspective by remember { mutableStateOf(false) }
    // Diagnostics stay off the operator's glass: long-press the link badge to
    // reveal the frame counter when something needs explaining.
    var showsDiagnostics by remember { mutableStateOf(false) }
    var lastFeedback by remember { mutableStateOf<String?>(null) }
    var feedbackJob by remember { mutableStateOf<Job?>(null) }

    // Momentary confirmation that a tap did something — without it, a click that
    // reaches a target with nothing plugged in looks identical to a dead app.
    fun flash(message: String) {
        lastFeedback = message
        feedbackJob?.cancel()
        feedbackJob = scope.launch {
            delay(1_200)
            lastFeedback = null
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (kvm) {
            // Not composed at all, so CameraPreview's onDispose unbinds the
            // camera: in KVM mode nothing is watching and nothing is captured.
            TouchpadHint(Modifier.fillMaxSize())
        } else if (cameraGranted) {
            CameraPreview(Modifier.fillMaxSize()) { camera ->
                activeCamera = camera
                onCaptureReady(camera)
            }
            // A frozen frame IS the background while held — the preview keeps
            // running underneath so going live again is instant.
            snapshot?.let { FrozenBackground(it, Modifier.fillMaxSize()) }
        } else {
            Column(
                Modifier.align(Alignment.Center).padding(40.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Camera access is off", style = MaterialTheme.typography.titleMedium, color = Color.White)
                Text(
                    "Kontrolator shows the target's screen through the camera. Input still works without it.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.7f),
                )
            }
        }

        if (kvm) TrackpadOverlay(
            onMove = { dx, dy -> input.moveCursor(dx.toDouble(), dy.toDouble()) },
            onScroll = { dy -> input.scroll(dy.toDouble()) },
            onLeftClick = {
                input.click(CH9329.MouseButtons.LEFT)
                flash("click")
            },
            onRightClick = {
                input.click(CH9329.MouseButtons.RIGHT)
                flash("right click")
            },
            onGestureEnded = { input.endGesture() },
            modifier = Modifier.fillMaxSize(),
        )

        // The capture field types straight into the TARGET, so it exists only
        // in KVM mode. Composed unconditionally it was the only
        // focusable editor left whenever the pilotator's own field was disabled,
        // and on 2026-09-15 a reply meant for the pilotator was typed into a
        // Steam Deck as keystrokes instead — walking a game's level cursor and
        // entering a level. In chat mode nothing on this screen can type into
        // the target.
        if (kvm) KeyCaptureField(
            isFocused = isKeyboardUp,
            onFocusLost = { isKeyboardUp = false },
            onCharacter = { character ->
                if (!input.type(character)) flash("no key for “$character”")
            },
            onBackspace = { input.tap(CH9329.Key.BACKSPACE) },
            onReturn = { input.tap(CH9329.Key.ENTER) },
        )

        // The conversation panel opens itself whenever the pilotator has something
        // going on (or hands-free is on) and stays until collapsed — it owns the
        // whole area between the bars, over the camera, and swallows the
        // trackpad's touches while it is up.
        var panelOpen by remember { mutableStateOf(false) }
        // Opens only for states with something to READ. Capturing a freeze
        // and listening (held ear, or conversation mode waiting for a voice)
        // leave it closed: they are exactly the moments the person is looking
        // at the background, and an empty panel opened over a frame just
        // frozen hid the very picture they froze.
        LaunchedEffect(pilotatorState, kvm) {
            if (!kvm && pilotatorState.hasSomethingToRead()) panelOpen = true
        }

        Column(
            Modifier
                .fillMaxSize()
                // In landscape the system bars sit at the sides; keep the bars'
                // buttons out from under them.
                .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Horizontal))
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
        ) {
            // System Back is the close button: back to Connect with every key
            // released, the same as ✕. The sheets' own handlers come later in
            // the tree and take Back first while one of them is open.
            BackHandler(enabled = !showsPrompts && !showsWallet && !showsModel && !showsPerspective) {
                input.releaseEverything()
                onDisconnect()
            }
            TopBar(
                ready = linkState.isReady,
                label = linkState.info?.implementation?.label ?: "linked",
                framesSent = framesSent,
                showsDiagnostics = showsDiagnostics,
                onToggleDiagnostics = { showsDiagnostics = !showsDiagnostics },
                noTarget = linkState.info?.targetConnected == false ||
                    bridgeStatus?.targetLinkUp == false,
                capsLock = bridgeStatus?.capsLock == true,
                onDisconnect = {
                    input.releaseEverything()
                    onDisconnect()
                },
                onReleaseAll = {
                    // The escape hatch for a stuck key or button on the target.
                    input.releaseEverything()
                    flash("released all")
                },
                onToggleKeyboard = { isKeyboardUp = !isKeyboardUp },
                screenKey = screenKey,
                onOpenPrompts = { showsPrompts = true },
                autoApprove = autoApprove,
                onToggleAutoApprove = onToggleAutoApprove,
                modelLabel = modelLabel,
                onOpenModel = { showsModel = true },
                balance = if (wallet != null && wallet.available) walletInfo?.balance else null,
                onOpenWallet = { showsWallet = true },
                mode = mode,
                onChooseMode = { next ->
                    if (next != mode) {
                        if (next == ControlMode.KVM) {
                            // A person is about to drive by hand: no agent may
                            // be pressing keys, listening, or holding a photo.
                            pilotator.cancel()
                            pilotator.setHandsFree(false)
                            pilotator.clearSnapshot()
                            panelOpen = false
                        } else {
                            // Leaving KVM must not leave a key or button held on
                            // the target, and the soft keyboard has nothing to feed.
                            input.releaseEverything()
                            isKeyboardUp = false
                        }
                        mode = next
                    }
                },
            )

            // Everything between the bars: the conversation when it is open,
            // otherwise the live view with the frozen-frame badge and the
            // momentary click feedback.
            Box(Modifier.fillMaxWidth().weight(1f)) {
                if (kvm) {
                    // The pad is the TrackpadOverlay behind this column; nothing
                    // here may take a touch.
                } else if (panelOpen) {
                    ConversationPanel(
                        turns = transcript,
                        state = pilotatorState,
                        onRun = { pilotator.runPreview() },
                        onCancel = { pilotator.cancel() },
                        onDismissError = { pilotator.dismissError() },
                        onClear = {
                            pilotator.clearTranscript()
                            if (pilotatorState is PilotatorController.State.Idle && !handsFree) panelOpen = false
                        },
                        onCollapse = { panelOpen = false },
                    )
                } else {
                    if (transcript.isNotEmpty() || taskStep != null) {
                        // Collapsed: a one-line handle to reopen the thread.
                        Text(
                            "▴ pilotator",
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(12.dp)
                                .clip(RoundedCornerShape(50))
                                .background(Color.Black.copy(alpha = 0.55f))
                                .clickable { panelOpen = true }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                    activeCamera?.let { camera ->
                        PerspectiveButton(camera, Modifier.align(Alignment.TopEnd).padding(8.dp),
                            enabled = pilotatorState is PilotatorController.State.Idle && !handsFree,
                            onOpen = { showsPerspective = true })
                    }
                    lastFeedback?.let {
                        Text(
                            it,
                            color = Color.White,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(8.dp)
                                .clip(RoundedCornerShape(50))
                                .background(Color.Black.copy(alpha = 0.6f))
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
            }

            if (!kvm) PilotatorBar(
                state = pilotatorState,
                handsFree = handsFree,
                hasSnapshot = snapshot != null,
                onAsk = { pilotator.snap(it) },
                onSnapshot = {
                    if (snapshot != null) pilotator.clearSnapshot() else pilotator.captureSnapshot()
                },
                onToggleHandsFree = {
                    if (handsFree) pilotator.setHandsFree(false) else withMic { pilotator.setHandsFree(true) }
                },
                // If the mic has not been granted yet, a hold only asks for it;
                // the person holds again once it is.
                onHoldStart = {
                    if (Permissions.allGranted(context, Permissions.microphone)) pilotator.holdToTalkStart()
                    else withMic { }
                },
                onHoldEnd = { pilotator.holdToTalkEnd() },
                onCancel = { pilotator.cancel() },
                // Above the system's 3-button bar and the keyboard: without this
                // the prompt field drew under both (Xiaomi, Android 16, 2026-12-05).
                modifier = Modifier.fillMaxWidth().navigationBarsPadding().imePadding(),
            )

            if (kvm) {
                KeyBar(
                    latchedModifiers = latched,
                    onToggleModifier = { input.toggleModifier(it) },
                    onTapKey = { input.tap(it) },
                    modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
                )
            }
        }
        if (showsPrompts) {
            PromptsSheet(
                current = screenKey,
                fetch = fetchScenarios,
                onChoose = { key ->
                    onChooseScreen(key)
                    showsPrompts = false
                },
                onClose = { showsPrompts = false },
            )
        }
        if (showsWallet && wallet != null) {
            WalletSheet(wallet = wallet, onClose = { showsWallet = false })
        }
        if (showsModel) {
            modelSheet { showsModel = false }
        }
        if (showsPerspective) {
            val camera = activeCamera
            if (camera == null) showsPerspective = false
            else PerspectiveOverlay(
                camera,
                onClose = { showsPerspective = false },
                onChanged = { pilotator.clearSnapshot() },
            )
        }
    }
}

@Composable
private fun TopBar(
    ready: Boolean,
    label: String,
    framesSent: Int,
    showsDiagnostics: Boolean,
    onToggleDiagnostics: () -> Unit,
    noTarget: Boolean,
    capsLock: Boolean,
    onDisconnect: () -> Unit,
    onReleaseAll: () -> Unit,
    onToggleKeyboard: () -> Unit,
    screenKey: String,
    onOpenPrompts: () -> Unit,
    autoApprove: Boolean? = null,
    onToggleAutoApprove: () -> Unit = {},
    modelLabel: String? = null,
    onOpenModel: () -> Unit = {},
    mode: ControlMode,
    onChooseMode: (ControlMode) -> Unit,
    /** Turns left, or null when no wallet applies. */
    balance: Turns? = null,
    onOpenWallet: () -> Unit = {},
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.35f))
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // The pills take what is left after the mode switch and scroll sideways
        // when a portrait screen is too narrow for all of them; before, the
        // switch drew on top of the turns badge and neither could be tapped.
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
        BarButton("✕", onDisconnect)

        // Frame count separates "the app never sent it" from "it sent and
        // something downstream dropped it". Long-press-ish: a plain tap here,
        // since the badge sits in the bar and never reaches the trackpad.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.clickable(onClick = onToggleDiagnostics),
        ) {
            Box(
                Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (ready) Color(0xFF34C759) else Color(0xFFFF9F0A)),
            )
            Spacer(Modifier.size(6.dp))
            Text(
                when {
                    !ready -> "reconnecting…"
                    showsDiagnostics -> "$label · $framesSent frames"
                    else -> label
                },
                color = Color.White.copy(alpha = 0.85f),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
            )
        }

        // What kontrolator believes it is looking at, always visible, because it
        // decides the prompt. "unknown" is shown as a question, not hidden:
        // an unnamed screen is the one most worth naming.
        Text(
            if (screenKey == Scenario.UNKNOWN) "screen? ▾" else "$screenKey ▾",
            color = Color.White,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(Color.White.copy(alpha = if (screenKey == Scenario.UNKNOWN) 0.08f else 0.18f))
                .clickable(onClick = onOpenPrompts)
                .padding(horizontal = 10.dp, vertical = 2.dp),
        )

        // Auto-approve, where offered. Loud when on: plans then run with no
        // Run and no yes, so it must never be on without anyone noticing.
        if (autoApprove != null) {
            Text(
                if (autoApprove) "auto ✓" else "auto",
                color = if (autoApprove) Color.Black else Color.White.copy(alpha = 0.7f),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (autoApprove) Color(0xFFFFD60A).copy(alpha = 0.9f) else Color.White.copy(alpha = 0.08f))
                    .clickable(onClick = onToggleAutoApprove)
                    .padding(horizontal = 10.dp, vertical = 2.dp),
            )
        }

        // Which model plans the next step, beside the turns it spends. Tapping
        // it is how to switch, without leaving the control screen.
        if (modelLabel != null) {
            Text(
                "⚙ $modelLabel ▾",
                color = Color.White,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Color.White.copy(alpha = 0.18f))
                    .clickable(onClick = onOpenModel)
                    .padding(horizontal = 10.dp, vertical = 2.dp),
            )
        }

        }

        // Turns left, pinned outside the strip: it must be in view without a
        // swipe, and at zero it is the only thing the operator needs to see.
        // Tappable: it is the way to the wallet.
        if (balance != null) {
            // Warns while there is still time to top up, not only at zero.
            val level = am.resonator.kontrolator.core.pilotator.WalletFlow.level(balance)
            val warn = level != am.resonator.kontrolator.core.pilotator.WalletFlow.Level.OK
            Text(
                if (level == am.resonator.kontrolator.core.pilotator.WalletFlow.Level.EMPTY) "◎ $balance · add turns" else "◎ $balance",
                color = if (warn) Color.Black else Color.White,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (warn) Color(0xFFFFD60A).copy(alpha = 0.9f) else Color.White.copy(alpha = 0.18f))
                    .clickable(onClick = onOpenWallet)
                    .padding(horizontal = 10.dp, vertical = 2.dp),
            )
        }

        // Glanceable, not chatty: only the two things that change what the
        // operator does next.
        if (noTarget) Badge("no target", Color(0xFFFF9F0A))
        if (capsLock) Badge("CAPS", Color.White)

        // The mode switch, always visible. KVM brings the pad and the keys
        // together, because a keyboard with no pointer (or the reverse) is not
        // a mode anyone asked for.
        ModeSwitch(mode, onChooseMode)
        if (mode == ControlMode.KVM) {
            BarButton("⃠", onReleaseAll)
            BarButton("abc", onToggleKeyboard)
        }
    }
}

@Composable
private fun Badge(text: String, tint: Color) {
    Text(
        text,
        color = Color.Black,
        style = MaterialTheme.typography.labelSmall,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(tint.copy(alpha = 0.9f))
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

@Composable
private fun BarButton(glyph: String, onClick: () -> Unit) {
    Text(
        glyph,
        color = Color.White,
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/** What the control screen is for right now. */
enum class ControlMode { CHAT, KVM }

@Composable
private fun ModeSwitch(mode: ControlMode, onChoose: (ControlMode) -> Unit) {
    Row(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(Color.White.copy(alpha = 0.12f)),
    ) {
        for ((value, label) in listOf(ControlMode.CHAT to "chat", ControlMode.KVM to "kvm")) {
            val selected = value == mode
            Text(
                label,
                color = if (selected) Color.Black else Color.White,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
                    .clickable { onChoose(value) }
                    .padding(horizontal = 12.dp, vertical = 3.dp),
            )
        }
    }
}

/** Keep all four display corners visible and hide the live camera in the letterbox. */
@Composable
private fun FrozenBackground(frame: am.resonator.kontrolator.pilotator.Frame, modifier: Modifier = Modifier) {
    val bitmap = remember(frame) {
        BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size)?.asImageBitmap()
    } ?: return
    Image(
        bitmap = bitmap,
        contentDescription = "Frozen frame the pilotator will look at",
        contentScale = ContentScale.Fit,
        modifier = modifier.background(Color.Black),
    )
}

/** KVM mode's glass: a dark pad that says what it is, so it never reads as a dead app. */
@Composable
private fun TouchpadHint(modifier: Modifier = Modifier) {
    Box(modifier.background(Color(0xFF0E0F12)), contentAlignment = Alignment.Center) {
        Text(
            "touchpad\ndrag to move · tap to click\ntwo fingers: tap to right-click, drag to scroll",
            color = Color.White.copy(alpha = 0.28f),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
    }
}

private fun PilotatorController.State.hasSomethingToRead(): Boolean = when (this) {
    PilotatorController.State.Idle,
    PilotatorController.State.Capturing,
    PilotatorController.State.Admitting,
    is PilotatorController.State.Listening -> false
    else -> true
}
