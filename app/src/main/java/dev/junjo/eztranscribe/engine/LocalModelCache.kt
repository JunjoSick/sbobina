package dev.junjo.eztranscribe.engine

import dev.junjo.eztranscribe.transcribe.TranscribeNative
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Holds at most one loaded on-device model across both Whisper and Cohere Transcribe 2, freeing it
 * after [IDLE_MS] unused. Sharing one cache and mutex ensures switching between Whisper (874 MB),
 * Cohere Nano (528 MB) and Cohere 2B (2.35 GB) never keeps two native models mapped at once and
 * never deadlocks across engines.
 */
internal object LocalModelCache {

    private const val IDLE_MS = 3 * 60_000L

    private enum class Backend { WHISPER, COHERE }

    private class Loaded(val backend: Backend, val path: String, val handle: Long)

    private val mutex = Mutex()
    private var loaded: Loaded? = null
    private var releaseJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun <T> withWhisper(file: File, block: suspend (handle: Long) -> T): T =
        withLoaded(Backend.WHISPER, file, block)

    suspend fun <T> withCohere(file: File, block: suspend (handle: Long) -> T): T =
        withLoaded(Backend.COHERE, file, block)

    private suspend fun <T> withLoaded(backend: Backend, file: File, block: suspend (handle: Long) -> T): T =
        mutex.withLock {
            releaseJob?.cancel()
            try {
                block(handleFor(backend, file))
            } finally {
                releaseJob = scope.launch {
                    delay(IDLE_MS)
                    mutex.withLock { unload() }
                }
            }
        }

    private suspend fun handleFor(backend: Backend, file: File): Long {
        loaded?.takeIf { it.backend == backend && it.path == file.path }?.let { return it.handle }
        unload()
        val handle = withContext(Dispatchers.IO) {
            when (backend) {
                Backend.WHISPER -> WhisperNative.load(file.path)
                Backend.COHERE -> TranscribeNative.load(file.path)
            }
        }
        if (handle == 0L) throw EngineUnavailableException("could not load ${file.name}; it may be damaged")
        loaded = Loaded(backend, file.path, handle)
        return handle
    }

    private fun unload() {
        loaded?.let {
            when (it.backend) {
                Backend.WHISPER -> WhisperNative.free(it.handle)
                Backend.COHERE -> TranscribeNative.free(it.handle)
            }
        }
        loaded = null
    }
}
