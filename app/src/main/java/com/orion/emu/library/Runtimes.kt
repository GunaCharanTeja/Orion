package com.orion.emu.library

import android.content.Context
import com.orion.emu.container.Container
import com.orion.emu.contents.ContentsManager
import com.orion.emu.core.WineInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import javax.net.ssl.SSLException

/**
 * One file a runtime needs. [sha] is a SHA-256 (64 digits) or SHA-1 (40); null: the maker changes the file, so only its
 * kind is checked. [bits] 64: only for a 64-bit prefix. [msi]: the file is a Windows Installer package, not a program.
 */
class RuntimeFile(
    val name: String, val url: String, val sha: String?, val size: Long, val unzip: String?,
    val bits: Int = 0, val msi: Boolean = false,
)

/** One batch line of the install. [bits] 64: only for a 64-bit prefix. */
class RuntimeCommand(val run: String, val bits: Int = 0)

/**
 * A Windows runtime (Visual C++, PhysX, ...) that is not part of Orion. It comes from the maker's own server and is
 * installed inside a container by the maker's installer, as it would be on Windows. [addon]: it is Wine's own add-on
 * (Mono, Gecko), whose version and checksum are the ones the container's Wine build asks for.
 */
class WindowsRuntime(
    val id: String,
    val group: String,
    val name: String,
    val vendor: String,
    val detail: String,
    val files: List<RuntimeFile>,
    /** Batch lines; {dir} is the folder the files are in, as Wine names it. */
    val commands: List<RuntimeCommand>,
    /** What an installed runtime leaves in the container, to look for when it is verified. */
    val checks: List<RuntimeCheck>,
    val addon: String? = null,
) {
    val bytes: Long get() = files.sumOf { it.size }
}

/**
 * A file or folder under drive C that must exist, or, when [registry] is given, a text the installer leaves in the
 * registry (such as the name of the product), with [path] only naming it for the player; a * in a part stands for any characters. [native]: it must be the
 * maker's file, not the one Wine brings under the same name. [bits] 64: only looked for in a 64-bit prefix.
 */
class RuntimeCheck(val path: String, val native: Boolean, val bits: Int = 0, val registry: String? = null)

/** What a container has of one runtime: not installed, installed, or an installer that ended with [code]. */
class RuntimeState(val installed: Boolean, val code: Int?)

/** What a Wine build says it wants as its Mono or Gecko: the package's name, version and checksum. */
class AddonOffer(val kind: String, val file: String, val version: String, val sha: String?, val bits: Int)

object Runtimes {
    /** What the installers say when they did their work, or when there was nothing to do. */
    private val OK = setOf(0, 1638, 1641, 3010)
    private const val MAX_BYTES = 200L shl 20

    private var cached: Pair<String, List<WindowsRuntime>>? = null

    /** The catalog and the folder inside the container, as Wine names it. */
    @Synchronized
    private fun load(context: Context): Pair<String, List<WindowsRuntime>> = cached ?: run {
        val root = JSONObject(context.assets.open("runtimes.json").bufferedReader().use { it.readText() })
        val list = root.getJSONArray("runtimes")
        (root.getString("dir") to (0 until list.length()).map { i ->
            val r = list.getJSONObject(i)
            WindowsRuntime(
                r.getString("id"), r.getString("group"), r.getString("name"), r.getString("vendor"), r.optString("detail"),
                r.getJSONArray("files").objects().map {
                    RuntimeFile(it.getString("name"), it.getString("url"), it.optString("sha256").ifEmpty { null }, it.optLong("size"), it.optString("unzip").ifEmpty { null }, it.optInt("bits"))
                },
                r.getJSONArray("commands").let { commands ->
                    (0 until commands.length()).map { c ->
                        commands.optJSONObject(c)?.let { RuntimeCommand(it.getString("run"), it.optInt("bits")) } ?: RuntimeCommand(commands.getString(c))
                    }
                },
                r.getJSONArray("checks").objects().map { RuntimeCheck(it.optString("path"), it.optBoolean("native"), it.optInt("bits"), it.optString("registry").ifEmpty { null }) },
                r.optString("addon").ifEmpty { null },
            )
        }).also { cached = it }
    }

    private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

    /**
     * The runtimes that fit [container]: for the bits of its prefix, and with Mono and Gecko as the Wine build it uses
     * asks for them. One whose build says nothing about it is left out.
     */
    fun forContainer(context: Context, container: Container): List<WindowsRuntime> {
        val drive = File(container.rootDir, ".wine/drive_c")
        // a prefix that has a system folder and no 32-bit one beside it is a 32-bit prefix; one not made yet is 64-bit
        val win64 = !(File(drive, "windows/system32").isDirectory && !File(drive, "windows/syswow64").isDirectory)
        val offers by lazy { addonOffers(buildOf(context, container)) }
        return load(context).second.mapNotNull { fit(it, win64) { offers } }
    }

    /** The folder of the Wine or Proton build [container] runs on, or null. */
    private fun buildOf(context: Context, container: Container): File? = try {
        val contents = ContentsManager(context).apply { syncContents() }
        WineInfo.fromIdentifier(context, contents, container.wineVersion).path?.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isDirectory }
    } catch (e: Exception) {
        null
    }

    private fun fit(runtime: WindowsRuntime, win64: Boolean, offers: () -> List<AddonOffer>): WindowsRuntime? {
        val base = if (runtime.addon != null) addon(runtime, offers()) ?: return null else runtime
        return WindowsRuntime(
            base.id, base.group, base.name, base.vendor, base.detail,
            base.files.filter { win64 || it.bits != 64 },
            base.commands.filter { win64 || it.bits != 64 },
            base.checks.filter { win64 || it.bits != 64 }.map {
                // a 32-bit prefix keeps its 32-bit files where a 64-bit one keeps its 64-bit files
                if (win64) it else RuntimeCheck(it.path.replace("windows/syswow64", "windows/system32").replace("Program Files (x86)", "Program Files"), it.native, 0, it.registry)
            },
            base.addon,
        )
    }

    /** [runtime] (Mono or Gecko) made to the package the build asks for. */
    private fun addon(runtime: WindowsRuntime, offers: List<AddonOffer>): WindowsRuntime? {
        val mine = offers.filter { it.kind == runtime.addon }
        val first = mine.firstOrNull() ?: return null
        fun file(offer: AddonOffer, bits: Int) = RuntimeFile(
            offer.file, "https://dl.winehq.org/wine/wine-${offer.kind}/${offer.version}/${offer.file}", offer.sha, 0, null, bits, msi = true,
        )
        val files = ArrayList<RuntimeFile>()
        val checks = ArrayList<RuntimeCheck>()
        if (runtime.addon == "mono") {
            files += file(first, 0)
            checks += RuntimeCheck("windows/mono/mono-2.0/lib/mono/4.5/mscorlib.dll", false)
        } else {
            val x86 = mine.firstOrNull { it.bits == 32 } ?: first
            val x64 = mine.firstOrNull { it.bits == 64 }
                // the 32-bit offer names the 64-bit package by its name too; it comes without a checksum then
                ?: AddonOffer("gecko", x86.file.replace("x86.msi", "x86_64.msi"), x86.version, null, 64)
            files += file(x86, 0)
            files += file(x64, 64)
            checks += RuntimeCheck("windows/syswow64/gecko/${x86.version}/wine_gecko/*.dll", false)
            checks += RuntimeCheck("windows/system32/gecko/${x86.version}/wine_gecko/*.dll", false, 64)
        }
        return WindowsRuntime(
            runtime.id, runtime.group, runtime.name, runtime.vendor, "Version ${first.version}. ${runtime.detail}",
            files, files.map { RuntimeCommand("start /wait \"\" msiexec /i \"{dir}\\${it.name}\" /qn", it.bits) }, checks, runtime.addon,
        )
    }

    private val ADDON = Regex("wine[-_](mono|gecko)[-_]([0-9][0-9.]*[0-9])(?:-(x86_64|x86))?\\.msi")
    private val DIGEST = Regex("(?<![0-9a-fA-F])(?:[0-9a-fA-F]{64}|[0-9a-fA-F]{40})(?![0-9a-fA-F])")

    /**
     * What the build wants as Mono and Gecko. Wine keeps the package's name and checksum in its add-on installer
     * (appwiz.cpl), once for each kind of build it has, so this reads the files and asks nothing of the network.
     */
    fun addonOffers(build: File?): List<AddonOffer> {
        build ?: return emptyList()
        val found = ArrayList<AddonOffer>()
        build.walkTopDown().maxDepth(5).filter { it.isFile && it.name.startsWith("appwiz.cpl") && it.length() > 4096 }.forEach { file ->
            // the names are UTF-16 in a Windows module and plain in an older Unix one: without the zero bytes, both read the same
            val plain = String(file.readBytes().filter { it != 0.toByte() }.toByteArray(), Charsets.ISO_8859_1)
            for (match in ADDON.findAll(plain)) {
                val digest = DIGEST.find(plain, match.range.last + 1)?.takeIf { it.range.first - match.range.last < 400 }?.value?.lowercase()
                val bits = if (match.groupValues[1] == "mono") 0 else if (match.groupValues[3] == "x86_64") 64 else 32
                val offer = AddonOffer(match.groupValues[1], match.value, match.groupValues[2], digest, bits)
                if (found.none { it.kind == offer.kind && it.bits == offer.bits }) found += offer
            }
        }
        return found
    }

    /** Where the container keeps the installers and the notes of how they ended. */
    fun folder(container: Container) = File(container.rootDir, ".wine/drive_c/ProgramData/Orion/runtimes")

    fun state(container: Container, runtime: WindowsRuntime): RuntimeState {
        val code = File(folder(container), "done/${runtime.id}").takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()
            ?: return RuntimeState(false, null)
        return RuntimeState(code in OK, code)
    }

    /**
     * Looks for what [runtime] leaves behind. Returns what is missing, or has been put back to Wine's own file; empty
     * when all is there. The installer's own note says it ended well; this says the files are still there.
     */
    fun verify(container: Container, runtime: WindowsRuntime): List<String> {
        val drive = File(container.rootDir, ".wine/drive_c")
        val missing = ArrayList<String>()
        for (check in runtime.checks) {
            if (check.registry != null) {
                if (!inRegistry(container, check.registry)) missing += check.path.ifEmpty { check.registry }
                continue
            }
            val file = find(drive, check.path.split('/'))
            // a * names no file the player knows: the folder it is in does
            val name = check.path.split('/').let { if ('*' in it.last() && it.size > 1) it[it.size - 2] else it.last() }
            if (file == null) missing += name
            else if (check.native && !isVendors(file)) missing += "$name (Wine's own is in its place)"
        }
        return missing
    }

    /** Whether the machine's registry file has [text] in it; Wine writes it to disk when a session ends. */
    private fun inRegistry(container: Container, text: String): Boolean {
        val file = File(container.rootDir, ".wine/system.reg")
        return file.isFile && file.useLines(Charsets.ISO_8859_1) { lines -> lines.any { it.contains(text, ignoreCase = true) } }
    }

    /** The entry [parts] lead to, found whatever the letter case, or null. */
    private fun find(from: File, parts: List<String>): File? {
        if (parts.isEmpty()) return from
        val names = from.list() ?: return null
        val part = parts.first()
        val rx = if ('*' in part) Regex(part.split('*').joinToString(".*") { Regex.escape(it) }, RegexOption.IGNORE_CASE) else null
        for (name in names) {
            if (if (rx != null) !rx.matches(name) else !name.equals(part, true)) continue
            // Several names can fit a *, and only some of them lead on: try each.
            find(File(from, name), parts.drop(1))?.let { return it }
        }
        return null
    }

    /** A DLL that Wine builds names Wine in its version information (it also quotes Microsoft); the maker's never does. */
    private fun isVendors(file: File): Boolean = indexOf(file.readBytes(), "Wine".toByteArray(Charsets.UTF_16LE)) < 0

    private fun indexOf(data: ByteArray, part: ByteArray): Int {
        outer@ for (i in 0..data.size - part.size) {
            if (data[i] != part[0]) continue
            for (j in 1 until part.size) if (data[i + j] != part[j]) continue@outer
            return i
        }
        return -1
    }

    /** The installers and the batch file are not needed after a run; the notes stay. */
    fun clean(container: Container) {
        folder(container).listFiles()?.filter { it.name != "done" }?.forEach { it.deleteRecursively() }
    }

    /**
     * Brings the files of [runtime] into the container. Returns why it could not, or null. Call off the main thread.
     * [progress] is called with what is done and what is expected of all the files; it may throw to stop the download.
     */
    fun fetch(context: Context, container: Container, runtime: WindowsRuntime, progress: (Long, Long) -> Unit): String? {
        val folder = folder(container).apply { mkdirs() }
        var total = runtime.bytes
        var before = 0L
        try {
            for (file in runtime.files) {
                val target = File(folder, file.name)
                var size = file.size
                if (!target.isFile || target.length() == 0L) {
                    size = download(file, target, { known -> if (file.size == 0L) { size = known; total += known } }) { done -> progress(before + done, total) }
                } else if (size == 0L) {
                    size = target.length()
                    total += size
                }
                if (file.unzip != null) {
                    unzip(target, file.unzip, File(folder, file.unzip))
                    target.delete()
                }
                before += size
            }
        } catch (e: IOException) {
            return explain(e, runtime.vendor)
        } catch (e: RuntimeException) {
            // a stop is not a failure: it goes on to whoever asked for it
            if (e is java.util.concurrent.CancellationException) throw e
            return "The download did not work"
        }
        return null
    }

    /** What went wrong on the way to the maker's server, in words a player can act on. */
    private fun explain(e: IOException, vendor: String): String = when (e) {
        is UnknownHostException -> "Orion could not reach $vendor's server. Check the internet connection and try again"
        is SocketTimeoutException -> "$vendor's server took too long to answer. Try again"
        is SSLException -> "The connection to $vendor's server could not be made safely, so nothing was downloaded"
        is SocketException -> "The connection to $vendor's server dropped. Check the internet connection and try again"
        else -> e.message?.takeIf { it.isNotBlank() } ?: "The download did not work"
    }

    /** Downloads [file] to [target]; returns its size. [known] hears the size the server states, [progress] what is done. */
    private fun download(file: RuntimeFile, target: File, known: (Long) -> Unit, progress: (Long) -> Unit): Long {
        val part = File(target.path + ".part")
        var finished = false
        try {
            var address = file.url
            var connection: HttpURLConnection? = null
            // only https, also after a redirect: aka.ms sends the Visual C++ links on to Microsoft's download server
            for (hop in 0..5) {
                if (!address.startsWith("https://")) throw IOException("The server sent Orion to an address that is not secure")
                connection = (URL(address).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 15_000
                }
                if (connection.responseCode in 300..399) {
                    address = connection.getHeaderField("Location") ?: throw IOException("The server gave no address")
                    connection.disconnect()
                    continue
                }
                break
            }
            val answer = connection ?: throw IOException("No answer")
            if (answer.responseCode !in 200..299) throw IOException("The server answered ${answer.responseCode}")
            val stated = answer.contentLengthLong.coerceAtLeast(0)
            val expected = if (file.size > 0) file.size else stated
            if (file.size == 0L && stated > 0) known(stated)
            if (expected * 2 > target.parentFile!!.usableSpace) throw IOException("There is not enough free space")
            val digest = MessageDigest.getInstance(if (file.sha?.length == 40) "SHA-1" else "SHA-256")
            var done = 0L
            answer.inputStream.use { input ->
                part.outputStream().use { output ->
                    val block = ByteArray(1 shl 16)
                    while (true) {
                        val read = input.read(block)
                        if (read < 0) break
                        output.write(block, 0, read)
                        digest.update(block, 0, read)
                        done += read
                        if (done > MAX_BYTES) throw IOException("The file is far bigger than it should be")
                        progress(done)
                    }
                }
            }
            answer.disconnect()
            if (stated > 0 && done != stated) throw IOException("The download stopped early")
            val sum = digest.digest().joinToString("") { "%02x".format(it) }
            val good = if (file.sha != null) sum.equals(file.sha, true) else part.inputStream().use { starts(it, if (file.msi) MSI else EXE) }
            if (!good) throw IOException("${file.name} is not the file Orion expected, so it was not used")
            if (!part.renameTo(target)) throw IOException("The file could not be saved")
            finished = true
            return done
        } finally {
            // a download that ended any other way leaves nothing behind, a stop included
            if (!finished) part.delete()
        }
    }

    private val EXE = byteArrayOf('M'.code.toByte(), 'Z'.code.toByte())
    private val MSI = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte())

    private fun starts(input: java.io.InputStream, head: ByteArray) = head.all { input.read() == (it.toInt() and 0xFF) }

    private fun unzip(zip: File, entry: String, target: File) {
        ZipInputStream(zip.inputStream().buffered()).use { input ->
            while (true) {
                val next = input.nextEntry ?: break
                if (next.name.substringAfterLast('/').equals(entry, true)) {
                    target.outputStream().use { input.copyTo(it) }
                    return
                }
            }
        }
        throw IOException("$entry is not in ${zip.name}")
    }

    /** Writes the batch file that installs [runtimes] one after the other; the session runs it. */
    fun script(context: Context, container: Container, runtimes: List<WindowsRuntime>) {
        val dir = load(context).first
        val text = StringBuilder("@echo off\r\nmkdir \"$dir\\done\" 2>nul\r\n")
        for (runtime in runtimes) {
            // the old note goes only now, when the install is going to run and write a new one
            File(folder(container), "done/${runtime.id}").delete()
            text.append("echo Installing ${runtime.name}\r\nset RC=0\r\n")
            for (command in runtime.commands) {
                text.append(command.run.replace("{dir}", dir)).append("\r\n")
                // the worst answer of the installers of one runtime is what is kept
                text.append("set LAST=%errorlevel%\r\n")
                text.append("if not %LAST%==0 if not %LAST%==1638 if not %LAST%==1641 if not %LAST%==3010 set RC=%LAST%\r\n")
            }
            text.append("> \"$dir\\done\\${runtime.id}\" echo %RC%\r\n")
        }
        // the desktop would stay up after the last installer; ending it ends the session
        text.append("taskkill /f /im explorer.exe\r\n")
        File(folder(container), "install.cmd").writeText(text.toString())
    }

    /** The command the session runs in place of a program. */
    const val SESSION_COMMAND = "cmd /c C:\\ProgramData\\Orion\\runtimes\\install.cmd"
}
