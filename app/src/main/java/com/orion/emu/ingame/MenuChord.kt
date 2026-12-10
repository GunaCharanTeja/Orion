package com.orion.emu.ingame

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent

/**
 * Select and Start of one controller, held together for a moment, ask for the menu: not every controller has a button
 * of its own for that, and Android or the phone's maker keeps some of those to itself. No key is kept from anyone, so
 * a quick press of the two stays the game's.
 */
class MenuChord(private val asked: Runnable) {

    private val main = Handler(Looper.getMainLooper())
    private val select = HashSet<Int>()
    private val start = HashSet<Int>()
    /** The controller whose two buttons are being waited out. */
    private var waiting: Int? = null
    private val held = Runnable {
        waiting = null
        asked.run()
    }

    /** Looks at a key on its way past. */
    fun watch(event: KeyEvent) {
        val side = when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_SELECT -> select
            KeyEvent.KEYCODE_BUTTON_START -> start
            else -> return
        }
        val pad = event.deviceId
        if (event.action == KeyEvent.ACTION_UP) {
            side.remove(pad)
            if (waiting == pad) stopWaiting()
        } else if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            side.add(pad)
            if (waiting == null && pad in select && pad in start) {
                waiting = pad
                main.postDelayed(held, HOLD_MS)
            }
        }
    }

    /** For when the releases will not be seen, as when the game leaves the front. */
    fun forget() {
        stopWaiting()
        select.clear()
        start.clear()
    }

    private fun stopWaiting() {
        main.removeCallbacks(held)
        waiting = null
    }

    private companion object {
        const val HOLD_MS = 800L
    }
}
