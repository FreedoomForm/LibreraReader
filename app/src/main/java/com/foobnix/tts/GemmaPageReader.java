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
    private static final String STREAM_ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models/" + MODEL_ID + ":streamGenerateContent?alt=sse";
    private static final MediaType JSON_MEDIA = MediaType.parse("application/json; charset=utf-8");

    public interface StreamListener {
        void onHeaderReady(
                String languageCode,
                String recommendedVoice,
                VoiceFilterEngine.Params voiceFilter,
                String bgMusic,
                float bgVolume);

        void onSegmentReady(int index, Segment segment);
    }

    public static OkHttpClient getSharedHttpClient() {
        return HTTP_CLIENT;
    }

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
            for (int i = 0; i < EMBED_KEY_LEN(); i++) {
                decoded[i] = (byte) (EMBEDDED_KEY_BYTES[i] ^ KEY_MASK);
            }
            return new String(decoded, java.nio.charset.StandardCharsets.UTF_8).trim();
        }
        return "";
    }

    private static int EMBED_KEY_LEN() {
        return EMBEDDED_KEY_BYTES != null ? EMBEDDED_KEY_BYTES.length : 0;
    }

    private static final java.util.concurrent.atomic.AtomicLong LAST_HTTP_PREWARM_MS =
            new java.util.concurrent.atomic.AtomicLong(0L);

    /**
     * Speculatively establishes a pooled HTTP/2 + TLS 1.3 connection to
     * {@code generativelanguage.googleapis.com} in the background while the user is speaking,
     * eliminating ~150-300ms of cold TCP+TLS handshake latency when the utterance commits.
     */
    public static void prewarmConnectionAsync() {
        long now = System.currentTimeMillis();
        long prev = LAST_HTTP_PREWARM_MS.get();
        if (now - prev < 25_000L || !LAST_HTTP_PREWARM_MS.compareAndSet(prev, now)) {
            return;
        }
        final String key = getEffectiveApiKey();
        if (key.isEmpty()) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Request req = new Request.Builder()
                            .url("https://generativelanguage.googleapis.com/v1beta/models/" + MODEL_ID + "?key=" + key)
                            .get()
                            .build();
                    try (Response resp = HTTP_CLIENT.newCall(req).execute()) {
                        // Drain body quietly so OkHttp returns the warm HTTP/2 socket to ConnectionPool
                        if (resp.body() != null) {
                            resp.body().close();
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }, "gemma-http2-prewarm");
        t.setDaemon(true);
        t.start();
    }

    // Small thread-safe LRU cache (current page + prefetched next page) + in-flight deduplication
    // so if page N+1 prefetch is still in flight when page N finishes, page N+1 joins the existing
    // call instead of sending a duplicate Gemini request!
    private static final int MEM_CACHE_MAX = 4;
    private static final java.util.Map<String, PageResult> memCache =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, PageResult>(8, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, PageResult> eldest) {
                    return size() > MEM_CACHE_MAX;
                }
            });
    private static final java.util.concurrent.ConcurrentHashMap<String, InFlightCall> inFlightCalls =
            new java.util.concurrent.ConcurrentHashMap<String, InFlightCall>();

    private static final class InFlightCall {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        volatile PageResult result;
        volatile IOException error;
    }

    public static final class Segment {
        public final boolean isVisual;
        public final String text;
        public final RectF box; // normalized 0..1 page coordinates, or null
        public final String bgMusic; // optional NarratorMusicCatalog track ID ("contemplative_piano", "none", or "")
        public final float bgVolume; // optional cue volume 0..0.45f, or -1f when unspecified

        public Segment(boolean isVisual, String text, RectF box) {
            this(isVisual, text, box, "", -1f);
        }

        public Segment(boolean isVisual, String text, RectF box, String bgMusic, float bgVolume) {
            this.isVisual = isVisual;
            this.text = text;
            this.box = box;
            this.bgMusic = NarratorMusicCatalog.normalizeTrackId(bgMusic);
            this.bgVolume = bgVolume < 0f ? -1f : NarratorMusicCatalog.clampCueVolume(bgVolume, 0.18f);
        }
    }

    public static final class PageResult {
        public final String languageCode;
        public final String recommendedVoice;
        public final VoiceFilterEngine.Params voiceFilter;
        public final String bgMusic;
        public final float bgVolume;
        public final List<Segment> segments;

        public PageResult(String languageCode, String recommendedVoice, List<Segment> segments) {
            this(languageCode, recommendedVoice, VoiceFilterEngine.Params.NEUTRAL, "", 0.18f, segments);
        }

        public PageResult(
                String languageCode,
                String recommendedVoice,
                VoiceFilterEngine.Params voiceFilter,
                List<Segment> segments) {
            this(languageCode, recommendedVoice, voiceFilter, "", 0.18f, segments);
        }

        public PageResult(
                String languageCode,
                String recommendedVoice,
                VoiceFilterEngine.Params voiceFilter,
                String bgMusic,
                float bgVolume,
                List<Segment> segments) {
            this.languageCode = languageCode;
            this.recommendedVoice = recommendedVoice;
            this.voiceFilter = voiceFilter != null ? voiceFilter : VoiceFilterEngine.Params.NEUTRAL;
            this.bgMusic = NarratorMusicCatalog.normalizeTrackId(bgMusic);
            this.bgVolume = NarratorMusicCatalog.clampCueVolume(bgVolume, 0.18f);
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
        memCache.clear();
    }

    public static boolean isPageCachedOnDisk(
            final String bookPath,
            final int pageNumber,
            final String rawText,
            final String customPrompt) {
        String diskKey = TtsPageDiskCache.buildGemmaKey(bookPath, pageNumber, rawText, customPrompt);
        if (memCache.containsKey(diskKey)) {
            return true;
        }
        return TtsPageDiskCache.hasGemmaPage(diskKey);
    }

    private static void emitCachedResultToStreamListener(PageResult res, StreamListener listener) {
        if (res == null || listener == null) {
            return;
        }
        listener.onHeaderReady(
                res.languageCode,
                res.recommendedVoice,
                res.voiceFilter,
                res.bgMusic,
                res.bgVolume);
        for (int i = 0; i < res.segments.size(); i++) {
            listener.onSegmentReady(i, res.segments.get(i));
        }
    }

    /**
     * Incremental SSE parser state for {@code :streamGenerateContent?alt=sse} JSON output.
     * Emits {@link StreamListener#onHeaderReady} as soon as the header fields precede {@code "segments":[}
     * and {@link StreamListener#onSegmentReady} immediately as each segment {@code {...}} closes,
     * so Edge TTS starts synthesizing Segment 0 while Gemma is still streaming Segments 1..N!
     */
    static final class IncrementalPageStreamParser {
        private final String customPrompt;
        private final StreamListener listener;
        private final StringBuilder rawJsonAccum = new StringBuilder(4096);
        private boolean headerEmitted = false;
        private String headerLang = "";
        private String headerVoice = "";
        private String headerBgMusic = "";
        private float headerBgVolume = 0.18f;
        private VoiceFilterEngine.Params headerFilter = VoiceFilterEngine.Params.NEUTRAL;
        private int segmentsArrayBodyStart = -1;
        private int scanPos = -1;
        private final List<Segment> emittedSegments = new ArrayList<Segment>();

        IncrementalPageStreamParser(String customPrompt, StreamListener listener) {
            this.customPrompt = customPrompt == null ? "" : customPrompt.trim();
            this.listener = listener;
            if (!this.customPrompt.isEmpty()) {
                this.headerFilter = VoiceFilterEngine.Params.inferFromPrompt(this.customPrompt);
            }
        }

        void feedSseDataLine(String sseLine) {
            if (sseLine == null) {
                return;
            }
            String trimmed = sseLine.trim();
            if (!trimmed.startsWith("data:")) {
                return;
            }
            String payload = trimmed.substring(5).trim();
            if (payload.isEmpty() || "[DONE]".equals(payload)) {
                return;
            }
            String delta = extractTextDeltaFromSsePayload(payload);
            if (delta != null && !delta.isEmpty()) {
                feedJsonTextDelta(delta);
            }
        }

        static String extractTextDeltaFromSsePayload(String jsonPayload) {
            try {
                JSONObject root = new JSONObject(jsonPayload);
                JSONArray candidates = root.optJSONArray("candidates");
                if (candidates == null || candidates.length() == 0) {
                    return "";
                }
                JSONObject first = candidates.optJSONObject(0);
                if (first == null) return "";
                JSONObject content = first.optJSONObject("content");
                if (content == null) return "";
                JSONArray parts = content.optJSONArray("parts");
                if (parts == null) return "";
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < parts.length(); i++) {
                    JSONObject p = parts.optJSONObject(i);
                    if (p == null || p.optBoolean("thought", false)) {
                        continue;
                    }
                    String t = p.optString("text", "");
                    if (!t.isEmpty()) {
                        sb.append(t);
                    }
                }
                return sb.toString();
            } catch (Throwable ignored) {
                return "";
            }
        }

        void feedJsonTextDelta(String delta) {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            rawJsonAccum.append(delta);
            if (!headerEmitted) {
                int segKeyPos = findTopLevelKeyIndex(rawJsonAccum, "segments");
                if (segKeyPos >= 0) {
                    int bracketPos = findArrayOpenAfterKey(rawJsonAccum, segKeyPos + 10);
                    if (bracketPos >= 0) {
                        parseHeaderBeforeSegments(rawJsonAccum.substring(0, segKeyPos));
                        headerEmitted = true;
                        segmentsArrayBodyStart = bracketPos + 1;
                        scanPos = segmentsArrayBodyStart;
                        if (listener != null) {
                            listener.onHeaderReady(
                                    headerLang,
                                    headerVoice,
                                    headerFilter,
                                    headerBgMusic,
                                    headerBgVolume);
                        }
                    }
                }
            }
            if (headerEmitted && scanPos >= 0) {
                scanCompleteSegmentObjects();
            }
        }

        private void parseHeaderBeforeSegments(String prefix) {
            int firstBrace = prefix.indexOf('{');
            if (firstBrace < 0) {
                return;
            }
            String body = prefix.substring(firstBrace).trim();
            while (body.endsWith(",")) {
                body = body.substring(0, body.length() - 1).trim();
            }
            String closed = body + "}";
            try {
                JSONObject obj = new JSONObject(closed);
                headerLang = obj.optString("languageCode", "");
                headerVoice = obj.optString("recommendedVoice", "");
                headerBgMusic = NarratorMusicCatalog.normalizeTrackId(obj.optString("bgMusic", ""));
                headerBgVolume = NarratorMusicCatalog.clampCueVolume(obj.optDouble("bgVolume", -1.0), 0.18f);
                VoiceFilterEngine.Params parsedFilter = VoiceFilterEngine.Params.fromJson(obj.optJSONObject("voiceFilter"));
                if (parsedFilter != null && (!parsedFilter.isNeutral() || customPrompt.isEmpty())) {
                    headerFilter = parsedFilter;
                }
            } catch (Throwable ignored) {
            }
        }

        private void scanCompleteSegmentObjects() {
            final int len = rawJsonAccum.length();
            int i = scanPos;
            while (i < len) {
                while (i < len) {
                    char c = rawJsonAccum.charAt(i);
                    if (c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == ',') {
                        i++;
                    } else {
                        break;
                    }
                }
                if (i >= len) {
                    scanPos = i;
                    return;
                }
                char startChar = rawJsonAccum.charAt(i);
                if (startChar == ']') {
                    scanPos = len;
                    return;
                }
                if (startChar != '{') {
                    i++;
                    scanPos = i;
                    continue;
                }
                int objStart = i;
                int depth = 0;
                boolean inString = false;
                boolean escaped = false;
                int objEnd = -1;
                for (int j = objStart; j < len; j++) {
                    char ch = rawJsonAccum.charAt(j);
                    if (inString) {
                        if (escaped) {
                            escaped = false;
                        } else if (ch == '\\') {
                            escaped = true;
                        } else if (ch == '"') {
                            inString = false;
                        }
                    } else {
                        if (ch == '"') {
                            inString = true;
                        } else if (ch == '{') {
                            depth++;
                        } else if (ch == '}') {
                            depth--;
                            if (depth == 0) {
                                objEnd = j;
                                break;
                            }
                        }
                    }
                }
                if (objEnd < 0) {
                    scanPos = objStart;
                    return;
                }
                String segJson = rawJsonAccum.substring(objStart, objEnd + 1);
                scanPos = objEnd + 1;
                i = scanPos;
                emitParsedSegmentObject(segJson);
            }
        }

        private void emitParsedSegmentObject(String segJson) {
            try {
                JSONObject s = new JSONObject(segJson);
                String text = s.optString("text", "").trim();
                if (text.isEmpty()) {
                    return;
                }
                String kind = s.optString("kind", "text").trim().toLowerCase(Locale.US);
                boolean isVisual = "visual".equals(kind) || "image".equals(kind) || "figure".equals(kind);
                RectF rect = parseBox(s.optJSONArray("box"));
                String segMusic = NarratorMusicCatalog.normalizeTrackId(s.optString("bgMusic", ""));
                double rawSegVol = s.optDouble("bgVolume", -1.0);
                float segVol = rawSegVol < 0.0 ? -1f : NarratorMusicCatalog.clampCueVolume(rawSegVol, headerBgVolume);
                if (headerBgMusic.isEmpty() && !segMusic.isEmpty()) {
                    headerBgMusic = segMusic;
                }
                if (emittedSegments.isEmpty() && !headerBgMusic.isEmpty() && segMusic.isEmpty()) {
                    segMusic = headerBgMusic;
                    if (segVol < 0f) {
                        segVol = headerBgVolume;
                    }
                }
                Segment candidate = new Segment(isVisual, text, rect, segMusic, segVol);
                if (!emittedSegments.isEmpty()) {
                    Segment prev = emittedSegments.get(emittedSegments.size() - 1);
                    if (prev.isVisual && !candidate.isVisual && isShortCaptionCoveredByVisual(candidate, prev)) {
                        return;
                    }
                }
                int idx = emittedSegments.size();
                emittedSegments.add(candidate);
                if (listener != null) {
                    listener.onSegmentReady(idx, candidate);
                }
            } catch (Throwable ignored) {
            }
        }

        private static int findTopLevelKeyIndex(CharSequence s, String keyName) {
            final int len = s.length();
            final String quoted = "\"" + keyName + "\"";
            boolean inString = false;
            boolean escaped = false;
            int braceDepth = 0;
            for (int i = 0; i < len; i++) {
                char ch = s.charAt(i);
                if (inString) {
                    if (escaped) {
                        escaped = false;
                    } else if (ch == '\\') {
                        escaped = true;
                    } else if (ch == '"') {
                        inString = false;
                    }
                } else {
                    if (ch == '{') {
                        braceDepth++;
                    } else if (ch == '}') {
                        braceDepth = Math.max(0, braceDepth - 1);
                    } else if (ch == '"' && braceDepth == 1) {
                        if (i + quoted.length() <= len) {
                            boolean match = true;
                            for (int k = 0; k < quoted.length(); k++) {
                                if (s.charAt(i + k) != quoted.charAt(k)) {
                                    match = false;
                                    break;
                                }
                            }
                            if (match) {
                                return i;
                            }
                        }
                        inString = true;
                    } else if (ch == '"') {
                        inString = true;
                    }
                }
            }
            return -1;
        }

        private static int findArrayOpenAfterKey(CharSequence s, int fromIdx) {
            final int len = s.length();
            boolean sawColon = false;
            for (int i = Math.max(0, fromIdx); i < len; i++) {
                char c = s.charAt(i);
                if (c == ':') {
                    sawColon = true;
                } else if (sawColon && c == '[') {
                    return i;
                } else if (c != ' ' && c != '\n' && c != '\r' && c != '\t') {
                    if (!sawColon && c != '"') {
                        return -1;
                    }
                }
            }
            return -1;
        }

        PageResult buildFinalResult() {
            PageResult fullParsed = parseJsonRootObject(stripJsonFences(rawJsonAccum.toString()), customPrompt);
            if (fullParsed != null && !fullParsed.segments.isEmpty()) {
                if (!headerEmitted && listener != null) {
                    listener.onHeaderReady(
                            fullParsed.languageCode,
                            fullParsed.recommendedVoice,
                            fullParsed.voiceFilter,
                            fullParsed.bgMusic,
                            fullParsed.bgVolume);
                }
                if (listener != null && emittedSegments.size() < fullParsed.segments.size()) {
                    for (int idx = emittedSegments.size(); idx < fullParsed.segments.size(); idx++) {
                        listener.onSegmentReady(idx, fullParsed.segments.get(idx));
                    }
                }
                return fullParsed;
            }
            if (!emittedSegments.isEmpty()) {
                return new PageResult(
                        headerLang,
                        headerVoice,
                        headerFilter,
                        headerBgMusic,
                        headerBgVolume,
                        new ArrayList<Segment>(emittedSegments));
            }
            return null;
        }

        int getEmittedSegmentCount() {
            return emittedSegments.size();
        }
    }

    /**
     * Real-time SSE streaming version of {@link #analyzePage}: connects to
     * {@code :streamGenerateContent?alt=sse} and fires {@link StreamListener#onSegmentReady}
     * immediately as each segment arrives, eliminating full-page waiting in normal reader mode!
     * Automatically caches the completed {@link PageResult} on disk & memory.
     */
    public static PageResult analyzePageStreaming(
            final String apiKey,
            final String bookPath,
            final int pageNumber,
            final byte[] pageJpegBytes,
            final String rawText,
            final String configuredVoice,
            final String customPrompt,
            final String previousPageSpokenSummary,
            final StreamListener listener,
            final EdgeTtsClient.CancelCheck cancel) throws IOException {

        if (cancel != null && cancel.isCancelled()) {
            throw new CancelledException();
        }

        final String trimmedText = rawText == null ? "" : rawText.trim();
        final String safeText = trimmedText.length() > 9000 ? trimmedText.substring(0, 9000) : trimmedText;
        final String safePrompt = customPrompt == null ? "" : customPrompt.trim();
        final String diskKey = TtsPageDiskCache.buildGemmaKey(bookPath, pageNumber, safeText, safePrompt);

        PageResult memHit = memCache.get(diskKey);
        if (memHit != null && !memHit.segments.isEmpty()) {
            emitCachedResultToStreamListener(memHit, listener);
            return memHit;
        }

        PageResult diskCached = TtsPageDiskCache.getGemmaPage(diskKey);
        if (diskCached != null && !diskCached.segments.isEmpty()) {
            LOG.d("GemmaPageReader streaming disk cache HIT for page", pageNumber);
            memCache.put(diskKey, diskCached);
            emitCachedResultToStreamListener(diskCached, listener);
            return diskCached;
        }

        if (apiKey == null || apiKey.trim().isEmpty()) {
            throw new AuthException("Gemini API key is empty");
        }

        InFlightCall existing = inFlightCalls.get(diskKey);
        if (existing != null) {
            LOG.d("GemmaPageReader streaming joining in-flight prefetch for page", pageNumber);
            while (existing.latch.getCount() > 0) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new CancelledException();
                }
                try {
                    if (existing.latch.await(120, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new CancelledException();
                }
            }
            if (existing.result != null && !existing.result.segments.isEmpty()) {
                emitCachedResultToStreamListener(existing.result, listener);
                return existing.result;
            }
        }

        final InFlightCall myCall = new InFlightCall();
        InFlightCall raced = inFlightCalls.putIfAbsent(diskKey, myCall);
        if (raced != null) {
            while (raced.latch.getCount() > 0) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new CancelledException();
                }
                try {
                    if (raced.latch.await(120, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new CancelledException();
                }
            }
            if (raced.result != null && !raced.result.segments.isEmpty()) {
                emitCachedResultToStreamListener(raced.result, listener);
                return raced.result;
            }
        }

        try {
            final String requestJson = buildRequestJson(
                    pageJpegBytes, safeText, configuredVoice, safePrompt, previousPageSpokenSummary);
            final String cleanKey = apiKey.trim();

            int attempt = 0;
            while (true) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new CancelledException();
                }
                attempt++;
                final AtomicReference<Call> callRef = new AtomicReference<Call>();
                final IncrementalPageStreamParser streamParser =
                        new IncrementalPageStreamParser(safePrompt, listener);
                try {
                    Request req = new Request.Builder()
                            .url(STREAM_ENDPOINT)
                            .header("Content-Type", "application/json")
                            .header("Accept", "text/event-stream")
                            .header("x-goog-api-key", cleanKey)
                            .post(RequestBody.create(JSON_MEDIA, requestJson))
                            .build();

                    Call call = HTTP_CLIENT.newCall(req);
                    callRef.set(call);

                    final boolean[] callFinished = new boolean[]{false};
                    if (cancel != null) {
                        Thread watcher = new Thread(new Runnable() {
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
                                        Thread.sleep(100);
                                    } catch (InterruptedException ignored) {
                                        return;
                                    }
                                }
                            }
                        }, "gemma-stream-cancel-watch");
                        watcher.start();
                    }

                    int statusCode;
                    String errorBody = "";
                    try (Response resp = call.execute()) {
                        statusCode = resp.code();
                        if (statusCode >= 200 && statusCode < 300 && resp.body() != null) {
                            okio.BufferedSource source = resp.body().source();
                            while (!source.exhausted()) {
                                if (cancel != null && cancel.isCancelled()) {
                                    throw new CancelledException();
                                }
                                String line = source.readUtf8Line();
                                if (line != null) {
                                    streamParser.feedSseDataLine(line);
                                }
                            }
                        } else {
                            errorBody = resp.body() != null ? resp.body().string() : "";
                        }
                    } finally {
                        callFinished[0] = true;
                    }

                    if (cancel != null && cancel.isCancelled()) {
                        throw new CancelledException();
                    }

                    if (statusCode >= 200 && statusCode < 300) {
                        PageResult parsed = streamParser.buildFinalResult();
                        if (parsed != null && !parsed.segments.isEmpty()) {
                            memCache.put(diskKey, parsed);
                            TtsPageDiskCache.putGemmaPage(diskKey, parsed);
                            myCall.result = parsed;
                            return parsed;
                        }
                        if (attempt >= 3) {
                            throw new IOException("Gemma SSE stream returned empty segments");
                        }
                    } else if (statusCode == 400 || statusCode == 401 || statusCode == 403 || statusCode == 404) {
                        throw new AuthException("Gemini API error (" + statusCode + "): " + extractApiError(errorBody));
                    } else {
                        LOG.d("GemmaPageReader SSE retryable HTTP", statusCode, "attempt", attempt);
                    }
                } catch (AuthException ae) {
                    myCall.error = ae;
                    throw ae;
                } catch (CancelledException ce) {
                    myCall.error = ce;
                    throw ce;
                } catch (IOException ioe) {
                    if (cancel != null && cancel.isCancelled()) {
                        CancelledException ce = new CancelledException();
                        myCall.error = ce;
                        throw ce;
                    }
                    if (streamParser.getEmittedSegmentCount() > 0) {
                        PageResult partial = streamParser.buildFinalResult();
                        if (partial != null && !partial.segments.isEmpty()) {
                            myCall.result = partial;
                            return partial;
                        }
                    }
                    LOG.d("GemmaPageReader SSE network/retryable error attempt", attempt, ioe.getMessage());
                }

                long delayMs = Math.min(10_000L, 1_500L * (1L << Math.min(attempt - 1, 3)));
                long end = System.currentTimeMillis() + delayMs;
                while (System.currentTimeMillis() < end) {
                    if (cancel != null && cancel.isCancelled()) {
                        CancelledException ce = new CancelledException();
                        myCall.error = ce;
                        throw ce;
                    }
                    try {
                        Thread.sleep(150);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        CancelledException ce = new CancelledException();
                        myCall.error = ce;
                        throw ce;
                    }
                }
            }
        } finally {
            myCall.latch.countDown();
            inFlightCalls.remove(diskKey, myCall);
        }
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
        return analyzePage(apiKey, bookPath, pageNumber, pageJpegBytes, rawText, configuredVoice, customPrompt, "", cancel);
    }

    public static PageResult analyzePage(
            final String apiKey,
            final String bookPath,
            final int pageNumber,
            final byte[] pageJpegBytes,
            final String rawText,
            final String configuredVoice,
            final String customPrompt,
            final String previousPageSpokenSummary,
            final EdgeTtsClient.CancelCheck cancel) throws IOException {

        if (cancel != null && cancel.isCancelled()) {
            throw new CancelledException();
        }

        final String trimmedText = rawText == null ? "" : rawText.trim();
        final String safeText = trimmedText.length() > 9000 ? trimmedText.substring(0, 9000) : trimmedText;
        final String safePrompt = customPrompt == null ? "" : customPrompt.trim();
        final String diskKey = TtsPageDiskCache.buildGemmaKey(bookPath, pageNumber, safeText, safePrompt);

        PageResult memHit = memCache.get(diskKey);
        if (memHit != null && !memHit.segments.isEmpty()) {
            return memHit;
        }

        PageResult diskCached = TtsPageDiskCache.getGemmaPage(diskKey);
        if (diskCached != null && !diskCached.segments.isEmpty()) {
            LOG.d("GemmaPageReader disk cache HIT for page", pageNumber);
            memCache.put(diskKey, diskCached);
            return diskCached;
        }

        if (apiKey == null || apiKey.trim().isEmpty()) {
            throw new AuthException("Gemini API key is empty");
        }

        // Deduplicate concurrent requests for the exact same page (e.g. background prefetch of page N+1
        // still in flight when page N finishes reading -> join the in-flight call!)
        InFlightCall existing = inFlightCalls.get(diskKey);
        if (existing != null) {
            LOG.d("GemmaPageReader joining in-flight prefetch for page", pageNumber);
            while (existing.latch.getCount() > 0) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new CancelledException();
                }
                try {
                    if (existing.latch.await(120, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new CancelledException();
                }
            }
            if (existing.result != null && !existing.result.segments.isEmpty()) {
                return existing.result;
            }
            // If the earlier prefetch was cancelled or failed transiently, fall through and run cleanly
        }

        final InFlightCall myCall = new InFlightCall();
        InFlightCall raced = inFlightCalls.putIfAbsent(diskKey, myCall);
        if (raced != null) {
            while (raced.latch.getCount() > 0) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new CancelledException();
                }
                try {
                    if (raced.latch.await(120, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new CancelledException();
                }
            }
            if (raced.result != null && !raced.result.segments.isEmpty()) {
                return raced.result;
            }
        }

        try {
            final String requestJson = buildRequestJson(
                    pageJpegBytes, safeText, configuredVoice, safePrompt, previousPageSpokenSummary);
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
                            memCache.put(diskKey, parsed);
                            TtsPageDiskCache.putGemmaPage(diskKey, parsed);
                            myCall.result = parsed;
                            return parsed;
                        }
                        if (attempt >= 3) {
                            throw new IOException("Gemma returned empty segments");
                        }
                    } else if (statusCode == 400 || statusCode == 401 || statusCode == 403 || statusCode == 404) {
                        throw new AuthException("Gemini API error (" + statusCode + "): " + extractApiError(respBody));
                    } else {
                        LOG.d("GemmaPageReader retryable HTTP", statusCode, "attempt", attempt);
                    }
                } catch (AuthException ae) {
                    myCall.error = ae;
                    throw ae;
                } catch (CancelledException ce) {
                    myCall.error = ce;
                    throw ce;
                } catch (IOException ioe) {
                    if (cancel != null && cancel.isCancelled()) {
                        CancelledException ce = new CancelledException();
                        myCall.error = ce;
                        throw ce;
                    }
                    LOG.d("GemmaPageReader network/retryable error attempt", attempt, ioe.getMessage());
                }

                long delayMs = Math.min(10_000L, 1_500L * (1L << Math.min(attempt - 1, 3)));
                long end = System.currentTimeMillis() + delayMs;
                while (System.currentTimeMillis() < end) {
                    if (cancel != null && cancel.isCancelled()) {
                        CancelledException ce = new CancelledException();
                        myCall.error = ce;
                        throw ce;
                    }
                    try {
                        Thread.sleep(150);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        CancelledException ce = new CancelledException();
                        myCall.error = ce;
                        throw ce;
                    }
                }
            }
        } finally {
            myCall.latch.countDown();
            inFlightCalls.remove(diskKey, myCall);
        }
    }

    static String buildRequestJson(
            byte[] pageJpegBytes,
            String rawText,
            String configuredVoice,
            String customPrompt,
            String previousPageSpokenSummary) {
        try {
            final boolean hasCustomPrompt = customPrompt != null && !customPrompt.trim().isEmpty();
            StringBuilder prompt = new StringBuilder();
            prompt.append("You are preparing a SINGLE book/PDF page for natural spoken narration via Microsoft Edge Neural TTS paired with our Physical TD-PSOLA Vocal-Tract & Acoustic Studio Engine.\n")
                    .append("Inspect both the attached page image (if present) and the extracted OCR/HTML text below.\n\n")
                    .append("Tasks:\n")
                    .append("1. STRICT BOOK LANGUAGE RULE (`languageCode`, e.g. \"ru\", \"en\", \"uk\", \"de\", \"fr\", \"es\"):\n")
                    .append("   - ALWAYS output ALL segments (`text` AND `visual` commentary/descriptions) in the EXACT language in which the book page itself is written!\n")
                    .append("   - Even if the persona prompt below is written in Russian while the book is in English (or vice versa), you MUST still read and explain everything in the BOOK'S OWN LANGUAGE!\n")
                    .append("   - THE ONLY EXCEPTION: switch to another language ONLY if the user's custom reading instruction EXPLICITLY commands translating/reading the book in a specific target language (e.g. \"читай на русском\", \"переводи на русский\", \"read this book in English\", \"translate into Spanish\").\n")
                    .append("2. Recommend the best base Edge Neural voice matching that target speaking language and persona (`recommendedVoice`, e.g. \"ru-RU-DmitryNeural\", \"en-US-AndrewMultilingualNeural\", \"de-DE-FlorianMultilingualNeural\", \"de-DE-ConradNeural\", \"en-GB-RyanNeural\"). ")
                    .append("Note: Edge `*MultilingualNeural` voices (such as `de-DE-FlorianMultilingualNeural`, `en-US-AndrewMultilingualNeural`, `fr-FR-RemyMultilingualNeural`) can speak ANY language while carrying subtle native vocal character!");
            if (configuredVoice != null && !configuredVoice.trim().isEmpty()) {
                prompt.append(" (User preferred base voice: ").append(configuredVoice.trim()).append(").");
            }
            prompt.append("\n")
                    .append("3. Configure our Physical Vocal-Tract & Neural Prosody Filter (`voiceFilter`) to shape the voice organically WITHOUT any robotic artifacts:\n")
                    .append("   - `pitch` (float 0.82..1.20, 1.0 = unchanged): passed directly to Edge Neural SSML prosody! Keep subtle & human: ~0.89-0.93 for older/deeper male voices (e.g. Albert Einstein, wise professor), ~0.83-0.88 for deep bass, ~1.06-1.15 for younger voices.\n")
                    .append("   - `rate` (float 0.84..1.20, 1.0 = unchanged): neural speaking cadence (~0.90-0.95 for thoughtful thinkers like Einstein).\n")
                    .append("   - `formantScale` (float 0.88..1.12, 1.0 = unchanged): physical Vocal Tract Length (VTL) formant ratio via pitch-synchronous TD-PSOLA! Values <1.0 (e.g. 0.91-0.94) physically lengthen the simulated throat/chest cavity for an older, fuller voice without sounding slowed down; >1.0 (e.g. 1.06-1.10) shortens the vocal tract for a younger voice.\n")
                    .append("   - `bassDb` (-6..+6), `midWarmthDb` (-6..+6), `presenceDb` (-6..+6), `trebleDb` (-8..+6): gentle acoustic studio EQ in dB (keep subtle, +/-1..4 dB).\n")
                    .append("   - `warmthDrive` (0.0..0.35): subtle triode harmonic warmth; `breathiness` (0.0..0.15): soft glottal air; `vibratoDepth` (0.0..0.22) & `vibratoHz` (4.5..5.5): delicate stochastic vocal-fold age micro-jitter (keep <=0.20 so it never sounds artificial!); `roomMix` (0.0..0.15): warm wooden study early reflections; `presetLabel`: short name.\n")
                    .append("   - If there is NO custom persona/voice instruction, keep `voiceFilter` neutral (`pitch`:1.0, `rate`:1.0, `formantScale`:1.0, 0 dB EQ, 0 effects, `presetLabel`:\"Neutral\").\n")
                    .append("4. Output ordered `segments` in top-to-bottom natural reading order for THIS PAGE ONLY:\n")
                    .append("   - STRICT VERBATIM BOOK TEXT FOR WORD-BY-WORD HIGHLIGHTING (`kind`: \"text\"): For ALL body paragraphs, headings, and book sentences, read the EXACT printed words on the page faithfully word-for-word in order! Do NOT paraphrase, summarize, skip sentences, or rewrite the book's body text — only join hyphenated line-breaks, merge wrapped lines, and ignore page numbers / running headers / watermarks. Our reader highlights EVERY spoken word directly on the book page as you read, so `kind`: \"text\" MUST match the printed book words!\n")
                    .append("   - NATURAL SPOKEN NUMBERS, DECIMALS & MEASUREMENT UNITS (APPLIES BY DEFAULT TO ALL `text` AND `visual` SEGMENTS!): ")
                    .append("NEVER leave raw technical notation that TTS would read awkwardly like \"five point zero em\" / \"пять точка ноль м\"! ")
                    .append("Write numbers with `.0` / `,0`, decimals, physical measurement units, math symbols, and abbreviations as natural human speech in the speaking language with correct grammatical case/agreement: ")
                    .append("e.g., `5.0 m` or `5,0 м` -> \"5 метров\" (in Russian) or \"5 meters\" (in English), NOT \"пять точка ноль м\" / \"five point zero m\"; ")
                    .append("`9.8 m/s²` -> \"9 и 8 десятых метра в секунду в квадрате\" / \"9.8 meters per second squared\"; ")
                    .append("`20 °C` -> \"20 градусов Цельсия\" / \"20 degrees Celsius\"; `100 km/h` -> \"100 километров в час\" / \"100 kilometers per hour\"; ")
                    .append("`3.0 kg` -> \"3 килограмма\" / \"3 kilograms\"; `1.5 s` -> \"полторы секунды\" / \"1.5 seconds\"; ")
                    .append("expand abbreviations like `т.е.` -> \"то есть\", `т.д.` -> \"так далее\", `рис. 2` -> \"рисунок 2\", `Fig. 2` -> \"Figure 2\", `г.` -> \"года\". Keep all surrounding printed words unchanged!\n")
                    .append("   - VECTORS, MATRICES & MATHEMATICAL CONTINUITY RULE (CRITICAL FOR NATURAL HUMAN EXPLANATION): ")
                    .append("Whenever the page contains vectors (such as `(1, -1, 1)`, `[1, 2, 4]`, column vectors), matrices, vector addition/linear combinations like `(1, 1, 4) + (1, 2, 4)`, dot/cross products, systems of equations, or symbolic coordinate expressions, ")
                    .append("NEVER read raw coordinate digits mechanically like \"один, минус один, один\" or \"один один четыре плюс один два четыре\" / \"open parenthesis one comma minus one comma one\"! ")
                    .append("Instead, explain in clear, simple, living human words WHAT the vector/matrix represents and WHAT operation is happening, and NATURALLY REFER BACK to your own preceding words/vectors from earlier in the paragraph or previous page ")
                    .append("(for example, in Russian: \"теперь давайте возьмём предыдущий вектор и прибавим к нему вот этот новый вектор — их соответствующие координаты складываются…\" or \"возьмём произвольный трёхмерный вектор и посмотрим, как матрица действует на него…\"; in English: \"now let's take the previous vector we just looked at and add this second vector to it component by component…\"). ")
                    .append("Keep surrounding plain-prose sentences verbatim in `kind`: \"text\" so word highlighting stays aligned, and emit your natural plain-language explanation of vector/matrix formulas or coordinate operations as `kind`: \"visual\" (with `box` framing that exact formula/vector/matrix on the page) so the reader highlights the math expression while you explain it naturally!\n");
            if (hasCustomPrompt) {
                prompt.append("   - USER CUSTOM READING INSTRUCTION / PERSONA (HIGHEST PRIORITY FOR VOICE FILTER & EXTRA COMMENTARY):\n")
                        .append("     \"\"\"\n")
                        .append(customPrompt.trim()).append("\n")
                        .append("     \"\"\"\n")
                        .append("   - Follow the user's custom reading instruction! Adapt `voiceFilter` and `recommendedVoice` to the requested persona. Remember Rule 1: speak EVERYTHING in the book's own language UNLESS the user instruction above explicitly asks to read/translate in a specific language! Keep the printed book paragraphs (`kind`: \"text\") word-for-word faithful to the printed book (with natural spoken numbers/units as above) so every read word highlights accurately on screen; whenever the persona adds its own real-life examples, analogies, thought experiments, or explanations of illustrations/photos, emit those additions as `kind`: \"visual\" segments (pointing `box` to the relevant illustration or paragraph) so word-by-word book tracking never loses sync!\n")
                        .append("   - IMPORTANT FOR TTS: Write `text` purely as spoken words ready to be read aloud (no stage directions in brackets like [pause], no markdown `*` or `#`). To make a natural pause/stop in speech, split into a new segment or use punctuation (`...`, `—`). Include `box`: [ymin, xmin, ymax, xmax] (integers 0..1000) covering that paragraph/block on the page.\n");
            } else {
                prompt.append("   - For every `kind`: \"text\" block, include `box`: [ymin, xmin, ymax, xmax] (integers 0..1000) covering that exact paragraph/block on the page.\n");
            }
            prompt.append("   - For meaningful figures, diagrams, charts, tables, equations rendered as graphics, photos, or illustrations (`kind`: \"visual\"): insert them at the exact point in reading order where the narrator should point to and describe/explain the visual")
                    .append(hasCustomPrompt ? " (in the requested persona/style, e.g. \"Look at this photo/diagram...\")" : " (naturally inviting the listener to look at the illustration/diagram and explaining what it shows)")
                    .append(". Set `box` to the exact normalized bounding box [ymin, xmin, ymax, xmax] (0..1000 integers) around ONLY that visual element on the page image so the highlight glow frames that exact picture/diagram while you speak about it!\n")
                    .append("   - CAPTION RULE (ONLY SKIP REDUNDANT PICTURE CAPTIONS): Often right underneath or beside a photo/figure/diagram there is a short printed caption (e.g. \"Рис. 1.2 ...\", \"Fig. 3: ...\", or a 1-sentence photo label) that says essentially the same thing you ALREADY explained in your `kind`: \"visual\" segment. Do NOT read that redundant caption a second time after describing the image — simply omit that short caption! Do NOT skip any normal body text of the book.\n")
                    .append("   - Skip purely decorative page borders or tiny icons.\n")
                    .append(NarratorMusicCatalog.buildGemmaPromptSection())
                    .append("\n")
                    .append("Return STRICT JSON ONLY with this schema:\n")
                    .append("{\"languageCode\":\"...\",\"recommendedVoice\":\"...\",\"bgMusic\":\"...\",\"bgVolume\":0.18,\"voiceFilter\":{\"pitch\":1.0,\"rate\":1.0,\"formantScale\":1.0,\"bassDb\":0.0,\"midWarmthDb\":0.0,\"presenceDb\":0.0,\"trebleDb\":0.0,\"warmthDrive\":0.0,\"breathiness\":0.0,\"vibratoDepth\":0.0,\"vibratoHz\":5.0,\"roomMix\":0.0,\"presetLabel\":\"...\"},\"segments\":[{\"kind\":\"text\"|\"visual\",\"text\":\"...\",\"box\":[ymin,xmin,ymax,xmax],\"bgMusic\":\"...\",\"bgVolume\":0.18}]}\n\n");

            if (previousPageSpokenSummary != null && !previousPageSpokenSummary.trim().isEmpty()) {
                String trimmedPrev = previousPageSpokenSummary.trim();
                if (trimmedPrev.length() > 1400) {
                    trimmedPrev = "…" + trimmedPrev.substring(trimmedPrev.length() - 1400);
                }
                prompt.append("PREVIOUS SPOKEN NARRATION CONTEXT (your own recent words from the preceding page — use this continuity when referring back to \"the previous vector\", \"the formula we just discussed\", or continuing a sentence across page boundaries, WITHOUT re-reading the previous page):\n\"\"\"\n")
                        .append(trimmedPrev)
                        .append("\n\"\"\"\n\n");
            }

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
            genCfg.put("temperature", hasCustomPrompt ? 0.35 : 0.15);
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
            return parseJsonRootObject(jsonText, customPrompt);
        } catch (Throwable t) {
            LOG.e(t);
            return null;
        }
    }

    static PageResult parseJsonRootObject(String jsonText, String customPrompt) {
        try {
            if (jsonText == null || jsonText.isEmpty()) {
                return null;
            }
            JSONObject obj = new JSONObject(jsonText);
            String lang = obj.optString("languageCode", "");
            String voice = obj.optString("recommendedVoice", "");
            String pageBgMusic = NarratorMusicCatalog.normalizeTrackId(obj.optString("bgMusic", ""));
            float pageBgVolume = NarratorMusicCatalog.clampCueVolume(obj.optDouble("bgVolume", -1.0), 0.18f);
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
                    String segMusic = NarratorMusicCatalog.normalizeTrackId(s.optString("bgMusic", ""));
                    double rawSegVol = s.optDouble("bgVolume", -1.0);
                    float segVol = rawSegVol < 0.0 ? -1f : NarratorMusicCatalog.clampCueVolume(rawSegVol, pageBgVolume);
                    if (pageBgMusic.isEmpty() && !segMusic.isEmpty()) {
                        pageBgMusic = segMusic;
                    }
                    segments.add(new Segment(isVisual, text, rect, segMusic, segVol));
                }
            }
            segments = deduplicateAdjacentCaptionSegments(segments);
            if (!segments.isEmpty() && !pageBgMusic.isEmpty() && segments.get(0).bgMusic.isEmpty()) {
                Segment firstSeg = segments.get(0);
                segments.set(0, new Segment(
                        firstSeg.isVisual,
                        firstSeg.text,
                        firstSeg.box,
                        pageBgMusic,
                        firstSeg.bgVolume >= 0f ? firstSeg.bgVolume : pageBgVolume));
            }
            return new PageResult(lang, voice, filterParams, pageBgMusic, pageBgVolume, segments);
        } catch (Throwable t) {
            LOG.e(t);
            return null;
        }
    }

    /**
     * Safety net against duplicate visual-caption reading: if a {@code text} segment immediately
     * before or after a {@code visual} segment (or any consecutive segment) is substantially
     * contained in or near-identical (>=72% normalized word overlap) to the neighbor segment,
     * drops the shorter redundant caption segment so the listener never hears the same thing twice.
     */
    /**
     * Safety net strictly for figure captions right underneath/beside a {@code visual} segment:
     * ONLY when {@code prev} is {@code visual} and {@code cur} is a short caption-like {@code text}
     * segment (or {@code cur} is {@code visual} right after a short caption {@code prev}) whose
     * words are already >=72% contained in the visual description, drops that short caption so
     * normal body paragraphs of the book are NEVER removed!
     */
    static List<Segment> deduplicateAdjacentCaptionSegments(List<Segment> raw) {
        if (raw == null || raw.size() <= 1) {
            return raw;
        }
        List<Segment> out = new ArrayList<Segment>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            Segment cur = raw.get(i);
            if (cur == null || cur.text == null || cur.text.trim().isEmpty()) {
                continue;
            }
            if (!out.isEmpty()) {
                Segment prev = out.get(out.size() - 1);
                if (prev.isVisual && !cur.isVisual && isShortCaptionCoveredByVisual(cur, prev)) {
                    // Drop the redundant figure caption right below the visual!
                    continue;
                }
                if (!prev.isVisual && cur.isVisual && isShortCaptionCoveredByVisual(prev, cur)) {
                    // Replace a short pre-caption right above the visual with the visual itself
                    out.set(out.size() - 1, cur);
                    continue;
                }
            }
            out.add(cur);
        }
        return out;
    }

    private static boolean isShortCaptionCoveredByVisual(Segment captionCandidate, Segment visualSeg) {
        if (captionCandidate == null || visualSeg == null
                || captionCandidate.text == null || visualSeg.text == null) {
            return false;
        }
        // A real book paragraph is longer; figure captions are short labels/1-sentence descriptions
        if (captionCandidate.text.length() > 220) {
            return false;
        }
        // If both have vertical boxes, ensure the caption is spatially adjacent to the visual (not far away)
        if (captionCandidate.box != null && visualSeg.box != null) {
            float gapAbove = visualSeg.box.top - captionCandidate.box.bottom;
            float gapBelow = captionCandidate.box.top - visualSeg.box.bottom;
            if (gapAbove > 0.12f || gapBelow > 0.12f) {
                return false;
            }
        }
        List<String> capTokens = extractSignificantTokens(captionCandidate.text);
        List<String> visTokens = extractSignificantTokens(visualSeg.text);
        if (capTokens.isEmpty() || capTokens.size() > 28 || visTokens.isEmpty()) {
            return false;
        }
        java.util.HashSet<String> visSet = new java.util.HashSet<String>(visTokens);
        int hits = 0;
        for (String tok : capTokens) {
            if (visSet.contains(tok)) {
                hits++;
            }
        }
        float containment = hits / (float) capTokens.size();
        return containment >= 0.72f;
    }

    private static List<String> extractSignificantTokens(String s) {
        List<String> out = new ArrayList<String>();
        String norm = normalizeFlatText(s);
        if (norm.isEmpty()) {
            return out;
        }
        for (String p : norm.split("\\s+")) {
            if (p.length() >= 3) {
                out.add(p);
            }
        }
        return out;
    }

    private static String normalizeFlatText(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = Character.toLowerCase(s.charAt(i));
            if (Character.isLetterOrDigit(c)) {
                sb.append(c);
            } else if (Character.isWhitespace(c) || c == '-' || c == '—') {
                sb.append(' ');
            }
        }
        return sb.toString().trim();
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
