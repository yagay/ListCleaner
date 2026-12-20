package com.yagay.ListCleaner.xposed

import android.content.SharedPreferences
import com.yagay.ListCleaner.data.RuleRepository
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Executable
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Shared libxposed API 102 host passed to every internal handler under the single
 * [ListCleanerModule] entry class.
 *
 * Centralizing [getRemotePreferences] and preference change dispatch ensures each
 * process holds a single RemotePreferences handle and a single framework listener
 * instead of one per feature module, and guarantees clean teardown on hot reload.
 */
internal class XposedHandlerHost(
    private val api: XposedInterface,
    private val preferencesProvider: () -> SharedPreferences,
    private val sharedListenerRegistrar: ((String?) -> Unit) -> Unit,
    val isSystemServer: Boolean,
    val processName: String,
) {
    private val localPreferences by lazy(LazyThreadSafetyMode.PUBLICATION) {
        preferencesProvider()
    }

    fun hook(executable: Executable): XposedInterface.HookBuilder = api.hook(executable)

    fun log(priority: Int, tag: String, message: String) {
        api.log(priority, tag, message)
    }

    fun getRemotePreferences(name: String): SharedPreferences =
        if (name == RuleRepository.REMOTE_PREFS) localPreferences
        else api.getRemotePreferences(name)

    fun registerPreferenceListener(listener: (String?) -> Unit) {
        sharedListenerRegistrar(listener)
    }
}

/** Shared dispatcher contract for all ListCleaner runtime handlers. */
internal interface XposedModuleHandler {
    fun onModuleLoaded(param: ModuleLoadedParam) {}
    fun onSystemServerStarting(param: SystemServerStartingParam) {}
    fun onPackageReady(param: PackageReadyParam) {}
    fun onHotReloading() {}
    /**
     * Claim and replace a hook handle from the previous module generation.
     * Return true if this handler owns and successfully replaced the handle.
     */
    fun replaceHookHandle(handle: XposedInterface.HookHandle): Boolean = false
    /** Re-install any missing hooks or restart callbacks after hot reload. */
    fun onHotReloaded(classLoaders: Set<ClassLoader>) {}
}

/** Convenience base class matching the subset of XposedModule APIs used by feature handlers. */
internal abstract class XposedHandler(protected val host: XposedHandlerHost) : XposedModuleHandler {
    protected fun hook(executable: Executable): XposedInterface.HookBuilder = host.hook(executable)
    protected fun log(priority: Int, tag: String, message: String) = host.log(priority, tag, message)
    protected fun getRemotePreferences(name: String): SharedPreferences = host.getRemotePreferences(name)
}

/** Fan-out hub for one framework-registered [SharedPreferences.OnSharedPreferenceChangeListener]. */
internal class SharedPreferenceEventHub {
    private val listeners = CopyOnWriteArrayList<(String?) -> Unit>()

    fun add(listener: (String?) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun dispatch(key: String?) {
        for (listener in listeners) {
            listener(key)
        }
    }

    fun clear() {
        listeners.clear()
    }
}
