package com.jarvis.assistant.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LocalCommandMatcherTest {

    @Test
    fun match_handlesReelsVariantsAcrossScripts() {
        for (phrase in listOf("next reel", "agli reel", "Agli reel chalao!", "अगली रिल चलाओ", "اگلی ریل", "اپنی ریل چلاو")) {
            val res = LocalCommandMatcher.match(phrase)
            assertNotNull("Expected match for '$phrase'", res)
            assertEquals("instagram_play_reels", res!!.toolName)
            assertEquals(true, res.toolArgs?.get("next"))
            assertNull(res.speech)
        }
    }

    @Test
    fun match_handlesVolumeMediaFlashlightAndLock() {
        val volDown = LocalCommandMatcher.match("volume kam karo")
        assertEquals("volume_control", volDown?.toolName)
        assertEquals("down", volDown?.toolArgs?.get("action"))

        val volUp = LocalCommandMatcher.match("awaaz badhao")
        assertEquals("volume_control", volUp?.toolName)
        assertEquals("up", volUp?.toolArgs?.get("action"))

        val mute = LocalCommandMatcher.match("mute")
        assertEquals("volume_control", mute?.toolName)
        assertEquals("mute", mute?.toolArgs?.get("action"))

        val pause = LocalCommandMatcher.match("pause")
        assertEquals("media_control", pause?.toolName)
        assertEquals("pause", pause?.toolArgs?.get("action"))

        val torchOn = LocalCommandMatcher.match("torch on")
        assertEquals("toggle_flashlight", torchOn?.toolName)
        assertEquals(true, torchOn?.toolArgs?.get("enabled"))

        val lock = LocalCommandMatcher.match("screen lock")
        assertEquals("lock_screen", lock?.toolName)
    }

    @Test
    fun match_blocksNegatedCommands() {
        assertNull(LocalCommandMatcher.match("reel mat chalao"))
        assertNull(LocalCommandMatcher.match("volume kam mat karo"))
        assertNull(LocalCommandMatcher.match("next reel nahi"))
        assertNull(LocalCommandMatcher.match("don't pause"))
        assertNull(LocalCommandMatcher.match("रील मत चलाओ"))
        assertNull(LocalCommandMatcher.match("اگلی ریل مت چلاؤ"))
    }

    @Test
    fun match_suppressesMediaCommandsDuringActiveCallButKeepsHardware() {
        assertNull(LocalCommandMatcher.match("next reel", isInActiveCall = true))
        assertNull(LocalCommandMatcher.match("pause", isInActiveCall = true))
        assertEquals("volume_control", LocalCommandMatcher.match("volume down", isInActiveCall = true)?.toolName)
        assertEquals("toggle_flashlight", LocalCommandMatcher.match("flashlight off", isInActiveCall = true)?.toolName)
    }

    @Test
    fun match_returnsNullForComplexOrOpenEndedCommands() {
        assertNull(LocalCommandMatcher.match("Rahul ko WhatsApp par message bhejo ki main 5 min mein aa raha hu"))
        assertNull(LocalCommandMatcher.match("aaj mausam kaisa hai"))
    }
}
