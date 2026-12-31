package com.yagay.ListCleaner.xposed

import android.content.Intent
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ResolveInfo
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import com.yagay.ListCleaner.BuildConfig
import com.yagay.ListCleaner.domain.AndroidUid
import com.yagay.ListCleaner.domain.RuntimeAckCodec
import com.yagay.ListCleaner.domain.RuntimeProtocol
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.os.Process
import android.util.Log
import com.yagay.ListCleaner.data.PersistentComponentState
import com.yagay.ListCleaner.data.RuleRepository
import com.yagay.ListCleaner.domain.DisplayMode
import com.yagay.ListCleaner.domain.entryGroup
import com.yagay.ListCleaner.domain.IntentKind
import com.yagay.ListCleaner.domain.EntryGroup
import com.yagay.ListCleaner.domain.DirectShareTypeConfig
import com.yagay.ListCleaner.domain.PriorityConfig
import com.yagay.ListCleaner.domain.OpenTypeConfig
import com.yagay.ListCleaner.domain.shareTypeKeyForMime
import com.yagay.ListCleaner.domain.OpenPreset
import com.yagay.ListCleaner.domain.BrowserLinkConfig
import com.yagay.ListCleaner.domain.normalizeBrowserHost
import com.yagay.ListCleaner.domain.VisibilityCompatConfig
import com.yagay.ListCleaner.domain.matchOpenPreset
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import com.yagay.ListCleaner.domain.ModuleConfig
import com.yagay.ListCleaner.domain.FilterPolicy
import com.yagay.ListCleaner.domain.ManagerTextQueryPolicy
import com.yagay.ListCleaner.domain.intentKind
import com.yagay.ListCleaner.domain.ManagerIdentity
import com.yagay.ListCleaner.domain.VisibilityLayout
import com.yagay.ListCleaner.domain.VisibilitySignature
import com.yagay.ListCleaner.domain.VisibilityScope
import kotlinx.serialization.json.Json
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Level 1 filters PackageManager resolver results. Level 2 runs only in system_server and adds
 * caller-aware Android package-visibility filtering for apps selected in the hidden-app list.
 * Third-party apps do not need LSPosed scope. Real package/component state is never changed.
 */
class ListCleanerModule : XposedModule() {
    private data class MethodAccessor(val method: Method?)
    private data class PackageNameAccessor(val getter: Method?, val field: Field?)
    private data class ResolverPolicy(
        val include: Boolean,
        val rank: Int,
        val title: String?,
    )

    private data class UserPolicyGeneration(
        val primary: RuntimeRuleSnapshot,
        val otherUsers: Map<Int, RuntimeRuleSnapshot>,
    )

    @Volatile private var policies = UserPolicyGeneration(
        primary = RuntimeRuleSnapshot(
            configured = emptySet(),
            displayMode = DisplayMode.HIDE_SELECTED,
            priorities = PriorityConfig(),
            openTypes = OpenTypeConfig(),
            browserLinks = BrowserLinkConfig(),
            diagnostic = false,
        ),
        otherUsers = emptyMap(),
    )
    private val activeQuerySnapshot = ThreadLocal<RuntimeRuleSnapshot?>()
    private val activeQueryUserContext = ThreadLocal<HookCallIdentity.QueryUserContext?>()
    private val snapshot: RuntimeRuleSnapshot get() = activeQuerySnapshot.get() ?: policies.primary

    private fun snapshotForUser(userId: Int): RuntimeRuleSnapshot {
        // Do not use the thread-local snapshot as a base: nested cross-user queries
        // must resolve from the correct, atomically published generation.
        val generation = policies
        if (userId == 0) return generation.primary
        return generation.otherUsers[userId] ?: generation.primary.copy(
            configured = emptySet(),
            displayMode = DisplayMode.SHOW_ALL,
            modeOverrides = emptyMap(),
            priorities = PriorityConfig(),
            openTypes = OpenTypeConfig(),
            browserLinks = BrowserLinkConfig(),
            hiddenFromApps = emptySet(),
            visibilityCompat = VisibilityCompatConfig(),
        )
    }

    private var lastEncodedConfig: String? = null
    @Volatile private var runtimeTransportActive = false
    @Volatile private var appliedRuntimeRevision = -1L
    @Volatile private var listenerRegistered = false
    private var processName = ""
    private var systemServer = false
    private var diagnosticWindow = 0L
    private var diagnosticCount = 0
    private var suppressedCount = 0L
    private var detailCount = 0
    private var suppressedDetails = 0L
    @Volatile private var nextPreferencePoll = 0L
    private val queryInProgress = ThreadLocal<Boolean>()
    private val queryFaultCircuits = ConcurrentHashMap<String, HookFailureCircuit>()
    private val installedMethods = ConcurrentHashMap.newKeySet<String>()
    private val tracedActions = ConcurrentHashMap.newKeySet<String>()
    private val queryHits = AtomicLong()
    private val visibilityHits = AtomicLong()
    private val orderingHits = AtomicLong()
    private val packagesForUidCache = ConcurrentHashMap<Class<*>, MethodAccessor>()
    private val packageNameAccessorCache = ConcurrentHashMap<Class<*>, PackageNameAccessor>()
    private val callerPackageFieldsCache = ConcurrentHashMap<Class<*>, List<Field>>()
    private val listResults = SafeListResultExtractor(::record)
    private val runtimeTransfers = RuntimeConfigTransferStore(::record)
    private val orderingEngine = ResolverOrderingEngine(::diagnostic)
    private val recentResolverOrders = ConcurrentHashMap<String, Pair<String, Long>>()
    private val resolverOrderCapture by lazy(LazyThreadSafetyMode.PUBLICATION) {
        RuntimeInterfaceCaptureWriter(::record)
    }
    private val configJson = Json { ignoreUnknownKeys = true }
    private val preferences by lazy(LazyThreadSafetyMode.PUBLICATION) {
        getRemotePreferences(RuleRepository.REMOTE_PREFS)
    }

    private val preferenceHub = SharedPreferenceEventHub()
    @Volatile private var coreEnabled = false
    @Volatile private var handlers: List<XposedModuleHandler> = emptyList()
    @Volatile private var handlerHost: XposedHandlerHost? = null
    @Volatile private var discoveryFilterHandler: ComponentDiscoveryFilterModule? = null
    @Volatile private var pmEntryFilterHandler: PackageManagerEntryFilterModule? = null
    @Volatile private var shortcutSurfaceHandler: ShortcutSurfaceModule? = null

    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (coreEnabled &&
            (key == null || key == RuleRepository.KEY_CONFIG ||
                (key in RuleRepository.SYNCED_KEYS && !preferences.contains(RuleRepository.KEY_CONFIG)))
        ) {
            refreshRulesSafely("preference changed")
        }
        // Dispatch after ListCleanerModule updates RuntimeComponentPolicy so system_server
        // handlers see the already-parsed authoritative policy and skip duplicate JSON parses.
        preferenceHub.dispatch(key)
    }

    private fun buildHandlers(isSystemServer: Boolean, process: String): List<XposedModuleHandler> {
        val base = process.substringBefore(':')
        discoveryFilterHandler = null
        pmEntryFilterHandler = null
        shortcutSurfaceHandler = null
        val host = XposedHandlerHost(
            api = this,
            preferencesProvider = { preferences },
            sharedListenerRegistrar = { callback ->
                preferenceHub.add(callback)
                if (!listenerRegistered) ensurePreferenceListener()
            },
            isSystemServer = isSystemServer,
            processName = process,
        )
        handlerHost = host
        val result = mutableListOf<XposedModuleHandler>()
        if (isSystemServer) {
            val discovery = ComponentDiscoveryFilterModule(host).apply {
                delegatedActivityHooks = true
                delegatedServiceHooks = true
            }
            val pmEntry = PackageManagerEntryFilterModule(host, discovery).apply {
                delegatedActivityHooks = true
            }
            val shortcutSurface = ShortcutSurfaceModule(host)
            discoveryFilterHandler = discovery
            pmEntryFilterHandler = pmEntry
            shortcutSurfaceHandler = shortcutSurface
            result += ComponentStateGuardModule(host)
            result += discovery
            result += pmEntry
            result += SystemManagerEntryFilterModule(host)
            result += shortcutSurface
        } else {
            if (process == "system:ui" || process == SYSTEM_UI_PACKAGE || base in CHOOSER_HOST_PROCESSES) {
                result += DirectShareConsistencyModule(host)
                result += PackageScopedResolverFilterModule(host)
            }
            if (process == "com.android.settings") {
                result += CombinedProviderSettingsModule(host)
                result += SettingsEntryAuthorityModule(host)
            }
            if (process == SYSTEM_UI_PACKAGE || process == "com.android.settings") {
                result += AospSurfaceFilterModule(host)
            }
            if (base in DOCUMENTS_UI_PACKAGES) {
                result += DocumentsUiRootsModule(host)
            }
            if (base == NFC_PACKAGE) {
                result += NfcPaymentModule(host)
            }
            if (looksLikeRoleController(base)) {
                result += RoleControllerModule(host)
            }
            if (com.yagay.ListCleaner.domain.EmbeddedDirectShareProfiles.matching(base).isNotEmpty()) {
                result += EmbeddedDirectShareModule(host)
            }
            if (base in LAUNCHER_PACKAGES) {
                result += LauncherShortcutObserverModule(host)
            }
        }
        return result
    }

    private fun needsCoreModule(isSystemServer: Boolean, process: String): Boolean {
        if (isSystemServer) return true
        val base = process.substringBefore(':')
        return process == "system:ui" ||
            process == SYSTEM_UI_PACKAGE ||
            base == FRAMEWORK_PACKAGE ||
            base == INTENT_RESOLVER_PACKAGE
    }

    private fun ensurePreferenceListener() {
        if (listenerRegistered) return
        synchronized(this) {
            if (listenerRegistered) return
            runCatching {
                preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
                listenerRegistered = true
            }.onFailure { Log.e(TAG, "Preference listener registration failed", it) }
        }
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
        systemServer = param.isSystemServer
        coreEnabled = needsCoreModule(systemServer, processName)
        handlers = buildHandlers(systemServer, processName)
        if (!coreEnabled && handlers.isEmpty()) {
            detach()
            return
        }
        handlers.forEach { it.onModuleLoaded(param) }
        record(
            "MODULE_LOADED version=${BuildConfig.VERSION_CODE} systemServer=$systemServer " +
                "core=$coreEnabled handlers=${handlers.size} hotReload=api102 frameworkLog=direct-api"
        )
    }

    @Synchronized override fun onHotReloading(param: HotReloadingParam): Boolean {
        handlers.forEach { runCatching { it.onHotReloading() } }
        preferenceHub.clear()
        if (listenerRegistered) {
            runCatching { preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener) }
            listenerRegistered = false
        }
        resolverOrderCapture.shutdown()
        SharedBackgroundExecutor.shutdown()
        record("HOT_RELOAD_RETIRING version=${BuildConfig.VERSION_CODE}")
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        processName = param.processName
        systemServer = param.isSystemServer
        coreEnabled = needsCoreModule(systemServer, processName)
        handlers = buildHandlers(systemServer, processName)
        val loaders = linkedSetOf<ClassLoader>()
        try {
            if (coreEnabled) {
                val reloadBaseProcess = processName.substringBefore(':')
                val expectedQueryHookId = when {
                    systemServer -> "$HOOK_ID-system"
                    reloadBaseProcess == FRAMEWORK_PACKAGE || reloadBaseProcess == INTENT_RESOLVER_PACKAGE -> "$HOOK_ID-resolver"
                    else -> null
                }
                if (expectedQueryHookId != null) {
                    check(param.oldHookHandles.any { handle ->
                        val method = handle.executable as? Method
                        handle.id == expectedQueryHookId && method != null && isQueryIntentActivitiesMethod(method)
                    }) { "No compatible query handle; restart required" }
                }
                initializePreferences()
            } else if (handlers.isNotEmpty()) {
                ensurePreferenceListener()
            }

            var handlerHooks = 0
            param.oldHookHandles.forEach { handle ->
                val method = handle.executable as? Method
                method?.declaringClass?.classLoader?.let(loaders::add)
                val layer = when (handle.id) {
                    "$HOOK_ID-system" -> Layer.SYSTEM
                    "$HOOK_ID-resolver" -> Layer.RESOLVER
                    else -> null
                }
                when {
                    coreEnabled && method != null && layer != null && isQueryIntentActivitiesMethod(method) -> {
                        handle.replaceHook(queryHooker(layer))
                        installedMethods.add("${method.declaringClass.name}#${method.toGenericString()}@$layer")
                    }
                    coreEnabled && method != null && handle.id == VISIBILITY_HOOK_ID && method.name == "shouldFilterApplication" -> {
                        val adapter = visibilityAdapter(method)
                        if (adapter != null) {
                            handle.replaceHook(systemVisibilityHooker(adapter))
                            installedMethods.add("VISIBILITY#${method.toGenericString()}")
                        } else {
                            record("VISIBILITY_RELOAD_SKIP method=${method.toGenericString()} reason=unsupported_signature")
                            handle.unhook()
                        }
                    }
                    coreEnabled && method != null && handle.id == FINAL_ORDER_HOOK_ID -> {
                        handle.replaceHook(orderHooker())
                        installedMethods.add("ORDER#${method.toGenericString()}")
                    }
                    coreEnabled && method != null && handle.id == ALPHA_ORDER_HOOK_ID -> {
                        handle.replaceHook(alphabeticalOrderHooker())
                        installedMethods.add("ALPHA#${method.toGenericString()}")
                    }
                    handlers.any { it.replaceHookHandle(handle) } -> handlerHooks++
                    else -> handle.unhook()
                }
            }

            if (!systemServer) runCatching {
                val application = Class.forName("android.app.ActivityThread")
                    .getDeclaredMethod("currentApplication").invoke(null) as? Context
                application?.classLoader?.let(loaders::add)
            }.onFailure { record("ORDER_LOADER_UNAVAILABLE error=${it.javaClass.name}") }

            if (coreEnabled) {
                val baseProcess = processName.substringBefore(':')
                val isLazyResolverHost = processName == "system:ui" || processName == SYSTEM_UI_PACKAGE
                val hasResolverHooks = installedMethods.any { it.endsWith("@${Layer.RESOLVER}") }
                val expectedLayer = when {
                    systemServer -> Layer.SYSTEM
                    baseProcess == FRAMEWORK_PACKAGE || baseProcess == INTENT_RESOLVER_PACKAGE -> Layer.RESOLVER
                    isLazyResolverHost && hasResolverHooks -> Layer.RESOLVER
                    else -> null
                }
                when (expectedLayer) {
                    Layer.SYSTEM -> loaders.forEach { loader ->
                        DirectShareActiveScanBridge.initialize(loader, ::record)
                        installSystemServerQueryHooks(loader)
                    }
                    Layer.RESOLVER -> loaders.forEach { loader ->
                        installResolverClientHooks(loader)
                    }
                    null -> if (!isLazyResolverHost) {
                        record("HOT_RELOAD_SKIP package=$baseProcess reason=system_scope_pseudo_process")
                    }
                }
                if (expectedLayer != null) {
                    check(installedMethods.any { it.endsWith("@$expectedLayer") }) {
                        "No query hooks after reload; restart required"
                    }
                }
            }
            handlers.forEach { it.onHotReloaded(loaders) }
            val coreHooks = installedMethods.size
            record(
                "HOT_RELOAD_READY version=${BuildConfig.VERSION_CODE} hooks=${coreHooks + handlerHooks} " +
                    "coreHooks=$coreHooks handlerHooks=$handlerHooks handlers=${handlers.size}"
            )
            if (coreEnabled && !systemServer && !processName.startsWith(SYSTEM_UI_PACKAGE)) recordOrderingCapability()
        } catch (failure: Throwable) {
            record("HOT_RELOAD_FAILED version=${BuildConfig.VERSION_CODE} error=${failure.javaClass.name}")
            throw failure
        }
    }

    private fun pollPreferences() {
        if (runtimeTransportActive) return
        val now = SystemClock.elapsedRealtime()
        if (now < nextPreferencePoll) return
        synchronized(this) {
            if (runtimeTransportActive) return
            val lockedNow = SystemClock.elapsedRealtime()
            if (lockedNow < nextPreferencePoll) return
            nextPreferencePoll = lockedNow + if (listenerRegistered) 10_000 else 2_000
            refreshRulesSafely("query poll")
        }
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        systemServer = true
        record("SYSTEM_SERVER_STARTING loader=${param.classLoader.javaClass.name}")
        initializePreferences()
        // The authenticated control endpoint and scanner must share one module
        // classloader and service lifecycle, independent of shortcut Hook order.
        DirectShareActiveScanBridge.initialize(param.classLoader, ::record)
        installSystemServerQueryHooks(param.classLoader)
        handlers.forEach { it.onSystemServerStarting(param) }
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (systemServer) {
            if (!listenerRegistered) initializePreferences()
            handlers.forEach { it.onPackageReady(param) }
            return
        }
        if (coreEnabled && (param.packageName == FRAMEWORK_PACKAGE || param.packageName == INTENT_RESOLVER_PACKAGE)) {
            record("PACKAGE_READY package=${param.packageName} loader=${param.classLoader.javaClass.name}")
            initializePreferences()
            installResolverClientHooks(param.classLoader)
        }
        handlers.forEach { it.onPackageReady(param) }
    }

    private fun installSystemServerQueryHooks(classLoader: ClassLoader) {
        val result = HookDiscoveryEngine.install(classLoader, SYSTEM_QUERY_CLASSES.asIterable(),
            ::isQueryIntentActivitiesMethod) { method -> installHook(method, Layer.SYSTEM) }
        val active = installedMethods.count { it.endsWith("@SYSTEM") }
        if (active == 0) record("SYSTEM_HOOKS_UNAVAILABLE resolved=${result.resolvedClasses} candidates=${result.candidates} missing=${result.missing} failures=${result.failed}")
        record("SYSTEM_HOOKS new=${result.installed} total=${installedMethods.size}")
        installSystemVisibilityHooks(classLoader)
    }

    private fun installSystemVisibilityHooks(classLoader: ClassLoader) {
        var installed = 0
        SYSTEM_VISIBILITY_CLASSES.forEach { className ->
            val clazz = runCatching { Class.forName(className, false, classLoader) }.getOrElse {
                diagnostic("VISIBILITY_CLASS_UNAVAILABLE class=$className error=${it.javaClass.name}")
                return@forEach
            }
            val methods = runCatching {
                generateSequence(clazz as Class<*>?) { it.superclass }
                    .flatMap { it.declaredMethods.asSequence() }
                    .filter { method ->
                        method.name == "shouldFilterApplication" &&
                            method.returnType == Boolean::class.javaPrimitiveType
                    }.distinctBy(Method::toGenericString).toList()
            }.getOrElse {
                record("VISIBILITY_DISCOVERY_FAILED class=$className error=${it.javaClass.name}")
                emptyList()
            }
            methods.forEach { method ->
                val adapter = visibilityAdapter(method)
                if (adapter == null) {
                    record("VISIBILITY_HOOK_SKIP method=${method.toGenericString()} reason=unsupported_signature")
                    return@forEach
                }
                val key = "VISIBILITY#${method.toGenericString()}"
                if (!installedMethods.add(key)) return@forEach
                runCatching {
                    method.isAccessible = true
                    hook(method).setId(VISIBILITY_HOOK_ID).intercept(systemVisibilityHooker(adapter))
                    installed++
                    record("VISIBILITY_HOOK_INSTALLED method=${method.toGenericString()} uidIndex=${adapter.uidIndex} callerIndex=${adapter.callerSettingIndex} targetIndex=${adapter.targetIndex}")
                }.onFailure {
                    installedMethods.remove(key)
                    record("VISIBILITY_HOOK_FAILED method=${method.toGenericString()} error=${it.javaClass.name}")
                }
            }
        }
        record("VISIBILITY_HOOKS new=$installed callers=${snapshot.hiddenFromApps.size} scopes=${snapshot.visibilityCompat.scopes.map { it.name }.sorted()} targets=${snapshot.allSelectedPackages.size}")
    }

    private fun visibilityAdapter(method: Method): VisibilityLayout? =
        VisibilitySignature.parse(method.parameterTypes.map { it.name })

    private fun systemVisibilityHooker(adapter: VisibilityLayout) = XposedInterface.Hooker { chain ->
        pollPreferences()
        val args = chain.args
        val callingUid = args.getOrNull(adapter.uidIndex) as? Int ?: return@Hooker chain.proceed()
        val current = snapshotForUser(com.yagay.ListCleaner.domain.AndroidUid.userId(callingUid))
        if (current.displayMode != DisplayMode.HIDE_SELECTED ||
            current.hiddenFromApps.isEmpty() || current.allSelectedPackages.isEmpty()) {
            return@Hooker chain.proceed()
        }

        if (!FilterPolicy.ordinaryAppCaller(callingUid)) return@Hooker chain.proceed()

        val computer = args.firstOrNull { value -> value != null && hasGetPackagesForUid(value.javaClass) }
        val callers = if (computer != null) packagesForUid(computer, callingUid)
            else packageNamesFromCallerSetting(adapter.callerSettingIndex?.let(args::getOrNull))
        if (callers.isEmpty() || callers.none { it in current.hiddenFromApps }) return@Hooker chain.proceed()

        val target = packageNameFromState(args.getOrNull(adapter.targetIndex)) ?: return@Hooker chain.proceed()
        if (target in callers || target == MANAGER_PACKAGE || target !in current.allSelectedPackages) {
            return@Hooker chain.proceed()
        }

        visibilityHits.incrementAndGet()
        diagnostic("SYSTEM_VISIBILITY_FILTER uid=$callingUid caller=${callers.sorted()} target=$target scopes=${current.visibilityCompat.scopes.map { it.name }.sorted()}")
        true
    }

    private fun packageNamesFromCallerSetting(value: Any?): Set<String> {
        if (value == null) return emptySet()
        packageNameFromState(value)?.let { return setOf(it) }
        val result = linkedSetOf<String>()
        callerPackageFields(value.javaClass).forEach { field ->
            runCatching {
                when (val nested = field.get(value)) {
                    is Array<*> -> nested.asSequence()
                    is Collection<*> -> nested.asSequence()
                    is Map<*, *> -> nested.values.asSequence()
                    else -> emptySequence()
                }.mapNotNull(::packageNameFromState).forEach(result::add)
            }
        }
        return result
    }

    private fun callerPackageFields(clazz: Class<*>): List<Field> = callerPackageFieldsCache.computeIfAbsent(clazz) {
        generateSequence(clazz as Class<*>?) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .filter { field ->
                val name = field.name.lowercase()
                "package" in name || "packages" in name
            }
            .take(12)
            .onEach { it.isAccessible = true }
            .toList()
    }

    private fun packagesForUidMethod(clazz: Class<*>): Method? = packagesForUidCache.computeIfAbsent(clazz) {
        MethodAccessor(
            generateSequence(clazz as Class<*>?) { it.superclass }
                .flatMap { it.declaredMethods.asSequence() }
                .firstOrNull { candidate ->
                    candidate.name == "getPackagesForUid" && candidate.parameterTypes.size == 1 &&
                        candidate.parameterTypes[0] == Int::class.javaPrimitiveType
                }?.apply { isAccessible = true }
        )
    }.method

    private fun hasGetPackagesForUid(clazz: Class<*>): Boolean = packagesForUidMethod(clazz) != null

    private fun packagesForUid(computer: Any, uid: Int): Set<String> {
        val method = packagesForUidMethod(computer.javaClass) ?: return emptySet()
        val identity = Binder.clearCallingIdentity()
        return try {
            when (val result = method.invoke(computer, uid)) {
                is Array<*> -> result.filterIsInstance<String>().toSet()
                is Collection<*> -> result.filterIsInstance<String>().toSet()
                else -> emptySet()
            }
        } catch (failure: Throwable) {
            diagnostic("SYSTEM_VISIBILITY_CALLER_FAILED uid=$uid error=${failure.javaClass.name}")
            emptySet()
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun verifiedManagerAppIdForProbe(
        chain: XposedInterface.Chain,
        callerUid: Int,
    ): Int? {
        if (callerUid < 0) return null
        val candidates = buildList {
            chain.thisObject?.let(::add)
            chain.args.filterNotNull().forEach(::add)
        }
        val owner = candidates.firstOrNull { value ->
            hasGetPackagesForUid(value.javaClass) &&
                MANAGER_PACKAGE in packagesForUid(value, callerUid)
        }
        if (owner == null) {
            record("CONFIG_PROBE_IDENTITY uid=$callerUid verified=false")
            return null
        }
        val appId = AndroidUid.appId(callerUid)
        return appId.takeIf(ManagerIdentity::valid)?.also {
            if (tracedActions.add("config_identity:$callerUid")) {
                record("CONFIG_PROBE_IDENTITY uid=$callerUid appId=$it verified=true")
            }
        }
    }

    private fun packageNameAccessor(clazz: Class<*>): PackageNameAccessor = packageNameAccessorCache.computeIfAbsent(clazz) {
        val classes = generateSequence(clazz as Class<*>?) { it.superclass }.toList()
        val getter = classes.asSequence().flatMap { current -> current.declaredMethods.asSequence() }
            .firstOrNull { method ->
                method.parameterTypes.isEmpty() && method.returnType == String::class.java &&
                    method.name in setOf("getPackageName", "getName")
            }?.apply { isAccessible = true }
        val field = classes.asSequence().flatMap { current -> current.declaredFields.asSequence() }
            .firstOrNull { it.type == String::class.java && it.name in setOf("mName", "name", "packageName", "mPackageName") }
            ?.apply { isAccessible = true }
        PackageNameAccessor(getter, field)
    }

    private fun packageNameFromState(value: Any?): String? {
        if (value == null || value is Number || value is Boolean || value is ClassLoader) return null
        if (value is String) return value.takeIf(::looksLikePackageName)
        val accessor = packageNameAccessor(value.javaClass)
        runCatching {
            (accessor.getter?.invoke(value) as? String)?.takeIf(::looksLikePackageName)
        }.getOrNull()?.let { return it }
        return runCatching {
            (accessor.field?.get(value) as? String)?.takeIf(::looksLikePackageName)
        }.getOrNull()
    }

    private fun looksLikePackageName(value: String): Boolean =
        value.length in 3..255 && '.' in value && value.none { it.isWhitespace() || it.isISOControl() }

    private fun installResolverClientHooks(classLoader: ClassLoader) {
        val clazz = runCatching {
            Class.forName("android.app.ApplicationPackageManager", false, classLoader)
        }.getOrElse {
            record("RESOLVER_CLASS_UNAVAILABLE error=${it.javaClass.name}")
            return
        }
        var installed = 0
        clazz.declaredMethods.filter(::isQueryIntentActivitiesMethod).forEach { method ->
            if (installHook(method, Layer.RESOLVER)) installed++
        }
        record("RESOLVER_HOOKS new=$installed total=${installedMethods.size}")
        installFinalOrderingHooks(classLoader)
    }

    private fun installFinalOrderingHooks(loader: ClassLoader) {
        val candidates = listOf(
            "com.android.internal.app.ResolverListAdapter",
            "com.android.internal.app.ChooserListAdapter",
            "com.android.intentresolver.ResolverListAdapter",
            "com.android.intentresolver.ChooserListAdapter",
        )
        var resolvedClasses = 0
        val missingClasses = mutableListOf<String>()
        candidates.forEach { name ->
            val clazz = runCatching { Class.forName(name, false, loader) }.getOrElse {
                missingClasses += name
                return@forEach
            }
            resolvedClasses++
            runCatching {
                val methods = clazz.declaredMethods.filter(::isProcessSortedListMethod)
                if (methods.isEmpty()) {
                    val inherited = ReflectionAccess.hierarchyMethods(clazz).any(::isProcessSortedListMethod)
                    if (!inherited) {
                        record("ORDER_METHOD_UNAVAILABLE class=$name signature=processSortedList_List[_boolean]")
                    }
                }
                methods.forEach { method ->
                    val key = "ORDER#${method.toGenericString()}"
                    if (installedMethods.add(key)) {
                        try {
                            hook(method).setId(FINAL_ORDER_HOOK_ID).intercept(orderHooker())
                            record("ORDER_HOOK_INSTALLED method=${method.toGenericString()}")
                        } catch (failure: Throwable) {
                            installedMethods.remove(key)
                            record("ORDER_HOOK_FAILED error=${failure.javaClass.name}")
                        }
                    }
                }
            }.onFailure { record("ORDER_DISCOVERY_FAILED class=$name error=${it.javaClass.name}") }
        }
        if (resolvedClasses == 0) {
            missingClasses.forEach { name -> record("ORDER_CLASS_UNAVAILABLE class=$name") }
        }
        runCatching {
            val method = Class.forName("android.widget.BaseAdapter", false, loader)
                .getDeclaredMethod("notifyDataSetChanged")
            val key = "ALPHA#${method.toGenericString()}"
            if (installedMethods.add(key)) {
                try {
                    hook(method).setId(ALPHA_ORDER_HOOK_ID).intercept(alphabeticalOrderHooker())
                    record("ORDER_HOOK_INSTALLED stage=alpha method=${method.toGenericString()}")
                } catch (failure: Throwable) {
                    installedMethods.remove(key)
                    throw failure
                }
            }
        }.onFailure { record("ORDER_HOOK_FAILED stage=alpha error=${it.javaClass.name}") }
        recordOrderingCapability()
    }

    private fun isProcessSortedListMethod(method: Method): Boolean =
        method.name == "processSortedList" && (
            (method.parameterTypes.size == 2 &&
                method.parameterTypes[0] == List::class.java &&
                method.parameterTypes[1] == Boolean::class.javaPrimitiveType) ||
                (method.parameterTypes.size == 1 &&
                    method.parameterTypes[0] == List::class.java)
            )

    private fun recordOrderingCapability() = record("ORDER_CAPABILITY ranked=${installedMethods.any { it.startsWith("ORDER#") }} alphaBoundary=${installedMethods.any { it.startsWith("ALPHA#") }} hits=${orderingHits.get()}")

    private fun adapterKind(receiver: Any): IntentKind? {
        val intent = OrderingAccess.targetIntent(receiver) as? Intent ?: return null
        val effective = intent.selector ?: intent
        val context = runCatching { OrderingAccess.field(receiver, "mContext") as? Context }.getOrNull()
        val mime = effective.type ?: runCatching {
            context?.let { effective.resolveTypeIfNeeded(it.contentResolver) }
        }.getOrNull()
        return effective.intentKind(mime)
    }

    private fun adapterOpenPreset(receiver: Any, kind: IntentKind): OpenPreset? {
        if (kind != IntentKind.OPEN) return null
        val intent = OrderingAccess.targetIntent(receiver) as? Intent ?: return null
        val effective = intent.selector ?: intent
        val context = runCatching { OrderingAccess.field(receiver, "mContext") as? Context }.getOrNull()
        val mime = effective.type ?: runCatching { context?.let { effective.resolveTypeIfNeeded(it.contentResolver) } }.getOrNull()
        val data = effective.data
        return matchOpenPreset(kind, mime, data?.scheme, data?.lastPathSegment ?: data?.path)
    }

    private fun adapterShareTypeKey(
        receiver: Any, kind: IntentKind, current: RuntimeRuleSnapshot,
    ): String? {
        if (kind !in setOf(IntentKind.SHARE, IntentKind.SHARE_MULTIPLE)) return null
        val intent = OrderingAccess.targetIntent(receiver) as? Intent ?: return null
        val effective = intent.selector ?: intent
        val context = runCatching { OrderingAccess.field(receiver, "mContext") as? Context }.getOrNull()
        val mime = effective.type ?: runCatching {
            context?.let { effective.resolveTypeIfNeeded(it.contentResolver) }
        }.getOrNull()
        return shareTypeKeyForMime(mime, current.openTypes.customDefinitions)
    }

    private fun adapterBrowserHost(receiver: Any, kind: IntentKind): String? {
        if (kind != IntentKind.BROWSER) return null
        val intent = OrderingAccess.targetIntent(receiver) as? Intent ?: return null
        val effective = intent.selector ?: intent
        return normalizeBrowserHost(effective.data?.host)
    }

    private fun orderHooker() = XposedInterface.Hooker { chain ->
        val replacement = runCatching {
            val receiver = chain.thisObject ?: return@runCatching null
            val kind = adapterKind(receiver) ?: run {
                diagnostic("ORDER_SKIP reason=unclassified_intent")
                return@runCatching null
            }
            val items = chain.args[0] as? List<*> ?: return@runCatching null

            val ordered = if (orderingEngine.hasResolverPolicyMetadata(items, "ranked")) {
                orderingEngine.orderItemsFromMetadata(items, kind, "ranked")
            } else {
                pollPreferences()
                val current = snapshotForUser(com.yagay.ListCleaner.domain.AndroidUid.userId(Process.myUid()))
                val preset = adapterOpenPreset(receiver, kind)
                val browserHost = adapterBrowserHost(receiver, kind)
                val shareTypeKey = adapterShareTypeKey(receiver, kind, current)
                if (!orderingEngine.hasEffectivePriorities(kind, preset, browserHost, current, shareTypeKey)) {
                    diagnostic("ORDER_SKIP kind=$kind reason=no_priorities")
                    return@runCatching null
                }
                orderingEngine.orderItems(
                    items,
                    kind,
                    current,
                    "ranked",
                    preset = preset,
                    browserHost = browserHost,
                    shareTypeKey = shareTypeKey,
                )
            }
            if (ordered === items) null else chain.args.toTypedArray().also { it[0] = ordered }
        }.getOrElse {
            diagnostic("ORDER_FAILED error=${it.javaClass.name}")
            null
        }
        val result = if (replacement == null) chain.proceed() else chain.proceed(replacement)
        if (replacement != null) {
            orderingHits.incrementAndGet()
            diagnostic("ORDER_DELIVERED stage=ranked")
        }
        // processSortedList receives the ranked Resolver/Chooser targets. This stage
        // is closer to the visible order than PackageManager, but is not proof
        // of the final pixels (OEMs may rearrange pinned/dynamic targets later).
        val receiver = chain.thisObject
        if (receiver != null) runCatching {
            val items = (replacement?.get(0) ?: chain.args[0]) as? List<*>
            captureAdapterOrder(receiver, items, "ranked")
        }.onFailure { diagnostic("ORDER_CAPTURE_FAILED stage=ranked error=${it.javaClass.name}") }
        result
    }

    private fun alphabeticalOrderHooker() = XposedInterface.Hooker { chain ->
        val receiver = chain.thisObject
        if (receiver != null && OrderingAccess.isChooser(receiver)) runCatching {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                diagnostic("ORDER_SKIP stage=alpha reason=not_main_thread")
                return@runCatching
            }
            val kind = adapterKind(receiver) ?: return@runCatching
            val items = OrderingAccess.field(receiver, "mSortedList")
            if (items == null || items.javaClass != java.util.ArrayList::class.java) {
                diagnostic("ORDER_SKIP stage=alpha reason=unsupported_backing_list")
                return@runCatching
            }
            @Suppress("UNCHECKED_CAST")
            val list = items as java.util.ArrayList<Any?>
            val callerTargets = OrderingAccess.field(receiver, "mCallerTargets") as List<*>
            val fixed = callerTargets.map { target ->
                val info = OrderingAccess.call(requireNotNull(target), "getResolveInfo") as ResolveInfo
                info.activityInfo.packageName
            }.toSet()

            val ordered = if (orderingEngine.hasResolverPolicyMetadata(list, "alpha")) {
                orderingEngine.orderItemsFromMetadata(list, kind, "alpha", fixed)
            } else {
                pollPreferences()
                val localSnapshot = snapshotForUser(com.yagay.ListCleaner.domain.AndroidUid.userId(Process.myUid()))
                if (localSnapshot.modeFor(kind) == DisplayMode.SHOW_ALL) {
                    diagnostic("ORDER_SKIP stage=alpha reason=show_all")
                    return@runCatching
                }
                val preset = adapterOpenPreset(receiver, kind)
                val browserHost = adapterBrowserHost(receiver, kind)
                orderingEngine.orderItems(list, kind, localSnapshot, "alpha", fixed, preset, browserHost)
            }
            if (ordered !== list) {
                ordered.forEachIndexed { index, item -> list[index] = item }
                orderingHits.incrementAndGet()
                diagnostic("ORDER_DELIVERED stage=alpha kind=$kind")
            }
        }.onFailure { diagnostic("ORDER_FAILED stage=alpha error=${it.javaClass.name}") }
        val result = chain.proceed()
        // Chooser's mSortedList after notifyDataSetChanged is a later app-target
        // boundary. This still deliberately excludes dynamic/direct-share targets.
        if (receiver != null && OrderingAccess.isChooser(receiver)) runCatching {
            val items = OrderingAccess.field(receiver, "mSortedList") as? List<*>
            captureAdapterOrder(receiver, items, "alpha")
        }.onFailure { diagnostic("ORDER_CAPTURE_FAILED stage=alpha error=${it.javaClass.name}") }
        result
    }

    private fun captureAdapterOrder(receiver: Any, items: List<*>?, stage: String) {
        if (items == null) return
        val intent = (OrderingAccess.targetIntent(receiver) as? Intent) ?: return
        val effective = intent.selector ?: intent
        val kind = adapterKind(receiver) ?: return
        // Do not misrepresent Direct Share contacts as application ResolveInfo rows.
        val components = orderingEngine.orderedComponentIds(items, stage) ?: return
        // Preserve a genuinely empty adapter return rather than showing stale captures.
        val dedupKey = "${System.identityHashCode(receiver)}@$stage"
        val signature = "${kind.name}/${effective.action}/${effective.type}/${effective.data?.host}/" +
            components.joinToString("|")
        val now = SystemClock.elapsedRealtime()
        val previous = recentResolverOrders[dedupKey]
        if (previous != null && previous.first == signature &&
            now - previous.second in 0L..1500L) return
        if (recentResolverOrders.size > 128) recentResolverOrders.clear()
        recentResolverOrders[dedupKey] = signature to now
        val requestType = effective.type ?: runCatching {
            val context = OrderingAccess.field(receiver, "mContext") as? Context
            context?.let { effective.resolveTypeIfNeeded(it.contentResolver) }
        }.getOrNull()
        resolverOrderCapture.publish(
            kind = kind,
            source = if (stage == "alpha") "CHOOSER_ADAPTER_ORDER" else "RESOLVER_RANKED_ORDER",
            userId = AndroidUid.userId(Process.myUid()),
            callerPackage = processName,
            callerUid = Process.myUid(),
            packages = components.map { it.substringBefore('/') },
            components = components,
            requestAction = effective.action.orEmpty(),
            requestMimeType = requestType.orEmpty(),
            requestHost = normalizeBrowserHost(effective.data?.host).orEmpty(),
            resolverOrdered = true,
            context = (OrderingAccess.field(receiver, "mContext") as? Context),
        )
        diagnostic("ORDER_CAPTURED kind=$kind stage=$stage count=${components.size} uiVerified=false")
    }

    private fun installHook(method: Method, layer: Layer): Boolean {
        if (!HookDiscoveryEngine.hookable(method)) return false
        val key = "${method.declaringClass.name}#${method.toGenericString()}@$layer"
        if (!installedMethods.add(key)) return false
        return runCatching {
            method.isAccessible = true
            hook(method).setId("$HOOK_ID-${layer.name.lowercase()}").intercept(queryHooker(layer))
            record("HOOK_INSTALLED layer=$layer method=${method.toGenericString()}")
            true
        }.getOrElse {
            installedMethods.remove(key)
            record("HOOK_FAILED layer=$layer method=${method.toGenericString()} error=${it.javaClass.name}")
            Log.w(TAG, "Unable to hook ${method.declaringClass.name}.${method.name}", it)
            false
        }
    }

    private fun applyDelegatedActivityFilters(
        result: Any?,
        discoveryPrepared: ComponentDiscoveryFilterModule.PreparedDiscovery?,
        entryPrepared: PackageManagerEntryFilterModule.PreparedEntryQuery?,
    ): Any? {
        var current = result
        if (discoveryPrepared != null) {
            current = runCatching {
                discoveryFilterHandler?.filterPreparedResult(current, discoveryPrepared) ?: current
            }.getOrDefault(current)
        }
        if (entryPrepared != null) {
            current = runCatching {
                pmEntryFilterHandler?.filterPreparedEntry(current, entryPrepared) ?: current
            }.getOrDefault(current)
        }
        return current
    }

    private fun queryHooker(layer: Layer) = XposedInterface.Hooker { chain ->
        val methodId = "$layer:${chain.executable}"
        val circuit = queryFaultCircuits.computeIfAbsent(methodId) { HookFailureCircuit() }
        val isSystem = layer == Layer.SYSTEM
        val queriedMethod = if (isSystem) chain.executable as? Method else null
        val binderUid = if (isSystem) Binder.getCallingUid() else -1
        if (isSystem && queriedMethod != null) {
            val handled = shortcutSurfaceHandler?.tryHandleObservedDiscovery(queriedMethod, chain, binderUid)
            if (handled != null && handled !== ShortcutSurfaceModule.UNHANDLED) {
                return@Hooker handled
            }
        }
        val discoveryPrepared = if (isSystem && queriedMethod != null) {
            runCatching {
                discoveryFilterHandler?.prepareDiscoveryFilter(queriedMethod, chain, binderUid)
            }.getOrNull()
        } else null
        val entryPrepared = if (isSystem && queriedMethod != null) {
            runCatching {
                pmEntryFilterHandler?.prepareEntryQuery(queriedMethod, chain, binderUid)
            }.getOrNull()
        } else null
        if (circuit.isDisabled() || queryInProgress.get() == true) {
            return@Hooker applyDelegatedActivityFilters(chain.proceed(), discoveryPrepared, entryPrepared)
        }
        val callerUid = binderUid
        queryInProgress.set(true)
        try {
            if (isSystem) pollPreferences()
            val original = if (layer == Layer.RESOLVER) {
                val intentIndex = chain.args.indexOfFirst { it is Intent }
                if (intentIndex >= 0) {
                    val replacement = chain.args.toTypedArray()
                    replacement[intentIndex] = Intent(chain.args[intentIndex] as Intent).apply {
                        putExtra(RuntimeProtocol.EXTRA_RESOLVER_REQUEST, true)
                    }
                    chain.proceed(replacement)
                } else {
                    chain.proceed()
                }
            } else {
                chain.proceed()
            }
            // Binder identity can belong to a different user than the one queried.
            // Unknown system_server signatures fail open instead of borrowing another
            // Android profile's selection or ordering policy.
            val method = queriedMethod ?: (chain.executable as? Method)
            val userContext = HookCallIdentity.queryUserContext(
                layerIsSystem = isSystem,
                methodName = method?.name,
                parameterTypeNames = method?.parameterTypes?.map { it.name }.orEmpty(),
                args = chain.args.toList(),
                binderUid = callerUid,
                processUid = Process.myUid(),
            )
            val targetUserId = userContext.targetUserId
            if (targetUserId == null) {
                diagnostic(
                    "FILTER_SKIP layer=$layer reason=unknown_query_user callerUid=$callerUid " +
                        "method=${method?.name} signature=${method?.parameterTypes?.joinToString(",") { it.name }} " +
                        "args=${chain.args.map { if (it is Int || it is Long || it is Boolean) it else it?.javaClass?.simpleName }}"
                )
                return@Hooker applyDelegatedActivityFilters(original, discoveryPrepared, entryPrepared)
            }
            if (isSystem && targetUserId != 0 &&
                targetUserId !in policies.otherUsers) {
                diagnostic(
                    "PROFILE_POLICY_MISSING userId=$targetUserId callerUid=$callerUid " +
                        "configuredUsers=${policies.otherUsers.keys.sorted()}"
                )
            }
            val userPolicy = snapshotForUser(targetUserId)
            val requestedAction = (chain.args.firstOrNull { it is Intent } as? Intent)?.let {
                (it.selector ?: it).action
            }
            if (requestedAction == Intent.ACTION_PROCESS_TEXT) {
                diagnostic(
                    "PROCESS_TEXT_PROFILE kind=PROCESS_TEXT layer=$layer targetUser=$targetUserId callerUid=$callerUid " +
                        "processUser=${userContext.processUserId} source=${userContext.source} " +
                        "callerUser=${if (callerUid >= 0) com.yagay.ListCleaner.domain.AndroidUid.userId(callerUid) else -1} " +
                        "configured=${targetUserId == 0 || targetUserId in policies.otherUsers} " +
                        "rules=${userPolicy.configured.count { it.startsWith("PROCESS_TEXT|") }} " +
                        "mode=${userPolicy.displayMode} result=${original?.javaClass?.name}"
                )
            }
            activeQueryUserContext.set(userContext)
            activeQuerySnapshot.set(userPolicy)
            val filtered = try {
                processQuery(chain, original, layer, callerUid).also { circuit.recordSuccess() }
            } catch (failure: Throwable) {
                if (circuit.recordFailure()) {
                    record("HOOK_DISABLED layer=$layer method=$methodId reason=consecutive_filter_failures")
                }
                diagnostic("FILTER_FAILED layer=$layer error=${failure.javaClass.name}; keeping original")
                original
            }
            applyDelegatedActivityFilters(filtered, discoveryPrepared, entryPrepared)
        } finally {
            activeQuerySnapshot.remove()
            activeQueryUserContext.remove()
            queryInProgress.remove()
        }
    }

    private fun resolveQueryMime(
        chain: XposedInterface.Chain,
        intent: Intent,
        layer: Layer,
        systemResolvedType: String?
    ): String? {
        intent.type?.let { return it }
        if (layer == Layer.SYSTEM) return systemResolvedType
        val data = intent.data ?: return null
        if (data.scheme != "content") return null
        val receiver = chain.thisObject ?: return null
        val context = runCatching { OrderingAccess.field(receiver, "mContext") as? Context }.getOrNull() ?: return null
        return runCatching { intent.resolveTypeIfNeeded(context.contentResolver) }
            .onFailure { diagnostic("MIME_RESOLVE_FAILED layer=$layer error=${it.javaClass.name}") }
            .getOrNull()
    }

    private fun handleRuntimeProbe(
        chain: XposedInterface.Chain,
        original: Any?,
        callerUid: Int,
        intent: Intent,
    ): Any? {
        val protocol = intent.getIntExtra(RuntimeProtocol.EXTRA_PROTOCOL_VERSION, 1)
        val operation = intent.getStringExtra(RuntimeProtocol.EXTRA_OPERATION)
        val expectedDigest = intent
            .getStringExtra(RuntimeProtocol.EXTRA_EXPECTED_DIGEST)
            ?.takeIf(RuntimeProtocol::validDigest)

        val verifiedManagerAppId = verifiedManagerAppIdForProbe(chain, callerUid)
            ?: return original

        var directShareResult: DirectShareActiveScanBridge.ReadResult? = null
        if (operation == RuntimeProtocol.OP_SCAN_DIRECT_SHARE ||
            operation == RuntimeProtocol.OP_READ_DIRECT_SHARE) {
            // Authorize BEFORE enqueueing background work. A manager UID proven
            // by PackageManager still needs a matching, applied config digest.
            val targetUser = intent.getIntExtra(RuntimeProtocol.EXTRA_SCAN_USER_ID, -1)
            val token = intent.getStringExtra(RuntimeProtocol.EXTRA_SCAN_TOKEN)
            val current = snapshot
            val authorized = protocol == RuntimeProtocol.VERSION &&
                ManagerIdentity.matches(callerUid, current.managerAppId) &&
                current.digest.isNotEmpty() && current.digest == expectedDigest &&
                (targetUser == com.yagay.ListCleaner.domain.AndroidUid.userId(callerUid) ||
                    targetUser in policies.otherUsers.keys) &&
                RuntimeProtocol.validTransferId(token)
            if (!authorized) {
                record("DIRECT_SCAN_REQUEST_REJECT uid=$callerUid user=$targetUser reason=identity_or_config")
                return original
            }
            if (operation == RuntimeProtocol.OP_SCAN_DIRECT_SHARE) {
                if (!DirectShareActiveScanBridge.request(targetUser, requireNotNull(token))) {
                    record("DIRECT_SCAN_REQUEST_REJECT uid=$callerUid user=$targetUser reason=unavailable_or_busy")
                    return original
                }
                record("DIRECT_SCAN_REQUEST_ACCEPT uid=$callerUid user=$targetUser")
            } else {
                directShareResult = DirectShareActiveScanBridge.read(
                    targetUser, requireNotNull(token),
                    intent.getIntExtra(RuntimeProtocol.EXTRA_SCAN_CHUNK_INDEX, -1)
                ) ?: return original
            }
            // Fall through to the standard Runtime Protocol ACK below.
        } else if (operation == RuntimeProtocol.OP_CHUNK) {
            if (protocol != RuntimeProtocol.VERSION) {
                record("CONFIG_PUSH_REJECT stage=chunk uid=$callerUid reason=protocol protocol=$protocol")
                return original
            }
            runtimeTransfers.append(intent, callerUid)
            return original
        }

        when (operation) {
            RuntimeProtocol.OP_BEGIN -> {
                if (protocol == RuntimeProtocol.VERSION) {
                    runtimeTransfers.begin(intent, callerUid, verifiedManagerAppId)
                } else {
                    record("CONFIG_PUSH_REJECT stage=begin uid=$callerUid reason=protocol protocol=$protocol")
                }
                return original
            }
            RuntimeProtocol.OP_SCAN_DIRECT_SHARE, RuntimeProtocol.OP_READ_DIRECT_SHARE -> Unit
            RuntimeProtocol.OP_COMMIT -> {
                if (protocol != RuntimeProtocol.VERSION) return original
                val completed = runtimeTransfers.commit(intent, callerUid, verifiedManagerAppId)
                    ?: return original
                val applied = runCatching {
                    applyAtomicConfig(
                        encoded = completed.encoded,
                        reason = "runtime push",
                        source = "probe-v2",
                        expectedDigest = completed.digest,
                        expectedManagerAppId = verifiedManagerAppId,
                    )
                }.onFailure {
                    record(
                        "CONFIG_PUSH_REJECT stage=commit uid=$callerUid transfer=${completed.id} " +
                            "reason=${it.javaClass.name}"
                    )
                }.getOrDefault(false)
                if (!applied) return original
                runtimeTransportActive = true
                appliedRuntimeRevision = completed.revision
                val updatedUserId = activeQueryUserContext.get()?.targetUserId ?: 0
                val updatedPrimary = policies.primary
                activeQuerySnapshot.set(snapshotForUser(updatedUserId))
                record(
                    "CONFIG_PUSH_APPLIED uid=$callerUid transfer=${completed.id} revision=${completed.revision} " +
                        "digest=${completed.digest} rules=${updatedPrimary.configured.size}"
                )
            }
            null -> Unit
            else -> {
                record("CONFIG_PUSH_REJECT stage=operation uid=$callerUid operation=$operation")
                return original
            }
        }

        val applied = policies.primary
        val digestMatches = expectedDigest == null || applied.digest == expectedDigest
        if (
            ManagerIdentity.matches(callerUid, applied.managerAppId) &&
            applied.digest.isNotEmpty() &&
            digestMatches
        ) {
            val result = extractListResult(original) ?: return original
            val ack = ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = RuntimeProtocol.PACKAGE
                    name = RuntimeProtocol.COMPONENT
                    directShareResult?.let { scan ->
                        metaData = Bundle().apply {
                            putString(RuntimeProtocol.META_SCAN_STATUS, scan.status)
                            putString(RuntimeProtocol.META_SCAN_TOKEN,
                                intent.getStringExtra(RuntimeProtocol.EXTRA_SCAN_TOKEN))
                            putInt(RuntimeProtocol.META_SCAN_USER_ID,
                                intent.getIntExtra(RuntimeProtocol.EXTRA_SCAN_USER_ID, -1))
                            putInt(RuntimeProtocol.META_SCAN_RECORDS, scan.records)
                            putInt(RuntimeProtocol.META_SCAN_CHUNKS, scan.chunks)
                            putString(RuntimeProtocol.META_SCAN_PAYLOAD, scan.payload)
                            putString(RuntimeProtocol.META_SCAN_ERROR, scan.error)
                        }
                    }
                    applicationInfo = ApplicationInfo().apply {
                        packageName = RuntimeProtocol.PACKAGE
                        uid = callerUid
                    }
                }
                nonLocalizedLabel = RuntimeAckCodec.encode(
                    hookCompatVersion = BuildConfig.HOOK_COMPAT_VERSION_CODE.toLong(),
                    ack = RuntimeAckCodec.Ack(
                        digest = applied.digest,
                        queryHits = queryHits.get(),
                        visibilityHits = visibilityHits.get(),
                        orderingHits = orderingHits.get(),
                        componentDiscoveryProtocol = COMPONENT_DISCOVERY_PROTOCOL,
                        runtimeProtocol = RuntimeProtocol.VERSION,
                        revision = appliedRuntimeRevision,
                    ),
                )
            }
            record(
                "CONFIG_ACK moduleVersion=${BuildConfig.VERSION_CODE} " +
                    "hookCompat=${BuildConfig.HOOK_COMPAT_VERSION_CODE} digest=${applied.digest} " +
                    "queryHits=${queryHits.get()} visibilityHits=${visibilityHits.get()} " +
                    "orderHits=${orderingHits.get()} callerUid=$callerUid " +
                    "runtimeProtocol=${RuntimeProtocol.VERSION} revision=$appliedRuntimeRevision"
            )
            return result.rebuild(listOf(ack))
        }

        record(
            "CONFIG_ACK_SKIP callerUid=$callerUid managerAppId=${applied.managerAppId} " +
                "expected=${expectedDigest ?: "none"} actual=${applied.digest.ifEmpty { "none" }} " +
                "identityMatch=${ManagerIdentity.matches(callerUid, applied.managerAppId)}"
        )
        return original
    }

    private fun annotateResolverPolicy(
        kind: IntentKind,
        values: List<*>,
        mimeType: String?,
        scheme: String?,
        fileNameOrPath: String?,
        browserHost: String?,
    ): List<*>? {
        if (values.isEmpty()) return null
        val current = snapshot
        if (current.digest.isEmpty()) return null

        val preset = matchOpenPreset(kind, mimeType, scheme, fileNameOrPath)
        val typedIds = if (kind == IntentKind.OPEN && preset != null) {
            current.openTypes.rules[preset].orEmpty()
        } else {
            emptySet()
        }
        val shareKey = if (kind in setOf(IntentKind.SHARE, IntentKind.SHARE_MULTIPLE))
            shareTypeKeyForMime(mimeType, current.openTypes.customDefinitions) else null
        val shareIds = shareKey?.let { current.openTypes.shareRuleIds(kind, it) }.orEmpty()
        val normalizedHost = if (kind == IntentKind.BROWSER) {
            normalizeBrowserHost(browserHost)
        } else {
            null
        }
        val deepLinkIds = normalizedHost?.let {
            current.browserLinks.rules[it].orEmpty()
        }.orEmpty()

        val policies = values.map { value ->
            val info = value as? ResolveInfo
                ?: return@map ResolverPolicy(true, Int.MAX_VALUE, null)
            val activity = info.activityInfo
                ?: return@map ResolverPolicy(true, Int.MAX_VALUE, null)
            val effectiveKind = orderingEngine.candidateKind(kind, info)
            val policyKind = if (effectiveKind in com.yagay.ListCleaner.domain.DOCUMENTS_UI_SOURCE_KINDS)
                IntentKind.DOCUMENT_PROVIDER else effectiveKind
            if (current.modeFor(policyKind) == DisplayMode.SHOW_ALL) {
                return@map ResolverPolicy(true, Int.MAX_VALUE, null)
            }
            val scopedTypedIds = if (effectiveKind == IntentKind.OPEN) typedIds else emptySet()
            val scopedDeepIds = if (effectiveKind == IntentKind.DEEP_LINK) deepLinkIds else emptySet()
            val scopedShareIds = if (effectiveKind == kind) shareIds else emptySet()
            val hasSelection = current.hasSelection(policyKind) ||
                scopedTypedIds.isNotEmpty() ||
                scopedDeepIds.isNotEmpty() || scopedShareIds.isNotEmpty()
            val canonicalClass = com.yagay.ListCleaner.domain.ComponentIdentity.canonicalClassName(
                activity.packageName,
                activity.name,
                activity.targetActivity,
            )
            val candidateId = "${effectiveKind.name}|${activity.packageName}|$canonicalClass"
            val selected = candidateId in current.configured ||
                (policyKind == IntentKind.DOCUMENT_PROVIDER &&
                    activity.packageName in current.documentUiPackages) ||
                candidateId in scopedTypedIds ||
                candidateId in scopedDeepIds ||
                candidateId in scopedShareIds
            val include = current.modeFor(policyKind).includes(selected, hasSelection)

            val priorities = orderingEngine.effectivePriorities(
                effectiveKind,
                if (effectiveKind == IntentKind.OPEN) preset else null,
                if (effectiveKind == IntentKind.DEEP_LINK) normalizedHost else null,
                current,
                shareTypeKey = shareKey,
            )
            val priorityIndex = priorities.indexOf(activity.packageName)
            val title = current.priorities.titles[candidateId]
            ResolverPolicy(
                include = include,
                rank = if (priorityIndex >= 0) priorityIndex else Int.MAX_VALUE,
                title = title,
            )
        }

        val resolveCount = values.count { it is ResolveInfo && it.activityInfo != null }
        if (resolveCount == 0) return null
        val includedCount = policies.count { it.include }
        val restoreAll = FilterPolicy.restoreEmpty(kind.name, values.size, includedCount)

        val annotated = values.mapIndexed { index, value ->
            val info = value as? ResolveInfo ?: return@mapIndexed value
            val activity = info.activityInfo ?: return@mapIndexed value
            val policy = if (restoreAll) {
                ResolverPolicy(true, Int.MAX_VALUE, null)
            } else {
                policies[index]
            }
            ResolveInfo(info).apply {
                activityInfo = ActivityInfo(activity).apply {
                    metaData = Bundle(activity.metaData ?: Bundle()).apply {
                        putString(RuntimeProtocol.META_POLICY_DIGEST, current.digest)
                        putBoolean(RuntimeProtocol.META_INCLUDE, policy.include)
                        if (policy.rank == Int.MAX_VALUE) {
                            remove(RuntimeProtocol.META_PRIORITY_RANK)
                        } else {
                            putInt(RuntimeProtocol.META_PRIORITY_RANK, policy.rank)
                        }
                    }
                }
                policy.title?.let { nonLocalizedLabel = it }
            }
        }

        diagnostic(
            "RESOLVER_POLICY_METADATA kind=$kind count=${values.size} included=$includedCount " +
                "restoreAll=$restoreAll digest=${current.digest}"
        )
        return annotated
    }

    private fun processQuery(
        chain: XposedInterface.Chain,
        original: Any?,
        layer: Layer,
        callerUid: Int,
    ): Any? {
        val outerIntent = chain.args.firstOrNull { it is Intent } as? Intent
        val intent = outerIntent?.selector ?: outerIntent
        if (
            layer == Layer.SYSTEM &&
            outerIntent?.action == RuntimeProtocol.ACTION &&
            outerIntent.`package` == RuntimeProtocol.PACKAGE &&
            outerIntent.selector == null
        ) {
            return handleRuntimeProbe(chain, original, callerUid, outerIntent)
        }

        val moduleAppId = snapshot.managerAppId
        if (layer == Layer.SYSTEM && !ManagerIdentity.valid(moduleAppId)) {
            diagnostic("FILTER_PAUSED reason=manager_identity_unknown open_module_app_to_sync")
            return original
        }
        // The manager normally stays exempt to keep rule discovery and editing safe.
        // Only its explicit, UID-authenticated, read-only API preview can pass through
        // the same resolver filter path that other app callers take.
        val managerCaller = ManagerIdentity.matches(callerUid, moduleAppId)
        val managerPreview = layer == Layer.SYSTEM && managerCaller &&
            outerIntent?.getBooleanExtra(RuntimeProtocol.EXTRA_MANAGER_PREVIEW_QUERY, false) == true
        val managerCatalog = layer == Layer.SYSTEM && managerCaller &&
            outerIntent?.getBooleanExtra(RuntimeProtocol.EXTRA_MANAGER_CATALOG_QUERY, false) == true
        val isTextAction = outerIntent?.let { (it.selector ?: it).action } == Intent.ACTION_PROCESS_TEXT
        if (ManagerTextQueryPolicy.bypassManager(
                managerCaller, managerPreview, managerCatalog, isTextAction)) {
            if (tracedActions.add("manager_bypass")) {
                record("MANAGER_QUERY_BYPASS uid=$callerUid")
            }
            return original
        }
        if (managerCaller && isTextAction) {
            diagnostic("MANAGER_TEXT_ACTION_MODE callerUid=$callerUid preview=$managerPreview catalog=$managerCatalog")
        }
        if (managerPreview) diagnostic("MANAGER_PREVIEW_QUERY uid=$callerUid requested=true")

        val intentIndex = chain.args.indexOfFirst { it is Intent }
        val systemResolvedType =
            if (layer == Layer.SYSTEM) chain.args.getOrNull(intentIndex + 1) as? String else null
        val resolvedType = intent?.let {
            resolveQueryMime(chain, it, layer, systemResolvedType)
        }
        val kind = intent?.intentKind(resolvedType)
        val explicit = intent?.component != null || intent?.`package` != null ||
            outerIntent?.component != null || outerIntent?.`package` != null
        val privilegedSystem = layer == Layer.SYSTEM && !FilterPolicy.ordinaryAppCaller(callerUid)
        val resolverSystemRequest = privilegedSystem &&
            outerIntent?.getBooleanExtra(RuntimeProtocol.EXTRA_RESOLVER_REQUEST, false) == true

        if (intent != null && kind != null) {
            if (!privilegedSystem) queryHits.incrementAndGet()
            val traceKey = "$layer|$kind|$callerUid"
            if (
                !explicit &&
                (FilterPolicy.ordinaryAppCaller(callerUid) || layer == Layer.RESOLVER) &&
                snapshot.diagnostic &&
                tracedActions.size < 128 &&
                tracedActions.add(traceKey)
            ) {
                diagnostic(
                    "FIRST_QUERY_STACK layer=$layer kind=$kind callerUid=$callerUid action=${intent.action} " +
                        Throwable().stackTrace.take(14).joinToString(" <- ") {
                            "${it.className}.${it.methodName}"
                        }
                )
            }
            diagnostic(
                "QUERY layer=$layer kind=$kind action=${intent.action} mime=$resolvedType " +
                    "scheme=${intent.data?.scheme} " +
                    "ext=${safeExtension(intent.data?.lastPathSegment ?: intent.data?.path)} " +
                    "component=${intent.component?.flattenToShortString()} package=${intent.`package`} " +
                    "callerUid=$callerUid result=${original?.javaClass?.name} " +
                    "rules=${snapshot.configured.size} mode=${snapshot.displayMode}"
            )
        }
        if (intent == null || explicit) {
            if (kind != null) diagnostic("SKIP explicit_component_or_package")
            return original
        }
        if (kind == null) {
            if (intent.action == Intent.ACTION_VIEW) {
                diagnostic("SKIP_UNCLASSIFIED scheme=${intent.data?.scheme} mime=$resolvedType")
            }
            return original
        }

        val extracted = extractListResult(original) ?: run {
            diagnostic("skip $layer ${intent.action}: unsupported result ${original?.javaClass?.name}")
            return original
        }
        val data = intent.data
        val clipUri = intent.clipData?.let { clips ->
            (0 until clips.itemCount).asSequence()
                .mapNotNull { clips.getItemAt(it).uri }
                .firstOrNull { it.scheme == "content" || it.scheme == "file" }
        }
        val openUri = if (kind == IntentKind.OPEN && clipUri != null &&
            matchOpenPreset(kind, resolvedType, clipUri.scheme, clipUri.lastPathSegment ?: clipUri.path) != null &&
            (data == null || matchOpenPreset(kind, resolvedType, data.scheme, data.lastPathSegment ?: data.path) == null)
        ) clipUri else data ?: clipUri
        val openPath = openUri?.lastPathSegment ?: openUri?.path

        if (privilegedSystem) {
            if (!resolverSystemRequest) {
                // A profile-local system UID (e.g. 1001000 for user 10) can build
                // PROCESS_TEXT menus on behalf of that user. Apply only that user's
                // existing text rules; keep all other privileged queries untouched.
                val callerUser = com.yagay.ListCleaner.domain.AndroidUid.userId(callerUid)
                val scopedTextQuery = kind == IntentKind.PROCESS_TEXT &&
                    callerUser == activeQueryUserContext.get()?.targetUserId && callerUser > 0 && callerUser in policies.otherUsers &&
                    snapshot.configured.any { it.startsWith("PROCESS_TEXT|") } &&
                    snapshot.modeFor(IntentKind.PROCESS_TEXT) != DisplayMode.SHOW_ALL
                if (scopedTextQuery) {
                    val filtered = transform(kind, extracted.values, layer, callerUid,
                        resolvedType, openUri?.scheme, openPath, data?.host)
                    diagnostic("PROFILE_TEXT_SYSTEM_QUERY kind=PROCESS_TEXT userId=$callerUser " +
                        "before=${extracted.values.size} after=${filtered?.size ?: extracted.values.size}")
                    return if (filtered == null) original else extracted.rebuild(filtered)
                }
                diagnostic("FILTER_SKIP reason=privileged_caller uid=$callerUid userId=$callerUser kind=$kind")
                return original
            }
            val annotated = annotateResolverPolicy(
                kind = kind,
                values = extracted.values,
                mimeType = resolvedType,
                scheme = openUri?.scheme,
                fileNameOrPath = openPath,
                browserHost = data?.host,
            ) ?: return original
            return extracted.rebuild(annotated)
        }

        if (layer == Layer.RESOLVER && orderingEngine.hasResolverPolicyMetadata(extracted.values, "query")) {
            val filtered = extracted.values.filter { value ->
                val info = value as? ResolveInfo ?: return@filter true
                val meta = info.activityInfo?.metaData ?: return@filter true
                if (!RuntimeProtocol.validDigest(meta.getString(RuntimeProtocol.META_POLICY_DIGEST))) {
                    return@filter true
                }
                meta.getBoolean(RuntimeProtocol.META_INCLUDE, true)
            }
            val ordered = if (kind == IntentKind.PROCESS_TEXT) {
                orderingEngine.orderItemsFromMetadata(filtered, kind, "query")
            } else {
                filtered
            }
            if (filtered.size != extracted.values.size || ordered !== filtered) {
                diagnostic(
                    "RESOLVER_POLICY_APPLIED kind=$kind before=${extracted.values.size} " +
                        "after=${ordered.size}"
                )
                return extracted.rebuild(ordered)
            }
            return original
        }

        val replacement = transform(
            kind,
            extracted.values,
            layer,
            callerUid,
            resolvedType,
            openUri?.scheme,
            openPath,
            data?.host,
        ) ?: return original
        return extracted.rebuild(replacement)
    }

    private fun safeExtension(fileNameOrPath: String?): String? {
        val clean = fileNameOrPath?.substringBefore('?')?.substringBefore('#')?.substringAfterLast('/') ?: return null
        val extension = clean.substringAfterLast('.', "").lowercase()
        return extension.takeIf { it.length in 1..16 && it.all { ch -> ch.isLetterOrDigit() } }
    }

    private fun transform(
        kind: IntentKind,
        values: List<*>,
        layer: Layer,
        callerUid: Int,
        mimeType: String?,
        scheme: String?,
        fileNameOrPath: String?,
        browserHost: String?
    ): List<*>? {
        if (values.isEmpty()) {
            diagnostic("SKIP $layer $kind empty_input")
            return null
        }
        val current = snapshot
        // A resolver query can contain different effective Entry kinds.
        // Resolve each candidate's mode instead of skipping the whole list.

        var changed = false
        var anySelection = false
        val preset = matchOpenPreset(kind, mimeType, scheme, fileNameOrPath)
        val typedIds = if (kind == IntentKind.OPEN && preset != null) {
            current.openTypes.rules[preset].orEmpty()
        } else emptySet()
        val shareKey = if (kind in setOf(IntentKind.SHARE, IntentKind.SHARE_MULTIPLE))
            shareTypeKeyForMime(mimeType, current.openTypes.customDefinitions) else null
        val shareIds = shareKey?.let { current.openTypes.shareRuleIds(kind, it) }.orEmpty()
        val normalizedHost = if (kind == IntentKind.BROWSER) normalizeBrowserHost(browserHost) else null
        val deepLinkIds = normalizedHost?.let { current.browserLinks.rules[it].orEmpty() }.orEmpty()

        val filtered = values.filter { value ->
            val info = value as? ResolveInfo ?: return@filter true
            val activity = info.activityInfo ?: return@filter true
            val effectiveKind = orderingEngine.candidateKind(kind, info)
            val policyKind = if (effectiveKind in com.yagay.ListCleaner.domain.DOCUMENTS_UI_SOURCE_KINDS)
                IntentKind.DOCUMENT_PROVIDER else effectiveKind
            if (FilterPolicy.sameCaller(callerUid, activity.applicationInfo?.uid ?: -1)) {
                diagnostic(
                    "KEEP_SAME_APP $layer $effectiveKind ${activity.packageName}/${activity.name} callerUid=$callerUid",
                    detail = true
                )
                return@filter true
            }

            val scopedTypedIds = if (effectiveKind == IntentKind.OPEN) typedIds else emptySet()
            val scopedDeepIds = if (effectiveKind == IntentKind.DEEP_LINK) deepLinkIds else emptySet()
            val scopedShareIds = if (effectiveKind == kind) shareIds else emptySet()
            val hasSelection = current.hasSelection(policyKind) ||
                scopedTypedIds.isNotEmpty() || scopedDeepIds.isNotEmpty() ||
                scopedShareIds.isNotEmpty()
            anySelection = anySelection || hasSelection
            if (!hasSelection && current.modeFor(policyKind) != DisplayMode.SHOW_SELECTED) return@filter true

            val canonicalClass = com.yagay.ListCleaner.domain.ComponentIdentity.canonicalClassName(
                activity.packageName, activity.name, activity.targetActivity
            )
            val candidateId = "${effectiveKind.name}|${activity.packageName}|$canonicalClass"
            val selected = candidateId in current.configured ||
                (policyKind == IntentKind.DOCUMENT_PROVIDER &&
                    activity.packageName in current.documentUiPackages) ||
                candidateId in scopedTypedIds || candidateId in scopedDeepIds ||
                candidateId in scopedShareIds
            diagnostic(
                "CANDIDATE $layer $effectiveKind preset=$preset host=$normalizedHost " +
                    "${activity.packageName}/${activity.name} target=${activity.targetActivity} " +
                    "canonical=$canonicalClass selected=$selected",
                detail = true
            )
            current.modeFor(policyKind).includes(selected, hasSelection).also {
                if (!it) changed = true
            }
        }

        if (FilterPolicy.restoreEmpty(kind.name, values.size, filtered.size)) {
            diagnostic("RESTORE_ALL $layer $kind before=${values.size} filtered=0")
            Log.w(TAG, "Refusing to empty $kind resolver; keeping Android result")
            return null
        }

        val ordered = if (kind == IntentKind.PROCESS_TEXT) runCatching {
            orderingEngine.orderItems(filtered, kind, current, "text_query", preset = preset, browserHost = normalizedHost)
        }.getOrElse {
            diagnostic("ORDER_FAILED stage=text_query error=${it.javaClass.name}")
            filtered
        } else filtered
        if (ordered !== filtered) changed = true

        val (titled, titleCount) = runCatching {
            applyCustomTitles(kind, ordered, current)
        }.getOrElse { failure ->
            diagnostic("TITLE_FAILED kind=$kind error=${failure.javaClass.name}")
            ordered to 0
        }
        if (titleCount > 0) changed = true
        if (!changed) {
            diagnostic("NO_CHANGE $layer $kind size=${values.size} hasSelection=$anySelection preset=$preset")
            return null
        }
        diagnostic("$layer $kind preset=$preset: ${values.size} -> ${titled.size}")
        if (kind == IntentKind.PROCESS_TEXT) {
            diagnostic("TEXT_MENU_FILTERED kind=PROCESS_TEXT layer=$layer userId=${activeQueryUserContext.get()?.targetUserId} callerUid=$callerUid before=${values.size} after=${titled.size} rules=${current.configured.count { it.startsWith("PROCESS_TEXT|") }}")
        }
        return titled
    }

    private fun applyCustomTitles(
        kind: IntentKind,
        values: List<*>,
        current: RuntimeRuleSnapshot
    ): Pair<List<*>, Int> {
        if (current.priorities.titles.isEmpty()) return values to 0
        var replaced = 0
        val result = values.map { value ->
            val info = value as? ResolveInfo ?: return@map value
            val activity = info.activityInfo ?: return@map value
            val effectiveKind = orderingEngine.candidateKind(kind, info)
            val canonicalClass = com.yagay.ListCleaner.domain.ComponentIdentity.canonicalClassName(
                activity.packageName, activity.name, activity.targetActivity
            )
            val key = "${effectiveKind.name}|${activity.packageName}|$canonicalClass"
            val title = current.priorities.titles[key] ?: return@map value
            replaced++
            ResolveInfo(info).apply { nonLocalizedLabel = title }
        }
        if (replaced > 0) diagnostic("TITLES kind=$kind replaced=$replaced")
        return if (replaced > 0) result to replaced else values to 0
    }

    private fun extractListResult(original: Any?): SafeListResult? = listResults.extract(original)

    @Synchronized private fun initializePreferences() {
        if (listenerRegistered) return
        ensurePreferenceListener()
        refreshRulesSafely("init")
    }

    private fun applyAtomicConfig(
        encoded: String,
        reason: String,
        source: String,
        expectedDigest: String?,
        expectedManagerAppId: Int? = null,
    ): Boolean {
        require(encoded.length <= RuleRepository.MAX_BACKUP_CHARS) { "Config too large" }
        val digest = RuntimeProtocol.digest(encoded)
        if (!expectedDigest.isNullOrBlank() && digest != expectedDigest) {
            record(
                "REMOTE_CONFIG_STALE reason=$reason source=$source " +
                    "expected=$expectedDigest actual=$digest length=${encoded.length}"
            )
            return false
        }
        if (lastEncodedConfig == encoded && snapshot.digest == digest) {
            if (expectedManagerAppId != null && snapshot.managerAppId != expectedManagerAppId) {
                record(
                    "CONFIG_IDENTITY_REJECT source=$source expectedAppId=$expectedManagerAppId " +
                        "actualAppId=${snapshot.managerAppId}"
                )
                return false
            }
            return true
        }

        val config = configJson.decodeFromString(ModuleConfig.serializer(), encoded)
            .validated()

        if (expectedManagerAppId != null && config.managerAppId != expectedManagerAppId) {
            record(
                "CONFIG_IDENTITY_REJECT source=$source expectedAppId=$expectedManagerAppId " +
                    "actualAppId=${config.managerAppId}"
            )
            return false
        }

        val nextSnapshot = RuntimeRuleSnapshot(
            configured = config.rules.filter { it.kind.entryGroup() !in config.disabledEntryGroups && it.kind !in config.disabledEntryKinds }.map { it.id }.toSet(),
            displayMode = config.mode,
            modeOverrides = config.modeOverrides + IntentKind.entries.filter { (it.entryGroup() in config.disabledEntryGroups || it in config.disabledEntryKinds) }.associateWith { DisplayMode.SHOW_ALL },
            priorities = config.priorities.copy(apps = config.priorities.apps.filterKeys { it.entryGroup() !in config.disabledEntryGroups && it !in config.disabledEntryKinds }),
            openTypes = config.openTypes,
            browserLinks = config.browserLinks,
            diagnostic = config.diagnostic,
            managerAppId = config.managerAppId,
            digest = digest,
            hiddenFromApps = config.hiddenFromApps,
            visibilityCompat = config.visibilityCompat,
        )
        val scopeSnapshots = config.userSpaces.mapValues { (_, space) ->
            RuntimeRuleSnapshot(
                configured = space.rules.filter { it.kind.entryGroup() !in space.disabledEntryGroups && it.kind !in space.disabledEntryKinds }.map { it.id }.toSet(),
                displayMode = space.mode,
                modeOverrides = space.modeOverrides + IntentKind.entries.filter { (it.entryGroup() in space.disabledEntryGroups || it in space.disabledEntryKinds) }.associateWith { DisplayMode.SHOW_ALL },
                priorities = space.priorities.copy(apps = space.priorities.apps.filterKeys { it.entryGroup() !in space.disabledEntryGroups && it !in space.disabledEntryKinds }),
                openTypes = space.openTypes,
                browserLinks = space.browserLinks,
                diagnostic = space.diagnostic,
                managerAppId = config.managerAppId,
                digest = digest,
                hiddenFromApps = space.hiddenFromApps,
                visibilityCompat = space.visibilityCompat,
            )
        }
        val protected = config.rootDisabledComponents ?: PersistentComponentState.sanitize(
            preferences.getStringSet(PersistentComponentState.REMOTE_KEY, emptySet()).orEmpty()
        )
        val compiledPolicy = RuntimePolicyCompiler.compile(
            managerAppId = config.managerAppId,
            protectedComponents = protected,
            displayMode = config.mode,
            modeOverrides = config.modeOverrides + IntentKind.entries.filter { (it.entryGroup() in config.disabledEntryGroups || it in config.disabledEntryKinds) }.associateWith { DisplayMode.SHOW_ALL },
            entryRules = nextSnapshot.configured,
            directShareTypes = if ((EntryGroup.SHARE in config.disabledEntryGroups || IntentKind.DIRECT_SHARE in config.disabledEntryKinds)) DirectShareTypeConfig() else config.directShareTypes,
            entryPriorities = config.priorities.apps.filterKeys { it.entryGroup() !in config.disabledEntryGroups && it !in config.disabledEntryKinds },
            digest = digest,
            diagnostic = config.diagnostic,
        )
        policies = UserPolicyGeneration(nextSnapshot, scopeSnapshots)
        RuntimeComponentPolicy.publishForUsers(
            compiledPolicy,
            config.userSpaces.mapValues { (_, space) ->
                RuntimePolicyCompiler.compile(
                    managerAppId = config.managerAppId,
                    protectedComponents = protected,
                    displayMode = space.mode,
                modeOverrides = space.modeOverrides + IntentKind.entries.filter { (it.entryGroup() in space.disabledEntryGroups || it in space.disabledEntryKinds) }.associateWith { DisplayMode.SHOW_ALL },
                    entryRules = space.rules.filter { it.kind.entryGroup() !in space.disabledEntryGroups && it.kind !in space.disabledEntryKinds }.map { it.id },
                    directShareTypes = if ((EntryGroup.SHARE in space.disabledEntryGroups || IntentKind.DIRECT_SHARE in space.disabledEntryKinds)) DirectShareTypeConfig() else space.directShareTypes,
                    entryPriorities = space.priorities.apps.filterKeys { it.entryGroup() !in space.disabledEntryGroups && it !in space.disabledEntryKinds },
                    digest = digest,
                    diagnostic = space.diagnostic,
                )
            }
        )
        lastEncodedConfig = encoded

        record("MANAGER_IDENTITY appId=${config.managerAppId} source=$source")
        record(
            "RULES_READ reason=$reason source=$source count=${snapshot.configured.size} " +
                "mode=${config.mode} diagnostic=${config.diagnostic} atomic=true " +
                "priorities=${config.priorities.apps.mapValues { it.value.size }} " +
                "typedRules=${config.openTypes.rules.mapValues { it.value.size }} " +
                "typedPriorities=${config.openTypes.priorities.mapValues { it.value.size }} " +
                "browserHosts=${config.browserLinks.hosts.size} " +
                "browserRules=${config.browserLinks.rules.mapValues { it.value.size }} " +
                "rootProtected=${protected.size} " +
                "titles=${config.priorities.titles.size} hiddenFromApps=${config.hiddenFromApps.size} " +
                "visibilityScopes=${config.visibilityCompat.scopes.map { it.name }.sorted()} " +
                "visibilityTargets=${snapshot.allSelectedPackages.size} digest=$digest"
        )
        return true
    }

    private fun applyLegacyConfig(
        sourcePreferences: SharedPreferences,
        reason: String,
        source: String,
    ): Boolean {
        val hasMirror = sourcePreferences.contains(RuleRepository.KEY_DISPLAY_MODE) ||
            sourcePreferences.contains(RuleRepository.KEY_RULES) ||
            sourcePreferences.contains(RuleRepository.KEY_PRIORITIES)
        if (!hasMirror) return false

        val rules = sourcePreferences.getStringSet(RuleRepository.KEY_RULES, emptySet()).orEmpty().toSet()
        val mode = DisplayMode.fromStored(
            sourcePreferences.getString(RuleRepository.KEY_DISPLAY_MODE, null),
            sourcePreferences.getBoolean(RuleRepository.KEY_BLACKLIST, true),
        )
        val priorities = runCatching {
            configJson.decodeFromString(
                PriorityConfig.serializer(),
                sourcePreferences.getString(RuleRepository.KEY_PRIORITIES, null) ?: "{}"
            ).validated()
        }.getOrDefault(PriorityConfig())
        val openTypes = runCatching {
            configJson.decodeFromString(
                OpenTypeConfig.serializer(),
                sourcePreferences.getString(RuleRepository.KEY_OPEN_TYPES, null) ?: "{}"
            ).validated()
        }.getOrDefault(OpenTypeConfig())
        val browserLinks = runCatching {
            configJson.decodeFromString(
                BrowserLinkConfig.serializer(),
                sourcePreferences.getString(RuleRepository.KEY_BROWSER_LINKS, null) ?: "{}"
            ).validated()
        }.getOrDefault(BrowserLinkConfig())
        val hiddenFromApps = sourcePreferences.getStringSet(
            RuleRepository.KEY_HIDDEN_FROM_APPS,
            emptySet()
        ).orEmpty().toSet()
        val visibilityScopes = sourcePreferences.getStringSet(
            RuleRepository.KEY_VISIBILITY_SCOPES,
            emptySet()
        ).orEmpty().mapNotNull { name ->
            runCatching { VisibilityScope.valueOf(name) }.getOrNull()
        }.toSet()

        val nextSnapshot = RuntimeRuleSnapshot(
            configured = rules,
            displayMode = mode,
            priorities = priorities,
            openTypes = openTypes,
            browserLinks = browserLinks,
            diagnostic = sourcePreferences.getBoolean(RuleRepository.KEY_DIAGNOSTIC, false),
            managerAppId = -1,
            digest = "",
            hiddenFromApps = hiddenFromApps,
            visibilityCompat = VisibilityCompatConfig(scopes = visibilityScopes).validated(),
        )
        val protected = PersistentComponentState.sanitize(
            sourcePreferences.getStringSet(PersistentComponentState.REMOTE_KEY, emptySet()).orEmpty()
        )
        policies = UserPolicyGeneration(nextSnapshot, emptyMap())
        RuntimeComponentPolicy.publish(
            RuntimePolicyCompiler.compile(
                managerAppId = -1,
                protectedComponents = protected,
                displayMode = mode,
                entryRules = rules,
                entryPriorities = priorities.apps,
                digest = "",
                authoritative = false,
                diagnostic = nextSnapshot.diagnostic,
            )
        )
        lastEncodedConfig = null
        record(
            "RULES_READ reason=$reason source=$source count=${rules.size} " +
                "mode=$mode diagnostic=${snapshot.diagnostic} atomic=false legacy=true " +
                "managerAppId=-1 digest=none " +
                "typedRules=${openTypes.rules.mapValues { it.value.size }} " +
                "browserHosts=${browserLinks.hosts.size} hiddenFromApps=${hiddenFromApps.size}"
        )
        return true
    }

    @Synchronized
    private fun refreshRulesSafely(reason: String) {
        runCatching {
            val cached = preferences
            val cachedEncoded = cached.getString(RuleRepository.KEY_CONFIG, null)
            val cachedDigest = cachedEncoded?.let(RuntimeProtocol::digest)

            if (runtimeTransportActive && cachedDigest != snapshot.digest) {
                record(
                    "REMOTE_CONFIG_IGNORED reason=$reason runtimeAuthoritative=true " +
                        "current=${snapshot.digest.ifEmpty { "none" }} " +
                        "remote=${cachedDigest ?: "none"}"
                )
                return@runCatching
            }

            if (cachedEncoded != null && applyAtomicConfig(
                    encoded = cachedEncoded,
                    reason = reason,
                    source = "remote-preferences",
                    expectedDigest = null,
                )
            ) {
                return@runCatching
            }

            if (runtimeTransportActive) return@runCatching

            applyLegacyConfig(
                sourcePreferences = cached,
                reason = reason,
                source = "legacy",
            )
        }.onFailure {
            record(
                "RULES_READ_FAILED reason=$reason error=${it.javaClass.name} " +
                    "message=${it.message?.take(160) ?: "none"}"
            )
            Log.e(TAG, "Rules refresh failed; keeping previous snapshot", it)
        }
    }

    @Synchronized private fun diagnostic(message: String, detail: Boolean = false) {
        if (!snapshot.diagnostic) return
        val now = SystemClock.elapsedRealtime()
        if (now - diagnosticWindow >= 5_000) {
            if (suppressedCount > 0 || suppressedDetails > 0)
                record("RATE_LIMIT criticalSuppressed=$suppressedCount detailSuppressed=$suppressedDetails")
            diagnosticWindow = now
            diagnosticCount = 0
            suppressedCount = 0
            detailCount = 0
            suppressedDetails = 0
        }
        if (detail) {
            if (detailCount++ >= 40) { suppressedDetails++; return }
        } else if (diagnosticCount++ >= 200) { suppressedCount++; return }
        record(message)
    }

    private fun record(message: String) {
        val line = "pid=${Process.myPid()} process=$processName uptimeMs=${SystemClock.elapsedRealtime()} $message"
        runCatching { Log.i(DIAGNOSTIC_TAG, line) }
        runCatching { log(Log.INFO, DIAGNOSTIC_TAG, line) }
    }

    private fun isQueryIntentActivitiesMethod(method: Method): Boolean =
        method.name in setOf("queryIntentActivities", "queryIntentActivitiesAsUser", "queryIntentActivitiesInternal") &&
            method.parameterTypes.any { Intent::class.java.isAssignableFrom(it) } &&
            (List::class.java.isAssignableFrom(method.returnType) ||
                method.returnType.name == "android.content.pm.ParceledListSlice")

    private enum class Layer { SYSTEM, RESOLVER }

    private companion object {
        const val TAG = "ListCleaner"
        const val DIAGNOSTIC_TAG = "ListCleaner.Diagnostic"
        const val HOOK_ID = "ic-query-filter"
        const val FINAL_ORDER_HOOK_ID = "ic-final-order"
        const val ALPHA_ORDER_HOOK_ID = "ic-alpha-order"
        const val FRAMEWORK_PACKAGE = "android"
        const val INTENT_RESOLVER_PACKAGE = "com.android.intentresolver"
        const val SYSTEM_SCOPE_PACKAGE = "system"
        const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        const val COMPONENT_DISCOVERY_PROTOCOL = 2
        const val VISIBILITY_HOOK_ID = "ic-system-package-visibility"
        const val MANAGER_PACKAGE = "com.yagay.ListCleaner"
        const val NFC_PACKAGE = "com.android.nfc"
        val CHOOSER_HOST_PROCESSES = setOf(
            FRAMEWORK_PACKAGE, INTENT_RESOLVER_PACKAGE,
            "com.oplus.resolver", "com.coloros.resolver",
        )
        val DOCUMENTS_UI_PACKAGES = setOf(
            "com.android.documentsui", "com.google.android.documentsui",
        )
        val LAUNCHER_PACKAGES = setOf(
            "com.android.launcher", "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.miui.home", "com.sec.android.app.launcher",
        )
        fun looksLikeRoleController(packageName: String): Boolean {
            val value = packageName.lowercase()
            return "permissioncontroller" in value || "rolecontroller" in value || "role.controller" in value
        }
        val SYSTEM_VISIBILITY_CLASSES = listOf(
            "com.android.server.pm.AppsFilterImpl",
            "com.android.server.pm.AppsFilter"
        )
        val SYSTEM_QUERY_CLASSES = listOf(
            "com.android.server.pm.PackageManagerService\$IPackageManagerImpl",
            "com.android.server.pm.IPackageManagerImpl",
            "com.android.server.pm.PackageManagerService",
            "com.android.server.pm.ComputerEngine",
            "com.android.server.pm.ComputerLocked"
        )
    }
}
