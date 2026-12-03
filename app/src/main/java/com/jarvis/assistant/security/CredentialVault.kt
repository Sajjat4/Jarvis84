package com.jarvis.assistant.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject

data class SavedOriginCredential(
    val origin: String,
    val email: String,
    val password: String,
    val updatedAtMs: Long
) {
    override fun toString(): String =
        "SavedOriginCredential(origin=$origin, email=${email.take(3)}***, updatedAtMs=$updatedAtMs)"
}

/**
 * Hardware-backed Android Keystore + EncryptedSharedPreferences credential vault.
 * Strictly domain/origin-scoped. Never logs or exposes plaintext secrets.
 */
class CredentialVault(
    private val store: KeyValueSecretStore
) {
    constructor(context: Context) : this(EncryptedPrefsSecretStore(context.applicationContext))

    fun hasCredentialForExactOrigin(urlOrOrigin: String?): Boolean {
        val origin = DomainValidator.extractOrigin(urlOrOrigin) ?: return false
        return !store.getString(keyForOrigin(origin)).isNullOrBlank()
    }

    fun getCredentialForExactOrigin(urlOrOrigin: String?): SavedOriginCredential? {
        val origin = DomainValidator.extractOrigin(urlOrOrigin) ?: return null
        val raw = store.getString(keyForOrigin(origin)) ?: return null
        return runCatching {
            val json = JSONObject(raw)
            val storedOrigin = json.optString("origin", "")
            if (!DomainValidator.isExactOriginMatch(storedOrigin, origin)) {
                return null
            }
            val email = json.optString("email", "")
            val password = json.optString("password", "")
            val updatedAt = json.optLong("updated_at_ms", 0L)
            if (email.isBlank() || password.isBlank()) null
            else SavedOriginCredential(
                origin = storedOrigin,
                email = email,
                password = password,
                updatedAtMs = updatedAt
            )
        }.getOrNull()
    }

    fun saveCredentialForExactOrigin(
        urlOrOrigin: String?,
        email: String,
        password: String
    ): Boolean {
        val origin = DomainValidator.extractOrigin(urlOrOrigin) ?: return false
        val cleanEmail = email.trim()
        if (cleanEmail.isBlank() || password.isBlank()) return false

        val payload = JSONObject().apply {
            put("origin", origin)
            put("email", cleanEmail)
            put("password", password)
            put("updated_at_ms", System.currentTimeMillis())
        }.toString()

        store.putString(keyForOrigin(origin), payload)
        return true
    }

    fun deleteCredentialForExactOrigin(urlOrOrigin: String?): Boolean {
        val origin = DomainValidator.extractOrigin(urlOrOrigin) ?: return false
        store.remove(keyForOrigin(origin))
        return true
    }

    fun listSavedOrigins(): List<String> =
        store.allKeys()
            .filter { it.startsWith(ORIGIN_PREFIX) }
            .map { it.removePrefix(ORIGIN_PREFIX) }
            .sorted()

    private fun keyForOrigin(origin: String): String = "$ORIGIN_PREFIX$origin"

    interface KeyValueSecretStore {
        fun getString(key: String): String?
        fun putString(key: String, value: String)
        fun remove(key: String)
        fun allKeys(): Set<String>
    }

    private class EncryptedPrefsSecretStore(
        private val appContext: Context
    ) : KeyValueSecretStore {

        private val prefsLock = Any()

        @Volatile
        private var encryptedPrefs: SharedPreferences? = null

        private fun getPrefs(): SharedPreferences? {
            encryptedPrefs?.let { return it }
            synchronized(prefsLock) {
                encryptedPrefs?.let { return it }
                return runCatching {
                    val masterKey = MasterKey.Builder(appContext)
                        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                        .build()
                    EncryptedSharedPreferences.create(
                        appContext,
                        PREF_FILE_NAME,
                        masterKey,
                        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                    ).also { encryptedPrefs = it }
                }.onFailure { err ->
                    Log.e(TAG, "Encrypted credential vault unavailable: ${err.javaClass.simpleName}")
                }.getOrNull()
            }
        }

        override fun getString(key: String): String? = getPrefs()?.getString(key, null)

        override fun putString(key: String, value: String) {
            getPrefs()?.edit()?.putString(key, value)?.apply()
        }

        override fun remove(key: String) {
            getPrefs()?.edit()?.remove(key)?.apply()
        }

        override fun allKeys(): Set<String> = getPrefs()?.all?.keys ?: emptySet()
    }

    companion object {
        private const val TAG = "CredentialVault"
        private const val PREF_FILE_NAME = "jarvis_browser_credential_vault"
        private const val ORIGIN_PREFIX = "cred_origin::"
    }
}
