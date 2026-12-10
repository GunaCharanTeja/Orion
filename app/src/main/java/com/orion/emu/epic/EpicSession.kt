package com.orion.emu.epic

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Epic's tokens are kept under a key that cannot leave the phone; signing out deletes them (and ends the session at Epic when it can). */
class EpicAccount(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("epic_account", Context.MODE_PRIVATE)

    /** The name of whoever is signed in, without opening the tokens. */
    fun name(): String? = preferences.getString("name", null)?.takeIf { preferences.contains("tokens") }

    fun signedIn(): Boolean = preferences.contains("tokens")

    fun read(): EpicAuth.Tokens? {
        val sealed = preferences.getString("tokens", null) ?: return null
        val text = runCatching {
            val bytes = Base64.decode(sealed, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV))
            String(cipher.doFinal(bytes, IV, bytes.size - IV), Charsets.UTF_8)
        }.getOrNull() ?: return null
        return EpicAuth.Tokens.fromJson(text)
    }

    fun save(tokens: EpicAuth.Tokens) {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == IV)
        val sealed = cipher.iv + cipher.doFinal(tokens.toJson().toByteArray(Charsets.UTF_8))
        preferences.edit().putString("name", tokens.displayName ?: "Epic").putString("tokens", Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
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
        const val ALIAS = "orion.epic"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV = 12
    }
}

/** What the installer and the library ask of Epic. [EpicSession] is the real one; tests give their own. */
interface EpicSource {
    /** The reply of a call made with the signed-in token. */
    fun api(url: String, limit: Int = 8 shl 20): String

    /** A file from a CDN (a manifest with its own token in the address, or a chunk): no sign-in; at most [limit] bytes. */
    fun file(url: String, limit: Int): ByteArray
}

/** Epic refused a call; [status] is the HTTP status. */
class EpicHttpException(val status: Int, val code: String = "") : IOException("Epic answered $status")

/** Epic's sign-in was refused for good (a refresh was turned down): the person has to sign in again. */
class EpicSignedOut : IOException("Sign in to Epic again.")

/**
 * Epic's web APIs with the signed-in token: a token about to lapse is refreshed first, and a call Epic refuses with 401 is tried once more
 * with a fresh one. Bodies are bounded. Nothing here is ever logged (addresses can carry tokens).
 */
class EpicSession(private val account: EpicAccount, private val clock: () -> Long = System::currentTimeMillis) : EpicSource {
    @Volatile private var tokens: EpicAuth.Tokens? = null
    private val lock = Any()

    fun signedIn(): Boolean = account.signedIn()

    fun name(): String? = account.name()

    fun accountId(): String? = synchronized(lock) { current()?.accountId }

    /** Exchanges the sign-in page's code for tokens and keeps them. */
    fun signIn(code: String): EpicAuth.Tokens {
        val reply = send("POST", EpicAuth.TOKEN_URL, EpicAuth.basicAuthorization, EpicAuth.tokenBody(code), 64 shl 10)
        val made = EpicAuth.tokens(String(reply), clock()) ?: throw IOException("Epic's reply was not what Orion expects")
        synchronized(lock) { tokens = made; account.save(made) }
        return made
    }

    /** Ends the session at Epic as well as it can, and deletes the tokens either way. */
    fun signOut() {
        val held = synchronized(lock) { current() }
        synchronized(lock) { tokens = null; account.clear() }
        if (held != null) runCatching { send("DELETE", EpicAuth.killUrl(held.access), "bearer ${held.access}", null, 16 shl 10) }
    }

    private fun current(): EpicAuth.Tokens? = tokens ?: account.read().also { tokens = it }

    /** A current access token, refreshed first when it is about to lapse. */
    fun accessToken(): String {
        synchronized(lock) {
            val held = current() ?: throw EpicSignedOut()
            return if (held.needsRefresh(clock())) refreshLocked(held).access else held.access
        }
    }

    private fun refreshLocked(held: EpicAuth.Tokens): EpicAuth.Tokens {
        val fresh = try {
            EpicAuth.tokens(String(send("POST", EpicAuth.TOKEN_URL, EpicAuth.basicAuthorization, EpicAuth.refreshBody(held.refresh), 64 shl 10)), clock(), held)
                ?: throw EpicSignedOut()
        } catch (e: EpicHttpException) {
            if (e.status == 400 || e.status == 401 || e.status == 403) {
                tokens = null
                account.clear()
                throw EpicSignedOut()
            }
            throw e
        }
        tokens = fresh
        account.save(fresh)
        return fresh
    }

    /** A call with the signed-in token; a refused token is refreshed once and the call tried again. */
    override fun api(url: String, limit: Int): String {
        val token = accessToken()
        return try {
            String(send("GET", url, "bearer $token", null, limit), Charsets.UTF_8)
        } catch (e: EpicHttpException) {
            if (e.status != 401) throw e
            val fresh = synchronized(lock) { refreshLocked(current() ?: throw EpicSignedOut()).access }
            String(send("GET", url, "bearer $fresh", null, limit), Charsets.UTF_8)
        }
    }

    /** A call that sends JSON, with the signed-in token; a refused token is refreshed once and the call tried again. */
    fun post(url: String, json: String, limit: Int = 8 shl 20, agent: String = EpicAuth.USER_AGENT): String {
        val token = accessToken()
        return try {
            String(send("POST", url, "bearer $token", json, limit, "application/json", agent), Charsets.UTF_8)
        } catch (e: EpicHttpException) {
            if (e.status != 401) throw e
            val fresh = synchronized(lock) { refreshLocked(current() ?: throw EpicSignedOut()).access }
            String(send("POST", url, "bearer $fresh", json, limit, "application/json", agent), Charsets.UTF_8)
        }
    }

    override fun file(url: String, limit: Int): ByteArray = send("GET", url, null, null, limit)

    /** A call without a sign-in (Epic's public pictures). */
    fun open(url: String, limit: Int = 8 shl 20): ByteArray = send("GET", url, null, null, limit)

    companion object {
        /** Reads [limit] bytes at most; a longer reply is an error. */
        fun send(method: String, url: String, authorization: String?, body: String?, limit: Int, contentType: String = "application/x-www-form-urlencoded", agent: String = EpicAuth.USER_AGENT): ByteArray {
            require(url.startsWith("https://")) { "https only" }
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", agent)
                if (authorization != null) setRequestProperty("Authorization", authorization)
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", contentType)
                }
            }
            try {
                if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val status = connection.responseCode
                if (status !in 200..299) {
                    val code = runCatching { connection.errorStream?.use { it.readBytes() }?.let { EpicAuth.jsonObject(String(it))?.optString("errorCode") } }.getOrNull() ?: ""
                    throw EpicHttpException(status, if (code.length <= 120 && code.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }) code else "")
                }
                val out = ByteArrayOutputStream()
                connection.inputStream.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (out.size() + n > limit) throw IOException("Epic's reply is larger than expected")
                        out.write(buffer, 0, n)
                    }
                }
                return out.toByteArray()
            } finally {
                connection.disconnect()
            }
        }
    }
}
