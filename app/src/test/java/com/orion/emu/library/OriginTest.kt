package com.orion.emu.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class OriginTest {
    @Test fun `a plain host is its own origin`() =
        assertEquals("dl.orion.example", originOf("https://dl.orion.example/base/proton-11-ab12cd34.tzst"))

    @Test fun `a project on a shared host is told from another by its account and name`() {
        val ours = originOf("https://github.com/OrionEmu/orion/releases/download/packs-22/x.tzst")
        assertEquals("github.com/orionemu/orion", ours)
        assertNotEquals(ours, originOf("https://github.com/someone/other/releases/download/v1/x.tzst"))
    }

    @Test fun `the same project is the same origin across releases`() =
        assertEquals(
            originOf("https://github.com/OrionEmu/orion/releases/download/packs-22/a.tzst"),
            originOf("https://github.com/OrionEmu/orion/releases/download/packs-23/b.tzst"),
        )

    @Test fun `a port is part of the origin`() =
        assertNotEquals(originOf("http://127.0.0.1:8765/a"), originOf("http://127.0.0.1:9000/a"))

    @Test fun `nonsense gives no origin`() = assertEquals("", originOf("not an address"))
}
