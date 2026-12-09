package com.yagay.ListCleaner.domain

/** Pure ordering policy shared by manager cache transactions and JVM regression tests. */
internal object ObservedCachePolicy {
    fun isOlderSnapshot(capturedAt: Long, watermark: Long): Boolean = capturedAt < watermark

    fun newerDeltas(records: Collection<ObservedEntryRecord>, watermark: Long): List<ObservedEntryRecord> =
        records.filter { it.observedAt >= watermark }

    fun replace(existing: Collection<ObservedEntryRecord>, snapshot: Collection<ObservedEntryRecord>,
                capturedAt: Long): List<ObservedEntryRecord> =
        ObservedEntryCacheCodec.merge(snapshot, existing.filter { it.observedAt > capturedAt })
}
