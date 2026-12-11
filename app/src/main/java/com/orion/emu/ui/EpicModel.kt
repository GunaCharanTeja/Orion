package com.orion.emu.ui

import android.app.Application
import android.util.Log
import android.webkit.CookieManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.orion.emu.epic.EpicAccount
import com.orion.emu.epic.EpicItem
import com.orion.emu.epic.EpicInstall
import com.orion.emu.epic.EpicLibrary
import com.orion.emu.epic.EpicLook
import com.orion.emu.epic.EpicLooks
import com.orion.emu.epic.EpicSession
import com.orion.emu.epic.EpicSignedOut
import com.orion.emu.library.Connection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Epic Games: who is signed in, the owned games, and where a sign-in stands. */
class EpicModel(application: Application) : AndroidViewModel(application) {
    private val session = EpicSession(EpicAccount(application))
    private val library = EpicLibrary(application, session)
    private val looks = EpicLooks(application, session)

    // known from the first frame, so that the sign-in page never shows to someone who is signed in
    var account by mutableStateOf(session.name())
        private set
    var games by mutableStateOf<List<EpicItem>?>(null)
        private set
    /** What the reading of the library is at, or null when none runs. */
    var reading by mutableStateOf<String?>(null)
        private set
    /** True while Epic's sign-in page is open. */
    var signingIn by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)

    /** What Epic said about each game last time it was asked (sizes, newest build). */
    var seen by mutableStateOf<Map<String, EpicLook>>(emptyMap())
        private set
    /** The newest build of each installed game, once Epic has been asked. */
    var newest by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    /** The games Epic is being asked about now. */
    var looking by mutableStateOf<Set<String>>(emptySet())
        private set
    /** The games whose last question failed (offline or no Windows build): the sheet says so instead of waiting. */
    var unanswered by mutableStateOf<Set<String>>(emptySet())
        private set

    private var autoRefreshed = false

    init {
        reload(autoRefresh = true)
        viewModelScope.launch { seen = withContext(Dispatchers.IO) { looks.all() } }
    }

    /** Asks Epic for the game's newest build and its sizes, once at a time per game. */
    fun look(game: EpicItem) {
        if (game.id in looking || !Connection.possible(getApplication())) return
        looking = looking + game.id
        unanswered = unanswered - game.id
        viewModelScope.launch {
            try {
                val got = withContext(Dispatchers.IO) { looks.fetch(game) }
                seen = seen + (game.id to got)
                newest = newest + (game.id to got.build)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Epic's details of a game could not be read: ${e.javaClass.simpleName}")
                unanswered = unanswered + game.id
            } finally {
                looking = looking - game.id
            }
        }
    }

    /** The newest build of every installed game (one small call each), so that a game that is behind can say so. */
    fun checkUpdates(installed: Map<String, EpicInstall>) {
        val list = games.orEmpty().filter { installed[it.id]?.finished == true && it.id !in newest }
        if (list.isEmpty() || !Connection.possible(getApplication())) return
        viewModelScope.launch {
            for (game in list) {
                val build = withContext(Dispatchers.IO) { runCatching { looks.latestBuild(game) }.getOrNull() } ?: continue
                newest = newest + (game.id to build)
            }
        }
    }

    /** The DLC the account owns for [game]. */
    suspend fun dlcOf(game: EpicItem): List<EpicItem> = withContext(Dispatchers.IO) { library.dlcOf(game) }

    fun reload(autoRefresh: Boolean = false) {
        viewModelScope.launch {
            val list = withContext(Dispatchers.IO) { library.cached() }
            games = list
            val canAuto = autoRefresh && !autoRefreshed && Connection.possible(getApplication())
            if (account != null && reading == null && (list.isEmpty() || canAuto)) {
                autoRefreshed = true
                refresh()
            }
        }
    }

    fun refresh() {
        if (reading != null || account == null) return
        if (!Connection.possible(getApplication())) {
            message = "No internet connection. Your Epic library is read when you are back."
            return
        }
        reading = "Asking Epic…"
        viewModelScope.launch {
            try {
                games = withContext(Dispatchers.IO) { library.refresh { reading = it } }
                com.orion.emu.library.StoreSync.notifyChanged()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "The library could not be read", e)
                if (e is EpicSignedOut) account = null
                message = e.message ?: "Epic's library could not be read"
            } finally {
                reading = null
            }
        }
    }

    /** Epic's page ended on its redirect with this code: the sign-in is finished here. */
    fun signedInWithCode(code: String) {
        signingIn = false
        reading = "Signing in…"
        viewModelScope.launch {
            try {
                val tokens = withContext(Dispatchers.IO) { session.signIn(code) }
                account = tokens.displayName ?: "Epic"
                reading = null
                refresh()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "The sign-in failed", e)
                message = "Epic did not accept the sign-in. Try again."
                reading = null
            }
        }
    }

    fun signOut() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                session.signOut()
                library.forget()
                looks.clear()
            }
            com.orion.emu.library.StoreSync.notifyChanged()
        }
        // the page keeps its own sign-in in cookies: forgotten too, so that another account can be used next time
        CookieManager.getInstance().removeAllCookies(null)
        account = null
        games = emptyList()
        seen = emptyMap()
        newest = emptyMap()
    }

    private companion object {
        const val TAG = "EpicModel"
    }
}
