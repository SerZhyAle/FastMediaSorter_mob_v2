package com.sza.fastmediasorter.core.systeminfo

import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Default per-collector wall-clock budget (SYSTEM-INFO-REPORT 0.1 rule 2.1.3): matches the 3 s
 * camera and Wear Data Layer budgets so a normal benchmark or HAL query finishes while a hung
 * binder call cannot hold the report on its loading state.
 */
internal const val DEFAULT_COLLECTOR_TIMEOUT_MS = 3_000L

/** Honest degradation marker when a collector hits its timeout (SYSTEM-INFO-REPORT 0.1 section 4). */
internal const val SYSTEM_INFO_UNAVAILABLE = "unavailable"

/** Field label used when an extended contributor times out and has no per-field labels yet. */
internal const val SYSTEM_INFO_STATUS_LABEL = "Status"

private val collectorThreadCounter = AtomicInteger(1)

/**
 * Daemon cached pool shared by bounded collectors: one warm thread serves the normal sequential
 * path with zero contention against CPU benchmarks, while a hung native binder call leaves only
 * its own daemon thread parked and lets subsequent collectors proceed on a fresh worker.
 */
private val boundedCollectorExecutor: ExecutorService = Executors.newCachedThreadPool(
    ThreadFactory { runnable ->
        Thread(runnable, "sysinfo-collector-${collectorThreadCounter.getAndIncrement()}").apply {
            isDaemon = true
        }
    },
)

/**
 * Executes a blocking diagnostics collector with an explicit wall-clock deadline so an
 * uninterruptible platform/HAL call degrades to [onTimeout] rather than stalling the report.
 */
internal fun <T> runBoundedCollector(
    name: String,
    timeoutMs: Long,
    block: () -> T,
    onTimeout: () -> T,
    onError: (Exception) -> T,
): T {
    val future = try {
        boundedCollectorExecutor.submit(Callable { block() })
    } catch (e: RejectedExecutionException) {
        Timber.w(e, "System info: collector '%s' rejected", name)
        return onError(e)
    }
    return try {
        future.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (e: TimeoutException) {
        future.cancel(true)
        Timber.w(e, "System info: collector '%s' timed out after %d ms", name, timeoutMs)
        onTimeout()
    } catch (e: InterruptedException) {
        future.cancel(true)
        Thread.currentThread().interrupt()
        throw CancellationException("System info collector '$name' interrupted").apply { initCause(e) }
    } catch (e: ExecutionException) {
        handleExecutionFailure(name, e, onError)
    }
}

private fun <T> handleExecutionFailure(
    name: String,
    error: ExecutionException,
    onError: (Exception) -> T,
): T {
    val cause = error.cause
    return when (cause) {
        is Error -> throw cause
        is CancellationException -> throw cause
        is Exception -> {
            logCollectorFailure(name, cause)
            onError(cause)
        }
        else -> {
            Timber.w(error, "System info: collector '%s' failed", name)
            onError(error)
        }
    }
}

/**
 * Collects one base [SystemInfoSection] under [timeoutMs]; a timeout or unexpected failure keeps
 * the section visible with [SYSTEM_INFO_UNAVAILABLE] instead of hanging or silently vanishing.
 */
internal fun boundedSystemInfoSection(
    title: String,
    group: SystemInfoGroup,
    timeoutMs: Long,
    block: () -> SystemInfoSection,
): SystemInfoSection = runBoundedCollector(
    name = group.key,
    timeoutMs = timeoutMs,
    block = block,
    onTimeout = {
        SystemInfoSection(
            title = title,
            fields = listOf(title to SYSTEM_INFO_UNAVAILABLE),
            group = group,
        )
    },
    onError = {
        SystemInfoSection(
            title = title,
            fields = listOf(title to SYSTEM_INFO_UNAVAILABLE),
            group = group,
        )
    },
)

/** Convenience wrapper for inline field builders that share a single section title and group. */
internal fun boundedSystemInfoFields(
    title: String,
    group: SystemInfoGroup,
    timeoutMs: Long,
    block: () -> List<Pair<String, String>>,
): SystemInfoSection = boundedSystemInfoSection(title, group, timeoutMs) {
    SystemInfoSection(title, block(), group)
}

private fun logCollectorFailure(name: String, error: Exception) {
    if (SystemInfoAccessClassifier.isExpectedAccessDenial(error)) {
        Timber.i("System info: collector '%s' unavailable on this device (%s)", name, error.javaClass.simpleName)
    } else {
        Timber.w(error, "System info: collector '%s' failed", name)
    }
}
