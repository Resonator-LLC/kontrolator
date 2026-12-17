//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  WalletSheet.kt
//
//  Turns: how many are left, the wallet code, and the packs Google Play sells.
//  Prices are Play's own text, never ours. The code is shown so a person can
//  top up on the web; the sheet does not link there — inside the app, Play
//  Billing is the only checkout (Play policy on digital goods).
//
//  Every state the purchase flow can be in has something to show here
//  (core WalletFlow): packs to buy; no packs and exactly why — the pilotator
//  unreachable, nothing on sale, a copy of the app Play cannot bill, packs
//  missing from the Play listing; a purchase in flight; pending payment;
//  a refused or kept purchase; and the sheet opened because turns ran out.

package am.resonator.kontrolator.ui

import am.resonator.kontrolator.core.pilotator.Turns
import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import am.resonator.kontrolator.billing.WalletStore
import am.resonator.kontrolator.core.pilotator.WalletFlow

private val Amber = Color(0xFFFFD60A)

@Composable
fun WalletSheet(wallet: WalletStore, onClose: () -> Unit) {
    // An overlay: system Back closes it, not the app.
    BackHandler(onBack = onClose)
    val info by wallet.info.collectAsState()
    val packs by wallet.packs.collectAsState()
    val busy by wallet.busy.collectAsState()
    val buying by wallet.buying.collectAsState()
    val message by wallet.message.collectAsState()
    val outOfTurns by wallet.outOfTurns.collectAsState()
    val walletError by wallet.walletError.collectAsState()
    val clipboard = LocalClipboardManager.current
    val activity = LocalContext.current as? Activity
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { wallet.open() }
    DisposableEffect(Unit) { onDispose { wallet.dismissOutOfTurns() } }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0B0D))
            .clickable(enabled = true, onClick = {})
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState()),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Turns", color = Color.White, style = MaterialTheme.typography.titleLarge)
                Text(
                    "Each AI action costs ½ turn. One action is one request to the model. A task may take several actions. Turns never expire.",
                    color = Color.White.copy(alpha = 0.6f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            WalletPill("close", onClick = onClose)
        }

        if (!wallet.available) {
            Text(
                "The selected model is your own, reached over HTTPS with your key. Turns apply to the hosted pilotator only — " +
                    "choose it on the Model screen to see and buy turns.",
                color = Color.White.copy(alpha = 0.7f),
                modifier = Modifier.padding(16.dp),
            )
            return@Column
        }

        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (outOfTurns) {
                Banner("You need ½ turn for another AI action. This request was skipped and you weren’t charged.")
            }

            // The balance, large. "…" until the service answered once.
            val balance = info?.balance
            val level = balance?.let(WalletFlow::level)
            Column {
                Text(
                    balance?.toString() ?: if (busy) "…" else "—",
                    color = when (level) {
                        WalletFlow.Level.EMPTY -> Amber
                        else -> Color.White
                    },
                    fontSize = 56.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    when (level) {
                        WalletFlow.Level.EMPTY -> "turns left · add turns to continue"
                        WalletFlow.Level.LOW -> "turns left — running low"
                        else -> "turns left"
                    },
                    color = if (level == WalletFlow.Level.OK || level == null) Color.White.copy(alpha = 0.6f) else Amber,
                    style = MaterialTheme.typography.bodyMedium,
                )
                info?.let { w ->
                    Text("${w.balance.actionCount} remaining", color = Color.White, style = MaterialTheme.typography.bodyMedium)
                    val parts = listOfNotNull(
                        w.starter.takeIf { it.credits > 0 }?.let { "$it free" },
                        w.purchased.takeIf { it.credits > 0 }?.let { "$it bought" },
                        w.adjusted.takeIf { it.credits > 0 }?.let { "$it granted" },
                        w.spent.takeIf { it.credits > 0 }?.let { "$it used" },
                        w.refunded.takeIf { it.credits > 0 }?.let { "$it refunded" },
                    )
                    if (parts.isNotEmpty()) {
                        Text(parts.joinToString(" · "), color = Color.White.copy(alpha = 0.45f), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            walletError?.takeIf { info == null && !busy }?.let {
                Banner("Couldn't read your wallet: $it")
                WalletPill("try again", onClick = { wallet.open() })
            }

            // Not when it only repeats the packs note below (Restore on a copy Play cannot bill).
            message?.takeIf { it != (packs as? WalletFlow.Packs.StoreUnavailable)?.reason }
                ?.let { Text(it, color = Amber, style = MaterialTheme.typography.bodyMedium) }

            Text("Add turns", color = Color.White, style = MaterialTheme.typography.titleMedium)
            when (val p = packs) {
                WalletFlow.Packs.Loading -> Note("Asking Google Play for the packs…")
                is WalletFlow.Packs.ServiceUnreachable -> Note("Couldn't ask the pilotator which packs are on sale: ${p.reason}")
                WalletFlow.Packs.NoneOnSale -> Note("No packs are on sale right now.")
                is WalletFlow.Packs.StoreUnavailable -> Note(p.reason)
                is WalletFlow.Packs.NotInStore -> Note("Google Play doesn't list these packs yet (${p.skus.joinToString()}). They appear once they are published in Play Console.")
                is WalletFlow.Packs.Ready -> {
                    p.packs.forEach { pack ->
                        val inFlight = buying == pack.sku
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color.White.copy(alpha = 0.06f))
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(pack.title.ifBlank { "${pack.credits} turns" }, color = Color.White, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "${pack.credits} turns · ${Turns.whole(pack.credits).actionCount} · ${pack.price}",
                                    color = Color.White.copy(alpha = 0.6f),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            Spacer(Modifier.padding(4.dp))
                            WalletPill(
                                label = if (inFlight) "buying…" else "buy",
                                enabled = buying == null && activity != null,
                                primary = true,
                                onClick = { if (activity != null) wallet.buy(activity, pack.sku) },
                            )
                        }
                    }
                    if (p.missing.isNotEmpty()) {
                        Note("Not yet listed by Google Play: ${p.missing.joinToString()}.")
                    }
                }
            }

            // The wallet code: what a person types on the web to add turns.
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.dp, Color.White.copy(alpha = 0.15f), RoundedCornerShape(12.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("Your wallet code", color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.labelMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        info?.codeGrouped ?: "····-····-····-····",
                        color = Color.White,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 20.sp,
                        letterSpacing = 1.sp,
                        modifier = Modifier.weight(1f),
                    )
                    val code = info?.codeGrouped
                    if (code != null) {
                        WalletPill(if (copied) "copied" else "copy", onClick = {
                            clipboard.setText(AnnotatedString(code))
                            copied = true
                        })
                    }
                }
                Text(
                    "Turns bought anywhere else with this code — for example on the web — land in this wallet. " +
                        "Anyone with the code can add turns to it; nobody can take them out.",
                    color = Color.White.copy(alpha = 0.5f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WalletPill("restore purchases", enabled = !busy, onClick = { wallet.restoreNow() })
                WalletPill(if (busy) "refreshing…" else "refresh", enabled = !busy, onClick = { wallet.reload() })
            }
            Text(
                "Restore finishes any Google Play purchase that didn't reach your wallet — after a crash, a reinstall, or a payment that was pending.",
                color = Color.White.copy(alpha = 0.45f),
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.padding(12.dp))
        }
    }
}

@Composable
private fun Banner(text: String) {
    Text(
        text,
        color = Color.Black,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Amber)
            .padding(12.dp),
    )
}

@Composable
private fun Note(text: String) {
    Text(text, color = Color.White.copy(alpha = 0.65f), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun WalletPill(label: String, enabled: Boolean = true, primary: Boolean = false, onClick: () -> Unit) {
    Text(
        label,
        color = if (primary && enabled) Color.Black else Color.White,
        style = MaterialTheme.typography.labelMedium,
        modifier = Modifier
            .alpha(if (enabled) 1f else 0.5f)
            .clip(RoundedCornerShape(50))
            .background(if (primary) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.16f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}
