package com.yagay.ListCleaner.data

import android.content.Context
import android.content.SharedPreferences
import com.yagay.ListCleaner.domain.IntentKind
import com.yagay.ListCleaner.domain.ObservedEntryCacheCodec
import com.yagay.ListCleaner.domain.ObservedEntryRecord
import com.yagay.ListCleaner.domain.OBSERVABLE_ENTRY_KINDS
import com.yagay.ListCleaner.domain.ObservedCachePolicy

/** Manager-owned per-user/per-kind storage. Every read/modify/write shares one process lock. */
internal class ObservedEntryCache(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun snapshot(): List<ObservedEntryRecord> = synchronized(lock) {
        if (!migrateLocal()) return@synchronized ObservedEntryCacheCodec.decode(prefs.getString(KEY_ENTRIES, null))
        snapshotLocked()
    }

    fun revisionToken(): Long = synchronized(lock) {
        migrateLocal()
        prefs.getLong(REVISION, 0L)
    }

    fun merge(entries: Collection<ObservedEntryRecord>): List<ObservedEntryRecord> {
        mergeVerified(entries)
        return snapshot()
    }

    fun mergeVerified(entries: Collection<ObservedEntryRecord>): Boolean = synchronized(lock) {
        if (!migrateLocal()) return@synchronized false
        val valid = entries.map { it.validatedOrNull() ?: return@synchronized false }
        val updates = linkedMapOf<String, String>()
        valid.groupBy { scope(IntentKind.valueOf(it.kind), it.userId) }.forEach { (key, records) ->
            val watermark = prefs.getLong(TIME_PREFIX + key, 0)
            val newer = ObservedCachePolicy.newerDeltas(records, watermark)
            if (newer.isEmpty()) return@forEach
            val merged = ObservedEntryCacheCodec.merge(ObservedEntryCacheCodec.decode(prefs.getString(key, null)), newer)
            val encoded = ObservedEntryCacheCodec.encode(merged)
            if (encoded.length > ObservedEntryCacheCodec.MAX_ENCODED_CHARS) return@synchronized false
            if (prefs.getString(key, null) != encoded) updates[key] = encoded
        }
        if (updates.isEmpty()) return@synchronized true
        commit { updates.forEach { (key, value) -> putString(key, value) } }
    }

    fun reconcileKind(kind: IntentKind, entries: List<ObservedEntryRecord>, userId: Int,
                      capturedAt: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        if (!migrateLocal() || kind !in OBSERVABLE_ENTRY_KINDS || userId !in 0..21474 ||
            capturedAt <= 0L || entries.size > ObservedEntryCacheCodec.MAX_ENTRIES) return@synchronized false
        if (entries.any { it.kind != kind.name || it.userId != userId || it.validatedOrNull() == null }) return@synchronized false
        val key = scope(kind, userId)
        val previous = prefs.getLong(TIME_PREFIX + key, 0L)
        if (ObservedCachePolicy.isOlderSnapshot(capturedAt, previous)) return@synchronized true // obsolete, terminal
        val current = ObservedEntryCacheCodec.decode(prefs.getString(key, null))
        // Observations arriving after the snapshot was taken must not be erased by it.
        val merged = ObservedCachePolicy.replace(current, entries, capturedAt)
        val encoded = ObservedEntryCacheCodec.encode(merged)
        if (encoded.length > ObservedEntryCacheCodec.MAX_ENCODED_CHARS) return@synchronized false
        if (previous == capturedAt && prefs.getString(key, null) == encoded) return@synchronized true
        commit {
            putString(key, encoded)
            putLong(TIME_PREFIX + key, capturedAt)
        }
    }

    fun replaceLauncherSnapshot(userId: Int, entries: List<ObservedEntryRecord>, capturedAt: Long = System.currentTimeMillis()): Boolean =
        reconcileKind(IntentKind.SHORTCUT_ITEM, entries, userId, capturedAt)

    fun needsRemoteMigration(userId: Int): Boolean = synchronized(lock) {
        !prefs.getBoolean(REMOTE_MIGRATED + userId, false)
    }

    /** Import legacy remote observations once per user. Never replace a current local snapshot. */
    fun synchronizeRemoteEncoded(legacyEncoded: String?, segmentedEncoded: Map<IntentKind, String?> = emptyMap(),
                                 userId: Int = 0): List<ObservedEntryRecord> = synchronized(lock) {
        if (!migrateLocal()) return@synchronized ObservedEntryCacheCodec.decode(prefs.getString(KEY_ENTRIES, null))
        val marker = REMOTE_MIGRATED + userId
        if (!prefs.getBoolean(marker, false)) {
            val legacy = ObservedEntryCacheCodec.decode(legacyEncoded).filter { it.userId == userId } +
                segmentedEncoded.flatMap { (kind, encoded) ->
                    ObservedEntryCacheCodec.decode(encoded).filter { it.userId == userId && it.kind == kind.name }
                }
            val safe = legacy.filter {
                prefs.getLong(TIME_PREFIX + scope(IntentKind.valueOf(it.kind), it.userId), 0L) == 0L &&
                    !prefs.getBoolean("observed_authority_${it.kind}_${it.userId}", false) &&
                    !(it.kind == IntentKind.SHORTCUT_ITEM.name &&
                        prefs.getBoolean("launcher_authority_user_${it.userId}", false))
            }
            if (mergeVerified(safe)) prefs.edit().putBoolean(marker, true).commit()
        }
        snapshotLocked()
    }

    fun prune(validKeys: Set<String>) = synchronized(lock) {
        if (validKeys.isEmpty() || !migrateLocal()) return@synchronized
        val updates = linkedMapOf<String, String>()
        prefs.all.forEach { (key, value) ->
            if (key.startsWith(SCOPE_PREFIX) && value is String) {
                val current = ObservedEntryCacheCodec.decode(value)
                val kept = current.filter { it.key in validKeys }
                if (kept.size != current.size) updates[key] = ObservedEntryCacheCodec.encode(kept)
            }
        }
        if (updates.isNotEmpty()) commit { updates.forEach { (key, value) -> putString(key, value) } }
        Unit
    }

    private fun snapshotLocked(): List<ObservedEntryRecord> = prefs.all.asSequence()
        .filter { (key, value) -> key.startsWith(SCOPE_PREFIX) && value is String }
        .flatMap { (_, value) -> ObservedEntryCacheCodec.decode(value as String).asSequence() }
        .sortedByDescending { it.observedAt }.toList()

    private fun migrateLocal(): Boolean {
        if (prefs.getBoolean(LOCAL_MIGRATED, false)) return true
        val legacy = ObservedEntryCacheCodec.decode(prefs.getString(KEY_ENTRIES, null))
        val groups = legacy.groupBy { scope(IntentKind.valueOf(it.kind), it.userId) }
        return commit {
            groups.forEach { (key, records) ->
                if (!prefs.contains(key)) putString(key, ObservedEntryCacheCodec.encode(records))
                val user = records.first().userId
                val kind = records.first().kind
                if ((kind == IntentKind.SHORTCUT_ITEM.name && prefs.getBoolean("launcher_authority_user_$user", false)) ||
                    prefs.getBoolean("observed_authority_${kind}_$user", false)) {
                    putLong(TIME_PREFIX + key, records.maxOf { it.observedAt })
                }
            }
            putBoolean(LOCAL_MIGRATED, true)
        }
    }

    private fun commit(block: SharedPreferences.Editor.() -> Unit): Boolean =
        prefs.edit().apply(block).putLong(REVISION, prefs.getLong(REVISION, 0L) + 1L).commit()

    companion object {
        private val lock = Any()
        const val REMOTE_KEY = "observed_entries_v1"
        private const val REMOTE_KIND_PREFIX = "observed_entries_v2_kind_"
        private const val PREFS = "observed_entries_cache"
        private const val KEY_ENTRIES = "entries_v1"
        private const val LOCAL_MIGRATED = "scoped_migration_v1"
        private const val REMOTE_MIGRATED = "remote_migration_v1_"
        private const val SCOPE_PREFIX = "scope_v1_"
        private const val TIME_PREFIX = "snapshot_time_"
        private const val REVISION = "revision_v1"
        private fun scope(kind: IntentKind, userId: Int) = "$SCOPE_PREFIX${userId}_${kind.name}"
        fun remoteKey(kind: IntentKind, userId: Int = 0): String =
            REMOTE_KIND_PREFIX + kind.name + if (userId == 0) "" else "_user_$userId"
        fun isRemoteKey(key: String?): Boolean =
            key == REMOTE_KEY || key?.startsWith(REMOTE_KIND_PREFIX) == true
    }
}
