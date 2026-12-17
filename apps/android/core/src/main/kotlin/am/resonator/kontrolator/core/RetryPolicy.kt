//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  RetryPolicy.kt
//
//  Shared reconnect policy (port of the iOS Backoff.swift). All transports drop
//  for the same reasons (the bridge restarts, the operator walks out of range,
//  the host powers down) and should recover the same way, so the schedule lives
//  in one place rather than being reimplemented per transport.

package am.resonator.kontrolator.core

import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

data class RetryPolicy(
    /** How long to wait for the GET_INFO reply before calling the link dead (ms). */
    val probeTimeoutMillis: Long = 3_000,
    /**
     * How long a connection may take to become usable (ms) — for BLE that means
     * connected AND service/characteristic discovery done AND notifications
     * subscribed; for HID it covers registerApp. Without this a stalled discovery
     * hangs at "Connecting…" forever.
     */
    val connectTimeoutMillis: Long = 8_000,
    val baseRetryDelayMillis: Long = 500,
    val maxRetryDelayMillis: Long = 8_000,
    /** Stop retrying after this many consecutive failures. null = forever. */
    val maxAttempts: Int? = null,
) {
    /**
     * Doubles from `base`, capped at `max`, ±20% jitter so a flapping bridge does
     * not get every retry from every client at the same instant.
     */
    fun delayMillis(
        attempt: Int,
        jitter: (ClosedFloatingPointRange<Double>) -> Double = {
            Random.nextDouble(it.start, it.endInclusive)
        },
    ): Long {
        val exponential = baseRetryDelayMillis * 2.0.pow(maxOf(0, attempt - 1))
        return (min(exponential, maxRetryDelayMillis.toDouble()) * jitter(0.8..1.2)).toLong()
    }
}
