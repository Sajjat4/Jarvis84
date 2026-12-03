package com.jarvis.assistant.security

import android.content.Context
import android.os.Build
import android.view.autofill.AutofillManager
import android.webkit.WebView
import com.jarvis.assistant.automation.DomActionExecutor
import com.jarvis.assistant.automation.DomInspectionSnapshot

sealed class LoginHandlingDecision {
    data object NoLoginForm : LoginHandlingDecision()
    data class HandoverGoogleOAuth(val origin: String, val buttonLabel: String) : LoginHandlingDecision()
    data class ShowSmartPasswordCard(
        val origin: String,
        val displayDomain: String,
        val prefilledEmail: String,
        val hasSavedVaultEntry: Boolean
    ) : LoginHandlingDecision()
}

/**
 * Evaluates login pages with strict domain binding:
 * - If Google OAuth ("Continue with Google" / accounts.google.com) is present -> hands over cleanly, never shows Password Card.
 * - Otherwise pauses for user confirmation via SmartPasswordCard (with optional vault prefill hint, never auto-submitting).
 */
class CredentialAutofillManager(
    private val context: Context,
    private val vault: CredentialVault = CredentialVault(context.applicationContext)
) {

    fun evaluateLoginPage(
        currentUrl: String?,
        inspection: DomInspectionSnapshot
    ): LoginHandlingDecision {
        val origin = DomainValidator.extractOrigin(currentUrl) ?: return LoginHandlingDecision.NoLoginForm

        if (DomainValidator.isGoogleOAuthUrl(currentUrl) || inspection.hasGoogleOAuthOption) {
            return LoginHandlingDecision.HandoverGoogleOAuth(
                origin = origin,
                buttonLabel = inspection.googleOAuthLabel.ifBlank { "Continue with Google" }
            )
        }

        if (!inspection.hasPasswordForm) {
            return LoginHandlingDecision.NoLoginForm
        }

        val saved = vault.getCredentialForExactOrigin(origin)
        return LoginHandlingDecision.ShowSmartPasswordCard(
            origin = origin,
            displayDomain = DomainValidator.extractDisplayDomain(origin),
            prefilledEmail = saved?.email.orEmpty(),
            hasSavedVaultEntry = saved != null
        )
    }

    fun getSavedCredentialIfExactOrigin(url: String?): SavedOriginCredential? =
        vault.getCredentialForExactOrigin(url)

    fun requestSystemAutofill(webView: WebView) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val afm = context.getSystemService(AutofillManager::class.java)
            if (afm != null && afm.isEnabled) {
                afm.requestAutofill(webView)
            }
        }
    }

    fun notifyAutofillCommitted(webView: WebView) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val afm = context.getSystemService(AutofillManager::class.java)
            if (afm != null && afm.isEnabled) {
                afm.commit()
            }
        }
    }

    /**
     * Re-verifies exact origin immediately on main thread before saving & populating form.
     * Never logs passwords or stores them into window globals.
     */
    fun submitUserConfirmedCredentials(
        webView: WebView,
        expectedOrigin: String,
        email: String,
        password: String,
        saveToVault: Boolean,
        onComplete: (Boolean, String) -> Unit
    ) {
        val liveUrl = webView.url
        if (!DomainValidator.isExactOriginMatch(expectedOrigin, liveUrl)) {
            onComplete(false, "Domain changed before submission — blocked for security.")
            return
        }

        val trimmedEmail = email.trim()
        if (trimmedEmail.isBlank() || password.isBlank()) {
            onComplete(false, "Email and password are required.")
            return
        }

        if (saveToVault) {
            vault.saveCredentialForExactOrigin(expectedOrigin, trimmedEmail, password)
        }

        DomActionExecutor.submitCredentialsSecurely(
            webView = webView,
            email = trimmedEmail,
            password = password
        ) { filled ->
            if (filled) {
                notifyAutofillCommitted(webView)
                onComplete(true, "Credentials submitted cleanly.")
            } else {
                onComplete(false, "Could not locate active password field on page.")
            }
        }
    }
}
