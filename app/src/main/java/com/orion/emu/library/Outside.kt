package com.orion.emu.library

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import com.orion.emu.R
import com.orion.emu.container.ContainerManager
import com.orion.emu.core.FileUtils
import com.orion.emu.ui.LibraryActivity
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** What a container takes up on the phone, in bytes. */
data class Footprint(val drive: Long, val cache: Long)

/** The ways into Orion's games from outside it, and what its containers take up. */
class Outside(context: Context) {

    private val app = context.applicationContext
    private val shortcuts get() = app.getSystemService(ShortcutManager::class.java)

    // ---------------------------------------------------------------- home screen

    val canPin get() = shortcuts?.isRequestPinShortcutSupported == true

    // the shortcut names the game, not its file: it still works after the game is renamed or moved
    private fun shortcut(game: Game): ShortcutInfo = ShortcutInfo.Builder(app, game.id)
        .setShortLabel(game.name)
        .setLongLabel(game.name)
        .setIcon(picture(game))
        .setIntent(Intent(app, LibraryActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(LibraryActivity.EXTRA_PLAY, game.id))
        .build()

    private fun picture(game: Game): Icon {
        val cover = game.cover?.file
        if (cover != null) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(cover.path, bounds)
            val options = BitmapFactory.Options().apply { inSampleSize = (minOf(bounds.outWidth, bounds.outHeight) / ICON).coerceAtLeast(1) }
            BitmapFactory.decodeFile(cover.path, options)?.let { whole ->
                val side = minOf(whole.width, whole.height)
                // covers are tall and their titles sit at the top
                val square = Bitmap.createBitmap(whole, (whole.width - side) / 2, 0, side, side)
                return Icon.createWithBitmap(Bitmap.createScaledBitmap(square, ICON, ICON, true))
            }
        }
        return Icon.createWithResource(app, R.mipmap.ic_launcher)
    }

    /** Asks Android to put the game on the home screen; Android asks the user. */
    fun pin(game: Game) {
        if (!canPin) throw IOException("This home screen does not take shortcuts")
        shortcuts.requestPinShortcut(shortcut(game), null)
    }

    /** Brings a pinned shortcut up to date, as after a new name. */
    fun refresh(game: Game) {
        runCatching { if (shortcuts.pinnedShortcuts.any { it.id == game.id }) shortcuts.updateShortcuts(listOf(shortcut(game))) }
    }

    fun forget(gameId: String) {
        runCatching { shortcuts.disableShortcuts(listOf(gameId), "The game is no longer in Orion") }
    }

    // ---------------------------------------------------------------- front ends

    /** Writes the game's shortcut file, with its container, where front ends look; returns the file. */
    fun export(game: Game): File {
        val folder = File(OrionFolder(app).path(), "Shortcuts")
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("The folder ${folder.path} could not be made")
        val target = File(folder, game.shortcut.name)
        val lines = game.shortcut.readLines().filterNot { it.startsWith("container_id:") }
        target.writeText((lines + "container_id:${game.containerId}").joinToString("\n", postfix = "\n"))
        return target
    }

    // ---------------------------------------------------------------- storage

    private fun container(id: Int) = ContainerManager(app).getContainerById(id) ?: throw IOException("That container is gone")

    fun footprint(containerId: Int): Footprint {
        val root = container(containerId).rootDir
        return Footprint(size(File(root, ".wine/drive_c")), size(File(root, ".cache")))
    }

    fun clearCache(containerId: Int) {
        val container = container(containerId)
        FileUtils.clear(File(container.rootDir, ".cache"))
        // the desktop's picture is kept in the cache: it is drawn again
        container.putExtra("desktopTheme", null)
        container.saveData()
    }

    // links lead out of the container, to the phone's folders: they are not followed
    private fun size(folder: File): Long {
        if (!folder.isDirectory) return 0
        var total = 0L
        Files.walkFileTree(folder.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                if (attributes.isRegularFile) total += attributes.size()
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, error: IOException) = FileVisitResult.CONTINUE
        })
        return total
    }

    private companion object {
        const val ICON = 192
    }
}
