package com.orion.emu.library

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReportFileTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun input(wine: List<String> = listOf("err:module:import_dll Library x.dll not found"), system: List<String> = listOf("E Orion: boom"), stack: String? = "java.lang.IllegalStateException: x\n\tat com.orion.emu.A.b(A.kt:10)") =
        ReportFile.Input("app-crash", 1_800_000_000_000, mapOf("version" to "1.0.0"), mapOf("model" to "CPH2763"), mapOf("game" to "Half-Life", "store" to "steam"), stack, wine, system)

    @Test
    fun `a report has a summary and the parts that were given`() {
        val file = File(temp.root, "r.zip")
        assertTrue(ReportFile.write(input(), true, emptyList(), file))
        assertEquals(setOf("report.json", "stack.txt", "wine.txt", "logcat.txt"), ReportFile.entries(file).map { it.first }.toSet())
        val summary = JSONObject(ReportFile.text(file, "report.json"))
        assertEquals("app-crash", summary.getString("kind"))
        assertEquals("CPH2763", summary.getJSONObject("device").getString("model"))
        assertEquals("Half-Life", summary.getJSONObject("details").getString("game"))
        assertEquals(1, summary.getInt("schema"))
        // to the minute and in UTC
        assertTrue(summary.getString("time").matches(Regex("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\dZ")))
    }

    @Test
    fun `without logs only the summary and the stack are written`() {
        val file = File(temp.root, "r.zip")
        assertTrue(ReportFile.write(input(), false, emptyList(), file))
        assertEquals(setOf("report.json", "stack.txt"), ReportFile.entries(file).map { it.first }.toSet())
        assertFalse(JSONObject(ReportFile.text(file, "report.json")).getBoolean("logs"))
    }

    @Test
    fun `everything written is scrubbed, the summary as well`() {
        val file = File(temp.root, "r.zip")
        val bad = input(
            wine = listOf("open /storage/emulated/0/Games/x failed for me@example.com"),
            system = listOf("GET https://cdn.example.com/a?token=SECRET1 from 10.1.2.3"),
            stack = "Boom at /data/user/0/com.orion.emu/files/a https://dl.example.org/s3cr3t-token-123/m",
        )
        assertTrue(ReportFile.write(bad, true, listOf("https://dl.example.org/s3cr3t-token-123/m"), file))
        for (name in listOf("wine.txt", "logcat.txt", "stack.txt", "report.json")) {
            val text = ReportFile.text(file, name).orEmpty()
            assertFalse("$name: $text", text.contains("example.com") && text.contains("me@"))
            for (leak in listOf("SECRET1", "10.1.2.3", "emulated/0", "s3cr3t", "com.orion.emu")) assertFalse("$name leaks $leak", text.contains(leak))
        }
    }

    @Test
    fun `a text part keeps its last lines and stays within its cap`() {
        val file = File(temp.root, "r.zip")
        val lines = (1..40_000).map { "line number $it of the log" }
        assertTrue(ReportFile.write(input(wine = lines), true, emptyList(), file))
        val wine = ReportFile.text(file, "wine.txt").orEmpty()
        assertTrue(wine.length <= ReportFile.TEXT_CAP)
        assertTrue(wine.endsWith("line number 40000 of the log"))
    }

    @Test
    fun `the zip never passes its cap and gives up logs before the summary`() {
        val file = File(temp.root, "r.zip")
        // incompressible text: random letters, so that the zip is as big as the text
        val random = java.util.Random(7)
        val noise = List(2000) { String(CharArray(200) { ('A'.code + random.nextInt(58)).toChar() }) }
        assertTrue(ReportFile.write(input(wine = noise, system = noise), true, emptyList(), file))
        assertTrue(file.length() <= ReportFile.ZIP_CAP)
        assertNotNull(ReportFile.text(file, "report.json"))
    }

    @Test
    fun `no partial file is left behind`() {
        val file = File(temp.root, "r.zip")
        ReportFile.write(input(), true, emptyList(), file)
        assertEquals(listOf("r.zip"), temp.root.list()!!.toList())
    }

    @Test
    fun `one fault gives one signature whatever the line numbers or addresses`() {
        val a = ReportFile.signature("app-crash", "java.lang.NullPointerException\n\tat a.B.c(B.kt:10)\n\tat a.D.e(D.kt:20)", mapOf("game" to "X"))
        val b = ReportFile.signature("app-crash", "java.lang.NullPointerException\n\tat a.B.c(B.kt:99)\n\tat a.D.e(D.kt:5)", mapOf("game" to "X"))
        val other = ReportFile.signature("app-crash", "java.lang.NullPointerException\n\tat a.B.z(B.kt:10)", mapOf("game" to "X"))
        val game = ReportFile.signature("game-ended", null, mapOf("status" to "139", "game" to "X"))
        assertEquals(a, b)
        assertNotEquals(a, other)
        assertNotEquals(a, game)
        assertEquals(16, a.length)
        assertNull(ReportFile.text(File(temp.root, "none.zip"), "report.json"))
    }
}
