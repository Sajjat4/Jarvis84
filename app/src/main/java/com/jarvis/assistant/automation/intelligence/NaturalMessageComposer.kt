package com.jarvis.assistant.automation.intelligence

import java.util.Locale

data class ComposedMessagePlan(
    val composedText: String,
    val targetApp: String? = null,
    val recipientHint: String? = null,
    val shouldSubmit: Boolean = true,
    val isQuestion: Boolean = false
)

/**
 * Converts natural spoken Bangla, Banglish, and English intent commands into
 * clean, idiomatic direct text for `"লেখো"` writing and `"জিজ্ঞেস করো"` / `"বলো"` messaging.
 * Preserves the user's chosen language/script without literal meta-verb leakage.
 */
object NaturalMessageComposer {

    /**
     * Extracts clean intended text for `"লেখো"` commands:
     * e.g. `"এখানে লেখো যে আমি কাল আসব"` -> `"আমি কাল আসব"`
     *      `"লেখো: আজকের ক্লাস ৫টায়"` -> `"আজকের ক্লাস ৫টায়"`
     */
    fun extractComposeWriteText(rawInput: String): String? {
        val clean = rawInput.trim()
        if (clean.isEmpty()) return null

        Regex("[\"“”']([^\"“”']+)[\"“”']").find(clean)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotBlank()) return q
        }
        if (clean.contains(":")) {
            val after = clean.substringAfter(":").trim()
            if (after.isNotBlank()) return after
        }

        val prefixStrip = Regex(
            """^(?:জার্ভিস|জারভিস|jarvis|hey jarvis|আচ্ছা|দয়া করে|দয়া করে)?\s*(?:এখানে|ওখানে|বক্সে|নোটসে|মেসেজে)?\s*(?:একটা কথা\s+)?(?:লেখো|লিখো|লিখে দাও|লিখে রাখো|write here|write down|write|compose)\s*(?:যে|to|that)?\s*""",
            RegexOption.IGNORE_CASE
        )
        val stripped = clean.replace(prefixStrip, "").trim()
        if (stripped.isBlank() || stripped == clean) {
            val suffixStrip = Regex(
                """\s*(?:কথাটা|এই কথাটা)?\s*(?:এখানে\s+)?(?:লেখো|লিখো|লিখে দাও|লিখে রাখো)$""",
                RegexOption.IGNORE_CASE
            )
            val alt = clean.replace(suffixStrip, "")
                .replace(Regex("""^(?:এখানে|ওখানে)\s+"""), "")
                .trim()
            return alt.takeIf { it.isNotBlank() && it != clean }
        }
        return stripped.trim(' ', ',', '—', '-')
    }

    /**
     * Parses natural-language messaging instructions such as:
     * - `"ওকে জিজ্ঞেস করো সে কালকে আসবে কিনা"` -> `"তুমি কি কাল আসবে?"`
     * - `"মেসেঞ্জারে বলো আজকে তার কোনো কাজ আছে কিনা"` -> app=Messenger, `"আজকে তোমার কোনো কাজ আছে?"`
     * - `"ওকে বলো আমি একটু পরে আসছি"` -> `"আমি একটু পরে আসছি।"`
     * - `"রহিমকে জিজ্ঞেস করো সে কখন আসবে"` -> recipient=রহিম, `"তুমি কখন আসবে?"`
     */
    fun composeMessagePlan(rawInput: String): ComposedMessagePlan? {
        val clean = rawInput.trim()
        if (clean.isEmpty()) return null
        val lower = clean.lowercase(Locale.ROOT)

        val targetApp = when {
            lower.contains("মেসেঞ্জার") || lower.contains("messenger") -> "Messenger"
            lower.contains("হোয়াটসঅ্যাপ") || lower.contains("হোয়াটসঅ্যাপ") || lower.contains("whatsapp") -> "WhatsApp"
            lower.contains("টেলিগ্রাম") || lower.contains("telegram") -> "Telegram"
            lower.contains("ইনস্টাগ্রাম") || lower.contains("instagram") -> "Instagram"
            else -> null
        }

        var recipient: String? = null
        // Extract explicit recipient name (excluding pronouns like ওকে / তাকে / উনাকে)
        val banglaRecipientRegex = Regex("""^([A-Za-z0-9\u0980-\u09FF]{2,24})কে\s+(?:জিজ্ঞেস|জিজ্ঞাসা|বলো|বল|মেসেজ)""")
        banglaRecipientRegex.find(clean)?.let { m ->
            val candidate = m.groupValues[1].trim()
            if (candidate !in setOf("ও", "তা", "উনা", "এ", "তাদের", "অমুক", "সবাই")) {
                recipient = candidate
            }
        }
        if (recipient == null) {
            Regex("""(?:messenger|whatsapp|telegram|মেসেঞ্জারে|হোয়াটসঅ্যাপে|হোয়াটসঅ্যাপে)\s+([A-Za-z\u0980-\u09FF]{2,24})কে\s+""", RegexOption.IGNORE_CASE)
                .find(clean)?.let { m ->
                    val candidate = m.groupValues[1].trim()
                    if (candidate !in setOf("ও", "তা", "উনা")) recipient = candidate
                }
        }

        val isAsk = listOf("জিজ্ঞেস", "জিজ্ঞাসা", "কিনা", "কি না", "ask", "jiges", "jigesh", "kina").any { lower.contains(it) }
        val isTell = listOf("বলো", "বলুন", "জানাও", "বলে দাও", "বল ", "bolo", "bol ", "tell", "say").any { lower.contains(it) }
        if (!isAsk && !isTell) return null

        var body = clean
            .replace(Regex("""^(?:জার্ভিস|জারভিস|jarvis|hey jarvis)\s*[,:]?\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^(?:মেসেঞ্জারে|হোয়াটসঅ্যাপে|হোয়াটসঅ্যাপে|টেলিগ্রামে|ইনস্টাগ্রামে|ইনবক্সে|চ্যাটে|messenger\s+e|messenger-?e|whatsapp\s+e|telegram\s+e|on\s+messenger|on\s+whatsapp)\s+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^(?:oke|take|taka|onake|or|[A-Za-z0-9\u0980-\u09FF]{1,24}কে|[A-Za-z0-9]{1,24}\s+ke)\s+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^(?:জিজ্ঞেস করো|জিজ্ঞাসা করো|জিজ্ঞেস কর|বলে দাও|বলে দে|বলো|বলুন|বল|জানাও|jiges koro|jigesh koro|jiggash koro|bole dao|bol|bolo)\s*(?:যে|je)?\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^(?:মেসেঞ্জারে|হোয়াটসঅ্যাপে|হোয়াটসঅ্যাপে|টেলিগ্রামে)\s+(?:জিজ্ঞেস করো|বলে দাও|বলো|বল)\s*(?:যে)?\s*"""), "")
            .trim(' ', ':', ',', '-', '।', '.', '?')

        if (body.isBlank()) return null

        // Banglish indirect conversion
        val isMostlyAscii = body.count { it in 'a'..'z' || it in 'A'..'Z' } > body.count { it in '\u0980'..'\u09FF' }
        if (isMostlyAscii) {
            body = body
                .replace(Regex("""\bse\b""", RegexOption.IGNORE_CASE), "tumi")
                .replace(Regex("""\btar\b""", RegexOption.IGNORE_CASE), "tomar")
                .replace(Regex("""\btake\b""", RegexOption.IGNORE_CASE), "tomake")
                .replace(Regex("""\b(kina|ki na)\s*$""", RegexOption.IGNORE_CASE), "")
                .trim()
            val finalBanglish = if (isAsk) {
                val withKi = if (body.contains(" ki ", true) || body.startsWith("tumi ki", true)) body
                else if (body.startsWith("tumi ", true)) body.replaceFirst("tumi ", "tumi ki ", true)
                else body
                "${withKi.trimEnd('?', '.') }?"
            } else {
                body
            }
            return ComposedMessagePlan(
                composedText = finalBanglish,
                targetApp = targetApp,
                recipientHint = recipient,
                shouldSubmit = true,
                isQuestion = isAsk
            )
        }

        // Bangla natural 3rd-person -> 2nd-person transformation
        val hasKinaSuffix = Regex("""\s*(?:কিনা|কি না)\s*$""").containsMatchIn(body)
        body = body
            .replace(Regex("""\s*(?:কিনা|কি না)\s*$"""), "")
            .replace("কালকে", "কাল")
            .replace("আজকে তার", "আজকে তোমার")
            .replace(Regex("""(^|\s)সে(\s|$)"""), "$1তুমি$2")
            .replace(Regex("""(^|\s)তার(\s|$)"""), "$1তোমার$2")
            .replace(Regex("""(^|\s)তাকে(\s|$)"""), "$1তোমাকে$2")
            .replace(Regex("""(^|\s)উনি(\s|$)"""), "$1আপনি$2")
            .replace(Regex("""(^|\s)উনার(\s|$)"""), "$1আপনার$2")
            .replace(Regex("""(^|\s)ও(\s|$)"""), "$1তুমি$2")
            .replace(Regex("""(^|\s)ওর(\s|$)"""), "$1তোমার$2")
            .replace("আসবে", "আসবে")
            .replace(Regex("\\s+"), " ")
            .trim()

        // Adjust 3rd-person finite verbs when needed after converting "সে" -> "তুমি"
        if (body.contains("তুমি ")) {
            body = body
                .replace("করেছে", "করেছো")
                .replace("বলেছে", "বলেছো")
                .replace("গিয়েছে", "গিয়েছো")
                .replace("গিয়েছে", "গিয়েছো")
                .replace("এসেছে", "এসেছো")
                .replace("খাচ্ছে", "খাচ্ছো")
                .replace("যাচ্ছে", "যাচ্ছো")
                .replace("আসছে", "আসছো")
        }

        val composedText = if (isAsk || hasKinaSuffix) {
            val whWords = listOf("কখন", "কোথায়", "কোথায়", "কেন", "কীভাবে", "কিভাবে", "কে", "কোন", "কত", "কী ", "কি ")
            val alreadyHasQuestionWord = whWords.any { body.contains(it) }
            val withKi = when {
                alreadyHasQuestionWord -> body
                body.startsWith("তুমি ") -> body.replaceFirst("তুমি ", "তুমি কি ")
                body.startsWith("আপনি ") -> body.replaceFirst("আপনি ", "আপনি কি ")
                else -> "$body কি"
            }
            "${withKi.trimEnd('?', '।', '.')}?"
        } else {
            val cleanEnd = body.trimEnd('।', '.', ' ')
            if (cleanEnd.endsWith("?") || cleanEnd.endsWith("!")) cleanEnd else "$cleanEnd।"
        }

        return ComposedMessagePlan(
            composedText = composedText,
            targetApp = targetApp,
            recipientHint = recipient,
            shouldSubmit = true,
            isQuestion = isAsk || hasKinaSuffix
        )
    }
}
