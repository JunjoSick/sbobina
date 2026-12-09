// JNI bridge between TranscribeNative.kt and handy-computer/transcribe.cpp.
// Mirrors whisper_jni.c's lifecycle, cancellation and UTF-8 byte safety, while running Cohere
// Transcribe 2's energy-split pieces one at a time so long voice notes stream live progress and
// partial text back to the UI with exact 10 ms word timestamps.

#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <limits>
#include <mutex>
#include <string>
#include <vector>

#include "transcribe.h"

#define TAG "TranscribeJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

// Must match TranscribeNative.ABORTED.
constexpr jint RESULT_ABORTED = -1000;

constexpr int    kHopSamples       = 160;    // 10 ms per mel frame
constexpr int    kMsPerFrame       = 10;
constexpr size_t kMinPieceSamples  = 320;    // 20 ms: two mel hops (cohere_v2 minimum)
constexpr size_t kChunkSizeSamples = 560000; // 35.0 s (max_audio_clip_s)
constexpr size_t kOverlapSamples   = 80000;  // 5.0 s  (overlap_s)
constexpr size_t kEnergyWindow     = 1600;   // 100 ms (energy_window_samples)

struct WordRow {
    std::string text;
    int64_t     t0_ms = 0;
    int64_t     t1_ms = 0;
};

struct ChunkSpan {
    size_t start = 0;
    size_t end   = 0;
};

struct Engine {
    struct transcribe_model *   model           = nullptr;
    struct transcribe_session * session         = nullptr;
    int                         session_threads = 0;
    std::atomic<bool>           abort{ false };

    // Results of the most recent transcribe() call.
    std::string          full_text;
    std::vector<WordRow> words;
    float                load_ms   = 0.0f;
    float                mel_ms    = 0.0f;
    float                encode_ms = 0.0f;
    float                decode_ms = 0.0f;
    bool                 truncated = false;
};

Engine * from_handle(jlong handle) {
    return reinterpret_cast<Engine *>(static_cast<intptr_t>(handle));
}

// Text crosses JNI as UTF-8 bytes rather than NewStringUTF so arbitrary UTF-8 from a model can
// never trip CheckJNI's modified-UTF-8 abort.
jbyteArray utf8_bytes(JNIEnv * env, const char * text, size_t len) {
    const jsize n     = static_cast<jsize>(len);
    jbyteArray  bytes = env->NewByteArray(n);
    if (bytes != nullptr && n > 0) {
        env->SetByteArrayRegion(bytes, 0, n, reinterpret_cast<const jbyte *>(text));
    }
    return bytes;
}

jbyteArray utf8_bytes(JNIEnv * env, const std::string & s) {
    return utf8_bytes(env, s.data(), s.size());
}

void log_to_logcat(transcribe_log_level level, const char * msg, void * /*userdata*/) {
    if (msg == nullptr || msg[0] == '\0') return;
    int priority = ANDROID_LOG_INFO;
    switch (level) {
        case TRANSCRIBE_LOG_LEVEL_ERROR:
            priority = ANDROID_LOG_ERROR;
            break;
        case TRANSCRIBE_LOG_LEVEL_WARN:
            priority = ANDROID_LOG_WARN;
            break;
        case TRANSCRIBE_LOG_LEVEL_DEBUG:
            priority = ANDROID_LOG_DEBUG;
            break;
        case TRANSCRIBE_LOG_LEVEL_NONE:
            return;
        case TRANSCRIBE_LOG_LEVEL_INFO:
        case TRANSCRIBE_LOG_LEVEL_CONT:
        default:
            priority = ANDROID_LOG_INFO;
            break;
    }
    __android_log_print(priority, "transcribe.cpp", "%s", msg);
}

void ensure_logging_installed() {
    static std::once_flag once;
    std::call_once(once, []() { transcribe_log_set(log_to_logcat, nullptr); });
}

bool should_abort(void * user_data) {
    auto * e = static_cast<Engine *>(user_data);
    return e != nullptr && e->abort.load(std::memory_order_relaxed);
}

// Exact port of transcribe.cpp's arch/cohere_v2/longform.cpp energy chunker so driving pieces one
// by one from JNI matches upstream boundaries bit-for-bit while reporting progress per piece.
size_t find_split_point_energy(const float * pcm, size_t start_idx, size_t end_idx, size_t window) {
    const size_t seg_len = end_idx - start_idx;
    if (seg_len <= window) {
        return (start_idx + end_idx) / 2;
    }
    float        min_energy   = std::numeric_limits<float>::infinity();
    size_t       quietest_idx = start_idx;
    const size_t upper        = seg_len - window;
    for (size_t i = 0; i < upper; i += window) {
        const float * w   = pcm + start_idx + i;
        double        acc = 0.0;
        for (size_t j = 0; j < window; ++j) {
            const float sq = w[j] * w[j];
            acc += static_cast<double>(sq);
        }
        const float mean   = static_cast<float>(acc / static_cast<double>(window));
        const float energy = std::sqrt(mean);
        if (energy < min_energy) {
            min_energy   = energy;
            quietest_idx = start_idx + i;
        }
    }
    return quietest_idx;
}

std::vector<ChunkSpan> split_chunks(const float * pcm, size_t n_samples) {
    std::vector<ChunkSpan> out;
    if (n_samples <= kChunkSizeSamples) {
        out.push_back({ 0, n_samples });
        return out;
    }
    size_t idx = 0;
    while (idx < n_samples) {
        if (idx + kChunkSizeSamples >= n_samples) {
            out.push_back({ idx, n_samples });
            break;
        }
        const size_t search_start = idx + kChunkSizeSamples - kOverlapSamples;
        const size_t search_end   = std::min(idx + kChunkSizeSamples, n_samples);
        size_t       split        = find_split_point_energy(pcm, search_start, search_end, kEnergyWindow);
        split                     = std::max(idx + 1, std::min(split, n_samples));
        out.push_back({ idx, split });
        idx = split;
    }
    out.erase(std::remove_if(out.begin(), out.end(), [](const ChunkSpan & c) { return c.end <= c.start; }), out.end());
    return out;
}

std::string trim_ascii(const char * s) {
    if (s == nullptr) return {};
    const char * begin = s;
    while (*begin == ' ' || *begin == '\t' || *begin == '\r' || *begin == '\n') ++begin;
    const char * end = begin + std::strlen(begin);
    while (end > begin && (end[-1] == ' ' || end[-1] == '\t' || end[-1] == '\r' || end[-1] == '\n')) --end;
    return std::string(begin, static_cast<size_t>(end - begin));
}

// Mirrors cohere_v2's CJK check for joining pieces without spaces when language=auto detects zh/ja.
bool is_cjk_dominant(const std::string & utf8) {
    size_t cjk   = 0;
    size_t other = 0;
    for (size_t i = 0; i < utf8.size();) {
        const unsigned char c = static_cast<unsigned char>(utf8[i]);
        uint32_t            cp = 0;
        if (c < 0x80) {
            cp = c;
            i += 1;
        } else if ((c & 0xE0) == 0xC0 && i + 1 < utf8.size()) {
            cp = ((c & 0x1Fu) << 6) | (static_cast<unsigned char>(utf8[i + 1]) & 0x3Fu);
            i += 2;
        } else if ((c & 0xF0) == 0xE0 && i + 2 < utf8.size()) {
            cp = ((c & 0x0Fu) << 12) | ((static_cast<unsigned char>(utf8[i + 1]) & 0x3Fu) << 6) |
                 (static_cast<unsigned char>(utf8[i + 2]) & 0x3Fu);
            i += 3;
        } else if ((c & 0xF8) == 0xF0 && i + 3 < utf8.size()) {
            cp = ((c & 0x07u) << 18) | ((static_cast<unsigned char>(utf8[i + 1]) & 0x3Fu) << 12) |
                 ((static_cast<unsigned char>(utf8[i + 2]) & 0x3Fu) << 6) |
                 (static_cast<unsigned char>(utf8[i + 3]) & 0x3Fu);
            i += 4;
        } else {
            i += 1;
            continue;
        }
        if ((cp >= 0x3040 && cp <= 0x30FF) || (cp >= 0x3400 && cp <= 0x4DBF) ||
            (cp >= 0x4E00 && cp <= 0x9FFF) || (cp >= 0xF900 && cp <= 0xFAFF)) {
            ++cjk;
        } else if ((cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z') || (cp >= 0x00C0 && cp <= 0x024F)) {
            ++other;
        }
    }
    return cjk > 0 && cjk >= other;
}

bool ensure_session(Engine * e, int threads, int decode_threads) {
    if (e->session != nullptr && e->session_threads == threads) {
        transcribe_session_set_decode_threads(e->session, decode_threads);
        return true;
    }
    if (e->session != nullptr) {
        transcribe_session_free(e->session);
        e->session         = nullptr;
        e->session_threads = 0;
    }
    struct transcribe_session_params sp;
    transcribe_session_params_init(&sp);
    sp.n_threads = threads;
    const transcribe_status st = transcribe_session_init(e->model, &sp, &e->session);
    if (st != TRANSCRIBE_OK || e->session == nullptr) {
        LOGW("transcribe_session_init failed: %d (%s)", static_cast<int>(st), transcribe_status_string(st));
        e->session = nullptr;
        return false;
    }
    e->session_threads = threads;
    transcribe_session_set_decode_threads(e->session, decode_threads);
    transcribe_set_abort_callback(e->session, should_abort, e);
    return true;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_dev_junjo_eztranscribe_transcribe_TranscribeNative_load(JNIEnv * env, jobject /*thiz*/, jstring model_path) {
    ensure_logging_installed();
    if (model_path == nullptr) return 0;
    const char * path = env->GetStringUTFChars(model_path, nullptr);
    if (path == nullptr) return 0;

    struct transcribe_model_load_params lp;
    transcribe_model_load_params_init(&lp);
    lp.backend = TRANSCRIBE_BACKEND_CPU;
    lp.no_mmap = false;

    struct transcribe_model * model = nullptr;
    const transcribe_status   st    = transcribe_model_load_file(path, &lp, &model);
    if (st != TRANSCRIBE_OK || model == nullptr) {
        LOGW("could not load %s: %d (%s)", path, static_cast<int>(st), transcribe_status_string(st));
        env->ReleaseStringUTFChars(model_path, path);
        return 0;
    }
    env->ReleaseStringUTFChars(model_path, path);

    if ((transcribe_model_roles(model) & TRANSCRIBE_ROLE_ASR) == 0u) {
        LOGW("loaded model does not serve ASR role");
        transcribe_model_free(model);
        return 0;
    }

    auto * e = new (std::nothrow) Engine();
    if (e == nullptr) {
        transcribe_model_free(model);
        return 0;
    }
    e->model = model;
    LOGI("loaded arch=%s variant=%s backend=%s (transcribe.cpp %s)",
         transcribe_model_arch_string(model),
         transcribe_model_variant_string(model),
         transcribe_model_backend(model),
         transcribe_version());
    return static_cast<jlong>(reinterpret_cast<intptr_t>(e));
}

JNIEXPORT void JNICALL
Java_dev_junjo_eztranscribe_transcribe_TranscribeNative_free(JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    Engine * e = from_handle(handle);
    if (e == nullptr) return;
    if (e->session != nullptr) {
        transcribe_session_free(e->session);
        e->session = nullptr;
    }
    if (e->model != nullptr) {
        transcribe_model_free(e->model);
        e->model = nullptr;
    }
    delete e;
}

JNIEXPORT void JNICALL
Java_dev_junjo_eztranscribe_transcribe_TranscribeNative_requestAbort(JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    Engine * e = from_handle(handle);
    if (e != nullptr) {
        e->abort.store(true, std::memory_order_relaxed);
    }
}

JNIEXPORT jint JNICALL
Java_dev_junjo_eztranscribe_transcribe_TranscribeNative_transcribe(
    JNIEnv * env,
    jobject /*thiz*/,
    jlong       handle,
    jfloatArray pcm,
    jint        threads,
    jint        decode_threads,
    jstring     language,
    jboolean    clean_style,
    jboolean    word_timestamps,
    jobject     listener) {
    Engine * e = from_handle(handle);
    if (e == nullptr || e->model == nullptr || pcm == nullptr) {
        return static_cast<jint>(TRANSCRIBE_ERR_INVALID_ARG);
    }
    e->abort.store(false, std::memory_order_relaxed);
    e->full_text.clear();
    e->words.clear();
    e->mel_ms    = 0.0f;
    e->encode_ms = 0.0f;
    e->decode_ms = 0.0f;
    e->truncated = false;

    const jsize n_samples_j = env->GetArrayLength(pcm);
    if (n_samples_j < static_cast<jsize>(kMinPieceSamples)) {
        return static_cast<jint>(TRANSCRIBE_OK);
    }
    const size_t n_samples = static_cast<size_t>(n_samples_j);

    if (!ensure_session(e, static_cast<int>(threads), static_cast<int>(decode_threads))) {
        return static_cast<jint>(TRANSCRIBE_ERR_OOM);
    }

    std::string lang_str;
    if (language != nullptr) {
        const char * raw = env->GetStringUTFChars(language, nullptr);
        if (raw == nullptr) return static_cast<jint>(TRANSCRIBE_ERR_OOM);
        lang_str = raw;
        env->ReleaseStringUTFChars(language, raw);
    }
    const bool is_auto = lang_str.empty() || lang_str == "auto";

    jmethodID on_progress = nullptr;
    jmethodID on_segment  = nullptr;
    if (listener != nullptr) {
        jclass cls  = env->GetObjectClass(listener);
        on_progress = env->GetMethodID(cls, "onProgress", "(I)V");
        on_segment  = env->GetMethodID(cls, "onSegment", "([B)V");
        env->DeleteLocalRef(cls);
        if (env->ExceptionCheck()) {
            return RESULT_ABORTED;
        }
    }

    // Not GetPrimitiveArrayCritical: the callbacks call back into Kotlin between pieces.
    jfloat * samples = env->GetFloatArrayElements(pcm, nullptr);
    if (samples == nullptr) {
        return static_cast<jint>(TRANSCRIBE_ERR_OOM);
    }

    const std::vector<ChunkSpan> spans = split_chunks(samples, n_samples);

    struct transcribe_run_params rp;
    transcribe_run_params_init(&rp);
    rp.task             = TRANSCRIBE_TASK_TRANSCRIBE;
    rp.timestamps       = word_timestamps ? TRANSCRIBE_TIMESTAMPS_WORD : TRANSCRIBE_TIMESTAMPS_NONE;
    rp.language         = is_auto ? nullptr : lang_str.c_str();
    rp.transcript_style = clean_style ? TRANSCRIBE_TRANSCRIPT_STYLE_CLEAN : TRANSCRIBE_TRANSCRIPT_STYLE_VERBATIM;

    std::vector<std::string> piece_texts;
    piece_texts.reserve(spans.size());
    int64_t offset_frames = 0;
    jint    final_status  = static_cast<jint>(TRANSCRIBE_OK);

    for (size_t ci = 0; ci < spans.size(); ++ci) {
        if (e->abort.load(std::memory_order_relaxed)) {
            final_status = RESULT_ABORTED;
            break;
        }
        const ChunkSpan & sp      = spans[ci];
        const size_t      len     = sp.end - sp.start;
        const int64_t     frames  = static_cast<int64_t>(len / kHopSamples);
        const int64_t     base_ms = offset_frames * kMsPerFrame;
        offset_frames += frames;

        if (len < kMinPieceSamples) {
            LOGW("skipping %zu-sample trailing piece %zu (too short)", len, ci);
            continue;
        }

        transcribe_reset_timings(e->session);
        const transcribe_status st =
            transcribe_run(e->session, samples + sp.start, static_cast<int>(len), &rp);

        struct transcribe_timings timings;
        transcribe_timings_init(&timings);
        if (transcribe_get_timings(e->session, &timings) == TRANSCRIBE_OK) {
            e->load_ms = timings.load_ms;
            e->mel_ms += timings.mel_ms;
            e->encode_ms += timings.encode_ms;
            e->decode_ms += timings.decode_ms;
        }

        if (st == TRANSCRIBE_ERR_ABORTED || e->abort.load(std::memory_order_relaxed)) {
            final_status = RESULT_ABORTED;
            break;
        }
        if (st != TRANSCRIBE_OK && st != TRANSCRIBE_ERR_OUTPUT_TRUNCATED) {
            LOGW("piece %zu/%zu failed: %d (%s)", ci + 1, spans.size(), static_cast<int>(st),
                 transcribe_status_string(st));
            final_status = static_cast<jint>(st);
            break;
        }
        if (st == TRANSCRIBE_ERR_OUTPUT_TRUNCATED) {
            e->truncated = true;
            LOGW("piece %zu/%zu hit the token cap; keeping partial text", ci + 1, spans.size());
        }

        std::string piece_text = trim_ascii(transcribe_full_text(e->session));
        if (!piece_text.empty()) {
            piece_texts.push_back(piece_text);
            if (listener != nullptr && on_segment != nullptr) {
                jbyteArray bytes = utf8_bytes(env, piece_text);
                env->CallVoidMethod(listener, on_segment, bytes);
                env->DeleteLocalRef(bytes);
                if (env->ExceptionCheck()) {
                    e->abort.store(true, std::memory_order_relaxed);
                    final_status = RESULT_ABORTED;
                    break;
                }
            }
        }

        if (word_timestamps) {
            const int n_words = transcribe_n_words(e->session);
            for (int w = 0; w < n_words; ++w) {
                struct transcribe_word row;
                transcribe_word_init(&row);
                if (transcribe_get_word(e->session, w, &row) == TRANSCRIBE_OK && row.text != nullptr) {
                    e->words.push_back({
                        row.text,
                        base_ms + row.t0_ms,
                        base_ms + row.t1_ms,
                    });
                }
            }
        }

        if (listener != nullptr && on_progress != nullptr) {
            const int pct = static_cast<int>((sp.end * 100u) / n_samples);
            env->CallVoidMethod(listener, on_progress, std::min(100, std::max(0, pct)));
            if (env->ExceptionCheck()) {
                e->abort.store(true, std::memory_order_relaxed);
                final_status = RESULT_ABORTED;
                break;
            }
        }
    }

    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);

    bool no_space = (lang_str == "zh" || lang_str == "ja");
    if (!no_space && is_auto) {
        std::string concat;
        for (const auto & t : piece_texts) concat += t;
        no_space = is_cjk_dominant(concat);
    }
    for (size_t i = 0; i < piece_texts.size(); ++i) {
        if (i != 0 && !no_space) e->full_text.push_back(' ');
        e->full_text += piece_texts[i];
    }

    const float total_ms = e->mel_ms + e->encode_ms + e->decode_ms;
    __android_log_print(
        ANDROID_LOG_INFO,
        "transcribe.cpp",
        "timings: load time = %.2f ms, mel time = %.2f ms, encode time = %.2f ms, decode time = %.2f ms, "
        "total time = %.2f ms, pieces = %zu, words = %zu, arch = %s, variant = %s, backend = %s",
        e->load_ms, e->mel_ms, e->encode_ms, e->decode_ms, total_ms,
        spans.size(), e->words.size(),
        transcribe_model_arch_string(e->model),
        transcribe_model_variant_string(e->model),
        transcribe_model_backend(e->model));

    if (e->abort.load(std::memory_order_relaxed)) {
        return RESULT_ABORTED;
    }
    return final_status;
}

JNIEXPORT jbyteArray JNICALL
Java_dev_junjo_eztranscribe_transcribe_TranscribeNative_fullText(JNIEnv * env, jobject /*thiz*/, jlong handle) {
    Engine * e = from_handle(handle);
    if (e == nullptr) return utf8_bytes(env, "", 0);
    return utf8_bytes(env, e->full_text);
}

JNIEXPORT jint JNICALL
Java_dev_junjo_eztranscribe_transcribe_TranscribeNative_wordCount(JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    Engine * e = from_handle(handle);
    return e != nullptr ? static_cast<jint>(e->words.size()) : 0;
}

JNIEXPORT jbyteArray JNICALL
Java_dev_junjo_eztranscribe_transcribe_TranscribeNative_wordText(JNIEnv * env, jobject /*thiz*/, jlong handle, jint index) {
    Engine * e = from_handle(handle);
    if (e == nullptr || index < 0 || static_cast<size_t>(index) >= e->words.size()) {
        return utf8_bytes(env, "", 0);
    }
    return utf8_bytes(env, e->words[static_cast<size_t>(index)].text);
}

JNIEXPORT jlong JNICALL
Java_dev_junjo_eztranscribe_transcribe_TranscribeNative_wordStartMs(JNIEnv * /*env*/, jobject /*thiz*/, jlong handle, jint index) {
    Engine * e = from_handle(handle);
    if (e == nullptr || index < 0 || static_cast<size_t>(index) >= e->words.size()) {
        return 0;
    }
    return static_cast<jlong>(e->words[static_cast<size_t>(index)].t0_ms);
}

JNIEXPORT jlong JNICALL
Java_dev_junjo_eztranscribe_transcribe_TranscribeNative_wordEndMs(JNIEnv * /*env*/, jobject /*thiz*/, jlong handle, jint index) {
    Engine * e = from_handle(handle);
    if (e == nullptr || index < 0 || static_cast<size_t>(index) >= e->words.size()) {
        return 0;
    }
    return static_cast<jlong>(e->words[static_cast<size_t>(index)].t1_ms);
}

JNIEXPORT jfloatArray JNICALL
Java_dev_junjo_eztranscribe_transcribe_TranscribeNative_timingsMs(JNIEnv * env, jobject /*thiz*/, jlong handle) {
    Engine *    e   = from_handle(handle);
    jfloatArray out = env->NewFloatArray(4);
    if (out != nullptr) {
        const jfloat values[4] = {
            e != nullptr ? e->load_ms : 0.0f,
            e != nullptr ? e->mel_ms : 0.0f,
            e != nullptr ? e->encode_ms : 0.0f,
            e != nullptr ? e->decode_ms : 0.0f,
        };
        env->SetFloatArrayRegion(out, 0, 4, values);
    }
    return out;
}

JNIEXPORT jstring JNICALL
Java_dev_junjo_eztranscribe_transcribe_TranscribeNative_modelInfo(JNIEnv * env, jobject /*thiz*/, jlong handle) {
    Engine * e = from_handle(handle);
    if (e == nullptr || e->model == nullptr) {
        return env->NewStringUTF("");
    }
    char buf[256];
    std::snprintf(
        buf, sizeof(buf), "%s/%s (%s, transcribe.cpp %s)",
        transcribe_model_arch_string(e->model),
        transcribe_model_variant_string(e->model),
        transcribe_model_backend(e->model),
        transcribe_version());
    return env->NewStringUTF(buf);
}

}  // extern "C"
