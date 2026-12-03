package com.jarvis.assistant.automation.intelligence

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.jarvis.assistant.util.ActivityLauncherHelper
import java.net.URLEncoder

data class DeepLinkSpec(
    val uriString: String,
    val targetPackage: String? = null,
    val action: String = Intent.ACTION_VIEW,
    val requireNonBrowser: Boolean = true,
    val description: String = ""
)

/**
 * Resolves and executes direct Android App Links, URI schemes, and task deep links
 * so JARVIS can jump straight into target screens (YouTube search, Maps navigation,
 * WhatsApp chat, dialer, email, Play Store) instead of slow multi-step UI navigation.
 */
object DeepLinkResolver {

    fun buildYouTubeSearchLink(query: String): DeepLinkSpec {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        return DeepLinkSpec(
            uriString = "https://www.youtube.com/results?search_query=$q",
            targetPackage = "com.google.android.youtube",
            description = "YouTube search for '$query'"
        )
    }

    fun buildMapsNavigationLink(destination: String): DeepLinkSpec {
        val q = URLEncoder.encode(destination.trim(), "UTF-8")
        return DeepLinkSpec(
            uriString = "geo:0,0?q=$q",
            targetPackage = "com.google.android.apps.maps",
            description = "Maps directions to '$destination'"
        )
    }

    fun buildWhatsAppChatLink(phoneDigits: String, message: String? = null): DeepLinkSpec {
        val cleanPhone = phoneDigits.filter { it.isDigit() || it == '+' }
        val encodedMsg = if (!message.isNullOrBlank()) "?text=${URLEncoder.encode(message, "UTF-8")}" else ""
        return DeepLinkSpec(
            uriString = "https://wa.me/${cleanPhone.trimStart('+')}$encodedMsg",
            targetPackage = "com.whatsapp",
            description = "WhatsApp chat link"
        )
    }

    fun buildEmailComposeLink(email: String, subject: String? = null, body: String? = null): DeepLinkSpec {
        val sb = StringBuilder("mailto:${email.trim()}")
        val params = mutableListOf<String>()
        if (!subject.isNullOrBlank()) params.add("subject=${URLEncoder.encode(subject, "UTF-8")}")
        if (!body.isNullOrBlank()) params.add("body=${URLEncoder.encode(body, "UTF-8")}")
        if (params.isNotEmpty()) sb.append("?").append(params.joinToString("&"))
        return DeepLinkSpec(
            uriString = sb.toString(),
            targetPackage = "com.google.android.gm",
            description = "Email composer"
        )
    }

    fun buildDialerLink(phoneNumber: String): DeepLinkSpec {
        val clean = phoneNumber.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
        return DeepLinkSpec(
            uriString = "tel:$clean",
            action = Intent.ACTION_DIAL,
            requireNonBrowser = false,
            description = "Phone dialer"
        )
    }

    fun buildPlayStoreAppLink(packageName: String): DeepLinkSpec {
        return DeepLinkSpec(
            uriString = WebsiteResolver.buildPlayStoreMarketUri(packageName, null),
            targetPackage = "com.android.vending",
            description = "Play Store page for $packageName"
        )
    }

    /**
     * Ordered direct deep links for Facebook / Meta Accounts Center Download Your Information.
     * Prefer native Facebook modal/settings URIs first before falling back to HTTPS Accounts Center.
     */
    fun buildFacebookDataDownloadLinks(): List<DeepLinkSpec> = listOf(
        DeepLinkSpec(
            uriString = "fb://facewebmodal/f?href=https%3A%2F%2Faccountscenter.facebook.com%2Finfo_and_permissions%2Fdyi",
            targetPackage = "com.facebook.katana",
            requireNonBrowser = false,
            description = "Facebook native Accounts Center DYI modal"
        ),
        DeepLinkSpec(
            uriString = "https://accountscenter.facebook.com/info_and_permissions/dyi",
            targetPackage = "com.facebook.katana",
            requireNonBrowser = false,
            description = "Accounts Center Download Your Information (Facebook App Link)"
        ),
        DeepLinkSpec(
            uriString = "fb://settings",
            targetPackage = "com.facebook.katana",
            requireNonBrowser = false,
            description = "Facebook Settings deep link"
        ),
        DeepLinkSpec(
            uriString = "https://accountscenter.facebook.com/info_and_permissions/dyi",
            targetPackage = null,
            requireNonBrowser = false,
            description = "Accounts Center Download Your Information (Web fallback)"
        )
    )

    fun launchDeepLink(context: Context, spec: DeepLinkSpec): Boolean {
        val uri = Uri.parse(spec.uriString)
        val targetedIntent = Intent(spec.action, uri).apply {
            if (!spec.targetPackage.isNullOrBlank()) {
                setPackage(spec.targetPackage)
            }
            if (spec.requireNonBrowser && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (ActivityLauncherHelper.startActivitySafely(context, targetedIntent)) {
            return true
        }
        if (!spec.targetPackage.isNullOrBlank()) {
            val genericAppLink = Intent(spec.action, uri).apply {
                if (spec.requireNonBrowser && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return ActivityLauncherHelper.startActivitySafely(context, genericAppLink)
        }
        return false
    }

    fun launchFirstMatchingDeepLink(context: Context, specs: List<DeepLinkSpec>): DeepLinkSpec? {
        for (spec in specs) {
            if (launchDeepLink(context, spec)) {
                return spec
            }
        }
        return null
    }
}
