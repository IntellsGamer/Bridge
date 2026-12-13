package dev.idebugger.bridge

import android.app.Application

/**
 * 2.3.39: the Application class exists for one reason — install
 * the crash logger before anything else runs, so every crash on
 * every thread is recorded for Settings > Diagnostics. Installing
 * in MainActivity would miss crashes in the transfer service and
 * anything that runs before the activity starts.
 */
class BridgeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
    }
}
