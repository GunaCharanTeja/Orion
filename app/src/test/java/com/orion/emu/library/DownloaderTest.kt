package com.orion.emu.library

import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test


/** What a request asked for. */
private class Ask(val path: String, val range: String?) {
    val from: Int get() = range?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
}

/** What to answer: [sent] is what really goes out, which is less than [declared] for a connection that drops. */
private class Answer(
    val status: Int,
    val headers: Map<String, String> = emptyMap(),
    val sent: ByteArray = ByteArray(0),
    val declared: Long = sent.size.toLong(),
)

/** A small web server that answers as each test says. */
private class TinyServer {
    private val socket = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
    private val routes = java.util.concurrent.ConcurrentHashMap<String, (Ask) -> Answer>()
    val port get() = socket.localPort

    init {
        Thread {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (e: IOException) { break }
                Thread { serve(client) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    fun on(path: String, answer: (Ask) -> Answer) { routes[path] = answer }

    private fun serve(client: java.net.Socket) = client.use {
        try {
            val input = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val first = input.readLine() ?: return
            var range: String? = null
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", true)) range = line.substringAfter(':').trim()
            }
            val path = first.split(' ')[1]
            val answer = routes[path]?.invoke(Ask(path, range)) ?: Answer(404, declared = 0)
            val out = client.getOutputStream()
            val head = StringBuilder("HTTP/1.1 ${answer.status} X\r\n")
            answer.headers.forEach { (k, v) -> head.append("$k: $v\r\n") }
            head.append("Content-Length: ${answer.declared}\r\nConnection: close\r\n\r\n")
            out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            out.write(answer.sent)
            out.flush()
        } catch (e: IOException) {
            // a client that left
        }
    }

    fun close() = socket.close()
}

class DownloaderTest {
    private lateinit var server: TinyServer
    private lateinit var folder: File
    private val data = ByteArray(300_000) { (it * 31 + it / 7).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private val waits = mutableListOf<Long>()
    private val seen = mutableListOf<String?>()
    private val loader = Downloader(allowHttp = true, pause = { waits += it })

    private fun url(path: String) = "http://127.0.0.1:${server.port}$path"

    @Before fun start() {
        folder = Files.createTempDirectory("dl").toFile()
        server = TinyServer()
        // a good server that does ranges
        server.on("/good") { serve(it, data) }
    }

    @After fun stop() {
        server.close()
        folder.deleteRecursively()
    }

    /** Sends [body], or the part of it that a Range header asks for. */
    private fun serve(ask: Ask, body: ByteArray, ranges: Boolean = true): Answer {
        seen += ask.range
        val from = if (ranges) ask.from else 0
        return if (from > 0) Answer(206, mapOf("Content-Range" to "bytes $from-${body.size - 1}/${body.size}"), body.copyOfRange(from, body.size))
        else Answer(200, sent = body)
    }

    private fun file(name: String = "pack.tzst") = File(folder, name)

    @Test fun downloadsAndChecksTheFile() {
        loader.fetch(Download(listOf(url("/good")), file(), data.size.toLong(), sha))
        assertArrayEquals(data, file().readBytes())
        assertFalse(File(file().path + ".part").exists())
    }

    @Test fun aFileThatIsAlreadyThereIsNotDownloadedAgain() {
        file().writeBytes(data)
        loader.fetch(Download(listOf(url("/nothing-here")), file(), data.size.toLong(), sha))
        assertTrue(seen.isEmpty())
    }

    @Test fun aFileThatIsThereButWrongIsDownloadedAgain() {
        file().writeBytes(ByteArray(data.size))
        loader.fetch(Download(listOf(url("/good")), file(), data.size.toLong(), sha))
        assertArrayEquals(data, file().readBytes())
    }

    @Test fun goesOnFromWhereADownloadStopped() {
        File(file().path + ".part").writeBytes(data.copyOf(120_000))
        loader.fetch(Download(listOf(url("/good")), file(), data.size.toLong(), sha))
        assertEquals(listOf<String?>("bytes=120000-"), seen)
        assertArrayEquals(data, file().readBytes())
    }

    @Test fun takesUpAConnectionThatDroppedHalfWay() {
        var calls = 0
        server.on("/drops") { ask ->
            calls++
            seen += ask.range
            // first time it says all, sends part, and is gone
            if (calls == 1) Answer(200, sent = data.copyOf(100_000), declared = data.size.toLong())
            else Answer(206, mapOf("Content-Range" to "bytes ${ask.from}-${data.size - 1}/${data.size}"), data.copyOfRange(ask.from, data.size))
        }
        loader.fetch(Download(listOf(url("/drops")), file(), data.size.toLong(), sha))
        assertArrayEquals(data, file().readBytes())
        assertEquals(2, calls)
        // the second try asked only for what was missing
        assertTrue(seen.last()!!.startsWith("bytes="))
        assertEquals(1, waits.size)
    }

    @Test fun aServerThatDoesNotDoRangesIsReadFromTheStart() {
        server.on("/plain") { serve(it, data, ranges = false) }
        File(file().path + ".part").writeBytes(data.copyOf(50_000))
        loader.fetch(Download(listOf(url("/plain")), file(), data.size.toLong(), sha))
        assertArrayEquals(data, file().readBytes())
    }

    @Test fun aWrongFileIsNotUsedAndTheNextServerIsTried() {
        server.on("/bad") { serve(it, ByteArray(data.size) { 7 }) }
        loader.fetch(Download(listOf(url("/bad"), url("/good")), file(), data.size.toLong(), sha))
        assertArrayEquals(data, file().readBytes())
        assertFalse(File(file().path + ".part").exists())
    }

    @Test fun aMissingFileMovesOnToTheNextServerWithoutWaiting() {
        server.on("/gone") { Answer(404) }
        loader.fetch(Download(listOf(url("/gone"), url("/good")), file(), data.size.toLong(), sha))
        assertArrayEquals(data, file().readBytes())
        assertTrue(waits.isEmpty())
    }

    @Test fun aBusyServerIsWaitedForAsItAsks() {
        var calls = 0
        server.on("/busy") { ask ->
            if (++calls == 1) Answer(503, mapOf("Retry-After" to "9")) else serve(ask, data)
        }
        loader.fetch(Download(listOf(url("/busy")), file(), data.size.toLong(), sha))
        assertArrayEquals(data, file().readBytes())
        assertTrue(waits.single() >= 9_000)
    }

    @Test fun givesUpWhenNoServerHasTheFile() {
        server.on("/gone") { Answer(404) }
        try {
            loader.fetch(Download(listOf(url("/gone"), url("/gone")), file(), data.size.toLong(), sha))
            throw AssertionError("should have failed")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("404"))
        }
        assertFalse(file().exists())
    }

    @Test fun followsARedirectButOnlyToASafeAddress() {
        server.on("/moved") { Answer(302, mapOf("Location" to "/good")) }
        loader.fetch(Download(listOf(url("/moved")), file(), data.size.toLong(), sha))
        assertArrayEquals(data, file().readBytes())

        server.on("/unsafe") { Answer(302, mapOf("Location" to "ftp://example.com/x")) }
        try {
            loader.fetch(Download(listOf(url("/unsafe")), file("other"), data.size.toLong(), sha))
            throw AssertionError("should have failed")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("not secure"))
        }
    }

    @Test fun plainHttpIsRefusedByDefault() {
        try {
            Downloader().fetch(Download(listOf(url("/good")), file(), data.size.toLong(), sha))
            throw AssertionError("should have failed")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("not secure"))
        }
        assertTrue(seen.isEmpty())
    }

    @Test fun aStopKeepsWhatWasDownloadedSoThatItCanGoOn() {
        try {
            loader.fetch(Download(listOf(url("/good")), file(), data.size.toLong(), sha)) { done, _ ->
                if (done > 100_000) throw CancellationException("stopped")
            }
            throw AssertionError("should have stopped")
        } catch (e: CancellationException) {
            // fine
        }
        val part = File(file().path + ".part")
        val kept = part.length()
        assertTrue(kept in 100_001 until data.size.toLong())
        assertFalse(file().exists())
        seen.clear()
        loader.fetch(Download(listOf(url("/good")), file(), data.size.toLong(), sha))
        assertEquals("bytes=$kept-", seen.single())
        assertArrayEquals(data, file().readBytes())
    }

    @Test fun refusesAFileThatIsNotTheSizeItShouldBe() {
        try {
            loader.fetch(Download(listOf(url("/good")), file(), data.size.toLong() + 5, sha))
            throw AssertionError("should have failed")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("not the file"))
        }
        assertFalse(file().exists())
    }

    @Test fun worksWithNothingToCheckItBy() {
        loader.fetch(Download(listOf(url("/good")), file()))
        assertArrayEquals(data, file().readBytes())
    }

    @Test fun aLimitStopsAFileThatIsTooBigWhenItsSizeIsNotKnown() {
        try {
            loader.fetch(Download(listOf(url("/good")), file(), limit = 1_000))
            throw AssertionError("should have failed")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("bigger"))
        }
        assertFalse(file().exists())
    }

    @Test fun progressEndsAtTheWholeFile() {
        var last = 0L
        var all = 0L
        loader.fetch(Download(listOf(url("/good")), file(), data.size.toLong(), sha)) { done, total -> last = done; all = total }
        assertEquals(data.size.toLong(), last)
        assertEquals(data.size.toLong(), all)
    }
}
