package com.jarvis.assistant.handover

import com.jarvis.assistant.automation.DomInspectionSnapshot
import com.jarvis.assistant.security.DomainValidator

enum class CaptchaKind {
    NONE,
    RECAPTCHA,
    HCAPTCHA,
    CLOUDFLARE_TURNSTILE,
    GOOGLE_OAUTH,
    GENERIC_CHALLENGE,
    TWO_FACTOR_OR_OTP
}

data class CaptchaDetectionResult(
    val detected: Boolean,
    val kind: CaptchaKind = CaptchaKind.NONE,
    val reason: String = "",
    val selectorHint: String? = null
)

/**
 * Inspects current URL and DOM inspection metadata to detect human-verification challenges,
 * Cloudflare Turnstile, reCAPTCHA, hCaptcha, OTP gates, or Google OAuth screens so automation
 * cleanly pauses and hands control to the user.
 */
object CaptchaDetector {

    fun detect(currentUrl: String?, dom: DomInspectionSnapshot): CaptchaDetectionResult {
        val urlLower = currentUrl?.lowercase().orEmpty()

        if (DomainValidator.isGoogleOAuthUrl(currentUrl) || dom.hasGoogleOAuthOption) {
            return CaptchaDetectionResult(
                detected = true,
                kind = CaptchaKind.GOOGLE_OAUTH,
                reason = "Google Sign-In detected — complete verification manually",
                selectorHint = dom.googleOAuthSelector
            )
        }

        if (dom.hasRecaptcha ||
            urlLower.contains("google.com/recaptcha") ||
            urlLower.contains("recaptcha.net")
        ) {
            return CaptchaDetectionResult(
                detected = true,
                kind = CaptchaKind.RECAPTCHA,
                reason = "Paused for reCAPTCHA verification",
                selectorHint = dom.captchaSelector
            )
        }

        if (dom.hasHcaptcha || urlLower.contains("hcaptcha.com")) {
            return CaptchaDetectionResult(
                detected = true,
                kind = CaptchaKind.HCAPTCHA,
                reason = "Paused for hCaptcha verification",
                selectorHint = dom.captchaSelector
            )
        }

        if (dom.hasCloudflareTurnstile ||
            urlLower.contains("challenges.cloudflare.com") ||
            urlLower.contains("__cf_chl")
        ) {
            return CaptchaDetectionResult(
                detected = true,
                kind = CaptchaKind.CLOUDFLARE_TURNSTILE,
                reason = "Paused for Cloudflare security check",
                selectorHint = dom.captchaSelector
            )
        }

        if (dom.hasOtpChallenge) {
            return CaptchaDetectionResult(
                detected = true,
                kind = CaptchaKind.TWO_FACTOR_OR_OTP,
                reason = "Paused for 2FA / OTP verification",
                selectorHint = dom.captchaSelector
            )
        }

        if (dom.hasGenericCaptcha) {
            return CaptchaDetectionResult(
                detected = true,
                kind = CaptchaKind.GENERIC_CHALLENGE,
                reason = "Paused for human verification",
                selectorHint = dom.captchaSelector
            )
        }

        return CaptchaDetectionResult(detected = false)
    }
}
