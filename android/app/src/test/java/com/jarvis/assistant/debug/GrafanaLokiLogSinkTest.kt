package com.jarvis.assistant.debug

import okhttp3.OkHttpClient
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
import java.util.Base64

class GrafanaLokiLogSinkTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient()
        GrafanaLokiLogSink.clearBufferForTest()
    }

    @After
    fun tearDown() {
        GrafanaLokiLogSink.clearBufferForTest()
        server.shutdown()
    }

    @Test
    fun normalizePushUrl_appendsPushPathAndRejectsInvalidSchemes() {
        assertEquals(
            "https://logs.example.com/loki/api/v1/push",
            GrafanaLokiLogSink.normalizePushUrl("https://logs.example.com/")
        )
        assertEquals(
            "https://logs.example.com/loki/api/v1/push",
            GrafanaLokiLogSink.normalizePushUrl("https://logs.example.com/loki/api/v1/push")
        )
        assertNull(GrafanaLokiLogSink.normalizePushUrl("ftp://logs.example.com"))
        assertNull(GrafanaLokiLogSink.normalizePushUrl(""))
    }

    @Test
    fun buildBasicAuthHeader_encodesUserAndTokenProperly() {
        val header = GrafanaLokiLogSink.buildBasicAuthHeader("12345", "secret-token")
        assertNotNull(header)
        val expected = "Basic " + Base64.getEncoder().encodeToString("12345:secret-token".toByteArray(Charsets.UTF_8))
        assertEquals(expected, header)
        assertNull(GrafanaLokiLogSink.buildBasicAuthHeader("", "secret-token"))
        assertNull(GrafanaLokiLogSink.buildBasicAuthHeader("12345", ""))
    }

    @Test
    fun inferLevel_mapsCategoriesAndKeywords() {
        assertEquals("error", GrafanaLokiLogSink.inferLevel("CORE", "Crash Prevented: boom"))
        assertEquals("warning", GrafanaLokiLogSink.inferLevel("STT", "HTTP 429 rate limit"))
        assertEquals("debug", GrafanaLokiLogSink.inferLevel("UI_TREE", "TREE_SNAPSHOT count=12"))
        assertEquals("info", GrafanaLokiLogSink.inferLevel("VOICE", "Command executed"))
    }

    @Test
    fun redactSecrets_masksKnownTokensAndApiKeys() {
        val raw = "groq=gsk_1234567890abcdef gemini=AIzaSyDummyKeyValue123456789 loki=glc_abcdefghijkl123456 Authorization: Bearer mySecretToken1234"
        val redacted = GrafanaLokiLogSink.redactSecrets(raw)
        assertFalse(redacted.contains("gsk_1234567890abcdef"))
        assertFalse(redacted.contains("AIzaSyDummyKeyValue123456789"))
        assertFalse(redacted.contains("glc_abcdefghijkl123456"))
        assertFalse(redacted.contains("mySecretToken1234"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun buildPushPayloadJson_groupsByLevelWithHealthmugLabels() {
        val cfg = GrafanaLokiLogSink.LokiConfig(
            enabled = true,
            url = "https://logs.example.com",
            user = "u1",
            token = "t1",
            solution = "Jarvis",
            project = "JarvisAndroid",
            environment = "mobile"
        )
        val entries = listOf(
            GrafanaLokiLogSink.LogEntry("1700000000000000000", "info", "VOICE", "hello \"sir\"\nnext"),
            GrafanaLokiLogSink.LogEntry("1700000001000000000", "error", "STT", "timeout")
        )
        val json = GrafanaLokiLogSink.buildPushPayloadJson(cfg, entries)
        assertTrue(json.contains(""""Solution":"Jarvis""""))
        assertTrue(json.contains(""""Environment":"mobile""""))
        assertTrue(json.contains(""""Project":"JarvisAndroid""""))
        assertTrue(json.contains(""""level":"info""""))
        assertTrue(json.contains(""""level":"error""""))
        assertTrue(json.contains("""hello \"sir\"\nnext"""))
    }

    @Test
    fun pushBatch_sendsPostWithAuthHeaderOnSuccess() {
        server.enqueue(MockResponse().setResponseCode(204))
        val cfg = GrafanaLokiLogSink.LokiConfig(
            enabled = true,
            url = server.url("/").toString(),
            user = "999",
            token = "tok_test"
        )
        val result = GrafanaLokiLogSink.pushBatch(
            client,
            cfg,
            listOf(GrafanaLokiLogSink.LogEntry("1700000000000000000", "info", "CORE", "boot ok"))
        )
        assertTrue(result.isSuccess)
        assertEquals(204, result.getOrNull())

        val req = server.takeRequest()
        assertEquals("/loki/api/v1/push", req.path)
        assertEquals("POST", req.method)
        assertEquals(GrafanaLokiLogSink.buildBasicAuthHeader("999", "tok_test"), req.getHeader("Authorization"))
        assertTrue(req.body.readUtf8().contains("boot ok"))
    }

    @Test
    fun pushBatch_returnsFailureOn429RateLimit() {
        server.enqueue(MockResponse().setResponseCode(429))
        val cfg = GrafanaLokiLogSink.LokiConfig(
            enabled = true,
            url = server.url("/").toString(),
            user = "999",
            token = "tok_test"
        )
        val result = GrafanaLokiLogSink.pushBatch(
            client,
            cfg,
            listOf(GrafanaLokiLogSink.LogEntry("1700000000000000000", "warning", "STT", "rate limited"))
        )
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("429") == true)
    }

    @Test
    fun flushOnce_skipsWhenConfigDisabled() {
        val cfg = GrafanaLokiLogSink.LokiConfig(enabled = false, url = "")
        val flushed = GrafanaLokiLogSink.flushOnce(client, cfg, 1000L)
        assertFalse(flushed)
        assertEquals(0, server.requestCount)
    }
}
