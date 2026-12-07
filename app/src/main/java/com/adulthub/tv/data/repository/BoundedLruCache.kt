package com.adulthub.tv.data.repository

/**
 * A tiny thread-safe LRU bound for per-session playback caches.
 *
 * One playback session touches hundreds of items at most, so evicting the
 * least recently used entry keeps the memory flat for the lifetime of the
 * process without ever dropping an entry the user is actively revisiting.
 */
internal class BoundedLruCache<K, V>(private val capacity: Int) {
    init {
        require(capacity > 0) { "Cache capacity must be positive" }
    }

    private val entries = object : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > capacity
    }

    @Synchronized
    operator fun get(key: K): V? = entries[key]

    @Synchronized
    operator fun set(key: K, value: V) {
        entries[key] = value
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun size(): Int = entries.size
}
