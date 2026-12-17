const DEFAULT_MAX_BYTES = 3 * 1024 * 1024;
const DEFAULT_TTL_SECONDS = 3600;
const ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/;
const OPERATIONS = new Set([
  "validate-project", "analyze-chapter", "design-voice",
  "generate-segment", "align-segment", "assemble-m4b",
]);

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" },
  });
}

function hex(bytes) {
  return [...new Uint8Array(bytes)].map((value) => value.toString(16).padStart(2, "0")).join("");
}

async function sha256(value) {
  return hex(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value)));
}

async function sha256Bytes(value) {
  return hex(await crypto.subtle.digest("SHA-256", value));
}

function constantTimeEqual(left, right) {
  if (typeof left !== "string" || typeof right !== "string" || left.length !== right.length) return false;
  let mismatch = 0;
  for (let index = 0; index < left.length; index += 1) {
    mismatch |= left.charCodeAt(index) ^ right.charCodeAt(index);
  }
  return mismatch === 0;
}

function randomToken() {
  const bytes = crypto.getRandomValues(new Uint8Array(32));
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

async function authorized(request, env) {
  const supplied = request.headers.get("authorization") || "";
  const match = supplied.match(/^Bearer\s+(.+)$/i);
  if (!match || !env.BROKER_API_TOKEN) return false;
  return constantTimeEqual(await sha256(match[1]), await sha256(env.BROKER_API_TOKEN));
}

function expired(meta) {
  return !meta || Number(meta.expiresAt) <= Math.floor(Date.now() / 1000);
}

async function createPayload(request, env) {
  if (!(await authorized(request, env))) return json({ error: "Unauthorized" }, 401);
  const contentLength = Number(request.headers.get("content-length") || 0);
  if (contentLength > 4096) return json({ error: "Request too large" }, 413);
  let body;
  try { body = await request.json(); } catch { return json({ error: "Invalid JSON" }, 400); }

  const projectId = String(body.project_id || "");
  const jobId = String(body.job_id || "");
  const operation = String(body.operation || "");
  const expectedSha = String(body.sha256 || "").toLowerCase();
  const sizeBytes = Number(body.size_bytes);
  const maxBytes = Number(env.MAX_PAYLOAD_BYTES || DEFAULT_MAX_BYTES);
  const ttl = Math.min(Math.max(Number(body.expires_in_seconds || DEFAULT_TTL_SECONDS), 300), DEFAULT_TTL_SECONDS);
  if (!ID_PATTERN.test(projectId) || !ID_PATTERN.test(jobId) || !OPERATIONS.has(operation)) {
    return json({ error: "Invalid job identity or operation" }, 400);
  }
  if (!/^[a-f0-9]{64}$/.test(expectedSha) || !Number.isSafeInteger(sizeBytes) || sizeBytes < 1 || sizeBytes > maxBytes) {
    return json({ error: "Invalid payload size or checksum" }, 400);
  }
  if (body.content_type !== "application/octet-stream") return json({ error: "Unsupported payload content type" }, 400);

  const id = crypto.randomUUID().replace(/-/g, "");
  const uploadToken = randomToken();
  const downloadToken = randomToken();
  const expiresAt = Math.floor(Date.now() / 1000) + ttl;
  const key = `payloads/${id}.bin`;
  const meta = {
    id, key, projectId, jobId, operation, expectedSha, sizeBytes, expiresAt,
    uploadTokenHash: await sha256(uploadToken),
    downloadTokenHash: await sha256(downloadToken),
    uploaded: false,
  };
  await env.PAYLOAD_META.put(id, JSON.stringify(meta), { expirationTtl: ttl + 3600 });
  const origin = new URL(request.url).origin;
  return json({
    upload_url: `${origin}/v1/objects/${id}?token=${encodeURIComponent(uploadToken)}`,
    download_url: `${origin}/v1/objects/${id}?token=${encodeURIComponent(downloadToken)}`,
    expires_at_epoch_seconds: expiresAt,
  }, 201);
}

async function objectRoute(request, env, id) {
  const raw = await env.PAYLOAD_META.get(id);
  if (!raw) return json({ error: "Payload not found" }, 404);
  const meta = JSON.parse(raw);
  if (expired(meta)) {
    await env.PAYLOADS.delete(meta.key);
    await env.PAYLOAD_META.delete(id);
    return json({ error: "Payload expired" }, 410);
  }
  const token = new URL(request.url).searchParams.get("token") || "";
  const tokenHash = await sha256(token);

  if (request.method === "PUT") {
    if (meta.uploaded) return json({ error: "Payload was already uploaded" }, 409);
    if (!constantTimeEqual(tokenHash, meta.uploadTokenHash)) return json({ error: "Invalid upload token" }, 403);
    const contentLength = Number(request.headers.get("content-length") || 0);
    if (contentLength !== meta.sizeBytes) return json({ error: "Payload size mismatch" }, 400);
    const bytes = await request.arrayBuffer();
    if (bytes.byteLength !== meta.sizeBytes || await sha256Bytes(bytes) !== meta.expectedSha) {
      return json({ error: "Payload checksum mismatch" }, 400);
    }
    await env.PAYLOADS.put(meta.key, bytes, {
      httpMetadata: { contentType: "application/octet-stream", cacheControl: "no-store" },
      customMetadata: { id, expiresAt: String(meta.expiresAt) },
    });
    meta.uploaded = true;
    meta.uploadTokenHash = "";
    await env.PAYLOAD_META.put(id, JSON.stringify(meta), { expirationTtl: Math.max(60, meta.expiresAt - Math.floor(Date.now() / 1000) + 3600) });
    return new Response(null, { status: 204, headers: { "cache-control": "no-store" } });
  }

  if (request.method === "GET") {
    if (!meta.uploaded) return json({ error: "Payload is not uploaded yet" }, 409);
    if (!constantTimeEqual(tokenHash, meta.downloadTokenHash)) return json({ error: "Invalid download token" }, 403);
    const object = await env.PAYLOADS.get(meta.key);
    if (!object) return json({ error: "Payload not found" }, 404);
    return new Response(object.body, {
      headers: {
        "content-type": "application/octet-stream",
        "content-length": String(object.size),
        "cache-control": "no-store",
        "x-content-type-options": "nosniff",
      },
    });
  }
  return json({ error: "Method not allowed" }, 405);
}

async function deletePayload(request, env, id) {
  if (!(await authorized(request, env))) return json({ error: "Unauthorized" }, 401);
  const raw = await env.PAYLOAD_META.get(id);
  if (raw) {
    const meta = JSON.parse(raw);
    await env.PAYLOADS.delete(meta.key);
  }
  await env.PAYLOAD_META.delete(id);
  return new Response(null, { status: 204 });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === "POST" && url.pathname === "/v1/payloads") return createPayload(request, env);
    const objectMatch = url.pathname.match(/^\/v1\/objects\/([a-f0-9]{32})$/);
    if (objectMatch) return objectRoute(request, env, objectMatch[1]);
    const deleteMatch = url.pathname.match(/^\/v1\/payloads\/([a-f0-9]{32})$/);
    if (request.method === "DELETE" && deleteMatch) return deletePayload(request, env, deleteMatch[1]);
    return json({ error: "Not found" }, 404);
  },

  async scheduled(_controller, env) {
    let cursor;
    do {
      const page = await env.PAYLOADS.list({ prefix: "payloads/", cursor, limit: 1000, include: ["customMetadata"] });
      const now = Math.floor(Date.now() / 1000);
      const expiredObjects = page.objects.filter((object) => Number(object.customMetadata?.expiresAt || 0) <= now);
      for (const object of expiredObjects) {
        await env.PAYLOADS.delete(object.key);
        const id = object.customMetadata?.id;
        if (id) await env.PAYLOAD_META.delete(id);
      }
      cursor = page.truncated ? page.cursor : undefined;
    } while (cursor);
  },
};
