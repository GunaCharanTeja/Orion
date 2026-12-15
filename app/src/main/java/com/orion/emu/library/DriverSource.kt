package com.orion.emu.library

import org.json.JSONArray

/** The graphics chip a driver is written for. */
enum class ChipMaker(val title: String) { MALI("Mali"), ADRENO("Adreno") }

/** One driver that can be had. */
data class DriverOffer(
    val name: String,
    val address: String,
    val size: Long,
    /** "2026-10-16"; empty when the list does not say. */
    val date: String,
    val test: Boolean,
    /** Whether it names this phone's chip, or covers it. */
    val suits: Boolean,
) {
    /** Tells one build from the next: some releases are rebuilt under the same address. */
    val stamp: String get() = if (date.isEmpty()) address else "$address $date"
}

/** This phone's graphics chip: its maker, null when unknown, and for a Mali its model number. */
data class Chip(val maker: ChipMaker?, val mali: Int?) {
    companion object {
        fun of(renderer: String): Chip {
            val name = renderer.lowercase()
            return when {
                "adreno" in name -> Chip(ChipMaker.ADRENO, null)
                "mali" in name || "immortalis" in name -> Chip(ChipMaker.MALI, Regex("g(\\d{2,3})").find(name)?.groupValues?.get(1)?.toInt())
                else -> Chip(null, null)
            }
        }
    }
}

/**
 * Where graphics drivers packaged for libadrenotools can be downloaded: the releases of public repositories, and
 * the Bannerlator component list, which carries a few.
 */
enum class DriverSource(
    val id: String,
    val title: String,
    val about: String,
    val maker: ChipMaker,
    /** A repository on GitHub; empty for [LISTED], which is read from a component list. */
    val repository: String,
) {
    PANVK_G615("panvk-g615", "PanVK G615", "Open driver by GunaCharanTeja, built for G615", ChipMaker.MALI, "GunaCharanTeja/panvk-kbase-android"),
    PANVK("panvk", "PanVK", "Open driver by zenithblue-oss, one build for most chips", ChipMaker.MALI, "zenithblue-oss/panvk-kbase-android"),
    PANVK_FAUX123("panvk-faux123", "faux123 PanVK", "Experimental, by faux123, for G57, G68, G77, G610, G615 and G710", ChipMaker.MALI, "faux123/panvk-faux123-driver-pixel7"),
    PANVK_FRISTONERR("panvk-fristonerr", "FristOneRR PanVK", "For Mali-G52 to G78; DXVK 2.7 and newer needs its author's own wrapper", ChipMaker.MALI, "FristOneRR/FristOneRR-Panvk-Driver"),
    PANVK_FAMILIES("panvk-families", "PanVK by chip family", "The412Banner's test builds, one for each family", ChipMaker.MALI, "The412Banner/droiddeck-nonadreno-drivers"),
    BANNERS_TURNIP("banners-turnip", "Banners Turnip", "The412Banner's Turnip builds", ChipMaker.ADRENO, "The412Banner/Banners-Turnip"),
    LISTED("rutabaga", "Rutabaga", "Turnip builds in the Bannerlator list", ChipMaker.ADRENO, ""),
    STEVENMXZ("stevenmxz", "StevenMXZ", "StevenMXZ's Adreno drivers", ChipMaker.ADRENO, "StevenMXZ/Adreno-Tools-Drivers"),
    WHITEBELYASH("whitebelyash", "Whitebelyash", "Mainline Turnip builds", ChipMaker.ADRENO, "whitebelyash/AdrenoToolsDrivers"),
    WINNATIVE("winnative-drivers", "WinNative", "WinNative's Turnip builds", ChipMaker.ADRENO, "WinNative-Emu/Drivers"),
    WEABCHAN("weabchan", "Weab-chan", "Turnip builds, some for single phones", ChipMaker.ADRENO, "Weab-chan/freedreno_turnip-CI"),
    TURNIP_FAUX123("turnip-faux123", "faux123 Turnip", "Turnip for Adreno 6xx to 8xx", ChipMaker.ADRENO, "faux123/turnip-faux123-driver");

    val address: String
        get() = if (repository.isEmpty()) PackageSource.BANNERLATOR.address else "https://api.github.com/repos/$repository/releases?per_page=${if (this == PANVK_FAMILIES) 100 else 30}"

    /** The drivers in what [address] answered, newest first, those for this chip before the others. */
    fun read(answer: String, chip: Chip): List<DriverOffer> {
        val found = ArrayList<DriverOffer>()
        val list = JSONArray(answer)
        for (i in 0 until list.length()) {
            val entry = list.optJSONObject(i) ?: continue
            if (repository.isEmpty()) {
                if (!entry.optString("type").equals("Turnip", ignoreCase = true)) continue
                val url = entry.optString("remoteUrl")
                if (url.startsWith("https://") && url.endsWith(".zip")) found += offer(entry.optString("verName"), url, 0, "", false, chip)
            } else {
                if (entry.optBoolean("draft")) continue
                val assets = entry.optJSONArray("assets") ?: continue
                for (j in 0 until assets.length()) {
                    val asset = assets.optJSONObject(j) ?: continue
                    val file = asset.optString("name")
                    val url = asset.optString("browser_download_url")
                    if (!url.startsWith("https://github.com/") || !takes(file)) continue
                    found += offer(
                        file.removeSuffix(".zip").removeSuffix(".adpkg").removeSuffix("-adrenotools").removeSuffix("-Android")
                            .replace("panvk_faux123_universal_", "PanVK faux123 ").replace("panvk_faux123_", "PanVK faux123 ").replace("turnip_faux123_", "Turnip faux123 "),
                        url, asset.optLong("size"), asset.optString("updated_at").take(10), entry.optBoolean("prerelease"), chip,
                    )
                }
            }
        }
        return found.sortedWith(compareByDescending<DriverOffer> { it.suits }.thenByDescending { it.date }.thenByDescending { it.name })
    }

    /** Releases also carry builds for Linux, bare libraries and notes: only the zips an Android app can load. */
    fun takes(file: String): Boolean = file.endsWith(".zip") && when (this) {
        PANVK_G615, PANVK -> file.endsWith("-adrenotools.zip")
        PANVK_FAMILIES -> file.startsWith("PanVK-") && file.endsWith("-Android.zip")
        BANNERS_TURNIP -> file.startsWith("Turnip-") && !file.endsWith("-Linux.zip") && !file.endsWith("-Wayland.zip")
        WINNATIVE -> file.startsWith("WN-Turnip-")
        // one package for all the chips it names (named "..._universal_v2.0.0" from 2.0.0 on); the first releases were for single handhelds
        PANVK_FAUX123 -> (file.startsWith("panvk_faux123_v") || file.startsWith("panvk_faux123_universal_v")) && file.endsWith(".adpkg.zip")
        TURNIP_FAUX123 -> file.startsWith("turnip_faux123_") && file.endsWith(".adpkg.zip")
        LISTED, STEVENMXZ, WHITEBELYASH, WEABCHAN, PANVK_FRISTONERR -> true
    }

    private fun offer(name: String, address: String, size: Long, date: String, test: Boolean, chip: Chip) =
        DriverOffer(name, address, size, date, test, suits(name, chip))

    /** Judged by the name alone: nothing else says which chips a driver is for. */
    fun suits(name: String, chip: Chip): Boolean {
        if (chip.maker != maker) return false
        if (maker == ChipMaker.ADRENO) return true
        val mali = chip.mali ?: return false
        return when (this) {
            PANVK_G615 -> mali == 615
            PANVK -> true
            PANVK_FAUX123 -> mali in setOf(57, 68, 77, 610, 615, 710)
            PANVK_FRISTONERR -> mali in setOf(52, 57, 68, 71, 72, 76, 77, 78)
            else -> when {
                "kbase" in name -> mali in setOf(57, 68, 77, 78, 610, 710, 615, 715, 720, 725, 925)
                "-JM" in name -> mali in setOf(31, 51, 52, 57, 68, 71, 72, 76, 77, 78)
                "G710" in name -> mali == 610 || mali == 710
                "G615" in name -> mali == 615
                "G720" in name -> mali == 720
                // made for single handhelds
                else -> false
            }
        }
    }

    companion object {
        /** Where to look first on this chip. */
        fun firstFor(chip: Chip): DriverSource = when {
            chip.maker == ChipMaker.ADRENO -> BANNERS_TURNIP
            chip.mali == 615 -> PANVK_G615
            else -> PANVK
        }
    }
}
