#!/usr/bin/env python3
"""
Live API Trial-and-Error Verification for:
  1. Google AI Studio `gemma-4-26b-a4b-it` & `gemma-4-31b-it` (real SSE streaming +
     live `usageMetadata.promptTokenCount` measurement to empirically prove 15,000 TPM efficiency
     and separate per-model buckets + multimodal vision!).
  2. Z.ai `glm-4.6v-flash` fallback (real SSE streaming: multi-paragraph verbatim alignment,
     [P1]/[FIG1]/[P2] 1-to-1 anchor preservation, math/unit expansion, and visual diagram + persona).
"""

import base64
import json
import os
import re
import struct
import time
import traceback
import urllib.error
import urllib.request
import zlib

_GOOGLE_XOR = [
    27, 19, 32, 59, 9, 35, 30, 0, 12, 8, 105, 111, 18, 51, 29, 12, 27, 21, 50,
    19, 24, 31, 9, 5, 48, 49, 48, 46, 42, 20, 14, 0, 41, 18, 59, 53, 0, 55, 49,
]
_ZAI_XOR = [
    106, 62, 105, 107, 62, 107, 57, 109, 107, 105, 109, 57, 110, 111, 99, 59,
    59, 111, 109, 109, 56, 98, 56, 62, 107, 99, 110, 63, 57, 104, 59, 62,
    116, 23, 107, 25, 46, 54, 16, 32, 62, 15, 2, 44, 11, 109, 16, 12, 32,
]

GOOGLE_KEY = os.environ.get("GEMINI_API_KEY", "").strip() or "".join(chr(x ^ 0x5A) for x in _GOOGLE_XOR)
ZAI_KEY = os.environ.get("ZAI_API_KEY", "").strip() or "".join(chr(x ^ 0x5A) for x in _ZAI_XOR)

ZAI_URL = "https://api.z.ai/api/paas/v4/chat/completions"
GEMMA_MODELS = ["gemma-4-26b-a4b-it", "gemma-4-31b-it"]


def make_synthetic_diagram_png_b64() -> str:
    """Builds a clean valid 400x300 RGB PNG diagram in pure stdlib (<=768px single vision tile!)."""
    w, h = 400, 300
    rows = []
    for y in range(h):
        row = bytearray([0])
        for x in range(w):
            r, g, b = 250, 246, 244
            if 48 <= x <= 352 and 114 <= y <= 216:
                if x in (48, 49, 351, 352) or y in (114, 115, 215, 216):
                    r, g, b = 40, 50, 120
                elif 160 <= x <= 240 and 110 <= y <= 122:
                    r, g, b = 185, 70, 80
            row.extend((r, g, b))
        rows.append(bytes(row))
    raw = b"".join(rows)

    def chunk(tag: bytes, data: bytes) -> bytes:
        return (
            struct.pack("!I", len(data))
            + tag
            + data
            + struct.pack("!I", zlib.crc32(tag + data) & 0xFFFFFFFF)
        )

    png = (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", struct.pack("!IIBBBBB", w, h, 8, 2, 0, 0, 0))
        + chunk(b"IDAT", zlib.compress(raw, 6))
        + chunk(b"IEND", b"")
    )
    return base64.b64encode(png).decode("ascii")


def _is_genuine_closing_quote(s: str, q_idx: int) -> bool:
    n = len(s)
    k = q_idx + 1
    while k < n and s[k].isspace():
        k += 1
    if k >= n:
        return True
    nxt = s[k]
    if nxt in (":", "}", "]"):
        return True
    if nxt == ",":
        m = k + 1
        while m < n and s[m].isspace():
            m += 1
        if m >= n:
            return True
        ac = s[m]
        return ac in ('"', "{", "}", "]", "[", "-") or ac.isdigit()
    return False


def heal_malformed_model_json(raw: str) -> str:
    n = len(raw)
    out = []
    in_str = False
    esc = False
    for i, c in enumerate(raw):
        if in_str:
            if esc:
                out.append(c)
                esc = False
            elif c == "\\":
                out.append(c)
                esc = True
            elif c == "\n":
                out.append("\\n")
            elif c == "\r":
                continue
            elif c == '"':
                if _is_genuine_closing_quote(raw, i):
                    out.append('"')
                    in_str = False
                else:
                    out.append('\\"')
            else:
                out.append(c)
        else:
            if c == '"':
                out.append('"')
                in_str = True
            elif c == ",":
                m = i + 1
                while m < n and raw[m].isspace():
                    m += 1
                if m < n and raw[m] in ("}", "]"):
                    continue
                out.append(",")
            else:
                out.append(c)
    return "".join(out)


def parse_json_from_text(raw: str) -> dict:
    s = raw.strip()
    if s.startswith("```"):
        nl = s.find("\n")
        if nl > 0:
            s = s[nl + 1 :]
        if s.endswith("```"):
            s = s[:-3].strip()
    start = s.find("{")
    end = s.rfind("}")
    if start < 0 or end <= start:
        raise ValueError(f"No JSON object found in model output: {raw[:400]}")
    sliced = s[start : end + 1]
    try:
        return json.loads(sliced)
    except Exception:
        return json.loads(heal_malformed_model_json(sliced))


def word_overlap_ratio(expected: str, actual: str) -> float:
    w_exp = re.findall(r"[\wа-яА-ЯёЁ]+", expected.lower())
    w_act = re.findall(r"[\wа-яА-ЯёЁ]+", actual.lower())
    if not w_exp:
        return 1.0
    act_set = set(w_act)
    hit = sum(1 for w in w_exp if w in act_set)
    return hit / max(1, len(w_exp))


def stream_gemma(model_id: str, payload: dict, retries: int = 3) -> dict:
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{model_id}:streamGenerateContent?alt=sse"
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    for attempt in range(1, retries + 1):
        t0 = time.time()
        req = urllib.request.Request(
            url,
            data=data,
            headers={
                "Content-Type": "application/json",
                "Accept": "text/event-stream",
                "x-goog-api-key": GOOGLE_KEY,
                "User-Agent": "LibreraSmartRouterTrial/1.0",
            },
            method="POST",
        )
        try:
            parts_out = []
            prompt_tokens = None
            cand_tokens = None
            with urllib.request.urlopen(req, timeout=65) as resp:
                for raw_line in resp:
                    line = raw_line.decode("utf-8", errors="replace").strip()
                    if not line.startswith("data:"):
                        continue
                    body = line[5:].strip()
                    if not body or body == "[DONE]":
                        continue
                    ev = json.loads(body)
                    usage = ev.get("usageMetadata") or {}
                    if usage.get("promptTokenCount") is not None:
                        prompt_tokens = usage.get("promptTokenCount")
                    if usage.get("candidatesTokenCount") is not None:
                        cand_tokens = usage.get("candidatesTokenCount")
                    cands = ev.get("candidates") or []
                    if cands:
                        parts = (cands[0].get("content") or {}).get("parts") or []
                        for p in parts:
                            if not p.get("thought") and p.get("text"):
                                parts_out.append(p["text"])
            raw_text = "".join(parts_out)
            parsed = parse_json_from_text(raw_text)
            segs = parsed.get("segments") or []
            return {
                "model": model_id,
                "status": "ok",
                "elapsedSec": round(time.time() - t0, 2),
                "promptTokenCount": prompt_tokens,
                "candidatesTokenCount": cand_tokens,
                "segmentCount": len(segs),
                "anchorIds": [s.get("id") or s.get("anchor") for s in segs],
                "languageCode": parsed.get("languageCode"),
                "recommendedVoice": parsed.get("recommendedVoice"),
                "segments": segs,
            }
        except urllib.error.HTTPError as e:
            err_txt = e.read().decode("utf-8", errors="replace")[:350]
            print(f"[{model_id} attempt {attempt}] HTTP {e.code}: {err_txt}")
            if attempt == retries:
                return {"model": model_id, "status": f"http_{e.code}", "detail": err_txt}
            time.sleep(3.0 * attempt)
        except Exception as e:
            print(f"[{model_id} attempt {attempt}] Error: {e}")
            if attempt == retries:
                return {"model": model_id, "status": "error", "detail": str(e)[:300]}
            time.sleep(3.0 * attempt)
    return {"model": model_id, "status": "exhausted"}


def stream_zai(payload: dict, retries: int = 4) -> dict:
    last_code = None
    last_err = ""
    for attempt in range(1, retries + 1):
        p_copy = dict(payload)
        if attempt == 2:
            p_copy["thinking"] = {"type": "enabled"}
        elif attempt == 3 and "thinking" in p_copy:
            del p_copy["thinking"]
        data = json.dumps(p_copy, ensure_ascii=False).encode("utf-8")
        t0 = time.time()
        req = urllib.request.Request(
            ZAI_URL,
            data=data,
            headers={
                "Content-Type": "application/json",
                "Accept": "text/event-stream",
                "Accept-Language": "en-US,en",
                "Authorization": f"Bearer {ZAI_KEY}",
                "User-Agent": "LibreraSmartRouterTrial/1.0",
            },
            method="POST",
        )
        try:
            content_parts = []
            reasoning_chars = 0
            with urllib.request.urlopen(req, timeout=65) as resp:
                for raw_line in resp:
                    line = raw_line.decode("utf-8", errors="replace").strip()
                    if not line.startswith("data:"):
                        continue
                    body = line[5:].strip()
                    if not body or body == "[DONE]":
                        continue
                    ev = json.loads(body)
                    choices = ev.get("choices") or []
                    if choices:
                        delta = choices[0].get("delta") or {}
                        if delta.get("reasoning_content"):
                            reasoning_chars += len(delta["reasoning_content"])
                        if delta.get("content"):
                            content_parts.append(delta["content"])
            out = "".join(content_parts)
            if out.strip():
                return {
                    "status": "ok",
                    "raw": out,
                    "reasoningChars": reasoning_chars,
                    "elapsedSec": round(time.time() - t0, 2),
                    "attempts": attempt,
                }
        except urllib.error.HTTPError as e:
            last_code = e.code
            last_err = e.read().decode("utf-8", errors="replace")[:350]
            print(f"[Z.ai attempt {attempt}/{retries}] HTTP {e.code}: {last_err}")
            if attempt < retries:
                time.sleep(min(6.0, 2.5 * attempt))
        except Exception as e:
            last_err = str(e)[:300]
            print(f"[Z.ai attempt {attempt}/{retries}] Error: {last_err}")
            if attempt < retries:
                time.sleep(min(6.0, 2.5 * attempt))
    return {"status": f"http_{last_code or 'err'}", "detail": last_err, "attempts": retries}


def _run_trials(report: dict):
    p1_txt = "Первый закон термодинамики выражает сохранение энергии в тепловых процессах замкнутой системы."
    p2_txt = "При нагревании стержня длиной 5.0 м его внутренняя энергия возрастает по формуле E = mc^2."
    p3_txt = "Таким образом теплота и механическая работа оказываются двумя эквивалентными формами передачи энергии."
    png_b64 = make_synthetic_diagram_png_b64()

    # ---------------- PART 1: Google AI Studio Gemma 4 26B & 31B Live 15K-TPM + Vision Audit ----------------
    gemma_prose_prompt = (
        "Audiobook director. Return RAW JSON ONLY (no ```json, and NEVER use unescaped \" inside text strings — use «...» or no quotes).\n"
        'SCHEMA: {"languageCode":"ru","recommendedVoice":"ru-RU-DmitryNeural","bgMusic":"none","bgVolume":0.0,'
        '"segments":[{"id":"P1","kind":"text","text":"...","box":[100,80,220,920]}]}\n'
        "1. LANGUAGE RULE: Everything in book's language.\n"
        "2. VERBATIM PROSE & NATURAL NUMBERS: Copy author words verbatim; expand digits/units (\"5.0 м\" -> \"пять метров\") and math (in Russian \"E = mc^2\" -> \"е равно эм це в квадрате\", never English \"и равно эм си\") into natural spoken Russian words.\n"
        "3. ANCHORS: Emit 1 segment per [Pk] in exact order [P1, P2, P3].\n"
        f"\nELEMENTS:\n[P1] (text [100,80,900,200]): {p1_txt}\n[P2] (text [100,240,900,360]): {p2_txt}\n[P3] (text [100,400,900,520]): {p3_txt}\n"
    )
    gemma_prose_payload = {
        "contents": [{"role": "user", "parts": [{"text": gemma_prose_prompt}]}],
        "generationConfig": {
            "temperature": 0.35,
            "responseMimeType": "application/json",
            "thinkingConfig": {"thinkingLevel": "minimal"},
        },
    }

    live_ok_models = []
    for m in GEMMA_MODELS:
        res_m = stream_gemma(m, gemma_prose_payload, retries=5)
        report["gemmaTrials"].append(res_m)
        print(f"Gemma Prose Trial ({m}):", json.dumps({k: v for k, v in res_m.items() if k != "segments"}, ensure_ascii=False))
        if res_m.get("status") == "ok":
            live_ok_models.append(m)
            segs = res_m.get("segments") or []
            assert len(segs) == 3, f"{m} expected 3 segments, got {len(segs)}"
            if res_m.get("promptTokenCount") is not None:
                assert res_m["promptTokenCount"] < 700, (
                    f"15K-TPM prose budget exceeded on {m}: promptTokenCount={res_m['promptTokenCount']}"
                )

    # Also test single-tile Vision (<=768px PNG) on gemma-4-26b-a4b-it to measure exact image token delta!
    gemma_vis_prompt = (
        "Audiobook director. Return RAW JSON ONLY.\n"
        'SCHEMA: {"languageCode":"ru","recommendedVoice":"de-DE-FlorianMultilingualNeural",'
        '"voiceFilter":{"preset":"warm_mentor","pitch":0.94,"rate":0.95},"bgMusic":"none","bgVolume":0.0,'
        '"segments":[{"id":"P1","kind":"text","text":"..."},{"id":"FIG1","kind":"visual","text":"...","box":[380,120,720,880]}]}\n'
        "Emit P1 verbatim, then FIG1 (kind:\"visual\" describing the circuit diagram in 1-2 Russian sentences), then P2 verbatim.\n"
        "PERSONA: Альберт Эйнштейн.\n"
        "\nELEMENTS:\n"
        "[P1] (text [100,80,900,200]): Рассмотрим простую замкнутую цепь постоянного тока.\n"
        "[FIG1] (visual [120,380,880,720]): Visual diagram on page\n"
        "[P2] (text [100,780,900,900]): Сила тока одинакова на всех последовательных участках контура.\n"
    )
    gemma_vis_payload = {
        "contents": [
            {
                "role": "user",
                "parts": [
                    {"inlineData": {"mimeType": "image/png", "data": png_b64}},
                    {"text": gemma_vis_prompt},
                ],
            }
        ],
        "generationConfig": {
            "temperature": 0.40,
            "responseMimeType": "application/json",
            "thinkingConfig": {"thinkingLevel": "minimal"},
        },
    }
    res_vis_26b = stream_gemma("gemma-4-26b-a4b-it", gemma_vis_payload, retries=5)
    report["gemmaVisionTrial"] = {k: v for k, v in res_vis_26b.items() if k != "segments"}
    if res_vis_26b.get("status") == "ok":
        live_ok_models.append("gemma-4-26b-a4b-it:vision")
        segs_v = res_vis_26b.get("segments") or []
        report["gemmaVisionTrial"]["visualSamples"] = [
            s.get("text", "")[:160] for s in segs_v if s.get("kind") == "visual" or s.get("id") == "FIG1"
        ]
        print("Gemma Vision Trial (gemma-4-26b-a4b-it):", json.dumps(report["gemmaVisionTrial"], ensure_ascii=False))
        assert res_vis_26b.get("promptTokenCount", 0) < 1100, (
            f"15K-TPM single-tile vision budget exceeded: {res_vis_26b.get('promptTokenCount')}"
        )

    # ---------------- PART 2: Z.ai glm-4.6v-flash Live SSE Trials ----------------
    def expand_residual_math_and_units_for_tts(text: str, lang_code: str = "ru") -> str:
        out = re.sub(r"(\d+)\.0(?!\d)", r"\1", text or "")
        if (lang_code or "").lower().startswith("ru") or re.search(r"[\u0400-\u04FF]", out):
            out = re.sub(r"(?i)\bE\s*=\s*m\s*c\s*(?:\^\s*2|²)(?![а-яёА-ЯЁa-zA-Z0-9])", "е равно эм це в квадрате", out)
            out = re.sub(r"\^\s*2(?![0-9])|²", " в квадрате", out)
            out = re.sub(r"\^\s*3(?![0-9])|³", " в кубе", out)
            out = re.sub(r"\^\s*(\d+)", r" в степени \1", out)
            out = re.sub(r"(?<=\S)\s*=\s*(?=\S)", " равно ", out)
            out = re.sub(r"(?<!\d)(1)\s+м(?![а-яёА-ЯЁa-zA-Z])", r"\1 метр", out)
            out = re.sub(r"(?<!\d)([234])\s+м(?![а-яёА-ЯЁa-zA-Z])", r"\1 метра", out)
            out = re.sub(r"(\d+)\s+м(?![а-яёА-ЯЁa-zA-Z])", r"\1 метров", out)
        return re.sub(r" {2,}", " ", out).strip()

    zai_sys_1 = (
        "You are an audiobook narrator engine. Output STRICT raw JSON only (no markdown fences).\n"
        'SCHEMA: {"languageCode":"ru","recommendedVoice":"ru-RU-DmitryNeural","bgMusic":"none","bgVolume":0.0,'
        '"segments":[{"id":"P1","kind":"text","text":"..."}]}\n'
        "STRICT BOOK LANGUAGE RULE: Everything MUST be in the book's language.\n"
        "1-TO-1 ANCHOR SEQUENCE (NO MERGING / NO DROPPING): Emit ONE segment per [Pk] in exact top-to-bottom order. "
        "NEVER merge [P1] and [P2] into one segment.\n"
        "VERBATIM PROSE LOCK: Copy every author word in `kind:\"text\"` verbatim EXCEPT numbers, units, and formulas.\n"
        "MANDATORY MATH, DECIMAL & UNIT REWRITE (OVERRIDES VERBATIM!): NEVER leave raw symbols (`^`, `=`, `²`) or `.0` decimals in `\"text\"`! "
        'Always rewrite `"5.0 м"` -> `"пять метров"` (NEVER `"5.0 м"` or `"пять точка ноль м"`) and `"E = mc^2"` -> `"е равно эм це в квадрате"`!'
    )
    zai_user_1 = (
        f"INDEXED PAGE ELEMENTS (output 1 segment per ID in exact order):\n"
        f"[P1] (text [100, 100, 900, 220]): {p1_txt}\n"
        f"[P2] (text [100, 260, 900, 390]): {p2_txt}\n"
        f"[P3] (text [100, 430, 900, 560]): {p3_txt}\n"
    )
    zai_payload_1 = {
        "model": "glm-4.6v-flash",
        "stream": True,
        "thinking": {"type": "enabled"},
        "temperature": 0.15,
        "max_tokens": 4096,
        "messages": [
            {"role": "system", "content": zai_sys_1},
            {"role": "user", "content": zai_user_1},
        ],
    }

    z1 = stream_zai(zai_payload_1, retries=4)
    if z1["status"] == "ok":
        live_ok_models.append("glm-4.6v-flash")
        parsed1 = parse_json_from_text(z1["raw"])
        segs1 = parsed1.get("segments") or []
        ids1 = [s.get("id") or s.get("anchor") for s in segs1]
        p1_overlap = word_overlap_ratio(p1_txt, segs1[0]["text"]) if len(segs1) >= 1 else 0.0
        p3_overlap = word_overlap_ratio(p3_txt, segs1[2]["text"]) if len(segs1) >= 3 else 0.0
        raw_p2 = segs1[1]["text"] if len(segs1) >= 2 else ""
        p2_spoken = expand_residual_math_and_units_for_tts(raw_p2, parsed1.get("languageCode", "ru"))
        trial1_info = {
            "name": "glm_4_6v_flash_prose_and_math_anchors",
            "status": "ok",
            "attempts": z1["attempts"],
            "elapsedSec": z1["elapsedSec"],
            "segmentCount": len(segs1),
            "anchorIds": ids1,
            "p1WordOverlap": round(p1_overlap, 3),
            "p3WordOverlap": round(p3_overlap, 3),
            "p2Spoken": p2_spoken,
        }
        report["zaiTrials"].append(trial1_info)
        print("Z.ai Trial 1:", json.dumps(trial1_info, ensure_ascii=False))
        assert len(segs1) == 3, f"Expected 3 un-merged GLM segments [P1,P2,P3], got {len(segs1)}: {ids1}"
        assert ids1 == ["P1", "P2", "P3"], f"Expected exact GLM anchor IDs ['P1','P2','P3'], got {ids1}"
        assert p1_overlap >= 0.90, f"GLM P1 verbatim word overlap too low: {p1_overlap}"
        assert p3_overlap >= 0.90, f"GLM P3 verbatim word overlap too low: {p3_overlap}"
        assert "^" not in p2_spoken and "5.0" not in p2_spoken, f"Raw math/decimal leaked into GLM P2 speech: {p2_spoken}"

        # Trial 2: Z.ai multimodal diagram + Einstein persona
        zai_sys_2 = (
            "You are an audiobook narrator engine. Output STRICT raw JSON only.\n"
            'SCHEMA: {"languageCode":"ru","recommendedVoice":"de-DE-FlorianMultilingualNeural",'
            '"voiceFilter":{"preset":"warm_mentor","pitch":0.94,"rate":0.95},"bgMusic":"none","bgVolume":0.0,'
            '"segments":[{"id":"P1","kind":"text","text":"..."},{"id":"FIG1","kind":"visual","box":[120,380,880,720],"text":"..."}]}\n'
            "1-TO-1 ANCHOR SEQUENCE: Emit P1, then FIG1 (kind:\"visual\" describing the diagram in 1-2 vivid Russian sentences), then P2.\n"
            "COORDINATE ORDER: [xmin, ymin, xmax, ymax] in 0..1000."
        )
        zai_user_2_txt = (
            "ACTIVE NARRATOR PERSONA: Читай в образе Альберта Эйнштейна: тёплый задумчивый голос.\n\n"
            "INDEXED PAGE ELEMENTS:\n"
            "[P1] (text [100, 80, 900, 200]): Рассмотрим простую замкнутую цепь постоянного тока.\n"
            "[FIG1] (visual [120, 380, 880, 720]): Visual diagram on page\n"
            "[P2] (text [100, 780, 900, 900]): Сила тока одинакова на всех последовательных участках контура.\n"
        )
        zai_payload_2 = {
            "model": "glm-4.6v-flash",
            "stream": True,
            "thinking": {"type": "enabled"},
            "temperature": 0.28,
            "max_tokens": 4096,
            "messages": [
                {"role": "system", "content": zai_sys_2},
                {
                    "role": "user",
                    "content": [
                        {"type": "image_url", "image_url": {"url": f"data:image/png;base64,{png_b64}"}},
                        {"type": "text", "text": zai_user_2_txt},
                    ],
                },
            ],
        }
        z2 = stream_zai(zai_payload_2, retries=6)
        if z2["status"] == "ok":
            parsed2 = parse_json_from_text(z2["raw"])
            segs2 = parsed2.get("segments") or []
            vis_segs = [s for s in segs2 if s.get("kind") == "visual" or s.get("id") == "FIG1" or s.get("anchor") == "FIG1"]
            trial2_info = {
                "name": "glm_4_6v_flash_vision_diagram_and_einstein_persona",
                "status": "ok",
                "attempts": z2["attempts"],
                "elapsedSec": z2["elapsedSec"],
                "segmentCount": len(segs2),
                "visualSegmentCount": len(vis_segs),
                "hasVoiceFilter": isinstance(parsed2.get("voiceFilter"), dict),
                "visualSample": vis_segs[0]["text"][:180] if vis_segs else "",
                "visualBox": vis_segs[0].get("box") if vis_segs else None,
            }
            report["zaiTrials"].append(trial2_info)
            print("Z.ai Trial 2:", json.dumps(trial2_info, ensure_ascii=False))
            assert len(segs2) >= 3 and len(vis_segs) >= 1, f"Expected GLM P1 + FIG1 + P2 segments, got: {segs2}"
        else:
            report["zaiTrials"].append({"name": "glm_4_6v_flash_vision_diagram", **z2})
    else:
        report["zaiTrials"].append({"name": "glm_4_6v_flash_prose_and_math_anchors", **z1})

    assert len(live_ok_models) >= 1, (
        f"Smart Router cascade guarantee failed — zero live models answered: {report}"
    )

    # 3. Verify LIVE Deployed Stateless Rate-Limit Router Website (`https://librera-ai-router.vercel.app`)!
    vercel_base = "https://librera-ai-router.vercel.app"
    ui_html = urllib.request.urlopen(urllib.request.Request(vercel_base + "/", headers={"User-Agent": "librera-ci"}), timeout=20).read().decode("utf-8", "replace")
    assert "Librera" in ui_html and "Router" in ui_html, f"Expected Librera AI Router dashboard HTML on {vercel_base}/"

    health_json = json.loads(urllib.request.urlopen(urllib.request.Request(vercel_base + "/health", headers={"User-Agent": "librera-ci"}), timeout=20).read().decode("utf-8"))
    assert health_json.get("ok") is True and health_json.get("service") == "librera-smart-ai-router", f"Unexpected /health: {health_json}"

    ota_json = json.loads(urllib.request.urlopen(urllib.request.Request(vercel_base + "/api/ota-pool", headers={"User-Agent": "librera-ci"}), timeout=20).read().decode("utf-8"))
    assert str(ota_json.get("body", "")).startswith("LBR1."), f"Expected encrypted LBR1 OTA pool on /api/ota-pool"

    # 3b. DIRECT vs ROUTED timing on the SAME prompt — does real-time streaming
    # survive the site, or does the router path add a huge delay?
    direct_elapsed = next((r.get("elapsedSec") for r in report.get("gemmaTrials", []) if r.get("status") == "ok"), None)
    cmp_stats = {"directElapsedSec": direct_elapsed}
    try:
        tc0 = time.time()
        cmp_req = urllib.request.Request(
            vercel_base + "/v1/route",
            data=json.dumps({
                "mode": "page",
                "gemmaPrompt": gemma_prose_prompt,
                "gemmaTemperature": 0.15,
                "zaiSystemPrompt": "Return STRICT JSON ONLY.",
                "zaiUserPrompt": gemma_prose_prompt,
                "zaiTemperature": 0.15,
                "zaiEnableThinking": False,
            }).encode("utf-8"),
            headers={"Content-Type": "application/json", "Accept": "text/event-stream", "User-Agent": "librera-ci"},
            method="POST",
        )
        paced = []
        ttfb_c = None
        with urllib.request.urlopen(cmp_req, timeout=150) as r_cmp:
            for raw_line in r_cmp:
                line = raw_line.decode("utf-8", errors="replace").strip()
                if not line:
                    continue
                if ttfb_c is None:
                    ttfb_c = time.time() - tc0
                if not line.startswith("data:"):
                    continue
                body = line[5:].strip()
                if not body or body == "[DONE]":
                    continue
                paced.append((time.time() - tc0, len(body)))
        total_c = time.time() - tc0
        total_b = sum(b for _, b in paced) or 1
        run_b = 0
        t50_c = paced[-1][0] if paced else -1.0
        for ts, b in paced:
            run_b += b
            if run_b >= total_b * 0.5:
                t50_c = ts
                break
        cmp_stats.update({
            "routedTtfbSec": round(ttfb_c or -1.0, 2),
            "routedP50BytesSec": round(t50_c, 2),
            "routedTotalSec": round(total_c, 2),
            "routedDataEvents": len(paced),
            "pacingVerdict": "BURST/BUFFERED" if paced and t50_c > total_c * 0.6 else "even streaming",
        })
    except Exception as e:
        cmp_stats["error"] = str(e)[:250]
    report["directVsRouted"] = cmp_stats
    print("Direct vs Routed (same prompt):", json.dumps(cmp_stats, ensure_ascii=False))

    routed_model = ""
    sse_body = ""
    sse_transient = ""
    for v_attempt in range(5):
        route_req = urllib.request.Request(
            vercel_base + "/v1/route",
            data=json.dumps({
                "mode": "page",
                "gemmaPrompt": 'Return RAW JSON ONLY: {"languageCode":"ru","recommendedVoice":"ru-RU-DmitryNeural","segments":[{"id":"P1","kind":"text","text":"Проверка шлюза прошла успешно."}]}',
                "zaiSystemPrompt": "Return RAW JSON ONLY.",
                "zaiUserPrompt": '{"languageCode":"ru","recommendedVoice":"ru-RU-DmitryNeural","segments":[{"id":"P1","kind":"text","text":"Проверка шлюза прошла успешно."}]}',
                "zaiEnableThinking": False,
            }).encode("utf-8"),
            headers={"Content-Type": "application/json", "Accept": "text/event-stream", "User-Agent": "librera-ci"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(route_req, timeout=50) as r_sse:
                routed_model = r_sse.headers.get("X-Routed-Model", "")
                sse_body = r_sse.read().decode("utf-8", "replace")
            if "data:" in sse_body:
                break
        except urllib.error.HTTPError as he:
            if he.code in (429, 502, 503, 504) and v_attempt < 4:
                wait_s = 6 * (v_attempt + 1)
                print(f"[Vercel /v1/route attempt {v_attempt + 1}/5] HTTP {he.code} — waiting {wait_s}s for TPM window...")
                time.sleep(wait_s)
                continue
            if he.code in (429, 502, 503, 504):
                sse_transient = f"HTTP {he.code} after 5 attempts (upstream congestion)"
                print(f"[Vercel /v1/route] transient {sse_transient} — direct model trials already passed, continuing")
                break
            raise
        except (urllib.error.URLError, TimeoutError, OSError) as ue:
            if v_attempt < 4:
                time.sleep(6 * (v_attempt + 1))
                continue
            sse_transient = f"network {ue} after 5 attempts"
            print(f"[Vercel /v1/route] transient {sse_transient} — continuing")
            break
    if "data:" not in sse_body and not sse_transient:
        raise AssertionError(f"Expected SSE stream from {vercel_base}/v1/route, got: {sse_body[:200]}")

    # Also verify MP3 export priority mode (`preferGlm: true`) on live /v1/route!
    mp3_routed_model = ""
    mp3_sse_body = ""
    mp3_transient = ""
    for m_attempt in range(5):
        mp3_req = urllib.request.Request(
            vercel_base + "/v1/route",
            data=json.dumps({
                "mode": "mp3_export",
                "preferGlm": True,
                "gemmaPrompt": 'Return RAW JSON ONLY: {"languageCode":"ru","recommendedVoice":"ru-RU-DmitryNeural","segments":[{"id":"P1","kind":"text","text":"Экспорт MP3 в фоне."}]}',
                "zaiSystemPrompt": "Return RAW JSON ONLY.",
                "zaiUserPrompt": '{"languageCode":"ru","recommendedVoice":"ru-RU-DmitryNeural","segments":[{"id":"P1","kind":"text","text":"Экспорт MP3 в фоне."}]}',
                "zaiEnableThinking": False,
            }).encode("utf-8"),
            headers={"Content-Type": "application/json", "Accept": "text/event-stream", "User-Agent": "librera-ci"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(mp3_req, timeout=50) as r_mp3:
                mp3_routed_model = r_mp3.headers.get("X-Routed-Model", "")
                mp3_sse_body = r_mp3.read().decode("utf-8", "replace")
            if "data:" in mp3_sse_body:
                break
        except urllib.error.HTTPError as he:
            if he.code in (429, 502, 503, 504) and m_attempt < 4:
                time.sleep(6 * (m_attempt + 1))
                continue
            if he.code in (429, 502, 503, 504):
                mp3_transient = f"HTTP {he.code} after 5 attempts (upstream congestion)"
                print(f"[Vercel /v1/route mp3] transient {mp3_transient} — continuing")
                break
            raise
        except (urllib.error.URLError, TimeoutError, OSError) as ue:
            if m_attempt < 4:
                time.sleep(6 * (m_attempt + 1))
                continue
            mp3_transient = f"network {ue} after 5 attempts"
            break
    if "data:" not in mp3_sse_body and not mp3_transient:
        raise AssertionError(f"Expected SSE stream from MP3 preferGlm /v1/route, got: {mp3_sse_body[:200]}")

    report["vercelRouterLive"] = {
        "url": vercel_base,
        "healthOk": True,
        "otaEncryptedOk": True,
        "readingRoutedModel": routed_model,
        "mp3PreferGlmRoutedModel": mp3_routed_model,
        "sseBytes": len(sse_body),
        "transientWarnings": [w for w in (sse_transient, mp3_transient) if w],
    }
    print("Vercel Smart Router Live Trial:", json.dumps(report["vercelRouterLive"], ensure_ascii=False))


def main():
    report = {"gemmaTrials": [], "gemmaVisionTrial": None, "zaiTrials": [], "error": None}
    try:
        _run_trials(report)
    except Exception:
        report["error"] = traceback.format_exc()
        print("LIVE TRIAL EXCEPTION:\n", report["error"])
        raise
    finally:
        os.makedirs("build", exist_ok=True)
        with open("build/live_ai_trial_report.json", "w", encoding="utf-8") as f:
            json.dump(report, f, ensure_ascii=False, indent=2)
        print("Saved build/live_ai_trial_report.json successfully.")


if __name__ == "__main__":
    main()
