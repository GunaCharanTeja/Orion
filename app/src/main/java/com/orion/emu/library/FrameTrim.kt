package com.orion.emu.library

/**
 * Some covers carry a thin black frame of their own (Grand Theft Auto V's does). On a black screen it cannot be told from
 * the background, so the square picture inside seems to stick out of the card's rounded corners. Such a frame is cut off
 * when the picture is shown. Dark artwork is left alone: only a thin, solid black band on all four sides counts as a frame.
 */
object FrameTrim {

    data class Frame(val left: Int, val top: Int, val right: Int, val bottom: Int)

    private const val THICKEST = 0.07f
    private const val THINNEST = 0.008f
    private const val DARK = 30
    private const val SHARE = 0.985f

    /** The frame of a picture whose ARGB pixels [pixel] reads, or null when it has none. */
    fun find(width: Int, height: Int, pixel: (x: Int, y: Int) -> Int): Frame? {
        if (width < 32 || height < 32) return null

        fun black(color: Int) = color ushr 24 > 200 && (color shr 16 and 255) <= DARK && (color shr 8 and 255) <= DARK && (color and 255) <= DARK

        /** How many solid black lines lie along one side, or null when that is too few or too many for a frame. */
        fun band(depth: Int, length: Int, at: (line: Int, along: Int) -> Int): Int? {
            val most = (depth * THICKEST).toInt()
            var lines = 0
            while (lines <= most) {
                var dark = 0
                for (along in 0 until length) if (black(at(lines, along))) dark++
                if (dark < length * SHARE) break
                lines++
            }
            return lines.takeIf { it >= maxOf(1, (depth * THINNEST).toInt()) && it <= most }
        }

        val left = band(width, height) { line, y -> pixel(line, y) } ?: return null
        val top = band(height, width) { line, x -> pixel(x, line) } ?: return null
        val right = band(width, height) { line, y -> pixel(width - 1 - line, y) } ?: return null
        val bottom = band(height, width) { line, x -> pixel(x, height - 1 - line) } ?: return null
        return Frame(left, top, right, bottom)
    }

    /** Whether a pixel of a logo shows at all. */
    fun ink(color: Int): Boolean = color ushr 24 > 12

    /** Whether a pixel of a background is more than black. */
    fun lit(color: Int): Boolean = color ushr 24 > 200 && maxOf(color shr 16 and 255, color shr 8 and 255, color and 255) > FAINT

    /**
     * What lies around everything [counts] accepts, as the margins to cut away; null when nothing is accepted or there is
     * no margin. Every second pixel of every second line is read, and a margin is given one pixel less than measured.
     */
    fun margins(width: Int, height: Int, pixel: (x: Int, y: Int) -> Int, counts: (Int) -> Boolean): Frame? {
        var left = width
        var top = height
        var right = -1
        var bottom = -1
        for (y in 0 until height step 2) for (x in 0 until width step 2) {
            if (!counts(pixel(x, y))) continue
            if (x < left) left = x
            if (x > right) right = x
            if (y < top) top = y
            if (y > bottom) bottom = y
        }
        if (right < 0) return null
        val frame = Frame(maxOf(0, left - 1), maxOf(0, top - 1), maxOf(0, width - 2 - right), maxOf(0, height - 2 - bottom))
        return frame.takeIf { it.left + it.top + it.right + it.bottom > 0 }
    }

    /**
     * The margins of a background that is mostly nothing (Steam's for Grand Theft Auto IV is three small portraits on
     * black), or null for a picture that fills at least [FILLED] of its frame, dark as it may be.
     */
    fun emptiness(width: Int, height: Int, pixel: (x: Int, y: Int) -> Int): Frame? {
        val frame = margins(width, height, pixel, ::lit) ?: return null
        val used = (width - frame.left - frame.right).toFloat() * (height - frame.top - frame.bottom) / (width.toFloat() * height)
        return frame.takeIf { used < FILLED }
    }

    private const val FAINT = 18
    private const val FILLED = 0.6f
}
