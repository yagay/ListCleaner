package com.yagay.ListCleaner.xposed

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ShortcutInfo
import android.os.Process
import android.util.Log
import android.view.View
import com.yagay.ListCleaner.data.RuleRepository
import com.yagay.ListCleaner.domain.ComponentRule
import com.yagay.ListCleaner.domain.DirectShareType
import com.yagay.ListCleaner.domain.DirectShareTypeRules
import com.yagay.ListCleaner.domain.IntentKind
import com.yagay.ListCleaner.domain.ObservedEntryRecord
import com.yagay.ListCleaner.domain.SyntheticEntryKeys
import com.yagay.ListCleaner.domain.directShareFilteredIndices
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/** Keeps Direct Share consistent with the ordinary Share resolver in the Chooser process. */
internal class DirectShareConsistencyModule(host: XposedHandlerHost) : XposedHandler(host) {
    private data class ParsedTarget(
        val packageName: String?,
        val rule: ComponentRule?,
        val observed: ObservedEntryRecord?,
    )

    private data class HiddenRowState(
        val visibility: Int,
        val layoutHeight: Int?,
    )

    @Volatile private var processName = ""
    @Volatile private var collapseEmptyDirectShare = false
    private val installedMethods = ConcurrentHashMap.newKeySet<String>()
    private val hiddenRows: MutableMap<View, HiddenRowState> =
        Collections.synchronizedMap(WeakHashMap())
    private val preferences by lazy(LazyThreadSafetyMode.PUBLICATION) {
        getRemotePreferences(RuleRepository.REMOTE_PREFS)
    }
    private val observedPersistence by lazy(LazyThreadSafetyMode.PUBLICATION) {
        RemoteObservedEntryPersistence(preferences, ::record)
    }
    private val policyProvider by lazy(LazyThreadSafetyMode.PUBLICATION) {
        EntryPolicyProvider(
            preferences = preferences,
            kinds = setOf(IntentKind.DIRECT_SHARE),
            includePriorities = true,
            record = ::record,
            registerListener = host::registerPreferenceListener,
        )
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
    }

    override fun onHotReloading() {
        policyProvider.stop()
        observedPersistence.shutdown()
    }

    override fun replaceHookHandle(handle: XposedInterface.HookHandle): Boolean {
        val method = handle.executable as? Method ?: return false
        return when (handle.id) {
            HOOK_ID -> {
                handle.replaceHook(directShareHooker())
                installedMethods.add(method.toGenericString())
                true
            }
            GRID_HOOK_ID -> {
                handle.replaceHook(gridRowHooker())
                installedMethods.add("grid#${method.toGenericString()}")
                true
            }
            else -> false
        }
    }

    override fun onHotReloaded(classLoaders: Set<ClassLoader>) {
        processName = host.processName
        policyProvider.start()
        classLoaders.forEach { loader ->
            installChooserHooks(loader)
            installChooserGridHooks(loader)
        }
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName !in CHOOSER_HOST_PACKAGES) return
        policyProvider.start()
        installChooserHooks(param.classLoader)
        installChooserGridHooks(param.classLoader)
    }

    private fun installChooserHooks(classLoader: ClassLoader) {
        var installed = 0
        var resolvedClasses = 0
        val missingClasses = mutableListOf<String>()
        CHOOSER_CLASSES.forEach { className ->
            val clazz = runCatching { Class.forName(className, false, classLoader) }.getOrElse {
                missingClasses += className
                return@forEach
            }
            resolvedClasses++
            ReflectionAccess.hierarchyMethods(clazz)
                .filter(::isDirectShareDeliveryMethod)
                .distinctBy(Method::toGenericString)
                .forEach { method ->
                    val key = method.toGenericString()
                    if (!installedMethods.add(key)) return@forEach
                    runCatching {
                        method.isAccessible = true
                        hook(method).setId(HOOK_ID).intercept(directShareHooker())
                        installed++
                        record("HOOK_INSTALLED method=$key")
                    }.onFailure {
                        installedMethods.remove(key)
                        record("HOOK_FAILED method=$key error=${it.javaClass.name}")
                    }
                }
        }
        if (resolvedClasses == 0) {
            missingClasses.forEach { record("CHOOSER_CLASS_UNAVAILABLE class=$it") }
        }
        record("HOOKS_READY new=$installed total=${installedMethods.size}")
    }

    private fun installChooserGridHooks(classLoader: ClassLoader) {
        var installed = 0
        var resolvedClasses = 0
        val missingClasses = mutableListOf<String>()
        GRID_ADAPTER_CLASSES.forEach { className ->
            val clazz = runCatching { Class.forName(className, false, classLoader) }.getOrElse {
                missingClasses += className
                return@forEach
            }
            resolvedClasses++
            ReflectionAccess.hierarchyMethods(clazz)
                .filter { method ->
                    method.name == "bindItemGroupViewHolder" &&
                        method.returnType == Void.TYPE &&
                        method.parameterCount == 2
                }
                .distinctBy(Method::toGenericString)
                .forEach { method ->
                    val key = "grid#${method.toGenericString()}"
                    if (!installedMethods.add(key)) return@forEach
                    runCatching {
                        method.isAccessible = true
                        hook(method).setId(GRID_HOOK_ID).intercept(gridRowHooker())
                        installed++
                        record("GRID_HOOK_INSTALLED method=${method.toGenericString()}")
                    }.onFailure {
                        installedMethods.remove(key)
                        record("GRID_HOOK_FAILED method=${method.toGenericString()} error=${it.javaClass.name}")
                    }
                }
        }
        if (resolvedClasses == 0) {
            missingClasses.forEach { record("GRID_CLASS_UNAVAILABLE class=$it") }
        }
        record("GRID_HOOKS_READY new=$installed total=${installedMethods.size}")
    }

    private fun isDirectShareDeliveryMethod(method: Method): Boolean =
        method.name == "sendShareShortcutInfoList" &&
            method.parameterTypes.isNotEmpty() &&
            List::class.java.isAssignableFrom(method.parameterTypes[0])

    private fun directShareHooker() = XposedInterface.Hooker { chain ->
        collapseEmptyDirectShare = false
        val targets = chain.args.getOrNull(0) as? List<*>
            ?: return@Hooker chain.proceed()
        if (targets.isEmpty()) {
            val selected = policyProvider.snapshot(com.yagay.ListCleaner.domain.AndroidUid.userId(Process.myUid())).selected(IntentKind.DIRECT_SHARE)
            collapseEmptyDirectShare = selected.isNotEmpty()
            recordDiagnostic("DELIVERY_HIT count=0 collapse=$collapseEmptyDirectShare")
            return@Hooker chain.proceed()
        }

        val parsed = targets.map(::parseDirectShareTarget)
        // The resolver activity may carry the original ACTION_SEND in
        // EXTRA_INTENT. Unknown MIME types do not activate scoped rules.
        val family = chooserMimeFamily(chain.thisObject)
        val observed = parsed.mapNotNull(ParsedTarget::observed).map { record ->
            if (family != null) record.copy(directShareFamilies = setOf(family.name))
            else record
        }
        val persisted = observedPersistence.merge(observed)
        recordDiagnostic(
            "DELIVERY_HIT count=${targets.size} parsed=${parsed.count { it.rule != null }} " +
                "observed=${observed.size} persisted=$persisted"
        )

        val receiver = chain.thisObject ?: return@Hooker chain.proceed()
        val visibleSharePackages = visibleSharePackages(receiver, chain.args)
            ?: return@Hooker chain.proceed()

        val policy = policyProvider.snapshot(com.yagay.ListCleaner.domain.AndroidUid.userId(Process.myUid()))
        val selected = policy.selected(IntentKind.DIRECT_SHARE)
        val priorities = policy.priorities(IntentKind.DIRECT_SHARE)
        val effectiveSelection = DirectShareTypeRules.selectedFor(
            selected, parsed.map { it.rule?.id }, family)
        val keptIndices = directShareFilteredIndices(
            targetPackages = parsed.map { it.packageName },
            ruleIds = parsed.map { it.rule?.id },
            visibleSharePackages = visibleSharePackages,
            selectedRuleIds = effectiveSelection,
            displayMode = policy.modeFor(IntentKind.DIRECT_SHARE),
            priorities = priorities,
        )
        collapseEmptyDirectShare = targets.isNotEmpty() && keptIndices.isEmpty()

        if (keptIndices.size == targets.size && keptIndices.indices.all { keptIndices[it] == it }) {
            return@Hooker chain.proceed()
        }

        val replacement = chain.args.toTypedArray()
        replacement[0] = keptIndices.map { targets[it] }
        pairedPredictionListIndex(chain.args, targets.size)?.let { index ->
            val paired = chain.args[index] as List<*>
            replacement[index] = keptIndices.map { paired[it] }
        }

        recordDiagnostic(
            "FILTER before=${targets.size} after=${keptIndices.size} collapse=$collapseEmptyDirectShare " +
                "visibleApps=${visibleSharePackages.size} selected=${selected.size} priorities=${priorities.size}"
        )
        chain.proceed(replacement)
    }

    private fun gridRowHooker() = XposedInterface.Hooker { chain ->
        val result = chain.proceed()
        val holder = chain.args.getOrNull(1) ?: return@Hooker result
        if (!holder.javaClass.name.contains("DirectShareViewHolder")) return@Hooker result
        val itemView = viewHolderItemView(holder) ?: return@Hooker result
        val changed = if (collapseEmptyDirectShare) hideRow(itemView) else restoreRow(itemView)
        if (changed) record("EMPTY_ROW collapse=$collapseEmptyDirectShare holder=${holder.javaClass.name}")
        result
    }

    private fun viewHolderItemView(holder: Any): View? =
        ReflectionAccess.hierarchyFields(holder.javaClass)
            .firstOrNull { field ->
                field.name == "itemView" && View::class.java.isAssignableFrom(field.type)
            }
            ?.let { field -> runCatching { field.isAccessible = true; field.get(holder) as? View }.getOrNull() }

    private fun hideRow(view: View): Boolean {
        synchronized(hiddenRows) {
            if (hiddenRows.containsKey(view)) return false
            hiddenRows[view] = HiddenRowState(view.visibility, view.layoutParams?.height)
        }
        view.visibility = View.GONE
        view.layoutParams?.let { params -> params.height = 0; view.layoutParams = params }
        view.requestLayout()
        return true
    }

    private fun restoreRow(view: View): Boolean {
        val state = synchronized(hiddenRows) { hiddenRows.remove(view) } ?: return false
        view.layoutParams?.let { params -> state.layoutHeight?.let { params.height = it }; view.layoutParams = params }
        view.visibility = state.visibility
        view.requestLayout()
        return true
    }

    private fun chooserMimeFamily(receiver: Any?): DirectShareType? {
        val chooser = ReflectionAccess.invokeNoArg(receiver, "getIntent") as? Intent
            ?: return null
        @Suppress("DEPRECATION")
        val actual = (chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: chooser)
        return DirectShareType.fromMime(actual.type)
    }

    private fun parseDirectShareTarget(value: Any?): ParsedTarget {
        if (value == null) return ParsedTarget(null, null, null)
        val shortcut = ReflectionAccess.invokeNoArg(value, "getShortcutInfo") as? ShortcutInfo
        val target = ReflectionAccess.invokeNoArg(value, "getTargetComponent") as? ComponentName
        val packageName = target?.packageName ?: shortcut?.`package`
        val shortcutId = shortcut?.id?.takeIf { it.isNotBlank() }
        val shortcutPackage = shortcut?.`package`?.takeIf { it.isNotBlank() }
        val rule = if (shortcutId != null && shortcutPackage != null) {
            ComponentRule(
                IntentKind.DIRECT_SHARE,
                shortcutPackage,
                SyntheticEntryKeys.directShareClass(target?.className ?: shortcut?.activity?.className, shortcutId),
            ).takeIf(ComponentRule::isValid)
        } else null
        val observed = if (rule != null) {
            ObservedEntryRecord(
                kind = IntentKind.DIRECT_SHARE.name,
                packageName = rule.packageName,
                syntheticClass = rule.className,
                label = shortcut?.shortLabel?.toString().orEmpty(),
                activityClass = target?.className ?: shortcut?.activity?.className,
                observedAt = System.currentTimeMillis(),
                userId = ReflectionAccess.userId(shortcut?.userHandle) ?: return ParsedTarget(packageName, rule, null),
            ).validatedOrNull()
        } else null
        return ParsedTarget(packageName, rule, observed)
    }

    private fun visibleSharePackages(receiver: Any, args: List<Any?>): Set<String>? {
        val second = args.getOrNull(1)
        if (second is List<*>) return second.mapNotNull(::displayTargetPackage).toSet()

        val adapter = second?.takeIf { it.javaClass.name.contains("ChooserListAdapter") }
            ?: args.drop(1).firstOrNull { it?.javaClass?.name?.contains("ChooserListAdapter") == true }
            ?: return null

        val method = ReflectionAccess.hierarchyMethods(receiver.javaClass)
            .firstOrNull { candidate ->
                candidate.name == "getDisplayResolveInfos" &&
                    candidate.parameterTypes.size == 1 &&
                    candidate.parameterTypes[0].isAssignableFrom(adapter.javaClass)
            }?.apply { isAccessible = true }
            ?: return null

        val values = runCatching { method.invoke(receiver, adapter) as? List<*> }
            .getOrNull() ?: return null
        return values.mapNotNull(::displayTargetPackage).toSet()
    }

    private fun displayTargetPackage(value: Any?): String? {
        when (value) {
            is ResolveInfo -> return value.activityInfo?.packageName
            is ComponentName -> return value.packageName
            null -> return null
        }
        (ReflectionAccess.invokeNoArg(value, "getResolveInfo") as? ResolveInfo)
            ?.activityInfo?.packageName?.let { return it }
        return (ReflectionAccess.invokeNoArg(value, "getResolvedComponentName") as? ComponentName)?.packageName
    }

    private fun pairedPredictionListIndex(args: List<Any?>, expectedSize: Int): Int? =
        args.indices.drop(1).firstOrNull { index ->
            val list = args[index] as? List<*> ?: return@firstOrNull false
            if (list.size != expectedSize || list.isEmpty()) return@firstOrNull false
            list.firstOrNull { it != null }?.javaClass?.name == APP_TARGET_CLASS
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
        const val TAG = "ListCleaner.DirectShare"
        const val HOOK_ID = "lc-direct-share-consistency"
        const val GRID_HOOK_ID = "lc-direct-share-empty-row"
        const val FRAMEWORK_PACKAGE = "android"
        const val INTENT_RESOLVER_PACKAGE = "com.android.intentresolver"
        const val APP_TARGET_CLASS = "android.app.prediction.AppTarget"
        val CHOOSER_HOST_PACKAGES = setOf(
            FRAMEWORK_PACKAGE, INTENT_RESOLVER_PACKAGE,
            "com.oplus.resolver", "com.coloros.resolver",
        )

        val CHOOSER_CLASSES = listOf(
            "com.android.intentresolver.ChooserActivity",
            "com.android.internal.app.ChooserActivity"
        )
        val GRID_ADAPTER_CLASSES = listOf(
            "com.android.intentresolver.grid.ChooserGridAdapter",
            "com.android.internal.app.ChooserActivity\$ChooserGridAdapter",
        )
    }
}

