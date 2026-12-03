# Ember Mozilla API relays

This folder contains a private relay and the source for Ember's limited shared relay. Neither is a VPN server.

## Traffic boundary

The private relay accepts control-plane requests for these Mozilla hosts:

- Mozilla and Firefox account, Guardian, and server-list hosts (`*.mozilla.org`, `*.mozilla.com`, and `*.firefox.com`)
- GitHub release/content and jsDelivr hosts used for auxiliary data (`*.github.com`, `*.githubusercontent.com`, and `*.jsdelivr.net`)

The shared relay accepts only Guardian status, activation, and connection-authorization requests on `vpn.mozilla.org`. The Firefox VPN data tunnel connects directly to its selected Mozilla/Fastly endpoint; neither relay carries browsing traffic.

## Shared Guardian relay

`shared-relay.php` and `shared-relay-worker.js` accept only Guardian token, status, and activation requests. They do not accept Firefox Account login endpoints or arbitrary proxy targets. The Worker has a lightweight per-IP request limit; Cloudflare isolates may maintain independent in-memory counters, so apply a Cloudflare rate-limit rule as well before serving a large audience.

On Android phone and Android TV, users can opt in under **Settings → Firefox VPN relay → Use Ember’s shared relay when needed**. The client checks `?health=1` before sending a Guardian credential. After a direct HTTP 451, only those Guardian requests can retry through the shared relay. The relay operator can read the account access token in the forwarded request. The client strips cookies; the relay does not receive the account password or carry VPN traffic.

The Agseyl PHP endpoint is not deployed and cannot work from Iran while it runs on Agseyl’s current host. The shared Guardian-only Cloudflare Worker is already deployed and its health endpoint is ready. Windows Firefox Account access needs a separate private Worker or PHP relay configured by the user; the public Guardian Worker is never used for account sign-in.

### Deploy the shared Worker

1. In Cloudflare, create a Worker and paste `shared-relay-worker.js` as its module source.
2. Deploy it on the `workers.dev` hostname. Check the no-token health URL ending in `/?health=1`; it must return `{"relay":"ember-firefox-api","version":1,"ready":true}`.
3. If the Cloudflare plan supports it, add an edge rate limit of 120 requests per minute per source IP. The Worker's own in-memory limit is best-effort because separate isolates keep separate counters.
4. Set the Worker URL as `EMBER_SHARED_FIREFOX_RELAY_URL` in `core/.../ControlPlaneHttp.kt`, then rebuild the Android/TV app. Turn on the shared relay explicitly in Settings.

The health check sends no account credential. The Worker has no secret because it is a shared endpoint; its only upstream is the three allowlisted Guardian paths. It does not log request content. The Worker and Agseyl endpoint have not been verified against a real Firefox account, and the published app does not include this experimental feature.

## Private relay setup

### Cloudflare Worker

1. Create a Worker and deploy `worker.js`.
2. Add a Worker secret named `EMBER_RELAY_SECRET`. Use a unique random value of at least 32 characters.
3. Keep the Worker endpoint on HTTPS. Ember Android sends the key in a header; the Windows Arman-compatible adapter uses the query format Arman expects. Both formats are accepted by this private Worker.

### PHP hosting

1. Use a host with HTTPS and PHP 7.3 or later with cURL enabled.
2. Upload `relay.php` to a non-indexed path.
3. Set the `EMBER_RELAY_SECRET` environment variable to a unique random value of at least 32 characters. If the host cannot set environment variables, replace the placeholder at the top of `relay.php` before upload and protect the file through the hosting account.
4. Keep the endpoint on HTTPS.

On Android phone or TV, enter the endpoint and key in **Settings → Firefox VPN relay**. On the Windows preview, open **Settings → Set up Firefox VPN** and enter the endpoint and key in the private-relay section. Android Keystore protects the Android settings. Windows saves the Arman-compatible relay URL in its separate per-user core configuration; its query contains the relay secret, so protect the Windows user profile and use only a relay you control. These settings are not included in Ember backups. A saved private relay takes priority over the shared relay. While a Windows private relay is active, all supported Mozilla control-plane requests use it, including sign-in and Guardian calls. Android keeps its current direct-first fallback behavior. Windows exposes email verification, authenticator codes, unblock codes, and an image CAPTCHA prompt.

The Windows app now starts the separately licensed Arman VPN core v1.0.21 as a hidden local process behind Ember's Rust interface. That core owns Mozilla sign-in and the Windows TUN service; Ember no longer tries to carry a device-wide tunnel through its earlier HTTP/2/SOCKS experiment. The packaged Worker accepts both Ember's JSON-envelope requests and Arman's direct `?url=` relay protocol, but still limits upstream targets to Mozilla/Firefox and the required static-data hosts. The shared public Worker remains limited to Guardian's three paths and is never used for Firefox Account credentials. The Windows UI does not yet include Arman's embedded browser sign-in, so accounts created only through Google/Apple sign-in are not supported.

Arman VPN core and its TUN service are third-party GPL-3.0 software, distributed as separate executables. Ember's MIT license remains unchanged. Windows packages that include these executables must also carry the GPL-3.0 license and the corresponding source link recorded in `third_party/THIRD-PARTY-NOTICES.md`.

## Trust and privacy

The private relay can read all forwarded control-plane request headers and bodies, including password-derived login material, cookies, or tokens. The shared relay is narrower but can read the account access token. HTTPS protects the request in transit; it does not hide it from the relay host. Use a private Worker or host account you control, keep its secret private, and do not paste a relay URL or secret into logs or public messages.

Neither server implementation logs request bodies or headers. The host provider may keep its own infrastructure logs. Both validate HTTPS and a strict Mozilla host allow-list to prevent use as a general-purpose proxy.

A relay can address Guardian's region-specific `451` response when its outbound region is accepted. It does not guarantee that the Mozilla/Fastly data tunnel is reachable from every network. The shared relay is not used for HTTP 406 responses. The device-wide Mozilla VPN account flow requires an account eligible for that service; it is separate from the free browser-only Firefox VPN. Neither a real Firefox Account sign-in nor the Windows TUN connection has been exercised in this development environment.
