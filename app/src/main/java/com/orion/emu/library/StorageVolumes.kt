package com.orion.emu.library

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import java.io.File
import java.net.URLDecoder

/** Classification of a mounted storage volume or app-owned storage folder. */
enum class VolumeKind { DOWNLOADS, PHONE, SD_CARD, USB, APP_EXTERNAL }

/**
 * A readable (and optionally writable) storage location on the phone, an SD card, or a USB OTG drive.
 */
data class Volume(
    val kind: VolumeKind,
    val label: String,
    val root: File,
    val appDir: File?,
    val storeBase: File?,
    val description: String? = null,
)

/**
 * Discovers phone, SD card, and USB OTG storage volumes uniformly via [StorageManager], `/storage`,
 * `/mnt/media_rw`, and `getExternalFilesDirs(null)` so browsers, installers, moves, and deletion stay in sync.
 */
object StorageVolumes {

    private val USB_HINTS = listOf("usb", "otg", "flash", "pendrive", "pen drive", "ssd", "hdd", "mass storage", "external drive")

    internal fun classifyVolume(volumeId: String?, description: String?): VolumeKind {
        // Android VolumeInfo names SCSI/USB disks "public:8,..." vs MMC/SD "public:179,...".
        if (volumeId != null && volumeId.startsWith("public:8,")) return VolumeKind.USB
        val desc = description?.lowercase().orEmpty()
        if (USB_HINTS.any { it in desc }) return VolumeKind.USB
        return VolumeKind.SD_CARD
    }

    internal fun removableLabel(kind: VolumeKind, description: String?): String {
        val clean = description?.trim()?.takeIf { it.isNotEmpty() }
        return when (kind) {
            VolumeKind.USB -> when {
                clean == null -> "USB drive"
                clean.equals("USB drive", true) || clean.equals("USB storage", true) -> "USB drive"
                clean.contains("usb", true) -> clean
                else -> "USB: $clean"
            }
            VolumeKind.SD_CARD -> when {
                clean == null -> "SD card"
                clean.equals("SD card", true) -> "SD card"
                clean.contains("sd", true) -> clean
                else -> "SD card: $clean"
            }
            VolumeKind.APP_EXTERNAL -> "External app storage"
            VolumeKind.PHONE -> "Phone"
            VolumeKind.DOWNLOADS -> "Downloads"
        }
    }

    private fun canonicalKey(dir: File): String = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)

    private fun isWritable(dir: File?): Boolean {
        if (dir == null || !dir.isDirectory || !dir.canWrite()) return false
        return runCatching {
            val probe = File.createTempFile(".orion-w-", null, dir)
            probe.delete()
            true
        }.getOrDefault(false)
    }

    private fun volumeDirectory(volume: StorageVolume): File? {
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching { volume.directory }.getOrNull()?.let { return it }
        } else {
            runCatching {
                StorageVolume::class.java.getMethod("getPathFile").invoke(volume) as? File
            }.getOrNull()?.let { return it }
        }
        val uuid = volume.uuid?.takeIf { it.isNotEmpty() } ?: return null
        return listOf(File("/storage", uuid), File("/mnt/media_rw", uuid)).firstOrNull { it.isDirectory && it.canRead() }
    }

    private fun volumeId(volume: StorageVolume): String? =
        runCatching { StorageVolume::class.java.getMethod("getId").invoke(volume) as? String }.getOrNull()

    /**
     * Lists discovered storage volumes: internal storage plus any mounted SD cards or USB OTG drives.
     */
    fun discover(context: Context): List<Volume> {
        val app = context.applicationContext
        @Suppress("DEPRECATION")
        val phone = Environment.getExternalStorageDirectory()
        @Suppress("DEPRECATION")
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val phoneKey = canonicalKey(phone)

        val externalAppDirs = LinkedHashMap<String, File>()
        app.getExternalFilesDirs(null).drop(1).forEach { appDir ->
            if (appDir != null) {
                val rootPath = appDir.path.substringBefore("/Android/", "")
                if (rootPath.isNotEmpty()) externalAppDirs[canonicalKey(File(rootPath))] = appDir
                else externalAppDirs[canonicalKey(appDir)] = appDir
            }
        }

        val discovered = LinkedHashMap<String, Volume>()
        fun addRemovable(dir: File?, kind: VolumeKind, description: String?) {
            if (dir == null || !dir.isDirectory || !dir.canRead()) return
            val key = canonicalKey(dir)
            if (key == phoneKey) return
            val existing = discovered[key]
            val appDir = externalAppDirs[key]
            val mergedKind = when {
                existing?.kind == VolumeKind.USB || kind == VolumeKind.USB -> VolumeKind.USB
                else -> kind
            }
            val mergedDesc = existing?.description ?: description?.takeIf { it.isNotBlank() }
            val bestBase = existing?.storeBase ?: (if (isWritable(dir)) dir else appDir?.takeIf(::isWritable) ?: dir)
            if (existing != null) {
                discovered[key] = existing.copy(
                    kind = mergedKind,
                    label = removableLabel(mergedKind, mergedDesc),
                    description = mergedDesc,
                    appDir = existing.appDir ?: appDir,
                    storeBase = bestBase,
                )
            } else {
                discovered[key] = Volume(
                    kind = mergedKind,
                    label = removableLabel(mergedKind, mergedDesc),
                    root = dir,
                    appDir = appDir,
                    storeBase = bestBase,
                    description = mergedDesc,
                )
            }
        }

        app.getSystemService(StorageManager::class.java)?.storageVolumes.orEmpty().forEach { vol ->
            if (vol.isPrimary) return@forEach
            val state = vol.state
            if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) return@forEach
            val dir = volumeDirectory(vol) ?: return@forEach
            val desc = runCatching { vol.getDescription(app) }.getOrNull()
            val kind = classifyVolume(volumeId(vol), desc)
            addRemovable(dir, kind, desc)
        }

        File("/storage").listFiles()?.forEach { dir ->
            if (dir.name != "emulated" && dir.name != "self") addRemovable(dir, VolumeKind.SD_CARD, null)
        }
        File("/mnt/media_rw").listFiles()?.forEach { dir ->
            if (dir.isDirectory && dir.canRead()) {
                val byUuid = dir.name
                val matched = discovered.keys.any { File(it).name == byUuid }
                if (!matched) addRemovable(dir, VolumeKind.USB, null)
            }
        }

        app.getExternalFilesDirs(null).drop(1).forEach { appDir ->
            if (appDir == null || !appDir.isDirectory || !appDir.canRead()) return@forEach
            val rootPath = appDir.path.substringBefore("/Android/", "").takeIf { it.isNotEmpty() }
            val rootDir = rootPath?.let(::File)
            val rootKey = rootDir?.let(::canonicalKey)
            if (rootKey != null && rootKey in discovered) return@forEach
            if (rootDir != null && rootDir.isDirectory && rootDir.canRead()) {
                addRemovable(rootDir, VolumeKind.SD_CARD, null)
            } else {
                val appKey = canonicalKey(appDir)
                if (appKey != phoneKey && appKey !in discovered) {
                    discovered[appKey] = Volume(
                        kind = VolumeKind.APP_EXTERNAL,
                        label = "External app storage",
                        root = appDir,
                        appDir = appDir,
                        storeBase = appDir.takeIf(::isWritable),
                    )
                }
            }
        }

        val out = ArrayList<Volume>()
        if (downloads.isDirectory) {
            out += Volume(VolumeKind.DOWNLOADS, "Downloads", downloads, null, null)
        }
        if (phone.isDirectory) {
            out += Volume(VolumeKind.PHONE, "Phone", phone, app.getExternalFilesDir(null), phone)
        }
        out.addAll(discovered.values)
        return out
    }

    /** Every readable storage root on the phone, SD cards, USB OTG drives, and external app folders. */
    @JvmStatic
    fun allRoots(context: Context): List<File> {
        val app = context.applicationContext
        val seen = LinkedHashMap<String, File>()
        fun add(dir: File?) {
            if (dir == null || !dir.isDirectory) return
            seen.putIfAbsent(canonicalKey(dir), dir)
        }
        discover(app).forEach { vol ->
            if (vol.kind != VolumeKind.DOWNLOADS) {
                add(vol.root)
                add(vol.appDir)
            }
        }
        app.getExternalFilesDirs(null).drop(1).forEach(::add)
        return seen.values.toList()
    }

    /** Folder picker roots with user-friendly labels (Downloads, Phone, SD cards, USB drives). */
    fun browseRoots(context: Context): List<Pair<String, File>> =
        discover(context).map { it.label to it.root }

    /** Writable or selectable external storage roots (excluding Downloads) for store installs and game moves. */
    fun storeVolumes(context: Context): List<Volume> =
        discover(context).filter { it.kind != VolumeKind.DOWNLOADS && it.storeBase != null }

    /** Writable `<root>/OrionGames/<store>` directories (excluding Downloads) for store installs. */
    fun storePlaces(context: Context, storeSubfolder: String): List<String?> =
        listOf(null) + storeVolumes(context).map { File(it.storeBase!!, "OrionGames/$storeSubfolder").path }

    /** Short name for an install/move base path across Phone, SD card, USB OTG, or custom folders. */
    fun storePlaceName(context: Context, path: String?, storeSubfolder: String, chooseToken: String = "?"): String {
        if (path == null) return "Orion's storage"
        if (path == chooseToken) return "Choose a folder…"
        @Suppress("DEPRECATION")
        val phonePath = Environment.getExternalStorageDirectory().path.trimEnd('/')
        if (path.startsWith("$phonePath/OrionGames") || path == "$phonePath/OrionGames/$storeSubfolder") return "Phone storage"
        val match = matchVolume(context, File(path))
        if (match != null && (path.endsWith("/OrionGames/$storeSubfolder") || "/OrionGames/$storeSubfolder/" in path)) {
            val suffix = if (match.appDir != null && canonicalKey(File(path)).startsWith(canonicalKey(match.appDir))) " (Orion folder)" else ""
            return match.label + suffix
        }
        return File(path).name
    }

    /** Formats a path relative to Phone storage, USB drive, SD card, Drive C, or Orion's storage. */
    fun placeLabel(context: Context, file: File): String {
        val real = canonicalKey(file)
        val own = canonicalKey(context.filesDir).trimEnd('/') + "/"
        @Suppress("DEPRECATION")
        val phone = canonicalKey(Environment.getExternalStorageDirectory()).trimEnd('/') + "/"
        if (real.startsWith(phone)) return "Phone storage: " + real.removePrefix(phone)
        val matched = matchVolume(context, file)
        if (matched != null && matched.kind != VolumeKind.DOWNLOADS && matched.kind != VolumeKind.PHONE) {
            val volRoot = canonicalKey(matched.root).trimEnd('/')
            val rel = real.removePrefix(volRoot).trimStart('/')
            val prefix = when (matched.kind) {
                VolumeKind.USB -> matched.label
                VolumeKind.SD_CARD -> matched.label
                VolumeKind.APP_EXTERNAL -> "External storage"
                else -> matched.label
            }
            return if (rel.isEmpty()) prefix else "$prefix: $rel"
        }
        return when {
            real.startsWith("/storage/") -> "SD card: " + real.removePrefix("/storage/").substringAfter('/')
            real.startsWith("/mnt/media_rw/") -> "USB drive: " + real.removePrefix("/mnt/media_rw/").substringAfter('/')
            "/.wine/drive_c/" in real -> "Drive C: " + real.substringAfter("/.wine/drive_c/")
            real.startsWith(own + "steam/client/") -> "Drive C: Program Files (x86)/Steam/" + real.removePrefix(own + "steam/client/")
            real.startsWith(own) -> "Orion's storage: " + real.removePrefix(own)
            else -> real
        }
    }

    internal fun matchVolume(context: Context, file: File): Volume? {
        val target = canonicalKey(file)
        return discover(context)
            .filter { it.kind != VolumeKind.DOWNLOADS }
            .filter { vol ->
                val r = canonicalKey(vol.root).trimEnd('/')
                val a = vol.appDir?.let(::canonicalKey)?.trimEnd('/')
                target == r || target.startsWith("$r/") || (a != null && (target == a || target.startsWith("$a/")))
            }
            .maxByOrNull { canonicalKey(it.root).length }
    }

    /** Resolves an Android SAF document-tree URI on primary, SD card, or USB OTG storage to a POSIX path when possible. */
    @JvmStatic
    fun treeUriPath(context: Context, uri: Uri): String? {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        val split = docId.split(':', limit = 2)
        val type = split[0]
        val rawPath = if (split.size > 1) split[1] else ""
        val decoded = runCatching { URLDecoder.decode(rawPath, "UTF-8") }.getOrNull() ?: return null
        val cleanRel = decoded.trimStart('/')
        if (type.equals("primary", ignoreCase = true)) {
            @Suppress("DEPRECATION")
            val base = Environment.getExternalStorageDirectory()
            return if (cleanRel.isEmpty()) base.path else File(base, cleanRel).path
        }
        val baseCandidates = volumeBaseCandidates(context, type)
        for (base in baseCandidates) {
            val candidate = if (cleanRel.isEmpty()) base else File(base, cleanRel)
            if (candidate.exists() || (base.isDirectory && base.canRead())) return candidate.path
        }
        return File("/storage/$type", cleanRel).path.takeIf { File("/storage", type).exists() }
            ?: File("/mnt/media_rw/$type", cleanRel).path.takeIf { File("/mnt/media_rw", type).exists() }
    }

    private fun volumeBaseCandidates(context: Context, uuid: String): List<File> {
        val out = ArrayList<File>()
        context.getSystemService(StorageManager::class.java)?.storageVolumes.orEmpty().forEach { vol ->
            if (vol.uuid.equals(uuid, ignoreCase = true)) {
                volumeDirectory(vol)?.let { out += it }
            }
        }
        out += File("/storage", uuid)
        out += File("/mnt/media_rw", uuid)
        return out.distinctBy(::canonicalKey)
    }
}
