package com.soheil.ember.data

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** What FxA needs to turn the browser's answer into tokens. */
class BrowserAuthorization(val code: String, val verifier: String, val redirectUri: String)

/** A short-lived PKCE request; the verifier stays in Ember and is never sent to the sign-in page. */
data class BrowserSignInRequest(
    val authorizationUrl: String,
    val redirectUri: String,
    val state: String,
    val verifier: String,
)

/** Builds and validates the Firefox Accounts OAuth flow used by Ember's in-app sign-in page. */
object BrowserSignIn {
    fun createAuthorizationRequest(redirectUri: String): BrowserSignInRequest {
        val redirect = URI(redirectUri)
        require(
            redirect.scheme == "http" && redirect.host == "127.0.0.1" &&
                redirect.port in 1..65535 && redirect.path == "/callback" &&
                redirect.rawQuery == null && redirect.rawFragment == null,
        ) { "Firefox sign-in needs a loopback callback." }

        val random = SecureRandom()
        val verifier = ByteArray(48).also(random::nextBytes)
            .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        val challenge = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val state = ByteArray(16).also(random::nextBytes)
            .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        return BrowserSignInRequest(
            authorizationUrl = authorizationUrl(redirectUri, state, challenge),
            redirectUri = redirectUri,
            state = state,
            verifier = verifier,
        )
    }

    fun parseAuthorizationCallback(
        callbackUrl: String,
        request: BrowserSignInRequest,
    ): BrowserAuthorization {
        val callback = URI(callbackUrl)
        val expected = URI(request.redirectUri)
        require(
            callback.scheme == expected.scheme && callback.host == expected.host &&
                callback.port == expected.port && callback.path == expected.path &&
                callback.userInfo == null && callback.rawFragment == null,
        ) { "Firefox returned an unexpected sign-in address." }

        val params = mutableMapOf<String, String>()
        for (part in callback.rawQuery.orEmpty().split('&').filter(String::isNotEmpty)) {
            val pair = part.split('=', limit = 2)
            val key = URLDecoder.decode(pair[0], "UTF-8")
            val value = URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
            require(!params.containsKey(key)) { "Firefox returned an invalid sign-in response." }
            params[key] = value
        }
        require(params["state"] == request.state) { "Firefox sign-in could not be verified. Try again." }
        val error = params["error_description"] ?: params["error"]
        if (!error.isNullOrBlank()) throw IllegalStateException("Mozilla refused the sign-in: $error")
        val code = params["code"]?.takeIf(String::isNotBlank)
            ?: throw IllegalStateException("Firefox did not complete sign-in. Try again.")
        return BrowserAuthorization(code, request.verifier, request.redirectUri)
    }

    private fun authorizationUrl(redirect: String, state: String, challenge: String): String {
        fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
        return "https://accounts.firefox.com/authorization?client_id=${enc(FIREFOX_CLIENT_ID)}&scope=${enc(OAUTH_SCOPE)}" +
            "&state=${enc(state)}&response_type=code&access_type=offline&code_challenge=${enc(challenge)}" +
            "&code_challenge_method=S256&redirect_uri=${enc(redirect)}"
    }
}
