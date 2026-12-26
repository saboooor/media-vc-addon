package ca.saboor.discs.utils

import ca.saboor.discs.utils.extend.awaitScheduled
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ScheduledTaskTest {
    @Test fun `rejection and later retirement both end the wait without running the task`() = runBlocking {
        for (accepted in listOf(false, true)) {
            lateinit var retire: Runnable
            lateinit var queued: Runnable
            var calls = 0
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                awaitScheduled({ calls++ }) { run, retired ->
                    queued = run
                    retire = retired
                    accepted
                }
            }
            if (accepted) {
                assertTrue(job.isActive)
                retire.run()
            }
            withTimeout(1000) { job.join() }
            assertTrue(job.isCancelled)
            queued.run()
            assertEquals(0, calls)
        }
    }

    @Test fun `caller cancellation skips a queued operation`() = runBlocking {
        lateinit var queued: Runnable
        var calls = 0
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitScheduled({ calls++ }) { run, _ -> queued = run; true }
        }
        job.cancel()
        queued.run()
        job.join()
        assertEquals(0, calls)
    }

    @Test fun `a task failure propagates after exactly one dispatch`() = runBlocking {
        var dispatches = 0
        var calls = 0
        val failure = IllegalStateException("task failed after a side effect")
        val thrown = runCatching {
            awaitScheduled({ calls++; throw failure }) { run, _ ->
                dispatches++
                run.run()
                true
            }
        }.exceptionOrNull()
        assertInstanceOf(IllegalStateException::class.java, thrown)
        assertEquals(failure.message, thrown?.message)
        assertEquals(1, dispatches)
        assertEquals(1, calls)
    }

    @Test fun `dispatch exceptions and nullable results reach the caller`() = runBlocking {
        val rejected = IllegalStateException("plugin disabled")
        val thrown = runCatching {
            awaitScheduled({ 1 }) { _, _ -> throw rejected }
        }.exceptionOrNull()
        assertInstanceOf(IllegalStateException::class.java, thrown)
        assertEquals(rejected.message, thrown?.message)
        val value = awaitScheduled<String?>({ null }) { run, _ -> run.run(); true }
        assertNull(value)
    }
}
