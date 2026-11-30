import {
  GEMMA_26B,
  GEMMA_31B,
  GOOGLE_STREAM_BASE,
  ZAI_STREAM_URL,
  buildExecutionPlan,
  buildGooglePayload,
  buildZaiPayload,
  edgeState,
  estimateTokens,
  jsonResponse,
  loadActivePool
} from "./_shared.js";

export const config = { runtime: "edge" };

export default async function handler(request) {
  if (request.method === "OPTIONS") return jsonResponse({ ok: true });
  if (request.method !== "POST") {
    return jsonResponse({ error: "Method Not Allowed — POST JSON to /v1/route" }, 405);
  }

  edgeState.stats.totalRequests++;
  const pool = await loadActivePool(false);

  let reqSpec;
  try {
    reqSpec = await request.json();
  } catch {
    return jsonResponse({ error: "Invalid JSON body" }, 400);
  }

  // 1. Check fast Edge isolate LRU cache for deterministic page narrations
  const cacheKey = reqSpec.cacheKey ? `page:${reqSpec.cacheKey}` : "";
  if (cacheKey && edgeState.pageCache.has(cacheKey)) {
    edgeState.stats.cacheHits++;
    const cachedSse = edgeState.pageCache.get(cacheKey);
    return new Response(cachedSse, {
      status: 200,
      headers: {
        "Content-Type": "text/event-stream; charset=utf-8",
        "Cache-Control": "no-store",
        "Access-Control-Allow-Origin": "*",
        "X-Routed-Model": "edge-cache",
        "X-Routed-Provider": "vercel-edge-cache"
      }
    });
  }

  // 2. If a dedicated Cloudflare Worker Smart Router URL is linked & request isn't already forwarded from CF,
  //    bridge seamlessly to Cloudflare Worker Edge KV Router first (falling back to Vercel Edge automatically!)
  const cfUrl = (pool.cfWorkerUrl || "").trim().replace(/\/+$/, "");
  if (cfUrl && !request.headers.get("X-From-Vercel-Bridge")) {
    try {
      const cfResp = await fetch(`${cfUrl}/v1/route`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "Accept": "text/event-stream",
          "X-From-Vercel-Bridge": "1"
        },
        body: JSON.stringify(reqSpec)
      });
      if (cfResp.ok && cfResp.body) {
        edgeState.stats.cfProxied++;
        const routedModel = cfResp.headers.get("X-Routed-Model") || GEMMA_26B;
        return new Response(cfResp.body, {
          status: 200,
          headers: {
            "Content-Type": "text/event-stream; charset=utf-8",
            "Cache-Control": "no-store",
            "Access-Control-Allow-Origin": "*",
            "X-Routed-Model": routedModel,
            "X-Routed-Provider": "cloudflare-worker"
          }
        });
      }
    } catch {}
  }

  // 3. Direct Vercel Global Edge Smart Failover Cascade:
  //    Gemma 4 26B (15K TPM) -> Gemma 4 31B (+15K TPM) across all keys -> Z.ai GLM-4.6V-Flash fallback
  const estTokens = estimateTokens(reqSpec);
  const plan = buildExecutionPlan(pool, estTokens);
  if (plan.length === 0) {
    return jsonResponse({ error: "No active API keys in Smart Router pool" }, 503);
  }

  let lastStatus = 503;
  let lastErr = "All upstream candidates exhausted";

  for (let wave = 0; wave < 2; wave++) {
    if (wave > 0) {
      await new Promise((resolve) => setTimeout(resolve, 2500));
    }
    for (let i = 0; i < plan.length; i++) {
      const cand = plan[i];
      const st = cand.st;
      st.reqs++;
      st.tokens += estTokens;

      const url = cand.provider === "google"
        ? `${GOOGLE_STREAM_BASE}${cand.model}:streamGenerateContent?alt=sse`
        : ZAI_STREAM_URL;
      const headers = cand.provider === "google"
        ? {
            "Content-Type": "application/json",
            "Accept": "text/event-stream",
            "x-goog-api-key": cand.key
          }
        : {
            "Content-Type": "application/json",
            "Accept": "text/event-stream",
            "Accept-Language": "en-US,en",
            "Authorization": `Bearer ${cand.key}`
          };
      const payload = cand.provider === "google"
        ? buildGooglePayload(reqSpec)
        : buildZaiPayload(reqSpec);

      try {
        const resp = await fetch(url, { method: "POST", headers, body: payload });
        if (resp.ok && resp.body) {
          st.totalOk++;
          st.lastErr = "";
          if (cand.model === GEMMA_26B) edgeState.stats.gemma26bServed++;
          else if (cand.model === GEMMA_31B) edgeState.stats.gemma31bServed++;
          else edgeState.stats.glmFallbackServed++;
          if (i > 0 || wave > 0) edgeState.stats.failoverEvents++;

          if (cacheKey && cand.provider === "google") {
            const [clientStream, cacheStream] = resp.body.tee();
            captureEdgeCacheAsync(cacheKey, cacheStream);
            return new Response(clientStream, {
              status: 200,
              headers: {
                "Content-Type": "text/event-stream; charset=utf-8",
                "Cache-Control": "no-store",
                "Access-Control-Allow-Origin": "*",
                "X-Routed-Model": cand.model,
                "X-Routed-Provider": cand.provider
              }
            });
          }

          return new Response(resp.body, {
            status: 200,
            headers: {
              "Content-Type": "text/event-stream; charset=utf-8",
              "Cache-Control": "no-store",
              "Access-Control-Allow-Origin": "*",
              "X-Routed-Model": cand.model,
              "X-Routed-Provider": cand.provider
            }
          });
        }

        lastStatus = resp.status;
        const errText = (await resp.text()).slice(0, 240);
        lastErr = `HTTP ${lastStatus} on ${cand.model}: ${errText}`;
        st.lastErr = lastErr;
        if (lastStatus === 429 || lastStatus >= 500) {
          st.total429++;
          const ra = parseInt(resp.headers.get("Retry-After") || "45", 10);
          st.cooldownUntilMs = Date.now() + Math.min(180, Math.max(15, ra || 45)) * 1000;
        } else if (lastStatus === 401 || lastStatus === 403) {
          st.cooldownUntilMs = Date.now() + 600000;
        }
      } catch (e) {
        lastErr = `${cand.model} network error: ${e && e.message ? e.message : String(e)}`;
        st.lastErr = lastErr;
        st.cooldownUntilMs = Date.now() + 15000;
      }
    }
  }

  return jsonResponse({ error: lastErr, retryable: true }, lastStatus === 200 ? 503 : lastStatus);
}

async function captureEdgeCacheAsync(key, stream) {
  try {
    const reader = stream.getReader();
    const dec = new TextDecoder();
    let sse = "";
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      sse += dec.decode(value, { stream: true });
      if (sse.length > 180000) return;
    }
    if (sse.includes('"segments"') && sse.length > 80) {
      if (edgeState.pageCache.size > 150) {
        const oldest = edgeState.pageCache.keys().next().value;
        if (oldest) edgeState.pageCache.delete(oldest);
      }
      edgeState.pageCache.set(key, sse);
    }
  } catch {}
}
