package com.orion.emu.library

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Finds cover art for a game. In order: the store the game's own files name (GOG, then Steam), Steam's store search by
 * name, SteamGridDB (needs a key). A match by name is checked against the year the program was built, so that a newer
 * remake of the same name does not take an older game's place.
 */
class ArtFinder(
    private val steamGridKey: String,
    private val fetch: (url: String, bearer: String?) -> String? = ::httpText,
) {

    enum class Source { GOG, STEAM, STEAMGRIDDB }

    /**
     * A game a source knows, with the pictures to try for it, best first: [covers] are tall, [wides] are landscape covers
     * that carry the title, [heroes] are large backgrounds. [trailer] is an HLS stream with sound, [clip] a short MP4.
     */
    data class Match(
        val source: Source,
        val id: String,
        val title: String,
        val year: Int?,
        val covers: List<String>,
        val heroes: List<String> = emptyList(),
        val wides: List<String> = emptyList(),
        val logos: List<String> = emptyList(),
        val steamId: String? = null,
        val trailer: String? = null,
        val clip: String? = null,
    )

    /** The best match for a game with all its media, or null when no source knows it. */
    fun find(identity: GameIdentifier.Identity, builtYear: Int?): Match? {
        val match = identity.gogId?.let { gog(it) }?.let { withTallCovers(it, identity.steamId) }
            ?: identity.steamId?.let { steamById(it.toString(), identity.name) }
            ?: (listOf(identity.name) + identity.others).firstNotNullOfOrNull { byName(it, builtYear) }
        return match?.let(::complete)
    }

    /** Adds everything the stores have for a match: wide covers, backgrounds, logo and trailers. */
    fun complete(match: Match): Match {
        if (match.source == Source.STEAMGRIDDB) return withSteamGridArt(match)
        val id = match.steamId ?: return match
        val store = storeMedia(id)
        return match.copy(
            covers = (store?.covers.orEmpty() + match.covers).distinct(),
            wides = (store?.wides.orEmpty() + "$STEAM_CDN$id/header.jpg" + match.wides).distinct(),
            heroes = (store?.heroes.orEmpty() + "$STEAM_CDN$id/library_hero.jpg" + match.heroes).distinct(),
            logos = (listOf("$STEAM_CDN$id/logo.png") + match.logos).distinct(),
            trailer = store?.trailer ?: match.trailer,
            clip = store?.clip ?: match.clip,
        )
    }

    /** One picture the user may take: where it comes from, its addresses (best first) and smaller ones to show it by. */
    data class Offer(val from: String, val full: List<String>, val preview: List<String> = full)

    /** Every picture the sources have of a game, by kind. [source] and [sourceId] say where it was found. */
    fun offers(steamId: String?, source: Source?, sourceId: String?, title: String): Map<LibraryStore.Art, List<Offer>> {
        val all = LibraryStore.Art.entries.associateWith { ArrayList<Offer>() }
        fun add(kind: LibraryStore.Art, from: String, addresses: List<String>) {
            if (addresses.isNotEmpty()) all.getValue(kind).add(Offer(from, addresses.distinct()))
        }
        if (steamId != null) {
            val store = storeMedia(steamId)
            add(LibraryStore.Art.COVER, "Steam", store?.covers.orEmpty() + tallCovers(steamId))
            add(LibraryStore.Art.WIDE, "Steam", store?.wides.orEmpty().take(1))
            add(LibraryStore.Art.WIDE, "Steam", listOf("$STEAM_CDN$steamId/header.jpg"))
            add(LibraryStore.Art.HERO, "Steam", store?.heroes.orEmpty() + "$STEAM_CDN$steamId/library_hero.jpg")
            add(LibraryStore.Art.LOGO, "Steam", listOf("$STEAM_CDN$steamId/logo.png"))
        }
        if (source == Source.GOG && sourceId != null) gog(sourceId)?.let { found ->
            add(LibraryStore.Art.COVER, "GOG", found.covers)
            found.heroes.forEach {
                add(LibraryStore.Art.HERO, "GOG", listOf(it))
                add(LibraryStore.Art.WIDE, "GOG", listOf(it))
            }
            add(LibraryStore.Art.LOGO, "GOG", found.logos)
        }
        val grid = when {
            steamId != null -> "steam/$steamId"
            source == Source.STEAMGRIDDB && sourceId != null -> "game/$sourceId"
            else -> steamGridSearch(title).firstOrNull()?.let { "game/${it.id}" }
        }
        if (grid != null) {
            val kinds = mapOf(
                LibraryStore.Art.COVER to "grids/$grid?dimensions=600x900&",
                LibraryStore.Art.WIDE to "grids/$grid?dimensions=920x430,460x215&",
                LibraryStore.Art.HERO to "heroes/$grid?",
                LibraryStore.Art.LOGO to "logos/$grid?",
            )
            for ((kind, path) in kinds) gridItems(path + GRID_FILTER).take(MOST_OFFERS).forEach { item ->
                val full = item.optString("url")
                val thumb = item.optString("thumb").takeIf { it.startsWith("https://") }
                all.getValue(kind).add(Offer("SteamGridDB", listOf(full), listOfNotNull(thumb, full)))
            }
        }
        return all
    }

    /** Every background known for a game by its Steam id: the store's own first, then SteamGridDB's. */
    fun heroes(steamId: String): List<String> = (
        storeMedia(steamId)?.heroes.orEmpty() + "$STEAM_CDN$steamId/library_hero.jpg" +
            gridUrls("heroes/steam/$steamId?types=static&nsfw=false&humor=false")
        ).distinct()

    /** The pictures of one SteamGridDB list, the best liked first; none without a key. */
    private fun gridUrls(path: String): List<String> = gridItems(path).map { it.optString("url") }.take(4)

    private fun gridItems(path: String): List<JSONObject> = if (steamGridKey.isEmpty()) emptyList() else
        json("$STEAMGRID/$path", steamGridKey)?.optJSONArray("data")?.objects().orEmpty()
            .filter { it.optString("url").startsWith("https://") }.sortedByDescending { it.optInt("score") }

    /** One video of a store's list: an HLS stream with sound, a short MP4 and a still. */
    data class Video(val title: String, val trailer: String?, val clip: String?, val picture: String?)

    private class StoreMedia(val covers: List<String>, val wides: List<String>, val heroes: List<String>, val videos: List<Video>) {
        val trailer get() = videos.firstOrNull()?.trailer
        val clip get() = videos.firstOrNull()?.clip
    }

    /** Steam's list of a game's current assets (no key needed). Newer games keep them at addresses that cannot be guessed. */
    private fun storeMedia(id: String): StoreMedia? {
        val number = id.toIntOrNull() ?: return null
        val request = """{"ids":[{"appid":$number}],"context":{"language":"english","country_code":"US"},"data_request":{"include_assets":true,"include_trailers":true}}"""
        val item = json("https://api.steampowered.com/IStoreBrowseService/GetItems/v1?input_json=" + encode(request))
            ?.optJSONObject("response")?.optJSONArray("store_items")?.optJSONObject(0) ?: return null
        val assets = item.optJSONObject("assets")
        val format = assets?.optString("asset_url_format").orEmpty()
        fun asset(vararg keys: String) = keys.mapNotNull { key ->
            assets?.optString(key)?.takeIf { it.isNotEmpty() && "\${FILENAME}" !in it && format.isNotEmpty() }
                ?.let { ASSETS + format.replace("\${FILENAME}", it) }
        }
        // older games have no highlighted trailer, only others
        val trailers = item.optJSONObject("trailers")
        val all = listOf("highlights", "other_trailers").flatMap { trailers?.optJSONArray(it)?.objects().orEmpty() }
        return StoreMedia(
            asset("library_capsule_2x", "library_capsule"),
            asset("main_capsule", "header_2x", "header"),
            asset("library_hero", "library_hero_2x"),
            bestFirst(item.optString("name"), all).mapNotNull(::video),
        )
    }

    private fun video(item: JSONObject): Video? {
        fun file(list: String, field: String, wanted: (JSONObject) -> Boolean) =
            item.optJSONArray(list)?.objects()?.firstOrNull(wanted)?.optString(field)?.takeIf { it.isNotEmpty() }?.let { TRAILERS + it }
        val trailer = file("adaptive_trailers", "cdn_path") { it.optString("encoding") == "hls_h264" }
        val clip = file("microtrailer", "filename") { it.optString("type") == "video/mp4" }
        if (trailer == null && clip == null) return null
        val format = item.optString("trailer_url_format")
        val still = item.optString("screenshot_medium").ifEmpty { item.optString("screenshot_small") }
        val picture = if (format.isEmpty() || still.isEmpty()) null else ASSETS + format.replace("\${FILENAME}", still)
        return Video(item.optString("trailer_name").ifEmpty { "Video" }, trailer, clip, picture)
    }

    /** The trailers of a game the store knows by its Steam id: HLS and MP4. Null when the store could not be asked. */
    fun trailers(steamId: String): Pair<String?, String?>? = storeMedia(steamId)?.let { it.trailer to it.clip }

    /** Every video the store has for a game, the one that would be picked first. Null when the store could not be asked. */
    fun videos(steamId: String): List<Video>? = storeMedia(steamId)?.videos

    /**
     * The trailer that shows the game itself. Stores list the newest first, which for a long-lived game is some update:
     * Grand Theft Auto V's list begins with dozens of GTA Online ones. Those are passed over, and one that carries the
     * game's name or announces its release is preferred.
     */
    private fun bestFirst(game: String, trailers: List<JSONObject>): List<JSONObject> {
        val name = normal(game.replace(VERSION_WORDS, ""))
        fun rank(trailer: JSONObject): Int {
            val title = trailer.optString("trailer_name")
            return when {
                EXTRAS.findAll(title).any { !game.contains(it.value, ignoreCase = true) } -> 0
                name.isNotEmpty() && name in normal(title) -> 3
                RELEASE.containsMatchIn(title) -> 2
                else -> 1
            }
        }
        // a stable sort: the store's order decides between equals
        return trailers.sortedByDescending(::rank)
    }

    private fun byName(name: String, builtYear: Int?): Match? =
        pick(name, steamSearch(name), builtYear) ?: pick(name, steamGridSearch(name), builtYear)?.let(::withSteamGridArt)

    /** GOG's box art is small. Steam's tall covers of the same game go first when they can be told apart safely. */
    private fun withTallCovers(match: Match, steamId: Int?): Match {
        val id = steamId?.toString() ?: pick(match.title, steamSearch(match.title), match.year)?.takeIf {
            score(match.title, it.title) >= 2 && (it.year == null || match.year == null || it.year <= match.year + 1)
        }?.id ?: return match
        return match.copy(covers = tallCovers(id) + match.covers, steamId = id)
    }

    /** A game the folder names by its Steam id, with the store's own title where the store still has one. */
    private fun steamById(id: String, fallback: String): Match? {
        val data = steamDetails(id)
        // a folder can carry an id that belongs to no game (copies often do): without a store entry or any picture, the name decides
        if (data == null && !exists("$STEAM_CDN$id/header.jpg")) return null
        val title = GameIdentifier.tidy(data?.optString("name").orEmpty()).ifEmpty { fallback }
        return steam(id, title, data?.let(::releaseYear))
    }

    private fun exists(url: String): Boolean = runCatching {
        val connection = open(url, null)
        try {
            connection.requestMethod = "HEAD"
            connection.responseCode == 200
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)

    /** Everything the name could mean, for the user to choose from; [complete] the chosen one. */
    fun search(term: String): List<Match> {
        val steam = steamSearch(term)
        val grid = steamGridSearch(term).filter { g -> steam.none { normal(it.title) == normal(g.title) } }
        return steam + grid.take(6).map(::withSteamGridArt).filter { it.covers.isNotEmpty() }
    }

    fun gog(id: String): Match? {
        if (id.any { !it.isDigit() }) return null
        val json = json("https://api.gog.com/v2/games/$id?locale=en-US") ?: return null
        val product = json.optJSONObject("_embedded")?.optJSONObject("product") ?: return null
        val links = json.optJSONObject("_links") ?: return null
        fun link(name: String) = links.optJSONObject(name)?.optString("href")?.takeIf { it.startsWith("https://") }
        val cover = link("boxArtImage") ?: return null
        val backgrounds = listOfNotNull(link("galaxyBackgroundImage"), link("backgroundImage"))
        return Match(
            Source.GOG, id, GameIdentifier.tidy(product.optString("title")).ifEmpty { return null },
            year(product.optString("globalReleaseDate")), listOf(cover),
            heroes = backgrounds, wides = backgrounds, logos = listOfNotNull(link("logo")),
        )
    }

    private fun tallCovers(id: String) = listOf("$STEAM_CDN$id/library_600x900_2x.jpg", "$STEAM_CDN$id/library_600x900.jpg")

    private fun steam(id: String, title: String, year: Int?) = Match(
        Source.STEAM, id, title, year,
        tallCovers(id) + "$STEAM_CDN$id/header.jpg",
        steamId = id,
    )

    private fun steamSearch(term: String): List<Match> {
        val items = json("https://store.steampowered.com/api/storesearch/?l=english&cc=US&term=" + encode(query(term)))
            ?.optJSONArray("items") ?: return emptyList()
        return items.objects().filter { it.optInt("id") > 0 }.map { steam(it.optInt("id").toString(), GameIdentifier.tidy(it.optString("name")), null) }
    }

    private fun steamDetails(id: String): JSONObject? =
        json("https://store.steampowered.com/api/appdetails?l=english&filters=basic,release_date&appids=$id")
            ?.optJSONObject(id)?.optJSONObject("data")

    private fun releaseYear(details: JSONObject): Int? = year(details.optJSONObject("release_date")?.optString("date").orEmpty())

    private fun steamYear(id: String): Int? = steamDetails(id)?.let(::releaseYear)

    private fun steamGridSearch(term: String): List<Match> {
        if (steamGridKey.isEmpty()) return emptyList()
        val data = json("$STEAMGRID/search/autocomplete/" + encode(query(term)).replace("+", "%20"), steamGridKey)
            ?.optJSONArray("data") ?: return emptyList()
        return data.objects().filter { it.optInt("id") > 0 }.map {
            val released = it.optLong("release_date")
            val year = if (released > 0) 1970 + (released / 31_556_952L).toInt() else null
            Match(Source.STEAMGRIDDB, it.optInt("id").toString(), GameIdentifier.tidy(it.optString("name")), year, emptyList())
        }
    }

    private fun withSteamGridArt(match: Match): Match {
        if (match.source != Source.STEAMGRIDDB || match.covers.isNotEmpty()) return match
        return match.copy(
            covers = gridUrls("grids/game/${match.id}?dimensions=600x900&types=static&nsfw=false&humor=false"),
            wides = gridUrls("grids/game/${match.id}?dimensions=920x430,460x215&types=static&nsfw=false&humor=false"),
            heroes = gridUrls("heroes/game/${match.id}?types=static&nsfw=false&humor=false"),
            logos = gridUrls("logos/game/${match.id}?types=static&nsfw=false&humor=false"),
        )
    }

    /**
     * Takes the candidate whose name fits best. Among equally named ones, a game released after the program was built
     * (a year of grace for early builds) loses against one that was already out.
     */
    private fun pick(name: String, candidates: List<Match>, builtYear: Int?): Match? {
        val scored = candidates.map { it to score(name, it.title) }.filter { it.second > 0 }
        val best = scored.maxOfOrNull { it.second } ?: return null
        val equal = scored.filter { it.second == best }.map { it.first }
        if (builtYear == null) return equal.first()
        var latest: Match? = null
        for (candidate in equal.take(4)) {
            val released = candidate.year ?: if (candidate.source == Source.STEAM) steamYear(candidate.id) else null
            val dated = candidate.copy(year = released)
            if (released == null || released <= builtYear + 1) return dated
            if (latest == null || released < latest.year!!) latest = dated
        }
        return latest
    }

    private fun json(url: String, bearer: String? = null): JSONObject? =
        fetch(url, bearer)?.let { runCatching { JSONObject(it) }.getOrNull() }

    companion object {
        private const val STEAM_CDN = "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/"
        private const val STEAMGRID = "https://www.steamgriddb.com/api/v2"
        private const val ASSETS = "https://shared.akamai.steamstatic.com/store_item_assets/"
        private const val TRAILERS = "https://video.akamai.steamstatic.com/store_trailers/"
        private val EDITION = Regex("""(?i)[\s\-–]*\b(the )?(complete|definitive|legendary|goty|game of the year|deluxe|ultimate|enhanced|gold)( edition)?\b""")
        /** Raised whenever the choice of trailer changes, so that games already in the library get the better one. */
        const val TRAILER_RULE = 1
        /** The same for the choice of background. */
        const val HERO_RULE = 1
        private const val GRID_FILTER = "types=static&nsfw=false&humor=false"
        private const val MOST_OFFERS = 24
        private val EXTRAS = Regex("""(?i)\bonline\b|\bcontent pack\b|\bdlc\b|\bupdate\b|\bseason pass\b|\bsoundtrack\b|\bexpansion\b""")
        private val RELEASE = Regex("""(?i)\b(launch|release|official|out now)\b""")
        private val VERSION_WORDS = Regex("""(?i)[\s:\-–]*\b(the )?(legacy|enhanced|remastered|complete|definitive|goty|game of the year|ultimate|gold)( edition)?\b""")
        private val YEAR_SUFFIX = Regex("""\s*\((19|20)\d\d\)""")

        private val LAST_EDITION = Regex("""(?i)[\s\-–]+(the )?(complete|definitive|legendary|goty|game of the year|deluxe|ultimate|enhanced|gold)( edition)?\s*$""")

        private fun bare(name: String) = name.replace(YEAR_SUFFIX, "").trim()

        /** What to type into a store's search: no year, no edition and no dash between title and subtitle. */
        fun query(name: String): String =
            bare(name).replace(LAST_EDITION, "").replace(Regex("""\s+-\s+"""), " ").trim().ifEmpty { bare(name) }

        private fun normal(name: String) = bare(name).lowercase()
            .replace(Regex("""\bii\b"""), "2").replace(Regex("""\biii\b"""), "3").replace(Regex("""\biv\b"""), "4")
            .replace(Regex("[^a-z0-9]"), "")

        /** 3: the same name; 2: the same apart from an edition's name; 1: one begins with the other; 0: unrelated. */
        fun score(wanted: String, found: String): Int {
            val want = normal(wanted)
            val have = normal(found)
            val wantShort = normal(wanted.replace(EDITION, ""))
            val haveShort = normal(found.replace(EDITION, ""))
            return when {
                want.isEmpty() || have.isEmpty() -> 0
                want == have -> 3
                wantShort.isNotEmpty() && wantShort == haveShort -> 2
                // a number right after the name means another game of the series
                have.startsWith(want) && want.length >= 5 && !have[want.length].isDigit() -> 1
                else -> 0
            }
        }

        private fun year(date: String): Int? = Regex("""(19|20)\d\d""").find(date)?.value?.toInt()

        private fun encode(s: String) = URLEncoder.encode(s, "UTF-8")

        private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

        private fun open(url: String, bearer: String?): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 12_000
            setRequestProperty("User-Agent", "OrionEmu")
            if (bearer != null) setRequestProperty("Authorization", "Bearer $bearer")
        }

        fun httpText(url: String, bearer: String?): String? = runCatching {
            val connection = open(url, bearer)
            try {
                if (connection.responseCode != 200) null else connection.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
            } finally {
                connection.disconnect()
            }
        }.getOrNull()

        /** Saves the first of the pictures that can be downloaded. The file appears only when it is complete. */
        fun download(urls: List<String>, target: File): Boolean = urls.any { url ->
            runCatching {
                val connection = open(url, null)
                try {
                    if (connection.responseCode != 200) return@runCatching false
                    target.parentFile?.mkdirs()
                    val part = File(target.path + ".part")
                    connection.inputStream.use { input -> part.outputStream().use { input.copyTo(it) } }
                    target.delete()
                    part.length() > 0 && part.renameTo(target)
                } finally {
                    connection.disconnect()
                }
            }.getOrDefault(false)
        }
    }
}
