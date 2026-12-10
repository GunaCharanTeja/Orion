package com.orion.emu.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min

/**
 * The window the screens have to fill, whatever it is on: a phone either way up, the inner or the cover screen of a
 * folding phone, a tablet, or half of a split screen. Every size that depends on the window is decided here.
 */
data class Screenful(val width: Dp, val height: Dp) {
    /** A flip phone's cover screen, or a very small split window. */
    val tiny = width < 340.dp || (width < 480.dp && height < 480.dp)

    /** A phone on its side: little height to spend. */
    val shallow = !tiny && height < 500.dp

    /** Tablets and unfolded foldables. */
    val roomy = width >= 600.dp && height >= 500.dp

    /** Wider than tall, with room for the dock at the side. */
    val sideways = width > height && width >= 480.dp

    /** Room for a page's picture and its settings next to each other. */
    val twoColumns = width > height && width >= 600.dp

    val gutter: Dp = if (tiny) 12.dp else if (roomy) 28.dp else 18.dp

    /** The narrowest a tall cover and a wide one may be. */
    val poster: Dp = if (tiny) 104.dp else if (roomy) 168.dp else if (shallow) 128.dp else 142.dp
    val banner: Dp = if (tiny) 200.dp else if (roomy) 320.dp else 260.dp

    /** The column beside a page's picture. */
    val side: Dp = (width * 0.4f).coerceIn(290.dp, 440.dp)

    /** Text and settings do not stretch wider than this. */
    val column: Dp = 640.dp

    /** The height of the picture at the top of a page that scrolls. */
    val stage: Dp = min(width / 1.18f, height * if (tiny) 0.5f else 0.48f)

    /** The "continue" card at the top of the library, [across] wide. */
    fun featured(across: Dp): Dp = when {
        tiny -> across / 1.8f
        shallow -> min(160.dp, height * 0.44f)
        else -> min(across / 1.45f, if (roomy) 340.dp else 420.dp)
    }
}

val LocalScreenful = compositionLocalOf { Screenful(400.dp, 860.dp) }

/**
 * For looking at other devices' layouts on this one: [content] is given a window of [width] x [height] dp, scaled to fit.
 * Only debug builds ask for it.
 */
@Composable
fun WindowOfSize(width: Int, height: Int, content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xFF20242C)), contentAlignment = Alignment.Center) {
        val real = LocalDensity.current
        val scale = minOf(constraints.maxWidth / width.toFloat(), constraints.maxHeight / height.toFloat())
        CompositionLocalProvider(LocalDensity provides Density(scale, real.fontScale)) {
            Box(Modifier.requiredSize(width.dp, height.dp).clipToBounds()) { content() }
        }
    }
}
