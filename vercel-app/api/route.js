import {
  GEMMA_26B,
  GEMMA_31B,
  GOOGLE_STREAM_BASE,
  ZAI_STREAM_URL,
  buildExecutionPlan,
  buildGooglePayload,
  buildZaiPayload,
  estimateTokens,
  isRateLimitError,
  jsonResponse,
  loadActivePool,
  routerState
} from "./_shared.js";

export const config = { runtime: "edge" };

export default async function handler(request) {
  if (request.method === "OPTIONS") return jsonResponse({ ok: true });
  if (request.method !== "POST") {
    return jsonResponse({ error: "Method Not Allowed — POST JSON to /v1/route" }, 405);
  }

  routerState.stats.totalRequests++;
  const pool = await loadActivePool(false);

  let reqSpec;
  try {
    reqSpec = await request.json();
  } catch {
    return jsonResponse({ error: "Invalid JSON body" }, 400);
  }

  // Optional Cloudflare Worker bridge (stateless router, no KV cache)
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
        return new Response(cfResp.body, {
          status: 200,
          headers: {
            "Content-Type": "text/event-stream; charset=utf-8",
            "Cache-Control": "no-store",
            "Access-Control-Allow-Origin": "*",
            "X-Routed-Model": cfResp.headers.get("X-Routed-Model") || GEMMA_26B,
            "X-Routed-Provider": "cloudflare-worker"
          }
        });
      }
    } catch {}
  }

  // Pure Rate-Limit Router:
  // - Interactive Reading (`preferGlm === false`): Gemma 4 26B -> Gemma 4 31B -> GLM-4.6V-Flash
  // - MP3 Export (`preferGlm === true`): GLM-4.6V-Flash -> Gemma 4 26B -> Gemma 4 31B
  // Non-rate-limit errors (5xx / transient network) retry the SAME priority model without switching to fallback;
  // fallback triggers ONLY when rate limits / quotas (429 / RESOURCE_EXHAUSTED / 1302..1305) are crossed!
  const estTokens = estimateTokens(reqSpec);
  const preferGlm = Boolean(reqSpec && (reqSpec.preferGlm || reqSpec.mode === "mp3_export"));
  const plan = buildExecutionPlan(pool, estTokens, preferGlm);
  if (plan.length === 0) {
    return jsonResponse({ error: "No active API keys in router pool" }, 503);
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

      let switchedByRateLimit = false;
      for (let sameTry = 0; sameTry < 4; sameTry++) {
        if (sameTry > 0) {
          await new Promise((resolve) => setTimeout(resolve, 1200 * sameTry));
        }
        st.reqs++;
        st.tokens += estTokens;

        try {
          const resp = await fetch(url, { method: "POST", headers, body: payload });
          if (resp.ok && resp.body) {
            st.totalOk++;
            st.lastErr = "";
            if (cand.model === GEMMA_26B) routerState.stats.gemma26bServed++;
            else if (cand.model === GEMMA_31B) routerState.stats.gemma31bServed++;
            else routerState.stats.glmFallbackServed++;
            if (i > 0 || wave > 0) routerState.stats.failoverEvents++;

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
          const errText = (await resp.text()).slice(0, 260);
          lastErr = `HTTP ${lastStatus} on ${cand.model}: ${errText}`;
          st.lastErr = lastErr;

          if (isRateLimitError(lastStatus, errText)) {
            st.total429++;
            const ra = parseInt(resp.headers.get("Retry-After") || "45", 10);
            const cdSec = (lastStatus === 401 || lastStatus === 403)
              ? 600
              : Math.min(180, Math.max(15, ra || 45));
            st.cooldownUntilMs = Date.now() + cdSec * 1000;
            switchedByRateLimit = true;
            break; // Rate limit crossed -> immediately trigger fallback to next model!
          }

          // Non-rate-limit error (5xx / transient): rollback phantom token count & retry SAME model!
          st.reqs = Math.max(0, st.reqs - 1);
          st.tokens = Math.max(0, st.tokens - estTokens);
        } catch (e) {
          st.reqs = Math.max(0, st.reqs - 1);
          st.tokens = Math.max(0, st.tokens - estTokens);
          lastStatus = 503;
          lastErr = `${cand.model} network error: ${e && e.message ? e.message : String(e)}`;
          st.lastErr = lastErr;
        }
      }

      // If non-rate-limit transient outage persisted across quick Edge retries, return non-429 to client
      // so the Android app keeps retrying the priority model infinitely without triggering fallback!
      if (!switchedByRateLimit) {
        return jsonResponse({ error: lastErr, retryable: true, rateLimited: false }, lastStatus === 200 ? 503 : lastStatus);
      }
    }
  }

  return jsonResponse({ error: lastErr, retryable: true, rateLimited: true }, lastStatus === 200 ? 429 : lastStatus);
}
