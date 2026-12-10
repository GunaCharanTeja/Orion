package com.orion.emu.epic

import org.json.JSONArray
import org.json.JSONObject

/** One owned Epic item and what its catalog entry said. */
data class EpicItem(
    /** Epic's app name for the game: its id everywhere in Orion. */
    val id: String,
    val namespace: String,
    val catalogItemId: String,
    val kind: Kind = Kind.UNKNOWN,
    val title: String? = null,
    /** The portrait and the wide picture (https addresses from Epic's catalog). */
    val tall: String? = null,
    val wide: String? = null,
    val folderName: String? = null,
    val canRunOffline: Boolean? = null,
    val ownershipToken: Boolean? = null,
    /** A game another launcher manages (EA, Ubisoft...): Epic only lists it. */
    val thirdParty: String? = null,
    /** The catalog's extra command line for the game, passed on at Play. */
    val extraArguments: String? = null,
    /** For DLC: the catalog id of the game it belongs to. */
    val mainGame: String? = null,
) {
    enum class Kind { GAME, DLC, MOD, EXTRA, NOT_WINDOWS, UNKNOWN }

    /** What the library lists: games, and items whose catalog entry has not been read yet. */
    val listed: Boolean get() = kind == Kind.GAME && thirdParty == null
}

/**
 * The account's Epic games and their pictures: the owned records from Epic's library service (paged by a cursor), then each record's catalog
 * entry from the catalog service (a bulk call per namespace) for its title, pictures and kind. Pure: parsing only.
 */
object EpicCatalog {
    const val LIBRARY_HOST = "library-service.live.use1a.on.epicgames.com"
    const val CATALOG_HOST = "catalog-public-service-prod06.ol.epicgames.com"

    fun libraryUrl(cursor: String?): String =
        "https://$LIBRARY_HOST/library/api/public/items?includeMetadata=true" + (cursor?.let { "&cursor=" + EpicAuth.encode(it) } ?: "")

    fun bulkUrl(namespace: String, ids: List<String>): String =
        "https://$CATALOG_HOST/catalog/api/shared/namespace/${EpicAuth.encode(namespace)}/bulk/items?" + ids.joinToString("&") { "id=" + EpicAuth.encode(it) } +
            "&includeDLCDetails=true&includeMainGameDetails=true&country=US&locale=en-US"

    private fun isName(text: String, max: Int) = text.length in 1..max && text.all { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' || it == '_' || it == '-' || it == '.' }

    fun validAppName(text: String) = isName(text, 128)

    fun validNamespace(text: String) = isName(text, 64)

    fun validCatalogId(text: String) = isName(text, 64)

    class Record(val appName: String, val namespace: String, val catalogItemId: String)

    class LibraryPage(val records: List<Record>, val next: String?)

    /** One page of the library service's reply: its records (Unreal Engine's own assets, private sandboxes and unusable names dropped) and the next cursor. */
    fun parseLibraryPage(reply: String): LibraryPage? {
        val o = runCatching { JSONObject(reply) }.getOrNull() ?: return null
        val items = o.optJSONArray("records") ?: o.keys().asSequence().mapNotNull { o.optJSONArray(it) }.firstOrNull { a ->
            a.optJSONObject(0)?.let { it.has("catalogItemId") || it.has("appName") } == true
        } ?: return null
        val out = ArrayList<Record>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val app = item.optString("appName")
            val namespace = item.optString("namespace")
            val catalog = item.optString("catalogItemId")
            if (!validAppName(app) || !validNamespace(namespace) || !validCatalogId(catalog)) continue
            if (namespace == "ue") continue
            if (item.optString("sandboxType").uppercase() == "PRIVATE") continue
            out += Record(app, namespace, catalog)
        }
        val next = o.optJSONObject("responseMetadata")?.optString("nextCursor")?.takeIf { it.isNotEmpty() && it.length <= 512 && it.all { c -> c.code in 0x21..0x7E } }
        return LibraryPage(out, next)
    }

    class Details(
        val kind: EpicItem.Kind, val title: String, val tall: String?, val wide: String?, val folderName: String?,
        val canRunOffline: Boolean?, val ownershipToken: Boolean?, val thirdParty: String?, val extraArguments: String?,
        val mainGame: String? = null,
    )

    /** The bulk reply: a dictionary from catalog item id to its entry. */
    fun parseBulk(reply: String): Map<String, Details> {
        val o = runCatching { JSONObject(reply) }.getOrNull() ?: return emptyMap()
        val out = HashMap<String, Details>()
        for (key in o.keys()) {
            val value = o.opt(key)
            if (value is JSONObject) {
                val id = value.optString("id").ifEmpty { key }
                if (validCatalogId(id)) details(value)?.let { out[id] = it }
            } else if (value is JSONArray) {
                for (i in 0 until value.length()) {
                    val entry = value.optJSONObject(i) ?: continue
                    val id = entry.optString("id")
                    if (validCatalogId(id)) details(entry)?.let { out[id] = it }
                }
            }
        }
        return out
    }

    private fun details(entry: JSONObject): Details? {
        val title = entry.optString("title").trim().takeIf { it.isNotEmpty() } ?: return null
        val attributes = entry.optJSONObject("customAttributes")
        fun attribute(name: String): String? = attributes?.let { a ->
            a.optJSONObject(name)?.optString("value")?.takeIf { it.isNotEmpty() } ?: (a.opt(name) as? String)
        }
        fun flag(name: String): Boolean? = when (attribute(name)?.lowercase()) { "true", "1" -> true; "false", "0" -> false; else -> null }
        val (tall, wide) = pictures(entry.optJSONArray("keyImages"))
        val third = attribute("ThirdPartyManagedProvider")?.trim()?.takeIf { it.isNotEmpty() }?.take(40)
            ?: attribute("ThirdPartyManagedApp")?.trim()?.takeIf { it.isNotEmpty() }?.let { "yes" }
        val folder = attribute("FolderName")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 }
        val extra = (attribute("AdditionalCommandLine") ?: attribute("AdditionalCommandline"))?.trim()?.takeIf { it.isNotEmpty() && it.length <= 1500 }
        val main = entry.optJSONObject("mainGameItem")?.optString("id")?.takeIf { validCatalogId(it) }
        return Details(kind(entry), title.take(200), tall, wide, folder, flag("CanRunOffline"), flag("OwnershipToken"), third, extra, main)
    }

    /** DLC (it names a main game), a mod, an extra, a title with no Windows build, or a game. An entry that names no platforms is left listed. */
    fun kind(entry: JSONObject): EpicItem.Kind {
        if (entry.has("mainGameItem") && !entry.isNull("mainGameItem")) return EpicItem.Kind.DLC
        val categories = entry.optJSONArray("categories")
        val paths = (0 until (categories?.length() ?: 0)).mapNotNull { categories!!.optJSONObject(it)?.optString("path")?.lowercase() }
        fun has(word: String) = paths.any { it == word || it.startsWith("$word/") }
        if (has("mods")) return EpicItem.Kind.MOD
        if ((has("addons") || has("digitalextras")) && !has("games")) return EpicItem.Kind.EXTRA
        val releases = entry.optJSONArray("releaseInfo")
        val platforms = ArrayList<String>()
        for (i in 0 until (releases?.length() ?: 0)) {
            val r = releases!!.optJSONObject(i) ?: continue
            when (val p = r.opt("platform")) {
                is JSONArray -> for (k in 0 until p.length()) platforms += p.optString(k)
                is String -> platforms += p
            }
        }
        if (platforms.isNotEmpty() && platforms.none { it.lowercase().startsWith("windows") }) return EpicItem.Kind.NOT_WINDOWS
        return EpicItem.Kind.GAME
    }

    /** The portrait and the wide picture: the box art by its type name, else the offer images, else whichever picture is taller or wider. */
    fun pictures(images: JSONArray?): Pair<String?, String?> {
        val list = (0 until (images?.length() ?: 0)).mapNotNull { images!!.optJSONObject(it) }
        fun url(i: JSONObject) = imageUrl(i.optString("url"))
        fun first(type: String) = list.firstOrNull { it.optString("type") == type }?.let(::url)
        val tall = first("DieselGameBoxTall") ?: first("OfferImageTall") ?: list.firstOrNull { it.optDouble("height", 0.0) > it.optDouble("width", 0.0) && it.optDouble("width", 0.0) > 0 }?.let(::url)
        val wide = first("DieselGameBox") ?: first("OfferImageWide") ?: list.firstOrNull { it.optDouble("width", 0.0) > it.optDouble("height", 0.0) && it.optDouble("height", 0.0) > 0 }?.let(::url)
        return tall to wide
    }

    /** A picture's address kept only as https without credentials. */
    fun imageUrl(text: String?): String? {
        var t = text?.trim() ?: return null
        if (t.length > 600 || t.isEmpty()) return null
        if (t.startsWith("http://")) t = "https://" + t.drop(7)
        val uri = runCatching { java.net.URI(t) }.getOrNull() ?: return null
        return t.takeIf { uri.scheme == "https" && uri.userInfo == null && !uri.host.isNullOrEmpty() }
    }

    fun coverUrls(item: EpicItem): List<String> = listOfNotNull(item.tall, item.wide)
}
