package com.adulthub.tv.player

import android.app.ActivityManager
import android.content.Context
import com.adulthub.tv.data.local.SettingsDataStore

private const val MEBIBYTE = 1_048_576L

/**
 * The server streams in 512 KiB blocks and refuses to starve a reader below one of them, so the
 * client keeps the same floor: a budget that small still means "buffer something".
 */
private const val MIN_RESERVE_BYTES = 524_288L

/** Same ceiling as the backend's own `max_cache`, so neither side plans bytes the other drops. */
private const val MAX_RESERVE_BYTES = 128L * MEBIBYTE

private const val RESERVE_HEAP_SHARE = 0.25
private const val LOW_RAM_RESERVE_HEAP_SHARE = 0.10

/**
 * How many bytes of playback material the heap may hold ahead of the play position.
 *
 * Media3 buffers on-heap, so the reserve a `DefaultLoadControl` asks for is a heap commitment:
 * 120 s of an 18 Mbit/s stream is 270 MiB, which a TV box with a 256 Miib growth limit simply
 * cannot hold. Only the *headroom* is usable, not the limit: a player that consumes what is left
 * is an `OutOfMemoryError` in the middle of a film, which is a worse playback failure than a
 * stall.
 *
 * Null means "this device cannot be characterized", and the policy then refuses to deepen past
 * the profile the viewer chose. Zero is never returned, because zero would mean starving the
 * player instead of shortening the reserve.
 */
internal fun tvBufferByteBudget(maxHeapBytes: Long, usedHeapBytes: Long, lowRamMode: Boolean): Long? {
    if (maxHeapBytes <= 0L || maxHeapBytes >= Long.MAX_VALUE / 2L) return null
    val headroom = (maxHeapBytes - usedHeapBytes).coerceAtLeast(0L)
    val share = if (lowRamMode) LOW_RAM_RESERVE_HEAP_SHARE else RESERVE_HEAP_SHARE
    val proportional = (headroom * share).toLong()
    return proportional.coerceIn(MIN_RESERVE_BYTES, MAX_RESERVE_BYTES)
}

/** Reads the live device's heap headroom; kept apart from the pure rule above so it stays testable. */
class TvBufferBudget(
    context: Context,
    private val settingsDataStore: SettingsDataStore
) {
    private val appContext = context.applicationContext

    fun bytes(): Long? = runCatching {
        val runtime = Runtime.getRuntime()
        val used = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        val lowRam = settingsDataStore.lowRamModeSnapshot() || isLowRamDevice()
        tvBufferByteBudget(maxHeapBytes = runtime.maxMemory(), usedHeapBytes = used, lowRamMode = lowRam)
    }.getOrNull()

    private fun isLowRamDevice(): Boolean {
        val manager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return runCatching { manager.isLowRamDevice }.getOrDefault(false)
    }
}
