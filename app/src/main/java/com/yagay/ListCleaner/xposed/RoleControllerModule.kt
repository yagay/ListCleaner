package com.yagay.ListCleaner.xposed

import android.os.Process
import android.util.Log
import com.yagay.ListCleaner.data.RuleRepository
import com.yagay.ListCleaner.domain.ENTRY_SURFACE_DEFINITIONS
import com.yagay.ListCleaner.domain.EntryAuthority
import com.yagay.ListCleaner.domain.IntentKind
import com.yagay.ListCleaner.domain.runtimeDefinition
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/** Filters package-level Android RoleController candidate lists for supported List Cleaner kinds. */
internal class RoleControllerModule(host: XposedHandlerHost) : XposedHandler(host) {
    @Volatile private var processName = ""
    @Volatile private var cachedApkPaths: List<String> = emptyList()
    @Volatile private var cachedRoleNameField: java.lang.reflect.Field? = null
    private val installedMethods = ConcurrentHashMap.newKeySet<String>()

    private val preferences by lazy(LazyThreadSafetyMode.PUBLICATION) {
        getRemotePreferences(RuleRepository.REMOTE_PREFS)
    }
    private val policyProvider by lazy(LazyThreadSafetyMode.PUBLICATION) {
        EntryPolicyProvider(
            preferences = preferences,
            kinds = ROLE_KINDS,
            includePriorities = true,
            record = ::record,
            registerListener = host::registerPreferenceListener,
        )
    }
    private val authorityWriter by lazy(LazyThreadSafetyMode.PUBLICATION) {
        AuthoritySnapshotWriter(preferences, ::record)
    }
    private val runtimeCapture by lazy(LazyThreadSafetyMode.PUBLICATION) {
        RuntimeInterfaceCaptureWriter(::record)
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
    }

    override fun onHotReloading() {
        policyProvider.stop()
        runtimeCapture.shutdown()
    }

    override fun replaceHookHandle(handle: XposedInterface.HookHandle): Boolean {
        val method = handle.executable as? Method ?: return false
        if (handle.id != HOOK_ID) return false
        handle.replaceHook(qualifyingPackagesHooker())
        installedMethods.add(method.toGenericString())
        return true
    }

    override fun onHotReloaded(classLoaders: Set<ClassLoader>) {
        processName = host.processName
        val pkg = processName.substringBefore(':')
        if (!looksLikeRoleController(pkg)) return
        val apkPaths = cachedApkPaths.ifEmpty(::resolveCurrentAppApkPaths)
        classLoaders.forEach { installHooks(it, pkg, apkPaths) }
        if (installedMethods.isNotEmpty()) policyProvider.start()
    }

    private val missingLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun onPackageReady(param: PackageReadyParam) {
        if (!looksLikeRoleController(param.packageName)) return
        val apkPaths = collectApkPaths(
            sourceDir = param.applicationInfo?.sourceDir,
            splitSourceDirs = param.applicationInfo?.splitSourceDirs,
        )
        if (apkPaths.isNotEmpty()) cachedApkPaths = apkPaths
        installHooks(param.classLoader, param.packageName, apkPaths)
    }

    private fun installHooks(
        classLoader: ClassLoader,
        packageName: String,
        apkPaths: List<String>,
    ) {
        var installed = 0
        // 1. Direct lookup for unobfuscated AOSP/ROM builds.
        ROLE_MODEL_CLASSES.forEach { className ->
            val clazz = runCatching { Class.forName(className, false, classLoader) }.getOrNull()
                ?: return@forEach
            clazz.declaredMethods.asSequence()
                .filter(::isQualifyingPackagesMethod)
                .distinctBy(Method::toGenericString)
                .forEach { method ->
                    if (installMethodHook(packageName, className, method, "direct")) {
                        installed++
                    }
                }
        }
        // 2. R8-safe fallback: discover the obfuscated Role class via unobfuscated
        // RoleBehavior anchors (instantiated by name from roles.xml) and confirm which
        // (UserHandle, Context) -> List method invokes RoleBehavior.getQualifyingPackagesAsUser.
        if (installed == 0 && installedMethods.isEmpty()) {
            resolveObfuscatedQualifyingMethod(classLoader, apkPaths)?.let { (clazz, method) ->
                if (installMethodHook(packageName, clazz.name, method, "r8-anchor")) {
                    installed++
                }
            }
        }
        if (installed > 0) {
            policyProvider.start()
            record("HOOKS_READY package=$packageName new=$installed total=${installedMethods.size}")
        } else if (installedMethods.isEmpty() && missingLogged.compareAndSet(false, true)) {
            record(
                "ROLE_MODEL_UNAVAILABLE package=$packageName " +
                    "tried=${ROLE_MODEL_CLASSES.joinToString(",")} " +
                    "anchors=${ROLE_BEHAVIOR_ANCHORS.joinToString(",")}"
            )
        }
    }

    private fun installMethodHook(
        packageName: String,
        className: String,
        method: Method,
        source: String,
    ): Boolean {
        val key = method.toGenericString()
        if (!installedMethods.add(key)) return false
        return runCatching {
            method.isAccessible = true
            hook(method).setId(HOOK_ID).intercept(qualifyingPackagesHooker())
            record("HOOK_INSTALLED package=$packageName class=$className method=$key source=$source")
            true
        }.onFailure {
            installedMethods.remove(key)
            record(
                "HOOK_FAILED package=$packageName class=$className method=$key source=$source " +
                    "error=${it.javaClass.name} message=${it.message?.take(160) ?: "none"}"
            )
        }.getOrDefault(false)
    }

    private fun resolveObfuscatedQualifyingMethod(
        classLoader: ClassLoader,
        apkPaths: List<String>,
    ): Pair<Class<*>, Method>? {
        val userHandleClass = android.os.UserHandle::class.java
        val contextClass = android.content.Context::class.java
        for (anchorName in ROLE_BEHAVIOR_ANCHORS) {
            val anchorClass = runCatching { Class.forName(anchorName, false, classLoader) }.getOrNull()
                ?: continue
            val behaviorMethod = anchorClass.declaredMethods.firstOrNull { method ->
                method.name == "getQualifyingPackagesAsUser" &&
                    method.parameterCount == 3 &&
                    method.parameterTypes[1] == userHandleClass &&
                    method.parameterTypes[2] == contextClass &&
                    List::class.java.isAssignableFrom(method.returnType)
            } ?: continue
            val roleClass = behaviorMethod.parameterTypes[0]
            val behaviorInterface = findBehaviorInterface(anchorClass, roleClass, userHandleClass, contextClass)
            val candidates = roleClass.declaredMethods.filter { method ->
                !java.lang.reflect.Modifier.isStatic(method.modifiers) &&
                    method.parameterCount == 2 &&
                    method.parameterTypes[0] == userHandleClass &&
                    method.parameterTypes[1] == contextClass &&
                    List::class.java.isAssignableFrom(method.returnType)
            }
            if (candidates.isEmpty()) continue
            val chosen = when {
                candidates.size == 1 -> candidates.first()
                else -> {
                    val effectivePaths = apkPaths.ifEmpty(::resolveCurrentAppApkPaths)
                    val targetName = RoleDexResolver.findQualifyingPackagesMethodName(
                        apkPaths = effectivePaths,
                        roleClassName = roleClass.name,
                        candidateMethodNames = candidates.mapTo(linkedSetOf()) { it.name },
                        behaviorInterfaceName = behaviorInterface?.name,
                    )
                    candidates.firstOrNull { it.name == targetName }
                }
            }
            if (chosen != null) return roleClass to chosen
        }
        return null
    }

    private fun findBehaviorInterface(
        anchorClass: Class<*>,
        roleClass: Class<*>,
        userHandleClass: Class<*>,
        contextClass: Class<*>,
    ): Class<*>? {
        var current: Class<*>? = anchorClass
        while (current != null && current != Any::class.java) {
            current.interfaces.firstOrNull { iface ->
                iface.declaredMethods.any { method ->
                    method.name == "getQualifyingPackagesAsUser" &&
                        method.parameterCount == 3 &&
                        method.parameterTypes[0] == roleClass &&
                        method.parameterTypes[1] == userHandleClass &&
                        method.parameterTypes[2] == contextClass &&
                        List::class.java.isAssignableFrom(method.returnType)
                }
            }?.let { return it }
            current = current.superclass
        }
        return null
    }

    private fun collectApkPaths(sourceDir: String?, splitSourceDirs: Array<String>?): List<String> =
        buildList {
            if (!sourceDir.isNullOrBlank()) add(sourceDir)
            splitSourceDirs?.forEach { if (it.isNotBlank()) add(it) }
        }.distinct()

    private fun resolveCurrentAppApkPaths(): List<String> = runCatching {
        val threadClass = Class.forName("android.app.ActivityThread")
        val app = threadClass.getDeclaredMethod("currentApplication")
            .apply { isAccessible = true }.invoke(null) as? android.content.Context
        val info = app?.applicationInfo ?: return@runCatching emptyList()
        collectApkPaths(info.sourceDir, info.splitSourceDirs)
    }.getOrDefault(emptyList())

    private fun isQualifyingPackagesMethod(method: Method): Boolean =
        method.name == "getQualifyingPackagesAsUser" &&
            List::class.java.isAssignableFrom(method.returnType)

    private fun qualifyingPackagesHooker() = XposedInterface.Hooker { chain ->
        val original = chain.proceed()
        val values = original as? List<*> ?: return@Hooker original
        val role = chain.thisObject ?: return@Hooker original
        val roleName = roleName(role) ?: return@Hooker original
        val kind = ROLE_KIND_BY_NAME[roleName] ?: return@Hooker original

        val userId = ReflectionAccess.userId(chain.args.firstOrNull { it is android.os.UserHandle }) ?: return@Hooker original
        val requestToken = java.util.UUID.randomUUID().toString()
        // Capture the actual RoleController eligibility source, separately from the
        // filtered candidates. Never reconstruct this list from PM guesses.
        runtimeCapture.publish(
            kind = kind, source = "ROLE_CONTROLLER_ORIGINAL", userId = userId,
            packages = values.filterIsInstance<String>(),
            callerPackage = processName, callerUid = Process.myUid(),
            requestAction = roleName, requestToken = requestToken,
        )
        // An older LSPosed remote preference implementation may reject writes;
        // that must not abort the authoritative qualifying-package Hook itself.
        runCatching {
            authorityWriter.replacePackages(
                kind = kind,
                packages = values.filterIsInstance<String>(),
                publishLive = true,
                userId = userId,
            )
        }.onFailure { record("ROLE_CACHE_UNAVAILABLE kind=$kind error=${it.javaClass.simpleName}") }

        val policy = policyProvider.snapshot(userId)
        val selectedPackages = policy.selectedPackages(kind)
        val kept = if (selectedPackages.isEmpty()) values else values.filter { value ->
            value !is String || policy.modeFor(kind).includes(
                value in selectedPackages, selectedPackages.isNotEmpty()
            )
        }
        val filtered = com.yagay.ListCleaner.domain.prioritizeApps(
            kept, policy.priorities(kind), { it as? String ?: "" }, { userId },
        )
        // Separate from the original, unfiltered catalog inventory above: this records
        // precisely what this hooked RoleController method returned to its caller.
        runtimeCapture.publish(
            kind = kind, source = "ROLE_CONTROLLER_RETURN", userId = userId,
            packages = filtered.filterIsInstance<String>(),
            callerPackage = processName,
            callerUid = Process.myUid(),
            requestAction = roleName, requestToken = requestToken,
        )
        if (filtered == values) {
            recordDiagnostic("HIT role=$roleName kind=$kind count=${values.size} selectedPackages=${selectedPackages.size}")
            original
        } else {
            recordDiagnostic("FILTER role=$roleName kind=$kind before=${values.size} after=${filtered.size}")
            ArrayList(filtered)
        }
    }

    private fun roleName(role: Any): String? {
        cachedRoleNameField?.let { field ->
            if (field.declaringClass.isInstance(role)) {
                (runCatching { field.get(role) as? String }.getOrNull())?.let { return it }
            }
        }
        (ReflectionAccess.invokeNoArg(role, "getName") as? String)?.let { return it }
        (ReflectionAccess.readField(role, "mName", "name") as? String)?.let { return it }
        val extracted = RoleDexResolver.extractRoleNameFromToString(runCatching { role.toString() }.getOrNull())
            ?: return null
        if (cachedRoleNameField == null) {
            cacheRoleNameField(role, extracted)
        }
        return extracted
    }

    private fun cacheRoleNameField(role: Any, expectedName: String) {
        if (expectedName.isBlank()) return
        val matched = role.javaClass.declaredFields.filter { field ->
            !java.lang.reflect.Modifier.isStatic(field.modifiers) &&
                field.type == String::class.java
        }.filter { field ->
            runCatching {
                field.isAccessible = true
                field.get(role) == expectedName
            }.getOrDefault(false)
        }
        // Cache only when unambiguous to avoid picking a secondary field that happens to match.
        if (matched.size == 1) {
            cachedRoleNameField = matched.first()
        }
    }

    private fun looksLikeRoleController(packageName: String): Boolean {
        val value = packageName.lowercase()
        return "permissioncontroller" in value || "rolecontroller" in value || "role.controller" in value
    }

    private val diagnosticLimiter = HookDiagnosticRateLimiter()

    private fun recordDiagnostic(message: String) {
        if (!RuntimeDiagnosticState.enabled) return
        if (!diagnosticLimiter.allow(message)) return
        record(message)
    }

    private fun record(message: String) {
        val line = "pid=${Process.myPid()} process=$processName $message"
        runCatching { Log.i(TAG, line) }
        runCatching { log(Log.INFO, TAG, line) }
    }

    private companion object {
        const val TAG = "ListCleaner.RoleController"
        const val HOOK_ID = "lc-role-controller"

        val ROLE_KINDS = ENTRY_SURFACE_DEFINITIONS.values.asSequence()
            .filter { it.authority == EntryAuthority.ROLE_CONTROLLER }
            .mapTo(linkedSetOf()) { it.kind }
        val ROLE_KIND_BY_NAME = ROLE_KINDS.mapNotNull { kind ->
            kind.runtimeDefinition()?.roleName?.let { it to kind }
        }.toMap()
        val ROLE_MODEL_CLASSES = listOf(
            "com.android.role.controller.model.Role",
            "com.android.permissioncontroller.role.model.Role",
        )
        val ROLE_BEHAVIOR_ANCHORS = listOf(
            "com.android.role.controller.behavior.BrowserRoleBehavior",
            "com.android.role.controller.behavior.HomeRoleBehavior",
            "com.android.role.controller.behavior.AssistantRoleBehavior",
            "com.android.role.controller.behavior.DialerRoleBehavior",
            "com.android.role.controller.behavior.SmsRoleBehavior",
        )
    }
}

