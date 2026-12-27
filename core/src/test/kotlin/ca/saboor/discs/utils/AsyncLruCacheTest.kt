package ca.saboor.discs.utils

import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class AsyncLruCacheTest {
    @Test fun `two queued requests for one song hold only one permit during the scan`() = runBlocking {
        val cache = AsyncLruCache<String, String>(this, 2)
        val permits = kotlinx.coroutines.sync.Semaphore(2, acquiredPermits = 2)
        val finish = CompletableDeferred<Unit>()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val results = List(2) {
            async(start = CoroutineStart.UNDISPATCHED) {
                cache.loadLimited("song", permits) {
                    calls.incrementAndGet()
                    finish.await()
                    "edges"
                }
            }
        }
        repeat(2) { permits.release() }
        try {
            yield()
            assertEquals(1, permits.availablePermits)
            assertEquals("other", withTimeout(1000) { cache.loadLimited("second", permits) { "other" } })
        } finally { finish.complete(Unit) }
        assertEquals(listOf("edges", "edges"), results.awaitAll())
        assertEquals(1, calls.get())
        assertEquals(2, permits.availablePermits)
    }


    @Test fun `skipped probes never start after a permit becomes available`() = runBlocking {
        val cache = AsyncLruCache<String, String>(this, 2)
        val permits = kotlinx.coroutines.sync.Semaphore(1, acquiredPermits = 1)
        val queued = launch(start = CoroutineStart.UNDISPATCHED) {
            cache.loadLimited("stale", permits) { error("stale probe ran") }
        }
        queued.cancelAndJoin()
        permits.release()
        assertEquals("edges", cache.loadLimited("current", permits) { "edges" })
        assertNull(cache.peek("stale"))
    }

    @Test fun `simultaneous callers share work and cancelling one waiter keeps the scan alive`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cache = AsyncLruCache<String, String>(scope, 2)
            val release = CompletableDeferred<Unit>()
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val first = cache.load("song") { calls.incrementAndGet(); release.await(); "edges" }
            val second = cache.load("song") { error("duplicate scan") }
            assertSame(first, second)
            val waiter = launch { first.await() }
            waiter.cancelAndJoin()
            assertFalse(first.isCancelled)
            release.complete(Unit)
            assertEquals("edges", second.await())
            assertEquals(1, calls.get())
        } finally { scope.cancel() }
    }

    @Test fun `capacity evicts only the least recently used result and failed loads can retry`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cache = AsyncLruCache<String, String>(scope, 2)
            cache.load("a") { "A" }.await()
            cache.load("b") { "B" }.await()
            assertEquals("A", cache.peek("a"))
            cache.load("c") { "C" }.await()
            assertNull(cache.peek("b"))
            assertEquals("A", cache.peek("a"))
            assertEquals("C", cache.peek("c"))
            assertNull(cache.load("missing") { null }.await())
            assertEquals("found", cache.load("missing") { "found" }.await())
        } finally { scope.cancel() }
    }
}
