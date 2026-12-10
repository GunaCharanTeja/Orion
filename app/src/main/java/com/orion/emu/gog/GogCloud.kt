// How GOG's cloud storage for saves is spoken to (the game's own client identity, the folder templates of the remote config, the listing,
// the gzip-and-MD5 rule of the objects) was studied from GameNative (GPL-3.0) and heroic-gogdl notes; the code is Orion's own.
// This file has no Android parts, so that it can be tested on a PC.
package com.orion.emu.gog

import com.orion.emu.library.SaveState
import com.orion.emu.steam.CloudFiles
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URLEncoder
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.util.zip.GZIPOutputStream
import org.json.JSONObject

/** One place a game keeps saves, as GOG's remote config names it: the cloud folder name and the folder's template. */
data class GogSaveLocation(val name: String, val template: String)

/** What GOG's remote config says about a game's cloud saves. */
data class GogCloudConfig(val enabled: Boolean, val locations: List<GogSaveLocation>)

/** One object of the cloud listing. */
data class GogCloudObject(val name: String, val hash: String, val bytes: Long, val time: Long)

object GogCloud {
    const val HOST = "cloudstorage.gog.com"
    /** What GOG's own desktop client reports; the cloud accepts writes from it. */
    const val AGENT = "GOGGalaxyCommunicationService/2.0.18.181 (Windows_32bit) dont_sync_marker/true installation_source/gog"
    /** The MD5 the cloud lists for an object that was deleted. */
    const val DELETED = "aadd86936a80ee8a369579c3926f1b3c"
    const val LARGEST = 8L shl 20

    fun configUrl(clientId: String) = "https://remote-config.gog.com/components/galaxy_client/clients/$clientId?component_version=2.0.45"

    fun listUrl(userId: String, clientId: String) = "https://$HOST/v1/$userId/$clientId"

    /** An object's address: each part of its name encoded on its own. */
    fun objectUrl(userId: String, clientId: String, name: String): String =
        listUrl(userId, clientId) + name.replace('\\', '/').split('/').filter { it.isNotEmpty() }.joinToString("") { "/" + URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    fun gameTokenUrl(clientId: String, secret: String, refresh: String) = "https://auth.gog.com/token?" + GogAuth.query(
        "client_id" to clientId, "client_secret" to secret, "grant_type" to "refresh_token", "refresh_token" to refresh,
    )

    /** A client id or secret as GOG gives them: plain letters and digits. */
    fun validKey(text: String) = text.length in 8..128 && text.all { it.isLetterOrDigit() }

    /** The game's own client identity from its build manifest, or null when the build carries none. */
    fun credentials(manifest: GogContent.BuildManifest): Pair<String, String>? =
        (manifest.clientId to manifest.clientSecret).takeIf { validKey(it.first) && validKey(it.second) }

    /** The remote config's save places for Windows. Cloud saves enabled with no place named means the game uses Galaxy's SDK storage. */
    fun parseConfig(reply: String, clientId: String): GogCloudConfig {
        val windows = runCatching { JSONObject(reply).getJSONObject("content").getJSONObject("Windows").getJSONObject("cloudStorage") }.getOrNull()
            ?: return GogCloudConfig(false, emptyList())
        if (!windows.optBoolean("enabled", false)) return GogCloudConfig(false, emptyList())
        val array = windows.optJSONArray("locations")
        val places = (0 until (array?.length() ?: 0)).mapNotNull { i ->
            val o = array?.optJSONObject(i) ?: return@mapNotNull null
            val template = o.optString("location").trim()
            if (template.isEmpty()) null else GogSaveLocation(o.optString("name", "__default").ifEmpty { "__default" }.take(80), template.take(400))
        }
        if (places.isNotEmpty()) return GogCloudConfig(true, places)
        // no place named: the game hands its saves to Galaxy's SDK, which keeps them under a fixed folder; the whole bucket is one place
        return GogCloudConfig(true, listOf(GogSaveLocation("", "<?APPLICATION_DATA_LOCAL?>/GOG.com/Galaxy/Applications/$clientId/Storage/Shared/Files")))
    }

    private val VARIABLES = mapOf(
        "INSTALL" to "install", "SAVED_GAMES" to "Saved Games", "DOCUMENTS" to "Documents", "APPLICATION_DATA_LOCAL" to "AppData/Local",
        "APPLICATION_DATA_LOCAL_LOW" to "AppData/LocalLow", "APPLICATION_DATA_ROAMING" to "AppData/Roaming",
        // the plain Windows spellings some configs use
        "%LOCALAPPDATA%" to "AppData/Local", "%APPDATA%" to "AppData/Roaming", "%USERPROFILE%" to "",
    )

    /**
     * Where a template lies on the phone: its start (`<?VARIABLE?>` or a Windows variable) is a folder of the container's Windows user, or
     * the game's install folder; the rest is a path below it that cannot leave it. Null for a template Orion does not understand.
     */
    fun place(template: String, install: File?, user: File): File? {
        val normal = template.replace('\\', '/').trim()
        val head = Regex("^(<\\?(\\w+)\\?>|%\\w+%)").find(normal) ?: return null
        val key = head.groupValues[2].ifEmpty { head.value.uppercase() }
        val under = VARIABLES[key] ?: return null
        val rest = normal.removePrefix(head.value).split('/').filter { it.isNotEmpty() && it != "." }
        if (rest.any { it == ".." || ':' in it }) return null
        val base = if (under == "install") install ?: return null else CloudFiles.below(user, under.split('/').filter { it.isNotEmpty() })
        return CloudFiles.below(base, rest)
    }

    /** The cloud's objects of a place: the ones under its folder name (all, for a place with none), without the ones that were deleted. */
    fun parseListing(reply: String, folder: String): List<GogCloudObject> {
        val array = runCatching { org.json.JSONArray(reply) }.getOrNull() ?: return emptyList()
        val out = ArrayList<GogCloudObject>()
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val name = o.optString("name")
            val hash = o.optString("hash")
            if (name.isEmpty() || hash.isEmpty() || hash == DELETED) continue
            if (folder.isNotEmpty() && !name.startsWith("$folder/")) continue
            out += GogCloudObject(name, hash.lowercase(), o.optLong("bytes", 0).coerceAtLeast(0), time(o.optString("last_modified")))
        }
        return out
    }

    /** Seconds since 1970 of a timestamp like 2026-04-02T20:34:00.123456+00:00; 0 when it cannot be read. */
    fun time(text: String): Long = runCatching { OffsetDateTime.parse(text).toInstant().epochSecond }.getOrDefault(0L)

    /** [file] as it is sent: gzip with no time in its header, so that the same bytes always give the same packing. */
    fun gzipTo(input: InputStream, out: OutputStream) {
        out.use { GZIPOutputStream(it).use { gz -> input.copyTo(gz) } }
    }

    /** The MD5 of the gzip of [file]: what the cloud lists for an object that was sent from it. */
    fun gzippedMd5(file: File): String {
        val digest = MessageDigest.getInstance("MD5")
        file.inputStream().use { gzipTo(it, DigestOutputStream(object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
        }, digest)) }
        return hex(digest.digest())
    }

    fun md5(file: File): String {
        val digest = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return hex(digest.digest())
    }

    fun md5(bytes: ByteArray): String = hex(MessageDigest.getInstance("MD5").digest(bytes))

    /** [file] packed to a new temporary file: its bytes are what is sent, and the MD5 is the one the cloud will list. */
    fun pack(file: File, into: File): String {
        val digest = MessageDigest.getInstance("MD5")
        file.inputStream().use { gzipTo(it, DigestOutputStream(into.outputStream(), digest)) }
        return hex(digest.digest())
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    /**
     * Which side changed, by what each held when they last agreed. [plain] is the MD5 of the file on the phone, [packed] the MD5 the cloud lists,
     * [before] what was recorded when they agreed (the phone's plain MD5 and the cloud's), [same] whether the two hold the same bytes when that is
     * known (null when it is not, as for a file that was never compared).
     */
    fun state(plain: String?, packed: String?, before: Pair<String, String>?, same: Boolean?): SaveState = when {
        plain == null && packed == null -> SaveState.SAME
        plain == null -> if (before != null && before.second == packed && before.first.isNotEmpty()) SaveState.GONE_FROM_PHONE else SaveState.ONLY_CLOUD
        packed == null -> if (before != null && before.first == plain) SaveState.GONE_FROM_CLOUD else SaveState.ONLY_PHONE
        same == true -> SaveState.SAME
        before == null -> SaveState.BOTH
        else -> {
            val phoneChanged = before.first != plain
            val cloudChanged = before.second != packed
            when {
                !phoneChanged && !cloudChanged -> SaveState.SAME
                cloudChanged && !phoneChanged -> SaveState.NEWER_CLOUD
                phoneChanged && !cloudChanged -> SaveState.NEWER_PHONE
                else -> SaveState.BOTH
            }
        }
    }
}
