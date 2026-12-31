package com.yagay.ListCleaner.xposed

import android.content.SharedPreferences
import com.yagay.ListCleaner.domain.IntentKind
import com.yagay.ListCleaner.domain.entryGroup
import com.yagay.ListCleaner.domain.EntryGroup
import com.yagay.ListCleaner.domain.DirectShareTypeConfig

/**
 * Shared policy source for specialized Xposed adapters.
 *
 * A verified process-local runtime snapshot always wins. Until the runtime bridge has published one,
 * adapters read the same bounded RemotePreferences fallback. Keeping this decision in one place
 * prevents each hook module from drifting into subtly different fallback behavior.
 */
internal class EntryPolicyProvider(
    preferences: SharedPreferences,
    kinds: Set<IntentKind>,
    includePriorities: Boolean = true,
    record: (String) -> Unit,
    registerListener: (((String?) -> Unit) -> Unit)? = null,
) {
    private val ownedKinds = kinds.toSet()
    private val fallback = RemoteEntryPolicyFallback(
        preferences = preferences,
        selectRules = { config ->
            config.rules.asSequence()
                .filter { it.kind in ownedKinds && it.kind.entryGroup() !in config.disabledEntryGroups && it.kind !in config.disabledEntryKinds }
                .mapTo(linkedSetOf()) { it.id }.apply {
                    if (IntentKind.DIRECT_SHARE in ownedKinds && EntryGroup.SHARE !in config.disabledEntryGroups && IntentKind.DIRECT_SHARE !in config.disabledEntryKinds) addAll(config.directShareTypes.runtimeIds())
                }
        },
        selectPriorities = { config ->
            if (includePriorities) config.priorities.apps.filterKeys { it in ownedKinds && it.entryGroup() !in config.disabledEntryGroups && it !in config.disabledEntryKinds }
            else emptyMap()
        },
        record = record,
        registerListener = registerListener,
    )

    @Volatile
    private var started = false

    fun start() {
        if (started) return
        synchronized(this) {
            if (started) return
            fallback.start()
            started = true
        }
    }

    fun stop() {
        fallback.stop()
        started = false
    }

    fun snapshot(userId: Int = 0): RuntimeComponentPolicySnapshot {
        start()
        val runtime = RuntimeComponentPolicy.snapshot(userId)
        if (runtime.authoritative) return runtime
        // RemotePreferences carries the same per-user map as the system_server snapshot.
        // Missing profiles fail open instead of borrowing user 0's filtering rules.
        val local = fallback.snapshot(userId)
        return fallbackRuntimePolicy(
            managerAppId = local.managerAppId,
            displayMode = local.displayMode,
            modeOverrides = local.modeOverrides,
            entryRules = local.rules,
            entryPriorities = local.priorities,
            diagnostic = local.diagnostic,
        )
    }
}
