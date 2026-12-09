package dev.junjo.eztranscribe.engine

import android.content.ComponentCallbacks2
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

class LocalModelCacheTest {

    @Suppress("DEPRECATION")
    @Test
    fun trimPolicyIgnoresUiHiddenAndUnloadsOnMemoryPressure() {
        assertFalse(LocalModelCache.shouldUnloadOnTrim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertFalse(LocalModelCache.shouldUnloadOnTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))

        assertTrue(LocalModelCache.shouldUnloadOnTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertTrue(LocalModelCache.shouldUnloadOnTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
        assertTrue(LocalModelCache.shouldUnloadOnTrim(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertTrue(LocalModelCache.shouldUnloadOnTrim(ComponentCallbacks2.TRIM_MEMORY_MODERATE))
        assertTrue(LocalModelCache.shouldUnloadOnTrim(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
    }

    @Test
    fun reusesLoadedHandleAcrossBackToBackCallsAndUnloadsAfterIdle() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val nextHandle = AtomicLong(10L)
            val events = CopyOnWriteArrayList<String>()
            val unloaded = CompletableDeferred<String>()
            val cache = ModelHandleCache(
                idleMs = 80L,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                load = { path ->
                    val h = nextHandle.getAndIncrement()
                    events.add("load:${File(path).name}:$h")
                    h
                },
                free = { h -> events.add("free:$h") },
                onUnload = { _, reason -> unloaded.complete(reason) },
            )
            val file = File("/tmp/cohere-nano.gguf")

            val first = cache.withLoaded(file) { it }
            val second = cache.withLoaded(file) { it }
            assertEquals(first, second)
            assertEquals(listOf("load:cohere-nano.gguf:10"), events)

            assertEquals("idle timeout", unloaded.await())
            assertEquals(listOf("load:cohere-nano.gguf:10", "free:10"), events)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun switchingModelsUnloadsPreviousModelBeforeLoadingNext() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val nextHandle = AtomicLong(1L)
            val events = CopyOnWriteArrayList<String>()
            val cache = ModelHandleCache(
                idleMs = 60_000L,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                load = { path ->
                    val h = nextHandle.getAndIncrement()
                    events.add("load:${File(path).name}:$h")
                    h
                },
                free = { h -> events.add("free:$h") },
            )

            cache.withLoaded(File("/tmp/nano.gguf")) { }
            cache.withLoaded(File("/tmp/2b.gguf")) { }

            assertEquals(
                listOf("load:nano.gguf:1", "free:1", "load:2b.gguf:2"),
                events,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun releaseIfIdleUnloadsImmediatelyBeforeIdleTimer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val nextHandle = AtomicLong(1L)
            val unloaded = CompletableDeferred<String>()
            val frees = CopyOnWriteArrayList<Long>()
            val cache = ModelHandleCache(
                idleMs = 60_000L,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                load = { nextHandle.getAndIncrement() },
                free = { h -> frees.add(h) },
                onUnload = { _, reason -> unloaded.complete(reason) },
            )
            val file = File("/tmp/cohere-2b.gguf")

            val h1 = cache.withLoaded(file) { it }
            cache.releaseIfIdle()
            assertEquals("memory pressure", unloaded.await())
            assertEquals(listOf(h1), frees)

            val h2 = cache.withLoaded(file) { it }
            assertTrue("reloaded handle should be new", h2 != h1)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun trimDuringActiveRunWaitsUntilRunFinishesThenUnloadsImmediately() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val unloaded = CompletableDeferred<String>()
            val frees = CopyOnWriteArrayList<Long>()
            val cache = ModelHandleCache(
                idleMs = 60_000L,
                scope = scope,
                ioDispatcher = Dispatchers.IO,
                load = { 42L },
                free = { h -> frees.add(h) },
                onUnload = { _, reason -> unloaded.complete(reason) },
            )
            val file = File("/tmp/cohere-2b.gguf")

            val job = async {
                cache.withLoaded(file) { handle ->
                    entered.complete(Unit)
                    finish.await()
                    handle
                }
            }
            entered.await()
            cache.releaseIfIdle()
            delay(30L)
            assertTrue("active handle must not be freed while transcribing", frees.isEmpty())

            finish.complete(Unit)
            assertEquals(42L, job.await())
            assertEquals("memory pressure", unloaded.await())
            assertEquals(listOf(42L), frees)
        } finally {
            scope.cancel()
        }
    }
}
