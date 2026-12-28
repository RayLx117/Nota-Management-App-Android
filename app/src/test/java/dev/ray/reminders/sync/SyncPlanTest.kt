package dev.ray.reminders.sync

import dev.ray.reminders.sync.DriveSync.Entry
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncPlanTest {
    private fun e(hash: String, at: Long = 100) = Entry(hash, 1, at)
    private fun plan(local: Map<String, Pair<String, Long>>, remote: Map<String, Entry>, base: Map<String, String>) =
        DriveSync.plan(local, remote, remoteUpdatedAt = 100, base = base, now = 1_000)

    @Test fun firstBackupUploadsEverything() {
        val p = plan(mapOf("a" to ("1" to 5L), "b" to ("2" to 5L)), emptyMap(), emptyMap())
        assertEquals(setOf("a", "b"), p.push)
        assertEquals(emptyMap<String, String?>(), p.pull)
    }

    @Test fun unchangedDoesNothing() {
        val p = plan(mapOf("a" to ("1" to 5L)), mapOf("a" to e("1")), mapOf("a" to "1"))
        assertEquals(emptySet<String>(), p.push)
        assertEquals(emptyMap<String, String?>(), p.pull)
        assertEquals(mapOf("a" to "1"), p.agreed)
    }

    @Test fun onlyHereChangedUploads() {
        val p = plan(mapOf("a" to ("2" to 5L)), mapOf("a" to e("1")), mapOf("a" to "1"))
        assertEquals(setOf("a"), p.push)
    }

    @Test fun onlyDriveChangedDownloads() {
        val p = plan(mapOf("a" to ("1" to 5L)), mapOf("a" to e("2")), mapOf("a" to "1"))
        assertEquals(mapOf("a" to "2"), p.pull)
    }

    @Test fun deletionsTravelBothWays() {
        // Deleted here -> delete in Drive; deleted in Drive -> delete here.
        val p = plan(mapOf("b" to ("1" to 5L)), mapOf("a" to e("1")), mapOf("a" to "1", "b" to "1"))
        assertEquals(setOf("a"), p.push)
        assertEquals(mapOf("b" to null), p.pull)
    }

    @Test fun bothChangedNewerWins() {
        val newerHere = plan(mapOf("a" to ("2" to 500L)), mapOf("a" to e("3", at = 400)), mapOf("a" to "1"))
        assertEquals(setOf("a"), newerHere.push)
        val newerThere = plan(mapOf("a" to ("2" to 300L)), mapOf("a" to e("3", at = 400)), mapOf("a" to "1"))
        assertEquals(mapOf("a" to "3"), newerThere.pull)
    }

    @Test fun sameChangeOnBothSidesAgrees() {
        val p = plan(mapOf("a" to ("2" to 5L)), mapOf("a" to e("2")), mapOf("a" to "1"))
        assertEquals(emptySet<String>(), p.push)
        assertEquals(mapOf("a" to "2"), p.agreed)
    }

    @Test fun useDriveSeedPullsDrivesCopy() {
        // Linking with "Use Drive's copy" seeds base = this phone's hashes.
        val local = mapOf("a" to ("1" to 5L), "onlyHere" to ("9" to 5L))
        val p = plan(local, mapOf("a" to e("2"), "onlyThere" to e("7")), local.mapValues { it.value.first })
        assertEquals(mapOf("a" to "2", "onlyHere" to null, "onlyThere" to "7"), p.pull)
        assertEquals(emptySet<String>(), p.push)
    }
}
