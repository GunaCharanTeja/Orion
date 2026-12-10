package com.orion.emu.library

import java.io.File
import org.json.JSONObject

/**
 * Which version of each downloaded pack is in the packs folder. A pack is only in the index once it was downloaded
 * whole and checked, so a file that is there but not in the index is not trusted.
 */
class PackIndex(private val file: File) {
    private val versions = HashMap<String, Int>()

    init {
        runCatching {
            val json = JSONObject(file.readText())
            for (id in json.keys()) versions[id] = json.getInt(id)
        }
    }

    @Synchronized
    fun version(id: String): Int? = versions[id]

    @Synchronized
    fun put(id: String, version: Int) {
        versions[id] = version
        save()
    }

    @Synchronized
    fun remove(id: String) {
        if (versions.remove(id) != null) save()
    }

    /** Written beside and moved into place, so that a crash does not leave half an index. */
    private fun save() {
        val part = File(file.path + ".part")
        part.parentFile?.mkdirs()
        part.writeText(JSONObject(versions as Map<*, *>).toString())
        java.nio.file.Files.move(
            part.toPath(), file.toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
        )
    }
}

/**
 * The system packs that Orion needs on this phone, and which of them are not here yet. The manifest says what a
 * pack is; the phone decides which ones it needs.
 */
object Base {
    /** The Turnip builds are one pack each; only those that fit this phone's Adreno are needed. */
    const val DRIVER_PREFIX = "graphics_driver/adrenotools-"

    /**
     * The packs needed now. [installOnly] are the ones that are unpacked once into the system and not needed again
     * (the Linux files, a Wine): they are only needed while the system is not [installed] yet. [drivers] are the
     * asset names of the Turnip builds that fit this phone.
     */
    fun required(manifest: Manifest, installed: Boolean, installOnly: Set<String>, drivers: Set<String>): List<Pack> =
        manifest.packs.filter { pack ->
            when {
                pack.id.startsWith(DRIVER_PREFIX) -> pack.id in drivers
                pack.optional -> false
                pack.id in installOnly -> !installed
                else -> true
            }
        }

    /** Whether [file] is exactly the file that [asset] describes: its size and its hash. */
    fun intact(file: File, asset: Asset): Boolean {
        if (!file.isFile || file.length() != asset.size) return false
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val block = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(block)
                if (read < 0) break
                digest.update(block, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == asset.sha256
    }

    /** Those of [packs] that are here, downloaded, but at an older version than the list now names. */
    fun stale(packs: List<Pack>, index: PackIndex, folder: File, bundled: (String) -> Boolean): List<Pack> =
        packs.filter { pack ->
            !bundled(pack.id) && File(folder, pack.id).isFile && (index.version(pack.id) ?: Int.MAX_VALUE) < pack.version
        }

    /**
     * Those of [packs] that are not here. A pack is here when the app brings it, or when it was downloaded, is in
     * the index at this version or later, and is still on disk.
     */
    fun missing(packs: List<Pack>, index: PackIndex, folder: File, olderIsFine: Boolean = false, bundled: (String) -> Boolean): List<Pack> =
        packs.filter { pack ->
            val here = File(folder, pack.id).isFile && (index.version(pack.id) ?: -1) >= (if (olderIsFine) 0 else pack.version)
            !bundled(pack.id) && !here
        }
}
