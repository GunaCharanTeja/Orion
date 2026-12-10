package com.orion.emu.library

/**
 * DXVK's own overlay: what it can draw, as DXVK documents `DXVK_HUD`. It is kept with the Direct3D settings as
 * `dxvkHud`, the entries separated by "|" because those settings use the comma themselves.
 */
object DxvkOverlay {

    /** [since] is the first DXVK version that draws the item, where the bundled ones do not all. */
    class Item(val id: String, val title: String, val detail: String? = null, val since: String? = null)

    val ITEMS = listOf(
        Item("fps", "Frame rate"),
        Item("frametimes", "Frame time graph"),
        Item("api", "Direct3D level", "What the game asked for"),
        Item("version", "DXVK version"),
        Item("devinfo", "Graphics chip and driver"),
        Item("gpuload", "Graphics load", "An estimate"),
        Item("memory", "Video memory", "Taken and in use"),
        Item("compiler", "Shader compiling", "Shows while shaders are built"),
        Item("drawcalls", "Draw calls", "And render passes, per frame"),
        Item("submissions", "Command buffers", "Sent per frame"),
        Item("pipelines", "Pipelines", "Graphics and compute"),
        Item("descriptors", "Descriptors", "Pools and sets"),
        Item("cs", "Worker thread"),
        Item("samplers", "Samplers", "Direct3D 9 only"),
        Item("allocations", "Memory chunks", "How video memory is divided", since = "2.5"),
        Item("ffshaders", "Fixed-function shaders", "Direct3D 9 only", since = "2.5"),
        Item("swvp", "Software vertex processing", "Direct3D 9 only", since = "2.5"),
    )

    /** Label and value of `scale`; an empty value is DXVK's own size. */
    val SIZES = listOf("Small" to "0.5", "Medium" to "0.75", "Normal" to "", "Large" to "1.5")

    /** Label and value of `opacity`. */
    val OPACITIES = listOf("Faint" to "0.5", "Light" to "0.75", "Full" to "")

    data class Choice(val items: Set<String> = emptySet(), val size: String = "", val opacity: String = "")

    fun read(value: String): Choice {
        val parts = value.split('|', ',').map { it.trim() }.filter { it.isNotEmpty() }
        fun valueOf(name: String) = parts.firstOrNull { it.startsWith("$name=") }?.substringAfter('=').orEmpty()
        val items = when {
            "full" in parts -> ITEMS.map { it.id }.toSet()
            "1" in parts -> setOf("devinfo", "fps")
            else -> parts.filter { part -> ITEMS.any { it.id == part } }.toSet()
        }
        return Choice(items, valueOf("scale"), valueOf("opacity"))
    }

    /** The stored form; nothing at all when no item is chosen, since a size alone draws nothing. */
    fun write(choice: Choice): String {
        if (choice.items.isEmpty()) return ""
        val parts = ITEMS.map { it.id }.filter { it in choice.items }.toMutableList()
        if (choice.size.isNotEmpty()) parts += "scale=${choice.size}"
        if (choice.opacity.isNotEmpty()) parts += "opacity=${choice.opacity}"
        return parts.joinToString("|")
    }

    fun summary(value: String): String {
        val chosen = read(value).items
        val titles = ITEMS.filter { it.id in chosen }.map { it.title }
        return when {
            titles.isEmpty() -> "Off"
            titles.size <= 2 -> titles.joinToString(", ")
            else -> "${titles.size} items"
        }
    }

    /** Whether a DXVK named [version], such as "2.3.1-arm64ec-gplasync", draws [item]. */
    fun draws(version: String, item: Item): Boolean {
        val since = item.since ?: return true
        fun number(text: String): Int? = Regex("(\\d+)\\.(\\d+)").find(text)?.let { it.groupValues[1].toInt() * 1000 + it.groupValues[2].toInt() }
        return (number(version) ?: return false) >= number(since)!!
    }
}
