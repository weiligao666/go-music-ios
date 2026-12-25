package com.gomusicdl.shared.engine

import com.gomusicdl.shared.model.MusicSource
import com.gomusicdl.shared.platform.PlatformLock
import com.gomusicdl.shared.platform.PlatformTime
import com.gomusicdl.shared.platform.withLock

enum class CircuitState {
    CLOSED,
    OPEN,
    HALF_OPEN,
}

data class SourceHealthSnapshot(
    val source: MusicSource,
    val state: CircuitState,
    val consecutiveFailures: Int,
    val openRemainingMs: Long,
    val emaLatencyMs: Long,
    val lastError: String,
)

/**
 * Sliding-window Circuit Breaker (`CLOSED -> OPEN -> HALF_OPEN`) with exponential cooldown
 * and EMA latency tracking for all third-party music providers.
 */
class SourceCircuitBreaker(
    private val failureThreshold: Int = DEFAULT_FAILURE_THRESHOLD,
    private val failureWindowMs: Long = DEFAULT_FAILURE_WINDOW_MS,
    private val baseCooldownMs: Long = DEFAULT_BASE_COOLDOWN_MS,
    private val maxCooldownMs: Long = DEFAULT_MAX_COOLDOWN_MS,
    private val slowLatencyThresholdMs: Long = DEFAULT_SLOW_LATENCY_MS,
    private val clockMs: () -> Long = PlatformTime::currentTimeMillis,
) {
    private class Entry {
        var state: CircuitState = CircuitState.CLOSED
        var consecutiveFailures: Int = 0
        var tripCount: Int = 0
        var lastFailureAtMs: Long = 0L
        var openUntilMs: Long = 0L
        var halfOpenProbeActive: Boolean = false
        var emaLatencyMs: Long = 0L
        var lastError: String = ""
    }

    private val lock = PlatformLock()
    private val entries = HashMap<MusicSource, Entry>()

    private fun entryLocked(source: MusicSource): Entry =
        entries.getOrPut(source) { Entry() }

    fun allowRequest(source: MusicSource, isExplicitSingleSource: Boolean = false): Boolean {
        if (source == MusicSource.LOCAL || source == MusicSource.PODCAST) return true
        val now = clockMs()
        return lock.withLock {
            val e = entryLocked(source)
            when (e.state) {
                CircuitState.CLOSED -> true
                CircuitState.OPEN -> {
                    if (now >= e.openUntilMs) {
                        e.state = CircuitState.HALF_OPEN
                        e.halfOpenProbeActive = true
                        true
                    } else {
                        isExplicitSingleSource
                    }
                }
                CircuitState.HALF_OPEN -> {
                    if (!e.halfOpenProbeActive) {
                        e.halfOpenProbeActive = true
                        true
                    } else {
                        isExplicitSingleSource
                    }
                }
            }
        }
    }

    fun onRequestCancelled(source: MusicSource) {
        lock.withLock {
            entries[source]?.halfOpenProbeActive = false
        }
    }

    fun recordSuccess(source: MusicSource, latencyMs: Long) {
        if (source == MusicSource.LOCAL || source == MusicSource.PODCAST) return
        val safeLatency = latencyMs.coerceAtLeast(1L)
        lock.withLock {
            val e = entryLocked(source)
            e.emaLatencyMs = if (e.emaLatencyMs <= 0L) {
                safeLatency
            } else {
                (e.emaLatencyMs * 7L + safeLatency * 3L) / 10L
            }
            e.state = CircuitState.CLOSED
            e.consecutiveFailures = 0
            e.tripCount = 0
            e.openUntilMs = 0L
            e.halfOpenProbeActive = false
            e.lastError = ""
        }
    }

    fun recordFailure(source: MusicSource, reason: String) {
        if (source == MusicSource.LOCAL || source == MusicSource.PODCAST) return
        val now = clockMs()
        val cleanReason = reason.trim().ifBlank { "unknown error" }.take(160)

        lock.withLock {
            val e = entryLocked(source)
            if (e.state == CircuitState.CLOSED &&
                e.lastFailureAtMs > 0L &&
                now - e.lastFailureAtMs > failureWindowMs
            ) {
                e.consecutiveFailures = 0
            }
            e.lastFailureAtMs = now
            e.consecutiveFailures++
            e.lastError = cleanReason
            e.halfOpenProbeActive = false

            val shouldTrip = e.state == CircuitState.HALF_OPEN || e.consecutiveFailures >= failureThreshold
            if (shouldTrip) {
                e.tripCount = (e.tripCount + 1).coerceAtMost(4)
                val shift = (e.tripCount - 1).coerceIn(0, 3)
                val cooldown = (baseCooldownMs shl shift).coerceAtMost(maxCooldownMs)
                e.state = CircuitState.OPEN
                e.openUntilMs = now + cooldown
            }
        }
    }

    fun rankSources(candidates: List<MusicSource>): List<MusicSource> {
        if (candidates.size <= 1) return candidates
        val now = clockMs()
        return lock.withLock {
            candidates.withIndex()
                .sortedWith(
                    compareBy<IndexedValue<MusicSource>> { (_, src) ->
                        val e = entries[src]
                        when {
                            e == null -> 0
                            e.state == CircuitState.CLOSED && (e.emaLatencyMs <= 0L || e.emaLatencyMs < slowLatencyThresholdMs) -> 0
                            e.state == CircuitState.CLOSED -> 1
                            e.state == CircuitState.HALF_OPEN || (e.state == CircuitState.OPEN && now >= e.openUntilMs) -> 2
                            else -> 3
                        }
                    }.thenBy { it.index }
                )
                .map { it.value }
        }
    }

    fun snapshot(source: MusicSource): SourceHealthSnapshot {
        val now = clockMs()
        return lock.withLock {
            val e = entries[source]
            if (e == null) {
                SourceHealthSnapshot(
                    source = source,
                    state = CircuitState.CLOSED,
                    consecutiveFailures = 0,
                    openRemainingMs = 0L,
                    emaLatencyMs = 0L,
                    lastError = "",
                )
            } else {
                val effectiveState = if (e.state == CircuitState.OPEN && now >= e.openUntilMs) {
                    CircuitState.HALF_OPEN
                } else {
                    e.state
                }
                val rem = if (effectiveState == CircuitState.OPEN) {
                    (e.openUntilMs - now).coerceAtLeast(0L)
                } else {
                    0L
                }
                SourceHealthSnapshot(
                    source = source,
                    state = effectiveState,
                    consecutiveFailures = e.consecutiveFailures,
                    openRemainingMs = rem,
                    emaLatencyMs = e.emaLatencyMs,
                    lastError = e.lastError,
                )
            }
        }
    }

    fun snapshotAll(): List<SourceHealthSnapshot> =
        MusicSource.searchableSources.map { snapshot(it) }

    fun reset(source: MusicSource) {
        lock.withLock { entries.remove(source) }
    }

    fun resetAll() {
        lock.withLock { entries.clear() }
    }

    companion object {
        const val DEFAULT_FAILURE_THRESHOLD = 3
        const val DEFAULT_FAILURE_WINDOW_MS = 120_000L
        const val DEFAULT_BASE_COOLDOWN_MS = 45_000L
        const val DEFAULT_MAX_COOLDOWN_MS = 180_000L
        const val DEFAULT_SLOW_LATENCY_MS = 3_500L
    }
}
