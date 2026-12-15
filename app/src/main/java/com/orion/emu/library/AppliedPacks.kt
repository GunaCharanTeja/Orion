package com.orion.emu.library

import android.content.Context
import com.orion.emu.core.Packs
import java.io.File
import org.json.JSONObject

/**
 * Which version of each pack that is unpacked into the system at a game's start was last unpacked. A pack that is
 * downloaded again at a newer version, the Vulkan wrapper or the BCn layer for one, is therefore unpacked again the
 * next time a game starts, and not only when a container is first used. The record lives in the system's own
 * folder, so that a reinstalled system, which has nothing unpacked, starts with none.
 */
object AppliedPacks {
    /** The packs that are unpacked at a game's start, in the order they go in. */
    const val WRAPPER = "graphics_driver/wrapper.tzst"

    @JvmField
    val AT_START = listOf(WRAPPER, "layers.tzst", "graphics_driver/extra_libs.tzst", "graphics_driver/bcn_layer.tzst")

    private fun record(root: File) = File(root, ".orion/applied-packs.json")

    private fun read(root: File): Map<String, Int> = runCatching {
        val json = JSONObject(record(root).readText())
        json.keys().asSequence().associateWith { json.getInt(it) }
    }.getOrDefault(emptyMap())

    /** The version of a pack that the phone holds: the downloaded one's, or 1 for one the app brings. */
    private fun held(context: Context, id: String): Int = PackIndex(File(Packs.folder(context), "index.json")).version(id) ?: 1

    /** Whether the pack is on the phone at a newer version than the one that was last unpacked. */
    @JvmStatic
    fun outdated(context: Context, root: File, id: String): Boolean = Packs.exists(context, id) && needs(held(context, id), read(root)[id])

    /**
     * A system that was unpacked before versions were noted holds what the packs it has were then; they are taken as
     * unpacked, so that the first start after an update does not unpack them all again.
     */
    @JvmStatic
    fun adopt(context: Context, root: File) {
        if (record(root).isFile) return
        for (id in AT_START) if (Packs.exists(context, id)) mark(context, root, id)
    }

    /** Notes that the pack as it is now has been unpacked. */
    @JvmStatic
    fun mark(context: Context, root: File, id: String) {
        // Orion's own wrapper replaces whichever other one was unpacked over it
        if (id == WRAPPER) VulkanWrappers.forget(root)
        val all = read(root) + (id to held(context, id))
        val file = record(root)
        file.parentFile?.mkdirs()
        val part = File(file.path + ".part")
        part.writeText(JSONObject(all as Map<*, *>).toString())
        if (!part.renameTo(file)) {
            file.delete()
            part.renameTo(file)
        }
    }

    /** [held] is the pack's version on the phone; [applied] is the version last unpacked, or null if none was. */
    fun needs(held: Int, applied: Int?): Boolean = held > (applied ?: 0)
}
