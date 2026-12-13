package net.sn.fetchplayer.util

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks real-time startup & warm-up status messages displayed on the Kinetic Splash Screen.
 */
object BootStatusTracker {

    data class BootStatus(
        val headline: String,
        val detail: String,
        val isWarning: Boolean = false
    )

    private val _status = MutableStateFlow(
        BootStatus(
            headline = "ROYAL BOOT • AWAKENING",
            detail = "One is summoning the Station North engine..."
        )
    )
    val status: StateFlow<BootStatus> = _status.asStateFlow()

    fun report(headline: String, detail: String, isWarning: Boolean = false) {
        _status.value = BootStatus(headline, detail, isWarning)
    }

    fun reset() {
        _status.value = BootStatus(
            headline = "ROYAL BOOT • AWAKENING",
            detail = "One is summoning the Station North engine..."
        )
    }
}
