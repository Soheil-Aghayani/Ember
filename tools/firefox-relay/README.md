# Ember Mozilla API relays

This folder contains a private relay and the source for Ember's limited shared relay. Neither is a VPN server.

## Traffic boundary

The private relay accepts control-plane requests for these Mozilla hosts:

- `api.accounts.firefox.com`
- `oauth.accounts.firefox.com`
- `vpn.mozilla.org`
- `firefox.settings.services.mozilla.com`

The shared relay accepts only Guardian status, activation, and connection-authorization requests on `vpn.mozilla.org`. The Firefox VPN data tunnel connects directly to its selected Mozilla/Fastly endpoint; neither relay carries browsing traffic.

## Shared Guardian relay

`shared-relay.php` and `shared-relay-worker.js` accept only Guardian token, status, and activation requests. They do not accept Firefox Account login endpoints or arbitrary proxy targets. The Worker has a lightweight per-IP request limit; Cloudflare isolates may maintain independent in-memory counters, so apply a Cloudflare rate-limit rule as well before serving a large audience.

On Android phone and Android TV, users can opt in under **Settings → Firefox VPN relay → Use Ember’s shared relay when needed**. The client checks `?health=1` before sending a Guardian credential. After a direct HTTP 451, only those Guardian requests can retry through the shared relay. The relay operator can read the account access token in the forwarded request. The client strips cookies; the relay does not receive the account password or carry VPN traffic.

The Agseyl PHP endpoint is not deployed and cannot work from Iran while it runs on Agseyl’s current host. The Cloudflare Worker source is ready locally, but must be deployed before the shared toggle can work.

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
3. Keep the Worker endpoint on HTTPS. The endpoint has no secret in its URL.

### PHP hosting

1. Use a host with HTTPS and PHP 7.3 or later with cURL enabled.
2. Upload `relay.php` to a non-indexed path.
3. Set the `EMBER_RELAY_SECRET` environment variable to a unique random value of at least 32 characters. If the host cannot set environment variables, replace the placeholder at the top of `relay.php` before upload and protect the file through the hosting account.
4. Keep the endpoint on HTTPS.

On Android phone or TV, enter the endpoint and key in **Settings → Firefox VPN relay**. Ember stores the relay key and Firefox account tokens encrypted with Android Keystore; they are never returned to Flutter or included in Ember backups. A saved private relay takes priority over the shared relay. Windows has not been connected to this account/tunnel flow.

## Trust and privacy

The private relay can read all forwarded control-plane request headers and bodies, including password-derived login material, cookies, or tokens. The shared relay is narrower but can read the account access token. HTTPS protects the request in transit; it does not hide it from the relay host. Use a private Worker or host account you control, keep its secret private, and do not paste a relay URL or secret into logs or public messages.

Neither server implementation logs request bodies or headers. The host provider may keep its own infrastructure logs. Both validate HTTPS and a strict Mozilla host allow-list to prevent use as a general-purpose proxy.

A relay can address Guardian's region-specific `451` response when its outbound region is accepted. It does not guarantee that the Mozilla/Fastly data tunnel is reachable from every network. The shared relay is not used for HTTP 406 responses. The device-wide Mozilla VPN account flow requires an account eligible for that service; it is separate from the free browser-only Firefox VPN.
