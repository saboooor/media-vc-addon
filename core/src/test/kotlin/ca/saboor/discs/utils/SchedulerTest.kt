package ca.saboor.discs.utils

import ca.saboor.discs.utils.extend.awaitScheduled
import ca.saboor.discs.utils.extend.inBatches
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SchedulerTest {
    @Test fun `one broken block does not skip the remaining updates in its region`() {
        val seen = mutableListOf<Int>()
        for (block in 1..3) ca.saboor.discs.utils.extend.updateSafely(block) {
            if (it == 2) error("invalid display")
            seen.add(it)
        }
        assertEquals(listOf(1, 3), seen)
        assertThrows(CancellationException::class.java) {
            ca.saboor.discs.utils.extend.updateSafely(1) { throw CancellationException() }
        }
    }

    @Test fun `ordinary failure leaves siblings later batches and future ticks running`() = runBlocking {
        val seen = mutableListOf<Int>()
        repeat(2) {
            (1..70).inBatches { n ->
                if (n == 2) error("failed region")
                seen.add(n)
            }
        }
        assertEquals(138, seen.size)
        assertEquals(2, seen.count { it == 70 })
    }

    @Test fun `rejection and retirement both end the wait`() = runBlocking {
        for (accepted in listOf(false, true)) {
            val wait = async {
                awaitScheduled({ error("retired task ran") }) { _, retired ->
                    if (accepted) retired.run()
                    accepted
                }
            }
            withTimeout(1000) { wait.join() }
            assertTrue(wait.isCancelled)
        }
    }

    @Test fun `failures after dispatch are never retried`() = runBlocking {
        var sideEffects = 0
        val failure = runCatching {
            awaitScheduled({ sideEffects++; error("failed") }) { run, _ -> run.run(); true }
        }.exceptionOrNull()
        assertEquals("failed", failure?.message)
        assertEquals(1, sideEffects)
    }

    @Test fun `cancellation skips work and a retired member does not block later batches`() = runBlocking {
        var count = 0
        lateinit var pending: Runnable
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitScheduled({ count++ }) { run, _ -> pending = run; true }
        }
        job.cancelAndJoin()
        pending.run()
        assertEquals(0, count)
        (1..70).inBatches { item ->
            awaitScheduled({ count++ }) { run, _ -> if (item != 1) run.run(); item != 1 }
        }
        assertEquals(69, count)
    }
}
