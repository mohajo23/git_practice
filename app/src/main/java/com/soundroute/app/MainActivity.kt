package com.soundroute.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import rikka.shizuku.Shizuku

class MainActivity : Activity() {

    private lateinit var shizukuText: TextView
    private lateinit var shizukuButton: Button
    private lateinit var routerText: TextView
    private lateinit var rulesBox: LinearLayout
    private lateinit var enabledSwitch: Switch

    private data class AppItem(val pkg: String, val label: String) {
        override fun toString() = label
    }

    private data class OutputItem(val type: String, val address: String, val name: String, val title: String) {
        override fun toString() = title
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 2)
        }
    }

    override fun onResume() {
        super.onResume()
        Router.onStatus = { refresh() }
        Router.connectIfPossible()
        refresh()
    }

    override fun onPause() {
        super.onPause()
        Router.onStatus = null
    }

    // ---- UI ----------------------------------------------------------------

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun heading(text: String) = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(20), 0, dp(6))
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }

        root.addView(TextView(this).apply {
            text = "SoundRoute"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "Send each app's sound to the output you choose. When the chosen device isn't connected, the app plays normally."
            setPadding(0, dp(4), 0, 0)
        })

        root.addView(heading("1. Shizuku"))
        shizukuText = TextView(this)
        root.addView(shizukuText)
        shizukuButton = Button(this).apply { setOnClickListener { onShizukuButton() } }
        root.addView(shizukuButton)

        root.addView(heading("2. Rules"))
        enabledSwitch = Switch(this).apply {
            text = "Routing enabled"
            isChecked = RulesStore.isEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, on ->
                RulesStore.setEnabled(this@MainActivity, on)
                Router.push()
            }
        }
        root.addView(enabledSwitch)
        root.addView(Switch(this).apply {
            text = "Play at the same time as other apps (don't pause each other)"
            isChecked = RulesStore.isMixing(this@MainActivity)
            setOnCheckedChangeListener { _, on ->
                RulesStore.setMixing(this@MainActivity, on)
                Router.push()
            }
        })
        rulesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(rulesBox)
        root.addView(Button(this).apply {
            text = "+ Add rule"
            setOnClickListener { pickApp() }
        })

        root.addView(heading("3. Live status"))
        routerText = TextView(this).apply { setTextIsSelectable(true) }
        root.addView(routerText)
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Button(this@MainActivity).apply {
                text = "Re-apply"
                setOnClickListener { Router.connectIfPossible() }
            })
            addView(Button(this@MainActivity).apply {
                text = "Copy diagnostics"
                setOnClickListener { copyDiagnostics() }
            })
            addView(Button(this@MainActivity).apply {
                text = "Stop router"
                setOnClickListener { Router.shutdown() }
            })
        })

        root.addView(heading("4. Fix: both apps go to the same output"))
        root.addView(TextView(this).apply {
            text = "Some phones send Bluetooth through the same channel as the speaker (\"hardware offload\"), so they can't play to both at once. " +
                "This tries to turn offload off. Restart the phone after, then start Shizuku again."
        })
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Button(this@MainActivity).apply {
                text = "Disable BT offload"
                setOnClickListener { offload(true) }
            })
            addView(Button(this@MainActivity).apply {
                text = "Undo"
                setOnClickListener { offload(false) }
            })
        })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun refresh() {
        val state = Router.state()
        shizukuText.text = Router.describe(state)
        shizukuButton.visibility = if (state == Router.State.READY) View.GONE else View.VISIBLE
        shizukuButton.text = when (state) {
            Router.State.NEED_PERMISSION -> "Grant Shizuku access"
            else -> "Get / open Shizuku"
        }
        routerText.text = Router.status

        rulesBox.removeAllViews()
        val rules = RulesStore.load(this)
        if (rules.isEmpty()) {
            rulesBox.addView(TextView(this).apply {
                text = "No rules yet. Example: Spotify → your Bluetooth headset, YouTube → Phone speaker. After changing rules, pause and play again in those apps."
                setPadding(0, dp(8), 0, dp(8))
            })
        }
        for (r in rules) {
            rulesBox.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(this@MainActivity).apply {
                    text = "${r.label}  →  ${r.name}"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(Button(this@MainActivity).apply {
                    text = "Remove"
                    setOnClickListener {
                        RulesStore.save(this@MainActivity, RulesStore.load(this@MainActivity).filter { it.pkg != r.pkg })
                        refresh(); Router.push()
                    }
                })
            })
        }
    }

    private fun offload(disable: Boolean) {
        Router.setOffloadDisabled(disable) { result ->
            AlertDialog.Builder(this)
                .setTitle(if (disable) "Disable Bluetooth offload" else "Restore Bluetooth offload")
                .setMessage(result + "\nIf it says ✓, restart your phone, start Shizuku again, then open SoundRoute.")
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun copyDiagnostics() {
        Router.diagnostics { text ->
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            cm.setPrimaryClip(android.content.ClipData.newPlainText("SoundRoute diagnostics", text))
            AlertDialog.Builder(this)
                .setTitle("Diagnostics copied")
                .setMessage("Copied to clipboard. Paste it into your chat.\n\n" + text.take(1500))
                .setPositiveButton("Share…") { _, _ ->
                    startActivity(Intent.createChooser(
                        Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share diagnostics"))
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun onShizukuButton() {
        when (Router.state()) {
            Router.State.NEED_PERMISSION -> Shizuku.requestPermission(1)
            else -> {
                val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                startActivity(launch ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")))
            }
        }
    }

    // ---- add-rule flow -----------------------------------------------------

    private fun pickApp() {
        val pm = packageManager
        val apps = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        ).map { AppItem(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
            .filter { it.pkg != packageName }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }

        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, apps.toMutableList())
        val search = EditText(this).apply { hint = "Search apps" }
        val list = ListView(this).apply { this.adapter = adapter }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            addView(search)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(400)))
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = adapter.filter.filter(s)
        })
        val dialog = AlertDialog.Builder(this).setTitle("Choose an app").setView(box)
            .setNegativeButton("Cancel", null).create()
        list.setOnItemClickListener { _, _, pos, _ ->
            val app = adapter.getItem(pos) ?: return@setOnItemClickListener
            dialog.dismiss()
            pickOutput(app)
        }
        dialog.show()
    }

    private fun outputs(): List<OutputItem> {
        val items = mutableListOf(
            OutputItem("speaker", "", "Phone speaker", "📱 Phone speaker"),
            OutputItem("wired", "", "Wired / USB headphones", "🎧 Wired or USB headphones"),
            OutputItem("none", "", "Normal output", "🔀 Normal output (only stop it pausing other apps)"),
        )
        val seen = mutableSetOf<String>()
        val canBt = Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (canBt) {
            try {
                val adapter = getSystemService(BluetoothManager::class.java)?.adapter
                adapter?.bondedDevices?.sortedBy { it.name ?: "" }?.forEach { d ->
                    val name = d.name ?: d.address
                    if (seen.add(name.lowercase())) items += OutputItem("bt", d.address, name, "🔵 $name")
                }
            } catch (_: SecurityException) { }
        }
        // Also include Bluetooth outputs that are connected right now.
        val am = getSystemService(AudioManager::class.java)
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == 26 || it.type == 27 || it.type == 23 }
            .forEach { d ->
                val name = d.productName?.toString().orEmpty()
                if (name.isNotEmpty() && seen.add(name.lowercase())) items += OutputItem("bt", d.address, name, "🔵 $name (connected)")
            }
        if (!canBt) items += OutputItem("", "", "", "ℹ️ Allow Bluetooth permission to list paired devices")
        return items
    }

    private fun pickOutput(app: AppItem) {
        val items = outputs()
        AlertDialog.Builder(this)
            .setTitle("Where should ${app.label} play?")
            .setItems(items.map { it.title }.toTypedArray()) { _, which ->
                val o = items[which]
                if (o.type.isEmpty()) {
                    if (Build.VERSION.SDK_INT >= 31) requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 2)
                    return@setItems
                }
                val rules = RulesStore.load(this).filter { it.pkg != app.pkg }.toMutableList()
                rules += Rule(app.pkg, app.label, o.type, o.address, o.name)
                RulesStore.save(this, rules)
                refresh()
                Router.push()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
