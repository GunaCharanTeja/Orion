package com.orion.emu.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.orion.emu.i18n.Text

@Composable
fun CustomSizeDialog(native: Pair<Int, Int>, initial: String, close: () -> Unit, onSave: (String) -> Unit) {
    val (nativeW, nativeH) = native
    val parts = initial.split('x')
    var width by remember { mutableStateOf(parts.getOrNull(0).orEmpty()) }
    var height by remember { mutableStateOf(parts.getOrNull(1).orEmpty()) }
    val examples = remember(native) {
        listOf(640 to 360, 854 to 480, 1280 to 720, 1600 to 900, 1920 to 1080, native)
            .filter { it.second <= nativeH }
            .distinct()
    }
    var example by remember { mutableStateOf(0) }

    val w = width.toIntOrNull()
    val h = height.toIntOrNull()
    val valid = w != null && h != null && w in 160..8192 && h in 120..8192
    var fracW = 0.0
    var fracH = 0.0
    if (w != null && h != null && valid) {
        val scale = minOf(nativeW.toDouble() / w, nativeH.toDouble() / h)
        fracW = (w * scale / nativeW).coerceAtMost(1.0)
        fracH = (h * scale / nativeH).coerceAtMost(1.0)
    }

    GlassDialog("Custom size", close, actions = {
        ButtonRow {
            GlassButton("Cancel") { close() }
            GlassButton("Next example") {
                example = (example + 1) % examples.size
                width = examples[example].first.toString()
                height = examples[example].second.toString()
            }
            GlassButton("Save", tint = Amber) {
                if (w != null && h != null && valid) onSave("${w}x${h}")
            }
        }
    }) {
        Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.fillMaxWidth().height(150.dp), contentAlignment = Alignment.Center) {
                Box(
                    Modifier.aspectRatio(nativeW.toFloat() / nativeH).fillMaxHeight().border(1.dp, InkSoft, RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.fillMaxWidth(fracW.toFloat()).fillMaxHeight(fracH.toFloat())
                            .background(Amber.copy(alpha = 0.55f), RoundedCornerShape(3.dp)),
                    )
                }
            }
            Text(
                if (w != null && h != null && valid) "Aspect ratio ${ratioText(w, h)}" else "Type a width and height, like 1280 × 720",
                Modifier.padding(start = 6.dp),
                color = if (valid) InkSoft else Danger,
                style = MaterialTheme.typography.bodySmall,
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    GlassField(width, { width = it.filter(Char::isDigit).take(4) }, "1280", onDone = {})
                }
                Text("×", Modifier.padding(horizontal = 12.dp), color = InkSoft, style = MaterialTheme.typography.titleMedium)
                Box(Modifier.weight(1f)) {
                    GlassField(height, { height = it.filter(Char::isDigit).take(4) }, "720", onDone = {})
                }
            }
            val shown = examples[example]
            Text(
                "Example: ${shown.first} × ${shown.second} (${shown.second}p)",
                Modifier.padding(start = 6.dp),
                color = InkSoft,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private fun ratioText(w: Int, h: Int): String {
    var a = w
    var b = h
    while (b != 0) {
        val t = a % b
        a = b
        b = t
    }
    val rw = w / a
    val rh = h / a
    return if (rw <= 99 && rh <= 99) "$rw:$rh" else String.format(java.util.Locale.US, "%.2f:1", w.toDouble() / h)
}
