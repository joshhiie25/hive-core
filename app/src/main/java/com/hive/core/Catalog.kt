package com.hive.core

import android.content.Context
import com.hive.abi.CellInfo
import com.hive.abi.SystemInfo
import org.json.JSONObject
import java.io.File

/** Wiring shared by Hive's two processes: everything lives in plain files under filesDir. */
object Hive {
    fun store(context: Context) = CellStore(File(context.filesDir, "cells"))
    fun options(context: Context) = Options(File(context.filesDir, "options"))
    fun updater(context: Context) = Updater(store(context), File(context.filesDir, "cache"), BuildConfig.CELL_SERVER)
    fun catalog(context: Context) = Catalog(store(context), updater(context))
}

/**
 * What Hive can run, derived from the last verified index (names, companies, extensions)
 * and from the cells that are actually installed.
 */
class Catalog(private val store: CellStore, private val updater: Updater) {
    private fun systemsOf(id: String, version: String): List<String> = try {
        JSONObject(store.manifest(id, version).readText()).getJSONArray("systems").let { a -> (0 until a.length()).map(a::getString) }
    } catch (_: Exception) {
        emptyList()
    }

    private fun installedServing(system: String): List<String> =
        store.ids().filter { id -> store.current(id)?.let { system in systemsOf(id, it) } == true }

    /** Every system of the last verified index, playable or not: a frontend spots the consoles a folder holds before their cell is installed. */
    fun systems(): List<SystemInfo> {
        val index = updater.cachedIndex() ?: return emptyList()
        return index.systems.map { s ->
            SystemInfo().apply {
                id = s.id
                name = s.name
                company = s.company
                companyName = s.companyName
                romExtensions = s.extensions.toTypedArray()
                defaultCellId = s.defaultCell
            }
        }
    }

    /** Installed cells plus the ones the last verified index offers. */
    fun cells(): List<CellInfo> {
        val index = updater.cachedIndex()
        return (store.ids() + (index?.cells?.map { it.id } ?: emptyList())).distinct().sorted().map { id ->
            val offered = index?.cells?.firstOrNull { it.id == id }
            val state = store.state(id)
            val current = state.current
            CellInfo().apply {
                this.id = id
                name = offered?.name ?: id
                systems = (current?.let { systemsOf(id, it) }
                    ?: offered?.systems?.takeIf { it.isNotEmpty() }
                    ?: index?.systems?.filter { it.defaultCell == id }?.map { it.id }
                    ?: emptyList()).toTypedArray()
                activeVersion = current
                installedVersions = state.history.toTypedArray()
                healthy = current == null || current !in state.bad
                availableVersion = offered?.stable?.takeIf { it != current && it !in state.bad }
                availableVersions = offered?.versions?.keys?.sortedWith(::newestFirst)?.toTypedArray() ?: emptyArray()
                badVersions = state.bad.toTypedArray()
            }
        }
    }

    private fun newestFirst(a: String, b: String): Int {
        fun key(v: String) = v.substringBefore('+').substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val (x, y) = key(a) to key(b)
        for (i in 0 until maxOf(x.size, y.size)) { val c = (y.getOrElse(i) { 0 }).compareTo(x.getOrElse(i) { 0 }); if (c != 0) return c }
        return b.compareTo(a) // same number: the build suffix decides, so the order is always the same
    }

    /** The installed cell that should play [system]: [wanted] if it is installed and serves it, else the index's default, else any that serves it. */
    fun cellFor(system: String, wanted: String? = null): String? {
        val candidates = installedServing(system)
        if (wanted != null && wanted in candidates) return wanted
        val preferred = updater.cachedIndex()?.systems?.firstOrNull { it.id == system }?.defaultCell
        return if (preferred in candidates) preferred else candidates.firstOrNull()
    }
}
