package com.orion.emu.steam

import android.os.Handler
import android.os.Looper
import com.orion.emu.container.Container

/** Reads the dock's report while a Steam game starts and runs: says once what went wrong, or that the game is over. */
class SteamLaunchWatch(
    private val container: Container,
    private val status: (String) -> Unit,
    private val failed: (String) -> Unit,
    private val over: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var said = ""

    private val look = object : Runnable {
        override fun run() {
            val report = SteamPlay.report(container)
            val failure = report.failure()
            if (failure != null) {
                failed(failure)
                return
            }
            // the dock leaves quietly after the game; without this the session would stay on a black screen
            if (report.gameOver) over()
            if (report.result != null) return
            val now = when {
                report.gameRunning -> ""
                report.fields["launch-request-submitted"] == 1L -> "Steam is starting the game"
                report.fields.containsKey("session-native-token-submitted") -> "Signing in to Steam"
                report.fields.containsKey("probe-start-bits") -> "Loading Valve's client"
                else -> ""
            }
            if (now.isNotEmpty() && now != said) {
                said = now
                status(now)
            }
            handler.postDelayed(this, EVERY_MS)
        }
    }

    fun start() {
        handler.postDelayed(look, EVERY_MS)
    }

    fun stop() {
        handler.removeCallbacks(look)
    }

    private companion object {
        const val EVERY_MS = 1500L
    }
}
