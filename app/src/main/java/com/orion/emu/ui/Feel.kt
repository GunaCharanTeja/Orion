package com.orion.emu.ui

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.preference.PreferenceManager
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * What the interface feels and sounds like. One place decides: a tap gives a soft tick, a choice a firmer one, a
 * switch two notes that rise or fall, a star a bell, and something done a short rise. The sounds are made here from
 * a few sine waves (nothing is shipped, nothing is downloaded), play on the system sound stream so the phone's
 * silent mode keeps them quiet, and each of the two, haptics and sounds, has a switch in the settings.
 */
object Feel {
    enum class Cue { TAP, SELECT, ON, OFF, STAR, SUCCESS, ERROR }

    const val KEY_HAPTICS = "orion_feel_haptics"
    const val KEY_SOUNDS = "orion_feel_sounds"

    private var prefs: SharedPreferences? = null
    private var pool: SoundPool? = null
    private val sounds = HashMap<Cue, Int>()
    private val stars = IntArray(7)
    private var started = false

    private fun prefs(context: Context): SharedPreferences =
        prefs ?: PreferenceManager.getDefaultSharedPreferences(context.applicationContext).also { prefs = it }

    fun haptics(context: Context) = prefs(context).getBoolean(KEY_HAPTICS, true)
    fun sounds(context: Context) = prefs(context).getBoolean(KEY_SOUNDS, true)
    fun setHaptics(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY_HAPTICS, on).apply()
    fun setSounds(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY_SOUNDS, on).apply()

    /** [index] picks the note of a star: each one a step higher. */
    fun play(view: View, cue: Cue, index: Int = 0) {
        val context = view.context.applicationContext
        if (haptics(context)) buzz(view, cue)
        if (sounds(context)) ring(context, cue, index)
    }

    private fun buzz(view: View, cue: Cue) {
        val sdk = Build.VERSION.SDK_INT
        // these follow the phone's own "touch feedback" setting
        val kind = when (cue) {
            Cue.TAP -> HapticFeedbackConstants.CLOCK_TICK
            Cue.SELECT -> if (sdk >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CONTEXT_CLICK
            Cue.ON -> if (sdk >= 34) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.CONTEXT_CLICK
            Cue.OFF -> if (sdk >= 34) HapticFeedbackConstants.TOGGLE_OFF else HapticFeedbackConstants.CLOCK_TICK
            Cue.STAR -> if (sdk >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CONTEXT_CLICK
            Cue.SUCCESS -> if (sdk >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.LONG_PRESS
            Cue.ERROR -> if (sdk >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS
        }
        view.performHapticFeedback(kind)
        // something done gets a rise and a click, where the motor can play them
        if (cue == Cue.SUCCESS && sdk >= 30) try {
            val motor = view.context.getSystemService(Vibrator::class.java)
            if (motor != null && motor.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, VibrationEffect.Composition.PRIMITIVE_CLICK)) {
                motor.vibrate(
                    VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.5f)
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.8f, 60)
                        .compose(),
                )
            }
        } catch (_: RuntimeException) {
        }
    }

    private fun ring(context: Context, cue: Cue, index: Int) {
        start(context)
        val player = pool ?: return
        val id = if (cue == Cue.STAR) stars[index.coerceIn(0, stars.size - 1)] else sounds[cue] ?: 0
        if (id != 0) player.play(id, 0.55f, 0.55f, 1, 0, 1f)
    }

    /** The sounds are made once, away from the screen, the first time one is wanted. */
    private fun start(context: Context) {
        if (started) return
        started = true
        Thread {
            try {
                val player = SoundPool.Builder().setMaxStreams(4).setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                ).build()
                val folder = File(context.cacheDir, "feel").apply { mkdirs() }
                fun load(name: String, notes: List<Note>, length: Double): Int {
                    val file = File(folder, "$name.wav")
                    file.writeBytes(wav(length, notes))
                    return player.load(file.path, 1)
                }
                sounds[Cue.TAP] = load("tap", listOf(Note(1250.0, 0.0, 120.0, 0.45)), 0.05)
                sounds[Cue.SELECT] = load("select", listOf(Note(1560.0, 0.0, 100.0, 0.5)), 0.06)
                sounds[Cue.ON] = load("on", listOf(Note(880.0, 0.0, 45.0, 0.5), Note(1320.0, 0.05, 45.0, 0.5)), 0.2)
                sounds[Cue.OFF] = load("off", listOf(Note(1320.0, 0.0, 45.0, 0.45), Note(880.0, 0.05, 45.0, 0.45)), 0.2)
                sounds[Cue.SUCCESS] = load("success", listOf(523.25, 659.25, 783.99, 1046.5).mapIndexed { i, hz -> Note(hz, i * 0.075, 7.0, 0.5, bell = true) }, 0.9)
                sounds[Cue.ERROR] = load("error", listOf(Note(220.0, 0.0, 28.0, 0.5, buzz = true), Note(185.0, 0.09, 28.0, 0.5, buzz = true)), 0.25)
                // a pentatonic climb: C D E G A C D
                listOf(523.25, 587.33, 659.25, 783.99, 880.0, 1046.5, 1174.66).forEachIndexed { i, hz ->
                    stars[i] = load("star$i", listOf(Note(hz, 0.0, 6.0, 0.55, bell = true)), 0.7)
                }
                pool = player
            } catch (_: Exception) {
                // no sound is no loss
            }
        }.start()
    }

    private class Note(val hz: Double, val start: Double, val decay: Double, val gain: Double, val bell: Boolean = false, val buzz: Boolean = false)

    private const val RATE = 22050

    /** A few sine waves with a quick fade-in and an exponential fade-out, as a 16-bit mono WAV. */
    private fun wav(length: Double, notes: List<Note>): ByteArray {
        val count = (RATE * length).toInt()
        val mix = DoubleArray(count)
        for (note in notes) {
            val from = (note.start * RATE).toInt()
            for (i in from until count) {
                val t = (i - from) / RATE.toDouble()
                val envelope = min(1.0, t / 0.003) * exp(-t * note.decay)
                var wave = sin(2 * PI * note.hz * t)
                // a bell has overtones that die sooner; a buzz has an odd one
                if (note.bell) wave += 0.35 * sin(2 * PI * note.hz * 2.0 * t) * exp(-t * 4) + 0.12 * sin(2 * PI * note.hz * 3.01 * t) * exp(-t * 8)
                if (note.buzz) wave += 0.4 * sin(2 * PI * note.hz * 3 * t)
                mix[i] += wave * envelope * note.gain
            }
        }
        val pcm = ByteArrayOutputStream(count * 2)
        for (v in mix) {
            val s = (v.coerceIn(-1.0, 1.0) * 32000).toInt()
            pcm.write(s and 0xFF)
            pcm.write((s shr 8) and 0xFF)
        }
        val data = pcm.toByteArray()
        val out = ByteArrayOutputStream(44 + data.size)
        fun int(v: Int) = repeat(4) { out.write((v shr (8 * it)) and 0xFF) }
        fun short(v: Int) = repeat(2) { out.write((v shr (8 * it)) and 0xFF) }
        out.write("RIFF".toByteArray()); int(36 + data.size); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); int(16); short(1); short(1); int(RATE); int(RATE * 2); short(2); short(16)
        out.write("data".toByteArray()); int(data.size); out.write(data)
        return out.toByteArray()
    }
}
