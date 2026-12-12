package com.soundroute.app

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

/** App-side connection to the privileged RouterUserService running via Shizuku. */
object Router {
    enum class State { NOT_INSTALLED_OR_STOPPED, OLD_SHIZUKU, NEED_PERMISSION, READY }

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    private var service: IRouterService? = null
    private var binding = false

    var status: String = "Not connected"
        private set
    var onStatus: (() -> Unit)? = null

    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(app.packageName, RouterUserService::class.java.name))
            .daemon(true)
            .processNameSuffix("router")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            binding = false
            if (binder != null && binder.pingBinder()) {
                service = IRouterService.Stub.asInterface(binder)
                push()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binding = false
            service = null
            setStatus("Router stopped")
        }
    }

    fun init(context: Context) {
        app = context.applicationContext
    }

    fun state(): State = when {
        !Shizuku.pingBinder() -> State.NOT_INSTALLED_OR_STOPPED
        Shizuku.isPreV11() -> State.OLD_SHIZUKU
        Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> State.NEED_PERMISSION
        else -> State.READY
    }

    fun connectIfPossible() {
        if (state() != State.READY) { setStatus(describe(state())); return }
        if (service != null) { push(); return }
        if (binding) return
        binding = true
        setStatus("Starting router…")
        try {
            Shizuku.bindUserService(args, connection)
        } catch (t: Throwable) {
            binding = false
            setStatus("Could not start router: ${t.message}")
        }
    }

    /** Send the current rules to the router. */
    fun push() {
        val s = service ?: run { connectIfPossible(); return }
        val json = RulesStore.routerJson(app)
        io.execute {
            val result = try { s.applyRules(json) } catch (t: Throwable) { "Router error: ${t.message}" }
            setStatus(result)
        }
    }

    fun diagnostics(cb: (String) -> Unit) {
        val s = service
        if (s == null) { cb("Router not connected.\n$status\nShizuku: ${describe(state())}"); return }
        io.execute {
            val text = try { s.diagnostics() } catch (t: Throwable) { "diagnostics failed: ${t.message}" }
            main.post { cb(text) }
        }
    }

    fun setOffloadDisabled(disabled: Boolean, cb: (String) -> Unit) {
        val s = service ?: run { cb("Router not connected. Start Shizuku first."); return }
        io.execute {
            val text = try { s.setBtOffloadDisabled(disabled) } catch (t: Throwable) { "failed: ${t.message}" }
            main.post { cb(text) }
        }
    }

    fun shutdown() {
        try { Shizuku.unbindUserService(args, connection, true) } catch (_: Throwable) { }
        service = null
        binding = false
        setStatus("Router stopped")
    }

    fun describe(s: State) = when (s) {
        State.NOT_INSTALLED_OR_STOPPED -> "Shizuku is not running. Install Shizuku and start it, then come back."
        State.OLD_SHIZUKU -> "Your Shizuku is too old. Update it to v11 or newer."
        State.NEED_PERMISSION -> "Tap “Grant Shizuku access” to let SoundRoute control audio routing."
        State.READY -> "Shizuku ready"
    }

    private fun setStatus(s: String) = main.post {
        status = s
        onStatus?.invoke()
    }
}
