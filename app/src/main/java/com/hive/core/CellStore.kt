package com.hive.core

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

/**
 * On-disk store of installed cells. Plain files only, so it is unit-testable on the JVM:
 *
 *   <root>/<id>/<version>/cell.so + manifest.json   one directory per installed version, never modified
 *   <root>/<id>/state                               activation history + versions rejected as bad
 *   <root>/<id>/launching                           present while a game runs the cell's current version
 *
 * The active version is the last entry of the history, so "rollback" is dropping it.
 * shortcut: no cross-process lock; Hive's two processes write state rarely and each write is atomic,
 * add a lock file if concurrent installs ever matter.
 */
class CellStore(private val root: File) {
    data class State(val history: List<String> = emptyList(), val bad: Set<String> = emptySet()) {
        val current get() = history.lastOrNull()
    }

    class Launch(val version: String, val library: File, val rolledBackFrom: String?)

    fun ids(): List<String> =
        root.listFiles { f -> f.isDirectory && ID.matches(f.name) }?.map { it.name }?.sorted() ?: emptyList()

    fun state(id: String): State {
        val file = File(cellDir(id), "state")
        if (!file.isFile) return State()
        val p = Properties().apply { file.inputStream().use(::load) }
        fun list(key: String) = p.getProperty(key, "").split(',').filter { it.isNotEmpty() && VERSION.matches(it) }
        return State(list("history").filter { versionDir(id, it).isDirectory }, list("bad").toSet())
    }

    /** Versions that are installed (and so can be rolled back to), newest activation last. */
    fun installed(id: String): List<String> = state(id).history

    fun current(id: String): String? = state(id).current

    fun library(id: String, version: String): File = File(versionDir(id, version), "cell.so")

    fun manifest(id: String, version: String): File = File(versionDir(id, version), "manifest.json")

    /** Empty directory to download a version into. Becomes live only through [commit]. */
    fun staging(id: String, version: String): File {
        versionDir(id, version) // validates both names
        return File(cellDir(id), ".staging-$version").apply { deleteRecursively(); mkdirs() } // also creates <id>/
    }

    /** Moves the staged version into place and makes it the active one. */
    fun commit(id: String, version: String) {
        val staged = File(cellDir(id), ".staging-$version")
        require(File(staged, "cell.so").isFile && File(staged, "manifest.json").isFile) { "incomplete staging" }
        val target = versionDir(id, version)
        target.deleteRecursively()
        check(staged.renameTo(target)) { "cannot move $staged" }
        File(target, "cell.so").setReadOnly() // Android 14+ refuses to load writable code files
        val s = state(id)
        save(id, State((s.history - version + version).takeLast(KEEP), s.bad - version))
        prune(id)
    }

    /** Makes an installed [version] the active one. Nothing is rejected or deleted; false if it is not installed. */
    fun activate(id: String, version: String): Boolean {
        val s = state(id)
        if (version !in s.history) return false
        save(id, s.copy(history = s.history - version + version))
        return true
    }

    /** The user rejects the active version: go back to the previous good one. Null if there is none. */
    fun rollback(id: String): String? {
        val s = state(id)
        val idx = s.history.dropLast(1).indexOfLast { it !in s.bad }
        if (idx < 0) return null
        save(id, State(s.history.take(idx + 1), s.bad + s.history.drop(idx + 1)))
        prune(id) // the rejected version is never offered again, so its files can go now
        return s.history[idx]
    }

    /**
     * Called before every game. If the previous launch never reported stable, that version crashed:
     * mark it bad and fall back to the previous one. Returns null when no version is installed.
     */
    fun beginLaunch(id: String): Launch? {
        val marker = File(cellDir(id), "launching")
        var rolledBack: String? = null
        if (marker.isFile) {
            val crashed = marker.readText().trim()
            marker.delete()
            if (crashed == current(id)) {
                rolledBack = crashed
                if (rollback(id) == null) {
                    val s = state(id)
                    save(id, s.copy(bad = s.bad + crashed)) // nothing to fall back to: just flag it
                }
            }
        }
        val version = current(id) ?: return null
        marker.writeText(version)
        return Launch(version, library(id, version), rolledBack)
    }

    /** The game ran long enough (or ended cleanly): the launched version is fine. */
    fun endLaunch(id: String) {
        File(cellDir(id), "launching").delete()
    }

    private fun prune(id: String) {
        val keep = state(id).history.toSet()
        cellDir(id).listFiles { f -> f.isDirectory }?.forEach { if (it.name !in keep) it.deleteRecursively() }
    }

    private fun save(id: String, s: State) {
        val dir = cellDir(id)
        val tmp = File(dir, "state.tmp")
        Properties().apply {
            setProperty("history", s.history.joinToString(","))
            setProperty("bad", s.bad.sorted().joinToString(","))
        }.also { p -> tmp.outputStream().use { p.store(it, null) } }
        Files.move(tmp.toPath(), File(dir, "state").toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    // names come from a signed index, but they become paths: never trust them
    private fun cellDir(id: String): File {
        require(ID.matches(id)) { "bad cell id: $id" }
        return File(root, id)
    }

    private fun versionDir(id: String, version: String): File {
        require(VERSION.matches(version)) { "bad version: $version" }
        return File(cellDir(id), version)
    }

    companion object {
        const val KEEP = 3
        val ID = Regex("^[a-z][a-z0-9_]{0,31}$")
        val VERSION = Regex("^[0-9]+\\.[0-9]+\\.[0-9]+([-+][0-9A-Za-z.+-]+)?$")
    }
}
