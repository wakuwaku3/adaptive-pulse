package io.github.wakuwaku3.adaptivepulse.mobile.health

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncWindowTest {
    private val today = LocalDate.parse("2026-12-08")

    @Test fun firstRunRefreshesRecentDays() {
        val window = syncWindow(today, null)
        assertEquals(8, window.days.size)
        assertEquals(today, window.checkpoint)
        assertFalse(window.hasMore)
    }

    @Test fun missedDaysAreRecoveredWithoutDroppingRecentDays() {
        val first = syncWindow(today, today.minusDays(25))
        assertTrue(first.hasMore)
        assertEquals(today.minusDays(24), first.days.first())
        assertEquals(today.minusDays(17), first.checkpoint)
        assertTrue(today in first.days)
        val second = syncWindow(today, first.checkpoint)
        val third = syncWindow(today, second.checkpoint)
        assertFalse(third.hasMore)
        assertEquals((8L..24L).map(today::minusDays).toSet(),
            (first.days + second.days + third.days).filter { it < today.minusDays(7) }.toSet())
    }

    @Test fun futureCheckpointDoesNotPreventRecovery() {
        assertEquals(today, syncWindow(today, today.plusDays(2)).checkpoint)
    }
}
