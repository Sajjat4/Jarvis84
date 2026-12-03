package com.jarvis.assistant.data.social

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SocialMediaDataParserTest {

    @Test
    fun `plain text importer extracts owner metadata, friends, handles, urls, and pages`() {
        val raw = """
            Account: Sajjat Hossain
            Email: sajjat.main@example.com
            Tanvir Ahmed - @tanvir.dev (https://facebook.com/tanvir.dev)
            Nusrat Jahan
            Page: Kotlin Developers BD
        """.trimIndent()

        val parsed = SocialMediaDataParser.parseImportedTextOrJson(raw)
        assertEquals("Sajjat Hossain", parsed.detectedOwnerName)
        assertEquals("sajjat.main@example.com", parsed.detectedOwnerIdentifier)
        assertEquals(2, parsed.friends.size)
        assertEquals("Tanvir Ahmed", parsed.friends[0].name)
        assertEquals("@tanvir.dev", parsed.friends[0].messengerHandle)
        assertEquals("https://facebook.com/tanvir.dev", parsed.friends[0].profileUrl)
        assertEquals(listOf("Kotlin Developers BD"), parsed.pagesOrGroups)
    }

    @Test
    fun `resolveFriendMatch distinguishes verified friend, ambiguous duplicate, and unverified stranger`() {
        val friends = listOf(
            FacebookFriendEntry("Tanvir Ahmed", messengerHandle = "@tanvir.dev"),
            FacebookFriendEntry("Rahim Khan"),
            FacebookFriendEntry("Rahim Chowdhury")
        )

        val exact = SocialMediaDataParser.resolveFriendMatch(friends, "tanvir")
        assertTrue(exact is FriendMatchResult.VerifiedMatch)
        assertEquals("Tanvir Ahmed", (exact as FriendMatchResult.VerifiedMatch).friend.name)

        val ambiguous = SocialMediaDataParser.resolveFriendMatch(friends, "Rahim")
        assertTrue(ambiguous is FriendMatchResult.Ambiguous)

        val stranger = SocialMediaDataParser.resolveFriendMatch(friends, "Random Stranger")
        assertTrue(stranger is FriendMatchResult.NotInVerifiedList)
    }

    @Test
    fun `detectAccountMismatch flags different logged-in Chrome account and allows matching owner`() {
        val mismatchScreen = """
            Facebook
            Continue as Backup Demo Account
            Not you? Switch account
        """.trimIndent()
        val mismatch = SocialMediaDataParser.detectAccountMismatch(
            savedOwnerName = "Sajjat Hossain",
            savedOwnerIdentifier = "sajjat.main@example.com",
            visibleScreenText = mismatchScreen
        )
        assertTrue(mismatch.isMismatch)
        assertTrue(mismatch.detectedChromeAccount.contains("Backup Demo"))
        assertEquals("Sajjat Hossain", mismatch.expectedAccount)

        val matchingScreen = """
            Meta Accounts Center
            Sajjat Hossain
            Download your information
        """.trimIndent()
        val matched = SocialMediaDataParser.detectAccountMismatch(
            savedOwnerName = "Sajjat Hossain",
            savedOwnerIdentifier = "sajjat.main@example.com",
            visibleScreenText = matchingScreen
        )
        assertFalse(matched.isMismatch)
    }
}
