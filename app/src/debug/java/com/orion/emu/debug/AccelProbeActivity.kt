package com.orion.emu.debug

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

/** Shows what the probe found and keeps it in cache/accel_probe.txt. Debug builds only. */
class AccelProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val view = TextView(this).apply {
            text = "Probing…"
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setPadding(24, 96, 24, 24)
        }
        setContentView(ScrollView(this).apply { addView(view) })
        // off the main thread: a neural networks driver may take its time
        Thread {
            val test = (try { AccelProbe.selfTest() } catch (t: Throwable) { "Self-test failed: $t" })
            runCatching { File(cacheDir, "accel_probe.txt").writeText(test) }
            runOnUiThread { view.text = test }
            val report = test + "\n" + (try { AccelProbe.run() } catch (t: Throwable) { "Probe failed: $t" })
            runCatching { File(cacheDir, "accel_probe.txt").writeText(report) }
            runOnUiThread { view.text = report }
            Log.i("AccelProbe", "== done ==")      // the phone scripts (tools/fgrig/phone) wait for this line
        }.start()
    }
}
