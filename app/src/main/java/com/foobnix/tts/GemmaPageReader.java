package com.foobnix.tts;

import android.graphics.RectF;
import android.util.Base64;

import com.foobnix.android.utils.LOG;
import com.foobnix.model.AppState;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public final class GemmaPageReader {

    public static final String PROVIDER_ZAI = AppState.AI_PROVIDER_ZAI;
    public static final String PROVIDER_GEMMA = AppState.AI_PROVIDER_GEMMA;

    public static final String ZAI_TEXT_MODEL_ID = "glm-4.7-flash";
    public static final String ZAI_VISION_MODEL_ID = "glm-4.6v-flash";
    public static final String GEMMA_MODEL_ID = "gemma-4-26b-a4b-it";

    /** Default text model constant retained for backwards compatibility. */
    public static final String MODEL_ID = ZAI_TEXT_MODEL_ID;

    public static final String ZAI_ENDPOINT = "https://api.z.ai/api/paas/v4/chat/completions";
    private static final String ZAI_MODELS_PREWARM_URL = "https://api.z.ai/api/paas/v4/models";

    public static final String GEMMA_ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models/" + GEMMA_MODEL_ID + ":generateContent";
    public static final String GEMMA_STREAM_ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models/" + GEMMA_MODEL_ID + ":streamGenerateContent?alt=sse";
    private static final String GEMMA_PREWARM_URL =
            "https://generativelanguage.googleapis.com/v1beta/models/" + GEMMA_MODEL_ID;

    public static final String ENDPOINT = ZAI_ENDPOINT;
    public static final String STREAM_ENDPOINT = ZAI_ENDPOINT;
    private static final MediaType JSON_MEDIA = MediaType.parse("application/json; charset=utf-8");

    public static final int PRIORITY_LIVE_TALK = 0;
    public static final int PRIORITY_FOREGROUND = 1;
    public static final int PRIORITY_PREFETCH = 2;

    /**
     * Structured paragraph or visual figure block extracted directly from Librera's page layout
     * with real normalized [0..1] coordinates so text models never guess bounding boxes blindly.
     */
    public static final class AnchorBlock {
        public final String id;
        public final boolean isVisual;
        public final RectF box;
        public final String text;

        public AnchorBlock(String id, boolean isVisual, RectF box, String text) {
            this.id = id == null ? "" : id.trim();
            this.isVisual = isVisual;
            this.box = box;
            this.text = text == null ? "" : text.trim();
        }
    }

    public static String getActiveProvider() {
        try {
            String p = AppState.get().ttsAiProvider;
            if (PROVIDER_GEMMA.equalsIgnoreCase(p)) {
                return PROVIDER_GEMMA;
            }
        } catch (Throwable ignored) {
        }
        return PROVIDER_ZAI;
    }

    public static void setActiveProvider(String provider) {
        String normalized = PROVIDER_GEMMA.equalsIgnoreCase(provider) ? PROVIDER_GEMMA : PROVIDER_ZAI;
        try {
            AppState.get().ttsAiProvider = normalized;
        } catch (Throwable ignored) {
        }
    }

    public static boolean isGemmaProviderActive() {
        return PROVIDER_GEMMA.equals(getActiveProvider());
    }

    public static boolean isZaiProviderActive() {
        return !isGemmaProviderActive();
    }

    public static String getActiveModelBrandName() {
        return isGemmaProviderActive() ? "Gemma 4" : "GLM-4.7";
    }

    public static String getActiveProviderDisplayName(boolean ru) {
        if (isGemmaProviderActive()) {
            return ru ? "Gemma 4 26B Vision (Google)" : "Gemma 4 26B Vision (Google)";
        }
        return ru ? "GLM-4.7 + 4.6V Vision (Z.ai)" : "GLM-4.7 + 4.6V Vision (Z.ai)";
    }

    public static String getActiveModelDisplayLabel(boolean ru) {
        return getActiveProviderDisplayName(ru);
    }

    public static String getActiveCacheModelTag() {
        return isGemmaProviderActive()
                ? (PROVIDER_GEMMA + ":" + GEMMA_MODEL_ID)
                : (PROVIDER_ZAI + ":" + ZAI_TEXT_MODEL_ID + "+" + ZAI_VISION_MODEL_ID);
    }

    public static String getActiveStreamEndpoint() {
        return isGemmaProviderActive() ? GEMMA_STREAM_ENDPOINT : ZAI_ENDPOINT;
    }

    /**
     * Whether the currently selected AI setup supports visual page inspection:
     * - Gemma 4 26B is natively multimodal on every page.
     * - Z.ai pairs {@code glm-4.7-flash} (fast text) with {@code glm-4.6v-flash} (vision) whenever a
     *   page has diagrams, figures, formulas, or scanned images!
     */
    public static boolean isVisionSupported() {
        return true;
    }

    /**
     * Decides whether the caller should render a JPEG snapshot of the page before calling the AI:
     * - Gemma 4 always inspects the rendered page image alongside extracted text.
     * - Z.ai renders a JPEG only when the page actually contains figures/diagrams/formulas or lacks
     *   extracted text (routing to {@code glm-4.6v-flash}), keeping plain-prose pages ultra-fast on
     *   {@code glm-4.7-flash}!
     */
    public static boolean shouldCapturePageVision(boolean pageHasFiguresOrFormulas, String rawText) {
        if (isGemmaProviderActive()) {
            return true;
        }
        if (pageHasFiguresOrFormulas) {
            return true;
        }
        String trimmed = rawText == null ? "" : rawText.trim();
        return trimmed.length() < 45;
    }

    static String encodeBase64NoWrap(byte[] data) {
        if (data == null || data.length == 0) {
            return "";
        }
        try {
            String b64 = Base64.encodeToString(data, Base64.NO_WRAP);
            if (b64 != null && !b64.isEmpty()) {
                return b64;
            }
        } catch (Throwable ignored) {
        }
        try {
            return java.util.Base64.getEncoder().encodeToString(data);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void diagLog(String msg) {
        try {
            android.util.Log.i("TtsDiag", msg);
        } catch (Throwable ignored) {
            // Unmocked android.util.Log in plain JVM unit tests
        }
    }

    private static void safeLogD(Object... args) {
        try {
            LOG.d(args);
        } catch (Throwable ignored) {
            // AppsConfig.<clinit> touches android.os.Build.DEVICE in plain JVM unit tests
        }
    }

    private static void safeLogE(Throwable t) {
        try {
            LOG.e(t);
        } catch (Throwable ignored) {
        }
    }

    public interface StreamListener {
        void onHeaderReady(
                String languageCode,
                String recommendedVoice,
                VoiceFilterEngine.Params voiceFilter,
                String bgMusic,
                float bgVolume);

        void onSegmentReady(int index, Segment segment);
    }

    /**
     * Package-private HTTP transport hook used solely by JUnit tests to deterministically verify
     * unlimited retry behavior across HTTP 429/5xx, network drops, and empty answers.
     */
    interface TestHttpTransport {
        MockHttpResponse execute(String url, String authHeader, String requestJson, boolean stream) throws IOException;
    }

    static final class MockHttpResponse {
        final int statusCode;
        final String bodyOrSseLines;
        final String retryAfterHeader;

        MockHttpResponse(int statusCode, String bodyOrSseLines, String retryAfterHeader) {
            this.statusCode = statusCode;
            this.bodyOrSseLines = bodyOrSseLines == null ? "" : bodyOrSseLines;
            this.retryAfterHeader = retryAfterHeader;
        }
    }

    static volatile TestHttpTransport testTransportOverride = null;
    static volatile long testRetryDelayOverrideMs = -1L;

    public static OkHttpClient getSharedHttpClient() {
        return HTTP_CLIENT;
    }

    private static final OkHttpClient HTTP_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(150, TimeUnit.SECONDS)
            .build();

    private static final byte KEY_MASK = 0x5a;
    // XOR-0x5a encoded default Z.ai API key ("0d31d1c7137c459aa577b8bd194ec2ad.M1CtlJzdUXvQ7JVz")
    private static final byte[] EMBEDDED_ZAI_KEY_BYTES = new byte[]{
            106, 62, 105, 107, 62, 107, 57, 109, 107, 105, 109, 57, 110, 111, 99, 59,
            59, 111, 109, 109, 56, 98, 56, 62, 107, 99, 110, 63, 57, 104, 59, 62,
            116, 23, 107, 25, 46, 54, 16, 32, 62, 15, 2, 44, 11, 109, 16, 12, 32
    };
    // XOR-0x5a encoded default Google Gemini/Gemma API key
    private static final byte[] EMBEDDED_GEMMA_KEY_BYTES = new byte[]{
            27, 19, 32, 59, 9, 35, 30, 0, 12, 8, 105, 111, 18, 51, 29, 12, 27, 21, 50,
            19, 24, 31, 9, 5, 48, 49, 48, 46, 42, 20, 14, 0, 41, 18, 59, 53, 0, 55, 49
    };

    static boolean isUsableZaiKey(String candidate) {
        if (candidate == null) {
            return false;
        }
        String trimmed = candidate.trim();
        // Ignore empty keys or Google AI Studio keys ("AIza...")
        return !trimmed.isEmpty() && !trimmed.startsWith("AIza");
    }

    static boolean isUsableGemmaKey(String candidate) {
        if (candidate == null) {
            return false;
        }
        String trimmed = candidate.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        // Google AI Studio keys typically start with "AIza" and do not look like Z.ai "<hex>.<secret>" tokens
        if (trimmed.startsWith("AIza")) {
            return true;
        }
        int dot = trimmed.indexOf('.');
        return dot < 0;
    }

    private static String decodeXorKey(byte[] encoded) {
        if (encoded == null || encoded.length == 0) {
            return "";
        }
        byte[] decoded = new byte[encoded.length];
        for (int i = 0; i < encoded.length; i++) {
            decoded[i] = (byte) (encoded[i] ^ KEY_MASK);
        }
        return new String(decoded, StandardCharsets.UTF_8).trim();
    }

    private static String readKeyFileIfPresent(String[] paths) {
        try {
            for (String p : paths) {
                java.io.File f = new java.io.File(p);
                if (f.exists() && f.canRead()) {
                    try (java.io.BufferedReader br = new java.io.BufferedReader(
                            new java.io.InputStreamReader(new java.io.FileInputStream(f), StandardCharsets.UTF_8))) {
                        StringBuilder sb = new StringBuilder();
                        String line;
                        while ((line = br.readLine()) != null) {
                            sb.append(line);
                        }
                        String content = sb.toString().trim();
                        if (!content.isEmpty()) {
                            return content;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    public static String getEffectiveZaiApiKey() {
        try {
            String zaiUser = AppState.get().zaiApiKey;
            if (isUsableZaiKey(zaiUser)) {
                return zaiUser.trim();
            }
            String legacyField = AppState.get().geminiApiKey;
            if (isUsableZaiKey(legacyField)) {
                return legacyField.trim();
            }
        } catch (Throwable ignored) {
        }

        try {
            String sysProp = System.getProperty("zai.api.key");
            if (isUsableZaiKey(sysProp)) {
                return sysProp.trim();
            }
        } catch (Throwable ignored) {
        }

        String fromFile = readKeyFileIfPresent(new String[]{
                "/sdcard/zai_key.txt",
                "/storage/emulated/0/zai_key.txt"
        });
        if (isUsableZaiKey(fromFile)) {
            return fromFile;
        }
        return decodeXorKey(EMBEDDED_ZAI_KEY_BYTES);
    }

    public static String getEffectiveGemmaApiKey() {
        try {
            String userKey = AppState.get().geminiApiKey;
            if (isUsableGemmaKey(userKey)) {
                return userKey.trim();
            }
        } catch (Throwable ignored) {
        }

        try {
            String sysProp = System.getProperty("gemini.api.key");
            if (isUsableGemmaKey(sysProp)) {
                return sysProp.trim();
            }
        } catch (Throwable ignored) {
        }

        String fromFile = readKeyFileIfPresent(new String[]{
                "/sdcard/gemini_key.txt",
                "/storage/emulated/0/gemini_key.txt"
        });
        if (isUsableGemmaKey(fromFile)) {
            return fromFile;
        }
        return decodeXorKey(EMBEDDED_GEMMA_KEY_BYTES);
    }

    public static String getEffectiveApiKey() {
        return isGemmaProviderActive() ? getEffectiveGemmaApiKey() : getEffectiveZaiApiKey();
    }

    // ==================== FAIR PRIORITY SINGLE-FLIGHT GATE ====================
    // Serializes Z.ai / Gemma calls so background prefetch or audiobook workers never trigger
    // 429 concurrency storms against active Live Talk or foreground page playback.

    private static final ReentrantLock GATE_LOCK = new ReentrantLock();
    private static final AtomicLong GATE_SEQ = new AtomicLong(0L);
    private static boolean gateSlotBusy = false;

    private static final class GateWaiter implements Comparable<GateWaiter> {
        final int priority;
        final long seq;
        final Condition cond;
        boolean granted;
        boolean aborted;

        GateWaiter(int priority, long seq, Condition cond) {
            this.priority = priority;
            this.seq = seq;
            this.cond = cond;
        }

        @Override
        public int compareTo(GateWaiter other) {
            int p = Integer.compare(this.priority, other.priority);
            return p != 0 ? p : Long.compare(this.seq, other.seq);
        }
    }

    private static final PriorityQueue<GateWaiter> GATE_WAITERS = new PriorityQueue<GateWaiter>();

    public static void acquireZaiSlot(int priority, EdgeTtsClient.CancelCheck cancel) throws IOException {
        if (cancel != null && cancel.isCancelled()) {
            throw new CancelledException();
        }
        GATE_LOCK.lock();
        try {
            if (!gateSlotBusy && GATE_WAITERS.isEmpty()) {
                gateSlotBusy = true;
                return;
            }
            GateWaiter me = new GateWaiter(priority, GATE_SEQ.incrementAndGet(), GATE_LOCK.newCondition());
            GATE_WAITERS.offer(me);
            while (!me.granted) {
                if ((cancel != null && cancel.isCancelled()) || Thread.currentThread().isInterrupted()) {
                    me.aborted = true;
                    GATE_WAITERS.remove(me);
                    throw new CancelledException();
                }
                try {
                    me.cond.await(120, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    me.aborted = true;
                    GATE_WAITERS.remove(me);
                    Thread.currentThread().interrupt();
                    throw new CancelledException();
                }
            }
        } finally {
            GATE_LOCK.unlock();
        }
    }

    public static void releaseZaiSlot() {
        GATE_LOCK.lock();
        try {
            while (!GATE_WAITERS.isEmpty()) {
                GateWaiter next = GATE_WAITERS.poll();
                if (next != null && !next.aborted) {
                    next.granted = true;
                    next.cond.signal();
                    return;
                }
            }
            gateSlotBusy = false;
        } finally {
            GATE_LOCK.unlock();
        }
    }

    public static long computeRetryDelayMs(int attempt, String retryAfterHeader) {
        long override = testRetryDelayOverrideMs;
        if (override >= 0L) {
            return override;
        }
        if (retryAfterHeader != null && !retryAfterHeader.trim().isEmpty()) {
            try {
                long sec = Long.parseLong(retryAfterHeader.trim());
                if (sec > 0L) {
                    return Math.min(10_000L, sec * 1000L);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        if (attempt <= 1) return 1_000L;
        if (attempt == 2) return 1_800L;
        if (attempt == 3) return 2_800L;
        long jitter = (System.nanoTime() & 0xFFL) * 2L; // 0..510ms jitter
        return 3_800L + jitter;
    }

    public static void sleepRetryBackoff(int attempt, String retryAfterHeader, EdgeTtsClient.CancelCheck cancel)
            throws CancelledException {
        long delayMs = computeRetryDelayMs(attempt, retryAfterHeader);
        if (delayMs <= 0L) {
            if (cancel != null && cancel.isCancelled()) {
                throw new CancelledException();
            }
            return;
        }
        long deadline = System.currentTimeMillis() + delayMs;
        while (true) {
            if (cancel != null && cancel.isCancelled()) {
                throw new CancelledException();
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new CancelledException();
            }
            long rem = deadline - System.currentTimeMillis();
            if (rem <= 0L) {
                return;
            }
            try {
                Thread.sleep(Math.min(120L, rem));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new CancelledException();
            }
        }
    }

    private static final AtomicLong LAST_HTTP_PREWARM_MS = new AtomicLong(0L);

    /**
     * Speculatively establishes a pooled HTTP/2 + TLS 1.3 connection to the active AI endpoint
     * ({@code api.z.ai} or {@code generativelanguage.googleapis.com}) while the user is speaking.
     */
    public static void prewarmConnectionAsync() {
        long now = System.currentTimeMillis();
        long prev = LAST_HTTP_PREWARM_MS.get();
        if (now - prev < 25_000L || !LAST_HTTP_PREWARM_MS.compareAndSet(prev, now)) {
            return;
        }
        final boolean useGemma = isGemmaProviderActive();
        final String key = useGemma ? getEffectiveGemmaApiKey() : getEffectiveZaiApiKey();
        if (key.isEmpty() || testTransportOverride != null) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                Request req;
                if (useGemma) {
                    req = new Request.Builder()
                            .url(GEMMA_PREWARM_URL)
                            .header("x-goog-api-key", key)
                            .get()
                            .build();
                } else {
                    req = new Request.Builder()
                            .url(ZAI_MODELS_PREWARM_URL)
                            .header("Authorization", "Bearer " + key)
                            .header("Accept-Language", "en-US,en")
                            .get()
                            .build();
                }
                try (Response r = HTTP_CLIENT.newCall(req).execute()) {
                    safeLogD("AI TLS prewarm OK: HTTP", r.code());
                } catch (Throwable ignored) {
                }
            }
        }, "ai-tls-prewarm");
        t.setDaemon(true);
        t.start();
    }

    public static final class Segment {
        public final boolean isVisual;
        public final String text;
        public final RectF box;
        public final String bgMusic;
        public final float bgVolume;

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
            this.languageCode = languageCode == null ? "" : languageCode;
            this.recommendedVoice = recommendedVoice == null ? "" : recommendedVoice;
            this.voiceFilter = voiceFilter != null ? voiceFilter : VoiceFilterEngine.Params.NEUTRAL;
            this.bgMusic = NarratorMusicCatalog.normalizeTrackId(bgMusic);
            this.bgVolume = NarratorMusicCatalog.clampCueVolume(bgVolume, 0.18f);
            this.segments = segments == null ? new ArrayList<Segment>() : segments;
        }
    }

    public static final class AuthException extends IOException {
        public AuthException(String message) {
            super(message);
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

    static Map<String, RectF> buildAnchorLookupMap(List<AnchorBlock> anchorBlocks) {
        if (anchorBlocks == null || anchorBlocks.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, RectF> map = new HashMap<String, RectF>(anchorBlocks.size() * 2);
        for (AnchorBlock b : anchorBlocks) {
            if (b != null && !b.id.isEmpty() && b.box != null) {
                map.put(b.id.toUpperCase(Locale.US), b.box);
            }
        }
        return map;
    }

    static RectF resolveSegmentBox(
            JSONObject segObj,
            boolean isVisual,
            boolean visionUsed,
            Map<String, RectF> anchorMap) {
        String id = segObj.optString("id", "").trim();
        if (id.isEmpty()) {
            id = segObj.optString("anchor", "").trim();
        }
        RectF anchorRect = null;
        if (!id.isEmpty() && anchorMap != null && !anchorMap.isEmpty()) {
            String normId = id.toUpperCase(Locale.US);
            if (normId.startsWith("[") && normId.endsWith("]") && normId.length() > 2) {
                normId = normId.substring(1, normId.length() - 1).trim();
            }
            anchorRect = anchorMap.get(normId);
        }
        RectF explicitBox = parseBox(segObj.optJSONArray("box"));
        // For text paragraphs (or whenever no vision image was sent), real MuPDF anchor boxes are
        // 100% pixel-accurate and eliminate blind coordinate guessing!
        if (anchorRect != null && (!isVisual || !visionUsed || explicitBox == null)) {
            return anchorRect;
        }
        if (explicitBox != null) {
            return explicitBox;
        }
        return anchorRect;
    }

    // ==================== INCREMENTAL SSE JSON STREAM PARSER ====================

    static final class IncrementalPageStreamParser {
        private final String customPrompt;
        private final StreamListener listener;
        private final Map<String, RectF> anchorMap;
        private final boolean visionUsed;
        private final StringBuilder rawJsonAccum = new StringBuilder(4096);

        private boolean headerEmitted = false;
        private String headerLang = "";
        private String headerVoice = "";
        private VoiceFilterEngine.Params headerFilter = VoiceFilterEngine.Params.NEUTRAL;
        private String headerBgMusic = "";
        private float headerBgVolume = 0.18f;

        private int segmentsArrayBodyStart = -1;
        private int scanPos = -1;
        private final List<Segment> emittedRawSegments = new ArrayList<Segment>();
        private final List<Segment> acceptedSegments = new ArrayList<Segment>();

        IncrementalPageStreamParser(String customPrompt, StreamListener listener) {
            this(customPrompt, listener, Collections.<String, RectF>emptyMap(), true);
        }

        IncrementalPageStreamParser(
                String customPrompt,
                StreamListener listener,
                Map<String, RectF> anchorMap,
                boolean visionUsed) {
            this.customPrompt = customPrompt == null ? "" : customPrompt.trim();
            this.listener = listener;
            this.anchorMap = anchorMap != null ? anchorMap : Collections.<String, RectF>emptyMap();
            this.visionUsed = visionUsed;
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

        /**
         * Returns true if the SSE JSON chunk carries non-empty {@code delta.reasoning_content}
         * (Z.ai Thinking Mode in progress), allowing callers to keep UI in THINKING state cleanly.
         */
        static boolean hasReasoningDeltaInSsePayload(String jsonPayload) {
            try {
                JSONObject root = new JSONObject(jsonPayload);
                JSONArray choices = root.optJSONArray("choices");
                if (choices != null && choices.length() > 0) {
                    JSONObject first = choices.optJSONObject(0);
                    if (first != null) {
                        JSONObject delta = first.optJSONObject("delta");
                        if (delta != null) {
                            String r = delta.optString("reasoning_content", "");
                            return r != null && !r.isEmpty();
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            return false;
        }

        static String extractTextDeltaFromSsePayload(String jsonPayload) {
            try {
                JSONObject root = new JSONObject(jsonPayload);
                // 1. Z.ai / OpenAI Chat Completions SSE format: choices[0].delta.content
                //    (deliberately ignoring delta.reasoning_content so chain-of-thought is never spoken!)
                JSONArray choices = root.optJSONArray("choices");
                if (choices != null && choices.length() > 0) {
                    JSONObject firstChoice = choices.optJSONObject(0);
                    if (firstChoice == null) {
                        return "";
                    }
                    JSONObject delta = firstChoice.optJSONObject("delta");
                    if (delta != null) {
                        String content = delta.optString("content", "");
                        if (content != null && !content.isEmpty() && !"null".equals(content)) {
                            return content;
                        }
                    }
                    JSONObject message = firstChoice.optJSONObject("message");
                    if (message != null) {
                        String content = message.optString("content", "");
                        if (content != null && !content.isEmpty() && !"null".equals(content)) {
                            return content;
                        }
                    }
                    return "";
                }

                // 2. Google v1beta SSE format (Gemma 4): candidates[0].content.parts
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
                onCompleteSegmentJson(segJson);
            }
        }

        private void onCompleteSegmentJson(String segJson) {
            try {
                JSONObject s = new JSONObject(segJson);
                String text = s.optString("text", "").trim();
                if (text.isEmpty()) {
                    return;
                }
                String kind = s.optString("kind", "text").trim().toLowerCase(Locale.US);
                boolean isVisual = "visual".equals(kind) || "image".equals(kind) || "figure".equals(kind);
                RectF rect = resolveSegmentBox(s, isVisual, visionUsed, anchorMap);
                String segMusic = NarratorMusicCatalog.normalizeTrackId(s.optString("bgMusic", ""));
                double rawSegVol = s.optDouble("bgVolume", -1.0);
                float segVol = rawSegVol < 0.0 ? -1f : NarratorMusicCatalog.clampCueVolume(rawSegVol, headerBgVolume);
                if (headerBgMusic.isEmpty() && !segMusic.isEmpty()) {
                    headerBgMusic = segMusic;
                }
                Segment candidate = new Segment(isVisual, text, rect, segMusic, segVol);

                if (!emittedRawSegments.isEmpty()) {
                    Segment prev = emittedRawSegments.get(emittedRawSegments.size() - 1);
                    if (prev.isVisual && !candidate.isVisual && isRedundantVisualCaption(prev, candidate)) {
                        return;
                    }
                }
                emittedRawSegments.add(candidate);

                if (acceptedSegments.isEmpty() && !headerBgMusic.isEmpty() && candidate.bgMusic.isEmpty()) {
                    candidate = new Segment(
                            candidate.isVisual,
                            candidate.text,
                            candidate.box,
                            headerBgMusic,
                            candidate.bgVolume >= 0f ? candidate.bgVolume : headerBgVolume);
                }
                int idx = acceptedSegments.size();
                acceptedSegments.add(candidate);
                if (listener != null) {
                    listener.onSegmentReady(idx, candidate);
                }
            } catch (Throwable ignored) {
            }
        }

        PageResult buildFinalResult() {
            if (!acceptedSegments.isEmpty()) {
                return new PageResult(
                        headerLang,
                        headerVoice,
                        headerFilter,
                        headerBgMusic,
                        headerBgVolume,
                        new ArrayList<Segment>(acceptedSegments));
            }
            String full = stripJsonFences(rawJsonAccum.toString());
            if (!full.isEmpty()) {
                PageResult fallback = parseJsonRootObject(full, customPrompt, anchorMap, visionUsed);
                if (fallback != null && !fallback.segments.isEmpty()) {
                    emitCachedResultToStreamListener(fallback, listener);
                    return fallback;
                }
            }
            return null;
        }

        int getEmittedSegmentCount() {
            return acceptedSegments.size();
        }

        private static int findTopLevelKeyIndex(CharSequence buf, String keyName) {
            String target = "\"" + keyName + "\"";
            int tLen = target.length();
            int len = buf.length();
            int depth = 0;
            boolean inStr = false;
            boolean esc = false;
            int strStart = -1;
            for (int i = 0; i < len; i++) {
                char c = buf.charAt(i);
                if (inStr) {
                    if (esc) {
                        esc = false;
                    } else if (c == '\\') {
                        esc = true;
                    } else if (c == '"') {
                        inStr = false;
                        if (depth == 1 && (i - strStart + 1) == tLen) {
                            boolean match = true;
                            for (int k = 0; k < tLen; k++) {
                                if (buf.charAt(strStart + k) != target.charAt(k)) {
                                    match = false;
                                    break;
                                }
                            }
                            if (match) {
                                int p = i + 1;
                                while (p < len && Character.isWhitespace(buf.charAt(p))) {
                                    p++;
                                }
                                if (p < len && buf.charAt(p) == ':') {
                                    return strStart;
                                }
                            }
                        }
                    }
                } else {
                    if (c == '"') {
                        inStr = true;
                        strStart = i;
                    } else if (c == '{') {
                        depth++;
                    } else if (c == '}') {
                        if (depth > 0) depth--;
                    }
                }
            }
            return -1;
        }

        private static int findArrayOpenAfterKey(CharSequence buf, int fromIdx) {
            int len = buf.length();
            boolean seenColon = false;
            for (int i = Math.max(0, fromIdx); i < len; i++) {
                char c = buf.charAt(i);
                if (!seenColon) {
                    if (c == ':') {
                        seenColon = true;
                    }
                } else {
                    if (c == '[') {
                        return i;
                    } else if (!Character.isWhitespace(c)) {
                        return -1;
                    }
                }
            }
            return -1;
        }
    }

    private static final int MAX_CACHE_ENTRIES = 64;
    private static final java.util.Map<String, PageResult> memCache =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<String, PageResult>(MAX_CACHE_ENTRIES + 1, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(java.util.Map.Entry<String, PageResult> eldest) {
                            return size() > MAX_CACHE_ENTRIES;
                        }
                    });

    private static final class InFlightCall {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        volatile PageResult result;
        volatile IOException error;
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, InFlightCall> inFlightCalls =
            new java.util.concurrent.ConcurrentHashMap<String, InFlightCall>();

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
        return analyzePageStreaming(
                apiKey, bookPath, pageNumber, pageJpegBytes, rawText, null,
                configuredVoice, customPrompt, previousPageSpokenSummary, listener, cancel);
    }

    /**
     * Real-time SSE streaming page preparation supporting both Z.ai ({@code glm-4.7-flash} +
     * {@code glm-4.6v-flash} Vision with Thinking Mode enabled) and Google ({@code gemma-4-26b-a4b-it}
     * Vision), with unlimited retry while the model has not answered.
     */
    public static PageResult analyzePageStreaming(
            final String apiKey,
            final String bookPath,
            final int pageNumber,
            final byte[] pageJpegBytes,
            final String rawText,
            final List<AnchorBlock> anchorBlocks,
            final String configuredVoice,
            final String customPrompt,
            final String previousPageSpokenSummary,
            final StreamListener listener,
            final EdgeTtsClient.CancelCheck cancel) throws IOException {

        if (cancel != null && cancel.isCancelled()) {
            throw new CancelledException();
        }

        final String trimmedText = rawText == null ? "" : rawText.trim();
        final boolean hasPageImage = pageJpegBytes != null && pageJpegBytes.length > 0;
        if (trimmedText.isEmpty() && !hasPageImage) {
            return new PageResult("", "", new ArrayList<Segment>());
        }
        final String safeText = trimmedText.length() > 9000 ? trimmedText.substring(0, 9000) : trimmedText;
        final String safePrompt = customPrompt == null ? "" : customPrompt.trim();
        final boolean useGemma = isGemmaProviderActive();
        final String diskKey = TtsPageDiskCache.buildGemmaKey(bookPath, pageNumber, safeText, safePrompt);

        PageResult memHit = memCache.get(diskKey);
        if (memHit != null && !memHit.segments.isEmpty()) {
            emitCachedResultToStreamListener(memHit, listener);
            return memHit;
        }

        PageResult diskCached = TtsPageDiskCache.getGemmaPage(diskKey);
        if (diskCached != null && !diskCached.segments.isEmpty()) {
            safeLogD("GemmaPageReader streaming disk cache HIT for page", pageNumber);
            memCache.put(diskKey, diskCached);
            emitCachedResultToStreamListener(diskCached, listener);
            return diskCached;
        }

        final String effectiveKey;
        if (useGemma) {
            effectiveKey = isUsableGemmaKey(apiKey) ? apiKey.trim() : getEffectiveGemmaApiKey();
        } else {
            effectiveKey = isUsableZaiKey(apiKey) ? apiKey.trim() : getEffectiveZaiApiKey();
        }
        if (effectiveKey.isEmpty()) {
            throw new AuthException("AI API key is empty");
        }

        InFlightCall existing = inFlightCalls.get(diskKey);
        if (existing != null) {
            safeLogD("GemmaPageReader streaming joining in-flight prefetch for page", pageNumber);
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

        final int priority = (listener != null) ? PRIORITY_FOREGROUND : PRIORITY_PREFETCH;
        final Map<String, RectF> anchorMap = buildAnchorLookupMap(anchorBlocks);

        try {
            boolean allowZaiVision = hasPageImage;
            int attempt = 0;
            // Unlimited retry loop while the active AI model hasn't answered, until cancelled!
            while (true) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new CancelledException();
                }
                if (Thread.currentThread().isInterrupted()) {
                    throw new CancelledException();
                }
                attempt++;

                final boolean attemptUsesVision = useGemma ? hasPageImage : (hasPageImage && allowZaiVision);
                final String activeModelId = useGemma
                        ? GEMMA_MODEL_ID
                        : (attemptUsesVision ? ZAI_VISION_MODEL_ID : ZAI_TEXT_MODEL_ID);
                final String targetUrl = useGemma ? GEMMA_STREAM_ENDPOINT : ZAI_ENDPOINT;
                final String authHeaderValue = useGemma ? effectiveKey : ("Bearer " + effectiveKey);
                final String requestJson = useGemma
                        ? buildGemmaRequestJson(pageJpegBytes, safeText, anchorBlocks, configuredVoice, safePrompt, previousPageSpokenSummary)
                        : buildZaiRequestJson(activeModelId, attemptUsesVision ? pageJpegBytes : null, safeText, anchorBlocks,
                        configuredVoice, safePrompt, previousPageSpokenSummary, true);

                final AtomicReference<Call> callRef = new AtomicReference<Call>();
                final IncrementalPageStreamParser streamParser =
                        new IncrementalPageStreamParser(safePrompt, listener, anchorMap, attemptUsesVision);
                String retryAfterHeader = null;

                acquireZaiSlot(priority, cancel);
                try {
                    if (!useGemma) {
                        diagLog("tts zai start: model=" + activeModelId + " page=" + pageNumber + " stream=true attempt=" + attempt);
                    } else {
                        diagLog("tts gemma start: model=" + activeModelId + " page=" + pageNumber + " stream=true attempt=" + attempt);
                    }
                    int statusCode;
                    String errorBody = "";
                    TestHttpTransport mockTransport = testTransportOverride;
                    if (mockTransport != null) {
                        MockHttpResponse mockResp = mockTransport.execute(
                                targetUrl, authHeaderValue, requestJson, true);
                        statusCode = mockResp.statusCode;
                        retryAfterHeader = mockResp.retryAfterHeader;
                        if (statusCode >= 200 && statusCode < 300) {
                            String[] lines = mockResp.bodyOrSseLines.split("\n");
                            for (String line : lines) {
                                if (cancel != null && cancel.isCancelled()) {
                                    throw new CancelledException();
                                }
                                streamParser.feedSseDataLine(line);
                            }
                        } else {
                            errorBody = mockResp.bodyOrSseLines;
                        }
                    } else {
                        Request.Builder rb = new Request.Builder()
                                .url(targetUrl)
                                .header("Content-Type", "application/json")
                                .header("Accept", "text/event-stream")
                                .post(RequestBody.create(JSON_MEDIA, requestJson));
                        if (useGemma) {
                            rb.header("x-goog-api-key", effectiveKey);
                        } else {
                            rb.header("Accept-Language", "en-US,en")
                                    .header("Authorization", authHeaderValue);
                        }
                        Request req = rb.build();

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
                            }, "ai-stream-cancel-watch");
                            watcher.setDaemon(true);
                            watcher.start();
                        }

                        try (Response resp = call.execute()) {
                            statusCode = resp.code();
                            retryAfterHeader = resp.header("Retry-After");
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
                    }

                    if (cancel != null && cancel.isCancelled()) {
                        throw new CancelledException();
                    }

                    if (statusCode >= 200 && statusCode < 300) {
                        PageResult parsed = streamParser.buildFinalResult();
                        if (parsed != null && !parsed.segments.isEmpty()) {
                            if (!useGemma) {
                                diagLog("tts zai complete: model=" + activeModelId + " page=" + pageNumber
                                        + " segments=" + parsed.segments.size() + " attempt=" + attempt);
                            } else {
                                diagLog("tts gemma complete: model=" + activeModelId + " page=" + pageNumber
                                        + " segments=" + parsed.segments.size() + " attempt=" + attempt);
                            }
                            memCache.put(diskKey, parsed);
                            TtsPageDiskCache.putGemmaPage(diskKey, parsed);
                            myCall.result = parsed;
                            return parsed;
                        }
                        if (!useGemma && attemptUsesVision && !safeText.isEmpty()) {
                            // If glm-4.6v-flash returned empty segments on a page that also has text, fall back to glm-4.7-flash
                            allowZaiVision = false;
                        }
                        diagLog("tts " + (useGemma ? "gemma" : "zai") + " retry: model=" + activeModelId
                                + " page=" + pageNumber + " attempt=" + attempt + " reason=empty_stream_segments");
                        safeLogD("GemmaPageReader SSE empty answer on attempt", attempt, activeModelId);
                    } else {
                        if (!useGemma && attemptUsesVision && statusCode == 400 && !safeText.isEmpty()) {
                            allowZaiVision = false;
                        }
                        diagLog("tts " + (useGemma ? "gemma" : "zai") + " retry: model=" + activeModelId
                                + " page=" + pageNumber + " attempt=" + attempt + " status=" + statusCode);
                        safeLogD("GemmaPageReader SSE HTTP", statusCode, activeModelId,
                                "attempt", attempt, extractApiError(errorBody));
                    }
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
                    safeLogD("GemmaPageReader SSE network error attempt", attempt, ioe.getMessage());
                } finally {
                    releaseZaiSlot();
                }

                sleepRetryBackoff(attempt, retryAfterHeader, cancel);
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
        return analyzePage(apiKey, bookPath, pageNumber, pageJpegBytes, rawText, null, configuredVoice, customPrompt, "", cancel);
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
        return analyzePage(apiKey, bookPath, pageNumber, pageJpegBytes, rawText, null,
                configuredVoice, customPrompt, previousPageSpokenSummary, cancel);
    }

    public static PageResult analyzePage(
            final String apiKey,
            final String bookPath,
            final int pageNumber,
            final byte[] pageJpegBytes,
            final String rawText,
            final List<AnchorBlock> anchorBlocks,
            final String configuredVoice,
            final String customPrompt,
            final String previousPageSpokenSummary,
            final EdgeTtsClient.CancelCheck cancel) throws IOException {

        if (cancel != null && cancel.isCancelled()) {
            throw new CancelledException();
        }

        final String trimmedText = rawText == null ? "" : rawText.trim();
        final boolean hasPageImage = pageJpegBytes != null && pageJpegBytes.length > 0;
        if (trimmedText.isEmpty() && !hasPageImage) {
            return new PageResult("", "", new ArrayList<Segment>());
        }
        final String safeText = trimmedText.length() > 9000 ? trimmedText.substring(0, 9000) : trimmedText;
        final String safePrompt = customPrompt == null ? "" : customPrompt.trim();
        final boolean useGemma = isGemmaProviderActive();
        final String diskKey = TtsPageDiskCache.buildGemmaKey(bookPath, pageNumber, safeText, safePrompt);

        PageResult memHit = memCache.get(diskKey);
        if (memHit != null && !memHit.segments.isEmpty()) {
            return memHit;
        }

        PageResult diskCached = TtsPageDiskCache.getGemmaPage(diskKey);
        if (diskCached != null && !diskCached.segments.isEmpty()) {
            safeLogD("GemmaPageReader disk cache HIT for page", pageNumber);
            memCache.put(diskKey, diskCached);
            return diskCached;
        }

        final String effectiveKey;
        if (useGemma) {
            effectiveKey = isUsableGemmaKey(apiKey) ? apiKey.trim() : getEffectiveGemmaApiKey();
        } else {
            effectiveKey = isUsableZaiKey(apiKey) ? apiKey.trim() : getEffectiveZaiApiKey();
        }
        if (effectiveKey.isEmpty()) {
            throw new AuthException("AI API key is empty");
        }

        InFlightCall existing = inFlightCalls.get(diskKey);
        if (existing != null) {
            safeLogD("GemmaPageReader joining in-flight prefetch for page", pageNumber);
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

        final Map<String, RectF> anchorMap = buildAnchorLookupMap(anchorBlocks);

        try {
            boolean allowZaiVision = hasPageImage;
            int attempt = 0;
            // Unlimited retry loop while the active AI model hasn't answered, until cancelled!
            while (true) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new CancelledException();
                }
                if (Thread.currentThread().isInterrupted()) {
                    throw new CancelledException();
                }
                attempt++;

                final boolean attemptUsesVision = useGemma ? hasPageImage : (hasPageImage && allowZaiVision);
                final String activeModelId = useGemma
                        ? GEMMA_MODEL_ID
                        : (attemptUsesVision ? ZAI_VISION_MODEL_ID : ZAI_TEXT_MODEL_ID);
                final String targetUrl = useGemma ? GEMMA_ENDPOINT : ZAI_ENDPOINT;
                final String authHeaderValue = useGemma ? effectiveKey : ("Bearer " + effectiveKey);
                final String requestJson = useGemma
                        ? buildGemmaRequestJson(pageJpegBytes, safeText, anchorBlocks, configuredVoice, safePrompt, previousPageSpokenSummary)
                        : buildZaiRequestJson(activeModelId, attemptUsesVision ? pageJpegBytes : null, safeText, anchorBlocks,
                        configuredVoice, safePrompt, previousPageSpokenSummary, false);

                final AtomicReference<Call> callRef = new AtomicReference<Call>();
                String retryAfterHeader = null;

                acquireZaiSlot(PRIORITY_FOREGROUND, cancel);
                try {
                    int statusCode;
                    String respBody;
                    TestHttpTransport mockTransport = testTransportOverride;
                    if (mockTransport != null) {
                        MockHttpResponse mockResp = mockTransport.execute(
                                targetUrl, authHeaderValue, requestJson, false);
                        statusCode = mockResp.statusCode;
                        respBody = mockResp.bodyOrSseLines;
                        retryAfterHeader = mockResp.retryAfterHeader;
                    } else {
                        Request.Builder rb = new Request.Builder()
                                .url(targetUrl)
                                .header("Content-Type", "application/json")
                                .post(RequestBody.create(JSON_MEDIA, requestJson));
                        if (useGemma) {
                            rb.header("x-goog-api-key", effectiveKey);
                        } else {
                            rb.header("Accept-Language", "en-US,en")
                                    .header("Authorization", authHeaderValue);
                        }
                        Request req = rb.build();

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
                                            Thread.sleep(120);
                                        } catch (InterruptedException ignored) {
                                            return;
                                        }
                                    }
                                }
                            }, "ai-cancel-watch");
                            watcher.setDaemon(true);
                            watcher.start();
                        }

                        try (Response resp = call.execute()) {
                            statusCode = resp.code();
                            retryAfterHeader = resp.header("Retry-After");
                            respBody = resp.body() != null ? resp.body().string() : "";
                        } finally {
                            callFinished[0] = true;
                        }
                    }

                    if (cancel != null && cancel.isCancelled()) {
                        throw new CancelledException();
                    }

                    if (statusCode >= 200 && statusCode < 300) {
                        PageResult parsed = parseGeminiResponse(respBody, safePrompt, anchorMap, attemptUsesVision);
                        if (parsed != null && !parsed.segments.isEmpty()) {
                            if (!useGemma) {
                                diagLog("tts zai complete: model=" + activeModelId + " page=" + pageNumber
                                        + " segments=" + parsed.segments.size() + " attempt=" + attempt);
                            } else {
                                diagLog("tts gemma complete: model=" + activeModelId + " page=" + pageNumber
                                        + " segments=" + parsed.segments.size() + " attempt=" + attempt);
                            }
                            memCache.put(diskKey, parsed);
                            TtsPageDiskCache.putGemmaPage(diskKey, parsed);
                            myCall.result = parsed;
                            return parsed;
                        }
                        if (!useGemma && attemptUsesVision && !safeText.isEmpty()) {
                            allowZaiVision = false;
                        }
                        diagLog("tts " + (useGemma ? "gemma" : "zai") + " retry: model=" + activeModelId
                                + " page=" + pageNumber + " attempt=" + attempt + " reason=empty_segments");
                        safeLogD("GemmaPageReader empty answer on attempt", attempt, activeModelId);
                    } else {
                        if (!useGemma && attemptUsesVision && statusCode == 400 && !safeText.isEmpty()) {
                            allowZaiVision = false;
                        }
                        diagLog("tts " + (useGemma ? "gemma" : "zai") + " retry: model=" + activeModelId
                                + " page=" + pageNumber + " attempt=" + attempt + " status=" + statusCode);
                        safeLogD("GemmaPageReader HTTP", statusCode, activeModelId,
                                "attempt", attempt, extractApiError(respBody));
                    }
                } catch (CancelledException ce) {
                    myCall.error = ce;
                    throw ce;
                } catch (IOException ioe) {
                    if (cancel != null && cancel.isCancelled()) {
                        CancelledException ce = new CancelledException();
                        myCall.error = ce;
                        throw ce;
                    }
                    safeLogD("GemmaPageReader network error attempt", attempt, ioe.getMessage());
                } finally {
                    releaseZaiSlot();
                }

                sleepRetryBackoff(attempt, retryAfterHeader, cancel);
            }
        } finally {
            myCall.latch.countDown();
            inFlightCalls.remove(diskKey, myCall);
        }
    }

    static String formatAnchorBlocksPrompt(List<AnchorBlock> anchorBlocks, String fallbackRawText) {
        if (anchorBlocks == null || anchorBlocks.isEmpty()) {
            if (fallbackRawText != null && !fallbackRawText.isEmpty()) {
                return "Extracted page text:\n\"\"\"\n" + fallbackRawText + "\n\"\"\"";
            }
            return "Extracted page text is empty (scanned or full-page visual). Read or describe everything visible on the page.";
        }
        StringBuilder sb = new StringBuilder(fallbackRawText != null ? fallbackRawText.length() + 512 : 1024);
        sb.append("Structured page blocks in exact top-to-bottom reading order (reference each block via its `id` so our reader highlights its exact coordinates automatically):\n");
        for (AnchorBlock b : anchorBlocks) {
            if (b == null || b.id.isEmpty()) continue;
            if (b.isVisual) {
                int ymin = b.box != null ? Math.round(b.box.top * 1000f) : 0;
                int xmin = b.box != null ? Math.round(b.box.left * 1000f) : 0;
                int ymax = b.box != null ? Math.round(b.box.bottom * 1000f) : 1000;
                int xmax = b.box != null ? Math.round(b.box.right * 1000f) : 1000;
                sb.append("[").append(b.id).append(" visual_region=").append(ymin).append(",").append(xmin)
                        .append(",").append(ymax).append(",").append(xmax).append("] ")
                        .append(b.text.isEmpty() ? "(Illustration / diagram / visual formula on page)" : b.text)
                        .append("\n\n");
            } else if (!b.text.isEmpty()) {
                sb.append("[").append(b.id).append("]\n").append(b.text).append("\n\n");
            }
        }
        return sb.toString().trim();
    }

    static String buildRequestJson(
            byte[] pageJpegBytes,
            String rawText,
            String configuredVoice,
            String customPrompt,
            String previousPageSpokenSummary) {
        return buildRequestJson(pageJpegBytes, rawText, configuredVoice, customPrompt, previousPageSpokenSummary, false);
    }

    static String buildRequestJson(
            byte[] pageJpegBytes,
            String rawText,
            String configuredVoice,
            String customPrompt,
            String previousPageSpokenSummary,
            boolean stream) {
        if (isGemmaProviderActive()) {
            return buildGemmaRequestJson(pageJpegBytes, rawText, null, configuredVoice, customPrompt, previousPageSpokenSummary);
        }
        boolean useVision = pageJpegBytes != null && pageJpegBytes.length > 0;
        String zaiModel = useVision ? ZAI_VISION_MODEL_ID : ZAI_TEXT_MODEL_ID;
        return buildZaiRequestJson(zaiModel, pageJpegBytes, rawText, null, configuredVoice, customPrompt, previousPageSpokenSummary, stream);
    }

    /**
     * Optimized Z.ai request builder ({@code glm-4.7-flash} for fast prose & {@code glm-4.6v-flash}
     * for pages with figures/diagrams/formulas):
     * 1. Enables {@code "thinking": {"type": "enabled"}} with {@code max_tokens: 16384} so GLM plans
     *    Russian/English number declensions, math explanations, and persona delivery before speaking.
     * 2. Uses GLM-4.7's native sampling range ({@code temperature: 0.72} with persona, {@code 0.50} standard).
     * 3. Uses real paragraph/figure {@code id} anchors ({@code P1}, {@code P2}, {@code FIG1}) instead
     *    of forcing text-only {@code glm-4.7-flash} to invent {@code [ymin,xmin,ymax,xmax]} blindly,
     *    and omits the 12-knob {@code voiceFilter} object when no custom persona is active.
     */
    static String buildZaiRequestJson(
            String zaiModelId,
            byte[] pageJpegBytes,
            String rawText,
            List<AnchorBlock> anchorBlocks,
            String configuredVoice,
            String customPrompt,
            String previousPageSpokenSummary,
            boolean stream) {
        try {
            final boolean hasCustomPrompt = customPrompt != null && !customPrompt.trim().isEmpty();
            final boolean hasVisionImage = ZAI_VISION_MODEL_ID.equals(zaiModelId)
                    && pageJpegBytes != null && pageJpegBytes.length > 0;
            final boolean hasAnchors = anchorBlocks != null && !anchorBlocks.isEmpty();

            StringBuilder systemPrompt = new StringBuilder(3072);
            systemPrompt.append("You are an elite, expressive human audiobook narrator preparing a SINGLE book/PDF page for Microsoft Edge Neural TTS.\n")
                    .append(hasVisionImage
                            ? "Inspect BOTH the attached page image AND the structured page blocks below.\n"
                            : "Format the book page below for living, natural human speech.\n")
                    .append("Use concise internal reasoning to verify natural number/unit grammar, formulas/vectors, and language fidelity, then output ONLY the raw JSON object.\n\n")
                    .append("Rules:\n")
                    .append("1. STRICT BOOK LANGUAGE RULE (`languageCode`, e.g. \"ru\", \"en\", \"uk\", \"de\", \"fr\", \"es\"):\n")
                    .append("   - ALWAYS output ALL segments (`text` AND `visual` commentary/descriptions) in the EXACT language in which the book page itself is written!\n")
                    .append("   - Even if the persona prompt below is written in Russian while the book is in English (or vice versa), you MUST still read and explain everything in the BOOK'S OWN LANGUAGE!\n")
                    .append("   - THE ONLY EXCEPTION: switch to another language ONLY if the user's custom reading instruction EXPLICITLY commands translating/reading the book in a specific target language (e.g. \"читай на русском\", \"переводи на русский\", \"read this book in English\", \"translate into Spanish\").\n")
                    .append("2. Recommend the best Edge Neural voice matching that target speaking language and persona (`recommendedVoice`, e.g. \"ru-RU-DmitryNeural\", \"ru-RU-SvetlanaNeural\", \"en-US-AndrewMultilingualNeural\", \"de-DE-FlorianMultilingualNeural\", \"en-GB-RyanNeural\"). ")
                    .append("Edge `*MultilingualNeural` voices can speak ANY language fluently while carrying warm vocal character.");
            if (configuredVoice != null && !configuredVoice.trim().isEmpty()) {
                systemPrompt.append(" (User preferred base voice: ").append(configuredVoice.trim()).append(").");
            }
            systemPrompt.append("\n");

            if (hasCustomPrompt) {
                systemPrompt.append("3. Configure our Physical Vocal-Tract & Neural Prosody Filter (`voiceFilter`) to shape the voice organically for the requested persona:\n")
                        .append("   - `pitch` (0.82..1.20, 1.0=neutral; ~0.89-0.93 for older/wise male like Einstein, ~1.06-1.14 for younger), `rate` (0.84..1.20), `formantScale` (0.88..1.12; <1.0 lengthens vocal tract for fuller elder timbre).\n")
                        .append("   - `bassDb` (-6..+6), `midWarmthDb` (-6..+6), `presenceDb` (-6..+6), `trebleDb` (-8..+6), `warmthDrive` (0..0.35), `breathiness` (0..0.15), `vibratoDepth` (0..0.20), `vibratoHz` (4.5..5.5), `roomMix` (0..0.15), `presetLabel`.\n");
            }

            systemPrompt.append("4. Output ordered `segments` in top-to-bottom reading order for THIS PAGE ONLY:\n")
                    .append("   - STRICT VERBATIM BOOK TEXT FOR WORD-BY-WORD HIGHLIGHTING (`kind`: \"text\"): Read the EXACT printed words on the page faithfully word-for-word in order! Do NOT paraphrase, summarize, skip sentences, or rewrite prose — only join hyphenated line-breaks, merge wrapped lines, and skip decorative page numbers or running headers.\n")
                    .append("   - NATURAL SPOKEN NUMBERS, DECIMALS & MEASUREMENT UNITS (APPLIES BY DEFAULT TO ALL `text` AND `visual` SEGMENTS!): ")
                    .append("NEVER leave raw technical notation that TTS would read awkwardly like \"five point zero em\" / \"пять точка ноль м\"! ")
                    .append("Write numbers with `.0` / `,0`, decimals, physical measurement units, math symbols, and abbreviations in natural spoken words with exact grammatical case/declension in the speaking language: ")
                    .append("e.g., `5.0 m` or `5,0 м` -> \"5 метров\" (in Russian) or \"5 meters\" (in English), NOT \"пять точка ноль м\" / \"five point zero m\"; ")
                    .append("`9.8 m/s²` -> \"9 и 8 десятых метра в секунду в квадрате\" / \"9.8 meters per second squared\"; ")
                    .append("`20 °C` -> \"20 градусов Цельсия\" / \"20 degrees Celsius\"; `100 km/h` -> \"100 километров в час\" / \"100 kilometers per hour\"; ")
                    .append("`3.0 kg` -> \"3 килограмма\" / \"3 kilograms\"; `1.5 s` -> \"полторы секунды\" / \"1.5 seconds\"; ")
                    .append("expand `т.е.` -> \"то есть\", `т.д.` -> \"так далее\", `рис. 2` -> \"рисунок 2\", `Fig. 2` -> \"Figure 2\", `г.` -> \"года\".\n")
                    .append("   - VECTORS, MATRICES & MATHEMATICAL CONTINUITY RULE (CRITICAL FOR NATURAL HUMAN EXPLANATION): ")
                    .append("Whenever the page contains vectors (such as `(1, -1, 1)`, `[1, 2, 4]`, column vectors), matrices, vector addition/linear combinations like `(1, 1, 4) + (1, 2, 4)`, dot/cross products, systems of equations, or symbolic coordinate expressions, ")
                    .append("NEVER read raw coordinate digits mechanically like \"один, минус один, один\" or \"один один четыре плюс один два четыре\"! ")
                    .append("Instead, explain in clear, living human words WHAT the vector/matrix represents and WHAT operation is happening, and NATURALLY REFER BACK to your own preceding words/vectors ")
                    .append("(e.g. \"теперь давайте возьмём предыдущий вектор и прибавим к нему вот этот новый вектор — их соответствующие координаты складываются…\" / \"now let's take the previous vector we just looked at and add this second vector component by component…\"). ")
                    .append("Keep surrounding plain prose verbatim in `kind`: \"text\", and emit your natural explanation of vector/matrix formulas as `kind`: \"visual\"!\n");

            if (hasCustomPrompt) {
                systemPrompt.append("   - USER CUSTOM READING INSTRUCTION / PERSONA (HIGHEST PRIORITY FOR VOICE CHARACTER & COMMENTARY):\n")
                        .append("     \"\"\"\n").append(customPrompt.trim()).append("\n     \"\"\"\n")
                        .append("   - Stay deeply in character! Keep printed paragraphs (`kind`: \"text\") verbatim for word-by-word highlighting, and emit persona analogies, thought experiments, or figure walkthroughs as `kind`: \"visual\" segments. Write pure spoken prose ready for TTS (no `[pause]`, no `*` or `#`).\n");
            }

            if (hasVisionImage) {
                systemPrompt.append("   - VISUAL FIGURES, DIAGRAMS & FORMULAS (`kind`: \"visual\"): For meaningful illustrations, diagrams, charts, tables, or graphic equations visible on the page image, insert a `kind`: \"visual\" segment at the natural spot in reading order, vividly explaining what is shown, with `box`: [ymin, xmin, ymax, xmax] (0..1000) around that visual (and `id` if matching a `[FIG...]` block).\n");
            }
            if (hasAnchors) {
                systemPrompt.append("   - ANCHOR IDs (NO BLIND COORDINATE GUESSING): Each input block is labeled `[P1]`, `[P2]`, `[FIG1]`, etc. Set `\"id\": \"P1\"` on each output segment to attach its exact page coordinates automatically")
                        .append(hasVisionImage ? " (include `box` only when pointing to a specific visual region on the page image).\n" : " — do NOT invent `box` numbers!\n");
            }

            systemPrompt.append("   - CAPTION RULE: If a short figure caption repeats what you already explained in an adjacent `kind`: \"visual\" segment, omit that redundant caption.\n")
                    .append(NarratorMusicCatalog.buildGemmaPromptSection())
                    .append("\n")
                    .append("Return STRICT JSON ONLY with this exact key order (`segments` LAST):\n");

            if (hasCustomPrompt) {
                systemPrompt.append("{\"languageCode\":\"...\",\"recommendedVoice\":\"...\",\"bgMusic\":\"...\",\"bgVolume\":0.18,\"voiceFilter\":{\"pitch\":1.0,\"rate\":1.0,\"formantScale\":1.0,\"bassDb\":0.0,\"midWarmthDb\":0.0,\"presenceDb\":0.0,\"trebleDb\":0.0,\"warmthDrive\":0.0,\"breathiness\":0.0,\"vibratoDepth\":0.0,\"vibratoHz\":5.0,\"roomMix\":0.0,\"presetLabel\":\"...\"},\"segments\":[{\"id\":\"P1\",\"kind\":\"text\"|\"visual\",\"text\":\"...\"")
                        .append(hasVisionImage || !hasAnchors ? ",\"box\":[ymin,xmin,ymax,xmax]" : "")
                        .append(",\"bgMusic\":\"...\",\"bgVolume\":0.18}]}");
            } else {
                systemPrompt.append("{\"languageCode\":\"...\",\"recommendedVoice\":\"...\",\"bgMusic\":\"...\",\"bgVolume\":0.18,\"segments\":[{\"id\":\"P1\",\"kind\":\"text\"|\"visual\",\"text\":\"...\"")
                        .append(hasVisionImage || !hasAnchors ? ",\"box\":[ymin,xmin,ymax,xmax]" : "")
                        .append(",\"bgMusic\":\"...\",\"bgVolume\":0.18}]}");
            }

            StringBuilder userPrompt = new StringBuilder(2048);
            if (previousPageSpokenSummary != null && !previousPageSpokenSummary.trim().isEmpty()) {
                String trimmedPrev = previousPageSpokenSummary.trim();
                if (trimmedPrev.length() > 1400) {
                    trimmedPrev = "…" + trimmedPrev.substring(trimmedPrev.length() - 1400);
                }
                userPrompt.append("PREVIOUS SPOKEN NARRATION CONTEXT (your own recent words from the preceding page — use this continuity when referring back to \"the previous vector\", \"the formula we just discussed\", or continuing a sentence across page boundaries, WITHOUT re-reading the previous page):\n\"\"\"\n")
                        .append(trimmedPrev)
                        .append("\n\"\"\"\n\n");
            }
            userPrompt.append(formatAnchorBlocksPrompt(anchorBlocks, rawText));

            JSONArray messages = new JSONArray();
            messages.put(new JSONObject()
                    .put("role", "system")
                    .put("content", systemPrompt.toString()));

            if (hasVisionImage) {
                JSONArray contentArr = new JSONArray();
                String b64 = encodeBase64NoWrap(pageJpegBytes);
                contentArr.put(new JSONObject()
                        .put("type", "image_url")
                        .put("image_url", new JSONObject().put("url", "data:image/jpeg;base64," + b64)));
                contentArr.put(new JSONObject()
                        .put("type", "text")
                        .put("text", userPrompt.toString()));
                messages.put(new JSONObject()
                        .put("role", "user")
                        .put("content", contentArr));
            } else {
                messages.put(new JSONObject()
                        .put("role", "user")
                        .put("content", userPrompt.toString()));
            }

            JSONObject root = new JSONObject();
            root.put("model", zaiModelId);
            root.put("messages", messages);
            root.put("stream", stream);
            root.put("thinking", new JSONObject().put("type", "enabled"));
            root.put("temperature", hasCustomPrompt ? 0.72 : 0.50);
            root.put("max_tokens", 16384);
            if (!hasVisionImage) {
                root.put("response_format", new JSONObject().put("type", "json_object"));
            }
            return root.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Native Google AI {@code v1beta} multimodal request builder for {@code gemma-4-26b-a4b-it}.
     */
    static String buildGemmaRequestJson(
            byte[] pageJpegBytes,
            String rawText,
            List<AnchorBlock> anchorBlocks,
            String configuredVoice,
            String customPrompt,
            String previousPageSpokenSummary) {
        try {
            final boolean hasCustomPrompt = customPrompt != null && !customPrompt.trim().isEmpty();
            final boolean hasAnchors = anchorBlocks != null && !anchorBlocks.isEmpty();
            StringBuilder prompt = new StringBuilder(4096);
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
                    .append("   - `pitch` (float 0.82..1.20, 1.0 = unchanged): ~0.89-0.93 for older/deeper male voices (e.g. Albert Einstein, wise professor), ~0.83-0.88 for deep bass, ~1.06-1.15 for younger voices.\n")
                    .append("   - `rate` (float 0.84..1.20, 1.0 = unchanged): neural speaking cadence (~0.90-0.95 for thoughtful thinkers like Einstein).\n")
                    .append("   - `formantScale` (float 0.88..1.12, 1.0 = unchanged): physical Vocal Tract Length (VTL) formant ratio via TD-PSOLA (<1.0 lengthens vocal tract for older voice; >1.0 shortens).\n")
                    .append("   - `bassDb` (-6..+6), `midWarmthDb` (-6..+6), `presenceDb` (-6..+6), `trebleDb` (-8..+6), `warmthDrive` (0.0..0.35), `breathiness` (0.0..0.15), `vibratoDepth` (0.0..0.22), `vibratoHz` (4.5..5.5), `roomMix` (0.0..0.15), `presetLabel`.\n")
                    .append("   - If there is NO custom persona/voice instruction, keep `voiceFilter` neutral (`pitch`:1.0, `rate`:1.0, `formantScale`:1.0, 0 dB EQ, 0 effects, `presetLabel`:\"Neutral\").\n")
                    .append("4. Output ordered `segments` in top-to-bottom natural reading order for THIS PAGE ONLY:\n")
                    .append("   - STRICT VERBATIM BOOK TEXT FOR WORD-BY-WORD HIGHLIGHTING (`kind`: \"text\"): Read the EXACT printed words on the page faithfully word-for-word in order! Do NOT paraphrase, summarize, skip sentences, or rewrite the book's body text.\n")
                    .append("   - NATURAL SPOKEN NUMBERS, DECIMALS & MEASUREMENT UNITS (APPLIES BY DEFAULT TO ALL `text` AND `visual` SEGMENTS!): ")
                    .append("NEVER leave raw technical notation like \"five point zero em\" / \"пять точка ноль м\"! ")
                    .append("e.g., `5.0 m` or `5,0 м` -> \"5 метров\" (in Russian) or \"5 meters\" (in English); `9.8 m/s²` -> \"9 и 8 десятых метра в секунду в квадрате\" / \"9.8 meters per second squared\"; `20 °C` -> \"20 градусов Цельсия\" / \"20 degrees Celsius\"; expand `т.е.` -> \"то есть\", `т.д.` -> \"так далее\", `рис. 2` -> \"рисунок 2\", `Fig. 2` -> \"Figure 2\".\n")
                    .append("   - VECTORS, MATRICES & MATHEMATICAL CONTINUITY RULE: ")
                    .append("Whenever the page contains vectors (such as `(1, -1, 1)`, `[1, 2, 4]`), matrices, or symbolic coordinate expressions, NEVER read raw coordinate digits mechanically! Explain in living human words WHAT the vector/matrix represents and NATURALLY REFER BACK to your preceding words (e.g. \"теперь возьмём предыдущий вектор и прибавим к нему этот новый вектор…\"), emitting math explanations as `kind`: \"visual\"!\n");
            if (hasCustomPrompt) {
                prompt.append("   - USER CUSTOM READING INSTRUCTION / PERSONA (HIGHEST PRIORITY):\n")
                        .append("     \"\"\"\n").append(customPrompt.trim()).append("\n     \"\"\"\n")
                        .append("   - Keep printed book paragraphs (`kind`: \"text\") word-for-word faithful; emit persona analogies, thought experiments, or explanations of illustrations as `kind`: \"visual\" segments. Write pure spoken words (no `[pause]`, no `*` or `#`).\n");
            }
            prompt.append("   - For meaningful figures, diagrams, charts, tables, equations rendered as graphics, photos, or illustrations (`kind`: \"visual\"): insert them in reading order and set `box`: [ymin, xmin, ymax, xmax] (0..1000) around ONLY that visual element")
                    .append(hasAnchors ? " (and set `id` when matching an input block `[P1]`, `[FIG1]`, etc.)" : "")
                    .append("!\n")
                    .append("   - CAPTION RULE: Do NOT read short redundant picture captions a second time after describing the image.\n")
                    .append(NarratorMusicCatalog.buildGemmaPromptSection())
                    .append("\n")
                    .append("Return STRICT JSON ONLY with this schema:\n")
                    .append("{\"languageCode\":\"...\",\"recommendedVoice\":\"...\",\"bgMusic\":\"...\",\"bgVolume\":0.18,\"voiceFilter\":{\"pitch\":1.0,\"rate\":1.0,\"formantScale\":1.0,\"bassDb\":0.0,\"midWarmthDb\":0.0,\"presenceDb\":0.0,\"trebleDb\":0.0,\"warmthDrive\":0.0,\"breathiness\":0.0,\"vibratoDepth\":0.0,\"vibratoHz\":5.0,\"roomMix\":0.0,\"presetLabel\":\"...\"},\"segments\":[{\"id\":\"P1\",\"kind\":\"text\"|\"visual\",\"text\":\"...\",\"box\":[ymin,xmin,ymax,xmax],\"bgMusic\":\"...\",\"bgVolume\":0.18}]}\n\n");

            if (previousPageSpokenSummary != null && !previousPageSpokenSummary.trim().isEmpty()) {
                String trimmedPrev = previousPageSpokenSummary.trim();
                if (trimmedPrev.length() > 1400) {
                    trimmedPrev = "…" + trimmedPrev.substring(trimmedPrev.length() - 1400);
                }
                prompt.append("PREVIOUS SPOKEN NARRATION CONTEXT (your own recent words from the preceding page — use this continuity WITHOUT re-reading the previous page):\n\"\"\"\n")
                        .append(trimmedPrev)
                        .append("\n\"\"\"\n\n");
            }
            prompt.append(formatAnchorBlocksPrompt(anchorBlocks, rawText));

            JSONArray parts = new JSONArray();
            if (pageJpegBytes != null && pageJpegBytes.length > 0) {
                String b64 = encodeBase64NoWrap(pageJpegBytes);
                if (!b64.isEmpty()) {
                    JSONObject inlineData = new JSONObject();
                    inlineData.put("mimeType", "image/jpeg");
                    inlineData.put("data", b64);
                    parts.put(new JSONObject().put("inlineData", inlineData));
                }
            }
            parts.put(new JSONObject().put("text", prompt.toString()));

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
        return parseGeminiResponse(responseBody, "", Collections.<String, RectF>emptyMap(), true);
    }

    static PageResult parseGeminiResponse(String responseBody, String customPrompt) {
        return parseGeminiResponse(responseBody, customPrompt, Collections.<String, RectF>emptyMap(), true);
    }

    static PageResult parseGeminiResponse(
            String responseBody,
            String customPrompt,
            Map<String, RectF> anchorMap,
            boolean visionUsed) {
        try {
            JSONObject root = new JSONObject(responseBody);

            // 1. Z.ai / OpenAI Chat Completions format: choices[0].message.content
            JSONArray choices = root.optJSONArray("choices");
            if (choices != null && choices.length() > 0) {
                JSONObject firstChoice = choices.optJSONObject(0);
                if (firstChoice == null) {
                    return null;
                }
                JSONObject message = firstChoice.optJSONObject("message");
                String contentText = message != null ? message.optString("content", "") : "";
                if (contentText == null || contentText.isEmpty() || "null".equals(contentText)) {
                    JSONObject delta = firstChoice.optJSONObject("delta");
                    if (delta != null) {
                        contentText = delta.optString("content", "");
                    }
                }
                String jsonText = stripJsonFences(contentText);
                if (jsonText.isEmpty()) {
                    return null;
                }
                return parseJsonRootObject(jsonText, customPrompt, anchorMap, visionUsed);
            }

            // 2. Google v1beta format (Gemma 4): candidates[0].content.parts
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
                if (p == null || p.optBoolean("thought", false)) {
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
            return parseJsonRootObject(jsonText, customPrompt, anchorMap, visionUsed);
        } catch (Throwable t) {
            safeLogE(t);
            return null;
        }
    }

    static PageResult parseJsonRootObject(String jsonText, String customPrompt) {
        return parseJsonRootObject(jsonText, customPrompt, Collections.<String, RectF>emptyMap(), true);
    }

    static PageResult parseJsonRootObject(
            String jsonText,
            String customPrompt,
            Map<String, RectF> anchorMap,
            boolean visionUsed) {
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
                    RectF rect = resolveSegmentBox(s, isVisual, visionUsed, anchorMap);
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
            safeLogE(t);
            return null;
        }
    }

    static List<Segment> deduplicateAdjacentCaptionSegments(List<Segment> raw) {
        if (raw == null || raw.size() <= 1) {
            return raw;
        }
        List<Segment> out = new ArrayList<Segment>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            Segment cur = raw.get(i);
            if (cur == null) continue;
            if (!cur.isVisual && !out.isEmpty()) {
                Segment prev = out.get(out.size() - 1);
                if (prev.isVisual && isRedundantVisualCaption(prev, cur)) {
                    continue;
                }
            }
            out.add(cur);
        }
        return out;
    }

    static boolean isRedundantVisualCaption(Segment visualSeg, Segment textSeg) {
        if (visualSeg == null || textSeg == null || textSeg.text == null) {
            return false;
        }
        String t = textSeg.text.trim();
        if (t.isEmpty() || t.length() > 200) {
            return false;
        }
        String lower = t.toLowerCase(Locale.ROOT);
        boolean hasCaptionPrefix =
                lower.startsWith("рис.") || lower.startsWith("рис ")
                        || lower.startsWith("рисунок ")
                        || lower.startsWith("фото ") || lower.startsWith("фото.")
                        || lower.startsWith("илл.") || lower.startsWith("иллюстрация ")
                        || lower.startsWith("схема ") || lower.startsWith("табл.")
                        || lower.startsWith("таблица ")
                        || lower.startsWith("fig.") || lower.startsWith("fig ")
                        || lower.startsWith("figure ")
                        || lower.startsWith("photo ") || lower.startsWith("plate ")
                        || lower.startsWith("chart ") || lower.startsWith("diagram ")
                        || lower.startsWith("abb.") || lower.startsWith("abbildung ");

        List<String> captionTokens = extractSignificantWords(lower);
        if (captionTokens.isEmpty()) {
            return hasCaptionPrefix;
        }
        String visualLower = visualSeg.text == null ? "" : visualSeg.text.toLowerCase(Locale.ROOT);
        int hits = 0;
        for (String tok : captionTokens) {
            String stem = tok.length() >= 6 ? tok.substring(0, tok.length() - 2) : tok;
            if (visualLower.contains(stem)) {
                hits++;
            }
        }
        float overlapRatio = (float) hits / (float) captionTokens.size();

        if (hasCaptionPrefix && (t.length() <= 140 || overlapRatio >= 0.35f)) {
            return true;
        }
        if (t.length() <= 95 && captionTokens.size() >= 2 && overlapRatio >= 0.65f) {
            if (visualSeg.box != null && textSeg.box != null) {
                float vDist = Math.abs(textSeg.box.top - visualSeg.box.bottom);
                if (vDist > 0.18f && Math.abs(visualSeg.box.top - textSeg.box.bottom) > 0.18f) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static List<String> extractSignificantWords(String lowerText) {
        List<String> words = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < lowerText.length(); i++) {
            char c = lowerText.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                cur.append(c);
            } else {
                if (cur.length() >= 4) {
                    String w = cur.toString();
                    if (!isCaptionStopWord(w)) {
                        words.add(w);
                    }
                }
                cur.setLength(0);
            }
        }
        if (cur.length() >= 4) {
            String w = cur.toString();
            if (!isCaptionStopWord(w)) {
                words.add(w);
            }
        }
        return words;
    }

    private static boolean isCaptionStopWord(String w) {
        return "рисунок".equals(w) || "фото".equals(w) || "иллюстрация".equals(w)
                || "схема".equals(w) || "таблица".equals(w)
                || "figure".equals(w) || "photo".equals(w) || "diagram".equals(w)
                || "chart".equals(w) || "plate".equals(w) || "abbildung".equals(w);
    }

    private static RectF parseBox(JSONArray arr) {
        if (arr == null || arr.length() < 4) {
            return null;
        }
        float ymin = clamp01((float) arr.optDouble(0, 0) / 1000f);
        float xmin = clamp01((float) arr.optDouble(1, 0) / 1000f);
        float ymax = clamp01((float) arr.optDouble(2, 0) / 1000f);
        float xmax = clamp01((float) arr.optDouble(3, 0) / 1000f);
        if (ymax <= ymin || xmax <= xmin) {
            return null;
        }
        RectF r = new RectF();
        r.left = xmin;
        r.top = ymin;
        r.right = xmax;
        r.bottom = ymax;
        return r;
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    static String stripJsonFences(String s) {
        if (s == null) return "";
        String trimmed = s.trim();
        if (trimmed.startsWith("```")) {
            int nl = trimmed.indexOf('\n');
            if (nl > 0) {
                trimmed = trimmed.substring(nl + 1);
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3);
            }
        }
        int firstBrace = trimmed.indexOf('{');
        int lastBrace = trimmed.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return trimmed.substring(firstBrace, lastBrace + 1).trim();
        }
        return trimmed.trim();
    }

    private static String extractApiError(String body) {
        if (body == null || body.isEmpty()) return "empty response";
        try {
            JSONObject obj = new JSONObject(body);
            JSONObject err = obj.optJSONObject("error");
            if (err != null) {
                String code = err.optString("code", "");
                String msg = err.optString("message", body);
                return code.isEmpty() ? msg : ("[" + code + "] " + msg);
            }
            String topMsg = obj.optString("message", "");
            if (!topMsg.isEmpty()) {
                String topCode = obj.optString("code", "");
                return topCode.isEmpty() ? topMsg : ("[" + topCode + "] " + topMsg);
            }
        } catch (Exception ignored) {
        }
        return body.length() > 160 ? body.substring(0, 160) : body;
    }
}
