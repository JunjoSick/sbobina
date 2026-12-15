package dev.junjo.eztranscribe.ui

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import dev.junjo.eztranscribe.ForegroundWork
import dev.junjo.eztranscribe.TranscriptionService
import dev.junjo.eztranscribe.audio.AudioDecoder
import dev.junjo.eztranscribe.audio.ClipProbe
import dev.junjo.eztranscribe.audio.DecodedAudio
import dev.junjo.eztranscribe.audio.WavWriter
import dev.junjo.eztranscribe.engine.AndroidSpeechEngine
import dev.junjo.eztranscribe.engine.CloudCheckException
import dev.junjo.eztranscribe.engine.CloudEngine
import dev.junjo.eztranscribe.engine.CloudModel
import dev.junjo.eztranscribe.engine.CloudProvider
import dev.junjo.eztranscribe.engine.CloudSettingsStore
import dev.junjo.eztranscribe.engine.CohereEngine
import dev.junjo.eztranscribe.engine.LocalModelCache
import dev.junjo.eztranscribe.engine.ModelFile
import dev.junjo.eztranscribe.engine.ModelStore
import dev.junjo.eztranscribe.engine.Models
import dev.junjo.eztranscribe.engine.TranscriptionEngine
import dev.junjo.eztranscribe.engine.TranscriptionLanguage
import dev.junjo.eztranscribe.history.HistoryEntry
import dev.junjo.eztranscribe.history.HistoryStore
import dev.junjo.eztranscribe.share.ShareIntake
import dev.junjo.eztranscribe.share.SharedClip
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/**
 * The engines a note can be transcribed with. Cohere Transcribe 2 runs locally on the phone (Nano
 * by default, or 2B when Extra quality is enabled in Settings); Android's recognizer is the
 * fallback, both automatic (when the local model cannot run) and on request.
 */
enum class EngineChoice(
    val id: String,
    val localModel: ModelFile?,
    val label: String,
) {
    COHERE2_NANO("cohere2-nano", Models.COHERE2_NANO_Q8, label = "Cohere 2 Nano"),
    COHERE2_2B("cohere2-2b", Models.COHERE2_2B_Q8, label = "Cohere 2 (2B)"),
    CLOUD("cloud", null, label = "Cloud"),
    ANDROID_SR("android-sr", null, label = "Android's recognizer"),
    ;

    val isLocalModel: Boolean get() = localModel != null
}

/** A local model fetched in the background while android-sr covers for it. */
data class ModelDownload(
    val modelLabel: String,
    val activity: String,
    val fraction: Float?,
    val failed: Boolean = false,
)

/** What the cloud settings dialog shows. The key itself never enters UI state. */
data class CloudSummary(val provider: CloudProvider, val model: String, val hasKey: Boolean)

/** The models an API key offers, fetched when the key is entered or the model is changed. */
sealed interface CloudModels {
    data object Loading : CloudModels
    data class Loaded(val provider: CloudProvider, val models: List<CloudModel>) : CloudModels
    data class Failed(val message: String) : CloudModels
}

data class IntakeState(
    val clips: List<SharedClip> = emptyList(),
    val probing: Int = 0,
    /** Incremented when a share intent arrives so an already-open screen returns to the notes list. */
    val shareEvent: Int = 0,
    /** URI string carried by the latest share event, so re-sharing an existing clip can focus it. */
    val focusedUri: String? = null,
    /** Keyed by the clip's URI string. */
    val decodes: Map<String, DecodeState> = emptyMap(),
    /** The URI string of the clip whose decoded WAV is playing, if any. */
    val playing: String? = null,
    val engine: EngineChoice = EngineChoice.COHERE2_NANO,
    /** Which on-device model the primary "Local" button runs (Nano by default, or 2B). */
    val localEngine: EngineChoice = EngineChoice.COHERE2_NANO,
    /** Keyed by [transcriptKey], so one note keeps a transcript per engine for comparison. */
    val transcripts: Map<String, TranscribeState> = emptyMap(),
    val modelDownload: ModelDownload? = null,
    val cloud: CloudSummary? = null,
    val cloudModels: CloudModels? = null,
    /** Per clip URI, the engine of the newest run, which is the version its card shows first. */
    val lastRun: Map<String, EngineChoice> = emptyMap(),
    /** Every transcript kept on the phone, newest first, including this session's. */
    val history: List<HistoryEntry> = emptyList(),
    /** Language hint for all engines ("auto" for automatic detection; Italian by default). */
    val language: TranscriptionLanguage = TranscriptionLanguage.DEFAULT,
    /**
     * Clean vs verbatim transcript style for Cohere Transcribe 2. Clean removes fillers,
     * repetitions and false starts; verbatim keeps them as spoken.
     */
    val cleanTranscripts: Boolean = true,
    /**
     * Swear words as said rather than masked, for engines that mask and can be told not to:
     * Android's recognizer, and Azure behind OpenRouter's Microsoft models. On by default.
     */
    val showProfanity: Boolean = true,
) {
    val extraQualityModel: Boolean get() = localEngine == EngineChoice.COHERE2_2B
}

fun transcriptKey(clip: SharedClip, engine: EngineChoice) = "${clip.uri}#${engine.id}"

sealed interface TranscribeState {

    enum class Stage { Decoding, Preparing, Transcribing }

    /** Enough to show which stage is running and how far it has got, so it never looks stuck. */
    data class Running(
        val stage: Stage,
        /** Null while a step cannot say how far it is, such as loading a model. */
        val fraction: Float? = null,
        /** What preparing is doing right now: downloading, checking or loading a model. */
        val detail: String? = null,
        val partialText: String? = null,
        /** [SystemClock.elapsedRealtime] when transcribing began, for elapsed and remaining time. */
        val transcribingSince: Long? = null,
        val audioMs: Long? = null,
    ) : TranscribeState

    data class Done(
        val engineId: String,
        val settings: String,
        val text: String,
        val prepareMs: Long,
        val wallMs: Long,
        val audioMs: Long,
        /** Set when another engine stood in for the one chosen, saying why. */
        val note: String? = null,
    ) : TranscribeState {
        /** Processing time over audio time; below 1 is faster than real time. */
        val realTimeFactor: Double get() = wallMs.toDouble() / audioMs
    }

    data class Failed(val engineId: String, val message: String) : TranscribeState
}

sealed interface DecodeState {
    data class Running(val fraction: Float = 0f) : DecodeState
    data class Done(val summary: DecodeSummary) : DecodeState
    data class Failed(val message: String) : DecodeState
}

/** What the screen shows about a finished decode; the samples themselves stay out of UI state. */
data class DecodeSummary(
    val sampleRate: Int,
    val sourceRate: Int,
    val sourceChannels: Int,
    val codecMime: String,
    val durationMs: Long,
    val peak: Float,
    val decodeMs: Long,
    val resampleMs: Long,
    val wavFile: File,
)

/**
 * Owns every note, decode and transcription for the life of the process rather than of a screen.
 * A transcription keeps going when the screen goes away, and any screen opened later, from the
 * launcher or from the progress notification, shows the same notes.
 *
 * Holding state costs nothing; the battery cost is the work itself. The foreground service that
 * stops Android freezing the app in the background runs only while a transcription, or a model
 * download one asked for, is under way, and stops the moment the last one ends.
 */
class TranscriptionHub private constructor(private val application: Application) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Screens currently on display; a finished transcription notifies only when this is 0. */
    private var visibleScreens = 0

    private val probe = ClipProbe(application)
    private val decoder = AudioDecoder(application)
    private val cloudStore = CloudSettingsStore(application)
    private val transcriptPrefs = application.getSharedPreferences("transcripts", Context.MODE_PRIVATE)
    private var modelDownloadJob: Job? = null
    private val historyStore = HistoryStore(application)
    private val historyLock = Mutex()

    /** Decoded WAVs for playback: a cache, emptied at each start, since the audio is private. */
    private val decodedDir = File(application.cacheDir, "decoded")

    /** Local copies of shared `content://` clips for this session; previous sessions are wiped at start. */
    private val sharedDir = File(application.cacheDir, "shared")
    private val sessionId = UUID.randomUUID().toString()
    private val sessionSharedDir = File(sharedDir, sessionId)
    private val stagedFiles = mutableMapOf<String, File>()

    /** Decoded PCM, kept out of UI state; three minutes of 16 kHz audio is about 11 MB. */
    private val decodedAudio = mutableMapOf<String, DecodedAudio>()
    private val _state = MutableStateFlow(IntakeState())
    val state: StateFlow<IntakeState> = _state.asStateFlow()

    /** Keeps a rotation, which replays the launch intent, from probing the same clip twice. */
    private val handled = mutableSetOf<String>()
    private var player: MediaPlayer? = null

    /**
     * How fast android-sr is fed. It is a live-audio recognizer: fed much faster than real time it
     * silently skips speech, so the default stays at the fastest speed measured to be complete.
     */
    private var feedSpeed = DEFAULT_FEED_SPEED

    /** On-device encoder threads: one per fast core on Tensor G5. */
    private var localThreads = DEFAULT_LOCAL_THREADS
    /** Optional debug override for autoregressive decoder threads; null uses the model default. */
    private var decodeThreadsOverride: Int? = null
    private val debuggable = application.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    /** True when a debug bench intent picked the engine, so we leave both models intact on disk. */
    private var debugEngineOverride = false

    init {
        publishCloudSummary()
        val extraQuality = if (transcriptPrefs.contains(PREF_EXTRA_QUALITY)) {
            transcriptPrefs.getBoolean(PREF_EXTRA_QUALITY, false)
        } else {
            transcriptPrefs.getString(PREF_LOCAL_ENGINE, null) == EngineChoice.COHERE2_2B.id
        }
        val savedLocal = if (extraQuality) EngineChoice.COHERE2_2B else EngineChoice.COHERE2_NANO
        val savedLanguage = TranscriptionLanguage.fromCode(transcriptPrefs.getString(PREF_LANGUAGE, null))
            ?: TranscriptionLanguage.DEFAULT
        _state.update {
            it.copy(
                engine = savedLocal,
                localEngine = savedLocal,
                language = savedLanguage,
                cleanTranscripts = transcriptPrefs.getBoolean(PREF_CLEAN_TRANSCRIPTS, true),
                showProfanity = transcriptPrefs.getBoolean(PREF_SHOW_PROFANITY, true),
            )
        }
        scope.launch {
            val history = historyStore.load()
            _state.update { it.copy(history = (it.history + history).distinctBy { e -> e.id }) }
            withContext(Dispatchers.IO) {
                decodedDir.deleteRecursively()
                ClipProbe.pruneOtherSessions(sharedDir, sessionId)
                // Earlier versions kept loose copies here; the history file is now the only copy.
                File(application.filesDir, "transcripts").deleteRecursively()
                File(application.filesDir, "decoded").deleteRecursively()
                val store = ModelStore(application)
                val activeModel = savedLocal.localModel!!
                // Always clear retired models (e.g. Whisper + Silero VAD from 0.7.0). In release
                // builds, also sweep the inactive Cohere 2 model once the active one is ready.
                val keep = if (!debuggable && store.isReady(activeModel)) listOf(activeModel) else Models.ALL
                val freed = store.removeUnused(keep)
                if (freed > 0) Log.i(TAG, "removed unused model files: ${freed / 1_000_000} MB")
            }
        }
        // The service follows the work: it starts with the first job and stops with the last.
        scope.launch {
            state.map(::foregroundWork).distinctUntilChanged().collect { work ->
                TranscriptionService.sync(application, work, announceWhenDone = visibleScreens == 0)
            }
        }
        // Let Android reclaim the cached model immediately under real memory pressure while keeping
        // it warm across normal app switches back to WhatsApp for the next voice note.
        application.registerComponentCallbacks(
            object : ComponentCallbacks2 {
                override fun onTrimMemory(level: Int) {
                    LocalModelCache.onTrimMemory(level)
                }

                override fun onConfigurationChanged(newConfig: Configuration) = Unit

                @Deprecated("Deprecated in Java")
                override fun onLowMemory() {
                    LocalModelCache.releaseIfIdle()
                }
            },
        )
    }

    fun screenStarted() {
        visibleScreens++
    }

    fun screenStopped() {
        visibleScreens--
    }

    /** What the progress notification says, or null when nothing needs the app kept awake. */
    private fun foregroundWork(state: IntakeState): ForegroundWork? {
        state.transcripts.entries.firstOrNull { it.value is TranscribeState.Running }?.let { (key, value) ->
            val running = value as TranscribeState.Running
            val engineId = key.substringAfterLast('#')
            val engine = EngineChoice.entries.firstOrNull { it.id == engineId }?.label ?: engineId
            val stage = when (running.stage) {
                TranscribeState.Stage.Decoding -> "Reading the audio"
                TranscribeState.Stage.Preparing -> running.detail ?: "Preparing"
                TranscribeState.Stage.Transcribing -> "Transcribing"
            }
            return ForegroundWork("Transcribing a voice note", "$engine · $stage", running.fraction?.let { (it * 100).roundToInt() })
        }
        val download = state.modelDownload
        if (download != null && !download.failed) {
            return ForegroundWork("Downloading ${download.modelLabel}", download.activity, download.fraction?.let { (it * 100).roundToInt() })
        }
        return null
    }

    fun onIntent(intent: Intent?, fromNewIntent: Boolean = false) {
        if (intent == null || ShareIntake.isLaunchedFromHistory(intent.flags)) return
        // Lets the bench script choose engines and settings without a rebuild; release builds ignore it.
        if (debuggable) {
            val extras = intent.extras
            // `am start` sends --ef as a float, --ed as a double and --ei as an int; accept any.
            @Suppress("DEPRECATION")
            (extras?.get(EXTRA_FEED_SPEED) as? Number)?.let { feedSpeed = it.toDouble() }
            @Suppress("DEPRECATION")
            (extras?.get(EXTRA_THREADS) as? Number)?.let { localThreads = it.toInt() }
            @Suppress("DEPRECATION")
            (extras?.get(EXTRA_DECODE_THREADS) as? Number)?.let { decodeThreadsOverride = it.toInt() }
            extras?.getString(EXTRA_ENGINE)?.let { id ->
                EngineChoice.entries.firstOrNull { it.id == id }?.let { choice ->
                    debugEngineOverride = true
                    selectEngine(choice)
                    if (choice.isLocalModel) _state.update { it.copy(localEngine = choice) }
                }
            }
            extras?.getString(EXTRA_LANGUAGE)?.let { raw ->
                TranscriptionLanguage.fromCode(raw)?.let { lang -> _state.update { it.copy(language = lang) } }
            }
            extras?.getString(EXTRA_STYLE)?.trim()?.lowercase()?.let { style ->
                when (style) {
                    "clean" -> _state.update { it.copy(cleanTranscripts = true) }
                    "verbatim" -> _state.update { it.copy(cleanTranscripts = false) }
                }
            }
        }
        val uris = ShareIntake.urisFrom(intent)
        if (uris.isEmpty()) return

        val fresh = uris.filter { handled.add(it.toString()) }
        if (fresh.isNotEmpty() || fromNewIntent) {
            val focusUri = uris.last().toString()
            _state.update {
                it.copy(
                    probing = it.probing + fresh.size,
                    shareEvent = it.shareEvent + 1,
                    focusedUri = focusUri,
                )
            }
        }
        if (fresh.isEmpty()) return

        scope.launch {
            for (uri in fresh) {
                val probed = probe.probe(uri, intent.type, sessionSharedDir)
                probed.stagedFile?.let { stagedFiles[uri.toString()] = it }
                _state.update { it.copy(clips = it.clips + probed.clip, probing = it.probing - 1) }
            }
        }
    }

    fun decode(clip: SharedClip) {
        if (_state.value.decodes[clip.uri.toString()] is DecodeState.Running) return
        scope.launch { decodeAndKeep(clip) {} }
    }

    fun selectEngine(choice: EngineChoice) {
        _state.update { it.copy(engine = choice) }
    }

    /**
     * Toggles between Cohere 2 Nano (528 MB, default) and Cohere 2 (2B, 2.35 GB), swapping the
     * model files on disk so only one stays installed once the replacement is verified.
     */
    fun setExtraQualityModel(enabled: Boolean) {
        val choice = if (enabled) EngineChoice.COHERE2_2B else EngineChoice.COHERE2_NANO
        val target = choice.localModel ?: return
        val inactive = Models.other(target)
        debugEngineOverride = false
        transcriptPrefs.edit().putBoolean(PREF_EXTRA_QUALITY, enabled).apply()
        _state.update { it.copy(engine = choice, localEngine = choice) }

        val previous = modelDownloadJob
        previous?.cancel()
        modelDownloadJob = null
        _state.update { it.copy(modelDownload = null) }
        LocalModelCache.releaseIfIdle()

        val store = ModelStore(application)
        if (store.isReady(target)) {
            scope.launch(Dispatchers.IO) {
                previous?.join()
                val freed = store.delete(inactive)
                if (freed > 0) Log.i(TAG, "removed swapped-out model ${inactive.fileName}: ${freed / 1_000_000} MB")
            }
        } else {
            downloadInBackground(choice, target, swapOut = inactive, after = previous)
        }
    }

    /** Applies to transcriptions started from now on; finished ones keep the text they got. */
    fun setLanguage(language: TranscriptionLanguage) {
        transcriptPrefs.edit().putString(PREF_LANGUAGE, language.code).apply()
        _state.update { it.copy(language = language) }
    }

    /** Clean vs verbatim transcripts for Cohere Transcribe 2. Applies to new transcriptions. */
    fun setCleanTranscripts(clean: Boolean) {
        transcriptPrefs.edit().putBoolean(PREF_CLEAN_TRANSCRIPTS, clean).apply()
        _state.update { it.copy(cleanTranscripts = clean) }
    }

    /** Applies to transcriptions started from now on; finished ones keep the text they got. */
    fun setShowProfanity(show: Boolean) {
        transcriptPrefs.edit().putBoolean(PREF_SHOW_PROFANITY, show).apply()
        _state.update { it.copy(showProfanity = show) }
    }

    /**
     * Lists the transcription models [key] can use, which also checks the key. A null [key] uses
     * the saved one, to change the model without typing the key again.
     */
    fun findCloudModels(key: String?) {
        val apiKey = key?.trim()?.takeIf { it.isNotEmpty() } ?: cloudStore.load().apiKey ?: return
        _state.update { it.copy(cloudModels = CloudModels.Loading) }
        scope.launch {
            val result = try {
                val (provider, models) = CloudEngine.listModels(apiKey)
                CloudModels.Loaded(provider, models)
            } catch (e: CloudCheckException) {
                CloudModels.Failed(e.message ?: "the key could not be checked")
            }
            _state.update { it.copy(cloudModels = result) }
        }
    }

    /** A null [apiKey] keeps the saved key. */
    fun saveCloudSettings(provider: CloudProvider, model: String, apiKey: String?) {
        cloudStore.save(provider, model, apiKey)
        _state.update { it.copy(cloudModels = null) }
        publishCloudSummary()
    }

    fun removeCloudKey() {
        cloudStore.clear()
        _state.update { it.copy(cloudModels = null) }
        publishCloudSummary()
    }

    fun dismissCloudModels() {
        _state.update { it.copy(cloudModels = null) }
    }

    private fun publishCloudSummary() {
        val settings = cloudStore.load()
        _state.update { it.copy(cloud = CloudSummary(settings.provider, settings.model, !settings.apiKey.isNullOrBlank())) }
    }

    /**
     * One tap: decodes first when needed, then transcribes, reporting progress throughout. The
     * result is filed under the chosen engine even when android-sr stood in for the local model.
     */
    fun transcribe(clip: SharedClip, choice: EngineChoice = _state.value.engine) {
        val key = transcriptKey(clip, choice)
        if (_state.value.transcripts[key] is TranscribeState.Running) return

        _state.update { it.copy(lastRun = it.lastRun + (clip.uri.toString() to choice)) }
        setTranscript(key, TranscribeState.Running(TranscribeState.Stage.Decoding, fraction = 0f))
        scope.launch {
            val outcome = try {
                val audio = decodedAudio[clip.uri.toString()] ?: decodeAndKeep(clip) { fraction ->
                    updateRunning(key) { it.copy(fraction = fraction) }
                }
                if (audio == null) {
                    val reason = (_state.value.decodes[clip.uri.toString()] as? DecodeState.Failed)?.message ?: "unknown error"
                    TranscribeState.Failed(choice.id, "could not decode the clip: $reason")
                } else {
                    transcribeWithFallback(clip, choice, audio, key)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TranscribeState.Failed(choice.id, describe(e))
            }
            setTranscript(key, outcome)
        }
    }

    /**
     * Local model first, android-sr when it cannot run. A missing model is downloaded in the
     * background for next time rather than making this note wait for a large GGUF/GGML download.
     */
    private suspend fun transcribeWithFallback(
        clip: SharedClip,
        choice: EngineChoice,
        audio: DecodedAudio,
        key: String,
    ): TranscribeState.Done {
        val model = choice.localModel ?: return runEngine(clip, choice, audio, key, note = null)
        val app = application
        val ready = CohereEngine.isReady(app, model)

        if (!ready) {
            val swapOut = if (debugEngineOverride) null else Models.other(model)
            downloadInBackground(choice, model, swapOut = swapOut)
            return runEngine(
                clip, EngineChoice.ANDROID_SR, audio, key,
                note = "${choice.label}'s model is still downloading, so android-sr transcribed this note.",
            )
        }
        return try {
            runEngine(clip, choice, audio, key, note = null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "${choice.id} failed; falling back to android-sr", e)
            runEngine(
                clip, EngineChoice.ANDROID_SR, audio, key,
                note = "${choice.label} failed (${describe(e)}), so android-sr transcribed this note.",
            )
        }
    }

    /** Prepares and runs one engine, reporting into the transcript at [key]. */
    private suspend fun runEngine(
        clip: SharedClip,
        choice: EngineChoice,
        audio: DecodedAudio,
        key: String,
        note: String?,
    ): TranscribeState.Done {
        val (engine, settings) = createEngine(choice)
        setTranscript(key, TranscribeState.Running(TranscribeState.Stage.Preparing, audioMs = audio.durationMs))
        val prepareStart = System.nanoTime()
        engine.prepare { progress ->
            updateRunning(key) { it.copy(detail = progress.activity, fraction = progress.fraction) }
        }
        val prepareMs = (System.nanoTime() - prepareStart) / 1_000_000

        setTranscript(
            key,
            TranscribeState.Running(
                stage = TranscribeState.Stage.Transcribing,
                fraction = 0f,
                transcribingSince = SystemClock.elapsedRealtime(),
                audioMs = audio.durationMs,
            ),
        )
        val result = engine.transcribe(audio.samples, audio.sampleRate) { progress ->
            updateRunning(key) { it.copy(fraction = progress.fraction, partialText = progress.partialText) }
        }
        return TranscribeState.Done(
            engineId = engine.id,
            settings = settings,
            text = result.text,
            prepareMs = prepareMs,
            wallMs = result.wallMs,
            audioMs = audio.durationMs,
            note = note,
        ).also { done ->
            addToHistory(clip, choice, done)
            // One line per result, for bench scripts: readable whatever the screen shows.
            Log.i(
                TAG,
                "done engine=${done.engineId} audio_ms=${done.audioMs} prepare_ms=${done.prepareMs} " +
                    "wall_ms=${done.wallMs} rtf=${"%.3f".format(Locale.ROOT, done.realTimeFactor)} " +
                    "words=${done.text.split(' ').count { it.isNotBlank() }} " +
                    "avg_logprob=${result.avgLogProb} no_speech_prob=${result.noSpeechProb} " +
                    "settings=\"${done.settings}\" fallback=${note != null} clip=${clip.displayName}",
            )
        }
    }

    /**
     * Fetches [model] in the background with a progress banner. When [swapOut] is set, the inactive
     * model is deleted once [model] is verified (or upfront if storage is too tight to hold both).
     */
    private fun downloadInBackground(
        choice: EngineChoice,
        model: ModelFile,
        swapOut: ModelFile? = null,
        after: Job? = null,
    ) {
        if (modelDownloadJob?.isActive == true) return
        val store = ModelStore(application)
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                after?.join()
                if (swapOut != null) {
                    withContext(Dispatchers.IO) {
                        if (store.needsSpaceToDownload(model)) {
                            val freed = store.delete(swapOut)
                            if (freed > 0) Log.i(TAG, "freed ${freed / 1_000_000} MB before downloading ${model.fileName}")
                        }
                    }
                }
                store.ensure(model) { progress ->
                    _state.update {
                        it.copy(modelDownload = ModelDownload(choice.label, progress.activity, progress.fraction))
                    }
                }
                if (swapOut != null) {
                    withContext(Dispatchers.IO) {
                        val freed = store.delete(swapOut)
                        if (freed > 0) Log.i(TAG, "removed swapped-out model ${swapOut.fileName}: ${freed / 1_000_000} MB")
                    }
                }
                if (modelDownloadJob === job) {
                    _state.update { it.copy(modelDownload = null) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "background download of ${model.fileName} failed", e)
                if (modelDownloadJob === job) {
                    _state.update {
                        it.copy(
                            modelDownload = ModelDownload(
                                choice.label,
                                "${choice.label} download failed: ${describe(e)}",
                                null,
                                failed = true,
                            ),
                        )
                    }
                }
            }
        }
        modelDownloadJob = job
        job.start()
    }

    fun play(clip: SharedClip) {
        val key = clip.uri.toString()
        val done = _state.value.decodes[key] as? DecodeState.Done ?: return
        stopPlayback()
        try {
            player = MediaPlayer().apply {
                // Declared as speech media, so it follows the media volume and ducks correctly.
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                setDataSource(done.summary.wavFile.path)
                setOnCompletionListener { stopPlayback() }
                prepare()
                start()
            }
            _state.update { it.copy(playing = key) }
        } catch (e: Exception) {
            stopPlayback()
            setDecode(key, DecodeState.Failed("playback: ${describe(e)}"))
        }
    }

    fun stopPlayback() {
        player?.release()
        player = null
        _state.update { it.copy(playing = null) }
    }

    /** A fresh engine for [choice], plus a line saying how it is set up, for the result. */
    private fun createEngine(choice: EngineChoice): Pair<TranscriptionEngine, String> {
        val app = application
        val current = _state.value
        val language = current.language
        val showProfanity = current.showProfanity
        val cleanTranscripts = current.cleanTranscripts
        return when (choice) {
            EngineChoice.ANDROID_SR ->
                AndroidSpeechEngine(app, feedSpeed, maskProfanity = !showProfanity, language = language) to
                    "fed at ${feedSpeed}× real time, ${language.code}"
            EngineChoice.COHERE2_NANO -> {
                val dec = decodeThreadsOverride ?: minOf(localThreads, DEFAULT_NANO_DECODE_THREADS)
                CohereEngine(app, Models.COHERE2_NANO_Q8, choice.id, localThreads, dec, language, cleanTranscripts) to
                    cohereSettings(dec, language, cleanTranscripts)
            }
            EngineChoice.COHERE2_2B -> {
                val dec = decodeThreadsOverride ?: minOf(localThreads, DEFAULT_2B_DECODE_THREADS)
                CohereEngine(app, Models.COHERE2_2B_Q8, choice.id, localThreads, dec, language, cleanTranscripts) to
                    cohereSettings(dec, language, cleanTranscripts)
            }
            EngineChoice.CLOUD -> {
                val settings = cloudStore.load()
                CloudEngine(settings, showProfanity, language) to "${settings.provider.label}, ${settings.model}"
            }
        }
    }

    private fun cohereSettings(decodeThreads: Int, language: TranscriptionLanguage, clean: Boolean) =
        "$localThreads/$decodeThreads threads, ${language.code}, ${if (clean) "clean" else "verbatim"}, word timestamps"

    /** Decodes [clip] and keeps its audio, or publishes why not and returns null. */
    private suspend fun decodeAndKeep(clip: SharedClip, onProgress: (Float) -> Unit): DecodedAudio? {
        val key = clip.uri.toString()
        val sourceUri = stagedFiles[key]?.takeIf { it.isFile }?.let(Uri::fromFile) ?: clip.uri
        setDecode(key, DecodeState.Running())
        return try {
            val audio = decoder.decode(sourceUri) { fraction ->
                setDecode(key, DecodeState.Running(fraction))
                onProgress(fraction)
            }
            val wav = writeWav(clip, audio)
            decodedAudio[key] = audio
            setDecode(key, DecodeState.Done(summarise(audio, wav)))
            audio
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setDecode(key, DecodeState.Failed(describe(e)))
            null
        }
    }

    private fun setDecode(key: String, decodeState: DecodeState) {
        _state.update { it.copy(decodes = it.decodes + (key to decodeState)) }
    }

    private fun setTranscript(key: String, transcribeState: TranscribeState) {
        _state.update { it.copy(transcripts = it.transcripts + (key to transcribeState)) }
    }

    /**
     * Applies a progress update only while the transcription is still running. Engines report from
     * their own threads, and a late report must never overwrite a finished or failed result.
     */
    private fun updateRunning(key: String, transform: (TranscribeState.Running) -> TranscribeState.Running) {
        _state.update { state ->
            val running = state.transcripts[key] as? TranscribeState.Running ?: return@update state
            state.copy(transcripts = state.transcripts + (key to transform(running)))
        }
    }

    private fun describe(e: Exception): String = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName

    private fun addToHistory(clip: SharedClip, choice: EngineChoice, done: TranscribeState.Done) {
        val label = when (done.engineId) {
            EngineChoice.CLOUD.id -> "Cloud · " + done.settings.replace(", ", " · ")
            else -> EngineChoice.entries.firstOrNull { it.id == done.engineId }?.label ?: done.engineId
        }
        val entry = HistoryEntry(
            id = UUID.randomUUID().toString(),
            fileName = clip.displayName,
            durationMs = done.audioMs,
            createdAt = System.currentTimeMillis(),
            engineId = done.engineId,
            engineLabel = label,
            text = done.text,
            note = done.note,
        )
        _state.update { it.copy(history = listOf(entry) + it.history) }
        persistHistory()
    }

    fun deleteFromHistory(id: String) {
        _state.update { state -> state.copy(history = state.history.filterNot { it.id == id }) }
        persistHistory()
    }

    fun clearHistory() {
        _state.update { it.copy(history = emptyList()) }
        persistHistory()
    }

    /** Writes whatever the history is when the lock comes free, so saves never land out of order. */
    private fun persistHistory() {
        scope.launch {
            historyLock.withLock { historyStore.save(_state.value.history) }
        }
    }

    private fun safeBaseName(clip: SharedClip): String =
        clip.displayName.substringBeforeLast('.').replace(UNSAFE_FILENAME_CHARS, "_")

    private suspend fun writeWav(clip: SharedClip, audio: DecodedAudio): File =
        withContext(Dispatchers.IO) {
            decodedDir.mkdirs()
            File(decodedDir, "${safeBaseName(clip)}.16k.wav").also { file ->
                file.outputStream().buffered().use { WavWriter.writePcm16Mono(audio.samples, audio.sampleRate, it) }
            }
        }

    private fun summarise(audio: DecodedAudio, wav: File) = DecodeSummary(
        sampleRate = audio.sampleRate,
        sourceRate = audio.sourceRate,
        sourceChannels = audio.sourceChannels,
        codecMime = audio.codecMime,
        durationMs = audio.durationMs,
        peak = audio.peak,
        decodeMs = audio.decodeMs,
        resampleMs = audio.resampleMs,
        wavFile = wav,
    )

    companion object {
        @Volatile
        private var instance: TranscriptionHub? = null

        fun get(context: Context): TranscriptionHub = instance ?: synchronized(this) {
            instance ?: TranscriptionHub(context.applicationContext as Application).also { instance = it }
        }

        // Debug builds only, for the bench scripts: override settings for the clip the intent carries.
        const val EXTRA_FEED_SPEED = "dev.junjo.eztranscribe.FEED_SPEED"
        const val EXTRA_THREADS = "dev.junjo.eztranscribe.THREADS"
        const val EXTRA_DECODE_THREADS = "dev.junjo.eztranscribe.DECODE_THREADS"
        const val EXTRA_ENGINE = "dev.junjo.eztranscribe.ENGINE"
        const val EXTRA_LANGUAGE = "dev.junjo.eztranscribe.LANGUAGE"
        const val EXTRA_STYLE = "dev.junjo.eztranscribe.STYLE"

        /**
         * Encoder thread count. Tensor G5 has 1 X4 + 5 A725 + 2 A520, and when TranscriptionService
         * runs in the background Android moves the process to `/foreground` (`Cpus_allowed_list`
         * 0-6, removing the X4). Asking for 6 threads spills onto a slow A520 straggler and doubles
         * background encode time (22.5 s vs 11.9 s); 4 keeps every thread on the A725 cluster with
         * one fast core free for WhatsApp (~18 s foreground, 19.0 s background on a 3:04 note).
         */
        const val DEFAULT_LOCAL_THREADS = 4

        /**
         * Autoregressive decoding is synchronization- and bandwidth-bound on small per-token
         * matvecs: on Pixel 10, Nano decoded faster on 1 thread in both foreground (5.0 s vs 6.2 s
         * at 2 and 12.4 s at 6) and background without the X4 (6.3 s vs 7.8 s at 2); 2B decoded
         * fastest on 2 threads (510 ms vs 955 ms at 6 on short_it).
         */
        const val DEFAULT_NANO_DECODE_THREADS = 1
        const val DEFAULT_2B_DECODE_THREADS = 2

        /**
         * Measured on a 3-minute Opus note: 1×, 2× and 3× give word-identical transcripts, 4× drops a
         * phrase, unpaced (about 6×) drops whole sentences. 2× keeps a twofold margin below the first
         * drop, because a hot or busy phone recognises more slowly and the failure is silent.
         */
        const val DEFAULT_FEED_SPEED = 2.0

        private const val TAG = "Transcription"
        private const val PREF_EXTRA_QUALITY = "extra_quality_model"
        private const val PREF_LOCAL_ENGINE = "local_engine"
        private const val PREF_LANGUAGE = "language"
        private const val PREF_CLEAN_TRANSCRIPTS = "clean_transcripts"
        private const val PREF_SHOW_PROFANITY = "show_profanity"
        private val UNSAFE_FILENAME_CHARS = Regex("[^A-Za-z0-9._-]")
    }
}
