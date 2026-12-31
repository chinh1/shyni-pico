package com.shynivr.pico

import android.app.Application
import com.shynivr.pico.data.PrefsStore

class ShyniVrApp : Application() {
    override fun onCreate() {
        super.onCreate()
        PrefsStore.init(this)
    }
}
