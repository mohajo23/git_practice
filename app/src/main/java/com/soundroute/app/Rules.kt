package com.soundroute.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** type: "speaker" | "wired" | "bt" */
data class Rule(
    val pkg: String,
    val label: String,
    val type: String,
    val address: String,
    val name: String,
)

object RulesStore {
    private const val PREFS = "rules"

    fun load(ctx: Context): MutableList<Rule> {
        val raw = ctx.getSharedPreferences(PREFS, 0).getString("rules", "[]") ?: "[]"
        val arr = JSONArray(raw)
        return MutableList(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            Rule(o.getString("pkg"), o.optString("label"), o.getString("type"),
                o.optString("address"), o.optString("name"))
        }
    }

    fun save(ctx: Context, rules: List<Rule>) {
        val arr = JSONArray()
        rules.forEach {
            arr.put(JSONObject().put("pkg", it.pkg).put("label", it.label).put("type", it.type)
                .put("address", it.address).put("name", it.name))
        }
        ctx.getSharedPreferences(PREFS, 0).edit().putString("rules", arr.toString()).apply()
    }

    fun isEnabled(ctx: Context) = ctx.getSharedPreferences(PREFS, 0).getBoolean("enabled", true)
    fun setEnabled(ctx: Context, on: Boolean) =
        ctx.getSharedPreferences(PREFS, 0).edit().putBoolean("enabled", on).apply()

    /** Let ruled apps play without pausing other apps (default on). */
    fun isMixing(ctx: Context) = ctx.getSharedPreferences(PREFS, 0).getBoolean("mix", true)
    fun setMixing(ctx: Context, on: Boolean) =
        ctx.getSharedPreferences(PREFS, 0).edit().putBoolean("mix", on).apply()

    /** Every package we ever changed the audio-focus setting of, so we can undo it. */
    private fun managed(ctx: Context): MutableSet<String> =
        ctx.getSharedPreferences(PREFS, 0).getStringSet("managed", emptySet())!!.toMutableSet()

    /** JSON sent to the router; uids are looked up fresh so reinstalls keep working. */
    fun routerJson(ctx: Context): String {
        val arr = JSONArray()
        val mix = JSONArray()
        val enabled = isEnabled(ctx)
        val mixing = enabled && isMixing(ctx)
        val mixPkgs = mutableSetOf<String>()
        if (enabled) for (r in load(ctx)) {
            val uid = try { ctx.packageManager.getApplicationInfo(r.pkg, 0).uid } catch (_: Exception) { continue }
            arr.put(JSONObject().put("uid", uid).put("pkg", r.pkg).put("label", r.label).put("type", r.type)
                .put("address", r.address).put("name", r.name))
            if (mixing) { mix.put(r.pkg); mixPkgs += r.pkg }
        }
        val all = managed(ctx).apply { addAll(mixPkgs) }
        ctx.getSharedPreferences(PREFS, 0).edit().putStringSet("managed", all).apply()
        val unmix = JSONArray()
        (all - mixPkgs).forEach { unmix.put(it) }
        return JSONObject().put("rules", arr).put("mix", mix).put("unmix", unmix).toString()
    }
}
