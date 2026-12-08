package com.soheil.ember.data

import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

class FastlyChallengeError(message: String) : Exception(message)

private const val SOLVE_TIMEOUT_SECONDS = 60L
private const val SOLVE_DEADLINE_MILLIS = 90_000L
private const val MAX_POST_BACK_ROUNDS = 8
private const val MAX_CHALLENGE_PAGE_CHARS = 2_000_000
private const val POW_ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
private const val HTML_ACCEPT =
    "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"

private val challengeSolverMutex = Mutex()
private val challengePrefixRegex = Regex("/_fs-ch-[A-Za-z0-9]+")
private val initCallRegex = Regex("\\binit\\s*\\(\\s*\\[")
private val trustedChallengeHosts = setOf(
    "accounts.firefox.com",
    "api.accounts.firefox.com",
    "oauth.accounts.firefox.com",
    "vpn.mozilla.org",
)
private val cookieTargetHosts = setOf(
    "accounts.firefox.com",
    "api.accounts.firefox.com",
    "oauth.accounts.firefox.com",
    "vpn.mozilla.org",
)

class FastlyChallengeSolver(
    private val cookieJar: SimpleCookieJar,
    private val captchaPrompt: ((String) -> String)? = null,
) {
    suspend fun solveAndInstall(
        challengeUrl: String? = null,
        challengeBody: String? = null,
    ) = withTimeout(SOLVE_DEADLINE_MILLIS) {
        challengeSolverMutex.withLock {
            withContext(Dispatchers.IO) {
                val challengedUrl = challengeUrl?.toHttpUrlOrNull()
                if (
                    challengeUrl != null &&
                    (challengedUrl == null ||
                        challengedUrl.scheme != "https" ||
                        challengedUrl.port != 443 ||
                        challengedUrl.host !in trustedChallengeHosts)
                ) {
                    throw FastlyChallengeError("Untrusted Mozilla challenge origin.")
                }

                val bases = buildList {
                    challengedUrl?.let { add("https://" + it.host) }
                    add("https://api.accounts.firefox.com")
                    add("https://oauth.accounts.firefox.com")
                    add("https://accounts.firefox.com")
                    add("https://vpn.mozilla.org")
                }.distinct()
                val userAgents = listOf(
                    currentFirefoxBrowserUserAgent(),
                    currentMozillaVpnUserAgent(),
                ).distinct()
                var lastError: FastlyChallengeError? = null

                for (base in bases) {
                    for (userAgent in userAgents) {
                        try {
                            if (solveOnHost(base, challengeUrl, challengeBody, userAgent)) {
                                return@withContext
                            }
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (failure: FastlyChallengeError) {
                            lastError = failure
                        } catch (failure: Exception) {
                            lastError = FastlyChallengeError(
                                "Could not check the Mozilla challenge: " +
                                    (failure.message ?: failure.javaClass.simpleName),
                            )
                        }
                    }
                }
                throw lastError ?: FastlyChallengeError(
                    "Mozilla returned HTTP 406, but no Fastly challenge page was available.",
                )
            }
        }
    }

    private fun baseOrigin(prefixUrl: String): String {
        val index = prefixUrl.indexOf("/_fs-ch-")
        return if (index > 0) prefixUrl.substring(0, index) else prefixUrl
    }

    private fun isChallengePage(text: String): Boolean =
        text.length in 1..MAX_CHALLENGE_PAGE_CHARS &&
            challengePrefixRegex.containsMatchIn(text) &&
            (text.contains("Client Challenge", ignoreCase = true) ||
                text.contains("script.js") ||
                text.contains("fst-post-back"))

    private fun solvePow(base: String, targetHex: String): String? {
        val target = try {
            targetHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        } catch (_: Exception) {
            return null
        }
        if (target.size != 32) return null

        val digest = MessageDigest.getInstance("SHA-256")
        for (first in POW_ALPHABET) {
            for (second in POW_ALPHABET) {
                val suffix = "$first$second"
                if (digest.digest((base + suffix).toByteArray(Charsets.UTF_8)).contentEquals(target)) {
                    return suffix
                }
            }
        }
        return null
    }

    private fun fetchText(
        client: OkHttpClient,
        url: String,
        userAgent: String,
        accept: String = HTML_ACCEPT,
        allowChallenge: Boolean = false,
    ): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept-Encoding", "identity")
            .header("Accept", accept)
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (body.length > MAX_CHALLENGE_PAGE_CHARS) {
                throw FastlyChallengeError("Mozilla returned an oversized challenge response.")
            }
            if (!response.isSuccessful && !(allowChallenge && isChallengePage(body))) {
                throw FastlyChallengeError("Mozilla challenge page returned HTTP " + response.code)
            }
            return body
        }
    }

    private fun parseChallengeInit(script: String, expectedPrefix: String): Pair<JSONArray, String> {
        val matches = initCallRegex.findAll(script).toList().asReversed()
        for (match in matches) {
            val tokener = JSONTokener(script.substring(match.range.last))
            val challenges = runCatching { tokener.nextValue() as? JSONArray }.getOrNull()
                ?: continue
            if (challenges.length() == 0 || challenges.length() > 16 || tokener.nextClean() != ',') {
                continue
            }
            val token = runCatching { tokener.nextValue() as? String }.getOrNull()
                ?.takeIf(String::isNotBlank) ?: continue
            val delimiter = tokener.nextClean()
            if (delimiter == ',') {
                val scriptPrefix = runCatching { tokener.nextValue() as? String }.getOrNull()
                val closing = tokener.nextClean()
                if (scriptPrefix != expectedPrefix || closing !in setOf(')', ',')) continue
            } else if (delimiter != ')') {
                continue
            }
            val valid = (0 until challenges.length()).all { index ->
                challenges.optJSONObject(index)?.optString("ty").orEmpty().isNotBlank()
            }
            if (valid) return challenges to token
        }
        throw FastlyChallengeError("Could not read the Fastly challenge instructions.")
    }

    private fun fetchPat(
        client: OkHttpClient,
        prefixUrl: String,
        token: String,
        userAgent: String,
    ): String {
        val patUrl = prefixUrl + "/pat?token=" + URLEncoder.encode(token, "UTF-8")
        val request = Request.Builder()
            .url(patUrl)
            .header("Accept", "text/plain")
            .header("Content-Type", "application/json")
            .header("User-Agent", userAgent)
            .header("Accept-Encoding", "identity")
            .header("Origin", baseOrigin(prefixUrl))
            .post(ByteArray(0).toRequestBody(null))
            .build()
        client.newCall(request).execute().use { response ->
            if (response.code == 400 || response.code == 401) return ""
            if (!response.isSuccessful) {
                throw FastlyChallengeError("Fastly PAT request returned HTTP " + response.code)
            }
            val payload = try {
                JSONObject(response.body?.string().orEmpty())
            } catch (_: Exception) {
                throw FastlyChallengeError("Could not read the Fastly PAT response.")
            }
            return payload.optString("auth").takeIf(String::isNotEmpty)
                ?: throw FastlyChallengeError("Fastly returned an empty PAT.")
        }
    }

    private fun clientMetricsAnswer(): JSONObject = JSONObject().apply {
        put("ty", "clientmetrics")
        put("webdriver", false)
        put(
            "bot_detection_result",
            JSONObject().apply {
                put("bot_detected", false)
                put("bot_kind", JSONObject.NULL)
            },
        )
        put(
            "browser_metrics",
            JSONObject().apply {
                put("client_data", "{}")
                put("error_trace", JSONObject.NULL)
            },
        )
        put("detector_results", JSONObject())
        put("v", 2)
    }

    private fun answerChallenge(
        client: OkHttpClient,
        prefixUrl: String,
        token: String,
        challenge: JSONObject,
        userAgent: String,
    ): JSONObject {
        val data = challenge.optJSONObject("data") ?: JSONObject()
        return when (val type = challenge.optString("ty")) {
            "pow" -> {
                val base = data.optString("base", "")
                val answer = solvePow(base, data.optString("hash", ""))
                    ?: throw FastlyChallengeError("No proof-of-work solution was found.")
                JSONObject().apply {
                    put("ty", "pow")
                    put("base", base)
                    put("answer", answer)
                    put("hmac", data.optString("hmac", ""))
                    put("expires", data.optString("expires", ""))
                }
            }
            "pat" -> JSONObject().apply {
                put("ty", "pat")
                put("auth", fetchPat(client, prefixUrl, token, userAgent))
            }
            "clientmetrics" -> clientMetricsAnswer()
            "captcha" -> {
                val image = data.optString("image_b64", "")
                    .takeIf { it.startsWith("data:image/") && it.contains(',') }
                    ?: throw FastlyChallengeError("Mozilla returned an invalid image CAPTCHA.")
                val answer = captchaPrompt?.invoke(image)?.trim()
                    ?: throw FastlyChallengeError("Mozilla requires an image CAPTCHA.")
                if (answer.isBlank() || answer.length > 64) {
                    throw FastlyChallengeError("Enter a CAPTCHA answer between 1 and 64 characters.")
                }
                JSONObject().apply {
                    put("ty", "captcha")
                    put("answer", answer)
                }
            }
            else -> throw FastlyChallengeError("Unsupported Fastly challenge type '" + type + "'.")
        }
    }

    private fun installChallengeCookies(solverJar: SimpleCookieJar) {
        val now = System.currentTimeMillis()
        val cookies = solverJar.snapshotAll().filter { it.expiresAt > now }
        if (cookies.isEmpty()) {
            throw FastlyChallengeError("Fastly completed the check but issued no usable cookies.")
        }

        fun copyForDomain(cookie: Cookie, domain: String): Cookie? = runCatching {
            Cookie.Builder()
                .name(cookie.name)
                .value(cookie.value)
                .domain(domain)
                .path("/")
                .apply { if (cookie.secure) secure() }
                .apply { if (cookie.httpOnly) httpOnly() }
                .expiresAt(cookie.expiresAt)
                .build()
        }.getOrNull()

        for (cookie in cookies) {
            val originHost = cookie.domain.removePrefix(".")
            val originalOrigin = runCatching {
                HttpUrl.Builder().scheme("https").host(originHost).build()
            }.getOrNull()
            if (originalOrigin != null) {
                cookieJar.saveFromResponse(originalOrigin, listOf(cookie))
            }

            val firefoxDomainCookie = copyForDomain(cookie, "firefox.com")
            if (firefoxDomainCookie != null) {
                cookieJar.saveFromResponse("https://firefox.com/".toHttpUrl(), listOf(firefoxDomainCookie))
            }

            for (host in cookieTargetHosts) {
                val target = "https://$host/".toHttpUrl()
                val hostCookie = copyForDomain(cookie, host) ?: continue
                cookieJar.saveFromResponse(target, listOf(hostCookie))
            }
        }
    }

    private fun newSolverClient(solverJar: SimpleCookieJar): OkHttpClient =
        ControlPlaneHttp.client.newBuilder()
            .cookieJar(solverJar)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(SOLVE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(SOLVE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()

    private fun solveOnHost(
        base: String,
        challengeUrl: String?,
        challengeBody: String?,
        userAgent: String,
    ): Boolean {
        val solverJar = SimpleCookieJar()
        val solver = newSolverClient(solverJar)
        val pageUrl = "$base/"
        val originalHost = challengeUrl?.toHttpUrlOrNull()?.host
        val originalChallenge = challengeBody
            ?.takeIf { originalHost == base.toHttpUrl().host && isChallengePage(it) }
        val page = originalChallenge
            ?: fetchText(solver, pageUrl, userAgent, allowChallenge = true)
        if (!isChallengePage(page)) return false

        val prefix = challengePrefixRegex.find(page)?.value
            ?: throw FastlyChallengeError("Fastly challenge assets were missing.")
        val prefixUrl = base + prefix
        val script = fetchText(
            solver,
            "$prefixUrl/script.js?reload=true",
            userAgent,
            allowChallenge = true,
        )
        var (challenges, token) = parseChallengeInit(script, prefix)

        repeat(MAX_POST_BACK_ROUNDS) {
            val answers = JSONArray()
            for (index in 0 until challenges.length()) {
                answers.put(
                    answerChallenge(
                        solver,
                        prefixUrl,
                        token,
                        challenges.getJSONObject(index),
                        userAgent,
                    ),
                )
            }
            val postBody = JSONObject()
                .put("token", token)
                .put("data", answers)
                .toString()
                .toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("$prefixUrl/fst-post-back")
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("User-Agent", userAgent)
                .header("Accept-Encoding", "identity")
                .header("Origin", baseOrigin(prefixUrl))
                .post(postBody)
                .build()

            solver.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw FastlyChallengeError("Fastly challenge submission returned HTTP " + response.code)
                }
                val result = try {
                    JSONObject(response.body?.string().orEmpty())
                } catch (_: Exception) {
                    throw FastlyChallengeError("Fastly returned an unreadable challenge response.")
                }
                if (result.optString("status") == "success") {
                    val verification = fetchText(
                        solver,
                        pageUrl,
                        userAgent,
                        allowChallenge = true,
                    )
                    if (isChallengePage(verification)) {
                        throw FastlyChallengeError("Mozilla did not accept the challenge on this connection.")
                    }
                    installChallengeCookies(solverJar)
                    return true
                }
                val nextChallenges = result.optJSONArray("ch")
                val nextToken = result.optString("tok", "")
                if (nextChallenges == null || nextChallenges.length() == 0 || nextToken.isEmpty()) {
                    throw FastlyChallengeError("Fastly returned an incomplete challenge response.")
                }
                challenges = nextChallenges
                token = nextToken
            }
        }
        throw FastlyChallengeError("Fastly challenge did not complete after several steps.")
    }
}
