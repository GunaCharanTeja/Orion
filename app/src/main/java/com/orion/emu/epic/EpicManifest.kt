package com.orion.emu.epic

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.InflaterInputStream
import org.json.JSONObject

/** Epic's description of a game was not what Orion expects, or is one Orion will not read. [why] is for the person. */
class EpicManifestException(val why: String) : IOException(why)

/** A chunk's identity: four little-endian 32-bit words, written as 32 upper-case hexadecimal digits. */
data class EpicGuid(val a: Int, val b: Int, val c: Int, val d: Int) {
    val hex: String get() = "%08X%08X%08X%08X".format(a, b, c, d)
}

/**
 * Epic's build manifest: the file the asset service points a build at. It names a game's files and the chunks they are made of. Two forms
 * exist and both are read: the binary one (feature level up to 21) and the older JSON one.
 *
 * Binary layout, little-endian, strings "FStrings" (an int32 length that counts the closing NUL; a negative length means UTF-16 and counts
 * characters; 0 is empty). Header: magic 0x44BEC00C, header size, decoded size, stored size (u32 each), SHA-1 of the decoded body (20 bytes),
 * stored-as (u8: bit 0 zlib, bit 1 encrypted), feature level (u32). Body: four sections that each start with their own size (u32) and data
 * version (u8): meta, chunk list (columns: GUIDs, rolling hashes, SHA-1s, groups, window sizes, file sizes), file list (columns: names,
 * symlink targets, SHA-1s, flags, install tags, chunk parts), custom fields (not read).
 *
 * Studied from bcd-games (GPL-3.0, BCD), which cites the Kaitai spec of the format; the code is Orion's own. Every length and count is
 * checked before it is used, and the body's SHA-1 against the header's.
 */
class EpicManifest {
    class Chunk(val guid: EpicGuid, val rollingHash: Long, val sha1: ByteArray, val group: Int, val window: Long, val fileSize: Long) {
        val hasSha1: Boolean get() = sha1.any { it.toInt() != 0 }
    }

    class Part(val chunk: Int, val offset: Long, val size: Long)

    class FileEntry(val name: String, val symlinkTarget: String, val sha1: ByteArray, val flags: Int, val tags: List<String>, val parts: List<Part>) {
        val size: Long get() = parts.sumOf { it.size }
        val hasSha1: Boolean get() = sha1.any { it.toInt() != 0 }
    }

    var featureLevel = 0
    var appName = ""
    var buildVersion = ""
    var launchExe = ""
    var launchCommand = ""
    var prereqName = ""
    var prereqPath = ""
    var chunks: List<Chunk> = emptyList()
    var files: List<FileEntry> = emptyList()

    val totalBytes: Long get() = files.sumOf { it.size }

    /** The bytes of the chunk files a download fetches: each chunk the files use, once. */
    val downloadBytes: Long get() = files.flatMap { f -> f.parts.map { it.chunk } }.toSet().sumOf { chunks[it].fileSize }

    /** A chunk's path below the manifest's folder: the directory follows the feature level, then the group, the rolling hash and the GUID. */
    fun chunkPath(chunk: Chunk): String {
        val directory = if (featureLevel >= 15) "ChunksV4" else if (featureLevel >= 6) "ChunksV3" else "ChunksV2"
        return directory + "/" + "%02d".format(chunk.group) + "/" + "%016X".format(chunk.rollingHash) + "_" + chunk.guid.hex + ".chunk"
    }

    private class Cursor(val bytes: ByteArray, var position: Int = 0, val limit: Int = bytes.size) {
        val remaining get() = limit - position

        fun need(n: Int) { if (n < 0 || n > remaining) throw EpicManifestException(TRUNCATED) }

        fun skip(n: Int) { need(n); position += n }

        fun u8(): Int { need(1); return bytes[position++].toInt() and 0xff }

        fun u32(): Long {
            need(4)
            val v = (bytes[position].toLong() and 0xff) or ((bytes[position + 1].toLong() and 0xff) shl 8) or
                ((bytes[position + 2].toLong() and 0xff) shl 16) or ((bytes[position + 3].toLong() and 0xff) shl 24)
            position += 4
            return v
        }

        fun i32(): Int = u32().toInt()

        fun i64(): Long {
            need(8)
            var v = 0L
            for (i in 0 until 8) v = v or ((bytes[position + i].toLong() and 0xff) shl (8 * i))
            position += 8
            return v
        }

        fun take(n: Int): ByteArray { need(n); return bytes.copyOfRange(position, position + n).also { position += n } }

        fun guid() = EpicGuid(i32(), i32(), i32(), i32())

        /** An FString. Text longer than 64 KiB is not a name or an argument line. */
        fun string(): String {
            val length = i32()
            if (length <= -65_536 || length >= 65_536) throw EpicManifestException(MALFORMED)
            if (length == 0) return ""
            if (length > 0) {
                val raw = take(length)
                if (raw.last().toInt() != 0) throw EpicManifestException(MALFORMED)
                return String(raw, 0, raw.size - 1, Charsets.UTF_8)
            }
            val raw = take(-length * 2)
            if (raw[raw.size - 1].toInt() != 0 || raw[raw.size - 2].toInt() != 0) throw EpicManifestException(MALFORMED)
            return String(raw, 0, raw.size - 2, Charsets.UTF_16LE)
        }

        /** A section: its size covers itself, so the cursor for its contents ends where it does. */
        fun section(): Pair<Cursor, Int> {
            val start = position
            val size = u32()
            if (size < 5 || size > limit - start) throw EpicManifestException(MALFORMED)
            val inner = Cursor(bytes, position, start + size.toInt())
            val version = inner.u8()
            position = start + size.toInt()
            return inner to version
        }
    }

    companion object {
        const val NEWEST_LEVEL = 21
        const val MAX_BODY = 512 shl 20
        const val MAX_CHUNKS = 4_000_000
        const val MAX_FILES = 2_000_000
        const val MAX_PARTS = 12_000_000
        private const val MALFORMED = "Epic's description of this game was not what Orion expects (it may have changed). Try again later."
        private const val TRUNCATED = MALFORMED

        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

        /** The manifest in [data], as the CDN serves it. */
        fun parse(data: ByteArray): EpicManifest {
            val first = data.firstOrNull { it.toInt() !in listOf(0x20, 0x09, 0x0A, 0x0D, 0xEF - 256, 0xBB - 256, 0xBF - 256) }
            if (first != null && first.toInt() == 0x7B) return parseJson(data)
            if (data.size < 41) throw EpicManifestException(MALFORMED)
            val header = Cursor(data.copyOf(minOf(data.size, 4096)))
            if (header.u32() != 0x44BEC00CL) throw EpicManifestException(MALFORMED)
            val headerSize = header.u32().toInt()
            val decodedSize = header.u32().toInt()
            val storedSize = header.u32().toInt()
            val sha = header.take(20)
            val storedAs = header.u8()
            val level = header.u32().toInt()
            if (headerSize < 41 || headerSize > data.size || storedSize < 0 || storedSize > data.size - headerSize || decodedSize < 0 || decodedSize > MAX_BODY) {
                throw EpicManifestException(MALFORMED)
            }
            if (storedAs and 2 != 0) throw EpicManifestException("This build of the game is encrypted by Epic (a pre-release download). Orion cannot read it.")
            if (level > NEWEST_LEVEL) throw EpicManifestException("Epic describes this game in a newer format than this version of Orion reads.")
            val stored = data.copyOfRange(headerSize, headerSize + storedSize)
            val body = if (storedAs and 1 != 0) inflate(stored, MAX_BODY) else stored
            if (body.size != decodedSize) throw EpicManifestException(MALFORMED)
            if (!MessageDigest.getInstance("SHA-1").digest(body).contentEquals(sha)) throw EpicManifestException(MALFORMED)

            val cursor = Cursor(body)
            val m = EpicManifest()
            m.featureLevel = level

            val (meta, _) = cursor.section()
            meta.u32(); meta.u8(); meta.u32() // feature level again, is file data, app id
            m.appName = meta.string()
            m.buildVersion = meta.string()
            m.launchExe = meta.string()
            m.launchCommand = meta.string()
            val prereqs = meta.u32().toInt()
            if (prereqs < 0 || prereqs > 1024) throw EpicManifestException(MALFORMED)
            repeat(prereqs) { meta.string() }
            m.prereqName = meta.string()
            m.prereqPath = meta.string()
            meta.string() // prerequisite arguments

            val (list, _) = cursor.section()
            val chunkCount = list.u32().toInt()
            if (chunkCount < 0 || chunkCount > MAX_CHUNKS || chunkCount.toLong() * (16 + 8 + 20 + 1 + 4 + 8) > list.remaining) throw EpicManifestException(MALFORMED)
            val guids = List(chunkCount) { list.guid() }
            val hashes = List(chunkCount) { list.i64() }
            val shas = List(chunkCount) { list.take(20) }
            val groups = List(chunkCount) { list.u8() }
            val windows = List(chunkCount) { list.u32() }
            val sizes = List(chunkCount) { list.i64() }
            val index = HashMap<EpicGuid, Int>(chunkCount * 2)
            val chunks = ArrayList<Chunk>(chunkCount)
            for (i in 0 until chunkCount) {
                if (windows[i] <= 0 || windows[i] > (1L shl 30) || sizes[i] <= 0 || sizes[i] > (1L shl 30)) throw EpicManifestException(MALFORMED)
                if (index.put(guids[i], i) != null) throw EpicManifestException(MALFORMED)
                chunks += Chunk(guids[i], hashes[i], shas[i], groups[i], windows[i], sizes[i])
            }
            m.chunks = chunks

            val (fileList, _) = cursor.section()
            val fileCount = fileList.u32().toInt()
            if (fileCount < 0 || fileCount > MAX_FILES || fileCount.toLong() * (4 + 4 + 20 + 1 + 4 + 4) > fileList.remaining) throw EpicManifestException(MALFORMED)
            val names = List(fileCount) { fileList.string() }
            val links = List(fileCount) { fileList.string() }
            val fileShas = List(fileCount) { fileList.take(20) }
            val flags = List(fileCount) { fileList.u8() }
            val tags = List(fileCount) {
                val count = fileList.u32().toInt()
                if (count < 0 || count > 4096) throw EpicManifestException(MALFORMED)
                List(count) { fileList.string() }
            }
            var partTotal = 0
            val parts = List(fileCount) {
                val count = fileList.u32().toInt()
                partTotal += count
                if (count < 0 || count.toLong() * 28 > fileList.remaining || partTotal > MAX_PARTS) throw EpicManifestException(MALFORMED)
                List(count) {
                    val start = fileList.position
                    val size = fileList.u32().toInt()
                    if (size < 28 || size > fileList.remaining + 4) throw EpicManifestException(MALFORMED)
                    val guid = fileList.guid()
                    val offset = fileList.u32()
                    val length = fileList.u32()
                    val chunk = index[guid] ?: throw EpicManifestException(MALFORMED)
                    if (offset + length > chunks[chunk].window) throw EpicManifestException(MALFORMED)
                    fileList.position = start + size
                    Part(chunk, offset, length)
                }
            }
            m.files = List(fileCount) { FileEntry(names[it], links[it], fileShas[it], flags[it], tags[it], parts[it]) }
            return m
        }

        /** A blob's bytes: three decimal digits per byte ("012255" is [12, 255]). */
        fun jsonBlob(text: String?): ByteArray {
            if (text == null || text.length % 3 != 0 || text.length > 3 * 64 || !text.all { it in '0'..'9' }) throw EpicManifestException(MALFORMED)
            return ByteArray(text.length / 3) { i ->
                val v = (text[i * 3] - '0') * 100 + (text[i * 3 + 1] - '0') * 10 + (text[i * 3 + 2] - '0')
                if (v > 255) throw EpicManifestException(MALFORMED)
                v.toByte()
            }
        }

        /** A blob of at most eight bytes as a little-endian number. */
        fun jsonNumber(text: String?): Long {
            val bytes = jsonBlob(text)
            if (bytes.size > 8) throw EpicManifestException(MALFORMED)
            var n = 0L
            bytes.forEachIndexed { i, b -> n = n or ((b.toLong() and 0xff) shl (8 * i)) }
            return n
        }

        /** A GUID key: 32 hex digits, the four words big-endian as written. */
        fun jsonGuid(text: String): EpicGuid {
            if (text.length != 32) throw EpicManifestException(MALFORMED)
            val w = (0 until 4).map { text.substring(it * 8, it * 8 + 8).toLongOrNull(16)?.toInt() ?: throw EpicManifestException(MALFORMED) }
            return EpicGuid(w[0], w[1], w[2], w[3])
        }

        private fun sha1Hex(text: String): ByteArray? {
            if (text.length != 40) return null
            return ByteArray(20) { text.substring(it * 2, it * 2 + 2).toIntOrNull(16)?.toByte() ?: return null }
        }

        /** The JSON manifest: the same lists as the binary one, the same bounds, the same results. */
        fun parseJson(data: ByteArray): EpicManifest {
            if (data.size > MAX_BODY) throw EpicManifestException(MALFORMED)
            val root = runCatching { JSONObject(String(data, Charsets.UTF_8).trimStart('﻿')) }.getOrNull() ?: throw EpicManifestException(MALFORMED)
            val sizes = root.optJSONObject("ChunkFilesizeList")
            val hashes = root.optJSONObject("ChunkHashList")
            val groups = root.optJSONObject("DataGroupList")
            val fileList = root.optJSONArray("FileManifestList")
            if (sizes == null || hashes == null || groups == null || fileList == null) throw EpicManifestException(MALFORMED)
            if (root.optBoolean("bIsFileData", false)) throw EpicManifestException(MALFORMED)
            val shas = root.optJSONObject("ChunkShaList")
            val level = if (root.has("ManifestFileVersion")) jsonNumber(root.optString("ManifestFileVersion")) else 13L
            if (level > NEWEST_LEVEL) throw EpicManifestException("Epic describes this game in a newer format than this version of Orion reads.")
            if (sizes.length() > MAX_CHUNKS || fileList.length() > MAX_FILES) throw EpicManifestException(MALFORMED)

            val m = EpicManifest()
            m.featureLevel = level.toInt()
            m.appName = root.optString("AppNameString")
            m.buildVersion = root.optString("BuildVersionString")
            m.launchExe = root.optString("LaunchExeString")
            m.launchCommand = root.optString("LaunchCommand")
            m.prereqName = root.optString("PrereqName")
            m.prereqPath = root.optString("PrereqPath")

            val index = HashMap<EpicGuid, Int>()
            val chunks = ArrayList<Chunk>()
            for (key in sizes.keys().asSequence().toList().sorted()) {
                val guid = jsonGuid(key)
                val fileSize = jsonNumber(sizes.optString(key))
                if (fileSize <= 0 || fileSize > (1L shl 30)) throw EpicManifestException(MALFORMED)
                var sha = ByteArray(20)
                if (shas != null && shas.has(key)) sha = sha1Hex(shas.optString(key)) ?: throw EpicManifestException(MALFORMED)
                val rolling = jsonNumber(hashes.optString(key))
                val group = jsonNumber(groups.optString(key)).toInt() and 0xff
                if (index.put(guid, chunks.size) != null) throw EpicManifestException(MALFORMED)
                // the JSON form stores no window size: the chunks of that era are 1 MiB
                chunks += Chunk(guid, rolling, sha, group, 1L shl 20, fileSize)
            }
            m.chunks = chunks

            var partTotal = 0
            val files = ArrayList<FileEntry>()
            for (i in 0 until fileList.length()) {
                val item = fileList.optJSONObject(i) ?: throw EpicManifestException(MALFORMED)
                val name = item.optString("Filename").takeIf { it.isNotEmpty() } ?: throw EpicManifestException(MALFORMED)
                val chunkParts = item.optJSONArray("FileChunkParts") ?: throw EpicManifestException(MALFORMED)
                val sha = jsonBlob(item.optString("FileHash"))
                if (sha.size != 20) throw EpicManifestException(MALFORMED)
                var flags = 0
                if (item.optBoolean("bIsReadOnly")) flags = flags or 1
                if (item.optBoolean("bIsCompressed")) flags = flags or 2
                if (item.optBoolean("bIsUnixExecutable")) flags = flags or 4
                val tags = item.optJSONArray("InstallTags")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
                partTotal += chunkParts.length()
                if (partTotal > MAX_PARTS) throw EpicManifestException(MALFORMED)
                val parts = ArrayList<Part>()
                for (k in 0 until chunkParts.length()) {
                    val p = chunkParts.optJSONObject(k) ?: throw EpicManifestException(MALFORMED)
                    val chunk = index[jsonGuid(p.optString("Guid"))] ?: throw EpicManifestException(MALFORMED)
                    val offset = jsonNumber(p.optString("Offset"))
                    val size = jsonNumber(p.optString("Size"))
                    if (offset < 0 || size < 0 || offset + size > chunks[chunk].window) throw EpicManifestException(MALFORMED)
                    parts += Part(chunk, offset, size)
                }
                files += FileEntry(name, item.optString("SymlinkTarget"), sha, flags, tags, parts)
            }
            m.files = files
            return m
        }

        private fun inflate(stored: ByteArray, limit: Int): ByteArray {
            val out = ByteArrayOutputStream()
            try {
                InflaterInputStream(stored.inputStream()).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (out.size() + n > limit) throw EpicManifestException(MALFORMED)
                        out.write(buffer, 0, n)
                    }
                }
            } catch (e: EpicManifestException) {
                throw e
            } catch (e: IOException) {
                throw EpicManifestException(MALFORMED)
            }
            return out.toByteArray()
        }
    }
}
