const ALLOWED_PATHS = new Map([
  ["/api/v1/fpn/token", "GET"],
  ["/api/v1/fpn/status", "GET"],
  ["/api/v1/fpn/activate", "POST"],
]);

const REQUEST_HEADERS = new Set([
  "accept",
  "authorization",
  "cache-control",
  "content-type",
  "if-modified-since",
  "if-none-match",
  "pragma",
  "user-agent",
]);

const RESPONSE_HEADERS = new Set([
  "cache-control",
  "content-type",
  "date",
  "etag",
  "last-modified",
  "retry-after",
  "www-authenticate",
  "x-quota-limit",
  "x-quota-remaining",
  "x-quota-reset",
]);

const MAX_ENVELOPE_BYTES = 1_500_000;
const MAX_BODY_BYTES = 1_048_576;
const MAX_RESPONSE_BYTES = 16_777_216;
const RATE_LIMIT_PER_MINUTE = 120;
const rateBuckets = new Map();

function json(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "cache-control": "no-store",
      "x-content-type-options": "nosniff",
    },
  });
}

async function readBounded(stream, limit) {
  if (!stream) return new Uint8Array(0);
  const reader = stream.getReader();
  const chunks = [];
  let length = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    length += value.byteLength;
    if (length > limit) {
      await reader.cancel();
      throw new Error("too_large");
    }
    chunks.push(value);
  }
  const result = new Uint8Array(length);
  let offset = 0;
  for (const chunk of chunks) {
    result.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return result;
}

function decodeBase64(value) {
  if (typeof value !== "string" || value.length > Math.ceil(MAX_BODY_BYTES * 4 / 3) + 4) {
    throw new Error("invalid_body");
  }
  let binary;
  try {
    binary = atob(value);
  } catch {
    throw new Error("invalid_body");
  }
  if (binary.length > MAX_BODY_BYTES) throw new Error("too_large");
  return Uint8Array.from(binary, (character) => character.charCodeAt(0));
}

function validateTarget(raw, method) {
  if (typeof raw !== "string" || raw.length > 4096) throw new Error("target_not_allowed");
  let target;
  try {
    target = new URL(raw);
  } catch {
    throw new Error("target_not_allowed");
  }
  if (
    target.protocol !== "https:" ||
    target.hostname.toLowerCase() !== "vpn.mozilla.org" ||
    (target.port && target.port !== "443") ||
    target.username || target.password || target.search || target.hash ||
    ALLOWED_PATHS.get(target.pathname) !== method
  ) {
    throw new Error("target_not_allowed");
  }
  return target;
}

function filteredHeaders(source, allowed) {
  const headers = new Headers();
  if (!Array.isArray(source)) return headers;
  for (const item of source) {
    if (!item || typeof item.name !== "string" || typeof item.value !== "string") continue;
    const name = item.name.toLowerCase();
    const value = item.value;
    if (
      allowed.has(name) && value.length <= 16_384 &&
      !value.includes("\r") && !value.includes("\n")
    ) headers.append(name, value);
  }
  return headers;
}

function isRateLimited(request) {
  const window = Math.floor(Date.now() / 60_000);
  const ip = request.headers.get("CF-Connecting-IP") || "unknown";
  const current = rateBuckets.get(ip);
  const entry = current?.window === window ? current : { window, count: 0 };
  entry.count++;
  rateBuckets.set(ip, entry);

  if (rateBuckets.size > 2048) {
    for (const [key, value] of rateBuckets) {
      if (value.window < window) rateBuckets.delete(key);
    }
    while (rateBuckets.size > 2048) {
      rateBuckets.delete(rateBuckets.keys().next().value);
    }
  }
  return entry.count > RATE_LIMIT_PER_MINUTE;
}

function encodeBase64(bytes) {
  let binary = "";
  for (let offset = 0; offset < bytes.length; offset += 0x8000) {
    binary += String.fromCharCode(...bytes.subarray(offset, offset + 0x8000));
  }
  return btoa(binary);
}

export default {
  async fetch(request) {
    const url = new URL(request.url);
    if (request.method === "GET" && url.pathname === "/" && url.searchParams.get("health") === "1") {
      return json({ relay: "ember-firefox-api", version: 1, ready: true });
    }
    if (request.method !== "POST" || url.pathname !== "/") {
      return json({ error: "method not allowed" }, 405);
    }

    if (isRateLimited(request)) return json({ error: "rate limit exceeded" }, 429);
    const declaredLength = Number(request.headers.get("content-length") || "0");
    if (declaredLength > MAX_ENVELOPE_BYTES) return json({ error: "request too large" }, 413);

    let method;
    let target;
    let body;
    let headers;
    try {
      const requestBytes = await readBounded(request.body, MAX_ENVELOPE_BYTES);
      const input = JSON.parse(new TextDecoder("utf-8", { fatal: true, ignoreBOM: false }).decode(requestBytes));
      method = input.method;
      if (typeof method !== "string") throw new Error("target_not_allowed");
      target = validateTarget(input.target, method);
      body = decodeBase64(input.bodyBase64 || "");
      if ((method === "GET" || method === "HEAD") && body.length !== 0) {
        throw new Error("invalid_body");
      }
      headers = filteredHeaders(input.headers, REQUEST_HEADERS);
    } catch (error) {
      const reason = error instanceof Error ? error.message : "invalid_request";
      const status = reason === "too_large" ? 413 : 400;
      return json({ error: status === 413 ? "request too large" : "invalid request" }, status);
    }

    try {
      const init = { method, headers, redirect: "manual" };
      if (method === "POST") init.body = body;
      const upstream = await fetch(target, init);
      const responseBody = await readBounded(upstream.body, MAX_RESPONSE_BYTES);
      const responseHeaders = [];
      for (const name of RESPONSE_HEADERS) {
        const value = upstream.headers.get(name);
        if (value !== null) responseHeaders.push({ name, value });
      }
      return json({
        status: upstream.status,
        message: upstream.statusText.slice(0, 120),
        headers: responseHeaders,
        bodyBase64: encodeBase64(responseBody),
      });
    } catch (error) {
      const tooLarge = error instanceof Error && error.message === "too_large";
      return json({ error: tooLarge ? "upstream response too large" : "upstream request failed" }, 502);
    }
  },
};
