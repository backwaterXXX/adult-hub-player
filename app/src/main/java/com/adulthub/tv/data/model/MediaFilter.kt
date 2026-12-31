package com.adulthub.tv.data.model

import androidx.annotation.StringRes
import com.adulthub.tv.R

private const val SECONDS_PER_MINUTE = 60

/** 15 minutes in whole seconds (900): SHORT's exclusive upper edge, MEDIUM's inclusive lower edge. */
const val SHORT_UPPER_SECONDS = 15 * SECONDS_PER_MINUTE

/**
 * The first second that is LONG: one past the 60th whole minute (61:00 = 3660). The whole-minute rule
 * in the label strings keeps 60:00–60:59 in MEDIUM, so MEDIUM's inclusive upper edge is this minus 1.
 */
const val LONG_LOWER_SECONDS = (60 + 1) * SECONDS_PER_MINUTE

/**
 * Duration buckets expressed only in whole seconds, the unit the catalogue endpoint filters on.
 *
 * `min_duration`/`max_duration` are closed integer-second bounds (backend v0.8.39
 * `_append_duration_filters`: `v.duration >= int(min) AND v.duration <= int(max)`, a value <= 0
 * dropping that bound), so each bucket is one closed range and the [serverWindow] it sends is the
 * exact same range the label predicate [acceptsDurationSeconds] keeps. The three windows tile the
 * positive whole-second line with no gap and no overlap: 899|900 at the 15 minute edge and 3659|3660
 * at the 60 minute edge. A null bound means "unbounded on this side"; it is never 0, because 0 would
 * make the backend drop the bound and open the range.
 *
 * The edges follow the labels `<15m` / `15–60m` / `60m+` on whole minutes, which is also the rule the
 * Desktop `duration_bucket_accepts` uses ("2 = 15-60 minutes, 3 = over 60 minutes"): the whole 60th
 * minute (60:00–60:59) stays in [MEDIUM] and [LONG] begins at 61:00. So [SHORT_UPPER_SECONDS] (900)
 * is SHORT's exclusive upper edge and MEDIUM's inclusive lower edge, and [LONG_LOWER_SECONDS] (3660)
 * is MEDIUM's exclusive upper edge and LONG's inclusive lower edge.
 */
enum class DurationFilter(
    @StringRes val labelRes: Int,
    /** Inclusive lower bound in whole seconds, or null for "no lower bound". */
    val minDurationSeconds: Int?,
    /** Inclusive upper bound in whole seconds, or null for "no upper bound". */
    val maxDurationSeconds: Int?
) {
    ALL(R.string.filter_all, null, null),
    SHORT(R.string.duration_short, null, SHORT_UPPER_SECONDS - 1),
    MEDIUM(R.string.duration_medium, SHORT_UPPER_SECONDS, LONG_LOWER_SECONDS - 1),
    LONG(R.string.duration_long, LONG_LOWER_SECONDS, null);

    /** The `min_duration`/`max_duration` pair this bucket sends to the catalogue endpoint. */
    fun serverWindow(): Pair<Int?, Int?> = minDurationSeconds to maxDurationSeconds

    /**
     * Whether a duration belongs to this bucket, using the exact [serverWindow] bounds so a film the
     * server returned is never dropped by the client and vice versa. The value is floored to whole
     * seconds first, matching the backend's integer comparison. A missing (null) or non-positive
     * duration matches no bounded bucket (it stays visible in [ALL]); a positive sub-minute duration
     * is SHORT, which is what keeps the former 1..59 second gap from hiding short films.
     */
    fun acceptsDurationSeconds(seconds: Double?): Boolean {
        if (this == ALL) return true
        val raw = seconds ?: return false
        if (raw <= 0.0) return false
        val wholeSeconds = raw.toLong()
        val min = minDurationSeconds?.toLong() ?: 0L
        val max = maxDurationSeconds?.toLong() ?: Long.MAX_VALUE
        return wholeSeconds in min..max
    }
}

/**
 * Library quality tiers. The resolver derives the tier from the average bitrate
 * (file size over duration), so the app only sends the tier and never guesses
 * quality from the file size the way the old "HD only" toggle did.
 */
enum class QualityTier(@StringRes val labelRes: Int, val queryValue: String?) {
    ALL(R.string.filter_all, null),
    LOW(R.string.filter_quality_sd, "low"),
    MEDIUM(R.string.filter_quality_hd, "medium"),
    HIGH(R.string.filter_quality_hq, "high");

    /** The tier a click on [tier] should produce: selecting the active one clears the filter. */
    fun toggled(tier: QualityTier): QualityTier = if (this == tier) ALL else tier
}

enum class ShuffleContextMode(@StringRes val labelRes: Int) {
    DEFAULT(R.string.shuffle_any_random),
    UNWATCHED(R.string.shuffle_unwatched),
    SAME_PERFORMER(R.string.shuffle_same_performer_mode),
    SAME_CATEGORY(R.string.shuffle_same_category_mode)
}
