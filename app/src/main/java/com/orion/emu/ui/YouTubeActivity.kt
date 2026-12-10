package com.orion.emu.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.orion.emu.library.VideoLink

/**
 * A YouTube video in YouTube's own embedded player. It has a window of its own with nothing but plain views: inside the
 * library's blurred, animated screens a web page's video is heard but not seen. Nothing is drawn over the player; the
 * close button has a strip of its own.
 */
class YouTubeActivity : ComponentActivity() {

    private lateinit var page: LinearLayout
    private lateinit var strip: FrameLayout
    private var web: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // only an id that VideoLink accepts reaches the page
        val id = VideoLink.youTubeId(intent.getStringExtra(EXTRA_TRAILER)) ?: return finish()
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }

        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val close = TextView(this).apply {
            text = "✕"
            contentDescription = "Close"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundResource(com.orion.emu.R.drawable.round_close)
            setOnClickListener { finish() }
        }
        strip = FrameLayout(this).apply {
            setPadding(dp(14), dp(34), dp(14), dp(10))
            addView(close, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.END))
        }
        val player = player(this, id).also { web = it }
        page = LinearLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(player)
        }
        arrange(resources.configuration)
        setContentView(page)
    }

    /** Upright, the strip is above the player; on its side, beside it. The player itself is not rebuilt. */
    private fun arrange(configuration: Configuration) {
        val player = web ?: return
        val wide = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        page.removeView(strip)
        page.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        player.layoutParams = if (wide) LinearLayout.LayoutParams(0, MATCH_PARENT, 1f) else LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
        page.addView(strip, if (wide) page.childCount else 0, LinearLayout.LayoutParams(if (wide) WRAP_CONTENT else MATCH_PARENT, if (wide) MATCH_PARENT else WRAP_CONTENT))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::page.isInitialized) arrange(newConfig)
    }

    override fun onResume() {
        super.onResume()
        web?.onResume()
    }

    override fun onPause() {
        web?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        web?.let {
            page.removeView(it)
            it.destroy()
        }
        web = null
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun player(context: Context, id: String): WebView = WebView(context).apply {
        setBackgroundColor(Color.BLACK)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        webChromeClient = WebChromeClient()
        webViewClient = object : WebViewClient() {
            // links out of the player (the title, the logo) belong to the browser or the YouTube app
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                } catch (_: ActivityNotFoundException) {
                }
                return true
            }
        }
        // YouTube asks apps to name themselves as the referring page
        val origin = "https://$packageName"
        loadDataWithBaseURL(
            origin,
            """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <style>html,body{margin:0;height:100%;background:#000;display:flex;align-items:center;justify-content:center}
            iframe{border:0;width:100%;aspect-ratio:16/9;max-height:100%}</style></head><body>
            <iframe src="https://www.youtube.com/embed/$id?autoplay=1&playsinline=1&rel=0&fs=0&origin=$origin"
            referrerpolicy="strict-origin-when-cross-origin" allow="autoplay; encrypted-media"></iframe></body></html>""",
            "text/html", "utf-8", null,
        )
    }

    companion object {
        private const val EXTRA_TRAILER = "trailer"

        fun intent(context: Context, trailer: String): Intent = Intent(context, YouTubeActivity::class.java).putExtra(EXTRA_TRAILER, trailer)
    }
}
