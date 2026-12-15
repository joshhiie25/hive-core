package com.hive.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CellStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val store by lazy { CellStore(tmp.newFolder("cells")) }

    private fun install(version: String) {
        val dir = store.staging("mgba", version)
        java.io.File(dir, "cell.so").writeText("lib $version")
        java.io.File(dir, "manifest.json").writeText("{}")
        store.commit("mgba", version)
    }

    @Test fun commitActivatesAndKeepsHistory() {
        install("1.0.0"); install("1.1.0")
        assertEquals("1.1.0", store.current("mgba"))
        assertEquals(listOf("1.0.0", "1.1.0"), store.installed("mgba"))
        assertFalse(store.library("mgba", "1.1.0").canWrite())
    }

    @Test fun rollbackGoesBackAndRejectsTheVersion() {
        install("1.0.0"); install("1.1.0")
        assertEquals("1.0.0", store.rollback("mgba"))
        assertEquals("1.0.0", store.current("mgba"))
        assertTrue("1.1.0" in store.state("mgba").bad)
        assertFalse(store.library("mgba", "1.1.0").exists()) // rejected version's files are gone
        assertNull(store.rollback("mgba")) // nothing older left
        assertEquals("1.0.0", store.current("mgba"))
    }

    @Test fun activateSwitchesWithoutRejectingOrDeleting() {
        install("1.0.0"); install("1.1.0")
        assertTrue(store.activate("mgba", "1.0.0"))
        assertEquals("1.0.0", store.current("mgba"))
        assertTrue(store.state("mgba").bad.isEmpty())
        assertTrue(store.library("mgba", "1.1.0").exists()) // the one left is still there
        assertTrue(store.activate("mgba", "1.1.0")) // and can come back
        assertEquals("1.1.0", store.current("mgba"))
        assertFalse(store.activate("mgba", "9.9.9")) // not installed
        assertEquals("1.1.0", store.current("mgba"))
    }

    @Test fun rollbackSkipsVersionsAlreadyBad() {
        install("1.0.0"); install("1.1.0"); install("1.2.0")
        store.rollback("mgba") // 1.2.0 bad -> 1.1.0
        install("1.3.0")
        assertEquals("1.1.0", store.rollback("mgba"))
        assertEquals("1.1.0", store.current("mgba"))
    }

    @Test fun crashedLaunchRollsBackOnTheNextOne() {
        install("1.0.0"); install("1.1.0")
        assertEquals("1.1.0", store.beginLaunch("mgba")!!.version)
        // the process died: endLaunch was never called
        val next = store.beginLaunch("mgba")!!
        assertEquals("1.0.0", next.version)
        assertEquals("1.1.0", next.rolledBackFrom)
        assertTrue("1.1.0" in store.state("mgba").bad)
    }

    @Test fun stableLaunchLeavesTheVersionAlone() {
        install("1.0.0"); install("1.1.0")
        store.beginLaunch("mgba"); store.endLaunch("mgba")
        val next = store.beginLaunch("mgba")!!
        assertEquals("1.1.0", next.version)
        assertNull(next.rolledBackFrom)
    }

    @Test fun onlyVersionThatCrashesIsFlaggedNotRemoved() {
        install("1.0.0")
        store.beginLaunch("mgba")
        val next = store.beginLaunch("mgba")!!
        assertEquals("1.0.0", next.version)
        assertTrue("1.0.0" in store.state("mgba").bad)
    }

    @Test fun reinstallingClearsTheBadMark() {
        install("1.0.0"); install("1.1.0")
        store.rollback("mgba")
        install("1.1.0")
        assertEquals("1.1.0", store.current("mgba"))
        assertFalse("1.1.0" in store.state("mgba").bad)
    }

    @Test fun onlyTheLastThreeVersionsStayOnDisk() {
        listOf("1.0.0", "1.1.0", "1.2.0", "1.3.0", "1.4.0").forEach(::install)
        assertEquals(listOf("1.2.0", "1.3.0", "1.4.0"), store.installed("mgba"))
        assertFalse(store.library("mgba", "1.0.0").exists())
    }

    @Test fun namesThatBecomePathsAreValidated() {
        for (bad in listOf("../x", "A", "")) {
            try { store.current(bad); throw AssertionError("accepted id '$bad'") } catch (_: IllegalArgumentException) {}
        }
        try { store.staging("mgba", "../../1.0.0"); throw AssertionError("accepted version") } catch (_: IllegalArgumentException) {}
    }

    @Test fun unknownCellsDoNotCreateDirectories() {
        assertNull(store.current("nes"))
        assertEquals(emptyList<String>(), store.ids())
    }
}
