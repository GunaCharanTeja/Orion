package com.orion.emu.epic

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.util.zip.InflaterInputStream
import org.json.JSONObject

/** Epic's download for a game could not be read; [why] is for the person. */
class EpicContentException(val why: String) : IOException(why)

/**
 * What an Epic game's download is: the asset service's pointer to the build (a manifest address on each CDN, with the CDN's token and the
 * manifest's SHA-1), the manifest ([EpicManifest]), and the chunk files each file is cut from (fetched from the folder the manifest sits in;
 * the chunks need no token). Pure: nothing here reads the network or the disk.
 *
 * Studied from bcd-games (GPL-3.0, BCD); the code is Orion's own.
 */
object EpicContent {
    const val ASSET_HOST = "launcher-public-service-prod06.ol.epicgames.com"

    fun assetUrl(namespace: String, catalogItem: String, app: String) =
        "https://$ASSET_HOST/launcher/api/public/assets/v2/platform/Windows/namespace/${EpicAuth.encode(namespace)}" +
            "/catalogItem/${EpicAuth.encode(catalogItem)}/app/${EpicAuth.encode(app)}/label/Live"

    /** What the asset service says about one build of a game. */
    class Build(
        val buildVersion: String,
        /** The SHA-1 of the manifest file, lower-case hexadecimal, when the service gives it. */
        val manifestHash: String?,
        /** Where the manifest can be fetched on each CDN (with that CDN's token), in the service's order. */
        val manifestUrls: List<String>,
        /** The folder each manifest sits in: the chunks are below it, and they need no token. */
        val bases: List<String>,
    )

    /** An address kept only as https (the CDN's reply may say http) without credentials; null when it is not one. */
    fun secure(text: String): String? {
        val uri = runCatching { URI(text.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()
        if ((scheme != "https" && scheme != "http") || uri.host.isNullOrEmpty() || uri.userInfo != null) return null
        val port = if (uri.port == -1 || uri.port == 80 || uri.port == 443) "" else ":${uri.port}"
        return "https://" + uri.host + port + (uri.rawPath ?: "") + (uri.rawQuery?.let { "?$it" } ?: "")
    }

    /** The folder an address is in: the address without its last path part and without a query. */
    fun folderOf(url: String): String? {
        val withoutQuery = url.substringBefore('?').substringBefore('#')
        val slash = withoutQuery.lastIndexOf('/')
        if (slash < "https://".length) return null
        return withoutQuery.substring(0, slash)
    }

    /** The first element of the asset service's reply: the build's version, its manifest on each CDN and the SHA-1 of the manifest file. */
    fun parseAsset(reply: String): Build {
        val root = runCatching { JSONObject(reply) }.getOrNull() ?: throw EpicContentException("Epic's answer about this game's download was not what Orion expects.")
        val element = root.optJSONArray("elements")?.optJSONObject(0) ?: throw EpicContentException("Epic does not offer a Windows download of this game right now.")
        val version = element.optString("buildVersion").takeIf { it.isNotEmpty() && it.length <= 200 }
            ?: throw EpicContentException("Epic's answer about this game's download was not what Orion expects.")
        val list = element.optJSONArray("manifests")?.takeIf { it.length() > 0 } ?: throw EpicContentException("Epic's answer about this game's download was not what Orion expects.")
        val urls = ArrayList<String>()
        val bases = ArrayList<String>()
        for (i in 0 until minOf(list.length(), 16)) {
            val item = list.optJSONObject(i) ?: continue
            val plain = secure(item.optString("uri")) ?: continue
            val base = folderOf(plain) ?: continue
            val query = ArrayList<String>()
            item.optJSONArray("queryParams")?.let { params ->
                for (k in 0 until params.length()) {
                    val p = params.optJSONObject(k) ?: continue
                    val name = p.optString("name")
                    if (name.isNotEmpty() && p.has("value")) query += EpicAuth.encode(name) + "=" + EpicAuth.encode(p.optString("value"))
                }
            }
            urls += if (query.isEmpty()) plain else plain.substringBefore('?') + "?" + query.joinToString("&")
            bases += base
        }
        if (urls.isEmpty()) throw EpicContentException("Epic's answer about this game's download was not what Orion expects.")
        val hash = element.optString("hash").takeIf { it.length == 40 && it.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' } }?.lowercase()
        return Build(version, hash, urls, bases)
    }

    /** A locator is what [EpicManifest.chunkPath] makes: nothing else is ever appended to a CDN folder. */
    fun validLocator(text: String): Boolean {
        if (text.length > 96 || !text.endsWith(".chunk")) return false
        val parts = text.split('/')
        if (parts.size != 3 || parts[0] !in listOf("ChunksV2", "ChunksV3", "ChunksV4")) return false
        if (parts[1].length !in 2..3 || !parts[1].all { it in '0'..'9' }) return false
        val name = parts[2].removeSuffix(".chunk").split('_')
        fun upperHex(s: String, n: Int) = s.length == n && s.all { it in '0'..'9' || it in 'A'..'F' }
        return name.size == 2 && upperHex(name[0], 16) && upperHex(name[1], 32)
    }

    /**
     * The decoded bytes of an Epic chunk file. Header, little-endian: magic 0xB1FE3AA2, version, header size, body size (u32 each), GUID (16
     * bytes), rolling hash (u64), stored-as (u8: bit 0 zlib, bit 1 encrypted); later versions add a SHA-1, a hash type, the decoded size and
     * a secret GUID. The body is stored as it is or as one zlib stream. The chunk's own checksum from the manifest is the check, not the header.
     */
    fun decodeChunk(file: ByteArray, window: Long): ByteArray {
        fun u32(at: Int): Long = (0 until 4).fold(0L) { v, i -> v or ((file[at + i].toLong() and 0xff) shl (8 * i)) }
        if (file.size < 41 || u32(0) != 0xB1FE3AA2L) throw IOException("A piece from Epic was not a chunk file")
        val version = u32(4).toInt()
        val headerSize = u32(8).toInt()
        val least = mapOf(1 to 41, 2 to 62, 3 to 66, 4 to 98)[version] ?: throw IOException("A piece from Epic is in a newer format")
        if (headerSize < least || headerSize > 1024 || headerSize > file.size) throw IOException("A piece from Epic had a bad header")
        val stored = file[40].toInt() and 0xff
        if (stored and 2 != 0) throw IOException("This game's files are encrypted by Epic (a pre-release download). Orion cannot read them.")
        val bodySize = u32(12)
        if (bodySize <= 0 || bodySize > (1L shl 30) || bodySize != (file.size - headerSize).toLong()) throw IOException("A piece from Epic had the wrong size")
        if (stored and 1 == 0) {
            if (bodySize != window) throw IOException("A piece from Epic had the wrong size")
            return file.copyOfRange(headerSize, file.size)
        }
        val out = ByteArrayOutputStream(window.toInt())
        InflaterInputStream(file.inputStream(headerSize, file.size - headerSize)).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (out.size() + n > window) throw IOException("A piece from Epic unpacked to more than it should")
                out.write(buffer, 0, n)
            }
        }
        if (out.size().toLong() != window) throw IOException("A piece from Epic unpacked to the wrong size")
        return out.toByteArray()
    }

    private fun ByteArray.inputStream(offset: Int, length: Int) = java.io.ByteArrayInputStream(this, offset, length)
}
