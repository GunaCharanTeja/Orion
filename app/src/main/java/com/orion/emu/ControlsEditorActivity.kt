package com.orion.emu

import com.orion.emu.ui.GlassSlider
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.orion.emu.core.AppUtils
import com.orion.emu.inputcontrols.Binding
import com.orion.emu.inputcontrols.ControlElement
import com.orion.emu.inputcontrols.ControlsProfile
import com.orion.emu.inputcontrols.InputControlsManager
import com.orion.emu.ui.ActionPicker
import com.orion.emu.ui.Amber
import com.orion.emu.ui.AmberDeep
import com.orion.emu.ui.ChoiceDialog
import com.orion.emu.ui.Danger
import com.orion.emu.ui.Icons
import com.orion.emu.ui.Ink
import com.orion.emu.ui.InkFaint
import com.orion.emu.ui.OrionTheme
import com.orion.emu.ui.RoundButton
import com.orion.emu.ui.Segmented
import com.orion.emu.ui.SettingRow
import com.orion.emu.ui.SettingsGroup
import com.orion.emu.ui.TextDialog
import com.orion.emu.ui.Toggle
import com.orion.emu.ui.actionName
import com.orion.emu.ui.fadingEdges
import com.orion.emu.ui.glass
import com.orion.emu.ui.nightSky
import com.orion.emu.widget.InputControlsView
import kotlin.math.roundToInt

private val PanelBack = Color(0xF2121110)
private val PanelWidth = 320.dp
private val CardEdge = Color(0x26FFFFFF)
// the room the bar takes up at either end of the screen, with a little to spare
private val BarWidth = 340.dp
private val BarDepth = 72.dp

private fun typeName(type: ControlElement.Type) = when (type) {
    ControlElement.Type.BUTTON -> "Button"
    ControlElement.Type.D_PAD -> "D-pad"
    ControlElement.Type.RANGE_BUTTON -> "Row of keys"
    ControlElement.Type.STICK -> "Stick"
    ControlElement.Type.TRACKPAD -> "Trackpad"
}

private fun rangeName(range: ControlElement.Range) = when (range) {
    ControlElement.Range.FROM_A_TO_Z -> "Letters, A to Z"
    ControlElement.Range.FROM_0_TO_9 -> "Digits, 0 to 9"
    ControlElement.Range.FROM_F1_TO_F12 -> "F1 to F12"
    ControlElement.Range.FROM_NP0_TO_NP9 -> "Number pad, 0 to 9"
}

private val shapes = listOf(
    ControlElement.Shape.CIRCLE to "Round", ControlElement.Shape.SQUARE to "Small",
    ControlElement.Shape.RECT to "Wide", ControlElement.Shape.ROUND_RECT to "Pill",
)

/** Places the buttons, sticks and pads of one touch layout and says what each of them does. */
class ControlsEditorActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppUtils.hideSystemUI(this)
        val profile = InputControlsManager.loadProfile(this, ControlsProfile.getProfileFile(this, intent.getIntExtra("profile_id", 0)))
        if (profile == null) {
            finish()
            return
        }
        setContent { OrionTheme { Editor(profile) { finish() } } }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) AppUtils.hideSystemUI(this)
    }
}

@Composable
private fun Editor(profile: ControlsProfile, close: () -> Unit) {
    val context = LocalContext.current
    var selected by remember { mutableStateOf<ControlElement?>(null) }
    var setting by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    // rises with every change to the controls, which are not something Compose can watch
    var version by remember { mutableIntStateOf(0) }
    val view = remember {
        InputControlsView(context).apply {
            setEditMode(true)
            setOverlayOpacity(0.6f)
            this.profile = profile
        }
    }
    remember {
        view.setEditListener {
            selected = view.selectedElement
            dragging = view.isDragging
            if (selected == null) setting = false
            version++
        }
    }

    fun changed() {
        profile.save()
        view.invalidate()
        version++
    }

    fun delete() {
        view.removeElement()
        selected = null
        setting = false
        version++
    }

    BackHandler(setting) { setting = false }

    BoxWithConstraints(Modifier.fillMaxSize().nightSky()) {
        AndroidView({ view }, Modifier.fillMaxSize())

        val element = selected
        val panelWidth = minOf(PanelWidth, maxWidth * 0.44f)
        val density = LocalDensity.current
        val wide = with(density) { maxWidth.toPx() }
        val tall = with(density) { maxHeight.toPx() }
        // the bar goes to whichever end hides less: never over the chosen control if it can be helped, and as few others
        val barAtBottom = remember(version, selected, wide, tall) {
            with(density) {
                val half = BarWidth.toPx() / 2
                val deep = BarDepth.toPx()
                fun hidden(top: Float, bottom: Float) = profile.elements.sumOf { control ->
                    val box = control.boundingBox
                    val covered = box.right > wide / 2 - half && box.left < wide / 2 + half && box.bottom > top && box.top < bottom
                    val weight: Int = if (!covered) 0 else if (control == selected) 100 else 1
                    weight
                }
                profile.isElementsLoaded && hidden(tall - deep, tall) < hidden(0f, deep)
            }
        }
        // the card stands on the side that hides less of the chosen control, and across from it when neither hides any
        val cardOnLeft = remember(version, selected, wide) {
            val box = selected?.boundingBox ?: return@remember false
            val card = with(density) { panelWidth.toPx() }
            val onLeft = (minOf(box.right.toFloat(), card) - box.left).coerceAtLeast(0f)
            val onRight = (box.right - maxOf(box.left.toFloat(), wide - card)).coerceAtLeast(0f)
            if (onLeft != onRight) onLeft < onRight else box.centerX() > wide / 2
        }
        val place by animateFloatAsState(if (barAtBottom) 1f else -1f, spring(0.86f, Spring.StiffnessMediumLow), label = "bar")

        // while the card is open it carries the actions itself, and nothing else lies over the layout
        AnimatedVisibility(
            !dragging && !(setting && element != null), Modifier.align(BiasAlignment(0f, place)),
            enter = fadeIn(), exit = fadeOut(),
        ) {
            Column(Modifier.padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val hint: @Composable () -> Unit = {
                    if (element == null) Text(
                        "Drag a control to move it. Tap an empty spot, then + to add one there.",
                        Modifier.padding(vertical = 6.dp).glass(CircleShape, PanelBack).padding(horizontal = 14.dp, vertical = 6.dp),
                        color = InkFaint, style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (barAtBottom) hint()
                Row(
                    Modifier.glass(CircleShape, PanelBack).pointerInput(Unit) { detectTapGestures {} }.padding(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RoundButton(Icons.Back, "Done") { close() }
                    Text(
                        profile.name, Modifier.widthIn(min = 90.dp, max = 170.dp).padding(horizontal = 12.dp),
                        color = Ink, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    RoundButton(Icons.Plus, "Add a control", tint = Amber) {
                        view.addElement()
                        selected = view.selectedElement
                        version++
                    }
                    if (element != null) {
                        Spacer(Modifier.width(6.dp))
                        RoundButton(Icons.Sliders, "Set up this control") { setting = true }
                        Spacer(Modifier.width(6.dp))
                        RoundButton(Icons.Trash, "Delete this control", tint = Danger) { delete() }
                    }
                }
                if (!barAtBottom) hint()
            }
        }

        AnimatedVisibility(
            setting && element != null && !dragging, Modifier.align(if (cardOnLeft) Alignment.CenterStart else Alignment.CenterEnd),
            enter = slideInHorizontally { if (cardOnLeft) -it else it } + fadeIn(), exit = slideOutHorizontally { if (cardOnLeft) -it else it } + fadeOut(),
        ) {
            // kept while it slides away, after the selection is gone
            val shown = remember { mutableStateOf(element) }
            if (element != null) shown.value = element
            shown.value?.let { key(it) { Panel(view, it, panelWidth, version, ::changed, ::delete) { setting = false } } }
        }
    }
}

@Composable
private fun Panel(view: InputControlsView, element: ControlElement, width: Dp, version: Int, changed: () -> Unit, delete: () -> Unit, close: () -> Unit) {
    var kinds by remember { mutableStateOf(false) }
    var ranges by remember { mutableStateOf(false) }
    var labelling by remember { mutableStateOf(false) }
    var binding by remember { mutableStateOf<Pair<Int, String>?>(null) }
    var size by remember { mutableFloatStateOf(element.scale) }
    val type = element.type

    val shape = RoundedCornerShape(26.dp)
    Column(
        Modifier.padding(8.dp).width(width - 16.dp).clip(shape).background(PanelBack).border(1.dp, CardEdge, shape)
            .pointerInput(Unit) { detectTapGestures {} },
    ) {
    Row(Modifier.padding(start = 20.dp, end = 10.dp, top = 10.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(typeName(type), Modifier.weight(1f), color = Ink, style = MaterialTheme.typography.titleMedium)
        RoundButton(Icons.Trash, "Delete this control", size = 36.dp, tint = Danger, onClick = delete)
        Spacer(Modifier.width(8.dp))
        RoundButton(Icons.Close, "Close", size = 36.dp, onClick = close)
    }
    val scroll = rememberScrollState()
    Column(
        Modifier.weight(1f, fill = false).fadingEdges(scroll).verticalScroll(scroll).padding(start = 8.dp, end = 8.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SettingsGroup(null) {
            SettingRow("Kind", value = typeName(type), onClick = { kinds = true })
            Row(Modifier.padding(horizontal = 16.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Size", color = Ink, style = MaterialTheme.typography.bodyLarge)
                GlassSlider(
                    size, {
                        size = (it * 20).roundToInt() / 20f
                        element.scale = size
                        view.invalidate()
                    }, Modifier.weight(1f).padding(horizontal = 12.dp), range = 0.5f..1.5f, onDone = changed,
                )
                Text("${(size * 100).roundToInt()} %", color = InkFaint, style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (type == ControlElement.Type.BUTTON) {
            Segmented(shapes.map { it.second }, shapes.indexOfFirst { it.first == element.shape }, Modifier.fillMaxWidth()) {
                element.shape = shapes[it].first
                changed()
            }
            SettingsGroup("Does") {
                BindingRow("Press", element.getBindingAt(0)) { binding = 0 to "Press" }
                BindingRow("Together with", element.getBindingAt(1)) { binding = 1 to "Together with" }
                SettingRow("Stays pressed", detail = "Until it is tapped again", trailing = {
                    Toggle(element.isToggleSwitch) {
                        element.isToggleSwitch = it
                        changed()
                    }
                })
            }
            SettingsGroup("Looks") {
                SettingRow("Label", value = element.text.ifEmpty { "From what it does" }, onClick = { labelling = true })
            }
        } else if (type == ControlElement.Type.RANGE_BUTTON) {
            SettingsGroup("Keys") {
                SettingRow("Which", value = rangeName(element.range), onClick = { ranges = true })
                SettingRow("Shown at once", value = element.bindingCount.toString(), trailing = {
                    Row {
                        RoundButton(Icons.Minus, "One fewer", size = 34.dp) {
                            if (element.bindingCount > 3) {
                                element.bindingCount = element.bindingCount - 1
                                changed()
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        RoundButton(Icons.Plus, "One more", size = 34.dp) {
                            if (element.bindingCount < 8) {
                                element.bindingCount = element.bindingCount + 1
                                changed()
                            }
                        }
                    }
                })
            }
            Segmented(listOf("Across", "Down"), if (element.orientation.toInt() == 1) 1 else 0, Modifier.fillMaxWidth()) {
                element.orientation = it.toByte()
                changed()
            }
        } else {
            SettingsGroup("Does") {
                listOf("Up", "Right", "Down", "Left").forEachIndexed { at, way -> BindingRow(way, element.getBindingAt(at)) { binding = at to way } }
            }
        }
    }
    }

    if (kinds) ChoiceDialog("Kind", ControlElement.Type.values().map { it to typeName(it) }, type, { kinds = false }) {
        kinds = false
        if (it != type) {
            element.type = it
            changed()
        }
    }
    if (ranges) ChoiceDialog("Which keys", ControlElement.Range.values().map { it to rangeName(it) }, element.range, { ranges = false }) {
        ranges = false
        element.range = it
        changed()
    }
    if (labelling) TextDialog("Label", element.text, "Up to 8 letters", "Set", { labelling = false }, allowEmpty = true) {
        labelling = false
        element.text = it.take(8).uppercase()
        changed()
    }
    binding?.let { (at, way) ->
        ActionPicker(way, element.getBindingAt(at), { binding = null }) {
            binding = null
            element.setBindingAt(at, it)
            changed()
        }
    }
}

@Composable
private fun BindingRow(title: String, binding: Binding, onClick: () -> Unit) = SettingRow(title, value = actionName(binding), onClick = onClick)
