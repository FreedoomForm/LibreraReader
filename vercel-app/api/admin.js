import { CLOUDFLARE_WORKER_SCRIPT } from "./_cf_worker_source.js";
import {
  GEMMA_26B,
  GEMMA_31B,
  GITHUB_OTA_URL,
  GOOGLE_STREAM_BASE,
  ZAI_GLM_MODEL,
  ZAI_STREAM_URL,
  decryptLbr1ToPool,
  encryptPoolToLbr1,
  getAdminCredentials,
  getEnv,
  getLiveSlotsSnapshot,
  issueAdminToken,
  jsonResponse,
  loadActivePool,
  maskKey,
  normalizeTuning,
  routerState,
  verifyAdminRequest,
  googleAuthHeaders,
} from "./_shared.js";

export const config = { runtime: "edge" };

// ==================== OTA PUBLISH (persists pool+tuning to the GitHub release the app reads) ====================
async function publishPoolToOta(pool, uiToken) {
  const token = String(uiToken || getEnv("OTA_GITHUB_TOKEN") || getEnv("GITHUB_TOKEN") || "").trim();
  if (!token) {
    return { ok: false, reason: "no-token" };
  }
  try {
    const H = {
      Authorization: `Bearer ${token}`,
      Accept: "application/vnd.github+json",
      "Content-Type": "application/json",
      "User-Agent": "librera-admin"
    };
    const relResp = await fetch(GITHUB_OTA_URL, { headers: H });
    if (!relResp.ok) return { ok: false, reason: `release lookup HTTP ${relResp.status}` };
    const rel = await relResp.json();
    // NON-DESTRUCTIVE: a server-side settings save must never destroy key material the
    // admin explicitly published into the cloud copy with the site's publish button —
    // carry the already-published keys through this rewrite untouched.
    let preserveKeys = null;
    try {
      const existing = await decryptLbr1ToPool(rel.body || "");
      if (existing && ((existing.googleKeys || []).length || (existing.zaiKeys || []).length)) {
        preserveKeys = existing;
      }
    } catch {}
    const envelope = await encryptPoolToLbr1(pool, preserveKeys);
    const patch = await fetch(`https://api.github.com/repos/FreedoomForm/LibreraReader/releases/${rel.id}`, {
      method: "PATCH",
      headers: H,
      body: JSON.stringify({ body: envelope })
    });
    return patch.ok ? { ok: true } : { ok: false, reason: `patch HTTP ${patch.status}` };
  } catch (e) {
    return { ok: false, reason: e && e.message ? e.message : String(e) };
  }
}

async function formatStateForClient(pool) {
  const disabled = pool.disabledKeys || [];
  const activeGoogle = (pool.googleKeys || []).filter((k) => !disabled.includes(k)).length;
  const activeZai = (pool.zaiKeys || []).filter((k) => !disabled.includes(k)).length;
  const lbr1 = await encryptPoolToLbr1(pool);

  return {
    updatedAt: pool.updatedAt || new Date().toISOString(),
    routingStrategy: pool.routingStrategy || "26b_then_31b",
    pageSystemPrompt: pool.pageSystemPrompt || "",
    cfWorkerUrl: pool.cfWorkerUrl || "",
    tuning: normalizeTuning(pool.tuning),
    totalGemmaTpm: activeGoogle * 30000,
    activeGoogleCount: activeGoogle,
    activeZaiCount: activeZai,
    stats: routerState.stats,
    slots: getLiveSlotsSnapshot(pool),
    lbr1Snapshot: lbr1,
    googleKeys: (pool.googleKeys || []).map((k, idx) => ({
      index: idx,
      id: k,
      masked: maskKey(k),
      enabled: !disabled.includes(k)
    })),
    zaiKeys: (pool.zaiKeys || []).map((k, idx) => ({
      index: idx,
      id: k,
      masked: maskKey(k),
      enabled: !disabled.includes(k)
    }))
  };
}

function savePoolInMemory(pool) {
  pool.updatedAt = new Date().toISOString();
  routerState.pool = pool;
  routerState.poolLoadedAt = Date.now();
}

// Every mutation persists to the OTA release (GitHub) so the app + router pick changes up
// in realtime. Publish requires a GitHub token: env OTA_GITHUB_TOKEN/GITHUB_TOKEN on the
// server, or the admin UI's "OTA token" field (sent as body.ghOtaToken).
async function persistMutation(pool, uiToken) {
  savePoolInMemory(pool);
  return await publishPoolToOta(pool, uiToken);
}

/**
 * Pure KV-Free Cloudflare Worker Deploy:
 * Uploads the stateless rate-limit router directly with active keys in Worker bindings — zero KV needed!
 */
async function deployStatelessCloudflareWorker({ apiToken, accountIdInput, workerNameInput }, pool) {
  const token = String(apiToken || "").trim();
  if (!token) throw new Error("Введите Cloudflare API Token");

  const cfHeaders = {
    Authorization: `Bearer ${token}`,
    "Content-Type": "application/json"
  };

  let accountId = String(accountIdInput || "").trim();
  if (!accountId) {
    const accResp = await fetch("https://api.cloudflare.com/client/v4/accounts?page=1&per_page=5", {
      headers: cfHeaders
    });
    const accJson = await accResp.json();
    if (!accResp.ok || !accJson.success || !Array.isArray(accJson.result) || !accJson.result.length) {
      throw new Error(accJson?.errors?.[0]?.message || `Ошибка чтения аккаунта Cloudflare (${accResp.status})`);
    }
    accountId = accJson.result[0].id;
  }

  let subdomain = "";
  const subResp = await fetch(`https://api.cloudflare.com/client/v4/accounts/${accountId}/workers/subdomain`, {
    headers: cfHeaders
  });
  if (subResp.ok) {
    const subJson = await subResp.json();
    subdomain = subJson?.result?.subdomain || "";
  }
  if (!subdomain) {
    const candidateSub = `librera-${accountId.slice(0, 8).toLowerCase()}`;
    const createSubResp = await fetch(`https://api.cloudflare.com/client/v4/accounts/${accountId}/workers/subdomain`, {
      method: "PUT",
      headers: cfHeaders,
      body: JSON.stringify({ subdomain: candidateSub })
    });
    if (createSubResp.ok) {
      const cj = await createSubResp.json();
      subdomain = cj?.result?.subdomain || candidateSub;
    }
  }

  const scriptName = (String(workerNameInput || "librera-ai-router").trim() || "librera-ai-router")
    .toLowerCase()
    .replace(/[^a-z0-9-]/g, "-");
  const { password: adminPassword } = getAdminCredentials();
  const disabled = pool.disabledKeys || [];
  const activeGoogle = (pool.googleKeys || []).filter((k) => !disabled.includes(k)).join(",");
  const activeZai = (pool.zaiKeys || []).filter((k) => !disabled.includes(k)).join(",");

  const metadata = {
    main_module: "index.js",
    compatibility_date: "2024-11-01",
    bindings: [
      { type: "plain_text", name: "ADMIN_PASSWORD", text: adminPassword },
      { type: "plain_text", name: "DEFAULT_GOOGLE_API_KEYS", text: activeGoogle },
      { type: "plain_text", name: "DEFAULT_ZAI_API_KEYS", text: activeZai }
    ]
  };

  const form = new FormData();
  form.append("metadata", new Blob([JSON.stringify(metadata)], { type: "application/json" }));
  form.append("index.js", new Blob([CLOUDFLARE_WORKER_SCRIPT], { type: "application/javascript+module" }), "index.js");

  const uploadResp = await fetch(
    `https://api.cloudflare.com/client/v4/accounts/${accountId}/workers/scripts/${scriptName}`,
    {
      method: "PUT",
      headers: { Authorization: `Bearer ${token}` },
      body: form
    }
  );
  const uploadJson = await uploadResp.json();
  if (!uploadResp.ok || !uploadJson.success) {
    throw new Error(uploadJson?.errors?.[0]?.message || `Ошибка загрузки Worker (${uploadResp.status})`);
  }

  await fetch(
    `https://api.cloudflare.com/client/v4/accounts/${accountId}/workers/scripts/${scriptName}/subdomain`,
    {
      method: "POST",
      headers: cfHeaders,
      body: JSON.stringify({ enabled: true })
    }
  );

  const workerUrl = subdomain ? `https://${scriptName}.${subdomain}.workers.dev` : "";
  if (workerUrl) {
    pool.cfWorkerUrl = workerUrl;
    savePoolInMemory(pool);
  }
  return { accountId, scriptName, workerUrl };
}

export default async function handler(request) {
  if (request.method === "OPTIONS") return jsonResponse({ ok: true });
  if (request.method !== "POST") return jsonResponse({ error: "Method Not Allowed" }, 405);

  let body;
  try {
    body = await request.json();
  } catch {
    return jsonResponse({ error: "Invalid JSON" }, 400);
  }

  const action = String(body.action || "");

  if (action === "login") {
    const { username, password } = getAdminCredentials();
    if (username && password && String(body.username || "").trim() === username && String(body.password || "") === password) {
      const token = await issueAdminToken(username);
      const pool = await loadActivePool(false);
      if (body.clientSnapshot) {
        const clientPool = await decryptLbr1ToPool(body.clientSnapshot);
        if (clientPool && (!pool.updatedAt || new Date(clientPool.updatedAt) > new Date(pool.updatedAt))) {
          Object.assign(pool, clientPool);
          routerState.pool = pool;
        }
      }
      return jsonResponse(
        { ok: true, token, state: await formatStateForClient(pool) },
        200,
        { "Set-Cookie": `librera_session=${encodeURIComponent(token)}; Path=/; Max-Age=2592000; SameSite=Lax; HttpOnly` }
      );
    }
    return jsonResponse({ error: "Неверный логин или пароль" }, 401);
  }

  if (!(await verifyAdminRequest(request))) {
    return jsonResponse({ error: "Сессия истекла — войдите заново" }, 401);
  }

  const pool = await loadActivePool(false);
  if (body.clientSnapshot) {
    const clientPool = await decryptLbr1ToPool(body.clientSnapshot);
    if (clientPool && (!pool.updatedAt || new Date(clientPool.updatedAt) > new Date(pool.updatedAt))) {
      Object.assign(pool, clientPool);
      routerState.pool = pool;
    }
  }

  if (action === "state") {
    return jsonResponse({ ok: true, state: await formatStateForClient(pool) });
  }

  if (action === "add_keys") {
    const provider = body.provider === "zai" ? "zai" : "google";
    const lines = String(body.keys || "")
      .split(/[\r\n,;]+/)
      .map((s) => s.trim())
      .filter(Boolean);
    if (!lines.length) return jsonResponse({ error: "Введите хотя бы один API-ключ" }, 400);

    let added = 0;
    for (const k of lines) {
      // FREE-FORMAT API KEYS (2026-12): the token format is NOT constrained for either
      // provider — any non-empty string is accepted into the explicitly chosen list.
      // The provider always comes from the admin's explicit choice, never from key shape.
      const arr = provider === "google" ? pool.googleKeys : pool.zaiKeys;
      if (!arr.includes(k)) {
        arr.push(k);
        added++;
      }
      pool.disabledKeys = (pool.disabledKeys || []).filter((x) => x !== k);
    }
    const ota = await persistMutation(pool, body.ghOtaToken);
    return jsonResponse({ ok: true, added, ota, state: await formatStateForClient(pool) });
  }

  if (action === "toggle_key") {
    const key = String(body.key || "");
    const enable = Boolean(body.enabled);
    pool.disabledKeys = pool.disabledKeys || [];
    if (enable) pool.disabledKeys = pool.disabledKeys.filter((x) => x !== key);
    else if (!pool.disabledKeys.includes(key)) pool.disabledKeys.push(key);
    const ota = await persistMutation(pool, body.ghOtaToken);
    return jsonResponse({ ok: true, ota, state: await formatStateForClient(pool) });
  }

  if (action === "delete_key") {
    const key = String(body.key || "");
    pool.googleKeys = (pool.googleKeys || []).filter((x) => x !== key);
    pool.zaiKeys = (pool.zaiKeys || []).filter((x) => x !== key);
    pool.disabledKeys = (pool.disabledKeys || []).filter((x) => x !== key);
    const ota = await persistMutation(pool, body.ghOtaToken);
    return jsonResponse({ ok: true, ota, state: await formatStateForClient(pool) });
  }

  if (action === "update_tuning") {
    pool.tuning = normalizeTuning({ ...(pool.tuning || {}), ...(body.tuning || {}) });
    const ota = await persistMutation(pool, body.ghOtaToken);
    return jsonResponse({ ok: true, ota, tuning: pool.tuning, state: await formatStateForClient(pool) });
  }

  if (action === "publish_ota") {
    const ota = await publishPoolToOta(pool, body.ghOtaToken);
    return jsonResponse({ ok: ota.ok, ota, state: await formatStateForClient(pool) });
  }

  if (action === "update_settings") {
    if (body.routingStrategy) pool.routingStrategy = String(body.routingStrategy);
    if (typeof body.cfWorkerUrl === "string") {
      pool.cfWorkerUrl = body.cfWorkerUrl.trim().replace(/\/+$/, "");
    }
    if (typeof body.pageSystemPrompt === "string") {
      pool.pageSystemPrompt = body.pageSystemPrompt.slice(0, 20000);
    }
    const ota = await persistMutation(pool, body.ghOtaToken);
    return jsonResponse({ ok: true, ota, state: await formatStateForClient(pool) });
  }

  if (action === "test_keys") {
    const results = {};
    for (const gk of pool.googleKeys || []) {
      const t0 = Date.now();
      try {
        const gAuth = googleAuthHeaders(gk);
        const r26 = await fetch(`${GOOGLE_STREAM_BASE}${GEMMA_26B}`, { headers: gAuth });
        const r31 = await fetch(`${GOOGLE_STREAM_BASE}${GEMMA_31B}`, { headers: gAuth });
        const ms = Date.now() - t0;
        results[gk] = {
          ok: r26.ok && r31.ok,
          ms,
          label: r26.ok && r31.ok ? `26B + 31B OK (${ms} мс)` : `HTTP ${r26.status}/${r31.status}`
        };
      } catch {
        results[gk] = { ok: false, ms: Date.now() - t0, label: "Ошибка сети" };
      }
    }
    for (const zk of pool.zaiKeys || []) {
      const t0 = Date.now();
      try {
        const rz = await fetch(ZAI_STREAM_URL, {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "Accept-Language": "en-US,en",
            Authorization: `Bearer ${zk}`
          },
          body: JSON.stringify({
            model: ZAI_GLM_MODEL,
            max_tokens: 4,
            thinking: { type: "disabled" },
            messages: [{ role: "user", content: "ok" }]
          })
        });
        const ms = Date.now() - t0;
        results[zk] = {
          ok: rz.ok || rz.status === 429,
          ms,
          label: rz.ok ? `GLM OK (${ms} мс)` : rz.status === 429 ? `Лимит 429 (${ms} мс)` : `HTTP ${rz.status}`
        };
      } catch {
        results[zk] = { ok: false, ms: Date.now() - t0, label: "Ошибка сети" };
      }
    }
    return jsonResponse({ ok: true, results });
  }

  if (action === "cf_deploy") {
    try {
      const deployed = await deployStatelessCloudflareWorker(
        {
          apiToken: body.cloudflareApiToken,
          accountIdInput: body.cloudflareAccountId,
          workerNameInput: body.workerName || "librera-ai-router"
        },
        pool
      );
      return jsonResponse({ ok: true, deployed, state: await formatStateForClient(pool) });
    } catch (e) {
      return jsonResponse({ error: e && e.message ? e.message : String(e) }, 400);
    }
  }

  return jsonResponse({ error: `Unknown action: ${action}` }, 400);
}
