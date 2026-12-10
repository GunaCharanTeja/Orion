// Epic's achievements are answered by the launcher's GraphQL service: a game's definitions by its sandbox (the namespace of the game) and a
// player's unlocks by account and sandbox. The parts that read a reply have no Android in them, so that they can be tested on a PC. The queries
// were studied from DroidDeck (GPL-3.0); the code is Orion's own.
package com.orion.emu.epic

import android.content.Context
import com.orion.emu.library.AchievementSource
import com.orion.emu.library.StoreAchievement
import java.io.File
import java.io.IOException
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

object EpicAchievementsReply {
    const val URL = "https://launcher.store.epicgames.com/graphql"

    private const val DEFINITIONS = "query Achievement(\$sandboxId: String!, \$locale: String!) { Achievement { productAchievementsRecordBySandbox(sandboxId: \$sandboxId, locale: \$locale) { " +
        "achievements { achievement { name hidden unlockedDisplayName lockedDisplayName unlockedDescription lockedDescription unlockedIconLink lockedIconLink XP } } } } }"

    private const val PROGRESS = "query PlayerAchievement(\$epicAccountId: String!, \$sandboxId: String!) { PlayerAchievement { " +
        "playerAchievementGameRecordsBySandbox(epicAccountId: \$epicAccountId, sandboxId: \$sandboxId) { records { playerAchievements { playerAchievement { achievementName unlocked unlockDate XP } } } } } }"

    fun definitionsBody(sandbox: String, locale: String): String =
        JSONObject().put("query", DEFINITIONS).put("variables", JSONObject().put("sandboxId", sandbox).put("locale", locale)).toString()

    fun progressBody(account: String, sandbox: String): String =
        JSONObject().put("query", PROGRESS).put("variables", JSONObject().put("epicAccountId", account).put("sandboxId", sandbox)).toString()

    /** Seconds since 1970 of a time like 2024-05-01T12:00:00.000Z, ...+02:00 or ...+0200; 0 when it cannot be read. */
    fun time(text: String): Long {
        if (text.isEmpty()) return 0L
        runCatching { return OffsetDateTime.parse(text).toInstant().epochSecond }
        runCatching { return OffsetDateTime.parse(text, DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss[.SSS]xx")).toInstant().epochSecond }
        return 0L
    }

    /** What a player unlocked, by achievement name, with the time of each. */
    fun unlocks(reply: String): Map<String, Long> {
        val records = runCatching { JSONObject(reply).getJSONObject("data").getJSONObject("PlayerAchievement").getJSONObject("playerAchievementGameRecordsBySandbox").getJSONArray("records") }
            .getOrNull() ?: return emptyMap()
        val out = HashMap<String, Long>()
        for (i in 0 until records.length()) {
            val list = records.optJSONObject(i)?.optJSONArray("playerAchievements") ?: continue
            for (k in 0 until list.length()) {
                val a = list.optJSONObject(k)?.optJSONObject("playerAchievement") ?: continue
                if (!a.optBoolean("unlocked")) continue
                val name = a.optString("achievementName")
                if (name.isNotEmpty()) out[name] = time(a.optString("unlockDate"))
            }
        }
        return out
    }

    private fun picture(url: String): String = if (EpicCloud.safeLink(url)) url else ""

    /** The game's achievements with what the player unlocked. */
    fun merge(definitions: String, unlocked: Map<String, Long>): List<StoreAchievement> {
        val list = runCatching { JSONObject(definitions).getJSONObject("data").getJSONObject("Achievement").getJSONObject("productAchievementsRecordBySandbox").getJSONArray("achievements") }
            .getOrNull() ?: return emptyList()
        val out = ArrayList<StoreAchievement>()
        for (i in 0 until minOf(list.length(), 2000)) {
            val a = list.optJSONObject(i)?.optJSONObject("achievement") ?: continue
            val id = a.optString("name")
            if (id.isEmpty() || id.length > 200) continue
            val at = unlocked[id]
            val done = at != null
            fun pick(whenUnlocked: String, whenLocked: String): String {
                val first = a.optString(if (done) whenUnlocked else whenLocked)
                return first.ifEmpty { a.optString(whenUnlocked) }.trim()
            }
            out += StoreAchievement(
                id, pick("unlockedDisplayName", "lockedDisplayName").ifEmpty { id }.take(200), pick("unlockedDescription", "lockedDescription").take(600),
                picture(a.optString("unlockedIconLink")), picture(a.optString("lockedIconLink")), a.optBoolean("hidden"), at, "",
            )
        }
        return out
    }

    fun toJson(list: List<StoreAchievement>): String = JSONArray().also { array ->
        list.forEach { a ->
            array.put(JSONObject().put("k", a.key).put("n", a.name).put("d", a.description).put("iu", a.iconUnlocked).put("il", a.iconLocked).put("h", a.hidden).put("t", a.unlockedAt ?: JSONObject.NULL))
        }
    }.toString()

    fun fromJson(text: String): List<StoreAchievement>? = runCatching {
        val array = JSONArray(text)
        (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            StoreAchievement(o.getString("k"), o.getString("n"), o.optString("d"), o.optString("iu"), o.optString("il"), o.optBoolean("h"), if (o.isNull("t")) null else o.getLong("t"), "")
        }
    }.getOrNull()
}

/** An Epic game's achievements: what the phone kept from the last time, then what Epic answers. */
class EpicAchievements(context: Context, private val appName: String, private val session: EpicSession = EpicSession(EpicAccount(context.applicationContext))) : AchievementSource {
    private val app = context.applicationContext
    private val kept = File(app.filesDir, "epic/achievements")

    override val store get() = "Epic"

    private fun file(account: String) = File(kept, "$appName.$account.json")

    override fun known(): List<StoreAchievement>? {
        val account = session.accountId() ?: return null
        return runCatching { EpicAchievementsReply.fromJson(file(account).readText()) }.getOrNull()
    }

    override fun refresh(): List<StoreAchievement> {
        val account = session.accountId() ?: throw EpicSignedOut()
        val item = EpicLibrary(app, session).cachedAll().firstOrNull { it.id == appName } ?: throw IOException("Epic does not list this game for your account.")
        if (!EpicCatalog.validNamespace(item.namespace)) throw IOException("Epic's answer about this game was not what Orion expects.")
        val locale = Locale.getDefault().toLanguageTag().takeIf { it.length in 2..12 && it.all { c -> c.isLetterOrDigit() || c == '-' } } ?: "en-US"
        val definitions = session.post(EpicAchievementsReply.URL, EpicAchievementsReply.definitionsBody(item.namespace, locale), agent = LAUNCHER_AGENT)
        val progress = session.post(EpicAchievementsReply.URL, EpicAchievementsReply.progressBody(account, item.namespace), agent = LAUNCHER_AGENT)
        val list = EpicAchievementsReply.merge(definitions, EpicAchievementsReply.unlocks(progress))
        runCatching {
            kept.mkdirs()
            file(account).writeText(EpicAchievementsReply.toJson(list))
        }
        return list
    }

    private companion object {
        const val LAUNCHER_AGENT = "EpicGamesLauncher/15.17.1-22692490+++Portal+Release-Live Windows/10.0.19041.1.256.64bit"
    }
}
