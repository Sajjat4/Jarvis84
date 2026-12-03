package com.jarvis.assistant.automation.intelligence

import java.util.Locale

sealed class BanglaIntentResolution {
    data class EmotionalStopGuardrail(val originalText: String) : BanglaIntentResolution()
    data class CancelTask(val reason: String) : BanglaIntentResolution()
    data class PauseTask(val reason: String) : BanglaIntentResolution()
    data class SwitchToPreviousTarget(val resolvedTarget: ActiveTargetContext?) : BanglaIntentResolution()
    data class RepeatLastTask(val taskDescription: String?) : BanglaIntentResolution()
    data class ResolveMissingAppChoice(val action: MissingAppAction) : BanglaIntentResolution()
    data class ResolveDisambiguation(val choiceIndexOrName: String) : BanglaIntentResolution()
    data class OpenApp(val appQuery: String) : BanglaIntentResolution()
    data class OpenWebsite(val urlOrSite: String) : BanglaIntentResolution()
    data class GoogleSearch(val query: String) : BanglaIntentResolution()
    data class TypeText(val text: String, val mode: TypingMode, val targetApp: String? = null) : BanglaIntentResolution()
    data class ContextualEdit(val instruction: String) : BanglaIntentResolution()
    data class NaturalMessage(val plan: ComposedMessagePlan) : BanglaIntentResolution()
    data class UnsendLastMessage(
        val targetContact: String? = null,
        val platform: String? = null,
        val forEveryone: Boolean = true
    ) : BanglaIntentResolution()
    data class ResumePausedTask(val hint: String? = null) : BanglaIntentResolution()
    data class OpenJarvisHome(val panel: String = "home") : BanglaIntentResolution()
    data class AdjustJarvisSetting(
        val key: String,
        val value: String,
        val openPanel: Boolean = false
    ) : BanglaIntentResolution()
    object None : BanglaIntentResolution()
}

/**
 * Natural Language Understanding engine for Bangla, Banglish, and English commands.
 * Prioritizes safety guardrails (emotional pushback, pause, cancel, corrections) BEFORE
 * any action dispatch, and cleanly separates TYPE_ONLY from EXPLICIT_SEND.
 */
object BanglaIntentResolver {

    private val EMOTIONAL_FRUSTRATION_PATTERNS = listOf(
        "আমি তো বললাম", "তোকে বললাম", "পাঠাতে না", "পাঠাতে নিষেধ", "পাঠাতে মানা",
        "পাঠাবেন না", "পাঠিও না ভাই", "পাগল নাকি", "মাথা খারাপ", "ভুল করছো", "ভুল করলে",
        "কেন পাঠালে", "কেন পাঠাচ্ছো", "কী করছো", "কি করছো", "বাজে কাজ",
        "i told you not to", "why did you send", "don't send it", "do not send",
        "stop doing that", "you messed up", "are you crazy", "bola hoyeche na"
    )

    private val CANCEL_PHRASES = listOf(
        "থাক, আর দরকার নেই", "থাক আর দরকার নেই", "আর দরকার নেই", "দরকার নেই",
        "বাদ দাও", "বাতিল করো", "কাজটা বাদ দাও", "অটোমেশন বন্ধ করো", "কাজ বন্ধ করো",
        "no need anymore", "forget it", "cancel it", "cancel task", "never mind",
        "abort", "dorkar nei", "bad dao"
    )

    private val PAUSE_PHRASES = listOf(
        "একটু দাঁড়াও", "একটু দাঁড়াও", "দাঁড়াও", "দাঁড়াও", "একটু থামো", "থামো",
        "অপেক্ষা করো", "হোল্ড অন", "hold on", "wait a second", "wait a minute",
        "ektu darao", "darao", "thamo", "pause"
    )

    private val CORRECTION_PREVIOUS_PHRASES = listOf(
        "না না, ওটা না, আগেরটা", "ওটা না, আগেরটা", "ওটা না আগেরটা", "এটা না, আগেরটা",
        "আগেরটা খোলো", "আগের অ্যাপে যাও", "আগেরটাই", "না ওটা না",
        "আগের জায়গায় ফেরো", "আগের জায়গায় ফেরো", "আগের জায়গায় যাও", "আগের জায়গায় যাও",
        "আগের জায়গায় ফিরে যাও", "আগের জায়গায় ফিরে যাও", "আগের অ্যাপে ফিরে যাও",
        "ক্রোমে ফিরে যাও", "আগের জায়গায়", "আগের জায়গায়",
        "not that, the previous one", "not that one, the previous", "go back to previous",
        "return to previous", "previous app", "back to chrome",
        "ager ta", "ota na agerta", "ager jaygay fero", "ager jaygay jao"
    )

    private val REPEAT_TASK_PHRASES = listOf(
        "আবার করো", "একই কাজ করো", "একই কাজ আবার করো", "আগের কাজটা আবার করো",
        "do it again", "repeat that", "same task again", "abar koro", "eki kaj"
    )

    private val EXPLICIT_SEND_PHRASES = listOf(
        "পাঠিয়ে দাও", "পাঠিয়ে দাও", "পাঠাও", "পাঠিয়ে দে", "সেন্ড করো", "সাবমিট করো",
        "লিখে পাঠিয়ে দাও", "লিখে পাঠিয়ে দাও", "লিখে পাঠাও", "লিখে দে এবং পাঠা",
        "send it", "send now", "write and send", "type and send", "submit it", "pathiye dao", "pathao"
    )

    private val EXPLICIT_TYPE_ONLY_PHRASES = listOf(
        "পাঠিও না", "পাঠাবেন না", "পাঠাবে না", "লিখে রাখো", "লিখে দাও",
        "শুধু লেখো", "টাইপ করো", "খসড়া করো", "just write", "just type",
        "don't send", "do not send", "only type", "likhe rakho", "likhe dao", "pathio na"
    )

    private val SEARCH_VERBS = listOf(
        "গুগলে সার্চ", "সার্চ করো", "search on google", "google search", "search for", "google "
    )

    private val NEGATED_ACTION_SUFFIXES = listOf(
        "খুলো না", "খুলবে না", "খুলবেন না", "খোলো না", "করো না", "করবে না", "করবেন না",
        "চালাও না", "চালাবে না", "পাঠাও না", "সার্চ করো না", "করিস না", "khulo na",
        "koro na", "karo na", "chalao na", "pathao na", "don't open", "do not open",
        "don't call", "do not call", "don't search", "later maybe", "পরে করবো", "এখন না"
    )

    private val CONVERSATIONAL_QUESTION_CUES = listOf(
        "কেমন আছো", "কেমন আছেন", "কি খবর", "কী খবর", "তুমি কে", "কে বানিয়েছে", "কে বানিয়েছে",
        "মানে কি", "মানে কী", "কেন এমন", "কেন হলো", "কিভাবে সম্ভব", "কীভাবে সম্ভব",
        "kemon acho", "kemon achen", "ki khobor", "tumi ke", "mane ki", "keno emon",
        "how are you", "what is the meaning", "why did you", "who are you", "tell me a joke"
    )

    fun resolve(rawInput: String, context: ConversationContextManager? = null): BanglaIntentResolution {
        val clean = rawInput.trim()
        if (clean.isBlank()) return BanglaIntentResolution.None
        val lower = clean.lowercase(Locale.ROOT)
        val snapshot = context?.snapshot()

        // 1. Emotional / Frustration Guardrail (Highest priority: NEVER interpret as confirmation)
        if (EMOTIONAL_FRUSTRATION_PATTERNS.any { lower.contains(it) }) {
            return BanglaIntentResolution.EmotionalStopGuardrail(clean)
        }

        // 1a-0. Unsend last sent message ("এটা আনসেন্ড করে দাও", "unsend last message") BEFORE generic cancel/edit
        if (lower.contains("আনসেন্ড") || lower.contains("unsend") ||
            (lower.contains("মেসেজ") && (lower.contains("মুছে দাও") || lower.contains("ডিলিট করে দাও"))) ||
            (lower.contains("message") && lower.contains("delete for everyone"))
        ) {
            val platform = when {
                lower.contains("messenger") || lower.contains("মেসেঞ্জার") -> "com.facebook.orca"
                lower.contains("whatsapp") || lower.contains("হোয়াটসঅ্যাপ") || lower.contains("হোয়াটসঅ্যাপ") -> "com.whatsapp"
                else -> null
            }
            return BanglaIntentResolution.UnsendLastMessage(
                targetContact = snapshot?.lastContactName,
                platform = platform,
                forEveryone = true
            )
        }

        // 1a-1. Explicit Resume Paused Task ("আগের কাজটা চালু করো", "থামানো কাজটা আবার শুরু করো", "resume paused task")
        if (listOf(
                "আগের কাজটা চালু", "আগের কাজ শুরু", "আগের কাজটা শুরু", "থামানো কাজ", "পজ করা কাজ",
                "আগের কাজটা করো", "resume paused task", "resume previous task", "continue previous task"
            ).any { lower.contains(it) }
        ) {
            return BanglaIntentResolution.ResumePausedTask(clean)
        }

        // 1a-2. JARVIS Internal Self-Settings Control & Home/Panel Navigation
        detectJarvisSelfSettingOrPanel(lower)?.let { return it }

        // 1b. Contextual text edits & natural messaging BEFORE generic cancel "বাদ দাও" or raw typing
        val semanticClass = SpeechIntentClassifier.classify(clean, dictationArmedOrCapturing = false)
        if (semanticClass.category == SpeechIntentCategory.TEXT_EDIT) {
            return BanglaIntentResolution.ContextualEdit(clean)
        }

        // 2. Immediate Cancel & Pause
        if (CANCEL_PHRASES.any { lower.contains(it) }) {
            return BanglaIntentResolution.CancelTask(clean)
        }
        if (PAUSE_PHRASES.any { lower == it || lower.contains(it) }) {
            return BanglaIntentResolution.PauseTask(clean)
        }

        // 3. Correction ("না না, ওটা না, আগেরটা", "ভুল অ্যাপ")
        if (CORRECTION_PREVIOUS_PHRASES.any { lower.contains(it) } ||
            lower.contains("ভুল অ্যাপ") || lower.contains("আগেরটাতে ফেরত")
        ) {
            val prev = snapshot?.previousTarget ?: snapshot?.currentTarget
            return BanglaIntentResolution.SwitchToPreviousTarget(prev)
        }

        // 4. Repeat / Anaphora task ("আবার করো", "একই কাজ")
        if (REPEAT_TASK_PHRASES.any { lower.contains(it) }) {
            return BanglaIntentResolution.RepeatLastTask(snapshot?.lastCompletedTask ?: snapshot?.currentTask)
        }

        // 4b. Negated or pure conversational question guardrails (prevents false action execution)
        val isNegatedCommand = NEGATED_ACTION_SUFFIXES.any { lower.contains(it) } &&
            !EXPLICIT_TYPE_ONLY_PHRASES.any { lower.contains(it) }
        if (isNegatedCommand) {
            return BanglaIntentResolution.None
        }
        val hasExplicitExecutionVerb = EXPLICIT_SEND_PHRASES.any { lower.contains(it) } ||
            EXPLICIT_TYPE_ONLY_PHRASES.any { lower.contains(it) } ||
            SEARCH_VERBS.any { lower.contains(it) } ||
            listOf("খোলো", "খুলো", "ওপেন করো", "চালু করো", "open ", "launch ", "বানাও", "তৈরি করো").any { lower.contains(it) }
        if (CONVERSATIONAL_QUESTION_CUES.any { lower.contains(it) } && !hasExplicitExecutionVerb) {
            return BanglaIntentResolution.None
        }

        // 5. Pending Not-Installed 3-Option choice
        if (snapshot?.pendingNotInstalledPrompt != null) {
            when {
                lower == "1" || lower.contains("website") || lower.contains("ওয়েবসাইট") ||
                    lower.contains("ওয়েবসাইট") || lower.contains("সাইট") ->
                    return BanglaIntentResolution.ResolveMissingAppChoice(MissingAppAction.OPEN_WEBSITE)
                lower == "2" || lower.contains("install") || lower.contains("play store") ||
                    lower.contains("ইন্সটল") || lower.contains("ইনস্টল") || lower.contains("প্লে স্টোর") ->
                    return BanglaIntentResolution.ResolveMissingAppChoice(MissingAppAction.OPEN_PLAY_STORE)
                lower == "3" || lower == "no" || lower == "না" || lower.contains("cancel") ||
                    lower.contains("বাদ") || lower.contains("না থাক") ->
                    return BanglaIntentResolution.ResolveMissingAppChoice(MissingAppAction.CANCEL)
            }
        }

        // 6. Pending Disambiguation reply
        if (snapshot?.pendingDisambiguationCandidates?.isNotEmpty() == true) {
            return BanglaIntentResolution.ResolveDisambiguation(clean)
        }

        // 6b. Natural-language messaging ("ওকে জিজ্ঞেস করো সে কালকে আসবে কিনা", "মেসেঞ্জারে বলো...")
        if (semanticClass.category == SpeechIntentCategory.MESSAGE_COMPOSE_OR_SEND) {
            NaturalMessageComposer.composeMessagePlan(clean)?.let { plan ->
                return BanglaIntentResolution.NaturalMessage(plan)
            }
        }

        // 6c. Intent-composed writing ("এখানে লেখো যে আমি কাল আসব")
        if (semanticClass.category == SpeechIntentCategory.INTENT_COMPOSE_WRITE) {
            NaturalMessageComposer.extractComposeWriteText(clean)?.let { composed ->
                val mode = if (EXPLICIT_SEND_PHRASES.any { lower.contains(it) }) {
                    TypingMode.TYPE_AND_EXPLICIT_SEND
                } else {
                    TypingMode.TYPE_ONLY
                }
                return BanglaIntentResolution.TypeText(text = composed, mode = mode)
            }
        }

        // 7. Typing vs Explicit Send intent
        val hasSendCue = EXPLICIT_SEND_PHRASES.any { lower.contains(it) }
        val hasDontSendCue = lower.contains("পাঠিও না") || lower.contains("পাঠাবেন না") ||
            lower.contains("পাঠাবে না") || lower.contains("don't send") || lower.contains("do not send") ||
            lower.contains("without sending") || lower.contains("pathio na")
        val hasTypeCue = EXPLICIT_TYPE_ONLY_PHRASES.any { lower.contains(it) } ||
            lower.contains("লিখে") || lower.contains("লেখো") || lower.contains("type ") || lower.contains("write ")

        if ((hasTypeCue || (hasSendCue && snapshot?.draftText != null)) && !lower.startsWith("search")) {
            val mode = if (hasSendCue && !hasDontSendCue) {
                TypingMode.TYPE_AND_EXPLICIT_SEND
            } else {
                TypingMode.TYPE_ONLY
            }

            // Extract payload text or fall back to anaphoric draft ("এটা", "ওটা")
            val extractedPayload = extractTypingPayload(clean, snapshot)
            if (extractedPayload.isNotBlank()) {
                val anaphoricTarget = snapshot?.let { _ ->
                    if (lower.contains("ওই অ্যাপ") || lower.contains("আগেরটা") || lower.contains("সেখানে") || lower.contains("ওখানে")) {
                        context.resolveAnaphoricTarget(clean)?.appName
                    } else null
                }
                return BanglaIntentResolution.TypeText(
                    text = extractedPayload,
                    mode = mode,
                    targetApp = anaphoricTarget
                )
            }
        }

        // 8. Explicit Google Search
        if (SEARCH_VERBS.any { lower.contains(it) } && !lower.contains("youtube") && !lower.contains("ইউটিউব")) {
            val rawQuery = clean
                .replace(Regex("(?i)(গুগলে সার্চ করো|গুগলে সার্চ|সার্চ করো|search on google|google search|search for|google)"), "")
                .trim()
            val query = context?.resolveAnaphoricTopic(rawQuery)?.takeIf { rawQuery.lowercase(Locale.ROOT) in listOf("এটা", "ওটা", "সেটা", "eta", "ota", "this", "that", "it") }
                ?: rawQuery
            if (query.isNotBlank()) {
                return BanglaIntentResolution.GoogleSearch(query)
            }
        }

        // 9. Explicit Website open
        if (lower.contains("ওয়েবসাইট") || lower.contains("ওয়েবসাইট") || lower.contains("website") ||
            Regex("""https?://[^\s]+""").containsMatchIn(lower) ||
            Regex("""\b[a-zA-Z0-9-]+\.(com|org|net|in|io|co|ai|edu|gov|app|dev|me)\b""").containsMatchIn(lower)
        ) {
            val webTarget = WebsiteResolver.resolveExplicitWebsite(clean)
            if (webTarget != null) {
                return BanglaIntentResolution.OpenWebsite(webTarget.url)
            }
        }

        // 10. Open App in Bangla / Banglish / English (supports "অ্যাপে যাও", "দেখাও", "অন করো")
        val openPatternBangla = Regex(
            """^(?:জারভিস|jarvis|দয়া করে|please|একটু)?\s*(.+?)\s*(?:অ্যাপটা|অ্যাপটি|অ্যাপে|অ্যাপ|টা)?\s*(?:খোলো|খুলো|খুলে দাও|খুলুন|ওপেন করো|চালু করো|অন করো|চালাও|যাও|দেখাও|open koro|open kore dao|chalu koro|on koro|khulo|e jao)\s*(?:দাও|তো)?$""",
            RegexOption.IGNORE_CASE
        )
        openPatternBangla.find(clean)?.let { match ->
            var target = match.groupValues[1].trim()
            val targetLower = target.lowercase(Locale.ROOT)
            if (targetLower.contains("ওই অ্যাপ") || targetLower.contains("আগের") || targetLower.contains("previous") ||
                targetLower in listOf("ওটা", "এটা", "সেটা", "সেখানে", "ওখানে", "ota", "eta", "sekhane", "okhane")
            ) {
                val resolved = context?.resolveAnaphoricTarget(target)?.appName
                if (!resolved.isNullOrBlank()) target = resolved
            }
            if (target.isNotBlank()) {
                return BanglaIntentResolution.OpenApp(target)
            }
        }

        val openPrefixEnglish = Regex(
            """^(?:jarvis|hey jarvis|please)?\s*(?:open|launch|start)\s+(?:the\s+)?(.+?)(?:\s+app|\s+application)?$""",
            RegexOption.IGNORE_CASE
        )
        openPrefixEnglish.find(clean)?.let { match ->
            var target = match.groupValues[1].trim()
            if (target.lowercase(Locale.ROOT) in listOf("previous app", "that app", "this app", "it", "last one")) {
                val resolved = context?.resolveAnaphoricTarget(target)?.appName
                if (!resolved.isNullOrBlank()) target = resolved
            }
            if (target.isNotBlank()) {
                return BanglaIntentResolution.OpenApp(target)
            }
        }

        return BanglaIntentResolution.None
    }

    private fun extractTypingPayload(raw: String, snapshot: ConversationStateSnapshot?): String {
        // Quoted text takes highest priority
        Regex("[\"“”']([^\"“”']+)[\"“”']").find(raw)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotBlank()) return q
        }

        // Colon-separated payload ("মেসেজ লেখো: ...")
        if (raw.contains(":")) {
            val afterColon = raw.substringAfter(":").trim()
            if (afterColon.isNotBlank()) return afterColon
        }

        val stripped = raw
            .replace(Regex("(?i)(আগে|শুধু|দয়া করে|জারভিস|jarvis|ওই অ্যাপে|আগের অ্যাপে|সেখানে)"), " ")
            .replace(Regex("(লিখে রাখো|লিখে দাও|লিখে পাঠিয়ে দাও|লিখে পাঠিয়ে দাও|লিখে পাঠাও|পাঠিয়ে দাও|পাঠিয়ে দাও|পাঠাও|পাঠিও না|পাঠাবে না|টাইপ করো|লেখো)"), " ")
            .replace(Regex("(?i)(just write|just type|write and send|type and send|don't send|do not send|send it|type|write)"), " ")
            .replace(Regex("[,।]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        // If stripped is just an anaphoric pronoun ("এটা", "ওটা", "this", "it"), pull draft from context
        val pronouns = setOf("", "এটা", "ওটা", "এইটা", "ওইটা", "eta", "ota", "this", "that", "it")
        if (stripped.lowercase(Locale.ROOT) in pronouns) {
            return snapshot?.draftText.orEmpty()
        }
        return stripped
    }

    private fun detectJarvisSelfSettingOrPanel(lower: String): BanglaIntentResolution? {
        // Explicit retention adjustment (3 days vs 7 days)
        if (lower.contains("ডায়াগনস্টিক") || lower.contains("ডায়াগনস্টিক") || lower.contains("diagnostic") ||
            lower.contains("ভয়েস রেকর্ড") || lower.contains("ভয়েস রেকর্ড") || lower.contains("অডিও রিটেনশন") ||
            lower.contains("auto delete") || lower.contains("retention") ||
            lower.contains("দিনের মধ্যে") || lower.contains("দিনের")
        ) {
            if (lower.contains("3 ") || lower.contains("৩ ") || lower.contains("তিন দিন") || lower.contains("3 day")) {
                return BanglaIntentResolution.AdjustJarvisSetting("voice_diag_retention_days", "3")
            }
            if (lower.contains("7 ") || lower.contains("৭ ") || lower.contains("সাত দিন") || lower.contains("7 day")) {
                return BanglaIntentResolution.AdjustJarvisSetting("voice_diag_retention_days", "7")
            }
        }

        val wantsEnable = lower.contains("চালু") || lower.contains("অন") || lower.contains("enable") ||
            lower.contains("turn on") || lower.contains("show") || lower.contains("দাও") || lower.contains("on koro")
        val wantsDisable = lower.contains("বন্ধ") || lower.contains("অফ") || lower.contains("disable") ||
            lower.contains("turn off") || lower.contains("hide") || lower.contains("off koro")

        if (lower.contains("living orb") || lower.contains("লিভিং অর্ব") || lower.contains("ফ্লোটিং অর্ব")) {
            if (wantsDisable) return BanglaIntentResolution.AdjustJarvisSetting("living_orb_overlay", "false")
            if (wantsEnable) return BanglaIntentResolution.AdjustJarvisSetting("living_orb_overlay", "true")
        }
        if (lower.contains("dynamic island") || lower.contains("ডাইনামিক আইল্যান্ড")) {
            if (wantsDisable) return BanglaIntentResolution.AdjustJarvisSetting("dynamic_island", "false")
            if (wantsEnable) return BanglaIntentResolution.AdjustJarvisSetting("dynamic_island", "true")
        }
        if (lower.contains("silent mode") || lower.contains("silent execution") || lower.contains("সাইলেন্ট মোড")) {
            if (wantsDisable) return BanglaIntentResolution.AdjustJarvisSetting("silent_execution", "false")
            if (wantsEnable) return BanglaIntentResolution.AdjustJarvisSetting("silent_execution", "true")
        }
        if (lower.contains("edge lighting") || lower.contains("এজ লাইটিং")) {
            if (wantsDisable) return BanglaIntentResolution.AdjustJarvisSetting("edge_lighting", "false")
            if (wantsEnable) return BanglaIntentResolution.AdjustJarvisSetting("edge_lighting", "true")
        }

        val mentionsJarvis = lower.contains("jarvis") || lower.contains("জারভিস") ||
            lower.contains("জার্ভিস") || lower.contains("তোমার") || lower.contains("নিজের") || lower.contains("your")
        val wantsOpenPanel = lower.contains("খোলো") || lower.contains("খুলো") || lower.contains("open") ||
            lower.contains("দেখাও") || lower.contains("যাও") || lower.contains("show")
        if (wantsOpenPanel) {
            when {
                lower.contains("diagnostics") || lower.contains("ডায়াগনস্টিক") || lower.contains("ডায়াগনস্টিক") ->
                    return BanglaIntentResolution.OpenJarvisHome("diagnostics")
                lower.contains("offline ai") || lower.contains("অফলাইন মডেল") || lower.contains("অফলাইন এআই") ->
                    return BanglaIntentResolution.OpenJarvisHome("offline_hub")
                lower.contains("wake word") || lower.contains("ওয়েক ওয়ার্ড") || lower.contains("ওয়েইক ওয়ার্ড") ->
                    return BanglaIntentResolution.OpenJarvisHome("wake_word")
                (mentionsJarvis && (lower.contains("settings") || lower.contains("সেটিংস") || lower.contains("সেটিং"))) ->
                    return BanglaIntentResolution.OpenJarvisHome("settings")
                lower.contains("জারভিস হোম") || lower.contains("জার্ভিস হোম") || lower.contains("jarvis home") ||
                    (mentionsJarvis && (lower.contains("হোম") || lower.contains("home") || lower.contains("নিজের অ্যাপ"))) ->
                    return BanglaIntentResolution.OpenJarvisHome("home")
            }
        }
        return null
    }
}
