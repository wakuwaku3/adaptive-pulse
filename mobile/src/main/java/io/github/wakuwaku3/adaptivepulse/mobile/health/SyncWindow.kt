package io.github.wakuwaku3.adaptivepulse.mobile.health

import java.time.LocalDate

internal data class SyncWindow(val days: List<LocalDate>, val checkpoint: LocalDate, val hasMore: Boolean)

/** Catch up missed days in bounded batches while always refreshing the recent window. */
internal fun syncWindow(today: LocalDate, checkpoint: LocalDate?, recentDays: Int = 8): SyncWindow {
    val recentStart = today.minusDays((recentDays - 1).toLong())
    val baseline = checkpoint?.coerceAtMost(today) ?: recentStart.minusDays(1)
    val older = generateSequence(baseline.plusDays(1)) { it.plusDays(1) }
        .takeWhile { it < recentStart }
        .take(recentDays)
        .toList()
    val nextCheckpoint = if (older.isNotEmpty()) older.last() else today
    val recent = (0 until recentDays).map { today.minusDays(it.toLong()) }
    return SyncWindow(older + recent, nextCheckpoint, nextCheckpoint < recentStart.minusDays(1))
}
