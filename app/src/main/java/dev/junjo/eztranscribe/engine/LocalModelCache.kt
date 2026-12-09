package dev.junjo.eztranscribe.engine

import android.content.ComponentCallbacks2
import android.util.Log
import dev.junjo.eztranscribe.transcribe.TranscribeNative
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Holds at most one loaded Cohere Transcribe 2 model (Nano or 2B), freeing it after [IDLE_MS]
 * unused or immediately on system memory pressure ([onTrimMemory]). Sharing one cache and mutex
 * ensures rapid back-to-back voice notes reuse the warm model with zero reload while switching
 * between Nano (528 MB) and 2B (2.35 GB) never keeps two native models mapped at once.
 */
internal object LocalModelCache {

    private const val TAG = "LocalModelCache"
    internal const val IDLE_MS = 5 * 60_000L

    private val cache = ModelHandleCache(
        idleMs = IDLE_MS,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        ioDispatcher = Dispatchers.IO,
        load = { path -> TranscribeNative.load(path) },
        free = { handle -> TranscribeNative.free(handle) },
        onUnload = { path, reason ->
            Log.i(TAG, "unloaded ${File(path).name}: $reason")
        },
    )

    suspend fun <T> withCohere(file: File, block: suspend (handle: Long) -> T): T =
        cache.withLoaded(file, block)

    /**
     * Releases an idle model when Android reports memory pressure, while deliberately ignoring
     * [ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN]: switching back to WhatsApp to share the next
     * voice note hides our UI, and keeping the model warm across that hop is the whole point.
     */
    fun onTrimMemory(level: Int) {
        if (shouldUnloadOnTrim(level)) {
            cache.releaseIfIdle()
        }
    }

    fun releaseIfIdle() {
        cache.releaseIfIdle()
    }

    @Suppress("DEPRECATION")
    internal fun shouldUnloadOnTrim(level: Int): Boolean =
        level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
}

/**
 * Pure-Kotlin core behind [LocalModelCache], separated so idle expiry, model switching and
 * memory-pressure eviction can be verified in JVM unit tests without loading JNI libraries.
 */
internal class ModelHandleCache(
    private val idleMs: Long,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val load: (String) -> Long,
    private val free: (Long) -> Unit,
    private val onUnload: (String, String) -> Unit = { _, _ -> },
) {
    private class Loaded(val path: String, val handle: Long)

    private val mutex = Mutex()
    private val activeOrWaiting = AtomicInteger(0)
    private val trimPending = AtomicBoolean(false)
    private var loaded: Loaded? = null
    private var releaseJob: Job? = null

    suspend fun <T> withLoaded(file: File, block: suspend (handle: Long) -> T): T {
        activeOrWaiting.incrementAndGet()
        var entered = false
        try {
            return mutex.withLock {
                entered = true
                releaseJob?.cancel()
                releaseJob = null
                trimPending.set(false)
                try {
                    block(handleFor(file))
                } finally {
                    val remaining = activeOrWaiting.decrementAndGet()
                    if (remaining == 0) {
                        if (trimPending.getAndSet(false)) {
                            unload("memory pressure")
                        } else if (loaded != null) {
                            scheduleRelease()
                        }
                    }
                }
            }
        } finally {
            if (!entered) {
                val remaining = activeOrWaiting.decrementAndGet()
                if (remaining == 0 && trimPending.get()) {
                    launchTrimCleanup()
                }
            }
        }
    }

    /**
     * Frees the cached model immediately if idle, or as soon as the current run finishes if busy.
     * Safe to call from the main thread: native teardown always runs on [scope].
     */
    fun releaseIfIdle() {
        if (!trimPending.compareAndSet(false, true)) return
        launchTrimCleanup()
    }

    private fun launchTrimCleanup() {
        scope.launch {
            mutex.withLock {
                if (activeOrWaiting.get() == 0 && trimPending.getAndSet(false)) {
                    releaseJob?.cancel()
                    releaseJob = null
                    unload("memory pressure")
                }
            }
        }
    }

    private fun scheduleRelease() {
        releaseJob?.cancel()
        releaseJob = scope.launch {
            delay(idleMs)
            mutex.withLock {
                if (activeOrWaiting.get() == 0) {
                    unload("idle timeout")
                }
            }
        }
    }

    private suspend fun handleFor(file: File): Long {
        loaded?.takeIf { it.path == file.path }?.let { return it.handle }
        unload("switching model")
        val handle = withContext(ioDispatcher) { load(file.path) }
        if (handle == 0L) throw EngineUnavailableException("could not load ${file.name}; it may be damaged")
        loaded = Loaded(file.path, handle)
        return handle
    }

    private suspend fun unload(reason: String) {
        val current = loaded ?: return
        loaded = null
        withContext(NonCancellable + ioDispatcher) {
            free(current.handle)
        }
        onUnload(current.path, reason)
    }
}
