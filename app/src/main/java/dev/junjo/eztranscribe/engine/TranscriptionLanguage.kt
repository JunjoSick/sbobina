package dev.junjo.eztranscribe.engine

/**
 * Languages supported across Cohere Transcribe 2 (all 14 + auto-detect), Whisper, Cloud and
 * Android's on-device recognizer. Italian remains the default so existing voice-note behaviour and
 * Italian bench fixtures stay unchanged out of the box.
 */
enum class TranscriptionLanguage(
    /** Short code passed to Cohere 2, Whisper and cloud APIs ("auto" for automatic detection). */
    val code: String,
    /** Human-readable label shown in Settings. */
    val label: String,
    /** BCP-47 locale tag for Android's SpeechRecognizer, or null when auto-detecting. */
    val androidLocaleTag: String?,
) {
    AUTO("auto", "Auto-detect", null),
    ITALIAN("it", "Italian", "it-IT"),
    ENGLISH("en", "English", "en-US"),
    FRENCH("fr", "French", "fr-FR"),
    GERMAN("de", "German", "de-DE"),
    SPANISH("es", "Spanish", "es-ES"),
    PORTUGUESE("pt", "Portuguese", "pt-PT"),
    DUTCH("nl", "Dutch", "nl-NL"),
    POLISH("pl", "Polish", "pl-PL"),
    GREEK("el", "Greek", "el-GR"),
    ARABIC("ar", "Arabic", "ar-SA"),
    CHINESE("zh", "Chinese", "zh-CN"),
    JAPANESE("ja", "Japanese", "ja-JP"),
    KOREAN("ko", "Korean", "ko-KR"),
    VIETNAMESE("vi", "Vietnamese", "vi-VN"),
    ;

    val isAuto: Boolean get() = this == AUTO

    companion object {
        val DEFAULT = ITALIAN

        /** Parses a short code ("it", "auto") or regional tag ("it-IT", "en_US"), case-insensitively. */
        fun fromCode(raw: String?): TranscriptionLanguage? {
            val normalized = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            val primary = normalized.substringBefore('-').substringBefore('_')
            return entries.firstOrNull { it.code == normalized || it.code == primary }
        }
    }
}
