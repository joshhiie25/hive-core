package com.hive.core

import android.os.Build
import com.hive.abi.IHiveService
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.Instant

const val HIVE_ABI_VERSION = 1
private const val PLATFORM = "android-arm64-v8a"
private const val MAX_INDEX_BYTES = 1L shl 20
private const val MAX_MANIFEST_BYTES = 1L shl 18

/** A failure with the AIDL result code Comb should see. */
class HiveError(val code: Int, message: String) : Exception(message)

class IndexSystem(val id: String, val name: String, val company: String, val companyName: String, val extensions: List<String>, val defaultCell: String)
class IndexVersion(val manifestUrl: String, val manifestSha256: String)
class IndexCell(val id: String, val name: String, val stable: String, val versions: Map<String, IndexVersion>, val systems: List<String> = emptyList())
class Index(val generatedAt: Instant, val systems: List<IndexSystem>, val cells: List<IndexCell>)

/**
 * Talks to the cell server. Trust chain: Trust.ROOT_KEY signs index.json -> it carries manifest_sha256
 * -> manifest.json carries the library's sha256 and size. Nothing is written to a live location before
 * every link has been checked.
 */
class Updater(private val store: CellStore, private val cacheDir: File, private val server: String) {
    private val lock = Any()

    /** The last verified index. Re-verified on every read, so a tampered cache is simply ignored. */
    fun cachedIndex(): Index? = try {
        val data = File(cacheDir, "index.json").readBytes()
        val sig = File(cacheDir, "index.json.sig").readBytes()
        if (Trust.verify(data, sig)) parseIndex(data) else null
    } catch (_: Exception) {
        null
    }

    fun fetchIndex(): Index = synchronized(lock) {
        val data = get(url("index.json"), MAX_INDEX_BYTES)
        val sig = get(url("index.json.sig"), 128)
        if (!Trust.verify(data, sig)) throw HiveError(IHiveService.ERR_SIGNATURE, "index signature invalid")
        val index = parseIndex(data) // before caching: a signed but unreadable index must not replace a good one
        requireNotOlder(index.generatedAt, readSeen())
        cacheDir.mkdirs()
        File(cacheDir, "index.json").writeBytes(data)
        File(cacheDir, "index.json.sig").writeBytes(sig)
        writeSeen(index.generatedAt)
        index
    }

    // Newest index ever accepted. A signed index stays valid forever, so without this a server (or a man in
    // the middle) could replay an old one that still offers a version that was since rolled back.
    // shortcut: a fresh install or cleared data has no history to compare with; an expiry date would not fix that.
    private val seenFile get() = File(cacheDir, "index.seen")

    private fun readSeen(): Instant? = try { Instant.parse(seenFile.readText().trim()) } catch (_: Exception) { null }

    private fun writeSeen(at: Instant) {
        val tmp = File(cacheDir, "index.seen.tmp")
        tmp.writeText(at.toString())
        Files.move(tmp.toPath(), seenFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    /** Downloads, verifies and activates [version] of [id] (null = the stable channel). */
    fun install(id: String, version: String?) = synchronized(lock) {
        val index = fetchIndex()
        val cell = index.cells.firstOrNull { it.id == id } ?: throw HiveError(IHiveService.ERR_UNSUPPORTED, "unknown cell $id")
        val wanted = version ?: cell.stable
        val entry = cell.versions[wanted] ?: throw HiveError(IHiveService.ERR_UNSUPPORTED, "unknown version $wanted")
        if (!CellStore.ID.matches(id) || !CellStore.VERSION.matches(wanted)) throw HiveError(IHiveService.ERR_UNSUPPORTED, "bad name")

        val manifestUrl = url(entry.manifestUrl)
        val manifestBytes = get(manifestUrl, MAX_MANIFEST_BYTES)
        if (sha256(manifestBytes) != entry.manifestSha256) throw HiveError(IHiveService.ERR_INTEGRITY, "manifest hash mismatch")

        val manifest = JSONObject(String(manifestBytes))
        if (manifest.getInt("schema_version") != 1 || manifest.getString("id") != id || manifest.getString("version") != wanted) {
            throw HiveError(IHiveService.ERR_INTEGRITY, "manifest does not describe $id $wanted")
        }
        if (manifest.getInt("abi_version") != HIVE_ABI_VERSION) throw HiveError(IHiveService.ERR_UNSUPPORTED, "cell ABI ${manifest.getInt("abi_version")}")
        val minSdk = manifest.optJSONObject("requirements")?.optInt("min_android_sdk", 0) ?: 0
        if (Build.VERSION.SDK_INT < minSdk) throw HiveError(IHiveService.ERR_UNSUPPORTED, "needs Android SDK $minSdk")
        val artifact = manifest.getJSONArray("artifacts").let { a -> (0 until a.length()).map(a::getJSONObject) }
            .firstOrNull { it.getString("platform") == PLATFORM }
            ?: throw HiveError(IHiveService.ERR_UNSUPPORTED, "no $PLATFORM build")

        val size = artifact.getLong("size")
        val libUrl = URL(URL(manifestUrl), artifact.getString("file")).toString().also(::checkOnServer)
        val staging = store.staging(id, wanted)
        val lib = File(staging, "cell.so")
        val digest = MessageDigest.getInstance("SHA-256")
        DigestOutputStream(lib.outputStream(), digest).use { fetch(libUrl, size, it) } // streamed: big cells must not sit in memory
        if (lib.length() != size || hex(digest.digest()) != artifact.getString("sha256")) {
            staging.deleteRecursively()
            throw HiveError(IHiveService.ERR_INTEGRITY, "library hash mismatch")
        }
        File(staging, "manifest.json").writeBytes(manifestBytes)
        store.commit(id, wanted)
    }

    private fun url(relative: String): String {
        if (server.isEmpty()) throw HiveError(IHiveService.ERR_NETWORK, "no cell server configured")
        return URL(URL(server), relative).toString().also(::checkOnServer)
    }

    // a signed index could still point anywhere; Hive only talks to the server it was configured with
    private fun checkOnServer(url: String) {
        if (!url.startsWith(server)) throw HiveError(IHiveService.ERR_INTEGRITY, "url outside the cell server: $url")
    }

    private fun get(url: String, limit: Long) = ByteArrayOutputStream().also { fetch(url, limit, it) }.toByteArray()

    /** Copies the body to [out], reading at most [limit] bytes: a longer body is an error, so a bad server cannot fill the disk. */
    private fun fetch(url: String, limit: Long, out: OutputStream) {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            if (conn.responseCode != 200) throw HiveError(IHiveService.ERR_NETWORK, "HTTP ${conn.responseCode} for $url")
            val buf = ByteArray(64 * 1024)
            var total = 0L
            conn.inputStream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > limit) throw HiveError(IHiveService.ERR_INTEGRITY, "response larger than expected: $url")
                    out.write(buf, 0, n)
                }
            }
        } catch (e: IOException) {
            throw HiveError(IHiveService.ERR_NETWORK, e.message ?: "network error")
        } finally {
            conn.disconnect()
        }
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun sha256(data: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(data))

    companion object {
        /** The same index again is fine (re-checking updates); only an older one is refused. */
        fun requireNotOlder(generatedAt: Instant, seen: Instant?) {
            if (seen != null && generatedAt.isBefore(seen)) {
                throw HiveError(IHiveService.ERR_STALE, "index from $generatedAt is older than the one already accepted ($seen)")
            }
        }

        fun parseIndex(data: ByteArray): Index {
            val root = JSONObject(String(data))
            fun <T> JSONObject.each(key: String, f: (JSONObject) -> T) = getJSONArray(key).let { a -> (0 until a.length()).map { f(a.getJSONObject(it)) } }
            val companies = root.each("companies") { it.getString("id") to it.getString("name") }.toMap()
            val systems = root.each("systems") { s ->
                val ext = s.getJSONArray("rom_extensions").let { a -> (0 until a.length()).map(a::getString) }
                IndexSystem(s.getString("id"), s.getString("name"), s.getString("company"), companies[s.getString("company")] ?: s.getString("company"), ext, s.getString("default_cell"))
            }
            val cells = root.each("cells") { c ->
                val versions = c.each("versions") { it.getString("version") to IndexVersion(it.getString("manifest_url"), it.getString("manifest_sha256")) }.toMap()
                val systems = c.optJSONArray("systems")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty() // absent in older indexes
                IndexCell(c.getString("id"), c.getString("name"), c.getJSONObject("channels").getString("stable"), versions, systems)
            }
            return Index(Instant.parse(root.getString("generated_at")), systems, cells)
        }
    }
}
