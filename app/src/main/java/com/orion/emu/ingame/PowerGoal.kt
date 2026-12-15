package com.orion.emu.ingame

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.orion.emu.hud.DeviceReadings

/**
 * What the battery gives while a game runs, the power preset (Battery, Balanced, Max: a frame rate limit and the range the goal may move it in) and the
 * time to play for. With a goal ("play for 2 h"), every 20 seconds the draw of the last 20 is compared with the budget the energy left gives for the time
 * left, and the limit moves one step down or up inside the preset's range ([PowerPlan.step]); the steps are this session's only: the player's own limit is
 * what the game is left with when the goal ends or is set off. Used from the main thread.
 */
class PowerGoal(context: Context, private val host: Host) {

    interface Host {
        /** The limit the goal wants for now, in frames a second (0 none); -1 goes back to the player's own limit. Live only: nothing is remembered. */
        fun hold(framesPerSecond: Int)
        /** The player's own limit (0 none), and setting it as theirs: remembered with the game, and it does not stop the goal. */
        var limit: Int
        /** The preset picked for this game, -1 none; remembered with the game. */
        var preset: Int
    }

    data class State(
        val watts: Float?,
        val sessionWatts: Float?,
        val charging: Boolean,
        val minutesLeft: Int?,
        val percent: Int?,
        /** The preset picked for this game, -1 none. */
        val preset: Int,
        val goalMinutes: Int,
        val goalLeftMinutes: Int,
        /** The limit the goal holds now (0 none yet). */
        val cap: Int,
        val note: String,
    )

    private val app = context.applicationContext
    private val battery = app.getSystemService(BatteryManager::class.java)
    private val ui = Handler(Looper.getMainLooper())

    private val recent = FloatArray(RECENT)
    private var recentCount = 0
    private var sessionSum = 0.0
    private var sessionCount = 0
    private var watchers = 0
    private var goal = 0
    private var goalFrom = 0L
    private var cap = 0
    private var ticks = 0
    private var note = ""

    private var watts = Float.NaN
    private var charging = false
    private var whLeft = Double.NaN
    private var percent: Int? = null

    private val tick = object : Runnable {
        override fun run() {
            sample()
            if (goal > 0 && ++ticks >= STEP_TICKS) {
                ticks = 0
                step()
            }
            if (watchers > 0 || goal > 0) ui.postDelayed(this, SAMPLE_MS)
        }
    }

    /** A page that shows the numbers is open (true) or closed (false); the readings are taken only while someone wants them. */
    fun watch(on: Boolean) {
        watchers = (watchers + if (on) 1 else -1).coerceAtLeast(0)
        restart()
    }

    /** The time to play for in minutes, 0 for none. Set off, the player's own limit comes back. */
    fun setGoal(minutes: Int) {
        val had = goal > 0
        goal = minutes
        goalFrom = SystemClock.elapsedRealtime()
        cap = host.limit
        ticks = 0
        recentCount = 0
        note = ""
        if (had) host.hold(-1)
        restart()
    }

    /** A preset picked: its limit is the player's own from now on, and a goal goes on inside its range. */
    fun pick(preset: Int) {
        host.preset = preset
        host.limit = PowerPlan.start(preset)
        if (goal > 0) {
            host.hold(-1)
            cap = host.limit
            ticks = 0
            recentCount = 0
            note = ""
        }
    }

    /** The player chose a limit of their own: it stands, and the goal stops steering. */
    fun playerChoseLimit() {
        if (goal <= 0) return
        goal = 0
        cap = 0
        note = ""
        restart()
    }

    fun stop() {
        goal = 0
        watchers = 0
        ui.removeCallbacks(tick)
    }

    fun state(): State {
        val left = leftMs()
        val average = if (recentCount > 0) recent.take(recentCount).average().toFloat() else Float.NaN
        return State(
            watts = watts.takeUnless { it.isNaN() },
            sessionWatts = if (sessionCount > 0) (sessionSum / sessionCount).toFloat() else null,
            charging = charging,
            minutesLeft = PowerPlan.minutesLeft(whLeft, average),
            percent = percent,
            preset = host.preset,
            goalMinutes = goal,
            goalLeftMinutes = Math.ceil(left / 60_000.0).toInt(),
            cap = cap,
            note = note,
        )
    }

    private fun restart() {
        ui.removeCallbacks(tick)
        if (watchers > 0 || goal > 0) {
            sample()
            ui.postDelayed(tick, SAMPLE_MS)
        }
    }

    private fun leftMs(): Long = if (goal <= 0) 0 else (goal * 60_000L - (SystemClock.elapsedRealtime() - goalFrom)).coerceAtLeast(0)

    private fun sample() {
        val status: Intent? = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val millivolts = status?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val level = status?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = status?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        percent = if (level >= 0 && scale > 0) level * 100 / scale else percent
        val nowCharging = (status?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        if (nowCharging != charging) recentCount = 0
        charging = nowCharging
        whLeft = PowerPlan.energyWh(battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER), millivolts)
        val w = if (charging) null else DeviceReadings.watts(battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW), millivolts)
        watts = w ?: Float.NaN
        if (w != null) {
            if (recentCount == RECENT) System.arraycopy(recent, 1, recent, 0, RECENT - 1) else recentCount++
            recent[recentCount - 1] = w
            sessionSum += w
            sessionCount++
        }
    }

    private fun step() {
        val left = leftMs()
        if (left <= 0) {
            // the time is up: the game is left as the player set it
            goal = 0
            cap = 0
            note = ""
            host.hold(-1)
            return
        }
        if (charging) {
            note = "Charging: the frame rate is left alone"
            return
        }
        if (recentCount < RECENT / 2 || whLeft.isNaN()) {
            note = if (whLeft.isNaN()) "This phone does not tell how much energy is left" else "Measuring the draw"
            return
        }
        val average = recent.take(recentCount).average().toFloat()
        val range = PowerPlan.range(host.preset.takeIf { it >= 0 } ?: PowerPlan.BALANCED)
        val next = PowerPlan.step(range, cap, average, whLeft, left)
        if (next >= 0) {
            cap = next
            recentCount = 0      // what was drawn before the step says nothing about the new limit
            host.hold(next)
        }
        val budget = whLeft / (left / 3_600_000.0)
        note = when {
            cap == PowerPlan.LOWEST && average > budget * 1.05 -> "Even at ${PowerPlan.LOWEST} FPS this game draws more than the time allows"
            cap == 0 && average <= budget * 1.05 -> "The game fits the time as it is"
            cap > 0 -> "Holding $cap FPS to last"
            else -> "Measuring the draw"
        }
    }

    private companion object {
        const val SAMPLE_MS = 2_000L
        const val STEP_TICKS = 10      // a step every 20 seconds
        const val RECENT = 10          // the draw of the last 20 seconds
    }
}
