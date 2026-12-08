package io.github.wakuwaku3.adaptivepulse.mobile.health

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** All calls and completion callbacks use the scope's single-threaded dispatcher. */
internal class JobExecutionController<K>(
    private val scope: CoroutineScope,
    private val execute: suspend (K) -> Boolean,
    private val finished: (K, Boolean) -> Unit,
    private val failed: (K, Exception) -> Unit,
) {
    private val running = mutableMapOf<K, Job>()

    fun start(key: K): Boolean {
        if (running.containsKey(key)) return false
        lateinit var work: Job
        work = scope.launch(start = CoroutineStart.LAZY) {
            val success = try {
                execute(key)
            } catch (error: CancellationException) {
                if (!currentCoroutineContext().isActive) return@launch
                failed(key, error)
                false
            } catch (error: Exception) {
                failed(key, error)
                false
            }
            if (running.remove(key) === work) finished(key, success)
        }
        running[key] = work
        work.start()
        return true
    }

    fun stop(key: K) {
        running.remove(key)?.cancel()
    }
}
