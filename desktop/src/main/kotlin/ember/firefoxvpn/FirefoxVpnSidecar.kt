package ember.firefoxvpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.Base64
import java.util.concurrent.TimeUnit

private const val API_WAIT_MS = 30_000L
private const val CONNECT_WAIT_MS = 120_000L

/** Local JSON-lines adapter. The Mozilla tunnel and Windows TUN belong to the separate Arman core process. */
object FirefoxVpnSidecar {
    fun run(args: Array<String>) {
        require(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "The Firefox VPN engine is available in the Windows app only."
        }
        val dataDir = args.toList().windowed(2).firstOrNull { it[0] == "--data-dir" }
            ?.get(1)?.let(::File)
            ?: error("The Firefox VPN engine needs Ember's data folder.")
        val output = SidecarOutput()
        FirefoxVpnService(dataDir, output).use { service ->
            BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8)).useLines { lines ->
                lines.forEach { line ->
                    val request = runCatching { JSONObject(line) }.getOrNull()
                    if (request == null) {
                        output.send(JSONObject().put("ok", false).put("error", "Invalid command."))
                        return@forEach
                    }
                    val id = request.optLong("id", 0L)
                    try {
                        val result = runBlocking { service.dispatch(request) }
                        output.send(
                            JSONObject().put("id", id).put("action", request.optString("action"))
                                .put("ok", true).put("result", result),
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        output.send(
                            JSONObject().put("id", id).put("action", request.optString("action")).put("ok", false)
                                .put("error", failure.message?.take(240) ?: "Firefox VPN could not complete that action."),
                        )
                    }
                }
            }
        }
    }
}

private class SidecarOutput {
    private val lock = Any()

    fun send(value: JSONObject) = synchronized(lock) {
        System.out.println(value.toString())
        System.out.flush()
    }

    fun progress(message: String) = send(JSONObject().put("event", "progress").put("message", message))
}

private class FirefoxVpnService(dataDir: File, private val output: SidecarOutput) : AutoCloseable {
    private val root = File(dataDir, "firefox-vpn").apply { mkdirs() }
    private val coreData = File(root, "arman").apply { mkdirs() }
    private val apiClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val locations = JSONArray()
    private var coreProcess: Process? = null
    private var coreExecutable: File? = null
    private var apiBase = ""
    private var signInId = ""
    private var signInStep = ""
    private var signInView: JSONObject? = null
    private var connected = false
    private var monitor: kotlinx.coroutines.Job? = null

    suspend fun dispatch(request: JSONObject): JSONObject = when (request.optString("action")) {
        "status" -> state()
        "signIn" -> signIn(request.optString("email"), request.optString("password"))
        "submitCode" -> submitCode(request.optString("code"))
        "signOut" -> signOut()
        "configureRelay" -> configureRelay(request)
        "clearRelay" -> clearRelay()
        "locations" -> loadLocations()
        "select" -> selectLocation(request.optString("code"))
        "connect" -> connect()
        "verify" -> state()
        "disconnect" -> disconnect()
        else -> error("Unknown Firefox VPN action.")
    }

    private suspend fun signIn(email: String, password: String): JSONObject {
        check(!connected) { "Disconnect Firefox VPN before changing the account." }
        require(email.isNotBlank()) { "Enter the email address for your Firefox Account." }
        require(password.isNotBlank()) { "Enter your Firefox Account password." }
        require(accountCount() == 0) { "Sign out before changing the Firefox Account." }
        output.progress("Starting Firefox Account sign-in…")
        val started = api("POST", "/api/signin", JSONObject().put("email", email.trim()).put("password", password))
        signInId = started.optString("id")
        require(signInId.isNotBlank()) { "Firefox Account did not start a sign-in session." }
        return awaitSignIn()
    }

    private suspend fun submitCode(value: String): JSONObject {
        check(signInId.isNotBlank()) { "Start Firefox Account sign-in first." }
        val answer = if (signInStep == "need_email_link") "continue" else value.trim()
        if (signInStep != "need_email_link") require(answer.isNotBlank()) { "Enter the verification code." }
        output.progress("Checking Firefox Account sign-in…")
        api("POST", "/api/signin/$signInId", JSONObject().put("value", answer))
        return awaitSignIn()
    }

    private suspend fun awaitSignIn(): JSONObject {
        val id = signInId
        val deadline = System.currentTimeMillis() + 30_000L
        var lastMessage = ""
        while (System.currentTimeMillis() < deadline) {
            val view = api("GET", "/api/signin/$id")
            signInView = view
            signInStep = view.optString("step")
            when (signInStep) {
                "done" -> {
                    signInId = ""
                    signInStep = ""
                    signInView = null
                    return state()
                }
                "failed" -> {
                    val reason = view.optString("error").ifBlank { view.optString("message") }
                    signInId = ""
                    signInStep = ""
                    signInView = null
                    error(reason.ifBlank { "Firefox Account sign-in failed." })
                }
                "cancelled" -> {
                    signInId = ""
                    signInStep = ""
                    signInView = null
                    error("Firefox Account sign-in was cancelled.")
                }
                else -> {
                    val message = view.optString("message")
                    if (message.isNotBlank() && message != lastMessage) {
                        output.progress(message)
                        lastMessage = message
                    }
                    if (signInStep.startsWith("need_")) return state()
                }
            }
            delay(400)
        }
        error("Firefox Account sign-in is taking too long. Try again.")
    }

    private suspend fun signOut(): JSONObject {
        if (signInId.isNotBlank()) {
            runCatching { api("DELETE", "/api/signin/$signInId") }
            signInId = ""
            signInStep = ""
            signInView = null
        }
        if (connected) disconnect()
        val accounts = api("GET", "/api/accounts").optJSONArray("accounts") ?: JSONArray()
        for (index in 0 until accounts.length()) {
            val id = accounts.optJSONObject(index)?.optString("id").orEmpty()
            if (id.isNotBlank()) api("DELETE", "/api/accounts/$id")
        }
        return state()
    }

    private suspend fun configureRelay(request: JSONObject): JSONObject {
        check(!connected) { "Disconnect Firefox VPN before changing the relay." }
        require(request.optBoolean("understandsAccountData", false)) {
            "Confirm that your relay provider can see Firefox Account control requests before saving it."
        }
        val endpoint = request.optString("endpoint").trim()
        val secret = request.optString("secret").trim()
        require(secret.length >= 16) { "Use the secret configured for your private relay." }
        val relayUrl = relayUrl(endpoint, secret)
        require(relayHealthy(relayUrl)) { "The relay did not return a valid health response. Check its URL and secret." }
        val settings = api("GET", "/api/settings").getJSONObject("config")
        val network = settings.optJSONObject("network") ?: JSONObject().also { settings.put("network", it) }
        network.put("api_relay", relayUrl)
        network.put("api_relay_enabled", true)
        api("PUT", "/api/settings", JSONObject().put("config", settings))
        return state()
    }

    private suspend fun clearRelay(): JSONObject {
        check(!connected) { "Disconnect Firefox VPN before changing the relay." }
        val settings = api("GET", "/api/settings").getJSONObject("config")
        val network = settings.optJSONObject("network") ?: JSONObject().also { settings.put("network", it) }
        network.put("api_relay", "")
        network.put("api_relay_enabled", false)
        api("PUT", "/api/settings", JSONObject().put("config", settings))
        return state()
    }

    private suspend fun loadLocations(): JSONObject {
        output.progress("Loading Firefox VPN locations…")
        val response = api("GET", "/api/locations")
        val incoming = response.optJSONArray("locations") ?: JSONArray()
        synchronized(locations) {
            while (locations.length() > 0) locations.remove(locations.length() - 1)
            for (index in 0 until incoming.length()) {
                val location = incoming.optJSONObject(index) ?: continue
                locations.put(
                    JSONObject()
                        .put("code", location.optString("code"))
                        .put("name", location.optString("name"))
                        .put("servers", 1),
                )
            }
        }
        require(locations.length() > 0) { "Mozilla returned no selectable VPN locations." }
        return state()
    }

    private suspend fun selectLocation(code: String): JSONObject {
        check(!connected) { "Disconnect before changing the Firefox VPN location." }
        require(code.isNotBlank()) { "Choose a Firefox VPN location." }
        api("POST", "/api/location", JSONObject().put("country", code.trim().uppercase()))
        return state()
    }

    private suspend fun connect(): JSONObject {
        check(!connected) { "Firefox VPN is already connecting or connected." }
        require(accountCount() > 0) { "Sign in to a Firefox Account first." }
        output.progress("Preparing the full Windows tunnel…")
        var status = api("GET", "/api/status")
        require(status.optBoolean("tun_supported", false)) { "The Windows VPN tunnel component is missing from this Ember build." }
        val tun = status.optJSONObject("tun")
        if (tun?.optBoolean("installed", false) != true) installTunService()

        api("POST", "/api/system-proxy", JSONObject().put("mode", "tun"))
        api("POST", "/api/power", JSONObject().put("on", true))
        val deadline = System.currentTimeMillis() + CONNECT_WAIT_MS
        try {
            while (System.currentTimeMillis() < deadline) {
                status = api("GET", "/api/status")
                val phase = status.optJSONObject("state")?.optString("phase").orEmpty()
                val tunnel = status.optJSONObject("tun")
                val tunnelState = tunnel?.optString("state").orEmpty()
                if (phase == "running" && tunnelState == "on") {
                    connected = true
                    startMonitor()
                    return state(status)
                }
                val message = tunnel?.optString("message").orEmpty()
                    .ifBlank { status.optJSONObject("state")?.optString("message").orEmpty() }
                if (phase == "error" || (tunnelState == "error" && phase != "starting")) {
                    error(message.ifBlank { "Firefox VPN could not start the Windows tunnel." })
                }
                output.progress(message.ifBlank { "Connecting to Firefox VPN…" })
                delay(700)
            }
            error("Firefox VPN did not finish connecting in time. Check the Windows VPN service and try again.")
        } catch (failure: Throwable) {
            runCatching { api("POST", "/api/power", JSONObject().put("on", false)) }
            connected = false
            throw failure
        }
    }

    private suspend fun installTunService() {
        val executable = coreExecutable ?: error("The Firefox VPN engine is missing from this build.")
        val tun = File(executable.parentFile, "arman-vpn-tun.exe")
        require(tun.isFile) { "The Windows tunnel service is missing from this Ember build." }
        output.progress("Windows will ask once to install the Firefox VPN tunnel service…")
        val log = File(root, "tunnel-install.log")
        val installer = ProcessBuilder(tun.absolutePath, "install")
            .directory(tun.parentFile)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            .start()
        val result = withContext(Dispatchers.IO) { installer.waitFor() }
        require(result == 0) {
            if (result == 3) "Windows permission was not granted; Firefox VPN remains disconnected."
            else "Windows could not install the Firefox VPN tunnel service (exit $result)."
        }
    }

    private suspend fun disconnect(): JSONObject {
        connected = false
        monitor?.cancel()
        monitor = null
        runCatching { api("POST", "/api/power", JSONObject().put("on", false)) }
        return state()
    }

    private suspend fun state(statusOverride: JSONObject? = null): JSONObject {
        val status = statusOverride ?: api("GET", "/api/status")
        val accounts = api("GET", "/api/accounts").optJSONArray("accounts") ?: JSONArray()
        val config = api("GET", "/api/settings").optJSONObject("config") ?: JSONObject()
        val network = config.optJSONObject("network") ?: JSONObject()
        val selection = status.optString("selection")
        val proxy = status.optJSONObject("proxy")
        val phase = status.optJSONObject("state")?.optString("phase").orEmpty()
        val tunnelOn = status.optJSONObject("tun")?.optString("state") == "on"
        val locationCopy = JSONArray()
        synchronized(locations) {
            for (index in 0 until locations.length()) locationCopy.put(locations.getJSONObject(index))
        }
        val pending = signInView
        val result = JSONObject()
            .put("hasAccount", accounts.length() > 0)
            .put("needsTwoFactor", signInStep.startsWith("need_"))
            .put("authStep", signInStep)
            .put("authPrompt", pending?.optString("message").orEmpty())
            .put("authError", pending?.optString("error").orEmpty())
            .put("emailLink", signInStep == "need_email_link")
            .put("connected", phase == "running" && tunnelOn)
            .put("relayConfigured", network.optString("api_relay").isNotBlank())
            .put("relayEndpoint", relayDisplayUrl(network.optString("api_relay")))
            .put("locations", locationCopy)
            .put("selectedCode", selection)
            .put("countryName", proxy?.optString("country_name").orEmpty().ifBlank { status.optString("selection_name") })
        if (signInStep == "need_captcha") {
            saveCaptcha(pending?.optString("captcha").orEmpty())?.let { result.put("captchaPath", it) }
        } else {
            clearCaptcha()
        }
        return result
    }

    private fun saveCaptcha(dataUrl: String): String? {
        val match = Regex("^data:image/(png|jpeg|jpg);base64,([A-Za-z0-9+/=\\r\\n]+)$", RegexOption.IGNORE_CASE)
            .matchEntire(dataUrl) ?: return null
        val bytes = runCatching { Base64.getDecoder().decode(match.groupValues[2]) }.getOrNull()
            ?.takeIf { it.isNotEmpty() && it.size <= 256 * 1024 } ?: return null
        val extension = if (match.groupValues[1].equals("png", ignoreCase = true)) "png" else "jpg"
        val imageFile = File(root, "firefox-account-captcha.$extension")
        return runCatching {
            imageFile.writeBytes(bytes)
            root.listFiles { file -> file.name.startsWith("firefox-account-captcha.") && file != imageFile }
                ?.forEach { it.delete() }
            imageFile.absolutePath
        }.getOrNull()
    }

    private fun clearCaptcha() {
        root.listFiles { file -> file.name.startsWith("firefox-account-captcha.") }?.forEach { it.delete() }
    }

    private suspend fun accountCount(): Int = api("GET", "/api/accounts").optJSONArray("accounts")?.length() ?: 0

    private suspend fun startMonitor() {
        monitor?.cancel()
        monitor = scope.launch {
            while (connected) {
                delay(1_500)
                val status = runCatching { api("GET", "/api/status") }.getOrElse { failure ->
                    if (connected) {
                        connected = false
                        output.send(
                            JSONObject().put("event", "connectionError")
                                .put("message", failure.message?.take(220) ?: "The Firefox VPN engine stopped."),
                        )
                    }
                    return@launch
                }
                val phase = status.optJSONObject("state")?.optString("phase").orEmpty()
                val tunnel = status.optJSONObject("tun")
                val tunnelState = tunnel?.optString("state").orEmpty()
                if (connected && (phase != "running" || tunnelState != "on")) {
                    connected = false
                    val message = tunnel?.optString("message").orEmpty()
                        .ifBlank { status.optJSONObject("state")?.optString("message").orEmpty() }
                    output.send(
                        JSONObject().put("event", "connectionError")
                            .put("message", message.ifBlank { "Firefox VPN lost its Windows tunnel." }),
                    )
                    runCatching { api("POST", "/api/power", JSONObject().put("on", false)) }
                    return@launch
                }
            }
        }
    }

    private suspend fun api(method: String, path: String, body: JSONObject? = null): JSONObject {
        ensureCoreStarted()
        return withContext(Dispatchers.IO) { apiBlocking(method, path, body) }
    }

    private fun ensureCoreStarted() {
        if (coreProcess?.isAlive == true) return
        val executable = findCoreExecutable()
        require(executable.isFile) {
            "The Firefox VPN runtime is missing. Build Ember with the licensed Firefox VPN core package."
        }
        val tun = File(executable.parentFile, "arman-vpn-tun.exe")
        require(tun.isFile) { "The Windows VPN tunnel service is missing from this Ember build." }
        coreExecutable = executable
        val configFile = File(coreData, "config.json")
        val config = if (configFile.isFile) runCatching { JSONObject(configFile.readText()) }.getOrNull() ?: JSONObject() else JSONObject()
        val dashboard = config.optJSONObject("dashboard") ?: JSONObject().also { config.put("dashboard", it) }
        dashboard.put("enabled", true)
        // Always bind a fresh loopback port and start the child we own. Never reuse an arbitrary
        // listener just because a stale token file happens to be present in this data directory.
        val port = freePort()
        dashboard.put("listen", "127.0.0.1:$port")
        apiBase = "http://127.0.0.1:$port"
        configFile.writeText(config.toString())

        val log = File(root, "core.log")
        val process = ProcessBuilder(executable.absolutePath, "-app", "-data-dir", coreData.absolutePath)
            .directory(executable.parentFile)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            .start()
        coreProcess = process
        val deadline = System.currentTimeMillis() + API_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive) {
                coreProcess = null
                error("The Firefox VPN runtime could not start. Check its Windows components and try again.")
            }
            if (File(coreData, "local-api.token").isFile && probe(port)) return
            Thread.sleep(150)
        }
        runCatching { process.destroy() }
        coreProcess = null
        error("The Firefox VPN runtime did not open its local control API.")
    }

    private fun probe(port: Int): Boolean {
        apiBase = "http://127.0.0.1:$port"
        return runCatching { apiBlocking("GET", "/api/status", null) }.isSuccess
    }

    private fun apiBlocking(method: String, path: String, body: JSONObject?): JSONObject {
        val tokenFile = File(coreData, "local-api.token")
        val token = tokenFile.takeIf(File::isFile)?.readText()?.trim().orEmpty()
        require(token.isNotBlank()) { "The Firefox VPN runtime has not opened its local control API." }
        val builder = HttpRequest.newBuilder(URI.create(apiBase + path))
            .timeout(Duration.ofSeconds(30))
            .header("X-Local-Token", token)
        if (body == null) builder.GET() else builder
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString(body.toString()))
        val response = apiClient.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        val payload = runCatching { JSONObject(response.body()) }.getOrElse { JSONObject() }
        if (response.statusCode() !in 200..299) {
            val message = payload.optString("error").ifBlank { "HTTP ${response.statusCode()}" }
            error(redact(message))
        }
        return payload
    }

    private fun findCoreExecutable(): File {
        val configured = System.getenv("EMBER_FIREFOX_CORE")?.takeIf(String::isNotBlank)?.let(::File)
        if (configured?.isFile == true) return configured
        error("The Firefox VPN runtime was not packaged with Ember.")
    }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private fun relayUrl(endpoint: String, secret: String): String {
        val uri = URI(endpoint)
        require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null) {
            "Enter an HTTPS relay address without a password or fragment."
        }
        val base = endpoint.substringBefore('#')
        val query = base.substringAfter('?', "").split('&').filter { it.isNotBlank() && !it.startsWith("secret=") }
        val cleanBase = base.substringBefore('?')
        val secretPair = "secret=" + URLEncoder.encode(secret, StandardCharsets.UTF_8)
        val fullQuery = (query + secretPair).joinToString("&")
        return "$cleanBase?$fullQuery"
    }

    private fun relayHealthy(relay: String): Boolean = runCatching {
        val healthUrl = relay + if (relay.contains('?')) "&health=1" else "?health=1"
        val request = HttpRequest.newBuilder(URI.create(healthUrl)).timeout(Duration.ofSeconds(8)).GET().build()
        val response = apiClient.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() !in 200..299) return@runCatching false
        val payload = JSONObject(response.body())
        payload.optString("relay") == "arman-vpn" && payload.optInt("version") == 1 && payload.optBoolean("ready", false)
    }.getOrDefault(false)

    private fun relayDisplayUrl(raw: String): String = runCatching {
        val uri = URI(raw)
        val filtered = uri.rawQuery.orEmpty().split('&').filterNot { it.startsWith("secret=") }.filter(String::isNotBlank)
        val base = raw.substringBefore('?').substringBefore('#')
        if (filtered.isEmpty()) base else "$base?${filtered.joinToString("&")}"
    }.getOrDefault("")

    private fun redact(value: String): String = value
        .replace(Regex("(?i)(secret=)[^&\\s]+"), "$1••••")

    override fun close() {
        monitor?.cancel()
        scope.cancel()
        clearCaptcha()
        if (coreProcess?.isAlive == true || File(coreData, "local-api.token").isFile) {
            runBlocking {
                runCatching { apiBlocking("POST", "/api/power", JSONObject().put("on", false)) }
                runCatching { apiBlocking("POST", "/api/app/exit", JSONObject()) }
            }
        }
        coreProcess?.let { process ->
            runCatching { process.outputStream.close() }
            if (runCatching { process.waitFor(5, TimeUnit.SECONDS) }.getOrDefault(true).not()) {
                runCatching { process.destroy() }
                if (runCatching { process.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(true).not()) {
                    runCatching { process.destroyForcibly() }
                }
            }
        }
        coreProcess = null
    }
}
