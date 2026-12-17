package com.orion.emu.i18n

import android.content.Context
import android.os.LocaleList
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.LayoutDirection
import androidx.preference.PreferenceManager
import org.json.JSONObject

/**
 * The language of the app's own words. The English text in the code is the key; a language is a catalog in assets/i18n/<code>.json
 * ({"English text": "translation"}, see [Translator]). A language is on offer once its catalog is in the app, so adding one is adding
 * a file and a line in [known]. The choice is kept in the preferences ("" follows the phone: the first of its languages that
 * Orion has, else English), and changing it redraws every screen at once, no restart.
 */
object Tr {
    /** [name] is the language in its own letters, which is how a person looks for it. [stop] ends a sentence there. */
    class Language(val code: String, val name: String, val stop: String = ".", val rtl: Boolean = false)

    val known = listOf(
        Language("en", "English"),
        Language("ru", "Русский"),
        Language("de", "Deutsch"),
        Language("zh", "简体中文", stop = "。"),
        Language("ja", "日本語", stop = "。"),
        Language("ar", "العربية", rtl = true),
        Language("fa", "فارسی", rtl = true),
        Language("pt", "Português (Brasil)"),
        Language("es", "Español"),
        Language("id", "Bahasa Indonesia"),
    )

    private const val KEY = "language"
    private var context: Context? = null
    private var offered: List<Language> = listOf(known[0])

    // read while a screen is drawn, so that a change of language redraws it
    private var translator by mutableStateOf<Translator?>(null)
    var current by mutableStateOf(known[0])
        private set

    /** What the picker lists: English and every language whose catalog is in the app. */
    val available: List<Language> get() = offered

    /** The saved choice: a language code, or "" for the phone's own. */
    val choice: String get() = context?.let { PreferenceManager.getDefaultSharedPreferences(it).getString(KEY, "") }.orEmpty()

    val direction: LayoutDirection get() = if (current.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr

    fun init(app: Context) {
        context = app.applicationContext
        val inApp = app.assets.list("i18n").orEmpty().map { it.removeSuffix(".json") }.toSet()
        offered = known.filter { it.code == "en" || it.code in inApp }
        load(resolve(choice))
    }

    /** Takes effect at once. Pass "" to follow the phone again. */
    fun choose(code: String) {
        val app = context ?: return
        PreferenceManager.getDefaultSharedPreferences(app).edit().putString(KEY, code).apply()
        load(resolve(code))
    }

    /** Orion's words in the chosen language, for places that are not drawn by a screen: toasts and notifications. */
    @JvmStatic
    fun t(text: String): String = translator?.translate(text) ?: text

    private fun resolve(code: String): Language {
        offered.firstOrNull { it.code == code }?.let { return it }
        val phone = LocaleList.getDefault()
        for (i in 0 until phone.size()) {
            val language = phone[i].language
            // the old codes some phones still report
            val wanted = when (language) { "iw" -> "he"; "in" -> "id"; else -> language }
            offered.firstOrNull { it.code == wanted }?.let { return it }
        }
        return known[0]
    }

    private fun load(language: Language) {
        val app = context
        var next: Translator? = null
        if (app != null && language.code != "en") {
            runCatching {
                val json = JSONObject(app.assets.open("i18n/${language.code}.json").bufferedReader(Charsets.UTF_8).use { it.readText() })
                val catalog = HashMap<String, String>(json.length() * 2)
                for (key in json.keys()) catalog[key] = json.getString(key)
                next = Translator(catalog, language.stop, language.code)
            }
        }
        translator = next
        current = if (next != null || language.code == "en") language else known[0]
    }
}
