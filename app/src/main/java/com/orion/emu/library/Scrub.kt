package com.orion.emu.library

/**
 * Takes out of a piece of text what must not leave the phone in a crash report: where the player keeps things,
 * their names, sign-in material and addresses. Whatever is cut is replaced by a word in angle brackets so that a
 * reader can still see that something stood there. The same text always gives the same result.
 */
object Scrub {
    private val email = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")
    private val steamId = Regex("\\b7656119\\d{10}\\b")
    private val address4 = Regex("\\b(?:(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)\\b")
    private val address6 = Regex("\\b(?:[0-9A-Fa-f]{1,4}:){4,7}[0-9A-Fa-f]{1,4}\\b")
    private val mac = Regex("\\b(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\\b")
    private val web = Regex("(https?://)([^/\\s\"'<>@]*@)?([^/\\s\"'<>?#]+)([^\\s\"'<>?#]*)(\\?[^\\s\"'<>#]*)?(#\\S*)?")
    private val longToken = Regex("[A-Za-z0-9+/_\\-]{40,}={0,2}")
    private val hexOnly = Regex("[0-9A-Fa-f]+")
    private val jwt = Regex("eyJ[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]*")
    private val sdcard = Regex("/(?:storage/emulated|sdcard|mnt/sdcard)/\\d*")
    private val volume = Regex("/storage/(?!emulated/|self/)[^/\\s\"']+")
    private val mediaRw = Regex("/mnt/media_rw/[^/\\s\"']+")
    private val appData = Regex("/data/(?:user/\\d+|data)/[A-Za-z0-9_.]+")
    private val androidData = Regex("/Android/(?:data|media|obb)/[A-Za-z0-9_.]+")
    private val winUser = Regex("(?i)([A-Z]:[\\\\/]+users[\\\\/]+)([^\\\\/\\s\"']+)")
    private val unixHome = Regex("(/home/|/Users/)([^/\\s\"']+)")
    private val secretWord = Regex("(?i)\\b(token|password|passwd|secret|authorization|bearer|cookie|exchange[_ ]?code|refresh[_ ]?token|access[_ ]?token|api[_-]?key)\\b(\\s*[:=]\\s*|\\s+)((?:bearer|basic)\\s+)?(\\S+)")

    /** [secrets] are strings that are never to appear at all, such as the addresses the app was built with. */
    fun clean(text: String, secrets: Collection<String> = emptyList()): String {
        var out = text
        for (secret in secrets) if (secret.length >= 8) out = out.replace(secret, "<removed>")
        out = jwt.replace(out, "<token>")
        out = web.replace(out) { m ->
            val query = if (m.groupValues[5].isNotEmpty()) "?<removed>" else ""
            m.groupValues[1] + m.groupValues[3] + m.groupValues[4] + query
        }
        out = secretWord.replace(out) { m -> m.groupValues[1] + m.groupValues[2] + "<removed>" }
        out = email.replace(out, "<email>")
        out = steamId.replace(out, "<steamid>")
        out = mac.replace(out, "<mac>")
        out = address6.replace(out, "<address>")
        out = address4.replace(out) { m -> if (m.value == "0.0.0.0" || m.value == "127.0.0.1") m.value else "<address>" }
        out = appData.replace(out, "<app>")
        out = androidData.replace(out, "/Android/<app>")
        out = volume.replace(out, "<storage>")
        out = mediaRw.replace(out, "<storage>")
        out = sdcard.replace(out, "<storage>")
        out = winUser.replace(out) { m -> m.groupValues[1] + "<user>" }
        out = unixHome.replace(out) { m -> m.groupValues[1] + "<user>" }
        // a long run that mixes capitals, small letters and digits is a key or a token, not a hash (hex) or a path (small letters)
        out = longToken.replace(out) { m -> if (looksLikeKey(m.value)) "<token>" else m.value }
        return out
    }

    private fun looksLikeKey(run: String) =
        !hexOnly.matches(run) && run.any { it.isUpperCase() } && run.any { it.isLowerCase() } && run.any { it.isDigit() }
}
