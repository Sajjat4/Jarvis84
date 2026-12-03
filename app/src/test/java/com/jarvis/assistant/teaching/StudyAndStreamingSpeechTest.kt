package com.jarvis.assistant.teaching

import com.jarvis.assistant.automation.voice.VoiceResponseEvent
import com.jarvis.assistant.automation.voice.VoiceResponseManager
import com.jarvis.assistant.automation.voice.VoiceResponseType
import com.jarvis.assistant.offline.audio.streamSentencesForTts
import com.jarvis.assistant.offline.llm.OfflineScreenSnapshot
import com.jarvis.assistant.offline.llm.OfflineToolBridge
import com.jarvis.assistant.util.BuiltInChromeEngine
import com.jarvis.assistant.util.PromptGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StudyAndStreamingSpeechTest {

    @Before
    fun setUp() {
        VoiceResponseManager.resetForTests()
    }

    @After
    fun tearDown() {
        VoiceResponseManager.resetForTests()
    }

    @Test
    fun `flow streamSentencesForTts splits on bangla english japanese and newline sentence boundaries`() = runBlocking {
        val tokens = flow {
            emit("দেখছি। ")
            emit("প্রশ্ন হলো version 3.5 বা example.com কেমন? ")
            emit("এটি ভালো!\n")
            emit("日本語の文です。")
            emit("どうですか？すごい！")
        }

        val emitted = mutableListOf<String>()
        tokens.streamSentencesForTts().collect { emitted.add(it) }

        assertEquals(
            listOf(
                "দেখছি।",
                "প্রশ্ন হলো version 3.5 বা example.com কেমন?",
                "এটি ভালো!",
                "日本語の文です。",
                "どうですか？",
                "すごい！"
            ),
            emitted
        )
    }

    @Test
    fun `streaming tts producer continues generating sentence 2 while consumer is speaking sentence 1`() = runBlocking {
        val firstSentenceStarted = CompletableDeferred<Unit>()
        val secondSentenceQueuedDuringFirstPlayback = CompletableDeferred<Boolean>()
        val releaseFirstPlayback = CompletableDeferred<Unit>()
        val playbackOrder = mutableListOf<String>()

        val ttsQueue = Channel<String>(Channel.UNLIMITED)
        val consumer = launch(Dispatchers.Default) {
            for (sentence in ttsQueue) {
                playbackOrder.add(sentence)
                if (sentence == "দেখছি।") {
                    firstSentenceStarted.complete(Unit)
                    releaseFirstPlayback.await()
                }
            }
        }

        val llmStream = flow {
            emit("দেখছি। ")
            firstSentenceStarted.await()
            // Emits while sentence 1 playback is still blocked in progress!
            emit("দ্বিতীয় বাক্য তৈরি হচ্ছে। ")
            emit("উত্তর ক।")
        }

        val queuedCount = java.util.concurrent.atomic.AtomicInteger(0)
        llmStream.streamSentencesForTts().collect { sentence ->
            ttsQueue.trySend(sentence)
            if (queuedCount.incrementAndGet() == 2) {
                // Verify releaseFirstPlayback has NOT completed yet when sentence 2 is already queued
                secondSentenceQueuedDuringFirstPlayback.complete(!releaseFirstPlayback.isCompleted)
                releaseFirstPlayback.complete(Unit)
            }
        }

        ttsQueue.close()
        consumer.join()

        assertTrue(
            "Sentence 2 must be generated & queued concurrently while sentence 1 is still speaking",
            secondSentenceQueuedDuringFirstPlayback.await()
        )
        assertEquals(listOf("দেখছি।", "দ্বিতীয় বাক্য তৈরি হচ্ছে।", "উত্তর ক।"), playbackOrder)
    }

    @Test
    fun `voice response manager enqueueStreamedSentence queues subsequent sentences with queueAdd true and no drops`() {
        val spokenEvents = mutableListOf<VoiceResponseEvent>()
        VoiceResponseManager.attachBackend(object : VoiceResponseManager.SpeakerBackend {
            override fun isLiveAudioPreferred(): Boolean = false
            override fun speakText(event: VoiceResponseEvent) {
                spokenEvents.add(event)
            }
            override fun emitUiMessage(message: String) {}
            override fun stopAll() {}
        })

        val r1 = VoiceResponseManager.enqueueStreamedSentence("task1", "s1", "দেখছি।", sequenceIndex = 1)
        val r2 = VoiceResponseManager.enqueueStreamedSentence("task1", "s1", "অপশন ক সঠিক নয়।", sequenceIndex = 2)
        val r3 = VoiceResponseManager.enqueueStreamedSentence("task1", "s1", "সঠিক উত্তর খ।", sequenceIndex = 3)

        assertTrue(r1.accepted)
        assertTrue(r2.accepted)
        assertTrue(r3.accepted)
        assertEquals(VoiceResponseType.STREAM_SENTENCE, r1.event.type)
        assertFalse("First sentence starts fresh", r1.event.queueAdd)
        assertTrue("Second sentence must append via QUEUE_ADD", r2.event.queueAdd)
        assertTrue("Third sentence must append via QUEUE_ADD", r3.event.queueAdd)

        runBlocking {
            // Yield briefly for VoiceResponseManager dispatcher coroutine to drain the channel
            var attempts = 0
            while (spokenEvents.size < 3 && attempts++ < 50) {
                delay(10)
            }
        }
        assertEquals(3, spokenEvents.size)
        assertEquals(listOf("দেখছি।", "অপশন ক সঠিক নয়।", "সঠিক উত্তর খ।"), spokenEvents.map { it.text })
    }

    @Test
    fun `study mode policy detects broken kanji or trailing furigana and cleans ruby spacing`() {
        val brokenLine = "これ\u200Bは    ＿＿＿   です。   ほん"
        assertTrue(StudyModePolicy.hasMissingKanjiOrTrailingFurigana(brokenLine))
        assertEquals("これは ＿＿＿ です。 ほん", StudyModePolicy.cleanBrokenScreenRubySpacing(brokenLine))

        val separatedRuby = "電車\nでんしゃ\n駅\nえき"
        assertTrue(StudyModePolicy.hasMissingKanjiOrTrailingFurigana(separatedRuby))

        assertTrue(StudyModePolicy.isStudyOrMcqQuery("এই প্রশ্নটার উত্তর দাও", ""))
        assertTrue(StudyModePolicy.isStudyOrMcqQuery("পড়ো", "1. 行く 2. 来る 3. 見る 4. 食べる"))
        assertFalse(StudyModePolicy.isStudyOrMcqQuery("ক্রোম ওপেন করো", "Home screen"))
    }

    @Test
    fun `study mode prompts enforce opener reconstruction all options final answer last and web search`() {
        val onlinePrompt = PromptGenerator.generateSystemPrompt(personality = "Friendly", userName = "সাজ্জাদ")
        assertTrue(onlinePrompt.contains("KANJI / FURIGANA SENTENCE RECONSTRUCTION"))
        assertTrue(onlinePrompt.contains("NEVER read broken, fragmented, or kanji-missing raw OCR/screen text aloud as-is"))
        assertTrue(onlinePrompt.contains("দেখছি।"))
        assertTrue(onlinePrompt.contains("VERIFY EVERY OPTION INDIVIDUALLY"))
        assertTrue(onlinePrompt.contains("ANSWER STRICTLY AT THE VERY END"))
        assertTrue(onlinePrompt.contains("builtin_chrome_search"))

        val offlinePrompt = OfflineToolBridge.buildOfflineSystemPrompt(
            userName = "সাজ্জাদ",
            personality = "Friendly",
            screenContext = OfflineScreenSnapshot(
                jpegBytes = null,
                uiSummaryText = "1) A  2) B   にほんご\nにほんご",
                isScreenShareActive = true
            ),
            isStudyMode = true,
            alreadySpokeOpener = true
        )
        assertTrue(offlinePrompt.contains("[STUDY MODE & MCQ RULES"))
        assertTrue(offlinePrompt.contains("already spoke 'দেখছি।'"))
        assertTrue(offlinePrompt.contains("CHECK ALL OPTIONS"))
        assertTrue(offlinePrompt.contains("ANSWER LAST"))
        assertTrue(offlinePrompt.contains("builtin_chrome_search"))
    }

    @Test
    fun `offline tool bridge normalizes web search aliases and chrome search allows study verification`() {
        val calls = OfflineToolBridge.extractToolCalls(
            """
            <tool_call>{"name":"search_web","arguments":{"query":"JLPT N3 漢字 読み方"}}</tool_call>
            <tool_call>{"name":"web_search","arguments":{"query":"photosynthesis balanced equation"}}</tool_call>
            """.trimIndent()
        )
        assertEquals(2, calls.size)
        assertEquals("builtin_chrome_search", calls[0].name)
        assertEquals("JLPT N3 漢字 読み方", calls[0].args.getString("query"))
        assertEquals("builtin_chrome_search", calls[1].name)

        // Study/MCQ queries must never be marked unnecessary for web search even if screen share is active
        assertNull(
            BuiltInChromeEngine.isLikelyUnnecessaryForSearch(
                query = "JLPT N4 grammar question option A B",
                screenShareActive = true
            )
        )
    }
}
