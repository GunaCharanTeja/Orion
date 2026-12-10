package com.orion.emu.library

import android.content.Context
import android.net.Uri
import androidx.preference.PreferenceManager
import com.orion.emu.box64.Box64Preset
import com.orion.emu.box64.Box64PresetManager
import com.orion.emu.core.EnvVars
import com.orion.emu.core.FileUtils
import com.orion.emu.core.OrionPaths
import com.orion.emu.core.StringUtils
import com.orion.emu.fexcore.FEXCorePreset
import com.orion.emu.fexcore.FEXCorePresetManager
import org.json.JSONArray
import java.io.File
import java.io.IOException

/** The two processor emulators, each with its own sets of settings. */
enum class Emulator(val title: String, val key: String, val fallback: String) {
    FEXCORE("FEXCore", "fexcore", FEXCorePreset.INTERMEDIATE),
    BOX64("Box64", "box64", Box64Preset.COMPATIBILITY),
}

data class Preset(val id: String, val name: String, val custom: Boolean)

/** One setting of an emulator: what it can be and what it is when nothing was said. */
data class PresetSetting(
    val name: String, val title: String, val values: List<String>, val default: String, val typed: Boolean,
    val help: String?,
    /** What single values mean, where the help says. */
    val notes: Map<String, String>,
) {
    val isSwitch get() = values == listOf("0", "1")
}

/** The emulator presets: the built-in ones, which cannot be changed, and the user's. */
class Presets(context: Context) {

    private val app = context.applicationContext
    private val preferences get() = PreferenceManager.getDefaultSharedPreferences(app)

    fun list(of: Emulator): List<Preset> = when (of) {
        Emulator.FEXCORE -> FEXCorePresetManager.getPresets(app).map { Preset(it.id, it.name, it.isCustom) }
        Emulator.BOX64 -> Box64PresetManager.getPresets(of.key, app).map { Preset(it.id, it.name, it.isCustom) }
    }

    /** The preset a new container is given. */
    fun default(of: Emulator): String = preferences.getString("${of.key}_preset", of.fallback) ?: of.fallback

    fun setDefault(of: Emulator, id: String) = preferences.edit().putString("${of.key}_preset", id).apply()

    fun settings(of: Emulator): List<PresetSetting> {
        val list = JSONArray(FileUtils.readString(app, "${of.key}_env_vars.json"))
        return List(list.length()) { index ->
            val item = list.getJSONObject(index)
            val name = item.getString("name")
            val values = item.getJSONArray("values")
            val help = help(of, name)
            PresetSetting(
                name, TITLES[name] ?: name.substringAfter('_'), List(values.length()) { values.getString(it) },
                item.getString("defaultValue"), item.optBoolean("editText"),
                help?.let { plain(it.split(BREAK).first()) }, if (name == "FEX_SMCCHECKS") SMC_NOTES else notes(help.orEmpty()),
            )
        }
    }

    /** The help texts carry markup: a first line saying what the setting is, then a line for each value. */
    private fun notes(help: String): Map<String, String> =
        help.split(BREAK).mapNotNull { line -> VALUE.find(line)?.let { it.groupValues[1] to plain(it.groupValues[2]) } }.toMap()

    private fun plain(text: String) = text.replace(TAG, "").replace(SPACE, " ").trim().trimEnd('\\').trim()

    private fun help(of: Emulator, name: String): String? {
        val short = name.substringAfter('_').lowercase()
        return StringUtils.getString(app, "${of.key}_env_var_help__" + if (short == "smcchecks") "smc_checks" else short)
    }

    fun values(of: Emulator, id: String): Map<String, String> {
        val vars: EnvVars = when (of) {
            Emulator.FEXCORE -> FEXCorePresetManager.getEnvVars(app, id)
            Emulator.BOX64 -> Box64PresetManager.getEnvVars(of.key, app, id)
        }
        return vars.associateWith { vars.get(it) }
    }

    /** Writes a preset of the user's; without an [id], a new one. Returns its id. */
    fun save(of: Emulator, id: String?, name: String, values: Map<String, String>): String {
        val vars = EnvVars()
        values.forEach { (key, value) -> vars.put(key, value.replace(" ", "").replace(",", "")) }
        val clean = name.replace("|", "").replace(",", "").trim().ifEmpty { "Preset" }
        when (of) {
            Emulator.FEXCORE -> FEXCorePresetManager.editPreset(app, id, clean, vars)
            Emulator.BOX64 -> Box64PresetManager.editPreset(of.key, app, id, clean, vars)
        }
        return id ?: list(of).last().id
    }

    /** A name no preset has yet, starting from [wanted]. */
    fun freeName(of: Emulator, wanted: String): String {
        val taken = list(of).map { it.name }.toSet()
        return if (wanted !in taken) wanted else generateSequence(2) { it + 1 }.map { "$wanted $it" }.first { it !in taken }
    }

    fun remove(of: Emulator, id: String) {
        when (of) {
            Emulator.FEXCORE -> FEXCorePresetManager.removePreset(app, id)
            Emulator.BOX64 -> Box64PresetManager.removePreset(of.key, app, id)
        }
        if (default(of) == id) preferences.edit().remove("${of.key}_preset").apply()
    }

    /** Writes a preset into Orion's folder; returns the file. */
    fun export(of: Emulator, id: String): File {
        val preset = list(of).first { it.id == id }
        val values = values(of, id).entries.joinToString(" ") { "${it.key}=${it.value}" }
        val file = File(OrionFolder(app).path(), "Presets/${of.key}_${preset.name.replace('/', '-')}.wbp")
        file.parentFile?.mkdirs()
        file.writeText("ID:${preset.id}\nName:${preset.name}\nEnvVars:$values\n")
        return file
    }

    fun import(of: Emulator, source: Uri) {
        val lines = app.contentResolver.openInputStream(source)?.use { it.bufferedReader().readLines() } ?: throw IOException("The file cannot be read")
        val fields = lines.mapNotNull { line -> line.split(':', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1].trim() } }.toMap()
        val name = fields["Name"]
        val vars = fields["EnvVars"]
        val prefix = of.key.uppercase().let { if (of == Emulator.FEXCORE) "FEX_" else "BOX64_" }
        val values = vars.orEmpty().split(' ').mapNotNull { pair -> pair.split('=', limit = 2).takeIf { it.size == 2 && it[0].startsWith(prefix) }?.let { it[0] to it[1] } }.toMap()
        if (name.isNullOrBlank() || values.isEmpty()) throw IOException("That is not a ${of.title} preset")
        save(of, null, freeName(of, name), values)
    }

    private companion object {
        val BREAK = Regex("<br\\s*/?>")
        val VALUE = Regex("<b>\\s*(\\d+)\\s*</b>\\s*:\\s*(.+)", RegexOption.DOT_MATCHES_ALL)
        val TAG = Regex("<[^>]*>")
        val SPACE = Regex("\\s+")
        val SMC_NOTES = mapOf("none" to "No checks", "mtrack" to "Watches memory pages, the usual way", "full" to "Checks before every run, slow")
        val TITLES = mapOf(
            "FEX_TSOENABLED" to "x86 memory ordering",
            "FEX_VECTORTSOENABLED" to "Ordering for vector moves",
            "FEX_HALFBARRIERTSOENABLED" to "Half barriers for unaligned moves",
            "FEX_MEMCPYSETTSOENABLED" to "Ordering for string copies",
            "FEX_X87REDUCEDPRECISION" to "Reduced x87 precision",
            "FEX_MULTIBLOCK" to "Multiblock",
            "FEX_MAXINST" to "Largest block, in instructions",
            "FEX_HOSTFEATURES" to "Processor features",
            "FEX_SMALLTSCSCALE" to "Scale a slow timer",
            "FEX_SMCCHECKS" to "Self-modifying code checks",
            "FEX_VOLATILEMETADATA" to "Volatile metadata",
            "FEX_MONOHACKS" to "Mono workarounds",
            "FEX_HIDEHYPERVISORBIT" to "Hide the hypervisor bit",
            "FEX_DISABLEL2CACHE" to "No second-level code cache",
            "FEX_DYNAMICL1CACHE" to "Resizing first-level code cache",
            "BOX64_DYNAREC_SAFEFLAGS" to "Safe flags",
            "BOX64_DYNAREC_FASTNAN" to "Fast NaN",
            "BOX64_DYNAREC_FASTROUND" to "Fast rounding",
            "BOX64_DYNAREC_X87DOUBLE" to "x87 as double",
            "BOX64_DYNAREC_BIGBLOCK" to "Big blocks",
            "BOX64_DYNAREC_STRONGMEM" to "Strong memory ordering",
            "BOX64_DYNAREC_FORWARD" to "Block look-ahead",
            "BOX64_DYNAREC_CALLRET" to "Fast calls and returns",
            "BOX64_DYNAREC_WAIT" to "Wait for blocks",
            "BOX64_AVX" to "AVX",
            "BOX64_MAXCPU" to "Processor cores shown",
            "BOX64_UNITYPLAYER" to "Unity player workarounds",
            "BOX64_DYNAREC_WEAKBARRIER" to "Weak barriers",
            "BOX64_DYNAREC_ALIGNED_ATOMICS" to "Aligned atomics only",
            "BOX64_DYNAREC_DF" to "Deferred flags",
            "BOX64_DYNAREC_DIRTY" to "Keep running rewritten blocks",
            "BOX64_DYNAREC_NATIVEFLAGS" to "Native flags",
            "BOX64_DYNAREC_PAUSE" to "PAUSE instruction",
            "BOX64_MMAP32" to "Low memory for 32-bit",
        )
    }
}

/** The folder exports and logs go to. */
class OrionFolder(context: Context) {

    private val app = context.applicationContext
    private val preferences get() = PreferenceManager.getDefaultSharedPreferences(app)

    fun path(): String = preferences.getString(KEY, null)?.let { FileUtils.getFilePathFromUri(app, Uri.parse(it)) } ?: OrionPaths.DEFAULT_ORION_PATH

    /** Takes a folder picked by the user; false when it is not a folder on the phone's storage. */
    fun choose(tree: Uri): Boolean {
        if (FileUtils.getFilePathFromUri(app, tree) == null) return false
        preferences.edit().putString(KEY, tree.toString()).apply()
        return true
    }

    fun reset() = preferences.edit().remove(KEY).apply()

    private companion object {
        const val KEY = "orion_path_uri"
    }
}
