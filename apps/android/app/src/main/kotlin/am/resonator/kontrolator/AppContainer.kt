//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  AppContainer.kt
//
//  Manual DI — one instance of each link for the whole process. The links must
//  outlive the activity: the HID registration and its foreground service keep
//  serving a host while the activity is stopped, and a rotation must not tear a
//  session down. The device secret (the phone's wallet identity) is also
//  process-wide; the pilotator controller lives only while the Control screen does.

package am.resonator.kontrolator

import android.app.Application
import am.resonator.kontrolator.billing.PlayBilling
import am.resonator.kontrolator.billing.WalletStore
import am.resonator.kontrolator.ble.GattBleSession
import am.resonator.kontrolator.pilotator.PilotatorBackend
import am.resonator.kontrolator.pilotator.PilotatorController
import am.resonator.kontrolator.pilotator.DeviceSecret
import am.resonator.kontrolator.pilotator.HostedBackend
import am.resonator.kontrolator.pilotator.HostedClient
import am.resonator.kontrolator.pilotator.HttpsBackend
import am.resonator.kontrolator.pilotator.KeyVault
import am.resonator.kontrolator.pilotator.LocalBundle
import am.resonator.kontrolator.pilotator.FrameCapture
import am.resonator.kontrolator.pilotator.Speaker
import am.resonator.kontrolator.pilotator.SpeechListener
import am.resonator.kontrolator.core.BleLink
import am.resonator.kontrolator.core.ControlLink
import am.resonator.kontrolator.core.HidLink
import am.resonator.kontrolator.core.InputCoordinator
import am.resonator.kontrolator.core.TcpLink
import am.resonator.kontrolator.core.pilotator.ActionRunner
import am.resonator.kontrolator.core.pilotator.BackendConfig
import am.resonator.kontrolator.core.pilotator.HostedModel
import am.resonator.kontrolator.hid.AndroidHidSession
import am.resonator.kontrolator.core.pilotator.Scenario
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class KontrolatorApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

class AppContainer(private val application: Application) {

    /** Single-threaded home of every link state machine (the threading contract). */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val prefs = Prefs(application)

    init {
        // Settings written before the 2026-09-21 rename live under copilot.*
        // keys; carry them over once so an update keeps the model list and
        // the stored API keys.
        scope.launch { prefs.migrateRenamedKeys() }
    }

    val tcp = TcpLink(scope)

    val bleSession = GattBleSession(application)
    val ble = BleLink(bleSession, scope)

    val hidSession = AndroidHidSession(application)
    val hid = HidLink(hidSession, scope)

    // The pilotator side. The device secret is this phone's identity to
    // kontrolator AI and so its wallet; it is read from the Keystore on first use.
    val deviceSecret = DeviceSecret(prefs)
    val hostedClient = HostedClient(BuildConfig.AI_GATEWAY_URL, deviceSecret::get)
    private val speaker: Speaker by lazy { Speaker(application) }
    private val listener: SpeechListener by lazy { SpeechListener(application) }

    // The wallet: half a turn per hosted request, bought as Play consumables or on the
    // web with the wallet code. Lazy — nothing on the Connect screen needs
    // Play until the sheet opens.
    val billing: PlayBilling by lazy { PlayBilling(application) }
    val wallet: WalletStore by lazy { WalletStore(::pilotatorBackend, hostedClient, billing, scope) }

    /** Set when a turn was refused for an empty wallet; the Control screen opens the sheet and clears it. */
    val walletSheetRequested = MutableStateFlow(false)

    // MARK: Which model answers

    /**
     * The model list and which one is selected (the Model screen). Starts as
     * kontrolator AI so the pilotator works before the stored list loads.
     */
    private val pilotatorSettingsFlow = MutableStateFlow(BackendConfig.Settings.parse(null))
    val pilotatorSettings: StateFlow<BackendConfig.Settings> = pilotatorSettingsFlow

    /** Decrypted API keys by backend id, in memory only. */
    private val apiKeys = MutableStateFlow<Map<String, String>>(emptyMap())

    /** The exported planner and screen prompts; every backend plans with them on the phone. */
    private val localBundle: LocalBundle by lazy { LocalBundle(application) }

    fun backendFor(config: BackendConfig): PilotatorBackend = when (config) {
        is BackendConfig.Hosted -> HostedBackend(config, BuildConfig.AI_GATEWAY_URL, deviceSecret::get, hostedClient, localBundle)
        is BackendConfig.Https -> HttpsBackend(config, apiKeys.value[config.id].orEmpty(), localBundle)
    }

    /** The selected backend, resolved per use so a change applies to the next request. */
    fun pilotatorBackend(): PilotatorBackend = backendFor(pilotatorSettings.value.selected)

    fun hasApiKey(id: String): Boolean = apiKeys.value[id].orEmpty().isNotBlank()

    fun maskedApiKey(id: String): String = BackendConfig.maskKey(apiKeys.value[id].orEmpty())

    /** Saves an entry; [apiKey] null keeps the stored key, blank removes it. */
    fun saveBackend(config: BackendConfig, apiKey: String?) {
        pilotatorSettingsFlow.value = pilotatorSettingsFlow.value.upsert(config)
        if (apiKey != null) {
            val clean = apiKey.trim()
            apiKeys.value = if (clean.isEmpty()) apiKeys.value - config.id else apiKeys.value + (config.id to clean)
            scope.launch { prefs.setEncryptedApiKey(config.id, clean.takeIf { it.isNotEmpty() }?.let(KeyVault::encrypt)) }
        }
        persistBackends()
    }

    /**
     * The hosted models the selected backend offers (its `models` verb), and
     * the one chosen in the top bar. Blank = the service picks. The choice is
     * only sent to a backend that offers models; an HTTPS model is its own.
     */
    private val hostedModelsFlow = MutableStateFlow<List<HostedModel>>(emptyList())
    val hostedModels: StateFlow<List<HostedModel>> = hostedModelsFlow
    private val chosenModelFlow = MutableStateFlow("")
    val chosenModel: StateFlow<String> = chosenModelFlow
    val hostedModelsError = MutableStateFlow<String?>(null)

    fun refreshHostedModels() {
        scope.launch {
            pilotatorBackend().models()
                .onSuccess { hostedModelsFlow.value = it; hostedModelsError.value = null }
                .onFailure { hostedModelsError.value = it.message ?: "The pilotator did not answer." }
        }
    }

    fun chooseModel(id: String) {
        chosenModelFlow.value = id.trim()
        scope.launch { prefs.setPilotatorModel(id.trim()) }
    }

    fun selectBackend(id: String) {
        pilotatorSettingsFlow.value = pilotatorSettingsFlow.value.copy(selectedId = id).let {
            if (it.backends.any { b -> b.id == id }) it else pilotatorSettingsFlow.value
        }
        persistBackends()
    }

    fun removeBackend(id: String) {
        pilotatorSettingsFlow.value = pilotatorSettingsFlow.value.remove(id)
        apiKeys.value = apiKeys.value - id
        scope.launch { prefs.setEncryptedApiKey(id, null) }
        persistBackends()
    }

    private fun persistBackends() {
        val json = pilotatorSettingsFlow.value.toJson()
        scope.launch { prefs.setPilotatorBackends(json) }
    }

    /**
     * What Kontrolator is looking at: the key of the skill the pilotator plans
     * with, sent as target.os_hint on every request. Held here rather than
     * synced from a screen, so it survives whichever screen is up — a value
     * that silently reset to "unknown" would quietly swap the prompt.
     */
    private val pilotatorScreenFlow = MutableStateFlow(Scenario.UNKNOWN)
    val pilotatorScreen: StateFlow<String> = pilotatorScreenFlow

    /** The pilotator's prompts, one per screen (the exported bundle, whichever backend is selected). */
    suspend fun pilotatorScenarios(): Result<List<Scenario>> = pilotatorBackend().scenarios()

    /**
     * Auto-approve: every plan runs as the pilotator returns it — no Run on the
     * first snap step, no yes for a high-risk one. For unattended testing on a
     * rig, so debug builds only; a release build always reads false here.
     */
    private val autoApproveFlow = MutableStateFlow(false)
    val autoApprove: StateFlow<Boolean> = autoApproveFlow

    fun setAutoApprove(on: Boolean) {
        if (!BuildConfig.DEBUG) return
        autoApproveFlow.value = on
        scope.launch { prefs.setPilotatorAutoApprove(on) }
    }

    fun chooseScreen(key: String) {
        val clean = key.trim().ifBlank { Scenario.UNKNOWN }
        pilotatorScreenFlow.value = clean
        scope.launch { prefs.setPilotatorScreen(clean) }
    }

    init {
        scope.launch {
            // A list written by 0.4.x names the embedded node; parse reads it as kontrolator AI.
            pilotatorSettingsFlow.value = BackendConfig.Settings.parse(prefs.pilotatorBackends.first())
            apiKeys.value = prefs.encryptedApiKeys.first()
                .mapNotNull { (id, sealed) -> KeyVault.decrypt(sealed)?.let { id to it } }
                .toMap()
        }
        if (BuildConfig.DEBUG) scope.launch { autoApproveFlow.value = prefs.pilotatorAutoApprove.first() }
        scope.launch { if (chosenModelFlow.value.isEmpty()) chosenModelFlow.value = prefs.pilotatorModel.first() }
        scope.launch {
            val saved = prefs.snapshot.first().pilotatorScreen
            // Only if nobody chose meanwhile: a pick made before this load
            // returned is newer than what the load read.
            if (pilotatorScreenFlow.value == Scenario.UNKNOWN) pilotatorScreenFlow.value = saved
        }
    }

    /** The still-capture handle the Control screen's camera publishes. */
    @Volatile
    var frameCapture: FrameCapture? = null

    /** The coordinator driving the Control screen, while one is up. */
    var input: InputCoordinator? = null
        private set

    /** The pilotator bound to that coordinator, while one is up. */
    var pilotator: PilotatorController? = null
        private set

    /** Which link the Control screen is driving. */
    var activeLink: ControlLink? = null
        private set

    fun enterControl(link: ControlLink): InputCoordinator {
        activeLink = link
        val coordinator = InputCoordinator(link, scope).also { input = it }
        pilotator = PilotatorController(
            backend = ::pilotatorBackend,
            appVersion = BuildConfig.VERSION_NAME,
            logger = { warning, tag, message ->
                if (warning) android.util.Log.w(tag, message) else android.util.Log.i(tag, message)
            },
            frames = { frameCapture },
            runner = ActionRunner(coordinator, scope),
            speaker = speaker,
            listener = listener,
            scope = scope,
            bridgeNote = coordinator::note,
            // Read fresh per request: a bridge can degrade mid-session, and a
            // capability snapshot taken at connect time would go stale
            // silently — which is the shape of the bug this exists to stop.
            capabilities = { link.capabilities },
            screen = { pilotatorScreen.value },
            autoApprove = { autoApprove.value },
            // Only a model the pilotator still offers is asked for: a choice saved
            // before the list shrank must not keep a hidden picker in force.
            model = {
                val chosen = chosenModel.value
                if (pilotatorSettings.value.selected is BackendConfig.Hosted && hostedModels.value.any { it.id == chosen && it.available }) chosen else ""
            },
            onBalance = { balance -> wallet.onBalance(balance) },
            onNoCredits = {
                wallet.markOutOfTurns()
                walletSheetRequested.value = true
            },
        )
        return coordinator
    }

    fun leaveControl() {
        pilotator?.shutdown()
        pilotator = null
        input?.releaseEverything()
        input = null
        activeLink = null
    }

    /**
     * The app going to the background must not leave a key or button held on the
     * target — the operator cannot see the phone to fix it. Gateway links are
     * cheap to re-prove, so they disconnect outright (the iOS rule). The HID link
     * stays: it is somebody's keyboard, held alive by the foreground service, and
     * release-all above already lifted everything it was holding. The pilotator
     * stops listening and running: a plan must never execute unwatched.
     */
    fun onAppBackgrounded() {
        pilotator?.shutdown()
        input?.releaseEverything()
        if (tcp.state.value.isReady || activeLink === tcp) tcp.disconnect()
        if (ble.state.value.isReady || activeLink === ble) ble.disconnect()
    }
}
