package dev.junjo.eztranscribe.engine

import android.content.Context
import dev.junjo.eztranscribe.transcribe.TranscribeNative
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Cohere Transcribe 2 (Nano 456M or full 2.1B) on the CPU via `handy-computer/transcribe.cpp`.
 * Weights are memory-mapped read-only from the GGUF file so Android treats them as clean
 * file-backed cache rather than anonymous app RAM. Long notes (>35 s) are split at quiet energy
 * valleys in `transcribe_jni.cpp` so live progress, partial text and 10 ms word timestamps stream
 * piece by piece.
 */
class CohereEngine(
    context: Context,
    private val model: ModelFile,
    override val id: String,
    private val threads: Int,
    private val decodeThreads: Int = threads,
    private val language: TranscriptionLanguage = TranscriptionLanguage.DEFAULT,
    private val cleanStyle: Boolean = true,
) : TranscriptionEngine {

    private val store = ModelStore(context)
    private var modelFile: File? = null

    override suspend fun prepare(onProgress: (PrepareProgress) -> Unit) {
        val file = store.ensure(model, onProgress).also { modelFile = it }
        onProgress(PrepareProgress("Loading the ${model.label}", null))
        LocalModelCache.withCohere(file) { }
    }

    override suspend fun transcribe(
        pcm: FloatArray,
        sampleRate: Int,
        onProgress: (TranscriptionProgress) -> Unit,
    ): TranscriptionResult {
        require(sampleRate == SAMPLE_RATE) { "Cohere Transcribe 2 takes $SAMPLE_RATE Hz audio, got $sampleRate Hz" }
        val file = checkNotNull(modelFile) { "prepare() must run before transcribe()" }
        val started = System.nanoTime()
        return LocalModelCache.withCohere(file) { handle ->
            run(handle, pcm, onProgress)
        }.copy(wallMs = (System.nanoTime() - started) / 1_000_000)
    }

    private suspend fun run(
        handle: Long,
        pcm: FloatArray,
        report: (TranscriptionProgress) -> Unit,
    ): TranscriptionResult = coroutineScope {
        val separator = if (language == TranscriptionLanguage.CHINESE || language == TranscriptionLanguage.JAPANESE) "" else " "
        val segments = mutableListOf<String>()
        var fraction = 0f
        val listener = object : TranscribeNative.Listener {
            override fun onProgress(percent: Int) {
                fraction = (percent / 100f).coerceIn(0f, 1f)
                report(TranscriptionProgress(fraction, segments.joinToString(separator).ifEmpty { null }))
            }

            override fun onSegment(utf8: ByteArray) {
                String(utf8, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }?.let(segments::add)
                report(TranscriptionProgress(fraction, segments.joinToString(separator).ifEmpty { null }))
            }
        }

        val watcher = launch {
            try {
                awaitCancellation()
            } finally {
                TranscribeNative.requestAbort(handle)
            }
        }
        val langArg = if (language.isAuto) null else language.code
        val result = withContext(Dispatchers.IO) {
            TranscribeNative.transcribe(
                handle = handle,
                pcm = pcm,
                threads = threads,
                decodeThreads = decodeThreads,
                language = langArg,
                cleanStyle = cleanStyle,
                wordTimestamps = true,
                listener = listener,
            )
        }
        watcher.cancel()
        when (result) {
            0 -> Unit
            TranscribeNative.ABORTED -> throw TranscriptionException("transcribe.cpp stopped after a callback failed")
            else -> throw TranscriptionException("transcribe.cpp failed with code $result")
        }
        collect(handle)
    }

    private fun collect(handle: Long): TranscriptionResult {
        val text = String(TranscribeNative.fullText(handle), Charsets.UTF_8).trim()
        val count = TranscribeNative.wordCount(handle)
        val words = ArrayList<WordTimestamp>(count)
        for (i in 0 until count) {
            val word = String(TranscribeNative.wordText(handle, i), Charsets.UTF_8)
            words.add(
                WordTimestamp(
                    text = word,
                    startMs = TranscribeNative.wordStartMs(handle, i),
                    endMs = TranscribeNative.wordEndMs(handle, i),
                ),
            )
        }
        return TranscriptionResult(
            text = text,
            wallMs = 0,
            avgLogProb = null,
            noSpeechProb = null,
            words = words,
        )
    }

    companion object {
        const val SAMPLE_RATE = 16_000

        /** Whether [model] is on the phone and verified. */
        fun isReady(context: Context, model: ModelFile): Boolean = ModelStore(context).isReady(model)
    }
}
