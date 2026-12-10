package com.orion.emu.steam

import java.net.HttpURLConnection
import java.net.URL
import android.content.Context
import `in`.dragonbra.javasteam.types.KeyValue
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale

data class Achievement(
    val slot: SteamStats.Slot,
    val name: String,
    val description: String,
    /** File names on Steam's picture server; see [SteamStats.picture]. */
    val icon: String,
    val lockedIcon: String,
    val hidden: Boolean,
    /** Null while locked; 0 when it is unlocked and Steam gave no time. Seconds since 1970. */
    val unlockedAt: Long?,
) {
    val unlocked get() = unlockedAt != null
}

/** Steam's statistics files: binary key values, the same whether Steam sends them or Valve's client keeps them. */
object SteamStats {

    /** An achievement is one bit of a numbered statistic. */
    data class Slot(val stat: Int, val bit: Int)

    fun read(bytes: ByteArray): KeyValue? = runCatching { KeyValue().takeIf { it.tryReadAsBinary(ByteArrayInputStream(bytes)) } }.getOrNull()

    /** The achievements a game's schema declares, in its order, with those of [unlocked] marked. */
    fun achievements(schema: KeyValue, unlocked: Map<Slot, Long>, language: String): List<Achievement> {
        val found = ArrayList<Achievement>()
        for (stat in schema["stats"].children) {
            val number = stat.name?.toIntOrNull() ?: continue
            for (entry in stat["bits"].children) {
                val bit = entry["bit"].value?.toIntOrNull() ?: entry.name?.toIntOrNull() ?: continue
                val display = entry["display"]
                val slot = Slot(number, bit)
                found.add(
                    Achievement(
                        slot, text(display["name"], language) ?: entry["name"].value ?: "Achievement", text(display["desc"], language).orEmpty(),
                        display["icon"].value.orEmpty(), display["icon_gray"].value.orEmpty(), display["hidden"].value == "1", unlocked[slot],
                    ),
                )
            }
        }
        return found
    }

    /** A text of the schema: one string, or one for each language. */
    private fun text(node: KeyValue, language: String): String? =
        (node[language].value ?: node["english"].value ?: node.value)?.takeIf { it.isNotBlank() }

    /**
     * The bits Valve's client has recorded as set, with their times. Plain number statistics come out of this too;
     * only the slots a schema declares as achievements mean anything.
     */
    fun unlockedByClient(cache: KeyValue): Map<Slot, Long> {
        val found = HashMap<Slot, Long>()
        for (stat in cache.children) {
            val number = stat.name?.toIntOrNull() ?: continue
            val bits = stat["data"].value?.toLongOrNull()?.toInt() ?: continue
            val times = stat["AchievementTimes"]
            for (bit in 0 until 32) if (bits and (1 shl bit) != 0) found[Slot(number, bit)] = times[bit.toString()].value?.toLongOrNull() ?: 0L
        }
        return found
    }

    /** Steam's name for the phone's language. */
    fun language(locale: Locale): String = when (locale.language) {
        "de" -> "german"
        "fr" -> "french"
        "es" -> if (locale.country == "ES" || locale.country.isEmpty()) "spanish" else "latam"
        "it" -> "italian"
        "pt" -> if (locale.country == "BR") "brazilian" else "portuguese"
        "ru" -> "russian"
        "ja" -> "japanese"
        "ko" -> "koreana"
        "zh" -> if (locale.country == "TW" || locale.country == "HK") "tchinese" else "schinese"
        "pl" -> "polish"
        "tr" -> "turkish"
        "nl" -> "dutch"
        "uk" -> "ukrainian"
        "th" -> "thai"
        else -> "english"
    }

    fun picture(appId: Int, file: String) = "https://cdn.cloudflare.steamstatic.com/steamcommunity/public/images/apps/$appId/$file"
}

/**
 * A game's achievements from two places: the files Valve's client keeps while it runs a game, which are there without a
 * network and change the moment one unlocks, and what Steam answers when asked, which is kept for later. Nothing is
 * ever written into the client's files.
 */
class SteamAchievements(context: Context) {

    private val app = context.applicationContext
    private val client = File(SteamClientFiles(app).root, "appcache/stats")
    private val kept = File(app.filesDir, "steam/stats")

    private fun account(): Long? = SteamSession.get(app).account.read()?.steamId?.takeIf { it != 0L }?.and(0xffffffffL)

    /** The client's record for the signed-in account. */
    fun record(appId: Int): File? = account()?.let { File(client, "UserGameStats_${it}_$appId.bin") }

    /** What is known without asking Steam; null when nothing is. Reads files. */
    fun known(appId: Int): List<Achievement>? {
        val schema = listOf(File(client, "UserGameStatsSchema_$appId.bin"), File(kept, "$appId.schema"))
            .filter { it.length() > 0 }.sortedByDescending { it.lastModified() }
            .firstNotNullOfOrNull { file -> runCatching { SteamStats.read(file.readBytes()) }.getOrNull() } ?: return null
        return SteamStats.achievements(schema, unlocked(appId), SteamStats.language(Locale.getDefault()))
    }

    private fun unlocked(appId: Int): Map<SteamStats.Slot, Long> {
        val all = HashMap<SteamStats.Slot, Long>()
        fun take(slot: SteamStats.Slot, time: Long) {
            all[slot] = maxOf(all[slot] ?: 0L, time)
        }
        record(appId)?.takeIf { it.isFile }?.let { file ->
            runCatching { SteamStats.read(file.readBytes()) }.getOrNull()?.let { SteamStats.unlockedByClient(it).forEach(::take) }
        }
        answers(appId)?.takeIf { it.isFile }?.forEachLine { line ->
            val part = line.split(' ').mapNotNull(String::toLongOrNull)
            if (part.size == 3) take(SteamStats.Slot(part[0].toInt(), part[1].toInt()), part[2])
        }
        return all
    }

    /** What Steam last said is unlocked, for this account. */
    private fun answers(appId: Int): File? = account()?.let { File(kept, "$appId.$it.unlocked") }

    /** Where a picture is kept on the phone; null for a name that is not one of Steam's picture files. */
    fun pictureFile(appId: Int, file: String): File? = file.takeIf(PICTURE::matches)?.let { File(kept, "pictures/$appId/$it") }

    /** The picture kept on the phone, fetched first when it is not there yet; null when it cannot be had. Blocks. */
    fun fetchPicture(appId: Int, file: String): File? {
        val target = pictureFile(appId, file) ?: return null
        if (target.length() > 0) return target
        return runCatching {
            val connection = URL(SteamStats.picture(appId, file)).openConnection() as HttpURLConnection
            connection.connectTimeout = PICTURE_WAIT_MS
            connection.readTimeout = PICTURE_WAIT_MS
            try {
                check(connection.responseCode == HttpURLConnection.HTTP_OK && connection.contentLength <= PICTURE_MOST)
                val bytes = connection.inputStream.use { it.readBytes() }
                check(bytes.isNotEmpty() && bytes.size <= PICTURE_MOST)
                val folder = target.parentFile!!
                check(folder.isDirectory || folder.mkdirs())
                val part = File.createTempFile("picture", ".part", folder)
                part.writeBytes(bytes)
                check(part.renameTo(target))
                target
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
    }

    private companion object {
        val PICTURE = Regex("[A-Za-z0-9_-]+\\.(jpg|png)")
        const val PICTURE_WAIT_MS = 4000
        const val PICTURE_MOST = 1 shl 20
    }

    /** Asks Steam and keeps the answer. */
    suspend fun refresh(appId: Int) {
        val stats = SteamSession.get(app).userStats(appId)
        check(kept.isDirectory || kept.mkdirs()) { "no room for the achievements" }
        if (stats.schema.isNotEmpty()) File(kept, "$appId.schema").writeBytes(stats.schema)
        answers(appId)?.writeText(
            stats.blocks.flatMap { (stat, times) -> times.mapIndexedNotNull { bit, time -> if (time != 0L) "$stat $bit $time" else null } }.joinToString("\n"),
        )
    }
}
