package com.tsf.music.feature.core

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class F17_HomeShelvesLockTest {
    private val allShelves = setOf("crate", "mixes", "onTheRise", "because")

    @Test
    fun F17_shelfSlotsLegacyFallbackKeepsFixedAnchors() {
        assertEquals(
            listOf("crate", "mixes", "onTheRise", "because"),
            HomeSpec.shelfSlots(allShelves, shelfOrder = null),
        )
        // Missing shelves stay at their own v5.2.1 anchor (no eager compaction).
        assertEquals(
            listOf("crate", null, null, "because"),
            HomeSpec.shelfSlots(setOf("crate", "because"), shelfOrder = null),
        )
        assertEquals(
            listOf(null, "mixes", null, null),
            HomeSpec.shelfSlots(setOf("mixes"), shelfOrder = null),
        )
        assertEquals(
            listOf(null, null, null, null),
            HomeSpec.shelfSlots(emptySet(), shelfOrder = null),
        )
        assertEquals(
            listOf("crate", "mixes", "onTheRise", "because"),
            HomeSpec.AI_SHELF_IDS,
        )
    }

    @Test
    fun F17_shelfSlotsWarmOrderFillsAnchorsAndDropsUnknownOrDuplicateIds() {
        val warm = listOf("because", "onTheRise", "mixes", "crate")
        assertEquals(warm, HomeSpec.shelfSlots(allShelves, warm))

        // Unknown ids and duplicate ids never produce duplicate anchors/keys.
        assertEquals(
            listOf("onTheRise", "because", null, null),
            HomeSpec.shelfSlots(
                allShelves,
                listOf("onTheRise", "unknown", "because", "onTheRise"),
            ),
        )
        // Present shelves that the ranked order omits are not force-appended
        // in ranked mode; missing present shelves simply leave anchors empty.
        assertEquals(
            listOf("mixes", "crate", null, null),
            HomeSpec.shelfSlots(setOf("crate", "mixes"), listOf("because", "mixes", "crate")),
        )
        // A non-null empty order is warm mode with no ranked shelves.
        assertEquals(
            listOf(null, null, null, null),
            HomeSpec.shelfSlots(allShelves, emptyList()),
        )
        assertNull(HomeSpec.shelfSlots(allShelves, emptyList()).firstOrNull())
    }

    @Test
    fun F17_shelfKeysStayStableAcrossReorders() {
        assertEquals("weekly-crate", HomeSpec.shelfKey("crate"))
        assertEquals("mixes", HomeSpec.shelfKey("mixes"))
        assertEquals("on-the-rise", HomeSpec.shelfKey("onTheRise"))
        assertEquals("because", HomeSpec.shelfKey("because"))
        assertEquals("ai-other", HomeSpec.shelfKey("other"))
        assertEquals(
            HomeSpec.AI_SHELF_IDS.map { HomeSpec.shelfKey(it) }.distinct().size,
            HomeSpec.AI_SHELF_IDS.size,
        )
    }

    @Test
    fun F17_shelfAnchorContractMatchesShippedSource() {
        val ts = File(moduleDir(), "../../../src/screens/HomeScreen.tsx").readText()
        listOf(
            "(['crate', 'mixes', 'onTheRise', 'because'] as const)",
            "const aiSlot = (i: number): ReactNode => {",
            "if (shelfOrder) return rankedAiNodes[i] ?? null;",
            "[aiShelfById.crate, aiShelfById.mixes, aiShelfById.onTheRise, aiShelfById.because][i]",
            "{aiSlot(0)}",
            "{aiSlot(1)}",
            "{aiSlot(2)}",
            "{aiSlot(3)}",
            "engageShelf('crate')",
            "engageShelf('mixes')",
            "engageShelf('onTheRise')",
            "engageShelf('because')",
            "onTheRise && onTheRise.tracks.length > 2 && showAI",
            "because.length > 0",
        ).forEach { literal ->
            assertTrue(ts.contains(literal), "HomeScreen.tsx must still contain $literal")
        }

        val screen = mainSourceText("HomeScreen.kt")
        listOf(
            "HomeSpec.shelfSlots",
            "HomeSpec.shelfKey",
            "HomeAiShelf",
            "onEngageShelf(\"crate\")",
            "onEngageShelf(\"mixes\")",
            "onEngageShelf(\"onTheRise\")",
            "onEngageShelf(\"because\")",
            "data.onTheRise.size > 2",
            "data.because.isNotEmpty()",
            "shelfOrder",
        ).forEach { needle ->
            assertTrue(screen.contains(needle), "HomeScreen.kt must wire $needle")
        }
        val logic = mainSourceText("ScreenLogic.kt")
        listOf(
            "val AI_SHELF_IDS",
            "fun shelfSlots",
            "fun shelfKey",
            "data class HomeBecause",
            "val onTheRise: List<Track> = emptyList()",
            "val because: List<HomeBecause> = emptyList()",
        ).forEach { needle ->
            assertTrue(logic.contains(needle), "ScreenLogic.kt must contain $needle")
        }
        val app = mainSourceText("PulseApp.kt")
        listOf(
            "homeShelfOrder: List<String>? = null",
            "onShelfEngagement: (String) -> Unit = {}",
            "shelfOrder = homeShelfOrder",
            "onEngageShelf = onShelfEngagement",
        ).forEach { needle ->
            assertTrue(app.contains(needle), "PulseApp.kt must wire $needle")
        }
    }
}
