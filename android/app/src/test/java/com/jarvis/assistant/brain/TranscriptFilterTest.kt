package com.jarvis.assistant.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptFilterTest {

    @Test
    fun evaluate_dropsCommonHallucinationPhrasesWithoutWakeWord() {
        val phrases = listOf(
            "Thank you.",
            "thank you",
            "I'm sorry.",
            "Okay.",
            "Yeah.",
            "Gracias.",
            "Thanks for watching!",
            "Subtitles by Amara.org"
        )
        for (phrase in phrases) {
            val res = TranscriptFilter.evaluate(phrase, noSpeechProb = 0.05f, avgLogProb = -0.15f, compressionRatio = 1.0f)
            assertFalse("Expected '$phrase' to be dropped", res.accepted)
            assertEquals("Expected HALLUCINATION_PHRASE for '$phrase'", TranscriptFilter.RejectReason.HALLUCINATION_PHRASE, res.reason)
        }
    }

    @Test
    fun evaluate_allowsUrduScriptHinglishCommands() {
        val realUrdu = TranscriptFilter.evaluate("اپنی ریل چلاو", noSpeechProb = 0.05f, avgLogProb = -0.25f, compressionRatio = 1.1f)
        assertTrue(realUrdu.accepted)
        assertEquals(TranscriptFilter.RejectReason.NONE, realUrdu.reason)

        val nextUrdu = TranscriptFilter.evaluate("اگلی ریل چلاؤ", noSpeechProb = 0.05f, avgLogProb = -0.20f, compressionRatio = 1.1f)
        assertTrue(nextUrdu.accepted)
    }

    @Test
    fun evaluate_rejectsUnrelatedForeignScriptsAndRandomArabicNoise() {
        val russian = TranscriptFilter.evaluate("Спасибо за просмотр", 0.05f, -0.2f, 1.0f)
        assertFalse(russian.accepted)
        assertEquals(TranscriptFilter.RejectReason.FOREIGN_SCRIPT, russian.reason)

        val japanese = TranscriptFilter.evaluate("ありがとうございます", 0.05f, -0.2f, 1.0f)
        assertFalse(japanese.accepted)
        assertEquals(TranscriptFilter.RejectReason.FOREIGN_SCRIPT, japanese.reason)

        val randomArabic = TranscriptFilter.evaluate("مرحبا كيف حالك اليوم", 0.05f, -0.2f, 1.0f)
        assertFalse(randomArabic.accepted)
        assertEquals(TranscriptFilter.RejectReason.FOREIGN_SCRIPT, randomArabic.reason)
    }

    @Test
    fun evaluate_rejectsLowConfidenceRepeatedTokensAndDecoderLeaks() {
        val noSpeech = TranscriptFilter.evaluate("agli reel chalao", noSpeechProb = 0.72f, avgLogProb = -0.20f, compressionRatio = 1.0f)
        assertFalse(noSpeech.accepted)
        assertEquals(TranscriptFilter.RejectReason.LOW_NO_SPEECH_CONFIDENCE, noSpeech.reason)

        val repeated = TranscriptFilter.evaluate("haan haan haan haan", 0.05f, -0.20f, 1.0f)
        assertFalse(repeated.accepted)
        assertEquals(TranscriptFilter.RejectReason.REPEATED_TOKENS, repeated.reason)

        val leak = TranscriptFilter.evaluate("<|hi|> reel chalao", 0.05f, -0.20f, 1.0f)
        assertFalse(leak.accepted)
        assertEquals(TranscriptFilter.RejectReason.DECODER_LEAK, leak.reason)
    }

    @Test
    fun evaluate_acceptsValidHinglishAndDevanagariCommands() {
        val hinglish = TranscriptFilter.evaluate("Rahul ko WhatsApp par message bhejo", 0.04f, -0.18f, 1.2f)
        assertTrue(hinglish.accepted)

        val devanagari = TranscriptFilter.evaluate("अगली रील चलाओ", 0.04f, -0.22f, 1.1f)
        assertTrue(devanagari.accepted)
    }
}
