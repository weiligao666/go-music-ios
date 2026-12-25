package com.gomusicdl.shared.engine

import com.gomusicdl.shared.platform.PlatformLock
import com.gomusicdl.shared.platform.PlatformTime
import com.gomusicdl.shared.platform.withLock

/**
 * Multiplatform thread-safe bounded LRU cache with per-entry TTL expiration.
 * Uses insertion-order [LinkedHashMap] with re-insertion on hit so it compiles cleanly on JVM and Kotlin/Native.
 */
class TimedLruCache<K : Any, V : Any>(
    private val maxEntries: Int,
    private val ttlMs: Long,
    private val clockMs: () -> Long = PlatformTime::currentTimeMillis,
) {
    private data class Entry<V>(
        val value: V,
        val storedAtMs: Long,
    )

    private val lock = PlatformLock()
    private val map = LinkedHashMap<K, Entry<V>>()

    fun get(key: K): V? {
        val now = clockMs()
        return lock.withLock {
            val entry = map.remove(key) ?: return@withLock null
            if (now - entry.storedAtMs > ttlMs) {
                return@withLock null
            }
            map[key] = entry
            entry.value
        }
    }

    fun put(key: K, value: V) {
        val now = clockMs()
        val cap = maxEntries.coerceAtLeast(1)
        lock.withLock {
            map.remove(key)
            map[key] = Entry(value, now)
            while (map.size > cap) {
                val oldestKey = map.keys.firstOrNull() ?: break
                map.remove(oldestKey)
            }
        }
    }

    fun invalidate(key: K) {
        lock.withLock {
            map.remove(key)
        }
    }

    fun clear() {
        lock.withLock {
            map.clear()
        }
    }

    fun size(): Int = lock.withLock { map.size }
}
