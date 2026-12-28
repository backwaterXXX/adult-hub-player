package com.adulthub.tv.data.local

/** Only the one accessor `TvBufferBudget` reads; the DataStore itself needs an Android context. */
class SettingsDataStore(private val lowRam: Boolean = false) {
    fun lowRamModeSnapshot(): Boolean = lowRam
}
