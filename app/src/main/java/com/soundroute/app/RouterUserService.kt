package com.soundroute.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioRecord
import android.media.AudioTrack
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
    private var rulesJson = "[]"
    private var mixStatus = ""
    @Volatile private var lastStatus = "Starting"

    private val reapply = Runnable { synchronized(this) { applyInternal(force = false) } }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) { if (added.any(::relevant)) schedule() }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) { if (removed.any(::relevant)) schedule() }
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
            handler?.postDelayed(healthCheck, 5000)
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
        val pkg = when (Process.myUid()) {
            SHELL_UID -> "com.android.shell"
            ROOT_UID -> "root"
            else -> return base
        }
        val inner = try { base.createPackageContext(pkg, 0) } catch (_: Throwable) { base }
        return object : android.content.ContextWrapper(inner) {
            override fun getOpPackageName(): String = pkg
            override fun getPackageName(): String = pkg
            override fun getAttributionSource(): android.content.AttributionSource =
                android.content.AttributionSource.Builder(Process.myUid()).setPackageName(pkg).build()
            override fun getApplicationContext(): Context = this
        }
    }

    /** Ignore the virtual remote-submix devices our own capture mixes create. */
    private fun relevant(d: AudioDeviceInfo) = d.isSink && (
        d.type in BT_TYPES || d.type in WIRED_TYPES || d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
            (d.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX &&
                actives.values.none { a -> a.mixAddresses.any { d.address.contains(it) } } &&
                actives.values.none { it.bridges.isNotEmpty() && it.mixAddresses.isEmpty() })
        )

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
        applyInternal(force = true)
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
        appendLine("Active routes: ${actives.size}, restored after reset: $restoreCount")
        actives.values.forEach { a ->
            appendLine("Route ${a.key} reg=${a.regId} addrs=${a.mixAddresses}")
            a.log.forEach { appendLine("  $it") }
            a.bridges.forEach { appendLine("  Bridge state: ${it.state()}") }
        }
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
        synchronized(this) { unregisterAll() }
        System.exit(0)
    }

    // ---- routing -----------------------------------------------------------

    /**
     * One registered AudioPolicy per (device, apps) group. Groups that don't change are
     * never re-registered: Android checks policies in registration order, so keeping ours
     * registered is what keeps it ahead of policies registered later (e.g. Android Auto).
     */
    private class Active(
        val key: String,
        val policy: Any,
        val bridges: List<Bridge>,
        val mixAddresses: Set<String>,
        val log: List<String>,
        val regId: String?,
    )

    private val actives = LinkedHashMap<String, Active>()

    private fun applyInternal(force: Boolean) {
        val am = audioManager ?: return
        val ctx = context ?: return
        try {
            val rules = JSONArray(rulesJson)
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val lines = mutableListOf<String>()

            // Target -> apps. Bluetooth targets are kept even while disconnected, so their
            // routing stays registered (and ahead of Android Auto) when the device connects.
            class Target(val key: String, val device: AudioDeviceInfo?, val btAddress: String, val bt: Boolean)
            val groups = LinkedHashMap<String, Pair<Target, MutableList<Int>>>()
            for (i in 0 until rules.length()) {
                val r = rules.getJSONObject(i)
                val label = r.optString("label")
                val target = r.optString("name")
                val type = r.optString("type")
                val address = r.optString("address")
                val device = outputs.firstOrNull { matches(it, type, address, target) }
                if (type == "none") {
                    lines += "• $label → normal output (plays alongside)"
                    continue
                }
                val t = when {
                    type == "bt" && address.isNotEmpty() ->
                        Target("bt:${address.uppercase()}", device, address.uppercase(), true)
                    device != null -> Target("dev:${device.id}:${device.type}", device, "", device.type in BT_TYPES)
                    else -> null
                }
                if (t == null) {
                    lines += "• $label → $target  (not connected, using normal output)"
                    continue
                }
                groups.getOrPut(t.key) { t to mutableListOf() }.second += r.getInt("uid")
                lines += if (device != null) "• $label → $target  ✓" else "• $label → $target  (waiting for it to connect)"
            }

            // Another app's capture policy (Android Auto, screen casting) is active if there are
            // remote-submix outputs that aren't ours. It would also capture our bridge's audio,
            // so route directly instead of bridging while it's active.
            val ours = actives.values.flatMap { it.mixAddresses }
            val foreign = outputs.filter { d ->
                d.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX && ours.none { d.address.contains(it) }
            }
            // If we can't tell our own capture devices apart, don't guess (avoids flip-flopping).
            val unknownOurs = actives.values.any { it.bridges.isNotEmpty() && it.mixAddresses.isEmpty() }
            val projection = !unknownOurs && foreign.isNotEmpty()

            val desired = LinkedHashMap<String, Pair<Target, List<Int>>>()
            for ((t, uids) in groups.values) {
                val bridge = !t.bt && !projection
                val key = "${t.key}:${uids.distinct().sorted()}:${if (bridge) "bridge" else "direct"}"
                desired[key] = t to uids.distinct()
            }

            // Drop groups that are no longer wanted, keep unchanged ones as they are.
            for (key in actives.keys.toList()) if (key !in desired) unregister(actives.remove(key)!!)
            for ((key, g) in desired) {
                if (key in actives) continue
                val bridge = key.endsWith(":bridge")
                val active = registerGroup(ctx, am, key, g.first.device, g.first.btAddress, g.second, bridge)
                if (active != null) actives[key] = active
            }

            if (projection) lines += "Android Auto / casting detected: routing directly (no bridge)"
            if (restoreCount > 0) lines += "Restored routing $restoreCount time(s) after the audio system reset it"
            for (a in actives.values) a.log.forEach { lines += it }
            for (a in actives.values) a.bridges.forEach { lines += "bridge: ${it.state()}" }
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

    private fun registerGroup(
        ctx: Context, am: AudioManager, key: String,
        device: AudioDeviceInfo?, btAddress: String, uids: List<Int>, bridge: Boolean,
    ): Active? {
        val ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
        val policyBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val policyCls = Class.forName("android.media.audiopolicy.AudioPolicy")
        val name = if (device != null) "${device.productName} (${typeName(device.type)})" else "Bluetooth $btAddress"
        val log = mutableListOf<String>()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(48000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()

        val policyBuilder = policyBuilderCls.getConstructor(Context::class.java).newInstance(ctx)
        try {
            policyBuilderCls.getMethod("setLooper", Looper::class.java).invoke(policyBuilder, handler!!.looper)
        } catch (_: Throwable) { }

        val rb = ruleBuilderCls.getConstructor().newInstance()
        val addRule = ruleBuilderCls.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
        for (uid in uids) addRule.invoke(rb, RULE_MATCH_UID, uid)
        val rule = ruleBuilderCls.getMethod("build").invoke(rb)

        val mb = mixBuilderCls.getConstructor(ruleCls).newInstance(rule)
        mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(mb, format)
        // Bridge: capture the app's audio and replay it on our own low-latency stream, because
        // many phones share one stream between speaker and Bluetooth and can't split it.
        if (bridge) {
            mixBuilderCls.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mb, ROUTE_FLAG_LOOP_BACK)
        } else {
            mixBuilderCls.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mb, ROUTE_FLAG_RENDER)
            var byAddress = false
            if (btAddress.isNotEmpty()) try {
                // Target the headset by address, so this works whether or not it's connected now.
                val internal = AudioDeviceInfo::class.java
                    .getMethod("convertDeviceTypeToInternalDevice", Int::class.javaPrimitiveType)
                    .invoke(null, device?.type ?: AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) as Int
                mixBuilderCls.getDeclaredMethod("setDevice", Int::class.javaPrimitiveType, String::class.java)
                    .apply { isAccessible = true }
                    .invoke(mb, internal, btAddress)
                byAddress = true
            } catch (t: Throwable) {
                log += "note: can't target by address (${(t.cause ?: t).javaClass.simpleName})"
            }
            if (!byAddress) {
                if (device == null) {
                    log += "waiting for $name to connect"
                    return null
                }
                mixBuilderCls.getMethod("setDevice", AudioDeviceInfo::class.java).invoke(mb, device)
            }
        }
        val mix = mixBuilderCls.getMethod("build").invoke(mb)!!
        policyBuilderCls.getMethod("addMix", mixCls).invoke(policyBuilder, mix)

        val newPolicy = policyBuilderCls.getMethod("build").invoke(policyBuilder)!!
        val code = AudioManager::class.java.getMethod("registerAudioPolicy", policyCls)
            .invoke(am, newPolicy) as Int
        if (code != 0) {
            log += "⚠ Android rejected routing to $name (code $code)"
            lastStatus = log.joinToString("\n")
            return null
        }
        log += "routing ${if (bridge) "via bridge" else "directly"} to $name: registered"

        val addresses = mutableSetOf<String>()
        try {
            (mixCls.getMethod("getRegistration").invoke(mix) as String?)?.takeIf { it.isNotEmpty() }?.let { addresses += it }
        } catch (_: Throwable) { }

        val bridges = mutableListOf<Bridge>()
        if (bridge) {
            try {
                val rec = policyCls.getMethod("createAudioRecordSink", mixCls).invoke(newPolicy, mix) as AudioRecord?
                    ?: error("Android returned no capture stream")
                bridges += Bridge(rec, device!!, ctx).also { it.start() }
            } catch (t: Throwable) {
                val c = t.cause ?: t
                log += "bridge to $name FAILED: ${c.javaClass.simpleName}: ${c.message}"
                Log.e(TAG, "bridge", c)
            }
        }
        return Active(key, newPolicy, bridges, addresses, log, registrationId(newPolicy))
    }

    private fun registrationId(policy: Any): String? = try {
        policy.javaClass.getMethod("getRegistration").invoke(policy) as String?
    } catch (_: Throwable) {
        try {
            policy.javaClass.getDeclaredField("mRegistrationId").apply { isAccessible = true }.get(policy) as String?
        } catch (_: Throwable) { null }
    }?.takeIf { it.isNotEmpty() }

    /**
     * Some phones' audio system crashes and restarts, silently dropping our routing.
     * Check that each of our policies is still registered, and re-register lost ones.
     */
    private val healthCheck = object : Runnable {
        override fun run() {
            try {
                synchronized(this@RouterUserService) {
                    val withIds = actives.values.filter { it.regId != null }
                    if (withIds.isNotEmpty()) {
                        val dump = this@RouterUserService.run("dumpsys", "audio")
                        val lost = withIds.filter { !dump.contains("reg:${it.regId}") }
                        if (lost.isNotEmpty()) {
                            lost.forEach { actives.remove(it.key); it.bridges.forEach { b -> b.shutdown() } }
                            restoreCount += lost.size
                            applyInternal(force = false)
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "health check", t)
            }
            handler?.postDelayed(this, 5000)
        }
    }
    @Volatile private var restoreCount = 0

    private fun typeName(t: Int) = when (t) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        in BT_TYPES -> "bluetooth"
        in WIRED_TYPES -> "wired"
        else -> "type $t"
    }

    private fun unregisterAll() {
        for (a in actives.values) unregister(a)
        actives.clear()
    }

    private fun unregister(a: Active) {
        a.bridges.forEach { it.shutdown() }
        val am = audioManager ?: return
        for (name in listOf("unregisterAudioPolicy", "unregisterAudioPolicyAsync")) {
            try {
                AudioManager::class.java.getMethod(name, a.policy.javaClass).invoke(am, a.policy)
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
        private const val ROUTE_FLAG_LOOP_BACK = 0x2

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

/** Copies a captured app's audio to an AudioTrack on its own low-latency stream. */
private class Bridge(
    private val record: AudioRecord,
    private val device: AudioDeviceInfo,
    private val ctx: Context,
) : Thread("SoundRouteBridge") {
    @Volatile private var running = true
    @Volatile private var info = "starting"
    @Volatile private var frames = 0L

    fun state() = "$info, bytes=$frames, record=${record.recordingState}"

    fun shutdown() {
        running = false
        try { record.stop() } catch (_: Throwable) { }
        join(1000)
    }

    override fun run() {
        var track: AudioTrack? = null
        try {
            val fmt = record.format
            val rate = fmt.sampleRate.takeIf { it > 0 } ?: 48000
            val outMask = if (fmt.channelCount == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val enc = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioTrack.getMinBufferSize(rate, outMask, enc)
            fun build(lowLatency: Boolean, withCtx: Boolean): AudioTrack {
                val b = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(outMask).setEncoding(enc).build())
                    .setBufferSizeInBytes(minBuf * 4)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                if (lowLatency) b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                if (withCtx && android.os.Build.VERSION.SDK_INT >= 34) b.setContext(ctx)
                return b.build()
            }
            var mode = ""
            var t: AudioTrack? = null
            val errors = mutableListOf<String>()
            for ((ll, wc) in listOf(true to true, true to false, false to true, false to false)) {
                try { t = build(ll, wc); mode = (if (ll) "low-latency" else "normal") + (if (wc) "+ctx" else ""); break }
                catch (e: Throwable) { errors += "${if (ll) "LL" else "N"}${if (wc) "c" else ""}: ${e.message}" }
            }
            if (t == null) error("Cannot create AudioTrack (${errors.joinToString("; ")})")
            track = t
            t.setPreferredDevice(device)
            record.startRecording()
            t.play()
            info = "running $mode ${rate}Hz ch=${fmt.channelCount} -> ${device.productName}"
            val buf = ByteArray(maxOf(minBuf, 3840))
            while (running) {
                val n = record.read(buf, 0, buf.size)
                if (n > 0) { t.write(buf, 0, n); frames += n }
                else if (n < 0) { info = "read error $n"; break }
            }
        } catch (t: Throwable) {
            info = "crashed: ${t.javaClass.simpleName}: ${t.message}"
            Log.e("SoundRouteBridge", "bridge", t)
        } finally {
            try { track?.stop(); track?.release() } catch (_: Throwable) { }
            try { record.release() } catch (_: Throwable) { }
        }
    }
}
