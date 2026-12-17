//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  CH9329ParserTest.kt
//
//  The resync rule is the bridge's, mirrored — and a notification/read boundary is
//  not a frame boundary, so reassembly across feeds is the load-bearing case.

package am.resonator.kontrolator.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CH9329ParserTest {

    private fun getInfoReply(version: Int = 0x30, targetConnected: Boolean = true): ByteArray {
        val data = ByteArray(8)
        data[0] = version.toByte()
        data[1] = if (targetConnected) 1 else 0
        return CH9329.frame(0x81, data)
    }

    @Test
    fun aWholeFrameParses() {
        val parser = CH9329Parser()
        val frames = parser.consume(getInfoReply())
        assertEquals(1, frames.size)
        assertEquals(0x81, frames[0].command)
        assertEquals(8, frames[0].data.size)
        assertEquals(0, parser.discardedBytes)
    }

    @Test
    fun aFrameSplitAcrossFeedsReassembles() {
        val parser = CH9329Parser()
        val reply = getInfoReply()
        assertTrue(parser.consume(reply.copyOfRange(0, 5)).isEmpty())
        val frames = parser.consume(reply.copyOfRange(5, reply.size))
        assertEquals(1, frames.size)
        assertEquals(0x81, frames[0].command)
    }

    @Test
    fun garbageBeforeAHeaderIsDiscarded() {
        val parser = CH9329Parser()
        val frames = parser.consume(byteArrayOf(1, 2, 3) + getInfoReply())
        assertEquals(1, frames.size)
        assertEquals(3, parser.discardedBytes)
    }

    @Test
    fun aBadChecksumDropsTheHeaderAndResyncs() {
        val parser = CH9329Parser()
        val corrupted = getInfoReply()
        corrupted[corrupted.size - 1] = (corrupted.last() + 1).toByte()
        assertTrue(parser.consume(corrupted).isEmpty())
        // A good frame after the bad one still parses.
        val frames = parser.consume(getInfoReply())
        assertEquals(1, frames.size)
    }

    @Test
    fun twoFramesInOneFeedBothParse() {
        val parser = CH9329Parser()
        val frames = parser.consume(getInfoReply() + getInfoReply(targetConnected = false))
        assertEquals(2, frames.size)
    }

    @Test
    fun aTrailing0x57SurvivesForTheNextFeed() {
        val parser = CH9329Parser()
        assertTrue(parser.consume(byteArrayOf(9, 9, 0x57)).isEmpty())
        val reply = getInfoReply()
        // The 0x57 kept from last time plus the rest of the frame completes it.
        val frames = parser.consume(reply.copyOfRange(1, reply.size))
        assertEquals(1, frames.size)
        assertEquals(2, parser.discardedBytes)
    }

    @Test
    fun infoInterpretsTheGadgetReply() {
        val parser = CH9329Parser()
        val frame = parser.consume(getInfoReply(version = 0x30, targetConnected = true)).single()
        val info = CH9329Parser.info(frame)!!
        assertEquals(BridgeInfo.Implementation.PiGadget, info.implementation)
        assertTrue(info.targetConnected)
    }

    @Test
    fun infoDistinguishesTheNanoKvmChip() {
        val parser = CH9329Parser()
        val frame = parser.consume(getInfoReply(version = 0x38, targetConnected = false)).single()
        val info = CH9329Parser.info(frame)!!
        assertEquals(BridgeInfo.Implementation.NanoKvmChip, info.implementation)
        assertEquals(false, info.targetConnected)
    }

    @Test
    fun infoDistinguishesTheFlipperBridge() {
        val parser = CH9329Parser()
        val frame = parser.consume(getInfoReply(version = 0x31, targetConnected = true)).single()
        val info = CH9329Parser.info(frame)!!
        assertEquals(BridgeInfo.Implementation.Flipper, info.implementation)
        assertEquals("Flipper", info.implementation.label)
    }

    @Test
    fun infoRefusesNonInfoFrames() {
        val parser = CH9329Parser()
        val frame = parser.consume(CH9329.frame(0x8F, byteArrayOf(0))).single()
        assertEquals(null, CH9329Parser.info(frame))
    }
}
