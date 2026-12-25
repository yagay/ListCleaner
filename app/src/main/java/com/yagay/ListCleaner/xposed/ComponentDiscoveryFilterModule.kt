package com.yagay.ListCleaner.xposed

import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ResolveInfo
import android.os.Binder
import android.os.Process
import android.util.Log
import com.yagay.ListCleaner.data.PersistentComponentState
import com.yagay.ListCleaner.data.RuleRepository
import com.yagay.ListCleaner.domain.AndroidUid
import com.yagay.ListCleaner.domain.ManagerIdentity
import com.yagay.ListCleaner.domain.ModuleConfig
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import kotlinx.serialization.json.Json
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/** Secondary discovery barrier for Root-managed components. */
internal class ComponentDiscoveryFilterModule(host: XposedHandlerHost) : XposedHandler(host) {
    internal enum class Surface(val action: String) {
        TILE("android.service.quicksettings.action.QS_TILE"),
        SHORTCUT("android.intent.action.CREATE_SHORTCUT"),
        WIDGET("android.appwidget.action.APPWIDGET_UPDATE")
    }

    internal class PreparedDiscovery(
        val surface: Surface,
        val fallbackUserId: Int?,
        val callerUid: Int,
        val protectedComponents: Set<String>,
    )

    @Volatile private var processName = ""
    @Volatile private var protectedComponents: Set<String> = emptySet()
    @Volatile private var managerAppId: Int = -1
    internal var delegatedActivityHooks = false
    internal var delegatedServiceHooks = false

    private val installedMethods = ConcurrentHashMap.newKeySet<String>()
    private val listResults = SafeListResultExtractor(::record)
    private val configJson = Json { ignoreUnknownKeys = true }
    private val preferences by lazy(LazyThreadSafetyMode.PUBLICATION) {
        getRemotePreferences(RuleRepository.REMOTE_PREFS)
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        processName = "system"
        initializePreferences()
        installPackageManagerDiscoveryHooks(param.classLoader)
        installAppWidgetHooks(param.classLoader)
    }

    override fun replaceHookHandle(handle: XposedInterface.HookHandle): Boolean {
        val method = handle.executable as? Method ?: return false
        return when (handle.id) {
            PMS_HOOK_ID -> {
                if (isDelegatedMethod(method.name)) return false
                handle.replaceHook(discoveryQueryHooker(method))
                installedMethods.add("PMS#${method.toGenericString()}")
                true
            }
            WIDGET_HOOK_ID -> {
                handle.replaceHook(widgetProviderHooker())
                installedMethods.add("WIDGET#${method.toGenericString()}")
                true
            }
            else -> false
        }
    }

    private fun isDelegatedMethod(methodName: String): Boolean =
        (delegatedActivityHooks && "Activit" in methodName) ||
            (delegatedServiceHooks && "Service" in methodName)

    override fun onHotReloaded(classLoaders: Set<ClassLoader>) {
        processName = "system"
        initializePreferences()
        classLoaders.forEach { loader ->
            installPackageManagerDiscoveryHooks(loader)
            installAppWidgetHooks(loader)
        }
    }

    private fun initializePreferences() {
        host.registerPreferenceListener { key ->
            if (key == null || key == PersistentComponentState.REMOTE_KEY || key == RuleRepository.KEY_CONFIG) {
                refreshPolicy("preference changed")
            }
        }
        refreshPolicy("init")
    }

    @Synchronized
    private fun refreshPolicy(reason: String) {
        runCatching {
            val runtime = RuntimeComponentPolicy.snapshot()
            if (reason == "preference changed" && runtime.authoritative) {
                protectedComponents = runtime.protectedComponents
                managerAppId = runtime.managerAppId
                if (RuntimeDiagnosticState.enabled) {
                    record(
                        "POLICY_READ reason=$reason protected=${protectedComponents.size} " +
                            "managerAppId=$managerAppId runtimeAuthoritative=true"
                    )
                }
                return@runCatching
            }
            val config = preferences.getString(RuleRepository.KEY_CONFIG, null)?.let { encoded ->
                if (encoded.length > RuleRepository.MAX_BACKUP_CHARS) return@let null
                configJson.decodeFromString(ModuleConfig.serializer(), encoded)
                    .validated()
            }
            protectedComponents = if (config?.rootDisabledComponents != null) {
                PersistentComponentState.sanitize(config.rootDisabledComponents)
            } else {
                PersistentComponentState.sanitize(
                    preferences.getStringSet(PersistentComponentState.REMOTE_KEY, emptySet()).orEmpty()
                )
            }
            managerAppId = config?.managerAppId ?: -1
            record(
                "POLICY_READ reason=$reason protected=${protectedComponents.size} " +
                    "managerAppId=$managerAppId runtimeAuthoritative=${runtime.authoritative}"
            )
        }.onFailure { Log.e(TAG, "Unable to refresh discovery policy; keeping previous snapshot", it) }
    }

    private fun effectivePolicy(): RuntimeComponentPolicySnapshot {
        val runtime = RuntimeComponentPolicy.snapshot()
        return if (runtime.authoritative) runtime else RuntimeComponentPolicySnapshot(
            managerAppId = managerAppId,
            protectedComponents = protectedComponents,
        )
    }

    private fun installPackageManagerDiscoveryHooks(classLoader: ClassLoader) {
        var installed = 0
        var resolvedClasses = 0
        val missingClasses = mutableListOf<Pair<String, String>>()
        PMS_CLASSES.forEach { className ->
            val clazz = runCatching { Class.forName(className, false, classLoader) }.getOrElse {
                missingClasses += className to it.javaClass.name
                return@forEach
            }
            resolvedClasses++
            generateSequence(clazz as Class<*>?) { it.superclass }
                .flatMap { it.declaredMethods.asSequence() }
                .filter { method ->
                    !Modifier.isAbstract(method.modifiers) &&
                        !method.declaringClass.isInterface &&
                        isDiscoveryQueryMethod(method) &&
                        !isDelegatedMethod(method.name)
                }
                .distinctBy(Method::toGenericString)
                .forEach { method ->
                    val key = "PMS#${method.toGenericString()}"
                    if (!installedMethods.add(key)) return@forEach
                    runCatching {
                        method.isAccessible = true
                        hook(method).setId(PMS_HOOK_ID).intercept(discoveryQueryHooker(method))
                        installed++
                        record("PMS_HOOK_INSTALLED method=${method.toGenericString()}")
                    }.onFailure {
                        installedMethods.remove(key)
                        record("PMS_HOOK_FAILED method=${method.toGenericString()} error=${it.javaClass.name}")
                    }
                }
        }
        if (resolvedClasses == 0) {
            missingClasses.forEach { (className, errorName) ->
                record("PMS_CLASS_UNAVAILABLE class=$className error=$errorName")
            }
        }
        record("PMS_HOOKS_READY new=$installed total=${installedMethods.size}")
    }

    private fun isDiscoveryQueryMethod(method: Method): Boolean {
        if (method.parameterTypes.none { Intent::class.java.isAssignableFrom(it) }) return false
        val supportedResult = List::class.java.isAssignableFrom(method.returnType) ||
            method.returnType.name.endsWith("ParceledListSlice")
        if (!supportedResult) return false
        return method.name in setOf(
            "queryIntentActivities", "queryIntentActivitiesAsUser", "queryIntentActivitiesInternal",
            "queryIntentServices", "queryIntentServicesAsUser", "queryIntentServicesInternal",
            "queryIntentReceivers", "queryIntentReceiversAsUser", "queryIntentReceiversInternal",
            "queryBroadcastReceivers", "queryBroadcastReceiversAsUser", "queryBroadcastReceiversInternal"
        )
    }

    internal fun prepareDiscoveryFilter(
        method: Method,
        chain: XposedInterface.Chain,
        binderUid: Int = Binder.getCallingUid(),
    ): PreparedDiscovery? {
        val intent = chain.args.firstOrNull { it is Intent } as? Intent ?: return null
        val surface = surfaceFor(method.name, intent) ?: return null
        val policy = effectivePolicy()
        if (policy.protectedComponents.isEmpty()) return null
        val callerUid = HookCallIdentity.packageManagerCallerUid(
            methodName = method.name,
            parameterTypeNames = method.parameterTypes.map { it.name },
            args = chain.args,
            binderUid = binderUid,
        )
        if (ManagerIdentity.matches(callerUid, policy.managerAppId)) return null
        return PreparedDiscovery(surface, queryUserId(chain), callerUid, policy.protectedComponents)
    }

    internal fun filterPreparedResult(original: Any?, prepared: PreparedDiscovery): Any? =
        filterResolveResult(
            original = original,
            surface = prepared.surface,
            fallbackUserId = prepared.fallbackUserId,
            callerUid = prepared.callerUid,
            protectedComponents = prepared.protectedComponents,
        )

    private fun discoveryQueryHooker(method: Method) = XposedInterface.Hooker { chain ->
        val prepared = prepareDiscoveryFilter(method, chain) ?: return@Hooker chain.proceed()
        val original = chain.proceed()
        filterPreparedResult(original, prepared)
    }

    private fun surfaceFor(methodName: String, intent: Intent): Surface? {
        val action = (intent.selector ?: intent).action ?: return null
        return when {
            action == Surface.TILE.action && "Service" in methodName -> Surface.TILE
            action == Surface.SHORTCUT.action && ("Activit" in methodName || "Activities" in methodName) -> Surface.SHORTCUT
            action == Surface.WIDGET.action && ("Receiver" in methodName || "Broadcast" in methodName) -> Surface.WIDGET
            else -> null
        }
    }

    private fun queryUserId(chain: XposedInterface.Chain): Int? =
        chain.args.indices.filter { chain.args.getOrNull(it) is Int }
            .lastOrNull()?.let { chain.args.getOrNull(it) as? Int }

    private fun filterResolveResult(
        original: Any?,
        surface: Surface,
        fallbackUserId: Int?,
        callerUid: Int,
        protectedComponents: Set<String>,
    ): Any? {
        if (protectedComponents.isEmpty()) return original
        val result = listResults.extract(original) ?: return original
        var removed = 0
        val filtered = result.values.filter { value ->
            val info = value as? ResolveInfo ?: return@filter true
            val componentInfo = when (surface) {
                Surface.TILE -> info.serviceInfo
                Surface.SHORTCUT, Surface.WIDGET -> info.activityInfo
            } ?: return@filter true
            val userId = componentUserId(componentInfo, fallbackUserId) ?: return@filter true
            val component = ComponentName(componentInfo.packageName, componentInfo.name)
            val protected = PersistentComponentState.key(userId, component) in protectedComponents
            if (protected) {
                removed++
                record(
                    "DISCOVERY_FILTERED surface=$surface user=$userId callerUid=$callerUid " +
                        "component=${component.flattenToShortString()}"
                )
            }
            !protected
        }
        if (removed == 0) return original
        return result.rebuild(filtered)
    }

    private fun componentUserId(info: android.content.pm.ComponentInfo, fallback: Int?): Int? {
        val uid = info.applicationInfo?.uid ?: -1
        if (uid >= 0) return AndroidUid.userId(uid)
        return fallback?.takeIf { it >= 0 }
    }

    private fun installAppWidgetHooks(classLoader: ClassLoader) {
        val clazz = runCatching { Class.forName(APP_WIDGET_SERVICE, false, classLoader) }.getOrElse {
            record("WIDGET_CLASS_UNAVAILABLE class=$APP_WIDGET_SERVICE error=${it.javaClass.name}")
            return
        }
        var installed = 0
        generateSequence(clazz as Class<*>?) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .filter { method ->
                method.name == "getInstalledProvidersForProfile" &&
                    (List::class.java.isAssignableFrom(method.returnType) ||
                        method.returnType.name.endsWith("ParceledListSlice"))
            }
            .distinctBy(Method::toGenericString)
            .forEach { method ->
                val key = "WIDGET#${method.toGenericString()}"
                if (!installedMethods.add(key)) return@forEach
                runCatching {
                    method.isAccessible = true
                    hook(method).setId(WIDGET_HOOK_ID).intercept(widgetProviderHooker())
                    installed++
                    record("WIDGET_HOOK_INSTALLED method=${method.toGenericString()}")
                }.onFailure {
                    installedMethods.remove(key)
                    record("WIDGET_HOOK_FAILED method=${method.toGenericString()} error=${it.javaClass.name}")
                }
            }
        record("WIDGET_HOOKS_READY new=$installed")
    }

    private fun widgetProviderHooker() = XposedInterface.Hooker { chain ->
        val callerUid = Binder.getCallingUid()
        val policy = effectivePolicy()
        if (ManagerIdentity.matches(callerUid, policy.managerAppId)) return@Hooker chain.proceed()

        val original = chain.proceed()
        if (policy.protectedComponents.isEmpty()) return@Hooker original
        val result = listResults.extract(original) ?: return@Hooker original
        val fallbackUserId = chain.args.filterIsInstance<Int>().getOrNull(1)
            ?: chain.args.filterIsInstance<Int>().lastOrNull()
        var removed = 0
        val filtered = result.values.filter { value ->
            val info = value as? AppWidgetProviderInfo ?: return@filter true
            val provider = info.provider ?: return@filter true
            val userId = fallbackUserId ?: return@filter true
            val protected = PersistentComponentState.key(userId, provider) in policy.protectedComponents
            if (protected) {
                removed++
                record(
                    "WIDGET_PROVIDER_FILTERED user=$userId callerUid=$callerUid " +
                        "component=${provider.flattenToShortString()}"
                )
            }
            !protected
        }
        if (removed == 0) original else result.rebuild(filtered)
    }

    private fun record(message: String) {
        val line = "pid=${Process.myPid()} process=$processName $message"
        runCatching { Log.i(TAG, line) }
        runCatching { log(Log.INFO, TAG, line) }
    }

    private companion object {
        const val TAG = "ListCleaner.DiscoveryFilter"
        const val PMS_HOOK_ID = "lc-component-discovery-pm"
        const val WIDGET_HOOK_ID = "lc-component-discovery-widget"
        const val APP_WIDGET_SERVICE = "com.android.server.appwidget.AppWidgetServiceImpl"

        val PMS_CLASSES = listOf(
            "com.android.server.pm.PackageManagerService\$IPackageManagerImpl",
            "com.android.server.pm.IPackageManagerImpl",
            "com.android.server.pm.PackageManagerService",
            "com.android.server.pm.ComputerEngine",
            "com.android.server.pm.ComputerLocked",
        )
    }
}
