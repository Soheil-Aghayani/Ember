package com.soheil.ember.engine

import android.content.Context
import com.soheil.ember.data.AndroidAuthTokenStore
import com.soheil.ember.data.BrowserSignIn
import com.soheil.ember.data.ControlPlaneHttp
import com.soheil.ember.data.FxaAuthRepository
import com.soheil.ember.data.FastlyChallengeSolver
import com.soheil.ember.data.GUARDIAN_ENDPOINT_DEFAULT
import com.soheil.ember.data.GuardianClient
import com.soheil.ember.data.ServerListClient
import com.soheil.ember.data.model.ProxyCandidate
import com.soheil.ember.data.model.VpnCountry
import com.soheil.ember.vpn.upstream.H2UpstreamSession
import java.io.File
import java.io.IOException
import kotlinx.coroutines.withTimeout

data class FirefoxVpnLocation(
    val code: String,
    val name: String,
    val serverCount: Int,
)

data class FirefoxVpnStatus(
    val hasAccount: Boolean,
    val needsTwoFactor: Boolean,
    val relayConfigured: Boolean,
    val selectedCountryCode: String,
    val locations: List<FirefoxVpnLocation>,
)

data class FirefoxVpnConnection(
    val upstream: H2UpstreamSession,
    val candidate: ProxyCandidate,
    val countryName: String,
    val countryCode: String,
    @Volatile var proxyPassExpiresAtEpochSeconds: Long,
) : AutoCloseable {
    override fun close() = upstream.close()
}

/** Firefox account control plane and HTTP/2 data session, shared by Android phone and TV. */
class FirefoxVpnController(context: Context, captchaPrompt: (String) -> String) {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val tokenStore = AndroidAuthTokenStore(context)
    private val challengeSolver = FastlyChallengeSolver(ControlPlaneHttp.cookieJar, captchaPrompt)
    private val auth = FxaAuthRepository(tokenStore, challengeSolver)
    private val guardian = GuardianClient(challengeSolver)
    private val serverList = ServerListClient(File(context.cacheDir, "firefox-vpn"))

    fun status(relayConfigured: Boolean): FirefoxVpnStatus {
        val countries = serverList.loadCachedCountries()
        val selected = preferences.getString(KEY_COUNTRY, "").orEmpty()
        return FirefoxVpnStatus(
            hasAccount = tokenStore.loadAuth() != null,
            needsTwoFactor = !auth.pendingSessionToken.isNullOrBlank(),
            relayConfigured = relayConfigured,
            selectedCountryCode = selected,
            locations = locations(countries),
        )
    }

    suspend fun signIn(email: String, password: String): Boolean {
        require(email.isNotBlank()) { "Enter your Firefox Account email." }
        require(password.isNotEmpty()) { "Enter your Firefox Account password." }
        return auth.startLogin(email, password).getOrThrow()
    }

    suspend fun signInInBrowser(openBrowser: (String) -> Unit) {
        auth.clearPendingSession()
        val authorization = BrowserSignIn(openBrowser).authorize().getOrThrow()
        auth.signInWithAuthorizationCode(authorization).getOrThrow()
    }

    suspend fun submitTwoFactorCode(code: String): Boolean {
        return auth.submitTwoFactorCode(code).getOrThrow()
    }

    fun signOut() {
        auth.clearPendingSession()
        tokenStore.clear()
        ControlPlaneHttp.cookieJar.clear()
    }

    suspend fun loadLocations(): List<FirefoxVpnLocation> {
        val fetched = serverList.fetchCountries()
        val available = locations(fetched)
        require(available.isNotEmpty()) { "Mozilla returned no selectable VPN locations." }
        val selected = preferences.getString(KEY_COUNTRY, "").orEmpty()
        if (available.none { it.code.equals(selected, ignoreCase = true) }) {
            preferences.edit().putString(KEY_COUNTRY, available.first().code).apply()
        }
        return available
    }

    fun selectLocation(code: String) {
        val country = serverList.loadCachedCountries().firstOrNull { it.code.equals(code, ignoreCase = true) }
            ?: throw IllegalArgumentException("Choose a location from the loaded list.")
        require(ServerListClient.candidatesForCountry(listOf(country), country.code).isNotEmpty()) {
            "That location has no available VPN servers."
        }
        preferences.edit().putString(KEY_COUNTRY, country.code).apply()
    }

    suspend fun openConnection(): FirefoxVpnConnection {
        val accessToken = auth.ensureFreshAccessToken().accessToken
        val countries = fetchCountriesForConnection()
        val available = locations(countries)
        require(available.isNotEmpty()) { "Mozilla returned no VPN locations with usable servers." }
        val storedCode = preferences.getString(KEY_COUNTRY, "").orEmpty()
        val country = countries.firstOrNull { it.code.equals(storedCode, ignoreCase = true) }
            ?.takeIf { ServerListClient.candidatesForCountry(countries, it.code).isNotEmpty() }
            ?: countries.first { ServerListClient.candidatesForCountry(countries, it.code).isNotEmpty() }
        if (!country.code.equals(storedCode, ignoreCase = true)) {
            preferences.edit().putString(KEY_COUNTRY, country.code).apply()
        }

        val pass = guardian.fetchProxyPass(GUARDIAN_ENDPOINT_DEFAULT, accessToken)
        val candidates = ServerListClient.candidatesForCountry(countries, country.code)
            .take(MAX_SERVER_ATTEMPTS)
        var lastFailure: Throwable? = null
        for (candidate in candidates) {
            val upstream = H2UpstreamSession(
                upstreamHost = candidate.host,
                upstreamPort = candidate.port,
                bearerToken = pass.token,
            )
            try {
                withTimeout(UPSTREAM_CONNECT_TIMEOUT_MS) { upstream.connect() }
                val probe = withTimeout(UPSTREAM_CONNECT_TIMEOUT_MS) {
                    upstream.openStream(PROBE_HOST, 443)
                }
                probe.close()
                return FirefoxVpnConnection(
                    upstream = upstream,
                    candidate = candidate,
                    countryName = country.name,
                    countryCode = country.code,
                    proxyPassExpiresAtEpochSeconds = pass.expiresAtEpochSeconds
                        ?: System.currentTimeMillis() / 1000 + DEFAULT_PROXY_PASS_TTL_SECONDS,
                )
            } catch (failure: Throwable) {
                upstream.close()
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                lastFailure = failure
            }
        }
        throw IOException(
            "Could not open a Firefox VPN tunnel through ${country.name}. " +
                "Check that the selected location is reachable from this network.",
            lastFailure,
        )
    }

    suspend fun refreshProxyPass(connection: FirefoxVpnConnection) {
        val token = auth.currentAccessToken() ?: error("Sign in to your Firefox Account again.")
        val pass = guardian.fetchProxyPass(GUARDIAN_ENDPOINT_DEFAULT, token)
        connection.upstream.updateBearerToken(pass.token)
        connection.proxyPassExpiresAtEpochSeconds = pass.expiresAtEpochSeconds
            ?: System.currentTimeMillis() / 1000 + DEFAULT_PROXY_PASS_TTL_SECONDS
    }

    private suspend fun fetchCountriesForConnection(): List<VpnCountry> = try {
        serverList.fetchCountries()
    } catch (failure: Exception) {
        val cached = serverList.loadCachedCountries()
        if (cached.isEmpty()) throw failure
        cached
    }

    private fun locations(countries: List<VpnCountry>): List<FirefoxVpnLocation> =
        countries.mapNotNull { country ->
            val serverCount = country.cities.sumOf { city ->
                city.servers.count { server ->
                    !server.quarantined && ServerListClient.defaultConnectTarget(server) != null
                }
            }
            if (serverCount == 0) null
            else FirefoxVpnLocation(country.code, country.name, serverCount)
        }.distinctBy { it.code.uppercase() }

    private companion object {
        const val PREFERENCES = "firefox_vpn"
        const val KEY_COUNTRY = "country_code"
        const val PROBE_HOST = "www.mozilla.org"
        const val MAX_SERVER_ATTEMPTS = 3
        const val UPSTREAM_CONNECT_TIMEOUT_MS = 25_000L
        const val DEFAULT_PROXY_PASS_TTL_SECONDS = 600L
    }
}
