package com.orion.emu.epic

import android.content.Context
import com.orion.emu.library.CloudBackend
import com.orion.emu.library.CloudReport
import com.orion.emu.library.SaveFile
import com.orion.emu.library.SaveSide
import com.orion.emu.library.SaveState
import com.orion.emu.xenvironment.ImageFs
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * An Epic game's saves in Epic's cloud and on the phone. Epic keeps a save as a snapshot (a manifest and its chunks); the files of the newest
 * snapshot are what is compared with the files of the game's save folder. Looking changes nothing. Fetching keeps a copy of each file it
 * replaces. Sending makes a new snapshot that holds the phone's chosen files and every other file the cloud has, so that nothing is lost
 * from the cloud, and keeps a copy of what the cloud had of the files it replaces. Older snapshots stay in the cloud; nothing is deleted.
 * What each side held when they last agreed is remembered per file, so that a change on one side is told from a change on both.
 */
class EpicCloudSaves(
    context: Context, private val appName: String, private val installDir: File?, private val containerHome: File,
    private val session: EpicSession = EpicSession(EpicAccount(context.applicationContext)),
) : CloudBackend {

    private val app = context.applicationContext
    private val kept = File(app.filesDir, "epic/cloud")
    private val preferences = app.getSharedPreferences("epic", Context.MODE_PRIVATE)

    override val store get() = "Epic"

    override var automatic: Boolean
        get() = preferences.getBoolean("cloud_auto_$appName", false)
        set(value) = preferences.edit().putBoolean("cloud_auto_$appName", value).apply()

    private class Setup(val account: String, val config: EpicSaveSetup, val folder: File)

    private var setup: Setup? = null
    private var snapshot: EpicManifest? = null
    private val local = HashMap<String, File>()

    private fun user() = File(containerHome, ".wine/drive_c/users/${ImageFs.USER}")

    // ------------------------------------------------------------------ what Epic says about the game

    private fun setup(): Setup {
        setup?.let { return it }
        val account = session.accountId() ?: throw EpicSignedOut()
        val cache = File(kept, "$appName.setup2.json")
        var config: EpicSaveSetup? = null
        var none = false
        runCatching {
            val o = JSONObject(cache.readText())
            val age = System.currentTimeMillis() - o.getLong("at")
            if (age < (if (o.optBoolean("none")) NONE_MS else CONFIG_MS)) {
                if (o.optBoolean("none")) none = true
                else config = EpicSaveSetup(o.getString("folder"), strings(o.getJSONArray("include")), strings(o.getJSONArray("exclude")))
            }
        }
        if (config == null && !none) {
            val item = EpicLibrary(app, session).cachedAll().firstOrNull { it.id == appName } ?: throw IOException("Epic does not list this game for your account.")
            val reply = session.api(EpicCatalog.bulkUrl(item.namespace, listOf(item.catalogItemId)), 4 shl 20)
            val entry = runCatching { JSONObject(reply).optJSONObject(item.catalogItemId) }.getOrNull() ?: throw IOException("Epic's answer about this game was not what Orion expects.")
            val found = EpicCloud.parseSetup(entry)
            runCatching {
                kept.mkdirs()
                val o = JSONObject().put("at", System.currentTimeMillis())
                if (found == null) o.put("none", true)
                else o.put("folder", found.folder).put("include", JSONArray(found.include)).put("exclude", JSONArray(found.exclude))
                cache.writeText(o.toString())
            }
            config = found
            none = found == null
        }
        val chosen = config
        if (none || chosen == null) throw IOException("Epic keeps no cloud saves for this game.")
        val folder = EpicCloud.place(chosen.folder, installDir, user(), account, appName)
            ?: throw IOException("Orion does not know where this game keeps its saves on the phone.")
        return Setup(account, chosen, folder).also { setup = it }
    }

    private fun strings(a: JSONArray) = (0 until a.length()).map { a.getString(it) }

    // ------------------------------------------------------------------ what was last agreed

    private fun baselineFile(account: String) = File(kept, "$appName.$account.agreed")

    private fun agreed(account: String): MutableMap<String, String> = baselineFile(account).takeIf { it.isFile }?.readLines().orEmpty()
        .mapNotNull { line -> line.split('\t', limit = 2).takeIf { it.size == 2 }?.let { it[1].lowercase() to it[0] } }.toMap().toMutableMap()

    private fun agree(account: String, files: Map<String, String>) {
        if (files.isEmpty()) return
        val all = agreed(account)
        files.forEach { (name, sha) -> all[name.lowercase()] = sha }
        check(kept.isDirectory || kept.mkdirs()) { "no room to remember the saves" }
        baselineFile(account).writeText(all.entries.joinToString("\n") { "${it.value}\t${it.key}" })
    }

    // ------------------------------------------------------------------ looking

    override suspend fun look(): CloudReport = withContext(Dispatchers.IO) {
        val setup = setup()
        val before = agreed(setup.account)
        val manifest = newest(setup)
        snapshot = manifest
        val time = lastTime
        val phone = walk(setup)
        val spelt = phone.keys.associateBy { it.lowercase() }
        local.clear()
        val files = ArrayList<SaveFile>()
        val seen = HashSet<String>()
        for (remote in manifest?.files.orEmpty()) {
            val name = remote.name.replace('\\', '/').trim('/')
            if (name.isEmpty() || !EpicCloud.wanted(name, setup.config) || !seen.add(name.lowercase())) continue
            val target = safe(setup, name) ?: continue
            val file = spelt[name.lowercase()]?.let(phone::get) ?: target.takeIf { it.isFile }
            local[name] = file ?: target
            val plain = file?.takeIf { it.length() <= EpicCloud.LARGEST }?.let(::sha)
            val cloudSha = if (remote.hasSha1) EpicManifest.hex(remote.sha1) else "?" + remote.size
            val state = stateOf(plain, cloudSha, before[name.lowercase()])
            if (state == SaveState.SAME && plain != null && before[name.lowercase()] != plain) agree(setup.account, mapOf(name to plain))
            files += SaveFile(name, file ?: target, file?.let { side(it, plain) }, SaveSide(cloudSha, remote.size, time), state)
        }
        for ((relative, file) in phone) {
            if (!seen.add(relative.lowercase())) continue
            val plain = file.takeIf { it.length() <= EpicCloud.LARGEST }?.let(::sha) ?: continue
            local[relative] = file
            files += SaveFile(relative, file, side(file, plain), null, stateOf(plain, null, before[relative.lowercase()]))
        }
        CloudReport(files.sortedBy { it.name.lowercase() })
    }

    /** The comparison: both sides hold SHA-1s, so the same bytes are the same hash, and a baseline is the one hash they both had. */
    private fun stateOf(plain: String?, cloud: String?, before: String?): SaveState = when {
        plain == null && cloud == null -> SaveState.SAME
        plain == null -> if (before != null && before == cloud) SaveState.GONE_FROM_PHONE else SaveState.ONLY_CLOUD
        cloud == null -> if (before != null && before == plain) SaveState.GONE_FROM_CLOUD else SaveState.ONLY_PHONE
        plain == cloud -> SaveState.SAME
        before == null -> SaveState.BOTH
        else -> {
            val phoneChanged = before != plain
            val cloudChanged = before != cloud
            when {
                !phoneChanged && !cloudChanged -> SaveState.SAME
                cloudChanged && !phoneChanged -> SaveState.NEWER_CLOUD
                phoneChanged && !cloudChanged -> SaveState.NEWER_PHONE
                else -> SaveState.BOTH
            }
        }
    }

    private var lastTime = 0L

    /** The newest snapshot's manifest, or null when the cloud has none. */
    private fun newest(setup: Setup): EpicManifest? {
        val listing = try {
            session.api(EpicCloud.listUrl(setup.account, appName, manifestsOnly = true) ?: throw IOException("Epic's account or game name looks wrong."), 8 shl 20)
        } catch (e: EpicHttpException) {
            if (e.status == 404) return null.also { lastTime = 0 }
            throw e
        }
        val entry = EpicCloud.latestManifest(EpicCloud.parseListing(listing, appName)) ?: return null.also { lastTime = 0 }
        lastTime = entry.modified
        return EpicManifest.parse(EpicSession.send("GET", entry.readLink, null, null, 32 shl 20))
    }

    private fun sha(file: File): String {
        val digest = MessageDigest.getInstance("SHA-1")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return EpicManifest.hex(digest.digest())
    }

    private fun side(file: File, plain: String?) = SaveSide(plain.orEmpty(), file.length(), file.lastModified() / 1000)

    /** The files of the save folder that the game's lists let through, by their path below it. */
    private fun walk(setup: Setup): Map<String, File> {
        val found = LinkedHashMap<String, File>()
        fun go(at: File, prefix: String, depth: Int) {
            for (file in at.listFiles().orEmpty().sortedBy { it.name }) {
                if (found.size >= MOST) return
                if (file.isDirectory) { if (depth < 8) go(file, "$prefix${file.name}/", depth + 1) }
                else if (file.length() > 0 && EpicCloud.wanted("$prefix${file.name}", setup.config)) found["$prefix${file.name}"] = file
            }
        }
        go(setup.folder, "", 0)
        return found
    }

    /** A cloud name's file on the phone, or null for a name that would leave the save folder. */
    private fun safe(setup: Setup, name: String): File? {
        val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." || ':' in it || '\u0000' in it }) return null
        return com.orion.emu.steam.CloudFiles.below(setup.folder, parts)
    }

    // ------------------------------------------------------------------ fetching

    private fun backup(): File = File(kept, "backup/$appName/${System.currentTimeMillis()}")

    private fun copyIn(folder: File, name: String) = File(folder, name.replace('%', '_').replace("..", "_"))

    /** The bytes of some files of [manifest], by name: their chunks are read from the cloud, checked and put together. */
    private fun read(setup: Setup, manifest: EpicManifest, names: Collection<String>): Map<String, ByteArray> {
        val wanted = manifest.files.filter { f -> names.any { it.equals(f.name.replace('\\', '/').trim('/'), ignoreCase = true) } }
        if (wanted.sumOf { it.size } > EpicCloud.LARGEST_ALL) throw IOException("These saves are larger than Orion handles (${EpicCloud.LARGEST_ALL shr 20} MB).")
        val needed = wanted.flatMap { f -> f.parts.map { it.chunk } }.toSortedSet()
        val paths = needed.associateWith { manifest.chunkPath(manifest.chunks[it]) }
        val links = HashMap<String, String>()
        val base = EpicCloud.base(setup.account, appName) ?: throw IOException("Epic's account or game name looks wrong.")
        paths.values.chunked(100).forEach { group ->
            links += EpicCloud.parseLinks(post(base, EpicCloud.linksBody(group)), appName, "readLink")
        }
        val decoded = HashMap<Int, ByteArray>()
        for (index in needed) {
            val chunk = manifest.chunks[index]
            val link = links[paths.getValue(index)] ?: throw IOException("Epic gave no address for a piece of the save.")
            val data = EpicContent.decodeChunk(EpicSession.send("GET", link, null, null, 8 shl 20), chunk.window)
            if (chunk.hasSha1 && !MessageDigest.getInstance("SHA-1").digest(data).contentEquals(chunk.sha1)) throw IOException("A piece of the save from Epic was damaged.")
            decoded[index] = data
        }
        val out = HashMap<String, ByteArray>()
        for (file in wanted) {
            val bytes = java.io.ByteArrayOutputStream(file.size.toInt())
            for (part in file.parts) {
                val chunk = decoded.getValue(part.chunk)
                if (part.offset < 0 || part.size < 0 || part.offset + part.size > chunk.size) throw IOException("The save from Epic was not what Orion expects.")
                bytes.write(chunk, part.offset.toInt(), part.size.toInt())
            }
            val all = bytes.toByteArray()
            if (file.hasSha1 && !MessageDigest.getInstance("SHA-1").digest(all).contentEquals(file.sha1)) throw IOException("${file.name} from Epic was damaged.")
            out[file.name.replace('\\', '/').trim('/').lowercase()] = all
        }
        return out
    }

    override suspend fun fetch(report: CloudReport, wanted: List<SaveFile>, progress: (Int) -> Unit): Int = withContext(Dispatchers.IO) {
        val setup = setup()
        val manifest = snapshot ?: return@withContext 0
        val files = wanted.filter { it.cloud != null && it.state != SaveState.SAME && it.state != SaveState.NO_PLACE }
        if (files.isEmpty()) return@withContext 0
        val contents = read(setup, manifest, files.map { it.name })
        val folder = backup()
        val done = HashMap<String, String>()
        var count = 0
        try {
            for (file in files) {
                val data = contents[file.name.lowercase()] ?: continue
                val here = local[file.name] ?: safe(setup, file.name) ?: continue
                if (here.isFile) here.copyTo(copyIn(folder, file.name), overwrite = true)
                check(here.parentFile!!.let { it.isDirectory || it.mkdirs() }) { "no room for the save" }
                val part = File(here.path + ".orion-new")
                part.writeBytes(data)
                if (!part.renameTo(here)) throw IOException("${here.name} could not be written")
                if (file.cloud!!.time > 0) here.setLastModified(file.cloud.time * 1000)
                done[file.name] = EpicManifest.hex(MessageDigest.getInstance("SHA-1").digest(data))
                progress(++count)
            }
        } finally {
            agree(setup.account, done)
        }
        count
    }

    // ------------------------------------------------------------------ sending

    override suspend fun send(report: CloudReport, wanted: List<SaveFile>, progress: (Int) -> Unit): Int = withContext(Dispatchers.IO) {
        val files = wanted.filter { it.phone != null && it.local != null && it.state != SaveState.SAME && it.state != SaveState.NO_PLACE }
        if (files.isEmpty()) return@withContext 0
        val setup = setup()
        val old = snapshot
        val sending = files.map { it.name.lowercase() }.toSet()
        // what the cloud holds of these files is put in a side drawer first
        val replaced = files.filter { it.cloud != null }.map { it.name }
        if (old != null && replaced.isNotEmpty()) {
            val folder = File(backup(), "epic")
            read(setup, old, replaced).forEach { (name, data) ->
                val copy = copyIn(folder, name)
                check(copy.parentFile!!.let { it.isDirectory || it.mkdirs() }) { "no room for a copy of the cloud" }
                copy.writeBytes(data)
            }
        }
        val added = files.map { file ->
            val local = file.local!!
            if (local.length() > EpicCloud.LARGEST) throw IOException("${local.name} is too large to be a save file")
            file.name to local.readBytes()
        }
        if (added.sumOf { it.second.size.toLong() } > EpicCloud.LARGEST_ALL) throw IOException("These saves are larger than Orion sends (${EpicCloud.LARGEST_ALL shr 20} MB).")
        val kept = old?.files.orEmpty().map { it.name }.filter { it.replace('\\', '/').trim('/').lowercase() !in sending }.toSet()
        val made = EpicCloud.snapshot(appName, setup.account, setup.config.folder, old, kept, added)
        val base = EpicCloud.base(setup.account, appName) ?: throw IOException("Epic's account or game name looks wrong.")
        val names = made.chunks.keys.toList() + made.manifestName
        val links = HashMap<String, String>()
        names.chunked(100).forEach { group -> links += EpicCloud.parseLinks(post(base, EpicCloud.linksBody(group)), appName, "writeLink") }
        for (name in names) if (name !in links) throw IOException("Epic gave no place to send the save to.")
        var count = 0
        for ((name, data) in made.chunks) {
            put(links.getValue(name), data)
            progress(++count)
        }
        // the manifest last: until it is there, the cloud's newest save is the old one
        put(links.getValue(made.manifestName), made.manifest)
        agree(setup.account, added.associate { (name, data) -> name to EpicManifest.hex(MessageDigest.getInstance("SHA-1").digest(data)) })
        files.size
    }

    // ------------------------------------------------------------------ the wire

    private fun post(address: String, json: String): String {
        require(address.startsWith("https://$HOST/")) { "Epic's cloud only" }
        return session.post(address, json)
    }

    private fun put(link: String, data: ByteArray) {
        require(EpicCloud.safeLink(link)) { "not an address Orion sends to" }
        val connection = (URL(link).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = false
            doOutput = true
            setFixedLengthStreamingMode(data.size)
            setRequestProperty("Content-Type", "application/octet-stream")
        }
        try {
            connection.outputStream.use { it.write(data) }
            val status = connection.responseCode
            if (status !in 200..299) throw EpicHttpException(status)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val HOST = EpicCloud.HOST
        private const val CONFIG_MS = 14L * 24 * 3600 * 1000
        private const val NONE_MS = 6L * 3600 * 1000
        private const val MOST = 2000

        /** The install of an Epic game, found by where its program lies; null for a game that is not one of Epic's. */
        fun installOf(context: Context, program: File?): EpicInstall? {
            val path = program?.let { runCatching { it.canonicalPath }.getOrNull() } ?: return null
            return EpicDownloads.installs(context).value.values.firstOrNull { install ->
                install.finished && runCatching { path.startsWith(File(install.path).canonicalPath + File.separator) }.getOrDefault(false)
            }
        }

        /** Before a game starts, with automatic sync on and a network: newer saves of the cloud are put on the phone. */
        suspend fun beforePlay(context: Context, program: File?, home: File) = withContext(Dispatchers.IO) {
            val install = installOf(context, program) ?: return@withContext
            val saves = EpicCloudSaves(context, install.app, File(install.path), home)
            val online = context.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork != null
            if (!saves.automatic || !online || com.orion.emu.library.StoreOffline.get(context, "epic", install.app)) return@withContext
            val report = try {
                saves.look().also { report -> saves.fetch(report, report.files.filter { it.fromCloud }) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IOException("Epic's cloud saves could not be checked: ${e.message}. To play anyway, turn automatic sync off under Cloud saves.", e)
            }
            check(report.files.none { it.state == SaveState.BOTH }) {
                "Saves differ between this phone and Epic's cloud. Choose which to keep under Cloud saves, then play."
            }
        }

        fun forget(context: Context, app: String) {
            File(context.applicationContext.filesDir, "epic/cloud").listFiles()?.filter { it.name.startsWith("$app.") }?.forEach { it.delete() }
        }
    }
}
