package com.yagay.ListCleaner.xposed

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.RejectedExecutionException

/** No timers or services. Bounded, idle-expiring workers in the already hooked process. */
internal object HookTaskScheduler {
    private fun worker(name: String, capacity: Int) = ThreadPoolExecutor(
        0, 1, 30L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(capacity),
        { task -> Thread(task, name).apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val captures = worker("ListCleaner-Capture", 64)
    private val scans = worker("ListCleaner-Scan", 16)

    private fun submit(pool: ThreadPoolExecutor, task: () -> Unit): Boolean = try {
        pool.execute { runCatching(task) }
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    private val latest = linkedMapOf<String, () -> Unit>()
    private val latestLock = Any()

    /** At most one queued runnable per snapshot key. Incremental records use capture(), not this API. */
    fun captureLatest(key: String, task: () -> Unit): Boolean = synchronized(latestLock) {
        if (key in latest) {
            latest[key] = task
            return@synchronized true
        }
        if (latest.size >= 64) return@synchronized false
        latest[key] = task
        val queued = capture {
            val next = synchronized(latestLock) { latest.remove(key) }
            next?.invoke()
        }
        if (!queued) latest.remove(key)
        queued
    }

    fun capture(task: () -> Unit): Boolean = submit(captures, task)
    fun scan(task: () -> Unit): Boolean = submit(scans, task)
}
