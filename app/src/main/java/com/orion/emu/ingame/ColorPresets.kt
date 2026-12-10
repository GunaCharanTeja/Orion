package com.orion.emu.ingame

/**
 * The colour presets of the game menu. A preset is the 17 numbers the renderer's grade function takes (see GRADE_GLSL in shader.hpp); what is shown is the picture
 * with the preset blended in by the strength, from none at 0 % to the preset as written at 100 %. The grading itself is one fixed function on the GPU, so a new
 * preset is only a new row here.
 */
object ColorPresets {
    class Preset(val id: String, val label: String, val full: FloatArray)

    /** The numbers that leave the picture as it is, in the order of [Preset]: black point, 1 / (white point - black point), contrast, saturation; vibrance, lifted shadows, vignette, scanlines; tint (3), shadow colour (3), light colour (3). */
    private val NONE = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 0f)

    private fun preset(
        id: String, label: String, black: Float = 0f, white: Float = 1f, contrast: Float = 1f, saturation: Float = 1f, vibrance: Float = 0f, lift: Float = 0f,
        vignette: Float = 0f, scanlines: Float = 0f, tint: FloatArray = floatArrayOf(1f, 1f, 1f), shadow: FloatArray = floatArrayOf(0f, 0f, 0f), light: FloatArray = floatArrayOf(0f, 0f, 0f),
    ) = Preset(id, label, floatArrayOf(black, 1f / (white - black), contrast, saturation, vibrance, lift, vignette, scanlines) + tint + shadow + light)

    val all = listOf(
        preset("vivid", "Vivid", contrast = 1.08f, saturation = 1.3f, vibrance = 0.4f),
        preset("punchy", "Punchy", black = 0.02f, white = 0.98f, contrast = 1.3f, saturation = 1.15f),
        preset("cinema", "Cinema", black = 0.03f, contrast = 1.1f, saturation = 0.92f, vignette = 0.14f, shadow = floatArrayOf(0f, 0.03f, 0.05f), light = floatArrayOf(0.06f, 0.03f, -0.02f)),
        preset("warm", "Warm", saturation = 1.05f, tint = floatArrayOf(1.08f, 1f, 0.88f)),
        preset("cool", "Cool", saturation = 1.03f, tint = floatArrayOf(0.9f, 1f, 1.1f)),
        preset("night", "Night", contrast = 0.95f, saturation = 0.9f, tint = floatArrayOf(1f, 0.85f, 0.62f)),
        preset("soft", "Soft", contrast = 0.88f, saturation = 0.9f, lift = 0.12f),
        preset("bright", "Bright", saturation = 1.1f, lift = 0.16f, vibrance = 0.15f),
        preset("retro", "Retro", contrast = 1.06f, saturation = 1.15f, vignette = 0.22f, scanlines = 0.2f),
        preset("sepia", "Sepia", contrast = 1.05f, saturation = 0.12f, tint = floatArrayOf(1.18f, 0.98f, 0.74f)),
        preset("noir", "Noir", contrast = 1.22f, saturation = 0f, vignette = 0.1f),
    )

    const val DEFAULT_STRENGTH = 70

    /** The 20 numbers for the renderer, or null for the picture as it is. [strength] is a percentage. */
    fun values(id: String, strength: Int): FloatArray? {
        val preset = all.firstOrNull { it.id == id } ?: return null
        val full = preset.full
        val s = strength.coerceIn(0, 100) / 100f
        val out = FloatArray(20)
        for (i in NONE.indices) out[i] = NONE[i] + (full[i] - NONE[i]) * s
        return out
    }

}
