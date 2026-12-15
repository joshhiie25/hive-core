package com.hive.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest

/**
 * A game is identified by the SHA-1 of its ROM, the digest No-Intro lists, so its saves follow the
 * content and not the file name.
 */
object GameId {
    /** Hex SHA-1 of the whole file. Reads by position, so the file offset (shared with the cell's descriptor) does not move. */
    fun of(channel: FileChannel): String {
        val sha = MessageDigest.getInstance("SHA-1")
        val buf = ByteBuffer.allocate(1 shl 20)
        var pos = 0L
        while (true) {
            buf.clear()
            val n = channel.read(buf, pos)
            if (n <= 0) break
            sha.update(buf.array(), 0, n)
            pos += n
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    /** What the game id was before it became a hash: the file name. Kept to find saves made by older versions. */
    fun legacy(fileName: String): String = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")

    /**
     * Folder for this game's saves, `<root>/<system>/<id>`. A folder an older version left under the file name is
     * moved there once, unless the hash folder already exists (then it is left alone, never merged or overwritten).
     */
    fun saveDir(root: File, system: String, id: String, fileName: String): File {
        val dir = File(root, "$system/$id")
        val old = File(root, "$system/${legacy(fileName)}")
        if (!dir.exists() && old.isDirectory) {
            dir.parentFile?.mkdirs()
            old.renameTo(dir)
        }
        dir.mkdirs()
        return dir
    }
}
