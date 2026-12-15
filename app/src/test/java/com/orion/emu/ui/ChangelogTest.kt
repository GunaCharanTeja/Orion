package com.orion.emu.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ChangelogTest {
    @Test
    fun bulletsBecomeChangesAndBlankLinesGo() {
        val lines = parseChangelog("- One thing\n\n- Another thing\n")
        assertEquals(listOf(ChangeLine.Change(null, "One thing"), ChangeLine.Change(null, "Another thing")), lines)
    }

    @Test
    fun aShortOpeningBeforeAColonIsALeadIn() {
        assertEquals(ChangeLine.Change("Steam", "finished installs get a card"), parseChangelog("- Steam: finished installs get a card").single())
        assertEquals(ChangeLine.Change("Save backups", "import one"), parseChangelog("- Save backups: import one").single())
    }

    @Test
    fun aLongOpeningOrALinkIsNotALeadIn() {
        val sentence = "Choose the Vulkan wrapper per game: Orion's own"
        assertEquals(ChangeLine.Change(null, sentence), parseChangelog("- $sentence").single())
        assertEquals(ChangeLine.Change(null, "See https://example.org for more"), parseChangelog("- See https://example.org for more").single())
    }

    @Test
    fun headingsAndPlainLinesAreKept() {
        assertEquals(listOf(ChangeLine.Heading("1.0.0"), ChangeLine.Change(null, "No dash here")), parseChangelog("## 1.0.0\nNo dash here"))
    }
}
