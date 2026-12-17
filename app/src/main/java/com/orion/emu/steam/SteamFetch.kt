package com.orion.emu.steam

import android.os.SystemClock
import android.util.Log
import `in`.dragonbra.javasteam.enums.EDepotFileFlag
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.cdn.Client
import `in`.dragonbra.javasteam.steam.cdn.DepotChunk
import `in`.dragonbra.javasteam.steam.cdn.Server
import `in`.dragonbra.javasteam.steam.handlers.steamapps.SteamApps
import `in`.dragonbra.javasteam.steam.handlers.steamcontent.SteamContent
import `in`.dragonbra.javasteam.steam.steamclient.SteamClient
import `in`.dragonbra.javasteam.types.ChunkData
import `in`.dragonbra.javasteam.types.DepotManifest
import `in`.dragonbra.javasteam.types.FileData
import `in`.dragonbra.javasteam.util.SteamKitWebRequestException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Adler32

/**
 * Brings a game's folder to what Steam's file lists say.
 *
 * Nothing is believed that was not proven: a file counts as there only when the last *finished* install had the very
 * same file, or when every piece of it matches Steam's checksum. A fetch that was paused, killed or crashed is
 * therefore carried on from exactly what is on the phone, and only the missing pieces are asked for.
 */
class SteamFetch(
    private val client: SteamClient,
    private val appId: Int,
    private val folder: File,
    private val depots: List<SteamDepot>,
    /** Checks every file, whatever the last install says. */
    private val verify: Boolean,
    /** The manifests of the last finished install, by depot, for installs made before Orion wrote its own note. */
    private val before: Map<Int, Long>,
    /** Called once, before the first change to a file of the game. */
    private val changing: () -> Unit = {},
    /** The branch (version) whose file lists are asked for. */
    private val branch: String = PUBLIC,
    /** Called once the file lists are read, before any piece comes, with the anti-cheat the files show. */
    private val listed: (List<AntiCheat.Kind>) -> Unit = {},
) {

    // whoever else comes to write meanwhile waits until the first call is through
    private val told: Unit by lazy { changing() }
    private fun touch() = told

    /** How far it is. */
    class Progress {
        @Volatile var checking = false
        /** Bytes of the game proven to be there. */
        val present = AtomicLong()
        @Volatile var total = 0L
        /** Bytes of files already on the phone that have been checked, and that are to be. */
        val checked = AtomicLong()
        @Volatile var toCheck = 0L
        /** Bytes that came over the network. */
        val network = AtomicLong()
    }

    class Result(
        val depots: List<Pair<SteamDepot, DepotManifest>>,
        /** Files that were looked at: all of the game's in a check. */
        val checkedFiles: Int,
        /** Files that had something missing or wrong. */
        val repairedFiles: Int,
        val fetchedBytes: Long,
    )

    val progress = Progress()

    private class Depot(val info: SteamDepot, val key: ByteArray, val manifest: DepotManifest, val old: DepotManifest?)

    /** One file that needs looking at or fetching. [target] differs from [final] while a changed file is rebuilt. */
    private class Item(val depot: Depot, val file: FileData, val final: File, val target: File, val old: FileData?) {
        val missing = ArrayList<ChunkData>()
        val left = AtomicInteger()
        private var handle: RandomAccessFile? = null
        private var source: RandomAccessFile? = null

        @Synchronized
        fun channel(): FileChannel = (handle ?: RandomAccessFile(target, "rw").also { handle = it }).channel

        /** The file as the last install left it, while its successor is being built beside it. */
        @Synchronized
        fun oldChannel(): FileChannel = (source ?: RandomAccessFile(final, "r").also { source = it }).channel

        @Synchronized
        fun close() {
            runCatching { handle?.close() }
            runCatching { source?.close() }
            handle = null
            source = null
        }

        @Synchronized
        fun missed(chunk: ChunkData) {
            missing.add(chunk)
        }

        fun finish() {
            close()
            if (target == final) return
            if (!target.renameTo(final)) {
                final.delete()
                if (!target.renameTo(final)) throw IOException("${final.name} could not be replaced")
            }
        }
    }

    suspend fun run(): Result = withContext(Dispatchers.IO) {
        val config = File(folder, CONFIG)
        check(config.isDirectory || config.mkdirs()) { "the game's folder could not be made" }
        val note = File(config, NOTE)
        val last = before + readNote(note).orEmpty()
        // while a check runs the old note must not vouch for files that are about to be rewritten; another game that
        // shares the folder keeps its own lines
        if (verify) writeNote(note, readNote(note).orEmpty() - depots.mapTo(HashSet()) { it.id })
        // the note of the downloader Orion used before: it marked depots finished while their pieces were still coming
        File(config, "depot.config").delete()
        File(config, "staging").takeIf { it.isDirectory }?.let(SafeFiles::delete)

        val cdn = Client(client)
        val servers = Servers()
        servers.read()
        val wanted = depots.mapNotNull { open(it, last[it.id], config, cdn, servers) }
        if (wanted.isEmpty()) throw SteamRefused("Steam gave none of this game's files. Is it on this account?")

        listed(AntiCheat.find(wanted.asSequence().flatMap { depot -> depot.manifest.files.asSequence().map { it.fileName } }))
        val items = plan(wanted, last)
        check(items)
        fetch(items.filter { it.missing.isNotEmpty() }, cdn, servers)
        items.forEach { it.close() }

        clean(wanted, config)
        writeNote(note, readNote(note).orEmpty() + wanted.associate { it.info.id to it.manifest.manifestGID })
        Result(
            wanted.map { it.info to it.manifest },
            items.size,
            items.count { it.missing.isNotEmpty() },
            items.sumOf { item -> item.missing.sumOf { it.uncompressedLength.toLong() } },
        )
    }

    // ---------------------------------------------------------------- the lists

    private suspend fun open(info: SteamDepot, had: Long?, config: File, cdn: Client, servers: Servers): Depot? {
        val apps = checkNotNull(client.getHandler(SteamApps::class.java))
        val answer = withTimeout(ASK_MS) { apps.getDepotDecryptionKey(info.id, appId).toFuture().await() }
        if (answer.result != EResult.OK) {
            Log.w(TAG, "Depot ${info.id}: no key (${answer.result}), left out")
            return null
        }
        val key = answer.depotKey
        val manifest = saved(config, info.id, info.manifest, key) ?: download(info, key, cdn, servers).also { keep(config, it) }
        val old = had?.takeIf { it != info.manifest }?.let { saved(config, info.id, it, key) }
        return Depot(info, key, manifest, old)
    }

    private fun listFile(config: File, depot: Int, manifest: Long) = File(config, "${depot}_$manifest.manifest")

    private fun saved(config: File, depot: Int, manifest: Long, key: ByteArray): DepotManifest? = runCatching {
        val found = DepotManifest.loadFromFile(listFile(config, depot, manifest).path) ?: return null
        if (found.filenamesEncrypted) found.decryptFilenames(key)
        found.takeIf { it.manifestGID == manifest && it.files.isNotEmpty() }
    }.getOrNull()

    private fun keep(config: File, manifest: DepotManifest) {
        val target = listFile(config, manifest.depotID, manifest.manifestGID)
        val part = File(target.path + ".part")
        manifest.saveToFile(part.path)
        if (!part.renameTo(target)) {
            target.delete()
            part.renameTo(target)
        }
    }

    private suspend fun download(info: SteamDepot, key: ByteArray, cdn: Client, servers: Servers): DepotManifest {
        val content = checkNotNull(client.getHandler(SteamContent::class.java))
        val holder = info.fromApp ?: appId
        var failure: Throwable? = null
        repeat(TRIES) { attempt ->
            val server = servers.next()
            try {
                val code = withTimeout(ASK_MS) {
                    supervisorScope { content.getManifestRequestCode(info.id, holder, info.manifest, branch, null, this).await() }
                }
                if (code == 0L) throw IOException("Steam would not hand out the file list of depot ${info.id}")
                val found = withTimeoutOrNull(MANIFEST_MS) {
                    cdn.downloadManifest(info.id, info.manifest, code.toULong(), server, key, servers.proxy, servers.token(info.id, server))
                } ?: throw IOException("the file list of depot ${info.id} took too long")
                return found
            } catch (e: Exception) {
                if (e is CancellationException) currentContextActive()
                failure = e
                if (e is SteamKitWebRequestException && e.statusCode == 403) servers.authorise(holder, info.id, server)
                delay(pause(attempt))
            }
        }
        throw IOException("The list of the game's files could not be read from Steam.", failure)
    }

    // ---------------------------------------------------------------- what there is to do

    private fun plan(wanted: List<Depot>, last: Map<Int, Long>): List<Item> {
        // a file two depots name belongs to the later one
        val files = LinkedHashMap<String, Pair<Depot, FileData>>()
        for (depot in wanted) for (file in depot.manifest.files) {
            val path = clean(file.fileName) ?: continue
            if (file.flags.contains(EDepotFileFlag.Directory)) File(folder, path).mkdirs()
            else if (!file.flags.contains(EDepotFileFlag.Symlink)) files[path] = depot to file
        }
        val items = ArrayList<Item>()
        var total = 0L
        for ((path, owner) in files) {
            val (depot, file) = owner
            total += file.totalSize
            val final = File(folder, path)
            val previous = depot.old?.files?.firstOrNull { clean(it.fileName) == path }
            val unchanged = last[depot.info.id] == depot.manifest.manifestGID || previous?.fileHash?.contentEquals(file.fileHash) == true
            if (!verify && unchanged && final.isFile && final.length() == file.totalSize) {
                progress.present.addAndGet(file.totalSize)
                continue
            }
            final.parentFile?.mkdirs()
            val rebuild = previous != null && !unchanged && final.isFile
            val target = if (rebuild) File(final.path + REBUILD) else final
            items.add(Item(depot, file, final, target, previous.takeIf { rebuild }))
        }
        progress.total = total
        return items
    }

    /** Compares what is on the phone with Steam's checksums; what is wrong or absent is listed in each item. */
    private suspend fun check(items: List<Item>) {
        val work = ArrayList<Pair<Item, ChunkData>>()
        for (item in items) {
            val there = item.target.isFile
            if (!there || item.target.length() != item.file.totalSize) {
                touch()
                try {
                    RandomAccessFile(item.target, "rw").use { it.setLength(item.file.totalSize) }
                } catch (e: IOException) {
                    throw disk(e, item.final)
                }
            }
            if (there || item.old != null) {
                item.left.set(item.file.chunks.size)
                item.file.chunks.forEach { work.add(item to it) }
            } else item.missing.addAll(item.file.chunks)
        }
        progress.toCheck = work.sumOf { it.second.uncompressedLength.toLong() }
        progress.checking = work.isNotEmpty()
        val next = AtomicInteger()
        coroutineScope {
            repeat(CHECKERS) {
                launch {
                    while (true) {
                        val (item, chunk) = work.getOrNull(next.getAndIncrement()) ?: break
                        ensureActive()
                        if (matches(item.channel(), chunk.offset, chunk) || copied(item, chunk)) progress.present.addAndGet(chunk.uncompressedLength.toLong())
                        else item.missed(chunk)
                        progress.checked.addAndGet(chunk.uncompressedLength.toLong())
                        if (item.left.decrementAndGet() == 0) item.close()
                    }
                }
            }
        }
        progress.checking = false
        items.filter { it.missing.isEmpty() }.forEach {
            if (it.target != it.final) touch()
            it.finish()
        }
    }

    private fun read(channel: FileChannel, offset: Long, length: Int): ByteArray? {
        val bytes = ByteArray(length)
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, offset + buffer.position()) < 0) return null
        }
        return bytes
    }

    private fun matches(channel: FileChannel, offset: Long, chunk: ChunkData): Boolean {
        val bytes = read(channel, offset, chunk.uncompressedLength) ?: return false
        return checksum(bytes) == chunk.checksum
    }

    /** Takes a piece the old version of the file already holds, wherever in it that is. */
    private fun copied(item: Item, chunk: ChunkData): Boolean {
        val old = item.old ?: return false
        val same = old.chunks.firstOrNull { it.chunkID.contentEquals(chunk.chunkID) } ?: return false
        val bytes = read(item.oldChannel(), same.offset, same.uncompressedLength) ?: return false
        if (bytes.size != chunk.uncompressedLength || checksum(bytes) != chunk.checksum) return false
        write(item, chunk.offset, bytes, bytes.size)
        return true
    }

    private fun write(item: Item, offset: Long, bytes: ByteArray, length: Int) {
        touch()
        try {
            val channel = item.channel()
            val buffer = ByteBuffer.wrap(bytes, 0, length)
            while (buffer.hasRemaining()) channel.write(buffer, offset + buffer.position())
        } catch (e: IOException) {
            throw disk(e, item.final)
        }
    }

    private fun disk(e: IOException, file: File) = SteamRefused(
        if (e.message.orEmpty().contains("ENOSPC")) "The phone ran out of room. Free some and resume." else "${file.name} could not be written: ${e.message}", e,
    )

    // ---------------------------------------------------------------- fetching

    private suspend fun fetch(items: List<Item>, cdn: Client, servers: Servers) {
        val work = ArrayList<Pair<Item, ChunkData>>()
        for (item in items) {
            item.left.set(item.missing.size)
            item.missing.sortedBy { it.offset }.forEach { work.add(item to it) }
        }
        val next = AtomicInteger()
        // how much may be in flight follows from what this phone can hold; the tuner then finds what the line carries
        val rt = Runtime.getRuntime()
        val limits = DownloadLimits.of(rt.maxMemory(), rt.availableProcessors(), work.maxOfOrNull { it.second.uncompressedLength } ?: 0)
        val tuner = Tuner(limits)
        val gate = Semaphore(limits.most)
        // JavaSteam's VZipUtil caches an 8 MiB window per ThreadLocal: confine decompression to a tiny pool that shuts down cleanly so those buffers never leak onto Dispatchers.IO.
        val unpackExecutor = Executors.newFixedThreadPool(limits.unpackers) { runnable ->
            Thread(runnable, "orion-steam-unpack").apply { isDaemon = true }
        }
        val unpacker = unpackExecutor.asCoroutineDispatcher()
        Log.i(TAG, "download: up to ${limits.most} pieces at once (starting at ${limits.start}), ${limits.unpackers} unpacking, ${work.size} pieces, heap ${rt.maxMemory() shr 20} MiB")
        try {
            coroutineScope {
                val workers = List(minOf(limits.most, work.size)) {
                    launch {
                        while (true) {
                            // a permit is held from asking for a piece until it is written, so what is in flight is what is counted
                            val more = gate.withPermit {
                                val (item, chunk) = work.getOrNull(next.getAndIncrement()) ?: return@withPermit false
                                ensureActive()
                                val bytes = piece(item.depot, chunk, cdn, servers, unpacker)
                                write(item, chunk.offset, bytes, chunk.uncompressedLength)
                                progress.present.addAndGet(chunk.uncompressedLength.toLong())
                                progress.network.addAndGet(chunk.compressedLength.toLong())
                                if (item.left.decrementAndGet() == 0) item.finish()
                                true
                            }
                            if (!more) break
                        }
                    }
                }
                val tuning = launch {
                    var held = limits.most - limits.start
                    repeat(held) { gate.acquire() }
                    var before = progress.network.get()
                    var at = SystemClock.elapsedRealtime()
                    while (true) {
                        delay(TUNE_MS)
                        val now = SystemClock.elapsedRealtime()
                        val got = progress.network.get()
                        val rate = (got - before) * 1000 / maxOf(1L, now - at)
                        before = got
                        at = now
                        val used = rt.totalMemory() - rt.freeMemory()
                        val pressure = oom.getAndSet(false) || used > rt.maxMemory() / 100 * FULL_PERCENT
                        val goal = tuner.step(rate, trouble.getAndSet(0), pressure)
                        Log.i(TAG, "download: ${rate / 1_000_000.0} MB/s, $goal at once, heap ${used shr 20} of ${rt.maxMemory() shr 20} MiB")
                        // permits are withheld to hold the number in flight down and given back to let it up
                        while (limits.most - held > goal) { gate.acquire(); held++ }
                        while (limits.most - held < goal && held > 0) { gate.release(); held-- }
                    }
                }
                workers.forEach { it.join() }
                tuning.cancel()
            }
        } finally {
            unpackExecutor.shutdown()
        }
    }

    /** Pieces that failed, and whether memory ran out, since the tuner last looked. */
    private val trouble = AtomicInteger()
    private val oom = java.util.concurrent.atomic.AtomicBoolean()

    /** One piece of a file, unpacked and proven by its checksum. */
    private suspend fun piece(
        depot: Depot, chunk: ChunkData, cdn: Client, servers: Servers, unpacker: CoroutineDispatcher,
    ): ByteArray {
        val holder = depot.info.fromApp ?: appId
        var failure: Throwable? = null
        repeat(TRIES) { attempt ->
            val server = servers.next()
            try {
                val packed = ByteArray(chunk.compressedLength)
                withTimeoutOrNull(CHUNK_MS) {
                    cdn.downloadDepotChunk(depot.info.id, chunk, server, packed, null, servers.proxy, servers.token(depot.info.id, server))
                } ?: throw IOException("a piece took too long")
                val bytes = ByteArray(chunk.uncompressedLength)
                withContext(unpacker) { DepotChunk.process(chunk, packed, bytes, depot.key) }
                return bytes
            } catch (e: OutOfMemoryError) {
                // the phone is out of room for this many pieces: the tuner takes some away, and this piece is tried again
                oom.set(true)
                failure = e
                delay(pause(attempt))
            } catch (e: Exception) {
                if (e is CancellationException) currentContextActive()
                failure = e
                if (e is SteamKitWebRequestException && e.statusCode == 403) servers.authorise(holder, depot.info.id, server)
                else {
                    Log.w(TAG, "piece failed on ${server.host} (try ${attempt + 1}): ${e.javaClass.simpleName}: ${e.message?.take(120)}")
                    trouble.incrementAndGet()
                    servers.rest(server)
                    delay(pause(attempt))
                }
            }
        }
        throw IOException("Steam's servers did not give part of the game.", failure)
    }

    private suspend fun currentContextActive() = currentCoroutineContext().ensureActive()

    private fun pause(attempt: Int) = minOf(5_000L, 250L shl minOf(attempt, 5))

    /** The content servers, taken in turn. */
    private inner class Servers {
        private var list: List<Server> = emptyList()
        var proxy: Server? = null
            private set
        private val turn = AtomicInteger()
        private val tokens = ConcurrentHashMap<String, String>()

        suspend fun read() {
            val content = checkNotNull(client.getHandler(SteamContent::class.java))
            val found = withTimeout(ASK_MS) { supervisorScope { content.getServersForSteamPipe(client.cellID ?: 0, 32, this).await() } }
            proxy = found.firstOrNull { it.useAsProxy }
            // Orion does not speak plain HTTP (Android blocks it), so a server that offers only that would fail every piece sent to it; nor are the servers made for China used
            list = found.filter {
                (it.allowedAppIds.isEmpty() || it.allowedAppIds.contains(appId)) && (it.type == "SteamCache" || it.type == "CDN") &&
                    it.protocol == Server.ConnectionProtocol.HTTPS && !it.steamChinaOnly
            }
                .sortedBy { it.weightedLoad }.take(SERVERS)
            if (list.isEmpty()) throw IOException("Steam named no download server.")
        }

        /** The next of the least loaded servers, leaving out any that failed a moment ago. */
        fun next(): Server {
            val now = SystemClock.elapsedRealtime()
            repeat(list.size) {
                val server = list[Math.floorMod(turn.getAndIncrement(), list.size)]
                if ((resting[server.host] ?: 0L) <= now) return server
            }
            return list[Math.floorMod(turn.getAndIncrement(), list.size)]
        }

        private val resting = ConcurrentHashMap<String?, Long>()

        /** A server that just failed is left alone for a while. */
        fun rest(server: Server) {
            resting[server.host] = SystemClock.elapsedRealtime() + REST_MS
        }

        fun token(depot: Int, server: Server): String? = tokens["$depot ${server.host}"]

        suspend fun authorise(holder: Int, depot: Int, server: Server) {
            val content = checkNotNull(client.getHandler(SteamContent::class.java))
            runCatching {
                withTimeout(ASK_MS) { supervisorScope { content.getCDNAuthToken(holder, depot, server.host!!, this).await() } }
            }.onSuccess { if (it.result == EResult.OK) tokens["$depot ${server.host}"] = it.token }
                .onFailure { if (it is CancellationException) currentContextActive() }
        }
    }

    // ---------------------------------------------------------------- afterwards

    /** Removes what the last version had and this one has not. */
    private fun clean(wanted: List<Depot>, config: File) {
        val now = wanted.flatMapTo(HashSet()) { depot -> depot.manifest.files.mapNotNull { clean(it.fileName)?.lowercase() } }
        for (depot in wanted) depot.old?.files.orEmpty().forEach { file ->
            val path = clean(file.fileName) ?: return@forEach
            val gone = File(folder, path)
            if (!file.flags.contains(EDepotFileFlag.Directory) && path.lowercase() !in now && gone.exists()) {
                touch()
                gone.delete()
            }
        }
        // the lists of earlier versions of these depots, with what the old downloader kept beside them
        for (depot in wanted) {
            val current = "${depot.info.id}_${depot.manifest.manifestGID}.manifest"
            config.listFiles().orEmpty().filter { it.name.startsWith("${depot.info.id}_") && it.name != current }.forEach { it.delete() }
        }
    }

    private fun readNote(note: File): Map<Int, Long>? = if (!note.isFile) null else note.readLines().mapNotNull { line ->
        val parts = line.split(' ')
        val depot = parts.getOrNull(0)?.toIntOrNull()
        val manifest = parts.getOrNull(1)?.toLongOrNull()
        if (depot == null || manifest == null) null else depot to manifest
    }.toMap()

    private fun writeNote(note: File, depots: Map<Int, Long>) {
        val part = File(note.path + ".part")
        part.writeText(depots.entries.joinToString("") { "${it.key} ${it.value}\n" })
        if (!part.renameTo(note)) {
            note.delete()
            part.renameTo(note)
        }
    }

    companion object {
        /** Beside the game's files: its file lists, and what the last finished install was. */
        const val CONFIG = ".DepotDownloader"
        private const val NOTE = "orion-installed"
        private const val REBUILD = ".orion-new"
        private const val TAG = "SteamFetch"
        /** How often the number of pieces in flight is looked at again, and the share of the heap that counts as nearly full. */
        private const val TUNE_MS = 4_000L
        private const val FULL_PERCENT = 90L
        /** The least loaded servers that are used, and how long one that failed is left out. */
        private const val SERVERS = 12
        private const val REST_MS = 30_000L
        private const val CHECKERS = 4
        private const val TRIES = 12
        private const val ASK_MS = 30_000L
        private const val MANIFEST_MS = 120_000L
        private const val CHUNK_MS = 90_000L

        /** Valve's pieces carry Adler-32 started from zero; Java's starts from one. */
        fun checksum(bytes: ByteArray): Int {
            val sum = Adler32()
            sum.update(bytes)
            val value = sum.value
            val a = Math.floorMod((value and 0xFFFF) - 1, 65521L)
            val b = Math.floorMod((value ushr 16) - bytes.size.toLong(), 65521L)
            return ((b shl 16) or a).toInt()
        }

        /** A path of a file list as one inside the game's folder; null for one that would leave it. */
        fun clean(name: String): String? {
            val parts = name.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
            if (parts.isEmpty() || parts.any { it == ".." || it.contains('\u0000') } || parts[0].equals(CONFIG, true)) return null
            return parts.joinToString("/")
        }
    }
}

/** Something a retry will not mend. */
class SteamRefused(message: String, cause: Throwable? = null) : IOException(message, cause)
