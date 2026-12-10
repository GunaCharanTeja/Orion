package com.orion.emu.library

/** The lists Components can download from. */
enum class PackageSource(val id: String, val title: String, val about: String, val address: String) {
    BANNERLATOR("bannerlator", "Bannerlator", "The412Banner's nightly builds: the largest list", "https://raw.githubusercontent.com/The412Banner/winlator-contents/main/contents.json"),
    WINNATIVE("winnative", "WinNative", "nicholasx417's components", "https://raw.githubusercontent.com/nicholasx417/WinNative-Components/refs/heads/main/contents.json"),
    STEVENMXZ("stevenmxz", "StevenMXZ", "StevenMXZ's Winlator contents", "https://raw.githubusercontent.com/StevenMXZ/Winlator-Contents/main/contents.json"),
    ORION("orion", "Orion", "Wine builds from Orion's own releases", "asset:components.json"),
    OWN("own", "Your own list", "A contents.json at an address you give", ""),
}

private val PACKAGE_ENTRY = Regex("^(?:Wine|Proton)-(.+)-\\d+$")

/** A stored Wine choice in words: an added one is stored by its package's entry name. */
fun wineName(stored: String): String = PACKAGE_ENTRY.find(stored)?.groupValues?.get(1) ?: stored
