package com.jarvis.assistant.automation.intelligence

import java.util.Locale

sealed class EditPlanOutcome {
    data class Ready(
        val originalText: String,
        val updatedText: String,
        val preservedSnippets: List<String>,
        val removedSnippet: String? = null,
        val summaryBn: String
    ) : EditPlanOutcome()

    data class Ambiguous(
        val targetSnippet: String,
        val occurrenceCount: Int,
        val clarificationQuestion: String
    ) : EditPlanOutcome()

    data class Failed(val reasonBn: String) : EditPlanOutcome()
}

/**
 * Pure, deterministic contextual text editor for active input fields.
 * Supports natural Bangla, Banglish, and English deletion, replacement,
 * spelling repair, question appending, and concise shortening while preserving
 * untouched surrounding text and detecting ambiguity before destructive edits.
 */
object ContextualTextEditor {

    private val COMMON_TYPO_FIXES = linkedMapOf(
        "আগামীকাল" to listOf("আগামিকাল", "আগামীকাল্"),
        "ধন্যবাদ" to listOf("ধন্ন্যবাদ", "ধন্যবাধ"),
        "অবশ্যই" to listOf("অবশই", "অবস্যই"),
        "ভালো" to listOf("ভালও"),
        "tomorrow" to listOf("tommorow", "tomorow", "tommorrow"),
        "receive" to listOf("recieve"),
        "separate" to listOf("seperate"),
        "definitely" to listOf("definately"),
        "necessary" to listOf("neccessary"),
        "because" to listOf("becuase", "becouse"),
        "please" to listOf("plase", "pleas"),
        "message" to listOf("mesage", "messge"),
        "meeting" to listOf("meting", "meetng"),
        "school" to listOf("scool", "shool")
    )

    fun planEdit(
        currentText: String,
        command: String,
        selectionStart: Int = -1,
        selectionEnd: Int = -1
    ): EditPlanOutcome {
        val raw = currentText
        val cleanCmd = command.trim()
        if (cleanCmd.isEmpty()) {
            return EditPlanOutcome.Failed("কী পরিবর্তন করতে হবে তা বোঝা যায়নি।")
        }
        if (raw.isBlank()) {
            return EditPlanOutcome.Failed("বর্তমান ইনপুট বক্সটি খালি আছে।")
        }
        val lower = cleanCmd.lowercase(Locale.ROOT)

        // 1. Delete last word ("শেষের শব্দটা কেটে দাও" / "delete last word")
        if (listOf("শেষের শব্দ", "last word").any { lower.contains(it) } &&
            listOf("কেটে", "বাদ", "মুছে", "delete", "remove", "cut").any { lower.contains(it) }
        ) {
            return deleteLastWord(raw)
        }

        // 2. Delete last sentence ("শেষের sentence-টা delete করো" / "শেষের বাক্যটা বাদ দাও")
        if ((lower.contains("শেষের sentence") || lower.contains("শেষের বাক্য") || lower.contains("last sentence")) &&
            listOf("delete", "ডিলিট", "বাদ", "মুছে", "কেটে", "remove").any { lower.contains(it) }
        ) {
            return deleteLastSentence(raw)
        }

        // 3. Delete middle clause ("মাঝখানের এই কথাটা বাদ দাও" / "মাঝখানের অংশটা বাদ দাও")
        if ((lower.contains("মাঝখানের") || lower.contains("middle")) &&
            listOf("বাদ", "মুছে", "কেটে", "delete", "remove").any { lower.contains(it) }
        ) {
            return deleteMiddleSegment(raw, selectionStart, selectionEnd, cleanCmd)
        }

        // 4. Replace A with B ("কালকের জায়গায় আগামীকাল লিখো", "আগের লেখাটা রেখে শুধু X পরিবর্তন করে Y লেখো")
        if (lower.contains("জায়গায়") || lower.contains("জায়গায়") ||
            (lower.contains("replace") && lower.contains(" with "))
        ) {
            return replaceTargetWithReplacement(raw, cleanCmd, selectionStart, selectionEnd)
        }

        // 5. Preserve previous & change only targeted part
        if (lower.contains("আগের লেখাটা রেখে") || lower.contains("শুধু এই অংশটা পরিবর্তন") || lower.contains("পরিবর্তন করো")) {
            val explicitQuoted = Regex("[\"“”']([^\"“”']+)[\"“”']").findAll(cleanCmd).map { it.groupValues[1].trim() }.toList()
            if (explicitQuoted.size >= 2) {
                return applySingleOccurrenceOrDisambiguatedReplace(raw, explicitQuoted[0], explicitQuoted[1], cleanCmd, selectionStart)
            }
            if (selectionStart in 0 until selectionEnd && selectionEnd <= raw.length && explicitQuoted.size == 1) {
                val before = raw.substring(0, selectionStart)
                val after = raw.substring(selectionEnd)
                val updated = normalizeSpacing(before + explicitQuoted[0] + after)
                return EditPlanOutcome.Ready(
                    originalText = raw,
                    updatedText = updated,
                    preservedSnippets = listOfNotNull(before.trim().takeIf { it.isNotBlank() }, after.trim().takeIf { it.isNotBlank() }),
                    removedSnippet = raw.substring(selectionStart, selectionEnd),
                    summaryBn = "আগের লেখা রেখে শুধু নির্বাচিত অংশটি পরিবর্তন করা হয়েছে।"
                )
            }
            return EditPlanOutcome.Ambiguous(
                targetSnippet = cleanCmd,
                occurrenceCount = 0,
                clarificationQuestion = "আগের কোন অংশটার বদলে কী লিখতে হবে তা একটু পরিষ্কার করে বলুন।"
            )
        }

        // 6. Named word / snippet deletion ("না শব্দটা বাদ দাও", "X বাদ দাও")
        extractNamedDeleteTarget(cleanCmd)?.let { targetToken ->
            return deleteNamedOccurrence(raw, targetToken, cleanCmd, selectionStart)
        }

        // 7. Fix spelling ("এই শব্দটার বানান ঠিক করো" / "বানান ঠিক করো")
        if (lower.contains("বানান") || lower.contains("spelling") || lower.contains("ঠিক করো")) {
            return fixSpellingInText(raw, cleanCmd, selectionStart, selectionEnd)
        }

        // 8. Append question at end ("শেষে একটা প্রশ্ন যোগ করো ...")
        if ((lower.contains("শেষে") && lower.contains("প্রশ্ন") && lower.contains("যোগ")) ||
            (lower.contains("add") && lower.contains("question"))
        ) {
            return appendQuestionAtEnd(raw, cleanCmd)
        }

        // 9. Shorten sentence ("এই sentence-টা ছোট করে দাও")
        if ((lower.contains("ছোট করে") || lower.contains("সংক্ষেপ") || lower.contains("shorten")) &&
            (lower.contains("sentence") || lower.contains("বাক্য") || lower.contains("লেখা") || lower.contains("এটা"))
        ) {
            return shortenTargetSentence(raw, selectionStart)
        }

        return EditPlanOutcome.Failed("নির্দিষ্ট এডিট কমান্ডটি ইনপুট টেক্সটের সাথে মেলানো যায়নি।")
    }

    private fun deleteLastWord(raw: String): EditPlanOutcome {
        val trimmedEnd = raw.trimEnd()
        val trailingPunct = if (trimmedEnd.isNotEmpty() && trimmedEnd.last() in charArrayOf('।', '.', '?', '!')) {
            trimmedEnd.last().toString()
        } else ""
        val withoutEndPunct = if (trailingPunct.isNotEmpty()) trimmedEnd.dropLast(1).trimEnd() else trimmedEnd
        val lastSpace = withoutEndPunct.lastIndexOfAny(charArrayOf(' ', '\t', '\n'))
        if (lastSpace < 0) {
            return EditPlanOutcome.Ready(
                originalText = raw,
                updatedText = "",
                preservedSnippets = emptyList(),
                removedSnippet = withoutEndPunct,
                summaryBn = "শেষের শব্দ '$withoutEndPunct' কেটে দেওয়া হয়েছে।"
            )
        }
        val removed = withoutEndPunct.substring(lastSpace + 1).trim()
        val keptPrefix = withoutEndPunct.substring(0, lastSpace).trimEnd()
        val updated = if (keptPrefix.isNotEmpty() && trailingPunct.isNotEmpty()) "$keptPrefix$trailingPunct" else keptPrefix
        return EditPlanOutcome.Ready(
            originalText = raw,
            updatedText = updated,
            preservedSnippets = listOfNotNull(keptPrefix.takeIf { it.isNotBlank() }),
            removedSnippet = removed,
            summaryBn = "শেষের শব্দ '$removed' কেটে দেওয়া হয়েছে।"
        )
    }

    private fun deleteLastSentence(raw: String): EditPlanOutcome {
        val sentences = splitSentencesWithOffsets(raw)
        if (sentences.isEmpty()) return EditPlanOutcome.Failed("কোনো বাক্য পাওয়া যায়নি।")
        if (sentences.size == 1) {
            return EditPlanOutcome.Ready(
                originalText = raw,
                updatedText = "",
                preservedSnippets = emptyList(),
                removedSnippet = sentences.first().text.trim(),
                summaryBn = "একমাত্র বাক্যটি মুছে ফেলা হয়েছে।"
            )
        }
        val last = sentences.last()
        val kept = raw.substring(0, last.start).trimEnd()
        return EditPlanOutcome.Ready(
            originalText = raw,
            updatedText = kept,
            preservedSnippets = sentences.dropLast(1).map { it.text.trim() },
            removedSnippet = last.text.trim(),
            summaryBn = "শেষের বাক্যটি বাদ দেওয়া হয়েছে এবং আগের বাক্য রাখা হয়েছে।"
        )
    }

    private fun deleteMiddleSegment(
        raw: String,
        selectionStart: Int,
        selectionEnd: Int,
        cleanCmd: String
    ): EditPlanOutcome {
        if (selectionStart in 0 until selectionEnd && selectionEnd <= raw.length) {
            val removed = raw.substring(selectionStart, selectionEnd).trim()
            val updated = normalizeSpacing(raw.removeRange(selectionStart, selectionEnd))
            return EditPlanOutcome.Ready(
                originalText = raw,
                updatedText = updated,
                preservedSnippets = listOfNotNull(
                    raw.substring(0, selectionStart).trim().takeIf { it.isNotBlank() },
                    raw.substring(selectionEnd).trim().takeIf { it.isNotBlank() }
                ),
                removedSnippet = removed,
                summaryBn = "নির্বাচিত মাঝখানের অংশ '$removed' বাদ দেওয়া হয়েছে।"
            )
        }

        // If user quoted a specific snippet inside middle command
        Regex("[\"“”']([^\"“”']+)[\"“”']").find(cleanCmd)?.let { m ->
            return deleteNamedOccurrence(raw, m.groupValues[1].trim(), cleanCmd, selectionStart)
        }

        // Try splitting by comma/dash clauses or middle sentence
        val sentences = splitSentencesWithOffsets(raw)
        if (sentences.size >= 3) {
            val midIdx = sentences.size / 2
            val mid = sentences[midIdx]
            val updated = normalizeSpacing(raw.removeRange(mid.start, mid.end))
            return EditPlanOutcome.Ready(
                originalText = raw,
                updatedText = updated,
                preservedSnippets = listOf(sentences.first().text.trim(), sentences.last().text.trim()),
                removedSnippet = mid.text.trim(),
                summaryBn = "মাঝখানের বাক্যটি বাদ দেওয়া হয়েছে।"
            )
        }

        val clauses = Regex("""([^,;—\-]+)([,;—\-]+\s*)?""").findAll(raw).toList()
        if (clauses.size >= 3) {
            val mid = clauses[clauses.size / 2]
            val updated = normalizeSpacing(raw.removeRange(mid.range.first, mid.range.last + 1))
            return EditPlanOutcome.Ready(
                originalText = raw,
                updatedText = updated,
                preservedSnippets = listOf(clauses.first().groupValues[1].trim(), clauses.last().groupValues[1].trim()),
                removedSnippet = mid.groupValues[1].trim(),
                summaryBn = "মাঝখানের অংশ '${mid.groupValues[1].trim()}' বাদ দেওয়া হয়েছে।"
            )
        }

        return EditPlanOutcome.Ambiguous(
            targetSnippet = "মাঝখানের অংশ",
            occurrenceCount = 0,
            clarificationQuestion = "মাঝখানের ঠিক কোন শব্দ বা অংশটা বাদ দেবো তা সিলেক্ট করুন বা নাম বলুন।"
        )
    }

    private fun extractNamedDeleteTarget(cleanCmd: String): String? {
        Regex("""["“”']([^"“”']+)["“”']\s*(?:শব্দটা|শব্দটি|শব্দ|অংশটা|অংশ|কথাটা)?\s*(?:বাদ দাও|কেটে দাও|মুছে দাও|delete|remove)""", RegexOption.IGNORE_CASE)
            .find(cleanCmd)?.let { return it.groupValues[1].trim() }

        Regex("""^(?:আচ্ছা|দয়া করে|দয়া করে|জার্ভিস|jarvis)?\s*(.+?)\s+(?:শব্দটা|শব্দটি|শব্দ|কথাটা)\s*(?:বাদ দাও|বাদ দে|কেটে দাও|কেটে দে|মুছে দাও|ডিলিট করো|delete করো|remove করো)""", RegexOption.IGNORE_CASE)
            .find(cleanCmd)?.let { m ->
                val tok = m.groupValues[1].trim()
                if (tok.isNotBlank() && tok !in setOf("শেষের", "প্রথম", "মাঝখানের", "এই", "ওই")) {
                    return tok
                }
            }

        Regex("""^(?:delete|remove)\s+(?:the\s+)?(?:word\s+)?["“”']?([^"“”']+?)["“”']?$""", RegexOption.IGNORE_CASE)
            .find(cleanCmd)?.let { m ->
                val tok = m.groupValues[1].trim()
                if (!tok.equals("last word", true) && !tok.equals("last sentence", true)) return tok
            }
        return null
    }

    private fun deleteNamedOccurrence(
        raw: String,
        target: String,
        cleanCmd: String,
        selectionStart: Int
    ): EditPlanOutcome {
        val matches = findTokenOccurrences(raw, target)
        if (matches.isEmpty()) {
            return EditPlanOutcome.Failed("লেখার মধ্যে '$target' শব্দটি খুঁজে পাওয়া যায়নি।")
        }
        val chosen = resolveAmbiguousMatch(matches, raw, cleanCmd, selectionStart)
            ?: return EditPlanOutcome.Ambiguous(
                targetSnippet = target,
                occurrenceCount = matches.size,
                clarificationQuestion = "লেখার মধ্যে '$target' ${matches.size}বার আছে — প্রথমটা না শেষেরটা বাদ দেবো?"
            )
        val updated = normalizeSpacing(raw.removeRange(chosen.first, chosen.last + 1))
        val prefix = raw.substring(0, chosen.first).trim()
        val suffix = raw.substring((chosen.last + 1).coerceAtMost(raw.length)).trim()
        return EditPlanOutcome.Ready(
            originalText = raw,
            updatedText = updated,
            preservedSnippets = listOfNotNull(prefix.takeIf { it.isNotBlank() }, suffix.takeIf { it.isNotBlank() }),
            removedSnippet = target,
            summaryBn = "'$target' শব্দটি বাদ দেওয়া হয়েছে।"
        )
    }

    private fun replaceTargetWithReplacement(
        raw: String,
        cleanCmd: String,
        selectionStart: Int,
        selectionEnd: Int
    ): EditPlanOutcome {
        val banglaReplace = Regex("""^(?:আচ্ছা|দয়া করে|দয়া করে|জার্ভিস|jarvis)?\s*(?:আগের লেখাটা রেখে\s+)?(?:শুধু\s+)?(.+?)(?:-?এর|\s+এর)?\s+জায়গায়\s+(.+?)\s*(?:লিখো|লেখো|লিখে দাও|বসাও|দাও|করো)?$""", RegexOption.IGNORE_CASE)
        val normalizedCmd = cleanCmd.replace("জায়গায়", "জায়গায়")
        val match = banglaReplace.find(normalizedCmd)
            ?: Regex("""replace\s+["“”']?(.+?)["“”']?\s+with\s+["“”']?(.+?)["“”']?$""", RegexOption.IGNORE_CASE).find(cleanCmd)
        if (match == null) {
            return EditPlanOutcome.Failed("কোন শব্দের জায়গায় কী লিখতে হবে তা বোঝা যায়নি।")
        }

        val rawOld = match.groupValues[1].trim().trim('"', '\'', '“', '”')
        val newText = match.groupValues[2].trim().trim('"', '\'', '“', '”', '।', '.')
        if (rawOld.isBlank() || newText.isBlank()) {
            return EditPlanOutcome.Failed("প্রতিস্থাপনের পুরনো বা নতুন অংশ খালি।")
        }

        val candidatesToMatch = buildList {
            add(rawOld)
            // Handle Bangla genitive suffixes like "কালকের জায়গায়" -> "কালকে" or "কাল"
            if (rawOld.endsWith("ের") && rawOld.length > 3) add(rawOld.dropLast(1))
            if (rawOld.endsWith("ের") && rawOld.length > 4) add(rawOld.dropLast(2))
            if (rawOld.endsWith("র") && rawOld.length > 2) add(rawOld.dropLast(1))
        }.distinct()

        for (candidate in candidatesToMatch) {
            val occs = findTokenOccurrences(raw, candidate)
            if (occs.isNotEmpty()) {
                return applySingleOccurrenceOrDisambiguatedReplace(raw, candidate, newText, cleanCmd, selectionStart)
            }
        }
        return EditPlanOutcome.Failed("লেখার মধ্যে '$rawOld' খুঁজে পাওয়া যায়নি, তাই পরিবর্তন করা হয়নি।")
    }

    private fun applySingleOccurrenceOrDisambiguatedReplace(
        raw: String,
        oldSnippet: String,
        newSnippet: String,
        cleanCmd: String,
        selectionStart: Int
    ): EditPlanOutcome {
        val occs = findTokenOccurrences(raw, oldSnippet)
        if (occs.isEmpty()) {
            return EditPlanOutcome.Failed("লেখার মধ্যে '$oldSnippet' খুঁজে পাওয়া যায়নি।")
        }
        val chosen = resolveAmbiguousMatch(occs, raw, cleanCmd, selectionStart)
            ?: return EditPlanOutcome.Ambiguous(
                targetSnippet = oldSnippet,
                occurrenceCount = occs.size,
                clarificationQuestion = "লেখার মধ্যে '$oldSnippet' ${occs.size}বার আছে — কোনটার জায়গায় '$newSnippet' লিখবো?"
            )
        val before = raw.substring(0, chosen.first)
        val after = raw.substring((chosen.last + 1).coerceAtMost(raw.length))
        val updated = before + newSnippet + after
        return EditPlanOutcome.Ready(
            originalText = raw,
            updatedText = updated,
            preservedSnippets = listOfNotNull(before.trim().takeIf { it.isNotBlank() }, after.trim().takeIf { it.isNotBlank() }),
            removedSnippet = oldSnippet,
            summaryBn = "'$oldSnippet'-এর জায়গায় '$newSnippet' লেখা হয়েছে।"
        )
    }

    private fun fixSpellingInText(
        raw: String,
        cleanCmd: String,
        selectionStart: Int,
        selectionEnd: Int
    ): EditPlanOutcome {
        val targetWordFromFocus = if (selectionStart in 0..raw.length) {
            extractWordAroundCursor(raw, selectionStart, selectionEnd)
        } else null

        // Check known misspelling dictionary across target word or full text
        for ((correct, typos) in COMMON_TYPO_FIXES) {
            for (typo in typos) {
                val occs = findTokenOccurrences(raw, typo)
                val hit = if (targetWordFromFocus != null && targetWordFromFocus.equals(typo, ignoreCase = true)) {
                    occs.minByOrNull { kotlin.math.abs(it.first - selectionStart) }
                } else {
                    occs.firstOrNull()
                }
                if (hit != null) {
                    val before = raw.substring(0, hit.first)
                    val after = raw.substring(hit.last + 1)
                    val matchedSlice = raw.substring(hit.first, hit.last + 1)
                    val replacement = if (matchedSlice.firstOrNull()?.isUpperCase() == true) {
                        correct.replaceFirstChar { it.titlecase(Locale.ROOT) }
                    } else correct
                    return EditPlanOutcome.Ready(
                        originalText = raw,
                        updatedText = before + replacement + after,
                        preservedSnippets = listOfNotNull(before.trim().takeIf { it.isNotBlank() }, after.trim().takeIf { it.isNotBlank() }),
                        removedSnippet = matchedSlice,
                        summaryBn = "'$matchedSlice'-এর বানান ঠিক করে '$replacement' করা হয়েছে।"
                    )
                }
            }
        }

        // Collapse accidental double punctuation or repeated adjacent characters in selected word
        if (targetWordFromFocus != null) {
            val cleaned = targetWordFromFocus.replace(Regex("(.)\\1{2,}"), "$1$1")
            if (cleaned != targetWordFromFocus) {
                val updated = raw.replaceFirst(targetWordFromFocus, cleaned)
                return EditPlanOutcome.Ready(
                    originalText = raw,
                    updatedText = updated,
                    preservedSnippets = emptyList(),
                    removedSnippet = targetWordFromFocus,
                    summaryBn = "'$targetWordFromFocus'-এর বানান ঠিক করে '$cleaned' করা হয়েছে।"
                )
            }
        }

        return EditPlanOutcome.Ambiguous(
            targetSnippet = targetWordFromFocus ?: "বানান",
            occurrenceCount = 0,
            clarificationQuestion = "কোন শব্দটার বানান কী হবে তা একটু স্পষ্ট করে বলুন।"
        )
    }

    private fun appendQuestionAtEnd(raw: String, cleanCmd: String): EditPlanOutcome {
        val explicitAfterCue = Regex("""(?:প্রশ্ন\s+যোগ\s+করো|add\s+(?:a\s+)?question)\s*(?:যে|:|,|-)?\s*(.+)$""", RegexOption.IGNORE_CASE)
            .find(cleanCmd)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.length >= 2 }
        if (explicitAfterCue == null) {
            return EditPlanOutcome.Ambiguous(
                targetSnippet = "শেষে প্রশ্ন",
                occurrenceCount = 0,
                clarificationQuestion = "শেষে ঠিক কোন প্রশ্নটি যোগ করতে হবে বলুন?"
            )
        }
        val questionText = "${explicitAfterCue.trimEnd('।', '.', '?', ' ')}?"
        val trimmedRaw = raw.trimEnd()
        val sep = if (trimmedRaw.endsWith("\n") || trimmedRaw.endsWith(" ")) "" else " "
        return EditPlanOutcome.Ready(
            originalText = raw,
            updatedText = "$trimmedRaw$sep$questionText",
            preservedSnippets = listOf(trimmedRaw),
            removedSnippet = null,
            summaryBn = "শেষে '$questionText' প্রশ্নটি যোগ করা হয়েছে।"
        )
    }

    private fun shortenTargetSentence(raw: String, selectionStart: Int): EditPlanOutcome {
        val sentences = splitSentencesWithOffsets(raw)
        if (sentences.isEmpty()) return EditPlanOutcome.Failed("ছোট করার মতো কোনো বাক্য পাওয়া যায়নি।")
        val target = if (selectionStart >= 0) {
            sentences.firstOrNull { selectionStart in it.start..it.end } ?: sentences.last()
        } else {
            sentences.last()
        }

        val fillers = Regex(
            """\b(আসলে|অনেকটা|সত্যি বলতে|একটুখানি|খুব বেশি|মূলত|actually|really|basically|very|quite|just)\b\s*""",
            RegexOption.IGNORE_CASE
        )
        var concise = target.text.replace(fillers, "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (concise.length >= target.text.trim().length) {
            // Secondary safe shortening: drop parentheticals or post-comma elaboration if present
            val withoutParens = concise.replace(Regex("""\s*\([^)]*\)"""), "").trim()
            concise = if (withoutParens.length < concise.length && withoutParens.length >= 6) {
                withoutParens
            } else {
                val words = concise.trimEnd('।', '.', '?', '!').split(Regex("\\s+")).filter { it.isNotBlank() }
                if (words.size >= 7) {
                    val punct = concise.lastOrNull()?.takeIf { it in charArrayOf('।', '.', '?', '!') } ?: '।'
                    words.take((words.size * 2) / 3).joinToString(" ") + punct
                } else concise
            }
        }
        if (concise == target.text.trim()) {
            return EditPlanOutcome.Failed("এই বাক্যটি ইতিমধ্যেই যথেষ্ট ছোট।")
        }
        val updated = normalizeSpacing(
            raw.substring(0, target.start) + concise + raw.substring(target.end)
        )
        val preserved = sentences.filter { it != target }.map { it.text.trim() }
        return EditPlanOutcome.Ready(
            originalText = raw,
            updatedText = updated,
            preservedSnippets = preserved,
            removedSnippet = null,
            summaryBn = "নির্বাচিত বাক্যটি ছোট করা হয়েছে এবং বাকি লেখা অপরিবর্তিত আছে।"
        )
    }

    private fun resolveAmbiguousMatch(
        matches: List<IntRange>,
        raw: String,
        cleanCmd: String,
        selectionStart: Int
    ): IntRange? {
        if (matches.size == 1) return matches.first()
        val lower = cleanCmd.lowercase(Locale.ROOT)
        if (lower.contains("প্রথম") || lower.contains("first") || lower.contains("শুরুর")) {
            return matches.first()
        }
        if (lower.contains("শেষের") || lower.contains("last") || lower.contains("নিচের")) {
            return matches.last()
        }
        if (selectionStart in 0..raw.length) {
            val nearCursor = matches.firstOrNull { selectionStart in (it.first - 1)..(it.last + 2) }
            if (nearCursor != null) return nearCursor
        }
        return null
    }

    private fun findTokenOccurrences(text: String, token: String): List<IntRange> {
        val clean = token.trim()
        if (clean.isEmpty()) return emptyList()
        val result = mutableListOf<IntRange>()
        var idx = 0
        while (idx <= text.length - clean.length) {
            val found = text.indexOf(clean, startIndex = idx, ignoreCase = true)
            if (found < 0) break
            val endExclusive = found + clean.length
            val beforeOk = found == 0 || text[found - 1].isWhitespace() || !text[found - 1].isLetterOrDigit()
            val afterOk = endExclusive >= text.length || text[endExclusive].isWhitespace() || !text[endExclusive].isLetterOrDigit()
            if (beforeOk && afterOk) {
                result += found until endExclusive
            }
            idx = endExclusive.coerceAtLeast(found + 1)
        }
        return result
    }

    private data class SentenceSpan(val start: Int, val end: Int, val text: String)

    private fun splitSentencesWithOffsets(text: String): List<SentenceSpan> {
        val out = mutableListOf<SentenceSpan>()
        var start = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '।' || ch == '.' || ch == '?' || ch == '!' || ch == '\n') {
                val end = (i + 1).coerceAtMost(text.length)
                val seg = text.substring(start, end)
                if (seg.isNotBlank()) out += SentenceSpan(start, end, seg)
                start = end
                while (start < text.length && text[start] == ' ') start++
                i = start
                continue
            }
            i++
        }
        if (start < text.length) {
            val seg = text.substring(start)
            if (seg.isNotBlank()) out += SentenceSpan(start, text.length, seg)
        }
        return out
    }

    private fun extractWordAroundCursor(text: String, selectionStart: Int, selectionEnd: Int): String? {
        if (selectionStart in 0 until selectionEnd && selectionEnd <= text.length) {
            return text.substring(selectionStart, selectionEnd).trim().takeIf { it.isNotBlank() }
        }
        val pos = selectionStart.coerceIn(0, (text.length - 1).coerceAtLeast(0))
        var l = pos
        while (l > 0 && !text[l - 1].isWhitespace()) l--
        var r = pos
        while (r < text.length && !text[r].isWhitespace()) r++
        return text.substring(l, r).trim('।', '.', ',', '?', '!', ' ').takeIf { it.isNotBlank() }
    }

    private fun normalizeSpacing(text: String): String {
        return text
            .replace(Regex("[ \t]{2,}"), " ")
            .replace(Regex(" +([।,.?!])"), "$1")
            .trim()
    }
}
