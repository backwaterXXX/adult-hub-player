package com.adulthub.tv.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BoundedLruCacheTest {

    @Test
    fun `reading refreshes recency so the oldest untouched entry evicts`() {
        val cache = BoundedLruCache<String, Int>(2)
        cache["a"] = 1
        cache["b"] = 2
        cache["a"] // refresh: b is now the least recently used
        cache["c"] = 3
        assertEquals(1, cache["a"])
        assertEquals(3, cache["c"])
        assertNull(cache["b"])
        assertEquals(2, cache.size())
    }

    @Test
    fun `updating an existing key keeps the map within capacity`() {
        val cache = BoundedLruCache<String, Boolean>(2)
        cache["a"] = true
        cache["b"] = false
        cache["b"] = true
        assertEquals(2, cache.size())
        cache["c"] = true
        assertEquals(2, cache.size())
        assertNull(cache["a"])
        assertEquals(true, cache["b"])
    }

    @Test
    fun `clear drops every entry`() {
        val cache = BoundedLruCache<String, Int>(8)
        cache["a"] = 1
        cache["b"] = 2
        cache.clear()
        assertEquals(0, cache.size())
        assertNull(cache["a"])
    }
}
