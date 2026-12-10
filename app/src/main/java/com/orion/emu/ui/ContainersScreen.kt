package com.orion.emu.ui

import com.orion.emu.library.wineName
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.orion.emu.library.ContainerRow

private enum class Action { MENU, RENAME, DELETE }

@Composable
fun ContainersScreen(model: LibraryViewModel, host: Host, landscape: Boolean) {
    var target by remember { mutableStateOf<ContainerRow?>(null) }
    var action by remember { mutableStateOf(Action.MENU) }
    var creating by remember { mutableStateOf(false) }
    var byHand by remember { mutableStateOf(false) }
    val suggested = "Orion ${(model.containers.maxOfOrNull { it.id } ?: 0) + 1}"

    val grid = rememberLazyGridState()
    val safe = WindowInsets.safeDrawing.asPaddingValues()
    val direction = LocalLayoutDirection.current
    val page = PaddingValues(
        start = safe.calculateStartPadding(direction) + 16.dp, end = safe.calculateEndPadding(direction) + 16.dp,
        top = safe.calculateTopPadding() + 10.dp, bottom = safe.calculateBottomPadding() + 16.dp,
    )

    PinnedPage(
        page, scrolled = { grid.canScrollBackward },
        header = {
            ScreenTitle("Containers", "Separate Wine setups", onBack = { model.back() }) {
                RoundButton(Icons.Plus, "New container", tint = Amber) { creating = true }
            }
        },
    ) { inner ->
    LazyVerticalGrid(
        GridCells.Adaptive(320.dp), Modifier.fillMaxSize(), state = grid, contentPadding = inner,
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (model.containers.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            Empty("No containers yet", "Orion creates one by itself when you add your first game.", "New container") { creating = true }
        }
        items(model.containers, key = { it.id }) { row ->
            Column(Modifier.animateItem().fillMaxWidth().glass(RoundedCornerShape(26.dp)).padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(46.dp).clip(CircleShape).background(AccentBrush), contentAlignment = Alignment.Center) {
                        Icon(Icons.Box, null, Modifier.size(25.dp), tint = OnAmber)
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(row.name, color = Ink, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                        Text(containerSummary(row), color = InkSoft, style = MaterialTheme.typography.bodySmall)
                        Text(wineName(row.wine), color = InkFaint, style = MaterialTheme.typography.labelSmall)
                        if (row.isDefault) Chip("New games go here", Modifier.padding(top = 6.dp))
                    }
                    RoundButton(Icons.More, "More for ${row.name}", size = 38.dp) {
                        target = row
                        action = Action.MENU
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    GlassButton("Desktop", icon = Icons.Play) { model.library.openDesktop(host.activity, row.id) }
                    GlassButton("Settings", Modifier.padStart(row.id == model.containers.firstOrNull()?.id), icon = Icons.Gear) { model.open(Screen.Configure(row.id)) }
                }
            }
        }
    }
    }

    if (creating) {
        GlassDialog("New container", { creating = false }) {
            SettingRow("Ready to play", detail = "Made with Orion's usual settings", onClick = {
                creating = false
                model.createContainer(suggested)
            }, icon = Icons.Bolt)
            SettingRow("Set up by hand", detail = "Name it, then choose every setting", onClick = {
                creating = false
                byHand = true
            }, icon = Icons.Sliders)
        }
    }

    if (byHand) NewByHand(model, suggested) { byHand = false }

    val row = target ?: return
    val close = { target = null }
    when (action) {
        Action.MENU -> GlassDialog(row.name, close) {
            SettingRow("Rename", onClick = { action = Action.RENAME }, icon = Icons.Pencil)
            SettingRow("Duplicate", detail = "A copy with the same files and settings", onClick = {
                close()
                model.duplicateContainer(row.id)
            }, icon = Icons.Copy)
            if (!row.isDefault) SettingRow("Use for new games", detail = "What \"Automatic\" means", onClick = {
                close()
                model.makeDefault(row.id)
            }, icon = Icons.Outline)
            SettingRow("Delete", onClick = { action = Action.DELETE }, icon = Icons.Trash)
        }
        Action.RENAME -> TextDialog("Rename", row.name, "Name", "Rename", close) {
            close()
            model.renameContainer(row.id, it)
        }
        Action.DELETE -> GlassDialog(
            "Delete ${row.name}?", close,
            actions = {
                ButtonRow {
                    GlassButton("Cancel", onClick = close)
                    GlassButton(if (row.games > 0) "Delete with its games" else "Delete", tint = Danger) {
                        close()
                        model.deleteContainer(row.id, null)
                    }
                }
            },
        ) {
            Text(
                "Its Wine files, everything on its drive C and the saves kept inside it are deleted for good. That includes games moved or installed there.",
                Modifier.padding(horizontal = 6.dp), color = InkSoft,
            )
            Spacer(Modifier.height(14.dp))
            val others = model.containers.filter { it.id != row.id }
            if (row.games > 0) {
                Text("It holds ${if (row.games == 1) "1 game" else "${row.games} games"}.", Modifier.padding(horizontal = 6.dp), color = Ink)
                others.forEach { other ->
                    SettingRow("Delete, and move the games to ${other.name}", onClick = {
                        close()
                        model.deleteContainer(row.id, other.id)
                    }, icon = Icons.Move)
                }
            }
        }
    }
}

/** A name, and the Wine it is made with where there is more than one. */
@Composable
private fun NewByHand(model: LibraryViewModel, suggested: String, onDismiss: () -> Unit) {
    val versions by produceState(emptyList<String>()) { value = withContext(Dispatchers.IO) { model.library.wineVersions() } }
    var name by remember { mutableStateOf(suggested) }
    var chosen by remember { mutableStateOf<String?>(null) }
    val wine = chosen ?: versions.firstOrNull()
    GlassDialog(
        "New container", onDismiss,
        actions = {
            ButtonRow {
                GlassButton("Cancel", onClick = onDismiss)
                AccentButton("Create", enabled = wine != null && name.isNotBlank()) {
                    onDismiss()
                    model.createByHand(name, wine!!)
                }
            }
        },
    ) {
        GlassField(name, { name = it }, "Name")
        if (versions.size > 1) {
            Spacer(Modifier.height(10.dp))
            versions.forEach { SettingRow(wineName(it), onClick = { chosen = it }, trailing = { Tick(it == wine) }, mark = wineMark(it)) }
        } else if (wine != null) Text(wineName(wine), Modifier.padding(start = 6.dp, top = 10.dp), color = InkFaint, style = MaterialTheme.typography.bodySmall)
    }
}
