package com.soundroute.app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import rikka.shizuku.Shizuku

class SoundRouteApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Router.init(this)
        // Fires now if Shizuku is already up, and again whenever it (re)starts.
        Shizuku.addBinderReceivedListenerSticky { Router.connectIfPossible() }
        Shizuku.addRequestPermissionResultListener { _, _ -> Router.connectIfPossible() }
    }
}

/** Starting our process is enough: SoundRouteApp reconnects when Shizuku is up. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Router.init(context)
        Router.connectIfPossible()
    }
}
