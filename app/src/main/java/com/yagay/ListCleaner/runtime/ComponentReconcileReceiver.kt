package com.yagay.ListCleaner.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.yagay.ListCleaner.ListCleanerApp

class ComponentReconcileReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val packageName = intent.data?.schemeSpecificPart
        when (intent.action) {
            Intent.ACTION_PACKAGE_ADDED,
            Intent.ACTION_PACKAGE_REPLACED,
            Intent.ACTION_PACKAGE_REMOVED -> {
                (context.applicationContext as? ListCleanerApp)?.invalidateCatalogIfInitialized(packageName)
                // Root component snapshots are independent from the intent resolver cache.
                // Invalidate their freshness too, including uninstall events.
                val prefs = context.getSharedPreferences(COMPONENT_CACHE_PREFS, Context.MODE_PRIVATE)
                prefs.edit().putLong(COMPONENT_CACHE_REVISION, prefs.getLong(COMPONENT_CACHE_REVISION, 0L) + 1L).apply()
                Log.i(TAG, "CATALOG_INVALIDATED action=${intent.action} package=${packageName ?: "none"}")
            }
        }

        val reason = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> "boot_completed"
            Intent.ACTION_USER_UNLOCKED -> "user_unlocked"
            Intent.ACTION_MY_PACKAGE_REPLACED -> "manager_replaced"
            Intent.ACTION_PACKAGE_ADDED -> "package_added"
            Intent.ACTION_PACKAGE_REPLACED -> "package_replaced"
            // Removal only invalidates discovery caches. There is nothing to re-disable while the
            // package is absent; a reinstall/update will schedule reconciliation on add/replace.
            Intent.ACTION_PACKAGE_REMOVED -> return
            else -> return
        }
        Log.i(TAG, "SCHEDULE reason=$reason package=${packageName ?: "none"}")
        val app = context.applicationContext as? ListCleanerApp ?: return
        if (com.yagay.ListCleaner.data.PersistentComponentStore(app).disabledKeys().isNotEmpty()) {
            ComponentReconcileJobService.schedule(context, reason)
        }
    }

    companion object {
        private const val TAG = "ListCleaner.BootReconcile"
        const val COMPONENT_CACHE_PREFS = "component_scan_cache"
        const val COMPONENT_CACHE_REVISION = "package_change_revision"
    }
}
