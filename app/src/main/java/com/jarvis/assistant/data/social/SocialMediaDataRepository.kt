package com.jarvis.assistant.data.social

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Thread-safe persistent repository for the user's Social Media & Facebook Vault.
 * Stored locally on-device so JARVIS instantly understands authentic friends, account identity,
 * and saved Facebook info without hallucinating unverified contacts.
 */
object SocialMediaDataRepository {

    private const val PREF_NAME = "jarvis_social_media_vault"
    private const val KEY_VAULT_JSON = "facebook_vault_json_v1"

    private val gson get() = com.jarvis.assistant.util.GsonProvider.shared
    private val lock = Any()

    @Volatile
    private var prefs: SharedPreferences? = null

    private val _vaultFlow = MutableStateFlow(FacebookVaultData())
    val vaultFlow: StateFlow<FacebookVaultData> = _vaultFlow.asStateFlow()

    fun initialize(context: Context) {
        if (prefs != null) return
        synchronized(lock) {
            if (prefs != null) return
            val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            prefs = sp
            val json = sp.getString(KEY_VAULT_JSON, null)
            if (!json.isNullOrBlank()) {
                val parsed = runCatching { gson.fromJson(json, FacebookVaultData::class.java) }.getOrNull()
                if (parsed != null) {
                    _vaultFlow.value = parsed
                }
            }
        }
    }

    fun getCurrent(context: Context? = null): FacebookVaultData {
        if (prefs == null && context != null) {
            initialize(context)
        }
        return _vaultFlow.value
    }

    fun save(context: Context, data: FacebookVaultData) {
        initialize(context)
        val clean = data.copy(
            accountOwnerName = data.accountOwnerName.trim(),
            accountEmailOrPhone = data.accountEmailOrPhone.trim(),
            profileUrl = data.profileUrl.trim(),
            friends = data.friends
                .map {
                    it.copy(
                        name = it.name.trim(),
                        profileUrl = it.profileUrl.trim(),
                        messengerHandle = it.messengerHandle.trim(),
                        notes = it.notes.trim()
                    )
                }
                .filter { it.name.isNotBlank() }
                .distinctBy { it.name.lowercase() },
            pagesOrGroups = data.pagesOrGroups.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
            customNotes = data.customNotes.trim(),
            lastUpdatedMs = System.currentTimeMillis()
        )
        synchronized(lock) {
            _vaultFlow.value = clean
            prefs?.edit()?.putString(KEY_VAULT_JSON, gson.toJson(clean))?.apply()
        }
    }

    fun mergeImported(context: Context, imported: ParsedFacebookImport): FacebookVaultData {
        val current = getCurrent(context)
        val mergedFriends = LinkedHashMap<String, FacebookFriendEntry>()
        current.friends.forEach { mergedFriends[it.name.lowercase()] = it }
        imported.friends.forEach { incoming ->
            val key = incoming.name.lowercase()
            val prev = mergedFriends[key]
            mergedFriends[key] = if (prev == null) incoming else prev.copy(
                profileUrl = prev.profileUrl.ifBlank { incoming.profileUrl },
                messengerHandle = prev.messengerHandle.ifBlank { incoming.messengerHandle },
                notes = prev.notes.ifBlank { incoming.notes }
            )
        }
        val mergedPages = (current.pagesOrGroups + imported.pagesOrGroups).distinct()
        val updated = current.copy(
            accountOwnerName = current.accountOwnerName.ifBlank { imported.detectedOwnerName },
            accountEmailOrPhone = current.accountEmailOrPhone.ifBlank { imported.detectedOwnerIdentifier },
            profileUrl = current.profileUrl.ifBlank { imported.detectedProfileUrl },
            friends = mergedFriends.values.toList(),
            pagesOrGroups = mergedPages,
            rawImportedSummary = imported.summaryNote.ifBlank { current.rawImportedSummary }
        )
        save(context, updated)
        return updated
    }

    fun updateAutoDownloadStatus(context: Context, status: String) {
        val current = getCurrent(context)
        save(context, current.copy(lastAutoDownloadStatus = status.trim()))
    }

    fun clearAll(context: Context) {
        initialize(context)
        val empty = FacebookVaultData()
        synchronized(lock) {
            _vaultFlow.value = empty
            prefs?.edit()?.remove(KEY_VAULT_JSON)?.apply()
        }
    }

    fun buildPromptSummary(context: Context? = null): String {
        val current = getCurrent(context)
        return SocialMediaDataParser.buildPromptContextSummary(current)
    }
}
