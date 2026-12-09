package com.yagay.ListCleaner.xposed

/** Keep status/fatal failures visible; only diagnostics use the fast gate and budget. */
internal class HookLogger(private val sink: (String) -> Unit) {
    private val hot = HookDiagnosticRateLimiter(maxEventsPerWindow = 24, windowMillis = 5_000L, limitAll = true)
    private val errors = HookDiagnosticRateLimiter(maxEventsPerWindow = 4, windowMillis = 60_000L, limitAll = true)

    fun debug(message: () -> String) {
        if (RuntimeDiagnosticState.enabled && hot.allow("")) runCatching { sink(message()) }
    }

    fun failure(message: () -> String) {
        if (errors.allow("")) runCatching { sink(message()) }
    }
}
