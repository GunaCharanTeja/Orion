package com.orion.emu.ui

import android.app.Application
import android.util.Log
import android.webkit.CookieManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.orion.emu.gog.GogAccount
import com.orion.emu.gog.GogDownloads
import com.orion.emu.gog.GogInstall
import com.orion.emu.gog.GogLibrary
import com.orion.emu.gog.GogLook
import com.orion.emu.gog.GogLooks
import com.orion.emu.gog.GogProduct
import com.orion.emu.gog.GogSession
import com.orion.emu.gog.GogSignedOut
import com.orion.emu.library.Connection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** GOG: who is signed in, the owned games, and where a sign-in stands. */
class GogModel(application: Application) : AndroidViewModel(application) {
    private val session = GogSession(GogAccount(application))
    private val library = GogLibrary(application, session)
    private val looks = GogLooks(application, session)

    // known from the first frame, so that the sign-in page never shows to someone who is signed in
    var account by mutableStateOf(session.name())
        private set
    var games by mutableStateOf<List<GogProduct>?>(null)
        private set
    /** What the reading of the library is at, or null when none runs. */
    var reading by mutableStateOf<String?>(null)
        private set
    /** True while GOG's sign-in page is open. */
    var signingIn by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
    private var art: Job? = null

    /** What GOG said about each game last time it was asked (sizes, newest build, extra content). */
    var seen by mutableStateOf<Map<String, GogLook>>(emptyMap())
        private set
    /** The id of the newest build of each installed game, once GOG has been asked. */
    var newest by mutableStateOf<Map<String, String>>(emptyMap())
        private set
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

    /** Asks GOG for the game's newest build, its sizes and its extra content, once at a time per game. */
    fun look(game: GogProduct) {
        if (game.id in looking || !Connection.possible(getApplication())) return
        looking = looking + game.id
        unanswered = unanswered - game.id
        viewModelScope.launch {
            try {
                val got = withContext(Dispatchers.IO) { looks.fetch(game.id, GogDownloads.preferredLanguages()) }
                seen = seen + (game.id to got)
                newest = newest + (game.id to got.buildId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "GOG's details of a game could not be read: ${e.javaClass.simpleName}")
                unanswered = unanswered + game.id
            } finally {
                looking = looking - game.id
            }
        }
    }

    /** The newest build of every installed game (one small call each), so that a game that is behind can say so. */
    fun checkUpdates(installed: Map<String, GogInstall>) {
        val list = games.orEmpty().filter { installed[it.id]?.finished == true && it.id !in newest }
        if (list.isEmpty() || !Connection.possible(getApplication())) return
        viewModelScope.launch {
            for (game in list) {
                val build = withContext(Dispatchers.IO) { runCatching { looks.latestBuild(game.id) }.getOrNull() } ?: continue
                newest = newest + (game.id to build)
            }
        }
    }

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
            message = "No internet connection. Your GOG library is read when you are back."
            return
        }
        reading = "Asking GOG…"
        viewModelScope.launch {
            try {
                val list = withContext(Dispatchers.IO) { library.refresh { done, total -> reading = "Reading your library: $done of $total" } }
                games = list
                com.orion.emu.library.StoreSync.notifyChanged()
                lookForArt(list)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "The library could not be read", e)
                if (e is GogSignedOut) account = null
                message = e.message ?: "GOG's library could not be read"
            } finally {
                reading = null
            }
        }
    }

    private fun lookForArt(list: List<GogProduct>) {
        art?.cancel()
        art = viewModelScope.launch(Dispatchers.IO) {
            library.fillArt(list) { games = it }
        }
    }

    /** GOG's page ended on its redirect with this code: the sign-in is finished here. */
    fun signedInWithCode(code: String) {
        signingIn = false
        reading = "Signing in…"
        viewModelScope.launch {
            try {
                val tokens = withContext(Dispatchers.IO) { session.signIn(code) }
                account = tokens.userName ?: "GOG"
                reading = null
                refresh()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "The sign-in failed", e)
                message = "GOG did not accept the sign-in. Try again."
                reading = null
            }
        }
    }

    fun signOut() {
        art?.cancel()
        session.signOut()
        library.forget()
        looks.clear()
        com.orion.emu.library.StoreSync.notifyChanged()
        seen = emptyMap()
        newest = emptyMap()
        // the page keeps its own sign-in in cookies: forgotten too, so that another account can be used next time
        CookieManager.getInstance().removeAllCookies(null)
        account = null
        games = emptyList()
    }

    private companion object {
        const val TAG = "GogModel"
    }
}
