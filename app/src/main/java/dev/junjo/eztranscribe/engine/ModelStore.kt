package dev.junjo.eztranscribe.engine

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** A file the app downloads once and trusts only after its SHA-256 matches. */
data class ModelFile(
    val fileName: String,
    val url: String,
    val bytes: Long,
    val sha256: String,
    /** For the screen: "Downloading the <label>". */
    val label: String,
)

object Models {
    private const val COHERE2_NANO_REPO = "https://huggingface.co/handy-computer/cohere-transcribe-2.0-nano-gguf/resolve/main"
    private const val COHERE2_2B_REPO = "https://huggingface.co/handy-computer/cohere-transcribe-2.0-gguf/resolve/main"

    // Sizes and SHA-256 from Hugging Face's own LFS metadata for these files.
    val COHERE2_NANO_Q8 = ModelFile(
        fileName = "cohere-transcribe-2.0-nano-Q8_0.gguf",
        url = "$COHERE2_NANO_REPO/cohere-transcribe-2.0-nano-Q8_0.gguf",
        bytes = 527_797_280L,
        sha256 = "2afb16bce03e75f2c25aefc3dbc0eaba8734a98a6ddb3bba50147d6b6fcbcd89",
        label = "Cohere 2 Nano model",
    )
    val COHERE2_2B_Q8 = ModelFile(
        fileName = "cohere-transcribe-2.0-Q8_0.gguf",
        url = "$COHERE2_2B_REPO/cohere-transcribe-2.0-Q8_0.gguf",
        bytes = 2_352_361_856L,
        sha256 = "5541edf296d1c2eac72aa299d653ad750dc1161c8986e1a3df560c3f1507d9ca",
        label = "Cohere 2 (2B) model",
    )

    val ALL = listOf(COHERE2_NANO_Q8, COHERE2_2B_Q8)

    /** The inactive local model to remove when swapping between Nano and 2B on disk. */
    fun other(model: ModelFile): ModelFile =
        if (model == COHERE2_2B_Q8) COHERE2_NANO_Q8 else COHERE2_2B_Q8
}

/**
 * Keeps model files in app-private storage. Downloads resume where they stopped: large files from
 * Hugging Face's CDN can drop mid-transfer, and starting a multi-hundred-megabyte download over
 * each time would make the first run unbearable.
 */
class ModelStore internal constructor(private val dir: File) {

    constructor(context: Context) : this(File(context.filesDir, "models"))

    /**
     * Deletes anything in the models folder not owned by [keep], such as Whisper and Silero VAD
     * left behind by earlier versions or the inactive Cohere 2 model after a swap.
     */
    fun removeUnused(keep: Collection<ModelFile> = Models.ALL): Long {
        val owned = keep.flatMap { listOf(it.fileName, it.fileName + ".verified", it.fileName + ".part") }.toSet()
        var freed = 0L
        dir.listFiles()?.filter { it.name !in owned }?.forEach { file ->
            val size = file.length()
            if (file.delete()) freed += size
        }
        return freed
    }

    /** Deletes [model]'s weights, verification marker and any partial download. */
    fun delete(model: ModelFile): Long {
        var freed = 0L
        for (name in listOf(model.fileName, model.fileName + ".verified", model.fileName + ".part")) {
            val file = File(dir, name)
            val size = file.length()
            if (file.delete()) freed += size
        }
        return freed
    }

    /** Whether downloading [model] would fail the free-space check without freeing space first. */
    fun needsSpaceToDownload(model: ModelFile): Boolean {
        dir.mkdirs()
        val part = File(dir, model.fileName + ".part")
        val needed = (model.bytes - part.length()).coerceAtLeast(0L)
        return dir.usableSpace < needed + FREE_SPACE_MARGIN
    }

    /** Downloaded and verified already: [ensure] would return at once, without network or hashing. */
    fun isReady(model: ModelFile): Boolean =
        File(dir, model.fileName).length() == model.bytes && File(dir, model.fileName + ".verified").exists()

    /** The verified file, downloading and checking it first when needed. */
    suspend fun ensure(model: ModelFile, onProgress: (PrepareProgress) -> Unit): File = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val file = File(dir, model.fileName)
        val marker = File(dir, model.fileName + ".verified")

        if (file.length() == model.bytes && marker.exists()) return@withContext file
        // Present but never checked, for example pushed by a developer: check it once.
        if (file.length() == model.bytes && sha256(file, model, onProgress) == model.sha256) {
            marker.writeText(model.sha256)
            return@withContext file
        }
        file.delete()
        marker.delete()

        val part = File(dir, model.fileName + ".part")
        download(model, part, onProgress)
        if (sha256(part, model, onProgress) != model.sha256) {
            part.delete()
            throw EngineUnavailableException("the downloaded ${model.label} was damaged; try again")
        }
        if (!part.renameTo(file)) throw IOException("could not move ${part.name} into place")
        marker.writeText(model.sha256)
        file
    }

    private suspend fun download(model: ModelFile, part: File, onProgress: (PrepareProgress) -> Unit) {
        val needed = model.bytes - part.length()
        if (dir.usableSpace < needed + FREE_SPACE_MARGIN) {
            throw EngineUnavailableException(
                "not enough free space for the ${model.label}: it needs ${needed / MB} MB, ${dir.usableSpace / MB} MB are free",
            )
        }

        // Every pass that leaves the file short counts, whether it threw or the server simply
        // closed early: a connection that keeps ending cleanly must not loop forever.
        var attempt = 0
        var lastError: IOException? = null
        while (part.length() < model.bytes) {
            currentCoroutineContext().ensureActive()
            try {
                fetchFrom(part.length(), model, part, onProgress)
            } catch (e: IOException) {
                lastError = e
                Log.w(TAG, "download of ${model.fileName} stopped at ${part.length()} bytes", e)
            }
            if (part.length() >= model.bytes) break
            if (++attempt >= MAX_ATTEMPTS) {
                throw EngineUnavailableException(
                    "the ${model.label} download kept failing: ${lastError?.message ?: "the connection kept closing early"}",
                )
            }
            delay(RETRY_DELAY_MS)
        }
    }

    /** Appends to [part] from byte [offset], or starts over when the server ignores the range. */
    private suspend fun fetchFrom(offset: Long, model: ModelFile, part: File, onProgress: (PrepareProgress) -> Unit) {
        val connection = (URL(model.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            if (offset > 0) setRequestProperty("Range", "bytes=$offset-")
        }
        try {
            val append = when (connection.responseCode) {
                HttpURLConnection.HTTP_PARTIAL -> true
                HttpURLConnection.HTTP_OK -> false
                else -> throw IOException("HTTP ${connection.responseCode} for ${model.fileName}")
            }
            connection.inputStream.use { input ->
                FileOutputStream(part, append).use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    var written = if (append) offset else 0L
                    var lastReport = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        written += read
                        val now = System.nanoTime()
                        if (now - lastReport > PROGRESS_INTERVAL_NANOS) {
                            lastReport = now
                            onProgress(
                                PrepareProgress(
                                    "Downloading the ${model.label}: ${written / MB} of ${model.bytes / MB} MB",
                                    written.toFloat() / model.bytes,
                                ),
                            )
                        }
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun sha256(file: File, model: ModelFile, onProgress: (PrepareProgress) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        var done = 0L
        var lastReport = 0L
        file.inputStream().use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
                done += read
                val now = System.nanoTime()
                if (now - lastReport > PROGRESS_INTERVAL_NANOS) {
                    lastReport = now
                    onProgress(PrepareProgress("Checking the ${model.label}", done.toFloat() / file.length()))
                }
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val TAG = "ModelStore"
        const val MB = 1_000_000L
        const val BUFFER_BYTES = 1 shl 20
        const val FREE_SPACE_MARGIN = 200 * MB
        const val MAX_ATTEMPTS = 20
        const val RETRY_DELAY_MS = 2_000L
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 30_000
        const val PROGRESS_INTERVAL_NANOS = 250_000_000L
    }
}
