package com.orion.emu.epic

import android.content.Context
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/** The account's Epic games, kept on the phone between visits so that the list shows at once and offline. */
class EpicLibrary(context: Context, private val source: EpicSource) {
    private val file = File(context.applicationContext.filesDir, "epic/library.json")

    /** Everything read last time (games, and the items that are not: they are kept so they are not asked about again). */
    fun cachedAll(): List<EpicItem> = runCatching {
        val array = JSONObject(file.readText()).getJSONArray("items")
        (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            fun text(k: String) = o.optString(k).ifEmpty { null }
            fun flag(k: String) = if (o.has(k) && !o.isNull(k)) o.optBoolean(k) else null
            EpicItem(
                o.getString("id"), o.getString("ns"), o.getString("cat"), runCatching { EpicItem.Kind.valueOf(o.optString("kind")) }.getOrDefault(EpicItem.Kind.UNKNOWN),
                text("title"), text("tall"), text("wide"), text("folder"), flag("offline"), flag("token"), text("third"), text("extra"), text("main"),
            )
        }
    }.getOrDefault(emptyList())

    /** The DLC the account owns for [game], by title. */
    fun dlcOf(game: EpicItem): List<EpicItem> =
        cachedAll().filter { it.kind == EpicItem.Kind.DLC && it.mainGame == game.catalogItemId }.sortedBy { (it.title ?: it.id).lowercase() }

    /** The games to show, by title. */
    fun cached(): List<EpicItem> = cachedAll().filter { it.listed }.sortedBy { (it.title ?: it.id).lowercase() }

    private fun save(list: List<EpicItem>) {
        file.parentFile?.mkdirs()
        val array = JSONArray()
        list.forEach { p ->
            array.put(
                JSONObject().put("id", p.id).put("ns", p.namespace).put("cat", p.catalogItemId).put("kind", p.kind.name).put("title", p.title ?: "")
                    .put("tall", p.tall ?: "").put("wide", p.wide ?: "").put("folder", p.folderName ?: "").put("third", p.thirdParty ?: "").put("extra", p.extraArguments ?: "").put("main", p.mainGame ?: "")
                    .apply { p.canRunOffline?.let { put("offline", it) }; p.ownershipToken?.let { put("token", it) } },
            )
        }
        val part = File(file.path + ".part")
        part.writeText(JSONObject().put("version", 1).put("items", array).toString())
        file.delete()
        part.renameTo(file)
    }

    /** Reads the owned records a page at a time, then the catalog entry of each one not looked up before. */
    fun refresh(progress: (String) -> Unit = {}): List<EpicItem> {
        val before = cachedAll().associateBy { it.catalogItemId }
        val records = LinkedHashMap<String, EpicCatalog.Record>()
        var cursor: String? = null
        var pages = 0
        do {
            val page = EpicCatalog.parseLibraryPage(source.api(EpicCatalog.libraryUrl(cursor), 4 shl 20)) ?: throw IOException("Epic's library was not what Orion expects")
            page.records.forEach { records.putIfAbsent(it.appName, it) }
            cursor = page.next
            pages++
            progress("Reading your library: ${records.size} found")
        } while (cursor != null && pages < 200)

        val wanted = records.values.filter { r ->
            val known = before[r.catalogItemId]
            known == null || known.kind == EpicItem.Kind.UNKNOWN || (known.kind == EpicItem.Kind.DLC && known.mainGame == null)
        }
        val details = HashMap<String, EpicCatalog.Details>()
        val byNamespace = wanted.groupBy { it.namespace }
        var done = 0
        for ((namespace, group) in byNamespace) {
            for (batch in group.map { it.catalogItemId }.distinct().chunked(40)) {
                // one namespace failing to answer must not lose the rest of the library
                runCatching { details += EpicCatalog.parseBulk(source.api(EpicCatalog.bulkUrl(namespace, batch), 4 shl 20)) }
                done += batch.size
                progress("Reading game details: $done of ${wanted.size}")
            }
        }
        val list = records.values.map { r ->
            val old = before[r.catalogItemId]
            val d = details[r.catalogItemId]
            when {
                d != null -> EpicItem(r.appName, r.namespace, r.catalogItemId, d.kind, d.title, d.tall, d.wide, d.folderName, d.canRunOffline, d.ownershipToken, d.thirdParty, d.extraArguments, d.mainGame)
                old != null -> old.copy(id = r.appName)
                else -> EpicItem(r.appName, r.namespace, r.catalogItemId)
            }
        }
        save(list)
        return list.filter { it.listed }.sortedBy { (it.title ?: it.id).lowercase() }
    }

    fun forget() {
        file.delete()
    }
}
