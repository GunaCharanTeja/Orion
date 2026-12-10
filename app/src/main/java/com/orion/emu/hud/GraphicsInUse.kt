package com.orion.emu.hud

import android.system.Os
import java.io.File

/**
 * Which graphics interface the running programs use, and what carries it out. Wine's server holds a file open for every
 * program file that is mapped by any program, so its open files say which Direct3D, OpenGL or Vulkan libraries are
 * loaded and where each came from. A process may read this of every process of its own user.
 */
class GraphicsInUse {

    /** What Orion put into the container for each interface. */
    data class Layers(val direct3d: String, val d3d12: String?, val directDraw: String?)

    data class Api(val name: String, val by: String)

    private var server = 0

    /** Null while no graphics library is loaded, or while Wine is not running. */
    fun read(layers: Layers): Api? = openFiles()?.let { describe(it, layers) }

    private fun openFiles(): List<String>? {
        if (server == 0 || !isServer(server)) server = File("/proc").list()?.mapNotNull(String::toIntOrNull)?.firstOrNull(::isServer) ?: 0
        if (server == 0) return null
        return File("/proc/$server/fd").list()?.mapNotNull { runCatching { Os.readlink("/proc/$server/fd/$it") }.getOrNull() }
    }

    private fun isServer(pid: Int) = runCatching {
        File("/proc/$pid/cmdline").readText().substringBefore('\u0000').trim().endsWith("wineserver")
    }.getOrDefault(false)

    companion object {
        /** The highest interface among [paths], as a program that loads Direct3D 11 often has older ones loaded too. */
        fun describe(paths: Collection<String>, layers: Layers): Api? {
            val loaded = HashMap<String, String>()
            for (path in paths) {
                val name = path.substringAfterLast('/').lowercase()
                // the copy Orion put into the container tells more than another of the same name
                if (name !in loaded || INSTALLED in path) loaded[name] = path
            }
            fun first(vararg names: String) = names.firstNotNullOfOrNull { loaded[it] }
            fun carried(path: String, wrapper: String) = when {
                BUILT_IN in path -> "WineD3D"
                INSTALLED in path -> wrapper
                else -> "the game's own"
            }
            first("d3d12core.dll", "d3d12.dll")?.let { return Api("D3D12", if (BUILT_IN in it) "Wine vkd3d" else layers.d3d12 ?: "VKD3D-Proton") }
            first("d3d11.dll")?.let { return Api("D3D11", carried(it, layers.direct3d)) }
            first("d3d10core.dll", "d3d10.dll", "d3d10_1.dll")?.let { return Api("D3D10", carried(it, layers.direct3d)) }
            first("d3d9.dll")?.let { return Api("D3D9", carried(it, layers.direct3d)) }
            first("d3d8.dll")?.let { return Api("D3D8", carried(it, if (layers.direct3d == "WineD3D") "WineD3D" else "D8VK")) }
            first("ddraw.dll")?.let { return Api("DDraw", carried(it, layers.directDraw ?: "wrapper")) }
            if (first("opengl32.dll") != null) return Api("OpenGL", "Zink")
            if (first("vulkan-1.dll") != null) return Api("Vulkan", "native")
            return null
        }

        private const val INSTALLED = "/drive_c/windows/"
        private const val BUILT_IN = "/lib/wine/"
    }
}
