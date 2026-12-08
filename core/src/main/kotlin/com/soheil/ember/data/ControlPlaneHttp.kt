package com.soheil.ember.data

import okhttp3.Headers
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import com.soheil.ember.vpn.upstream.TlsClientHelloSplitter
import com.soheil.ember.vpn.upstream.EdgeAddressResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okio.Buffer
import okhttp3.Dns
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.Base64
import javax.net.SocketFactory
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "ControlPlaneHttp"
private const val MAX_RELAY_REQUEST_BYTES = 1_048_576L
private const val MAX_RELAY_ENVELOPE_BYTES = 25_165_824L
private const val MAX_RELAY_RESPONSE_BYTES = 16_777_216L
const val EMBER_SHARED_FIREFOX_RELAY_URL = "https://ember-firefox-relay.soheil-deutschly.workers.dev"
private val RELAY_JSON = "application/json; charset=utf-8".toMediaType()
private val MOZILLA_CONTROL_PLANE_HOSTS = setOf(
    "api.accounts.firefox.com",
    "oauth.accounts.firefox.com",
    "vpn.mozilla.org",
    "firefox.settings.services.mozilla.com",
)
private val HOP_BY_HOP_HEADERS = setOf(
    "connection", "content-length", "host", "keep-alive", "proxy-authenticate", "proxy-authorization",
    "te", "trailer", "transfer-encoding", "upgrade", "x-ember-relay-key",
)

/** A user-controlled HTTPS relay for Mozilla account, entitlement and server-list requests. */
data class ControlPlaneRelayConfig(
    val endpoint: HttpUrl,
    val secret: String,
    val shared: Boolean = false,
    val routeAllControlRequests: Boolean = false,
) {
    init {
        require(endpoint.isHttps) { "The relay must use HTTPS." }
        require(endpoint.username.isEmpty() && endpoint.password.isEmpty() && endpoint.fragment == null) {
            "The relay URL must not contain credentials or a fragment."
        }
        require(endpoint.host !in MOZILLA_CONTROL_PLANE_HOSTS) { "Choose a separate relay host." }
        require(secret.isEmpty() || secret.length in 32..4096) {
            "Use a relay secret with 32 to 4096 characters."
        }
        require(!shared || (secret.isEmpty() && endpoint.toString().removeSuffix("/") == EMBER_SHARED_FIREFOX_RELAY_URL)) {
            "The built-in relay configuration is invalid."
        }
        require(!shared || !routeAllControlRequests) {
            "The built-in relay cannot carry Firefox Account requests."
        }
        require(endpoint.queryParameter("url") == null && endpoint.queryParameter("health") == null) {
            "The relay URL must not contain reserved query parameters."
        }
    }
}

object ControlPlaneRelay {
    suspend fun check(config: ControlPlaneRelayConfig): Boolean = withContext(Dispatchers.IO) {
        val healthUrl = config.endpoint.newBuilder().setQueryParameter("health", "1").build()
        val request = Request.Builder()
            .url(healthUrl)
            .apply { if (config.secret.isNotEmpty()) header("X-Ember-Relay-Key", config.secret) }
            .get()
            .build()
        ControlPlaneHttp.relayClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@withContext false
            val payload = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
                ?: return@withContext false
            payload.optString("relay") in setOf("ember-firefox-api", "arman-vpn") &&
                payload.optInt("version") == 1 && payload.optBoolean("ready", false)
        }
    }
}

/** Only account/control-plane HTTP is relayed; the VPN data tunnel never passes through this client. */
private class MozillaApiRelayInterceptor(
    private val cookieJar: SimpleCookieJar,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        if (original.url.host !in MOZILLA_CONTROL_PLANE_HOSTS) return chain.proceed(original)
        val relay = ControlPlaneHttp.relayConfigProvider?.invoke()?.takeIf {
            !it.shared || isSharedRelayTarget(original)
        }
        if (relay?.routeAllControlRequests == true) {
            return relayRequest(original, relay, null)
        }
        val directResponse = try {
            chain.proceed(original)
        } catch (failure: IOException) {
            // A transport error can happen after the request body reached Mozilla. Only replay
            // idempotent reads after an ambiguous failure; explicit HTTP 451 is handled below.
            if (relay == null || relay.shared || original.method !in setOf("GET", "HEAD")) throw failure
            return relayRequest(original, relay, failure)
        }
        if (directResponse.code != 451 || relay == null) return directResponse
        directResponse.close()
        return relayRequest(original, relay, null)
    }

    private fun relayRequest(
        original: Request,
        relay: ControlPlaneRelayConfig,
        directFailure: IOException?,
    ): Response {
        val envelope = requestEnvelope(original, cookieJar, includeCookies = !relay.shared)
        val relayRequest = Request.Builder()
            .url(relay.endpoint)
            .header("Content-Type", RELAY_JSON.toString())
            .header("Accept", RELAY_JSON.toString())
            .apply { if (relay.secret.isNotEmpty()) header("X-Ember-Relay-Key", relay.secret) }
            .post(envelope.toString().toRequestBody(RELAY_JSON))
            .build()

        ControlPlaneHttp.relayClient.newCall(relayRequest).execute().use { relayResponse ->
            if (!relayResponse.isSuccessful) {
                val context = if (directFailure == null) {
                    "Mozilla returned HTTP 451 directly"
                } else {
                    "The direct Mozilla request failed: ${directFailure.message ?: directFailure.javaClass.simpleName}"
                }
                throw IOException(
                    "$context; the configured relay then returned HTTP ${relayResponse.code}.",
                    directFailure,
                )
            }
            val responseBody = relayResponse.body
                ?: throw IOException("The Mozilla API relay returned no response.")
            val responseSource = responseBody.source()
            val responseBuffer = Buffer()
            while (responseSource.read(responseBuffer, 8_192L) != -1L) {
                if (responseBuffer.size > MAX_RELAY_ENVELOPE_BYTES) {
                    throw IOException("The Mozilla API relay response was too large.")
                }
            }
            val responseBytes = responseBuffer.readByteArray()
            val responseEnvelope = try {
                JSONObject(String(responseBytes, Charsets.UTF_8))
            } catch (_: Exception) {
                throw IOException("The Mozilla API relay returned an invalid response.")
            }
            val status = responseEnvelope.optInt("status", 0)
            if (status !in 200..599) throw IOException("The Mozilla API relay returned an invalid status.")
            val headers = parseResponseHeaders(
                responseEnvelope.optJSONArray("headers"),
                includeCookies = !relay.shared,
            )
            val body = try {
                Base64.getDecoder().decode(responseEnvelope.optString("bodyBase64", ""))
            } catch (_: IllegalArgumentException) {
                throw IOException("The Mozilla API relay returned an invalid body.")
            }
            if (body.size.toLong() > MAX_RELAY_RESPONSE_BYTES) {
                throw IOException("The Mozilla API response was too large.")
            }
            cookieJar.saveFromResponse(original.url, okhttp3.Cookie.parseAll(original.url, headers))
            val contentType = headers["Content-Type"]?.toMediaType()
            return Response.Builder()
                .request(original)
                .protocol(relayResponse.protocol)
                .code(status)
                .message(responseEnvelope.optString("message").ifBlank { "Relayed response" })
                .headers(headers)
                .body(body.toResponseBody(contentType))
                .sentRequestAtMillis(relayResponse.sentRequestAtMillis)
                .receivedResponseAtMillis(relayResponse.receivedResponseAtMillis)
                .build()
        }
    }

    private fun requestEnvelope(
        request: Request,
        cookieJar: SimpleCookieJar,
        includeCookies: Boolean,
    ): JSONObject {
        val headers = JSONArray()
        val explicitCookies = if (includeCookies) request.headers.values("Cookie") else emptyList()
        val jarCookies = if (includeCookies) cookieJar.loadForRequest(request.url) else emptyList()
        for (index in 0 until request.headers.size) {
            val name = request.headers.name(index)
            if (
                name.lowercase() !in HOP_BY_HOP_HEADERS &&
                (includeCookies || name.lowercase() != "cookie")
            ) {
                headers.put(JSONObject().put("name", name).put("value", request.headers.value(index)))
            }
        }
        val cookieHeader = explicitCookies.joinToString("; ").ifBlank {
            jarCookies.joinToString("; ") { "${it.name}=${it.value}" }
        }
        if (cookieHeader.isNotBlank()) {
            headers.put(
                JSONObject().put("name", "Cookie").put("value", cookieHeader),
            )
        }
        val requestBody = request.body
        val body = if (requestBody == null) ByteArray(0) else {
            val knownLength = requestBody.contentLength()
            if (knownLength > MAX_RELAY_REQUEST_BYTES) throw java.io.IOException("The Mozilla API request was too large.")
            val buffer = Buffer()
            requestBody.writeTo(buffer)
            if (buffer.size > MAX_RELAY_REQUEST_BYTES) throw java.io.IOException("The Mozilla API request was too large.")
            buffer.readByteArray()
        }
        return JSONObject()
            .put("target", request.url.toString())
            .put("method", request.method)
            .put("headers", headers)
            .put("bodyBase64", Base64.getEncoder().encodeToString(body))
    }

    private fun parseResponseHeaders(raw: JSONArray?, includeCookies: Boolean): Headers {
        val result = Headers.Builder()
        if (raw == null) return result.build()
        for (index in 0 until raw.length()) {
            val item = raw.optJSONObject(index) ?: continue
            val name = item.optString("name")
            val value = item.optString("value")
            if (
                name.isBlank() || name.lowercase() in HOP_BY_HOP_HEADERS ||
                (!includeCookies && name.equals("set-cookie", ignoreCase = true))
            ) continue
            runCatching { result.add(name, value) }
        }
        return result.build()
    }

    private fun isSharedRelayTarget(request: Request): Boolean =
        request.url.host == "vpn.mozilla.org" &&
            request.url.encodedPath in setOf(
                "/api/v1/fpn/token",
                "/api/v1/fpn/status",
                "/api/v1/fpn/activate",
            )
}

const val MOZILLA_VPN_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:158.0) Gecko/20100101 Firefox/158.0"

@Volatile
var mozillaVpnUserAgentProvider: (() -> String)? = null

@Volatile
var firefoxBrowserUserAgentProvider: (() -> String)? = null

fun currentMozillaVpnUserAgent(): String =
    mozillaVpnUserAgentProvider?.invoke()?.takeIf(String::isNotBlank) ?: MOZILLA_VPN_USER_AGENT

fun currentFirefoxBrowserUserAgent(): String =
    firefoxBrowserUserAgentProvider?.invoke()?.takeIf(String::isNotBlank) ?: MOZILLA_VPN_USER_AGENT

fun Request.Builder.applyMozillaVpnHeaders(): Request.Builder {
    header("User-Agent", currentMozillaVpnUserAgent())
    header("Accept", "application/json")
    header("Accept-Encoding", "identity")
    return this
}

class SimpleCookieJar : CookieJar {
    private val byDomain = ConcurrentHashMap<String, MutableList<Cookie>>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        for (cookie in cookies) {
            val bucket = byDomain.getOrPut(cookie.domain) { mutableListOf() }
            synchronized(bucket) {
                bucket.removeAll {
                    it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path
                }
                bucket.add(cookie)
            }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        val result = mutableListOf<Cookie>()
        for (cookies in byDomain.values) {
            synchronized(cookies) {
                result.addAll(cookies.filter { it.expiresAt > now && it.matches(url) })
            }
        }
        return result
            .sortedWith(compareByDescending<Cookie> { it.domain.length }.thenByDescending { it.path.length })
            .distinctBy { it.name }
    }

    fun set(name: String, value: String, domain: String) {
        val bucket = byDomain.getOrPut(domain) { mutableListOf() }
        synchronized(bucket) {
            bucket.removeAll { it.name == name && it.domain == domain }
            bucket.add(
                Cookie.Builder()
                    .name(name)
                    .value(value)
                    .domain(domain)
                    .path("/")
                    .expiresAt(Long.MAX_VALUE)
                    .build(),
            )
        }
    }

    fun snapshotAll(): List<Cookie> = byDomain.values.flatten()

    fun clear() = byDomain.clear()
}

private class SplitClientHelloSocket(
    private val modeProvider: () -> TlsSplitMode,
) : Socket() {
    private var splitDone = false

    override fun getOutputStream(): OutputStream {
        val realOut = super.getOutputStream()
        return object : FilterOutputStream(realOut) {
            override fun write(b: ByteArray, off: Int, len: Int) {
                val mode = modeProvider()
                if (splitDone || mode == TlsSplitMode.OFF) {
                    realOut.write(b, off, len)
                    return
                }

                if (!TlsClientHelloSplitter.looksLikeClientHello(b, off, len)) {
                    realOut.write(b, off, len)
                    return
                }

                splitDone = true
                val segments = try {
                    TlsClientHelloSplitter.splitBytes(b, off, len, mode)
                } catch (e: Throwable) {
                    null
                }

                if (segments.isNullOrEmpty()) {
                    realOut.write(b, off, len)
                    return
                }

                runCatching { this@SplitClientHelloSocket.tcpNoDelay = true }
                for (seg in segments) {
                    realOut.write(seg)
                    realOut.flush()
                }
            }

            override fun write(b: ByteArray) {
                write(b, 0, b.size)
            }
        }
    }
}

private class ProtectingSocketFactory : SocketFactory() {

    private fun createRawSocket(): Socket =
        SplitClientHelloSocket { ControlPlaneHttp.tlsSplitModeProvider?.invoke() ?: TlsSplitMode.OFF }

    private fun protect(socket: Socket, localAddress: InetSocketAddress?): Socket {
        runCatching {
            if (!socket.isBound) socket.bind(localAddress ?: InetSocketAddress(0))
        }.onFailure {
            AppLogger.w(TAG, "could not bind a control-plane socket before protecting it", it)
        }
        val protector = ControlPlaneHttp.socketProtector
        if (protector != null) {
            val protectedOk = runCatching { protector.invoke(socket) }.getOrDefault(false)
            if (!protectedOk) {
                AppLogger.w(
                    TAG,
                    "VpnService.protect() refused a control-plane socket; this request would be routed " +
                        "back into the tunnel instead of out to the network",
                )
            }
        }
        return socket
    }

    override fun createSocket(): Socket = protect(createRawSocket(), null)

    override fun createSocket(host: String, port: Int): Socket =
        protect(createRawSocket(), null).apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localAddr: InetAddress, localPort: Int): Socket =
        protect(createRawSocket(), InetSocketAddress(localAddr, localPort))
            .apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        protect(createRawSocket(), null).apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: InetAddress, port: Int, localAddr: InetAddress, localPort: Int): Socket =
        protect(createRawSocket(), InetSocketAddress(localAddr, localPort))
            .apply { connect(InetSocketAddress(host, port)) }
}

object ControlPlaneHttp {
    val cookieJar = SimpleCookieJar()

    @Volatile
    var relayConfigProvider: (() -> ControlPlaneRelayConfig?)? = null

    @Volatile
    var socketProtector: ((Socket) -> Boolean)? = null

    @Volatile
    var tlsSplitModeProvider: (() -> TlsSplitMode)? = null

    /** Empty on platforms that should use the system resolver without a bootstrap fallback. */
    @Volatile
    var bootstrapDnsAddressesProvider: (() -> List<String>)? = null

    private val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .cookieJar(cookieJar)
            .dns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        try {
                            return Dns.SYSTEM.lookup(hostname)
                        } catch (systemFailure: UnknownHostException) {
                            val bootstrapAddresses = bootstrapDnsAddressesProvider?.invoke().orEmpty()
                            if (bootstrapAddresses.isEmpty()) throw systemFailure

                            AppLogger.i(TAG, "system DNS could not resolve $hostname; trying configured bootstrap DNS")
                            val address = try {
                                runBlocking(Dispatchers.IO) {
                                    EdgeAddressResolver.resolve(hostname, bootstrapAddresses)
                                }
                            } catch (fallbackFailure: Exception) {
                                AppLogger.w(TAG, "bootstrap DNS lookup failed for $hostname", fallbackFailure)
                                null
                            } ?: throw systemFailure

                            try {
                                return listOf(InetAddress.getByName(address))
                            } catch (invalidAddress: Exception) {
                                AppLogger.w(TAG, "bootstrap DNS returned an unusable address for $hostname", invalidAddress)
                                throw systemFailure
                            }
                        }
                    }
                },
            )
            .socketFactory(ProtectingSocketFactory())
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** Relay requests must never follow redirects, which could disclose the relay key to another host. */
    val relayClient: OkHttpClient by lazy {
        baseClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    val client: OkHttpClient by lazy {
        baseClient.newBuilder()
            .addInterceptor(MozillaApiRelayInterceptor(cookieJar))
            .build()
    }
}
