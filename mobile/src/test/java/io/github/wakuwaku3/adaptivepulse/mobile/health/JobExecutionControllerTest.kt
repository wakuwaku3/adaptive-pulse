package io.github.wakuwaku3.adaptivepulse.mobile.health

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JobExecutionControllerTest {
    @Test fun completionSignalsWhetherTheJobNeedsRetry() = runBlocking {
        val results = mutableListOf<Pair<Int, Boolean>>()
        val controller = JobExecutionController<Int>(this, { it == 1 }, { key, ok -> results += key to ok }, { _, _ -> })
        assertTrue(controller.start(1))
        assertTrue(controller.start(2))
        yield()
        assertEquals(listOf(1 to true, 2 to false), results)
    }

    @Test fun stoppedJobIsCancelledWithoutCallingFinished() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val results = mutableListOf<Boolean>()
        val controller = JobExecutionController<Int>(this, {
            started.complete(Unit)
            try { awaitCancellation() } finally { stopped.complete(Unit) }
        }, { _, ok -> results += ok }, { _, _ -> })
        assertTrue(controller.start(1))
        assertFalse(controller.start(1))
        started.await()
        controller.stop(1)
        stopped.await()
        yield()
        assertTrue(results.isEmpty())
    }

    @Test fun unexpectedExceptionRequestsRetry() = runBlocking {
        val results = mutableListOf<Boolean>()
        val errors = mutableListOf<String>()
        val controller = JobExecutionController<Int>(this, { error("failure") }, { _, ok -> results += ok }, { _, e -> errors += e.message.orEmpty() })
        controller.start(1)
        yield()
        assertEquals(listOf(false), results)
        assertEquals(listOf("failure"), errors)
    }
    @Test fun cancelledChildOperationRequestsRetryIfJobItselfIsActive() = runBlocking {
        val results = mutableListOf<Boolean>()
        val controller = JobExecutionController<Int>(this, { throw CancellationException("child") }, { _, ok -> results += ok }, { _, _ -> })
        controller.start(1)
        yield()
        assertEquals(listOf(false), results)
    }

}
