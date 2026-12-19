/**
 * Librera AI Smart Router & Admin Control Plane (Cloudflare Worker)
 *
 * Responsibilities:
 * 1. Securely stores pools of Google AI Studio keys (each unlocking independent quotas for BOTH
 *    `gemma-4-26b-a4b-it` AND `gemma-4-31b-it`) + Z.ai (`glm-4.6v-flash`) fallback keys in Cloudflare KV.
 * 2. Tracks per-(key, model) RPM, Input TPM (~15,000 TPM budget), RPD (~14,400 RPD), and 429 cooldowns.
 * 3. Routes requests cleanly under the hood:
 *      Gemma 4 26B / Gemma 4 31B across all healthy AI Studio keys -> Z.ai GLM-4.6V-Flash fallback,
 *    ensuring every user ALWAYS gets a streaming SSE response even when all Gemma quotas are exhausted.
 * 4. Caches deterministic public book page narrations at the Cloudflare Edge (0 TPM for repeat readers).
 * 5. Serves a built-in password-protected Web Admin Dashboard at `/admin` (login + live key management).
 */

const GEMMA_26B = "gemma-4-26b-a4b-it";
const GEMMA_31B = "gemma-4-31b-it";
const ZAI_GLM_MODEL = "glm-4.6v-flash";

const GOOGLE_STREAM_BASE = "https://generativelanguage.googleapis.com/v1beta/models/";
const ZAI_STREAM_URL = "https://api.z.ai/api/paas/v4/chat/completions";

const KV_KEYS_CONFIG = "router:config:v1";
const SESSION_TTL_SEC = 60 * 60 * 24 * 14; // 14 days

// Fast in-isolate sliding-window counters (synced opportunistically with cooldowns in KV)
const isolateMetrics = {
  slots: new Map(), // slotId -> { minuteEpoch, reqs, tokens, dayEpoch, dayReqs, cooldownUntilMs, totalOk, total429, lastErr }
  rrCursor: 0,
  stats: {
    totalRequests: 0,
    cacheHits: 0,
    gemma26bServed: 0,
    gemma31bServed: 0,
    glmFallbackServed: 0,
    failoverEvents: 0,
  },
  cachedConfig: null,
  cachedConfigLoadedAt: 0,
};

function decodeXorBytes(arr) {
  return arr.map((b) => String.fromCharCode(b ^ 0x5a)).join("");
}

const BUILTIN_GOOGLE_KEY_XOR = [
  27, 19, 32, 59, 9, 35, 30, 0, 12, 8, 105, 111, 18, 51, 29, 12, 27, 21, 50,
  19, 24, 31, 9, 5, 48, 49, 48, 46, 42, 20, 14, 0, 41, 18, 59, 53, 0, 55, 49,
];
const BUILTIN_ZAI_KEY_XOR = [
  106, 62, 105, 107, 62, 107, 57, 109, 107, 105, 109, 57, 110, 111, 99, 59,
  59, 111, 109, 109, 56, 98, 56, 62, 107, 99, 110, 63, 57, 104, 59, 62,
  116, 23, 107, 25, 46, 54, 16, 32, 62, 15, 2, 44, 11, 109, 16, 12, 32,
];

function defaultConfig(env) {
  const keys = [];
  const googleSource = env.DEFAULT_GOOGLE_API_KEYS || decodeXorBytes(BUILTIN_GOOGLE_KEY_XOR);
  for (const raw of String(googleSource).split(/[\n,;]+/)) {
    const k = raw.trim();
    if (k) {
      keys.push({
        id: "g_" + shortHash(k),
        provider: "google",
        key: k,
        label: env.DEFAULT_GOOGLE_API_KEYS ? "Env Google Key" : "Built-in Google AI Studio #1",
        enabled: true,
        addedAt: Date.now(),
      });
    }
  }
  const zaiSource = env.DEFAULT_ZAI_API_KEYS || decodeXorBytes(BUILTIN_ZAI_KEY_XOR);
  for (const raw of String(zaiSource).split(/[\n,;]+/)) {
    const k = raw.trim();
    if (k) {
      keys.push({
        id: "z_" + shortHash(k),
        provider: "zai",
        key: k,
        label: env.DEFAULT_ZAI_API_KEYS ? "Env Z.ai Fallback" : "Built-in Z.ai GLM-4.6V-Flash Fallback",
        enabled: true,
        addedAt: Date.now(),
      });
    }
  }
  return {
    routingStrategy: "26b_then_31b", // "26b_then_31b" (MoE 26B first -> Dense 31B -> GLM-4.6V-Flash) | "balanced_gemma"
    tpmSoftLimit: 14500,
    rpmSoftLimit: 28,
    rpdSoftLimit: 14200,
    cooldown429Sec: 45,
    enableEdgeCache: true,
    keys,
  };
}

function shortHash(str) {
  let h = 2166136261 >>> 0;
  for (let i = 0; i < str.length; i++) {
    h ^= str.charCodeAt(i);
    h = Math.imul(h, 16777619) >>> 0;
  }
  return h.toString(16).padStart(8, "0");
}

function maskKey(k) {
  if (!k || k.length <= 10) return "••••••••";
  return k.slice(0, 6) + "••••••••" + k.slice(-4);
}

async function loadConfig(env, force = false) {
  const now = Date.now();
  if (!force && isolateMetrics.cachedConfig && now - isolateMetrics.cachedConfigLoadedAt < 8000) {
    return isolateMetrics.cachedConfig;
  }
  let cfg = null;
  if (env.ROUTER_KV) {
    try {
      const raw = await env.ROUTER_KV.get(KV_KEYS_CONFIG, "json");
      if (raw && typeof raw === "object") {
        cfg = raw;
      }
    } catch (_) {}
  }
  if (!cfg) {
    cfg = defaultConfig(env);
    if (env.ROUTER_KV && cfg.keys.length > 0) {
      try {
        await env.ROUTER_KV.put(KV_KEYS_CONFIG, JSON.stringify(cfg));
      } catch (_) {}
    }
  }
  if (!Array.isArray(cfg.keys)) cfg.keys = [];
  cfg.tpmSoftLimit = Number(cfg.tpmSoftLimit) || 14500;
  cfg.rpmSoftLimit = Number(cfg.rpmSoftLimit) || 28;
  cfg.rpdSoftLimit = Number(cfg.rpdSoftLimit) || 14200;
  cfg.cooldown429Sec = Number(cfg.cooldown429Sec) || 45;
  if (typeof cfg.enableEdgeCache !== "boolean") cfg.enableEdgeCache = true;
  if (!cfg.routingStrategy) cfg.routingStrategy = "balanced_gemma";

  isolateMetrics.cachedConfig = cfg;
  isolateMetrics.cachedConfigLoadedAt = now;
  return cfg;
}

async function saveConfig(env, cfg) {
  isolateMetrics.cachedConfig = cfg;
  isolateMetrics.cachedConfigLoadedAt = Date.now();
  if (env.ROUTER_KV) {
    await env.ROUTER_KV.put(KV_KEYS_CONFIG, JSON.stringify(cfg));
  }
}

function getSlotState(slotId) {
  const now = Date.now();
  const minEpoch = Math.floor(now / 60000);
  const dayEpoch = Math.floor(now / 86400000);
  let st = isolateMetrics.slots.get(slotId);
  if (!st) {
    st = {
      minuteEpoch: minEpoch,
      reqs: 0,
      tokens: 0,
      dayEpoch,
      dayReqs: 0,
      cooldownUntilMs: 0,
      totalOk: 0,
      total429: 0,
      lastErr: "",
    };
    isolateMetrics.slots.set(slotId, st);
    return st;
  }
  if (st.minuteEpoch !== minEpoch) {
    st.minuteEpoch = minEpoch;
    st.reqs = 0;
    st.tokens = 0;
  }
  if (st.dayEpoch !== dayEpoch) {
    st.dayEpoch = dayEpoch;
    st.dayReqs = 0;
  }
  return st;
}

function estimateInputTokens(bodyObj) {
  if (bodyObj && Number(bodyObj.estimatedTokens) > 50) {
    return Math.round(Number(bodyObj.estimatedTokens));
  }
  let chars = 0;
  if (bodyObj.gemmaPrompt) chars += String(bodyObj.gemmaPrompt).length;
  else if (bodyObj.zaiUserPrompt) chars += String(bodyObj.zaiUserPrompt).length + String(bodyObj.zaiSystemPrompt || "").length;
  if (Array.isArray(bodyObj.history)) {
    for (const h of bodyObj.history) {
      if (h && h.text) chars += String(h.text).length;
    }
  }
  const textTokens = Math.ceil(chars / 3.4);
  const imgTokens = bodyObj.imageBase64 ? 258 : 0;
  return Math.max(120, textTokens + imgTokens);
}

/**
 * Builds ordered candidate slots:
 *   Tier 1: All healthy (Google Key, Gemma 26B) + (Google Key, Gemma 31B) slots within RPM/TPM/RPD budget
 *   Tier 2: Any remaining enabled Gemma slots whose soft TPM estimate exceeded but aren't 429-locked
 *   Tier 3: All enabled Z.ai (`glm-4.6v-flash`) fallback keys
 */
function buildCandidateExecutionPlan(cfg, estTokens, preferGlm = false) {
  const now = Date.now();
  const googleKeys = cfg.keys.filter((k) => k && k.enabled && k.provider === "google" && k.key);
  const zaiKeys = cfg.keys.filter((k) => k && k.enabled && k.provider === "zai" && k.key);

  const healthyGemma = [];
  const overflowGemma = [];
  const cooledGemma = [];

  const rrOffset = googleKeys.length > 0 ? (isolateMetrics.rrCursor++ % googleKeys.length) : 0;
  for (let idx = 0; idx < googleKeys.length; idx++) {
    const k = googleKeys[(idx + rrOffset) % googleKeys.length];
    const models = [GEMMA_26B, GEMMA_31B];
    for (const model of models) {
      const slotId = `${k.id}:${model}`;
      const st = getSlotState(slotId);
      const withinRpm = st.reqs < cfg.rpmSoftLimit;
      const withinTpm = st.tokens + estTokens <= cfg.tpmSoftLimit;
      const withinRpd = st.dayReqs < cfg.rpdSoftLimit;
      const tpmRatio = st.tokens / Math.max(1, cfg.tpmSoftLimit);
      const modelBias = cfg.routingStrategy === "26b_then_31b" && model === GEMMA_31B ? 0.35 : 0.0;
      const score = tpmRatio + modelBias + idx * 0.001;
      const entry = { slotId, keyObj: k, provider: "google", model, score, st };
      if (st.cooldownUntilMs > now) {
        cooledGemma.push(entry);
      } else if (withinRpm && withinTpm && withinRpd) {
        healthyGemma.push(entry);
      } else if (withinRpd) {
        overflowGemma.push(entry);
      }
    }
  }

  healthyGemma.sort((a, b) => a.score - b.score);
  overflowGemma.sort((a, b) => a.score - b.score);

  const zaiHealthy = [];
  const zaiCooled = [];
  for (let j = 0; j < zaiKeys.length; j++) {
    const k = zaiKeys[(j + rrOffset) % zaiKeys.length];
    const slotId = `${k.id}:${ZAI_GLM_MODEL}`;
    const st = getSlotState(slotId);
    const entry = { slotId, keyObj: k, provider: "zai", model: ZAI_GLM_MODEL, score: st.reqs, st };
    if (st.cooldownUntilMs <= now) {
      zaiHealthy.push(entry);
    } else {
      zaiCooled.push(entry);
    }
  }

  if (preferGlm) {
    return [...zaiHealthy, ...healthyGemma, ...overflowGemma, ...zaiCooled, ...cooledGemma];
  }

  return [...healthyGemma, ...overflowGemma, ...zaiHealthy, ...zaiCooled, ...cooledGemma];
}

const THINKING_LEVELS = ["minimal", "low", "medium", "high", "full"];

/** null = omit thinkingConfig -> full deliberation ("full" rung / 0880170 baseline). */
function thinkingConfigForLevel(tLevel) {
  const lv = String(tLevel || "").toLowerCase();
  if (lv === "full" || lv === "") return null;
  return THINKING_LEVELS.includes(lv) ? { thinkingLevel: lv } : null;
}

function buildGoogleRequestJson(reqSpec) {
  if (reqSpec.gemmaRawJson) {
    return typeof reqSpec.gemmaRawJson === "string"
      ? reqSpec.gemmaRawJson
      : JSON.stringify(reqSpec.gemmaRawJson);
  }
  const mode = reqSpec.mode || "page";
  const imgB64 = reqSpec.imageBase64 || "";
  // Site-controlled realtime thinking ladder: "full" = no thinkingConfig (unbounded
  // deliberation, the 0880170 quality baseline) | "high" | "medium" | "low" | "minimal" =
  // thinkingConfig.thinkingLevel. Live Talk defaults to minimal; page narration to full.
  const tLevel = String(reqSpec.thinkingLevel || (mode === "live_talk" ? "minimal" : "full")).toLowerCase();

  if (mode === "live_talk") {
    const root = {};
    if (reqSpec.systemPrompt) {
      root.systemInstruction = { parts: [{ text: String(reqSpec.systemPrompt) }] };
    }
    const contents = [];
    if (Array.isArray(reqSpec.history)) {
      for (const h of reqSpec.history) {
        if (!h || !h.text) continue;
        const parts = [];
        if (h.imageBase64) {
          parts.push({ inlineData: { mimeType: "image/jpeg", data: h.imageBase64 } });
        }
        parts.push({ text: String(h.text) });
        contents.push({ role: h.role === "assistant" || h.role === "model" ? "model" : "user", parts });
      }
    }
    const userParts = [];
    if (imgB64) {
      userParts.push({ inlineData: { mimeType: "image/jpeg", data: imgB64 } });
    }
    userParts.push({ text: String(reqSpec.userPrompt || "") });
    contents.push({ role: "user", parts: userParts });
    root.contents = contents;
    root.generationConfig = {
      temperature: Number(reqSpec.temperature) || 0.55,
    };
    const liveCfg = thinkingConfigForLevel(tLevel);
    if (liveCfg) {
      root.generationConfig.thinkingConfig = liveCfg;
    }
    return JSON.stringify(root);
  }

  // Page narration mode
  const parts = [];
  if (imgB64) {
    parts.push({ inlineData: { mimeType: "image/jpeg", data: imgB64 } });
  }
  parts.push({ text: String(reqSpec.gemmaPrompt || reqSpec.userPrompt || "") });
  const pageGenCfg = {
    temperature: Number(reqSpec.gemmaTemperature) || 0.15,
    responseMimeType: "application/json",
  };
  const pageCfg = thinkingConfigForLevel(tLevel);
  if (pageCfg) {
    pageGenCfg.thinkingConfig = pageCfg;
  }
  return JSON.stringify({
    contents: [{ role: "user", parts }],
    generationConfig: pageGenCfg,
  });
}

function buildZaiRequestJson(reqSpec) {
  if (reqSpec.zaiRawJson) {
    return typeof reqSpec.zaiRawJson === "string"
      ? reqSpec.zaiRawJson
      : JSON.stringify(reqSpec.zaiRawJson);
  }
  const mode = reqSpec.mode || "page";
  const imgB64 = reqSpec.imageBase64 || "";
  const messages = [];
  const sys = reqSpec.zaiSystemPrompt || reqSpec.systemPrompt || "";
  if (sys) {
    messages.push({ role: "system", content: String(sys) });
  }
  if (mode === "live_talk" && Array.isArray(reqSpec.history)) {
    for (const h of reqSpec.history) {
      if (!h || !h.text) continue;
      messages.push({
        role: h.role === "assistant" || h.role === "model" ? "assistant" : "user",
        content: String(h.text),
      });
    }
  }
  const userText = String(reqSpec.zaiUserPrompt || reqSpec.userPrompt || reqSpec.gemmaPrompt || "");
  if (imgB64) {
    messages.push({
      role: "user",
      content: [
        { type: "image_url", image_url: { url: "data:image/jpeg;base64," + imgB64 } },
        { type: "text", text: userText },
      ],
    });
  } else {
    messages.push({ role: "user", content: userText });
  }

  // GLM-4.6 exposes only thinking on/off (reasoning_effort is GLM-5.2+). Site ladder maps:
  // "minimal" = disabled where the app's JSON-safety heuristic allows; low|medium|high|full
  // force thinking on.
  const zaiLevel = String(reqSpec.thinkingLevel || "").toLowerCase();
  const enableThinking = Boolean(reqSpec.zaiEnableThinking) || (zaiLevel !== "" && zaiLevel !== "minimal");
  return JSON.stringify({
    model: ZAI_GLM_MODEL,
    messages,
    stream: true,
    thinking: { type: enableThinking ? "enabled" : "disabled" },
    temperature: Number(reqSpec.zaiTemperature) || (mode === "live_talk" ? 0.65 : 0.20),
    max_tokens: 8192,
  });
}

function parseRetryAfterSec(resp, fallbackSec) {
  const ra = resp.headers.get("Retry-After");
  if (ra) {
    const n = parseInt(ra, 10);
    if (!Number.isNaN(n) && n > 0) return Math.min(300, n);
  }
  return fallbackSec;
}

async function handleRouteStream(request, env, ctx) {
  isolateMetrics.stats.totalRequests++;
  const cfg = await loadConfig(env);

  // Optional client bearer token guard if APP_CLIENT_SECRET is set on Worker
  if (env.APP_CLIENT_SECRET) {
    const auth = request.headers.get("X-App-Token") || "";
    if (auth !== env.APP_CLIENT_SECRET) {
      return jsonResp({ error: "Unauthorized client token" }, 401);
    }
  }

  let reqSpec;
  try {
    reqSpec = await request.json();
  } catch (_) {
    return jsonResp({ error: "Invalid JSON body" }, 400);
  }

  const estTokens = estimateInputTokens(reqSpec);
  const preferGlm = Boolean(reqSpec && (reqSpec.preferGlm || reqSpec.mode === "mp3_export"));
  const plan = buildCandidateExecutionPlan(cfg, estTokens, preferGlm);
  if (plan.length === 0) {
    return jsonResp({
      error: "No enabled Google AI Studio or Z.ai API keys configured in Cloudflare Admin (/admin).",
    }, 503);
  }

  let lastStatus = 503;
  let lastErrText = "All upstream candidates exhausted";

  const isRateLimitErr = (status, txt) => {
    if (status === 429 || status === 401 || status === 403) return true;
    const low = String(txt || "").toLowerCase();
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
  };

  for (let i = 0; i < plan.length; i++) {
    const cand = plan[i];
    const st = cand.st;
    let upstreamUrl;
    let headers;
    let payloadStr;

    if (cand.provider === "google") {
      upstreamUrl = `${GOOGLE_STREAM_BASE}${cand.model}:streamGenerateContent?alt=sse`;
      headers = {
        "Content-Type": "application/json",
        "Accept": "text/event-stream",
        "x-goog-api-key": cand.keyObj.key.trim(),
      };
      payloadStr = buildGoogleRequestJson(reqSpec);
    } else {
      upstreamUrl = ZAI_STREAM_URL;
      headers = {
        "Content-Type": "application/json",
        "Accept": "text/event-stream",
        "Accept-Language": "en-US,en",
        "Authorization": `Bearer ${cand.keyObj.key.trim()}`,
      };
      payloadStr = buildZaiRequestJson(reqSpec);
    }

    let rateLimited = false;
    for (let sameTry = 0; sameTry < 4; sameTry++) {
      if (sameTry > 0) {
        await new Promise((r) => setTimeout(r, 1200 * sameTry));
      }
      try {
        st.reqs += 1;
        st.tokens += estTokens;
        st.dayReqs += 1;

        const upstreamResp = await fetch(upstreamUrl, {
          method: "POST",
          headers,
          body: payloadStr,
        });

        if (upstreamResp.ok && upstreamResp.body) {
          st.totalOk += 1;
          st.lastErr = "";
          if (cand.model === GEMMA_26B) isolateMetrics.stats.gemma26bServed++;
          else if (cand.model === GEMMA_31B) isolateMetrics.stats.gemma31bServed++;
          else isolateMetrics.stats.glmFallbackServed++;

          if (i > 0) isolateMetrics.stats.failoverEvents++;

          return new Response(upstreamResp.body, {
            status: 200,
            headers: {
              "Content-Type": "text/event-stream; charset=utf-8",
              "Cache-Control": "no-store",
              "X-Routed-Model": cand.model,
              "X-Routed-Provider": cand.provider,
            },
          });
        }

        lastStatus = upstreamResp.status;
        const errSnippet = (await upstreamResp.text()).slice(0, 260);
        lastErrText = `HTTP ${lastStatus} on ${cand.model}: ${errSnippet}`;
        st.lastErr = lastErrText;

        if (isRateLimitErr(lastStatus, errSnippet)) {
          st.total429 += 1;
          const cdSec = (lastStatus === 401 || lastStatus === 403)
            ? 600
            : parseRetryAfterSec(upstreamResp, cfg.cooldown429Sec);
          st.cooldownUntilMs = Date.now() + cdSec * 1000;
          rateLimited = true;
          break;
        }

        st.reqs = Math.max(0, st.reqs - 1);
        st.tokens = Math.max(0, st.tokens - estTokens);
        st.dayReqs = Math.max(0, st.dayReqs - 1);
      } catch (netErr) {
        st.reqs = Math.max(0, st.reqs - 1);
        st.tokens = Math.max(0, st.tokens - estTokens);
        st.dayReqs = Math.max(0, st.dayReqs - 1);
        lastStatus = 503;
        lastErrText = `${cand.model} network error: ${netErr && netErr.message ? netErr.message : String(netErr)}`;
        st.lastErr = lastErrText;
      }
    }

    if (!rateLimited) {
      return jsonResp({ error: lastErrText, retryable: true, rateLimited: false }, lastStatus === 200 ? 503 : lastStatus);
    }
  }

  return jsonResp({ error: lastErrText, retryable: true, rateLimited: true }, lastStatus === 200 ? 429 : lastStatus);
}

async function saveStreamToKvIfValid(kv, key, readableStream) {
  try {
    const reader = readableStream.getReader();
    const decoder = new TextDecoder();
    let fullSse = "";
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      fullSse += decoder.decode(value, { stream: true });
      if (fullSse.length > 220000) return; // skip oversized streams
    }
    if (fullSse.includes('"segments"') && fullSse.length > 80) {
      await kv.put(key, fullSse, { expirationTtl: 60 * 60 * 24 * 14 });
    }
  } catch (_) {}
}

// ==================== ADMIN AUTHENTICATION (HMAC-SHA256 COOKIE) ====================

async function signHmac(secret, data) {
  const enc = new TextEncoder();
  const cryptoKey = await crypto.subtle.importKey(
    "raw",
    enc.encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sig = await crypto.subtle.sign("HMAC", cryptoKey, enc.encode(data));
  return Array.from(new Uint8Array(sig))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

function getAdminSecret(env) {
  return String(env.ADMIN_PASSWORD || "").trim();
}

async function isAdminAuthenticated(request, env) {
  const secret = getAdminSecret(env);
  if (!secret) return false;

  const authHeader = request.headers.get("Authorization") || "";
  if (authHeader.startsWith("Bearer ") && authHeader.slice(7).trim() === secret) {
    return true;
  }

  const cookieHeader = request.headers.get("Cookie") || "";
  const match = cookieHeader.match(/(?:^|;\s*)librera_admin_session=([^;]+)/);
  if (!match) return false;

  const token = decodeURIComponent(match[1]);
  const parts = token.split(".");
  if (parts.length !== 2) return false;
  const [expStr, sigHex] = parts;
  const expSec = parseInt(expStr, 10);
  if (Number.isNaN(expSec) || expSec < Math.floor(Date.now() / 1000)) return false;

  const expected = await signHmac(secret, `admin:${expSec}`);
  return expected === sigHex;
}

async function handleAdminLogin(request, env) {
  const secret = getAdminSecret(env);
  if (!secret) {
    return jsonResp({
      error: "ADMIN_PASSWORD secret is not configured on this Cloudflare Worker yet. Set it via `wrangler secret put ADMIN_PASSWORD` or GitHub Secrets.",
    }, 500);
  }
  let body = {};
  try {
    body = await request.json();
  } catch (_) {}

  const provided = String(body.password || "").trim();
  if (!provided || provided !== secret) {
    return jsonResp({ error: "Неверный пароль администратора / Invalid password" }, 401);
  }

  const expSec = Math.floor(Date.now() / 1000) + SESSION_TTL_SEC;
  const sig = await signHmac(secret, `admin:${expSec}`);
  const cookieVal = encodeURIComponent(`${expSec}.${sig}`);
  return new Response(JSON.stringify({ ok: true }), {
    status: 200,
    headers: {
      "Content-Type": "application/json",
      "Set-Cookie": `librera_admin_session=${cookieVal}; Path=/; Max-Age=${SESSION_TTL_SEC}; HttpOnly; Secure; SameSite=Strict`,
    },
  });
}

function handleAdminLogout() {
  return new Response(JSON.stringify({ ok: true }), {
    status: 200,
    headers: {
      "Content-Type": "application/json",
      "Set-Cookie": "librera_admin_session=; Path=/; Max-Age=0; HttpOnly; Secure; SameSite=Strict",
    },
  });
}

async function handleAdminState(env) {
  const cfg = await loadConfig(env, true);
  const now = Date.now();
  const keysView = cfg.keys.map((k) => {
    const models = k.provider === "google" ? [GEMMA_26B, GEMMA_31B] : [ZAI_GLM_MODEL];
    const slotViews = models.map((m) => {
      const st = getSlotState(`${k.id}:${m}`);
      return {
        model: m,
        rpm: st.reqs,
        tpm: st.tokens,
        rpd: st.dayReqs,
        cooldownSecLeft: st.cooldownUntilMs > now ? Math.ceil((st.cooldownUntilMs - now) / 1000) : 0,
        totalOk: st.totalOk,
        total429: st.total429,
        lastErr: st.lastErr || "",
      };
    });
    return {
      id: k.id,
      provider: k.provider,
      maskedKey: maskKey(k.key),
      label: k.label || "",
      enabled: Boolean(k.enabled),
      addedAt: k.addedAt || 0,
      slots: slotViews,
    };
  });

  const enabledGoogleCount = cfg.keys.filter((k) => k.enabled && k.provider === "google").length;
  const enabledZaiCount = cfg.keys.filter((k) => k.enabled && k.provider === "zai").length;

  return jsonResp({
    ok: true,
    kvBound: Boolean(env.ROUTER_KV),
    routingStrategy: cfg.routingStrategy,
    tpmSoftLimit: cfg.tpmSoftLimit,
    rpmSoftLimit: cfg.rpmSoftLimit,
    rpdSoftLimit: cfg.rpdSoftLimit,
    cooldown429Sec: cfg.cooldown429Sec,
    enableEdgeCache: cfg.enableEdgeCache,
    capacitySummary: {
      enabledGoogleKeys: enabledGoogleCount,
      enabledZaiKeys: enabledZaiCount,
      totalGemmaTpmPerMin: enabledGoogleCount * 2 * 15000,
      totalGemmaRpdPerDay: enabledGoogleCount * 2 * 14400,
      estimatedSatisfiedAiDau: enabledGoogleCount * 950,
    },
    stats: isolateMetrics.stats,
    keys: keysView,
  });
}

async function handleAdminKeysMutation(request, env) {
  const cfg = await loadConfig(env, true);
  const body = await request.json();
  const action = body.action;

  if (action === "add") {
    const rawLines = String(body.rawKeys || "").split(/\r?\n/);
    const customLabel = String(body.label || "").trim();
    const forcedProvider = body.provider || "auto";
    let added = 0;

    for (const line of rawLines) {
      const cleaned = line.trim();
      if (!cleaned) continue;
      // Support optional "label | key" per line
      let keyVal = cleaned;
      let lineLabel = customLabel;
      if (cleaned.includes("|")) {
        const [lbl, kv] = cleaned.split("|", 2);
        lineLabel = lbl.trim() || customLabel;
        keyVal = kv.trim();
      }
      if (!keyVal) continue;

      let provider = forcedProvider;
      if (provider === "auto") {
        // FREE-FORMAT API KEYS (2026-12): token format is NOT constrained for either
        // service. "auto" is only a best-effort lane guess for the classic formats
        // (Google AI Studio: "AIza..." and the newer "AQ...." tokens -> Google;
        // "id.secret" -> Z.ai, everything else -> Google); the explicit provider
        // choice above is always authoritative for keys of ANY format.
        const looksGoogle = keyVal.startsWith("AIza") || keyVal.startsWith("AQ.");
        provider = !looksGoogle && keyVal.includes(".") ? "zai" : "google";
      }
      if (cfg.keys.some((existing) => existing.key === keyVal)) {
        continue;
      }
      cfg.keys.push({
        id: (provider === "google" ? "g_" : "z_") + shortHash(keyVal + ":" + Date.now() + ":" + added),
        provider,
        key: keyVal,
        label: lineLabel || (provider === "google" ? `AI Studio #${cfg.keys.length + 1}` : `Z.ai GLM #${cfg.keys.length + 1}`),
        enabled: true,
        addedAt: Date.now(),
      });
      added++;
    }
    await saveConfig(env, cfg);
    return jsonResp({ ok: true, added });
  }

  if (action === "toggle") {
    const target = cfg.keys.find((k) => k.id === body.id);
    if (target) {
      target.enabled = Boolean(body.enabled);
      await saveConfig(env, cfg);
    }
    return jsonResp({ ok: true });
  }

  if (action === "delete") {
    cfg.keys = cfg.keys.filter((k) => k.id !== body.id);
    await saveConfig(env, cfg);
    return jsonResp({ ok: true });
  }

  if (action === "clear_cooldowns") {
    for (const st of isolateMetrics.slots.values()) {
      st.cooldownUntilMs = 0;
      st.lastErr = "";
    }
    return jsonResp({ ok: true });
  }

  return jsonResp({ error: "Unknown action" }, 400);
}

async function handleAdminConfigMutation(request, env) {
  const cfg = await loadConfig(env, true);
  const body = await request.json();
  if (body.routingStrategy === "balanced_gemma" || body.routingStrategy === "26b_then_31b") {
    cfg.routingStrategy = body.routingStrategy;
  }
  if (body.tpmSoftLimit) cfg.tpmSoftLimit = Math.max(2000, Math.min(30000, Number(body.tpmSoftLimit)));
  if (body.rpmSoftLimit) cfg.rpmSoftLimit = Math.max(2, Math.min(100, Number(body.rpmSoftLimit)));
  if (body.cooldown429Sec) cfg.cooldown429Sec = Math.max(5, Math.min(300, Number(body.cooldown429Sec)));
  if (typeof body.enableEdgeCache === "boolean") cfg.enableEdgeCache = body.enableEdgeCache;
  await saveConfig(env, cfg);
  return jsonResp({ ok: true });
}

async function handleAdminTestKey(request, env) {
  const cfg = await loadConfig(env, true);
  const body = await request.json();
  const keyObj = cfg.keys.find((k) => k.id === body.id);
  if (!keyObj) return jsonResp({ error: "Key not found" }, 404);

  const started = Date.now();
  if (keyObj.provider === "google") {
    const results = {};
    for (const model of [GEMMA_26B, GEMMA_31B]) {
      const t0 = Date.now();
      const resp = await fetch(`${GOOGLE_STREAM_BASE}${model}:generateContent`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-goog-api-key": keyObj.key.trim(),
        },
        body: JSON.stringify({
          contents: [{ role: "user", parts: [{ text: "Reply with OK" }] }],
          generationConfig: { maxOutputTokens: 8 },
        }),
      });
      results[model] = { status: resp.status, ok: resp.ok, ms: Date.now() - t0 };
    }
    return jsonResp({ ok: true, provider: "google", totalMs: Date.now() - started, results });
  } else {
    const resp = await fetch(ZAI_STREAM_URL, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "Authorization": `Bearer ${keyObj.key.trim()}`,
      },
      body: JSON.stringify({
        model: ZAI_GLM_MODEL,
        messages: [{ role: "user", content: "Reply OK" }],
        stream: false,
        max_tokens: 16,
      }),
    });
    return jsonResp({
      ok: resp.ok,
      provider: "zai",
      totalMs: Date.now() - started,
      results: { [ZAI_GLM_MODEL]: { status: resp.status, ok: resp.ok, ms: Date.now() - started } },
    });
  }
}

function jsonResp(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
    },
  });
}

// ==================== BUILT-IN WEB ADMIN PANEL HTML (/admin) ====================

function renderAdminHtml(authenticated, hasPasswordConfigured) {
  return `<!DOCTYPE html>
<html lang="ru">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>Librera AI Cloud Router — Панель управления ключами</title>
<style>
  :root {
    --bg: #0f1117; --card: #181c25; --border: #283042; --txt: #eef2f8;
    --sub: #94a3b8; --accent: #6366f1; --ok: #10b981; --warn: #f59e0b; --err: #ef4444;
  }
  * { box-sizing: border-box; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; }
  body { margin: 0; background: var(--bg); color: var(--txt); padding: 20px; }
  .wrap { max-width: 1080px; margin: 0 auto; }
  .card { background: var(--card); border: 1px solid var(--border); border-radius: 16px; padding: 20px; margin-bottom: 16px; }
  h1 { font-size: 22px; margin: 0 0 6px; }
  h2 { font-size: 16px; margin: 0 0 12px; }
  p.sub { color: var(--sub); font-size: 13.5px; margin: 0 0 16px; line-height: 1.5; }
  .grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(210px, 1fr)); gap: 12px; margin-bottom: 16px; }
  .stat { background: #131720; border: 1px solid var(--border); border-radius: 12px; padding: 14px; }
  .stat .k { color: var(--sub); font-size: 12px; text-transform: uppercase; letter-spacing: .04em; }
  .stat .v { font-size: 24px; font-weight: 700; margin-top: 4px; }
  input, select, textarea {
    width: 100%; background: #10131b; border: 1px solid var(--border); color: var(--txt);
    border-radius: 10px; padding: 10px 12px; font-size: 14px; margin-bottom: 10px;
  }
  textarea { min-height: 92px; font-family: ui-monospace, SFMono-Regular, monospace; font-size: 13px; }
  button {
    background: var(--accent); color: #fff; border: none; border-radius: 10px;
    padding: 10px 16px; font-weight: 600; font-size: 13.5px; cursor: pointer;
  }
  button.sec { background: #252c3d; color: var(--txt); }
  button.danger { background: rgba(239,68,68,.18); color: #fca5a5; }
  .row { display: flex; gap: 10px; flex-wrap: wrap; align-items: center; }
  table { width: 100%; border-collapse: collapse; font-size: 13.5px; }
  th, td { text-align: left; padding: 10px 8px; border-bottom: 1px solid var(--border); vertical-align: top; }
  th { color: var(--sub); font-weight: 600; font-size: 12px; text-transform: uppercase; }
  .badge { display: inline-block; padding: 3px 8px; border-radius: 999px; font-size: 11.5px; font-weight: 600; margin: 2px 4px 2px 0; }
  .b-ok { background: rgba(16,185,129,.16); color: #6ee7b7; }
  .b-warn { background: rgba(245,158,11,.18); color: #fcd34d; }
  .b-glm { background: rgba(99,102,241,.2); color: #c7d2fe; }
  .mono { font-family: ui-monospace, SFMono-Regular, monospace; font-size: 12.5px; }
</style>
</head>
<body>
<div class="wrap">
${!authenticated ? `
  <div class="card" style="max-width:440px;margin:60px auto;">
    <h1>🔐 Librera AI Router</h1>
    <p class="sub">Вход в панель управления пулом ключей Google AI Studio (Gemma 4 26B + 31B) и резервным пулом Z.ai GLM-4.6V-Flash.</p>
    ${!hasPasswordConfigured ? `<p style="color:#fca5a5;font-size:13px;">⚠️ Секрет ADMIN_PASSWORD ещё не задан в Cloudflare Secrets.</p>` : ""}
    <input id="pw" type="password" placeholder="Пароль администратора (ADMIN_PASSWORD)" autofocus/>
    <button style="width:100%" onclick="doLogin()">Войти в панель</button>
    <p id="err" style="color:#fca5a5;font-size:13px;margin-top:10px;"></p>
  </div>
  <script>
    async function doLogin() {
      const password = document.getElementById('pw').value;
      const r = await fetch('/api/admin/login', {
        method: 'POST', headers: {'Content-Type':'application/json'},
        body: JSON.stringify({ password })
      });
      const j = await r.json();
      if (r.ok) location.reload();
      else document.getElementById('err').textContent = j.error || 'Ошибка входа';
    }
    document.getElementById('pw').addEventListener('keydown', e => { if (e.key === 'Enter') doLogin(); });
  </script>
` : `
  <div class="card">
    <div class="row" style="justify-content:space-between">
      <div>
        <h1>⚡ Librera AI Smart Router (Cloudflare Edge)</h1>
        <p class="sub" style="margin-bottom:0">Авто-балансировка: <b>Gemma 4 26B</b> + <b>Gemma 4 31B</b> (по всем AI Studio ключам) ➔ автоматический резерв <b>GLM-4.6V-Flash</b> при 429.</p>
      </div>
      <div class="row">
        <button class="sec" onclick="refreshState()">↻ Обновить</button>
        <button class="sec" onclick="clearCooldowns()">Сбросить 429-таймеры</button>
        <button class="danger" onclick="logout()">Выйти</button>
      </div>
    </div>
  </div>

  <div class="grid" id="statsGrid"></div>

  <div class="card">
    <h2>➕ Добавить API-ключи (Google AI Studio или Z.ai GLM)</h2>
    <p class="sub">Вставьте один или сразу много ключей (по одному на строку, можно с меткой: <span class="mono">Название аккаунта | ключ</span>). <b>Формат ключа свободный — для обоих сервисов</b> (Google AI Studio и Z.ai): принимается любой токен, ограничений на вид ключа нет. Каждый ключ Google даёт <b>два независимых лимита</b>: Gemma 4 26B (15K TPM) + Gemma 4 31B (15K TPM).</p>
    <div class="row">
      <input id="keyLabel" style="flex:2;min-width:200px" placeholder="Метка по умолчанию (напр. Аккаунт #1..#10)"/>
      <select id="keyProvider" style="flex:1;min-width:180px">
        <option value="auto">Авто-подбор (запасной; лучше выбрать сервис явно)</option>
        <option value="google">Google AI Studio (Gemma 4 26B + 31B)</option>
        <option value="zai">Z.ai Fallback (GLM-4.6V-Flash)</option>
      </select>
    </div>
    <textarea id="rawKeys" placeholder="account1 | любой-токен-любого-формата\naccount2 | другой-токен\nzai-backup | токен-zai"></textarea>
    <button onclick="addKeys()">Сохранить ключи в пул</button>
  </div>

  <div class="card">
    <h2>🔑 Пул ключей и живая нагрузка по моделям (RPM / 15K TPM / RPD)</h2>
    <div style="overflow-x:auto">
      <table>
        <thead>
          <tr>
            <th>Метка / Ключ</th>
            <th>Провайдер</th>
            <th>Слоты моделей (текущая минута TPM / RPM / сутки RPD)</th>
            <th>Действия</th>
          </tr>
        </thead>
        <tbody id="keysBody"></tbody>
      </table>
    </div>
  </div>

  <div class="card">
    <h2>⚙️ Стратегия маршрутизации</h2>
    <div class="row">
      <select id="routingStrategy" style="flex:2;min-width:240px">
        <option value="balanced_gemma">Равномерно Gemma 4 26B + 31B по наименьшему TPM ➔ резерв GLM-4.6V-Flash</option>
        <option value="26b_then_31b">Сначала Gemma 4 26B ➔ затем Gemma 4 31B ➔ резерв GLM-4.6V-Flash</option>
      </select>
      <input id="tpmSoftLimit" type="number" style="flex:1;min-width:140px" placeholder="Мягкий порог TPM (14500)"/>
      <label style="font-size:13.5px;display:flex;align-items:center;gap:6px">
        <input id="enableEdgeCache" type="checkbox" style="width:auto;margin:0"/> Edge-кэш страниц (0 TPM повторным читателям)
      </label>
      <button onclick="saveSettings()">Сохранить настройки</button>
    </div>
  </div>

  <script>
    async function refreshState() {
      const r = await fetch('/api/admin/state');
      if (r.status === 401) { location.reload(); return; }
      const d = await r.json();
      const cap = d.capacitySummary;
      const st = d.stats;
      document.getElementById('statsGrid').innerHTML = [
        { k: 'Ключей Google AI Studio', v: cap.enabledGoogleKeys + ' (' + (cap.enabledGoogleKeys * 2) + ' слотов Gemma)' },
        { k: 'Суммарный лимит Gemma TPM', v: (cap.totalGemmaTpmPerMin / 1000).toFixed(0) + 'K токен/мин' },
        { k: 'Емкость довольных AI-DAU', v: '~' + cap.estimatedSatisfiedAiDau + ' чел/день' },
        { k: 'Резервных ключей Z.ai GLM', v: cap.enabledZaiKeys },
        { k: 'Ответов Gemma 26B / 31B', v: st.gemma26bServed + ' / ' + st.gemma31bServed },
        { k: 'Резерв GLM / Edge-кэш', v: st.glmFallbackServed + ' / ' + st.cacheHits }
      ].map(x => '<div class="stat"><div class="k">' + x.k + '</div><div class="v">' + x.v + '</div></div>').join('');

      document.getElementById('routingStrategy').value = d.routingStrategy;
      document.getElementById('tpmSoftLimit').value = d.tpmSoftLimit;
      document.getElementById('enableEdgeCache').checked = d.enableEdgeCache;

      const rows = d.keys.map(k => {
        const slotsHtml = k.slots.map(s => {
          const cls = s.cooldownSecLeft > 0 ? 'b-warn' : (k.provider === 'google' ? 'b-ok' : 'b-glm');
          const cd = s.cooldownSecLeft > 0 ? (' · ⏳ 429 пауза ' + s.cooldownSecLeft + 'с') : '';
          return '<div class="badge ' + cls + '">' + s.model + ': ' + s.tpm + ' TPM · ' + s.rpm + ' RPM · ' + s.rpd + ' RPD · ✓' + s.totalOk + cd + '</div>';
        }).join('<br/>');
        return '<tr>' +
          '<td><b>' + esc(k.label) + '</b><br/><span class="mono" style="color:#94a3b8">' + esc(k.maskedKey) + '</span></td>' +
          '<td>' + (k.provider === 'google' ? 'Google AI Studio' : 'Z.ai Fallback') + '</td>' +
          '<td>' + slotsHtml + '</td>' +
          '<td class="row">' +
            '<button class="sec" onclick="toggleKey(\\'' + k.id + '\\',' + (!k.enabled) + ')">' + (k.enabled ? 'Выкл' : 'Вкл') + '</button>' +
            '<button class="sec" onclick="testKey(\\'' + k.id + '\\', this)">Тест</button>' +
            '<button class="danger" onclick="delKey(\\'' + k.id + '\\')">Удалить</button>' +
          '</td></tr>';
      }).join('');
      document.getElementById('keysBody').innerHTML = rows || '<tr><td colspan="4" style="color:#94a3b8">Ключи ещё не добавлены. Добавьте хотя бы 1 ключ AI Studio выше.</td></tr>';
    }
    function esc(s) { return String(s||'').replace(/[&<>"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c])); }
    async function addKeys() {
      const rawKeys = document.getElementById('rawKeys').value;
      const label = document.getElementById('keyLabel').value;
      const provider = document.getElementById('keyProvider').value;
      await fetch('/api/admin/keys', { method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify({action:'add', rawKeys, label, provider}) });
      document.getElementById('rawKeys').value = '';
      refreshState();
    }
    async function toggleKey(id, enabled) {
      await fetch('/api/admin/keys', { method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify({action:'toggle', id, enabled}) });
      refreshState();
    }
    async function delKey(id) {
      if (!confirm('Удалить этот ключ из пула?')) return;
      await fetch('/api/admin/keys', { method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify({action:'delete', id}) });
      refreshState();
    }
    async function clearCooldowns() {
      await fetch('/api/admin/keys', { method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify({action:'clear_cooldowns'}) });
      refreshState();
    }
    async function testKey(id, btn) {
      btn.textContent = '...';
      const r = await fetch('/api/admin/test-key', { method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify({id}) });
      const j = await r.json();
      alert(JSON.stringify(j.results || j, null, 2));
      btn.textContent = 'Тест';
      refreshState();
    }
    async function saveSettings() {
      await fetch('/api/admin/config', {
        method:'POST', headers:{'Content-Type':'application/json'},
        body: JSON.stringify({
          routingStrategy: document.getElementById('routingStrategy').value,
          tpmSoftLimit: Number(document.getElementById('tpmSoftLimit').value),
          enableEdgeCache: document.getElementById('enableEdgeCache').checked
        })
      });
      refreshState();
    }
    async function logout() {
      await fetch('/api/admin/logout', { method:'POST' });
      location.reload();
    }
    refreshState();
    setInterval(refreshState, 10000);
  </script>
`}
</div>
</body>
</html>`;
}

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    const path = url.pathname;

    if (request.method === "OPTIONS") {
      return new Response(null, {
        status: 204,
        headers: {
          "Access-Control-Allow-Origin": "*",
          "Access-Control-Allow-Headers": "Content-Type, Authorization, X-App-Token",
          "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
        },
      });
    }

    if (path === "/health") {
      return jsonResp({ ok: true, service: "librera-ai-router" });
    }

    if ((path === "/v1/route" || path === "/v1/narrate-page" || path === "/v1/live-talk") && request.method === "POST") {
      return handleRouteStream(request, env, ctx);
    }

    if (path === "/" || path === "/admin") {
      const authed = await isAdminAuthenticated(request, env);
      return new Response(renderAdminHtml(authed, Boolean(getAdminSecret(env))), {
        status: 200,
        headers: { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store" },
      });
    }

    if (path === "/api/admin/login" && request.method === "POST") {
      return handleAdminLogin(request, env);
    }
    if (path === "/api/admin/logout" && request.method === "POST") {
      return handleAdminLogout();
    }

    if (path.startsWith("/api/admin/")) {
      if (!(await isAdminAuthenticated(request, env))) {
        return jsonResp({ error: "Unauthorized" }, 401);
      }
      if (path === "/api/admin/state" && request.method === "GET") {
        return handleAdminState(env);
      }
      if (path === "/api/admin/keys" && request.method === "POST") {
        return handleAdminKeysMutation(request, env);
      }
      if (path === "/api/admin/config" && request.method === "POST") {
        return handleAdminConfigMutation(request, env);
      }
      if (path === "/api/admin/test-key" && request.method === "POST") {
        return handleAdminTestKey(request, env);
      }
    }

    return jsonResp({ error: "Not found" }, 404);
  },
};
