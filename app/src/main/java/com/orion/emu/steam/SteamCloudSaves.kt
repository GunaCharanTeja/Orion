// The steps of fetching from and sending to Steam's cloud follow BCD (thebcd69/bcd-games, SteamCloud.swift and
// SteamOwnedLibrary.swift, GPL-3.0-or-later; © wamei, intraducine and David Brookes, Porthole authors).
package com.orion.emu.steam

import android.content.Context
import android.os.Build
import com.orion.emu.library.CloudBackend
import com.orion.emu.library.CloudReport
import com.orion.emu.library.SaveFile
import com.orion.emu.library.SaveSide
import com.orion.emu.library.SaveState
import com.orion.emu.xenvironment.ImageFs
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.handlers.steamcloud.SteamCloud
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.Date
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A game's saves in Steam's cloud and on the phone. Looking changes nothing. Fetching keeps a copy of every file it
 * replaces; sending keeps a copy of what the cloud had. Nothing is ever deleted on either side.
 */
class SteamCloudSaves(context: Context, private val appId: Int, private val containerHome: File) : CloudBackend {

    override val store get() = "Steam"

    private val app = context.applicationContext
    private val session = SteamSession.get(app)
    private val library = SteamLibrary(app)
    private val kept = File(app.filesDir, "steam/cloud")
    private val preferences = app.getSharedPreferences("steam", Context.MODE_PRIVATE)

    /** Whether Orion fetches before this game starts and sends after it ends; off until the player turns it on. */
    override var automatic: Boolean
        get() = preferences.getBoolean("cloud_auto_$appId", false)
        set(value) = preferences.edit().putBoolean("cloud_auto_$appId", value).apply()

    private fun account(): SteamAccount.Saved = session.account.read() ?: throw SignInNeeded("Sign in to Steam first.")

    private fun rules(): SaveRules {
        val information = File(app.filesDir, "steam/apps/$appId.vdf")
        if (!information.isFile) throw IOException("Orion has no information about this game. Open the Steam page once.")
        return CloudFiles.rules(SteamData.keyValues(information.readBytes()), appId)
    }

    private fun userData(cloudApp: Int) = File(library.files.root, "userdata/${account().steamId and 0xffffffffL}/$cloudApp")

    /** The folder of this phone where Valve's client keeps what the game hands to Steam; null where that is not known. */
    fun localFolder(): File? = runCatching { userData(rules().cloudApp) }.getOrNull()

    private fun roots(rules: SaveRules): SaveRoots {
        val folder = library.record(appId)?.installDir?.ifEmpty { null } ?: library.app(appId)?.installFolder()
        return SaveRoots(
            File(userData(rules.cloudApp), "remote"), folder?.let(library::folder),
            File(containerHome, ".wine/drive_c/users/${ImageFs.USER}"), account().steamId,
        )
    }

    private fun baselineFile() = File(kept, "$appId.${account().steamId and 0xffffffffL}.agreed")

    /** For each file, what both sides held when they last agreed. */
    private fun agreed(): MutableMap<String, String> = baselineFile().takeIf { it.isFile }?.readLines().orEmpty()
        .mapNotNull { line -> line.split('\t', limit = 2).takeIf { it.size == 2 }?.let { it[1].lowercase() to it[0] } }.toMap().toMutableMap()

    private fun agree(shas: Map<String, String>) {
        val all = agreed()
        shas.forEach { (name, sha) -> all[name.lowercase()] = sha }
        check(kept.isDirectory || kept.mkdirs()) { "no room to remember the saves" }
        baselineFile().writeText(all.entries.joinToString("\n") { "${it.value}\t${it.key}" })
    }

    private suspend fun <T> answer(wait: suspend () -> T): T =
        withTimeoutOrNull(ANSWER_MS) { wait() } ?: throw IOException("Steam did not answer in time")

    /** Compares the two sides. */
    override suspend fun look(): CloudReport = withContext(Dispatchers.IO) {
        val rules = rules()
        val roots = roots(rules)
        val listing = session.cloudListing(rules.cloudApp)
        val phone = CloudFiles.onPhone(rules, roots)
        val spelt = phone.keys.associateBy { it.lowercase() }
        val before = agreed()
        val seen = HashSet<String>()
        val files = ArrayList<SaveFile>()
        for (remote in listing.files) {
            seen.add(remote.name.lowercase())
            val place = CloudFiles.place(remote.name, roots)
            val local = spelt[remote.name.lowercase()]?.let(phone::get) ?: place?.takeIf { it.isFile }
            val here = local?.let(::side)
            val there = SaveSide(remote.sha, remote.size, remote.time)
            val base = before[remote.name.lowercase()]
            val state = when {
                place == null -> SaveState.NO_PLACE
                // with its folder gone as well, the game was moved or installed anew: that is no deletion
                here == null -> if (base == there.sha && place.parentFile?.isDirectory == true) SaveState.GONE_FROM_PHONE else SaveState.ONLY_CLOUD
                here.sha == there.sha -> SaveState.SAME
                base == here.sha -> SaveState.NEWER_CLOUD
                base == there.sha -> SaveState.NEWER_PHONE
                else -> SaveState.BOTH
            }
            files.add(SaveFile(remote.name, local ?: place, here, there, state))
        }
        for ((name, file) in phone) if (name.lowercase() !in seen) {
            val here = side(file)
            files.add(SaveFile(name, file, here, null, if (before[name.lowercase()] == here.sha) SaveState.GONE_FROM_CLOUD else SaveState.ONLY_PHONE))
        }
        // what already agrees is remembered, so that a later change shows which side it came from
        agree(files.filter { it.state == SaveState.SAME }.associate { it.name to it.phone!!.sha })
        CloudReport(files.sortedBy { it.name.lowercase() }, listing.changeNumber, rules.cloudApp)
    }

    private fun side(file: File): SaveSide {
        if (file.length() > LARGEST) throw IOException("${file.name} is too large to be a save file")
        val bytes = file.readBytes()
        return SaveSide(CloudFiles.sha1(bytes), bytes.size.toLong(), file.lastModified() / 1000)
    }

    private fun backup(): File = File(kept, "backup/$appId/${System.currentTimeMillis()}")

    /** A cloud name as a path of a folder of copies. */
    private fun copyIn(folder: File, name: String) = File(folder, name.replace('%', '_').replace("..", "_"))

    /** Puts Steam's copy of [wanted] onto the phone. The files it replaces are copied aside first. */
    override suspend fun fetch(report: CloudReport, wanted: List<SaveFile>, progress: (Int) -> Unit): Int = withContext(Dispatchers.IO) {
        val folder = backup()
        val done = ArrayList<SaveFile>()
        try {
            wanted.filter { it.cloud != null && it.local != null && it.state != SaveState.SAME }.forEach { file ->
                val target = file.local!!
                val data = download(report.cloudApp, file)
                if (target.isFile) target.copyTo(copyIn(folder, file.name), overwrite = true)
                check(target.parentFile!!.let { it.isDirectory || it.mkdirs() }) { "no room for the save" }
                val part = File(target.path + ".orion-new")
                part.writeBytes(data)
                if (!part.renameTo(target)) throw IOException("${target.name} could not be written")
                target.setLastModified(file.cloud!!.time * 1000)
                done.add(file)
                progress(done.size)
            }
        } finally {
            record(report, done.associate { it.name to it.cloud!! })
        }
        done.size
    }

    /** Remembers files as agreeing, and tells the client's own record of the cloud about the ones it keeps. */
    private fun record(report: CloudReport, files: Map<String, SaveSide>) {
        if (files.isEmpty()) return
        agree(files.mapValues { it.value.sha })
        val own = files.filterKeys { !it.startsWith("%") }.map { (name, side) -> CloudFiles.Synced(name, side.size, side.time, side.sha) }
        if (own.isEmpty()) return
        val cache = File(userData(report.cloudApp), "remotecache.vdf")
        val bytes = CloudFiles.remoteCache(cache.takeIf { it.isFile }?.readBytes(), report.cloudApp, report.changeNumber, own)
        check(cache.parentFile!!.let { it.isDirectory || it.mkdirs() }) { "no room for the client's record" }
        cache.writeBytes(bytes)
    }

    private suspend fun download(cloudApp: Int, file: SaveFile): ByteArray {
        val info = session.cloud { cloud, _ -> answer { cloud.clientFileDownload(cloudApp, file.name).await() } }
        if (info.encrypted) throw IOException("Steam keeps ${file.name} encrypted; Orion cannot fetch it")
        if (!info.useHttps || info.urlHost.isEmpty()) throw IOException("Steam gave no safe address for ${file.name}")
        val connection = URL("https://${info.urlHost}${info.urlPath}").openConnection() as HttpURLConnection
        val sent = try {
            connection.connectTimeout = HTTP_MS
            connection.readTimeout = HTTP_MS
            info.requestHeaders.forEach { connection.setRequestProperty(it.name, it.value) }
            if (connection.responseCode != 200) throw IOException("Steam's file server answered ${connection.responseCode}")
            connection.inputStream.use { limited(it) }
        } finally {
            connection.disconnect()
        }
        val data = if (info.fileSize == info.rawFileSize) sent else unpack(sent)
        if (CloudFiles.sha1(data) != file.cloud!!.sha) throw IOException("${file.name} did not arrive as Steam described it")
        return data
    }

    private fun limited(input: java.io.InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return out.toByteArray()
            out.write(buffer, 0, read)
            if (out.size() > LARGEST) throw IOException("A cloud file is too large")
        }
    }

    /** Steam sends some files packed: as a zip, a gzip or a bare zlib stream. */
    private fun unpack(data: ByteArray): ByteArray {
        val first = if (data.size > 1) data[0].toInt() and 0xff else 0
        val second = if (data.size > 1) data[1].toInt() and 0xff else 0
        return when {
            first == 'P'.code && second == 'K'.code -> ZipInputStream(ByteArrayInputStream(data)).use { zip ->
                zip.nextEntry ?: throw IOException("An empty archive came from Steam")
                limited(zip)
            }
            first == 0x1f && second == 0x8b -> GZIPInputStream(ByteArrayInputStream(data)).use(::limited)
            else -> InflaterInputStream(ByteArrayInputStream(data)).use(::limited)
        }
    }

    /** Puts the phone's copy of [wanted] into Steam's cloud. This changes the player's account: only on their word. */
    override suspend fun send(report: CloudReport, wanted: List<SaveFile>, progress: (Int) -> Unit): Int = withContext(Dispatchers.IO) {
        val files = wanted.filter { it.phone != null && it.local != null && it.state != SaveState.SAME && it.state != SaveState.NO_PLACE }
        if (files.isEmpty()) return@withContext 0
        // what the cloud holds now is brought to the phone's side drawer first
        val folder = backup()
        files.filter { it.cloud != null }.forEach { file ->
            val data = download(report.cloudApp, file)
            val copy = copyIn(File(folder, "steam"), file.name)
            check(copy.parentFile!!.let { it.isDirectory || it.mkdirs() }) { "no room for a copy of the cloud" }
            copy.writeBytes(data)
        }
        val build = library.record(appId)?.buildId ?: 0L
        val sent = LinkedHashMap<String, SaveSide>()
        session.cloud { cloud, cell ->
            val batch = answer {
                cloud.beginAppUploadBatch(report.cloudApp, "Orion on ${Build.MODEL}".take(60), files.map { it.name }, emptyList(), client(), build).await()
            }
            var whole = false
            try {
                for (file in files) {
                    sent[file.name] = upload(cloud, cell, report.cloudApp, batch.batchID, file)
                    progress(sent.size)
                }
                whole = true
            } finally {
                answer { cloud.completeAppUploadBatch(report.cloudApp, batch.batchID, if (whole) EResult.OK else EResult.Fail).await() }
            }
        }
        record(report, sent)
        sent.size
    }

    private suspend fun upload(cloud: SteamCloud, cell: Int, cloudApp: Int, batch: Long, file: SaveFile): SaveSide {
        val data = file.local!!.readBytes()
        val hex = CloudFiles.sha1(data)
        val sha = ByteArray(20) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val time = file.local.lastModified() / 1000
        val info = answer {
            cloud.beginFileUpload(
                appId = cloudApp, fileSize = data.size, rawFileSize = data.size, fileSha = sha, timestamp = Date(time * 1000),
                filename = file.name, cellId = cell, canEncrypt = false, uploadBatchId = batch,
            ).await()
        }
        var arrived = false
        try {
            if (info.encryptFile) throw IOException("Steam wants ${file.name} encrypted; Orion cannot send it")
            for (block in info.blockRequests) {
                if (!block.useHttps) throw IOException("Steam gave no safe address for ${file.name}")
                val body = if (block.explicitBodyData.isNotEmpty()) block.explicitBodyData
                else data.copyOfRange(block.blockOffset.toInt(), block.blockOffset.toInt() + block.blockLength)
                val connection = URL("https://${block.urlHost}${block.urlPath}").openConnection() as HttpURLConnection
                try {
                    connection.connectTimeout = HTTP_MS
                    connection.readTimeout = HTTP_MS
                    // Steam numbers the methods: 3 is POST, 4 is PUT
                    connection.requestMethod = if (block.httpMethod == 3) "POST" else "PUT"
                    block.requestHeaders.forEach { connection.setRequestProperty(it.name, it.value) }
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(body.size)
                    connection.outputStream.use { it.write(body) }
                    if (connection.responseCode !in 200..299) throw IOException("Steam's file server answered ${connection.responseCode}")
                } finally {
                    connection.disconnect()
                }
            }
            arrived = true
        } finally {
            val committed = answer { cloud.commitFileUpload(arrived, cloudApp, sha, file.name).await() }
            if (arrived && !committed) throw IOException("Steam did not accept ${file.name}")
        }
        return SaveSide(hex, data.size.toLong(), time)
    }

    /** The number Steam knows this installation by when it sends. */
    private fun client(): Long {
        val known = preferences.getLong("cloud_client", 0L)
        if (known != 0L) return known
        val made = SecureRandom().nextLong() ushr 1
        preferences.edit().putLong("cloud_client", made).apply()
        return made
    }

    companion object {
        /** Forgets what the two sides agreed on: after an uninstall, a missing save is not one the player deleted. */
        fun forget(context: Context, appId: Int) {
            File(context.filesDir, "steam/cloud").listFiles().orEmpty()
                .filter { it.name.startsWith("$appId.") && it.name.endsWith(".agreed") }.forEach { it.delete() }
        }

        private const val ANSWER_MS = 45_000L
        private const val HTTP_MS = 30_000
        private const val LARGEST = 100L * 1024 * 1024
    }
}
