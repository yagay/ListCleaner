package com.yagay.ListCleaner.xposed

import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single low-priority daemon worker shared across all handlers in a hooked process.
 * Avoids spawning 4-5 mostly-idle background threads inside system_server and target apps.
 */
internal object SharedBackgroundExecutor {
    private val shutDown = AtomicBoolean(false)
    @Volatile private var executor: ExecutorService? = null

    private fun ensureExecutor(): ExecutorService? {
        if (shutDown.get()) return null
        executor?.let { if (!it.isShutdown) return it }
        synchronized(this) {
            if (shutDown.get()) return null
            executor?.let { if (!it.isShutdown) return it }
            val created = Executors.newSingleThreadExecutor { task ->
                Thread(task, "ListCleaner-BgWorker").apply {
                    isDaemon = true
                    priority = (Thread.NORM_PRIORITY - 1).coerceAtLeast(Thread.MIN_PRIORITY)
                }
            }
            executor = created
            return created
        }
    }

    /**
     * Submits [task] to the shared worker. Returns `false` if this module generation
     * is tearing down for hot reload.
     */
    fun execute(task: () -> Unit): Boolean {
        val target = ensureExecutor() ?: return false
        return runCatching {
            target.execute {
                if (!shutDown.get()) {
                    runCatching(task)
                }
            }
            true
        }.getOrDefault(false)
    }

    /** Called once from [ListCleanerModule.onHotReloading] when retiring this generation. */
    fun shutdown() {
        if (!shutDown.compareAndSet(false, true)) return
        synchronized(this) {
            executor?.shutdownNow()
            executor = null
        }
    }
}
