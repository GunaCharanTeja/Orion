// Valve's client files for the dock, fetched from Valve's own update server and checked against fixed sizes and
// SHA-256 sums. None of them ships with Orion. The pins and registry values follow BCD (thebcd69/bcd-games, GPL-3.0).
package com.orion.emu.steam

import android.content.Context
import android.system.Os
import com.orion.emu.container.Container
import com.orion.emu.core.FileUtils
import com.orion.emu.core.WineRegistryEditor
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

class SteamClientFiles(context: Context) {

    private class Part(val file: String, val bytes: Long, val sha256: String)

    private val app = context.applicationContext

    /** Valve's client and the games, once for all containers; each container reaches it through a link. */
    val root = File(app.filesDir, "steam/client")
    val steamApps = File(root, "steamapps")
    val common = File(steamApps, "common")

    private val marker = File(root, ".orion-client")

    fun ready(): Boolean = marker.isFile && marker.readText().trim() == BUILD && File(root, "steamclient64.dll").isFile && File(root, "steam.exe").isFile

    val downloadBytes: Long get() = PARTS.sumOf { it.bytes }

    /** Fetches, checks and unpacks the client; games already installed beside it stay. Blocks. */
    fun install(progress: (Float) -> Unit, cancelled: () -> Boolean = { false }) {
        if (ready()) return
        val stage = File(app.cacheDir, "steam-client")
        val files = File(stage, "files").apply { deleteRecursively() }
        check(stage.isDirectory || stage.mkdirs()) { "no room to unpack Valve's client" }
        try {
            var done = 0L
            val seen = HashSet<String>()
            for (part in PARTS) {
                val archive = File(stage, part.file)
                // a package that came whole on an earlier try is not fetched again
                if (archive.length() != part.bytes || hash(archive) != part.sha256) {
                    fetch(part, archive, cancelled) { progress((done + it).toFloat() / downloadBytes * 0.9f) }
                }
                unpack(archive, files, seen)
                done += part.bytes
            }
            check(hash(File(files, "steamclient64.dll")) == CLIENT_SHA256 && File(files, "steam.exe").isFile) { "Valve's client did not pass the check" }
            root.mkdirs()
            marker.delete()
            move(files, root)
            marker.writeText(BUILD)
            stage.deleteRecursively()
            progress(1f)
        } finally {
            files.deleteRecursively()
        }
    }

    private fun move(from: File, to: File) {
        for (file in from.listFiles().orEmpty()) {
            val target = File(to, file.name)
            if (file.isDirectory) {
                check(target.isDirectory || target.mkdirs()) { "could not write ${target.name}" }
                move(file, target)
            } else {
                target.delete()
                if (!file.renameTo(target)) file.copyTo(target, overwrite = true)
            }
        }
    }

    private fun fetch(part: Part, target: File, cancelled: () -> Boolean, progress: (Long) -> Unit) {
        val connection = URL(ORIGIN + part.file).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 20_000
        connection.readTimeout = 60_000
        try {
            if (connection.responseCode != 200) throw IOException("Valve's server answered ${connection.responseCode}")
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        if (cancelled()) throw InterruptedException()
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > part.bytes) throw IOException("Valve's file is larger than expected")
                        digest.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                        progress(total)
                    }
                }
            }
            if (total != part.bytes || hex(digest.digest()) != part.sha256) throw IOException("a download from Valve did not pass the check")
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Where the zip proper begins. Valve puts a few bytes of its own in front, which [ZipInputStream] does not look past:
     * it reports no files at all.
     */
    private fun zipStart(archive: File): Long {
        val head = ByteArray(4096)
        val read = archive.inputStream().use { it.read(head) }
        val at = (0..read - 4).firstOrNull {
            head[it] == 'P'.code.toByte() && head[it + 1] == 'K'.code.toByte() && head[it + 2] == 3.toByte() && head[it + 3] == 4.toByte()
        }
        return at?.toLong() ?: throw IOException("Valve's package is not a zip")
    }

    /** Valve's Windows packages name their files with backslashes. */
    private fun unpack(archive: File, into: File, seen: HashSet<String>) {
        var total = 0L
        val before = seen.size
        val input = archive.inputStream()
        input.channel.position(zipStart(archive))
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val raw = entry.name.replace('\\', '/')
                if (raw.endsWith("/")) continue
                val name = SteamData.relativeFile(raw)
                check(name != null && name == raw && seen.add(name.lowercase())) { "unexpected file in Valve's package" }
                val file = File(into, name)
                file.parentFile?.mkdirs()
                file.outputStream().use { total += zip.copyTo(it) }
                check(total <= 512L * 1024 * 1024) { "Valve's package is larger than expected" }
            }
        }
        check(seen.size > before) { "Valve's package held no files" }
    }

    // ---------------------------------------------------------------- a container

    /** Gives a container the client: the folder (as a link), Steam's registry entries and the dock. */
    fun prepare(container: Container) {
        check(ready()) { "Valve's client files are not installed yet" }
        val drive = File(container.rootDir, ".wine/drive_c")
        val programs = File(drive, "Program Files (x86)").apply { mkdirs() }
        link(File(programs, "Steam"))
        common.mkdirs()

        WineRegistryEditor(File(container.rootDir, ".wine/system.reg")).use { registry ->
            for (key in listOf("Software\\Valve\\Steam", "Software\\Wow6432Node\\Valve\\Steam")) registry.setStringValue(key, "InstallPath", WINDOWS_ROOT)
        }
        WineRegistryEditor(File(container.rootDir, ".wine/user.reg")).use { registry ->
            registry.setStringValue("Software\\Valve\\Steam", "SteamPath", WINDOWS_ROOT)
            registry.setStringValue("Software\\Valve\\Steam", "SteamExe", "$WINDOWS_ROOT\\steam.exe")
            registry.setStringValue("Software\\Valve\\Steam\\ActiveProcess", "SteamClientDll", "$WINDOWS_ROOT\\steamclient.dll")
            registry.setStringValue("Software\\Valve\\Steam\\ActiveProcess", "SteamClientDll64", "$WINDOWS_ROOT\\steamclient64.dll")
        }

        val system = File(drive, "windows/system32").apply { mkdirs() }
        val host = File(system, HOST_NAME)
        val part = File(system, "$HOST_NAME.part")
        app.assets.open("steam/$HOST_NAME").use { input -> part.outputStream().use { input.copyTo(it) } }
        host.delete()
        check(part.renameTo(host)) { "the dock could not be put into the container" }
    }

    private fun link(place: File) {
        if (FileUtils.isSymlink(place)) {
            if (runCatching { Os.readlink(place.path) }.getOrNull() == root.path) return
            check(place.delete()) { "an old Steam link could not be replaced" }
        } else if (place.exists()) {
            // a Steam the user installed into this container by hand is theirs
            check(place.isDirectory && place.list().isNullOrEmpty() && place.delete()) {
                "This container already has its own Steam in Program Files. Move the game to another container."
            }
        }
        Os.symlink(root.path, place.path)
    }

    companion object {
        const val WINDOWS_ROOT = "C:\\Program Files (x86)\\Steam"
        const val HOST_NAME = "dockhost.exe"
        private const val ORIGIN = "https://client-update.akamai.steamstatic.com/"

        /** January 2026, a client build the dock knows. */
        private const val BUILD = "202601"
        private const val CLIENT_SHA256 = "71b391fe9f3e2006cbc81a5c75eef3eb4186012deabfdb2c8b7e8d4850ecf640"
        private val PARTS = listOf(
            Part("bins_win32.zip.23e34a6d4b10596a44561a5100dac5585d2517da", 59_544_006, "8b712b2a3412a9066b7725f4e1c5cef9a7ca5b187b6585a5b92d25d09df0ba62"),
            Part("bins_win64_win32.zip.f29d67dc38a4be027f1734802697c668621a6da1", 10_509_550, "345f6e4bdc19b27ae53bf752c21e2d894e0e899d94823222fb426e890d1226b5"),
            Part("steam_win32.zip.3e96965d109fc2d4cc14206b2fc4ec960a746ed3", 2_307_664, "1369615c795b60de822876b4dc4042186cf58d0dc8f63ea1371167f667e16925"),
        )

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

        private fun hash(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return hex(digest.digest())
        }
    }
}
