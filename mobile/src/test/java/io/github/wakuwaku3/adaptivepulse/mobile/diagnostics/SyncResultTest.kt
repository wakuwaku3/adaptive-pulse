package io.github.wakuwaku3.adaptivepulse.mobile.diagnostics

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncResultTest {
    @Test fun ordinaryFailuresAreReported() {
        assertTrue(syncResult<Int> { error("failed") }.isFailure)
        assertEquals(42, syncResult { 42 }.getOrThrow())
    }

    @Test(expected = CancellationException::class)
    fun cancellationIsNeverSwallowed() {
        syncResult<Int> { throw CancellationException("stop") }
    }
}
