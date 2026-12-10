package com.orion.emu.library

/**
 * What a game's trailer can be besides a store's stream: a YouTube video, kept as "youtube:<id>" and shown in YouTube's
 * own player, or a video file the user picked, kept as its content address.
 */
object VideoLink {

    private const val YOUTUBE = "youtube:"

    private val LINK = Regex(
        """^\s*(?:https?://)?(?:www\.|m\.|music\.)?(?:youtu\.be/|youtube(?:-nocookie)?\.com/(?:watch\?(?:[^\s#]*&)?v=|shorts/|embed/|live/|v/))""" +
            """([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])""",
    )

    /** The stored form of a pasted YouTube link, or null when the text is not one. */
    fun fromLink(text: String): String? = LINK.find(text)?.let { YOUTUBE + it.groupValues[1] }

    fun youTubeId(trailer: String?): String? =
        trailer?.takeIf { it.startsWith(YOUTUBE) }?.removePrefix(YOUTUBE)?.takeIf { id -> id.length == 11 && id.all { it.isLetterOrDigit() || it == '-' || it == '_' } }

    /** A file on the phone costs no data to play. */
    fun onPhone(trailer: String?): Boolean = trailer != null && (trailer.startsWith("content:") || trailer.startsWith("file:"))
}
