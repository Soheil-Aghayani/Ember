package com.soheil.ember.data

import android.content.Context
import android.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class FirefoxRelaySettings(
    val endpoint: String,
    val hasSecret: Boolean,
    val sharedEnabled: Boolean,
)

/** Keeps the user-provided relay key encrypted with an Android Keystore AES key. */
class FirefoxRelayStore(context: Context) {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val cipher = AndroidSecretCipher(KEY_ALIAS, "ember-firefox-relay-v1")

    fun settings(): FirefoxRelaySettings = FirefoxRelaySettings(
        endpoint = preferences.getString(KEY_ENDPOINT, "").orEmpty(),
        hasSecret = preferences.getString(KEY_ENCRYPTED_SECRET, null) != null,
        sharedEnabled = isSharedRelayEnabled(),
    )

    fun isSharedRelayEnabled(): Boolean = preferences.getBoolean(KEY_SHARED_ENABLED, false)

    fun setSharedRelayEnabled(enabled: Boolean) {
        check(preferences.edit().putBoolean(KEY_SHARED_ENABLED, enabled).commit()) {
            "Shared relay preference could not be saved."
        }
    }

    fun sharedRelayConfig(): ControlPlaneRelayConfig = ControlPlaneRelayConfig(
        endpoint = EMBER_SHARED_FIREFOX_RELAY_URL.toHttpUrlOrNull()
            ?: error("The built-in relay URL is invalid."),
        secret = "",
        shared = true,
    )

    fun activeConfigOrNull(): ControlPlaneRelayConfig? =
        configOrNull() ?: if (isSharedRelayEnabled()) sharedRelayConfig() else null

    fun configOrNull(): ControlPlaneRelayConfig? = runCatching {
        val endpoint = preferences.getString(KEY_ENDPOINT, "").orEmpty()
            .toHttpUrlOrNull() ?: return null
        val encryptedSecret = preferences.getString(KEY_ENCRYPTED_SECRET, null) ?: return null
        ControlPlaneRelayConfig(endpoint, decrypt(encryptedSecret))
    }.getOrNull()

    fun configFor(endpointText: String, secretText: String): ControlPlaneRelayConfig {
        val endpoint = endpointText.trim().toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Enter a valid HTTPS relay URL.")
        val secret = secretText.takeIf(String::isNotBlank)
            ?: configOrNull()?.takeIf { it.endpoint == endpoint }?.secret
            ?: throw IllegalArgumentException("Enter the relay key, or save this relay first.")
        return ControlPlaneRelayConfig(endpoint, secret)
    }

    fun save(endpointText: String, secretText: String) {
        val config = configFor(endpointText, secretText)
        val editor = preferences.edit().putString(KEY_ENDPOINT, config.endpoint.toString())
        if (secretText.isNotBlank()) editor.putString(KEY_ENCRYPTED_SECRET, encrypt(config.secret))
        check(editor.commit()) { "Relay settings could not be saved." }
    }

    fun clear() {
        check(
            preferences.edit()
                .remove(KEY_ENDPOINT)
                .remove(KEY_ENCRYPTED_SECRET)
                .commit(),
        ) { "Relay settings could not be removed." }
    }

    private fun encrypt(secret: String): String {
        val plain = secret.toByteArray(Charsets.UTF_8)
        return try {
            val encrypted = cipher.encrypt(plain)
            try {
                Base64.encodeToString(encrypted, Base64.NO_WRAP)
            } finally {
                encrypted.fill(0)
            }
        } finally {
            plain.fill(0)
        }
    }

    private fun decrypt(encoded: String): String {
        val encrypted = Base64.decode(encoded, Base64.NO_WRAP)
        val plain = cipher.decrypt(encrypted)
        return try {
            String(plain, Charsets.UTF_8)
        } finally {
            plain.fill(0)
        }
    }

    private companion object {
        const val PREFERENCES = "firefox_relay"
        const val KEY_ENDPOINT = "endpoint"
        const val KEY_ENCRYPTED_SECRET = "secret_ciphertext"
        const val KEY_SHARED_ENABLED = "shared_enabled"
        const val KEY_ALIAS = "ember.firefox-relay.v1"
    }
}
