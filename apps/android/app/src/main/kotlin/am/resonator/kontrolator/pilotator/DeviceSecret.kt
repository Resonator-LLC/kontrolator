//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  DeviceSecret.kt
//
//  Who this phone is to kontrolator AI: 32 random bytes, made once, sent as the
//  API key to the gateway on kontrolator.com. The gateway keeps only its
//  SHA-256, which is the wallet's identity at billing — so the wallet, its
//  turns and its code all hang off this secret, and nothing ties it to a
//  person, a Google account or the phone's hardware.
//
//  Stored like the other API keys: AES-GCM ciphertext in DataStore, the
//  cipher key in the Android Keystore (KeyVault). The app opts out of cloud
//  backup, so the secret never leaves the phone. A secret that cannot be read
//  back (a reset Keystore) is replaced by a fresh one — a new, empty wallet —
//  rather than the app refusing to work; support moves turns by wallet code.

package am.resonator.kontrolator.pilotator

import am.resonator.kontrolator.Prefs
import java.security.SecureRandom
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class DeviceSecret(private val prefs: Prefs) {
    private val lock = Mutex()

    @Volatile
    private var cached: String? = null

    /** The 64-hex secret, created on the first call. */
    suspend fun get(): String = cached ?: lock.withLock {
        cached ?: run {
            val stored = prefs.hostedSecret.first()?.let(KeyVault::decrypt)?.takeIf(::looksRight)
            (stored ?: fresh().also { prefs.setHostedSecret(KeyVault.encrypt(it)) }).also { cached = it }
        }
    }

    private fun fresh(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private val HEX64 = Regex("^[0-9a-f]{64}$")
        fun looksRight(secret: String): Boolean = HEX64.matches(secret)
    }
}
