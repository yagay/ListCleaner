package com.yagay.ListCleaner.xposed

import android.content.Context
import android.os.Bundle
import com.yagay.ListCleaner.runtime.HookCaptureMailbox
import android.os.UserManager
import android.content.pm.LauncherApps
import android.content.pm.ShortcutInfo
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.util.Log
import com.yagay.ListCleaner.domain.ObservedEntryCacheCodec
import com.yagay.ListCleaner.domain.RuntimeCaptureContract
import com.yagay.ListCleaner.data.RuleRepository
import com.yagay.ListCleaner.domain.IntentKind
import com.yagay.ListCleaner.domain.ObservedEntryRecord
import com.yagay.ListCleaner.domain.PackageIdentity
import com.yagay.ListCleaner.domain.SyntheticEntryKeys
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.util.concurrent.ConcurrentHashMap

/**
 * Read-only inventory from the real HOME process, which already holds Android's
 * Shortcut Host permission. Never launches shortcut intents, grants permissions,
 * changes default HOME, or installs a second filtering/cleanup hook.
 *
 * Application/package scope is deliberately bounded: unknown launchers still
 * use the existing read-only ShortcutService/Root fallback.
 */
internal class LauncherShortcutObserverModule(host: XposedHandlerHost) : XposedHandler(host) {
    @Volatile private var processName = ""
    @Volatile private var started = false
    @Volatile private var registeredLauncher: LauncherApps? = null
    @Volatile private var registeredCallback: LauncherApps.Callback? = null
    private val main = Handler(Looper.getMainLooper())
    // Cache in the HOME process and scan only on an authenticated manager request.
    private val deferredUntil = ConcurrentHashMap<Int, Long>()
    private val diagnosticsPolicyDelegate = lazy { EntryPolicyProvider(getRemotePreferences(RuleRepository.REMOTE_PREFS), setOf(IntentKind.SHORTCUT_ITEM), record = ::record) }

    private val diagnosticsPolicy by diagnosticsPolicyDelegate
    private var unregisterCaptureRequest: (() -> Unit)? = null

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
    }

    override fun onHotReloading() {
        main.removeCallbacksAndMessages(null)
        started = false
        unregisterCaptureRequest?.invoke()
        unregisterCaptureRequest = null
        val launcher = registeredLauncher
        val callback = registeredCallback
        if (launcher != null && callback != null) {
            runCatching { launcher.unregisterCallback(callback) }
        }
        registeredLauncher = null
        registeredCallback = null
        if (diagnosticsPolicyDelegate.isInitialized()) diagnosticsPolicy.stop()
    }

    override fun onHotReloaded(classLoaders: Set<ClassLoader>) {
        processName = host.processName
        val pkg = processName.substringBefore(':')
        if (pkg !in LAUNCHERS) return
        scheduleBootstrap()
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName !in LAUNCHERS ||
            processName.substringBefore(':') != param.packageName
        ) return
        scheduleBootstrap()
    }

    private fun scheduleBootstrap() {
        // PackageReady timing varies with the LSPosed implementation and OEM
        // Application.attach. Retry obtaining the existing HOME application,
        // rather than hooking every Application in the launcher process.
        fun bootstrap(remaining: Int) {
            if (started) return
            val context = currentApplication()
            if (context == null) {
                if (remaining > 0) main.postDelayed({ bootstrap(remaining - 1) }, 500L)
                else record("SCAN_UNAVAILABLE reason=application_not_ready")
                return
            }
            val launcher = context.getSystemService(LauncherApps::class.java)
            if (launcher == null) {
                record("SCAN_UNAVAILABLE reason=no_launcher_service")
                return
            }
            // A HOME role may be granted only after user unlock or launcher
            // selection. Start the observer now, but the scan itself will not
            // query without host permission. Periodic retries handle that case.
            runCatching { diagnosticsPolicy.start() }.onFailure { record("DIAGNOSTICS_POLICY_FAILED error=${it.javaClass.simpleName}") }
            val host = runCatching { launcher.hasShortcutHostPermission() }.getOrDefault(false)
            if (!host) diagnosticLogger.debug { "OBSERVER_DEFERRED reason=shortcut_host_permission_missing" }
            started = true
            start(context.applicationContext, launcher)
        }
        main.post { bootstrap(12) }
    }

    private fun start(context: Context, launcher: LauncherApps) {
        val callback = object : LauncherApps.Callback() {
            override fun onPackageAdded(packageName: String, user: UserHandle) = refreshSoon()
            override fun onPackageRemoved(packageName: String, user: UserHandle) = refreshSoon()
            override fun onPackageChanged(packageName: String, user: UserHandle) = refreshSoon()
            override fun onPackagesAvailable(packageNames: Array<String>, user: UserHandle, replacing: Boolean) =
                refreshSoon()
            override fun onPackagesUnavailable(packageNames: Array<String>, user: UserHandle, replacing: Boolean) =
                refreshSoon()
            override fun onShortcutsChanged(
                packageName: String, shortcuts: MutableList<ShortcutInfo>, user: UserHandle,
            ) = refreshSoon()
        }
        runCatching {
            launcher.registerCallback(callback, main)
            registeredLauncher = launcher
            registeredCallback = callback
        }.onFailure {
            record("CALLBACK_UNAVAILABLE error=${it.javaClass.simpleName}")
        }
        // An authenticated manager request is the only trigger for inventory scans.
        // Launcher callbacks mark inventory dirty; they never start the manager or scan.
        unregisterCaptureRequest = HookCaptureMailbox.registerRequestListener(context) { requestScan(context, launcher) }
        record("OBSERVER_READY launcher=${context.packageName}")
    }

    private val dirty = java.util.concurrent.atomic.AtomicBoolean(true)
    private val scanPending = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun refreshSoon() { dirty.set(true) }

    private fun requestScan(context: Context, launcher: LauncherApps) {
        val now = System.currentTimeMillis()
        val age = now - lastScan
        if (age in 0 until MIN_SCAN_INTERVAL_MS ||
            (!dirty.get() && age in 0 until 60_000L)) return
        if (!scanPending.compareAndSet(false, true)) return
        val queued = HookTaskScheduler.scan {
            try {
                dirty.set(false)
                lastScan = System.currentTimeMillis()
                scan(context, launcher)
            } finally {
                scanPending.set(false)
            }
        }
        if (!queued) {
            dirty.set(true)
            scanPending.set(false)
            diagnosticLogger.failure { "SCAN_QUEUE_FULL" }
        }
    }

    @Volatile private var lastScan: Long = 0L

    private fun scan(context: Context, launcher: LauncherApps) {
        if (!runCatching { launcher.hasShortcutHostPermission() }.getOrDefault(false)) {
            diagnosticLogger.debug { "SCAN_SKIPPED reason=host_permission_missing" }
            return
        }
        val profiles = runCatching { launcher.profiles }.getOrElse {
            record("SCAN_FAILED reason=profile_query error=${it.javaClass.simpleName}")
            return
        }
        if (profiles.isEmpty()) return
        val query = LauncherApps.ShortcutQuery().setQueryFlags(
            LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED or
                LauncherApps.ShortcutQuery.FLAG_MATCH_CACHED
        )
        var observed = 0
        var queuedRecords = 0
        var completed = 0
        var deferred = 0
        var failed = 0
        profiles.distinctBy { it }.forEach { user ->
            val userId = ReflectionAccess.userId(user) ?: return@forEach
            val now = System.currentTimeMillis()
            // Some profiles are reported running while credential storage is still locked.
            // Check before querying, and avoid hammering ShortcutService on known failures.
            val unlocked = isProfileUnlocked(context, user, userId)
            if (unlocked == true) deferredUntil.remove(userId)
            if (unlocked == false || now < (deferredUntil[userId] ?: 0L)) {
                if (unlocked == false) deferredUntil[userId] = now + LOCKED_RETRY_MS
                deferred++
                diagnosticLogger.debug { "SCAN_DEFERRED user=$userId reason=locked_or_backoff snapshot=retained" }
                return@forEach
            }
            val shortcuts = try {
                launcher.getShortcuts(query, user)
            } catch (error: Exception) {
                val locked = error is IllegalStateException &&
                    error.message.orEmpty().contains("lock", ignoreCase = true)
                if (locked) {
                    deferredUntil[userId] = now + LOCKED_RETRY_MS
                    deferred++
                    diagnosticLogger.debug { "SCAN_DEFERRED user=$userId reason=profile_locked snapshot=retained" }
                } else {
                    failed++
                    record("SCAN_FAILED user=$userId error=${error.javaClass.simpleName} detail=${error.message?.take(160)} snapshot=retained")
                }
                return@forEach
            } ?: run {
                failed++
                record("SCAN_FAILED user=$userId reason=null_response snapshot=retained")
                return@forEach
            }
            if (shortcuts.size > MAX_SHORTCUTS) {
                failed++
                diagnosticLogger.debug { "SCAN_SKIPPED user=$userId reason=oversized count=${shortcuts.size} snapshot=retained" }
                return@forEach
            }
            val records = shortcuts.asSequence()
                .filter { it.isEnabled && (it.isDynamic || it.isDeclaredInManifest ||
                    it.isPinned || it.isCached) }
                .mapNotNull { shortcut ->
                    val pkg = shortcut.`package`?.takeIf(PackageIdentity::valid)
                        ?: return@mapNotNull null
                    val id = shortcut.id?.takeIf { it.isNotBlank() && it.length <= 300 }
                        ?: return@mapNotNull null
                    val activity = shortcut.activity?.className
                    ObservedEntryRecord(
                        kind = IntentKind.SHORTCUT_ITEM.name,
                        packageName = pkg,
                        syntheticClass = SyntheticEntryKeys.shortcutItemClass(activity, id),
                        label = shortcut.shortLabel?.toString().orEmpty().take(160),
                        activityClass = activity,
                        observedAt = now,
                        userId = userId,
                    ).validatedOrNull()
                }.distinctBy { it.key }.toList()
            observed += records.size
            if (publishShortcuts(context, userId, records, now)) {
                completed++
                queuedRecords += records.size
                diagnosticLogger.debug { "SCAN_OK user=$userId observed=${records.size} queued=${records.size}" }
            } else {
                failed++
                record("SCAN_FAILED user=$userId reason=mailbox_cache_failed observed=${records.size} snapshot=retained")
            }
        }
        lastScan = System.currentTimeMillis()
        diagnosticLogger.debug { "SCAN_FINISHED profiles=${profiles.size} complete=$completed observed=$observed queued=$queuedRecords deferred=$deferred failed=$failed" }
    }

    /** Null means the vendor does not expose the cross-user unlock API to HOME. */
    private fun isProfileUnlocked(context: Context, user: UserHandle, userId: Int): Boolean? {
        val manager = context.getSystemService(UserManager::class.java) ?: return null
        if (userId == Process.myUid() / 100000) return manager.isUserUnlocked
        return runCatching {
            UserManager::class.java.getMethod("isUserUnlocked", UserHandle::class.java)
                .invoke(manager, user) as? Boolean
        }.getOrNull()
    }

    private fun publishShortcuts(context: Context, userId: Int, records: List<ObservedEntryRecord>, capturedAt: Long): Boolean {
        return runCatching {
            val encoded = ObservedEntryCacheCodec.encode(records)
            if (encoded.length > RuntimeCaptureContract.MAX_SHORTCUT_IPC_CHARS) {
                record("SCAN_PUBLISH_SKIPPED user=$userId reason=payload_oversized chars=${encoded.length}")
                return@runCatching false
            }
            val extras = Bundle().apply {
                putString(RuntimeCaptureContract.KEY_LAUNCHER_PACKAGE, context.packageName)
                putInt(RuntimeCaptureContract.KEY_SHORTCUT_USER, userId)
                putLong(RuntimeCaptureContract.KEY_SHORTCUT_CAPTURED_AT, capturedAt)
                putString(RuntimeCaptureContract.KEY_SHORTCUTS, encoded)
            }
            HookCaptureMailbox.store(context, "launcher-shortcuts/$userId",
                RuntimeCaptureContract.METHOD_PUBLISH_SHORTCUTS, extras, encoded.length)
        }.onFailure {
            record("SCAN_CACHE_FAILED user=$userId error=${it.javaClass.simpleName}")
        }.getOrDefault(false)
    }

    private fun currentApplication(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getDeclaredMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()

    private val diagnosticLogger = HookLogger(::record)

    private fun record(message: String) {
        val line = "pid=${Process.myPid()} process=$processName $message"
        runCatching { Log.i(TAG, line) }
        runCatching { log(Log.INFO, TAG, line) }
    }

    private companion object {
        const val TAG = "ListCleaner.LauncherObserver"
        const val MIN_SCAN_INTERVAL_MS = 4_000L
        const val MAX_SHORTCUTS = 1024
        const val LOCKED_RETRY_MS = 45_000L
        val LAUNCHERS = setOf(
            "com.android.launcher", "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.miui.home", "com.sec.android.app.launcher", "com.oplus.launcher",
        )
    }
}
