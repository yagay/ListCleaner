package com.yagay.ListCleaner.xposed

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.UserHandle
import android.os.UserManager
import com.yagay.ListCleaner.domain.IntentKind
import com.yagay.ListCleaner.domain.RuntimeCaptureContract
import com.yagay.ListCleaner.domain.RuntimeInterfaceSnapshot
import com.yagay.ListCleaner.domain.RuntimeInterfaceSnapshotCodec
import java.util.concurrent.Executors

/**
 * Captures only component and package identifiers. Never write Hook RemotePreferences:
 * the LSPosed remote store is read-only inside hooked processes on supported builds.
 * Transport on a worker through an authenticated manager-owned provider instead.
 */
internal class RuntimeInterfaceCaptureWriter(
    private val record: (String) -> Unit,
) {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ListCleaner-InterfaceCapture").apply { isDaemon = true }
    }
    private val diagnosticLimiter = HookDiagnosticRateLimiter()
    private val failureLimiter = HookDiagnosticRateLimiter(maxEventsPerWindow = 4, windowMillis = 60_000L)
    private var lastKey = ""
    private var lastContent = ""
    private var lastMillis = 0L

    fun publish(
        kind: IntentKind,
        source: String,
        userId: Int,
        packages: Collection<String>,
        callerPackage: String = "",
        components: Collection<String> = emptyList(),
        componentLabels: Map<String, String> = emptyMap(),
        callerUid: Int = -1,
        requestAction: String = "",
        requestMimeType: String = "",
        requestHost: String = "",
        requestToken: String = "",
        resolverOrdered: Boolean = false,
        context: Context? = null,
    ) {
        val uniquePackages = packages.distinct()
        val uniqueComponents = components.distinct()
        val snapshot = RuntimeInterfaceSnapshot(
            kind = kind.name, source = source, callerUserId = userId,
            callerPackage = callerPackage,
            callerUid = callerUid, requestAction = requestAction,
            requestMimeType = requestMimeType, requestHost = requestHost,
            requestToken = requestToken,
            capturedAtMillis = System.currentTimeMillis(),
            packages = uniquePackages.take(RuntimeInterfaceSnapshotCodec.MAX_PACKAGES),
            components = uniqueComponents.take(RuntimeInterfaceSnapshotCodec.MAX_PACKAGES),
            componentLabels = componentLabels.filterKeys {
                it in uniqueComponents.take(RuntimeInterfaceSnapshotCodec.MAX_PACKAGES)
            },
            totalPackages = uniquePackages.size, totalComponents = uniqueComponents.size,
            truncated = uniquePackages.size > RuntimeInterfaceSnapshotCodec.MAX_PACKAGES ||
                uniqueComponents.size > RuntimeInterfaceSnapshotCodec.MAX_PACKAGES,
        )
        // Bind to immutable identifiers before enqueue: never retain a Resolver Activity.
        executor.execute {
            runCatching {
                val encoded = RuntimeInterfaceSnapshotCodec.encode(snapshot)
                if (encoded.isBlank()) {
                    recordDiagnostic("RUNTIME_RETURN_CAPTURE_SKIPPED kind=$kind reason=unencodable")
                    return@execute
                }
                val key = "$kind/$source/$userId/$callerUid/$requestAction/$requestMimeType/$requestHost"
                // RoleController/ShortcutService return package-only lists.
                // Component-only deduplication incorrectly drops a changed package list.
                val digest = buildString {
                    append(snapshot.packages.size)
                    append(':')
                    snapshot.packages.forEach {
                        append(it.length).append(':').append(it)
                    }
                    append('|').append(snapshot.components.size).append(':')
                    snapshot.components.forEach {
                        append(it.length).append(':').append(it)
                        snapshot.componentLabels[it]?.let { label ->
                            append('@').append(label.length).append(':').append(label)
                        }
                    }
                }
                val now = System.currentTimeMillis()
                if (key == lastKey && digest == lastContent && now - lastMillis in 0L..1200L) {
                    return@execute
                }
                val ctx = context?.applicationContext ?: context ?: findFrameworkContext()
                if (ctx == null) {
                    recordFailure("RUNTIME_RETURN_CAPTURE_FAILED kind=$kind error=no_framework_context")
                    return@execute
                }
                // Wait until User 0 CE storage is unlocked and the manager provider is published.
                // During Direct Boot or app update, ContentResolver.call throws IllegalArgumentException.
                val userManager = runCatching { ctx.getSystemService(UserManager::class.java) }.getOrNull()
                val user0Unlocked = runCatching {
                    userManager?.isUserUnlocked(UserHandle.getUserHandleForUid(0))
                }.getOrNull() ?: userManager?.isUserUnlocked
                if (user0Unlocked == false) {
                    recordDiagnostic("RUNTIME_RETURN_CAPTURE_SKIPPED kind=$kind reason=user_locked")
                    return@execute
                }
                // Never cold-start the manager UI process from system_server just to write a
                // passive capture snapshot; ColorOS kills it immediately and triggers am_wtf.
                if (android.os.Process.myUid() == android.os.Process.SYSTEM_UID && !isManagerRunning(ctx)) {
                    recordDiagnostic("RUNTIME_RETURN_CAPTURE_SKIPPED kind=$kind reason=manager_not_running")
                    return@execute
                }
                @Suppress("DEPRECATION")
                val providerInfo = runCatching {
                    ctx.packageManager.resolveContentProvider(RuntimeCaptureContract.AUTHORITY, 0)
                }.getOrNull()
                if (providerInfo == null) {
                    recordDiagnostic("RUNTIME_RETURN_CAPTURE_SKIPPED kind=$kind reason=provider_unavailable")
                    return@execute
                }
                val extras = Bundle().apply {
                    putString("kind", kind.name)
                    putString(RuntimeCaptureContract.KEY_SNAPSHOT, encoded)
                    putBoolean(RuntimeCaptureContract.KEY_ORDERED, resolverOrdered)
                }
                val uri = Uri.parse("content://${RuntimeCaptureContract.AUTHORITY}")
                val client = ctx.contentResolver.acquireUnstableContentProviderClient(uri)
                if (client == null) {
                    recordDiagnostic("RUNTIME_RETURN_CAPTURE_SKIPPED kind=$kind reason=client_unavailable")
                    return@execute
                }
                val result = try {
                    client.call(RuntimeCaptureContract.METHOD_PUBLISH, null, extras)
                } finally {
                    client.close()
                }
                if (result?.getBoolean("accepted", false) != true) {
                    recordDiagnostic("RUNTIME_RETURN_CAPTURE_SKIPPED kind=$kind reason=receiver_rejected")
                    return@execute
                }
                lastKey = key
                lastContent = digest
                lastMillis = now
                recordDiagnostic("RUNTIME_RETURN_CAPTURE_DELIVERED kind=$kind source=$source count=${snapshot.totalComponents}")
            }.onFailure {
                val unknownUri = it is IllegalArgumentException &&
                    it.message?.contains("Unknown", ignoreCase = true) == true
                if (unknownUri || it is android.os.DeadObjectException) {
                    recordDiagnostic("RUNTIME_RETURN_CAPTURE_SKIPPED kind=$kind reason=${if (unknownUri) "provider_unknown" else "provider_died"}")
                } else {
                    val detail = it.message?.replace('\n', ' ')?.take(120) ?: "none"
                    recordFailure("RUNTIME_RETURN_CAPTURE_FAILED kind=$kind error=${it.javaClass.name} message=$detail")
                }
            }
        }
    }

    private fun recordDiagnostic(message: String) {
        if (!RuntimeDiagnosticState.enabled) return
        if (diagnosticLimiter.allow(message)) record(message)
    }

    private fun recordFailure(message: String) {
        if (failureLimiter.allow(message)) record(message)
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    /** Works in both the system_server hook and the standalone IntentResolver process. */
    private fun findFrameworkContext(): Context? = runCatching {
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

internal fun isManagerRunning(ctx: Context): Boolean = runCatching {
    val am = ctx.getSystemService(android.app.ActivityManager::class.java) ?: return false
    am.runningAppProcesses?.any { proc ->
        proc.processName == "com.yagay.ListCleaner"
    } == true
}.getOrDefault(false)
