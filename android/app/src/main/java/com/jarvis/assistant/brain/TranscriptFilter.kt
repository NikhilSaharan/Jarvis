package com.jarvis.assistant.brain

/**
 * Pure-Kotlin filter for STT transcripts (M4 & M5):
 * - Drops silence/noise hallucinations ("Thank you", "Okay", "Gracias", etc.) when no wake word was heard.
 * - Accepts Urdu-script Hinglish commands (e.g. "اپنی ریل چلاو") while still blocking unrelated foreign noise scripts.
 * - Rejects decoder leaks (`<|...|>`), repeated-token loops, and low-confidence Whisper segments.
 */
object TranscriptFilter {

    enum class RejectReason {
        NONE,
        TOO_SHORT,
        DECODER_LEAK,
        FOREIGN_SCRIPT,
        REPEATED_TOKENS,
        HALLUCINATION_PHRASE,
        LOW_NO_SPEECH_CONFIDENCE,
        LOW_AVG_LOG_PROB,
        HIGH_COMPRESSION_RATIO
    }

    data class FilterResult(
        val accepted: Boolean,
        val reason: RejectReason
    )

    // Strictly blocked non-Latin hallucination scripts (Russian, Japanese Kana, CJK, Korean Hangul)
    private val BLOCKED_FOREIGN_SCRIPT_REGEX =
        Regex("[\\u0400-\\u04FF\\u3040-\\u30FF\\u4E00-\\u9FFF\\uAC00-\\uD7AF]")

    // Arabic/Urdu block — allowed ONLY when it carries recognizable Hinglish/Urdu command tokens
    private val ARABIC_URDU_SCRIPT_REGEX = Regex("[\\u0600-\\u06FF]")

    private val URDU_COMMAND_KEYWORDS = listOf(
        "ریل", "ريل", "چلا", "آگے", "اگلی", "اگلا", "لائک", "والیوم", "کال", "کول",
        "میسج", "بند", "روکو", "پاز", "پلے", "کھولو", "واٹس", "انسٹا", "یوٹیوب",
        "فلیش", "ٹارچ", "لاک", "اسکرین", "برائٹ", "آواز", "میوٹ", "کم", "زیادہ", "بڑھا",
        "جاروس", "اپنی", "شروع", "سونگ", "گانا", "ویڈیو", "اٹھا", "کاٹ"
    )

    private val HALLUCINATION_EXACT_PHRASES = setOf(
        "thank you",
        "thankyou",
        "thanks",
        "thank you so much",
        "thank you very much",
        "thanks for watching",
        "thank you for watching",
        "i'm sorry",
        "im sorry",
        "sorry",
        "okay",
        "ok",
        "yeah",
        "yes",
        "yep",
        "no",
        "gracias",
        "muchas gracias",
        "bye",
        "bye bye",
        "goodbye",
        "see you",
        "see you soon",
        "you",
        "hmm",
        "uh",
        "um",
        "oh",
        "huh",
        "please subscribe",
        "like and subscribe",
        "subscribe"
    )

    private val HALLUCINATION_PREFIXES = listOf(
        "subtitles by",
        "transcribed by",
        "captions by",
        "amara org",
        "thank you for watching"
    )

    fun normalize(raw: String): String {
        return raw.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\s']"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun isHallucinationPhrase(raw: String): Boolean {
        val norm = normalize(raw)
        if (norm.isBlank()) return true
        if (norm in HALLUCINATION_EXACT_PHRASES) return true
        if (HALLUCINATION_PREFIXES.any { norm.startsWith(it) }) return true
        return false
    }

    fun isAllowedUrduCommand(text: String): Boolean {
        if (URDU_COMMAND_KEYWORDS.any { text.contains(it) }) return true
        return LocalCommandMatcher.match(text) != null
    }

    fun evaluate(
        rawText: String,
        noSpeechProb: Float,
        avgLogProb: Float,
        compressionRatio: Float,
        hasWakeWord: Boolean = false
    ): FilterResult {
        val cleanText = rawText.trim()
        if (cleanText.count { it.isLetterOrDigit() } < 2) {
            return FilterResult(false, RejectReason.TOO_SHORT)
        }
        if (cleanText.contains("<|")) {
            return FilterResult(false, RejectReason.DECODER_LEAK)
        }
        if (BLOCKED_FOREIGN_SCRIPT_REGEX.containsMatchIn(cleanText)) {
            return FilterResult(false, RejectReason.FOREIGN_SCRIPT)
        }
        if (ARABIC_URDU_SCRIPT_REGEX.containsMatchIn(cleanText) && !isAllowedUrduCommand(cleanText)) {
            return FilterResult(false, RejectReason.FOREIGN_SCRIPT)
        }

        val tokens = cleanText.lowercase().split(Regex("[\\s,।.!?]+")).filter { it.isNotBlank() }
        if (tokens.size >= 4 && tokens.distinct().size == 1) {
            return FilterResult(false, RejectReason.REPEATED_TOKENS)
        }

        if (!hasWakeWord && isHallucinationPhrase(cleanText)) {
            return FilterResult(false, RejectReason.HALLUCINATION_PHRASE)
        }

        if (noSpeechProb > 0.60f) {
            return FilterResult(false, RejectReason.LOW_NO_SPEECH_CONFIDENCE)
        }
        if (avgLogProb < -0.78f) {
            return FilterResult(false, RejectReason.LOW_AVG_LOG_PROB)
        }
        if (noSpeechProb > 0.35f && avgLogProb < -0.52f) {
            return FilterResult(false, RejectReason.LOW_NO_SPEECH_CONFIDENCE)
        }
        if (compressionRatio > 2.20f) {
            return FilterResult(false, RejectReason.HIGH_COMPRESSION_RATIO)
        }

        return FilterResult(true, RejectReason.NONE)
    }
}
