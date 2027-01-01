package com.jarvis.assistant.brain

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GroqFastBrainTest {

    private lateinit var server: MockWebServer
    private var fakeNowMs = 1_000L
    private lateinit var sttCooldown: ModelCooldownTracker
    private lateinit var chatCooldown: ModelCooldownTracker
    private lateinit var brain: GroqFastBrain

    private val dummyWav = ByteArray(100) { 1 }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        fakeNowMs = 1_000L
        sttCooldown = ModelCooldownTracker(clockMs = { fakeNowMs })
        chatCooldown = ModelCooldownTracker(clockMs = { fakeNowMs })
        brain = GroqFastBrain(
            apiKey = "gsk_test_key_1234567890",
            memoryManager = null,
            baseUrl = server.url("/").toString(),
            sttCooldownTracker = sttCooldown,
            chatCooldownTracker = chatCooldown
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun transcribeFast_usesTurboDefaultWithHindiLanguageAndHinglishPrompt() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"text":"next reel","segments":[{"no_speech_prob":0.02,"avg_logprob":-0.12,"compression_ratio":1.0}]}"""
            )
        )
        val res = brain.transcribeFast(dummyWav)
        assertTrue(res.ok)
        assertEquals("next reel", res.text)

        val req = server.takeRequest()
        val body = req.body.readUtf8()
        assertEquals("/openai/v1/audio/transcriptions", req.path)
        assertTrue(body.contains("whisper-large-v3-turbo"))
        assertTrue(body.contains("name=\"language\""))
        assertTrue(body.contains("hi"))
        assertTrue(body.contains("name=\"prompt\""))
        assertTrue(body.contains("Hinglish commands:"))
    }

    @Test
    fun transcribeFast_429PutsModelOnCooldownAndSkipsAllWhenExhausted() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "30"))
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "30"))

        val first = brain.transcribeFast(dummyWav)
        assertFalse(first.ok)
        assertTrue(sttCooldown.isCoolingDown("whisper-large-v3-turbo"))
        assertTrue(sttCooldown.isCoolingDown("whisper-large-v3"))
        assertEquals(2, server.requestCount)

        val req1 = server.takeRequest().body.readUtf8()
        val req2 = server.takeRequest().body.readUtf8()
        assertTrue(req1.contains("whisper-large-v3-turbo"))
        assertTrue(req2.contains("whisper-large-v3") && !req2.contains("whisper-large-v3-turbo"))

        // While both are cooling down, next call must skip Groq in 0ms (0 extra HTTP requests)
        val second = brain.transcribeFast(dummyWav)
        assertFalse(second.ok)
        assertEquals(2, server.requestCount)

        // After cooldown expires, requests resume with turbo default
        fakeNowMs += 31_000L
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"text":"volume down","segments":[{"no_speech_prob":0.01,"avg_logprob":-0.10,"compression_ratio":1.0}]}"""
            )
        )
        val third = brain.transcribeFast(dummyWav)
        assertTrue(third.ok)
        assertEquals("volume down", third.text)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun processAudioCommand_dropsThankYouHallucinationWithoutCallingLlm() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"text":"Thank you.","segments":[{"no_speech_prob":0.04,"avg_logprob":-0.15,"compression_ratio":1.0}]}"""
            )
        )
        val decision = brain.processAudioCommand(
            wavBytes = dummyWav,
            screenElementsSummary = "Instagram",
            isMediaPlaying = true,
            speakerVerified = true
        )
        assertNotNull(decision)
        assertTrue(decision!!.shouldIgnore)
        assertNull(decision.toolName)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun processAudioCommand_matchesLocalCommandWithoutCallingLlm() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"text":"agli reel chalao","segments":[{"no_speech_prob":0.03,"avg_logprob":-0.14,"compression_ratio":1.0}]}"""
            )
        )
        val decision = brain.processAudioCommand(
            wavBytes = dummyWav,
            screenElementsSummary = "Instagram Reels",
            isMediaPlaying = true,
            speakerVerified = true
        )
        assertNotNull(decision)
        assertFalse(decision!!.shouldIgnore)
        assertEquals("instagram_play_reels", decision.toolName)
        assertEquals(true, decision.toolArgs?.get("next"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun processAudioCommand_suppressesEmptyToolChitChatDuringMediaAndRetries400Json() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"text":"aaj mausam kaisa hai","segments":[{"no_speech_prob":0.02,"avg_logprob":-0.12,"compression_ratio":1.0}]}"""
            )
        )
        // First LLM call rejects strict json_object format (HTTP 400) -> retries plain
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"json_validate_failed"}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":"{\"transcript\":\"aaj mausam kaisa hai\",\"should_ignore\":false,\"speech\":\"Koi baat nahi!\",\"tool_name\":null,\"tool_args\":{}}"}}]}"""
            )
        )
        val decision = brain.processAudioCommand(
            wavBytes = dummyWav,
            screenElementsSummary = "Instagram Reels",
            isMediaPlaying = true,
            speakerVerified = true
        )
        assertNotNull(decision)
        assertTrue(decision!!.shouldIgnore)
        assertNull(decision.speech)
        assertEquals(3, server.requestCount)
    }
}
