package com.adulthub.tv.player

import android.content.Context
import com.adulthub.tv.R
import com.adulthub.tv.data.local.StoredPhashJob

data class PhashUiStatus(val message: String, val terminal: Boolean = false)

/** Maps a stored job state to the message the player overlay shows. */
internal fun phashStatusFor(
    record: StoredPhashJob,
    context: Context,
    timeoutMessage: String,
    timeoutErrorCode: String,
    successStates: Set<String>
): PhashUiStatus = when (record.state.lowercase()) {
    "submitting" -> PhashUiStatus(context.getString(R.string.phash_sending))

    "queued" -> PhashUiStatus(context.getString(R.string.phash_queued))

    "processing" -> PhashUiStatus(context.getString(R.string.phash_processing))

    in successStates -> PhashUiStatus(context.getString(R.string.phash_complete), terminal = true)

    "failed", "cancelled" -> PhashUiStatus(
        if (record.errorCode == timeoutErrorCode) {
            timeoutMessage
        } else {
            record.errorCode?.let { context.getString(R.string.phash_failed_with_code, it) }
                ?: context.getString(R.string.phash_failed)
        },
        terminal = true
    )

    "unavailable" -> PhashUiStatus(
        when (record.errorCode) {
            "task_gone" -> context.getString(R.string.phash_task_gone)
            "rejected" -> context.getString(R.string.phash_rejected_task)
            "no_task_id" -> context.getString(R.string.phash_no_task_id)
            "unauthorized" -> context.getString(R.string.phash_jellyfin_rejected)
            else -> context.getString(R.string.phash_status_unavailable)
        },
        terminal = true
    )

    else -> PhashUiStatus(context.getString(R.string.phash_state, record.state))
}
