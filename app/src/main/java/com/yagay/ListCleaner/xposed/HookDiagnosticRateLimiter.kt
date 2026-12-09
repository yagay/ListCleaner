package com.yagay.ListCleaner.xposed

/**
 * Bounds chatty per-query logs in hot system_server hooks without suppressing hook
 * installation, failures, or other diagnostic events. One limiter belongs to one module.
 */
internal class HookDiagnosticRateLimiter(
    private val maxEventsPerWindow: Int = 24,
    private val windowMillis: Long = 5_000L,
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var limitAll = false

    constructor(maxEventsPerWindow: Int, windowMillis: Long, limitAll: Boolean) :
        this(maxEventsPerWindow, windowMillis) { this.limitAll = limitAll }

    private var window: Long = Long.MIN_VALUE
    private var count: Int = 0

    @Synchronized
    fun allow(message: String): Boolean {
        if (!limitAll && HOT_PREFIXES.none(message::startsWith)) return true
        val bucket = elapsedMillis() / windowMillis
        if (window != bucket) {
            window = bucket
            count = 0
        }
        count++
        return count <= maxEventsPerWindow
    }

    private companion object {
        val HOT_PREFIXES = listOf(
            "QUERY ",
            "QUERY_SKIP ",
            "RESULT ",
            "SYSTEM_CALLER_BYPASS ",
            "MANAGER_HIT ",
            "MANAGER_FILTER ",
            "AUTHORITY_OBSERVED ",
            "AUTHORITY_SNAPSHOT ",
            "IME_BRIDGE ",
            "SHORTCUT_QUERY ",
            "SHORTCUT_QUERY_SKIP ",
            "SHORTCUT_POLICY ",
            "SHORTCUT_FILTER ",
            "DIRECT_FILTER ",
            "DISCOVERY_RESULT ",
            "RUNTIME_RETURN_CAPTURE_DELIVERED ",
            "RUNTIME_RETURN_CAPTURE_SKIPPED ",
            "PAYMENT_RETURN ",
            "HIT ",
            "FILTER ",
            "DELIVERY_HIT ",
            "SCAN_OK ",
            "SCAN_FINISHED ",
            "SCAN_SKIPPED ",
            "SCAN_DEFERRED ",
            "OBSERVER_DEFERRED ",
            "RUNTIME_RETURN_CAPTURE_CACHED ",
            "AUTOFILL_LEGACY_QUERY ",
        )
    }
}
