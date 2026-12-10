// How GOG's cloud storage is spoken to follows GameNative (GPL-3.0) and heroic-gogdl notes; the code is Orion's own.
package com.orion.emu.gog

import android.content.Context
import com.orion.emu.library.CloudBackend
import com.orion.emu.library.CloudReport
import com.orion.emu.library.SaveFile
import com.orion.emu.library.SaveSide
import com.orion.emu.library.SaveState
import com.orion.emu.xenvironment.ImageFs
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * A GOG game's saves in GOG's cloud and on the phone. The game's own client identity (from its build) and the places its saves live (from
 * GOG's remote config) say what is looked at; the phone's side is those folders inside the game's container. Looking changes nothing;
 * fetching keeps a copy of each file it replaces and sending keeps a copy of what the cloud had. Nothing is deleted on either side.
 */
class GogCloudSaves(
    context: Context, private val product: String, private val installDir: File?, private val containerHome: File,
    private val session: GogSession = GogSession(GogAccount(context.applicationContext)),
) : CloudBackend {

    private val app = context.applicationContext
    private val kept = File(app.filesDir, "gog/cloud")
    private val preferences = app.getSharedPreferences("gog", Context.MODE_PRIVATE)

    override val store get() = "GOG"

    override var automatic: Boolean
        get() = preferences.getBoolean("cloud_auto_$product", false)
        set(value) = preferences.edit().putBoolean("cloud_auto_$product", value).apply()

    /** One place's folder on the phone and the name of its folder in the cloud. */
    private class Place(val folder: File, val name: String)

    /** Where one listed save lies, so that fetching and sending can find it again. */
    private class Target(val place: Place, val relative: String, val file: File)

    private class Setup(val clientId: String, val secret: String, val places: List<Place>)

    private val targets = HashMap<String, Target>()
    private val identity = GogIdentity(app, product, session)
    private var setup: Setup? = null

    private fun user() = File(containerHome, ".wine/drive_c/users/${ImageFs.USER}")

    // ------------------------------------------------------------------ what GOG says about the game

    private fun setup(): Setup {
        setup?.let { return it }
        val (clientId, secret) = identity.credentials()
        val cache = File(kept, "$product.places.json")
        var config: GogCloudConfig? = null
        runCatching {
            val o = JSONObject(cache.readText())
            if (System.currentTimeMillis() - o.getLong("at") < CONFIG_MS) {
                config = GogCloudConfig(true, o.getJSONArray("places").let { a -> (0 until a.length()).map { GogSaveLocation(a.getJSONObject(it).getString("n"), a.getJSONObject(it).getString("t")) } })
            }
        }
        if (config == null) {
            val found = GogCloud.parseConfig(String(session.open(GogCloud.configUrl(clientId), 1 shl 20)), clientId)
            if (!found.enabled) throw IOException("GOG keeps no cloud saves for this game.")
            config = found
            runCatching {
                kept.mkdirs()
                val places = JSONArray().also { a -> found.locations.forEach { a.put(JSONObject().put("n", it.name).put("t", it.template)) } }
                cache.writeText(JSONObject().put("at", System.currentTimeMillis()).put("places", places).toString())
            }
        }
        val places = config!!.locations.mapNotNull { loc ->
            GogCloud.place(loc.template, installDir, user())?.let { Place(it, loc.name) }
        }
        if (places.isEmpty()) throw IOException("Orion does not know where this game keeps its saves on the phone.")
        return Setup(clientId, secret, places).also { setup = it }
    }

    private fun token(setup: Setup): GogSession.GameToken = identity.token()

    // ------------------------------------------------------------------ what was last agreed

    private fun baselineFile(user: String) = File(kept, "$product.$user.agreed")

    /** For each file, what the phone's copy (plain MD5) and the cloud's (listed MD5) were when they last agreed. */
    private fun agreed(user: String): MutableMap<String, Pair<String, String>> = baselineFile(user).takeIf { it.isFile }?.readLines().orEmpty()
        .mapNotNull { line -> line.split('\t', limit = 3).takeIf { it.size == 3 }?.let { it[2].lowercase() to (it[0] to it[1]) } }.toMap().toMutableMap()

    private fun agree(user: String, files: Map<String, Pair<String, String>>) {
        if (files.isEmpty()) return
        val all = agreed(user)
        files.forEach { (name, sides) -> all[name.lowercase()] = sides }
        check(kept.isDirectory || kept.mkdirs()) { "no room to remember the saves" }
        baselineFile(user).writeText(all.entries.joinToString("\n") { "${it.value.first}\t${it.value.second}\t${it.key}" })
    }

    // ------------------------------------------------------------------ looking

    override suspend fun look(): CloudReport = withContext(Dispatchers.IO) {
        val setup = setup()
        val token = token(setup)
        val listing = String(call("GET", GogCloud.listUrl(token.userId, setup.clientId), token, limit = 16 shl 20, json = true))
        val before = agreed(token.userId)
        val files = ArrayList<SaveFile>()
        targets.clear()
        val seen = HashSet<String>()
        for (place in setup.places) {
            val cloud = GogCloud.parseListing(listing, place.name)
            val phone = walk(place.folder)
            val spelt = phone.keys.associateBy { it.lowercase() }
            for (remote in cloud) {
                val relative = if (place.name.isEmpty()) remote.name else remote.name.removePrefix(place.name + "/")
                val shown = if (place.name.isEmpty()) relative else "${place.name}/$relative"
                if (!seen.add(shown.lowercase())) continue
                val target = safe(place, relative) ?: continue
                val local = spelt[relative.lowercase()]?.let(phone::get) ?: target.takeIf { it.isFile }
                targets[shown] = Target(place, relative, local ?: target)
                val plain = local?.takeIf { it.length() <= GogCloud.LARGEST }?.let(GogCloud::md5)
                val base = before[shown.lowercase()]
                var same: Boolean? = null
                if (plain != null && local != null && GogCloud.gzippedMd5(local) == remote.hash) same = true
                // a file the two sides never agreed on: the cloud's bytes are compared (they are small), so that the same save packed by another client is not a quarrel
                if (plain != null && same == null && base == null && remote.bytes in 1..SMALL) {
                    same = runCatching { GogCloud.md5(download(setup, token, remote.name, remote.hash)) == plain }.getOrNull()
                }
                val state = GogCloud.state(plain, remote.hash, base, same)
                if (state == SaveState.SAME && plain != null && base?.first != plain) agree(token.userId, mapOf(shown to (plain to remote.hash)))
                files += SaveFile(shown, local ?: target, local?.let { side(it, plain) }, SaveSide(remote.hash, remote.bytes, remote.time), state)
            }
            for ((relative, file) in phone) {
                val shown = if (place.name.isEmpty()) relative else "${place.name}/$relative"
                if (!seen.add(shown.lowercase())) continue
                val plain = file.takeIf { it.length() <= GogCloud.LARGEST }?.let(GogCloud::md5) ?: continue
                targets[shown] = Target(place, relative, file)
                val state = GogCloud.state(plain, null, before[shown.lowercase()], null)
                files += SaveFile(shown, file, side(file, plain), null, state)
            }
        }
        CloudReport(files.sortedBy { it.name.lowercase() })
    }

    private fun side(file: File, plain: String?) = SaveSide(plain.orEmpty(), file.length(), file.lastModified() / 1000)

    /** The save files under a place, by their path below it. */
    private fun walk(folder: File): Map<String, File> {
        val found = LinkedHashMap<String, File>()
        fun go(at: File, prefix: String, depth: Int) {
            for (file in at.listFiles().orEmpty().sortedBy { it.name }) {
                if (found.size >= MOST) return
                if (file.isDirectory) { if (depth < 8) go(file, "$prefix${file.name}/", depth + 1) } else found["$prefix${file.name}"] = file
            }
        }
        go(folder, "", 0)
        return found
    }

    /** A cloud name's file on the phone, or null for a name that would leave the place's folder. */
    private fun safe(place: Place, relative: String): File? {
        val parts = relative.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." || ':' in it || '\u0000' in it }) return null
        return com.orion.emu.steam.CloudFiles.below(place.folder, parts)
    }

    // ------------------------------------------------------------------ fetching

    private fun backup(): File = File(kept, "backup/$product/${System.currentTimeMillis()}")

    private fun copyIn(folder: File, name: String) = File(folder, name.replace('%', '_').replace("..", "_"))

    override suspend fun fetch(report: CloudReport, wanted: List<SaveFile>, progress: (Int) -> Unit): Int = withContext(Dispatchers.IO) {
        val setup = setup()
        val token = token(setup)
        val folder = backup()
        val done = HashMap<String, Pair<String, String>>()
        var count = 0
        try {
            wanted.filter { it.cloud != null && it.state != SaveState.SAME && it.state != SaveState.NO_PLACE }.forEach { file ->
                val target = targets[file.name] ?: return@forEach
                val data = download(setup, token, cloudName(target), file.cloud!!.sha)
                val here = target.file
                if (here.isFile) here.copyTo(copyIn(folder, file.name), overwrite = true)
                check(here.parentFile!!.let { it.isDirectory || it.mkdirs() }) { "no room for the save" }
                val part = File(here.path + ".orion-new")
                part.writeBytes(data)
                if (!part.renameTo(here)) throw IOException("${here.name} could not be written")
                if (file.cloud.time > 0) here.setLastModified(file.cloud.time * 1000)
                done[file.name] = GogCloud.md5(data) to file.cloud.sha
                progress(++count)
            }
        } finally {
            agree(token.userId, done)
        }
        count
    }

    private fun cloudName(target: Target) = if (target.place.name.isEmpty()) target.relative else "${target.place.name}/${target.relative}"

    /** One object's bytes as they are on the phone. The cloud keeps them gzipped and sends them plain; one that arrives packed is unpacked. */
    private fun download(setup: Setup, token: GogSession.GameToken, name: String, listed: String): ByteArray {
        val bytes = call("GET", GogCloud.objectUrl(token.userId, setup.clientId, name), token, limit = GogCloud.LARGEST.toInt() * 2)
        val packed = bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte() && GogCloud.md5(bytes) == listed
        if (!packed) return bytes
        return GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
    }

    // ------------------------------------------------------------------ sending

    override suspend fun send(report: CloudReport, wanted: List<SaveFile>, progress: (Int) -> Unit): Int = withContext(Dispatchers.IO) {
        val files = wanted.filter { it.phone != null && it.local != null && it.state != SaveState.SAME && it.state != SaveState.NO_PLACE }
        if (files.isEmpty()) return@withContext 0
        val setup = setup()
        val token = token(setup)
        // what the cloud holds now is brought to the phone's side drawer first
        val folder = backup()
        files.filter { it.cloud != null }.forEach { file ->
            val target = targets[file.name] ?: return@forEach
            val copy = copyIn(File(folder, "gog"), file.name)
            check(copy.parentFile!!.let { it.isDirectory || it.mkdirs() }) { "no room for a copy of the cloud" }
            copy.writeBytes(download(setup, token, cloudName(target), file.cloud!!.sha))
        }
        val sent = HashMap<String, Pair<String, String>>()
        var count = 0
        try {
            for (file in files) {
                val target = targets[file.name] ?: continue
                val local = file.local!!
                if (local.length() > GogCloud.LARGEST) throw IOException("${local.name} is too large to be a save file")
                val packed = File.createTempFile("gog-save", ".gz", app.cacheDir)
                try {
                    val etag = GogCloud.pack(local, packed)
                    put(GogCloud.objectUrl(token.userId, setup.clientId, cloudName(target)), token, packed, etag, local.lastModified())
                    sent[file.name] = GogCloud.md5(local) to etag
                } finally {
                    packed.delete()
                }
                progress(++count)
            }
        } finally {
            agree(token.userId, sent)
        }
        count
    }

    // ------------------------------------------------------------------ the wire

    private fun open(method: String, address: String, token: GogSession.GameToken): HttpURLConnection {
        val url = URL(address)
        require(url.protocol == "https" && url.host == GogCloud.HOST) { "GOG's cloud only" }
        return (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = false
            setRequestProperty("Authorization", "Bearer ${token.access}")
            setRequestProperty("User-Agent", GogCloud.AGENT)
            setRequestProperty("X-Object-Meta-User-Agent", GogCloud.AGENT)
        }
    }

    private fun call(method: String, address: String, token: GogSession.GameToken, limit: Int, json: Boolean = false): ByteArray {
        val connection = open(method, address, token)
        if (json) connection.setRequestProperty("Accept", "application/json")
        try {
            val status = connection.responseCode
            if (status !in 200..299) throw GogHttpException(status)
            val out = java.io.ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (out.size() + n > limit) throw IOException("GOG's reply is larger than expected")
                    out.write(buffer, 0, n)
                }
            }
            return out.toByteArray()
        } finally {
            connection.disconnect()
        }
    }

    private fun put(address: String, token: GogSession.GameToken, packed: File, etag: String, modified: Long) {
        val connection = open("PUT", address, token)
        try {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(packed.length())
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setRequestProperty("Content-Encoding", "gzip")
            connection.setRequestProperty("Etag", etag)
            connection.setRequestProperty("X-Object-Meta-LocalLastModified", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'+00:00'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(modified)))
            packed.inputStream().use { input -> connection.outputStream.use { input.copyTo(it) } }
            val status = connection.responseCode
            if (status !in 200..299) throw GogHttpException(status)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val CONFIG_MS = 14L * 24 * 3600 * 1000
        private const val SMALL = 1L shl 20
        private const val MOST = 2000

        /** The product id of an installed GOG game, found by where its program lies; null for a game that is not one of GOG's. */
        fun installOf(context: Context, program: File?): GogInstall? {
            val path = program?.let { runCatching { it.canonicalPath }.getOrNull() } ?: return null
            return GogDownloads.installs(context).value.values.firstOrNull { install ->
                install.finished && runCatching { path.startsWith(File(install.path).canonicalPath + File.separator) }.getOrDefault(false)
            }
        }

        /**
         * Before a game starts, with automatic sync on and a network: newer saves of the cloud are put on the phone. A game whose saves differ on
         * the two sides is not started over them without a word; a failure says how to play anyway.
         */
        suspend fun beforePlay(context: Context, program: File?, home: File) = withContext(Dispatchers.IO) {
            val install = installOf(context, program) ?: return@withContext
            val saves = GogCloudSaves(context, install.product, File(install.path), home)
            val online = context.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork != null
            if (!saves.automatic || !online || com.orion.emu.library.StoreOffline.get(context, "gog", install.product)) return@withContext
            val report = try {
                saves.look().also { report -> saves.fetch(report, report.files.filter { it.fromCloud }) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IOException("GOG's cloud saves could not be checked: ${e.message}. To play anyway, turn automatic sync off under Cloud saves.", e)
            }
            check(report.files.none { it.state == SaveState.BOTH }) {
                "Saves differ between this phone and GOG's cloud. Choose which to keep under Cloud saves, then play."
            }
        }

        fun forget(context: Context, product: String) {
            File(context.applicationContext.filesDir, "gog/cloud").listFiles()?.filter { it.name.startsWith("$product.") }?.forEach { it.delete() }
        }
    }
}
