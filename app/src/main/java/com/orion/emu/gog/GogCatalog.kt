package com.orion.emu.gog

import org.json.JSONObject

/** One game on the account's GOG list. */
data class GogProduct(val id: String, val title: String, val image: String?, val cover: String? = null, val background: String? = null)

/**
 * The account's GOG games and their pictures: the owned list is one call per page of embed.gog.com's getFilteredProducts (Windows games
 * only); the tall cover and the backdrop come from GOG's public game database, with the list's own picture as the fallback.
 */
object GogCatalog {
    fun pageUrl(page: Int) = "https://embed.gog.com/account/getFilteredProducts?mediaType=1&page=${maxOf(1, page)}"

    fun gamesDbUrl(id: String) = "https://gamesdb.gog.com/platforms/gog/external_releases/$id"

    fun validId(id: String) = id.length in 1..20 && id.all { it in '0'..'9' }

    /** One page of the owned list: the Windows games on it, and how many pages there are. Null when the reply is not a list. */
    fun parsePage(reply: String): Pair<List<GogProduct>, Int>? {
        val o = runCatching { JSONObject(reply) }.getOrNull() ?: return null
        val items = o.optJSONArray("products") ?: return null
        val pages = o.optInt("totalPages", 1).coerceIn(1, 1000)
        val out = ArrayList<GogProduct>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.opt("id")?.toString().orEmpty()
            val title = item.optString("title").trim()
            val windows = item.optJSONObject("worksOn")?.optBoolean("Windows", false) ?: false
            if (!validId(id) || title.isEmpty() || !windows) continue
            out += GogProduct(id, title.take(200), imageBase(item.optString("image").takeIf { it.isNotEmpty() }))
        }
        return out to pages
    }

    /** The list's picture base ("//images-1.gog-statics.com/<hash>"), kept only when it is one of GOG's image hosts. */
    fun imageBase(text: String?): String? {
        if (text == null || !text.startsWith("//") || text.length >= 200) return null
        if (!GogAuth.trusted("https:${text}_800.jpg")) return null
        return text.takeIf { t -> t.drop(2).all { it.code < 128 && (it.isLetterOrDigit() || it in "-._/") } }
    }

    /** gamesdb's tall cover and backdrop: `url_format` with its `{formatter}` empty (the original picture) and `{ext}` jpg. */
    fun parseGamesDb(reply: String): Pair<String?, String?> {
        val game = runCatching { JSONObject(reply).optJSONObject("game") }.getOrNull() ?: return null to null
        fun picture(key: String): String? {
            val format = game.optJSONObject(key)?.optString("url_format")?.takeIf { it.isNotEmpty() } ?: return null
            val filled = format.replace("{formatter}", "").replace("{ext}", "jpg")
            return filled.takeIf { GogAuth.trusted(it) && it.length < 400 }
        }
        return (picture("vertical_cover") ?: picture("cover")) to picture("background")
    }

    /** The addresses to try for a game's cover, in order. */
    fun coverUrls(p: GogProduct): List<String> = listOfNotNull(p.cover, p.image?.let { "https:${it}_800.jpg" }).filter { GogAuth.trusted(it) }

    /** The addresses to try for a game's backdrop, in order. */
    fun heroUrls(p: GogProduct): List<String> = listOfNotNull(p.background, p.image?.let { "https:${it}_bg_crop_1920x655.jpg" }).filter { GogAuth.trusted(it) }
}
