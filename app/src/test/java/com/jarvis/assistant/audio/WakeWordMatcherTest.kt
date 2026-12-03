package com.jarvis.assistant.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordMatcherTest {

    @Test
    fun matchesStrictHeyJarvisEnglishAndPhoneticVariants() {
        val strictHeyJarvisPhrases = listOf(
            "Hey Jarvis",
            "hey jarvis",
            "hei jarvis",
            "hey jarbes",
            "hey jarves",
            "hey jarvish",
            "hey jar vis",
            "heeeey jarrrvis",
            "Hey Jarvis, open YouTube"
        )
        for (phrase in strictHeyJarvisPhrases) {
            assertTrue("Expected strict Hey Jarvis phrase to match: '$phrase'", WakeWordMatcher.isWakePhrase(phrase))
        }
    }

    @Test
    fun matchesStrictHeyJarvisBengaliPhrases() {
        val bengaliHeyJarvisPhrases = listOf(
            "হেই জার্ভিস",
            "হেই জারভিস",
            "হেই জারবেস",
            "হেই জার্ভেস",
            "হেই জারভেস",
            "হেই জারবিস",
            "হেই জার্ভিস?",
            "হেই জারবেস।"
        )
        for (phrase in bengaliHeyJarvisPhrases) {
            assertTrue("Expected strict Bengali Hey Jarvis phrase to match: '$phrase'", WakeWordMatcher.isWakePhrase(phrase))
        }
    }

    @Test
    fun rejectsStandaloneJarvisOtherPrefixesAndNoise() {
        val rejected = listOf(
            null,
            "",
            "[unk]",
            "JARVIS",
            "Jarvis",
            "jarbes",
            "jarvish",
            "জার্ভিস",
            "জারভিস",
            "জারবেস",
            "Hello Jarvis",
            "Hi Jarvis",
            "Okay Jarvis",
            "Wake up Jarvis",
            "Ei Jarvis",
            "O Jarvis",
            "হ্যালো জার্ভিস",
            "এই জার্ভিস",
            "Jarvis shono",
            "hey google open youtube",
            "turn on the flashlight",
            "service status check"
        )
        for (phrase in rejected) {
            assertFalse("Expected non-Hey-Jarvis phrase to be rejected: '$phrase'", WakeWordMatcher.isWakePhrase(phrase))
        }
    }
}
