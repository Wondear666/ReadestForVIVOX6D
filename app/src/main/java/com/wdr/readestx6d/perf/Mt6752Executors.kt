package com.wdr.readestx6d.perf

import android.os.Process
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Thread pool configuration specifically tuned for MediaTek MT6752 (8x ARM Cortex-A53 @ 1.7GHz).
 *
 * Cortex-A53 is an in-order dual-issue core:
 * - Unbounded thread spawning causes severe L2 cache thrashing and thermal throttling on MT6752.
 * - Keeping pagination/layout on 2 high-priority worker threads keeps the UI thread free for
 *   60fps Mali-T760 MP2 canvas rendering (< 8ms frame time).
 * - Keeping heavy ZIP/EPUB/TXT I/O, hashing, and network sync on separate bounded low-priority
 *   background pools prevents page-turn jank during cloud sync or library import.
 */
object Mt6752Executors {

    private val layoutExecutor: ExecutorService = Executors.newFixedThreadPool(
        2,
        namedFactory("mt6752-layout", Process.THREAD_PRIORITY_MORE_FAVORABLE)
    )

    private val ioExecutor: ExecutorService = Executors.newFixedThreadPool(
        2,
        namedFactory("mt6752-io", Process.THREAD_PRIORITY_BACKGROUND)
    )

    private val syncExecutor: ExecutorService = Executors.newFixedThreadPool(
        2,
        namedFactory("mt6752-sync", Process.THREAD_PRIORITY_LOWEST)
    )

    val layoutDispatcher: CoroutineDispatcher = layoutExecutor.asCoroutineDispatcher()
    val ioDispatcher: CoroutineDispatcher = ioExecutor.asCoroutineDispatcher()
    val syncDispatcher: CoroutineDispatcher = syncExecutor.asCoroutineDispatcher()

    private fun namedFactory(prefix: String, androidPriority: Int): ThreadFactory {
        val counter = AtomicInteger(1)
        return ThreadFactory { runnable ->
            Thread({
                try {
                    Process.setThreadPriority(androidPriority)
                } catch (_: Throwable) {
                    // Ignore in JVM unit tests
                }
                runnable.run()
            }, "$prefix-${counter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
    }

    fun shutdown() {
        layoutExecutor.shutdownNow()
        ioExecutor.shutdownNow()
        syncExecutor.shutdownNow()
    }
}
