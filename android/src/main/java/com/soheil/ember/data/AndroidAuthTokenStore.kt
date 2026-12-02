package com.soheil.ember.data

import android.content.Context
import android.util.Base64
import com.soheil.ember.data.model.RuntimeAuth
import org.json.JSONObject

/** Firefox account tokens and pending confirmation state never leave app-private encrypted storage. */
class AndroidAuthTokenStore(context: Context) : AuthTokenStore {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val cipher = AndroidSecretCipher(KEY_ALIAS, "ember-firefox-account-v1")

    override var pendingSessionToken: String?
        get() = readSecret(KEY_PENDING_SESSION)
        set(value) {
            if (value.isNullOrBlank()) {
                check(preferences.edit().remove(KEY_PENDING_SESSION).commit()) {
                    "The pending Firefox sign-in could not be cleared."
                }
            } else {
                writeSecret(KEY_PENDING_SESSION, value)
            }
        }

    override fun saveAuth(auth: RuntimeAuth) {
        require(auth.accessToken.isNotBlank()) { "Mozilla returned an empty access token." }
        val payload = JSONObject()
            .put("accessToken", auth.accessToken)
            .put("refreshToken", auth.refreshToken)
            .put("expiresAt", auth.expiresAtEpochSeconds)
            .toString()
        writeSecret(KEY_AUTH, payload)
    }

    override fun loadAuth(): RuntimeAuth? {
        val raw = readSecret(KEY_AUTH) ?: return null
        return runCatching {
            val payload = JSONObject(raw)
            RuntimeAuth(
                accessToken = payload.optString("accessToken"),
                refreshToken = payload.optString("refreshToken").takeIf(String::isNotBlank),
                expiresAtEpochSeconds = payload.optLong("expiresAt", 0L),
            ).takeIf { it.accessToken.isNotBlank() }
        }.getOrNull()
    }

    override fun hasValidAccessToken(): Boolean = loadAuth()?.let {
        it.expiresAtEpochSeconds > System.currentTimeMillis() / 1000 + TOKEN_EXPIRY_SKEW_SECONDS
    } == true

    override fun clear() {
        check(preferences.edit().clear().commit()) { "The Firefox account could not be removed." }
    }

    private fun writeSecret(name: String, value: String) {
        val plain = value.toByteArray(Charsets.UTF_8)
        val encrypted = try {
            cipher.encrypt(plain)
        } finally {
            plain.fill(0)
        }
        try {
            val encoded = Base64.encodeToString(encrypted, Base64.NO_WRAP)
            check(preferences.edit().putString(name, encoded).commit()) {
                "Firefox account data could not be saved."
            }
        } finally {
            encrypted.fill(0)
        }
    }

    private fun readSecret(name: String): String? {
        val encoded = preferences.getString(name, null) ?: return null
        return runCatching {
            val encrypted = Base64.decode(encoded, Base64.NO_WRAP)
            val plain = cipher.decrypt(encrypted)
            try {
                String(plain, Charsets.UTF_8)
            } finally {
                plain.fill(0)
            }
        }.getOrNull()
    }

    private companion object {
        const val PREFERENCES = "firefox_account"
        const val KEY_AUTH = "encrypted_auth"
        const val KEY_PENDING_SESSION = "encrypted_pending_session"
        const val KEY_ALIAS = "ember.firefox-account.v1"
        const val TOKEN_EXPIRY_SKEW_SECONDS = 60
    }
}
