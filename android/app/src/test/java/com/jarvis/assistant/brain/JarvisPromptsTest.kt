package com.jarvis.assistant.brain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JarvisPromptsTest {

    @Test
    fun buildVoiceSystemPrompt_includesContextToolsAndOptionalAudioHeader() {
        val withAudio = JarvisPrompts.buildVoiceSystemPrompt(
            livingMemory = "User likes Hinglish",
            screenSummary = "Instagram Reels open",
            isMediaPlaying = true,
            speakerVerified = true,
            isInActiveCall = false,
            voskHint = "agli reel",
            includeAudioListenerHeader = true
        )
        assertTrue(withAudio.contains("isMediaPlaying=true"))
        assertTrue(withAudio.contains("speakerVerified=true"))
        assertTrue(withAudio.contains("Offline phonetic hint"))
        assertTrue(withAudio.contains("agli reel"))
        assertTrue(withAudio.contains("instagram_play_reels"))
        assertTrue(withAudio.contains("User likes Hinglish"))

        val withoutAudio = JarvisPrompts.buildVoiceSystemPrompt(
            livingMemory = "",
            screenSummary = "Home",
            isMediaPlaying = false,
            speakerVerified = false,
            isInActiveCall = true,
            includeAudioListenerHeader = false
        )
        assertFalse(withoutAudio.contains("Offline phonetic hint"))
        assertTrue(withoutAudio.contains("isInActiveCall=true"))
    }

    @Test
    fun buildTextCommandPrompt_containsUserInputAndSchema() {
        val prompt = JarvisPrompts.buildTextCommandPrompt(
            cleanInput = "volume kam karo",
            livingMemory = "",
            screenSummary = "YouTube"
        )
        assertTrue(prompt.contains("volume kam karo"))
        assertTrue(prompt.contains("volume_control"))
        assertTrue(prompt.contains("OUTPUT ONLY RAW JSON"))
    }
}
