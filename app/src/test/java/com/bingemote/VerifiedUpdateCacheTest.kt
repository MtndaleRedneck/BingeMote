package com.bingemote

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class VerifiedUpdateCacheTest {
    @Test fun staleCacheNeverReachesVerificationOrInstaller() {
        val dir = Files.createTempDirectory("update-cache").toFile()
        try {
            val old = File(dir, "old").apply { writeText("stale") }
            val fresh = File(dir, "fresh").apply { writeText("current") }
            var checks = 0
            val picked = selectVerifiedUpdate(old, { false }, {
                checks++
                assertEquals(fresh, it)
            }, { assertFalse(old.exists()); fresh })
            assertEquals(fresh, picked)
            assertEquals(1, checks)
        } finally { dir.deleteRecursively() }
    }

    @Test fun matchingCacheStillMustPassVerification() {
        val dir = Files.createTempDirectory("update-cache").toFile()
        try {
            val cached = File(dir, "cached").apply { writeText("matching") }
            val fresh = File(dir, "fresh").apply { writeText("current") }
            val checked = mutableListOf<File>()
            assertThrows(Updater.Failure::class.java) {
                selectVerifiedUpdate(cached, { true }, {
                    checked += it
                    throw Updater.Failure("Refused by fixture")
                }, { fresh })
            }
            assertEquals(listOf(cached, fresh), checked)
            assertFalse(cached.exists())
            assertFalse(fresh.exists())
        } finally { dir.deleteRecursively() }
    }
    @Test fun launchIntervalSkipsEarlyChecksAndStampsOnlyAnsweredFeeds() = kotlinx.coroutines.runBlocking {
        val interval = 6L * 60 * 60 * 1000
        val stamps = mutableListOf<Long>()
        val offer = UpdateInfo("99.0.0", emptyList(), "https://example.test/update.apk", 9L, null)
        assertNull(checkUpdateOnLaunch({ interval - 1 }, 0L, { error("checked early") }, stamps::add))
        assertNull(checkUpdateOnLaunch({ interval }, 0L, { Updater.CheckOutcome.Unavailable }, stamps::add))
        assertTrue(stamps.isEmpty())
        assertNull(checkUpdateOnLaunch({ interval + 1 }, 0L, { Updater.CheckOutcome.NoRelease }, stamps::add))
        assertNull(checkUpdateOnLaunch({ interval + 2 }, 0L, { Updater.CheckOutcome.UpToDate }, stamps::add))
        assertEquals(offer, checkUpdateOnLaunch({ interval + 3 }, 0L, { Updater.CheckOutcome.Newer(offer) }, stamps::add))
        assertEquals(listOf(interval + 1, interval + 2, interval + 3), stamps)
    }

}
