package com.orion.emu.gog

import android.content.Context
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/** One piece of extra content (DLC) of a game that the account owns and that has files in the game's build. */
data class GogExtra(val id: String, val title: String, val download: Long, val disk: Long)

/** What GOG says a game is now: its newest build, the sizes, and the extra content the account owns for it. */
data class GogLook(
    val product: String, val buildId: String, val version: String, val language: String, val download: Long, val disk: Long,
    val extras: List<GogExtra>, val at: Long,
)

/**
 * What the game page shows before anything is fetched: the newest build, the download size, the space it needs and the DLC the account owns.
 * They come from the build's manifest (two small calls) and the list of what the account owns, and are kept on the phone, so the page shows
 * them at once next time and offline.
 */
class GogLooks(context: Context, private val source: GogSource, private val clock: () -> Long = System::currentTimeMillis) {
    private val file = File(context.applicationContext.filesDir, "gog/looks.json")

    fun all(): Map<String, GogLook> = runCatching {
        val array = JSONObject(file.readText()).getJSONArray("looks")
        (0 until array.length()).map { array.getJSONObject(it) }.associate { o ->
            val extras = o.optJSONArray("extras")
            o.getString("product") to GogLook(
                o.getString("product"), o.getString("build"), o.optString("version"), o.optString("language"), o.getLong("dl"), o.getLong("disk"),
                (0 until (extras?.length() ?: 0)).map { extras!!.getJSONObject(it) }.map { GogExtra(it.getString("id"), it.getString("title"), it.getLong("dl"), it.getLong("disk")) },
                o.optLong("at"),
            )
        }
    }.getOrDefault(emptyMap())

    @Synchronized private fun keep(look: GogLook) {
        val next = all().toMutableMap().also { it[look.product] = look }
        val array = JSONArray()
        next.values.forEach { l ->
            val extras = JSONArray()
            l.extras.forEach { extras.put(JSONObject().put("id", it.id).put("title", it.title).put("dl", it.download).put("disk", it.disk)) }
            array.put(
                JSONObject().put("product", l.product).put("build", l.buildId).put("version", l.version).put("language", l.language).put("dl", l.download)
                    .put("disk", l.disk).put("extras", extras).put("at", l.at),
            )
        }
        file.parentFile?.mkdirs()
        val part = File(file.path + ".part")
        part.writeText(JSONObject().put("version", 1).put("looks", array).toString())
        file.delete()
        part.renameTo(file)
    }

    /** Reads the newest build and what the account owns, and keeps what they say. Throws when GOG cannot be reached or has no Windows build. */
    fun fetch(product: String, preferred: List<String>, language: String? = null): GogLook {
        val build = GogContent.newestBuild(source.json(GogContent.buildsUrl(product), signedIn = true))
        val manifest = GogContent.parseBuildManifest(source.json(build.link, signedIn = false))
        val owned = runCatching { GogContent.parseOwned(source.json(GogContent.OWNED_URL, signedIn = true)) }.getOrDefault(emptySet())
        val offered = manifest.depots.filter { it.product == product }.flatMap { it.languages }.distinct()
        val chosen = language?.takeIf { l -> offered.any { it.equals(l, ignoreCase = true) } } ?: GogContent.language(offered, preferred)
        val base = GogContent.depots(manifest, setOf(product), chosen)
        if (base.isEmpty()) throw GogContentException("GOG has no Windows download of this game.")
        val extras = manifest.depots.map { it.product }.distinct().filter { it != product && it in owned }.mapNotNull { id ->
            val depots = GogContent.depots(manifest, setOf(id), chosen)
            if (depots.isEmpty()) null else GogExtra(id, manifest.names[id] ?: "Extra content", depots.sumOf { it.packed.takeIf { p -> p > 0 } ?: it.size }, depots.sumOf { it.size })
        }.sortedBy { it.title.lowercase() }
        val look = GogLook(product, build.id, build.version, chosen, base.sumOf { it.packed.takeIf { p -> p > 0 } ?: it.size }, base.sumOf { it.size }, extras, clock())
        keep(look)
        return look
    }

    /** The newest build's id alone (one small call), for noticing that an installed game is behind. */
    fun latestBuild(product: String): String? = try {
        GogContent.newestBuild(source.json(GogContent.buildsUrl(product), signedIn = true)).id
    } catch (e: IOException) {
        null
    }

    fun clear() {
        file.delete()
    }
}
