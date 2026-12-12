package com.soundroute.app

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import org.json.JSONArray
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Runs inside a process started by Shizuku (as the shell user, or root).
 * The shell user holds MODIFY_AUDIO_ROUTING, which lets it register a dynamic
 * AudioPolicy whose mixes send specific app UIDs to specific output devices.
 * This is the same mechanism Samsung's "Separate app sound" uses.
 */
class RouterUserService : IRouterService.Stub {

    private var context: Context? = null
    private var audioManager: AudioManager? = null
    private var handler: Handler? = null
    private var policy: Any? = null
    private var rulesJson = "[]"
    @Volatile private var lastStatus = "Starting"

    private val reapply = Runnable { synchronized(this) { applyInternal() } }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = schedule()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = schedule()
    }

    constructor() : super() {
        setup(null)
    }

    // Shizuku 13+ passes a Context when this constructor exists.
    constructor(context: Context) : super() {
        setup(context)
    }

    private fun setup(given: Context?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try { HiddenApiBypass.addHiddenApiExemptions("") } catch (t: Throwable) { Log.w(TAG, "bypass", t) }
        }
        val thread = HandlerThread("SoundRouteRouter").apply { start() }
        handler = Handler(thread.looper)
        try {
            val ctx = resolveContext(given) ?: error("No context available")
            context = ctx
            val am = ctx.getSystemService(AudioManager::class.java) ?: error("No AudioManager")
            audioManager = am
            am.registerAudioDeviceCallback(deviceCallback, handler)
            lastStatus = "Ready (uid ${Process.myUid()})"
        } catch (t: Throwable) {
            Log.e(TAG, "setup failed", t)
            lastStatus = "Router failed to start: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun systemContext(): Context? = try {
        val at = Class.forName("android.app.ActivityThread")
        val current = at.getMethod("currentActivityThread").invoke(null)
            ?: run {
                if (Looper.myLooper() == null) Looper.prepare()
                at.getMethod("systemMain").invoke(null)
            }
        at.getMethod("getSystemContext").invoke(current) as Context
    } catch (t: Throwable) {
        Log.w(TAG, "system context", t); null
    }

    /** A context whose package matches our uid, so attribution checks pass. */
    private fun resolveContext(given: Context?): Context? {
        val base = given ?: systemContext() ?: return null
        return when (Process.myUid()) {
            SHELL_UID -> try { base.createPackageContext("com.android.shell", 0) } catch (t: Throwable) { base }
            ROOT_UID -> systemContext() ?: base
            else -> base
        }
    }

    private fun schedule() {
        val h = handler ?: return
        h.removeCallbacks(reapply)
        h.postDelayed(reapply, 800)
    }

    override fun applyRules(json: String): String = synchronized(this) {
        rulesJson = json
        applyInternal()
        lastStatus
    }

    override fun status(): String = lastStatus

    override fun destroy() {
        synchronized(this) { unregister() }
        System.exit(0)
    }

    // ---- routing -----------------------------------------------------------

    private fun applyInternal() {
        val am = audioManager ?: return
        val ctx = context ?: return
        try {
            val rules = JSONArray(rulesJson)
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val groups = LinkedHashMap<Int, Pair<AudioDeviceInfo, MutableList<Int>>>()
            val lines = mutableListOf<String>()

            for (i in 0 until rules.length()) {
                val r = rules.getJSONObject(i)
                val label = r.optString("label")
                val target = r.optString("name")
                val device = outputs.firstOrNull {
                    matches(it, r.optString("type"), r.optString("address"), target)
                }
                if (device == null) {
                    lines += "• $label → $target  (not connected, using normal output)"
                } else {
                    groups.getOrPut(device.id) { device to mutableListOf() }.second += r.getInt("uid")
                    lines += "• $label → $target  ✓"
                }
            }

            unregister()
            if (groups.isNotEmpty()) {
                val code = register(ctx, am, groups.values.toList())
                if (code != 0) lines.add(0, "⚠ Android rejected the routing policy (code $code)")
            }
            lastStatus = if (lines.isEmpty()) "No active rules" else lines.joinToString("\n")
        } catch (t: Throwable) {
            Log.e(TAG, "apply failed", t)
            val cause = (t.cause ?: t)
            lastStatus = "⚠ Routing error: ${cause.javaClass.simpleName}: ${cause.message}"
        }
    }

    private fun matches(d: AudioDeviceInfo, type: String, address: String, name: String): Boolean =
        when (type) {
            "speaker" -> d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            "wired" -> d.type in WIRED_TYPES
            "bt" -> d.type in BT_TYPES && (
                (address.isNotEmpty() && d.address.equals(address, ignoreCase = true)) ||
                    (name.isNotEmpty() && d.productName?.toString().equals(name, ignoreCase = true))
                )
            else -> false
        }

    private fun register(ctx: Context, am: AudioManager, groups: List<Pair<AudioDeviceInfo, List<Int>>>): Int {
        val ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
        val policyBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val policyCls = Class.forName("android.media.audiopolicy.AudioPolicy")

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(48000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()

        val policyBuilder = policyBuilderCls.getConstructor(Context::class.java).newInstance(ctx)
        try {
            policyBuilderCls.getMethod("setLooper", Looper::class.java).invoke(policyBuilder, handler!!.looper)
        } catch (_: Throwable) { }

        for ((device, uids) in groups) {
            val rb = ruleBuilderCls.getConstructor().newInstance()
            val addRule = ruleBuilderCls.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
            for (uid in uids.distinct()) addRule.invoke(rb, RULE_MATCH_UID, uid)
            val rule = ruleBuilderCls.getMethod("build").invoke(rb)

            val mb = mixBuilderCls.getConstructor(ruleCls).newInstance(rule)
            mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(mb, format)
            mixBuilderCls.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mb, ROUTE_FLAG_RENDER)
            mixBuilderCls.getMethod("setDevice", AudioDeviceInfo::class.java).invoke(mb, device)
            val mix = mixBuilderCls.getMethod("build").invoke(mb)

            policyBuilderCls.getMethod("addMix", mixCls).invoke(policyBuilder, mix)
        }

        val newPolicy = policyBuilderCls.getMethod("build").invoke(policyBuilder)
        val code = AudioManager::class.java.getMethod("registerAudioPolicy", policyCls)
            .invoke(am, newPolicy) as Int
        if (code == 0) policy = newPolicy
        return code
    }

    private fun unregister() {
        val p = policy ?: return
        policy = null
        val am = audioManager ?: return
        val policyCls = p.javaClass
        for (name in listOf("unregisterAudioPolicy", "unregisterAudioPolicyAsync")) {
            try {
                AudioManager::class.java.getMethod(name, policyCls).invoke(am, p)
                return
            } catch (_: NoSuchMethodException) {
            } catch (t: Throwable) {
                Log.w(TAG, "unregister", t); return
            }
        }
    }

    companion object {
        private const val TAG = "SoundRouteRouter"
        private const val SHELL_UID = 2000
        private const val ROOT_UID = 0
        private const val RULE_MATCH_UID = 0x1 shl 2
        private const val ROUTE_FLAG_RENDER = 0x1

        // A2DP, hearing aid, LE audio headset / speaker / broadcast
        private val BT_TYPES = setOf(8, 23, 26, 27, 30)
        // wired headset/headphones, line analog/digital, USB device/headset, HDMI
        private val WIRED_TYPES = setOf(3, 4, 5, 6, 9, 11, 22)
    }
}
