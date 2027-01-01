package com.jarvis.assistant.brain

/**
 * Deterministic zero-LLM matcher for frequent Hinglish/Hindi/English/Urdu commands (M7).
 * Eliminates LLM latency (300-800ms) and rate-limit usage for simple media, reel, volume,
 * flashlight, and screen-lock actions while guarding against negations ("reel mat chalao").
 */
object LocalCommandMatcher {

    private val NEGATION_REGEX = Regex(
        """(?i)(?:\b(?:mat|nahi|nahin|nah|mt|don't|dont|not|never)\b|मत|नहीं|नही|مت|نہیں)"""
    )

    private val NEXT_REEL_PATTERNS = setOf(
        "next reel",
        "next reels",
        "agli reel",
        "agla reel",
        "agli reel chalao",
        "agla reel chalao",
        "agli reel chala do",
        "next reel chalao",
        "next reel chala do",
        "scroll reel",
        "next",
        "अगली रील",
        "अगली रील चलाओ",
        "अगला रील",
        "अगली रिल",
        "अगली रिल चलाओ",
        "اگلی ریل",
        "اگلی ریل چلاؤ",
        "اگلی ریل چلاو",
        "اپنی ریل چلاو",
        "اپنی ریل چلاؤ"
    )

    private val VOLUME_UP_PATTERNS = setOf(
        "volume up",
        "volume badhao",
        "volume badha do",
        "awaaz badhao",
        "awaaz badha do",
        "awaz badhao",
        "awaaz tez karo",
        "sound up",
        "volume increase",
        "वॉल्यूम बढ़ाओ",
        "आवाज बढ़ाओ",
        "والیوم بڑھاؤ"
    )

    private val VOLUME_DOWN_PATTERNS = setOf(
        "volume down",
        "volume kam",
        "volume kam karo",
        "volume kam kar do",
        "awaaz kam",
        "awaaz kam karo",
        "awaz kam karo",
        "sound down",
        "volume decrease",
        "वॉल्यूम कम",
        "वॉल्यूम कम करो",
        "आवाज कम",
        "आवाज कम करो",
        "والیوم کم",
        "والیوم کم کرو"
    )

    private val VOLUME_MUTE_PATTERNS = setOf(
        "mute",
        "mute karo",
        "mute kar do",
        "volume mute",
        "sound mute",
        "म्यूट",
        "म्यूट करो",
        "میوٹ کرو"
    )

    private val VOLUME_UNMUTE_PATTERNS = setOf(
        "unmute",
        "unmute karo",
        "unmute kar do",
        "volume unmute",
        "sound unmute",
        "अनम्यूट",
        "अनम्यूट करो"
    )

    private val PAUSE_PATTERNS = setOf(
        "pause",
        "pause karo",
        "pause kar do",
        "video pause",
        "video pause karo",
        "song pause",
        "music pause",
        "ruko",
        "roko",
        "रोको",
        "पॉज",
        "पॉज करो",
        "روکو",
        "پاز"
    )

    private val PLAY_PATTERNS = setOf(
        "play",
        "play karo",
        "resume",
        "resume karo",
        "wapas chalao",
        "प्ले करो",
        "پلے کرو"
    )

    private val STOP_MEDIA_PATTERNS = setOf(
        "stop",
        "stop music",
        "stop video",
        "music stop",
        "video stop",
        "song stop",
        "music band karo",
        "gaana band karo"
    )

    private val NEXT_TRACK_PATTERNS = setOf(
        "next song",
        "next track",
        "agla gaana",
        "agla song",
        "agla gaana chalao"
    )

    private val PREV_TRACK_PATTERNS = setOf(
        "previous song",
        "previous track",
        "pichla gaana",
        "pichla song",
        "prev song"
    )

    private val FLASHLIGHT_ON_PATTERNS = setOf(
        "flashlight on",
        "flashlight on karo",
        "torch on",
        "torch on karo",
        "torch jalao",
        "flashlight jalao",
        "टॉर्च ऑन",
        "टॉर्च जलाओ",
        "فلیش لائٹ آن"
    )

    private val FLASHLIGHT_OFF_PATTERNS = setOf(
        "flashlight off",
        "flashlight off karo",
        "torch off",
        "torch off karo",
        "torch band karo",
        "flashlight band karo",
        "टॉर्च ऑफ",
        "टॉर्च बंद करो",
        "فلیش لائٹ بند"
    )

    private val LOCK_SCREEN_PATTERNS = setOf(
        "lock screen",
        "screen lock",
        "screen lock karo",
        "phone lock",
        "phone lock karo",
        "स्क्रीन लॉक",
        "स्क्रीन लॉक करो",
        "اسکرین لاک"
    )

    fun match(rawText: String, isInActiveCall: Boolean = false): ActionDecision? {
        val norm = normalize(rawText)
        if (norm.isBlank()) return null

        // Never fire an action when the user negated the command (e.g. "reel mat chalao")
        if (NEGATION_REGEX.containsMatchIn(norm)) return null

        return when {
            norm in VOLUME_UP_PATTERNS -> localDecision(rawText, "volume_control", mapOf("action" to "up"))
            norm in VOLUME_DOWN_PATTERNS -> localDecision(rawText, "volume_control", mapOf("action" to "down"))
            norm in VOLUME_MUTE_PATTERNS -> localDecision(rawText, "volume_control", mapOf("action" to "mute"))
            norm in VOLUME_UNMUTE_PATTERNS -> localDecision(rawText, "volume_control", mapOf("action" to "unmute"))
            norm in FLASHLIGHT_ON_PATTERNS -> localDecision(rawText, "toggle_flashlight", mapOf("enabled" to true))
            norm in FLASHLIGHT_OFF_PATTERNS -> localDecision(rawText, "toggle_flashlight", mapOf("enabled" to false))
            norm in LOCK_SCREEN_PATTERNS -> localDecision(rawText, "lock_screen", emptyMap())
            !isInActiveCall && norm in NEXT_REEL_PATTERNS -> localDecision(rawText, "instagram_play_reels", mapOf("next" to true))
            !isInActiveCall && norm in PAUSE_PATTERNS -> localDecision(rawText, "media_control", mapOf("action" to "pause"))
            !isInActiveCall && norm in PLAY_PATTERNS -> localDecision(rawText, "media_control", mapOf("action" to "play"))
            !isInActiveCall && norm in STOP_MEDIA_PATTERNS -> localDecision(rawText, "media_control", mapOf("action" to "stop"))
            !isInActiveCall && norm in NEXT_TRACK_PATTERNS -> localDecision(rawText, "media_control", mapOf("action" to "next"))
            !isInActiveCall && norm in PREV_TRACK_PATTERNS -> localDecision(rawText, "media_control", mapOf("action" to "previous"))
            else -> null
        }
    }

    private fun normalize(raw: String): String {
        return raw.lowercase()
            .replace(Regex("[,.!?।۔\"“”'’]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun localDecision(
        rawText: String,
        toolName: String,
        toolArgs: Map<String, Any>
    ): ActionDecision {
        return ActionDecision(
            speech = null,
            toolName = toolName,
            toolArgs = toolArgs.ifEmpty { null },
            reasoning = "Local fast command match (zero LLM)",
            transcript = rawText.trim(),
            shouldIgnore = false
        )
    }
}
