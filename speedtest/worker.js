const MAX_BYTES = 8 * 1024 * 1024;
const WINDOW_MS = 60_000;
const MAX_REQUESTS = 24;
const MAX_WINDOW_BYTES = 24 * 1024 * 1024;
const buckets = new Map();

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store, no-cache, must-revalidate",
      "Access-Control-Allow-Origin": "*"
    }
  });
}

function permit(ip, bytes) {
  const now = Date.now();
  let bucket = buckets.get(ip);
  if (!bucket || now - bucket.start >= WINDOW_MS) {
    bucket = { start: now, requests: 0, bytes: 0 };
    buckets.set(ip, bucket);
  }
  bucket.requests += 1;
  bucket.bytes += bytes;
  return bucket.requests <= MAX_REQUESTS && bucket.bytes <= MAX_WINDOW_BYTES;
}

function readSize(url) {
  const raw = url.searchParams.get("bytes");
  if (!raw || !/^\\d+$/.test(raw)) return null;
  const bytes = Number(raw);
  if (!Number.isSafeInteger(bytes) || bytes < 1 || bytes > MAX_BYTES) return null;
  return bytes;
}

function randomStream(totalBytes) {
  let remaining = totalBytes;
  return new ReadableStream({
    pull(controller) {
      if (remaining <= 0) {
        controller.close();
        return;
      }
      const size = Math.min(64 * 1024, remaining);
      const chunk = new Uint8Array(size);
      crypto.getRandomValues(chunk);
      remaining -= size;
      controller.enqueue(chunk);
    }
  });
}

export default {
  async fetch(request) {
    const url = new URL(request.url);
    const path = url.pathname;
    if (request.method === "OPTIONS") {
      return new Response(null, {
        status: 204,
        headers: {
          "Access-Control-Allow-Origin": "*",
          "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
          "Access-Control-Allow-Headers": "Content-Type"
        }
      });
    }
    if (path === "/health" && request.method === "GET") {
      return json({ service: "mahmood-vpn-speedtest", version: 1, maxBytes: MAX_BYTES });
    }
    const ip = request.headers.get("CF-Connecting-IP") || "unknown";
    if (path === "/ping" && request.method === "GET") {
      if (!permit(ip, 0)) return json({ error: "rate_limited" }, 429);
      return new Response(null, {
        status: 204,
        headers: { "Cache-Control": "no-store", "Access-Control-Allow-Origin": "*" }
      });
    }
    if (path === "/download" && request.method === "GET") {
      const bytes = readSize(url);
      if (bytes === null) return json({ error: "invalid_size", maxBytes: MAX_BYTES }, 400);
      if (!permit(ip, bytes)) return json({ error: "rate_limited" }, 429);
      return new Response(randomStream(bytes), {
        status: 200,
        headers: {
          "Content-Type": "application/octet-stream",
          "Content-Length": String(bytes),
          "Cache-Control": "no-store, no-cache, must-revalidate",
          "Access-Control-Allow-Origin": "*",
          "X-Content-Type-Options": "nosniff"
        }
      });
    }
    if (path === "/upload" && request.method === "POST") {
      const bytes = readSize(url);
      if (bytes === null) return json({ error: "invalid_size", maxBytes: MAX_BYTES }, 400);
      const declared = request.headers.get("Content-Length");
      if (declared && Number(declared) !== bytes) return json({ error: "content_length_mismatch" }, 400);
      if (!request.body) return json({ error: "missing_body" }, 400);
      if (!permit(ip, bytes)) return json({ error: "rate_limited" }, 429);
      const reader = request.body.getReader();
      let received = 0;
      try {
        while (true) {
          const part = await reader.read();
          if (part.done) break;
          received += part.value.byteLength;
          if (received > bytes || received > MAX_BYTES) {
            await reader.cancel();
            return json({ error: "body_too_large" }, 413);
          }
        }
      } catch {
        return json({ error: "upload_interrupted" }, 400);
      }
      if (received !== bytes) return json({ error: "incomplete_upload", received }, 400);
      return json({ received }, 200);
    }
    return json({ error: "not_found" }, 404);
  }
};
