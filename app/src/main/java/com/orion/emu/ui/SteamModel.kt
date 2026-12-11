package com.orion.emu.ui

import com.orion.emu.library.Connection
import android.app.Application
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.orion.emu.library.GameLibrary
import com.orion.emu.steam.Guard
import com.orion.emu.steam.SignInNeeded
import com.orion.emu.steam.SteamApp
import com.orion.emu.steam.SteamLanguages
import com.orion.emu.steam.SteamData
import com.orion.emu.steam.SteamDownloads
import com.orion.emu.steam.SteamLibrary
import com.orion.emu.steam.SteamPlay
import com.orion.emu.steam.SteamSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where a sign-in stands. */
sealed interface SigningIn {
    data object Starting : SigningIn
    data class Code(val address: String) : SigningIn
    data class Asked(val guard: Guard) : SigningIn
    data class Failed(val why: String) : SigningIn
}

class SteamModel(application: Application) : AndroidViewModel(application) {

    private val session = SteamSession.get(application)
    private val library = SteamLibrary(application)

    // known from the first frame, so that the sign-in page never shows to someone who is signed in
    var account by mutableStateOf(session.account.name())
        private set
    /** The games being deleted from the phone right now. */
    var removing by mutableStateOf<Set<Int>>(emptySet())
        private set
    var games by mutableStateOf<List<SteamApp>?>(null)
        private set
    var installed by mutableStateOf<Map<Int, SteamData.Record>>(emptyMap())
        private set
    /** Files with no game left to reach them: see [SteamLibrary.leftovers]. */
    var leftovers by mutableStateOf<List<SteamData.Record>>(emptyList())
        private set
    /** What the reading of the library is at, or null when none runs. */
    var reading by mutableStateOf<String?>(null)
        private set
    var signingIn by mutableStateOf<SigningIn?>(null)
        private set
    var message by mutableStateOf<String?>(null)
    private var attempt: Job? = null

    val clientDownloadBytes: Long get() = library.files.downloadBytes
    fun clientReady() = library.files.ready()
    private var chosenBase by mutableStateOf(library.base)
    /** The folder new games go under; null for Orion's own storage. */
    var base: String?
        get() = chosenBase
        set(value) {
            chosenBase = value
            library.base = value
        }

    /** The folder outside Orion's storage that holds an installed game, or null. */
    fun folder(installDir: String) = library.folder(installDir)
    fun elsewhere(installDir: String): String? = library.elsewhere(installDir)?.path

    private var autoRefreshed = false

    init {
        reload(autoRefresh = true)
    }

    fun reload(autoRefresh: Boolean = false) {
        viewModelScope.launch {
            val (name, list, here) = withContext(Dispatchers.IO) { Triple(session.account.read()?.name, library.cached(), library.installed()) }
            account = name
            games = list
            installed = here
            readLeftovers()
            val canAuto = autoRefresh && !autoRefreshed && Connection.possible(getApplication()) && SteamDownloads.state.value.values.none { it.running }
            if (name != null && reading == null && (list.isEmpty() || canAuto)) {
                autoRefreshed = true
                refresh()
            }
        }
    }

    fun refresh() {
        if (reading != null) return
        if (!Connection.possible(getApplication())) {
            message = "No internet connection. Your Steam library is read when you are back."
            return
        }
        reading = "Asking Steam…"
        viewModelScope.launch {
            try {
                games = library.refresh { done, total -> reading = "Reading your library: $done of $total" }
                installed = withContext(Dispatchers.IO) { library.installed() }
                // games that Orion put on the phone before, and forgot when it was reinstalled, are taken up again
                val taken = withContext(Dispatchers.IO) { runCatching { com.orion.emu.steam.SteamAdopt(getApplication()).adoptAll() }.getOrDefault(emptyList()) }
                if (taken.isNotEmpty()) {
                    installed = withContext(Dispatchers.IO) { library.installed() }
                    message = "Found on this phone: " + taken.joinToString(", ")
                }
                com.orion.emu.library.StoreSync.notifyChanged()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "The library could not be read", e)
                message = e.message ?: "Steam's library could not be read"
                if (e is SignInNeeded) account = null
            } finally {
                reading = null
            }
        }
    }

    fun signInWithCode() = signIn { session.signInWithCode { signingIn = SigningIn.Code(it) } }

    fun signInWithPassword(name: String, password: String) = signIn { session.signInWithPassword(name, password) { signingIn = SigningIn.Asked(it) } }

    private fun signIn(how: suspend () -> String) {
        attempt?.cancel()
        if (!Connection.possible(getApplication())) {
            signingIn = SigningIn.Failed("No internet connection. Connect the phone and try again.")
            return
        }
        signingIn = SigningIn.Starting
        attempt = viewModelScope.launch {
            try {
                account = how()
                // not an empty list: nothing has been read yet
                games = null
                signingIn = null
                refresh()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Sign-in failed", e)
                signingIn = SigningIn.Failed(e.message ?: "The sign-in did not finish. Try again.")
            }
        }
    }

    fun answer(code: String) {
        val asked = (signingIn as? SigningIn.Asked)?.guard as? Guard.Code ?: return
        signingIn = SigningIn.Starting
        asked.answer.complete(code.trim())
    }

    fun giveUp() {
        attempt?.cancel()
        attempt = null
        signingIn = null
        viewModelScope.launch { session.disconnect() }
    }

    fun signOut() {
        SteamDownloads.cancelAll(getApplication())
        session.signOut()
        account = null
        games = emptyList()
        viewModelScope.launch(Dispatchers.IO) {
            library.forgetAccount()
            com.orion.emu.library.StoreSync.notifyChanged()
        }
    }

    fun install(game: SteamApp, verify: Boolean = false, branch: String? = null, dlc: Set<Int>? = null, language: String? = null) =
        SteamDownloads.start(getApplication(), game.id, game.name, verify, base, branch, dlc, language)

    /** The language a new download is in, and the one the player set for all of them (null follows the phone). */
    fun preferredLanguage(): String = SteamLanguages.preferred(getApplication())
    fun chosenLanguage(): String? = SteamLanguages.chosen(getApplication())
    fun chooseLanguage(key: String?) = SteamLanguages.choose(getApplication(), key)

    /** The name Steam gives a piece of DLC, as far as it was read with the library. */
    fun dlcName(id: Int): String = library.app(id)?.name?.takeIf { it.isNotBlank() } ?: "Extra content $id"

    fun pause(game: SteamApp) = SteamDownloads.pause(getApplication(), game.id)

    fun resume(game: SteamApp) = SteamDownloads.resume(getApplication(), game.id)

    /** With [delete], what was fetched of the unfinished game goes from the phone too. */
    fun cancel(game: SteamApp, delete: Boolean) = SteamDownloads.cancel(getApplication(), game.id, delete)

    fun uninstall(game: SteamApp, then: () -> Unit) = act {
        removing = removing + game.id
        try {
            withContext(Dispatchers.IO) { SteamDownloads.uninstall(getApplication(), game.id) }
            installed = withContext(Dispatchers.IO) { library.installed() }
            readLeftovers()
        } finally {
            removing = removing - game.id
        }
        then()
    }

    private suspend fun readLeftovers() {
        // while something is being fetched, what it borrows has no record yet to show for it
        leftovers = if (SteamDownloads.state.value.values.any { it.unfinished }) emptyList() else withContext(Dispatchers.IO) { library.leftovers() }
    }

    fun discardLeftover(appId: Int) = act {
        withContext(Dispatchers.IO) { library.discardLeftover(appId) }
        installed = withContext(Dispatchers.IO) { library.installed() }
        readLeftovers()
    }

    /** A card for an installed game that has none, as after it was removed from the library. */
    fun addCard(game: SteamApp, then: () -> Unit) = act {
        withContext(Dispatchers.IO) { SteamPlay(getApplication()).addToLibrary(GameLibrary(getApplication()), game) }
        then()
    }

    private fun act(work: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                work()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed", e)
                message = e.message ?: "That did not work"
            }
        }
    }

    private companion object {
        const val TAG = "SteamModel"
    }
}
