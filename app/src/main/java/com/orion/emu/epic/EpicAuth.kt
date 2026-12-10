package com.orion.emu.epic

import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import org.json.JSONObject

/**
 * Epic Games' sign-in: Epic's own login page in a web view, whose redirect page answers with a small JSON text holding an authorization
 * code; that code, traded at the account service's token endpoint with the launcher's public client identity, gives the tokens. Refresh is the
 * same endpoint. The password goes to Epic's page and nowhere else. Pure: nothing here reads the network or the phone.
 *
 * The protocol was studied from bcd-games (GPL-3.0, BCD) and EpicResearch's documentation; the code is Orion's own. Epic tolerates third-party
 * use of the launcher's client identity today and could stop.
 */
object EpicAuth {
    const val CLIENT_ID = "34a02cf8f4414e29b15921876da36f9a"
    const val CLIENT_SECRET = "daafbccc737745039dffe53d94fc76cf"
    const val ACCOUNT_HOST = "account-public-service-prod03.ol.epicgames.com"

    /** The page Epic's login ends on for this client: a JSON text with the authorization code. */
    const val REDIRECT_PAGE = "https://www.epicgames.com/id/api/redirect?clientId=$CLIENT_ID&responseType=code"

    /** The launcher-shaped user agent for API calls. */
    const val USER_AGENT = "UELauncher/11.0.1 Windows/10.0.19041.1.256.64bit"

    val loginUrl: String get() = "https://www.epicgames.com/id/login?redirectUrl=" + encode(REDIRECT_PAGE)

    /** Percent-encodes everything but the unreserved characters. */
    fun encode(text: String): String = URLEncoder.encode(text, "UTF-8").replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

    /** The page Epic's login ends on: exactly https://www.epicgames.com/id/api/redirect, nowhere else. Only this page's text is ever read. */
    fun isRedirectPage(address: String): Boolean {
        val uri = runCatching { URI(address) }.getOrNull() ?: return false
        return uri.scheme?.lowercase() == "https" && uri.host?.lowercase() == "www.epicgames.com" && uri.userInfo == null &&
            (uri.port == -1 || uri.port == 443) && uri.path == "/id/api/redirect"
    }

    sealed interface Page {
        data class Code(val code: String) : Page

        /** Epic wants a step finished on its own pages first (a privacy policy, a date of birth). */
        data class Corrective(val action: String) : Page

        data object Other : Page
    }

    /** What the redirect page's text says: its authorization code, a step Epic wants finished first, or neither. */
    fun page(text: String): Page {
        val o = jsonObject(text) ?: return Page.Other
        val code = o.optString("authorizationCode")
        if (isCode(code)) return Page.Code(code)
        codeFrom(o.optString("redirectUrl"))?.let { return Page.Code(it) }
        val errorCode = o.optString("errorCode")
        val action = o.optString("correctiveAction").ifEmpty { o.optString("corrective_action") }
        if (errorCode.endsWith("corrective_action_required") || action.isNotEmpty()) return Page.Corrective(sanitizedAction(action))
        return Page.Other
    }

    /** Extracts a sign-in result from pasted browser output: raw code, redirect URL, or Epic redirect JSON. */
    fun parseInput(text: String): Page {
        val trimmed = text.trim()
        if (isCode(trimmed)) return Page.Code(trimmed)
        codeFrom(trimmed)?.let { return Page.Code(it) }
        return page(trimmed)
    }

    /** A code in an address Epic's page redirects to: only a local address (http://localhost/...?code=...) carries one, and no other address does. */
    fun codeFrom(address: String): String? {
        val uri = runCatching { URI(address) }.getOrNull() ?: return null
        val host = uri.host?.lowercase()
        if ((uri.scheme != "http" && uri.scheme != "https") || (host != "localhost" && host != "127.0.0.1") || uri.userInfo != null) return null
        val codes = (uri.rawQuery ?: return null).split('&').filter { it.startsWith("code=") }
        return codes.singleOrNull()?.removePrefix("code=")?.takeIf { isCode(it) }
    }

    /** Epic's names for these steps are capital letters and underscores (PRIVACY_POLICY_ACCEPTANCE); anything else is not shown. */
    fun sanitizedAction(text: String): String = if (text.isNotEmpty() && text.length <= 48 && text.all { it in 'A'..'Z' || it in '0'..'9' || it == '_' }) text else "UNKNOWN"

    /** A JSON object in [text]; the page may wrap it in markup, so the first `{` to the last `}` is taken. */
    fun jsonObject(text: String): JSONObject? {
        var body = text.trim()
        if (!body.startsWith("{")) {
            val first = body.indexOf('{')
            val last = body.lastIndexOf('}')
            if (first < 0 || last <= first) return null
            body = body.substring(first, last + 1)
        }
        if (body.length > 65_536) return null
        return runCatching { JSONObject(body) }.getOrNull()
    }

    /** An authorization code: letters and digits, 16 to 64 of them (Epic's are 32 hexadecimal digits). */
    fun isCode(text: String): Boolean = text.length in 16..64 && text.all { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' }

    fun isToken(text: String): Boolean = text.length in 8..8192 && text.all { it.code in 0x21..0x7E }

    val basicAuthorization: String get() = "basic " + Base64.getEncoder().encodeToString("$CLIENT_ID:$CLIENT_SECRET".toByteArray())

    /** A form body: every name and value percent-encoded strictly. */
    fun form(vararg items: Pair<String, String>): String = items.joinToString("&") { encode(it.first) + "=" + encode(it.second) }

    const val TOKEN_URL = "https://$ACCOUNT_HOST/account/api/oauth/token"
    const val VERIFY_URL = "https://$ACCOUNT_HOST/account/api/oauth/verify"

    fun tokenBody(code: String) = form("grant_type" to "authorization_code", "code" to code, "token_type" to "eg1")

    fun refreshBody(refreshToken: String) = form("grant_type" to "refresh_token", "refresh_token" to refreshToken, "token_type" to "eg1")

    fun killUrl(accessToken: String) = "https://$ACCOUNT_HOST/account/api/oauth/sessions/kill/" + encode(accessToken)

    class Tokens(val access: String, val refresh: String, val accessExpires: Long, val accountId: String?, val displayName: String?) {
        /** Refreshed when under ten minutes are left. */
        fun needsRefresh(now: Long) = now + 600_000 >= accessExpires

        fun toJson(): String = JSONObject().put("a", access).put("r", refresh).put("e", accessExpires).put("i", accountId ?: JSONObject.NULL).put("n", displayName ?: JSONObject.NULL).toString()

        override fun toString() = "EpicTokens(<hidden>)"

        companion object {
            fun fromJson(text: String): Tokens? = runCatching {
                val o = JSONObject(text)
                Tokens(o.getString("a"), o.getString("r"), o.getLong("e"), o.optString("i").takeIf { it.isNotEmpty() && !o.isNull("i") }, o.optString("n").takeIf { it.isNotEmpty() && !o.isNull("n") })
            }.getOrNull()
        }
    }

    /** Epic's token reply. A refresh that sends no new refresh token, account or name keeps the previous ones. */
    fun tokens(reply: String, now: Long, previous: Tokens? = null): Tokens? {
        val o = runCatching { JSONObject(reply) }.getOrNull() ?: return null
        fun text(vararg keys: String): String? = keys.firstNotNullOfOrNull { k -> o.optString(k).takeIf { it.isNotEmpty() && !o.isNull(k) } }
        val access = text("access_token")?.takeIf { isToken(it) } ?: return null
        val refresh = (text("refresh_token") ?: previous?.refresh)?.takeIf { isToken(it) } ?: return null
        val seconds = (o.optDouble("expires_in", Double.NaN).takeIf { !it.isNaN() } ?: 3600.0).coerceIn(60.0, 7 * 86400.0)
        val account = text("account_id", "accountId")?.takeIf { it.length in 8..64 && it.all(Char::isLetterOrDigit) } ?: previous?.accountId
        val name = text("displayName", "display_name")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: previous?.displayName
        return Tokens(access, refresh, now + (seconds * 1000).toLong(), account, name)
    }

    /** The verify reply's account id and display name. */
    fun identity(reply: String): Pair<String?, String?> {
        val o = runCatching { JSONObject(reply) }.getOrNull() ?: return null to null
        val account = (o.optString("account_id").ifEmpty { o.optString("accountId") }).takeIf { it.length in 8..64 && it.all(Char::isLetterOrDigit) }
        val name = (o.optString("display_name").ifEmpty { o.optString("displayName") }).trim().takeIf { it.isNotEmpty() && it.length <= 64 }
        return account to name
    }

    /** A hostname is one of Epic's own: the only hosts Orion follows from a reply, apart from the CDN folders the asset service names. */
    fun trusted(address: String?): Boolean {
        val uri = runCatching { URI(address ?: return false) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return uri.scheme == "https" && uri.userInfo == null && (host == "epicgames.com" || host.endsWith(".epicgames.com") || host.endsWith(".epicgamescdn.com"))
    }
}
