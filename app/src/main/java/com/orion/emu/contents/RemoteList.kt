package com.orion.emu.contents

import com.orion.emu.contents.ContentProfile.ContentType
import org.json.JSONArray
import org.json.JSONException

/** Reads a download list: a contents.json as the Winlator forks write it. */
object RemoteList {

    @JvmStatic
    fun read(json: String?): ArrayList<ContentProfile> {
        val found = ArrayList<ContentProfile>()
        val list = try {
            JSONArray(json.orEmpty())
        } catch (e: JSONException) {
            return found
        }
        val addresses = HashSet<String>()
        for (index in 0 until list.length()) {
            val entry = list.optJSONObject(index) ?: continue
            val address = entry.optString("remoteUrl").trim()
            if (!com.orion.emu.library.Downloader.acceptable(address) || !addresses.add(address)) continue
            // a kind Orion cannot install (zips of graphics drivers among them) is left out
            var type = ContentType.getTypeByName(entry.optString("type").trim()) ?: continue
            val name = listOf("verName", "versionName", "name").map { entry.optString(it).trim() }
                .firstOrNull { it.isNotEmpty() && it != "null" } ?: fileName(address)
            // some lists file a Proton under Wine
            if (type == ContentType.CONTENT_TYPE_WINE && name.contains("proton", ignoreCase = true)) type = ContentType.CONTENT_TYPE_PROTON
            found += ContentProfile().also {
                it.type = type
                it.verName = name
                it.verCode = entry.optInt("verCode", entry.optInt("versionCode", 0))
                it.remoteUrl = address
                it.prefixUrl = entry.optString("prefixUrl").trim().takeIf { url -> com.orion.emu.library.Downloader.acceptable(url) }
                it.sha256 = hash(entry.optString("sha256"))
                it.size = entry.optLong("size")
                it.recommended = entry.optBoolean("recommended")
                it.desc = entry.optString("desc").trim().takeIf { text -> text.isNotEmpty() && text != "null" }
                it.alternates = addresses(entry.optJSONArray("alternates"))
                it.prefixSha256 = hash(entry.optString("prefixSha256"))
                it.prefixSize = entry.optLong("prefixSize")
                it.prefixAlternates = addresses(entry.optJSONArray("prefixAlternates"))
            }
        }
        // two entries of one name are not always one file: say which release each is from
        for (same in found.groupBy { it.type to it.verName.lowercase() }.values) {
            if (same.size < 2) continue
            val releases = same.map { release(it.remoteUrl) }
            same.forEachIndexed { index, profile ->
                val release = releases[index]
                profile.variant = if (release.isNotEmpty() && releases.count { it == release } == 1) release else fileName(profile.remoteUrl)
            }
        }
        return found
    }

    private fun fileName(address: String) =
        address.substringBefore('?').substringAfterLast('/').replace(Regex("\\.(wcp|tzst|txz|tar\\.xz|tar\\.zst)$", RegexOption.IGNORE_CASE), "")

    private fun release(address: String) = address.substringAfter("/download/", "").substringBefore('/')

    private fun hash(text: String): String? = text.trim().lowercase().takeIf { Regex("[0-9a-f]{64}").matches(it) }

    private fun addresses(list: JSONArray?): List<String> =
        if (list == null) emptyList() else (0 until list.length()).map { list.optString(it).trim() }.filter { com.orion.emu.library.Downloader.acceptable(it) }
}
