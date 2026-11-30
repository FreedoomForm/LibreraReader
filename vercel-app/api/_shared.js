/**
 * Shared Edge Runtime Engine for Librera Smart AI Router (Vercel Edge + Cloudflare Workers Bridge)
 */

export const GEMMA_26B = "gemma-4-26b-a4b-it";
export const GEMMA_31B = "gemma-4-31b-it";
export const ZAI_GLM_MODEL = "glm-4.6v-flash";

export const GOOGLE_STREAM_BASE = "https://generativelanguage.googleapis.com/v1beta/models/";
export const ZAI_STREAM_URL = "https://api.z.ai/api/paas/v4/chat/completions";
export const GITHUB_OTA_URL = "https://api.github.com/repos/FreedoomForm/LibreraReader/releases/tags/librera-ai-config";

const KEY_MASK = 0x5a;
const BUILTIN_GOOGLE_KEY_XOR = [
  27, 19, 32, 59, 9, 35, 30, 0, 12, 8, 105, 111, 18, 51, 29, 12, 27, 21, 50,
  19, 24, 31, 9, 5, 48, 49, 48, 46, 42, 20, 14, 0, 41, 18, 59, 53, 0, 55, 49
];
const BUILTIN_ZAI_KEY_XOR = [
  106, 62, 105, 107, 62, 107, 57, 109, 107, 105, 109, 57, 110, 111, 99, 59,
  59, 111, 109, 109, 56, 98, 56, 62, 107, 99, 110, 63, 57, 104, 59, 62,
  116, 23, 107, 25, 46, 54, 16, 32, 62, 15, 2, 44, 11, 109, 16, 12, 32
];
const POOL_CIPHER_SEED_XOR = [
  22, 51, 56, 40, 63, 40, 59, 9, 55, 59, 40, 46, 27, 51, 10, 53, 53, 54,
  25, 51, 42, 50, 63, 40, 12, 107, 96, 109, 56, 111, 110, 110, 62, 60, 57,
  96, 27, 31, 9, 104, 111, 108, 29, 25, 23
];

export function decodeXor(arr) {
  return arr.map((b) => String.fromCharCode((b ^ KEY_MASK) & 0xff)).join("").trim();
}

export function getEnv(name, fallback = "") {
  try {
    if (typeof process !== "undefined" && process.env && process.env[name]) {
      return String(process.env[name]).trim();
    }
  } catch {}
  return fallback;
}

// Persistent per-isolate memory on Vercel Edge PoP
if (!globalThis.__LIBRERA_EDGE_STATE) {
  globalThis.__LIBRERA_EDGE_STATE = {
    pool: null,
    poolLoadedAt: 0,
    cfBinding: null, // { accountId, kvNamespaceId, apiToken, workerUrl }
    slots: new Map(),
    pageCache: new Map(),
    rrCursor: 0,
    stats: {
      totalRequests: 0,
      cacheHits: 0,
      cfProxied: 0,
      gemma26bServed: 0,
      gemma31bServed: 0,
      glmFallbackServed: 0,
      failoverEvents: 0
    }
  };
}

export const edgeState = globalThis.__LIBRERA_EDGE_STATE;

export function jsonResponse(data, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "Access-Control-Allow-Origin": "*",
      "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
      "Access-Control-Allow-Headers": "Content-Type, Authorization, X-App-Token, X-Pool-Snapshot",
      ...extraHeaders
    }
  });
}

export function bytesToBase64(bytes) {
  let bin = "";
  const u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  for (let i = 0; i < u8.length; i++) bin += String.fromCharCode(u8[i]);
  return btoa(bin);
}

export function base64ToBytes(b64) {
  const bin = atob(b64.trim());
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

let cachedPoolCryptoKey = null;

async function getPoolAesKey() {
  if (cachedPoolCryptoKey) return cachedPoolCryptoKey;
  const seed = decodeXor(POOL_CIPHER_SEED_XOR);
  const hash = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(seed));
  cachedPoolCryptoKey = await crypto.subtle.importKey(
    "raw",
    hash,
    { name: "AES-GCM", length: 256 },
    false,
    ["encrypt", "decrypt"]
  );
  return cachedPoolCryptoKey;
}

export async function encryptPoolToLbr1(poolObj) {
  const key = await getPoolAesKey();
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const payload = {
    version: 1,
    updatedAt: poolObj.updatedAt || new Date().toISOString(),
    routingStrategy: poolObj.routingStrategy || "26b_then_31b",
    cfWorkerUrl: (poolObj.cfWorkerUrl || "").trim().replace(/\/+$/, ""),
    googleKeys: Array.isArray(poolObj.googleKeys) ? poolObj.googleKeys : [],
    zaiKeys: Array.isArray(poolObj.zaiKeys) ? poolObj.zaiKeys : [],
    disabledKeys: Array.isArray(poolObj.disabledKeys) ? poolObj.disabledKeys : []
  };
  const ctBuf = await crypto.subtle.encrypt(
    { name: "AES-GCM", iv },
    key,
    new TextEncoder().encode(JSON.stringify(payload))
  );
  const ct = new Uint8Array(ctBuf);
  const combined = new Uint8Array(12 + ct.length);
  combined.set(iv, 0);
  combined.set(ct, 12);
  return "LBR1." + bytesToBase64(combined);
}

export async function decryptLbr1ToPool(envelope) {
  if (!envelope) return null;
  let trimmed = String(envelope).trim();
  if (trimmed.startsWith("{")) {
    try {
      trimmed = String(JSON.parse(trimmed).body || "").trim();
    } catch {}
  }
  const idx = trimmed.indexOf("LBR1.");
  if (idx >= 0) trimmed = trimmed.slice(idx).trim();
  if (!trimmed.startsWith("LBR1.")) return null;
  const b64 = trimmed.slice(5).split(/[\s"]/)[0];
  try {
    const combined = base64ToBytes(b64);
    if (combined.length < 30) return null;
    const iv = combined.slice(0, 12);
    const ct = combined.slice(12);
    const key = await getPoolAesKey();
    const plain = await crypto.subtle.decrypt({ name: "AES-GCM", iv }, key, ct);
    const parsed = JSON.parse(new TextDecoder().decode(plain));
    if (parsed && Array.isArray(parsed.googleKeys)) return parsed;
  } catch {}
  return null;
}

export function buildDefaultPool() {
  const envGoogle = getEnv("DEFAULT_GOOGLE_KEYS");
  const envZai = getEnv("DEFAULT_ZAI_KEYS");
  const gKeys = (envGoogle || decodeXor(BUILTIN_GOOGLE_KEY_XOR))
    .split(/[\r\n,;]+/)
    .map((s) => s.trim())
    .filter(Boolean);
  const zKeys = (envZai || decodeXor(BUILTIN_ZAI_KEY_XOR))
    .split(/[\r\n,;]+/)
    .map((s) => s.trim())
    .filter(Boolean);
  return {
    version: 1,
    updatedAt: new Date().toISOString(),
    routingStrategy: "26b_then_31b",
    cfWorkerUrl: getEnv("CF_WORKER_URL", "").replace(/\/+$/, ""),
    googleKeys: gKeys,
    zaiKeys: zKeys,
    disabledKeys: [],
    persistenceSource: "edge-default"
  };
}

function getCfBindingConfig() {
  if (edgeState.cfBinding && edgeState.cfBinding.apiToken && edgeState.cfBinding.accountId && edgeState.cfBinding.kvNamespaceId) {
    return edgeState.cfBinding;
  }
  const apiToken = getEnv("CLOUDFLARE_API_TOKEN");
  const accountId = getEnv("CLOUDFLARE_ACCOUNT_ID");
  const kvNamespaceId = getEnv("CLOUDFLARE_KV_NAMESPACE_ID");
  const workerUrl = getEnv("CF_WORKER_URL");
  if (apiToken && accountId && kvNamespaceId) {
    return { apiToken, accountId, kvNamespaceId, workerUrl };
  }
  return null;
}

export async function readPoolFromCloudflareKv(binding) {
  if (!binding || !binding.apiToken || !binding.accountId || !binding.kvNamespaceId) return null;
  try {
    const r = await fetch(
      `https://api.cloudflare.com/client/v4/accounts/${binding.accountId}/storage/kv/namespaces/${binding.kvNamespaceId}/values/ota%3Albr1`,
      { headers: { Authorization: `Bearer ${binding.apiToken}` } }
    );
    if (r.ok) {
      const txt = await r.text();
      const dec = await decryptLbr1ToPool(txt);
      if (dec) {
        dec.persistenceSource = "cloudflare-kv";
        return dec;
      }
    }
  } catch {}
  return null;
}

export async function writePoolToCloudflareKv(binding, pool) {
  if (!binding || !binding.apiToken || !binding.accountId || !binding.kvNamespaceId) return false;
  try {
    const lbr = await encryptPoolToLbr1(pool);
    // 1. Write encrypted LBR1 OTA envelope
    await fetch(
      `https://api.cloudflare.com/client/v4/accounts/${binding.accountId}/storage/kv/namespaces/${binding.kvNamespaceId}/values/ota%3Albr1`,
      {
        method: "PUT",
        headers: { Authorization: `Bearer ${binding.apiToken}`, "Content-Type": "text/plain" },
        body: lbr
      }
    );
    // 2. Write Worker native router:config:v1 so Cloudflare Worker /v1/route uses identical keys immediately!
    const cfConfig = {
      routingStrategy: pool.routingStrategy || "26b_then_31b",
      tpmSoftLimit: 14500,
      rpmSoftLimit: 28,
      rpdSoftLimit: 14200,
      cooldown429Sec: 45,
      enableEdgeCache: true,
      keys: [
        ...(pool.googleKeys || []).map((k, i) => ({
          id: "g_" + i + "_" + k.slice(-5),
          provider: "google",
          key: k,
          label: `Google AI Studio #${i + 1}`,
          enabled: !(pool.disabledKeys || []).includes(k),
          addedAt: Date.now()
        })),
        ...(pool.zaiKeys || []).map((k, i) => ({
          id: "z_" + i + "_" + k.slice(-5),
          provider: "zai",
          key: k,
          label: `Z.ai GLM Fallback #${i + 1}`,
          enabled: !(pool.disabledKeys || []).includes(k),
          addedAt: Date.now()
        }))
      ]
    };
    const r2 = await fetch(
      `https://api.cloudflare.com/client/v4/accounts/${binding.accountId}/storage/kv/namespaces/${binding.kvNamespaceId}/values/router%3Aconfig%3Av1`,
      {
        method: "PUT",
        headers: { Authorization: `Bearer ${binding.apiToken}`, "Content-Type": "application/json" },
        body: JSON.stringify(cfConfig)
      }
    );
    return r2.ok;
  } catch {
    return false;
  }
}

export async function loadActivePool(forceRefresh = false) {
  const now = Date.now();
  if (!forceRefresh && edgeState.pool && now - edgeState.poolLoadedAt < 45000) {
    return edgeState.pool;
  }

  // 1. Check Cloudflare KV if connected
  const cfBind = getCfBindingConfig();
  if (cfBind) {
    const kvPool = await readPoolFromCloudflareKv(cfBind);
    if (kvPool) {
      if (cfBind.workerUrl && !kvPool.cfWorkerUrl) kvPool.cfWorkerUrl = cfBind.workerUrl;
      edgeState.pool = kvPool;
      edgeState.poolLoadedAt = now;
      return kvPool;
    }
  }

  // 2. If warm isolate already has a newer edited pool in memory, keep it if newer than external
  const memPool = edgeState.pool;

  // 3. Check GitHub OTA release (`librera-ai-config`)
  try {
    const ghResp = await fetch(`${GITHUB_OTA_URL}?t=${Math.floor(now / 30000)}`, {
      headers: { Accept: "application/vnd.github+json", "User-Agent": "librera-vercel-edge" }
    });
    if (ghResp.ok) {
      const rel = await ghResp.json();
      const ghPool = await decryptLbr1ToPool(rel.body || "");
      if (ghPool) {
        if (!memPool || !memPool.updatedAt || new Date(ghPool.updatedAt) >= new Date(memPool.updatedAt)) {
          ghPool.persistenceSource = "github-ota";
          edgeState.pool = ghPool;
          edgeState.poolLoadedAt = now;
          return ghPool;
        }
      }
    }
  } catch {}

  if (memPool) {
    edgeState.poolLoadedAt = now;
    return memPool;
  }

  // 4. Check INITIAL_POOL_LBR1 env var
  const envLbr = getEnv("INITIAL_POOL_LBR1");
  if (envLbr) {
    const dec = await decryptLbr1ToPool(envLbr);
    if (dec) {
      dec.persistenceSource = "vercel-env";
      edgeState.pool = dec;
      edgeState.poolLoadedAt = now;
      return dec;
    }
  }

  const def = buildDefaultPool();
  edgeState.pool = def;
  edgeState.poolLoadedAt = now;
  return def;
}

// ==================== HMAC ADMIN AUTH ====================

async function signHmacHex(secret, message) {
  const key = await crypto.subtle.importKey(
    "raw",
    new TextEncoder().encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sig = new Uint8Array(await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(message)));
  return Array.from(sig).map((b) => b.toString(16).padStart(2, "0")).join("");
}

export function getAdminCredentials() {
  return {
    username: getEnv("ADMIN_USERNAME", "admin"),
    password: getEnv("ADMIN_PASSWORD", "Lbr-Gm_RFSKM")
  };
}

export async function issueAdminToken(username) {
  const { password } = getAdminCredentials();
  const exp = Date.now() + 1000 * 60 * 60 * 24 * 30;
  const payload = `${username}|${exp}`;
  const sig = await signHmacHex(`librera-admin:${password}`, payload);
  return btoa(`${payload}|${sig}`);
}

export async function verifyAdminRequest(request) {
  const { username, password } = getAdminCredentials();
  let tok = "";
  const auth = request.headers.get("Authorization") || "";
  if (auth.startsWith("Bearer ")) {
    tok = auth.slice(7).trim();
  }
  if (!tok) {
    const cookie = request.headers.get("Cookie") || "";
    const m = cookie.match(/librera_session=([^;]+)/);
    if (m) tok = decodeURIComponent(m[1]);
  }
  if (!tok) return false;
  try {
    const raw = atob(tok);
    const [u, expStr, sig] = raw.split("|");
    if (u !== username || Number(expStr) < Date.now()) return false;
    const expected = await signHmacHex(`librera-admin:${password}`, `${u}|${expStr}`);
    return sig === expected;
  } catch {
    return false;
  }
}

// ==================== SMART 15K-TPM ROUTING ENGINE ====================

function getSlot(slotId) {
  const now = Date.now();
  const min = Math.floor(now / 60000);
  let st = edgeState.slots.get(slotId);
  if (!st) {
    st = { minuteEpoch: min, reqs: 0, tokens: 0, cooldownUntilMs: 0, totalOk: 0, total429: 0, lastErr: "" };
    edgeState.slots.set(slotId, st);
    return st;
  }
  if (st.minuteEpoch !== min) {
    st.minuteEpoch = min;
    st.reqs = 0;
    st.tokens = 0;
  }
  return st;
}

export function estimateTokens(reqSpec) {
  if (reqSpec && Number(reqSpec.estimatedTokens) > 50) {
    return Math.round(Number(reqSpec.estimatedTokens));
  }
  let chars = 0;
  if (reqSpec.gemmaPrompt) chars += String(reqSpec.gemmaPrompt).length;
  else if (reqSpec.zaiUserPrompt) chars += String(reqSpec.zaiUserPrompt).length + String(reqSpec.zaiSystemPrompt || "").length;
  else if (reqSpec.userPrompt) chars += String(reqSpec.userPrompt).length + String(reqSpec.systemPrompt || "").length;
  const textTokens = Math.ceil(chars / 3.4);
  const imgTokens = reqSpec.imageBase64 ? 258 : 0;
  return Math.max(120, textTokens + imgTokens);
}

export function buildExecutionPlan(pool, estTokens) {
  const now = Date.now();
  const disabled = pool.disabledKeys || [];
  const gKeys = (pool.googleKeys || []).filter((k) => k && !disabled.includes(k));
  const zKeys = (pool.zaiKeys || []).filter((k) => k && !disabled.includes(k));

  const healthy = [];
  const overflow = [];
  const rr = gKeys.length > 0 ? (edgeState.rrCursor++ % gKeys.length) : 0;
  const strat = pool.routingStrategy || "26b_then_31b";

  for (let i = 0; i < gKeys.length; i++) {
    const key = gKeys[(i + rr) % gKeys.length];
    for (const model of [GEMMA_26B, GEMMA_31B]) {
      const slotId = `g:${key.slice(-6)}:${model}`;
      const st = getSlot(slotId);
      if (st.cooldownUntilMs > now) continue;
      const tpmRatio = st.tokens / 14500;
      let bias = 0;
      if (strat === "31b_then_26b") bias = model === GEMMA_26B ? 0.35 : 0;
      else if (strat === "balanced") bias = model === GEMMA_31B ? 0.02 : 0;
      else bias = model === GEMMA_31B ? 0.35 : 0;

      const cand = { slotId, provider: "google", model, key, score: tpmRatio + bias + i * 0.001, st };
      if (st.reqs < 28 && st.tokens + estTokens <= 14500) healthy.push(cand);
      else overflow.push(cand);
    }
  }

  healthy.sort((a, b) => a.score - b.score);
  overflow.sort((a, b) => a.score - b.score);

  const zaiCands = [];
  for (let j = 0; j < zKeys.length; j++) {
    const key = zKeys[(j + rr) % zKeys.length];
    const slotId = `z:${key.slice(-6)}:${ZAI_GLM_MODEL}`;
    const st = getSlot(slotId);
    if (st.cooldownUntilMs <= now) {
      zaiCands.push({ slotId, provider: "zai", model: ZAI_GLM_MODEL, key, score: 10 + j, st });
    }
  }
  if (zaiCands.length === 0 && zKeys.length > 0) {
    const key = zKeys[0];
    const slotId = `z:${key.slice(-6)}:${ZAI_GLM_MODEL}`;
    zaiCands.push({ slotId, provider: "zai", model: ZAI_GLM_MODEL, key, score: 99, st: getSlot(slotId) });
  }

  return [...healthy, ...overflow, ...zaiCands];
}

export function buildGooglePayload(reqSpec) {
  if (reqSpec.gemmaRawJson) {
    return typeof reqSpec.gemmaRawJson === "string" ? reqSpec.gemmaRawJson : JSON.stringify(reqSpec.gemmaRawJson);
  }
  const mode = reqSpec.mode || "page";
  const imgB64 = reqSpec.imageBase64 || "";
  if (mode === "live_talk") {
    const root = {};
    if (reqSpec.systemPrompt) root.systemInstruction = { parts: [{ text: String(reqSpec.systemPrompt) }] };
    const contents = [];
    if (Array.isArray(reqSpec.history)) {
      for (const h of reqSpec.history) {
        if (!h || !h.text) continue;
        const parts = [];
        if (h.imageBase64) parts.push({ inlineData: { mimeType: "image/jpeg", data: h.imageBase64 } });
        parts.push({ text: String(h.text) });
        contents.push({ role: h.role === "assistant" || h.role === "model" ? "model" : "user", parts });
      }
    }
    const userParts = [];
    if (imgB64) userParts.push({ inlineData: { mimeType: "image/jpeg", data: imgB64 } });
    userParts.push({ text: String(reqSpec.userPrompt || "") });
    contents.push({ role: "user", parts: userParts });
    root.contents = contents;
    root.generationConfig = { temperature: Number(reqSpec.temperature) || 0.55, thinkingConfig: { thinkingLevel: "minimal" } };
    return JSON.stringify(root);
  }
  const parts = [];
  if (imgB64) parts.push({ inlineData: { mimeType: "image/jpeg", data: imgB64 } });
  parts.push({ text: String(reqSpec.gemmaPrompt || reqSpec.userPrompt || "") });
  return JSON.stringify({
    contents: [{ role: "user", parts }],
    generationConfig: {
      temperature: Number(reqSpec.gemmaTemperature) || 0.15,
      responseMimeType: "application/json"
    }
  });
}

export function buildZaiPayload(reqSpec) {
  if (reqSpec.zaiRawJson) {
    return typeof reqSpec.zaiRawJson === "string" ? reqSpec.zaiRawJson : JSON.stringify(reqSpec.zaiRawJson);
  }
  const mode = reqSpec.mode || "page";
  const imgB64 = reqSpec.imageBase64 || "";
  const messages = [];
  const sys = reqSpec.zaiSystemPrompt || reqSpec.systemPrompt || "";
  if (sys) messages.push({ role: "system", content: String(sys) });
  if (mode === "live_talk" && Array.isArray(reqSpec.history)) {
    for (const h of reqSpec.history) {
      if (!h || !h.text) continue;
      messages.push({ role: h.role === "assistant" || h.role === "model" ? "assistant" : "user", content: String(h.text) });
    }
  }
  const userText = String(reqSpec.zaiUserPrompt || reqSpec.userPrompt || reqSpec.gemmaPrompt || "");
  if (imgB64) {
    messages.push({
      role: "user",
      content: [
        { type: "image_url", image_url: { url: "data:image/jpeg;base64," + imgB64 } },
        { type: "text", text: userText }
      ]
    });
  } else {
    messages.push({ role: "user", content: userText });
  }
  return JSON.stringify({
    model: ZAI_GLM_MODEL,
    messages,
    stream: true,
    thinking: { type: reqSpec.zaiEnableThinking ? "enabled" : "disabled" },
    temperature: Number(reqSpec.zaiTemperature) || (mode === "live_talk" ? 0.65 : 0.2),
    max_tokens: 8192
  });
}
