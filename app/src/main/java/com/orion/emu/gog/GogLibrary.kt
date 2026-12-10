package com.orion.emu.gog

import android.content.Context
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** The account's GOG games, kept on the phone between visits so that the list shows at once and offline. */
class GogLibrary(context: Context, private val session: GogSession) {
    private val file = File(context.applicationContext.filesDir, "gog/library.json")

    /** The list read last time, or an empty one. */
    fun cached(): List<GogProduct> = runCatching {
        val array = JSONObject(file.readText()).getJSONArray("products")
        (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            GogProduct(o.getString("id"), o.getString("title"), o.optString("image").ifEmpty { null }, o.optString("cover").ifEmpty { null }, o.optString("background").ifEmpty { null })
        }
    }.getOrDefault(emptyList())

    private fun save(list: List<GogProduct>) {
        file.parentFile?.mkdirs()
        val array = JSONArray()
        list.forEach { p ->
            array.put(JSONObject().put("id", p.id).put("title", p.title).put("image", p.image ?: "").put("cover", p.cover ?: "").put("background", p.background ?: ""))
        }
        val part = File(file.path + ".part")
        part.writeText(JSONObject().put("version", 1).put("products", array).toString())
        file.delete()
        part.renameTo(file)
    }

    /** Reads the owned list, a page at a time, keeping the pictures already looked up. */
    fun refresh(progress: (done: Int, total: Int) -> Unit = { _, _ -> }): List<GogProduct> {
        val before = cached().associateBy { it.id }
        val found = LinkedHashMap<String, GogProduct>()
        var page = 1
        var pages = 1
        while (page <= pages) {
            val (items, total) = GogCatalog.parsePage(String(session.data(GogCatalog.pageUrl(page), 4 shl 20), Charsets.UTF_8))
                ?: throw java.io.IOException("GOG's list was not what Orion expects")
            pages = total
            items.forEach { p -> found.putIfAbsent(p.id, before[p.id]?.let { p.copy(cover = it.cover, background = it.background) } ?: p) }
            progress(page, pages)
            page++
        }
        val list = found.values.sortedBy { it.title.lowercase() }
        save(list)
        return list
    }

    /** Looks up the tall cover and the backdrop of games that have none yet, saving as it goes. Best effort: a miss is not an error. */
    fun fillArt(list: List<GogProduct>, onEach: (List<GogProduct>) -> Unit): List<GogProduct> {
        var now = list
        for (p in list) {
            if (p.cover != null || p.background != null) continue
            val (cover, background) = runCatching { GogCatalog.parseGamesDb(String(session.open(GogCatalog.gamesDbUrl(p.id), 512 shl 10), Charsets.UTF_8)) }.getOrDefault(null to null)
            if (cover == null && background == null) continue
            now = now.map { if (it.id == p.id) it.copy(cover = cover, background = background) else it }
            save(now)
            onEach(now)
        }
        return now
    }

    fun forget() {
        file.delete()
    }
}
