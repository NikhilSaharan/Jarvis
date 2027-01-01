package com.jarvis.assistant.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordDetectorTest {

    @Test
    fun containsAndStripWakeWord_workAcrossScripts() {
        assertTrue(WakeWordDetector.containsWakeWord("Jarvis"))
        assertTrue(WakeWordDetector.containsWakeWord("Hey Jarvis, agli reel chalao"))
        assertTrue(WakeWordDetector.containsWakeWord("ओके जार्विस वॉल्यूम कम करो"))
        assertTrue(WakeWordDetector.containsWakeWord("جاروس اگلی ریل"))
        assertTrue(WakeWordDetector.containsWakeWord("charges"))
        assertTrue(WakeWordDetector.containsWakeWord("charvis agli reel"))
        assertFalse(WakeWordDetector.containsWakeWord("agli reel chalao"))

        assertEquals("agli reel chalao", WakeWordDetector.stripWakeWord("Hey Jarvis, agli reel chalao"))
        assertEquals("", WakeWordDetector.stripWakeWord("Jarvis"))
    }

    @Test
    fun isInterruptPhrase_detectsStopAndRuko() {
        assertTrue(WakeWordDetector.isInterruptPhrase("ruko"))
        assertTrue(WakeWordDetector.isInterruptPhrase("Stop!"))
        assertTrue(WakeWordDetector.isInterruptPhrase("chup ho jao"))
        assertTrue(WakeWordDetector.isInterruptPhrase("रुको"))
        assertFalse(WakeWordDetector.isInterruptPhrase("Rahul ko WhatsApp par message bhejo"))
    }

    @Test
    fun evaluateGate_enforcesWakeWordWindowAndAllowsInterrupts() {
        var now = 1_000L
        val window = WakeWordDetector.CommandWindow(windowDurationMs = 7_000L, clockMs = { now })

        // Random reel speech with no wake word is dropped
        val drop = WakeWordDetector.evaluateGate("hello guys welcome back", WakeWordDetector.ListeningMode.WAKE_WORD, window)
        assertFalse(drop.shouldForward)
        assertEquals("NO_WAKE_WORD", drop.reason)

        // Wake-only opens 7s window without cloud forward
        val wakeOnly = WakeWordDetector.evaluateGate("Jarvis", WakeWordDetector.ListeningMode.WAKE_WORD, window)
        assertFalse(wakeOnly.shouldForward)
        assertTrue(wakeOnly.openWindow)
        assertTrue(window.isOpen())

        // Command inside 7s window forwards and consumes window
        now += 3_000L
        val followUp = WakeWordDetector.evaluateGate("next reel", WakeWordDetector.ListeningMode.WAKE_WORD, window)
        assertTrue(followUp.shouldForward)
        assertEquals("COMMAND_WINDOW_ACTIVE", followUp.reason)
        assertFalse(window.isOpen())

        // Inline wake + command forwards immediately with wake word stripped
        val inline = WakeWordDetector.evaluateGate("Hey Jarvis volume kam karo", WakeWordDetector.ListeningMode.WAKE_WORD, window)
        assertTrue(inline.shouldForward)
        assertTrue(inline.wakeWordDetected)
        assertEquals("volume kam karo", inline.strippedHint)

        // Interrupt always passes even when window is closed
        val stop = WakeWordDetector.evaluateGate("ruko", WakeWordDetector.ListeningMode.WAKE_WORD, window)
        assertTrue(stop.shouldForward)
        assertTrue(stop.isInterrupt)
    }

    @Test
    fun commandWindow_expiresAfter7Seconds() {
        var now = 0L
        val window = WakeWordDetector.CommandWindow(windowDurationMs = 7_000L, clockMs = { now })
        window.open()
        assertTrue(window.isOpen())
        now += 6_999L
        assertTrue(window.isOpen())
        now += 1L
        assertFalse(window.isOpen())
    }
}
