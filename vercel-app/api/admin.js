import { CLOUDFLARE_WORKER_SCRIPT } from "./_cf_worker_source.js";
import {
  GEMMA_26B,
  GEMMA_31B,
  GITHUB_OTA_URL,
  GOOGLE_STREAM_BASE,
  ZAI_GLM_MODEL,
  ZAI_STREAM_URL,
  decryptLbr1ToPool,
  edgeState,
  encryptPoolToLbr1,
  getAdminCredentials,
  getEnv,
  issueAdminToken,
  jsonResponse,
  loadActivePool,
  verifyAdminRequest,
  writePoolToCloudflareKv
} from "./_shared.js";

export const config = { runtime: "edge" };

function maskKey(k) {
  if (!k || k.length <= 12) return "***";
  return k.slice(0, 7) + "…" + k.slice(-5);
}

async function formatStateForClient(pool) {
  const disabled = pool.disabledKeys || [];
  const activeGoogle = (pool.googleKeys || []).filter((k) => !disabled.includes(k)).length;
  const activeZai = (pool.zaiKeys || []).filter((k) => !disabled.includes(k)).length;
  const lbr1 = await encryptPoolToLbr1(pool);

  return {
    updatedAt: pool.updatedAt || new Date().toISOString(),
    routingStrategy: pool.routingStrategy || "26b_then_31b",
    cfWorkerUrl: pool.cfWorkerUrl || "",
    persistenceSource: pool.persistenceSource || "edge",
    cfAutoConnected: Boolean(edgeState.cfBinding || getEnv("CLOUDFLARE_API_TOKEN")),
    totalGemmaTpm: activeGoogle * 30000,
    activeGoogleCount: activeGoogle,
    activeZaiCount: activeZai,
    stats: edgeState.stats,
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

async function persistPoolEverywhere(pool, optionalGhToken = "") {
  pool.updatedAt = new Date().toISOString();
  edgeState.pool = pool;
  edgeState.poolLoadedAt = Date.now();

  const syncedTargets = ["vercel-edge"];

  // 1. Sync to Cloudflare KV if bound
  const cfBind = edgeState.cfBinding || (getEnv("CLOUDFLARE_API_TOKEN") && getEnv("CLOUDFLARE_ACCOUNT_ID") && getEnv("CLOUDFLARE_KV_NAMESPACE_ID")
    ? {
        apiToken: getEnv("CLOUDFLARE_API_TOKEN"),
        accountId: getEnv("CLOUDFLARE_ACCOUNT_ID"),
        kvNamespaceId: getEnv("CLOUDFLARE_KV_NAMESPACE_ID"),
        workerUrl: pool.cfWorkerUrl || getEnv("CF_WORKER_URL")
      }
    : null);
  if (cfBind) {
    const ok = await writePoolToCloudflareKv(cfBind, pool);
    if (ok) {
      pool.persistenceSource = "cloudflare-kv";
      syncedTargets.push("cloudflare-kv");
    }
  }

  // 2. Sync to GitHub Release `librera-ai-config` if token available
  const ghTok = (optionalGhToken || getEnv("GITHUB_WRITE_TOKEN")).trim();
  if (ghTok) {
    try {
      const lbr = await encryptPoolToLbr1(pool);
      const headers = {
        Accept: "application/vnd.github+json",
        Authorization: `Bearer ${ghTok}`,
        "Content-Type": "application/json",
        "User-Agent": "librera-vercel-admin"
      };
      const gr = await fetch(GITHUB_OTA_URL, { headers });
      if (gr.ok) {
        const rel = await gr.json();
        const pr = await fetch(`https://api.github.com/repos/FreedoomForm/LibreraReader/releases/${rel.id}`, {
          method: "PATCH",
          headers,
          body: JSON.stringify({ name: "Librera Encrypted Smart AI Pool (OTA)", body: lbr })
        });
        if (pr.ok) syncedTargets.push("github-ota");
      }
    } catch {}
  }

  return syncedTargets;
}

async function deployCloudflareWorkerAutomatic({ apiToken, accountIdInput, workerNameInput }) {
  const token = String(apiToken || "").trim();
  if (!token) throw new Error("Введите Cloudflare API Token");

  const cfHeaders = {
    Authorization: `Bearer ${token}`,
    "Content-Type": "application/json"
  };

  // 1. Auto-discover Cloudflare Account ID
  let accountId = String(accountIdInput || "").trim();
  if (!accountId) {
    const accResp = await fetch("https://api.cloudflare.com/client/v4/accounts?page=1&per_page=5", {
      headers: cfHeaders
    });
    const accJson = await accResp.json();
    if (!accResp.ok || !accJson.success || !Array.isArray(accJson.result) || accJson.result.length === 0) {
      const msg = accJson?.errors?.[0]?.message || `HTTP ${accResp.status}`;
      throw new Error(`Не удалось получить аккаунт Cloudflare: ${msg}. Создайте токен по шаблону «Edit Cloudflare Workers» с правом Account Settings Read / Workers KV Edit.`);
    }
    accountId = accJson.result[0].id;
  }

  // 2. Ensure workers.dev subdomain exists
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

  // 3. Find or create ROUTER_KV namespace
  let kvNamespaceId = "";
  const kvListResp = await fetch(
    `https://api.cloudflare.com/client/v4/accounts/${accountId}/storage/kv/namespaces?per_page=100`,
    { headers: cfHeaders }
  );
  if (kvListResp.ok) {
    const kvListJson = await kvListResp.json();
    const found = (kvListJson.result || []).find((ns) => String(ns.title || "").includes("ROUTER_KV"));
    if (found) kvNamespaceId = found.id;
  }
  if (!kvNamespaceId) {
    const kvCreateResp = await fetch(
      `https://api.cloudflare.com/client/v4/accounts/${accountId}/storage/kv/namespaces`,
      {
        method: "POST",
        headers: cfHeaders,
        body: JSON.stringify({ title: "librera-ai-router-ROUTER_KV" })
      }
    );
    const kvCreateJson = await kvCreateResp.json();
    if (!kvCreateResp.ok || !kvCreateJson?.result?.id) {
      const msg = kvCreateJson?.errors?.[0]?.message || `HTTP ${kvCreateResp.status}`;
      throw new Error(`Не удалось создать KV хранилище ROUTER_KV: ${msg}`);
    }
    kvNamespaceId = kvCreateJson.result.id;
  }

  // 4. Upload ES Module Worker `librera-ai-router`
  const scriptName = (String(workerNameInput || "librera-ai-router").trim() || "librera-ai-router")
    .toLowerCase()
    .replace(/[^a-z0-9-]/g, "-");
  const { password: adminPassword } = getAdminCredentials();

  const metadata = {
    main_module: "index.js",
    compatibility_date: "2024-11-01",
    bindings: [
      { type: "kv_namespace", name: "ROUTER_KV", namespace_id: kvNamespaceId },
      { type: "plain_text", name: "ADMIN_PASSWORD", text: adminPassword }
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
    const msg = uploadJson?.errors?.[0]?.message || `HTTP ${uploadResp.status}`;
    throw new Error(`Ошибка загрузки скрипта Cloudflare Worker: ${msg}`);
  }

  // 5. Enable `<scriptName>.<subdomain>.workers.dev` route
  await fetch(
    `https://api.cloudflare.com/client/v4/accounts/${accountId}/workers/scripts/${scriptName}/subdomain`,
    {
      method: "POST",
      headers: cfHeaders,
      body: JSON.stringify({ enabled: true })
    }
  );

  const workerUrl = subdomain
    ? `https://${scriptName}.${subdomain}.workers.dev`
    : "";

  // 6. Save binding & push current key pool into Cloudflare KV
  const pool = await loadActivePool(false);
  if (workerUrl) pool.cfWorkerUrl = workerUrl;
  edgeState.cfBinding = {
    apiToken: token,
    accountId,
    kvNamespaceId,
    workerUrl
  };
  await writePoolToCloudflareKv(edgeState.cfBinding, pool);
  pool.persistenceSource = "cloudflare-kv";
  edgeState.pool = pool;
  edgeState.poolLoadedAt = Date.now();

  return {
    accountId,
    kvNamespaceId,
    scriptName,
    workerUrl
  };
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

  // Public Login Action
  if (action === "login") {
    const { username, password } = getAdminCredentials();
    if (String(body.username || "").trim() === username && String(body.password || "") === password) {
      const token = await issueAdminToken(username);
      const pool = await loadActivePool(false);
      // Hydrate from browser backup if newer than cold-start default
      if (body.clientSnapshot) {
        const clientPool = await decryptLbr1ToPool(body.clientSnapshot);
        if (clientPool && (!pool.updatedAt || new Date(clientPool.updatedAt) > new Date(pool.updatedAt))) {
          Object.assign(pool, clientPool);
          edgeState.pool = pool;
        }
      }
      return jsonResponse(
        { ok: true, token, state: await formatStateForClient(pool) },
        200,
        { "Set-Cookie": `librera_session=${encodeURIComponent(token)}; Path=/; Max-Age=2592000; SameSite=Lax; HttpOnly` }
      );
    }
    return jsonResponse({ error: "Неверный логин или пароль администратора" }, 401);
  }

  // All remaining actions require admin session
  if (!(await verifyAdminRequest(request))) {
    return jsonResponse({ error: "Сессия истекла — войдите заново" }, 401);
  }

  const pool = await loadActivePool(body.force === true);
  if (body.clientSnapshot && pool.persistenceSource !== "cloudflare-kv") {
    const clientPool = await decryptLbr1ToPool(body.clientSnapshot);
    if (clientPool && (!pool.updatedAt || new Date(clientPool.updatedAt) > new Date(pool.updatedAt))) {
      Object.assign(pool, clientPool);
      edgeState.pool = pool;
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
      if (provider === "google" && !k.startsWith("AIza")) {
        return jsonResponse({ error: `Ключ "${k.slice(0, 10)}..." должен начинаться с AIza` }, 400);
      }
      if (provider === "zai" && k.startsWith("AIza")) {
        return jsonResponse({ error: "Ключи AIza добавляйте в секцию Google AI Studio" }, 400);
      }
      const arr = provider === "google" ? pool.googleKeys : pool.zaiKeys;
      if (!arr.includes(k)) {
        arr.push(k);
        added++;
      }
      pool.disabledKeys = (pool.disabledKeys || []).filter((x) => x !== k);
    }
    const syncedTargets = await persistPoolEverywhere(pool, body.ghToken);
    return jsonResponse({ ok: true, added, syncedTargets, state: await formatStateForClient(pool) });
  }

  if (action === "toggle_key") {
    const key = String(body.key || "");
    const enable = Boolean(body.enabled);
    pool.disabledKeys = pool.disabledKeys || [];
    if (enable) {
      pool.disabledKeys = pool.disabledKeys.filter((x) => x !== key);
    } else if (!pool.disabledKeys.includes(key)) {
      pool.disabledKeys.push(key);
    }
    const syncedTargets = await persistPoolEverywhere(pool, body.ghToken);
    return jsonResponse({ ok: true, syncedTargets, state: await formatStateForClient(pool) });
  }

  if (action === "delete_key") {
    const key = String(body.key || "");
    pool.googleKeys = (pool.googleKeys || []).filter((x) => x !== key);
    pool.zaiKeys = (pool.zaiKeys || []).filter((x) => x !== key);
    pool.disabledKeys = (pool.disabledKeys || []).filter((x) => x !== key);
    const syncedTargets = await persistPoolEverywhere(pool, body.ghToken);
    return jsonResponse({ ok: true, syncedTargets, state: await formatStateForClient(pool) });
  }

  if (action === "update_settings") {
    if (body.routingStrategy) pool.routingStrategy = String(body.routingStrategy);
    if (typeof body.cfWorkerUrl === "string") {
      pool.cfWorkerUrl = body.cfWorkerUrl.trim().replace(/\/+$/, "");
    }
    const syncedTargets = await persistPoolEverywhere(pool, body.ghToken);
    return jsonResponse({ ok: true, syncedTargets, state: await formatStateForClient(pool) });
  }

  if (action === "test_keys") {
    const results = {};
    for (const gk of pool.googleKeys || []) {
      const t0 = Date.now();
      try {
        const r26 = await fetch(`${GOOGLE_STREAM_BASE}${GEMMA_26B}?key=${encodeURIComponent(gk)}`);
        const r31 = await fetch(`${GOOGLE_STREAM_BASE}${GEMMA_31B}?key=${encodeURIComponent(gk)}`);
        const ms = Date.now() - t0;
        results[gk] = {
          ok: r26.ok && r31.ok,
          ms,
          label: r26.ok && r31.ok ? `26B + 31B OK (${ms} мс)` : `HTTP ${r26.status}/${r31.status}`
        };
      } catch (e) {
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
          label: rz.ok ? `GLM-4.6V-Flash OK (${ms} мс)` : rz.status === 429 ? `Квота занята 429 (${ms} мс)` : `HTTP ${rz.status}`
        };
      } catch {
        results[zk] = { ok: false, ms: Date.now() - t0, label: "Ошибка сети" };
      }
    }
    return jsonResponse({ ok: true, results });
  }

  if (action === "cf_deploy") {
    try {
      const deployed = await deployCloudflareWorkerAutomatic({
        apiToken: body.cloudflareApiToken,
        accountIdInput: body.cloudflareAccountId,
        workerNameInput: body.workerName || "librera-ai-router"
      });
      return jsonResponse({
        ok: true,
        deployed,
        state: await formatStateForClient(edgeState.pool)
      });
    } catch (e) {
      return jsonResponse({ error: e && e.message ? e.message : String(e) }, 400);
    }
  }

  return jsonResponse({ error: `Unknown action: ${action}` }, 400);
}
