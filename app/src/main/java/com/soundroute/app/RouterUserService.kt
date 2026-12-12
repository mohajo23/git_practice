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
import org.json.JSONObject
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
    private var mixStatus = ""
    private var lastRegister = "not attempted"
    private val affinityLog = mutableListOf<String>()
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
        if (json.trimStart().startsWith("{")) {
            val o = JSONObject(json)
            rulesJson = o.optJSONArray("rules")?.toString() ?: "[]"
            mixStatus = updateFocus(o.optJSONArray("mix"), o.optJSONArray("unmix"))
        } else {
            rulesJson = json
        }
        applyInternal()
        lastStatus
    }

    /**
     * Denying TAKE_AUDIO_FOCUS means the app can still play, but it no longer
     * tells the app that's already playing to pause. That's what lets two
     * sounds play at once.
     */
    private fun updateFocus(mix: JSONArray?, unmix: JSONArray?): String {
        val ok = mutableListOf<String>()
        val failed = mutableListOf<String>()
        if (unmix != null) for (i in 0 until unmix.length()) appops(unmix.getString(i), "default")
        if (mix != null) for (i in 0 until mix.length()) {
            val pkg = mix.getString(i)
            if (appops(pkg, "ignore")) ok += pkg else failed += pkg
        }
        return buildString {
            if (ok.isNotEmpty()) append("Plays alongside other apps: ${ok.size} app(s)")
            if (failed.isNotEmpty()) append("\n⚠ Could not change audio focus for: ${failed.joinToString()}")
        }
    }

    private fun appops(pkg: String, mode: String): Boolean = try {
        val p = ProcessBuilder("cmd", "appops", "set", pkg, "TAKE_AUDIO_FOCUS", mode)
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        if (code != 0) Log.w(TAG, "appops $pkg $mode -> $code $out")
        code == 0
    } catch (t: Throwable) {
        Log.w(TAG, "appops", t); false
    }

    override fun status(): String = lastStatus

    override fun diagnostics(): String = buildString {
        appendLine("SoundRoute diagnostics")
        appendLine(saveFullDumps())
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), ${Build.DISPLAY}")
        appendLine("Router uid: ${Process.myUid()}, context pkg: ${context?.opPackageName}")
        appendLine("Policy: $lastRegister, active=${policy != null}")
        affinityLog.forEach { appendLine("Affinity: $it") }
        appendLine("\n--- Status ---\n$lastStatus")
        appendLine("\n--- Rules ---")
        try {
            val r = JSONArray(rulesJson)
            for (i in 0 until r.length()) r.getJSONObject(i).let {
                appendLine("${it.optString("label")} uid=${it.optInt("uid")} type=${it.optString("type")} name=${it.optString("name")} addr=${it.optString("address")}")
            }
        } catch (_: Throwable) { }
        appendLine("\n--- Outputs seen by router ---")
        audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.forEach {
            appendLine("id=${it.id} type=${it.type} name=${it.productName} addr=${it.address}")
        }
        appendLine("\n--- Bluetooth offload props ---")
        for (prop in OFFLOAD_PROPS) appendLine("$prop = ${run("getprop", prop).trim()}")
        appendLine("\n--- Outputs (audio_policy) ---")
        append(outputsSection(run("dumpsys", "media.audio_policy")))
        appendLine("\n--- dumpsys audio (policies) ---")
        append(section(run("dumpsys", "audio"), Regex("(?i)audio ?polic|mix|affinit"), 60))
        appendLine("\n--- dumpsys media.audio_policy (mixes) ---")
        append(section(run("dumpsys", "media.audio_policy"), Regex("(?i)mix|uid|affinit|criteri"), 80))
    }

    override fun setBtOffloadDisabled(disabled: Boolean): String = buildString {
        val v = if (disabled) "true" else "false"
        for (prop in listOf("persist.bluetooth.a2dp_offload.disabled", "persist.bluetooth.leaudio_offload.disabled")) {
            val out = run("setprop", prop, v).trim()
            val now = run("getprop", prop).trim()
            appendLine("$prop -> ${if (now == v) "set to $v ✓" else "NOT changed (now '$now') $out"}")
        }
    }

    /** Full dumps go to Downloads so they can be attached as files. */
    private fun saveFullDumps(): String {
        val dir = "/sdcard/Download"
        val files = listOf(
            "SoundRoute-audio_policy.txt" to "dumpsys media.audio_policy",
            "SoundRoute-audio.txt" to "dumpsys audio",
            "SoundRoute-audioflinger.txt" to "dumpsys media.audio_flinger",
            "SoundRoute-props.txt" to "getprop",
        )
        val saved = files.map { (name, cmd) ->
            run("sh", "-c", "$cmd > $dir/$name 2>&1; ls -s $dir/$name").trim()
        }
        return "Full dumps saved to Downloads: " + saved.joinToString(" | ")
    }

    /** The "Outputs dump" part: shows each output stream, its device and active clients. */
    private fun outputsSection(text: String): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.contains("Outputs dump", ignoreCase = true) }
        if (start < 0) return "(no Outputs dump section)\n"
        return lines.drop(start).filter { l ->
            Regex("(?i)output|I/O handle|devices|flags|mix port|uid|state|session|io handle|Latency|Active").containsMatchIn(l)
        }.take(140).joinToString("\n", postfix = "\n")
    }

    private fun run(vararg cmd: String): String = try {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(); out
    } catch (t: Throwable) { "failed: ${t.message}" }

    private fun section(text: String, re: Regex, max: Int): String =
        text.lineSequence().filter { re.containsMatchIn(it) }.take(max).joinToString("\n", postfix = "\n")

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
                if (r.optString("type") == "none") {
                    lines += "• $label → normal output (plays alongside)"
                } else if (device == null) {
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
            if (groups.isNotEmpty()) lines += "Routing policy: $lastRegister"
            if (mixStatus.isNotEmpty()) lines += mixStatus
            lastStatus = if (lines.isEmpty()) "No active rules" else lines.joinToString("\n")
        } catch (t: Throwable) {
            Log.e(TAG, "apply failed", t)
            val cause = (t.cause ?: t)
            lastStatus = "⚠ Routing error: ${cause.javaClass.simpleName}: ${cause.message}"
        }
    }

    private fun matches(d: AudioDeviceInfo, type: String, address: String, name: String): Boolean =
        when (type) {
            "none" -> false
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
        lastRegister = "registerAudioPolicy -> $code (${groups.size} mix(es))"
        affinityLog.clear()
        if (code == 0) {
            policy = newPolicy
            // Also pin each app to its device; car audio uses this to keep zones apart.
            for ((device, uids) in groups) for (uid in uids.distinct()) {
                try {
                    val ok = policyCls.getMethod("setUidDeviceAffinity", Int::class.javaPrimitiveType, List::class.java)
                        .invoke(newPolicy, uid, listOf(device))
                    affinityLog += "uid $uid -> ${device.productName} (${device.type}): $ok"
                } catch (t: Throwable) {
                    val c = t.cause ?: t
                    affinityLog += "uid $uid affinity failed: ${c.javaClass.simpleName}: ${c.message}"
                }
            }
        }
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
        private val OFFLOAD_PROPS = listOf(
            "ro.bluetooth.a2dp_offload.supported", "persist.bluetooth.a2dp_offload.disabled",
            "persist.bluetooth.bluetooth_audio_hal.disabled", "ro.bluetooth.leaudio_offload.supported",
            "persist.bluetooth.leaudio_offload.disabled", "persist.vendor.qcom.bluetooth.enable.splita2dp",
            "persist.vendor.qcom.bluetooth.a2dp_offload_cap", "vendor.audio.feature.a2dp_offload.enable",
        )
        private val BT_TYPES = setOf(8, 23, 26, 27, 30)
        // wired headset/headphones, line analog/digital, USB device/headset, HDMI
        private val WIRED_TYPES = setOf(3, 4, 5, 6, 9, 11, 22)
    }
}
