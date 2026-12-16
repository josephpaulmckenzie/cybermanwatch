package com.joseph.cybermanwatch

/**
 * v2.0 now-playing metadata for the Command Center music player.
 * Pure logic here (unit-tested); MediaSession reading lives in
 * CommandHandler.nowPlayingMap.
 */
object NowPlayingLogic {
    /** Album art is included only when small enough to poll. */
    const val MAX_ART_BASE64_CHARS = 160_000
    const val ART_MAX_PX = 256

    /**
     * Estimates current position from a PlaybackState snapshot:
     * position + elapsed * speed while playing, clamped to
     * [0, duration] when duration is known. -1 when unknown.
     */
    fun estimatePositionMs(
        positionMs: Long,
        lastUpdateElapsedMs: Long,
        nowElapsedMs: Long,
        speed: Float,
        playing: Boolean,
        durationMs: Long
    ): Long {
        if (positionMs < 0) return -1
        var pos = positionMs
        if (playing && lastUpdateElapsedMs > 0 && nowElapsedMs > lastUpdateElapsedMs) {
            pos += ((nowElapsedMs - lastUpdateElapsedMs) * speed).toLong()
        }
        if (pos < 0) pos = 0
        if (durationMs > 0 && pos > durationMs) pos = durationMs
        return pos
    }

    fun includeArt(base64Length: Int): Boolean =
        base64Length in 1..MAX_ART_BASE64_CHARS

    /** "3:07" / "1:02:33"; empty for unknown. */
    fun formatTime(ms: Long): String {
        if (ms < 0) return ""
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val sec = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec)
        else "%d:%02d".format(m, sec)
    }

    fun progressFraction(positionMs: Long, durationMs: Long): Double? {
        if (positionMs < 0 || durationMs <= 0) return null
        return (positionMs.toDouble() / durationMs).coerceIn(0.0, 1.0)
    }
}
