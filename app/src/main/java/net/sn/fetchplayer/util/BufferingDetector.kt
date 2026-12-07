package net.sn.fetchplayer.util

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Monitors ExoPlayer buffering duration inside a rolling 60-second window (inspired by SmartTube).
 * If cumulative or continuous buffering exceeds 20 seconds within the window, [onLongBuffering]
 * is invoked so the player can invalidate stale caches and rotate to a healthier stream/client.
 */
class BufferingDetector(
    private val onLongBuffering: () -> Unit
) {
    companion object {
        private const val BUFFERING_WINDOW_MS = 60_000L
        private const val BUFFERING_THRESHOLD_MS = 20_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val intervals = ArrayDeque<Pair<Long, Long>>() // (startMs, endMs)
    private var activeStartMs: Long? = null
    private var triggeredForCurrentStall = false

    private val stallCheckRunnable = Runnable {
        if (activeStartMs != null && !triggeredForCurrentStall && getTotalBufferingMs() >= BUFFERING_THRESHOLD_MS) {
            triggeredForCurrentStall = true
            AppLogger.w("BufferingDetector", "Long buffering detected (> ${BUFFERING_THRESHOLD_MS / 1000}s in 60s window) -> triggering stream recovery")
            onLongBuffering()
        }
    }

    fun onBufferingStart() {
        val now = SystemClock.elapsedRealtime()
        if (activeStartMs == null) {
            activeStartMs = now
        }
        pruneOldIntervals(now)
        val remainingToThreshold = (BUFFERING_THRESHOLD_MS - getTotalBufferingMs()).coerceAtLeast(500L)
        handler.removeCallbacks(stallCheckRunnable)
        handler.postDelayed(stallCheckRunnable, remainingToThreshold)
    }

    fun onBufferingEnd() {
        handler.removeCallbacks(stallCheckRunnable)
        val start = activeStartMs ?: return
        val now = SystemClock.elapsedRealtime()
        activeStartMs = null
        if (now > start) {
            intervals.addLast(start to now)
        }
        pruneOldIntervals(now)
        triggeredForCurrentStall = false
    }

    fun reset() {
        handler.removeCallbacks(stallCheckRunnable)
        intervals.clear()
        activeStartMs = null
        triggeredForCurrentStall = false
    }

    fun release() {
        reset()
    }

    private fun pruneOldIntervals(now: Long) {
        val cutoff = now - BUFFERING_WINDOW_MS
        while (intervals.isNotEmpty() && intervals.first().second < cutoff) {
            intervals.removeFirst()
        }
    }

    private fun getTotalBufferingMs(): Long {
        val now = SystemClock.elapsedRealtime()
        val cutoff = now - BUFFERING_WINDOW_MS
        var total = 0L
        for ((s, e) in intervals) {
            val clampedStart = maxOf(s, cutoff)
            if (e > clampedStart) {
                total += (e - clampedStart)
            }
        }
        activeStartMs?.let { s ->
            val clampedStart = maxOf(s, cutoff)
            if (now > clampedStart) {
                total += (now - clampedStart)
            }
        }
        return total
    }
}
