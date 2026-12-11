package com.orion.emu.steam

import `in`.dragonbra.javasteam.steam.handlers.steamunifiedmessages.SteamUnifiedMessages
import `in`.dragonbra.javasteam.rpc.service.Cloud
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_GetAppFileChangelist_Request
import `in`.dragonbra.javasteam.steam.handlers.steamcloud.SteamCloud
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.SteamUserStats
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesAuthSteamclient.EAuthSessionGuardType
import `in`.dragonbra.javasteam.steam.authentication.AuthPollResult
import `in`.dragonbra.javasteam.steam.authentication.AuthSession
import `in`.dragonbra.javasteam.steam.authentication.AuthSessionDetails
import `in`.dragonbra.javasteam.steam.authentication.AuthenticationException
import `in`.dragonbra.javasteam.steam.authentication.CredentialsAuthSession
import `in`.dragonbra.javasteam.steam.authentication.IChallengeUrlChanged
import `in`.dragonbra.javasteam.steam.handlers.steamapps.License
import `in`.dragonbra.javasteam.steam.handlers.steamapps.PICSRequest
import `in`.dragonbra.javasteam.util.log.LogListener
import `in`.dragonbra.javasteam.util.log.LogManager
import `in`.dragonbra.javasteam.steam.handlers.steamapps.SteamApps
import `in`.dragonbra.javasteam.steam.handlers.steamapps.callback.LicenseListCallback
import `in`.dragonbra.javasteam.steam.handlers.steamapps.callback.PICSProductInfoCallback
import `in`.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails
import `in`.dragonbra.javasteam.steam.handlers.steamuser.SteamUser
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOffCallback
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback
import `in`.dragonbra.javasteam.steam.steamclient.SteamClient
import `in`.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback
import `in`.dragonbra.javasteam.types.KeyValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import `in`.dragonbra.javasteam.steam.steamclient.configuration.SteamConfiguration
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CompletableFuture

/** The saved sign-in is missing or no longer accepted. */
class SignInNeeded(message: String) : IOException(message)

/** A code Steam Guard asks for while signing in with a password. */
sealed interface Guard {
    data class Code(val fromEmail: Boolean, val address: String?, val wrong: Boolean, val answer: CompletableFuture<String>) : Guard
    data object Phone : Guard
}

/**
 * Game files come in small pieces from some twenty content servers in turn. By default OkHttp keeps five idle
 * connections, so most pieces would open a new one and never get up to speed; and over HTTP/2 the pieces of one
 * server would share a single connection.
 */
private val web: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectionPool(ConnectionPool(48, 5, TimeUnit.MINUTES))
        .dispatcher(okhttp3.Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 8 })
        .protocols(listOf(Protocol.HTTP_1_1))
        .build()
}

/**
 * Orion's own connection to Steam, for signing in, the library and downloads. It is closed before a game starts: from
 * then on Valve's own client in the container is the one signed in.
 */
class SteamSession private constructor(context: Context) {

    val account = SteamAccount(context)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var link: Link? = null

    private class Link {
        val client = SteamClient(SteamConfiguration.create { it.withHttpClient(web) })
        val manager = CallbackManager(client)
        @Volatile var connected = CompletableDeferred<Unit>()
        var loggedOn = CompletableDeferred<EResult>()
        val licences = CompletableDeferred<List<License>>()
        @Volatile var online = false
        @Volatile var closed = false
        var pump: Thread? = null
    }

    private fun open(): Link {
        val made = Link()
        made.manager.subscribe(ConnectedCallback::class.java) { made.connected.complete(Unit) }
        made.manager.subscribe(DisconnectedCallback::class.java) {
            made.online = false
            made.closed = true
            val lost = IOException("The connection to Steam was lost")
            made.connected.completeExceptionally(lost)
            made.loggedOn.completeExceptionally(lost)
            made.licences.completeExceptionally(lost)
        }
        made.manager.subscribe(LoggedOnCallback::class.java) {
            made.online = it.result == EResult.OK
            made.loggedOn.complete(it.result)
        }
        made.manager.subscribe(LoggedOffCallback::class.java) {
            Log.i(TAG, "Logged off: ${it.result}")
            made.online = false
        }
        made.manager.subscribe(LicenseListCallback::class.java) { if (it.result == EResult.OK) made.licences.complete(it.licenseList) }
        made.pump = pump(made)
        made.client.connect()
        return made
    }

    private fun pump(link: Link): Thread = Thread({
        while (!link.closed && !Thread.currentThread().isInterrupted) {
            runCatching { link.manager.runWaitCallbacks(500L) }.onFailure {
                if (it is InterruptedException) break
                Log.e(TAG, "A Steam message could not be handled", it)
            }
        }
    }, "orion-steam-pump").apply {
        isDaemon = true
        start()
    }

    /**
     * A sign-in outlasts connections: reading a code in another app is enough to lose one. Steam knows the request
     * by its number, not by the connection, so the same client connects anew and goes on.
     */
    private suspend fun revive(link: Link) {
        if (!link.closed && link.client.isConnected) return
        link.closed = true
        link.pump?.let { t ->
            t.interrupt()
            if (t !== Thread.currentThread()) withContext(Dispatchers.IO) { t.join(600L) }
        }
        // what the old connection still had to say is heard before the new one begins
        runCatching { while (link.manager.runCallbacks()) Unit }
        link.connected = CompletableDeferred()
        link.closed = false
        link.pump = pump(link)
        link.client.connect()
        answered(CONNECT_MS) { link.connected.await() }
    }

    /** One request of a sign-in, sent again over a new connection when it does not get through. */
    private suspend fun <T : Any> steadily(link: Link, request: suspend () -> T): T {
        var failure: Exception? = null
        repeat(TRIES) {
            try {
                revive(link)
                return answered(ANSWER_MS) { request() }
            } catch (e: Exception) {
                // an answer from Steam, even a refusal, is not a lost connection
                if (e is AuthenticationException || e is CancellationException) throw e
                Log.w(TAG, "A sign-in request did not get through", e)
                failure = e
                link.client.disconnect()
                delay(RETRY_MS)
            }
        }
        throw IOException("Steam could not be reached. Check the network and try again.", failure)
    }

    private suspend fun connected(): Link {
        link?.takeIf { !it.closed && it.client.isConnected }?.let { return it }
        var failure: Exception? = null
        // one of Steam's many servers not answering is common; the next try goes to another
        repeat(TRIES) {
            drop()
            val made = open()
            link = made
            try {
                answered(CONNECT_MS) { made.connected.await() }
                return made
            } catch (e: IOException) {
                failure = e
            }
        }
        drop()
        throw IOException("Steam could not be reached. Check the network.", failure)
    }

    private fun drop() {
        val old = link ?: return
        link = null
        old.closed = true
        old.pump?.interrupt()
        runCatching { old.client.disconnect() }
    }

    private suspend fun logOn(link: Link, saved: SteamAccount.Saved) {
        link.loggedOn = CompletableDeferred()
        val user = checkNotNull(link.client.getHandler(SteamUser::class.java))
        user.logOn(LogOnDetails(username = saved.name, accessToken = saved.token, shouldRememberPassword = true, machineName = deviceName()))
        val result = answered(LOGON_MS) { link.loggedOn.await() }
        if (result == EResult.OK) return
        drop()
        if (result in REFUSED) {
            account.clear()
            throw SignInNeeded("Steam no longer accepts the saved sign-in. Sign in again.")
        }
        throw IOException("Steam did not sign in ($result)")
    }

    /**
     * Waits for an answer from Steam. A timeout here, or the library giving up on a request, reaches Kotlin as a
     * cancellation; unless the caller was really cancelled it is an ordinary failure.
     */
    private suspend fun <T : Any> answered(limit: Long, wait: suspend () -> T): T = try {
        withTimeoutOrNull(limit) { wait() } ?: throw IOException("Steam did not answer in time")
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        throw IOException("Steam did not answer", e)
    }

    private suspend fun <T> signedIn(work: suspend (Link) -> T): T = withContext(Dispatchers.IO) {
        val current = lock.withLock {
            val saved = account.read() ?: throw SignInNeeded("Sign in to Steam first.")
            if (saved.expired()) {
                account.clear()
                throw SignInNeeded("The sign-in has run out. Sign in again.")
            }
            link?.takeIf { !it.closed && it.online } ?: connected().also { logOn(it, saved) }
        }
        work(current)
    }

    // ---------------------------------------------------------------- signing in

    private fun details() = AuthSessionDetails().also {
        it.deviceFriendlyName = deviceName()
        it.persistentSession = true
    }

    private fun deviceName() = "Orion on ${Build.MODEL}".take(60)

    /** Waits until the code at [show] has been approved in the Steam app. Cancel the caller to give up. */
    suspend fun signInWithCode(show: (String) -> Unit): String = signingIn { current ->
        val session = steadily(current) { current.client.authentication.beginAuthSessionViaQR(details()).await() }
        session.challengeUrlChanged = IChallengeUrlChanged { changed -> changed?.let { show(it.challengeUrl) } }
        show(session.challengeUrl)
        approved(current, session)
    }

    /** The password goes to Steam, encrypted by the library, and is kept nowhere. */
    suspend fun signInWithPassword(name: String, password: String, ask: (Guard) -> Unit): String = signingIn { current ->
        val details = details().also {
            it.username = name
            it.password = password
        }
        val session = steadily(current) { current.client.authentication.beginAuthSessionViaCredentials(details).await() }
        guard(current, session, ask)
        approved(current, session)
    }

    private suspend fun signingIn(how: suspend (Link) -> AuthPollResult): String = withContext(Dispatchers.IO) {
        try {
            val current = lock.withLock { drop(); connected() }
            finish(how(current))
        } catch (e: AuthenticationException) {
            throw IOException(refusal(e.result), e)
        }
    }

    private fun refusal(result: EResult?) = when (result) {
        EResult.InvalidPassword -> "Steam did not accept the account name or password."
        EResult.RateLimitExceeded, EResult.AccountLoginDeniedThrottle -> "Too many sign-in tries. Wait a while, then try again."
        EResult.Expired, EResult.FileNotFound -> "The sign-in request ran out. Start again."
        else -> "Steam refused the sign-in${result?.let { " ($it)" }.orEmpty()}."
    }

    /** Steam Guard, by the first of the ways Steam offers in the library's order of preference. */
    private suspend fun guard(current: Link, session: CredentialsAuthSession, ask: (Guard) -> Unit) {
        val wanted = session.allowedConfirmations.firstOrNull() ?: throw IOException("Steam offered no way to confirm this sign-in.")
        val type = wanted.confirmationType
        val mail = when (type) {
            EAuthSessionGuardType.k_EAuthSessionGuardType_None -> return
            EAuthSessionGuardType.k_EAuthSessionGuardType_DeviceConfirmation -> return ask(Guard.Phone)
            EAuthSessionGuardType.k_EAuthSessionGuardType_EmailCode -> true
            EAuthSessionGuardType.k_EAuthSessionGuardType_DeviceCode -> false
            else -> throw IOException("Steam asks for a confirmation Orion does not have. Sign in with a code instead.")
        }
        var wrong = false
        while (true) {
            val answer = CompletableFuture<String>()
            ask(Guard.Code(mail, wanted.associatedMessage.takeIf { mail && it.isNotBlank() }, wrong, answer))
            val code = answer.await()
            try {
                steadily(current) { session.sendSteamGuardCode(code, type, scope).await() }
                return
            } catch (e: AuthenticationException) {
                if (e.result != if (mail) EResult.InvalidLoginAuthCode else EResult.TwoFactorCodeMismatch) throw e
                wrong = true
            }
        }
    }

    /** Asks now and then until Steam hands out the token. The library's own wait gives up when the connection does. */
    private suspend fun approved(current: Link, session: AuthSession): AuthPollResult {
        val pause = (session.pollingInterval * 1000).toLong().coerceIn(1000L, 10_000L)
        var heard = SystemClock.elapsedRealtime()
        while (true) {
            try {
                steadily(current) { listOfNotNull(session.pollAuthSessionStatus(scope).await()) }.firstOrNull()?.let { return it }
                heard = SystemClock.elapsedRealtime()
            } catch (e: IOException) {
                // a phone may keep an app in the background off the network: keep on until the user is back
                if (SystemClock.elapsedRealtime() - heard > SILENCE_MS) throw e
            }
            delay(pause)
        }
    }

    private suspend fun finish(result: AuthPollResult): String {
        val saved = SteamAccount.Saved(result.accountName, result.refreshToken)
        check(saved.steamId != 0L) { "Steam's answer held no account" }
        lock.withLock {
            account.save(saved.name, saved.token)
            drop()
            logOn(connected(), saved)
        }
        return saved.name
    }

    fun signOut() {
        // at once: whoever asks next must not still find the account while a connection is being let go
        account.clear()
        scope.launch {
            lock.withLock {
                drop()
                account.clear()
            }
        }
    }

    /** Closes the connection; the sign-in stays saved. */
    suspend fun disconnect() = lock.withLock { drop() }

    // ---------------------------------------------------------------- what the account owns

    /** For downloads: the signed-in client and the account's licences. */
    suspend fun <T> withClient(work: suspend (SteamClient, List<License>) -> T): T =
        signedIn { current -> work(current.client, answered(ANSWER_MS) { current.licences.await() }) }

    /** A game's statistics for the signed-in account: its schema, and for each statistic the unlock time of every bit. */
    class Stats(val schema: ByteArray, val blocks: Map<Int, List<Long>>)

    suspend fun userStats(appId: Int): Stats = signedIn { current ->
        val handler = checkNotNull(current.client.getHandler(SteamUserStats::class.java))
        val owner = current.client.steamID ?: throw IOException("Steam did not say who is signed in")
        val answer = answered(ANSWER_MS) { handler.getUserStats(appId, owner).also { it.timeout = ANSWER_MS }.toFuture().await() }
        // Steam answers Fail for a game that keeps no statistics at all
        if (answer.result == EResult.Fail) return@signedIn Stats(ByteArray(0), emptyMap())
        if (answer.result != EResult.OK) throw IOException("Steam did not give this game's achievements (${answer.result}).")
        Stats(answer.schema.toByteArray(), answer.achievementBlocks.associate { block -> block.achievementId to block.unlockTime.map { it.toLong() and 0xffffffffL } })
    }

    class CloudEntry(val name: String, val sha: String, val size: Long, val time: Long)
    class CloudListing(val files: List<CloudEntry>, val changeNumber: Long)

    /**
     * The files an app has in the signed-in account's cloud. Asked for directly: whether a file names a path prefix
     * at all matters, and JavaSteam's own listing does not say.
     */
    suspend fun cloudListing(appId: Int): CloudListing = signedIn { current ->
        val service = checkNotNull(current.client.getHandler(SteamUnifiedMessages::class.java)).createService<Cloud>()
        val request = CCloud_GetAppFileChangelist_Request.newBuilder().setAppid(appId).setSyncedChangeNumber(0).build()
        val answer = answered(ANSWER_MS) { service.getAppFileChangelist(request).also { it.timeout = ANSWER_MS }.toFuture().await() }
        if (answer.result != EResult.OK) throw IOException("Steam did not list the cloud (${answer.result}).")
        val body = answer.body
        val files = body.filesList.filter { it.persistState.number == 0 }.map { file ->
            val prefix = if (file.hasPathPrefixIndex()) body.pathPrefixesList.getOrElse(file.pathPrefixIndex) { "" } else ""
            CloudEntry(prefix + file.fileName, file.shaFile.toByteArray().joinToString("") { "%02x".format(it) }, file.rawFileSize.toLong() and 0xffffffffL, file.timeStamp)
        }
        CloudListing(files, body.currentChangeNumber)
    }

    /** Steam's cloud, for the signed-in account; the second value is the server cell uploads name. */
    suspend fun <T> cloud(work: suspend (SteamCloud, Int) -> T): T =
        signedIn { current -> work(checkNotNull(current.client.getHandler(SteamCloud::class.java)), current.client.cellID ?: 0) }

    /** The product information of apps, as Steam sends it: app id to the text of its `appinfo` section. */
    suspend fun appInfo(ids: Collection<Int>): Map<Int, ByteArray> = signedIn { current -> appInfo(current, ids) }

    private suspend fun appInfo(current: Link, ids: Collection<Int>): Map<Int, ByteArray> {
        val apps = checkNotNull(current.client.getHandler(SteamApps::class.java))
        val found = LinkedHashMap<Int, ByteArray>()
        for (part in ids.distinct().chunked(BATCH)) {
            val tokens = answered(ANSWER_MS) { apps.picsGetAccessTokens(part, emptyList()).also { it.timeout = ANSWER_MS }.toFuture().await() }.appTokens
            val answers = answered(ANSWER_MS) {
                apps.picsGetProductInfo(part.map { PICSRequest(it, tokens[it] ?: 0L) }, emptyList()).also { it.timeout = ANSWER_MS }.toFuture().await()
            }
            for (answer: PICSProductInfoCallback in answers.results) {
                for ((id, info) in answer.apps) if (info.keyValues.children.isNotEmpty()) found[id] = text(info.keyValues)
            }
        }
        return found
    }

    private fun text(values: KeyValue): ByteArray = ByteArrayOutputStream().also { values.saveToStream(it, false) }.toByteArray()

    /** What the licences give: the product information of the apps, and every app and depot number they list. */
    class Owned(val apps: Map<Int, ByteArray>, val numbers: Set<Int>)

    /** The product information of everything the account's licences give. */
    suspend fun ownedApps(progress: (Int, Int) -> Unit = { _, _ -> }): Owned = signedIn { current ->
        val apps = checkNotNull(current.client.getHandler(SteamApps::class.java))
        val licences = answered(ANSWER_MS) { current.licences.await() }
        val ids = LinkedHashSet<Int>()
        val depots = HashSet<Int>()
        for (part in licences.distinctBy { it.packageID }.chunked(BATCH)) {
            val answers = answered(ANSWER_MS) {
                apps.picsGetProductInfo(emptyList(), part.map { PICSRequest(it.packageID, it.accessToken) }).also { it.timeout = ANSWER_MS }.toFuture().await()
            }
            for (answer in answers.results) {
                for (info in answer.packages.values) {
                    fun listed(name: String) = info.keyValues.children.firstOrNull { it.name.equals(name, true) }
                        ?.children?.mapNotNull { it.value?.toIntOrNull() }.orEmpty()
                    ids.addAll(listed("appids"))
                    depots.addAll(listed("depotids"))
                }
            }
        }
        val all = LinkedHashMap<Int, ByteArray>()
        var done = 0
        for (part in ids.filter { it !in SteamData.NOT_GAMES }.chunked(BATCH)) {
            all.putAll(appInfo(current, part))
            done += part.size
            progress(done, ids.size)
        }
        Owned(all, ids + depots)
    }

    companion object {
        private const val TAG = "SteamSession"

        init {
            // JavaSteam keeps its own log; in a debug build it goes to logcat, where a failed connection can be read
            if (com.orion.emu.BuildConfig.DEBUG) LogManager.addListener(object : LogListener {
                override fun onLog(clazz: Class<*>, message: String?, throwable: Throwable?) { Log.d("JavaSteam", "${clazz.simpleName}: $message", throwable) }
                override fun onError(clazz: Class<*>, message: String?, throwable: Throwable?) { Log.e("JavaSteam", "${clazz.simpleName}: $message", throwable) }
            })
        }
        private const val CONNECT_MS = 15_000L
        private const val TRIES = 3
        private const val RETRY_MS = 1_000L
        private const val SILENCE_MS = 5 * 60_000L
        private const val LOGON_MS = 30_000L
        private const val ANSWER_MS = 45_000L
        private const val BATCH = 100
        private val REFUSED = setOf(
            EResult.InvalidPassword, EResult.AccessDenied, EResult.Expired, EResult.InvalidSignature, EResult.Revoked,
        )

        @Volatile private var instance: SteamSession? = null

        fun get(context: Context): SteamSession =
            instance ?: synchronized(this) { instance ?: SteamSession(context.applicationContext).also { instance = it } }
    }
}
