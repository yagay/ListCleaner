package com.yagay.ListCleaner.xposed

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.UserHandle
import android.os.UserManager
import com.yagay.ListCleaner.data.ObservedEntryCache
import com.yagay.ListCleaner.domain.IntentKind
import com.yagay.ListCleaner.domain.ObservedEntryCacheCodec
import com.yagay.ListCleaner.domain.ObservedEntryRecord
import com.yagay.ListCleaner.domain.RuntimeCaptureContract
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Persists runtime-observed entries via RemotePreferences when writable, or falls back to
 * the manager's authenticated [RuntimeCaptureProvider] when RemotePreferences is read-only.
 */
internal class RemoteObservedEntryPersistence(
    private val preferences: SharedPreferences,
    private val record: (String) -> Unit,
    private val contextProvider: () -> Context? = ::defaultAppContext,
) {
    @Volatile
    private var remotePrefsReadOnly = false
    private val lastPublishedByScope = ConcurrentHashMap<String, String>()
    private val failureLimiter = HookDiagnosticRateLimiter(maxEventsPerWindow = 4, windowMillis = 60_000L)
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ListCleaner-ObservedCache").apply { isDaemon = true }
    }

    /**
     * Delta-style observations are isolated by kind so independent Xposed processes never race on
     * one aggregate JSON value. The read/merge/write cycle is now scoped to one logical surface.
     */
    fun merge(entries: Collection<ObservedEntryRecord>): Boolean {
        if (entries.isEmpty()) return true
        val grouped = entries.mapNotNull { candidate ->
            val validated = candidate.validatedOrNull() ?: return@mapNotNull null
            val kind = runCatching { IntentKind.valueOf(validated.kind) }.getOrNull()
                ?: return@mapNotNull null
            (kind to validated.userId) to validated
        }.groupBy({ it.first }, { it.second })
        return grouped.all { (scope, values) ->
            val (kind, userId) = scope
            val key = ObservedEntryCache.remoteKey(kind, userId)
            if (remotePrefsReadOnly) {
                publishMergeViaProvider(kind, userId, values)
                true
            } else {
                update(key, kind, userId, values) { previous ->
                    ObservedEntryCacheCodec.merge(previous, values)
                }
            }
        }
    }

    /**
     * Replace one authority surface without reading or rewriting other kinds. Empty snapshots are
     * meaningful and therefore still write an encoded empty list for this kind.
     */
    fun replaceKind(kind: IntentKind, entries: Collection<ObservedEntryRecord>, userId: Int = 0): Boolean {
        val scoped = entries.mapNotNull(ObservedEntryRecord::validatedOrNull)
            .filter { it.kind == kind.name && it.userId == userId }
        val signature = contentSignature(scoped)
        val scopeKey = "${kind.name}:$userId"
        if (lastPublishedByScope[scopeKey] == signature) return true
        val encoded = ObservedEntryCacheCodec.encode(scoped)
        if (encoded.length > ObservedEntryCacheCodec.MAX_ENCODED_CHARS) return false

        if (!remotePrefsReadOnly) {
            val writeResult = runCatching {
                preferences.edit()
                    .putString(ObservedEntryCache.remoteKey(kind, userId), encoded)
                    .commit()
            }
            if (writeResult.isSuccess) {
                if (writeResult.getOrDefault(false)) {
                    lastPublishedByScope[scopeKey] = signature
                    return true
                }
            } else {
                val error = writeResult.exceptionOrNull()
                if (error is UnsupportedOperationException) {
                    remotePrefsReadOnly = true
                } else if (error != null) {
                    recordFailure("OBSERVED_CACHE_WRITE_FAILED kind=${kind.name} error=${error.javaClass.name}")
                    return false
                }
            }
        }
        publishReplaceViaProvider(kind, userId, encoded, scopeKey, signature)
        return true
    }

    @Synchronized
    private fun update(
        key: String,
        kind: IntentKind,
        userId: Int,
        delta: List<ObservedEntryRecord>,
        transform: (List<ObservedEntryRecord>) -> List<ObservedEntryRecord>,
    ): Boolean {
        val writeResult = runCatching {
            val previousEncoded = preferences.getString(key, null)
            val previous = ObservedEntryCacheCodec.decode(previousEncoded)
            val encoded = ObservedEntryCacheCodec.encode(transform(previous))
            if (encoded == previousEncoded) return@runCatching true
            check(encoded.length <= ObservedEntryCacheCodec.MAX_ENCODED_CHARS)
            preferences.edit().putString(key, encoded).commit()
        }
        if (writeResult.isSuccess) return writeResult.getOrDefault(false)
        val error = writeResult.exceptionOrNull()
        if (error is UnsupportedOperationException) {
            remotePrefsReadOnly = true
            publishMergeViaProvider(kind, userId, delta)
            return true
        }
        if (error != null) {
            recordFailure("OBSERVED_CACHE_WRITE_FAILED key=$key error=${error.javaClass.name}")
        }
        return false
    }

    private fun publishReplaceViaProvider(
        kind: IntentKind,
        userId: Int,
        encoded: String,
        scopeKey: String,
        signature: String,
    ) {
        if (encoded.length > RuntimeCaptureContract.MAX_IPC_CHARS) return
        executor.execute {
            if (sendToProvider(RuntimeCaptureContract.OP_REPLACE_KIND, kind, userId, encoded)) {
                lastPublishedByScope[scopeKey] = signature
            }
        }
    }

    private fun publishMergeViaProvider(
        kind: IntentKind,
        userId: Int,
        entries: List<ObservedEntryRecord>,
    ) {
        val encoded = ObservedEntryCacheCodec.encode(entries)
        if (encoded.isBlank() || encoded.length > RuntimeCaptureContract.MAX_IPC_CHARS) return
        val digestKey = "merge:${kind.name}:$userId"
        val signature = contentSignature(entries)
        if (lastPublishedByScope[digestKey] == signature) return
        executor.execute {
            if (sendToProvider(RuntimeCaptureContract.OP_MERGE, kind, userId, encoded)) {
                lastPublishedByScope[digestKey] = signature
            }
        }
    }

    private fun contentSignature(entries: Collection<ObservedEntryRecord>): String =
        entries.asSequence()
            .sortedBy { it.key }
            .joinToString("\n") {
                "${it.key}|${it.label}|${it.activityClass.orEmpty()}|${it.directShareFamilies.sorted().joinToString(",")}"
            }

    private fun sendToProvider(op: String, kind: IntentKind, userId: Int, encoded: String): Boolean {
        val ctx = contextProvider()?.let { it.applicationContext ?: it } ?: return false
        val userManager = runCatching { ctx.getSystemService(UserManager::class.java) }.getOrNull()
        val user0Unlocked = runCatching {
            userManager?.isUserUnlocked(UserHandle.getUserHandleForUid(0))
        }.getOrNull() ?: userManager?.isUserUnlocked
        if (user0Unlocked == false) return false
        if (android.os.Process.myUid() == android.os.Process.SYSTEM_UID && !isManagerRunning(ctx)) {
            return false
        }
        @Suppress("DEPRECATION")
        val resolved = runCatching {
            ctx.packageManager.resolveContentProvider(RuntimeCaptureContract.AUTHORITY, 0)
        }.getOrNull() ?: return false
        if (!resolved.exported) return false
        return runCatching {
            val extras = Bundle().apply {
                putString(RuntimeCaptureContract.KEY_OBSERVED_OP, op)
                putString(RuntimeCaptureContract.KEY_OBSERVED_KIND, kind.name)
                putInt(RuntimeCaptureContract.KEY_OBSERVED_USER, userId)
                putString(RuntimeCaptureContract.KEY_OBSERVED_ENTRIES, encoded)
            }
            val uri = Uri.parse("content://${RuntimeCaptureContract.AUTHORITY}")
            val client = ctx.contentResolver.acquireUnstableContentProviderClient(uri)
                ?: return@runCatching false
            val result = try {
                client.call(RuntimeCaptureContract.METHOD_PUBLISH_OBSERVED, null, extras)
            } finally {
                client.close()
            }
            result?.getBoolean("accepted", false) == true
        }.onFailure { error ->
            if (error !is IllegalArgumentException && error !is android.os.DeadObjectException) {
                recordFailure(
                    "OBSERVED_CACHE_WRITE_FAILED kind=${kind.name} error=${error.javaClass.name}"
                )
            }
        }.getOrDefault(false)
    }

    private fun recordFailure(message: String) {
        if (failureLimiter.allow(message)) record(message)
    }

    fun shutdown() {
        executor.shutdownNow()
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

