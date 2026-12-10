// Epic's cloud saves ("savesync"): a save is a snapshot, a manifest that names the files and the 1 MiB chunks they are made of, as for a game's
// own files. This file is the part with no Android in it, so that it can be tested on a PC: addresses, the listing, where a save lies on the
// phone, and the making of chunk files and of the manifest. The wire format was studied from GameNative (GPL-3.0) and DroidDeck; the code is
// Orion's own.
package com.orion.emu.epic

import com.orion.emu.steam.CloudFiles
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import org.json.JSONArray
import org.json.JSONObject

/** One entry of the cloud's listing: [path] below the game's folder, the time it was written (seconds since 1970) and the address to read it. */
class EpicCloudEntry(val path: String, val modified: Long, val readLink: String)

/** What Epic's catalog says about where a game keeps its saves: the folder (a template) and the lists of names to include and to leave out. */
class EpicSaveSetup(val folder: String, val include: List<String>, val exclude: List<String>)

/** A file's description for a new snapshot: its place in the chunks of the snapshot. */
class EpicSavePart(val guid: EpicGuid, val offset: Int, val size: Int)

class EpicSaveEntry(val name: String, val sha1: ByteArray, val parts: List<EpicSavePart>)

/** The chunk list entry of a snapshot. */
class EpicSaveChunk(val guid: EpicGuid, val rolling: Long, val sha1: ByteArray, val group: Int, val window: Int, val fileSize: Int)

/** A snapshot ready to send: the manifest and the chunk files that are new, each under the name the cloud stores it by. */
class EpicSnapshot(val manifestName: String, val manifest: ByteArray, val chunks: Map<String, ByteArray>)

object EpicCloud {
    const val HOST = "datastorage-public-service-liveegs.live.use1a.on.epicgames.com"

    /** The size of a chunk of a save. A save is far smaller than a game, so a chunk often holds several files. */
    const val CHUNK = 1 shl 20

    /** What Orion reads or sends as one save file at most, and in all. */
    const val LARGEST = 64L shl 20
    const val LARGEST_ALL = 256L shl 20

    private const val LEVEL = 18
    private val FORMAT = DateTimeFormatter.ofPattern("yyyy.MM.dd-HH.mm.ss").withZone(ZoneOffset.UTC)

    private fun word(text: String, most: Int) = text.length in 1..most && text.all { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }

    fun validAccount(id: String) = word(id, 64)
    fun validApp(name: String) = EpicCatalog.validAppName(name)

    private fun encode(text: String) = URLEncoder.encode(text, "UTF-8").replace("+", "%20")

    /** The folder of a game's saves in the cloud, or null for an id that does not look like Epic's. */
    fun base(account: String, app: String): String? =
        if (validAccount(account) && validApp(app)) "https://$HOST/api/v1/access/egstore/savesync/${encode(account)}/${encode(app)}/" else null

    fun listUrl(account: String, app: String, manifestsOnly: Boolean): String? = base(account, app)?.let { it + if (manifestsOnly) "manifests/" else "" }

    /** A name as the cloud echoes it, without the folder of the account and the game that some answers put in front. */
    fun relative(key: String, app: String): String {
        val marker = "/$app/"
        val at = key.indexOf(marker)
        if (at >= 0) return key.substring(at + marker.length)
        return key.removePrefix("$app/")
    }

    /** Whether an address that Epic sent for a file is one to open: https, no credentials in it. */
    fun safeLink(link: String): Boolean {
        val uri = runCatching { java.net.URI(link) }.getOrNull() ?: return false
        return uri.scheme == "https" && uri.host != null && uri.userInfo == null
    }

    fun time(text: String): Long = runCatching { Instant.parse(text).epochSecond }.getOrDefault(0L)

    /** The entries of a listing; the ones with no usable address are left out. */
    fun parseListing(reply: String, app: String): List<EpicCloudEntry> {
        val files = runCatching { JSONObject(reply).optJSONObject("files") }.getOrNull() ?: return emptyList()
        val out = ArrayList<EpicCloudEntry>()
        for (key in files.keys()) {
            val f = files.optJSONObject(key) ?: continue
            val link = f.optString("readLink")
            val name = relative(key, app)
            if (name.isEmpty() || !safeLink(link)) continue
            out += EpicCloudEntry(name, time(f.optString("lastModified")), link)
        }
        return out
    }

    /** The newest manifest of a listing. */
    fun latestManifest(list: List<EpicCloudEntry>): EpicCloudEntry? =
        list.filter { it.path.endsWith(".manifest") && it.path.startsWith("manifests/") }.maxWithOrNull(compareBy({ it.modified }, { it.path }))

    fun linksBody(paths: List<String>): String = JSONObject().put("files", JSONArray(paths)).toString()

    /** The addresses in an answer to a request for links, by the name asked for. [field] is "readLink" or "writeLink". */
    fun parseLinks(reply: String, app: String, field: String): Map<String, String> {
        val files = runCatching { JSONObject(reply).optJSONObject("files") }.getOrNull() ?: return emptyMap()
        val out = HashMap<String, String>()
        for (key in files.keys()) {
            val link = files.optJSONObject(key)?.optString(field).orEmpty()
            if (safeLink(link)) out[relative(key, app)] = link
        }
        return out
    }

    /** The save folder and its lists from the catalog entry of the game; null when the game has no cloud saves. */
    fun parseSetup(entry: JSONObject): EpicSaveSetup? {
        val attributes = entry.optJSONObject("customAttributes") ?: return null
        fun attribute(name: String) = attributes.optJSONObject(name)?.optString("value")?.trim().orEmpty()
        val folder = attribute("CloudSaveFolder")
        if (folder.isEmpty() || folder.length > 500) return null
        fun list(text: String) = text.split(';', ',', '|').map { it.trim() }.filter { it.isNotEmpty() && it.length <= 200 }.take(64)
        return EpicSaveSetup(folder, list(attribute("CloudIncludeList")), list(attribute("CloudExcludeList")))
    }

    /** Whether a path below the save folder is one the game's lists let through. A pattern may hold * and ? and, with no slash in it, matches the file name alone. */
    fun wanted(path: String, setup: EpicSaveSetup): Boolean {
        fun matches(pattern: String): Boolean {
            val p = pattern.replace('\\', '/').trim('/')
            val subject = if ('/' in p) path else path.substringAfterLast('/')
            val regex = buildString {
                var i = 0
                while (i < p.length) {
                    val c = p[i]
                    if (c == '*') {
                        if (i + 1 < p.length && p[i + 1] == '*') { append(".*"); i++ } else if ('/' in p) append("[^/]*") else append(".*")
                    } else if (c == '?') append('.') else append(Regex.escape(c.toString()))
                    i++
                }
            }
            return Regex(regex, RegexOption.IGNORE_CASE).matches(subject)
        }
        if (setup.include.isNotEmpty() && setup.include.none(::matches)) return false
        if (setup.exclude.any(::matches)) return false
        return true
    }

    private val FOLDERS = mapOf(
        "{appdata}" to listOf("AppData", "Local"), "{localappdata}" to listOf("AppData", "Local"), "{roamingappdata}" to listOf("AppData", "Roaming"),
        "{userdir}" to listOf("Documents"), "{usersavedgames}" to listOf("Saved Games"), "{userprofile}" to emptyList(),
    )

    /**
     * Where a save folder lies on the phone. It starts with a variable that is a folder of the container's Windows user (or the game's install
     * folder); {EpicID} and {AppName} may stand anywhere. A ".." may climb out of AppData/Local, as Epic's templates do, but never out of the
     * user's folder (or the install folder). Null for a template Orion does not understand.
     */
    fun place(template: String, install: File?, user: File, account: String, app: String): File? {
        if (!validAccount(account) || !validApp(app)) return null
        var text = template.replace('\\', '/').trim()
        text = Regex("\\{epicid}", RegexOption.IGNORE_CASE).replace(text) { account }
        text = Regex("\\{appname}", RegexOption.IGNORE_CASE).replace(text) { app }
        val head = Regex("^\\{(\\w+)}").find(text) ?: return null
        val key = head.value.lowercase()
        val base: File
        val stack = ArrayList<String>()
        if (key == "{installdir}") base = install ?: return null
        else {
            base = user
            stack += FOLDERS[key] ?: return null
        }
        for (part in text.removePrefix(head.value).split('/')) {
            when {
                part.isEmpty() || part == "." -> Unit
                part == ".." -> if (stack.isEmpty()) return null else stack.removeAt(stack.lastIndex)
                ':' in part || '\u0000' in part || '{' in part || '}' in part -> return null
                else -> stack += part
            }
        }
        return CloudFiles.below(base, stack)
    }

    // ---------------------------------------------------------------- making a snapshot

    /** Epic's rolling hash of a chunk: a CRC-64 table (polynomial 0xC96C5795D7870F42) folded with a rotate. */
    fun rollingHash(data: ByteArray): Long {
        var h = 0L
        for (b in data) h = ((h shl 1) or (h ushr 63)) xor TABLE[b.toInt() and 0xff]
        return h
    }

    private val TABLE = LongArray(256) { seed ->
        var v = seed.toLong()
        repeat(8) { v = if (v and 1L != 0L) (v ushr 1) xor 0xC96C5795D7870F42uL.toLong() else v ushr 1 }
        v
    }

    private fun group(guid: EpicGuid): Int {
        val bytes = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt(guid.a).putInt(guid.b).putInt(guid.c).putInt(guid.d).array()
        return (CRC32().apply { update(bytes) }.value % 100).toInt()
    }

    private fun sha1(data: ByteArray) = MessageDigest.getInstance("SHA-1").digest(data)

    fun chunkName(chunk: EpicSaveChunk) = "ChunksV4/%02d/%016X_%s.chunk".format(chunk.group, chunk.rolling, chunk.guid.hex)

    /** A chunk file: Epic's 66-byte header (version 3) and the zlib-packed data. */
    fun chunkFile(guid: EpicGuid, rolling: Long, sha: ByteArray, data: ByteArray): ByteArray {
        val packed = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out, Deflater(Deflater.BEST_COMPRESSION)).use { it.write(data) } }.toByteArray()
        return ByteBuffer.allocate(66 + packed.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0xB1FE3AA2.toInt()).putInt(3).putInt(66).putInt(packed.size)
            .putInt(guid.a).putInt(guid.b).putInt(guid.c).putInt(guid.d)
            .putLong(rolling).put(1).put(sha).put(3).putInt(data.size).put(packed).array()
    }

    private fun fstring(out: ByteBuffer, text: String) {
        if (text.isEmpty()) { out.putInt(0); return }
        if (text.all { it.code < 128 }) {
            out.putInt(text.length + 1).put(text.toByteArray(Charsets.US_ASCII)).put(0)
        } else {
            out.putInt(-(text.length + 1)).put(text.toByteArray(Charsets.UTF_16LE)).put(0).put(0)
        }
    }

    private fun fstringSize(text: String) = if (text.isEmpty()) 4 else if (text.all { it.code < 128 }) 5 + text.length else 4 + 2 * (text.length + 1)

    /**
     * The manifest of a snapshot: [chunks] and [files] as they are listed, [folder] kept as the custom field the cloud save folder is. Header 41
     * bytes; the body is zlib-packed; its sections are meta, chunk list (columns), file list (columns) and custom fields.
     */
    fun manifest(app: String, account: String, version: String, folder: String, chunks: List<EpicSaveChunk>, files: List<EpicSaveEntry>): ByteArray {
        var size = 4096 + app.length + account.length + version.length + folder.length * 2
        size += chunks.size * (16 + 8 + 20 + 1 + 4 + 8) + 16
        for (f in files) size += fstringSize(f.name) + 4 + 20 + 1 + 4 + 4 + f.parts.size * 28 + 8
        val body = ByteBuffer.allocate(size + 64).order(ByteOrder.LITTLE_ENDIAN)

        var start = body.position()
        body.putInt(0).put(0).putInt(LEVEL).put(0).putInt(0)
        fstring(body, app + account); fstring(body, version); fstring(body, ""); fstring(body, "")
        body.putInt(0); fstring(body, ""); fstring(body, ""); fstring(body, "")
        body.putInt(start, body.position() - start)

        start = body.position()
        body.putInt(0).put(0).putInt(chunks.size)
        chunks.forEach { body.putInt(it.guid.a).putInt(it.guid.b).putInt(it.guid.c).putInt(it.guid.d) }
        chunks.forEach { body.putLong(it.rolling) }
        chunks.forEach { body.put(it.sha1) }
        chunks.forEach { body.put(it.group.toByte()) }
        chunks.forEach { body.putInt(it.window) }
        chunks.forEach { body.putLong(it.fileSize.toLong()) }
        body.putInt(start, body.position() - start)

        start = body.position()
        body.putInt(0).put(0).putInt(files.size)
        files.forEach { fstring(body, it.name) }
        files.forEach { fstring(body, "") }
        files.forEach { body.put(it.sha1) }
        files.forEach { body.put(0) }
        files.forEach { body.putInt(0) }
        files.forEach { f ->
            body.putInt(f.parts.size)
            f.parts.forEach { p -> body.putInt(28).putInt(p.guid.a).putInt(p.guid.b).putInt(p.guid.c).putInt(p.guid.d).putInt(p.offset).putInt(p.size) }
        }
        body.putInt(start, body.position() - start)

        start = body.position()
        body.putInt(0).put(0).putInt(1)
        fstring(body, "CloudSaveFolder"); fstring(body, folder)
        body.putInt(start, body.position() - start)

        val plain = body.array().copyOf(body.position())
        val packed = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(plain) } }.toByteArray()
        return ByteBuffer.allocate(41 + packed.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x44BEC00C).putInt(41).putInt(plain.size).putInt(packed.size).put(sha1(plain)).put(1).putInt(LEVEL).put(packed).array()
    }

    /**
     * A snapshot of the cloud's save with changes: [kept] are files of the save [old] already holds that stay as they are (their chunks are
     * in the cloud already and are listed again); [added] are files new to it or replacing one, whose bytes are cut into new chunks.
     */
    fun snapshot(
        app: String, account: String, folder: String, old: EpicManifest?, kept: Set<String>, added: List<Pair<String, ByteArray>>,
        now: Instant = Instant.now(), random: SecureRandom = SecureRandom(),
    ): EpicSnapshot {
        val chunks = ArrayList<EpicSaveChunk>()
        val entries = ArrayList<EpicSaveEntry>()
        val chunkFiles = LinkedHashMap<String, ByteArray>()
        val inOld = HashMap<EpicGuid, EpicSaveChunk>()
        if (old != null) {
            for (file in old.files) {
                if (file.name !in kept) continue
                val parts = file.parts.map { p -> val c = old.chunks[p.chunk]; EpicSavePart(c.guid, p.offset.toInt(), p.size.toInt()) }
                entries += EpicSaveEntry(file.name, file.sha1, parts)
                for (p in file.parts) {
                    val c = old.chunks[p.chunk]
                    inOld.getOrPut(c.guid) { EpicSaveChunk(c.guid, c.rollingHash, c.sha1, c.group, c.window.toInt(), c.fileSize.toInt()) }
                }
            }
        }
        chunks += inOld.values

        var buffer = ByteArrayOutputStream()
        var guid = EpicGuid(random.nextInt(), random.nextInt(), random.nextInt(), random.nextInt())
        fun close() {
            if (buffer.size() == 0) return
            val data = buffer.toByteArray().copyOf(CHUNK)
            val rolling = rollingHash(data)
            val sha = sha1(data)
            val file = chunkFile(guid, rolling, sha, data)
            val chunk = EpicSaveChunk(guid, rolling, sha, group(guid), CHUNK, file.size)
            chunks += chunk
            chunkFiles[chunkName(chunk)] = file
            buffer = ByteArrayOutputStream()
            guid = EpicGuid(random.nextInt(), random.nextInt(), random.nextInt(), random.nextInt())
        }
        for ((name, data) in added.sortedBy { it.first.lowercase() }) {
            if (data.isEmpty()) continue
            val parts = ArrayList<EpicSavePart>()
            var at = 0
            while (at < data.size) {
                if (buffer.size() >= CHUNK) close()
                val room = minOf(CHUNK - buffer.size(), data.size - at)
                parts += EpicSavePart(guid, buffer.size(), room)
                buffer.write(data, at, room)
                at += room
            }
            entries += EpicSaveEntry(name, sha1(data), parts)
        }
        close()

        val stamp = FORMAT.format(now)
        return EpicSnapshot("manifests/$stamp.manifest", manifest(app, account, stamp, folder, chunks, entries.sortedBy { it.name.lowercase() }), chunkFiles)
    }
}
