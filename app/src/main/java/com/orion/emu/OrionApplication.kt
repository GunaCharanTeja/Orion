package com.orion.emu

import android.app.Application
import com.orion.emu.library.Reports

class OrionApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Reports.install(this)
    }
}
