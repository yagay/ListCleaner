package com.yagay.ListCleaner.domain

import org.junit.Assert.*
import org.junit.Test

class ObservedCachePolicyTest {
    private fun row(name: String, at: Long, user: Int = 0) =
        ObservedEntryRecord(IntentKind.DIRECT_SHARE.name, "com.example.$name", "Shortcut", observedAt = at, userId = user)

    @Test fun oldSnapshotsAreIgnored() {
        assertTrue(ObservedCachePolicy.isOlderSnapshot(100, 200))
        assertFalse(ObservedCachePolicy.isOlderSnapshot(200, 200))
    }

    @Test fun completeEmptySnapshotRemovesOldRowsButPreservesNewerDeltas() {
        val old = row("old", 100)
        val newer = row("new", 300)
        val result = ObservedCachePolicy.replace(listOf(old, newer), emptyList(), 200)
        assertEquals(listOf(newer), result)
    }

    @Test fun staleDeltasCannotResurrectDeletedRows() {
        val newer = row("new", 201)
        assertEquals(listOf(newer), ObservedCachePolicy.newerDeltas(listOf(row("old", 100), newer), 200))
    }
}
