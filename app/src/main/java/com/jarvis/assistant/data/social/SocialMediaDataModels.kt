package com.jarvis.assistant.data.social

import com.jarvis.assistant.util.StringSimilarityUtils
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class FacebookFriendEntry(
    val name: String,
    val profileUrl: String = "",
    val messengerHandle: String = "",
    val notes: String = ""
)

data class FacebookVaultData(
    val accountOwnerName: String = "",
    val accountEmailOrPhone: String = "",
    val profileUrl: String = "",
    val friends: List<FacebookFriendEntry> = emptyList(),
    val pagesOrGroups: List<String> = emptyList(),
    val customNotes: String = "",
    val rawImportedSummary: String = "",
    val lastUpdatedMs: Long = 0L,
    val lastAutoDownloadStatus: String = ""
)

data class ParsedFacebookImport(
    val detectedOwnerName: String = "",
    val detectedOwnerIdentifier: String = "",
    val detectedProfileUrl: String = "",
    val friends: List<FacebookFriendEntry> = emptyList(),
    val pagesOrGroups: List<String> = emptyList(),
    val summaryNote: String = ""
)

sealed class FriendMatchResult {
    data class VerifiedMatch(val friend: FacebookFriendEntry) : FriendMatchResult()
    data class Ambiguous(val candidates: List<FacebookFriendEntry>) : FriendMatchResult()
    data object NotInVerifiedList : FriendMatchResult()
}

data class AccountMismatchResult(
    val isMismatch: Boolean,
    val detectedChromeAccount: String = "",
    val expectedAccount: String = ""
)

/**
 * Pure Kotlin parser, verified friend matcher, Chrome account-mismatch detector,
 * and LLM prompt summarizer for the Settings -> Social Media & Facebook Data vault.
 */
object SocialMediaDataParser {

    fun parseImportedTextOrJson(rawInput: String): ParsedFacebookImport {
        val raw = rawInput.trim()
        if (raw.isBlank()) return ParsedFacebookImport()

        if (raw.startsWith("{") || raw.startsWith("[")) {
            parseJsonPayload(raw)?.let { return it }
        }
        return parsePlainTextList(raw)
    }

    private fun parseJsonPayload(raw: String): ParsedFacebookImport? {
        return try {
            val friends = LinkedHashMap<String, FacebookFriendEntry>()
            val pages = LinkedHashSet<String>()
            var ownerName = ""
            var ownerEmail = ""
            var profileUrl = ""

            fun addFriend(nameRaw: String, urlRaw: String = "", handleRaw: String = "", notesRaw: String = "") {
                val clean = nameRaw.trim()
                if (clean.length < 2 || clean.length > 80) return
                val key = clean.lowercase(Locale.ROOT)
                val existing = friends[key]
                friends[key] = if (existing == null) {
                    FacebookFriendEntry(
                        name = clean,
                        profileUrl = urlRaw.trim(),
                        messengerHandle = handleRaw.trim(),
                        notes = notesRaw.trim()
                    )
                } else {
                    existing.copy(
                        profileUrl = existing.profileUrl.ifBlank { urlRaw.trim() },
                        messengerHandle = existing.messengerHandle.ifBlank { handleRaw.trim() },
                        notes = existing.notes.ifBlank { notesRaw.trim() }
                    )
                }
            }

            if (raw.startsWith("[")) {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i)
                    if (obj != null) {
                        val n = obj.optString("name").ifBlank { obj.optString("title") }.trim()
                        val u = obj.optString("profileUrl").ifBlank { obj.optString("url") }.ifBlank { obj.optString("uri") }.trim()
                        val h = obj.optString("messengerHandle").ifBlank { obj.optString("handle") }.trim()
                        val note = obj.optString("notes").trim()
                        if (n.isNotBlank()) addFriend(n, u, h, note)
                    } else {
                        val s = arr.optString(i).trim()
                        if (s.isNotBlank()) addFriend(s)
                    }
                }
            } else {
                val root = JSONObject(raw)
                // Support our own saved vault schema as well as Facebook official export schemas
                ownerName = root.optString("accountOwnerName").trim()
                ownerEmail = root.optString("accountEmailOrPhone").trim()
                profileUrl = root.optString("profileUrl").trim()

                // Official Facebook export: profile_v2 / profile_information
                root.optJSONObject("profile_v2")?.let { p ->
                    p.optJSONObject("name")?.optString("full_name")?.takeIf { it.isNotBlank() }?.let { ownerName = it }
                    val emails = p.optJSONObject("emails")?.optJSONArray("emails")
                    if (emails != null && emails.length() > 0) {
                        ownerEmail = emails.optString(0).trim().ifBlank { ownerEmail }
                    }
                    profileUrl = p.optString("profile_uri").ifBlank { profileUrl }
                }

                // Official Facebook export: friends_v2 or custom friends array
                val friendsArrays = listOfNotNull(
                    root.optJSONArray("friends_v2"),
                    root.optJSONArray("friends"),
                    root.optJSONArray("contacts")
                )
                for (arr in friendsArrays) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i)
                        if (obj != null) {
                            val n = obj.optString("name").ifBlank { obj.optString("full_name") }.trim()
                            val u = obj.optString("profileUrl").ifBlank { obj.optString("uri") }.ifBlank { obj.optString("url") }.trim()
                            val h = obj.optString("messengerHandle").ifBlank { obj.optString("username") }.trim()
                            val note = obj.optString("notes").trim()
                            if (n.isNotBlank()) addFriend(n, u, h, note)
                        } else {
                            val s = arr.optString(i).trim()
                            if (s.isNotBlank()) addFriend(s)
                        }
                    }
                }

                // Pages & groups
                listOfNotNull(
                    root.optJSONArray("pages_liked_v2"),
                    root.optJSONArray("pagesOrGroups"),
                    root.optJSONArray("groups")
                ).forEach { arr ->
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i)
                        val title = obj?.optString("name")?.ifBlank { obj.optString("title") }?.trim()
                            ?: arr.optString(i).trim()
                        if (title.isNotBlank()) pages += title
                    }
                }
            }

            ParsedFacebookImport(
                detectedOwnerName = ownerName,
                detectedOwnerIdentifier = ownerEmail,
                detectedProfileUrl = profileUrl,
                friends = friends.values.toList(),
                pagesOrGroups = pages.toList(),
                summaryNote = "Imported ${friends.size} friend(s) from structured Facebook JSON"
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun parsePlainTextList(raw: String): ParsedFacebookImport {
        val friends = LinkedHashMap<String, FacebookFriendEntry>()
        val pages = LinkedHashSet<String>()
        var ownerName = ""
        var ownerEmail = ""

        val lines = raw.split('\n', '\r')
            .map { it.trim() }
            .filter { it.isNotBlank() }

        for (line in lines) {
            val lower = line.lowercase(Locale.ROOT)
            when {
                lower.startsWith("name:") || lower.startsWith("owner:") || lower.startsWith("account:") -> {
                    val value = line.substringAfter(':').trim()
                    if (value.isNotBlank() && ownerName.isBlank()) ownerName = value
                }
                lower.startsWith("email:") || lower.startsWith("phone:") || lower.startsWith("id:") -> {
                    val value = line.substringAfter(':').trim()
                    if (value.isNotBlank() && ownerEmail.isBlank()) ownerEmail = value
                }
                lower.startsWith("page:") || lower.startsWith("group:") -> {
                    val value = line.substringAfter(':').trim()
                    if (value.isNotBlank()) pages += value
                }
                else -> {
                    // Support comma-separated single line OR "Friend Name - @handle" OR "Friend Name (https://...)"
                    val segments = if (!line.contains("http") && line.count { it == ',' } >= 2) {
                        line.split(',').map { it.trim() }.filter { it.isNotBlank() }
                    } else {
                        listOf(line.removePrefix("-").removePrefix("*").removePrefix("•").trim())
                    }
                    for (seg in segments) {
                        val urlMatch = Regex("https?://[^\\s)]+").find(seg)
                        val url = urlMatch?.value.orEmpty()
                        var clean = seg.replace(url, "").replace("()", "").trim()
                        var handle = ""
                        val sepIdx = clean.indexOfAny(charArrayOf('|', '—'))
                        if (sepIdx > 0) {
                            handle = clean.substring(sepIdx + 1).trim()
                            clean = clean.substring(0, sepIdx).trim()
                        } else if (clean.contains(" - ")) {
                            handle = clean.substringAfter(" - ").trim()
                            clean = clean.substringBefore(" - ").trim()
                        } else if (clean.contains(" @")) {
                            handle = "@" + clean.substringAfter(" @").trim()
                            clean = clean.substringBefore(" @").trim()
                        }
                        if (clean.length in 2..80) {
                            val key = clean.lowercase(Locale.ROOT)
                            if (!friends.containsKey(key)) {
                                friends[key] = FacebookFriendEntry(
                                    name = clean,
                                    profileUrl = url,
                                    messengerHandle = handle
                                )
                            }
                        }
                    }
                }
            }
        }

        return ParsedFacebookImport(
            detectedOwnerName = ownerName,
            detectedOwnerIdentifier = ownerEmail,
            friends = friends.values.toList(),
            pagesOrGroups = pages.toList(),
            summaryNote = if (friends.isNotEmpty()) "Parsed ${friends.size} friend(s) from text" else ""
        )
    }

    fun resolveFriendMatch(friends: List<FacebookFriendEntry>, query: String): FriendMatchResult {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank() || friends.isEmpty()) return FriendMatchResult.NotInVerifiedList

        val normQuery = StringSimilarityUtils.normalizeText(cleanQuery)
        if (normQuery.isBlank()) return FriendMatchResult.NotInVerifiedList

        // 1. Exact full name or handle match
        val exact = friends.filter {
            StringSimilarityUtils.normalizeText(it.name) == normQuery ||
                (it.messengerHandle.isNotBlank() &&
                    StringSimilarityUtils.normalizeText(it.messengerHandle.removePrefix("@")) == normQuery)
        }
        if (exact.size == 1) return FriendMatchResult.VerifiedMatch(exact.single())
        if (exact.size > 1) return FriendMatchResult.Ambiguous(exact)

        // 2. Token / partial word overlap (whole word or strong prefix)
        val qTokens = normQuery.split(' ').filter { it.length >= 2 }
        val partial = friends.filter { entry ->
            val normName = StringSimilarityUtils.normalizeText(entry.name)
            val normHandle = StringSimilarityUtils.normalizeText(entry.messengerHandle.removePrefix("@"))
            val nameTokens = normName.split(' ').filter { it.isNotBlank() }
            (qTokens.isNotEmpty() && qTokens.all { qt -> nameTokens.any { nt -> nt == qt || nt.startsWith(qt) } }) ||
                (normHandle.isNotBlank() && normHandle == normQuery)
        }
        if (partial.size == 1) return FriendMatchResult.VerifiedMatch(partial.single())
        if (partial.size > 1) return FriendMatchResult.Ambiguous(partial.take(4))

        // 3. Phonetic / ASR minor spelling drift
        val fuzzy = friends.mapNotNull { entry ->
            val sim = StringSimilarityUtils.calculateSimilarity(
                StringSimilarityUtils.normalizeText(entry.name),
                normQuery
            )
            if (sim >= 0.78f) entry to sim else null
        }.sortedByDescending { it.second }

        return when {
            fuzzy.size == 1 -> FriendMatchResult.VerifiedMatch(fuzzy.single().first)
            fuzzy.size > 1 && (fuzzy[0].second - fuzzy[1].second) >= 0.12f -> FriendMatchResult.VerifiedMatch(fuzzy[0].first)
            fuzzy.size > 1 -> FriendMatchResult.Ambiguous(fuzzy.take(4).map { it.first })
            else -> FriendMatchResult.NotInVerifiedList
        }
    }

    /**
     * Checks Chrome / WebView screen text against the user's saved Facebook account identity
     * to catch when Chrome has a different secondary account logged in.
     */
    fun detectAccountMismatch(
        savedOwnerName: String,
        savedOwnerIdentifier: String,
        visibleScreenText: String
    ): AccountMismatchResult {
        val cleanOwner = savedOwnerName.trim()
        val cleanId = savedOwnerIdentifier.trim()
        if ((cleanOwner.isBlank() && cleanId.isBlank()) || visibleScreenText.isBlank()) {
            return AccountMismatchResult(isMismatch = false)
        }

        val lowerScreen = visibleScreenText.lowercase(Locale.ROOT)
        val expectedLabel = cleanOwner.ifBlank { cleanId }

        val ownerPresent = cleanOwner.length >= 3 && lowerScreen.contains(cleanOwner.lowercase(Locale.ROOT))
        val idPresent = cleanId.length >= 4 && lowerScreen.contains(cleanId.lowercase(Locale.ROOT))
        if (ownerPresent || idPresent) {
            return AccountMismatchResult(isMismatch = false, expectedAccount = expectedLabel)
        }

        // Look for patterns like "Continue as X", "Logged in as X", "Switch account", or visible other email
        val loginAsRegex = Regex(
            "(?:continue as|logged in as|log in as|signed in as|not you\\?|অ্যাকাউন্ট:)\\s*([A-Za-z0-9_.@\\- ]{3,40})",
            RegexOption.IGNORE_CASE
        )
        val detectedMatch = loginAsRegex.find(visibleScreenText)?.groupValues?.getOrNull(1)?.trim()
        if (!detectedMatch.isNullOrBlank()) {
            val normDetected = StringSimilarityUtils.normalizeText(detectedMatch)
            val normOwner = StringSimilarityUtils.normalizeText(cleanOwner)
            val normId = StringSimilarityUtils.normalizeText(cleanId)
            val matchesOwner = normOwner.isNotBlank() && (normDetected.contains(normOwner) || normOwner.contains(normDetected))
            val matchesId = normId.isNotBlank() && (normDetected.contains(normId) || normId.contains(normDetected))
            if (!matchesOwner && !matchesId) {
                return AccountMismatchResult(
                    isMismatch = true,
                    detectedChromeAccount = detectedMatch,
                    expectedAccount = expectedLabel
                )
            }
        }

        // Check for another email shown inside Chrome Facebook account page
        val emailRegex = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
        val foundEmail = emailRegex.find(visibleScreenText)?.value?.trim()
        if (!foundEmail.isNullOrBlank() && cleanId.contains("@") && !foundEmail.equals(cleanId, ignoreCase = true)) {
            return AccountMismatchResult(
                isMismatch = true,
                detectedChromeAccount = foundEmail,
                expectedAccount = expectedLabel
            )
        }

        return AccountMismatchResult(isMismatch = false, expectedAccount = expectedLabel)
    }

    fun buildPromptContextSummary(data: FacebookVaultData): String {
        val hasOwner = data.accountOwnerName.isNotBlank() || data.accountEmailOrPhone.isNotBlank()
        val hasFriends = data.friends.isNotEmpty()
        val hasPages = data.pagesOrGroups.isNotEmpty()
        val hasNotes = data.customNotes.isNotBlank()
        if (!hasOwner && !hasFriends && !hasPages && !hasNotes) return ""

        return buildString {
            appendLine("[USER SOCIAL MEDIA & FACEBOOK DATA VAULT]:")
            if (data.accountOwnerName.isNotBlank()) {
                appendLine("- Main Facebook Account Name: ${data.accountOwnerName}")
            }
            if (data.accountEmailOrPhone.isNotBlank()) {
                appendLine("- Main Facebook Account Identifier/Email: ${data.accountEmailOrPhone}")
            }
            if (data.profileUrl.isNotBlank()) {
                appendLine("- Main Facebook Profile URL: ${data.profileUrl}")
            }
            if (hasFriends) {
                val preview = data.friends.take(28).joinToString(", ") { f ->
                    if (f.messengerHandle.isNotBlank()) "${f.name} (${f.messengerHandle})" else f.name
                }
                appendLine("- Verified Facebook/Messenger Friends (${data.friends.size} saved): $preview")
                appendLine("  * MESSENGER AUTHENTICITY RULE: Always prefer these verified friends for Messenger chats/messages/calls. NEVER message strangers who are not in the user's verified friend list without explicit confirmation!")
            }
            if (hasPages) {
                appendLine("- Saved Facebook Pages/Groups: ${data.pagesOrGroups.take(12).joinToString(", ")}")
            }
            if (hasNotes) {
                appendLine("- User Facebook/Social Notes: ${data.customNotes.take(360)}")
            }
        }.trim()
    }
}
