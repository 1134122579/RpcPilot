package io.github.rpcpilot.ui

import android.app.Application
import android.content.Context

class PilotApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        appContext = applicationContext
    }

    companion object {
        const val PREFERENCES_KEY = "rpcpilot"
        @JvmStatic
        @Volatile
        var appContext: Context? = null
    }
}
