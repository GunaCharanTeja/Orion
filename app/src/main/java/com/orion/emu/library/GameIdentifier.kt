// Adapted from DroidDeck's GameIdentifier (https://github.com/Droid-Deck/DroidDeck), GNU GPL version 3.
package com.orion.emu.library

import com.orion.emu.win32.PEParser
import org.json.JSONObject
import java.io.File

/**
 * Finds out which game a program is, from the files around it: a store id (GOG or Steam) when the folder carries one,
 * otherwise the product name inside the program, otherwise a cleaned-up folder or file name.
 */
object GameIdentifier {

    /** [others] are further names to try when a store knows nothing under [name]. */
    data class Identity(
        val name: String,
        val steamId: Int? = null,
        val gogId: String? = null,
        val clue: Clue,
        val others: List<String> = emptyList(),
    )

    enum class Clue { GOG_FILE, STEAM_FILE, PROGRAM, FILE_NAME }

    private const val PARENTS = 4
    private const val SPACEWAR = 480 // the sample app id many unofficial copies carry

    fun identify(program: File, productName: (File) -> String? = ::productName, storeFiles: Boolean = true): Identity {
        val folders = generateSequence(program.absoluteFile.parentFile) { it.parentFile }.take(if (storeFiles) PARENTS else 0).toList()
        val manifest = steamManifest(folders)
        val gog = folders.firstNotNullOfOrNull(::gogInfo)
        val steamId = manifest?.first ?: folders.firstNotNullOfOrNull(::steamAppId) ?: folders.firstNotNullOfOrNull(::emulatorAppId)
        val (ownName, ownClue) = fromProgram(program, productName)

        val name = manifest?.second ?: gog?.second ?: ownName
        val clue = when {
            gog != null -> Clue.GOG_FILE
            steamId != null -> Clue.STEAM_FILE
            else -> ownClue
        }
        val chosen = tidy(name).ifEmpty { program.nameWithoutExtension }
        val others = (listOf(ownName, tidy(nameFromPath(program))) + listOfNotNull(gameFolder(program)?.let { tidy(clean(it)) }))
            .filter { it.length > 1 && !it.equals(chosen, ignoreCase = true) }.distinct()
        return Identity(chosen, steamId, gog?.first, clue, others)
    }

    /** The name a program gets when no store file is around it: its own product name, else its folder or file name. */
    fun fromProgram(program: File, productName: (File) -> String? = ::productName): Pair<String, Clue> {
        val product = productName(program)?.let(::tidy)?.takeUnless(::meaningless)
        return if (product != null) product to Clue.PROGRAM else tidy(nameFromPath(program)) to Clue.FILE_NAME
    }

    private fun productName(program: File): String? {
        if (!program.name.endsWith(".exe", ignoreCase = true)) return null
        val info = runCatching { PEParser.getFileVersionInfo(program) }.getOrNull() ?: return null
        return info.ProductName.ifBlank { info.FileDescription }.trim().ifEmpty { null }
    }

    /** Removes trademark signs, characters a file name cannot hold and words such as "launcher" at the end. */
    fun tidy(raw: String): String = raw
        .replace(Regex("[™®©]"), "")
        .replace(Regex("""(?i)\(\s*(tm|r|c)\s*\)"""), "")
        .replace(":", " -")
        .replace(Regex("""[\\/"*?<>|=\u0000-\u001f]"""), " ")
        .replace(Regex("""(?i)[ \-]+(executable|application|launcher|installer|setup)$"""), "")
        .replace(Regex("""\s+"""), " ")
        .trim(' ', '-', '.')

    private val MEANINGLESS = Regex("""(?i)(gse|steam|steam client|goldberg.*|launcher|game|play|start|setup|.*launcher.*|.*redirector|smartsteamemu|coldclient.*|steamemu.*|bootstrappackagedgame|unrealengine|unity ?player)""")

    private fun meaningless(name: String) = name.length < 2 || MEANINGLESS.matches(name)

    private val REPACKERS = setOf(
        "fitgirl", "dodi", "codex", "plaza", "skidrow", "rune", "empress", "flt", "tenoke", "reloaded", "elamigos",
        "razor1911", "hoodlum", "gog", "repack", "multi", "goldberg", "ankergames", "steamrip", "onlinefix", "gload",
    )
    private val NOISE = Regex("""(?i)(?:[-_. ]*(?:win64|win32|shipping|wingdk|client|launcher|x64|x86|64bit|32bit|dx9|dx11|dx12))+$""")
    private val GENERIC = setOf("game", "start", "play", "launcher", "setup", "run", "app", "main")
    private val BUILD_FOLDERS = setOf("bin", "bin32", "bin64", "binaries", "win32", "win64", "x64", "x86", "system")

    /** The program's name when it says something, otherwise the folder's. */
    fun nameFromPath(program: File): String {
        val base = program.nameWithoutExtension
        val folder = gameFolder(program)
        val useFolder = NOISE.containsMatchIn(base) || base.lowercase() in GENERIC || base.length < 4
        return clean(if (useFolder && !folder.isNullOrBlank()) folder else base).ifBlank { base }
    }

    /** The nearest folder above the program that is not just where builds put their files. */
    private fun gameFolder(program: File): String? = generateSequence(program.absoluteFile.parentFile) { it.parentFile }
        .firstOrNull { it.name.lowercase() !in BUILD_FOLDERS }?.name

    private fun clean(raw: String): String = raw
            .replace(Regex("""[\[(][^\])]*[\])]"""), " ")
            .replace(Regex("""(?i)\b(v?\d+(\.\d+)+|build[-_ ]?\d+|update[-_ ]?\d+)\b"""), " ")
            .replace(NOISE, " ")
            .replace(Regex("""[._]+"""), " ")
            .replace(Regex("""(?<=[a-z])(?=[A-Z])"""), " ")
            .split(Regex("""[\s-]+"""))
            .filter { it.isNotBlank() && it.lowercase() !in REPACKERS }
            .joinToString(" ")

    private fun small(file: File): String? =
        if (file.isFile && file.length() in 1..(1L shl 20)) runCatching { file.readText().removePrefix("\uFEFF") }.getOrNull() else null

    private fun gogInfo(folder: File): Pair<String, String>? =
        folder.listFiles { f -> f.name.startsWith("goggame-") && f.name.endsWith(".info") }?.sortedBy { it.name }?.firstNotNullOfOrNull { f ->
            val json = small(f)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return@firstNotNullOfOrNull null
            // downloadable content has its own info file; the game's file names itself as its root
            val id = json.optString("gameId")
            val root = json.optString("rootGameId")
            val name = json.optString("name")
            if (id.isEmpty() || name.isEmpty() || (root.isNotEmpty() && root != id)) null else id to name
        }

    private fun steamAppId(folder: File): Int? = listOf("steam_appid.txt", "steam_settings/steam_appid.txt").firstNotNullOfOrNull { path ->
        small(File(folder, path))?.trim()?.takeWhile(Char::isDigit)?.toIntOrNull()?.takeIf { it > 0 && it != SPACEWAR }
    }

    private fun emulatorAppId(folder: File): Int? =
        folder.listFiles { f -> f.name.endsWith(".ini", ignoreCase = true) }?.sortedBy { it.name }?.firstNotNullOfOrNull { f ->
            small(f)?.let { Regex("""(?im)^\s*appid\s*=\s*(\d+)""").find(it) }?.groupValues?.get(1)?.toIntOrNull()
                ?.takeIf { it > 0 && it != SPACEWAR }
        }

    /** The id and name from steamapps/appmanifest_*.acf, for a game inside steamapps/common. */
    private fun steamManifest(folders: List<File>): Pair<Int, String?>? {
        val common = folders.indexOfFirst { it.name.equals("common", ignoreCase = true) }
        if (common < 1) return null
        val installed = folders[common - 1].name
        val steamapps = folders[common].parentFile ?: return null
        val manifests = steamapps.listFiles { f -> f.name.startsWith("appmanifest_") && f.name.endsWith(".acf") } ?: return null
        fun value(text: String, key: String) = Regex("\"$key\"\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)
        return manifests.firstNotNullOfOrNull { f ->
            val text = small(f) ?: return@firstNotNullOfOrNull null
            if (!installed.equals(value(text, "installdir"), ignoreCase = true)) return@firstNotNullOfOrNull null
            val id = value(text, "appid")?.toIntOrNull()?.takeIf { it > 0 && it != SPACEWAR } ?: return@firstNotNullOfOrNull null
            id to value(text, "name")?.ifBlank { null }
        }
    }
}
