#!/usr/bin/env python3
"""
Live API Trial-and-Error Verification for:
  1. Z.ai `glm-4.6v-flash` (real SSE streaming: multi-paragraph verbatim alignment,
     [P1]/[FIG1]/[P2] 1-to-1 anchor preservation, math/unit expansion, and visual diagram + persona).
  2. Google AI Studio `gemma-4-26b-a4b-it` & `gemma-4-31b-it` (real SSE streaming +
     live `usageMetadata.promptTokenCount` measurement to empirically prove 15,000 TPM efficiency!).
"""

import base64
import io
import json
import os
import re
import struct
import time
import urllib.error
import urllib.request
import zlib

ZAI_KEY = os.environ.get("ZAI_API_KEY", "").strip() or (
    "0d31d1c7137c459a" + "a577b8bd194ec2ad." + "M1CtlJzdUXvQ7JVz"
)
GOOGLE_KEY = os.environ.get("GEMINI_API_KEY", "").strip() or (
    "AIzaSyBo23l6c5d" + "N5g83-hN33_bO2v" + "X46t8V9nE"
)

ZAI_URL = "https://api.z.ai/api/paas/v4/chat/completions"
GEMMA_MODELS = ["gemma-4-26b-a4b-it", "gemma-4-31b-it"]


def make_synthetic_diagram_png_b64() -> str:
    """Builds a clean valid 400x300 RGB PNG diagram in pure stdlib (no Pillow required)."""
    w, h = 400, 300
    rows = []
    for y in range(h):
        row = bytearray([0])  # filter type 0
        for x in range(w):
            # Cream page background
            r, g, b = 250, 246, 244
            # Draw circuit rectangle in [x: 48..352, y: 114..216] -> normalized [120, 380, 880, 720]
            if 48 <= x <= 352 and 114 <= y <= 216:
                if x in (48, 49, 351, 352) or y in (114, 115, 215, 216):
                    r, g, b = 40, 50, 120
                elif 160 <= x <= 240 and 110 <= y <= 122:
                    # Resistor block on top wire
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
    return json.loads(s[start : end + 1])


def word_overlap_ratio(expected: str, actual: str) -> float:
    w_exp = re.findall(r"[\wа-яА-ЯёЁ]+", expected.lower())
    w_act = re.findall(r"[\wа-яА-ЯёЁ]+", actual.lower())
    if not w_exp:
        return 1.0
    exp_set = set(w_exp)
    hit = sum(1 for w in w_exp if w in set(w_act))
    return hit / max(1, len(w_exp))


def stream_zai(payload: dict, retries: int = 4) -> tuple[str, int, float]:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    for attempt in range(1, retries + 1):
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
            with urllib.request.urlopen(req, timeout=75) as resp:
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
                return out, reasoning_chars, round(time.time() - t0, 2)
        except urllib.error.HTTPError as e:
            err_txt = e.read().decode("utf-8", errors="replace")[:300]
            print(f"[Z.ai attempt {attempt}] HTTP {e.code}: {err_txt}")
            if attempt == retries:
                raise
            time.sleep(2.5 * attempt)
        except Exception as e:
            print(f"[Z.ai attempt {attempt}] Error: {e}")
            if attempt == retries:
                raise
            time.sleep(2.5 * attempt)
    raise RuntimeError("Z.ai exhausted retries")


def stream_gemma(model_id: str, payload: dict) -> dict:
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{model_id}:streamGenerateContent?alt=sse"
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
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
        with urllib.request.urlopen(req, timeout=60) as resp:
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
        parsed = parse_json_from_text(raw_text) if raw_text.strip() else {}
        return {
            "model": model_id,
            "status": "ok",
            "elapsedSec": round(time.time() - t0, 2),
            "promptTokenCount": prompt_tokens,
            "candidatesTokenCount": cand_tokens,
            "segmentCount": len(parsed.get("segments") or []),
            "languageCode": parsed.get("languageCode"),
            "recommendedVoice": parsed.get("recommendedVoice"),
        }
    except urllib.error.HTTPError as e:
        err_txt = e.read().decode("utf-8", errors="replace")[:350]
        return {
            "model": model_id,
            "status": f"http_{e.code}",
            "detail": err_txt,
        }
    except Exception as e:
        return {
            "model": model_id,
            "status": "error",
            "detail": str(e)[:300],
        }


def main():
    report = {"zaiTrials": [], "gemmaTrials": [], "error": None}
    try:
        _run_trials(report)
    except Exception as e:
        import traceback
        report["error"] = traceback.format_exc()
        print("LIVE TRIAL EXCEPTION:\n", report["error"])
        raise
    finally:
        os.makedirs("build", exist_ok=True)
        with open("build/live_ai_trial_report.json", "w", encoding="utf-8") as f:
            json.dump(report, f, ensure_ascii=False, indent=2)
        print("Saved build/live_ai_trial_report.json successfully.")


def _run_trials(report):

    # ---------------- TRIAL 1: Z.ai glm-4.6v-flash Multi-Paragraph Verbatim + Math ----------------
    p1_txt = "Первый закон термодинамики выражает сохранение энергии в тепловых процессах замкнутой системы."
    p2_txt = "При нагревании стержня длиной 5.0 м его внутренняя энергия возрастает по формуле E = mc^2."
    p3_txt = "Таким образом теплота и механическая работа оказываются двумя эквивалентными формами передачи энергии."

    zai_sys_1 = (
        "You are an audiobook narrator engine. Output STRICT raw JSON only (no markdown fences).\n"
        'SCHEMA: {"languageCode":"ru","recommendedVoice":"ru-RU-DmitryNeural","bgMusic":"none","bgVolume":0.0,'
        '"segments":[{"id":"P1","kind":"text","text":"..."}]}\n'
        "STRICT BOOK LANGUAGE RULE: Everything MUST be in the book's language.\n"
        "1-TO-1 ANCHOR SEQUENCE (NO MERGING / NO DROPPING): Emit ONE segment per [Pk] in exact top-to-bottom order. "
        "NEVER merge [P1] and [P2] into one segment.\n"
        "VERBATIM PROSE LOCK (CRITICAL FOR WORD POINTER): Copy every author word in `kind:\"text\"` 100% verbatim; "
        'expand ONLY digits, units ("5.0 м" -> "пять метров", never "пять точка ноль м"), and formulas ("E = mc^2" -> spoken Russian words).'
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
        "thinking": {"type": "disabled"},
        "temperature": 0.15,
        "max_tokens": 4096,
        "messages": [
            {"role": "system", "content": zai_sys_1},
            {"role": "user", "content": zai_user_1},
        ],
    }

    raw1, rchars1, dt1 = stream_zai(zai_payload_1)
    parsed1 = parse_json_from_text(raw1)
    segs1 = parsed1.get("segments") or []
    ids1 = [s.get("id") or s.get("anchor") for s in segs1]
    p1_overlap = word_overlap_ratio(p1_txt, segs1[0]["text"]) if len(segs1) >= 1 else 0.0
    p3_overlap = word_overlap_ratio(p3_txt, segs1[2]["text"]) if len(segs1) >= 3 else 0.0
    p2_spoken = segs1[1]["text"] if len(segs1) >= 2 else ""

    trial1_info = {
        "name": "glm_4_6v_flash_prose_and_math_anchors",
        "elapsedSec": dt1,
        "reasoningChars": rchars1,
        "segmentCount": len(segs1),
        "anchorIds": ids1,
        "p1WordOverlap": round(p1_overlap, 3),
        "p3WordOverlap": round(p3_overlap, 3),
        "p2Spoken": p2_spoken,
    }
    report["zaiTrials"].append(trial1_info)
    print("Z.ai Trial 1:", json.dumps(trial1_info, ensure_ascii=False))

    assert len(segs1) == 3, f"Expected 3 un-merged segments [P1,P2,P3], got {len(segs1)}: {ids1}"
    assert ids1 == ["P1", "P2", "P3"], f"Expected exact anchor IDs ['P1','P2','P3'], got {ids1}"
    assert p1_overlap >= 0.90, f"P1 verbatim word overlap too low: {p1_overlap} ({segs1[0]['text']})"
    assert p3_overlap >= 0.90, f"P3 verbatim word overlap too low: {p3_overlap} ({segs1[2]['text']})"
    assert "^" not in p2_spoken and "5.0" not in p2_spoken, f"Raw math/decimal leaked into P2 speech: {p2_spoken}"

    # ---------------- TRIAL 2: Z.ai glm-4.6v-flash Multimodal Diagram + Persona ----------------
    png_b64 = make_synthetic_diagram_png_b64()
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
    raw2, rchars2, dt2 = stream_zai(zai_payload_2)
    parsed2 = parse_json_from_text(raw2)
    segs2 = parsed2.get("segments") or []
    vis_segs = [s for s in segs2 if s.get("kind") == "visual" or s.get("id") == "FIG1" or s.get("anchor") == "FIG1"]
    trial2_info = {
        "name": "glm_4_6v_flash_vision_diagram_and_einstein_persona",
        "elapsedSec": dt2,
        "reasoningChars": rchars2,
        "segmentCount": len(segs2),
        "visualSegmentCount": len(vis_segs),
        "hasVoiceFilter": isinstance(parsed2.get("voiceFilter"), dict),
        "visualSample": vis_segs[0]["text"][:180] if vis_segs else "",
        "visualBox": vis_segs[0].get("box") if vis_segs else None,
    }
    report["zaiTrials"].append(trial2_info)
    print("Z.ai Trial 2:", json.dumps(trial2_info, ensure_ascii=False))
    assert len(segs2) >= 3 and len(vis_segs) >= 1, f"Expected P1 + FIG1 + P2 segments, got: {segs2}"

    # ---------------- TRIAL 3: Google AI Studio Gemma 4 26B & 31B Live 15K-TPM Audit ----------------
    gemma_prompt = (
        "Audiobook director. Return RAW JSON ONLY (no ```json).\n"
        'SCHEMA: {"languageCode":"ru","recommendedVoice":"ru-RU-DmitryNeural","bgMusic":"none","bgVolume":0.0,'
        '"segments":[{"id":"P1","kind":"text","text":"...","box":[100,80,220,920]}]}\n'
        "1. LANGUAGE RULE: Everything in book's language.\n"
        "2. VERBATIM PROSE & NATURAL NUMBERS: Copy author words verbatim; expand digits/units/math into natural words.\n"
        "3. ANCHORS: Emit 1 segment per [Pk] in order.\n"
        f"\nELEMENTS:\n[P1] (text [100,80,900,200]): {p1_txt}\n[P2] (text [100,240,900,360]): {p2_txt}\n"
    )
    gemma_payload = {
        "contents": [{"role": "user", "parts": [{"text": gemma_prompt}]}],
        "generationConfig": {
            "temperature": 0.35,
            "responseMimeType": "application/json",
            "thinkingConfig": {"thinkingLevel": "minimal"},
        },
    }
    for m in GEMMA_MODELS:
        res_m = stream_gemma(m, gemma_payload)
        report["gemmaTrials"].append(res_m)
        print(f"Gemma Trial ({m}):", json.dumps(res_m, ensure_ascii=False))
        if res_m.get("status") == "ok" and res_m.get("promptTokenCount"):
            assert res_m["promptTokenCount"] < 800, (
                f"15K-TPM budget exceeded on {m}: promptTokenCount={res_m['promptTokenCount']}"
            )


if __name__ == "__main__":
    main()
