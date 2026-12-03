package com.jarvis.assistant.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DomainValidatorAndVaultTest {

    private class InMemorySecretStore : CredentialVault.KeyValueSecretStore {
        private val map = LinkedHashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
        override fun allKeys(): Set<String> = map.keys.toSet()
    }

    @Test
    fun `exact origin match rejects scheme subdomain and port mismatches`() {
        assertTrue(DomainValidator.isExactOriginMatch("https://example.com/login", "https://example.com/dashboard"))
        assertTrue(DomainValidator.isExactOriginMatch("https://example.com:443/a", "https://example.com/b"))

        assertFalse(DomainValidator.isExactOriginMatch("https://example.com", "http://example.com"))
        assertFalse(DomainValidator.isExactOriginMatch("https://example.com", "https://sub.example.com"))
        assertFalse(DomainValidator.isExactOriginMatch("https://example.com", "https://example.com:8443"))
        assertFalse(DomainValidator.isExactOriginMatch("https://example.com", "https://evil-example.com"))
    }

    @Test
    fun `google oauth and unsafe schemes are accurately classified`() {
        assertTrue(DomainValidator.isGoogleOAuthUrl("https://accounts.google.com/o/oauth2/v2/auth"))
        assertTrue(DomainValidator.isGoogleOAuthUrl("https://www.google.com/signin/oauth"))
        assertFalse(DomainValidator.isGoogleOAuthUrl("https://example.com/login"))

        assertTrue(DomainValidator.isBlockedNavigationScheme("javascript:alert(1)"))
        assertTrue(DomainValidator.isBlockedNavigationScheme("intent://scan/#Intent;end"))
        assertFalse(DomainValidator.isBlockedNavigationScheme("https://portal.example.org/home"))

        assertTrue(DomainValidator.isEssentialAuthOrCaptchaHost("https://challenges.cloudflare.com/turnstile"))
        assertTrue(DomainValidator.isEssentialAuthOrCaptchaHost("https://www.recaptcha.net/recaptcha/api.js"))
    }

    @Test
    fun `normalizeUserInputToUrl normalizes domains and search queries safely`() {
        assertEquals("https://github.com", DomainValidator.normalizeUserInputToUrl("github.com"))
        assertEquals(
            "https://www.google.com/search?q=kotlin+compose",
            DomainValidator.normalizeUserInputToUrl("kotlin compose")
        )
    }

    @Test
    fun `credential vault scopes entries strictly by exact origin and hides password in toString`() {
        val vault = CredentialVault(InMemorySecretStore())
        val saved = vault.saveCredentialForExactOrigin(
            urlOrOrigin = "https://portal.example.com/signin?next=/home",
            email = "user@gmail.com",
            password = "SuperSecretValue!99"
        )
        assertTrue(saved)

        val exact = vault.getCredentialForExactOrigin("https://portal.example.com/settings")
        assertNotNull(exact)
        assertEquals("user@gmail.com", exact?.email)
        assertEquals("SuperSecretValue!99", exact?.password)
        assertFalse(exact.toString().contains("SuperSecretValue"))

        // Subdomain or different scheme must NOT receive the credential
        assertNull(vault.getCredentialForExactOrigin("https://example.com/signin"))
        assertNull(vault.getCredentialForExactOrigin("http://portal.example.com/signin"))

        assertTrue(vault.deleteCredentialForExactOrigin("https://portal.example.com"))
        assertNull(vault.getCredentialForExactOrigin("https://portal.example.com"))
    }
}
