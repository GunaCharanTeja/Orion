package com.orion.emu.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.orion.emu.library.Connection
import com.orion.emu.library.Link
import kotlinx.coroutines.delay

private const val NO_NETWORK = "No internet connection"
private const val NO_INTERNET = "This network has no internet"

/** What is wrong with the connection, in a few words; null while the internet is there. */
@Composable
fun missingLink(): String? {
    val context = LocalContext.current
    val link by remember { Connection.watch(context) }.collectAsState()
    val missing by produceState(if (link == Link.NONE) NO_NETWORK else null, link) {
        value = when (link) {
            Link.ONLINE -> null
            Link.NONE -> NO_NETWORK
            // a network that has only just come up is given time to prove itself
            Link.UNPROVEN -> {
                delay(6000)
                NO_INTERNET
            }
        }
    }
    return missing
}

/** Says what here needs the internet, and leads to the phone's network settings. */
@Composable
fun OfflineCard(title: String, needs: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    SettingsGroup(null, modifier) { SettingRow(title, detail = needs, icon = Icons.NoNetwork, onClick = { openNetworkSettings(context) }) }
}

/** [OfflineCard] for a page that is not a list: it comes and goes with the connection. */
@Composable
fun OfflineNotice(needs: String, modifier: Modifier = Modifier) {
    val missing = missingLink()
    var last by remember { mutableStateOf("") }
    if (missing != null) last = missing
    AnimatedVisibility(missing != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        OfflineCard(last, needs, modifier)
    }
}

/** Runs [act] when the internet comes back while this is on the screen. */
@Composable
fun OnReconnect(act: () -> Unit) {
    val missing = missingLink() != null
    var was by remember { mutableStateOf(missing) }
    val latest by rememberUpdatedState(act)
    LaunchedEffect(missing) {
        if (was && !missing) latest()
        was = missing
    }
}

/** Tells of the connection going and coming, wherever one is in the app. */
@Composable
fun ConnectionWatch(model: LibraryViewModel) {
    val missing = missingLink()
    var told by remember { mutableStateOf(false) }
    LaunchedEffect(missing) {
        if (missing != null) {
            // a moment between two networks is not worth a word
            delay(1500)
            model.message = missing
            told = true
        } else if (told) {
            model.message = "Back online"
            told = false
        }
    }
    OnReconnect { model.cameOnline() }
}

private fun openNetworkSettings(context: Context) {
    val action = if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIRELESS_SETTINGS
    runCatching { context.startActivity(Intent(action)) }
}
