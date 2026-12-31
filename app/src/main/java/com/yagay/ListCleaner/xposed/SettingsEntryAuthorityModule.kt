package com.yagay.ListCleaner.xposed

import android.content.ComponentName
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.yagay.ListCleaner.ui.SettingsAccessibilityNavigationProbe
import android.os.Process
import com.yagay.ListCleaner.domain.AndroidUid
import android.util.Log
import com.yagay.ListCleaner.data.RuleRepository
import com.yagay.ListCleaner.domain.DisplayMode
import com.yagay.ListCleaner.domain.ENTRY_RUNTIME_DEFINITIONS
import com.yagay.ListCleaner.domain.EntryRuntimePath
import com.yagay.ListCleaner.domain.IntentKind
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * Hooks Settings-owned final candidate lists that do not have a system_server manager API.
 * The unmodified Settings result is persisted first, then List Cleaner applies its package rules.
 * Dream ordering is a separate best-effort presentation hook: it changes returned candidates
 * only, not the selected dream or enabled state. OEM Settings may ignore this list.
 */
internal class SettingsEntryAuthorityModule(host: XposedHandlerHost) : XposedHandler(host) {
    @Volatile private var processName = ""
    private val installedMethods = ConcurrentHashMap.newKeySet<String>()

    private val preferences by lazy(LazyThreadSafetyMode.PUBLICATION) {
        getRemotePreferences(RuleRepository.REMOTE_PREFS)
    }
    private val policyProvider by lazy(LazyThreadSafetyMode.PUBLICATION) {
        EntryPolicyProvider(
            preferences = preferences,
            kinds = SETTINGS_KINDS,
            includePriorities = true,
            record = ::record,
            registerListener = host::registerPreferenceListener,
        )
    }
    private val authorityWriter by lazy(LazyThreadSafetyMode.PUBLICATION) {
        AuthoritySnapshotWriter(preferences, ::record)
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
    }

    override fun onHotReloading() {
        policyProvider.stop()
    }

    override fun replaceHookHandle(handle: XposedInterface.HookHandle): Boolean {
        val method = handle.executable as? Method ?: return false
        val hooker = when (handle.id) {
            VPN_HOOK_ID -> vpnHooker()
            AUTOFILL_HOOK_ID -> legacyAutofillHooker()
            DREAM_HOOK_ID -> dreamHooker()
            A11Y_SUBPAGE_CAPTURE_ID -> subpageCaptureHooker(method.name)
            A11Y_PREF_PANEL_CAPTURE_ID -> prefPanelCaptureHooker()
            else -> return false
        }
        handle.replaceHook(hooker)
        installedMethods.add("${handle.id}#${method.toGenericString()}")
        return true
    }

    override fun onHotReloaded(classLoaders: Set<ClassLoader>) {
        processName = host.processName
        if (processName != SETTINGS_PACKAGE) return
        classLoaders.forEach { installHooks(it, SETTINGS_PACKAGE) }
        if (installedMethods.isNotEmpty()) policyProvider.start()
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName != SETTINGS_PACKAGE || processName != SETTINGS_PACKAGE) return
        installHooks(param.classLoader, param.packageName)
    }

    private fun installHooks(classLoader: ClassLoader, packageName: String) {
        var installed = 0
        installed += installVpnHooks(classLoader)
        installed += installLegacyAutofillHooks(classLoader)
        installed += installDreamOrderingHooks(classLoader)
        installed += installAccessibilityNavigationCapture(classLoader)
        if (installed > 0) {
            policyProvider.start()
            record("HOOKS_READY package=$packageName new=$installed total=${installedMethods.size}")
        } else if (installedMethods.isEmpty()) {
            record("AUTHORITY_CLASSES_UNAVAILABLE package=$packageName")
        }
    }

    private fun subpageCaptureHooker(methodName: String) = XposedInterface.Hooker { chain ->
        val result = chain.proceed()
        if (!RuntimeDiagnosticState.enabled) return@Hooker result
        runCatching {
            val activity = chain.thisObject as? Activity ?: return@runCatching
            val name = activity.javaClass.name
            if (!SettingsAccessibilityNavigationProbe.isSubSettings(name)) {
                return@runCatching
            }
            val intent = if (methodName == "onNewIntent") {
                chain.args.firstOrNull() as? Intent
            } else activity.intent
            recordSettingsSubpage(name, intent, methodName)
        }.onFailure { record("A11Y_SUBPAGE_CAPTURE_ERROR=${it.javaClass.simpleName}") }
        result
    }

    private fun prefPanelCaptureHooker() = XposedInterface.Hooker { chain ->
        if (!RuntimeDiagnosticState.enabled) return@Hooker chain.proceed()
        runCatching {
            val activity = chain.thisObject as? Activity
            val source = activity?.javaClass?.name.orEmpty()
            val fragment = chain.args.firstOrNull() as? String
            if (source.contains("Accessibility", ignoreCase = true) ||
                fragment?.contains("Accessibility", ignoreCase = true) == true) {
                val args = chain.args.getOrNull(1) as? Bundle
                record("A11Y_PREF_PANEL_CAPTURE source=$source " +
                    "fragment=${SettingsAccessibilityNavigationProbe.safeClassName(fragment) ?: "unknown"} " +
                    "argKeys=${SettingsAccessibilityNavigationProbe.safeExtraKeys(
                        runCatching { args?.keySet().orEmpty() }.getOrDefault(emptySet())
                    )}")
            }
        }
        chain.proceed()
    }

    /**
     * Capture the real OEM "Downloaded apps" SubSettings route when the user
     * navigates there in Settings. This is purely observational: no fragment,
     * preference, setting, or service state is modified. The regular intent
     * handler may have OEM-only extras absent from ActivityTaskManager logs.
     */
    private fun installAccessibilityNavigationCapture(classLoader: ClassLoader): Int {
        val settings = runCatching {
            Class.forName("com.android.settings.SettingsActivity", false, classLoader)
        }.getOrNull() ?: return 0
        var installed = 0
        // Hook only the nearest concrete override on SettingsActivity instead of every
        // superclass Activity/ComponentActivity/FragmentActivity method.
        val targets = listOfNotNull(
            methods(settings).firstOrNull { method ->
                method.name == "onCreate" && method.parameterTypes.toList() == listOf(Bundle::class.java)
            },
            methods(settings).firstOrNull { method ->
                method.name == "onNewIntent" && method.parameterTypes.toList() == listOf(Intent::class.java)
            },
        )
        targets.forEach { method ->
            if (install(method, A11Y_SUBPAGE_CAPTURE_ID, subpageCaptureHooker(method.name))) installed++
        }
        // AOSP routes preference clicks via SettingsActivity.startPreferencePanel;
        // observing the destination before Activity launch helps on OEM variants.
        methods(settings).filter { method ->
            method.name == "startPreferencePanel" &&
                method.parameterTypes.firstOrNull() == String::class.java
        }.forEach { method ->
            if (install(method, A11Y_PREF_PANEL_CAPTURE_ID, prefPanelCaptureHooker())) installed++
        }
        return installed
    }

    private fun recordSettingsSubpage(activityName: String, intent: Intent?, event: String) {
        val extras = runCatching { intent?.extras }.getOrNull()
        val fragment = runCatching {
            extras?.getString(SettingsAccessibilityNavigationProbe.SHOW_FRAGMENT)
        }.getOrNull()
        val arguments = runCatching {
            extras?.getBundle(SettingsAccessibilityNavigationProbe.FRAGMENT_ARGS)
        }.getOrNull()
        val keys = runCatching { extras?.keySet().orEmpty() }.getOrDefault(emptySet())
        val argKeys = runCatching { arguments?.keySet().orEmpty() }.getOrDefault(emptySet())
        val preferenceKey = runCatching {
            arguments?.getString(SettingsAccessibilityNavigationProbe.FRAGMENT_ARG_KEY)
        }.getOrNull()?.takeIf { value ->
            value.length <= 120 && value.matches(Regex("""[A-Za-z0-9_.$:-]+"""))
        }
        record("A11Y_SUBPAGE_CAPTURE event=$event activity=$activityName " +
            "fragment=${SettingsAccessibilityNavigationProbe.safeClassName(fragment) ?: "unknown"} " +
            "intentKeys=${SettingsAccessibilityNavigationProbe.safeExtraKeys(keys)} " +
            "fragmentArgKeys=${SettingsAccessibilityNavigationProbe.safeExtraKeys(argKeys)} " +
            "preferenceKey=${preferenceKey ?: "unknown"}")
    }

    /**
     * AOSP Settings DreamBackend returns DreamInfo rows already alphabetized.
     * Reorder only the returned presentation list, never enabled/default dream state.
     * Missing or changed OEM implementations are ignored without side effects.
     */
    private fun dreamHooker() = XposedInterface.Hooker { chain ->
        val original = chain.proceed()
        val values = original as? List<*> ?: return@Hooker original
        if (values.size < 2) return@Hooker original
        val userId = AndroidUid.userId(Process.myUid())
        val ranking = policyProvider.snapshot(userId).priorities(IntentKind.DREAM)
        if (ranking.isEmpty()) return@Hooker original
        val ordered = com.yagay.ListCleaner.domain.prioritizeApps(
            values, ranking,
            { item ->
                val component = ReflectionAccess.readField(item, "componentName", "mComponentName")
                    as? ComponentName
                component?.packageName.orEmpty()
            },
            { userId },
        )
        if (ordered == values) original else ArrayList(ordered)
    }

    private fun installDreamOrderingHooks(classLoader: ClassLoader): Int {
        val clazz = runCatching {
            Class.forName("com.android.settingslib.dream.DreamBackend", false, classLoader)
        }.getOrNull() ?: runCatching {
            Class.forName("com.android.settings.dream.DreamBackend", false, classLoader)
        }.getOrNull() ?: return 0
        var installed = 0
        methods(clazz).filter { method ->
            method.name == "getDreamInfos" && method.parameterCount == 0 &&
                List::class.java.isAssignableFrom(method.returnType)
        }.forEach { method ->
            if (install(method, DREAM_HOOK_ID, dreamHooker())) installed++
        }
        return installed
    }

    private fun installVpnHooks(classLoader: ClassLoader): Int {
        val clazz = runCatching { Class.forName(VPN_SETTINGS_CLASS, false, classLoader) }.getOrNull()
            ?: return 0
        val terminal = methods(clazz)
            .filter { method ->
                method.name == "getVpnApps" && Modifier.isStatic(method.modifiers) &&
                    List::class.java.isAssignableFrom(method.returnType)
            }
            .maxByOrNull(Method::getParameterCount)
            ?: return 0
        return if (install(terminal, VPN_HOOK_ID, vpnHooker())) 1 else 0
    }

    private fun installLegacyAutofillHooks(classLoader: ClassLoader): Int {
        val clazz = runCatching { Class.forName(DEFAULT_AUTOFILL_PICKER_CLASS, false, classLoader) }.getOrNull()
            ?: return 0
        var installed = 0
        methods(clazz)
            .filter { method ->
                method.name == "getCandidates" && method.parameterCount == 0 &&
                    List::class.java.isAssignableFrom(method.returnType)
            }
            .forEach { method ->
                if (install(method, AUTOFILL_HOOK_ID, legacyAutofillHooker())) installed++
            }
        return installed
    }

    private fun vpnHooker() = XposedInterface.Hooker { chain ->
        val original = chain.proceed()
        val values = original as? List<*> ?: return@Hooker original
        values.groupBy(::vpnUserId).forEach { (userId, entries) ->
            if (userId != null) authorityWriter.replacePackages(
                IntentKind.VPN, entries.mapNotNull(::vpnPackageName), userId = userId,
            )
        }
        val filtered = values.filter { value ->
            val userId = vpnUserId(value) ?: return@filter true
            val packageName = vpnPackageName(value) ?: return@filter true
            val policy = policyProvider.snapshot(userId)
            val selected = policy.selectedPackages(IntentKind.VPN)
            selected.isEmpty() || policy.modeFor(IntentKind.VPN).includes(packageName in selected, true)
        }.toMutableList()
        filtered.indices.groupBy { vpnUserId(filtered[it]) }.forEach { (userId, positions) ->
            if (userId == null) return@forEach
            val policy = policyProvider.snapshot(userId)
            val ordered = com.yagay.ListCleaner.domain.prioritizeApps(
                positions.map { filtered[it] }, policy.priorities(IntentKind.VPN),
                { vpnPackageName(it).orEmpty() }, { userId },
            )
            positions.forEachIndexed { index, position -> filtered[position] = ordered[index] }
        }
        if (filtered == values) original else ArrayList(filtered)
    }

    private fun vpnUserId(value: Any?): Int? =
        ((ReflectionAccess.readField(value, "userId", "mUserId") as? Number)?.toInt()
            ?: (ReflectionAccess.invokeNoArg(value, "getUserId") as? Number)?.toInt())
            ?.takeIf { it in 0..21474 }

    /** Compatibility path for builds that still expose the legacy component picker. */
    private fun legacyAutofillHooker() = XposedInterface.Hooker { chain ->
        val original = chain.proceed()
        val values = original as? List<*> ?: return@Hooker original
        val packages = values.mapNotNull(::autofillPackageName)
        val userId = (ReflectionAccess.readField(chain.thisObject, "mUserId") as? Number)
            ?.toInt()?.takeIf { it in 0..21474 } ?: return@Hooker original
        authorityWriter.replacePackages(IntentKind.AUTOFILL, packages, userId = userId)

        val policy = policyProvider.snapshot(userId)
        val selectedPackages = policy.selectedPackages(IntentKind.AUTOFILL)
        if (RuntimeDiagnosticState.enabled) {
            record(
                "AUTOFILL_LEGACY_QUERY before=${values.size} selectedPackages=${selectedPackages.size} mode=${policy.modeFor(IntentKind.AUTOFILL)}"
            )
        }


        val filtered = values.filter { value ->
            val packageName = autofillPackageName(value) ?: return@filter true
            policy.modeFor(IntentKind.AUTOFILL).includes(packageName in selectedPackages, selectedPackages.isNotEmpty())
        }
        val ordered = com.yagay.ListCleaner.domain.prioritizeApps(
            filtered, policy.priorities(IntentKind.AUTOFILL),
            { autofillPackageName(it).orEmpty() }, { userId },
        )
        if (ordered == values) return@Hooker original
        record(
            "AUTOFILL_LEGACY_FILTER before=${values.size} after=${filtered.size} " +
                "selectedPackages=${selectedPackages.size}"
        )
        ArrayList(ordered)
    }

    private fun vpnPackageName(value: Any?): String? =
        ReflectionAccess.readString(value, "getPackageName")
            ?: ReflectionAccess.readField(value, "packageName", "mPackageName") as? String

    private fun autofillPackageName(value: Any?): String? {
        val direct = ReflectionAccess.invokeNoArg(value, "getComponentName") as? ComponentName
            ?: ReflectionAccess.readField(value, "mComponentName", "componentName") as? ComponentName
        if (direct != null) return direct.packageName

        val key = ReflectionAccess.readString(value, "getKey")
            ?: ReflectionAccess.readField(value, "mKey", "key") as? String
            ?: return null
        return ComponentName.unflattenFromString(key)?.packageName
            ?: key.substringBefore('/').takeIf { it.contains('.') }
    }

    private fun methods(clazz: Class<*>): Sequence<Method> =
        ReflectionAccess.hierarchyMethods(clazz)
            .filterNot { Modifier.isAbstract(it.modifiers) || it.declaringClass.isInterface }
            .distinctBy(Method::toGenericString)

    private fun install(method: Method, id: String, hooker: XposedInterface.Hooker): Boolean {
        if (Modifier.isAbstract(method.modifiers) || method.declaringClass.isInterface) return false
        val key = "$id#${method.toGenericString()}"
        if (!installedMethods.add(key)) return false
        return runCatching {
            method.isAccessible = true
            hook(method).setId(id).intercept(hooker)
            record("HOOK_INSTALLED id=$id method=${method.toGenericString()}")
            true
        }.onFailure {
            installedMethods.remove(key)
            record("HOOK_FAILED id=$id method=${method.toGenericString()} error=${it.javaClass.name}")
        }.getOrDefault(false)
    }

    private fun record(message: String) {
        val line = "pid=${Process.myPid()} process=$processName $message"
        runCatching { Log.i(TAG, line) }
        runCatching { log(Log.INFO, TAG, line) }
    }

    private companion object {
        const val TAG = "ListCleaner.SettingsAuthority"
        const val A11Y_SUBPAGE_CAPTURE_ID = "lc-settings-a11y-subpage-capture"
        const val A11Y_PREF_PANEL_CAPTURE_ID = "lc-settings-a11y-pref-panel-capture"
        const val SETTINGS_PACKAGE = "com.android.settings"
        const val VPN_SETTINGS_CLASS = "com.android.settings.vpn2.VpnSettings"
        const val DEFAULT_AUTOFILL_PICKER_CLASS =
            "com.android.settings.applications.defaultapps.DefaultAutofillPicker"
        const val DREAM_HOOK_ID = "lc-settings-dream-order"
        const val VPN_HOOK_ID = "lc-settings-vpn-authority"
        const val AUTOFILL_HOOK_ID = "lc-settings-autofill-picker"

        val SETTINGS_PATHS = setOf(EntryRuntimePath.SETTINGS_VPN, EntryRuntimePath.SETTINGS_AUTOFILL_PICKER)
        val SETTINGS_KINDS = ENTRY_RUNTIME_DEFINITIONS.values.asSequence()
            .filter { definition -> definition.expectedPaths.any { it in SETTINGS_PATHS } }
            .mapTo(linkedSetOf()) { it.kind }.apply { add(IntentKind.DREAM) }
    }
}

