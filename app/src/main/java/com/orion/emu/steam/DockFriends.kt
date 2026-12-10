// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026 Vugar
// Madeira Converter Exception: see steamdock/LICENSE-EXCEPTION.md
// Taken from Madeira's DockFriends.swift (willfaust/Madeira pull request #572 by Vugar) as modified by BCD (thebcd69),
// and rewritten in Kotlin for Orion on 2026-12-05. The formats are those of steamdock/src/friends_format.h.
package com.orion.emu.steam

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One friend as the running dock lists them. SteamIDs and names stay on the phone and go into no log. */
data class Friend(val steamId: Long, val name: String, val flags: Int, val state: Int, val appId: Int) {
    val playing get() = flags and 1 != 0
    val inThisGame get() = flags and 2 != 0
    /** In this game with a lobby or an address to join. */
    val joinable get() = flags and 4 != 0
    val invitedYou get() = flags and 8 != 0
    /** Like desktop Steam: only for a friend shown online, while this player has something to be joined in. */
    val invitable get() = state > 0 && flags and 16 != 0
}

enum class FriendAction(val code: Int) { INVITE(1), JOIN(2), STATUS(3) }

/**
 * The files through which a running dock and Orion speak about friends: the dock writes the list to the container's
 * drive and takes one command at a time from it. [drive] is the container's drive_c.
 */
class DockFriends(private val drive: File) {

    private var sequence = (System.currentTimeMillis() / 1000).toInt() and 0x7fffffff

    private fun feed() = File(drive, FEED)

    /** The list in display order; null while the dock offers none (friends off, or not signed in yet). */
    fun read(now: Long = System.currentTimeMillis()): List<Friend>? {
        val file = feed()
        // an old list is one a session left behind that did not end cleanly
        if (!file.isFile || now - file.lastModified() > OLDEST_MS || file.length() > CAP) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        return parse(bytes)?.let(::ordered)
    }

    /** Hands the dock a command; the answer is asked for with the number returned. [id] is a friend, or the status. */
    fun send(action: FriendAction, id: Long): Int {
        sequence = (sequence + 1) and 0x7fffffff
        if (sequence == 0) sequence = 1
        val part = File(drive, "$COMMAND.orion")
        part.writeBytes(command(action, id, sequence))
        check(part.renameTo(File(drive, COMMAND))) { "The request could not be handed over" }
        return sequence
    }

    /** What the dock answered to the command with [number], or null while it has not. */
    fun answer(number: Int): Int? {
        val report = File(drive, REPORT)
        if (!report.isFile || report.length() > 1 shl 20) return null
        return answerIn(runCatching { report.readText() }.getOrDefault(""), number)
    }

    /** Removes the list and any command not taken, so that no later session sees them. */
    fun clear() {
        for (name in listOf(FEED, "madeira-friends.tmp", COMMAND, "madeira-friends-cmd.taken", "$COMMAND.orion")) File(drive, name).delete()
    }

    companion object {
        private const val FEED = "madeira-friends.bin"
        private const val COMMAND = "madeira-friends-cmd.bin"
        private const val REPORT = "madeira-dock.txt"
        private const val MOST = 250
        private const val NAME_CAP = 64
        private const val CAP = 12L + MOST * (18 + NAME_CAP)
        /** The dock writes the list every three seconds. */
        private const val OLDEST_MS = 15_000L

        fun parse(bytes: ByteArray): List<Friend>? {
            if (bytes.size < 12 || bytes.size > CAP || String(bytes, 0, 8, Charsets.US_ASCII) != "MFRND001") return null
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val count = data.getInt(8)
            if (count < 0 || count > MOST) return null
            data.position(12)
            val friends = ArrayList<Friend>(count)
            repeat(count) {
                if (data.remaining() < 18) return null
                val id = data.long
                val state = data.int
                val app = data.int
                val flags = data.get().toInt() and 0xff
                val length = data.get().toInt() and 0xff
                if (length >= NAME_CAP || length > data.remaining()) return null
                val name = ByteArray(length).also(data::get)
                friends.add(Friend(id, String(name, Charsets.UTF_8), flags, state, app))
            }
            return friends.takeIf { !data.hasRemaining() }
        }

        /** Invites first, then who can be joined, this game, other games, online, offline; by name within each. */
        fun ordered(friends: List<Friend>): List<Friend> = friends.sortedWith(compareBy<Friend> {
            when {
                it.invitedYou -> 0
                it.joinable -> 1
                it.inThisGame -> 2
                it.playing -> 3
                it.state > 0 -> 4
                else -> 5
            }
        }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })

        fun command(action: FriendAction, id: Long, number: Int): ByteArray = ByteBuffer.allocate(21).order(ByteOrder.LITTLE_ENDIAN)
            .put("MFCMD001".toByteArray(Charsets.US_ASCII)).put(action.code.toByte()).putLong(id).putInt(number).array()

        fun answerIn(report: String, number: Int): Int? {
            var ours = false
            // only whole lines: the dock may be in the middle of writing the last one
            for (line in report.substringBeforeLast('\n', "").lineSequence()) {
                val field = line.trim().substringAfterLast(' ')
                val value = field.substringAfter('=', "").toIntOrNull() ?: continue
                when (field.substringBefore('=')) {
                    "friends-cmd-seq" -> ours = value == number
                    "friends-cmd-result" -> if (ours) return value
                }
            }
            return null
        }

        fun words(action: FriendAction, result: Int?): String = when (result) {
            1 -> when (action) {
                FriendAction.INVITE -> "Invite sent"
                FriendAction.STATUS -> "Status changed"
                FriendAction.JOIN -> "Sent to the game"
            }
            2 -> if (action == FriendAction.INVITE) "Nothing to invite to yet: join or create a lobby" else "Not in a lobby that can be joined"
            3 -> "Not on your friends list"
            4 -> "Steam refused"
            null -> "No answer from Steam"
            else -> "Friends are not available"
        }
    }
}
