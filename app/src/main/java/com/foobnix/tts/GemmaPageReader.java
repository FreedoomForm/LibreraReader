package com.foobnix.tts;

import android.graphics.RectF;
import android.util.Base64;

import com.foobnix.android.utils.LOG;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public final class GemmaPageReader {

    public static final String MODEL_ID = "gemma-4-26b-a4b-it";
    private static final String ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models/" + MODEL_ID + ":generateContent";
    private static final MediaType JSON_MEDIA = MediaType.parse("application/json; charset=utf-8");

    private static final OkHttpClient HTTP_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .build();

    private static final byte KEY_MASK = 0x5a;
    private static final byte[] EMBEDDED_KEY_BYTES = /* GEMINI_KEY_BYTES */ new byte[] { 27, 19, 32, 59, 9, 35, 30, 0, 12, 8, 105, 111, 18, 51, 29, 12, 27, 21, 50, 19, 24, 31, 9, 5, 48, 49, 48, 46, 42, 20, 14, 0, 41, 18, 59, 53, 0, 55, 49 };

    public static String getEffectiveApiKey() {
        try {
            String userKey = com.foobnix.model.AppState.get().geminiApiKey;
            if (com.foobnix.android.utils.TxtUtils.isNotEmpty(userKey)) {
                return userKey.trim();
            }
        } catch (Throwable ignored) {}

        try {
            String sysProp = System.getProperty("gemini.api.key");
            if (com.foobnix.android.utils.TxtUtils.isNotEmpty(sysProp)) {
                return sysProp.trim();
            }
        } catch (Throwable ignored) {}

        try {
            java.io.File[] candidates = new java.io.File[] {
                new java.io.File("/sdcard/gemini_key.txt"),
                new java.io.File("/storage/emulated/0/gemini_key.txt")
            };
            for (java.io.File f : candidates) {
                if (f.exists() && f.canRead()) {
                    try (java.io.BufferedReader br = new java.io.BufferedReader(
                            new java.io.InputStreamReader(new java.io.FileInputStream(f), java.nio.charset.StandardCharsets.UTF_8))) {
                        StringBuilder sb = new StringBuilder();
                        String line;
                        while ((line = br.readLine()) != null) {
                            sb.append(line);
                        }
                        String content = sb.toString().trim();
                        if (com.foobnix.android.utils.TxtUtils.isNotEmpty(content)) {
                            return content;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        if (EMBEDDED_KEY_BYTES != null && EMBEDDED_KEY_BYTES.length > 0) {
            byte[] decoded = new byte[EMBEDDED_KEY_BYTES.length];
            for (int i = 0; i < EMBEDDED_KEY_BYTES.length; i++) {
                decoded[i] = (byte) (EMBEDDED_KEY_BYTES[i] ^ KEY_MASK);
            }
            return new String(decoded, java.nio.charset.StandardCharsets.UTF_8).trim();
        }
        return "";
    }

    // Cache only the most recently analyzed page so Pause/Resume on the SAME page is instant.
    // Never pre-fetches other pages.
    private static volatile String lastCacheKey = null;
    private static volatile PageResult lastCacheResult = null;

    public static final class Segment {
        public final boolean isVisual;
        public final String text;
        public final RectF box; // normalized 0..1 page coordinates, or null

        public Segment(boolean isVisual, String text, RectF box) {
            this.isVisual = isVisual;
            this.text = text;
            this.box = box;
        }
    }

    public static final class PageResult {
        public final String languageCode;
        public final String recommendedVoice;
        public final VoiceFilterEngine.Params voiceFilter;
        public final List<Segment> segments;

        public PageResult(String languageCode, String recommendedVoice, List<Segment> segments) {
            this(languageCode, recommendedVoice, VoiceFilterEngine.Params.NEUTRAL, segments);
        }

        public PageResult(
                String languageCode,
                String recommendedVoice,
                VoiceFilterEngine.Params voiceFilter,
                List<Segment> segments) {
            this.languageCode = languageCode;
            this.recommendedVoice = recommendedVoice;
            this.voiceFilter = voiceFilter != null ? voiceFilter : VoiceFilterEngine.Params.NEUTRAL;
            this.segments = segments;
        }
    }

    public static final class AuthException extends IOException {
        public AuthException(String msg) {
            super(msg);
        }
    }

    public static final class CancelledException extends IOException {
        public CancelledException() {
            super("Cancelled");
        }
    }

    private GemmaPageReader() {
    }

    public static void clearCache() {
        lastCacheKey = null;
        lastCacheResult = null;
    }

    public static boolean isPageCachedOnDisk(
            final String bookPath,
            final int pageNumber,
            final String rawText,
            final String customPrompt) {
        String diskKey = TtsPageDiskCache.buildGemmaKey(bookPath, pageNumber, rawText, customPrompt);
        if (diskKey.equals(lastCacheKey) && lastCacheResult != null) {
            return true;
        }
        return TtsPageDiskCache.hasGemmaPage(diskKey);
    }

    public static PageResult analyzePage(
            final String apiKey,
            final String bookPath,
            final int pageNumber,
            final byte[] pageJpegBytes,
            final String rawText,
            final String configuredVoice,
            final String customPrompt,
            final EdgeTtsClient.CancelCheck cancel) throws IOException {

        if (cancel != null && cancel.isCancelled()) {
            throw new CancelledException();
        }

        final String trimmedText = rawText == null ? "" : rawText.trim();
        final String safeText = trimmedText.length() > 9000 ? trimmedText.substring(0, 9000) : trimmedText;
        final String safePrompt = customPrompt == null ? "" : customPrompt.trim();
        final String diskKey = TtsPageDiskCache.buildGemmaKey(bookPath, pageNumber, safeText, safePrompt);

        if (diskKey.equals(lastCacheKey) && lastCacheResult != null) {
            return lastCacheResult;
        }

        PageResult diskCached = TtsPageDiskCache.getGemmaPage(diskKey);
        if (diskCached != null && !diskCached.segments.isEmpty()) {
            LOG.d("GemmaPageReader disk cache HIT for page", pageNumber);
            lastCacheKey = diskKey;
            lastCacheResult = diskCached;
            return diskCached;
        }

        if (apiKey == null || apiKey.trim().isEmpty()) {
            throw new AuthException("Gemini API key is empty");
        }

        final String requestJson = buildRequestJson(pageJpegBytes, safeText, configuredVoice, safePrompt);
        final String cleanKey = apiKey.trim();

        int attempt = 0;
        while (true) {
            if (cancel != null && cancel.isCancelled()) {
                throw new CancelledException();
            }
            attempt++;
            final AtomicReference<Call> callRef = new AtomicReference<Call>();
            try {
                Request req = new Request.Builder()
                        .url(ENDPOINT)
                        .header("Content-Type", "application/json")
                        .header("x-goog-api-key", cleanKey)
                        .post(RequestBody.create(JSON_MEDIA, requestJson))
                        .build();

                Call call = HTTP_CLIENT.newCall(req);
                callRef.set(call);

                // Monitor cancellation while HTTP call is in flight
                Thread watcher = null;
                final boolean[] callFinished = new boolean[]{false};
                if (cancel != null) {
                    watcher = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            while (!callFinished[0]) {
                                if (cancel.isCancelled()) {
                                    Call c = callRef.get();
                                    if (c != null) {
                                        c.cancel();
                                    }
                                    return;
                                }
                                try {
                                    Thread.sleep(120);
                                } catch (InterruptedException ignored) {
                                    return;
                                }
                            }
                        }
                    }, "gemma-cancel-watch");
                    watcher.start();
                }

                int statusCode;
                String respBody;
                try (Response resp = call.execute()) {
                    statusCode = resp.code();
                    respBody = resp.body() != null ? resp.body().string() : "";
                } finally {
                    callFinished[0] = true;
                }

                if (cancel != null && cancel.isCancelled()) {
                    throw new CancelledException();
                }

                if (statusCode >= 200 && statusCode < 300) {
                    PageResult parsed = parseGeminiResponse(respBody, safePrompt);
                    if (parsed != null && !parsed.segments.isEmpty()) {
                        lastCacheKey = diskKey;
                        lastCacheResult = parsed;
                        TtsPageDiskCache.putGemmaPage(diskKey, parsed);
                        return parsed;
                    }
                    // Empty/malformed output on 200 - retry cleanly once or twice, otherwise fail over
                    if (attempt >= 3) {
                        throw new IOException("Gemma returned empty segments");
                    }
                } else if (statusCode == 400 || statusCode == 401 || statusCode == 403 || statusCode == 404) {
                    throw new AuthException("Gemini API error (" + statusCode + "): " + extractApiError(respBody));
                } else {
                    // 503 high demand, 429 rate limit, 500/502/504 transient errors -> retry indefinitely
                    LOG.d("GemmaPageReader retryable HTTP", statusCode, "attempt", attempt);
                }
            } catch (AuthException ae) {
                throw ae;
            } catch (CancelledException ce) {
                throw ce;
            } catch (IOException ioe) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new CancelledException();
                }
                LOG.d("GemmaPageReader network/retryable error attempt", attempt, ioe.getMessage());
            }

            // Exponential backoff capped at 10s (sliced every 150ms for instant pause/stop responsiveness)
            long delayMs = Math.min(10_000L, 1_500L * (1L << Math.min(attempt - 1, 3)));
            long end = System.currentTimeMillis() + delayMs;
            while (System.currentTimeMillis() < end) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new CancelledException();
                }
                try {
                    Thread.sleep(150);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new CancelledException();
                }
            }
        }
    }

    private static String buildRequestJson(byte[] pageJpegBytes, String rawText, String configuredVoice, String customPrompt) {
        try {
            final boolean hasCustomPrompt = customPrompt != null && !customPrompt.trim().isEmpty();
            StringBuilder prompt = new StringBuilder();
            prompt.append("You are preparing a SINGLE book/PDF page for natural spoken narration via Microsoft Edge TTS layered with our Real-Time Character Audio DSP Filter.\n")
                    .append("Inspect both the attached page image (if present) and the extracted OCR/HTML text below.\n\n")
                    .append("Tasks:\n")
                    .append("1. Detect the primary language in which this page should be spoken (`languageCode`, e.g. \"ru\", \"en\", \"uk\", \"de\", \"fr\", \"es\"). Match the page's language unless the user's custom instruction below explicitly asks for another language.\n")
                    .append("2. Recommend the best base Edge Neural voice matching that language and persona (`recommendedVoice`, e.g. \"ru-RU-DmitryNeural\", \"en-US-AndrewMultilingualNeural\", \"de-DE-FlorianMultilingualNeural\", \"de-DE-ConradNeural\", \"en-GB-RyanNeural\"). ")
                    .append("Note: Edge `*MultilingualNeural` voices (such as `de-DE-FlorianMultilingualNeural`, `en-US-AndrewMultilingualNeural`, `fr-FR-RemyMultilingualNeural`) can speak ANY language while carrying subtle native vocal character!");
            if (configuredVoice != null && !configuredVoice.trim().isEmpty()) {
                prompt.append(" (User preferred base voice: ").append(configuredVoice.trim()).append(").");
            }
            prompt.append("\n")
                    .append("3. Configure our Real-Time Audio DSP Voice Filter (`voiceFilter`) to sculpt the Edge TTS voice into the requested character or narrator in real time:\n")
                    .append("   - Edge TTS alone cannot impersonate specific historical figures or character timbres, so our audio engine runs a live PCM DSP filter chain controlled by your `voiceFilter` JSON object:\n")
                    .append("     * `pitch` (float 0.72..1.30, 1.0 = unchanged): fundamental voice pitch. Use ~0.85-0.90 for older/deeper male voices (e.g. Albert Einstein, wise professor), ~0.78-0.84 for deep dramatic bass, ~1.08-1.20 for younger/lighter voices.\n")
                    .append("     * `rate` (float 0.78..1.25, 1.0 = unchanged): speaking cadence multiplier. Use ~0.88-0.94 for thoughtful, reflective thinkers like Einstein.\n")
                    .append("     * `bassDb` (float -8.0..+8.0, 0.0 = flat): 145 Hz low-shelf chest resonance.\n")
                    .append("     * `midWarmthDb` (float -8.0..+8.0, 0.0 = flat): 420 Hz warm vocal body.\n")
                    .append("     * `presenceDb` (float -8.0..+8.0, 0.0 = flat): 2650 Hz vocal formant clarity/bite (slightly negative -1.5..-2.5 softens harsh digital edge for older voices).\n")
                    .append("     * `trebleDb` (float -10.0..+8.0, 0.0 = flat): 5800 Hz air / sibilance roll-off (-3.0..-6.0 gives warm vintage microphone character).\n")
                    .append("     * `warmthDrive` (float 0.0..0.75, 0.0 = clean): soft analog tube harmonic warmth (0.25..0.40 adds rich organic vocal texture).\n")
                    .append("     * `breathiness` (float 0.0..0.45, 0.0 = none): subtle aged/airy vocal texture (0.10..0.18 for elder voices).\n")
                    .append("     * `vibratoDepth` (float 0.0..0.60, 0.0 = none) & `vibratoHz` (float 4.5..6.5, default 5.1): subtle natural vocal-cord micro-tremor (0.20..0.32 at ~5.1 Hz lends realistic older-speaker warmth).\n")
                    .append("     * `roomMix` (float 0.0..0.40, 0.0 = dry): cozy acoustic study/hall ambience (0.10..0.18 for a warm study room).\n")
                    .append("     * `presetLabel` (string): short name of the vocal filter you designed (e.g. \"Albert Einstein\", \"Warm Storyteller\", or \"Neutral\" when no persona filter is needed).\n")
                    .append("   - If there is NO custom persona/voice instruction, keep `voiceFilter` neutral (`pitch`:1.0, `rate`:1.0, 0 dB EQ, 0 effects, `presetLabel`:\"Neutral\"). If the user asks for a character (e.g. Einstein, old wizard, vintage radio, professor, etc.), actively tune `voiceFilter` so the listener genuinely hears that vocal timbre!\n")
                    .append("4. Output ordered `segments` in top-to-bottom natural reading order for THIS PAGE ONLY:\n");
            if (hasCustomPrompt) {
                prompt.append("   - USER CUSTOM READING INSTRUCTION / PERSONA (HIGHEST PRIORITY FOR VOICE FILTER, STYLE & CONTENT):\n")
                        .append("     \"\"\"\n")
                        .append(customPrompt.trim()).append("\n")
                        .append("     \"\"\"\n")
                        .append("   - Follow the user's custom reading instruction faithfully! Adapt BOTH the `voiceFilter` DSP parameters AND the narration persona, tone, explanations, real-life examples, analogies, commentary, and natural pauses (`...`, `—`, or splitting into separate segments where reflective pauses belong) exactly as requested, while covering the content of this page.\n")
                        .append("   - IMPORTANT FOR TTS: Write `text` purely as spoken words ready to be read aloud (no stage directions in brackets like [pause], no markdown `*` or `#`). To make a natural pause/stop in speech, split into a new segment or use punctuation (`...`, `—`). Include `box`: [ymin, xmin, ymax, xmax] (integers 0..1000) pointing to the relevant paragraph/section on the page.\n");
            } else {
                prompt.append("   - For text blocks (`kind`: \"text\"): rewrite/smooth the text so it sounds completely natural when read aloud by TTS (fix line-break hyphens, merge broken lines, ignore standalone page numbers/running headers/watermarks, expand symbols cleanly), while keeping core vocabulary faithful to the printed words so word highlighting aligns well. Include `box`: [ymin, xmin, ymax, xmax] (integers 0..1000) covering that paragraph/block on the page.\n");
            }
            prompt.append("   - For meaningful figures, diagrams, charts, tables, equations rendered as graphics, photos, or illustrations (`kind`: \"visual\"): insert them at the exact point in reading order where the narrator should describe or explain them")
                    .append(hasCustomPrompt ? " (in the same requested persona/style)" : "")
                    .append(". Set `text` to a clear spoken description in the spoken language, and `box` to the exact normalized bounding box [ymin, xmin, ymax, xmax] (0..1000 integers) around that visual element on the page image.\n")
                    .append("   - Skip purely decorative page borders or tiny icons.\n\n")
                    .append("Return STRICT JSON ONLY with this schema:\n")
                    .append("{\"languageCode\":\"...\",\"recommendedVoice\":\"...\",\"voiceFilter\":{\"pitch\":1.0,\"rate\":1.0,\"bassDb\":0.0,\"midWarmthDb\":0.0,\"presenceDb\":0.0,\"trebleDb\":0.0,\"warmthDrive\":0.0,\"breathiness\":0.0,\"vibratoDepth\":0.0,\"vibratoHz\":5.1,\"roomMix\":0.0,\"presetLabel\":\"...\"},\"segments\":[{\"kind\":\"text\"|\"visual\",\"text\":\"...\",\"box\":[ymin,xmin,ymax,xmax]}]}\n\n");

            if (!rawText.isEmpty()) {
                prompt.append("Extracted page text:\n\"\"\"\n").append(rawText).append("\n\"\"\"");
            } else {
                prompt.append("Extracted page text is empty (this may be a scanned page or full-page illustration/diagram). Read or describe everything visible on the page.");
            }

            JSONArray parts = new JSONArray();
            if (pageJpegBytes != null && pageJpegBytes.length > 0) {
                JSONObject inlineData = new JSONObject();
                inlineData.put("mimeType", "image/jpeg");
                inlineData.put("data", Base64.encodeToString(pageJpegBytes, Base64.NO_WRAP));
                JSONObject imgPart = new JSONObject();
                imgPart.put("inlineData", inlineData);
                parts.put(imgPart);
            }
            JSONObject textPart = new JSONObject();
            textPart.put("text", prompt.toString());
            parts.put(textPart);

            JSONObject content = new JSONObject();
            content.put("role", "user");
            content.put("parts", parts);

            JSONObject genCfg = new JSONObject();
            genCfg.put("temperature", hasCustomPrompt ? 0.5 : 0.2);
            genCfg.put("responseMimeType", "application/json");

            JSONObject root = new JSONObject();
            root.put("contents", new JSONArray().put(content));
            root.put("generationConfig", genCfg);
            return root.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static PageResult parseGeminiResponse(String responseBody) {
        return parseGeminiResponse(responseBody, "");
    }

    static PageResult parseGeminiResponse(String responseBody, String customPrompt) {
        try {
            JSONObject root = new JSONObject(responseBody);
            JSONArray candidates = root.optJSONArray("candidates");
            if (candidates == null || candidates.length() == 0) {
                return null;
            }
            JSONObject first = candidates.optJSONObject(0);
            if (first == null) return null;
            JSONObject content = first.optJSONObject("content");
            if (content == null) return null;
            JSONArray parts = content.optJSONArray("parts");
            if (parts == null) return null;

            StringBuilder textBuilder = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) {
                JSONObject p = parts.optJSONObject(i);
                if (p == null) continue;
                if (p.optBoolean("thought", false)) {
                    continue;
                }
                String t = p.optString("text", "");
                if (!t.isEmpty()) {
                    textBuilder.append(t);
                }
            }
            String jsonText = stripJsonFences(textBuilder.toString());
            if (jsonText.isEmpty()) {
                return null;
            }
            JSONObject obj = new JSONObject(jsonText);
            String lang = obj.optString("languageCode", "");
            String voice = obj.optString("recommendedVoice", "");
            VoiceFilterEngine.Params filterParams = VoiceFilterEngine.Params.fromJson(obj.optJSONObject("voiceFilter"));
            if (filterParams == null || (filterParams.isNeutral() && customPrompt != null && !customPrompt.trim().isEmpty())) {
                VoiceFilterEngine.Params inferred = VoiceFilterEngine.Params.inferFromPrompt(customPrompt);
                if (filterParams == null || !inferred.isNeutral()) {
                    filterParams = inferred;
                }
            }
            JSONArray segArr = obj.optJSONArray("segments");
            List<Segment> segments = new ArrayList<Segment>();
            if (segArr != null) {
                for (int i = 0; i < segArr.length(); i++) {
                    JSONObject s = segArr.optJSONObject(i);
                    if (s == null) continue;
                    String text = s.optString("text", "").trim();
                    if (text.isEmpty()) continue;
                    String kind = s.optString("kind", "text").trim().toLowerCase(Locale.US);
                    boolean isVisual = "visual".equals(kind) || "image".equals(kind) || "figure".equals(kind);
                    RectF rect = parseBox(s.optJSONArray("box"));
                    segments.add(new Segment(isVisual, text, rect));
                }
            }
            return new PageResult(lang, voice, filterParams, segments);
        } catch (Throwable t) {
            LOG.e(t);
            return null;
        }
    }

    private static RectF parseBox(JSONArray arr) {
        if (arr == null || arr.length() < 4) {
            return null;
        }
        float ymin = (float) arr.optDouble(0, -1);
        float xmin = (float) arr.optDouble(1, -1);
        float ymax = (float) arr.optDouble(2, -1);
        float xmax = (float) arr.optDouble(3, -1);
        if (ymin < 0 || xmin < 0 || ymax <= ymin || xmax <= xmin) {
            return null;
        }
        // Normalize from 0..1000 (or keep 0..1 if already normalized)
        float scale = (ymax > 1.5f || xmax > 1.5f) ? 1000f : 1f;
        float left = clamp01(xmin / scale);
        float top = clamp01(ymin / scale);
        float right = clamp01(xmax / scale);
        float bottom = clamp01(ymax / scale);
        if (right <= left || bottom <= top) {
            return null;
        }
        return new RectF(left, top, right, bottom);
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    private static String stripJsonFences(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.startsWith("```")) {
            int nl = t.indexOf('\n');
            if (nl >= 0) {
                t = t.substring(nl + 1);
            }
            int end = t.lastIndexOf("```");
            if (end >= 0) {
                t = t.substring(0, end);
            }
            t = t.trim();
        }
        int firstBrace = t.indexOf('{');
        int lastBrace = t.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            t = t.substring(firstBrace, lastBrace + 1);
        }
        return t;
    }

    private static String extractApiError(String body) {
        try {
            JSONObject obj = new JSONObject(body);
            JSONObject err = obj.optJSONObject("error");
            if (err != null) {
                String msg = err.optString("message", "");
                if (!msg.isEmpty()) return msg;
            }
        } catch (Throwable ignored) {
        }
        return body != null && body.length() > 160 ? body.substring(0, 160) : (body == null ? "" : body);
    }
}
