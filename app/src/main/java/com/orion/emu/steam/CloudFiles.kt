// The meaning of Steam's cloud file names, of an app's save-file rules and of the client's remotecache.vdf follows
// BCD (thebcd69/bcd-games, SteamCloud.swift, GPL-3.0-or-later; © wamei, intraducine and David Brookes, Porthole authors).
// This file has no Android parts, so that it can be tested on a PC.
package com.orion.emu.steam

import `in`.dragonbra.javasteam.types.KeyValue
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/** A rule of an app's product information that says which files of the computer Steam keeps in its cloud. */
data class SaveRule(val root: String, val path: String, val pattern: String, val recursive: Boolean)

/** [cloudApp] is the app whose cloud is used: a demo may keep its saves with the full game's. */
data class SaveRules(val cloudApp: Int, val rules: List<SaveRule>)

/** Where the places a cloud file name can start with lie on this phone. */
data class SaveRoots(
    /** The folder of the files a game hands to Steam itself: userdata/account/app/remote of the client. */
    val remote: File,
    val install: File?,
    /** The Windows user's folder inside the game's container. */
    val user: File,
    val steamId: Long,
)

object CloudFiles {

    /** The roots Orion knows, as product information spells them and as cloud file names do. */
    private val ROOTS = listOf(
        "GameInstall", "WinMyDocuments", "WinAppDataLocal", "WinAppDataLocalLow", "WinAppDataRoaming", "WinSavedGames",
    ).associateBy { it.lowercase() }

    private val UNDER_USER = mapOf(
        "winmydocuments" to "Documents", "winappdatalocal" to "AppData/Local", "winappdatalocallow" to "AppData/LocalLow",
        "winappdataroaming" to "AppData/Roaming", "winsavedgames" to "Saved Games",
    )

    fun rules(info: KeyValue, appId: Int): SaveRules {
        fun KeyValue.child(name: String) = children.firstOrNull { name.equals(it.name, true) }
        fun KeyValue.text(name: String) = child(name)?.value.orEmpty()
        val ufs = info.child("ufs") ?: return SaveRules(appId, emptyList())
        val cloudApp = ufs.text("appidredirect").toIntOrNull()?.takeIf { it > 0 } ?: appId
        val rules = ufs.child("savefiles")?.children.orEmpty().mapNotNull { entry ->
            val platforms = entry.child("platforms")?.children.orEmpty().mapNotNull { it.value?.lowercase() }
            if (platforms.isNotEmpty() && platforms.none { it == "all" || it.startsWith("windows") }) return@mapNotNull null
            val root = ROOTS[entry.text("root").lowercase()] ?: return@mapNotNull null
            SaveRule(root, entry.text("path"), entry.text("pattern").ifEmpty { "*" }, entry.text("recursive") == "1")
        }
        return SaveRules(cloudApp, rules)
    }

    private fun tokens(path: String, steamId: Long) =
        path.replace("{64BitSteamID}", steamId.toString()).replace("{Steam3AccountID}", (steamId and 0xffffffffL).toString())

    /** The parts of a relative path, or null for one that would leave its folder. */
    private fun parts(path: String): List<String>? {
        val parts = path.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        return parts.takeIf { list -> list.none { it == ".." || ':' in it } }
    }

    /** [base] and the parts below it, spelled as the files on the phone are where they exist already. */
    internal fun below(base: File, parts: List<String>): File = parts.fold(base) { at, part ->
        val exact = File(at, part)
        if (exact.exists()) exact else at.list()?.firstOrNull { it.equals(part, ignoreCase = true) }?.let { File(at, it) } ?: exact
    }

    private fun base(root: String, roots: SaveRoots): File? = when (val name = root.lowercase()) {
        "gameinstall" -> roots.install
        else -> UNDER_USER[name]?.let { below(roots.user, it.split('/')) }
    }

    /** Where the cloud's file belongs on the phone; null when Orion does not know the place, or the name is unsafe. */
    fun place(cloudName: String, roots: SaveRoots): File? {
        var rest = cloudName
        var base: File? = roots.remote
        if (cloudName.startsWith("%")) {
            val end = cloudName.indexOf('%', 1)
            if (end < 0) return null
            base = base(cloudName.substring(1, end), roots)
            rest = cloudName.substring(end + 1)
        }
        val parts = parts(tokens(rest, roots.steamId))?.takeIf { it.isNotEmpty() } ?: return null
        return base?.let { below(it, parts) }
    }

    /** A save rule's pattern against a file name: `*` and `?`, whatever the case. */
    fun matches(pattern: String, name: String): Boolean {
        val expression = pattern.split(Regex("(?<=[*?])|(?=[*?])")).joinToString("") {
            when (it) {
                "*" -> ".*"
                "?" -> "."
                "" -> ""
                else -> Regex.escape(it)
            }
        }
        return Regex(expression, RegexOption.IGNORE_CASE).matches(name)
    }

    /** The save files that are on the phone, under the names the cloud knows them by. */
    fun onPhone(rules: SaveRules, roots: SaveRoots): Map<String, File> {
        val found = LinkedHashMap<String, File>()
        fun walk(folder: File, prefix: String, recursive: Boolean, wanted: (String) -> Boolean) {
            for (file in folder.listFiles().orEmpty().sortedBy { it.name }) {
                if (file.isDirectory) {
                    if (recursive) walk(file, "$prefix${file.name}/", true, wanted)
                } else if (wanted(file.name)) found["$prefix${file.name}"] = file
            }
        }
        walk(roots.remote, "", true) { true }
        for (rule in rules.rules) {
            val base = base(rule.root, roots) ?: continue
            val parts = parts(tokens(rule.path, roots.steamId)) ?: continue
            val prefix = "%${rule.root}%" + parts.joinToString("") { "$it/" }
            walk(below(base, parts), prefix, rule.recursive) { matches(rule.pattern, it) }
        }
        return found
    }

    fun sha1(bytes: ByteArray): String = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }

    /** One file as the client's remotecache.vdf records it after it and the cloud have been made the same. */
    data class Synced(val name: String, val size: Long, val time: Long, val sha: String)

    /** The client's record of an app's cloud files with [files] put in as being in step; other entries stay. */
    fun remoteCache(before: ByteArray?, appId: Int, changeNumber: Long, files: List<Synced>): ByteArray {
        val root = before?.let { text -> KeyValue().takeIf { runCatching { it.readAsText(ByteArrayInputStream(text)) }.getOrDefault(false) } }
            ?: KeyValue(appId.toString())
        fun set(node: KeyValue, name: String, value: String) {
            val found = node.children.firstOrNull { name.equals(it.name, true) }
            if (found != null) found.value = value else node.children.add(KeyValue(name, value))
        }
        set(root, "ChangeNumber", changeNumber.toString())
        if (root.children.none { "OSType".equals(it.name, true) }) set(root, "OSType", "0")
        for (file in files) {
            val entry = root.children.firstOrNull { file.name.equals(it.name, true) } ?: KeyValue(file.name).also { root.children.add(it) }
            for ((name, value) in listOf(
                "root" to "0", "size" to file.size.toString(), "localtime" to file.time.toString(), "time" to file.time.toString(),
                "remotetime" to file.time.toString(), "sha" to file.sha, "syncstate" to "1", "persiststate" to "0", "platformstosync2" to "-1",
            )) set(entry, name, value)
        }
        return ByteArrayOutputStream().also { root.saveToStream(it, false) }.toByteArray()
    }
}
