package com.jarvis.assistant.automation.intelligence

import com.jarvis.assistant.data.appintelligence.InstalledAppRecord
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

enum class AppMatchStage {
    EXACT_PACKAGE,
    EXACT_NAME,
    ALIAS,
    PREFIX,
    TOKEN_OVERLAP,
    PHONETIC,
    FUZZY,
    DISABLED,
    NOT_INSTALLED
}

data class AppMatchEvaluation(
    val result: AppResolutionResult,
    val stage: AppMatchStage,
    val confidence: Float,
    val resolutionTimeNs: Long
)

/**
 * 7-stage deterministic app name matcher inspired by MYRA fast app intelligence:
 * 1. Exact package ID
 * 2. Exact case-insensitive / normalized app name
 * 3. Multilingual alias map (English, Bengali script, Banglish, abbreviations)
 * 4. Normalized prefix / whole-word prefix match
 * 5. Multi-word token overlap (Jaccard)
 * 6. Phonetic matching (Soundex + Bengali-to-Latin phonetic transliteration)
 * 7. Combined Fuzzy similarity (Normalized Levenshtein + Jaro-Winkler) + Disabled-App inspection
 *
 * Also exposes microsecond-precision resolution timing for zero-stall <10ms voice dispatch.
 */
object AppNameMatcher {

    fun matchWithMetrics(
        query: String,
        installedApps: List<InstalledAppRecord>
    ): AppMatchEvaluation {
        val startNs = System.nanoTime()
        val rawTrimmed = query.trim()
        val cleaned = AppAliasResolver.cleanSpokenQuery(rawTrimmed)
        val normQuery = AppAliasResolver.normalizeToken(cleaned)
        val rawNormQuery = AppAliasResolver.normalizeToken(rawTrimmed)

        if (normQuery.isBlank()) {
            return AppMatchEvaluation(
                result = AppResolutionResult.NotInstalled(
                    query = rawTrimmed,
                    canonicalName = rawTrimmed,
                    knownPackageId = null,
                    verifiedWebsiteUrl = null
                ),
                stage = AppMatchStage.NOT_INSTALLED,
                confidence = 0f,
                resolutionTimeNs = (System.nanoTime() - startNs).coerceAtLeast(0L)
            )
        }

        val catalogEntry = AppAliasResolver.lookupKnownCatalog(cleaned)
            ?: AppAliasResolver.lookupKnownCatalog(rawTrimmed)

        val enabledLaunchable = installedApps.filter { it.isInstalled && it.isEnabled && it.isLaunchable }
        val enabledResult = resolveWithinPool(
            rawTrimmed = rawTrimmed,
            cleaned = cleaned,
            normQuery = normQuery,
            rawNormQuery = rawNormQuery,
            catalogEntry = catalogEntry,
            pool = enabledLaunchable
        )
        if (enabledResult != null) {
            return AppMatchEvaluation(
                result = enabledResult.first,
                stage = enabledResult.second,
                confidence = enabledResult.third,
                resolutionTimeNs = (System.nanoTime() - startNs).coerceAtLeast(0L)
            )
        }

        // Check disabled installed apps before claiming NotInstalled
        val disabledPool = installedApps.filter { it.isInstalled && !it.isEnabled }
        if (disabledPool.isNotEmpty()) {
            val disabledResult = resolveWithinPool(
                rawTrimmed = rawTrimmed,
                cleaned = cleaned,
                normQuery = normQuery,
                rawNormQuery = rawNormQuery,
                catalogEntry = catalogEntry,
                pool = disabledPool
            )
            if (disabledResult != null) {
                val matchedRecord = when (val inner = disabledResult.first) {
                    is AppResolutionResult.ExactMatch -> inner.record
                    is AppResolutionResult.AliasMatch -> inner.record
                    is AppResolutionResult.FuzzyMatch -> inner.record
                    is AppResolutionResult.DisambiguationRequired -> inner.candidates.firstOrNull()
                    is AppResolutionResult.DisabledApp -> inner.record
                    is AppResolutionResult.NotInstalled -> null
                }
                if (matchedRecord != null) {
                    return AppMatchEvaluation(
                        result = AppResolutionResult.DisabledApp(matchedRecord, disabledResult.second.name),
                        stage = AppMatchStage.DISABLED,
                        confidence = disabledResult.third,
                        resolutionTimeNs = (System.nanoTime() - startNs).coerceAtLeast(0L)
                    )
                }
            }
        }

        val canonicalName = catalogEntry?.displayName ?: cleaned.replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString()
        }
        return AppMatchEvaluation(
            result = AppResolutionResult.NotInstalled(
                query = rawTrimmed,
                canonicalName = canonicalName,
                knownPackageId = catalogEntry?.packageName,
                verifiedWebsiteUrl = catalogEntry?.verifiedWebsiteUrl
            ),
            stage = AppMatchStage.NOT_INSTALLED,
            confidence = 0f,
            resolutionTimeNs = (System.nanoTime() - startNs).coerceAtLeast(0L)
        )
    }

    private fun resolveWithinPool(
        rawTrimmed: String,
        cleaned: String,
        normQuery: String,
        rawNormQuery: String,
        catalogEntry: KnownAppCatalogEntry?,
        pool: List<InstalledAppRecord>
    ): Triple<AppResolutionResult, AppMatchStage, Float>? {
        if (pool.isEmpty()) return null

        // Stage 1: Direct packageName match
        pool.firstOrNull { it.packageName.equals(cleaned, ignoreCase = true) }?.let {
            return Triple(AppResolutionResult.ExactMatch(it, "PACKAGE_EXACT"), AppMatchStage.EXACT_PACKAGE, 1.0f)
        }

        // Stage 2: Exact case-insensitive / normalized app name match
        val exactHits = pool.filter {
            it.appName.equals(cleaned, ignoreCase = true) ||
                it.appName.equals(rawTrimmed, ignoreCase = true) ||
                it.normalizedName == normQuery ||
                it.normalizedName == rawNormQuery
        }
        if (exactHits.size == 1) {
            return Triple(AppResolutionResult.ExactMatch(exactHits.first(), "NAME_EXACT"), AppMatchStage.EXACT_NAME, 0.99f)
        }
        if (exactHits.size > 1) {
            return Triple(AppResolutionResult.DisambiguationRequired(cleaned, exactHits), AppMatchStage.EXACT_NAME, 0.95f)
        }

        // Stage 3: Alias match (English, Bengali script, Banglish, Abbreviations)
        if (catalogEntry != null) {
            val catalogPkgHit = pool.filter { it.packageName == catalogEntry.packageName }
            if (catalogPkgHit.size == 1) {
                return Triple(AppResolutionResult.AliasMatch(catalogPkgHit.first(), cleaned), AppMatchStage.ALIAS, 0.97f)
            }
        }

        val expandedCandidates = AppAliasResolver.expandAliasCandidates(cleaned, normQuery, catalogEntry)
        val aliasHits = pool.filter { record ->
            record.aliases.any { alias ->
                val normAlias = AppAliasResolver.normalizeToken(alias)
                normAlias in expandedCandidates || alias.lowercase(Locale.ROOT) in expandedCandidates
            }
        }.distinctBy { it.packageName }

        if (aliasHits.size == 1) {
            return Triple(AppResolutionResult.AliasMatch(aliasHits.first(), cleaned), AppMatchStage.ALIAS, 0.95f)
        }
        if (aliasHits.size > 1) {
            return Triple(AppResolutionResult.DisambiguationRequired(cleaned, aliasHits), AppMatchStage.ALIAS, 0.90f)
        }

        // Stage 4: Prefix / whole-word match (e.g. "insta" -> "Instagram", "whatsap" -> "WhatsApp")
        val cleanedLower = cleaned.lowercase(Locale.ROOT)
        if (normQuery.length >= 3) {
            val prefixHits = pool.filter { record ->
                val normName = record.normalizedName.ifBlank { AppAliasResolver.normalizeToken(record.appName) }
                val words = record.appName.lowercase(Locale.ROOT).split(Regex("[\\s._-]+"))
                normName.startsWith(normQuery) || words.any { it.startsWith(cleanedLower) }
            }.distinctBy { it.packageName }

            if (prefixHits.size == 1) {
                return Triple(AppResolutionResult.AliasMatch(prefixHits.first(), cleaned), AppMatchStage.PREFIX, 0.91f)
            }
            if (prefixHits.size > 1) {
                val exactWord = prefixHits.filter { rec ->
                    rec.appName.lowercase(Locale.ROOT).split(Regex("[\\s._-]+")).any { it == cleanedLower }
                }
                return if (exactWord.size == 1) {
                    Triple(AppResolutionResult.AliasMatch(exactWord.first(), cleaned), AppMatchStage.PREFIX, 0.91f)
                } else {
                    Triple(AppResolutionResult.DisambiguationRequired(cleaned, prefixHits), AppMatchStage.PREFIX, 0.85f)
                }
            }
        }

        // Stage 5: Token overlap / Jaccard (multi-word app names like "files google", "whatsapp business")
        val queryTokens = cleanedLower.split(Regex("[\\s._-]+")).filter { it.length >= 2 }.toSet()
        if (queryTokens.size >= 2) {
            data class TokenScoredApp(val record: InstalledAppRecord, val score: Float)
            val tokenScored = pool.mapNotNull { record ->
                val candidateTokens = record.appName.lowercase(Locale.ROOT)
                    .split(Regex("[\\s._-]+"))
                    .filter { it.length >= 2 }
                    .toSet()
                val score = tokenOverlapScore(queryTokens, candidateTokens)
                if (score >= 0.65f) TokenScoredApp(record, score) else null
            }.sortedByDescending { it.score }

            if (tokenScored.isNotEmpty()) {
                val top = tokenScored.first()
                val closeTies = tokenScored.filter {
                    top.score - it.score <= 0.05f && it.record.packageName != top.record.packageName
                }
                return if (closeTies.isNotEmpty()) {
                    Triple(
                        AppResolutionResult.DisambiguationRequired(
                            cleaned,
                            (listOf(top) + closeTies).map { it.record }.distinctBy { it.packageName }
                        ),
                        AppMatchStage.TOKEN_OVERLAP,
                        top.score
                    )
                } else {
                    Triple(AppResolutionResult.AliasMatch(top.record, cleaned), AppMatchStage.TOKEN_OVERLAP, top.score)
                }
            }
        }

        // Stage 6 & 7: Phonetic similarity (Bangla transliteration + Soundex) & Combined Fuzzy (Levenshtein + Jaro-Winkler)
        val romanQuery = transliterateBanglaToRoman(cleaned).ifBlank { normQuery }
        val phoneticQuery = phoneticCanonical(romanQuery)
        val soundexQuery = soundex(romanQuery)

        if (normQuery.length >= 3 || phoneticQuery.length >= 3) {
            data class FuzzyScoredApp(val record: InstalledAppRecord, val score: Float, val isPhonetic: Boolean)

            val scored = pool.mapNotNull { record ->
                val targetTokens = buildList {
                    add(record.normalizedName.ifBlank { AppAliasResolver.normalizeToken(record.appName) })
                    record.aliases.forEach { add(AppAliasResolver.normalizeToken(it)) }
                }.filter { it.length >= 3 }

                var bestFuzzy = 0f
                var bestPhonetic = 0f

                for (token in targetTokens) {
                    val lev = AppAliasResolver.similarity(normQuery, token)
                    val jw = jaroWinklerSimilarity(normQuery, token)
                    val combinedFuzzy = 0.55f * lev + 0.45f * jw
                    if (combinedFuzzy > bestFuzzy) bestFuzzy = combinedFuzzy

                    val romanToken = transliterateBanglaToRoman(token).ifBlank { token }
                    val phonToken = phoneticCanonical(romanToken)
                    val pSim = if (phoneticQuery.isNotEmpty() && phonToken.isNotEmpty()) {
                        if (phoneticQuery == phonToken) 0.94f
                        else 0.60f * AppAliasResolver.similarity(phoneticQuery, phonToken) +
                            0.40f * jaroWinklerSimilarity(phoneticQuery, phonToken)
                    } else 0f
                    val sdxMatch = if (soundexQuery.isNotEmpty() && soundexQuery == soundex(romanToken)) 0.86f else 0f
                    val phonScore = max(pSim, sdxMatch)
                    if (phonScore > bestPhonetic) bestPhonetic = phonScore
                }

                val overall = max(bestFuzzy, bestPhonetic * 0.95f)
                val threshold = if (normQuery.length <= 3) 0.82f else 0.72f
                if (overall >= threshold) {
                    FuzzyScoredApp(record, overall, isPhonetic = bestPhonetic > bestFuzzy)
                } else null
            }.sortedByDescending { it.score }

            if (scored.isNotEmpty()) {
                val top = scored.first()
                val closeTies = scored.filter {
                    top.score - it.score <= 0.04f && it.record.packageName != top.record.packageName
                }
                val stage = if (top.isPhonetic) AppMatchStage.PHONETIC else AppMatchStage.FUZZY
                return if (closeTies.isNotEmpty()) {
                    Triple(
                        AppResolutionResult.DisambiguationRequired(
                            cleaned,
                            (listOf(top) + closeTies).map { it.record }.distinctBy { it.packageName }
                        ),
                        stage,
                        top.score
                    )
                } else {
                    Triple(AppResolutionResult.FuzzyMatch(top.record, top.score), stage, top.score)
                }
            }
        }

        return null
    }

    fun tokenOverlapScore(queryTokens: Set<String>, candidateTokens: Set<String>): Float {
        if (queryTokens.isEmpty() || candidateTokens.isEmpty()) return 0f
        var matched = 0f
        for (qt in queryTokens) {
            if (qt in candidateTokens) {
                matched += 1f
            } else if (candidateTokens.any { it.startsWith(qt) || qt.startsWith(it) }) {
                matched += 0.8f
            }
        }
        val union = (queryTokens + candidateTokens).size.toFloat()
        val coverage = matched / queryTokens.size.toFloat()
        val jaccard = matched / union
        return 0.65f * coverage + 0.35f * jaccard
    }

    fun jaroWinklerSimilarity(s1: String, s2: String): Float {
        if (s1 == s2) return 1.0f
        val len1 = s1.length
        val len2 = s2.length
        if (len1 == 0 || len2 == 0) return 0f

        val matchDistance = (max(len1, len2) / 2 - 1).coerceAtLeast(0)
        val s1Matches = BooleanArray(len1)
        val s2Matches = BooleanArray(len2)

        var matches = 0
        for (i in 0 until len1) {
            val start = max(0, i - matchDistance)
            val end = min(i + matchDistance + 1, len2)
            for (j in start until end) {
                if (s2Matches[j] || s1[i] != s2[j]) continue
                s1Matches[i] = true
                s2Matches[j] = true
                matches++
                break
            }
        }
        if (matches == 0) return 0f

        var transpositions = 0
        var k = 0
        for (i in 0 until len1) {
            if (!s1Matches[i]) continue
            while (!s2Matches[k]) k++
            if (s1[i] != s2[k]) transpositions++
            k++
        }

        val jaro = (
            matches.toFloat() / len1 +
                matches.toFloat() / len2 +
                (matches - transpositions / 2f) / matches
            ) / 3f

        var prefix = 0
        val maxPrefix = min(4, min(len1, len2))
        while (prefix < maxPrefix && s1[prefix] == s2[prefix]) {
            prefix++
        }
        return (jaro + 0.1f * prefix * (1f - jaro)).coerceIn(0f, 1f)
    }

    fun soundex(input: String): String {
        val letters = input.uppercase(Locale.ROOT).filter { it in 'A'..'Z' }
        if (letters.isEmpty()) return ""
        val first = letters[0]
        fun code(c: Char): Char = when (c) {
            'B', 'F', 'P', 'V' -> '1'
            'C', 'G', 'J', 'K', 'Q', 'S', 'X', 'Z' -> '2'
            'D', 'T' -> '3'
            'L' -> '4'
            'M', 'N' -> '5'
            'R' -> '6'
            else -> '0'
        }
        val sb = StringBuilder().append(first)
        var prevCode = code(first)
        for (i in 1 until letters.length) {
            val c = code(letters[i])
            if (c != '0' && c != prevCode) {
                sb.append(c)
                if (sb.length == 4) break
            }
            if (letters[i] !in setOf('H', 'W')) {
                prevCode = c
            }
        }
        while (sb.length < 4) sb.append('0')
        return sb.toString()
    }

    fun phoneticCanonical(raw: String): String {
        val cleaned = raw.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
        if (cleaned.isEmpty()) return ""
        var s = cleaned
            .replace("ph", "f")
            .replace("ck", "k")
            .replace("ch", "c")
            .replace("sh", "s")
            .replace("th", "t")
            .replace("gh", "g")
            .replace("you", "u")
            .replace("oo", "u")
            .replace("ee", "i")
            .replace("y", "i")
            .replace("w", "u")
            .replace("v", "b")
            .replace("z", "s")
            .replace("j", "s")
            .replace("q", "k")

        // Collapse consecutive duplicates
        val collapsed = StringBuilder()
        var prev = '\u0000'
        for (ch in s) {
            if (ch != prev) {
                collapsed.append(ch)
                prev = ch
            }
        }
        s = collapsed.toString()
        // Keep leading character + consonant skeleton for noise-resilient Banglish/English comparison
        val skeleton = StringBuilder()
        s.forEachIndexed { index, ch ->
            if (index == 0 || ch !in charArrayOf('a', 'e', 'i', 'o', 'u')) {
                skeleton.append(ch)
            }
        }
        return skeleton.toString()
    }

    /**
     * Lightweight Bengali Unicode to Romanized Banglish phonetic transliterator so even
     * previously unseen Bengali spellings (e.g. "মেসেনজার", "ইউটুব", "ইনস্টা") resolve phonetically.
     */
    fun transliterateBanglaToRoman(input: String): String {
        val hasBangla = input.any { it in '\u0980'..'\u09FF' }
        if (!hasBangla) return input.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
        val normalized = input
            .replace("\u09A1\u09BC", "\u09DC")
            .replace("\u09A2\u09BC", "\u09DD")
            .replace("\u09AF\u09BC", "\u09DF")
        val sb = StringBuilder()
        for (ch in normalized) {
            when (ch) {
                'অ' -> sb.append("o")
                'আ', 'া' -> sb.append("a")
                'ই', 'ঈ', 'ি', 'ী' -> sb.append("i")
                'উ', 'ঊ', 'ু', 'ূ' -> sb.append("u")
                'এ', 'ে' -> sb.append("e")
                'ঐ', 'ৈ' -> sb.append("oi")
                'ও', 'ো' -> sb.append("o")
                'ঔ', 'ৌ' -> sb.append("ou")
                'ক' -> sb.append("k")
                'খ' -> sb.append("kh")
                'গ' -> sb.append("g")
                'ঘ' -> sb.append("gh")
                'চ' -> sb.append("ch")
                'ছ' -> sb.append("chh")
                'জ', 'য' -> sb.append("j")
                'ঝ' -> sb.append("jh")
                'ট', 'ত', 'ৎ' -> sb.append("t")
                'ঠ', 'থ' -> sb.append("th")
                'ড', 'দ', '\u09DC' -> sb.append("d")
                'ঢ', 'ধ', '\u09DD' -> sb.append("dh")
                'ন', 'ণ', 'ং' -> sb.append("n")
                'প' -> sb.append("p")
                'ফ' -> sb.append("f")
                'ব', 'ভ' -> sb.append("b")
                'ম' -> sb.append("m")
                '\u09DF' -> sb.append("y")
                'র' -> sb.append("r")
                'ল' -> sb.append("l")
                'শ', 'ষ', 'স' -> sb.append("s")
                'হ' -> sb.append("h")
                in 'a'..'z', in 'A'..'Z', in '0'..'9' -> sb.append(ch.lowercaseChar())
                else -> {}
            }
        }
        return sb.toString()
    }
}
