package com.orion.emu.ui

import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** What a flake looks like: a soft blurred one close to the eye, a plain dot, or a crystal with six arms. */
private enum class Kind { BLUR, DOT, CRYSTAL }

/**
 * One flake. [depth] is 0 for far and 1 for near: near flakes are larger, faster, brighter and sway with the wind more,
 * which is what makes the field read as deep and not as a sheet of dots.
 */
private class Flake(
    val kind: Kind, val x: Float, val start: Float, val depth: Float, val radius: Float, val speed: Float,
    val sway: Float, val swayRate: Float, val phase: Float, val spin: Float, val glint: Float, val alpha: Float,
)

private val FLAKES = Random(1224).let { random ->
    List(58) { i ->
        val kind = when {
            i % 10 == 0 -> Kind.CRYSTAL
            i % 6 == 0 -> Kind.BLUR
            else -> Kind.DOT
        }
        val depth = when (kind) {
            Kind.CRYSTAL -> 0.55f + random.nextFloat() * 0.45f
            Kind.BLUR -> 0.7f + random.nextFloat() * 0.3f
            Kind.DOT -> random.nextFloat() * 0.85f
        }
        Flake(
            kind = kind, x = random.nextFloat(), start = random.nextFloat(), depth = depth,
            radius = when (kind) {
                Kind.CRYSTAL -> 4.5f + depth * 3.5f
                Kind.BLUR -> 5f + random.nextFloat() * 5f
                Kind.DOT -> 0.7f + depth * 1.6f + random.nextFloat() * 0.4f
            },
            speed = 0.022f + depth * 0.05f + random.nextFloat() * 0.012f,
            sway = 4f + depth * 12f + random.nextFloat() * 6f, swayRate = 0.4f + random.nextFloat() * 0.9f,
            phase = random.nextFloat() * (2 * PI).toFloat(),
            spin = (random.nextFloat() - 0.5f) * 1.1f, glint = 0.6f + random.nextFloat() * 2.4f,
            alpha = when (kind) {
                Kind.CRYSTAL -> 0.7f
                Kind.BLUR -> 0.07f + random.nextFloat() * 0.06f
                Kind.DOT -> 0.4f + depth * 0.45f
            },
        )
    }
}

private val SNOW = Color(0xFFF2F7FF)
private val ICE = Color(0xFFBFD9FF)

/** Whether snow may move at all: not with animations turned off, and not while the phone saves its battery. */
private fun snowAllowed(context: Context): Boolean {
    val still = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    return !still && !context.getSystemService(PowerManager::class.java).isPowerSaveMode
}

/** A crystal: six arms, each with a pair of small branches, turned by [angle]. */
private fun DrawScope.crystal(at: Offset, radius: Float, angle: Float, color: Color) {
    val stroke = (radius * 0.16f).coerceAtLeast(0.9.dp.toPx())
    for (arm in 0 until 6) {
        val a = angle + arm * (PI / 3).toFloat()
        val dx = cos(a)
        val dy = sin(a)
        val tip = Offset(at.x + dx * radius, at.y + dy * radius)
        drawLine(color, at, tip, stroke, StrokeCap.Round)
        // two branches, a little out from the middle, leaning outwards
        val knot = Offset(at.x + dx * radius * 0.58f, at.y + dy * radius * 0.58f)
        for (side in intArrayOf(-1, 1)) {
            val b = a + side * 0.9f
            drawLine(color, knot, Offset(knot.x + cos(b) * radius * 0.34f, knot.y + sin(b) * radius * 0.34f), stroke * 0.7f, StrokeCap.Round)
        }
    }
    drawCircle(color, stroke * 0.9f, at)
}

/**
 * Snow drifting down over the screens, for the winter. It follows the screen's own refresh, so it moves as smoothly as the
 * rest of the interface, and it starts gently, a few flakes first. It takes no touches and sits below the dock, so that the
 * dock's blur never has to follow it. Settings can turn it off.
 */
@Composable
fun Snowfall(enabled: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val allowed = remember { snowAllowed(context) }
    if (!enabled || !allowed) return
    var frame by remember { mutableLongStateOf(0L) }
    var began by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) withFrameNanos {
            if (began == 0L) began = it
            frame = it
        }
    }
    Canvas(modifier) {
        // read here, so that a new frame redraws the flakes and does not recompose anything
        val now = frame
        if (now == 0L) return@Canvas
        val seconds = (now - began) / 1e9f
        // the field fills up over a few seconds: flake number i joins once the ramp has reached it
        val ramp = (seconds / 3.5f).coerceIn(0f, 1f) * (FLAKES.size + 6)
        // a slow wind that rises and drops, and a quicker flutter on top of it
        val wind = (sin(seconds * 0.21f) * 0.7f + sin(seconds * 0.57f + 1.3f) * 0.3f) * 26.dp.toPx()
        val reach = size.height + 24.dp.toPx()
        FLAKES.forEachIndexed { i, flake ->
            val joined = (ramp - i).coerceIn(0f, 1f)
            if (joined <= 0f) return@forEachIndexed
            val fall = (flake.start + seconds * flake.speed) % 1f
            val at = Offset(
                size.width * flake.x + flake.sway.dp.toPx() * sin(seconds * flake.swayRate + flake.phase) + wind * flake.depth,
                fall * reach - 12.dp.toPx(),
            )
            // fade in at the top and out at the bottom, so that none appears or vanishes on the spot
            val edge = minOf(1f, fall * 10f, (1f - fall) * 10f)
            val glint = 0.78f + 0.22f * sin(seconds * flake.glint + flake.phase)
            val alpha = flake.alpha * edge * joined * glint
            val radius = flake.radius.dp.toPx()
            when (flake.kind) {
                Kind.BLUR -> {
                    drawCircle(SNOW.copy(alpha = alpha * 0.45f), radius, at)
                    drawCircle(SNOW.copy(alpha = alpha * 0.7f), radius * 0.62f, at)
                    drawCircle(SNOW.copy(alpha = alpha), radius * 0.3f, at)
                }
                Kind.DOT -> {
                    drawCircle(SNOW.copy(alpha = alpha * 0.16f), radius * 2.2f, at)
                    drawCircle(SNOW.copy(alpha = alpha), radius, at)
                }
                Kind.CRYSTAL -> {
                    drawCircle(ICE.copy(alpha = alpha * 0.04f), radius * 1.3f, at)
                    crystal(at, radius, flake.phase + seconds * flake.spin, SNOW.copy(alpha = alpha))
                }
            }
        }
    }
}
