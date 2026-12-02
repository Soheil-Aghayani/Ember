const ALLOWED_HOSTS = new Set([
  "api.accounts.firefox.com",
  "oauth.accounts.firefox.com",
  "vpn.mozilla.org",
  "firefox.settings.services.mozilla.com",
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
    !ALLOWED_HOSTS.has(target.hostname.toLowerCase())
  ) {
    throw new Error("target is not allowed");
  }
  return target;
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

async function readBounded(stream, limit) {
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
      throw new Error("upstream response too large");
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
  async fetch(request, env) {
    const secret = env.EMBER_RELAY_SECRET;
    const supplied = request.headers.get("X-Ember-Relay-Key") || "";
    if (!secret || supplied.length !== secret.length) return json({ error: "unauthorized" }, 403);
    let matches = 0;
    for (let index = 0; index < secret.length; index++) matches |= secret.charCodeAt(index) ^ supplied.charCodeAt(index);
    if (matches !== 0) return json({ error: "unauthorized" }, 403);

    const url = new URL(request.url);
    if (request.method === "GET" && url.searchParams.get("health") === "1") {
      return json({ relay: "ember-firefox-api", version: 1, ready: true });
    }
    if (request.method !== "POST") return json({ error: "method not allowed" }, 405);

    const length = Number(request.headers.get("content-length") || "0");
    if (length > MAX_REQUEST_ENVELOPE_BYTES) return json({ error: "request too large" }, 413);

    try {
      const requestBytes = await readBounded(request.body, MAX_REQUEST_ENVELOPE_BYTES);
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
