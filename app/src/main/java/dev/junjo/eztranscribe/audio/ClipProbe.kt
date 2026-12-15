package dev.junjo.eztranscribe.audio

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import dev.junjo.eztranscribe.share.SharedClip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID

/** Result of probing one shared URI, plus a session-local copy for `content://` shares. */
data class ProbedClip(
    val clip: SharedClip,
    val stagedFile: File? = null,
)

/** Reads name, size, container and audio format off a shared clip without decoding it. */
class ClipProbe(private val context: Context) {

    suspend fun probe(uri: Uri, intentMime: String?, stageDir: File? = null): ProbedClip = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val (name, querySize) = queryNameAndSize(uri)
        val declaredMime = runCatching { resolver.getType(uri) }.getOrNull() ?: intentMime

        val staged = if (stageDir != null && uri.scheme == ContentResolver.SCHEME_CONTENT) {
            stageContent(uri, stageDir)
        } else {
            null
        }

        val size: Long?
        val header: HeaderResult
        val trackUri: Uri
        val stagedFile: File?
        when (staged) {
            is StageOutcome.Staged -> {
                size = querySize ?: staged.sizeBytes
                header = HeaderResult(bytes = staged.header)
                trackUri = Uri.fromFile(staged.file)
                stagedFile = staged.file
            }
            is StageOutcome.SourceFailed -> {
                size = querySize ?: descriptorLength(uri)
                header = HeaderResult(error = staged.error)
                trackUri = uri
                stagedFile = null
            }
            StageOutcome.CacheFailed, null -> {
                size = querySize ?: descriptorLength(uri)
                header = readHeader(uri)
                trackUri = uri
                stagedFile = null
            }
        }
        val track = readAudioTrack(trackUri)

        ProbedClip(
            clip = SharedClip(
                uri = uri,
                displayName = name,
                declaredMime = declaredMime,
                container = header.bytes?.let(ContainerSniffer::sniff),
                readError = header.error,
                sizeBytes = size,
                durationMs = track.info?.durationMs,
                sampleRateHz = track.info?.sampleRateHz,
                channelCount = track.info?.channelCount,
                trackMime = track.info?.mime,
                extractorError = track.error,
            ),
            stagedFile = stagedFile,
        )
    }

    /**
     * Copies a `content://` share into app-private cache while the launching Activity still holds
     * the sender's temporary URI read permission. If the user hits Back to return to WhatsApp for
     * the next note, Android destroys the Activity and revokes that grant; decoding from the staged
     * copy keeps earlier clips working for the rest of the session.
     */
    private fun stageContent(uri: Uri, stageDir: File): StageOutcome {
        val stream = try {
            context.contentResolver.openInputStream(uri)
        } catch (e: Exception) {
            Log.w(TAG, "could not open $uri", e)
            return StageOutcome.SourceFailed(describe(e))
        } ?: return StageOutcome.SourceFailed("the provider returned no stream")

        val dest = File(stageDir, "${UUID.randomUUID()}.bin")
        return stream.use { input ->
            stageStream(input, dest).also { outcome ->
                if (outcome is StageOutcome.CacheFailed) {
                    Log.w(TAG, "could not cache $uri locally; reading from provider directly")
                }
            }
        }
    }

    private fun queryNameAndSize(uri: Uri): Pair<String, Long?> {
        val fallbackName = uri.lastPathSegment ?: "shared clip"
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        try {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameAt = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeAt = cursor.getColumnIndex(OpenableColumns.SIZE)
                    val name = if (nameAt >= 0 && !cursor.isNull(nameAt)) cursor.getString(nameAt) else null
                    val size = if (sizeAt >= 0 && !cursor.isNull(sizeAt)) cursor.getLong(sizeAt) else null
                    return (name ?: fallbackName) to size
                }
            }
        } catch (e: Exception) {
            // Not fatal: a file: URI has no such columns, and some providers refuse the query.
            Log.d(TAG, "no openable columns for $uri", e)
        }
        return fallbackName to null
    }

    /** For providers that omit SIZE, and for file: URIs, which have no openable columns at all. */
    private fun descriptorLength(uri: Uri): Long? = try {
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
            descriptor.length.takeIf { it != AssetFileDescriptor.UNKNOWN_LENGTH }
        }
    } catch (e: Exception) {
        Log.d(TAG, "no descriptor length for $uri", e)
        null
    }

    private fun readHeader(uri: Uri): HeaderResult = try {
        val stream = context.contentResolver.openInputStream(uri)
        if (stream == null) {
            HeaderResult(error = "the provider returned no stream")
        } else {
            stream.use { input ->
                val buffer = ByteArray(ContainerSniffer.HEADER_BYTES)
                var filled = 0
                while (filled < buffer.size) {
                    val read = input.read(buffer, filled, buffer.size - filled)
                    if (read < 0) break
                    filled += read
                }
                if (filled == 0) {
                    HeaderResult(error = "the file is empty")
                } else {
                    HeaderResult(bytes = buffer.copyOf(filled))
                }
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "could not read the header of $uri", e)
        HeaderResult(error = describe(e))
    }

    private fun readAudioTrack(uri: Uri): TrackResult {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            val index = (0 until extractor.trackCount).firstOrNull { track ->
                extractor.getTrackFormat(track).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("audio/") == true
            } ?: return TrackResult(error = "no audio track in the file")

            val format = extractor.getTrackFormat(index)
            TrackResult(
                info = TrackInfo(
                    mime = format.getString(MediaFormat.KEY_MIME),
                    durationMs = format.longOrNull(MediaFormat.KEY_DURATION)?.div(1000),
                    sampleRateHz = format.intOrNull(MediaFormat.KEY_SAMPLE_RATE),
                    channelCount = format.intOrNull(MediaFormat.KEY_CHANNEL_COUNT),
                ),
            )
        } catch (e: Exception) {
            Log.w(TAG, "could not read the audio format of $uri", e)
            TrackResult(error = describe(e))
        } finally {
            extractor.release()
        }
    }

    private class HeaderResult(
        val bytes: ByteArray? = null,
        val error: String? = null,
    )

    private data class TrackInfo(
        val mime: String?,
        val durationMs: Long?,
        val sampleRateHz: Int?,
        val channelCount: Int?,
    )

    private data class TrackResult(
        val info: TrackInfo? = null,
        val error: String? = null,
    )

    internal sealed interface StageOutcome {
        class Staged(val file: File, val sizeBytes: Long, val header: ByteArray) : StageOutcome
        data class SourceFailed(val error: String) : StageOutcome
        data object CacheFailed : StageOutcome
    }

    internal companion object {
        private const val TAG = "ClipProbe"
        private const val COPY_BUFFER_BYTES = 8 * 1024

        /** Exception messages are often null, and the class name alone is the useful part then. */
        internal fun describe(e: Exception): String {
            val message = e.message?.takeIf { it.isNotBlank() }
            return if (message == null) e.javaClass.simpleName else "${e.javaClass.simpleName}: $message"
        }

        /**
         * Copies [input] to [dest], capturing the first [ContainerSniffer.HEADER_BYTES] bytes for
         * container sniffing in the same pass. Source read failures and local cache write failures
         * are kept separate so a full cache never hides a readable share.
         */
        internal fun stageStream(input: InputStream, dest: File): StageOutcome {
            val out = try {
                dest.parentFile?.mkdirs()
                BufferedOutputStream(dest.outputStream())
            } catch (_: Exception) {
                dest.delete()
                return StageOutcome.CacheFailed
            }

            val buffer = ByteArray(COPY_BUFFER_BYTES)
            val header = ByteArray(ContainerSniffer.HEADER_BYTES)
            var headerLen = 0
            var totalBytes = 0L

            try {
                while (true) {
                    val read = try {
                        input.read(buffer)
                    } catch (e: Exception) {
                        runCatching { out.close() }
                        dest.delete()
                        return StageOutcome.SourceFailed(describe(e))
                    }
                    if (read < 0) break
                    if (read == 0) continue

                    if (headerLen < header.size) {
                        val take = minOf(read, header.size - headerLen)
                        buffer.copyInto(header, destinationOffset = headerLen, startIndex = 0, endIndex = take)
                        headerLen += take
                    }
                    totalBytes += read
                    try {
                        out.write(buffer, 0, read)
                    } catch (_: Exception) {
                        runCatching { out.close() }
                        dest.delete()
                        return StageOutcome.CacheFailed
                    }
                }
                try {
                    out.close()
                } catch (_: Exception) {
                    dest.delete()
                    return StageOutcome.CacheFailed
                }
            } catch (t: Throwable) {
                runCatching { out.close() }
                dest.delete()
                throw t
            }

            if (totalBytes == 0L) {
                dest.delete()
                return StageOutcome.SourceFailed("the file is empty")
            }
            return StageOutcome.Staged(dest, totalBytes, header.copyOf(headerLen))
        }

        /** Deletes staged cache folders from earlier runs without touching [keepSessionName]. */
        internal fun pruneOtherSessions(sharedDir: File, keepSessionName: String) {
            sharedDir.listFiles()?.forEach { entry ->
                if (entry.name != keepSessionName) entry.deleteRecursively()
            }
        }
    }
}

private fun MediaFormat.intOrNull(key: String): Int? = if (containsKey(key)) getInteger(key) else null

private fun MediaFormat.longOrNull(key: String): Long? = if (containsKey(key)) getLong(key) else null
