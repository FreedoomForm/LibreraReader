#!/usr/bin/env python3
"""Live end-to-end tests for the Librera Smart AI Router website.

Runs on GitHub Actions runners (full network access) against the PRODUCTION
router that the Android app has baked in (R.string.cf_router_url). Exercises
exactly the endpoints and request shapes the app uses:

  1. GET  /              — dashboard HTML
  2. GET  /health        — stateless health + pool key counts
  3. GET  /api/ota-pool  — encrypted LBR1 OTA pool (keyless payload)
  4. POST /v1/route      — interactive reading (mode=page), Russian book page
                           with the app's DYNAMIC SPEAKER VOICES prompt contract,
                           streaming SSE — measures time-to-first-byte/segment
  5. POST /v1/route      — vision page (imageBase64) like PDF figure pages
  6. POST /v1/route      — MP3 export (mode=mp3_export / preferGlm) GLM-first

On failure the script prints the HTTP status + response body verbatim — this is
exactly what the Android app's error classifier sees (it decides between
"infinite same-model retry" and "fallback"), so a red run directly explains
silent AI narration on devices.

Exit code 0 = all hard checks passed (warnings allowed), 1 = at least one hard
check failed.
"""
import base64
import json
import os
import sys
import time
import urllib.error
import urllib.request

BASE = os.environ.get("ROUTER_BASE", "https://librera-ai-router.vercel.app").rstrip("/")
UA = {"User-Agent": "librera-website-test/1.0"}
TIMEOUT_S = int(os.environ.get("ROUTER_TIMEOUT_S", "150"))

RESULTS = []  # (name, ok, hard, detail)
SUMMARY_LINES = []


def record(name, ok, detail, hard=True):
    RESULTS.append((name, ok, hard, detail))
    mark = "✅" if ok else ("❌" if hard else "⚠️")
    SUMMARY_LINES.append(f"| {mark} | {name} | {detail} |")
    print(f"{mark} {name}: {detail}")


def http(method, url, payload=None, headers=None, want_stream=False):
    hdrs = dict(UA)
    if headers:
        hdrs.update(headers)
    data = None
    if payload is not None:
        data = json.dumps(payload).encode("utf-8")
        hdrs["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    t0 = time.time()
    try:
        resp = urllib.request.urlopen(req, timeout=TIMEOUT_S)
        return resp, time.time() - t0
    except urllib.error.HTTPError as e:
        body = ""
        try:
            body = e.read().decode("utf-8", "replace")[:600]
        except Exception:
            pass
        raise RuntimeError(f"HTTP {e.code} from {url}: {body}") from None


def sse_collect(url, payload, label, max_seconds=240):
    """POST a /v1/route payload and collect the SSE stream like the app does.

    Returns (routed_model, assembled_content, ttfb_s, total_s, saw_done).
    Raises RuntimeError on transport/HTTP failure with full diagnostics.
    """
    req = urllib.request.Request(
        url,
        data=json.dumps(payload).encode("utf-8"),
        headers={
            **UA,
            "Content-Type": "application/json",
            "Accept": "text/event-stream",
        },
        method="POST",
    )
    t0 = time.time()
    ttfb = None
    routed_model = ""
    chunks = []
    saw_done = False
    try:
        resp = urllib.request.urlopen(req, timeout=TIMEOUT_S)
    except urllib.error.HTTPError as e:
        body = ""
        try:
            body = e.read().decode("utf-8", "replace")[:900]
        except Exception:
            pass
        raise RuntimeError(f"{label}: HTTP {e.code} — body: {body}") from None
    routed_model = resp.headers.get("X-Routed-Model", "") or resp.headers.get("x-routed-model", "")
    raw_lines = []
    try:
        for raw in resp:
            if time.time() - t0 > max_seconds:
                raise RuntimeError(f"{label}: SSE stream exceeded {max_seconds}s budget")
            line = raw.decode("utf-8", "replace").rstrip("\n").rstrip("\r")
            if ttfb is None and line.strip():
                ttfb = time.time() - t0
            raw_lines.append(line)
            if not line.startswith("data:"):
                continue
            data = line[5:].strip()
            if not data:
                continue
            if data == "[DONE]":
                saw_done = True
                break
            try:
                evt = json.loads(data)
            except Exception:
                continue
            # Google v1beta SSE: candidates[0].content.parts[].text
            cands = evt.get("candidates")
            if isinstance(cands, list) and cands:
                content = (cands[0] or {}).get("content") or {}
                for part in content.get("parts") or []:
                    if isinstance(part, dict) and not part.get("thought"):
                        t = part.get("text")
                        if t:
                            chunks.append(t)
                continue
            # Z.ai / OpenAI chat SSE: choices[0].delta.content (or message.content)
            choices = evt.get("choices")
            if isinstance(choices, list) and choices:
                ch0 = choices[0] or {}
                delta = ch0.get("delta") or ch0.get("message") or {}
                t = delta.get("content")
                if isinstance(t, str) and t and t != "null":
                    chunks.append(t)
    except urllib.error.URLError as e:
        raise RuntimeError(f"{label}: network error after {time.time() - t0:.1f}s: {e}") from None
    total = time.time() - t0
    return routed_model, "".join(chunks), (ttfb or -1.0), total, saw_done, raw_lines


def extract_segments_json(assembled):
    """Best-effort extraction of the JSON object from assembled streamed text."""
    s = assembled.strip()
    if not s:
        return None
    start = s.find("{")
    if start < 0:
        return None
    # try progressively from the first brace (streams sometimes prefix noise)
    for cut in range(len(s), start, -1):
        frag = s[start:cut]
        try:
            return json.loads(frag)
        except Exception:
            continue
    # healing pass: strip trailing commas before } or ]
    import re
    healed = re.sub(r",\s*([}\]])", r"\1", s[start:])
    try:
        return json.loads(healed)
    except Exception:
        return None


TINY_JPEG_B64 = (
    "/9j/4AAQSkZJRgABAQEAYABgAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwg"
    "JC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAABAAAAAAAAAAAAAAAA"
    "AAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AVN//2Q=="
)

RUSSIAN_PAGE = (
    "Пьер остановился на пороге гостиной и посмотрел на Наташу.\n"
    "— Ты опоздала, — тихо сказал он.\n"
    "Наташа сняла перчатки и ответила:\n"
    "— Я знала, что ты подождёшь. Погода сегодня холодная, около пяти градусов, и ветер с набережной.\n"
    "Старый князь молча указал им на кресла у камина."
)

DYNAMIC_VOICE_RULE = (
    "5. DYNAMIC SPEAKER VOICES (full immersion for novels/history/plays): split `text` segments "
    "at SPEAKER-CHANGE boundaries so EACH segment has exactly ONE speaker. Narrator keeps "
    "`recommendedVoice`; for every speaking character add `\"voice\":\"<CAST voice>\"` and ALWAYS "
    "reuse the SAME voice for the same character. CAST (each speaks any language): "
    "\"en-US-AndrewMultilingualNeural\" male warm, \"en-US-BrianMultilingualNeural\" male clear, "
    "\"de-DE-FlorianMultilingualNeural\" male deep/elder, \"en-US-EmmaMultilingualNeural\" female warm, "
    "\"de-DE-SeraphinaMultilingualNeural\" female young, \"ru-RU-DmitryNeural\" russian male, "
    "\"ru-RU-SvetlanaNeural\" russian female. NEVER change spoken words — only split segments & "
    "attach voice metadata.\n"
)

ZAI_SYSTEM = (
    "Prepare ONE book page for Microsoft Edge Neural TTS. Return ONLY raw JSON "
    "(NEVER put unescaped `\"` inside `text` strings — use «...» or no quotes).\n"
    "Rules:\n"
    "1. STRICT BOOK LANGUAGE RULE (`languageCode`): Output ALL segments in the EXACT language of the book page.\n"
    "2. VOICE (`recommendedVoice`): Best Edge Neural voice for `languageCode` "
    "(e.g. \"ru-RU-DmitryNeural\",\"ru-RU-SvetlanaNeural\",\"en-US-AndrewMultilingualNeural\").\n"
    "3. VERBATIM: `kind:\"text\"` must contain the page words verbatim (expand ONLY math/units).\n"
    "4. MATH & UNITS: 5 метров -> пять метров; 5.0 -> пять точка ноль (LOWERCASE words).\n"
    + DYNAMIC_VOICE_RULE
    + 'Schema (`segments` LAST): {"languageCode":"..","recommendedVoice":"..","bgMusic":"..",'
      '"bgVolume":0.18,"segments":[{"id":"P1","kind":"text"|"visual","text":"..","voice":"..",'
      '"box":[ymin,xmin,ymax,xmax]}]}'
)

ZAI_USER = "Page text:\n«««\n" + RUSSIAN_PAGE + "\n»»»"

GEMMA_PROMPT = (
    "Prepare ONE book page for Microsoft Edge Neural TTS. Return ONLY raw JSON.\n"
    "Rules:\n"
    "1. STRICT BOOK LANGUAGE RULE (`languageCode`): Output ALL segments in the EXACT language of the book page.\n"
    "2. VOICE (`recommendedVoice`): Best Edge Neural voice for `languageCode`.\n"
    "3. VERBATIM + MATH & UNITS: expand numbers/units to words, lowercase.\n"
    + DYNAMIC_VOICE_RULE
    + 'Schema (`segments` LAST): {"languageCode":"..","recommendedVoice":"..","bgMusic":"..",'
      '"bgVolume":0.18,"segments":[{"id":"P1","kind":"text"|"visual","text":"..","voice":"..",'
      '"box":[ymin,xmin,ymax,xmax]}]}\n'
    + "Page text:\n«««\n" + RUSSIAN_PAGE + "\n»»»"
)


def publish_report(hard_fail, warn_only):
    """Publish the report to a GitHub prerelease so results are readable via API."""
    token = os.environ.get("GITHUB_TOKEN", "")
    repo = os.environ.get("GITHUB_REPOSITORY", "")
    if not token or not repo:
        print("(no GITHUB_TOKEN/GITHUB_REPOSITORY — skipping report publish)")
        return
    body = "```text\nRESULT: " + ("FAIL" if hard_fail else "OK") + "\n\n" + "\n".join(
        f"{'PASS' if ok else ('FAIL' if hard else 'WARN')} - {name} - {detail}" for name, ok, hard, detail in RESULTS
    ) + "\n```"
    headers = {
        "Authorization": "token " + token,
        "Content-Type": "application/json",
        "User-Agent": "website-live-test",
        "Accept": "application/vnd.github+json",
    }

    def api(method, path, payload=None):
        data = json.dumps(payload).encode() if payload is not None else None
        req = urllib.request.Request(
            f"https://api.github.com/repos/{repo}{path}", data=data, headers=headers, method=method
        )
        return json.load(urllib.request.urlopen(req, timeout=30))

    tag = "website-test-report"
    try:
        rel = api("GET", f"/releases/tags/{tag}")
        api("PATCH", f"/releases/{rel['id']}", {"body": body})
    except Exception:
        try:
            api("POST", "/releases", {
                "tag_name": tag, "name": "Website Live Test Report",
                "prerelease": True, "body": body,
            })
        except Exception as e:
            print("report publish failed:", e)


def main():
    print(f"== Librera AI Router live website test — {BASE} ==")
    step_summary = os.environ.get("GITHUB_STEP_SUMMARY")

    # 1. Dashboard
    try:
        resp, dt = http("GET", BASE + "/")
        html = resp.read().decode("utf-8", "replace")
        ok = "Librera" in html and "Router" in html
        record("Dashboard /", ok, f"HTTP {resp.status} in {dt:.2f}s, {len(html)} bytes")
    except Exception as e:
        record("Dashboard /", False, str(e)[:300])

    # 2. Health
    health = {}
    try:
        resp, dt = http("GET", BASE + "/health")
        health = json.loads(resp.read().decode("utf-8"))
        ok = health.get("ok") is True and health.get("service") == "librera-smart-ai-router"
        record(
            "/health",
            ok,
            f"ok={health.get('ok')} strategy={health.get('routingStrategy')} "
            f"googleKeys={health.get('activeGoogleKeys')} zaiKeys={health.get('activeZaiKeys')} "
            f"cfWorkerUrl={health.get('cfWorkerUrl')!r} in {dt:.2f}s",
        )
        if int(health.get("activeGoogleKeys") or 0) + int(health.get("activeZaiKeys") or 0) == 0:
            record("Pool key count", False, "NO active API keys in router pool — app AI will fail!", hard=True)
    except Exception as e:
        record("/health", False, str(e)[:300])

    # 3. OTA pool
    try:
        resp, dt = http("GET", BASE + "/api/ota-pool")
        ota = json.loads(resp.read().decode("utf-8"))
        body = str(ota.get("body", ""))
        ok = body.startswith("LBR1.")
        record("/api/ota-pool", ok, f"tag={ota.get('tag_name')!r} body starts LBR1.={ok} in {dt:.2f}s")
    except Exception as e:
        record("/api/ota-pool", False, str(e)[:300])

    route_url = BASE + "/v1/route"

    # 4. Interactive reading (mode=page) — the Smart AI narrator path
    page_payload = {
        "mode": "page",
        "estimatedTokens": 800,
        "gemmaPrompt": GEMMA_PROMPT,
        "gemmaTemperature": 0.15,
        "zaiSystemPrompt": ZAI_SYSTEM,
        "zaiUserPrompt": ZAI_USER,
        "zaiTemperature": 0.15,
        "zaiEnableThinking": False,
    }
    try:
        model, content, ttfb, total, saw_done, raw = sse_collect(route_url, page_payload, "mode=page")
        obj = extract_segments_json(content)
        segs = (obj or {}).get("segments") or []
        texts = [str(s.get("text", "")) for s in segs if isinstance(s, dict)]
        voices = [str(s.get("voice", "")) for s in segs if isinstance(s, dict) and s.get("voice")]
        ok_model = bool(model)
        ok_segs = len(segs) > 0 and any(t.strip() for t in texts)
        record(
            "/v1/route mode=page (Smart AI narrator)",
            ok_model and ok_segs,
            f"X-Routed-Model={model!r} ttfb={ttfb:.1f}s total={total:.1f}s done={saw_done} "
            f"segments={len(segs)} speakerVoices={voices} lang={(obj or {}).get('languageCode')!r} "
            f"voice={(obj or {}).get('recommendedVoice')!r}",
        )
        if not ok_segs:
            excerpt = ("assembled: " + content[:300].replace("\n", " ")) if content else ""
            if not excerpt:
                excerpt = "raw: " + " | ".join(l for l in raw if l.strip())[:400]
            record("mode=page stream excerpt", False, excerpt[:450])
        if ttfb > 25:
            record(
                "mode=page latency",
                False,
                f"time-to-first-byte {ttfb:.1f}s > 25s — devices will look like «озвучка не начинается»",
                hard=False,
            )
    except Exception as e:
        record("/v1/route mode=page (Smart AI narrator)", False, str(e)[:600])

    # 5. Vision page (PDF figure pages path)
    vision_payload = dict(page_payload)
    vision_payload["imageBase64"] = TINY_JPEG_B64
    vision_payload["zaiEnableThinking"] = True
    try:
        model, content, ttfb, total, saw_done, raw = sse_collect(route_url, vision_payload, "vision page")
        obj = extract_segments_json(content)
        segs = (obj or {}).get("segments") or []
        record(
            "/v1/route vision (imageBase64, PDF figures)",
            bool(model) and len(segs) > 0,
            f"X-Routed-Model={model!r} ttfb={ttfb:.1f}s total={total:.1f}s segments={len(segs)}",
        )
    except Exception as e:
        record("/v1/route vision (imageBase64, PDF figures)", False, str(e)[:600])

    # 6. MP3 export (GLM first)
    mp3_payload = dict(page_payload)
    mp3_payload["mode"] = "mp3_export"
    mp3_payload["preferGlm"] = True
    try:
        model, content, ttfb, total, saw_done, raw = sse_collect(route_url, mp3_payload, "mp3_export")
        obj = extract_segments_json(content)
        segs = (obj or {}).get("segments") or []
        glm_first = (model or "").startswith("glm")
        record(
            "/v1/route mode=mp3_export (GLM priority)",
            len(segs) > 0,
            f"X-Routed-Model={model!r} glmFirst={glm_first} ttfb={ttfb:.1f}s total={total:.1f}s segments={len(segs)}",
        )
        if not glm_first:
            record("mp3_export GLM-first", False, f"routed to {model!r} instead of glm-4.6v-flash", hard=False)
    except Exception as e:
        record("/v1/route mode=mp3_export (GLM priority)", False, str(e)[:600])

    # ---- summary ----
    hard_fail = any((not ok) and hard for (_, ok, hard, _) in RESULTS)
    warn_only = any((not ok) and (not hard) for (_, ok, hard, _) in RESULTS)
    print()
    print("== SUMMARY ==")
    for name, ok, hard, detail in RESULTS:
        print(("PASS" if ok else ("FAIL" if hard else "WARN")), "-", name, "-", detail[:200])

    if step_summary:
        try:
            with open(step_summary, "a", encoding="utf-8") as fh:
                fh.write("## 🌐 Librera AI Router — live website test\n\n")
                fh.write(f"`{BASE}`\n\n")
                fh.write("| status | check | detail |\n|---|---|---|\n")
                fh.write("\n".join(SUMMARY_LINES) + "\n")
        except Exception:
            pass

    publish_report(hard_fail, warn_only)

    if hard_fail:
        print("RESULT: FAIL")
        return 1
    print("RESULT: OK" + (" (with warnings)" if warn_only else ""))
    return 0


if __name__ == "__main__":
    try:
        code = main()
    except BaseException as e:
        import traceback
        traceback.print_exc()
        RESULTS.append(("UNCAUGHT CRASH", False, True, repr(e)[:400]))
        try:
            publish_report(True, False)
        except Exception:
            pass
        code = 1
    sys.exit(code)
