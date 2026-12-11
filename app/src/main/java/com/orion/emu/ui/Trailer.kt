@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.orion.emu.ui

import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer

/** One game's trailer: starts silent behind the title and can be watched full screen with sound. */
@Stable
class Trailer(private val make: () -> ExoPlayer, private val url: String) {
    private var player: ExoPlayer? = null

    var started by mutableStateOf(false)
        private set
    /** A first picture has arrived, so the video can take the artwork's place. */
    var showing by mutableStateOf(false)
        private set
    var playing by mutableStateOf(false)
        private set
    var waiting by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var muted by mutableStateOf(true)
        private set
    var fullscreen by mutableStateOf(false)
        private set
    var aspect by mutableStateOf(16f / 9f)
        private set
    private var wanted = false

    fun start() {
        if (started) return resume()
        val p = make()
        player = p
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                showing = true
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }

            override fun onPlaybackStateChanged(state: Int) {
                waiting = state == Player.STATE_BUFFERING
            }

            override fun onVideoSizeChanged(size: VideoSize) {
                if (size.width > 0 && size.height > 0) aspect = size.width * size.pixelWidthHeightRatio / size.height
            }

            override fun onPlayerError(error: PlaybackException) {
                failed = true
                showing = false
                fullscreen = false
            }
        })
        // 720p is plenty for a phone and kind to a data plan
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setMaxVideoSize(1280, 720).build()
        p.repeatMode = Player.REPEAT_MODE_ONE
        p.setMediaItem(MediaItem.fromUri(url))
        sound(false)
        p.prepare()
        started = true
        resume()
    }

    private fun resume() {
        wanted = true
        player?.play()
    }

    fun toggle() {
        val p = player ?: return start()
        if (p.playWhenReady) {
            wanted = false
            p.pause()
        } else resume()
    }

    fun sound(on: Boolean) {
        muted = !on
        player?.let {
            // only a trailer that can be heard takes the sound from other apps
            it.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), on)
            it.volume = if (on) 1f else 0f
        }
    }

    fun watch() {
        if (failed) return
        start()
        sound(true)
        fullscreen = true
    }

    fun leaveFullscreen() {
        fullscreen = false
        sound(false)
    }

    fun background() {
        player?.pause()
    }

    fun foreground() {
        if (wanted) player?.play()
    }

    fun attach(view: TextureView) {
        player?.let { runCatching { it.setVideoTextureView(view) } }
    }

    fun detach(view: TextureView) {
        player?.let { runCatching { it.clearVideoTextureView(view) } }
    }

    fun release() {
        val current = player
        player = null
        current?.release()
    }
}

@Composable
fun rememberTrailer(url: String?): Trailer? {
    val context = LocalContext.current.applicationContext
    val trailer = remember(url) { url?.let { Trailer({ ExoPlayer.Builder(context).build() }, it) } }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(trailer, owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) trailer?.background()
            if (event == Lifecycle.Event.ON_RESUME) trailer?.foreground()
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            trailer?.release()
        }
    }
    return trailer
}

/** The moving picture, filling (cropping) or fitting its box. A texture view, so that it moves with transitions. */
@Composable
fun VideoSurface(trailer: Trailer, modifier: Modifier, fill: Boolean) {
    val alpha by animateFloatAsState(if (trailer.showing) 1f else 0f, tween(600), label = "video")
    BoxWithConstraints(modifier.clipToBounds().graphicsLayer { this.alpha = alpha }, contentAlignment = Alignment.Center) {
        val byWidth = maxWidth / trailer.aspect
        val width = if (fill) max(maxWidth, maxHeight * trailer.aspect) else if (byWidth <= maxHeight) maxWidth else maxHeight * trailer.aspect
        AndroidView(
            factory = { TextureView(it) },
            modifier = Modifier.requiredSize(width, width / trailer.aspect),
            update = { trailer.attach(it) },
            onRelease = { trailer.detach(it) },
        )
    }
}

@Composable
fun FullscreenTrailer(trailer: Trailer) {
    BackHandler { trailer.leaveFullscreen() }
    Box(Modifier.fillMaxSize().background(Color.Black).clickable(remember { MutableInteractionSource() }, indication = null) { trailer.toggle() }) {
        VideoSurface(trailer, Modifier.fillMaxSize(), fill = false)
        // until the first picture arrives the player may already call itself playing, so that counts as waiting too
        if (trailer.waiting || !trailer.showing) CircularProgressIndicator(Modifier.align(Alignment.Center).size(40.dp), color = Amber)
        else if (!trailer.playing) RoundButton(Icons.Play, "Play", Modifier.align(Alignment.Center), size = 72.dp) { trailer.toggle() }
        Row(Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RoundButton(if (trailer.muted) Icons.SoundOff else Icons.SoundOn, "Sound") { trailer.sound(trailer.muted) }
            RoundButton(Icons.Close, "Close") { trailer.leaveFullscreen() }
        }
    }
}
