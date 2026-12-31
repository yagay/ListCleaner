package com.yagay.ListCleaner.xposed

import android.content.Context
import android.content.SharedPreferences
import com.yagay.ListCleaner.domain.IntentKind
import com.yagay.ListCleaner.domain.ObservedEntryCacheCodec
import com.yagay.ListCleaner.domain.ObservedEntryRecord
import com.yagay.ListCleaner.domain.OBSERVABLE_ENTRY_KINDS
import com.yagay.ListCleaner.domain.RuntimeCaptureContract
import com.yagay.ListCleaner.runtime.HookCaptureMailbox

/** Compatibility facade for existing adapters. RemotePreferences is never written.
 * True means queued in the local capture worker, NOT persisted by the manager.
 */
internal class RemoteObservedEntryPersistence(
    @Suppress("UNUSED_PARAMETER") preferences: SharedPreferences,
    private val record: (String) -> Unit,
    private val contextProvider: () -> Context? = ::defaultAppContext,
) {
    private val logger = HookLogger(record)

    fun merge(entries: Collection<ObservedEntryRecord>): Boolean {
        if (entries.isEmpty()) return true
        val grouped = entries.mapNotNull { entry ->
            val valid = entry.validatedOrNull() ?: return@mapNotNull null
            val kind = runCatching { IntentKind.valueOf(valid.kind) }.getOrNull() ?: return@mapNotNull null
            (kind to valid.userId) to valid
        }.groupBy({ it.first }, { it.second })
        var allQueued = grouped.isNotEmpty()
        grouped.forEach { (scope, values) ->
            if (!enqueue(scope.first, scope.second, values, RuntimeCaptureContract.OP_MERGE)) allQueued = false
        }
        return allQueued
    }

    fun replaceKind(kind: IntentKind, entries: Collection<ObservedEntryRecord>, userId: Int = 0): Boolean {
        if (kind !in OBSERVABLE_ENTRY_KINDS || userId !in 0..21474 ||
            entries.size > ObservedEntryCacheCodec.MAX_ENTRIES) return false
        val scoped = entries.map { entry ->
            entry.validatedOrNull()?.takeIf { it.kind == kind.name && it.userId == userId }
                ?: return false
        }
        return enqueue(kind, userId, scoped, RuntimeCaptureContract.OP_REPLACE_KIND)
    }

    private fun enqueue(kind: IntentKind, userId: Int, records: List<ObservedEntryRecord>, op: String): Boolean {
        val capturedAt = System.currentTimeMillis()
        val work: () -> Unit = {
            val ctx = contextProvider()?.let { it.applicationContext ?: it }
            if (ctx == null || !HookCaptureMailbox.storeObserved(ctx, kind, userId, op, capturedAt, records)) {
                failure("OBSERVED_CACHE_QUEUE_FAILED kind=$kind user=$userId")
            }
        }
        val queued = if (op == RuntimeCaptureContract.OP_REPLACE_KIND)
            HookTaskScheduler.captureLatest("observed/$kind/$userId", work)
        else HookTaskScheduler.capture(work)
        if (!queued) failure("OBSERVED_CACHE_QUEUE_FULL kind=$kind user=$userId")
        return queued
    }

    private fun failure(message: String) = logger.failure { message }

    fun shutdown() {
        // SharedBackgroundExecutor is shut down once by ListCleanerModule.onHotReloading().
    }

    private companion object {
        fun defaultAppContext(): Context? = runCatching {
            val threadClass = Class.forName("android.app.ActivityThread")
            val thread = threadClass.getDeclaredMethod("currentActivityThread")
                .apply { isAccessible = true }.invoke(null)
            val app = threadClass.getDeclaredMethod("currentApplication")
                .apply { isAccessible = true }.invoke(null) as? Context
            app ?: thread?.let {
                threadClass.getDeclaredMethod("getSystemContext")
                    .apply { isAccessible = true }.invoke(it) as? Context
            }
        }.getOrNull()
    }
}
