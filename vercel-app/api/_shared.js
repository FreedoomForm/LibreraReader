/**
 * Lightweight Stateless Rate-Limit Tracker & AI Router Engine (No KV / No Page Cache)
 * Role: Hold per-minute RPM/TPM quotas + 429 cooldowns and route SSE streams cleanly:
 *   Gemma 4 26B (15K TPM) -> Gemma 4 31B (+15K TPM) -> Z.ai GLM-4.6V-Flash fallback.
 */

export const GEMMA_26B = "gemma-4-26b-a4b-it";
export const GEMMA_31B = "gemma-4-31b-it";
export const ZAI_GLM_MODEL = "glm-4.6v-flash";

export const GEMMA_TPM_LIMIT = 14500;
export const GEMMA_RPM_LIMIT = 28;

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

if (!globalThis.__LIBRERA_ROUTER) {
  globalThis.__LIBRERA_ROUTER = {
    pool: null,
    poolLoadedAt: 0,
    slots: new Map(),
    rrCursor: 0,
    stats: {
      totalRequests: 0,
      gemma26bServed: 0,
      gemma31bServed: 0,
      glmFallbackServed: 0,
      failoverEvents: 0
    }
  };
}

export const routerState = globalThis.__LIBRERA_ROUTER;

export function jsonResponse(data, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "Access-Control-Allow-Origin": "*",
      "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
      "Access-Control-Allow-Headers": "Content-Type, Authorization, X-App-Token",
      ...extraHeaders
    }
  });
}

export function maskKey(k) {
  if (!k || k.length <= 12) return "***";
  return k.slice(0, 7) + "…" + k.slice(-5);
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

export async function encryptPoolToLbr1(poolObj, preserveKeys = null) {
  const key = await getPoolAesKey();
  const iv = crypto.getRandomValues(new Uint8Array(12));
  // SECURITY: API keys are NEVER sent to the app! The pool syncs the router URL, routing
  // strategy, the admin system-prompt override and reader tuning — all key material stays
  // server-side inside the router pool. `preserveKeys` only carries key material the admin
  // EXPLICITLY published into the cloud copy before (non-destructive rewrites).
  const payload = {
    version: preserveKeys ? 1 : 2,
    updatedAt: poolObj.updatedAt || new Date().toISOString(),
    routingStrategy: poolObj.routingStrategy || "26b_then_31b",
    cfWorkerUrl: (poolObj.cfWorkerUrl || "").trim().replace(/\/+$/, ""),
    pageSystemPrompt: (poolObj.pageSystemPrompt || "").slice(0, 20000),
    tuning: normalizeTuning(poolObj.tuning)
  };
  if (preserveKeys) {
    payload.googleKeys = preserveKeys.googleKeys || [];
    payload.zaiKeys = preserveKeys.zaiKeys || [];
    payload.disabledKeys = preserveKeys.disabledKeys || [];
  }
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

// ==================== READER TUNING (site-controlled, realtime via OTA pool) ====================
// Defaults = the validated pre-GLM quality baseline (0880170) + the 60s TTFT fix.
export const DEFAULT_TUNING = {
  // ===== ЧТЕНИЕ (Interactive Reading / page narration) =====
  // Google/Gemma thinking ladder: "full" = no thinkingConfig (unbounded deliberation, the
  // 0880170 quality baseline) | "high" | "medium" | "low" | "minimal" = thinkingConfig.thinkingLevel
  // (the documented Gemini 3.x enum). GLM-4.6 has only on/off: "minimal" disables where safe,
  // every higher rung keeps thinking enabled.
  thinkingLevel: "full",
  // Live Talk keeps its own dial (default "minimal" for conversational responsiveness).
  liveTalkThinkingLevel: "minimal",
  ttftBudgetMs: 60000,        // rotate only if NO token for this long (5000..300000)
  visionMode: "always",       // "always" = always attach page screenshot | "smart" = only figures/formulas
  imageThumb: 768,            // renderThumbnail px (320..1440)
  imageMaxDim: 1024,          // downscale cap px (512..2048)
  imageQuality: 72,           // JPEG quality (40..95)
  temperature: 0.15,          // Gemma page narration temperature (0..1)
  customTemperature: 0.35,    // Gemma page temperature when a custom prompt is used (0..1)
  // ===== ЯВНЫЕ НАСТРОЙКИ ПО ПРОВАЙДЕРАМ × РЕЖИМАМ (сайт пишет их и применяет сам) =====
  // Каждое значение = проверенная историческая настройка приложения; правка на сайте
  // применяется роутером к запросам приложения без пересборки APK.
  gemmaReadingTemperature: 0.15, // Gemma (Google) — режим чтения (0..1)
  gemmaTalkTemperature: 0.55,    // Gemma (Google) — режим разговора / Live Talk (0..1)
  glmReadingTemperature: 0.15,   // GLM (Z.ai) — режим чтения (0..1)
  glmCustomTemperature: 0.28,    // GLM (Z.ai) — чтение со своим промптом (0..1)
  glmTalkTemperature: 0.45       // GLM (Z.ai) — режим разговора / Live Talk (0..1)
};

export const THINKING_LEVELS = ["minimal", "low", "medium", "high", "full"];

/** Maps a tuning level to Google generationConfig.thinkingConfig (null = omit -> full deliberation). */
export function thinkingConfigForLevel(tLevel) {
  const lv = String(tLevel || "").toLowerCase();
  if (lv === "full" || lv === "") return null;
  return THINKING_LEVELS.includes(lv) ? { thinkingLevel: lv } : null;
}

export function normalizeTuning(t) {
  const d = DEFAULT_TUNING;
  const out = { ...d };
  if (t && typeof t === "object") {
    const tl = String(t.thinkingLevel || "").toLowerCase();
    if (THINKING_LEVELS.includes(tl)) out.thinkingLevel = tl;
    const tlt = String(t.liveTalkThinkingLevel || "").toLowerCase();
    if (THINKING_LEVELS.includes(tlt)) out.liveTalkThinkingLevel = tlt;
    const num = (v, lo, hi, def) => {
      const n = Number(v);
      return Number.isFinite(n) && n >= lo && n <= hi ? n : def;
    };
    out.ttftBudgetMs = num(t.ttftBudgetMs, 5000, 300000, d.ttftBudgetMs);
    const vm = String(t.visionMode || "").toLowerCase();
    if (vm === "always" || vm === "smart") out.visionMode = vm;
    out.imageThumb = Math.round(num(t.imageThumb, 320, 1440, d.imageThumb));
    out.imageMaxDim = Math.round(num(t.imageMaxDim, 512, 2048, d.imageMaxDim));
    out.imageQuality = Math.round(num(t.imageQuality, 40, 95, d.imageQuality));
    out.temperature = num(t.temperature, 0, 1, d.temperature);
    out.customTemperature = num(t.customTemperature, 0, 1, d.customTemperature);
    out.gemmaReadingTemperature = num(t.gemmaReadingTemperature, 0, 1, d.gemmaReadingTemperature);
    out.gemmaTalkTemperature = num(t.gemmaTalkTemperature, 0, 1, d.gemmaTalkTemperature);
    out.glmReadingTemperature = num(t.glmReadingTemperature, 0, 1, d.glmReadingTemperature);
    out.glmCustomTemperature = num(t.glmCustomTemperature, 0, 1, d.glmCustomTemperature);
    out.glmTalkTemperature = num(t.glmTalkTemperature, 0, 1, d.glmTalkTemperature);
  }
  return out;
}

export function buildDefaultPool() {
  const gKeys = (getEnv("DEFAULT_GOOGLE_KEYS") || decodeXor(BUILTIN_GOOGLE_KEY_XOR))
    .split(/[\r\n,;]+/)
    .map((s) => s.trim())
    .filter(Boolean);
  const zKeys = (getEnv("DEFAULT_ZAI_KEYS") || decodeXor(BUILTIN_ZAI_KEY_XOR))
    .split(/[\r\n,;]+/)
    .map((s) => s.trim())
    .filter(Boolean);
  return {
    version: 1,
    updatedAt: new Date().toISOString(),
    routingStrategy: "26b_then_31b",
    pageSystemPrompt: "",
    cfWorkerUrl: getEnv("CF_WORKER_URL", "").replace(/\/+$/, ""),
    googleKeys: gKeys,
    zaiKeys: zKeys,
    disabledKeys: [],
    tuning: { ...DEFAULT_TUNING }
  };
}

export async function loadActivePool(forceRefresh = false) {
  const now = Date.now();
  const finish = (pool) => {
    pool.tuning = normalizeTuning(pool.tuning);
    return pool;
  };
  if (!forceRefresh && routerState.pool && now - routerState.poolLoadedAt < 60000) {
    return routerState.pool;
  }
  const memPool = routerState.pool;
  try {
    const ghResp = await fetch(`${GITHUB_OTA_URL}?t=${Math.floor(now / 30000)}`, {
      headers: { Accept: "application/vnd.github+json", "User-Agent": "librera-router" }
    });
    if (ghResp.ok) {
      const rel = await ghResp.json();
      const ghPool = await decryptLbr1ToPool(rel.body || "");
      if (ghPool) {
        if (!memPool || !memPool.updatedAt || new Date(ghPool.updatedAt) >= new Date(memPool.updatedAt)) {
          routerState.pool = ghPool;
          routerState.poolLoadedAt = now;
          return finish(ghPool);
        }
      }
    }
  } catch {}

  if (memPool) {
    routerState.poolLoadedAt = now;
    return finish(memPool);
  }

  const def = buildDefaultPool();
  routerState.pool = def;
  routerState.poolLoadedAt = now;
  return finish(def);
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
  // SECURITY: the password lives ONLY in the Vercel env (ADMIN_PASSWORD). An empty
  // configured password disables login entirely (see verifyAdminRequest) - it never
  // falls back to a hardcoded default.
  return {
    username: getEnv("ADMIN_USERNAME", "admin"),
    password: getEnv("ADMIN_PASSWORD", "")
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
  if (!username || !password) return false;
  let tok = "";
  const auth = request.headers.get("Authorization") || "";
  if (auth.startsWith("Bearer ")) tok = auth.slice(7).trim();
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

// ==================== PURE RATE-LIMIT TRACKER & ROUTER ====================

export function isRateLimitError(status, errText = "") {
  if (status === 429 || status === 401 || status === 403) return true;
  const low = String(errText || "").toLowerCase();
  return (
    low.includes("resource_exhausted") ||
    low.includes("rate_limit") ||
    low.includes("ratelimit") ||
    low.includes("rate limit") ||
    low.includes("quota") ||
    low.includes("too many requests") ||
    low.includes("insufficient_quota") ||
    low.includes('"1302"') ||
    low.includes(":1302") ||
    low.includes('"1303"') ||
    low.includes(":1303") ||
    low.includes('"1305"') ||
    low.includes(":1305") ||
    low.includes('"1113"') ||
    low.includes(":1113")
  );
}

export function getSlot(slotId) {
  const now = Date.now();
  const min = Math.floor(now / 60000);
  let st = routerState.slots.get(slotId);
  if (!st) {
    st = { minuteEpoch: min, reqs: 0, tokens: 0, cooldownUntilMs: 0, totalOk: 0, total429: 0, lastErr: "" };
    routerState.slots.set(slotId, st);
    return st;
  }
  if (st.minuteEpoch !== min) {
    st.minuteEpoch = min;
    st.reqs = 0;
    st.tokens = 0;
  }
  return st;
}

export function getLiveSlotsSnapshot(pool) {
  const now = Date.now();
  const disabled = pool.disabledKeys || [];
  const rows = [];
  (pool.googleKeys || []).forEach((key, idx) => {
    const enabled = !disabled.includes(key);
    for (const model of [GEMMA_26B, GEMMA_31B]) {
      const slotId = `g:${key.slice(-6)}:${model}`;
      const st = getSlot(slotId);
      const cooldownSec = st.cooldownUntilMs > now ? Math.ceil((st.cooldownUntilMs - now) / 1000) : 0;
      rows.push({
        slotId,
        keyIndex: idx + 1,
        keyMasked: maskKey(key),
        provider: "google",
        model,
        enabled,
        tokensUsed: st.tokens,
        tokensLimit: 15000,
        reqsUsed: st.reqs,
        reqsLimit: 30,
        cooldownSec,
        totalOk: st.totalOk,
        total429: st.total429
      });
    }
  });
  (pool.zaiKeys || []).forEach((key, idx) => {
    const enabled = !disabled.includes(key);
    const slotId = `z:${key.slice(-6)}:${ZAI_GLM_MODEL}`;
    const st = getSlot(slotId);
    const cooldownSec = st.cooldownUntilMs > now ? Math.ceil((st.cooldownUntilMs - now) / 1000) : 0;
    rows.push({
      slotId,
      keyIndex: idx + 1,
      keyMasked: maskKey(key),
      provider: "zai",
      model: ZAI_GLM_MODEL,
      enabled,
      tokensUsed: st.tokens,
      tokensLimit: 0,
      reqsUsed: st.reqs,
      reqsLimit: 0,
      cooldownSec,
      totalOk: st.totalOk,
      total429: st.total429
    });
  });
  return rows;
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

export function buildExecutionPlan(pool, estTokens, preferGlm = false) {
  const now = Date.now();
  const disabled = pool.disabledKeys || [];
  const gKeys = (pool.googleKeys || []).filter((k) => k && !disabled.includes(k));
  const zKeys = (pool.zaiKeys || []).filter((k) => k && !disabled.includes(k));

  const healthy = [];
  const overflow = [];
  const cooledGemma = [];
  const rr = gKeys.length > 0 ? (routerState.rrCursor++ % gKeys.length) : 0;
  const strat = pool.routingStrategy || "26b_then_31b";

  for (let i = 0; i < gKeys.length; i++) {
    const key = gKeys[(i + rr) % gKeys.length];
    for (const model of [GEMMA_26B, GEMMA_31B]) {
      const slotId = `g:${key.slice(-6)}:${model}`;
      const st = getSlot(slotId);
      const tpmRatio = st.tokens / GEMMA_TPM_LIMIT;
      let bias = 0;
      if (strat === "31b_then_26b") bias = model === GEMMA_26B ? 0.35 : 0;
      else if (strat === "balanced") bias = model === GEMMA_31B ? 0.02 : 0;
      else bias = model === GEMMA_31B ? 0.35 : 0;

      const cand = { slotId, provider: "google", model, key, score: tpmRatio + bias + i * 0.001, st };
      if (st.cooldownUntilMs > now) cooledGemma.push(cand);
      else if (st.reqs < GEMMA_RPM_LIMIT && st.tokens + estTokens <= GEMMA_TPM_LIMIT) healthy.push(cand);
      else overflow.push(cand);
    }
  }

  healthy.sort((a, b) => a.score - b.score);
  overflow.sort((a, b) => a.score - b.score);

  const zaiHealthy = [];
  const zaiCooled = [];
  for (let j = 0; j < zKeys.length; j++) {
    const key = zKeys[(j + rr) % zKeys.length];
    const slotId = `z:${key.slice(-6)}:${ZAI_GLM_MODEL}`;
    const st = getSlot(slotId);
    const cand = { slotId, provider: "zai", model: ZAI_GLM_MODEL, key, score: 10 + j, st };
    if (st.cooldownUntilMs <= now) zaiHealthy.push(cand);
    else zaiCooled.push(cand);
  }

  // MP3 Audiobook Export mode (`preferGlm === true`): GLM-4.6V-Flash priority -> Gemma 4 (26B -> 31B) fallback!
  if (preferGlm) {
    const plan = [...zaiHealthy, ...healthy, ...overflow, ...zaiCooled, ...cooledGemma];
    return plan;
  }

  // Interactive Reading & Live Talk mode: Gemma 4 (26B -> 31B) priority -> GLM-4.6V-Flash fallback!
  return [...healthy, ...overflow, ...zaiHealthy, ...zaiCooled, ...cooledGemma];
}

/**
 * Google auth headers by key shape: classic "AIza..." API keys go to x-goog-api-key;
 * every other credential style (OAuth/access tokens such as "AQ.…", "ya29.…" etc.) must
 * be sent as Authorization: Bearer - sending a token to x-goog-api-key yields the
 * misleading "API key not valid" 400 even when the credential itself is perfectly valid.
 */
export function googleAuthHeaders(key, flipped = false) {
  const k = String(key || "");
  const useBearer = k.startsWith("AIza") ? Boolean(flipped) : !Boolean(flipped);
  return useBearer
    ? { Authorization: `Bearer ${k}` }
    : { "x-goog-api-key": k };
}

export function isGoogleAuthStyleError(status, errText = "") {
  if (status === 401) return true;
  const low = String(errText || "").toLowerCase();
  return low.includes("api_key_invalid") || low.includes("api key not valid")
      || low.includes("invalid authentication credentials") || low.includes("unauthenticated");
}

/**
 * Явные настройки провайдера × режима из пула (см. DEFAULT_TUNING): роутер применяет их
 * к запросам приложения, поэтому настройки сайта действуют без пересборки APK.
 * Приоритет: значение из пула (написано администратором на сайте) → значение запроса
 * (reqSpec) → исторический встроенный дефолт. Встроенные дефолты совпадают с тем, что
 * приложение отправляло всегда, поэтому поведение не меняется, пока настройки не правлены.
 */
function tuningNum(v) {
  if (v === null || v === undefined || v === "") return null;
  const n = Number(v);
  return Number.isFinite(n) ? n : null;
}

/** Пользовательский промпт/роль в запросе чтения (приложение помечает его этим блоком). */
function hasCustomPromptSignal(reqSpec) {
  if (!reqSpec) return false;
  if (typeof reqSpec.customPrompt === "string" && reqSpec.customPrompt.trim()) return true;
  const marker = "USER CUSTOM READING INSTRUCTION / PERSONA";
  return [reqSpec.gemmaPrompt, reqSpec.userPrompt, reqSpec.zaiUserPrompt, reqSpec.zaiSystemPrompt, reqSpec.systemPrompt]
    .some((s) => typeof s === "string" && s.includes(marker));
}

export function buildGooglePayload(reqSpec, tuning) {
  if (reqSpec.gemmaRawJson) {
    return typeof reqSpec.gemmaRawJson === "string" ? reqSpec.gemmaRawJson : JSON.stringify(reqSpec.gemmaRawJson);
  }
  const tun = tuning || {};
  const mode = reqSpec.mode || "page";
  const imgB64 = reqSpec.imageBase64 || "";
  // Site-controlled realtime tuning (see DEFAULT_TUNING): page defaults to full deliberation
  // (the pre-GLM quality baseline), live_talk defaults to minimal for responsiveness.
  const tLevel = String(
    (mode === "live_talk"
      ? (tun.liveTalkThinkingLevel || reqSpec.thinkingLevel)
      : (tun.thinkingLevel || reqSpec.thinkingLevel)) || (mode === "live_talk" ? "minimal" : "full")
  ).toLowerCase();
  const customPrompt = hasCustomPromptSignal(reqSpec);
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
    // Gemma — разговор (Live Talk): температура из пула → запрос → 0.55 (историческая)
    root.generationConfig = { temperature: tuningNum(tun.gemmaTalkTemperature) ?? tuningNum(reqSpec.temperature) ?? 0.55 };
    const liveCfg = thinkingConfigForLevel(tLevel);
    if (liveCfg) root.generationConfig.thinkingConfig = liveCfg;
    return JSON.stringify(root);
  }
  const parts = [];
  if (imgB64) parts.push({ inlineData: { mimeType: "image/jpeg", data: imgB64 } });
  parts.push({ text: String(reqSpec.gemmaPrompt || reqSpec.userPrompt || "") });
  // Gemma — чтение: со своим промптом → customTemperature (0.35), иначе gemmaReadingTemperature (0.15)
  const pageTemp = customPrompt
    ? (tuningNum(tun.customTemperature) ?? tuningNum(reqSpec.gemmaTemperature) ?? 0.35)
    : (tuningNum(tun.gemmaReadingTemperature) ?? tuningNum(reqSpec.gemmaTemperature) ?? 0.15);
  const pageGenCfg = {
    temperature: pageTemp,
    responseMimeType: "application/json"
    // thinkingConfig mirrors the site thinking ladder (minimal|low|medium|high);
    // "full" omits it entirely (the pre-GLM quality reader 0880170 behaviour).
  };
  const pageCfg = thinkingConfigForLevel(tLevel);
  if (pageCfg) pageGenCfg.thinkingConfig = pageCfg;
  return JSON.stringify({
    contents: [{ role: "user", parts }],
    generationConfig: pageGenCfg
  });
}

export function buildZaiPayload(reqSpec, tuning) {
  if (reqSpec.zaiRawJson) {
    return typeof reqSpec.zaiRawJson === "string" ? reqSpec.zaiRawJson : JSON.stringify(reqSpec.zaiRawJson);
  }
  const tun = tuning || {};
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
  // GLM-4.6 exposes only thinking on/off (reasoning_effort exists on GLM-5.2+). The site
  // ladder maps honestly: "minimal" = disabled where the app's JSON-safety heuristic allows,
  // every higher rung (low|medium|high|full) forces thinking on. Уровень берётся из запроса,
  // а если запрос его не несёт — из настроек пула (режим чтения / разговора).
  const zaiLevel = String(
    reqSpec.thinkingLevel || (mode === "live_talk" ? (tun.liveTalkThinkingLevel || "") : (tun.thinkingLevel || "")) || ""
  ).toLowerCase();
  const enableZaiThinking = Boolean(reqSpec.zaiEnableThinking) || (zaiLevel !== "" && zaiLevel !== "minimal");
  // GLM (Z.ai) — разные температуры по режимам, задаются на сайте (пул) и применяются здесь:
  // чтение → 0.15, чтение со своим промптом → 0.28, разговор (Live Talk) → 0.45 (исторические).
  const customPrompt = hasCustomPromptSignal(reqSpec);
  const zaiTemp = mode === "live_talk"
    ? (tuningNum(tun.glmTalkTemperature) ?? tuningNum(reqSpec.zaiTemperature) ?? 0.45)
    : customPrompt
      ? (tuningNum(tun.glmCustomTemperature) ?? tuningNum(reqSpec.zaiTemperature) ?? 0.28)
      : (tuningNum(tun.glmReadingTemperature) ?? tuningNum(reqSpec.zaiTemperature) ?? 0.15);
  return JSON.stringify({
    model: ZAI_GLM_MODEL,
    messages,
    stream: true,
    thinking: { type: enableZaiThinking ? "enabled" : "disabled" },
    temperature: zaiTemp,
    max_tokens: 8192
  });
}
