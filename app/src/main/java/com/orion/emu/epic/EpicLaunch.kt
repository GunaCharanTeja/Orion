package com.orion.emu.epic

import android.content.Context
import com.orion.emu.library.Game
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * What an Epic game is told when it starts, so that its online features work: Epic's launcher hands a game a one-use exchange code (good for
 * a few minutes) and the account's name and ids. The code is asked for at Play, held in memory for the start of this one game and never
 * written down. With no network, no sign-in or no answer the game starts as before, in its offline form.
 */
object EpicLaunch {
    private const val EXCHANGE = "https://account-public-service-prod03.ol.epicgames.com/account/api/oauth/exchange"

    private val pending = ConcurrentHashMap<String, List<String>>()

    /** Whether an exchange code looks like Epic's (32 hexadecimal digits): nothing else goes on a command line. */
    fun validCode(code: String) = code.length == 32 && code.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    fun code(reply: String): String? = runCatching { JSONObject(reply).optString("code") }.getOrNull()?.takeIf(::validCode)

    /** A display name that is safe inside quotes on a command line. */
    fun safeName(name: String): String = name.filter { it.isLetterOrDigit() || it == ' ' || it == '_' || it == '-' || it == '.' }.trim().take(64).ifEmpty { "EpicUser" }

    /** The arguments that sign the game in, in the form Epic's launcher uses, minus any that [have] already holds. [code] null means offline: only who the player is. */
    fun parts(have: String, name: String, account: String, sandbox: String?, code: String?): List<String> {
        val out = ArrayList<String>()
        fun add(key: String, value: String) { if (!have.contains(key, ignoreCase = true)) out += value }
        add("-epicusername=", "-epicusername=\"${safeName(name)}\"")
        if (account.isNotEmpty() && EpicCloud.validAccount(account)) add("-epicuserid=", "-epicuserid=$account")
        if (sandbox != null && EpicCatalog.validNamespace(sandbox)) add("-epicsandboxid=", "-epicsandboxid=$sandbox")
        if (code != null && validCode(code)) {
            add("-AUTH_LOGIN=", "-AUTH_LOGIN=unused")
            add("-AUTH_PASSWORD=", "-AUTH_PASSWORD=$code")
            add("-AUTH_TYPE=", "-AUTH_TYPE=exchangecode")
        }
        return out
    }

    fun offline(context: Context, app: String) = context.applicationContext.getSharedPreferences("epic", Context.MODE_PRIVATE).getBoolean("offline_$app", false)

    fun setOffline(context: Context, app: String, value: Boolean) =
        context.applicationContext.getSharedPreferences("epic", Context.MODE_PRIVATE).edit().putBoolean("offline_$app", value).apply()

    /** At Play: fetches the code and holds the arguments for this game's start. Never throws; the game starts either way. */
    suspend fun prepare(context: Context, game: Game, shortcutKey: String) = withContext(Dispatchers.IO) {
        pending.remove(shortcutKey)
        runCatching {
            val app = context.applicationContext
            val install = EpicCloudSaves.installOf(app, game.program) ?: return@runCatching
            if (offline(app, install.app)) return@runCatching
            val online = app.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork != null
            if (!online) return@runCatching
            val session = EpicSession(EpicAccount(app))
            val account = session.accountId() ?: return@runCatching
            val name = session.name() ?: return@runCatching
            val sandbox = EpicLibrary(app, session).cachedAll().firstOrNull { it.id == install.app }?.namespace
            val code = code(session.api(EXCHANGE, 64 * 1024))
            pending[shortcutKey] = parts("", name, account, sandbox, code)
        }
    }

    /** The command line of the game with what [prepare] held added (what the line has already is not repeated); what was held is used once. */
    @JvmStatic
    fun extend(shortcutKey: String, args: String): String {
        val held = pending.remove(shortcutKey) ?: return args
        val keep = held.filter { part -> !args.contains(part.substringBefore('='), ignoreCase = true) }
        return (args + " " + keep.joinToString(" ")).trim()
    }
}
