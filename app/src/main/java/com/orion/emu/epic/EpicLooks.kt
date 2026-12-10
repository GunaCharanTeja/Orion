package com.orion.emu.epic

import android.content.Context
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/** What Epic says a game is now: its newest build, what the download is and what it takes on the disk. */
data class EpicLook(val app: String, val build: String, val download: Long, val disk: Long, val antiCheat: String?, val at: Long)

/**
 * What the game page shows before anything is fetched: the newest build, the download size and the space it needs. They come from the
 * game's manifest (a few megabytes), read when the page is opened and kept on the phone, so that the page shows them at once next time
 * and offline.
 */
class EpicLooks(context: Context, private val source: EpicSource, private val clock: () -> Long = System::currentTimeMillis) {
    private val file = File(context.applicationContext.filesDir, "epic/looks.json")

    fun all(): Map<String, EpicLook> = runCatching {
        val array = JSONObject(file.readText()).getJSONArray("looks")
        (0 until array.length()).map { array.getJSONObject(it) }.associate { o ->
            o.getString("app") to EpicLook(o.getString("app"), o.getString("build"), o.getLong("dl"), o.getLong("disk"), o.optString("anti").ifEmpty { null }, o.optLong("at"))
        }
    }.getOrDefault(emptyMap())

    @Synchronized private fun keep(look: EpicLook) {
        val next = all().toMutableMap().also { it[look.app] = look }
        val array = JSONArray()
        next.values.forEach { array.put(JSONObject().put("app", it.app).put("build", it.build).put("dl", it.download).put("disk", it.disk).put("anti", it.antiCheat ?: "").put("at", it.at)) }
        file.parentFile?.mkdirs()
        val part = File(file.path + ".part")
        part.writeText(JSONObject().put("version", 1).put("looks", array).toString())
        file.delete()
        part.renameTo(file)
    }

    /** Reads the game's newest manifest and keeps what it says. Throws when Epic cannot be reached or offers no Windows build. */
    fun fetch(item: EpicItem): EpicLook {
        val plan = EpicInstaller(source).plan(item.id, item.namespace, item.catalogItemId, item.title ?: item.id, item.folderName)
        val look = EpicLook(item.id, plan.buildVersion, plan.downloadBytes, plan.totalBytes, plan.antiCheat, clock())
        keep(look)
        return look
    }

    /** The newest build's name alone (one small call), for noticing that an installed game is behind. */
    fun latestBuild(item: EpicItem): String? = try {
        EpicContent.parseAsset(source.api(EpicContent.assetUrl(item.namespace, item.catalogItemId, item.id))).buildVersion
    } catch (e: IOException) {
        null
    }

    fun clear() {
        file.delete()
    }

    fun forget(app: String) {
        val next = all() - app
        if (next.size == all().size) return
        file.delete()
        next.values.forEach(::keep)
    }
}
