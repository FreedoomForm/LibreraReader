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
  routerState,
  googleAuthHeaders,
  isGoogleAuthStyleError
} from "./_shared.js";

export const config = { runtime: "edge" };

// Time-to-first-token budget: if a model emits NO token within this window the request
// rotates to the NEXT model and keeps cycling until one answers on time.
// 60s default: full-thinking models (the quality reader) emit no token for 15-45s while
// deliberating; a 15s budget rotated models on every healthy request.
// The app/site may override per-request via reqSpec.ttftBudgetMs (clamped 5s..300s).
const TTFT_BUDGET_DEFAULT_MS = parseInt(process.env.TTFT_BUDGET_MS || "60000", 10);
function resolveTtftBudget(reqSpec) {
  const v = Number(reqSpec && reqSpec.ttftBudgetMs);
  if (Number.isFinite(v) && v >= 5000 && v <= 300000) return Math.round(v);
  return TTFT_BUDGET_DEFAULT_MS;
}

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
  const ttftBudgetMs = resolveTtftBudget(reqSpec);
  const preferGlm = Boolean(reqSpec && (reqSpec.preferGlm || reqSpec.mode === "mp3_export"));
  const plan = buildExecutionPlan(pool, estTokens, preferGlm);
  if (plan.length === 0) {
    return jsonResponse({ error: "No active API keys in router pool" }, 503);
  }

  let lastStatus = 503;
  let lastErr = "All upstream candidates exhausted";
  let slowRotations = 0;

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
      const buildHeaders = (authFlipped) => cand.provider === "google"
        ? {
            "Content-Type": "application/json",
            "Accept": "text/event-stream",
            ...googleAuthHeaders(cand.key, authFlipped)
          }
        : {
            "Content-Type": "application/json",
            "Accept": "text/event-stream",
            "Accept-Language": "en-US,en",
            "Authorization": `Bearer ${cand.key}`
          };
      let authFlipped = false;
      let headers = buildHeaders(authFlipped);
      const payload = cand.provider === "google"
        ? buildGooglePayload(reqSpec, pool.tuning)
        : buildZaiPayload(reqSpec, pool.tuning);

      let switchedByRateLimit = false;
      const candStartTs = Date.now();
      for (let sameTry = 0; sameTry < 4; sameTry++) {
        if (sameTry > 0) {
          await new Promise((resolve) => setTimeout(resolve, 1200 * sameTry));
        }
        if (Date.now() - candStartTs >= ttftBudgetMs) {
          // The model hasn't answered within the TTFT budget even across quick retries —
          // stop hammering it and rotate to the next model.
          lastStatus = 503;
          lastErr = `TTFT > ${ttftBudgetMs}ms (no answer) on ${cand.model}`;
          st.lastErr = lastErr;
          slowRotations++;
          break;
        }
        st.reqs++;
        st.tokens += estTokens;

        try {
          const resp = await fetch(url, { method: "POST", headers, body: payload });
          if (resp.ok && resp.body) {
            // TTFT gate: wait for the model's FIRST token before committing to it —
            // if it stays silent past the budget, rotate to the next model ("по кругу").
            let upReader = null;
            let firstChunk = null;
            let ttftTimedOut = false;
            try {
              upReader = resp.body.getReader();
              const startTs = Date.now();
              while (true) {
                const remaining = ttftBudgetMs - (Date.now() - startTs);
                if (remaining <= 0) {
                  ttftTimedOut = true;
                  break;
                }
                const readP = upReader.read();
                readP.then(() => {}, () => {});
                const res = await Promise.race([
                  readP,
                  new Promise((r) => setTimeout(() => r({ timeout: true }), remaining)),
                ]);
                if (res && res.timeout) {
                  ttftTimedOut = true;
                  break;
                }
                if (res.done) break;
                if (res.value && res.value.length) {
                  firstChunk = res.value;
                  break;
                }
              }
            } catch (e) {
              ttftTimedOut = true;
            }
            if (ttftTimedOut || !firstChunk) {
              try {
                if (upReader) await upReader.cancel();
              } catch (e) {}
              st.reqs = Math.max(0, st.reqs - 1);
              st.tokens = Math.max(0, st.tokens - estTokens);
              lastStatus = 503;
              lastErr = `TTFT > ${ttftBudgetMs}ms (no first token) on ${cand.model}`;
              st.lastErr = lastErr;
              slowRotations++;
              break; // rotate to the NEXT model
            }
            st.totalOk++;
            st.lastErr = "";
            if (cand.model === GEMMA_26B) routerState.stats.gemma26bServed++;
            else if (cand.model === GEMMA_31B) routerState.stats.gemma31bServed++;
            else routerState.stats.glmFallbackServed++;
            if (i > 0 || wave > 0) routerState.stats.failoverEvents++;

            const upstream = upReader;
            const stream = new ReadableStream({
              async start(controller) {
                controller.enqueue(firstChunk);
                try {
                  while (true) {
                    const { done, value } = await upstream.read();
                    if (done) break;
                    controller.enqueue(value);
                  }
                } catch (e) {
                  /* client or upstream aborted mid-stream */
                }
                try {
                  controller.close();
                } catch (e) {}
              },
            });
            return new Response(stream, {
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

          // Auth-style mismatch (e.g. OAuth-style key like "AQ.…" sent as x-goog-api-key
          // -> Google's misleading "API key not valid"): flip the Google auth style once
          // and retry the SAME candidate immediately.
          if (cand.provider === "google" && !authFlipped && isGoogleAuthStyleError(lastStatus, errText)) {
            authFlipped = true;
            headers = buildHeaders(authFlipped);
            sameTry--;
            continue;
          }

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
        if (slowRotations > 0) {
          // Slow model (no first token in time) — keep rotating across the remaining models.
          continue;
        }
        return jsonResponse({ error: lastErr, retryable: true, rateLimited: false }, lastStatus === 200 ? 503 : lastStatus);
      }
    }
  }

  if (slowRotations > 0) {
    // Every model was slow this round — let the client re-request (rotation continues "по кругу").
    return jsonResponse({ error: lastErr, retryable: true, rateLimited: false }, 503);
  }
  return jsonResponse({ error: lastErr, retryable: true, rateLimited: true }, lastStatus === 200 ? 429 : lastStatus);
}
