//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  Ids.kt
//
//  ULIDs, in one place. Requests have always been identified this way; frames
//  now are too, so the service can echo back which photograph a plan was made
//  from and the phone can refuse a plan about a picture it has replaced.
//
//  Lifted out of PilotatorController so both mint them the same way and the
//  minting is testable in core, which has the only unit-test source set.

package am.resonator.kontrolator.core.pilotator

import java.security.SecureRandom

object Ids {

    private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private val random = SecureRandom()

    /** 26 Crockford base-32 chars: 10 of millisecond timestamp, 16 random. */
    fun newUlid(now: Long = System.currentTimeMillis()): String {
        val out = StringBuilder(26)
        var t = now
        val timePart = CharArray(10)
        for (i in 9 downTo 0) {
            timePart[i] = CROCKFORD[(t and 0x1F).toInt()]
            t = t shr 5
        }
        out.append(timePart)
        repeat(16) { out.append(CROCKFORD[random.nextInt(32)]) }
        return out.toString()
    }
}
