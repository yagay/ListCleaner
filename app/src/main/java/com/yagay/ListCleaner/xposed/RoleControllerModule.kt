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
        classLoaders.forEach { installHooks(it, pkg) }
        if (installedMethods.isNotEmpty()) policyProvider.start()
    }

    private val missingLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun onPackageReady(param: PackageReadyParam) {
        if (!looksLikeRoleController(param.packageName)) return
        installHooks(param.classLoader, param.packageName)
    }

    private fun installHooks(classLoader: ClassLoader, packageName: String) {
        var installed = 0
        ROLE_MODEL_CLASSES.forEach { className ->
            val clazz = runCatching { Class.forName(className, false, classLoader) }.getOrNull()
                ?: return@forEach
            clazz.declaredMethods.asSequence()
                .filter(::isQualifyingPackagesMethod)
                .distinctBy(Method::toGenericString)
                .forEach { method ->
                    val key = method.toGenericString()
                    if (!installedMethods.add(key)) return@forEach
                    runCatching {
                        method.isAccessible = true
                        hook(method).setId(HOOK_ID).intercept(qualifyingPackagesHooker())
                        installed++
                        record("HOOK_INSTALLED package=$packageName class=$className method=$key")
                    }.onFailure {
                        installedMethods.remove(key)
                        record(
                            "HOOK_FAILED package=$packageName class=$className method=$key " +
                                "error=${it.javaClass.name} message=${it.message?.take(160) ?: "none"}"
                        )
                    }
                }
        }
        if (installed > 0) {
            policyProvider.start()
            record("HOOKS_READY package=$packageName new=$installed total=${installedMethods.size}")
        } else if (installedMethods.isEmpty() && missingLogged.compareAndSet(false, true)) {
            record("ROLE_MODEL_UNAVAILABLE package=$packageName tried=${ROLE_MODEL_CLASSES.joinToString(",")}")
        }
    }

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

    private fun roleName(role: Any): String? =
        (ReflectionAccess.invokeNoArg(role, "getName") as? String)
            ?: (ReflectionAccess.readField(role, "mName", "name") as? String)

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
    }
}

