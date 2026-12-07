package com.adulthub.tv.data.local

import androidx.annotation.StringRes
import com.adulthub.tv.R
import kotlinx.serialization.Serializable

enum class BufferProfile(
    val id: String,
    @StringRes val labelRes: Int,
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val playbackStartMs: Int,
    val rebufferMs: Int,
    val backBufferMs: Int
) {
    FAST_START("fast_start", R.string.settings_buffer_fast, 5_000, 20_000, 1_000, 2_000, 15_000),
    STANDARD("standard", R.string.settings_buffer_standard, 15_000, 50_000, 1_000, 3_000, 30_000),
    LARGE("large", R.string.settings_buffer_large, 30_000, 120_000, 1_500, 5_000, 60_000);

    companion object {
        fun fromId(id: String?): BufferProfile = entries.firstOrNull { it.id == id } ?: STANDARD
    }
}

@Serializable
data class AppConfigExport(
    val version: Int = 1,
    val selectedLibraryId: String? = null,
    val selectedLibraryName: String? = null,
    val resolverBaseUrl: String? = null,
    val cacheLimitMb: Int = 256,
    val phashOnPlayback: Boolean = false,
    val bufferProfile: String = "standard",
    val lowRamMode: Boolean = false,
    val seekStepSec: Int = 15,
    val selectedHomeCategoryIds: Set<String>? = null,
    val hiddenChannelIds: Set<String> = emptySet(),
    val excludedTags: Set<String> = emptySet(),
    val autoUpdateEnabled: Boolean = true
)
