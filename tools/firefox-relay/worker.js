const ALLOWED_DOMAINS = [
  "api.accounts.firefox.com",
  "oauth.accounts.firefox.com",
  "vpn.mozilla.org",
  "firefox.settings.services.mozilla.com",
  "accounts.firefox.com",
  "mozilla.org",
  "mozilla.com",
  "firefox.com",
  "github.com",
  "githubusercontent.com",
  "jsdelivr.net",
];

const HOP_HEADERS = new Set([
  "host", "connection", "content-length", "keep-alive", "proxy-authenticate",
  "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade",
  "forwarded", "x-forwarded-for", "x-forwarded-proto", "x-forwarded-host",
  "x-real-ip", "true-client-ip",
]);

const REQUEST_HEADERS = new Set([
  "accept",
  "authorization",
  "cache-control",
  "cookie",
  "if-modified-since",
  "if-none-match",
  "pragma",
  "content-type",
  "user-agent",
]);

const RESPONSE_HEADERS = new Set([
  "cache-control",
  "content-type",
  "date",
  "etag",
  "last-modified",
  "location",
  "retry-after",
  "set-cookie",
  "www-authenticate",
  "x-quota-limit",
  "x-quota-remaining",
  "x-quota-reset",
]);

const MAX_REQUEST_ENVELOPE_BYTES = 2_097_152;
const MAX_REQUEST_BODY_BYTES = 1_048_576;
const MAX_RESPONSE_BODY_BYTES = 16_777_216;

function json(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" },
  });
}

function base64(bytes) {
  let binary = "";
  const chunkSize = 0x8000;
  for (let offset = 0; offset < bytes.length; offset += chunkSize) {
    binary += String.fromCharCode(...bytes.subarray(offset, offset + chunkSize));
  }
  return btoa(binary);
}

function decodeBase64(value) {
  if (
    typeof value !== "string" ||
    value.length > Math.ceil(MAX_REQUEST_BODY_BYTES * 4 / 3) + 4
  ) throw new Error("invalid body");
  const binary = atob(value);
  if (binary.length > MAX_REQUEST_BODY_BYTES) throw new Error("request too large");
  return Uint8Array.from(binary, (char) => char.charCodeAt(0));
}

function validateTarget(raw) {
  if (typeof raw !== "string" || raw.length > 4096) throw new Error("invalid target");
  const target = new URL(raw);
  if (
    target.protocol !== "https:" ||
    target.username ||
    target.password ||
    (target.port && target.port !== "443") ||
    !ALLOWED_DOMAINS.some((domain) => {
      const host = target.hostname.toLowerCase();
      return host === domain || host.endsWith(`.${domain}`);
    })
  ) {
    throw new Error("target is not allowed");
  }
  return target;
}

function authorize(request, env, url) {
  const secret = env.EMBER_RELAY_SECRET || env.SECRET || "";
  const supplied = request.headers.get("X-Ember-Relay-Key") || url.searchParams.get("secret") || "";
  if (!secret || supplied.length !== secret.length) return false;
  let matches = 0;
  for (let index = 0; index < secret.length; index++) {
    matches |= secret.charCodeAt(index) ^ supplied.charCodeAt(index);
  }
  return matches === 0;
}

function forwardedHeaders(source) {
  const headers = new Headers();
  for (const [name, value] of source) {
    const lower = name.toLowerCase();
    if (HOP_HEADERS.has(lower) || lower.startsWith("cf-")) continue;
    headers.append(name, value);
  }
  return headers;
}

function forwardedEnvelopeHeaders(source) {
  const headers = new Headers();
  if (!source || typeof source !== "object" || Array.isArray(source)) return headers;
  for (const [name, value] of Object.entries(source)) {
    const lower = name.toLowerCase();
    if (HOP_HEADERS.has(lower) || lower.startsWith("cf-") || typeof value !== "string" || value.length > 16_384) continue;
    headers.append(lower, value);
  }
  return headers;
}

async function forward(target, method, headers, body) {
  if (!["GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"].includes(method)) {
    return new Response("method not allowed", { status: 405 });
  }
  const init = { method, headers, redirect: "manual" };
  if (method !== "GET" && method !== "HEAD" && body.length > 0) init.body = body;
  const upstream = await fetch(target, init);
  const responseBody = await readBounded(upstream.body, MAX_RESPONSE_BODY_BYTES);
  const responseHeaders = new Headers();
  for (const value of upstream.headers.getSetCookie?.() ?? []) responseHeaders.append("set-cookie", value);
  for (const [name, value] of upstream.headers) {
    const lower = name.toLowerCase();
    if (lower === "set-cookie" || HOP_HEADERS.has(lower) || lower.startsWith("cf-")) continue;
    responseHeaders.append(name, value);
  }
  responseHeaders.set("X-Arman-Relay", "1");
  responseHeaders.set("cache-control", "no-store");
  return new Response(
    [204, 205, 304].includes(upstream.status) ? null : responseBody,
    { status: upstream.status, statusText: upstream.statusText, headers: responseHeaders },
  );
}

function filteredHeaders(source, allowed) {
  const result = new Headers();
  if (!Array.isArray(source)) return result;
  for (const item of source) {
    if (!item || typeof item.name !== "string") continue;
    const key = item.name.toLowerCase();
    const rawValue = item.value;
    if (!allowed.has(key) || typeof rawValue !== "string" || rawValue.length > 16_384) continue;
    result.append(key, rawValue);
  }
  return result;
}

async function readBounded(stream, limit, overflowMessage = "upstream response too large") {
  if (!stream) return new Uint8Array(0);
  const reader = stream.getReader();
  const chunks = [];
  let length = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    length += value.length;
    if (length > limit) {
      await reader.cancel();
      throw new Error(overflowMessage);
    }
    chunks.push(value);
  }
  const result = new Uint8Array(length);
  let offset = 0;
  for (const chunk of chunks) {
    result.set(chunk, offset);
    offset += chunk.length;
  }
  return result;
}

export default {
  async fetch(request, env = {}) {
    const url = new URL(request.url);
    if (!authorize(request, env, url)) return json({ error: "unauthorized" }, 403);
    if (request.method === "GET" && url.searchParams.get("health") === "1") {
      return json({ relay: "arman-vpn", ember: "ember-firefox-api", version: 1, ready: true });
    }

    // Arman sends Firefox API requests as a normal method and the target URL
    // in the relay query. Its optional e=1 form carries hop headers/body as
    // JSON for environments which cannot preserve custom HTTP headers.
    if (url.searchParams.has("url")) {
      try {
        const target = validateTarget(url.searchParams.get("url"));
        const envelope = url.searchParams.get("e") === "1";
        const method = envelope ? url.searchParams.get("m") : request.method;
        let headers;
        let body;
        if (envelope) {
          if (request.method !== "POST") return json({ error: "envelope requires POST" }, 405);
          const raw = await readBounded(request.body, MAX_REQUEST_ENVELOPE_BYTES, "request too large");
          const input = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(raw));
          headers = forwardedEnvelopeHeaders(input.h);
          body = decodeBase64(input.b || "");
        } else {
          headers = forwardedHeaders(request.headers);
          body = request.method === "GET" || request.method === "HEAD"
            ? new Uint8Array(0)
            : await readBounded(request.body, MAX_REQUEST_BODY_BYTES, "request too large");
        }
        return await forward(target, method, headers, body);
      } catch (error) {
        const message = error instanceof Error ? error.message : "invalid request";
        const status = message === "request too large" ? 413 : message === "upstream response too large" ? 502 : 400;
        return json({ error: message }, status);
      }
    }
    if (request.method !== "POST") return json({ error: "method not allowed" }, 405);

    const length = Number(request.headers.get("content-length") || "0");
    if (length > MAX_REQUEST_ENVELOPE_BYTES) return json({ error: "request too large" }, 413);

    try {
      const requestBytes = await readBounded(request.body, MAX_REQUEST_ENVELOPE_BYTES, "request too large");
      const raw = new TextDecoder("utf-8", { fatal: true }).decode(requestBytes);
      const input = JSON.parse(raw);
      const target = validateTarget(input.target);
      const method = input.method;
      if (!["GET", "HEAD", "POST"].includes(method)) return json({ error: "method not allowed" }, 405);

      const headers = filteredHeaders(input.headers, REQUEST_HEADERS);
      const body = decodeBase64(input.bodyBase64 || "");
      const init = { method, headers, redirect: "manual" };
      if (method !== "GET" && method !== "HEAD" && body.length > 0) init.body = body;
      const upstream = await fetch(target, init);
      const responseBody = await readBounded(upstream.body, MAX_RESPONSE_BODY_BYTES);

      const responseHeaders = [];
      for (const value of upstream.headers.getSetCookie?.() ?? []) {
        responseHeaders.push({ name: "set-cookie", value });
      }
      for (const name of RESPONSE_HEADERS) {
        if (name === "set-cookie") continue;
        const value = upstream.headers.get(name);
        if (value !== null) responseHeaders.push({ name, value });
      }
      return json({
        status: upstream.status,
        message: upstream.statusText.slice(0, 120),
        headers: responseHeaders,
        bodyBase64: base64(responseBody),
      });
    } catch (error) {
      const message = error instanceof Error ? error.message : "invalid request";
      const status = message === "request too large" ? 413 : message === "upstream response too large" ? 502 : 400;
      return json({ error: message }, status);
    }
  },
};
