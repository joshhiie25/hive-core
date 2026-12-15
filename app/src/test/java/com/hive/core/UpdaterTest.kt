package com.hive.core

import com.hive.abi.IHiveService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Instant

class UpdaterTest {
    private val t1 = Instant.parse("2026-12-14T10:00:00Z")
    private val t2 = Instant.parse("2026-12-14T10:00:01Z")

    @Test fun firstIndexIsAccepted() = Updater.requireNotOlder(t1, null)

    @Test fun newerIndexIsAccepted() = Updater.requireNotOlder(t2, t1)

    @Test fun sameIndexAgainIsAccepted() = Updater.requireNotOlder(t1, t1)

    @Test fun olderIndexIsRefusedAsStale() {
        val e = assertThrows(HiveError::class.java) { Updater.requireNotOlder(t1, t2) }
        assertEquals(IHiveService.ERR_STALE, e.code)
    }
}
