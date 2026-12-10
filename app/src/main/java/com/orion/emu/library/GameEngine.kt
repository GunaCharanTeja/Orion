package com.orion.emu.library

import java.io.File

/**
 * Engines that take the screen size on their command line. A game with a saved or built-in size of its own would
 * otherwise keep it; these start at the size the container or the game is set to. Wine already reports that size as the
 * display's own, so every other game that asks the display gets it without help.
 */
enum class GameEngine(val title: String) {
    UNITY("Unity"),
    UNREAL("Unreal Engine"),
    SOURCE("Source");

    fun sizeArguments(width: Int, height: Int): String = when (this) {
        UNITY -> "-screen-width $width -screen-height $height -screen-fullscreen 1"
        UNREAL -> "-ResX=$width -ResY=$height"
        SOURCE -> "-w $width -h $height"
    }

    /** Whether launch arguments already say what size or kind of window to use; those are left as they are. */
    fun alreadySized(arguments: String): Boolean {
        val words = arguments.lowercase().split(' ').filter { it.isNotEmpty() }
        return words.any { word ->
            word.startsWith("-screen-") || word.startsWith("-resx=") || word.startsWith("-resy=") ||
                word.startsWith("resx=") || word == "-w" || word == "-h" || word == "-width" || word == "-height" ||
                word == "-windowed" || word == "-window" || word == "-popupwindow"
        }
    }

    companion object {
        /** The engine of the program at [program], or null when it is none of these or cannot be told. */
        @JvmStatic
        fun of(program: File): GameEngine? {
            val folder = program.parentFile ?: return null
            val data = File(folder, program.name.substringBeforeLast('.') + "_Data")
            if (File(folder, "UnityPlayer.dll").isFile || File(data, "globalgamemanagers").isFile || File(data, "mainData").isFile) return UNITY
            if (unreal(folder)) return UNREAL
            if (File(folder, "bin").isDirectory && folder.listFiles().orEmpty().any { File(it, "gameinfo.txt").isFile }) return SOURCE
            return null
        }

        /** An Engine folder beside the launcher, or above the Binaries folder the program sits in. */
        private fun unreal(folder: File): Boolean {
            if (File(folder, "Engine/Binaries").isDirectory) return true
            var at: File? = folder
            repeat(3) {
                val here = at ?: return false
                if (here.name.equals("Binaries", ignoreCase = true)) {
                    val project = here.parentFile ?: return false
                    return File(project, "Engine").isDirectory || project.parentFile?.let { File(it, "Engine").isDirectory } == true
                }
                at = here.parentFile
            }
            return false
        }

        /** The arguments to add when a game is started at [width] x [height]; empty when nothing is to be added. */
        @JvmStatic
        fun launchArguments(dosPath: String, drives: String, userArguments: String, width: Int, height: Int): String {
            val program = DosPaths.toAndroid(dosPath, DosPaths.parse(drives))?.let(::File)?.takeIf { it.isFile } ?: return ""
            val engine = of(program) ?: return ""
            return if (engine.alreadySized(userArguments)) "" else engine.sizeArguments(width, height)
        }
    }
}
