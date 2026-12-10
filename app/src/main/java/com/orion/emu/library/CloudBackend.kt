package com.orion.emu.library

import java.io.File

/** One side of a save file: what it holds, how long it is and when it was written (seconds since 1970). */
data class SaveSide(val sha: String, val size: Long, val time: Long)

enum class SaveState {
    SAME, ONLY_CLOUD, ONLY_PHONE, NEWER_CLOUD, NEWER_PHONE,
    /** Changed on both sides since they last agreed, or never known to have agreed: only the player can say. */
    BOTH,
    /** Both sides had it, then it was removed on one: neither side brings it back by itself. */
    GONE_FROM_PHONE, GONE_FROM_CLOUD,
    /** In the store's cloud for a place Orion does not know on this phone. */
    NO_PLACE,
}

data class SaveFile(val name: String, val local: File?, val phone: SaveSide?, val cloud: SaveSide?, val state: SaveState) {
    val fromCloud get() = state == SaveState.ONLY_CLOUD || state == SaveState.NEWER_CLOUD
    val toCloud get() = state == SaveState.ONLY_PHONE || state == SaveState.NEWER_PHONE
}

/** What looking found. [changeNumber] and [cloudApp] are for the store that needs them (Steam). */
class CloudReport(val files: List<SaveFile>, val changeNumber: Long = 0, val cloudApp: Int = 0)

/**
 * A game's saves in a store's cloud and on the phone. Looking changes nothing. Fetching keeps a copy of every file it replaces; sending
 * keeps a copy of what the cloud had. Nothing is ever deleted on either side.
 */
interface CloudBackend {
    /** The store's name as the screens say it: "Steam", "GOG". */
    val store: String

    /** Whether Orion fetches before this game starts and sends after it ends; off until the player turns it on. */
    var automatic: Boolean

    /** Compares the two sides. */
    suspend fun look(): CloudReport

    /** Puts the cloud's copy of [wanted] onto the phone. */
    suspend fun fetch(report: CloudReport, wanted: List<SaveFile>, progress: (Int) -> Unit = {}): Int

    /** Puts the phone's copy of [wanted] into the cloud. */
    suspend fun send(report: CloudReport, wanted: List<SaveFile>, progress: (Int) -> Unit = {}): Int
}
