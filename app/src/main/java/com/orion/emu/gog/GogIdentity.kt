package com.orion.emu.gog

import android.content.Context
import java.io.File
import java.io.IOException
import org.json.JSONObject

/**
 * A GOG game's own client identity (its id and secret, from its newest build) and a token made with it. Cloud saves and achievements both
 * answer to this identity and not to Orion's sign-in. The identity does not change, so it is kept on the phone.
 */
class GogIdentity(context: Context, private val product: String, private val session: GogSession) {
    private val kept = File(context.applicationContext.filesDir, "gog/identity")
    private var held: GogSession.GameToken? = null
    private var known: Pair<String, String>? = null

    /** The client id and secret of the game; throws with words for the person when the build carries none. */
    fun credentials(): Pair<String, String> {
        known?.let { return it }
        val file = File(kept, "$product.json")
        runCatching {
            val o = JSONObject(file.readText())
            val pair = o.getString("id") to o.getString("secret")
            if (GogCloud.validKey(pair.first) && GogCloud.validKey(pair.second)) return pair.also { known = it }
        }
        val build = GogContent.newestBuild(session.json(GogContent.buildsUrl(product), signedIn = true))
        val manifest = GogContent.parseBuildManifest(session.json(build.link, signedIn = false))
        val found = GogCloud.credentials(manifest) ?: throw IOException("GOG gives this game no cloud identity, so it has no cloud saves or achievements.")
        runCatching {
            kept.mkdirs()
            file.writeText(JSONObject().put("id", found.first).put("secret", found.second).toString())
        }
        known = found
        return found
    }

    /** A token for the game's client, fresh enough to use. */
    fun token(): GogSession.GameToken {
        held?.takeIf { it.expires - System.currentTimeMillis() > 60_000 }?.let { return it }
        val (id, secret) = credentials()
        return session.gameToken(id, secret).also { held = it }
    }

    companion object {
        fun forget(context: Context, product: String) {
            File(context.applicationContext.filesDir, "gog/identity/$product.json").delete()
        }
    }
}
