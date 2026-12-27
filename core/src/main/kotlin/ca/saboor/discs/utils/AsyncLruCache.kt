package ca.saboor.discs.utils

import kotlinx.coroutines.*

/** Shared loads outlive individual waiters; only completed values count toward the LRU limit. */
internal class AsyncLruCache<K, V : Any>(private val scope: CoroutineScope, private val capacity: Int) {
    init { require(capacity > 0) }
    private val values = LinkedHashMap<K, V>(16, 0.75f, true)
    private val loading = mutableMapOf<K, Deferred<V?>>()

    @Synchronized fun peek(key: K): V? = values[key]

    @Synchronized private fun existing(key: K): Deferred<V?>? {
        values[key]?.let { return CompletableDeferred(it) }
        return loading[key]?.takeUnless { it.isCompleted }
    }

    // Waiting is cancellable, but once started a shared load owns exactly one permit.
    suspend fun loadLimited(key: K, permits: kotlinx.coroutines.sync.Semaphore, loader: suspend () -> V?): V? {
        existing(key)?.let { return it.await() }
        permits.acquire()
        var transferred = false
        val job = try {
            currentCoroutineContext().ensureActive()
            synchronized(this) {
                // Another waiter may have started the same load while we waited.
                existing(key) ?: start(key, loader).also { created ->
                    created.invokeOnCompletion { permits.release() }
                    transferred = true
                }
            }
        } finally {
            if (!transferred) permits.release()
        }
        return job.await()
    }

    @Synchronized fun load(key: K, loader: suspend () -> V?): Deferred<V?> =
        existing(key) ?: start(key, loader)

    private fun start(key: K, loader: suspend () -> V?): Deferred<V?> {
        val job = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            loader()?.also { value ->
                synchronized(this@AsyncLruCache) {
                    values[key] = value
                    while (values.size > capacity) values.remove(values.keys.first())
                }
            }
        }
        loading[key] = job
        job.invokeOnCompletion { synchronized(this) { if (loading[key] === job) loading.remove(key) } }
        job.start()
        return job
    }
}
