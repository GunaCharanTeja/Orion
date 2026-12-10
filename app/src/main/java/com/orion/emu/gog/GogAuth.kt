package com.orion.emu.gog

import java.net.URI
import java.net.URLEncoder
import org.json.JSONObject

/**
 * GOG sign-in, as GOG's community API notes describe it: the ordinary OAuth authorization-code flow with the public client identity
 * of GOG's own desktop app. Nothing here touches the network or the phone, so it can be tested on its own.
 *
 * The protocol was studied from bcd-games (GPL-3.0, BCD) and the community gogapidocs; the code is Orion's own.
 */
object GogAuth {
    const val CLIENT_ID = "46899977096215655"
    const val CLIENT_SECRET = "9d85c43b1482497dbbce61f6e4aa173a433796eeae2ca8c5f6129f2dc4de46d9"
    const val REDIRECT = "https://embed.gog.com/on_login_success?origin=client"

    /** The page the sign-in sheet opens. It moves on to login.gog.com by itself. */
    val loginUrl: String get() = "https://auth.gog.com/auth?" + query("client_id" to CLIENT_ID, "redirect_uri" to REDIRECT, "response_type" to "code", "layout" to "client2")

    fun tokenUrl(code: String): String = "https://auth.gog.com/token?" + query(
        "client_id" to CLIENT_ID, "client_secret" to CLIENT_SECRET, "grant_type" to "authorization_code", "code" to code, "redirect_uri" to REDIRECT,
    )

    fun refreshUrl(refreshToken: String): String = "https://auth.gog.com/token?" + query(
        "client_id" to CLIENT_ID, "client_secret" to CLIENT_SECRET, "grant_type" to "refresh_token", "refresh_token" to refreshToken,
    )

    fun userUrl(userId: String): String = "https://users.gog.com/users/$userId"

    /** Every value percent-encoded strictly, the redirect address included. */
    fun query(vararg items: Pair<String, String>): String =
        items.joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, "UTF-8").replace("+", "%20") }

    /**
     * The code from the address GOG's page ends on once the sign-in is done, or null for any other address: exactly
     * https://embed.gog.com/on_login_success carrying one plain `code`.
     */
    fun codeFrom(address: String): String? {
        val uri = runCatching { URI(address) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() != "https" || uri.host?.lowercase() != "embed.gog.com") return null
        if (uri.userInfo != null || (uri.port != -1 && uri.port != 443) || uri.path != "/on_login_success") return null
        val codes = (uri.rawQuery ?: return null).split('&').filter { it.startsWith("code=") }
        if (codes.size != 1) return null
        val code = codes[0].removePrefix("code=")
        if (code.length !in 8..2048) return null
        return code.takeIf { c -> c.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "-._~" } }
    }

    class Tokens(val access: String, val refresh: String, val expires: Long, val userId: String, val userName: String?) {
        /** Refreshed when under five minutes are left. */
        fun needsRefresh(now: Long): Boolean = now + 300_000 >= expires

        fun withName(name: String?) = Tokens(access, refresh, expires, userId, name)

        fun toJson(): String = JSONObject().put("a", access).put("r", refresh).put("e", expires).put("u", userId).put("n", userName ?: JSONObject.NULL).toString()

        override fun toString() = "GogTokens(<hidden>)"

        companion object {
            fun fromJson(text: String): Tokens? = runCatching {
                val o = JSONObject(text)
                Tokens(o.getString("a"), o.getString("r"), o.getLong("e"), o.getString("u"), o.optString("n").takeIf { it.isNotEmpty() && !o.isNull("n") })
            }.getOrNull()
        }
    }

    /** GOG's token reply. A refresh that sends no new refresh token or user id keeps the previous ones. */
    fun tokens(reply: String, now: Long, previous: Tokens? = null): Tokens? {
        val o = runCatching { JSONObject(reply) }.getOrNull() ?: return null
        fun text(key: String): String? = if (o.has(key) && !o.isNull(key)) o.get(key).toString().takeIf { it.isNotEmpty() } else null
        val access = text("access_token") ?: return null
        val refresh = text("refresh_token") ?: previous?.refresh ?: return null
        val user = (text("user_id") ?: previous?.userId)?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: return null
        val seconds = (text("expires_in")?.toDoubleOrNull() ?: 3600.0).coerceIn(60.0, 86400.0)
        return Tokens(access, refresh, now + (seconds * 1000).toLong(), user, previous?.userName)
    }

    /** The account's public name, from its profile. */
    fun userName(reply: String): String? {
        val name = runCatching { JSONObject(reply).optString("username") }.getOrNull()?.trim() ?: return null
        return name.takeIf { it.isNotEmpty() && it.length <= 64 }
    }

    /** GOG's own hosts: the only addresses Orion follows from a reply. */
    fun trusted(address: String?): Boolean {
        val uri = runCatching { URI(address ?: return false) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return uri.scheme == "https" && uri.userInfo == null && (host == "gog.com" || host.endsWith(".gog.com") || host.endsWith(".gog-statics.com"))
    }
}
