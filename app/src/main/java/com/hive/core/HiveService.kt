package com.hive.core

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import com.hive.abi.CellInfo
import com.hive.abi.IHiveService
import com.hive.abi.SystemInfo

/** Comb's view of Hive. Protected by the signature permission com.hive.permission.CLIENT. */
class HiveService : Service() {
    private val catalog by lazy { Hive.catalog(this) }
    private val store by lazy { Hive.store(this) }
    private val updater by lazy { Hive.updater(this) }
    private val options by lazy { Hive.options(this) }

    private fun activeManifest(id: String): java.io.File? = store.current(id)?.let { store.manifest(id, it) }

    private val binder = object : IHiveService.Stub() {
        override fun getApiVersion(): Int = IHiveService.API_VERSION
        override fun listSystems(): List<SystemInfo> = catalog.systems()
        override fun listCells(): List<CellInfo> = catalog.cells()

        override fun checkUpdates(): Int = result("checkUpdates") { updater.fetchIndex() }

        override fun installCell(id: String, version: String?): Int = result("install $id $version") { updater.install(id, version) }

        override fun activateVersion(id: String, version: String): Int = result("activate $id $version") {
            if (!store.activate(id, version)) throw HiveError(IHiveService.ERR_UNSUPPORTED, "$id $version is not installed")
        }

        override fun rollbackCell(id: String): Int = result("rollback $id") {
            if (store.rollback(id) == null) throw HiveError(IHiveService.ERR_NO_PREVIOUS, "no older good version of $id")
        }

        override fun getCellOptions(id: String): String = try {
            activeManifest(id)?.let { options.json(id, it) } ?: "[]"
        } catch (e: IllegalArgumentException) {
            "[]" // not a valid cell id
        }

        override fun setCellOption(id: String, key: String, value: String): Int = result("option $id.$key") {
            val manifest = activeManifest(id) ?: throw HiveError(IHiveService.ERR_UNSUPPORTED, "$id is not installed")
            if (!options.set(id, options.declared(manifest), key, value)) throw HiveError(IHiveService.ERR_UNSUPPORTED, "$id has no option $key=$value")
        }
    }

    private fun result(what: String, block: () -> Unit): Int = try {
        block()
        IHiveService.OK
    } catch (e: HiveError) {
        Log.w(TAG, "$what: ${e.message}")
        e.code
    } catch (e: java.time.DateTimeException) { // generated_at is signed but not a date
        Log.w(TAG, "$what: bad date: ${e.message}")
        IHiveService.ERR_INTEGRITY
    } catch (e: org.json.JSONException) { // signed, but not what the schema promises
        Log.w(TAG, "$what: malformed json: ${e.message}")
        IHiveService.ERR_INTEGRITY
    } catch (e: IllegalArgumentException) { // a name that is not a valid cell id or version
        Log.w(TAG, "$what: ${e.message}")
        IHiveService.ERR_UNSUPPORTED
    } catch (e: java.io.IOException) { // disk errors while installing
        Log.e(TAG, what, e)
        IHiveService.ERR_NETWORK
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private companion object {
        const val TAG = "hive"
    }
}
