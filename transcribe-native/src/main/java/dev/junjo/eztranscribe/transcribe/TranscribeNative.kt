package dev.junjo.eztranscribe.transcribe

/**
 * The JNI surface of `transcribe_jni.cpp` (wrapping `handy-computer/transcribe.cpp`).
 * Kept in its own library module (`libtranscribe_cohere.so`) with hidden symbol visibility so its
 * vendored `ggml` stays completely isolated from `:app`'s `whisper.cpp`.
 */
object TranscribeNative {

    init {
        System.loadLibrary("transcribe_cohere")
    }

    /** Returned by [transcribe] when [requestAbort] stopped it. */
    const val ABORTED = -1000

    /** Called back on the thread that called [transcribe], once per completed chunk. */
    interface Listener {
        fun onProgress(percent: Int)

        /** One completed chunk's trimmed text, as UTF-8 bytes. */
        fun onSegment(utf8: ByteArray)
    }

    /** 0 when the model could not be loaded. */
    external fun load(modelPath: String): Long

    external fun free(handle: Long)

    /** Safe from any thread; [transcribe] returns [ABORTED] at the next token/chunk boundary. */
    external fun requestAbort(handle: Long)

    /**
     * Blocks until done. Returns 0 on success, [ABORTED] on cancellation, or a `transcribe_status`
     * error code otherwise. [language] may be `"auto"` or null for auto-detection, or a supported
     * 2-letter BCP-47 code (e.g. `"it"`).
     */
    external fun transcribe(
        handle: Long,
        pcm: FloatArray,
        threads: Int,
        language: String?,
        cleanStyle: Boolean,
        wordTimestamps: Boolean,
        listener: Listener?,
    ): Int

    // Results of the last transcribe() on this handle.
    external fun fullText(handle: Long): ByteArray
    external fun wordCount(handle: Long): Int
    external fun wordText(handle: Long, index: Int): ByteArray
    external fun wordStartMs(handle: Long, index: Int): Long
    external fun wordEndMs(handle: Long, index: Int): Long

    /** `{load_ms, mel_ms, encode_ms, decode_ms}` of the last run. */
    external fun timingsMs(handle: Long): FloatArray

    external fun modelInfo(handle: Long): String
}
