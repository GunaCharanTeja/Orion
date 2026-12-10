package com.orion.emu.gog

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/** GOG's reply was not what Orion expects, or the game has no download Orion can read. [why] says which, for the person. */
class GogContentException(val why: String) : IOException(why)

/**
 * What a GOG game's download is: the newest public build of GOG's second content system, its build manifest (zlib JSON), the depots for
 * the game, the language and 64-bit (or neutral) builds, each depot's list of files made of chunks (zlib, checked by MD5 before and after
 * unpacking), and the secure links that serve the chunks. Pure: nothing here reads the network or the disk.
 *
 * The format is as GOG's own public manifests show it; it was studied from bcd-games (GPL-3.0, BCD) and the community gogapidocs.
 */
object GogContent {
    class Build(val id: String, val version: String, val link: String)

    class Depot(val manifest: String, val product: String, val languages: List<String>, val bitness: List<String>?, val size: Long, val packed: Long = 0)

    class BuildManifest(
        val baseProduct: String, val buildId: String, val installDirectory: String, val depots: List<Depot>, val dependencies: List<String>,
        /** The name of each product in the build (the game and its DLC), by product id. */
        val names: Map<String, String> = emptyMap(),
        /** The game's own client identity, for its cloud saves; empty when the build has none. */
        val clientId: String = "", val clientSecret: String = "",
    )

    class Chunk(val md5: String, val packedMd5: String, val size: Long, val packedSize: Long)

    /** A stretch of a file: `length` bytes of [chunk] (unpacked), from `chunkOffset`, at the file's `fileOffset`. */
    class Part(val chunk: Chunk, val chunkOffset: Long, val length: Long, val fileOffset: Long)

    class FileEntry(val path: String, val size: Long, val md5: String?, val product: String, val parts: List<Part>)

    class DepotFiles(val directories: List<String>, val files: List<FileEntry>, val skippedSupport: Int, val skippedLinks: Int)

    fun buildsUrl(id: String) = "https://content-system.gog.com/products/$id/os/windows/builds?generation=2"

    fun secureLinkUrl(id: String) = "https://content-system.gog.com/products/$id/secure_link?generation=2&_version=2&path=/"

    fun validHash(text: String) = text.length == 32 && text.all { it in '0'..'9' || it in 'a'..'f' }

    /** A depot manifest's address, on the host the build's own link uses (GOG's CDN). */
    fun depotUrl(hash: String, near: String): String {
        val host = if (GogAuth.trusted(near)) java.net.URI(near).host else "cdn.gog.com"
        return "https://$host/content-system/v2/meta/${hash.take(2)}/${hash.drop(2).take(2)}/$hash"
    }

    /**
     * A build link on a host outside GOG's own, read from cdn.gog.com instead (null when it is not a manifest link). GOG's list names the CDN
     * it picks for the player and in some regions that is not a gog.com host. A manifest is a file named by the MD5 of its bytes under
     * /content-system/v2/meta/<c0c1>/<c2c3>/<md5>, and every GOG CDN serves the same file under that path.
     */
    fun gogHostLink(link: String): String? {
        val uri = runCatching { java.net.URI(link) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        val parts = (uri.rawPath ?: return null).split('/')
        if (parts.size != 7 || parts[0].isNotEmpty() || parts[1] != "content-system" || parts[2] != "v2" || parts[3] != "meta") return null
        val hash = parts[6]
        if (!validHash(hash) || parts[4] != hash.take(2) || parts[5] != hash.drop(2).take(2)) return null
        return "https://cdn.gog.com/content-system/v2/meta/${parts[4]}/${parts[5]}/$hash"
    }

    /** The newest public generation-2 build (the list is newest first). */
    fun newestBuild(reply: String): Build {
        val items = runCatching { JSONObject(reply).getJSONArray("items") }.getOrNull() ?: throw GogContentException("GOG's list of builds was not what Orion expects.")
        var older = false
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (!item.isNull("branch") && item.has("branch")) continue
            val generation = item.optInt("generation", 0)
            if (generation == 1) { older = true; continue }
            if (generation != 2) continue
            val id = item.opt("build_id")?.toString().orEmpty()
            val given = item.optString("link")
            val link = if (GogAuth.trusted(given)) given else gogHostLink(given)
            if (!validId(id) || link == null) throw GogContentException("GOG's build entry was not what Orion expects.")
            return Build(id, item.optString("version_name").trim().take(80), link)
        }
        throw GogContentException(
            if (older) "This game only has GOG's older kind of download, which Orion does not read yet." else "GOG has no Windows download of this game.",
        )
    }

    private fun validId(id: String) = GogCatalog.validId(id)

    const val OWNED_URL = "https://embed.gog.com/user/data/games"

    /** The ids of everything the account owns (games and their DLC), from `{"owned":[...]}`. */
    fun parseOwned(reply: String): Set<String> {
        val array = runCatching { JSONObject(reply).getJSONArray("owned") }.getOrNull() ?: throw GogContentException("GOG's list of what the account owns was not what Orion expects.")
        return (0 until array.length()).mapNotNull { array.opt(it)?.toString()?.takeIf(::validId) }.toSet()
    }

    fun parseBuildManifest(reply: String): BuildManifest {
        val o = runCatching { JSONObject(reply) }.getOrNull() ?: throw GogContentException("GOG's build manifest was not what Orion expects.")
        val base = o.opt("baseProductId")?.toString().orEmpty()
        val depots = o.optJSONArray("depots")
        if (o.optInt("version") != 2 || !validId(base) || depots == null) throw GogContentException("GOG's build manifest was not what Orion expects.")
        val list = ArrayList<Depot>()
        for (i in 0 until depots.length()) {
            val d = depots.optJSONObject(i) ?: continue
            val hash = d.optString("manifest")
            val product = d.opt("productId")?.toString().orEmpty()
            if (!validHash(hash) || !validId(product)) throw GogContentException("GOG's build manifest was not what Orion expects.")
            list += Depot(hash, product, strings(d.optJSONArray("languages")).map { it.trim() }, d.optJSONArray("osBitness")?.let { strings(it) }, d.optLong("size", 0).coerceAtLeast(0), d.optLong("compressedSize", 0).coerceAtLeast(0))
        }
        val names = HashMap<String, String>()
        o.optJSONArray("products")?.let { products ->
            for (i in 0 until products.length()) {
                val p = products.optJSONObject(i) ?: continue
                val id = p.opt("productId")?.toString().orEmpty()
                val name = p.optString("name").trim()
                if (validId(id) && name.isNotEmpty()) names[id] = name.take(200)
            }
        }
        return BuildManifest(base, o.opt("buildId")?.toString().orEmpty(), o.optString("installDirectory"), list, strings(o.optJSONArray("dependencies")).filter { it.length <= 64 }, names, o.optString("clientId"), o.optString("clientSecret"))
    }

    private fun strings(a: JSONArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotEmpty() } }

    /**
     * The language to install: the device's first preferred language GOG offers (exactly, then by language and script, then by language
     * alone), else US English, else any English, else the first one offered. GOG writes "en-US", "zh-Hans" and sometimes "en".
     */
    fun language(offered: List<String>, preferred: List<String>): String {
        val have = offered.filter { it != "*" && it.isNotEmpty() }
        val first = have.firstOrNull() ?: return "*"
        fun pieces(code: String) = code.replace('_', '-').lowercase().split('-')
        for (wanted in preferred) {
            val w = pieces(wanted)
            val primary = w.firstOrNull() ?: continue
            have.firstOrNull { pieces(it) == w }?.let { return it }
            if (w.size >= 2) have.firstOrNull { pieces(it).take(2) == w.take(2) }?.let { return it }
            have.firstOrNull { pieces(it) == listOf(primary) }?.let { return it }
            have.firstOrNull { pieces(it).first() == primary }?.let { return it }
        }
        return have.firstOrNull { pieces(it) == listOf("en", "us") } ?: have.firstOrNull { pieces(it).first() == "en" } ?: first
    }

    /** The depots to install for [products]: the language's and the neutral ones, 64-bit when the build has them (else 32-bit), each manifest once. */
    fun depots(manifest: BuildManifest, products: Set<String>, language: String): List<Depot> {
        val mine = manifest.depots.filter { it.product in products }
        val bits = if (mine.any { it.bitness?.contains("64") == true }) "64" else "32"
        val seen = HashSet<String>()
        return mine.filter { d ->
            val languageOk = "*" in d.languages || d.languages.any { it.equals(language, ignoreCase = true) } || (language == "*" && d.languages.isEmpty())
            val bitsOk = d.bitness.isNullOrEmpty() || bits in d.bitness
            languageOk && bitsOk && seen.add(d.manifest)
        }
    }

    /**
     * A path from a depot, made safe: forward slashes, no empty, `.` or `..` part, nothing absolute, no drive letter, no NUL. Null when the
     * path is not one Orion will write.
     */
    fun safePath(listed: String): String? {
        val parts = listed.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty() || listed.startsWith("/") || listed.startsWith("\\")) return null
        if (parts.any { it == "." || it == ".." || it.contains('\u0000') || it.contains(':') }) return null
        return parts.joinToString("/")
    }

    /**
     * One depot manifest's files. Files flagged `support` (GOG's own setup and its helpers) and links are left out. A file listed without
     * chunks of its own is cut from the depot's small-files container.
     */
    fun parseDepot(reply: String, product: String): DepotFiles {
        val depot = runCatching { JSONObject(reply).getJSONObject("depot") }.getOrNull() ?: throw GogContentException("GOG's file list was not what Orion expects.")
        val items = depot.optJSONArray("items") ?: throw GogContentException("GOG's file list was not what Orion expects.")
        fun chunk(c: JSONObject): Chunk {
            val md5 = c.optString("md5")
            val packed = c.optString("compressedMd5")
            val size = c.optLong("size", -1)
            val packedSize = c.optLong("compressedSize", -1)
            if (!validHash(md5) || !validHash(packed) || size <= 0 || packedSize <= 0) throw GogContentException("GOG's file list was not what Orion expects.")
            return Chunk(md5, packed, size, packedSize)
        }
        // the small-files container: its chunks laid end to end
        val container = ArrayList<Pair<Chunk, Long>>()
        var containerSize = 0L
        depot.optJSONObject("smallFilesContainer")?.optJSONArray("chunks")?.let { chunks ->
            for (i in 0 until chunks.length()) {
                val made = chunk(chunks.getJSONObject(i))
                container += made to containerSize
                containerSize += made.size
            }
        }
        val directories = ArrayList<String>()
        val files = ArrayList<FileEntry>()
        var support = 0
        var links = 0
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val listed = item.optString("path")
            when (item.optString("type")) {
                "DepotDirectory" -> { safePath(listed)?.let { directories += it }; continue }
                "DepotLink" -> { links++; continue }
                "DepotFile" -> Unit
                else -> throw GogContentException("This game's download uses a part Orion does not read yet.")
            }
            val flags = strings(item.optJSONArray("flags"))
            if ("support" in flags) { support++; continue }
            val path = safePath(listed) ?: throw GogContentException("A file in this game's download has a name Orion will not write.")
            val own = item.optJSONArray("chunks")
            val md5 = item.optString("md5").takeIf { validHash(it) }
            if (own != null && own.length() > 0) {
                val parts = ArrayList<Part>()
                var offset = 0L
                for (k in 0 until own.length()) {
                    val c = chunk(own.getJSONObject(k))
                    parts += Part(c, 0, c.size, offset)
                    offset += c.size
                }
                files += FileEntry(path, offset, md5, product, parts)
                continue
            }
            val ref = item.optJSONObject("sfcRef")
            if (ref == null || container.isEmpty()) {
                // an empty file has no chunks and no reference
                if (ref == null && item.optLong("size", 0) == 0L) { files += FileEntry(path, 0, md5, product, emptyList()); continue }
                throw GogContentException("This game's download uses a part Orion does not read yet.")
            }
            val offset = ref.optLong("offset", -1)
            val size = ref.optLong("size", -1)
            if (offset < 0 || size < 0 || offset + size > containerSize) throw GogContentException("GOG's file list was not what Orion expects.")
            val parts = ArrayList<Part>()
            for ((index, held) in container.withIndex()) {
                val (c, start) = held
                val end = if (index + 1 < container.size) container[index + 1].second else containerSize
                val from = maxOf(offset, start)
                val to = minOf(offset + size, end)
                if (from < to) parts += Part(c, from - start, to - from, from - offset)
            }
            files += FileEntry(path, size, md5, product, parts)
        }
        return DepotFiles(directories, files, support, links)
    }

    class Endpoint(val format: String, val parameters: Map<String, String>, val priority: Int, val fallbackOnly: Boolean)

    class SecureLink(val endpoints: List<Endpoint>, val expires: Long)

    /** A product's secure link: its endpoints, preferred first (priority, fallback-only last), and when the link lapses. */
    fun parseSecureLink(reply: String, now: Long): SecureLink {
        val urls = runCatching { JSONObject(reply).getJSONArray("urls") }.getOrNull() ?: throw GogContentException("GOG's download link was not what Orion expects.")
        val endpoints = ArrayList<Endpoint>()
        var expires = now + 3_600_000
        for (i in 0 until urls.length()) {
            val item = urls.optJSONObject(i) ?: continue
            val format = item.optString("url_format").takeIf { it.isNotEmpty() } ?: continue
            val raw = item.optJSONObject("parameters") ?: continue
            val generations = item.optJSONArray("supports_generation")
            if (generations != null && (0 until generations.length()).none { generations.optInt(it) == 2 }) continue
            val parameters = HashMap<String, String>()
            raw.keys().forEach { k -> raw.opt(k)?.let { v -> if (v is String || v is Number) parameters[k] = v.toString() } }
            parameters["expires_at"]?.toDoubleOrNull()?.let { expires = minOf(expires, (it * 1000).toLong()) }
            endpoints += Endpoint(format, parameters, item.optInt("priority", 0), item.optBoolean("fallback_only", false))
        }
        if (endpoints.isEmpty()) throw GogContentException("GOG's download link was not what Orion expects.")
        val ordered = endpoints.withIndex().sortedWith(
            compareBy<IndexedValue<Endpoint>> { it.value.fallbackOnly }.thenByDescending { it.value.priority }.thenBy { it.index },
        ).map { it.value }
        return SecureLink(ordered, expires)
    }

    /** A chunk's address on one endpoint: its `path` parameter gains /<c0c1>/<c2c3>/<compressed MD5>, then every {parameter} is filled. https only. */
    fun chunkUrl(endpoint: Endpoint, locator: String): String? {
        if (!validHash(locator)) return null
        val parameters = HashMap(endpoint.parameters)
        parameters["path"] = (parameters["path"] ?: "") + "/${locator.take(2)}/${locator.drop(2).take(2)}/$locator"
        var text = endpoint.format
        for ((k, v) in parameters) text = text.replace("{$k}", v)
        if (text.contains('{') || !text.startsWith("https://")) return null
        return text.takeIf { runCatching { java.net.URI(it).host != null }.getOrDefault(false) }
    }

    /** The program that starts the game, from its `goggame-<id>.info` file: the primary play task. */
    class PlayTask(val path: String, val arguments: String, val workingDirectory: String?)

    fun playTask(info: String): PlayTask? {
        val tasks = runCatching { JSONObject(info).getJSONArray("playTasks") }.getOrNull() ?: return null
        var chosen: JSONObject? = null
        for (i in 0 until tasks.length()) {
            val t = tasks.optJSONObject(i) ?: continue
            if (t.optString("type", "FileTask") != "FileTask" || t.optString("path").isEmpty()) continue
            if (t.optBoolean("isPrimary", false)) { chosen = t; break }
            if (chosen == null && t.optString("category", "game") == "game") chosen = t
        }
        val t = chosen ?: return null
        val path = safePath(t.optString("path")) ?: return null
        return PlayTask(path, t.optString("arguments").trim(), t.optString("workingDir").takeIf { it.isNotEmpty() }?.let { safePath(it) })
    }
}
