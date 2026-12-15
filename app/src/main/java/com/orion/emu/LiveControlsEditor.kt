package com.orion.emu

import android.content.Context
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.ui.platform.ComposeView
import com.orion.emu.inputcontrols.ControlsProfile
import com.orion.emu.ui.OrionTheme
import com.orion.emu.widget.InputControlsView

/**
 * Holds the editor's bar and card over the game. A gesture that starts on one of them goes to them; every other gesture
 * goes straight to the layout, whole, without the editor being asked. That does not depend on how Compose treats a touch
 * that lands on nothing, and a drag that starts on the layout stays with it however far it goes.
 */
private class EditorHost(context: Context, private val layout: View) : FrameLayout(context) {
    val parts = HashMap<String, Rect>()
    private var toEditor = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val x = event.x.toInt()
            val y = event.y.toInt()
            toEditor = parts.values.any { it.contains(x, y) }
        }
        return if (toEditor) super.dispatchTouchEvent(event) else layout.dispatchTouchEvent(event)
    }
}

/**
 * The layout editor over a running game. The game keeps drawing behind it; the controls the game plays with are the
 * ones being edited, so that a change is seen, and tried, at once. What was shown before is shown again when it ends.
 */
object LiveControlsEditor {
    /** Opens the editor over [root]; [done] runs when it is closed. */
    @JvmStatic
    fun show(activity: AppCompatActivity, root: ViewGroup, view: InputControlsView, profile: ControlsProfile, done: Runnable) {
        val wasShown = view.isShowTouchscreenControls
        val wasVisibility = view.visibility
        // nothing a finger or a controller holds is left pressed in the game while the controls are being moved
        view.releaseHeld()
        view.setShowTouchscreenControls(true)
        view.visibility = View.VISIBLE
        view.setEditMode(true)

        val host = EditorHost(activity, view)
        val compose = ComposeView(activity)
        host.addView(compose, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        var closed = false
        val close = {
            if (!closed) {
                closed = true
                root.removeView(host)
                view.setEditListener(null)
                view.setEditMode(false)
                view.setShowTouchscreenControls(wasShown)
                view.visibility = wasVisibility
                view.invalidate()
                done.run()
            }
        }
        compose.setContent {
            OrionTheme {
                ControlsEditorBody(view, profile, true, close) { part, at -> if (at != null) host.parts[part] = at else host.parts.remove(part) }
            }
        }
        root.addView(host, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }
}
