package com.orion.emu.ingame

/**
 * The rules of the power presets and of the "play for" goal, without Android: which frame rate limits a preset may use, where it starts, how much energy
 * is left, how long it lasts at a draw, and one step of the limit that makes the battery last as long as asked. The limit is the one lever that moves a
 * game's power most and changes nothing else in the picture.
 */
object PowerPlan {
    const val BATTERY = 0
    const val BALANCED = 1
    const val MAX = 2
    val NAMES = arrayOf("Battery", "Balanced", "Max")

    /** The times to play for, in minutes; 0 is no goal. */
    val GOALS = intArrayOf(0, 30, 45, 60, 90, 120, 150, 180, 240, 300)

    /** The limits in frames a second. Under 20 is no game; the steps are 5. 0 is no limit: the game's own rate. */
    const val LOWEST = 20
    private const val STEP = 5

    /** The limits a preset may use, ascending, 0 (no limit) last: Battery 20 to 30, Balanced 20 to 40, Max 20 to 60 and the game's own rate. */
    fun range(preset: Int): IntArray {
        val top = when (preset) { BATTERY -> 30; BALANCED -> 40; else -> 60 }
        val caps = (LOWEST..top step STEP).toMutableList()
        if (preset == MAX) caps.add(0)
        return caps.toIntArray()
    }

    /** The limit a preset is set to when it is picked: Battery its lowest, Balanced 30, Max none. */
    fun start(preset: Int): Int = when (preset) { BATTERY -> LOWEST; BALANCED -> 30; else -> 0 }

    /** The energy left in the battery in Wh, from its charge counter (µAh) and voltage (mV); NaN where the phone reports something else than that. */
    fun energyWh(chargeMicroAh: Int, millivolts: Int): Double {
        if (chargeMicroAh <= 0 || millivolts <= 0) return Double.NaN
        val wh = chargeMicroAh.toDouble() * millivolts / 1e9
        return if (wh in 0.1..500.0) wh else Double.NaN
    }

    /** Minutes the energy lasts at this draw, null without both. */
    fun minutesLeft(whLeft: Double, watts: Float): Int? {
        if (whLeft.isNaN() || whLeft <= 0 || watts.isNaN() || watts <= 0f) return null
        return (whLeft / watts * 60).toInt()
    }

    /**
     * One step of the goal inside a preset's range: the limit to set now, or -1 to leave it. The budget is the energy left spread over the time left. A
     * game drawing more than 5 % over it goes one limit down; one up only when its draw, grown with the frame rate, would stay under 95 % of the budget,
     * so that the limit does not swing between two steps. A limit outside the range (the player's own) stays while the game fits; over the budget it goes to the one nearest 30. The game's own rate counts as 60.
     * Nothing without a reading or with under a minute left.
     */
    fun step(range: IntArray, cap: Int, watts: Float, whLeft: Double, leftMs: Long): Int {
        if (range.isEmpty() || watts.isNaN() || watts <= 0f || whLeft.isNaN() || whLeft <= 0 || leftMs <= 60_000) return -1
        val at = range.indexOf(cap)
        val budget = whLeft / (leftMs / 3_600_000.0)
        if (at < 0) return if (watts > budget * 1.05) range.filter { it != 0 }.minByOrNull { Math.abs(it - 30) } ?: range[0] else -1
        if (watts > budget * 1.05) return if (at > 0) range[at - 1] else -1
        if (at < range.size - 1 && watts * rate(range[at + 1]) / rate(cap) < budget * 0.95) return range[at + 1]
        return -1
    }

    private fun rate(cap: Int): Double = if (cap == 0) 60.0 else cap.toDouble()
}
