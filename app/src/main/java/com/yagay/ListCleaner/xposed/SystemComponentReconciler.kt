package com.yagay.ListCleaner.xposed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import com.yagay.ListCleaner.data.PersistentComponentState
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Event-driven repair in system_server. No manager Activity or background service is required.
 * Only explicitly persisted component overrides are touched, never entire packages.
 * Keep the manager's existing one-shot Root fallback for unsupported vendor implementations.
 */
internal class SystemComponentReconciler(
    private val policy: () -> Set<String>,
    private val record: (String) -> Unit,
) {
    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ListCleaner-ComponentRepair").apply { isDaemon = true }
    }
    private var context: Context? = null
    private val pending = linkedSetOf<Pair<Int?, String?>>()
    private var scheduled = false

    fun start() {
        worker.schedule({ bootstrap(60) }, 1, TimeUnit.SECONDS)
    }

    private fun bootstrap(remaining: Int) {
        val ctx = runCatching {
            val type = Class.forName("android.app.ActivityThread")
            val thread = type.getDeclaredMethod("currentActivityThread").invoke(null)
            type.getDeclaredMethod("getSystemContext").invoke(thread) as? Context
        }.getOrNull()
        if (ctx == null) {
            if (remaining > 0) worker.schedule({ bootstrap(remaining - 1) }, 1, TimeUnit.SECONDS)
            else record("SYSTEM_RECONCILE_UNAVAILABLE reason=context")
            return
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val user = intent.getIntExtra("android.intent.extra.user_handle", -1)
                    .takeIf { it >= 0 }
                when (intent.action) {
                    Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_USER_UNLOCKED ->
                        enqueue(user, null)
                    Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REPLACED ->
                        intent.data?.schemeSpecificPart?.let { enqueue(user, it) }
                }
            }
        }
        val boot = IntentFilter().apply {
            addAction(Intent.ACTION_BOOT_COMPLETED)
            addAction(Intent.ACTION_USER_UNLOCKED)
        }
        val packages = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        val ok = runCatching {
            val all = UserHandle::class.java.getField("ALL").get(null) as UserHandle
            val register = Context::class.java.getMethod("registerReceiverAsUser",
                BroadcastReceiver::class.java, UserHandle::class.java, IntentFilter::class.java,
                String::class.java, Handler::class.java)
            val main = Handler(Looper.getMainLooper())
            register.invoke(ctx, receiver, all, boot, null, main)
            register.invoke(ctx, receiver, all, packages, null, main)
        }.onFailure {
            runCatching { ctx.unregisterReceiver(receiver) }
            record("SYSTEM_RECONCILE_REGISTER_RETRY error=${it.javaClass.simpleName}")
        }.isSuccess
        if (!ok) {
            if (remaining > 0) worker.schedule({ bootstrap(remaining - 1) }, 1, TimeUnit.SECONDS)
            else record("SYSTEM_RECONCILE_UNAVAILABLE reason=receiver")
            return
        }
        context = ctx
        record("SYSTEM_RECONCILE_READY")
        enqueue(null, null)
    }

    @Synchronized
    private fun enqueue(user: Int?, pkg: String?) {
        if (pending.size >= 128) {
            pending.clear()
            pending.add(null to null)
        } else pending.add(user to pkg)
        if (!scheduled) {
            scheduled = true
            worker.schedule({ drain() }, 3, TimeUnit.SECONDS)
        }
    }

    private fun drain() {
        val events = synchronized(this) {
            pending.toList().also {
                pending.clear()
                scheduled = false
            }
        }
        val ctx = context ?: return
        val keys = policy()
        if (keys.isEmpty()) return
        var repaired = 0
        var failed = 0
        val managers = mutableMapOf<Int, PackageManager?>()
        keys.asSequence().mapNotNull(PersistentComponentState::parse).filter { ref ->
            events.any { (user, pkg) -> (user == null || ref.user == user) &&
                (pkg == null || ref.component.packageName == pkg) }
        }.forEach { ref ->
            val pm = if (managers.containsKey(ref.user)) managers[ref.user] else {
                managerForUser(ctx, ref.user).also { managers[ref.user] = it }
            }
            if (pm == null) { failed++; return@forEach }
            // A rule may be removed while this batch is in flight. Never restore a removed rule.
            if (PersistentComponentState.key(ref.user, ref.component) !in policy()) return@forEach
            try {
                if (pm.getComponentEnabledSetting(ref.component) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                    pm.setComponentEnabledSetting(ref.component,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED, 0)
                    repaired++
                }
            } catch (_: Exception) {
                // App missing, profile locked, or vendor rejected the system caller: fail open.
                failed++
            }
        }
        record("SYSTEM_RECONCILE_DONE events=${events.size} repaired=$repaired failed=$failed")
    }

    private fun managerForUser(ctx: Context, user: Int): PackageManager? = runCatching {
        if (user == 0) ctx.packageManager else {
            val handle = UserHandle::class.java.getMethod("of", Int::class.javaPrimitiveType)
                .invoke(null, user) as UserHandle
            val scoped = Context::class.java.getMethod("createContextAsUser", UserHandle::class.java,
                Int::class.javaPrimitiveType).invoke(ctx, handle, 0) as Context
            scoped.packageManager
        }
    }.getOrNull()
}
