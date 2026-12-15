package com.hive.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Properties

/**
 * Per-cell settings. The cell's manifest declares them ("options"); Hive keeps the values in
 * <root>/<cell id>.properties and applies them at launch (GameActivity), Comb edits them over AIDL.
 * shortcut: values are per cell, not per system or per game; a per-game override needs the game's SHA-1 in Comb.
 */
class Options(private val root: File) {
    class Opt(
        val key: String, val name: String, val type: String, val default: String,
        val choices: List<String>, val min: Int, val max: Int, val systems: List<String>, val json: JSONObject,
    ) {
        /** Is [v] a legal value? Never trusts what Comb or a file says. */
        fun valid(v: String): Boolean = when (type) {
            "bool" -> v == "0" || v == "1"
            "choice" -> v in choices
            else -> v.toIntOrNull()?.let { it in min..max } == true
        }

        fun appliesTo(system: String) = systems.isEmpty() || system in systems
    }

    /** The options a manifest declares; a malformed entry is skipped, not fatal (the manifest is signed, but old). */
    fun declared(manifest: File): List<Opt> = try {
        val a = JSONObject(manifest.readText()).optJSONArray("options") ?: JSONArray()
        (0 until a.length()).mapNotNull { i -> runCatching { parse(a.getJSONObject(i)) }.getOrNull() }
    } catch (_: Exception) {
        emptyList()
    }

    private fun parse(o: JSONObject): Opt {
        val ch = o.optJSONArray("choices")
        val sys = o.optJSONArray("systems")
        return Opt(
            o.getString("key"), o.getString("name"), o.getString("type"), o.getString("default"),
            ch?.let { c -> (0 until c.length()).map { c.getJSONObject(it).getString("value") } } ?: emptyList(),
            o.optInt("min", 0), o.optInt("max", 0), sys?.let { s -> (0 until s.length()).map(s::getString) } ?: emptyList(), o,
        )
    }

    private fun file(id: String): File {
        require(CellStore.ID.matches(id)) { "bad cell id: $id" }
        return File(root, "$id.properties")
    }

    private fun saved(id: String): Properties = Properties().also { p -> file(id).takeIf { it.isFile }?.inputStream()?.use(p::load) }

    /** The value in use: the saved one if it is still legal, else the default. */
    fun value(id: String, o: Opt): String = saved(id).getProperty(o.key)?.takeIf { o.valid(it) } ?: o.default

    /** false if [key] is not declared or [value] is not legal for it. */
    fun set(id: String, declared: List<Opt>, key: String, value: String): Boolean {
        val o = declared.firstOrNull { it.key == key } ?: return false
        if (!o.valid(value)) return false
        val p = saved(id)
        p.setProperty(key, value)
        root.mkdirs()
        file(id).outputStream().use { p.store(it, null) }
        return true
    }

    /** What Comb gets: the declared options, each with its current "value". */
    fun json(id: String, manifest: File): String {
        val out = JSONArray()
        for (o in declared(manifest)) out.put(JSONObject(o.json.toString()).put("value", value(id, o)))
        return out.toString()
    }

    /** Key/value pairs to hand to the cell for a game of [system]. */
    fun forLaunch(id: String, manifest: File, system: String): List<Pair<String, String>> =
        declared(manifest).filter { it.appliesTo(system) }.map { it.key to value(id, it) }
}