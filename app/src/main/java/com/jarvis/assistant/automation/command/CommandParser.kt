package com.jarvis.assistant.automation.command

import com.jarvis.assistant.automation.intelligence.BanglaIntentResolution
import com.jarvis.assistant.automation.intelligence.BanglaIntentResolver
import com.jarvis.assistant.automation.intelligence.ConversationContextManager
import com.jarvis.assistant.automation.phone.DomainNormalizer
import java.util.Locale

data class ParsedCommandResult(
    val command: JarvisCommand?,
    val confidence: Float,
    val matchedPattern: String = ""
)

object CommandParser {

    private const val CONFIDENCE_THRESHOLD = 0.90f

    // Words/queries that are too vague to safely act on without checking with the user first.
    // If speech recognition only picks up one of these (or something this short), it usually
    // means the mic missed the real title, not that the user actually wants to play "it".
    private val AMBIGUOUS_PLAY_WORDS = setOf(
        "something", "anything", "whatever", "that", "this", "it", "one",
        "song", "video", "music", "gana", "gane", "track",
        "kuch", "kuch bhi", "pata nahi", "i don't know", "idk", "um", "uh", "hmm", "huh"
    )

    /**
     * Returns true when a parsed YouTube play query is too vague/short to trust blindly
     * (likely a mis-heard or dropped title), meaning Jarvis should confirm with the user
     * before actually launching a video instead of guessing.
     */
    fun isAmbiguousPlayQuery(query: String): Boolean {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isBlank()) return true
        if (q.length < 3) return true
        if (AMBIGUOUS_PLAY_WORDS.contains(q)) return true
        val words = q.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return true
        if (words.size == 1 && words[0].length <= 3) return true
        if (words.all { AMBIGUOUS_PLAY_WORDS.contains(it) }) return true
        return false
    }

    fun parse(
        input: String,
        isAwaitingConfirmation: Boolean = false,
        isAwaitingDisambiguation: Boolean = false,
        contextManager: ConversationContextManager? = null
    ): ParsedCommandResult {
        val clean = input
            .replace(Regex("(?i)^(hey jarvis|hi jarvis|hello jarvis|ok jarvis|jarvis|service)[,\\s]*"), "")
            .replace(Regex("[.,!?:;\"'\\s]+$"), "")
            .trim()
            .lowercase(Locale.ROOT)

        if (clean.isBlank()) {
            return ParsedCommandResult(null, 0.0f)
        }

        // 0. Guardrail & Bangla/Banglish high-priority NLU checks (runs before confirmation so
        // emotional pushback or pause/cancel can NEVER be misinterpreted as confirmation).
        val nluPre = BanglaIntentResolver.resolve(input, contextManager)
        when (nluPre) {
            is BanglaIntentResolution.EmotionalStopGuardrail ->
                return ParsedCommandResult(JarvisCommand.StopAutomation, 1.0f, "EMOTIONAL_STOP_GUARDRAIL")
            is BanglaIntentResolution.ContextualEdit ->
                return ParsedCommandResult(JarvisCommand.ContextualTextEdit(nluPre.instruction), 0.98f, "CONTEXTUAL_TEXT_EDIT")
            is BanglaIntentResolution.CancelTask ->
                return ParsedCommandResult(JarvisCommand.StopAutomation, 1.0f, "BANGLA_CANCEL")
            is BanglaIntentResolution.PauseTask ->
                return ParsedCommandResult(JarvisCommand.PauseTask(nluPre.reason), 0.99f, "BANGLA_PAUSE")
            is BanglaIntentResolution.ResolveMissingAppChoice ->
                return ParsedCommandResult(JarvisCommand.ResolveMissingApp(nluPre.action), 0.99f, "MISSING_APP_CHOICE")
            is BanglaIntentResolution.UnsendLastMessage ->
                return ParsedCommandResult(
                    JarvisCommand.UnsendLastMessage(nluPre.targetContact, nluPre.platform, nluPre.forEveryone),
                    0.99f,
                    "UNSEND_LAST_MESSAGE"
                )
            is BanglaIntentResolution.ResumePausedTask ->
                return ParsedCommandResult(JarvisCommand.ResumePausedTask(nluPre.hint), 0.99f, "RESUME_PAUSED_TASK")
            is BanglaIntentResolution.AdjustJarvisSetting ->
                return ParsedCommandResult(
                    JarvisCommand.AdjustJarvisSetting(nluPre.key, nluPre.value, nluPre.openPanel),
                    0.99f,
                    "ADJUST_JARVIS_SETTING"
                )
            is BanglaIntentResolution.OpenJarvisHome ->
                return ParsedCommandResult(JarvisCommand.OpenJarvisHome(nluPre.panel), 0.99f, "OPEN_JARVIS_HOME")
            else -> {}
        }

        // 1. Confirmations & Cancellations (Priority when awaiting confirmation)
        if (isAwaitingConfirmation) {
            if (clean.matches(Regex("^(yes|yeah|yup|send|send it|confirm|do it|sure|okay|go ahead|please send|haan|haanji|kardo|theek hai|avunu|sare|chey|aamaa|sari|ho|thik ache|thik ahe|kar da|kar do).*"))) {
                return ParsedCommandResult(JarvisCommand.ConfirmAction(true), 1.0f, "CONFIRM")
            }
            if (clean.matches(Regex("^(no|nope|cancel|don't|dont|never mind|stop|abort|nahi|mat karo|ruko|vaddu|oddu|vendaam|nako|thamba|naahi|mat kara).*"))) {
                return ParsedCommandResult(JarvisCommand.ConfirmAction(false), 1.0f, "CANCEL")
            }
        }

        // 2. Disambiguation choice when multiple contacts match
        if (isAwaitingDisambiguation) {
            return ParsedCommandResult(JarvisCommand.DisambiguationChoice(clean), 0.95f, "DISAMBIGUATION")
        }

        // 2a. Context Corrections, Repeats, and Explicit Typing vs Send
        when (nluPre) {
            is BanglaIntentResolution.SwitchToPreviousTarget ->
                return ParsedCommandResult(JarvisCommand.SwitchToPreviousTarget, 0.98f, "SWITCH_PREVIOUS_TARGET")
            is BanglaIntentResolution.RepeatLastTask ->
                return ParsedCommandResult(JarvisCommand.RepeatLastTask, 0.97f, "REPEAT_LAST_TASK")
            is BanglaIntentResolution.NaturalMessage ->
                return ParsedCommandResult(
                    JarvisCommand.NaturalComposeMessage(nluPre.plan),
                    0.96f,
                    "NATURAL_COMPOSE_MESSAGE"
                )
            is BanglaIntentResolution.TypeText ->
                return ParsedCommandResult(
                    JarvisCommand.SmartTypeInActiveApp(nluPre.text, nluPre.mode, nluPre.targetApp),
                    0.96f,
                    "SMART_TYPE_INTENT"
                )
            else -> {}
        }

        // 2a-1. Supported APK Downloadable Catalog Query (returns ONLY app names, never URLs/sources)
        if ((clean.contains("অ্যাপ") || clean.contains("app") || clean.contains("apk") || clean.contains("এপিকে")) &&
            (clean.contains("নামানো যাবে") || clean.contains("ডাউনলোড করা যাবে") || clean.contains("নামাতে পার") ||
                clean.contains("downloadable") || clean.contains("which app") || clean.contains("what app") ||
                clean.contains("কোন কোন"))
        ) {
            return ParsedCommandResult(JarvisCommand.ListDownloadableApps, 0.99f, "LIST_DOWNLOADABLE_APPS")
        }

        // 2a-2. Instant 1-tap Uninstall App Command
        if (clean.contains("uninstall") || clean.contains("আনইনস্টল") || clean.contains("remove app") ||
            clean.contains("অ্যাপ ডিলিট") || clean.contains("অ্যাপটা ডিলিট") || clean.contains("app delete")
        ) {
            val targetApp = clean
                .replace(Regex("(?i)^(please|দয়া করে|দয়া করে|জারভিস|jarvis|hey jarvis)\\s*"), "")
                .replace(Regex("(?i)\\b(uninstall|remove|delete|app|application|the)\\b"), " ")
                .replace(Regex("(?:করে দাও|করুন|করো|দাও|আনইনস্টল|ডিলিট|অ্যাপটি|অ্যাপটা|অ্যাপ)"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (targetApp.isNotBlank()) {
                return ParsedCommandResult(JarvisCommand.UninstallApp(targetApp), 0.98f, "UNINSTALL_APP")
            }
        }

        // 2a-3. Direct Accessibility Permission Popup / Settings Request
        if ((clean.contains("accessibility") || clean.contains("অ্যাক্সেসিবিলিটি") || clean.contains("এক্সেসিবিলিটি")) &&
            (clean.contains("enable") || clean.contains("turn on") || clean.contains("open") || clean.contains("popup") ||
                clean.contains("দাও") || clean.contains("চালু") || clean.contains("অন") || clean.contains("খোলো"))
        ) {
            return ParsedCommandResult(
                JarvisCommand.OpenAccessibilityPopup("অ্যাক্সেসিবিলিটি পারমিশন চালু করা"),
                0.99f,
                "OPEN_ACCESSIBILITY_POPUP"
            )
        }

        // Guard against negated/conversational questions accidentally firing media/web regexes below
        val isMemoryRecallQuestion = clean.contains("birthday") || clean.contains("janamdin") ||
            clean.contains("remember") || clean.contains("favorite song") ||
            clean.contains("favourite song") || clean.contains("routine")
        if (!isMemoryRecallQuestion && (clean.contains("?") ||
            clean.matches(Regex("^(?:why|how|what|who|when|where|keno|kivabe|kibhabe|ki|kemon|কেন|কীভাবে|কিভাবে|কেমন|কি মানে|মানে কি)\\b.*")))
        ) {
            val hasExplicitVideoAction = clean.contains("ভিডিও বানাও") || clean.contains("ভিডিও তৈরি") ||
                clean.contains("make a video") || clean.contains("create video") ||
                clean.contains("ভিডিও এরর") || clean.contains("fix video") || clean.contains("ভিডিও ফিক্স")
            if (!hasExplicitVideoAction) {
                return ParsedCommandResult(null, 0.0f)
            }
        }

        val prefix = "^(?:please\\s+|can you\\s+|could you\\s+|just\\s+)?"

        // 2b. Voice Stop Automation Command (Bengali / English / Hinglish)
        if (isStopAutomationPhrase(clean)) {
            return ParsedCommandResult(JarvisCommand.StopAutomation, 0.99f, "STOP_AUTOMATION")
        }

        // 3. Flashlight / Torch Commands (Strict Anchoring & Natural Variations across Indian languages)
        val flashWords = "(?:flash\\s*light|flash\\s*lite|flashlight|flash|torch|light|batti)"
        if (clean.matches(Regex("$prefix(?:turn\\s+on|open|enable|switch\\s+on)\\s+(?:the\\s+)?$flashWords$")) ||
            clean.matches(Regex("$prefix(?:turn|switch)\\s+(?:the\\s+)?$flashWords\\s+on$")) ||
            clean.matches(Regex("$prefix$flashWords\\s+(?:on|chalu|jalao|chalu\\s+karo|chalu\\s+kar\\s+do|on\\s+karo|on\\s+chey|on\\s+pannu|jwalao|chalu\\s+kara|jara)$")) ||
            clean.matches(Regex("$prefix(?:turn\\s+torch\\s+on|turn\\s+$flashWords\\s+on)$"))
        ) {
            return ParsedCommandResult(JarvisCommand.Flash(true), 0.98f, "FLASH_ON")
        }
        if (clean.matches(Regex("$prefix(?:turn\\s+off|close|disable|switch\\s+off)\\s+(?:the\\s+)?$flashWords$")) ||
            clean.matches(Regex("$prefix(?:turn|switch)\\s+(?:the\\s+)?$flashWords\\s+off$")) ||
            clean.matches(Regex("$prefix$flashWords\\s+(?:off|band|bujhao|band\\s+karo|band\\s+kar\\s+do|off\\s+karo|off\\s+chey|off\\s+pannu|nibhao|band\\s+kara|buta)$")) ||
            clean.matches(Regex("$prefix(?:turn\\s+torch\\s+off|turn\\s+$flashWords\\s+off)$"))
        ) {
            return ParsedCommandResult(JarvisCommand.Flash(false), 0.98f, "FLASH_OFF")
        }

        // 3b. YouTube Subscribe (Strict Anchoring)
        if (clean.matches(Regex("$prefix(?:subscribe|hit\\s+subscribe|click\\s+subscribe|press\\s+subscribe|subscribe\\s+to\\s+(?:this|the)\\s+channel|subscribe\\s+(?:karo|kardo|kar\\s+do))$"))) {
            return ParsedCommandResult(JarvisCommand.SubscribeChannel, 0.97f, "YOUTUBE_SUBSCRIBE")
        }

        // 3b-2. Ad Skip & General Auto Ad Control
        if (clean.matches(Regex("$prefix(?:skip\\s+(?:(?:the|this|that)\\s+)?ads?|close\\s+(?:(?:the|this|that)\\s+)?ads?|dismiss\\s+(?:(?:the|this|that)\\s+)?ads?|ad\\s+skip\\s*(?:karo|kardo|kar\\s+do)?|অ্যাড\\s*স্কিপ\\s*করো|অ্যাড\\s*বন্ধ\\s*করো|বিজ্ঞাপন\\s*স্কিপ\\s*করো|বিজ্ঞাপন\\s*বন্ধ\\s*করো)$"))) {
            return ParsedCommandResult(JarvisCommand.SkipAd, 0.99f, "SKIP_AD")
        }
        if (clean.contains("auto ad") || clean.contains("ad blocker") || clean.contains("ad skip") ||
            clean.contains("অটো অ্যাড") || clean.contains("বিজ্ঞাপন স্কিপ")) {
            val disable = clean.contains("disable") || clean.contains("turn off") || clean.contains("off") ||
                clean.contains("বন্ধ") || clean.contains("stop")
            return ParsedCommandResult(JarvisCommand.SetAutoAdSkip(!disable), 0.98f, "SET_AUTO_AD_SKIP")
        }

        // 3c. YouTube Fullscreen Toggle (Strict Anchoring)
        if (clean.matches(Regex("$prefix(?:make\\s+it\\s+|go\\s+)?full\\s*screen(?:\\s+mode)?$")) ||
            clean.matches(Regex("$prefix(?:make|go)\\s+full\\s*screen$")) ||
            clean.matches(Regex("$prefix(?:expand|maximi[sz]e)\\s+(?:the\\s+)?(?:video|screen|player)$")) ||
            clean.matches(Regex("^full\\s*screen\\s+(?:karo|kardo|kar\\s+do)$"))
        ) {
            return ParsedCommandResult(JarvisCommand.ToggleFullscreen, 0.97f, "YOUTUBE_FULLSCREEN")
        }

        // 4. Brightness Controls (Strict Anchoring)
        val levelWords = "(\\d{1,3}|zero|mute|min|minimum|lowest|silence|nil|off|ten|twenty|twenty five|quarter|thirty|forty|fifty|half|sixty|seventy|seventy five|eighty|ninety|hundred|full|max|maximum|highest)"
        val brightnessPattern = Regex("$prefix(?:set|make|turn|put|bring)?\\s*(?:the\\s+)?(?:screen\\s+)?brightness\\s*(?:to|at|is|=)?\\s*$levelWords\\s*%?$")
            .find(clean)
            ?: Regex("^(?:screen\\s+)?brightness\\s+(?:ko\\s+)?$levelWords\\s*(?:percent|%|karo)?$").find(clean)
            ?: Regex("$prefix(?:make|set)\\s+(?:the\\s+)?(?:screen\\s+)?brightness\\s+$levelWords$").find(clean)

        if (brightnessPattern != null) {
            val token = brightnessPattern.groupValues[1]
            val level = parseNumericLevel(token)
            if (level != null) {
                return ParsedCommandResult(JarvisCommand.Brightness(level), 0.96f, "BRIGHTNESS_SET")
            }
        }

        if (clean == "increase brightness" || clean == "brightness up" ||
            clean == "make it brighter" || clean == "make screen brighter" ||
            clean == "turn up brightness" || clean == "raise brightness" ||
            clean == "brighter" || clean == "more brightness" ||
            clean == "bright up" || clean == "screen brighter" ||
            clean == "brightness badhao" || clean == "light badhao" ||
            clean == "brightness badha do" || clean == "light badha do") {
            return ParsedCommandResult(JarvisCommand.Brightness(0, isRelative = true, delta = 20), 0.95f, "BRIGHTNESS_UP")
        }
        if (clean == "decrease brightness" || clean == "brightness down" ||
            clean == "dim brightness" || clean == "lower brightness" ||
            clean == "make it dimmer" || clean == "make screen dimmer" ||
            clean == "turn down brightness" || clean == "reduce brightness" ||
            clean == "dim the screen" || clean == "dimmer" ||
            clean == "less brightness" || clean == "screen dimmer" ||
            clean == "brightness kam" || clean == "light kam" ||
            clean == "brightness kam karo" || clean == "light kam karo") {
            return ParsedCommandResult(JarvisCommand.Brightness(0, isRelative = true, delta = -20), 0.95f, "BRIGHTNESS_DOWN")
        }
        if (clean == "maximum brightness" || clean == "full brightness" ||
            clean == "brightness maximum" || clean == "brightness full" ||
            clean == "max brightness" || clean == "brightness max" ||
            clean == "brightest") {
            return ParsedCommandResult(JarvisCommand.Brightness(100), 0.95f, "BRIGHTNESS_MAX")
        }
        if (clean == "minimum brightness" || clean == "lowest brightness" ||
            clean == "brightness minimum" || clean == "brightness lowest" ||
            clean == "min brightness" || clean == "brightness min" ||
            clean == "brightness zero" || clean == "dimmest") {
            return ParsedCommandResult(JarvisCommand.Brightness(0), 0.95f, "BRIGHTNESS_MIN")
        }

        // 5. Volume Controls (Strict Anchoring)
        val volumePattern = Regex("$prefix(?:set|make|turn|put|bring)?\\s*(?:the\\s+)?(?:media\\s+|sound\\s+)?volume\\s*(?:to|at|is|=)?\\s*$levelWords\\s*%?$")
            .find(clean)
            ?: Regex("^(?:media\\s+|sound\\s+)?volume\\s+(?:ko\\s+)?$levelWords\\s*(?:percent|%|karo)?$").find(clean)
            ?: Regex("$prefix(?:make|set)\\s+(?:the\\s+)?(?:media\\s+|sound\\s+)?volume\\s+$levelWords$").find(clean)

        if (volumePattern != null) {
            val token = volumePattern.groupValues[1]
            val level = parseNumericLevel(token)
            if (level != null) {
                return ParsedCommandResult(JarvisCommand.Volume(level), 0.96f, "VOLUME_SET")
            }
        }

        if (clean == "volume up" || clean == "increase volume" ||
            clean == "louder" || clean == "turn up volume" ||
            clean == "turn up the volume" || clean == "raise volume" ||
            clean == "raise the volume" || clean == "more volume" ||
            clean == "volume increase" || clean == "increase the volume" ||
            clean == "make it louder" || clean == "up the volume" ||
            clean == "sound up" || clean == "audio up" ||
            clean == "volume badhao" || clean == "awaz badhao" ||
            clean == "volume badha do" || clean == "awaz badha do" ||
            clean == "crank up" || clean == "pump up the volume") {
            return ParsedCommandResult(JarvisCommand.Volume(0, isRelative = true, delta = 1), 0.95f, "VOLUME_UP")
        }
        if (clean == "volume down" || clean == "decrease volume" ||
            clean == "lower volume" || clean == "softer" ||
            clean == "turn down volume" || clean == "turn down the volume" ||
            clean == "reduce volume" || clean == "reduce the volume" ||
            clean == "less volume" || clean == "volume decrease" ||
            clean == "decrease the volume" || clean == "lower the volume" ||
            clean == "make it softer" || clean == "quieter" ||
            clean == "sound down" || clean == "audio down" ||
            clean == "volume kam" || clean == "awaz kam" ||
            clean == "volume kam karo" || clean == "awaz kam karo" ||
            clean == "make it quieter" || clean == "down the volume") {
            return ParsedCommandResult(JarvisCommand.Volume(0, isRelative = true, delta = -1), 0.95f, "VOLUME_DOWN")
        }
        if (clean == "mute" || clean == "mute volume" || clean == "silence media" ||
            clean == "mute the volume" || clean == "mute it" ||
            clean == "go silent" || clean == "silent mode" ||
            clean == "sound band" || clean == "volume band" ||
            clean == "volume zero" || clean == "awaz band") {
            return ParsedCommandResult(JarvisCommand.Volume(0), 0.95f, "VOLUME_MUTE")
        }
        if (clean == "full volume" || clean == "max volume" ||
            clean == "maximum volume" || clean == "volume max" ||
            clean == "volume full" || clean == "awaz full" ||
            clean == "loudest") {
            return ParsedCommandResult(JarvisCommand.Volume(100), 0.95f, "VOLUME_MAX")
        }

        // 6. Media Playback Controls (Strict Anchoring + Bengali shortcuts)
        if (clean == "pause" || clean == "pause music" || clean == "pause video" || clean == "pause playback" ||
            clean == "pause the music" || clean == "pause the video" || clean == "stop playing" ||
            clean == "ভিডিও পজ করো" || clean == "গান পজ করো" || clean == "ভিডিও থামাও" || clean == "পজ করো" || clean == "pause koro") {
            return ParsedCommandResult(JarvisCommand.PauseMedia, 0.98f, "MEDIA_PAUSE")
        }
        if (clean == "resume" || clean == "resume music" || clean == "resume playback" || clean == "continue playback" ||
            clean == "resume the music" || clean == "continue playing" || clean == "resume playing" ||
            clean == "ভিডিও চালাও" || clean == "রিজিউম করো" || clean == "আবার চালাও" || clean == "play koro") {
            return ParsedCommandResult(JarvisCommand.ResumeMedia, 0.98f, "MEDIA_RESUME")
        }
        if (clean == "next" || clean == "next video" || clean == "next song" || clean == "skip" ||
            clean == "skip this" || clean == "next track" || clean == "play next" || clean == "পরের ভিডিও") {
            return ParsedCommandResult(JarvisCommand.NextMedia, 0.98f, "MEDIA_NEXT")
        }
        if (clean == "previous" || clean == "previous video" || clean == "previous song" ||
            clean == "go back" || clean == "previous track" || clean == "play previous" || clean == "আগের ভিডিও") {
            return ParsedCommandResult(JarvisCommand.PreviousMedia, 0.98f, "MEDIA_PREVIOUS")
        }

        // 7. Memory Commands
        if (clean.startsWith("remember ") || clean.startsWith("remember that ")) {
            val fact = input.replace(Regex("(?i)^(hey jarvis|jarvis|please)?\\s*(remember that|remember)\\s*"), "").trim()
            return ParsedCommandResult(JarvisCommand.Remember(fact), 0.95f, "MEMORY_REMEMBER")
        }
        if (clean.startsWith("forget ") || clean.startsWith("forget that ") || clean.startsWith("forget my ")) {
            val target = input.replace(Regex("(?i)^(hey jarvis|jarvis|please)?\\s*(forget that|forget my|forget about|forget)\\s*"), "").trim()
            return ParsedCommandResult(JarvisCommand.Forget(target), 0.95f, "MEMORY_FORGET")
        }
        if (clean == "what do you remember about me" || clean == "what do you remember" || clean == "tell me what you remember") {
            return ParsedCommandResult(JarvisCommand.WhatDoYouRemember, 0.98f, "MEMORY_WHAT")
        }

        // Memory Recall: Birthday
        if (clean.matches(Regex("$prefix(?:when\\s+is|what\\s+is|when's|what's|tell\\s+me|do\\s+you\\s+know)\\s+(?:my\\s+)?birthday$")) ||
            clean.matches(Regex("$prefix(?:mera\\s+)?(?:birthday|janamdin)\\s+(?:kab\\s+hai|kab\\s+aata\\s+hai|kab\\s+h)$")) ||
            clean == "when is my birthday" || clean == "what is my birthday" || clean == "mera birthday kab hai") {
            return ParsedCommandResult(JarvisCommand.RecallBirthday, 0.98f, "MEMORY_RECALL_BIRTHDAY")
        }

        // Memory Recall: Favorite Song
        if (clean.matches(Regex("$prefix(?:what\\s+is|what's|tell\\s+me|do\\s+you\\s+know)\\s+(?:my\\s+)?favou?rite\\s+(?:song|music|gana|track)$")) ||
            clean.matches(Regex("$prefix(?:mera\\s+)?favou?rite\\s+(?:gana|song)\\s+(?:kaun\\s+sa\\s+hai|kya\\s+hai)$")) ||
            clean == "what is my favorite song" || clean == "what is my favourite song" || clean == "mera favorite gana kaun sa hai") {
            return ParsedCommandResult(JarvisCommand.RecallFavoriteSong, 0.98f, "MEMORY_RECALL_FAVORITE_SONG")
        }

        // Memory Recall: Routine
        if (clean.matches(Regex("$prefix(?:what\\s+is|what's|tell\\s+me|do\\s+you\\s+know)\\s+(?:my\\s+)?(?:daily\\s+)?routine$")) ||
            clean.matches(Regex("$prefix(?:mera\\s+)?(?:daily\\s+)?routine\\s+(?:kya\\s+hai|batao)$")) ||
            clean == "what is my routine" || clean == "what is my daily routine" || clean == "mera routine kya hai") {
            return ParsedCommandResult(JarvisCommand.RecallRoutine, 0.98f, "MEMORY_RECALL_ROUTINE")
        }

        // 8. Calling & Messaging (Strict Intent Filtering)

        // 0. WhatsApp Delete Message ("delete for everyone" must be checked before the
        //    generic "delete message" pattern so intent isn't lost)
        val deleteEveryoneRegex = Regex(
            "${prefix}delete\\s+(?:the\\s+)?(?:last\\s+|my\\s+|that\\s+)?(?:whatsapp\\s+)?message" +
                "(?:\\s+(?:on|from|in)\\s+whatsapp)?\\s*(?:from|for)\\s+everyone" +
                "(?:\\s+(?:to|for|from)\\s+([a-zA-Z0-9\\s]+))?$",
            RegexOption.IGNORE_CASE
        )
        val deleteEveryoneMatch = deleteEveryoneRegex.find(clean)
        if (deleteEveryoneMatch != null) {
            val contact = deleteEveryoneMatch.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
            return ParsedCommandResult(JarvisCommand.WhatsAppDeleteMessage(contact, forEveryone = true), 0.96f, "WHATSAPP_DELETE_EVERYONE")
        }

        val deleteForMeRegex = Regex(
            "${prefix}delete\\s+(?:the\\s+)?(?:last\\s+|my\\s+|that\\s+)?(?:whatsapp\\s+)?message" +
                "(?:\\s+(?:on|from|in)\\s+whatsapp)?" +
                "(?:\\s+(?:to|for)\\s+([a-zA-Z0-9\\s]+))?$",
            RegexOption.IGNORE_CASE
        )
        val deleteForMeMatch = deleteForMeRegex.find(clean)
        if (deleteForMeMatch != null) {
            val contact = deleteForMeMatch.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
            return ParsedCommandResult(JarvisCommand.WhatsAppDeleteMessage(contact, forEveryone = false), 0.94f, "WHATSAPP_DELETE_FOR_ME")
        }

        // A. WhatsApp Video Call
        val waVideoRegex = Regex("$prefix(?:whatsapp\\s+video\\s+call\\s+(?:to\\s+)?|video\\s+call\\s+(?:to\\s+)?([a-zA-Z0-9\\s]+?)\\s+on\\s+whatsapp|video\\s+call\\s+(?:to\\s+)?)([a-zA-Z0-9\\s]+?)$", RegexOption.IGNORE_CASE)
        val waVideoHinglish = Regex("^([a-zA-Z0-9]+)\\s+ko\\s+(?:whatsapp\\s+)?video\\s+call\\s*(?:karo|lagao|kardo)$", RegexOption.IGNORE_CASE)
        val waVideoMatch = waVideoRegex.find(clean) ?: waVideoHinglish.find(clean)
        if (waVideoMatch != null && (clean.contains("video") || clean.contains("whatsapp"))) {
            val contact = (waVideoMatch.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() } ?: waVideoMatch.groupValues[1])
                .replace(Regex("(?i)\\s+(on\\s+whatsapp|using\\s+whatsapp|karo|lagao|kardo)$"), "")
                .trim()
            if (contact.isNotBlank() && !listOf("me", "him", "her", "them", "someone", "anyone").contains(contact)) {
                return ParsedCommandResult(JarvisCommand.WhatsAppCall(contact, video = true), 0.96f, "WHATSAPP_VIDEO_CALL")
            }
        }

        // B. WhatsApp Voice Call
        val waVoiceRegex = Regex("$prefix(?:whatsapp\\s+call(?:\\s+to)?|make\\s+a\\s+whatsapp\\s+call\\s+to|call\\s+([a-zA-Z0-9\\s]+?)\\s+on\\s+whatsapp)\\s*([a-zA-Z0-9\\s]*)$", RegexOption.IGNORE_CASE)
        val waVoiceHinglish = Regex("^([a-zA-Z0-9]+)\\s+ko\\s+whatsapp\\s+call\\s*(?:karo|lagao|kardo)$", RegexOption.IGNORE_CASE)
        val waVoiceMatch = waVoiceRegex.find(clean) ?: waVoiceHinglish.find(clean)
        if (waVoiceMatch != null && clean.contains("whatsapp") && !clean.contains("message") && !clean.contains("msg")) {
            val c1 = waVoiceMatch.groupValues.getOrNull(2)?.trim() ?: ""
            val c2 = waVoiceMatch.groupValues.getOrNull(1)?.trim() ?: ""
            val rawContact = if (c1.isNotBlank()) c1 else c2
            val contact = rawContact.replace(Regex("(?i)\\s+(on\\s+whatsapp|using\\s+whatsapp|karo|lagao)$"), "").trim()
            if (contact.isNotBlank() && !listOf("me", "him", "her", "them", "someone").contains(contact)) {
                return ParsedCommandResult(JarvisCommand.WhatsAppCall(contact, video = false), 0.96f, "WHATSAPP_VOICE_CALL")
            }
        }

        // C. WhatsApp Messages (Anchored with clear recipient and message)
        val waComprehensiveRegex = Regex("$prefix(?:send\\s+(?:a\\s+)?(?:whatsapp\\s+)?message\\s+(?:to\\s+)?|send\\s+(?:a\\s+)?whatsapp\\s+(?:to\\s+)?|message\\s+(?:to\\s+)?|whatsapp\\s+(?:to\\s+)?)\\s*([a-zA-Z0-9]+)\\s+(?:that|saying|:)?\\s*(.+)$", RegexOption.IGNORE_CASE)
        val waComprehensiveHinglish = Regex("^([a-zA-Z0-9]+)\\s+ko\\s+(?:whatsapp\\s+)?(?:message|msg)?\\s*(?:bhejo|karo|bhej do)\\s*(?:saying|that|:)?\\s*(.+)$", RegexOption.IGNORE_CASE)
        val waSendMatch = waComprehensiveRegex.find(input) ?: waComprehensiveHinglish.find(input)
        if (waSendMatch != null) {
            val contact = waSendMatch.groupValues[1]
                .replace(Regex("(?i)\\s+(on\\s+whatsapp|via\\s+whatsapp|using\\s+whatsapp)$"), "")
                .trim()
            val message = waSendMatch.groupValues[2].trim()
            val nonContacts = listOf("me", "someone", "anyone", "him", "her", "that", "to", "the", "for")
            if (contact.isNotBlank() && message.isNotBlank() && !nonContacts.contains(contact.lowercase(Locale.ROOT))) {
                return ParsedCommandResult(JarvisCommand.WhatsAppMessage(contact, message), 0.96f, "WHATSAPP_MESSAGE")
            }
        }

        // D. Cellular Phone Call (SIM / Dialer)
        // Must start with call verb (e.g. "call mom", "dial 9876543210", "make a phone call to dad")
        val phoneCallRegex = Regex("$prefix(?:make\\s+(?:a\\s+)?(?:phone\\s+)?call\\s+to|phone\\s+call\\s+to|dial|call(?:\\s+to)?)\\s+([a-zA-Z0-9+\\s]+)$", RegexOption.IGNORE_CASE)
        val phoneCallHinglish = Regex("^([a-zA-Z0-9+\\s]+?)\\s+ko\\s+(?:phone\\s+|call\\s+)?(?:call\\s+karo|call\\s+lagao|phone\\s+karo|phone\\s+lagao)$", RegexOption.IGNORE_CASE)
        val phoneCallMatch = phoneCallRegex.find(clean) ?: phoneCallHinglish.find(clean)
        if (phoneCallMatch != null && !clean.contains("whatsapp") && !clean.contains("video")) {
            val target = phoneCallMatch.groupValues[1].trim()
                .replace(Regex("(?i)^(him|her|them|someone|anyone|later|back)$"), "")
                .trim()
            val nonTargetWords = listOf("it", "that", "this", "day", "off", "back", "later", "yesterday", "tomorrow", "jarvis")
            if (target.isNotBlank() && target.length >= 2 && !nonTargetWords.contains(target.lowercase(Locale.ROOT))) {
                return ParsedCommandResult(JarvisCommand.PhoneCall(target), 0.96f, "PHONE_CALL")
            }
        }

        // 9. YouTube Video Play & Search (Strict Intent Anchoring)
        // Compound command: "open youtube and play [song]" / "open youtube and search [query]"
        val openAndPlayMatch = Regex("$prefix(?:open\\s+youtube\\s+(?:and|&)?\\s*(?:play|search)\\s+)(.+)$", RegexOption.IGNORE_CASE).find(clean)
        if (openAndPlayMatch != null) {
            val query = openAndPlayMatch.groupValues[1].trim()
            if (query.isNotBlank()) {
                return ParsedCommandResult(JarvisCommand.PlayYouTube(query), 0.96f, "YOUTUBE_OPEN_AND_PLAY")
            }
        }

        // Explicit "play on youtube [query]" or "play in youtube [query]"
        val playOnYtMatch = Regex("$prefix(?:play\\s+(?:on|in|from)\\s+youtube\\s+)(.+)$", RegexOption.IGNORE_CASE).find(clean)
        if (playOnYtMatch != null) {
            val q = playOnYtMatch.groupValues[1]
                .replace(Regex("(?i)\\s+(song|video|gana)$"), "")
                .trim()
            if (q.isNotBlank()) {
                return ParsedCommandResult(JarvisCommand.PlayYouTube(q), 0.97f, "YOUTUBE_PLAY_ON")
            }
        }

        // Hinglish Suffix Play: "<query> (song|gana|video)? (play karo|chalao|laga do|chala do|play kardo|bajao)"
        val ytSuffixRegex = Regex("^(.+?)\\s+(?:song|gana|video|track)?\\s*(?:play\\s+karo|play\\s+kardo|chalao|laga\\s+do|chala\\s+do|bajao|baja\\s+do)$", RegexOption.IGNORE_CASE)
        val ytSuffixMatch = ytSuffixRegex.find(clean)
        if (ytSuffixMatch != null && !clean.startsWith("open ") && !clean.startsWith("launch ")) {
            var raw = ytSuffixMatch.groupValues[1].trim()
            raw = raw.replace(Regex("(?i)^(hey jarvis|jarvis|please|in|on|at|pe|par)\\s+"), "")
                .replace(Regex("(?i)^(youtube\\s+(?:pe|par|in|on)?)\\s*"), "")
                .replace(Regex("(?i)\\s+(ke\\s+gane|ka\\s+gana|song|video|gana)$"), "")
                .trim()
            if (raw.isNotBlank() && raw.length > 1 && !listOf("cricket", "match", "game", "football").contains(raw.lowercase(Locale.ROOT))) {
                return ParsedCommandResult(JarvisCommand.PlayYouTube(raw), 0.96f, "YOUTUBE_PLAY_HINGLISH_SUFFIX")
            }
        }

        // Favorite Song Shortcut ("play my favorite song", "mera favorite gana chalao")
        if (clean.matches(Regex("$prefix(?:play\\s+(?:my\\s+)?(?:favou?rite\\s+song|favou?rite|song)|(?:mera\\s+)?favou?rite\\s+(?:gana|song)\\s+(?:play\\s+karo|chalao|bajao|laga\\s+do))$")) ||
            clean == "play something i like" || clean == "play my song") {
            return ParsedCommandResult(JarvisCommand.PlayYouTube("my favorite song"), 0.98f, "YOUTUBE_PLAY_FAVORITE")
        }

        // Standard Play: "Play Believer", "Play Shape of You on YouTube", "youtube pe Believer chalao"
        val ytPlayRegex = Regex("$prefix(?:play|chalao|laga\\s+do|bajao)\\s+(?:a\\s+|the\\s+)?(?:song\\s+|video\\s+)?(.+)$", RegexOption.IGNORE_CASE)
        val ytPlayMatch = ytPlayRegex.find(clean)
        val isCasualSpeech = clean.contains("game") || clean.contains("match") || clean.contains("store") ||
                clean.contains("cricket") || clean.contains("football") || clean.contains("with") ||
                clean.contains("talking") || clean.contains("friend") || clean.contains("cousin") ||
                clean.startsWith("open ") || clean.startsWith("launch ")

        if (ytPlayMatch != null && !isCasualSpeech) {
            var rawQuery = ytPlayMatch.groupValues[1].trim()
                .replace(Regex("[.,!?:;\"'\\s]+$"), "")
            rawQuery = rawQuery
                .replace(Regex("(?i)^(in|on|at)\\s+youtube\\s+"), "")
                .replace(Regex("(?i)\\s+(on|in|pe|par|from|or|and)\\s+youtube$"), "")
                .replace(Regex("(?i)\\s+(song|video|gana|track|again)$"), "")
                .replace(Regex("[.,!?:;\"'\\s]+$"), "")
                .trim()
            if (rawQuery.isNotBlank() && rawQuery.length > 1 && rawQuery != "youtube" && rawQuery != "song" && rawQuery != "music") {
                return ParsedCommandResult(JarvisCommand.PlayYouTube(rawQuery), 0.95f, "YOUTUBE_PLAY")
            }
        }

        // YouTube Search: "search on youtube [query]" or "search [query] on youtube" or "search [query] video"
        val ytSearchPattern1 = Regex("$prefix(?:search\\s+on\\s+youtube|search\\s+in\\s+youtube|search\\s+youtube\\s+for|youtube\\s+pe\\s+search\\s+karo)\\s+(.+)$", RegexOption.IGNORE_CASE).find(clean)
        val ytSearchPattern2 = Regex("$prefix(?:search\\s+for|search)\\s+(.+?)\\s+(?:on|in)\\s+youtube$", RegexOption.IGNORE_CASE).find(clean)
        val ytSearchPattern3 = Regex("^(.+?)\\s+(?:youtube\\s+pe\\s+search\\s+karo|youtube\\s+search\\s+karo)$", RegexOption.IGNORE_CASE).find(clean)
        val ytSearchMatch = ytSearchPattern1 ?: ytSearchPattern2 ?: ytSearchPattern3
        if (ytSearchMatch != null) {
            val query = ytSearchMatch.groupValues[1].trim()
                .replace(Regex("(?i)\\s+(on\\s+youtube|in\\s+youtube|pe|par|search\\s+karo)$"), "")
                .trim()
            if (query.isNotBlank()) {
                return ParsedCommandResult(JarvisCommand.SearchYouTube(query), 0.96f, "YOUTUBE_SEARCH")
            }
        }

        // 10. Multi-Website and Web URL Navigation
        val cleanForDomain = clean
            .replace(Regex("\\s+dot\\s+"), ".")
            .replace(Regex("\\bdot\\s+(com|org|net|in|io|co|ai|edu|gov|app|dev|me)\\b"), ".$1")
            .replace("twenty first", "21st")
            .replace("twenty-first", "21st")

        val hasExplicitOpenVerb = cleanForDomain.startsWith("open ") ||
                cleanForDomain.startsWith("launch ") ||
                cleanForDomain.startsWith("go to ") ||
                cleanForDomain.startsWith("browse ") ||
                cleanForDomain.contains("website") ||
                cleanForDomain.contains("tab") ||
                cleanForDomain.contains("in chrome") ||
                cleanForDomain.contains("in browser")

        // Smart In-App Browser & Automation ("open smart browser", "open jarvis browser", "automate <url>")
        val smartBrowserCue = Regex(
            "(?:smart\\s+browser|jarvis\\s+browser|in[\\s-]+app\\s+browser|browser\\s+automation)",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(cleanForDomain)
        val automateUrlMatch = Regex(
            "(?i)^(?:automate|auto\\s+browse|browse\\s+smart)\\s+([a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}(?:/[^\\s]*)?)$"
        ).find(cleanForDomain)
        if (smartBrowserCue || automateUrlMatch != null) {
            val extractedUrl = automateUrlMatch?.groupValues?.getOrNull(1)?.let { DomainNormalizer.normalizeToUrl(it) }
                ?: DomainNormalizer.extractMultipleUrls(cleanForDomain).firstOrNull()
                ?: "https://www.google.com"
            return ParsedCommandResult(
                JarvisCommand.SmartBrowse(url = extractedUrl, goal = clean, autoRun = true),
                0.98f,
                "SMART_BROWSER"
            )
        }

        // Check for opening multiple websites: "open vercel.com and github.com", "open vercel, github and twitter"
        val multiUrls = DomainNormalizer.extractMultipleUrls(cleanForDomain)
        if (hasExplicitOpenVerb && multiUrls.size > 1) {
            val hasWebIntent = multiUrls.any { url ->
                cleanForDomain.contains(".com") || cleanForDomain.contains(".dev") ||
                cleanForDomain.contains(".org") || cleanForDomain.contains(".net") ||
                cleanForDomain.contains(".in") || cleanForDomain.contains(".io") ||
                cleanForDomain.contains("wersel") || cleanForDomain.contains("vercel") ||
                cleanForDomain.contains("github") || cleanForDomain.contains("chatgpt") ||
                cleanForDomain.contains("21st")
            }
            if (hasWebIntent) {
                return ParsedCommandResult(JarvisCommand.OpenWebUrls(multiUrls), 0.98f, "OPEN_MULTIPLE_URLS")
            }
        }

        // Single Domain / Web URL check (e.g. "open vercel.com", "open wersel.com", "open 21st.dev", "twenty first dot dev")
        val domainRegex = Regex(".*\\b([a-zA-Z0-9-]+\\.(?:com|org|net|in|io|co|ai|edu|gov|app|dev|me)(?:/[^\\s]*)?)\\b.*", RegexOption.IGNORE_CASE)
        val domainMatch = domainRegex.find(cleanForDomain)
        if (domainMatch != null && hasExplicitOpenVerb && !clean.contains("message") && !clean.contains("whatsapp")) {
            val rawDomain = domainMatch.groupValues[1].trim()
            val normalizedUrl = DomainNormalizer.normalizeToUrl(rawDomain)
            return ParsedCommandResult(JarvisCommand.OpenWebUrls(listOf(normalizedUrl)), 0.98f, "WEB_URL")
        }

        // Phonetic Domain / Spoken tech websites: "open wersel", "open vercel", "open 21st dev", "open chatgpt website"
        if (cleanForDomain.startsWith("open ") || cleanForDomain.startsWith("launch ") || cleanForDomain.startsWith("go to ") || cleanForDomain.startsWith("browse ")) {
            val target = cleanForDomain.replace(Regex("(?i)^(open|launch|go to|browse)\\s+(the\\s+)?"), "")
                .replace(Regex("(?i)^(the\\s+)?(website|site|web)\\s+"), "")
                .replace(Regex("(?i)\\s+(website|site|web|in browser|in chrome)$"), "")
                .trim()
            val hasExplicitWebCue = cleanForDomain.contains("website") || cleanForDomain.contains("site") ||
                    cleanForDomain.contains("in browser") || cleanForDomain.contains("in chrome")
            val isNativeAppInCatalog = com.jarvis.assistant.automation.intelligence.AppAliasResolver.lookupKnownCatalog(target) != null
            val isExplicitWeb = hasExplicitWebCue ||
                    (!isNativeAppInCatalog && DomainNormalizer.isKnownWebAlias(target))
            if (isExplicitWeb && target.isNotBlank()) {
                val normalizedUrl = DomainNormalizer.normalizeToUrl(target)
                return ParsedCommandResult(JarvisCommand.OpenWebUrls(listOf(normalizedUrl)), 0.97f, "WEB_KNOWN_ALIAS")
            }
        }

        // Web Search (Google in browser) - Must explicitly have search or google intent
        val searchWebRegex = Regex("$prefix(?:search\\s+on\\s+google|search\\s+the\\s+web\\s+for|search\\s+google\\s+for|search\\s+for|search|google)\\s+(.+?)(?:\\s+(?:on\\s+google|on\\s+the\\s+web|online|in\\s+browser))?$", RegexOption.IGNORE_CASE)
        val searchHinglish = Regex("^(.+?)\\s+(?:search\\s+karo|search\\s+kardo|google\\s+karo|google\\s+pe\\s+search\\s+karo)$", RegexOption.IGNORE_CASE)
        val searchWebMatch = searchWebRegex.find(clean) ?: searchHinglish.find(clean)
        if (searchWebMatch != null && !clean.contains("youtube")) {
            val query = searchWebMatch.groupValues[1]
                .replace(Regex("(?i)\\s*(on google|on the web|on the internet|online|on browser|pe search karo|search karo|please)$"), "")
                .trim()
            // Ignore casual speech like "search me", "search here"
            if (query.isNotBlank() && query.length > 1 && !listOf("me", "here", "it", "this", "that").contains(query.lowercase(Locale.ROOT))) {
                return ParsedCommandResult(JarvisCommand.SearchWeb(query), 0.95f, "WEB_SEARCH")
            }
        }

        // 10b. Go To Background / Standby (English, Bengali & Banglish)
        if (StandbyAndCloseCommandMatcher.isExplicitStandbyOrMinimizeCommand(input)) {
            return ParsedCommandResult(JarvisCommand.GoToBackground, 1.0f, "GO_TO_BACKGROUND")
        }

        // 10b-2. Close / Remove App from Minimized Recents
        val closeAppTarget = StandbyAndCloseCommandMatcher.extractCloseAppTarget(input)
        if (!closeAppTarget.isNullOrBlank()) {
            return ParsedCommandResult(JarvisCommand.CloseApp(closeAppTarget), 0.98f, "CLOSE_APP")
        }

        // 10c. Screenshot Capture (Point 10)
        if (clean.contains("screenshot") || clean.contains("screen shot") || clean.contains("স্ক্রিনশট") || clean.contains("take screenshot")) {
            val title = clean.replace(Regex("(?i)(take|a|screenshot|screen shot|স্ক্রিনশট|নাও|করো|please|capture)"), "").trim()
            return ParsedCommandResult(JarvisCommand.TakeScreenshot(title.ifBlank { null }), 0.98f, "SCREENSHOT")
        }

        // 10d. Clipboard Copy & Deep Page Scraping (Point 9)
        if (clean.contains("copy to clipboard") || clean.contains("copy everything") ||
            clean.contains("ক্লিপবোর্ডে কপি") || clean.contains("সবকিছু কপি") ||
            clean.contains("কপি করো") || clean.contains("copy this page") || clean.contains("copy text")) {
            return ParsedCommandResult(JarvisCommand.ClipboardCopy(), 0.98f, "CLIPBOARD_COPY")
        }

        // 10e. Clipboard Paste (Point 9.1)
        if (clean == "paste" || clean == "paste here" || clean == "paste this" || clean == "পেস্ট করো" || clean.contains("paste from clipboard")) {
            return ParsedCommandResult(JarvisCommand.ClipboardPaste, 0.98f, "CLIPBOARD_PASTE")
        }

        // 10f. Non-Destructive Text Appending / Smart Editing (Point 11)
        if (clean.contains("যোগ করো") || clean.contains("পয়েন্ট যোগ") || clean.startsWith("add point") || clean.startsWith("append ")) {
            val textToAppend = clean.replace(Regex("(?i)^(add point|append|যোগ করো|পয়েন্ট যোগ করো|এখানে যোগ করো)\\s*"), "").trim()
            return ParsedCommandResult(JarvisCommand.SmartEditText(textToAppend.ifBlank { clean }, append = true), 0.97f, "SMART_EDIT_APPEND")
        }

        // 10g. Screen Share Control (Point 8)
        if (clean.contains("screen share") || clean.contains("share screen") || clean.contains("স্ক্রিন শেয়ার") || clean.contains("stop screen share")) {
            val enable = !clean.contains("stop") && !clean.contains("band") && !clean.contains("বন্ধ")
            return ParsedCommandResult(JarvisCommand.ToggleScreenShare(enable), 0.98f, "SCREEN_SHARE")
        }

        // 10g-1b. Fix Saved Video Error / Retry Failed Video Pipeline
        if (clean.contains("fix video error") || clean.contains("fix the video error") ||
            clean.contains("fix motion video") || clean.contains("fix video bug") ||
            clean.contains("video error fix") || clean.contains("video error thik") ||
            clean.contains("ভিডিও এরর ফিক্স") || clean.contains("ভিডিও এরর ঠিক") ||
            clean.contains("ভিডিও বানানোর সমস্যা ঠিক") || clean.contains("ভিডিও তৈরির সমস্যা ঠিক") ||
            clean.contains("ভিডিও ফিক্স করো") ||
            ((clean.contains("video") || clean.contains("ভিডিও")) &&
                (clean.contains("error") || clean.contains("problem") || clean.contains("সমস্যা") || clean.contains("8%") || clean.contains("আটকে")) &&
                (clean.contains("fix") || clean.contains("repair") || clean.contains("ঠিক") || clean.contains("সমাধান") || clean.contains("solve") || clean.contains("thik")))
        ) {
            return ParsedCommandResult(JarvisCommand.FixVideoError(clean), 0.99f, "FIX_VIDEO_ERROR")
        }

        // 10g-2. Autonomous Motion Video Creation (AI Video Production)
        if (clean.contains("ভিডিও বানাও") || clean.contains("ভিডিও তৈরি করো") || clean.contains("ভিডিও তৈরি") ||
            clean.contains("মোশন ভিডিও") || clean.contains("টিউটোরিয়াল ভিডিও") || clean.contains("ভিডিও বানিয়ে দাও") ||
            clean.contains("make a video") || clean.contains("create video") || clean.contains("create motion video") ||
            clean.contains("generate video") || clean.contains("video banao") || clean.contains("video banau")
        ) {
            val rawTopic = clean
                .replace(Regex("(?i)^(please|দয়া করে|জারভিস|jarvis|hey jarvis|ai)\\s*"), "")
                .replace(Regex("(?i)^(make a video about|make a video on|create a video about|create motion video on|generate a video about|একটি ভিডিও বানাও|একটা ভিডিও বানাও|ভিডিও বানাও|ভিডিও তৈরি করো|মোশন ভিডিও বানাও|video banao|video banau)\\s*"), "")
                .replace(Regex("(?i)\\s*(ভিডিও বানাও|ভিডিও তৈরি করো|ভিডিও বানিয়ে দাও|মোশন ভিডিও বানাও|video banao|please)$"), "")
                .trim()

            // Detect duration if mentioned (e.g., ৩ মিনিট, তিন মিনিট, 3 min, 3 minute, 60s, 30s)
            val durationSec = when {
                clean.contains("তিন মিনিট") || clean.contains("৩ মিনিট") || clean.contains("3 min") || clean.contains("3 minute") -> 180
                clean.contains("এক মিনিট") || clean.contains("১ মিনিট") || clean.contains("1 min") || clean.contains("1 minute") || clean.contains("৬০ সেকেন্ড") || clean.contains("60 sec") -> 60
                clean.contains("ত্রিশ সেকেন্ড") || clean.contains("৩০ সেকেন্ড") || clean.contains("30 sec") || clean.contains("30s") -> 30
                else -> 90
            }

            val finalTopic = if (rawTopic.isBlank()) "AI Technology & Automation" else rawTopic
            val lang = if (clean.contains("english") || clean.contains("ইংরেজিতে")) "en" else "bn"
            return ParsedCommandResult(JarvisCommand.CreateMotionVideo(finalTopic, durationSec = durationSec, language = lang), 0.98f, "CREATE_MOTION_VIDEO")
        }

        // 10g-3. Uninterrupted Autonomous Execution Mode (Zero-Interruption)
        if (clean.contains("জিজ্ঞেস করার দরকার নেই") || clean.contains("জিজ্ঞেস না করে") ||
            clean.contains("বারবার জিজ্ঞেস") || clean.contains("নিজে থেকেই করে ফেলো") ||
            clean.contains("তুমিও করে ফেলো") || clean.contains("তুমিই করে ফেলো") ||
            clean.contains("nije theke") || clean.contains("nijeke nije") ||
            clean.contains("don't ask") || clean.contains("do it without asking") ||
            clean.contains("uninterrupted mode") || clean.contains("zero interruption")
        ) {
            val enabled = !clean.contains("বন্ধ") && !clean.contains("disable") && !clean.contains("off")
            return ParsedCommandResult(JarvisCommand.SetAutonomousExecutionMode(enabled), 0.99f, "SET_AUTONOMOUS_MODE")
        }

        // 10g-4. Direct APK Downloader & Package Installer (Bypasses Google Play Store & Ads)
        if (clean.contains("এপিকে ডাউনলোড") || clean.contains("apk ডাউনলোড") || clean.contains("apk নামাও") ||
            clean.contains("এপিকে নামাও") || clean.contains("download apk") || clean.contains("direct apk") ||
            clean.contains("apk install") || clean.contains("প্লে স্টোর ছাড়া")
        ) {
            val targetApp = clean
                .replace(Regex("(?i)^(please|দয়া করে|জারভিস|jarvis|hey jarvis)\\s*"), "")
                .replace(Regex("(?i)^(এপিকে ডাউনলোড করো|apk ডাউনলোড করো|এপিকে নামাও|apk নামাও|download apk|install apk|direct apk)\\s*"), "")
                .replace(Regex("(?i)\\s*(এপিকে ডাউনলোড করো|এপিকে নামাও|apk ডাউনলোড করো|apk নামাও|download apk|please)$"), "")
                .trim()
            val finalApp = if (targetApp.isBlank()) "NewPipe" else targetApp
            return ParsedCommandResult(JarvisCommand.DownloadApk(finalApp), 0.98f, "DOWNLOAD_APK")
        }

        // 10g-5. Autonomous Website Creation Engine
        if (clean.contains("ওয়েবসাইট তৈরি") || clean.contains("ওয়েবসাইট বানাও") || clean.contains("ওয়েবসাইট তৈরি") ||
            clean.contains("নতুন ওয়েবসাইট") || clean.contains("নতুন ওয়েবসাইট") || clean.contains("ওয়েবসাইট বানাও") ||
            clean.contains("create website") || clean.contains("make website") || clean.contains("build website")
        ) {
            val rawTopic = clean
                .replace(Regex("(?i)^(please|দয়া করে|জারভিস|jarvis|hey jarvis|ai)\\s*"), "")
                .replace(Regex("(?i)^(আমি একটা নতুন ওয়েবসাইট তৈরি করতে চাচ্ছি|একটা নতুন ওয়েবসাইট তৈরি করতে চাচ্ছি|নতুন ওয়েবসাইট তৈরি করতে চাই|ওয়েবসাইট তৈরি করো|ওয়েবসাইট বানাও|create website|make a website|build website)\\s*"), "")
                .replace(Regex("(?i)\\s*(ওয়েবসাইট তৈরি করো|ওয়েবসাইট বানাও|ওয়েবসাইট তৈরি করো|website banao|please)$"), "")
                .trim()
            val category = when {
                clean.contains("portfolio") || clean.contains("পোর্টফোলিও") -> "portfolio"
                clean.contains("video") || clean.contains("ভিডিও") -> "video"
                clean.contains("shop") || clean.contains("store") || clean.contains("ই-কমার্স") -> "ecommerce"
                clean.contains("saas") || clean.contains("software") -> "saas"
                else -> "agency"
            }
            val finalTopic = if (rawTopic.isBlank()) "Smart Digital Agency" else rawTopic
            return ParsedCommandResult(JarvisCommand.CreateWebsite(finalTopic, category = category, autoGenerateMarketing = true), 0.98f, "CREATE_WEBSITE")
        }

        // 10g-6. Autonomous Marketing Campaign & Promotion Engine
        if (clean.contains("মার্কেটিং করো") || clean.contains("মার্কেটিং করতে চাই") || clean.contains("মার্কেটিং প্ল্যান") ||
            clean.contains("মার্কেটিং ক্যাম্পেইন") || clean.contains("promote website") || clean.contains("marketing plan") ||
            clean.contains("digital marketing") || clean.contains("মার্কেটিং")
        ) {
            val target = clean
                .replace(Regex("(?i)^(please|দয়া করে|জারভিস|jarvis|hey jarvis)\\s*"), "")
                .replace(Regex("(?i)^(মার্কেটিং করতে চাই|মার্কেটিং করো|মার্কেটিং প্ল্যান বানাও|create marketing campaign for|promote)\\s*"), "")
                .replace(Regex("(?i)\\s*(মার্কেটিং করো|মার্কেটিং করতে চাই|মার্কেটিং প্ল্যান বানাও|please)$"), "")
                .trim()
            val finalTarget = if (target.isBlank()) "My New Website Project" else target
            return ParsedCommandResult(JarvisCommand.GenerateMarketing(finalTarget), 0.98f, "GENERATE_MARKETING")
        }

        // 10h. Video Editing Automation & Reference Replication (Point 2)
        if (clean.contains("video edit") || clean.contains("edit video") || clean.contains("ভিডিও এডিট") || clean.contains("ভিডিও এডিটিং")) {
            val instruction = clean.replace(Regex("(?i)(video edit|edit video|ভিডিও এডিট করো|ভিডিও এডিট|please)"), "").trim()
            return ParsedCommandResult(JarvisCommand.VideoEditing("My Video Project", instruction), 0.97f, "VIDEO_EDITING")
        }

        // 10i. Canvas Design & Photo Editing (Point 3)
        if (clean.contains("design picture") || clean.contains("edit photo") || clean.contains("ছবি ডিজাইন") || clean.contains("ক্যানভাস") || clean.contains("canvas design")) {
            val instruction = clean.replace(Regex("(?i)(design picture|edit photo|ছবি ডিজাইন করো|ছবি এডিট|canvas|ক্যানভাস)"), "").trim()
            return ParsedCommandResult(JarvisCommand.CanvasDesign("My Design Project", instruction), 0.97f, "CANVAS_DESIGN")
        }

        // 10j. Teaching Mode (Point 4)
        if (clean.startsWith("teach routine") || clean.startsWith("learn this") || clean.startsWith("কাজ শেখো") || clean.startsWith("শিখে নাও")) {
            val payload = clean.replace(Regex("(?i)^(teach routine|learn this|কাজ শেখো|শিখে নাও)\\s*"), "").trim()
            val routineName = payload.substringBefore(":").substringBefore("then").substringBefore("এরপর").trim()
            val instructions = payload.substringAfter(":").ifBlank { payload }
            return ParsedCommandResult(JarvisCommand.TeachRoutine(routineName.ifBlank { "Custom Routine" }, instructions), 0.98f, "TEACH_ROUTINE")
        }
        if (clean.startsWith("run routine") || clean.startsWith("do routine") || clean.startsWith("কাজটি করো")) {
            val routineName = clean.replace(Regex("(?i)^(run routine|do routine|কাজটি করো|চালু করো)\\s*"), "").trim()
            return ParsedCommandResult(JarvisCommand.ExecuteRoutine(routineName), 0.98f, "EXECUTE_ROUTINE")
        }

        // 10k. Task History & Project Resumption (Point 7)
        if (clean.contains("resume") || clean.contains("আগের কাজ") || clean.contains("previous project") || clean.contains("আগের ভিডিও") || clean.contains("restore project")) {
            val query = clean.replace(Regex("(?i)(resume|previous project|open my previous|আমার আগের কাজ|আগের ভিডিও|আগের কাজ|খোলো)"), "").trim()
            return ParsedCommandResult(JarvisCommand.ResumeProject(query.ifBlank { null }), 0.98f, "RESUME_PROJECT")
        }

        // 10l. Device Permissions Status Check (Point 6)
        if (clean == "check permissions" || clean == "permission status" || clean == "পারমিশন চেক" || clean == "পারমিশন স্ট্যাটাস") {
            return ParsedCommandResult(JarvisCommand.CheckPermissions, 0.99f, "CHECK_PERMISSIONS")
        }

        // 10m. System Settings Pages (Point 6)
        if (clean.contains("settings") || clean.contains("সেটিংস") || clean.endsWith("setting")) {
            val settingQuery = clean.replace(Regex("(?i)(open|launch|খোলো|please|the|system)"), "").trim()
            return ParsedCommandResult(JarvisCommand.OpenSystemSetting(settingQuery), 0.96f, "SYSTEM_SETTINGS")
        }

        // 10n. Clone / Dual / Main Apps (Point 5)
        if (clean.contains("clone") || clean.contains("dual") || clean.contains("ক্লোন") || clean.contains("ডুয়াল") || clean.contains("মূল") || clean.contains("main")) {
            val isClone = !clean.contains("main") && !clean.contains("মূল") && !clean.contains("original")
            val appNumber = if (isClone) 2 else 1
            val app = clean.replace(Regex("(?i)(open|launch|খোলো|clone|dual|main|original|ক্লোন|ডুয়াল|মূল|app|application)"), "").trim()
            if (app.isNotBlank()) {
                return ParsedCommandResult(JarvisCommand.OpenCloneApp(app, appNumber), 0.97f, "OPEN_CLONE_APP")
            }
        }

        // 11. Open Apps (Strict: Must start with open/launch/start, not casual words)
        val openAppRegex = Regex("$prefix(?:open|launch|start)\\s+(?:the\\s+)?([\\p{L}\\p{M}0-9\\s._-]+)$", RegexOption.IGNORE_CASE)
        val openMatch = openAppRegex.find(clean)
        if (openMatch != null) {
            var app = openMatch.groupValues[1].trim()
            app = app.replace(Regex("(?i)\\s+(app|application|please|for me|now)$"), "").trim()
            val nonAppWords = listOf("door", "window", "gate", "bottle", "box", "bag", "something", "anything", "background", "tab", "website", "site")
            val isKnownApp = com.jarvis.assistant.automation.intelligence.AppAliasResolver.lookupKnownCatalog(app) != null
            val isWebDomain = app.contains(".com") || app.contains(".dev") || app.contains(".org") ||
                    app.contains(".net") || app.contains(".io") || (!isKnownApp && DomainNormalizer.isKnownWebAlias(app))
            if (app.isNotBlank() && !nonAppWords.contains(app.lowercase(Locale.ROOT)) && !isWebDomain) {
                return ParsedCommandResult(JarvisCommand.OpenApp(app), 0.95f, "OPEN_APP")
            }
        }

        // 12. Bangla / Banglish Open App or Explicit Website fallback
        when (nluPre) {
            is BanglaIntentResolution.OpenApp ->
                return ParsedCommandResult(JarvisCommand.OpenApp(nluPre.appQuery), 0.95f, "BANGLA_OPEN_APP")
            is BanglaIntentResolution.OpenWebsite ->
                return ParsedCommandResult(JarvisCommand.OpenWebUrls(listOf(nluPre.urlOrSite)), 0.96f, "BANGLA_OPEN_WEB")
            is BanglaIntentResolution.GoogleSearch ->
                return ParsedCommandResult(JarvisCommand.SearchWeb(nluPre.query), 0.95f, "BANGLA_WEB_SEARCH")
            else -> {}
        }

        return ParsedCommandResult(null, 0.0f)
    }

    fun isStopAllAutomationPhrase(rawInput: String): Boolean {
        val clean = rawInput.trim().lowercase(Locale.ROOT)
        if (clean.isBlank()) return false
        val hasAllScope = listOf(
            "all", "everything", "sab", "sob", "shop", "shob", "sakol", "shokol",
            "সব", "সকল", "সবগুলো", "সবকিছু", "সমস্ত"
        ).any { kw ->
            if (kw.any { it.code > 127 }) clean.contains(kw)
            else Regex("\\b${Regex.escape(kw)}\\b").containsMatchIn(clean)
        }
        return hasAllScope && isStopAutomationPhrase(rawInput)
    }

    fun isStopAutomationPhrase(rawInput: String): Boolean {
        val clean = rawInput.trim().lowercase(Locale.ROOT)
        if (clean.isBlank()) return false
        val nlu = BanglaIntentResolver.resolve(rawInput)
        if (nlu is BanglaIntentResolution.EmotionalStopGuardrail ||
            nlu is BanglaIntentResolution.CancelTask ||
            nlu is BanglaIntentResolution.PauseTask
        ) {
            return true
        }
        val exactOrPhraseMatches = listOf(
            "এই অটোমেশনটা বাদ দাও", "অটোমেশনটা বাদ দাও", "অটোমেশন বাদ দাও",
            "অটোমেশন বন্ধ করো", "অটোমেশন বন্ধ", "অটোমেশন থামাও",
            "কাজটা বাদ দাও", "এই কাজটা বাদ দাও", "কাজ বন্ধ করো",
            "সব অটোমেশন বন্ধ", "সকল অটোমেশন বন্ধ", "সব প্রসেস বন্ধ", "কাজ বন্ধ করেন",
            "stop automation", "cancel automation", "abort automation",
            "end automation", "automation off", "automation stop",
            "automation band", "automation bondho", "automation bandh", "automation close",
            "process band", "process bondho", "process stop", "process cancel",
            "stop process", "cancel process", "abort process", "bandhwara",
            "oita bondho koro", "eta bondho koro", "sab band karo", "sob bondho koro",
            "stop the automation", "cancel the automation", "cancel the task",
            "stop the task", "abort task", "অটোমেশন অফ করো", "অটোমেশন বাতিল করো"
        )
        if (exactOrPhraseMatches.any { clean.contains(it) }) return true
        val hasAutomationOrProcess = clean.contains("automation") || clean.contains("process") ||
            clean.contains("অটোমেশন") || clean.contains("প্রসেস")
        val hasStopVerb = listOf("stop", "cancel", "abort", "end", "off", "band", "bandh", "bondho", "close", "বন্ধ", "থামা", "বাদ")
            .any { clean.contains(it) }
        if (hasAutomationOrProcess && hasStopVerb) return true
        return clean == "বাদ দাও" || clean == "থামাও" || clean == "bandh" || clean == "cancel task" || clean == "stop task"
    }

    private fun parseNumericLevel(token: String): Int? {
        val clean = token.lowercase(Locale.ROOT).trim()
        clean.toIntOrNull()?.let { return it.coerceIn(0, 100) }
        return when (clean) {
            "zero", "mute", "min", "minimum", "lowest", "silence", "nil", "off" -> 0
            "ten" -> 10
            "twenty" -> 20
            "twenty five", "quarter" -> 25
            "thirty" -> 30
            "forty" -> 40
            "fifty", "half" -> 50
            "sixty" -> 60
            "seventy" -> 70
            "seventy five" -> 75
            "eighty" -> 80
            "ninety" -> 90
            "hundred", "full", "max", "maximum", "highest" -> 100
            else -> null
        }
    }
}
