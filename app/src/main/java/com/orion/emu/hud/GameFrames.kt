package com.orion.emu.hud

/**
 * Picks the window whose frames are the game's. Mesa's presentation marks the windows it draws with a _MESA_DRV
 * property; a launcher and the game it starts both have one, so the count follows whichever of them is drawing.
 * Called from the X server's threads.
 */
class GameFrames(private val stats: FrameStats) {

    private val drawn = HashSet<Int>()
    private var current = NONE
    private var last = 0L

    @Synchronized
    fun property(window: Int, name: String) {
        if (name.contains("_MESA_DRV")) drawn.add(window)
    }

    @Synchronized
    fun destroyed(window: Int) {
        drawn.remove(window)
        if (current == window) {
            current = NONE
            stats.clear()
        }
    }

    @JvmOverloads
    @Synchronized
    fun updated(window: Int, now: Long = System.nanoTime()) {
        if (window !in drawn) return
        if (window != current) {
            // another window takes over once the current one has been still for a second
            if (current != NONE && now - last < 1_000_000_000L) return
            current = window
            stats.clear()
        }
        last = now
        stats.frame(now)
    }

    private companion object {
        const val NONE = -1
    }
}
