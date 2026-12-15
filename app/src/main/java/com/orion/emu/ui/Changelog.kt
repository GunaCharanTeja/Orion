package com.orion.emu.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/** One line of a changelog: a heading, or a change that may open with a short lead-in ("Steam: ..."). */
sealed interface ChangeLine {
    data class Heading(val text: String) : ChangeLine
    data class Change(val lead: String?, val text: String) : ChangeLine
}

/** The longest opening that is read as a lead-in rather than the start of a sentence. */
private const val LEAD_MOST_WORDS = 4
private const val LEAD_MOST_CHARS = 32

/**
 * A changelog as it is written ("## Heading", "- a change", an optional "Lead: rest"), in lines to lay out. Blank
 * lines go; a line that is neither a heading nor a bullet is kept as a change of its own.
 */
fun parseChangelog(text: String): List<ChangeLine> = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
    when {
        line.startsWith("#") -> ChangeLine.Heading(line.trimStart('#').trim())
        else -> {
            val body = line.removePrefix("-").removePrefix("*").removePrefix("•").trim()
            val colon = body.indexOf(": ")
            val lead = if (colon in 1..LEAD_MOST_CHARS) body.substring(0, colon) else null
            if (lead != null && lead.split(' ').size <= LEAD_MOST_WORDS) ChangeLine.Change(lead, body.substring(colon + 2).trim()) else ChangeLine.Change(null, body)
        }
    }
}.toList()

/** What changed, as a list: a dot for each change, its lead-in in bold, space between them. */
@Composable
fun Changelog(text: String, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (line in parseChangelog(text)) when (line) {
            is ChangeLine.Heading -> Text(line.text, Modifier.padding(top = 4.dp), color = Amber, style = MaterialTheme.typography.titleSmall)
            is ChangeLine.Change -> Row(verticalAlignment = Alignment.Top) {
                Box(Modifier.padding(top = 8.dp).size(5.dp).background(Amber, CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(
                    buildAnnotatedString {
                        if (line.lead != null) withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = AmberLight)) { append(line.lead + ": ") }
                        append(line.text)
                    },
                    color = Ink, style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}
