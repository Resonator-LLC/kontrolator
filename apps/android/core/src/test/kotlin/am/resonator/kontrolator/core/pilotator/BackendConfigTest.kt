//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core.pilotator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackendConfigTest {

    private val https = BackendConfig.Https("h1", "Claude", BackendConfig.Style.ANTHROPIC, "https://api.anthropic.com", "claude-opus-5")

    @Test
    fun builtInDisplayNameUpdatesWithoutRenamingOtherModels() {
        val settings = BackendConfig.Settings.parse(
            """{"selected":"built-in","backends":[
                {"kind":"hosted","id":"built-in","name":"kontrolator AI"},
                {"kind":"hosted","id":"other","name":"My model"}
            ]}""",
        )
        assertEquals("Kontrolator AI", settings.backends.first().name)
        assertEquals("My model", settings.backends.last().name)
    }

    @Test
    fun nothingStoredMeansTheBuiltInHostedModel() {
        val settings = BackendConfig.Settings.parse(null)
        val builtIn = settings.selected as BackendConfig.Hosted
        assertEquals(BackendConfig.BUILT_IN_ID, builtIn.id)
        assertEquals(BackendConfig.BUILT_IN_NAME, builtIn.name)
        assertEquals(listOf<BackendConfig>(builtIn), settings.backends)
    }

    @Test
    fun aListWrittenByTheNodeBuildsReadsAsTheHostedModelAndKeepsItsSelection() {
        // 0.4.x stored the embedded node as kind "resonator" with a ticket, plus a pasted second node
        val stored = """{"selected":"built-in","backends":[
            {"kind":"resonator","id":"built-in","name":"pilotator (built-in)","ticket":""},
            {"kind":"resonator","id":"n2","name":"my node","ticket":"endpointABC"},
            {"kind":"https","id":"h1","name":"Claude","style":"anthropic","base_url":"https://api.anthropic.com","model":"claude-opus-5"}
        ]}"""
        val settings = BackendConfig.Settings.parse(stored)
        assertEquals(BackendConfig.Hosted(BackendConfig.BUILT_IN_ID, BackendConfig.BUILT_IN_NAME), settings.selected)
        assertEquals(BackendConfig.Hosted("n2", "my node"), settings.backends[1])
        assertEquals(https, settings.backends[2])
        // and what it writes back is the new kind
        assertTrue(settings.toJson().contains("\"kind\":\"hosted\""))
        assertTrue(!settings.toJson().contains("ticket"))
    }

    @Test
    fun theListAndSelectionRoundTrip() {
        val settings = BackendConfig.Settings.parse(null).upsert(https).copy(selectedId = "h1")
        val back = BackendConfig.Settings.parse(settings.toJson())
        assertEquals(settings, back)
        assertEquals(https, back.selected)
    }

    @Test
    fun unreadableStorageAndAVanishedSelectionFallBackSafely() {
        assertEquals(BackendConfig.BUILT_IN_ID, BackendConfig.Settings.parse("{not json").selected.id)
        val orphan = BackendConfig.Settings.parse(BackendConfig.Settings.parse(null).upsert(https).copy(selectedId = "gone").toJson())
        assertEquals(BackendConfig.BUILT_IN_ID, orphan.selected.id)
    }

    @Test
    fun theBuiltInModelCannotBeRemovedAndRemovingTheSelectionReselectsIt() {
        val settings = BackendConfig.Settings.parse(null).upsert(https).copy(selectedId = "h1")
        assertEquals(settings, settings.remove(BackendConfig.BUILT_IN_ID))
        assertEquals(BackendConfig.BUILT_IN_ID, settings.remove("h1").selectedId)
    }

    @Test
    fun onlyHttpsEndpointsWithAModelCanBeSaved() {
        assertNotNull(BackendConfig.problemWith("http://api.openai.com/v1", "gpt-5"))
        assertNotNull(BackendConfig.problemWith("https://", "gpt-5"))
        assertNotNull(BackendConfig.problemWith("https://api.openai.com/v1", " "))
        assertNull(BackendConfig.problemWith(" https://api.openai.com/v1 ", "gpt-5"))
    }

    @Test
    fun aKeyIsShownOnlyAsItsEnds() {
        val masked = BackendConfig.maskKey("sk-ant-api03-abcdefghijklmnop-a1b2")
        assertEquals("sk-…a1b2", masked)
        assertTrue(!masked.contains("abcdefgh"))
    }
}
