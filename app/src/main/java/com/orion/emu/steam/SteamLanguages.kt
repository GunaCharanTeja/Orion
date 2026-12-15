package com.orion.emu.steam

import android.content.Context
import java.util.Locale

/** The languages Steam names its depots and games by, and which one a download takes. */
object SteamLanguages {
    /** Steam's key and what it is called on screen, in the order Steam lists them. */
    val all: List<Pair<String, String>> = listOf(
        "arabic" to "العربية (Arabic)", "bulgarian" to "Български (Bulgarian)", "schinese" to "简体中文 (Simplified Chinese)",
        "tchinese" to "繁體中文 (Traditional Chinese)", "czech" to "Čeština (Czech)", "danish" to "Dansk (Danish)", "dutch" to "Nederlands (Dutch)",
        "english" to "English", "finnish" to "Suomi (Finnish)", "french" to "Français (French)", "german" to "Deutsch (German)",
        "greek" to "Ελληνικά (Greek)", "hungarian" to "Magyar (Hungarian)", "indonesian" to "Bahasa Indonesia (Indonesian)",
        "italian" to "Italiano (Italian)", "japanese" to "日本語 (Japanese)", "koreana" to "한국어 (Korean)", "norwegian" to "Norsk (Norwegian)",
        "polish" to "Polski (Polish)", "portuguese" to "Português (Portuguese)", "brazilian" to "Português-Brasil (Brazilian Portuguese)",
        "romanian" to "Română (Romanian)", "russian" to "Русский (Russian)", "latam" to "Español-Latinoamérica (Latin American Spanish)",
        "spanish" to "Español-España (Spanish)", "swedish" to "Svenska (Swedish)", "thai" to "ไทย (Thai)", "turkish" to "Türkçe (Turkish)",
        "ukrainian" to "Українська (Ukrainian)", "vietnamese" to "Tiếng Việt (Vietnamese)",
    )

    const val ENGLISH = "english"

    fun label(key: String): String = all.firstOrNull { it.first.equals(key, true) }?.second ?: key.replaceFirstChar { it.uppercase() }

    /** The language of the phone, in Steam's words; English when Steam has none for it. */
    fun ofLocale(locale: Locale): String {
        val lang = locale.language.lowercase()
        val region = locale.country.uppercase()
        return when (lang) {
            "ar" -> "arabic"; "bg" -> "bulgarian"; "cs" -> "czech"; "da" -> "danish"; "nl" -> "dutch"; "fi" -> "finnish"
            "fr" -> "french"; "de" -> "german"; "el" -> "greek"; "hu" -> "hungarian"; "id", "in" -> "indonesian"; "it" -> "italian"
            "ja" -> "japanese"; "ko" -> "koreana"; "no", "nb", "nn" -> "norwegian"; "pl" -> "polish"; "ro" -> "romanian"
            "ru" -> "russian"; "sv" -> "swedish"; "th" -> "thai"; "tr" -> "turkish"; "uk" -> "ukrainian"; "vi" -> "vietnamese"
            "zh" -> if (region in setOf("TW", "HK", "MO") || locale.script.equals("Hant", true)) "tchinese" else "schinese"
            "pt" -> if (region == "BR") "brazilian" else "portuguese"
            "es" -> if (region == "ES" || region.isEmpty()) "spanish" else "latam"
            else -> ENGLISH
        }
    }

    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences("steam", Context.MODE_PRIVATE)

    /** What the player chose for new downloads; null while they have chosen nothing, which follows the phone. */
    fun chosen(context: Context): String? = preferences(context).getString("language", null)?.takeIf { key -> all.any { it.first == key } }

    fun choose(context: Context, key: String?) = preferences(context).edit().apply { if (key == null) remove("language") else putString("language", key) }.apply()

    /** The language a new download is asked for: the choice, else the phone's. A game that does not offer it falls back to English (`SteamApp.gameLanguage`). */
    fun preferred(context: Context): String = chosen(context) ?: ofLocale(Locale.getDefault())

    /** The languages a game offers, in Steam's order; English is always among them. */
    fun offered(supported: Set<String>): List<String> {
        val keys = supported.map { it.lowercase() }.toSet() + ENGLISH
        return all.map { it.first }.filter { it in keys }
    }
}
