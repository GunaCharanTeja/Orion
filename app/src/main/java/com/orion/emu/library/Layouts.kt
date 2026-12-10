package com.orion.emu.library

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import androidx.preference.PreferenceManager
import com.orion.emu.core.FileUtils
import com.orion.emu.inputcontrols.Binding
import com.orion.emu.inputcontrols.ControlsProfile
import com.orion.emu.inputcontrols.ExternalController
import com.orion.emu.inputcontrols.ExternalControllerBinding
import com.orion.emu.inputcontrols.InputControlsManager
import com.orion.emu.widget.InputControlsView
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A touch layout and how many buttons, sticks and pads are on it. */
data class Layout(val id: Int, val name: String, val pieces: Int)

/** A controller a layout knows about, or one that is connected now. */
data class Pad(val id: String, val name: String, val bindings: Int, val connected: Boolean)

/** What one input of a controller is made to do: a key code, or one of the stick directions below zero. */
data class Bound(val input: Int, val binding: Binding)

/** The touch layouts, and what each says about physical controllers. */
class Layouts(context: Context) {

    private val app = context.applicationContext
    private val preferences get() = PreferenceManager.getDefaultSharedPreferences(app)

    // read from the files every time: the editors change them behind our back
    private fun manager() = InputControlsManager(app).also { it.profiles }

    private fun profile(manager: InputControlsManager, id: Int): ControlsProfile = manager.getProfile(id) ?: throw IOException("That layout is gone")

    private fun data(id: Int): JSONObject? = runCatching { JSONObject(FileUtils.readString(ControlsProfile.getProfileFile(app, id))) }.getOrNull()

    fun list(): List<Layout> = manager().profiles.map { Layout(it.id, it.name, data(it.id)?.optJSONArray("elements")?.length() ?: 0) }

    /** How strongly the buttons are drawn over a game, 0 to 1. */
    var opacity: Float
        get() = preferences.getFloat("overlay_opacity", InputControlsView.DEFAULT_OVERLAY_OPACITY)
        set(value) = preferences.edit().putFloat("overlay_opacity", value).apply()

    private fun freeName(manager: InputControlsManager, wanted: String, but: Int = 0): String {
        val taken = manager.profiles.filter { it.id != but }.map { it.name }.toSet()
        return if (wanted !in taken) wanted else generateSequence(2) { it + 1 }.map { "$wanted $it" }.first { it !in taken }
    }

    fun create(name: String): Int = manager().let { it.createProfile(freeName(it, name)).id }

    fun rename(id: Int, name: String) {
        val manager = manager()
        val profile = profile(manager, id)
        profile.name = freeName(manager, name, id)
        profile.save()
    }

    fun duplicate(id: Int): Int = manager().let { it.duplicateProfile(profile(it, id)).id }

    fun remove(id: Int) {
        val manager = manager()
        manager.removeProfile(profile(manager, id))
    }

    /** Writes a layout into Orion's folder; returns the file. */
    fun export(id: Int): File {
        val name = profile(manager(), id).name.replace('/', '-')
        val target = File(OrionFolder(app).path(), "profiles/$name.icp")
        target.parentFile?.mkdirs()
        FileUtils.copy(ControlsProfile.getProfileFile(app, id), target)
        if (!target.isFile) throw IOException("The layout could not be written to ${target.parent}")
        MediaScannerConnection.scanFile(app, arrayOf(target.absolutePath), null, null)
        return target
    }

    fun import(source: Uri): Int {
        val text = app.contentResolver.openInputStream(source)?.use { it.bufferedReader().readText() } ?: throw IOException("The file cannot be read")
        return add(text)
    }

    private fun add(text: String): Int {
        val data = try {
            JSONObject(text)
        } catch (e: JSONException) {
            throw IOException("That is not a touch layout")
        }
        if (data.optString("name").isBlank() || data.optJSONArray("elements") == null) throw IOException("That is not a touch layout")
        val manager = manager()
        // a layout of the same name stays: the new one is numbered
        data.put("name", freeName(manager, data.getString("name")))
        if (!data.has("cursorSpeed")) data.put("cursorSpeed", 1.0)
        return manager.importProfile(data)?.id ?: throw IOException("That is not a touch layout")
    }

    /** The names of the layouts others have made for particular games. */
    fun readyMade(): List<String> = fetch("index.txt").lines().map { it.trim() }.filter { it.endsWith(".icp") && '/' !in it && '\\' !in it }

    fun addReadyMade(name: String): Int = add(fetch(name))

    private fun fetch(file: String): String {
        val connection = URL(READY_MADE + Uri.encode(file)).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        try {
            if (connection.responseCode != 200) throw IOException("The list of layouts could not be read")
            return connection.inputStream.use { it.bufferedReader().readText() }
        } finally {
            connection.disconnect()
        }
    }

    fun controllers(id: Int): List<Pad> {
        val saved = profile(manager(), id).loadControllers()
        val connected = ExternalController.getControllers()
        return (saved + connected.filter { it !in saved }).map { Pad(it.id, it.name, it.controllerBindingCount, it.isConnected) }
    }

    private fun saved(profile: ControlsProfile, controller: String) = profile.loadControllers().firstOrNull { it.id == controller }

    fun bindings(id: Int, controller: String): List<Bound> {
        val saved = saved(profile(manager(), id), controller) ?: return emptyList()
        return (0 until saved.controllerBindingCount).map { saved.getControllerBindingAt(it) }.map { Bound(it.keyCode, it.binding) }
    }

    fun saveBindings(id: Int, controller: String, name: String, bindings: List<Bound>) {
        val profile = profile(manager(), id)
        val changed = ExternalController()
        changed.id = controller
        changed.name = name
        bindings.forEach { bound ->
            changed.addControllerBinding(ExternalControllerBinding().apply {
                setKeyCode(bound.input)
                binding = bound.binding
            })
        }
        // a controller without bindings is left out of the file
        profile.putController(changed)
        profile.save()
    }

    fun forgetController(id: Int, controller: String) {
        val profile = profile(manager(), id)
        saved(profile, controller)?.let {
            profile.removeController(it)
            profile.save()
        }
    }

    private companion object {
        const val READY_MADE = "https://raw.githubusercontent.com/brunodev85/winlator/main/input_controls/"
    }
}
