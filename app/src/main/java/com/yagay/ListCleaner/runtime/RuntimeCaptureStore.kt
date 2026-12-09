package com.yagay.ListCleaner.runtime

import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.Process
import com.yagay.ListCleaner.domain.AndroidUid
import com.yagay.ListCleaner.domain.IntentKind
import com.yagay.ListCleaner.domain.RuntimeCaptureContract
import com.yagay.ListCleaner.domain.RuntimeInterfaceSnapshot
import com.yagay.ListCleaner.domain.RuntimeInterfaceSnapshotCodec
import com.yagay.ListCleaner.domain.ObservedEntrySnapshot
import com.yagay.ListCleaner.domain.PickerRuntimeSnapshotCodec
import com.yagay.ListCleaner.domain.OBSERVABLE_ENTRY_KINDS
import com.yagay.ListCleaner.domain.ObservedEntryCacheCodec
import com.yagay.ListCleaner.data.ObservedEntryCache
import com.yagay.ListCleaner.ListCleanerApp
import kotlinx.serialization.json.Json

/**
 * One-way, UID-verified bridge from system_server / the real Resolver process into the
 * manager's private storage. Hook RemotePreferences is intentionally read-only.
 *
 * No exported provider or file access route. App rules are never mutated.
 */
internal class RuntimeCaptureStore {

    internal fun trustedPublisher(ctx: android.content.Context, uid: Int): Boolean =
        trustedFrameworkUid(ctx, uid) || TRUSTED_LAUNCHERS.any { trustedSystemPackage(ctx, uid, it) }

    @Synchronized
    internal fun accept(ctx: android.content.Context, callingUid: Int, method: String, extras: Bundle?): Bundle? {
        if (method == RuntimeCaptureContract.METHOD_PUBLISH_PICKER)
            return acceptPicker(ctx, callingUid, extras)
        if (method == RuntimeCaptureContract.METHOD_PUBLISH_OBSERVED)
            return acceptObserved(ctx, callingUid, extras)
        if (method == RuntimeCaptureContract.METHOD_PUBLISH_SHORTCUTS)
            return acceptShortcutSnapshot(ctx, callingUid, extras)
        if (method == RuntimeCaptureContract.METHOD_PUBLISH_NOTIFICATION_HISTORY) {
            if (!trustedSystemPackage(ctx, callingUid, "com.android.systemui")) return null
            val history = extras?.getString(RuntimeCaptureContract.KEY_NOTIFICATION_HISTORY) ?: return null
            return Bundle().apply { putBoolean("accepted", NotificationCleanupController.acceptHookHistory(ctx, history)) }
        }
        if (method != RuntimeCaptureContract.METHOD_PUBLISH) return null
        if (!trustedFrameworkUid(ctx, callingUid)) return null
        val kind = extras?.getString("kind")?.let {
            IntentKind.entries.firstOrNull { candidate -> candidate.name == it }
        } ?: return null
        val encoded = extras.getString(RuntimeCaptureContract.KEY_SNAPSHOT)
            ?.takeIf { it.isNotBlank() && it.length <= RuntimeCaptureContract.MAX_IPC_CHARS }
            ?: return null
        val snapshot = RuntimeInterfaceSnapshotCodec.decode(encoded, kind) ?: return null
        if (!validCapture(snapshot, callingUid)) return null
        val ordered = snapshot.source in ORDERED_SOURCES
        if (extras.getBoolean(RuntimeCaptureContract.KEY_ORDERED, false) != ordered) return null
        // All default-app roles use the same RoleController eligibility endpoint.
        // Never share their slot with PackageManager or Resolver observations.
        val isRoleEligibility = snapshot.source in setOf(
            "ROLE_CONTROLLER_ORIGINAL", "ROLE_CONTROLLER_RETURN"
        ) && kind in setOf(IntentKind.ASSISTANT, IntentKind.HOME,
            IntentKind.BROWSER, IntentKind.CALL_SCREENING)
        val isNfcPayment = snapshot.source == "NFC_PAYMENT_FILTERED_RETURN" &&
            kind == IntentKind.NFC_HCE
        val key = when {
            ordered -> RuntimeInterfaceSnapshotCodec.keyForResolverOrder(kind)
            snapshot.source == "ROLE_CONTROLLER_ORIGINAL" && isRoleEligibility ->
                RuntimeInterfaceSnapshotCodec.keyForRoleOriginal(kind, snapshot.callerUserId)
            isRoleEligibility -> RuntimeInterfaceSnapshotCodec.keyForRoleFiltered(kind, snapshot.callerUserId)
            isNfcPayment -> RuntimeInterfaceSnapshotCodec.keyForNfcPayment(snapshot.callerUserId)
            else -> RuntimeInterfaceSnapshotCodec.key(kind)
        }
        val prefs = ctx.getSharedPreferences(RuntimeCaptureContract.PREFS, android.content.Context.MODE_PRIVATE)
        fun newer(slot: String): Boolean =
            (RuntimeInterfaceSnapshotCodec.decode(prefs.getString(slot, null), kind)?.capturedAtMillis
                ?: 0L) <= snapshot.capturedAtMillis
        prefs.edit().apply {
                if (newer(key)) putString(key, encoded)
                // Preserve the older key for readers predating per-user snapshots.
                if (isRoleEligibility && snapshot.source == "ROLE_CONTROLLER_RETURN" &&
                    snapshot.callerUserId == AndroidUid.userId(callingUid)) {
                    val slot = RuntimeInterfaceSnapshotCodec.keyForRoleEligibility(kind)
                    if (newer(slot)) putString(slot, encoded)
                }
                if (!ordered && !isRoleEligibility && !isNfcPayment &&
                    snapshot.callerUid >= 0) {
                    val slot = RuntimeInterfaceSnapshotCodec.keyForCaller(kind, snapshot.callerUid)
                    if (newer(slot)) putString(slot, encoded)
                }
            }.apply()
        PreviewCaptureSessionStore.recordIfMatching(ctx, snapshot, encoded)
        return Bundle().apply { putBoolean("accepted", true) }
    }

    private fun acceptObserved(ctx: android.content.Context, uid: Int, extras: Bundle?): Bundle? {
        if (!trustedFrameworkUid(ctx, uid)) return null
        val op = extras?.getString(RuntimeCaptureContract.KEY_OBSERVED_OP) ?: return null
        val kind = extras.getString(RuntimeCaptureContract.KEY_OBSERVED_KIND)?.let { name ->
            OBSERVABLE_ENTRY_KINDS.firstOrNull { it.name == name }
        } ?: return null
        if (kind == IntentKind.SHORTCUT_ITEM && op == RuntimeCaptureContract.OP_REPLACE_KIND) return null
        val user = extras.getInt(RuntimeCaptureContract.KEY_OBSERVED_USER, -1)
        if (user !in 0..21474 || (uid != Process.SYSTEM_UID && user != AndroidUid.userId(uid))) return null
        val capturedAt = extras.getLong(RuntimeCaptureContract.KEY_OBSERVED_AT, 0L)
        if (System.currentTimeMillis() - capturedAt !in -60_000L..86_400_000L) return null
        val encoded = extras.getString(RuntimeCaptureContract.KEY_OBSERVED_ENTRIES)
            ?.takeIf { it.isNotBlank() && it.length <= RuntimeCaptureContract.MAX_OBSERVED_IPC_CHARS } ?: return null
        val payload = runCatching { Json.decodeFromString(ObservedEntrySnapshot.serializer(), encoded) }.getOrNull()
            ?: return null
        if (payload.version != 1 || payload.entries.size > ObservedEntryCacheCodec.MAX_ENTRIES ||
            payload.entries.any { it.kind != kind.name || it.userId != user || it.validatedOrNull() == null }) return null
        if (payload.entries.any { it.observedAt > capturedAt + 60_000L }) return null
        val cache = ObservedEntryCache(ctx)
        val before = cache.revisionToken()
        val saved = when (op) {
            RuntimeCaptureContract.OP_REPLACE_KIND -> {
                if (kind == IntentKind.SHORTCUT_ITEM) return null
                cache.reconcileKind(kind, payload.entries, user, capturedAt)
            }
            RuntimeCaptureContract.OP_MERGE -> cache.mergeVerified(payload.entries)
            else -> return null
        }
        if (saved && cache.revisionToken() != before)
            (ctx.applicationContext as? ListCleanerApp)?.invalidateCatalogIfInitialized()
        return Bundle().apply { putBoolean("accepted", saved); putBoolean("retry", !saved) }
    }

    private fun acceptPicker(ctx: android.content.Context, uid: Int, extras: Bundle?): Bundle? {
        if (!listOf("com.android.documentsui", "com.google.android.documentsui").any {
                trustedSystemPackage(ctx, uid, it)
            }) return null
        val encoded = extras?.getString(RuntimeCaptureContract.KEY_PICKER) ?: return null
        val snapshot = PickerRuntimeSnapshotCodec.decode(encoded) ?: return null
        if (snapshot.userId != AndroidUid.userId(uid) ||
            System.currentTimeMillis() - snapshot.capturedAt !in 0L..120_000L) return null
        val prefs = ctx.getSharedPreferences(RuntimeCaptureContract.PICKER_PREFS, android.content.Context.MODE_PRIVATE)
        val keys = listOf(PickerRuntimeSnapshotCodec.REMOTE_KEY,
            PickerRuntimeSnapshotCodec.keyForRequest(snapshot.requestKind)).distinct()
        val editor = prefs.edit()
        keys.forEach { key ->
            val scoped = "$key/${snapshot.userId}"
            val old = PickerRuntimeSnapshotCodec.decode(prefs.getString(scoped, null))
            if (old == null || snapshot.capturedAt >= old.capturedAt) editor.putString(scoped, encoded)
        }
        val saved = editor.commit()
        return Bundle().apply { putBoolean("accepted", saved); putBoolean("retry", !saved) }
    }

    /**
     * Only a preinstalled, recognized HOME package may publish a complete shortcut snapshot.
     * Validate the Binder UID, not a caller-supplied package name. Cross-profile rows are
     * permitted only from this trusted launcher and never grant rule mutation.
     */
    private fun acceptShortcutSnapshot(ctx: android.content.Context, uid: Int, extras: Bundle?): Bundle? {
        val launcher = extras?.getString(RuntimeCaptureContract.KEY_LAUNCHER_PACKAGE)
            ?: return null
        if (launcher !in TRUSTED_LAUNCHERS || !trustedSystemPackage(ctx, uid, launcher)) return null
        val user = extras.getInt(RuntimeCaptureContract.KEY_SHORTCUT_USER, -1)
        if (user !in 0..21474) return null
        val encoded = extras.getString(RuntimeCaptureContract.KEY_SHORTCUTS)
            ?.takeIf { it.isNotBlank() && it.length <= RuntimeCaptureContract.MAX_SHORTCUT_IPC_CHARS }
            ?: return null
        val payload = runCatching {
            Json.decodeFromString(ObservedEntrySnapshot.serializer(), encoded)
        }.getOrNull() ?: return null
        if (payload.version != 1 || payload.entries.size > ObservedEntryCacheCodec.MAX_ENTRIES ||
            payload.entries.any { it.kind != IntentKind.SHORTCUT_ITEM.name ||
                it.userId != user || it.validatedOrNull() == null }) return null
        val capturedAt = extras.getLong(RuntimeCaptureContract.KEY_SHORTCUT_CAPTURED_AT,
            payload.entries.maxOfOrNull { it.observedAt } ?: System.currentTimeMillis())
        if (System.currentTimeMillis() - capturedAt !in -60_000L..600_000L) return null
        val saved = ObservedEntryCache(ctx).replaceLauncherSnapshot(user, payload.entries, capturedAt)
        // Invalidate only after the manager has accepted the complete snapshot, so
        // the currently displayed space refreshes without a manual rescan.
        if (saved) (ctx.applicationContext as? ListCleanerApp)?.invalidateCatalogIfInitialized()
        return Bundle().apply { putBoolean("accepted", saved); putBoolean("retry", !saved) }
    }

    private fun trustedSystemPackage(ctx: android.content.Context, uid: Int, packageName: String): Boolean {
        val pm = ctx.packageManager
        if (packageName !in pm.getPackagesForUid(uid).orEmpty()) return false
        return runCatching {
            @Suppress("DEPRECATION")
            val info = pm.getApplicationInfo(packageName, 0)
            AndroidUid.appId(info.uid) == AndroidUid.appId(uid) && info.flags and ApplicationInfo.FLAG_SYSTEM != 0
        }.getOrDefault(false)
    }

    private fun trustedFrameworkUid(ctx: android.content.Context, uid: Int): Boolean {
        if (uid == Process.SYSTEM_UID) return true
        val pm = ctx.packageManager
        @Suppress("DEPRECATION")
        return pm.getPackagesForUid(uid).orEmpty().any { pkg ->
            if (pkg !in TRUSTED_PROCESS_PACKAGES) return@any false
            runCatching {
                val info = pm.getApplicationInfo(pkg, 0)
                AndroidUid.appId(info.uid) == AndroidUid.appId(uid) && (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            }.getOrDefault(false)
        }
    }

    private fun validCapture(value: RuntimeInterfaceSnapshot, callingUid: Int): Boolean {
        val now = System.currentTimeMillis()
        if (now - value.capturedAtMillis !in 0L..120_000L) return false
        val ordered = value.source in ORDERED_SOURCES
        if (value.source !in ORDERED_SOURCES && value.source !in RETURN_SOURCES) return false
        if (ordered && value.callerPackage.substringBefore(':') !in
            setOf("android", "system", "com.android.intentresolver", "com.oplus.resolver", "com.coloros.resolver")) return false
        if (value.source in setOf("ROLE_CONTROLLER_ORIGINAL", "ROLE_CONTROLLER_RETURN")) {
            if (value.requestAction != "android.app.role." + value.kind ||
                value.callerPackage.substringBefore(':') !in setOf(
                    "com.android.permissioncontroller", "com.google.android.permissioncontroller"
                )) return false
        }
        val isNfcPayment = value.source == "NFC_PAYMENT_FILTERED_RETURN"
        if (isNfcPayment && (value.kind != IntentKind.NFC_HCE.name ||
                value.callerPackage.substringBefore(':') != "com.android.nfc" ||
                value.requestAction != "android.nfc.cardemulation.payment" ||
                value.callerUserId !in 0..21474)) return false
        // system_server may report calls originating in a different profile.
        // NFC runs as one trusted service process but queries distinct personal and
        // managed-profile userIds. Never force the queried profile to equal its process UID.
        if (!isNfcPayment && callingUid != Process.SYSTEM_UID &&
            value.callerUserId != AndroidUid.userId(callingUid)) return false
        return !value.truncated || !ordered // partial observations must not claim final order
    }

    companion object {
        private val TRUSTED_LAUNCHERS = setOf(
            "com.android.launcher", "com.android.launcher3",
            "com.google.android.apps.nexuslauncher", "com.miui.home",
            "com.sec.android.app.launcher", "com.oplus.launcher",
        )
        private val ORDERED_SOURCES = setOf("CHOOSER_ADAPTER_ORDER", "RESOLVER_RANKED_ORDER")
        private val RETURN_SOURCES = setOf(
            "PACKAGE_MANAGER_FILTERED_RETURN", "SYSTEM_MANAGER_RETURN",
            "INPUT_METHOD_MENU", "ROLE_CONTROLLER_ORIGINAL", "ROLE_CONTROLLER_RETURN",
            "DIRECT_SHARE_SERVICE_RETURN", "NFC_PAYMENT_FILTERED_RETURN",
        )
        private val TRUSTED_PROCESS_PACKAGES = setOf(
            "com.android.intentresolver", "com.android.settings",
            "com.android.permissioncontroller", "com.google.android.permissioncontroller",
            "com.google.android.documentsui", "com.android.documentsui", "com.android.systemui", "com.android.nfc",
            "com.oplus.resolver", "com.coloros.resolver",
        )
    }
}
