//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  Prefs.kt
//
//  Remembered connection choices — mode, TCP endpoint, last bridge, last host —
//  so reconnecting after a restart is one tap.

package am.resonator.kontrolator

import am.resonator.kontrolator.core.pilotator.Scenario
import android.content.Context
import am.resonator.kontrolator.core.TcpLink
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "kontrolator")

enum class Transport {
    /** BLE to the Pi — the product path for the bridge (Amendment 4). */
    BLE_BRIDGE,

    /** TCP :8329 to the Pi — the development path. */
    TCP_BRIDGE,

    /** No bridge: this phone is the Bluetooth HID device. */
    PHONE_HID,
}

class Prefs(private val context: Context) {

    private object Keys {
        val transport = stringPreferencesKey("transport")
        val host = stringPreferencesKey("bridge.host")
        val port = stringPreferencesKey("bridge.port")
        val bleBridge = stringPreferencesKey("ble.bridge")
        val hidHost = stringPreferencesKey("hid.host")
        val pilotatorScreen = stringPreferencesKey("pilotator.screen")
        /** Debug builds: plans run without the operator's Run or yes (unattended testing). */
        val pilotatorAutoApprove = booleanPreferencesKey("pilotator.autoApprove")
        /** The hosted model chosen in the top bar (a `models` row id); absent = the service picks. */
        val pilotatorModel = stringPreferencesKey("pilotator.model")
        /** The model list and selection (core BackendConfig.Settings as JSON). */
        val pilotatorBackends = stringPreferencesKey("pilotator.backends")
        /** One per HTTPS model: its API key as Keystore-encrypted ciphertext. */
        fun apiKey(backendId: String) = stringPreferencesKey("pilotator.key.$backendId")
        /** The device secret kontrolator AI knows this phone by (pilotator/DeviceSecret.kt), encrypted like a key. */
        val hostedSecret = stringPreferencesKey("pilotator.hosted.secret")

        /** What 0.3.0 and earlier wrote, before the 2026-09-21 rename. */
        const val OLD_PREFIX = "copilot."
    }

    /**
     * Carries settings written before the rename (copilot.* keys) over to the
     * pilotator.* names, once. Anything already under the new name wins, and
     * the old keys are dropped so this is a no-op ever after.
     */
    suspend fun migrateRenamedKeys() {
        context.dataStore.edit { prefs ->
            val old = prefs.asMap().keys.filter { it.name.startsWith(Keys.OLD_PREFIX) }
            for (key in old) {
                val value = prefs[stringPreferencesKey(key.name)] ?: continue
                val renamed = stringPreferencesKey("pilotator." + key.name.removePrefix(Keys.OLD_PREFIX))
                if (prefs[renamed] == null) prefs[renamed] = value
                prefs.remove(stringPreferencesKey(key.name))
            }
        }
    }

    data class Snapshot(
        val transport: Transport,
        val host: String,
        val port: String,
        val bleBridge: String?,
        val hidHost: String?,
        /** What kontrolator is looking at — the skill the pilotator plans with. */
        val pilotatorScreen: String,
    )

    val snapshot: Flow<Snapshot> = context.dataStore.data.map { prefs ->
        Snapshot(
            transport = prefs[Keys.transport]?.let { name ->
                Transport.entries.firstOrNull { it.name == name }
            } ?: Transport.BLE_BRIDGE,
            host = prefs[Keys.host] ?: "localhost",
            port = prefs[Keys.port] ?: TcpLink.Endpoint.DEFAULT_PORT.toString(),
            bleBridge = prefs[Keys.bleBridge],
            hidHost = prefs[Keys.hidHost],
            pilotatorScreen = prefs[Keys.pilotatorScreen] ?: Scenario.UNKNOWN,
        )
    }

    /** The stored model list, or null before one was ever saved. */
    val pilotatorBackends: Flow<String?> = context.dataStore.data.map { it[Keys.pilotatorBackends] }

    suspend fun setPilotatorBackends(json: String) =
        context.dataStore.edit { it[Keys.pilotatorBackends] = json }

    /** Ciphertext only; see pilotator/KeyVault.kt. */
    val encryptedApiKeys: Flow<Map<String, String>> = context.dataStore.data.map { prefs ->
        prefs.asMap().entries
            .filter { it.key.name.startsWith("pilotator.key.") }
            .associate { it.key.name.removePrefix("pilotator.key.") to it.value.toString() }
    }

    suspend fun setEncryptedApiKey(backendId: String, ciphertext: String?) =
        context.dataStore.edit {
            if (ciphertext == null) it.remove(Keys.apiKey(backendId)) else it[Keys.apiKey(backendId)] = ciphertext
        }

    val pilotatorAutoApprove: Flow<Boolean> = context.dataStore.data.map { it[Keys.pilotatorAutoApprove] ?: false }

    suspend fun setPilotatorAutoApprove(on: Boolean) =
        context.dataStore.edit { it[Keys.pilotatorAutoApprove] = on }

    val pilotatorModel: Flow<String> = context.dataStore.data.map { it[Keys.pilotatorModel] ?: "" }

    suspend fun setPilotatorModel(id: String) =
        context.dataStore.edit { if (id.isBlank()) it.remove(Keys.pilotatorModel) else it[Keys.pilotatorModel] = id }

    suspend fun setPilotatorScreen(key: String) =
        context.dataStore.edit { it[Keys.pilotatorScreen] = key }

    /** Ciphertext only, like the API keys; null until the first hosted call. */
    val hostedSecret: Flow<String?> = context.dataStore.data.map { it[Keys.hostedSecret] }

    suspend fun setHostedSecret(ciphertext: String) =
        context.dataStore.edit { it[Keys.hostedSecret] = ciphertext }

    suspend fun setTransport(transport: Transport) =
        context.dataStore.edit { it[Keys.transport] = transport.name }

    suspend fun setEndpoint(host: String, port: String) =
        context.dataStore.edit {
            it[Keys.host] = host
            it[Keys.port] = port
        }

    suspend fun setBleBridge(id: String) = context.dataStore.edit { it[Keys.bleBridge] = id }

    suspend fun setHidHost(id: String) = context.dataStore.edit { it[Keys.hidHost] = id }
}
