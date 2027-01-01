package com.jarvis.assistant.voice

import android.content.Context
import java.util.concurrent.atomic.AtomicLong

/**
 * On-device wake-word gate, command window, and always-heard interrupt detector (M3, M6).
 * Uses the already-bundled Vosk transcript so zero extra ML models or cloud calls are needed.
 */
object WakeWordDetector {

    private const val PREFS_NAME = "jarvis_config"
    private const val KEY_LISTENING_MODE = "voice_listening_mode"
    const val DEFAULT_COMMAND_WINDOW_MS = 7_000L

    enum class ListeningMode(val prefValue: String, val label: String) {
        WAKE_WORD("WAKE_WORD", "Wake Word (\"Jarvis\" + 7s window)"),
        CONTINUOUS("CONTINUOUS", "Continuous (No Wake Word)")
    }

    private val WAKE_WORD_REGEX = Regex(
        """(?i)(?:^|\s)(?:(?:hey|hi|ok|okay|oye|hello|sun|suno|हे|ओके|सुनो)\s+)?(?:jarvis|jarviss|jarvish|jarves|jarwish|jervis|jarviz|charvis|javis|jaavis|darvis|garvis|charges|jar\s+vis|jar\s+this|जार्विस|जारविस|جاروس)(?=\s|$|[,.!?।])"""
    )

    private val INTERRUPT_PHRASES = setOf(
        "ruko",
        "roko",
        "stop",
        "quiet",
        "chup",
        "chup ho jao",
        "shut up",
        "bas",
        "bas karo",
        "ruk jao",
        "रुको",
        "रोको",
        "चुप",
        "बंद करो",
        "روکو"
    )

    fun getListeningMode(context: Context): ListeningMode {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LISTENING_MODE, ListeningMode.WAKE_WORD.prefValue)
        return ListeningMode.values().firstOrNull { it.prefValue == raw } ?: ListeningMode.WAKE_WORD
    }

    fun setListeningMode(context: Context, mode: ListeningMode) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LISTENING_MODE, mode.prefValue)
            .apply()
    }

    fun containsWakeWord(rawText: String): Boolean {
        if (rawText.isBlank()) return false
        return WAKE_WORD_REGEX.containsMatchIn(rawText.trim())
    }

    fun stripWakeWord(rawText: String): String {
        if (rawText.isBlank()) return ""
        return rawText
            .replace(WAKE_WORD_REGEX, " ")
            .replace(Regex("^[\\s,.:;!?।-]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun isInterruptPhrase(rawText: String): Boolean {
        val norm = rawText.lowercase()
            .replace(Regex("[,.!?।۔\"“”'’]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (norm.isBlank()) return false
        if (norm in INTERRUPT_PHRASES) return true
        // Catch standalone leading stop/ruko interrupt even with trailing noise word
        val firstToken = norm.substringBefore(' ')
        return firstToken in setOf("ruko", "roko", "stop", "chup", "रुको", "रोको", "चुप") && norm.split(' ').size <= 3
    }

    /**
     * Thread-safe command window state (default 7s after hearing "Jarvis").
     */
    class CommandWindow(
        private val windowDurationMs: Long = DEFAULT_COMMAND_WINDOW_MS,
        private val clockMs: () -> Long = { System.currentTimeMillis() }
    ) {
        private val openUntilMs = AtomicLong(0L)

        fun open() {
            openUntilMs.set(clockMs() + windowDurationMs)
        }

        fun close() {
            openUntilMs.set(0L)
        }

        fun isOpen(): Boolean = clockMs() < openUntilMs.get()

        fun remainingMs(): Long = (openUntilMs.get() - clockMs()).coerceAtLeast(0L)
    }

    data class GateDecision(
        val shouldForward: Boolean,
        val openWindow: Boolean,
        val strippedHint: String,
        val wakeWordDetected: Boolean,
        val isInterrupt: Boolean,
        val reason: String
    )

    /**
     * Evaluates whether a captured utterance should be forwarded to cloud/local execution.
     */
    fun evaluateGate(
        voskHint: String,
        mode: ListeningMode,
        commandWindow: CommandWindow,
        forceForward: Boolean = false
    ): GateDecision {
        val clean = voskHint.trim()
        val isInterrupt = isInterruptPhrase(clean)
        if (forceForward) {
            return GateDecision(true, openWindow = false, strippedHint = clean, wakeWordDetected = false, isInterrupt = isInterrupt, reason = "FORCE_FORWARD")
        }
        if (isInterrupt) {
            return GateDecision(true, openWindow = false, strippedHint = clean, wakeWordDetected = false, isInterrupt = true, reason = "INTERRUPT")
        }
        if (mode == ListeningMode.CONTINUOUS) {
            return GateDecision(true, openWindow = false, strippedHint = clean, wakeWordDetected = containsWakeWord(clean), isInterrupt = false, reason = "CONTINUOUS_MODE")
        }

        val hasWake = containsWakeWord(clean)
        if (hasWake) {
            val remainder = stripWakeWord(clean)
            // Keep window open after wake-only utterance so next spoken command executes without repeating "Jarvis"
            val openWin = remainder.length < 3
            if (openWin) {
                commandWindow.open()
            } else {
                commandWindow.close()
            }
            return GateDecision(
                shouldForward = !openWin,
                openWindow = openWin,
                strippedHint = remainder,
                wakeWordDetected = true,
                isInterrupt = false,
                reason = if (openWin) "WAKE_WORD_OPEN_WINDOW" else "WAKE_WORD_INLINE_CMD"
            )
        }

        if (commandWindow.isOpen()) {
            commandWindow.close()
            return GateDecision(true, openWindow = false, strippedHint = clean, wakeWordDetected = false, isInterrupt = false, reason = "COMMAND_WINDOW_ACTIVE")
        }

        return GateDecision(false, openWindow = false, strippedHint = "", wakeWordDetected = false, isInterrupt = false, reason = "NO_WAKE_WORD")
    }
}
