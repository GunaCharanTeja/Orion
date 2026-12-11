package com.orion.emu.gog

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.util.zip.InflaterInputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** GOG sign-in has no revoke: signing out deletes the tokens. They are kept under a key that cannot leave the phone. */
class GogAccount(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("gog_account", Context.MODE_PRIVATE)

    /** The name of whoever is signed in, without opening the tokens. */
    fun name(): String? = preferences.getString("name", null)?.takeIf { preferences.contains("tokens") }

    fun signedIn(): Boolean = preferences.contains("tokens")

    fun read(): GogAuth.Tokens? {
        val sealed = preferences.getString("tokens", null) ?: return null
        val text = runCatching {
            val bytes = Base64.decode(sealed, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV))
            String(cipher.doFinal(bytes, IV, bytes.size - IV), Charsets.UTF_8)
        }.getOrNull() ?: return null
        return GogAuth.Tokens.fromJson(text)
    }

    fun save(tokens: GogAuth.Tokens) {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == IV)
        val sealed = cipher.iv + cipher.doFinal(tokens.toJson().toByteArray(Charsets.UTF_8))
        preferences.edit().putString("name", tokens.userName ?: "GOG").putString("tokens", Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
    }

    fun clear() {
        preferences.edit().clear().apply()
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val STORE = "AndroidKeyStore"
        const val ALIAS = "orion.gog"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV = 12
    }
}

/** What the installer asks of GOG: lists (signed in or not) and chunks. [GogSession] is the real one; tests give their own. */
interface GogSource {
    /** The reply for an address, unpacked when GOG sent it as zlib. */
    fun json(url: String, signedIn: Boolean, limit: Int = 8 shl 20): String

    /** A chunk's packed bytes from a secure link's address (no sign-in); at most [limit] bytes. */
    fun chunk(url: String, limit: Int): ByteArray
}

/** GOG refused a call; `status` is the HTTP status. */
class GogHttpException(val status: Int) : IOException("GOG answered $status")

/** GOG's sign-in was refused for good (a refresh was turned down): the person has to sign in again. */
class GogSignedOut : IOException("Sign in to GOG again.")

/**
 * GOG's web APIs with the signed-in token: a token about to lapse is refreshed first, and a call GOG refuses with 401 is tried once more
 * with a fresh one. Bodies are bounded. Nothing here is ever logged (addresses can carry tokens).
 */
class GogSession(private val account: GogAccount, private val clock: () -> Long = System::currentTimeMillis) : GogSource {
    @Volatile private var tokens: GogAuth.Tokens? = null
    private val lock = Any()

    fun signedIn(): Boolean = account.signedIn()

    fun name(): String? = account.name()

    /** Exchanges the sign-in page's code for tokens and keeps them, with the account's public name. */
    fun signIn(code: String): GogAuth.Tokens {
        val reply = get(GogAuth.tokenUrl(code), null, 64 shl 10)
        var made = GogAuth.tokens(String(reply), clock()) ?: throw IOException("GOG's reply was not what Orion expects")
        runCatching { GogAuth.userName(String(get(GogAuth.userUrl(made.userId), null, 256 shl 10))) }.getOrNull()?.let { made = made.withName(it) }
        synchronized(lock) { tokens = made; account.save(made) }
        return made
    }

    fun signOut() = synchronized(lock) { tokens = null; account.clear() }

    private fun current(): GogAuth.Tokens? = tokens ?: account.read().also { tokens = it }

    /** A current access token, refreshed first when it is about to lapse. */
    fun accessToken(): String {
        synchronized(lock) {
            val held = current() ?: throw GogSignedOut()
            return if (held.needsRefresh(clock())) refreshLocked(held).access else held.access
        }
    }

    private fun refreshLocked(held: GogAuth.Tokens): GogAuth.Tokens {
        val fresh = try {
            GogAuth.tokens(String(get(GogAuth.refreshUrl(held.refresh), null, 64 shl 10)), clock(), held) ?: throw GogSignedOut()
        } catch (e: GogHttpException) {
            if (e.status == 400 || e.status == 401 || e.status == 403) {
                tokens = null
                account.clear()
                throw GogSignedOut()
            }
            throw e
        }
        tokens = fresh
        account.save(fresh)
        return fresh
    }

    /** A call with the signed-in token; a refused token is refreshed once and the call tried again. */
    fun data(url: String, limit: Int = 8 shl 20): ByteArray {
        val token = accessToken()
        return try {
            get(url, token, limit)
        } catch (e: GogHttpException) {
            if (e.status != 401) throw e
            val fresh = synchronized(lock) { refreshLocked(current() ?: throw GogSignedOut()).access }
            get(url, fresh, limit)
        }
    }

    /** What a game's own client identity gets from GOG in place of the sign-in's refresh token: a token of the game, and the user it is for. */
    class GameToken(val access: String, val userId: String, val expires: Long) {
        override fun toString() = "GogGameToken(<hidden>)"
    }

    /** A token for the game's own client (its cloud saves answer to that, not to Orion's), got with the signed-in refresh token. */
    fun gameToken(clientId: String, secret: String): GameToken {
        accessToken()
        val held = synchronized(lock) { current() } ?: throw GogSignedOut()
        val reply = JSONObject(String(get(GogCloud.gameTokenUrl(clientId, secret, held.refresh), null, 64 shl 10)))
        val access = reply.optString("access_token")
        val user = reply.opt("user_id")?.toString().orEmpty()
        if (access.isEmpty() || user.isEmpty()) throw IOException("GOG's reply was not what Orion expects")
        return GameToken(access, user, clock() + reply.optLong("expires_in", 3600) * 1000)
    }

    override fun chunk(url: String, limit: Int): ByteArray = get(url, null, limit)

    /** A call without a sign-in (GOG's public pictures and game database). */
    fun open(url: String, limit: Int = 8 shl 20): ByteArray = get(url, null, limit)

    /** The reply, unpacked when GOG sent it as zlib (build and depot manifests are). */
    override fun json(url: String, signedIn: Boolean, limit: Int): String {
        val raw = if (signedIn) data(url, limit) else open(url, limit)
        return String(unzlib(raw, 256 shl 20), Charsets.UTF_8)
    }

    companion object {
        /** Reads `limit` bytes at most; a longer reply is an error. */
        fun get(url: String, bearer: String?, limit: Int): ByteArray {
            require(url.startsWith("https://")) { "https only" }
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "Orion")
                if (bearer != null) setRequestProperty("Authorization", "Bearer $bearer")
            }
            try {
                val status = connection.responseCode
                if (status !in 200..299) throw GogHttpException(status)
                val expected = connection.contentLengthLong
                val initial = if (expected in 1..limit.toLong()) expected.toInt() else 16 * 1024
                val out = DirectBytesOutput(initial)
                connection.inputStream.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (out.size() + n > limit) throw IOException("GOG's reply is larger than expected")
                        out.write(buffer, 0, n)
                    }
                }
                return out.exactBytes()
            } finally {
                connection.disconnect()
            }
        }

        /** Avoids doubling allocations when the size is known up front, and skips copying when the buffer matches. */
        private class DirectBytesOutput(initialSize: Int) : ByteArrayOutputStream(initialSize) {
            fun exactBytes(): ByteArray = if (count == buf.size) buf else toByteArray()
        }

        /** zlib data unpacked (at most `limit` bytes); anything that is not zlib comes back as it is. */
        fun unzlib(data: ByteArray, limit: Int): ByteArray {
            val zlib = data.size >= 2 && (data[0].toInt() and 0x0f) == 8 && (((data[0].toInt() and 0xff) shl 8) or (data[1].toInt() and 0xff)) % 31 == 0
            if (!zlib) return data
            val out = DirectBytesOutput(maxOf(data.size * 2, 16 * 1024).coerceAtMost(limit))
            InflaterInputStream(data.inputStream()).use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (out.size() + n > limit) throw IOException("GOG's reply is larger than expected")
                    out.write(buffer, 0, n)
                }
            }
            return out.exactBytes()
        }
    }
}
