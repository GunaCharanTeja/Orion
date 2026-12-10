package com.orion.emu.steam

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The signed-in account. Only Steam's refresh token is kept, under a key that cannot leave the phone; never a password. */
class SteamAccount(context: Context) {

    data class Saved(val name: String, val token: String) {
        val steamId: Long get() = SteamData.tokenSubject(token) ?: 0
        fun expired(now: Long = System.currentTimeMillis() / 1000): Boolean = SteamData.tokenExpiry(token)?.let { it <= now } ?: false
    }

    private val preferences = context.applicationContext.getSharedPreferences("steam_account", Context.MODE_PRIVATE)

    /** The name of whoever is signed in, without opening the token: quick enough to ask while a screen is being drawn. */
    fun name(): String? = preferences.getString("name", null)?.takeIf { preferences.contains("token") }

    fun read(): Saved? {
        val name = preferences.getString("name", null) ?: return null
        val sealed = preferences.getString("token", null) ?: return null
        val token = runCatching {
            val bytes = Base64.decode(sealed, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV))
            String(cipher.doFinal(bytes, IV, bytes.size - IV), Charsets.UTF_8)
        }.getOrNull() ?: return null
        return Saved(name, token)
    }

    fun save(name: String, token: String) {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == IV)
        val sealed = cipher.iv + cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        preferences.edit().putString("name", name).putString("token", Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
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
        const val ALIAS = "orion.steam"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV = 12
    }
}
