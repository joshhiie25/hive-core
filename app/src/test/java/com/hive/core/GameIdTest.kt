package com.hive.core

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GameIdTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun idOf(bytes: ByteArray): Pair<String, Long> {
        val f = tmp.newFile().apply { writeBytes(bytes) }
        RandomAccessFile(f, "r").use { raf ->
            val id = GameId.of(raf.channel)
            return id to raf.filePointer // the offset must not move
        }
    }

    @Test fun hashIsSha1AndLeavesTheOffsetAlone() {
        val (id, offset) = idOf("abc".toByteArray())
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", id)
        assertEquals(0L, offset)
    }

    @Test fun hashCoversFilesLargerThanTheReadBuffer() {
        val big = ByteArray((3 shl 20) + 17) { (it % 251).toByte() }
        val expect = java.security.MessageDigest.getInstance("SHA-1").digest(big).joinToString("") { "%02x".format(it) }
        assertEquals(expect, idOf(big).first)
    }

    @Test fun sameContentUnderAnotherNameGivesTheSameId() {
        assertEquals(idOf("rom".toByteArray()).first, idOf("rom".toByteArray()).first)
        assertFalse(idOf("rom".toByteArray()).first == idOf("rom2".toByteArray()).first)
    }

    @Test fun oldNameFolderIsMovedOnceToTheHashFolder() {
        val root = tmp.newFolder("saves")
        File(root, "gba/Game_Name.gba").mkdirs()
        File(root, "gba/Game_Name.gba/battery.sav").writeText("save")
        val dir = GameId.saveDir(root, "gba", "abc123", "Game Name.gba")
        assertEquals(File(root, "gba/abc123"), dir)
        assertEquals("save", File(dir, "battery.sav").readText())
        assertFalse(File(root, "gba/Game_Name.gba").exists())
    }

    @Test fun existingHashFolderIsNeverOverwritten() {
        val root = tmp.newFolder("saves")
        File(root, "gba/abc123").mkdirs()
        File(root, "gba/abc123/battery.sav").writeText("new")
        File(root, "gba/Game_Name.gba").mkdirs()
        File(root, "gba/Game_Name.gba/battery.sav").writeText("old")
        val dir = GameId.saveDir(root, "gba", "abc123", "Game Name.gba")
        assertEquals("new", File(dir, "battery.sav").readText())
        assertTrue(File(root, "gba/Game_Name.gba/battery.sav").exists()) // left where it was
    }

    @Test fun firstLaunchCreatesTheFolder() {
        val dir = GameId.saveDir(tmp.newFolder("saves"), "gba", "abc123", "x.gba")
        assertTrue(dir.isDirectory)
    }
}
