// The achievements service (gameplay.gog.com, per game client and user) is as the community's GOG API notes describe it.
// This file's parts that read a reply have no Android parts, so that they can be tested on a PC.
package com.orion.emu.gog

import android.content.Context
import com.orion.emu.library.AchievementSource
import com.orion.emu.library.StoreAchievement
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

object GogAchievementsReply {
    const val HOST = "gameplay.gog.com"

    fun url(clientId: String, userId: String, pageToken: String? = null): String =
        "https://$HOST/clients/$clientId/users/$userId/achievements" + (pageToken?.let { "?page_token=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")

    /** A picture's address only when it is on GOG's own hosts over https. */
    fun picture(url: String): String = url.takeIf {
        val uri = runCatching { java.net.URI(it) }.getOrNull()
        uri != null && uri.scheme == "https" && uri.host?.let { h -> h == "gog.com" || h.endsWith(".gog.com") || h.endsWith(".gog-statics.com") || h == "gog-statics.com" } == true
    }.orEmpty()

    /** The achievements of one page of the reply, and the token of the next page when there is one. */
    fun parse(reply: String): Pair<List<StoreAchievement>, String?> {
        val o = runCatching { JSONObject(reply) }.getOrNull() ?: return emptyList<StoreAchievement>() to null
        val items = o.optJSONArray("items")
        val list = (0 until (items?.length() ?: 0)).mapNotNull { i ->
            val a = items?.optJSONObject(i) ?: return@mapNotNull null
            val key = a.optString("achievement_key").ifEmpty { a.optString("achievement_id") }
            if (key.isEmpty()) return@mapNotNull null
            val date = if (a.isNull("date_unlocked")) "" else a.optString("date_unlocked")
            StoreAchievement(
                key, a.optString("name").trim().take(200), a.optString("description").trim().take(600),
                picture(a.optString("image_url_unlocked")), picture(a.optString("image_url_locked")),
                !a.optBoolean("visible", true), if (date.isEmpty()) null else GogCloud.time(date),
                a.optString("rarity_level_description").trim().take(40),
            )
        }
        val next = o.optString("next_page_token").takeIf { it.isNotEmpty() && !o.isNull("next_page_token") }
        return list to next
    }
}

/** A GOG game's achievements: what the phone knows at once (kept from the last time), then what GOG answers. */
class GogAchievements(context: Context, private val product: String, private val session: GogSession = GogSession(GogAccount(context.applicationContext))) : AchievementSource {
    override val store get() = "GOG"

    private val kept = File(context.applicationContext.filesDir, "gog/achievements")
    private val identity = GogIdentity(context, product, session)

    private fun file(user: String) = File(kept, "$product.$user.json")

    override fun known(): List<StoreAchievement>? = keptUser()?.let(::known)

    /** What was kept from the last answer, or null when there is none. */
    fun known(user: String): List<StoreAchievement>? = runCatching {
        val rows = org.json.JSONArray(file(user).readText())
        (0 until rows.length()).flatMap { GogAchievementsReply.parse("""{"items":[${rows.getString(it)}]}""").first }
    }.getOrNull()

    /** Asks GOG and keeps the answer. Returns the list. */
    override fun refresh(): List<StoreAchievement> {
        val token = identity.token()
        val (clientId, _) = identity.credentials()
        val rows = ArrayList<String>()
        val all = ArrayList<StoreAchievement>()
        var page: String? = null
        var pages = 0
        do {
            val reply = String(get(GogAchievementsReply.url(clientId, token.userId, page), token.access))
            val (list, next) = GogAchievementsReply.parse(reply)
            runCatching {
                val items = JSONObject(reply).optJSONArray("items")
                for (i in 0 until (items?.length() ?: 0)) rows += items!!.getJSONObject(i).toString()
            }
            all += list
            page = next
        } while (page != null && ++pages < MAX_PAGES)
        runCatching {
            kept.mkdirs()
            file(token.userId).writeText(org.json.JSONArray(rows).toString())
        }
        return all
    }

    /** The user id of the kept list, for a screen that shows it before asking. */
    fun keptUser(): String? = kept.listFiles()?.firstOrNull { it.name.startsWith("$product.") && it.name.endsWith(".json") }?.name?.removePrefix("$product.")?.removeSuffix(".json")

    private fun get(address: String, bearer: String): ByteArray {
        val url = URL(address)
        require(url.protocol == "https" && url.host == GogAchievementsReply.HOST) { "GOG's achievements only" }
        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = false
            setRequestProperty("Authorization", "Bearer $bearer")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "Orion")
        }
        try {
            val status = connection.responseCode
            if (status == 404) return """{"items":[]}""".toByteArray()
            if (status !in 200..299) throw GogHttpException(status)
            val out = java.io.ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (out.size() + n > (4 shl 20)) throw IOException("GOG's reply is larger than expected")
                    out.write(buffer, 0, n)
                }
            }
            return out.toByteArray()
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val MAX_PAGES = 20
    }
}
