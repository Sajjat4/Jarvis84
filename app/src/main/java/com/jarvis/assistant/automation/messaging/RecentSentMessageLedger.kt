package com.jarvis.assistant.automation.messaging

import java.util.Locale

data class RecentSentMessage(
    val platformPackage: String,
    val recipientName: String,
    val contactHandle: String? = null,
    val messageSnippet: String,
    val sentAtMs: Long = System.currentTimeMillis()
)

/**
 * Thread-safe 20-item ring buffer ledger tracking messages recently dispatched by JARVIS
 * across WhatsApp and Messenger so follow-up commands like "এটা আনসেন্ড করে দাও"
 * know the exact platform and chat to return to.
 */
object RecentSentMessageLedger {

    private const val MAX_ENTRIES = 20
    private val lock = Any()
    private val entries = ArrayDeque<RecentSentMessage>(MAX_ENTRIES)

    fun recordSent(
        platformPackage: String,
        recipientName: String,
        contactHandle: String? = null,
        messageSnippet: String,
        sentAtMs: Long = System.currentTimeMillis()
    ) {
        val pkg = normalizePlatform(platformPackage)
        val cleanRecipient = recipientName.trim()
        val cleanSnippet = messageSnippet.trim().take(180)
        if (pkg.isBlank() || (cleanRecipient.isBlank() && cleanSnippet.isBlank())) return

        val record = RecentSentMessage(
            platformPackage = pkg,
            recipientName = cleanRecipient,
            contactHandle = contactHandle?.trim()?.takeIf { it.isNotBlank() },
            messageSnippet = cleanSnippet,
            sentAtMs = sentAtMs
        )
        synchronized(lock) {
            entries.addLast(record)
            while (entries.size > MAX_ENTRIES) {
                entries.removeFirstOrNull()
            }
        }
    }

    fun getMostRecent(platformPackage: String? = null): RecentSentMessage? = synchronized(lock) {
        val filterPkg = platformPackage?.trim()?.takeIf { it.isNotBlank() }?.let(::normalizePlatform)
        if (filterPkg == null) {
            entries.lastOrNull()
        } else {
            entries.lastOrNull { it.platformPackage.equals(filterPkg, ignoreCase = true) }
        }
    }

    fun getRecentHistory(limit: Int = MAX_ENTRIES): List<RecentSentMessage> = synchronized(lock) {
        entries.takeLast(limit.coerceIn(1, MAX_ENTRIES)).asReversed()
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    private fun normalizePlatform(raw: String): String {
        val lower = raw.trim().lowercase(Locale.ROOT)
        return when {
            lower.contains("orca") || lower.contains("messenger") -> "com.facebook.orca"
            lower.contains("w4b") -> "com.whatsapp.w4b"
            lower.contains("whatsapp") -> "com.whatsapp"
            else -> lower
        }
    }
}
