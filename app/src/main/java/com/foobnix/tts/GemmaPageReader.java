package com.foobnix.tts;

import android.content.Context;
import android.graphics.RectF;
import android.util.Base64;

import com.foobnix.LibreraApp;
import com.foobnix.android.utils.LOG;
import com.foobnix.model.AppState;
import com.foobnix.pdf.info.R;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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

    public static final String PROVIDER_AUTO = AppState.AI_PROVIDER_AUTO;
    public static final String PROVIDER_ZAI = AppState.AI_PROVIDER_ZAI;
    public static final String PROVIDER_GEMMA = AppState.AI_PROVIDER_GEMMA;
    public static final String PROVIDER_CF = "cloudflare";

    public static final String ZAI_MODEL_ID = "glm-4.6v-flash";
    public static final String ZAI_VISION_MODEL_ID = ZAI_MODEL_ID;
    public static final String ZAI_TEXT_MODEL_ID = ZAI_MODEL_ID;

    public static final String GEMMA_MODEL_ID = "gemma-4-26b-a4b-it";
    public static final String GEMMA_26B_MODEL_ID = "gemma-4-26b-a4b-it";
    public static final String GEMMA_31B_MODEL_ID = "gemma-4-31b-it";

    /** Retained for compatibility with existing callers/tests. */
    public static final String MODEL_ID = ZAI_MODEL_ID;

    public static final String ZAI_ENDPOINT = "https://api.z.ai/api/paas/v4/chat/completions";
    private static final String ZAI_MODELS_PREWARM_URL = "https://api.z.ai/api/paas/v4/models";

    public static final String GEMMA_BASE_MODELS_URL = "https://generativelanguage.googleapis.com/v1beta/models/";
    public static final String GEMMA_ENDPOINT =
            GEMMA_BASE_MODELS_URL + GEMMA_26B_MODEL_ID + ":generateContent";
    public static final String GEMMA_STREAM_ENDPOINT =
            GEMMA_BASE_MODELS_URL + GEMMA_26B_MODEL_ID + ":streamGenerateContent?alt=sse";
    public static final String GEMMA_31B_ENDPOINT =
            GEMMA_BASE_MODELS_URL + GEMMA_31B_MODEL_ID + ":generateContent";
    public static final String GEMMA_31B_STREAM_ENDPOINT =
            GEMMA_BASE_MODELS_URL + GEMMA_31B_MODEL_ID + ":streamGenerateContent?alt=sse";
    private static final String GEMMA_PREWARM_URL = GEMMA_BASE_MODELS_URL + GEMMA_26B_MODEL_ID;

    public static final String ENDPOINT = ZAI_ENDPOINT;
    public static final String STREAM_ENDPOINT = ZAI_ENDPOINT;
    private static final MediaType JSON_MEDIA = MediaType.parse("application/json; charset=utf-8");

    // Soft per-(key, Gemma model) minute budget for 15,000 Input TPM / 30 RPM AI Studio Free Tier
    static final int GEMMA_TPM_SOFT_LIMIT = 14_500;
    static final int GEMMA_RPM_SOFT_LIMIT = 28;
    private static final long DEFAULT_429_COOLDOWN_MS = 42_000L;

    /** How many upcoming pages are prepared in the background while the current one plays. */
    public static final int PREFETCH_AHEAD_PAGES = 4;

    /** A scheduled page is re-planned after this many ms (self-healing after failed/stuck tasks). */
    public static final long PREFETCH_SCHEDULE_TTL_MS = 90_000L;

    /**
     * Rolling lookahead window: the pages to prepare in the background while {@code currentPage}
     * is being played. Pages scheduled within {@code scheduleTtlMs} are skipped, so every page
     * start refills the window without duplicating fresh work - while failed or dead pages
     * become eligible again once their schedule entry goes stale.
     */
    static java.util.List<Integer> planPrefetchPages(int currentPage, int totalPages,
            java.util.Map<Integer, Long> alreadyScheduled, long nowMs, long scheduleTtlMs) {
        java.util.ArrayList<Integer> out = new java.util.ArrayList<Integer>();
        for (int delta = 1; delta <= PREFETCH_AHEAD_PAGES; delta++) {
            int page = currentPage + delta;
            if (page >= totalPages) {
                break;
            }
            if (page < 0) {
                continue;
            }
            Long scheduledAt = alreadyScheduled == null ? null : alreadyScheduled.get(page);
            if (scheduledAt != null && nowMs - scheduledAt < scheduleTtlMs) {
                continue;
            }
            out.add(page);
        }
        return out;
    }

    public static final int PRIORITY_LIVE_TALK = 0;
    public static final int PRIORITY_FOREGROUND = 1;
    public static final int PRIORITY_PREFETCH = 2;
    public static final int PRIORITY_EXPORT = 3;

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
            if (PROVIDER_ZAI.equalsIgnoreCase(p)) {
                return PROVIDER_ZAI;
            }
        } catch (Throwable ignored) {
        }
        return PROVIDER_AUTO;
    }

    public static void setActiveProvider(String provider) {
        String normalized;
        if (PROVIDER_GEMMA.equalsIgnoreCase(provider)) {
            normalized = PROVIDER_GEMMA;
        } else if (PROVIDER_ZAI.equalsIgnoreCase(provider)) {
            normalized = PROVIDER_ZAI;
        } else {
            normalized = PROVIDER_AUTO;
        }
        try {
            AppState.get().ttsAiProvider = normalized;
        } catch (Throwable ignored) {
        }
    }

    public static boolean isGemmaProviderActive() {
        return PROVIDER_GEMMA.equals(getActiveProvider());
    }

    public static boolean isZaiProviderActive() {
        return PROVIDER_ZAI.equals(getActiveProvider());
    }

    public static boolean isAutoRouterActive() {
        return PROVIDER_AUTO.equals(getActiveProvider());
    }

    /**
     * Unified under-the-hood brand label (hides internal GLM / Gemma model names from end users).
     */
    public static String getActiveModelBrandName() {
        return "Librera AI";
    }

    public static String getActiveProviderDisplayName(boolean ru) {
        return ru ? "Умный ИИ-чтец Librera" : "Librera Smart AI Narrator";
    }

    public static String getActiveModelDisplayLabel(boolean ru) {
        return getActiveProviderDisplayName(ru);
    }

    public static String getActiveCacheModelTag() {
        String p = getActiveProvider();
        if (PROVIDER_GEMMA.equals(p)) {
            return PROVIDER_GEMMA + ":gemma4";
        }
        if (PROVIDER_ZAI.equals(p)) {
            return PROVIDER_ZAI + ":" + ZAI_MODEL_ID;
        }
        return "smart:v9";
    }

    public static String getActiveStreamEndpoint() {
        String cf = getEffectiveCloudflareRouterUrl();
        if (!cf.isEmpty()) {
            return cf + "/v1/route";
        }
        return isZaiProviderActive() ? ZAI_ENDPOINT : GEMMA_STREAM_ENDPOINT;
    }

    public static boolean isVisionSupported() {
        return true;
    }

    /**
     * Always capture the page image (parity with the pre-GLM quality reader 0880170).
     * The 15K-TPM "skip screenshot on plain prose pages" optimization was measured to REDUCE
     * narration quality: the vision model uses the real page layout (headings, italics, scene
     * breaks, drop caps) as prosody cues. Quality is the top priority - image tokens are not saved.
     */
    public static boolean shouldCapturePageVision(boolean pageHasFiguresOrFormulas, String rawText) {
        if ("smart".equals(tuningVisionMode)) {
            // Economy mode (the old 15K-TPM gate): screenshot only on figure/formula pages
            // and short caption pages.
            if (pageHasFiguresOrFormulas) return true;
            if (rawText == null) return true;
            return rawText.trim().length() < 90;
        }
        return true;
    }

    public static String getEffectiveCloudflareRouterUrl() {
        try {
            String override = testCloudflareRouterUrlOverride;
            if (override != null) {
                return trimTrailingSlash(override);
            }
        } catch (Throwable ignored) {
        }
        try {
            AppState st = AppState.get();
            if (st != null && st.cfRouterUrl != null && !st.cfRouterUrl.trim().isEmpty()) {
                String u = trimTrailingSlash(st.cfRouterUrl);
                if (u.startsWith("https://") || u.startsWith("http://")) {
                    return u;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            String sysProp = System.getProperty("cf.router.url");
            if (sysProp != null && !sysProp.trim().isEmpty()) {
                return trimTrailingSlash(sysProp);
            }
        } catch (Throwable ignored) {
        }
        String otaCf = remoteCfWorkerUrl;
        if (otaCf != null && !otaCf.isEmpty()) {
            return trimTrailingSlash(otaCf);
        }
        try {
            Context ctx = LibreraApp.context;
            if (ctx != null) {
                String fromRes = ctx.getString(R.string.cf_router_url);
                if (fromRes != null && !fromRes.trim().isEmpty()) {
                    String u = trimTrailingSlash(fromRes);
                    if (u.startsWith("https://") || u.startsWith("http://")) {
                        return u;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String trimTrailingSlash(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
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
        }
    }

    private static void safeLogD(Object... args) {
        try {
            LOG.d(args);
        } catch (Throwable ignored) {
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

    interface TestHttpTransport {
        MockHttpResponse execute(String url, String authHeader, String requestJson, boolean stream) throws IOException;
    }

    static final class MockHttpResponse {
        final int statusCode;
        final String bodyOrSseLines;
        final String retryAfterHeader;
        final String routedModelHeader;
        final boolean simulateTtftTimeout;

        MockHttpResponse(int statusCode, String bodyOrSseLines, String retryAfterHeader) {
            this(statusCode, bodyOrSseLines, retryAfterHeader, "");
        }

        MockHttpResponse(int statusCode, String bodyOrSseLines, String retryAfterHeader, String routedModelHeader) {
            this(statusCode, bodyOrSseLines, retryAfterHeader, routedModelHeader, false);
        }

        MockHttpResponse(int statusCode, String bodyOrSseLines, String retryAfterHeader, String routedModelHeader, boolean simulateTtftTimeout) {
            this.statusCode = statusCode;
            this.bodyOrSseLines = bodyOrSseLines == null ? "" : bodyOrSseLines;
            this.retryAfterHeader = retryAfterHeader;
            this.routedModelHeader = routedModelHeader == null ? "" : routedModelHeader;
            this.simulateTtftTimeout = simulateTtftTimeout;
        }
    }

    static volatile TestHttpTransport testTransportOverride = null;
    static volatile long testRetryDelayOverrideMs = -1L;
    static volatile long testTtftBudgetOverrideMs = -1L;

    /** Time-to-first-token budget: if a model emits NO token within this window, the request
     * rotates to the NEXT model and cycles until one answers on time. */
    // 60s (was 15s): the pre-GLM quality reader (0880170) had NO TTFT kill at all and simply
    // waited for the model's full-thinking answer. With full thinking restored, the first
    // content token legitimately arrives after 15-45s of silent deliberation - a 15s budget
    // killed every working request mid-thought and rotated models endlessly (the "very slow"
    // regression). 60s still catches truly dead connections while letting thinking finish.
    static final long TTFT_TIMEOUT_MS = 60_000L;

    // ==================== SITE-CONTROLLED READER TUNING (realtime via OTA pool) ====================
    // Defaults = the validated pre-GLM quality baseline (0880170) + the 60s TTFT fix.
    // Synced from the router admin panel through applyRemoteAiPoolJson("tuning").
    // Google/Gemma thinking ladder: "full" = no thinkingConfig (unbounded deliberation, the
    // 0880170 quality baseline) | "high" | "medium" | "low" | "minimal" = thinkingConfig.thinkingLevel
    // (the documented Gemini 3.x enum: minimal|low|medium|high). GLM-4.6 has only on/off:
    // "minimal" disables where the JSON-safety heuristic allows, higher rungs force thinking on.
    static volatile String tuningThinkingLevel = "full";
    // Live Talk keeps its own dial - default "minimal" for conversational responsiveness.
    static volatile String tuningLiveTalkThinkingLevel = "minimal";
    static volatile long tuningTtftBudgetMs = -1L;             // -1 = TTFT_TIMEOUT_MS
    static volatile String tuningVisionMode = "always";        // "always" | "smart"
    static volatile int tuningImageThumb = 768;
    static volatile int tuningImageMaxDim = 1024;
    static volatile int tuningImageQuality = 72;
    static volatile double tuningTemperature = 0.15;
    static volatile double tuningCustomTemperature = 0.35;
    /** Site-admin override of the page-analysis system prompt (pool JSON "pageSystemPrompt").
     *  Empty = built-in prompts. Non-empty = replaces the system text (tokens {{VOICE_CATALOG}},
     *  {{MUSIC_CATALOG}}, {{TRANSLATION_MAP}}, {{PERSONA}} are expanded; the strict-JSON schema
     *  and the absolute user command block are appended automatically so the parse contract
     *  can never be lost). */
    static volatile String remotePageSystemPrompt = "";

    static void applyTuningFromJson(JSONObject t) {
        if (t == null) return;
        try {
            String tl = t.optString("thinkingLevel", "").toLowerCase(java.util.Locale.ROOT);
            if (isThinkingLevel(tl)) tuningThinkingLevel = tl;
            String tlt = t.optString("liveTalkThinkingLevel", "").toLowerCase(java.util.Locale.ROOT);
            if (isThinkingLevel(tlt)) tuningLiveTalkThinkingLevel = tlt;
            String vm = t.optString("visionMode", "").toLowerCase(java.util.Locale.ROOT);
            if ("always".equals(vm) || "smart".equals(vm)) tuningVisionMode = vm;
            long ttft = t.optLong("tuningTtftBudgetMs", -1L);
            if (!t.has("ttftBudgetMs")) {
                // allow either key
            } else {
                ttft = t.optLong("ttftBudgetMs", -1L);
            }
            if (ttft >= 5_000L && ttft <= 300_000L) tuningTtftBudgetMs = ttft;
            int thumb = t.optInt("imageThumb", -1);
            if (thumb >= 320 && thumb <= 1440) tuningImageThumb = thumb;
            int maxDim = t.optInt("imageMaxDim", -1);
            if (maxDim >= 512 && maxDim <= 2048) tuningImageMaxDim = maxDim;
            int q = t.optInt("imageQuality", -1);
            if (q >= 40 && q <= 95) tuningImageQuality = q;
            if (t.has("temperature")) {
                double v = t.optDouble("temperature", -1);
                if (v >= 0 && v <= 1) tuningTemperature = v;
            }
            if (t.has("customTemperature")) {
                double v = t.optDouble("customTemperature", -1);
                if (v >= 0 && v <= 1) tuningCustomTemperature = v;
            }
        } catch (Throwable ignored) {
        }
    }

    static boolean isThinkingLevel(String lv) {
        return "full".equals(lv) || "high".equals(lv) || "medium".equals(lv)
                || "low".equals(lv) || "minimal".equals(lv);
    }

    /** thinkingConfig for the Google/Gemma request; null = omit entirely ("full" rung). */
    static JSONObject thinkingConfigForLevel(String level) {
        String lv = level == null ? "" : level.toLowerCase(java.util.Locale.ROOT);
        if ("full".equals(lv) || lv.isEmpty()) return null;
        if (!isThinkingLevel(lv)) return null;
        try {
            return new JSONObject().put("thinkingLevel", lv);
        } catch (Throwable t) {
            return null;
        }
    }

    static long ttftBudgetMs() {
        long ov = testTtftBudgetOverrideMs;
        if (ov >= 0) return ov;
        long t = tuningTtftBudgetMs;
        return t > 0 ? t : TTFT_TIMEOUT_MS;
    }
    static volatile String testCloudflareRouterUrlOverride = null;

    public static OkHttpClient getSharedHttpClient() {
        return HTTP_CLIENT;
    }

    private static final OkHttpClient HTTP_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(150, TimeUnit.SECONDS)
            .build();

    private static final byte KEY_MASK = 0x5a;
    // SECURITY: NO API keys are ever shipped inside the APK! All AI traffic goes through the
    // server-side Smart AI Router (https://librera-ai-router.vercel.app) which holds the keys.
    // Only user-provided keys (settings / sdcard key files) are used for direct model calls.

    // XOR-0x5a encoded seed for AES-256-GCM OTA Cloud Key Pool ("LBR1.<base64(iv12+ct+tag16)>")
    private static final byte[] EMBEDDED_POOL_CIPHER_SEED = new byte[]{
            22, 51, 56, 40, 63, 40, 59, 9, 55, 59, 40, 46, 27, 51, 10, 53, 53, 54,
            25, 51, 42, 50, 63, 40, 12, 107, 96, 109, 56, 111, 110, 110, 62, 60, 57,
            96, 27, 31, 9, 104, 111, 108, 29, 25, 23
    };
    public static final String PRIMARY_VERCEL_OTA_POOL_URL =
            "https://librera-ai-router.vercel.app/api/ota-pool";
    public static final String REMOTE_AI_POOL_URL =
            "https://api.github.com/repos/FreedoomForm/LibreraReader/releases/tags/librera-ai-config";
    private static final AtomicLong LAST_REMOTE_POOL_SYNC_MS = new AtomicLong(0L);
    private static volatile boolean localPoolCacheLoaded = false;
    private static volatile String remoteCfWorkerUrl = "";
    private static volatile String remoteRoutingStrategy = "26b_then_31b";

    static void resetRemoteAiPoolForTests() {
        remoteCfWorkerUrl = "";
        remoteRoutingStrategy = "26b_then_31b";
        LAST_REMOTE_POOL_SYNC_MS.set(0L);
        tuningThinkingLevel = "full";
        tuningLiveTalkThinkingLevel = "minimal";
        tuningTtftBudgetMs = -1L;
        tuningVisionMode = "always";
        tuningImageThumb = 768;
        tuningImageMaxDim = 1024;
        tuningImageQuality = 72;
        tuningTemperature = 0.15;
        tuningCustomTemperature = 0.35;
        remotePageSystemPrompt = "";
    }

    private static byte[] derivePoolAes256Key() throws Exception {
        String seed = decodeXorKey(EMBEDDED_POOL_CIPHER_SEED);
        java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
        return sha.digest(seed.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] decodeBase64Compat(String b64) {
        if (b64 == null || b64.isEmpty()) return new byte[0];
        try {
            byte[] out = Base64.decode(b64, Base64.DEFAULT);
            if (out != null && out.length > 0) return out;
        } catch (Throwable ignored) {
        }
        try {
            return java.util.Base64.getMimeDecoder().decode(b64);
        } catch (Throwable ignored) {
            return new byte[0];
        }
    }

    public static String encryptAiPoolJson(String plainJson) {
        try {
            byte[] keyBytes = derivePoolAes256Key();
            byte[] iv = new byte[12];
            new java.security.SecureRandom().nextBytes(iv);
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    javax.crypto.Cipher.ENCRYPT_MODE,
                    new javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                    new javax.crypto.spec.GCMParameterSpec(128, iv));
            byte[] ct = cipher.doFinal(plainJson.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(ct, 0, combined, iv.length, ct.length);
            return "LBR1." + encodeBase64NoWrap(combined);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to encrypt AI pool JSON", e);
        }
    }

    public static String decryptAiPoolPayload(String envelope) {
        if (envelope == null) return "";
        String trimmed = envelope.trim();
        if (trimmed.startsWith("{")) {
            try {
                trimmed = new JSONObject(trimmed).optString("body", "").trim();
            } catch (Throwable ignored) {
            }
        }
        int marker = trimmed.indexOf("LBR1.");
        if (marker > 0) {
            trimmed = trimmed.substring(marker).trim();
        }
        if (!trimmed.startsWith("LBR1.")) return "";
        String b64Part = trimmed.substring(5).trim();
        int ws = 0;
        while (ws < b64Part.length() && !Character.isWhitespace(b64Part.charAt(ws)) && b64Part.charAt(ws) != '"') {
            ws++;
        }
        b64Part = b64Part.substring(0, ws);
        try {
            byte[] combined = decodeBase64Compat(b64Part);
            if (combined.length < 12 + 16 + 2) return "";
            byte[] iv = new byte[12];
            byte[] ct = new byte[combined.length - 12];
            System.arraycopy(combined, 0, iv, 0, 12);
            System.arraycopy(combined, 12, ct, 0, ct.length);
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    javax.crypto.Cipher.DECRYPT_MODE,
                    new javax.crypto.spec.SecretKeySpec(derivePoolAes256Key(), "AES"),
                    new javax.crypto.spec.GCMParameterSpec(128, iv));
            byte[] plain = cipher.doFinal(ct);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    public static boolean applyRemoteAiPoolJson(String json) {
        if (json == null || json.trim().isEmpty()) return false;
        try {
            JSONObject obj = new JSONObject(json);
            // SECURITY: API keys from the OTA pool are NEVER imported into the app — keys live
            // ONLY on the server-side router. The pool only syncs the router URL + routing strategy.
            String cf = trimTrailingSlash(obj.optString("cfWorkerUrl", ""));
            if (!cf.startsWith("https://") && !cf.startsWith("http://")) {
                cf = "";
            }
            String strat = obj.optString("routingStrategy", "26b_then_31b").trim();
            if (strat.isEmpty()) strat = "26b_then_31b";

            remoteCfWorkerUrl = cf;
            remoteRoutingStrategy = strat;
            remotePageSystemPrompt = obj.optString("pageSystemPrompt", "").trim();
            if (obj.has("tuning")) {
                applyTuningFromJson(obj.optJSONObject("tuning"));
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void ensureLocalPoolCacheLoadedOnce() {
        if (localPoolCacheLoaded || testTransportOverride != null) return;
        localPoolCacheLoaded = true;
        try {
            Context ctx = LibreraApp.context;
            if (ctx == null) return;
            java.io.File cacheFile = new java.io.File(ctx.getCacheDir(), "ai_pool_cache.enc");
            if (!cacheFile.exists() || !cacheFile.canRead()) return;
            String enc = readKeyFileIfPresent(new String[]{cacheFile.getAbsolutePath()});
            String dec = decryptAiPoolPayload(enc);
            if (!dec.isEmpty()) {
                applyRemoteAiPoolJson(dec);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void syncRemoteAiPoolAsync() {
        if (testTransportOverride != null) return;
        ensureLocalPoolCacheLoadedOnce();
        long now = System.currentTimeMillis();
        long prev = LAST_REMOTE_POOL_SYNC_MS.get();
        if (now - prev < 180_000L || !LAST_REMOTE_POOL_SYNC_MS.compareAndSet(prev, now)) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String[] endpoints = new String[]{PRIMARY_VERCEL_OTA_POOL_URL, REMOTE_AI_POOL_URL};
                long minuteBucket = System.currentTimeMillis() / 60_000L;
                for (String ep : endpoints) {
                    try {
                        Request req = new Request.Builder()
                                .url(ep + "?t=" + minuteBucket)
                                .header("Cache-Control", "no-cache")
                                .get()
                                .build();
                        try (Response resp = HTTP_CLIENT.newCall(req).execute()) {
                            if (resp.isSuccessful() && resp.body() != null) {
                                String enc = resp.body().string().trim();
                                String dec = decryptAiPoolPayload(enc);
                                if (!dec.isEmpty() && applyRemoteAiPoolJson(dec)) {
                                    Context ctx = LibreraApp.context;
                                    if (ctx != null) {
                                        java.io.File cacheFile = new java.io.File(ctx.getCacheDir(), "ai_pool_cache.enc");
                                        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(cacheFile, false)) {
                                            fos.write(enc.getBytes(StandardCharsets.UTF_8));
                                        }
                                    }
                                    return;
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "ai-pool-ota-sync");
        t.setDaemon(true);
        t.start();
    }

    /**
     * FREE-FORMAT API KEYS (2026-12 user requirement): the token format is NOT constrained
     * for either service. A key is usable when it is a non-empty string that is not a URL
     * (endpoints pasted into key fields are a common mistake). No AIza/dot/shape rules.
     */
    static boolean isUsableZaiKey(String candidate) {
        if (candidate == null) {
            return false;
        }
        String trimmed = candidate.trim();
        return !trimmed.isEmpty() && !trimmed.startsWith("http");
    }

    /**
     * FREE-FORMAT API KEYS (2026-12 user requirement): any non-empty non-URL token is a
     * valid Google key — no AIza-prefix or dot-free rules. Provider membership is decided
     * by the field/list the key was placed into, never by its shape.
     */
    static boolean isUsableGemmaKey(String candidate) {
        return isUsableZaiKey(candidate);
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
                            sb.append(line).append('\n');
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

    public static List<String> getAllUsableGemmaApiKeys(String explicitHint) {
        ensureLocalPoolCacheLoadedOnce();
        LinkedHashSet<String> set = new LinkedHashSet<String>();
        collectKeysInto(set, explicitHint, true);
        try {
            collectKeysInto(set, AppState.get().geminiApiKey, true);
        } catch (Throwable ignored) {
        }
        try {
            collectKeysInto(set, System.getProperty("gemini.api.key"), true);
        } catch (Throwable ignored) {
        }
        collectKeysInto(set, readKeyFileIfPresent(new String[]{
                "/sdcard/gemini_key.txt",
                "/storage/emulated/0/gemini_key.txt"
        }), true);
        return new ArrayList<String>(set);
    }

    public static List<String> getAllUsableZaiApiKeys(String explicitHint) {
        ensureLocalPoolCacheLoadedOnce();
        LinkedHashSet<String> set = new LinkedHashSet<String>();
        collectKeysInto(set, explicitHint, false);
        try {
            // Lane purity (free-format keys): the Z.ai lane is fed ONLY by the Z.ai field/
            // property/file. The Google field never leaks here — with no format rules a
            // shared field could not be sorted by shape, so membership is explicit.
            collectKeysInto(set, AppState.get().zaiApiKey, false);
        } catch (Throwable ignored) {
        }
        try {
            collectKeysInto(set, System.getProperty("zai.api.key"), false);
        } catch (Throwable ignored) {
        }
        collectKeysInto(set, readKeyFileIfPresent(new String[]{
                "/sdcard/zai_key.txt",
                "/storage/emulated/0/zai_key.txt"
        }), false);
        return new ArrayList<String>(set);
    }

    private static void collectKeysInto(Set<String> out, String rawMulti, boolean googleMode) {
        if (rawMulti == null || rawMulti.trim().isEmpty()) {
            return;
        }
        String[] parts = rawMulti.split("[\\r\\n,;]+");
        for (String p : parts) {
            String item = p.trim();
            if (item.contains("|")) {
                item = item.substring(item.indexOf('|') + 1).trim();
            }
            if (googleMode ? isUsableGemmaKey(item) : isUsableZaiKey(item)) {
                out.add(item);
            }
        }
    }

    public static String getEffectiveZaiApiKey() {
        List<String> keys = getAllUsableZaiApiKeys(null);
        return keys.isEmpty() ? "" : keys.get(0);
    }

    public static String getEffectiveGemmaApiKey() {
        List<String> keys = getAllUsableGemmaApiKeys(null);
        return keys.isEmpty() ? "" : keys.get(0);
    }

    public static String getEffectiveApiKey() {
        if (isZaiProviderActive()) {
            return getEffectiveZaiApiKey();
        }
        String g = getEffectiveGemmaApiKey();
        return !g.isEmpty() ? g : getEffectiveZaiApiKey();
    }

    /**
     * True when AI page analysis is reachable: a user-provided direct API key OR the
     * server-side Smart AI Router (keyless mode — the router holds all provider keys).
     */
    public static boolean hasAiAccess() {
        try {
            if (!getEffectiveApiKey().isEmpty()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return !getEffectiveCloudflareRouterUrl().isEmpty();
    }

    // ==================== SLIDING-WINDOW QUOTA & COOLDOWN ROUTER ====================

    static final class SlotQuotaState {
        long minuteEpoch;
        int reqsInMinute;
        int tokensInMinute;
        volatile long cooldownUntilMs;

        synchronized void prepareMinute(long nowMs) {
            long min = nowMs / 60_000L;
            if (minuteEpoch != min) {
                minuteEpoch = min;
                reqsInMinute = 0;
                tokensInMinute = 0;
            }
        }

        synchronized void recordDispatch(long nowMs, int estimatedTokens) {
            prepareMinute(nowMs);
            reqsInMinute++;
            tokensInMinute += Math.max(80, estimatedTokens);
        }

        synchronized void rollbackDispatch(int estimatedTokens) {
            reqsInMinute = Math.max(0, reqsInMinute - 1);
            tokensInMinute = Math.max(0, tokensInMinute - Math.max(80, estimatedTokens));
        }

        synchronized int currentTokens(long nowMs) {
            prepareMinute(nowMs);
            return tokensInMinute;
        }

        synchronized int currentReqs(long nowMs) {
            prepareMinute(nowMs);
            return reqsInMinute;
        }
    }

    static final class UpstreamCandidate {
        final String slotId;
        final String provider; // "cloudflare", "gemma", "zai"
        final String modelId;
        final String apiKey;
        final String streamUrl;
        final String syncUrl;
        final double score;
        final SlotQuotaState quota;

        UpstreamCandidate(
                String slotId,
                String provider,
                String modelId,
                String apiKey,
                String streamUrl,
                String syncUrl,
                double score,
                SlotQuotaState quota) {
            this.slotId = slotId;
            this.provider = provider;
            this.modelId = modelId;
            this.apiKey = apiKey;
            this.streamUrl = streamUrl;
            this.syncUrl = syncUrl;
            this.score = score;
            this.quota = quota;
        }
    }

    private static final ConcurrentHashMap<String, SlotQuotaState> SLOT_STATES =
            new ConcurrentHashMap<String, SlotQuotaState>();
    private static final AtomicInteger ROUTER_RR_CURSOR = new AtomicInteger(0);

    public static void resetQuotaRouterState() {
        SLOT_STATES.clear();
    }

    private static SlotQuotaState getOrCreateSlot(String slotId) {
        SlotQuotaState st = SLOT_STATES.get(slotId);
        if (st == null) {
            SlotQuotaState created = new SlotQuotaState();
            SlotQuotaState existing = SLOT_STATES.putIfAbsent(slotId, created);
            st = existing != null ? existing : created;
        }
        return st;
    }

    static void markSlotRateLimited(UpstreamCandidate cand, int statusCode, String retryAfterHeader) {
        if (cand == null || cand.quota == null) {
            return;
        }
        long cdMs = DEFAULT_429_COOLDOWN_MS;
        if (retryAfterHeader != null && !retryAfterHeader.trim().isEmpty()) {
            try {
                long sec = Long.parseLong(retryAfterHeader.trim());
                if (sec > 0L) {
                    cdMs = Math.min(180_000L, sec * 1000L);
                }
            } catch (NumberFormatException ignored) {
            }
        } else if (statusCode >= 500) {
            cdMs = 15_000L;
        } else if (statusCode == 401 || statusCode == 403) {
            cdMs = 300_000L;
        }
        if (testRetryDelayOverrideMs >= 0L) {
            cdMs = Math.max(50L, testRetryDelayOverrideMs * 20L);
        }
        cand.quota.cooldownUntilMs = System.currentTimeMillis() + cdMs;
    }

    /**
     * Returns true ONLY when an HTTP status / error body indicates crossing rate limits,
     * token/request/daily quotas, or a revoked/invalid API key that requires failing over
     * to the next fallback model/key. Transient server/network errors (500, 502, 503, 504,
     * 408, network timeouts, empty streams) return false so the caller retries the SAME
     * priority model infinitely without prematurely switching models.
     */
    public static boolean isRateLimitOrQuotaError(int statusCode, String errorBody) {
        if (statusCode == 429 || statusCode == 401 || statusCode == 403) {
            return true;
        }
        if (errorBody == null || errorBody.isEmpty()) {
            return false;
        }
        String low = errorBody.toLowerCase(Locale.US);
        if (low.contains("\"ratelimited\":false") || low.contains("\"ratelimited\": false")) {
            return false;
        }
        return low.contains("resource_exhausted")
                || low.contains("rate_limit")
                || low.contains("ratelimit")
                || low.contains("rate limit")
                || low.contains("too many requests")
                || low.contains("quota")
                || low.contains("insufficient_quota")
                || low.contains("\"1302\"")
                || low.contains(":1302")
                || low.contains("\"1303\"")
                || low.contains(":1303")
                || low.contains("\"1305\"")
                || low.contains(":1305")
                || low.contains("\"1113\"")
                || low.contains(":1113")
                || low.contains("all upstream");
    }

    /**
     * Builds the ordered execution plan for any AI turn (Page Narration or Live Talk):
     *  - In AUTO mode (default):
     *      1. Cloudflare Worker Router (`/v1/route`) if configured & healthy
     *      2. All healthy `(Google Key #k, gemma-4-26b-a4b-it)` and `(Google Key #k, gemma-4-31b-it)`
     *         slots within the 15,000 TPM / 30 RPM window (doubling per-account capacity!)
     *      3. Remaining non-429 Gemma 26B / 31B slots
     *      4. Z.ai `glm-4.6v-flash` fallback keys
     */
    static List<UpstreamCandidate> buildRoutePlan(String explicitKeyHint, int estimatedInputTokens) {
        return buildRoutePlan(explicitKeyHint, estimatedInputTokens, false);
    }

    static List<UpstreamCandidate> buildRoutePlan(
            String explicitKeyHint,
            int estimatedInputTokens,
            boolean preferGlmFirst) {
        syncRemoteAiPoolAsync();
        final long now = System.currentTimeMillis();
        final String mode = getActiveProvider();
        final List<UpstreamCandidate> plan = new ArrayList<UpstreamCandidate>();

        if (PROVIDER_ZAI.equals(mode)) {
            List<String> zKeys = getAllUsableZaiApiKeys(explicitKeyHint);
            int rr = Math.abs(ROUTER_RR_CURSOR.getAndIncrement());
            for (int i = 0; i < zKeys.size(); i++) {
                String k = zKeys.get((i + rr) % zKeys.size());
                String sid = "zai:" + Integer.toHexString(k.hashCode()) + ":" + ZAI_MODEL_ID;
                plan.add(new UpstreamCandidate(
                        sid, PROVIDER_ZAI, ZAI_MODEL_ID, k, ZAI_ENDPOINT, ZAI_ENDPOINT, i, getOrCreateSlot(sid)));
            }
            return plan;
        }

        if (PROVIDER_AUTO.equals(mode)) {
            String cfUrl = getEffectiveCloudflareRouterUrl();
            if (!cfUrl.isEmpty()) {
                String sid = "cf:" + cfUrl;
                SlotQuotaState cfSlot = getOrCreateSlot(sid);
                if (cfSlot.cooldownUntilMs <= now) {
                    String routeEndpoint = cfUrl + "/v1/route";
                    plan.add(new UpstreamCandidate(
                            sid, PROVIDER_CF, "cf-router", "", routeEndpoint, routeEndpoint, -10.0, cfSlot));
                }
            }
        }

        // Gemma 4 26B + Gemma 4 31B across all Google AI Studio keys (each model has its own 15K TPM bucket!)
        List<String> gKeys = getAllUsableGemmaApiKeys(explicitKeyHint);
        List<UpstreamCandidate> healthyGemma = new ArrayList<UpstreamCandidate>();
        List<UpstreamCandidate> busyGemma = new ArrayList<UpstreamCandidate>();
        List<UpstreamCandidate> cooledGemma = new ArrayList<UpstreamCandidate>();

        int rr = Math.abs(ROUTER_RR_CURSOR.getAndIncrement());
        String[] gemmaModels = new String[]{GEMMA_26B_MODEL_ID, GEMMA_31B_MODEL_ID};
        for (int i = 0; i < gKeys.size(); i++) {
            String k = gKeys.get((i + rr) % gKeys.size());
            String kTag = Integer.toHexString(k.hashCode());
            for (int mIdx = 0; mIdx < gemmaModels.length; mIdx++) {
                String m = gemmaModels[mIdx];
                String sid = "gemma:" + kTag + ":" + m;
                SlotQuotaState st = getOrCreateSlot(sid);
                int curTok = st.currentTokens(now);
                int curReq = st.currentReqs(now);
                double tpmRatio = (double) curTok / (double) GEMMA_TPM_SOFT_LIMIT;
                double modelBias = 0.0;
                String strat = remoteRoutingStrategy;
                if ("31b_then_26b".equals(strat)) {
                    modelBias = (mIdx == 0 ? 0.35 : 0.0);
                } else if ("balanced".equals(strat)) {
                    modelBias = (mIdx == 1 ? 0.02 : 0.0);
                } else {
                    modelBias = (mIdx == 1 ? 0.35 : 0.0);
                }
                double score = tpmRatio + modelBias + (i * 0.001);
                String streamUrl = GEMMA_BASE_MODELS_URL + m + ":streamGenerateContent?alt=sse";
                String syncUrl = GEMMA_BASE_MODELS_URL + m + ":generateContent";
                UpstreamCandidate cand = new UpstreamCandidate(sid, PROVIDER_GEMMA, m, k, streamUrl, syncUrl, score, st);

                if (st.cooldownUntilMs > now) {
                    cooledGemma.add(cand);
                } else if (curReq < GEMMA_RPM_SOFT_LIMIT && (curTok + estimatedInputTokens) <= GEMMA_TPM_SOFT_LIMIT) {
                    healthyGemma.add(cand);
                } else {
                    busyGemma.add(cand);
                }
            }
        }

        Comparator<UpstreamCandidate> byScore = new Comparator<UpstreamCandidate>() {
            @Override
            public int compare(UpstreamCandidate a, UpstreamCandidate b) {
                return Double.compare(a.score, b.score);
            }
        };
        Collections.sort(healthyGemma, byScore);
        Collections.sort(busyGemma, byScore);

        if (PROVIDER_GEMMA.equals(mode)) {
            plan.addAll(healthyGemma);
            plan.addAll(busyGemma);
            if (plan.isEmpty()) {
                plan.addAll(cooledGemma);
            }
            return plan;
        }

        List<String> zKeys = getAllUsableZaiApiKeys(explicitKeyHint);
        List<UpstreamCandidate> healthyZai = new ArrayList<UpstreamCandidate>();
        List<UpstreamCandidate> cooledZai = new ArrayList<UpstreamCandidate>();
        for (int j = 0; j < zKeys.size(); j++) {
            String k = zKeys.get((j + rr) % zKeys.size());
            String sid = "zai:" + Integer.toHexString(k.hashCode()) + ":" + ZAI_MODEL_ID;
            SlotQuotaState st = getOrCreateSlot(sid);
            UpstreamCandidate cand = new UpstreamCandidate(
                    sid, PROVIDER_ZAI, ZAI_MODEL_ID, k, ZAI_ENDPOINT, ZAI_ENDPOINT, 10.0 + j, st);
            if (st.cooldownUntilMs <= now) {
                healthyZai.add(cand);
            } else {
                cooledZai.add(cand);
            }
        }

        if (preferGlmFirst) {
            // MP3 Audiobook Export priority: Z.ai GLM-4.6V-Flash FIRST -> Google Gemma 4 (26B -> 31B) FALLBACK!
            plan.addAll(healthyZai);
            plan.addAll(healthyGemma);
            plan.addAll(busyGemma);
            plan.addAll(cooledZai);
            plan.addAll(cooledGemma);
            return plan;
        }

        // Interactive Reading priority: Google Gemma 4 (26B -> 31B) FIRST -> Z.ai GLM-4.6V-Flash FALLBACK!
        plan.addAll(healthyGemma);
        plan.addAll(busyGemma);
        plan.addAll(healthyZai);
        if (plan.isEmpty() || (healthyGemma.isEmpty() && busyGemma.isEmpty() && healthyZai.isEmpty())) {
            plan.addAll(cooledGemma);
            plan.addAll(cooledZai);
        }
        return plan;
    }

    static int estimatePageTokens(byte[] pageJpegBytes, String rawText, String customPrompt) {
        int textChars = (rawText == null ? 0 : rawText.length())
                + (customPrompt == null ? 0 : customPrompt.length());
        int textTokens = (int) Math.ceil(textChars / 3.4);
        // Full 0880170-era narrative prompt + roles (~10,000 chars of instructions+schema):
        // quality over prompt compression.
        int promptTokens = (customPrompt != null && !customPrompt.trim().isEmpty()) ? 3250 : 3150;
        int imgTokens = (pageJpegBytes != null && pageJpegBytes.length > 0) ? 258 : 0;
        return promptTokens + textTokens + imgTokens;
    }

    // ==================== FAIR PRIORITY SINGLE-FLIGHT GATE ====================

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
                    return Math.min(8_000L, sec * 1000L);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        if (attempt <= 1) return 800L;
        if (attempt == 2) return 1_500L;
        if (attempt == 3) return 2_400L;
        long jitter = (System.nanoTime() & 0xFFL) * 2L;
        return 3_200L + jitter;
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

    public static void prewarmConnectionAsync() {
        long now = System.currentTimeMillis();
        long prev = LAST_HTTP_PREWARM_MS.get();
        if (now - prev < 25_000L || !LAST_HTTP_PREWARM_MS.compareAndSet(prev, now)) {
            return;
        }
        if (testTransportOverride != null) {
            return;
        }
        syncRemoteAiPoolAsync();
        final String cfUrl = getEffectiveCloudflareRouterUrl();
        final boolean zaiOnly = isZaiProviderActive();
        final String key = zaiOnly ? getEffectiveZaiApiKey() : getEffectiveGemmaApiKey();
        if (cfUrl.isEmpty() && key.isEmpty()) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                Request req;
                if (!cfUrl.isEmpty()) {
                    req = new Request.Builder().url(cfUrl + "/health").get().build();
                } else if (!zaiOnly) {
                    Request.Builder prewarmB = new Request.Builder()
                            .url(GEMMA_PREWARM_URL)
                            .get();
                    if (googleKeyUsesBearerAuth(key)) {
                        prewarmB.header("Authorization", "Bearer " + key);
                    } else {
                        prewarmB.header("x-goog-api-key", key);
                    }
                    req = prewarmB.build();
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
        /** Pre-expansion source text (before {@link #expandResidualMathAndUnitsForTts}): lets the
         *  word aligner classify which spoken tokens were INJECTED by symbol/unit expansion and
         *  must never match printed words (2026-12-19 highlight-drift fix). Falls back to
         *  {@link #text} when unknown. */
        public final String sourceText;
        public final RectF box;
        public final String bgMusic;
        public final float bgVolume;
        /** Per-speaker dynamic voice override (Edge neural voice id); empty = page default voice. */
        public final String voice;
        /** Per-speaker timbre override; {@link VoiceFilterEngine.Params#NEUTRAL} = page default filter. */
        public final VoiceFilterEngine.Params voiceFilter;
        /** AI highlight plan: 2-4 SHORT phrases copied verbatim from the printed page (the
         *  segment's first and last words as printed). The word aligner uses them as authoritative
         *  anchors for this segment's page word range (2026-12-19 AI-controlled highlight plan). */
        public final String[] hlAnchors;
        /** Translation word map: [printed phrase, spoken phrase] pairs tying the translated
         *  narration back to the printed page words so the live highlight survives the language
         *  gap (translation on request). Empty outside translation mode. */
        public final String[][] hlMap;

        public Segment(boolean isVisual, String text, RectF box) {
            this(isVisual, text, box, "", -1f, "", null);
        }

        public Segment(boolean isVisual, String text, RectF box, String bgMusic, float bgVolume) {
            this(isVisual, text, box, bgMusic, bgVolume, "", null);
        }

        public Segment(boolean isVisual, String text, RectF box, String bgMusic, float bgVolume,
                       String voice, VoiceFilterEngine.Params voiceFilter) {
            this(isVisual, text, text, box, bgMusic, bgVolume, voice, voiceFilter);
        }

        public Segment(boolean isVisual, String text, String sourceText, RectF box, String bgMusic,
                       float bgVolume, String voice, VoiceFilterEngine.Params voiceFilter) {
            this(isVisual, text, sourceText, box, bgMusic, bgVolume, voice, voiceFilter, null);
        }

        public Segment(boolean isVisual, String text, String sourceText, RectF box, String bgMusic,
                       float bgVolume, String voice, VoiceFilterEngine.Params voiceFilter,
                       String[] hlAnchors) {
            this(isVisual, text, sourceText, box, bgMusic, bgVolume, voice, voiceFilter, hlAnchors, null);
        }

        public Segment(boolean isVisual, String text, String sourceText, RectF box, String bgMusic,
                       float bgVolume, String voice, VoiceFilterEngine.Params voiceFilter,
                       String[] hlAnchors, String[][] hlMap) {
            this.isVisual = isVisual;
            this.text = text;
            this.sourceText = sourceText == null ? text : sourceText;
            this.box = box;
            this.bgMusic = NarratorMusicCatalog.normalizeTrackId(bgMusic);
            this.bgVolume = bgVolume < 0f ? -1f : NarratorMusicCatalog.clampCueVolume(bgVolume, 0.18f);
            this.voice = voice == null ? "" : voice.trim();
            this.voiceFilter = voiceFilter != null ? voiceFilter : VoiceFilterEngine.Params.NEUTRAL;
            this.hlAnchors = hlAnchors != null && hlAnchors.length > 0
                    ? hlAnchors : new String[0];
            this.hlMap = hlMap != null && hlMap.length > 0 ? hlMap : new String[0][0];
        }

        /** Parses the model's `"hl"` highlight-anchor array: up to 4 short verbatim page phrases. */
        static String[] parseHlAnchors(org.json.JSONArray arr) {
            if (arr == null || arr.length() == 0) {
                return new String[0];
            }
            java.util.ArrayList<String> out = new java.util.ArrayList<String>();
            for (int i = 0; i < arr.length() && out.size() < 4; i++) {
                String s = arr.optString(i, "").trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
            return out.toArray(new String[out.size()]);
        }

        /** Parses the model's `"map"` translation word map: [printed, spoken] phrase pairs. */
        static String[][] parsePhraseMap(org.json.JSONArray arr) {
            if (arr == null || arr.length() == 0) {
                return new String[0][0];
            }
            java.util.ArrayList<String[]> out = new java.util.ArrayList<String[]>();
            for (int i = 0; i < arr.length() && out.size() < 24; i++) {
                org.json.JSONArray pair = arr.optJSONArray(i);
                if (pair == null || pair.length() < 2) {
                    continue;
                }
                String printed = pair.optString(0, "").trim();
                String spoken = pair.optString(1, "").trim();
                if (!printed.isEmpty() && !spoken.isEmpty()) {
                    out.add(new String[]{printed, spoken});
                }
            }
            return out.toArray(new String[out.size()][]);
        }

        /** True when this segment carries its own speaker voice (dynamic multi-voice cast). */
        public boolean hasSpeakerVoice() {
            return voice != null && !voice.isEmpty();
        }

        /** True when this segment carries its own speaker timbre (dynamic multi-voice cast). */
        public boolean hasSpeakerVoiceFilter() {
            return voiceFilter != null && !voiceFilter.isNeutral();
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
        resetQuotaRouterState();
    }

    public static boolean isPageCachedOnDisk(
            final String bookPath,
            final int pageNumber,
            final String rawText,
            final String customPrompt) {
        String effectivePrompt = GemmaVoicePersona.resolveEffectivePromptForCache(customPrompt);
        String diskKey = TtsPageDiskCache.buildGemmaKey(bookPath, pageNumber, rawText, effectivePrompt);
        if (memCache.containsKey(diskKey)) {
            return true;
        }
        return TtsPageDiskCache.hasGemmaPage(diskKey, effectivePrompt);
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

    // ==================== GLM POINTER, COORDINATE & VERBATIM ALIGNMENT GUARDRAILS ====================

    /**
     * Resolves a segment's page bounding box, fixing GLM's native `[xmin, ymin, xmax, ymax]` vs
     * Google's `[ymin, xmin, ymax, xmax]` coordinate swap and snapping to real MuPDF `[P1]`/`[FIG1]`
     * anchor boxes whenever available!
     */
    static RectF resolveSegmentBox(
            JSONObject segObj,
            boolean isVisual,
            boolean visionUsed,
            Map<String, RectF> anchorMap,
            List<AnchorBlock> anchorBlocks,
            boolean isGlmModel) {
        String id = segObj.optString("id", "").trim();
        if (id.isEmpty()) {
            id = segObj.optString("anchor", "").trim();
        }
        RectF anchorRect = null;
        if (!id.isEmpty() && anchorMap != null && !anchorMap.isEmpty()) {
            String normId = normalizeAnchorId(id);
            anchorRect = anchorMap.get(normId);
        }

        JSONArray rawBoxArr = segObj.optJSONArray("box");
        RectF yxyxBox = parseBoxYXYX(rawBoxArr);

        // 1. For text paragraphs (or when no vision screenshot was sent), real MuPDF anchor boxes
        //    are 100% pixel-accurate!
        if (anchorRect != null && (!isVisual || !visionUsed || yxyxBox == null)) {
            return anchorRect;
        }

        // 2. If GLM emitted a visual segment tied to an exact MuPDF [FIGk] anchor, prefer the real
        //    MuPDF figure detector box unless GLM's box accurately refines a sub-region inside it:
        if (isVisual && isGlmModel && anchorRect != null) {
            RectF xyxyBox = parseBoxXYXY(rawBoxArr);
            if (yxyxBox != null && computeRectIoU(yxyxBox, anchorRect) >= 0.35f) {
                return yxyxBox;
            }
            if (xyxyBox != null && computeRectIoU(xyxyBox, anchorRect) >= 0.35f) {
                return xyxyBox;
            }
            return anchorRect;
        }

        // 3. When GLM outputs a raw visual `box` without an anchor ID, detect if GLM used its native
        //    Zhipu `[xmin, ymin, xmax, ymax]` order instead of `[ymin, xmin, ymax, xmax]` by checking
        //    IoU against all detected `[FIGk]` regions on the page!
        if (isVisual && isGlmModel && rawBoxArr != null) {
            RectF xyxyBox = parseBoxXYXY(rawBoxArr);
            if (anchorBlocks != null && !anchorBlocks.isEmpty()) {
                float bestYxyxIou = 0f;
                float bestXyxyIou = 0f;
                RectF bestFigRect = null;
                for (AnchorBlock b : anchorBlocks) {
                    if (b == null || !b.isVisual || b.box == null) continue;
                    if (bestFigRect == null) bestFigRect = b.box;
                    if (yxyxBox != null) {
                        bestYxyxIou = Math.max(bestYxyxIou, computeRectIoU(yxyxBox, b.box));
                    }
                    if (xyxyBox != null) {
                        float iou = computeRectIoU(xyxyBox, b.box);
                        if (iou > bestXyxyIou) {
                            bestXyxyIou = iou;
                            bestFigRect = b.box;
                        }
                    }
                }
                if (bestXyxyIou > bestYxyxIou + 0.12f && xyxyBox != null) {
                    return xyxyBox;
                }
                if (bestYxyxIou < 0.10f && bestXyxyIou < 0.10f && bestFigRect != null) {
                    return bestFigRect;
                }
            }
        }

        if (yxyxBox != null) {
            return yxyxBox;
        }
        return anchorRect;
    }

    static RectF resolveSegmentBox(
            JSONObject segObj,
            boolean isVisual,
            boolean visionUsed,
            Map<String, RectF> anchorMap) {
        return resolveSegmentBox(segObj, isVisual, visionUsed, anchorMap, null, false);
    }

    private static String normalizeAnchorId(String rawId) {
        if (rawId == null) return "";
        String norm = rawId.trim().toUpperCase(Locale.US);
        if (norm.startsWith("[") && norm.endsWith("]") && norm.length() > 2) {
            norm = norm.substring(1, norm.length() - 1).trim();
        }
        return norm;
    }

    private static float computeRectIoU(RectF a, RectF b) {
        if (a == null || b == null) return 0f;
        float il = Math.max(a.left, b.left);
        float it = Math.max(a.top, b.top);
        float ir = Math.min(a.right, b.right);
        float ib = Math.min(a.bottom, b.bottom);
        if (ir <= il || ib <= it) return 0f;
        float inter = (ir - il) * (ib - it);
        float areaA = Math.max(0f, a.right - a.left) * Math.max(0f, a.bottom - a.top);
        float areaB = Math.max(0f, b.right - b.left) * Math.max(0f, b.bottom - b.top);
        float union = areaA + areaB - inter;
        return union <= 1e-6f ? 0f : (inter / union);
    }

    private static boolean isTranslationRequested(String customPrompt, String rawPageText, String spokenText) {
        if (customPrompt != null && !customPrompt.trim().isEmpty()) {
            String low = customPrompt.toLowerCase(Locale.ROOT);
            if (low.contains("перевод") || low.contains("переведи")
                    || low.contains("читай на ") || low.contains("говори на ")
                    || low.contains("translate") || low.contains("read in ")
                    || low.contains("in english") || low.contains("in russian")
                    || low.contains("на русском") || low.contains("на английском")) {
                return true;
            }
        }
        // Also detect script switch (e.g., Cyrillic output for Latin page text or vice versa)
        if (rawPageText != null && spokenText != null && !rawPageText.isEmpty() && !spokenText.isEmpty()) {
            boolean pageCyr = containsCyrillic(rawPageText);
            boolean spokenCyr = containsCyrillic(spokenText);
            if (pageCyr != spokenCyr) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsCyrillic(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x0400 && c <= 0x04FF) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsDigitsOrFormulaChars(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9')
                    || c == '=' || c == '+' || c == '^' || c == '√'
                    || c == '∑' || c == '∫' || c == '°' || c == '%'
                    || c == '±' || c == '×' || c == '÷') {
                return true;
            }
        }
        return false;
    }

    private static List<String> tokenizeStems(String text) {
        if (text == null || text.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        String lower = text.toLowerCase(Locale.ROOT);
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                cur.append(c);
            } else {
                if (cur.length() >= 3) {
                    String w = cur.toString();
                    out.add(w.length() >= 6 ? w.substring(0, w.length() - 2) : w);
                }
                cur.setLength(0);
            }
        }
        if (cur.length() >= 3) {
            String w = cur.toString();
            out.add(w.length() >= 6 ? w.substring(0, w.length() - 2) : w);
        }
        return out;
    }

    private static float computeStemOverlapRatio(List<String> queryStems, Set<String> refSet) {
        if (queryStems.isEmpty() || refSet.isEmpty()) return 0f;
        int hits = 0;
        for (String st : queryStems) {
            if (refSet.contains(st)) {
                hits++;
            }
        }
        return (float) hits / (float) queryStems.size();
    }

    /**
     * Real-time GLM segment repairer that fixes all 3 GLM weaknesses on the fly:
     * 1. Un-merges paragraphs when GLM concatenates `[P1] + [P2]` into a single segment.
     * 2. Separates non-verbatim GLM commentary sentences accidentally placed inside `kind: "text"`
     *    into `kind: "visual"` so word-by-word highlighting never loses alignment.
     * 3. On plain literary paragraphs `[Pk]` without digits/formulas (when not translating), locks
     *    `kind: "text"` to exact cleaned printed words + exact `[Pk]` MuPDF bounding box!
     */
    static List<Segment> repairGlmSegmentIfNeeded(
            JSONObject rawSegObj,
            Segment initialSeg,
            List<AnchorBlock> anchorBlocks,
            String customPrompt,
            String rawPageText,
            Set<String> lockedPlainAnchorIds) {
        List<Segment> single = Collections.singletonList(initialSeg);
        if (initialSeg == null || initialSeg.isVisual || anchorBlocks == null || anchorBlocks.isEmpty()) {
            return single;
        }
        if (isTranslationRequested(customPrompt, rawPageText, initialSeg.text)) {
            return single;
        }

        List<AnchorBlock> textAnchors = new ArrayList<AnchorBlock>();
        List<Set<String>> anchorStemSets = new ArrayList<Set<String>>();
        Set<String> allPageStems = new HashSet<String>();
        for (AnchorBlock b : anchorBlocks) {
            if (b != null && !b.isVisual && !b.text.isEmpty()) {
                textAnchors.add(b);
                Set<String> set = new HashSet<String>(tokenizeStems(b.text));
                anchorStemSets.add(set);
                allPageStems.addAll(set);
            }
        }
        if (textAnchors.isEmpty() || allPageStems.isEmpty()) {
            return single;
        }

        // Split spoken text into sentences so we can detect merged [P1]+[P2] or injected commentary
        List<String> sentences = splitIntoSentencesPreservingPunct(initialSeg.text);
        if (sentences.isEmpty()) {
            return single;
        }

        String explicitId = normalizeAnchorId(rawSegObj.optString("id", rawSegObj.optString("anchor", "")));
        List<Segment> repaired = new ArrayList<Segment>();

        int currentAnchorIdx = -2; // -2 = none, -1 = commentary/visual, >=0 = index in textAnchors
        StringBuilder groupBuf = new StringBuilder();

        for (int sIdx = 0; sIdx < sentences.size(); sIdx++) {
            String sent = sentences.get(sIdx).trim();
            if (sent.isEmpty()) continue;

            List<String> sentStems = tokenizeStems(sent);
            int matchedIdx = -1;
            float bestOverlap = 0f;
            for (int a = 0; a < textAnchors.size(); a++) {
                float ov = computeStemOverlapRatio(sentStems, anchorStemSets.get(a));
                if (ov > bestOverlap) {
                    bestOverlap = ov;
                    matchedIdx = a;
                }
            }

            int targetBucket;
            if (!sentStems.isEmpty() && sentStems.size() >= 4 && bestOverlap < 0.22f
                    && !containsDigitsOrFormulaChars(sent)) {
                // Sentence has almost zero lexical overlap with any paragraph on the page -> GLM's own commentary!
                targetBucket = -1;
            } else if (bestOverlap >= 0.34f && matchedIdx >= 0) {
                targetBucket = matchedIdx;
            } else if (!explicitId.isEmpty()) {
                int byId = findTextAnchorIndexById(textAnchors, explicitId);
                targetBucket = byId >= 0 ? byId : (currentAnchorIdx >= 0 ? currentAnchorIdx : 0);
            } else {
                targetBucket = currentAnchorIdx >= 0 ? currentAnchorIdx : Math.max(0, matchedIdx);
            }

            if (currentAnchorIdx == -2) {
                currentAnchorIdx = targetBucket;
                groupBuf.append(sent);
            } else if (currentAnchorIdx == targetBucket) {
                groupBuf.append(' ').append(sent);
            } else {
                flushRepairedGroup(repaired, currentAnchorIdx, groupBuf.toString(),
                        textAnchors, initialSeg, lockedPlainAnchorIds);
                groupBuf.setLength(0);
                currentAnchorIdx = targetBucket;
                groupBuf.append(sent);
            }
        }

        if (groupBuf.length() > 0) {
            flushRepairedGroup(repaired, currentAnchorIdx, groupBuf.toString(),
                    textAnchors, initialSeg, lockedPlainAnchorIds);
        }

        return repaired.isEmpty() ? single : repaired;
    }

    private static void flushRepairedGroup(
            List<Segment> out,
            int anchorIdx,
            String groupText,
            List<AnchorBlock> textAnchors,
            Segment templateSeg,
            Set<String> lockedPlainAnchorIds) {
        String trimmed = groupText.trim();
        if (trimmed.isEmpty()) return;
        String music = out.isEmpty() ? templateSeg.bgMusic : "";
        float vol = out.isEmpty() ? templateSeg.bgVolume : -1f;

        if (anchorIdx == -1) {
            out.add(new Segment(true, trimmed, templateSeg.box, music, vol,
                    templateSeg.voice, templateSeg.voiceFilter));
            return;
        }
        AnchorBlock anchor = textAnchors.get(anchorIdx);
        RectF exactBox = anchor.box != null ? anchor.box : templateSeg.box;
        String finalSpokenText = trimmed;

        // If this anchor paragraph has NO digits or formula symbols, lock to exact cleaned printed words
        // when GLM paraphrased prose words (while avoiding duplicating the full paragraph if split across 2 groups)!
        if (!containsDigitsOrFormulaChars(anchor.text)) {
            List<String> anchorStems = tokenizeStems(anchor.text);
            Set<String> groupStemSet = new HashSet<String>(tokenizeStems(trimmed));
            float coverage = computeStemOverlapRatio(anchorStems, groupStemSet);
            String lockKey = anchor.id.toUpperCase(Locale.US);
            if (coverage >= 0.55f && (lockedPlainAnchorIds == null || lockedPlainAnchorIds.add(lockKey))) {
                String exactCleaned = TtsTextCleaner.clean(anchor.text).trim();
                if (!exactCleaned.isEmpty()) {
                    finalSpokenText = exactCleaned;
                }
            }
        }
        out.add(new Segment(false, finalSpokenText, exactBox, music, vol,
                templateSeg.voice, templateSeg.voiceFilter));
    }

    static boolean hasFormulaOrDecimalUnitSignals(String text) {
        if (text == null || text.isEmpty()) return false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '=' || c == '^' || c == '²' || c == '³' || c == '√' || c == '∑' || c == '∫' || c == '≈' || c == '±') {
                return true;
            }
            if (c == '.' && i > 0 && i + 1 < text.length()
                    && Character.isDigit(text.charAt(i - 1))
                    && text.charAt(i + 1) == '0'
                    && (i + 2 >= text.length() || !Character.isDigit(text.charAt(i + 2)))) {
                return true;
            }
        }
        return false;
    }

    static String expandResidualMathAndUnitsForTts(String text, String langCode) {
        if (text == null || text.isEmpty()) return "";
        String out = text;
        boolean ru = (langCode != null && langCode.toLowerCase(Locale.US).startsWith("ru")) || containsCyrillic(out);

        // Strip trailing .0 on exact integer measurements (5.0 -> 5, never "пять точка ноль" / "five point zero")
        out = out.replaceAll("(\\d+)\\.0(?!\\d)", "$1");

        // Math SYMBOLS that survive into the spoken text (formula-heavy PDFs): expand to
        // words so Edge TTS never skips or garbles them (2026-12-01 user report: half the
        // symbols of a LaTeX math study guide were misread/skipped).
        out = out.replace("≠", ru ? " не равно " : " not equal to ");
        out = out.replace("≤", ru ? " меньше или равно " : " less than or equal to ");
        out = out.replace("≥", ru ? " больше или равно " : " greater than or equal to ");
        out = out.replace("≮", ru ? " не меньше " : " not less than ");
        out = out.replace("≯", ru ? " не больше " : " not greater than ");
        out = out.replace("≈", ru ? " приблизительно равно " : " approximately equal to ");
        out = out.replace("±", ru ? " плюс-минус " : " plus or minus ");
        out = out.replace("→", ru ? " стремится к " : " approaches ");
        out = out.replace("∈", ru ? " принадлежит " : " belongs to ");
        out = out.replace("∉", ru ? " не принадлежит " : " does not belong to ");
        out = out.replace("×", ru ? " умножить на " : " times ");
        out = out.replace("·", ru ? " умножить на " : " times ");
        out = out.replace("÷", ru ? " делить на " : " divided by ");
        out = out.replace("∞", ru ? " бесконечность " : " infinity ");
        out = out.replace("√", ru ? " корень " : " square root ");
        out = out.replace("∑", ru ? " сумма " : " sum ");
        out = out.replace("∫", ru ? " интеграл " : " integral ");
        out = out.replace("∂", ru ? " частная производная " : " partial derivative ");
        if (ru) {
            out = out.replace("α", " альфа ").replace("β", " бета ").replace("γ", " гамма ")
                    .replace("δ", " дельта ").replace("ε", " эпсилон ").replace("ζ", " дзета ")
                    .replace("η", " эта ").replace("θ", " тета ").replace("ι", " йота ")
                    .replace("κ", " каппа ").replace("λ", " лямбда ").replace("μ", " мю ")
                    .replace("ν", " ню ").replace("ξ", " кси ").replace("ρ", " ро ")
                    .replace("σ", " сигма ").replace("τ", " тау ").replace("υ", " ипсилон ")
                    .replace("φ", " фи ").replace("χ", " хи ").replace("ψ", " пси ")
                    .replace("ω", " омега ").replace("π", " пи ")
                    .replace("Γ", " гамма ").replace("Δ", " дельта ").replace("Θ", " тета ")
                    .replace("Λ", " лямбда ").replace("Ξ", " кси ").replace("Π", " пи ")
                    .replace("Σ", " сигма ").replace("Φ", " фи ").replace("Ψ", " пси ")
                    .replace("Ω", " омега ");
        } else {
            out = out.replace("α", " alpha ").replace("β", " beta ").replace("γ", " gamma ")
                    .replace("δ", " delta ").replace("ε", " epsilon ").replace("θ", " theta ")
                    .replace("λ", " lambda ").replace("μ", " mu ").replace("π", " pi ")
                    .replace("σ", " sigma ").replace("φ", " phi ").replace("ω", " omega ")
                    .replace("Δ", " delta ").replace("Σ", " sigma ").replace("Ω", " omega ");
        }
        if (ru) {
            out = out.replaceAll("(?i)\\bE\\s*=\\s*m\\s*c\\s*(?:\\^\\s*2|²)(?![а-яёА-ЯЁa-zA-Z0-9])", "е равно эм це в квадрате");
            out = out.replaceAll("\\^\\s*2(?![0-9])", " в квадрате");
            out = out.replaceAll("²", " в квадрате");
            out = out.replaceAll("\\^\\s*3(?![0-9])", " в кубе");
            out = out.replaceAll("³", " в кубе");
            out = out.replaceAll("\\^\\s*(\\d+)", " в степени $1");
            out = out.replaceAll("(?<=\\S)\\s*=\\s*(?=\\S)", " равно ");
            out = out.replaceAll("(?<!\\d)(1)\\s+м(?![а-яёА-ЯЁa-zA-Z])", "$1 метр");
            out = out.replaceAll("(?<!\\d)([234])\\s+м(?![а-яёА-ЯЁa-zA-Z])", "$1 метра");
            out = out.replaceAll("(\\d+)\\s+м(?![а-яёА-ЯЁa-zA-Z])", "$1 метров");
        } else {
            out = out.replaceAll("(?i)\\bE\\s*=\\s*m\\s*c\\s*(?:\\^\\s*2|²)\\b", "E equals m c squared");
            out = out.replaceAll("\\^\\s*2(?![0-9])", " squared");
            out = out.replaceAll("²", " squared");
            out = out.replaceAll("\\^\\s*3(?![0-9])", " cubed");
            out = out.replaceAll("³", " cubed");
            out = out.replaceAll("\\^\\s*(\\d+)", " to the power of $1");
            out = out.replaceAll("(?<=\\S)\\s*=\\s*(?=\\S)", " equals ");
        }
        return out.replaceAll(" {2,}", " ").trim();
    }

    private static int findTextAnchorIndexById(List<AnchorBlock> textAnchors, String normId) {
        for (int i = 0; i < textAnchors.size(); i++) {
            if (normId.equalsIgnoreCase(textAnchors.get(i).id)) {
                return i;
            }
        }
        return -1;
    }

    private static List<String> splitIntoSentencesPreservingPunct(String text) {
        List<String> res = new ArrayList<String>();
        if (text == null || text.isEmpty()) return res;
        int start = 0;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c == '.' || c == '!' || c == '?' || c == '…') {
                if (i + 1 < len && Character.isDigit(text.charAt(i + 1))) {
                    continue; // decimal like 5.0
                }
                int end = i + 1;
                while (end < len && (text.charAt(end) == '"' || text.charAt(end) == '»' || text.charAt(end) == ')')) {
                    end++;
                }
                if (end >= len || Character.isWhitespace(text.charAt(end))) {
                    String chunk = text.substring(start, end).trim();
                    if (!chunk.isEmpty()) {
                        res.add(chunk);
                    }
                    start = end;
                    i = end - 1;
                }
            }
        }
        if (start < len) {
            String tail = text.substring(start).trim();
            if (!tail.isEmpty()) {
                res.add(tail);
            }
        }
        return res;
    }

    // ==================== INCREMENTAL SSE JSON STREAM PARSER ====================

    static final class IncrementalPageStreamParser {
        private final String customPrompt;
        private final String rawPageText;
        private DialogueCast dialogueCastCache;
        private final StreamListener listener;
        private final Map<String, RectF> anchorMap;
        private final List<AnchorBlock> anchorBlocks;
        private final boolean visionUsed;
        private volatile boolean glmModelActive;
        private final Set<String> lockedPlainAnchorIds = new HashSet<String>();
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
            this(customPrompt, "", listener, Collections.<String, RectF>emptyMap(), null, true, false);
        }

        IncrementalPageStreamParser(
                String customPrompt,
                StreamListener listener,
                Map<String, RectF> anchorMap,
                boolean visionUsed) {
            this(customPrompt, "", listener, anchorMap, null, visionUsed, false);
        }

        IncrementalPageStreamParser(
                String customPrompt,
                String rawPageText,
                StreamListener listener,
                Map<String, RectF> anchorMap,
                List<AnchorBlock> anchorBlocks,
                boolean visionUsed,
                boolean glmModelActive) {
            this.customPrompt = customPrompt == null ? "" : customPrompt;
            this.rawPageText = rawPageText == null ? "" : rawPageText;
            this.dialogueCastCache = null;
            this.listener = listener;
            this.anchorMap = anchorMap != null ? anchorMap : Collections.<String, RectF>emptyMap();
            this.anchorBlocks = anchorBlocks;
            this.visionUsed = visionUsed;
            this.glmModelActive = glmModelActive;
            if (!this.customPrompt.trim().isEmpty()) {
                this.headerFilter = VoiceFilterEngine.Params.inferFromPrompt(this.customPrompt);
            }
        }

        /** Lazily built per-page deterministic dialogue cast (null when the page is not dialogue). */
        private DialogueCast dialogueCastForPage() {
            if (dialogueCastCache == null) {
                dialogueCastCache = buildDialogueCastFromPageText(rawPageText);
                if (dialogueCastCache == null) {
                    dialogueCastCache = new DialogueCast(new ArrayList<String>()); // non-null sentinel, not a dialogue page
                }
            }
            return dialogueCastCache.isDialoguePage() ? dialogueCastCache : null;
        }

        void setGlmModelActive(boolean active) {
            this.glmModelActive = active;
        }

        void feedSseDataLine(String line) {
            if (line == null) return;
            String trimmed = line.trim();
            if (!trimmed.startsWith("data:")) {
                return;
            }
            String payload = trimmed.substring(5).trim();
            if (payload.isEmpty() || "[DONE]".equals(payload)) {
                return;
            }
            if (payload.contains("\"choices\"")) {
                glmModelActive = true;
            }
            String textDelta = extractTextDeltaFromSsePayload(payload);
            if (!textDelta.isEmpty()) {
                feedJsonTextDelta(textDelta);
            }
        }

        static String extractTextDeltaFromSsePayload(String jsonPayload) {
            try {
                JSONObject root = new JSONObject(jsonPayload);
                // 1. Z.ai / OpenAI Chat Completions SSE format: choices[0].delta.content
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

                // 2. Google v1beta SSE format (Gemma 4 26B / 31B): candidates[0].content.parts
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
            if (rawJsonAccum.length() == 0) {
                int firstBrace = delta.indexOf('{');
                if (firstBrace < 0) {
                    return;
                }
                if (firstBrace > 0) {
                    delta = delta.substring(firstBrace);
                }
            }
            rawJsonAccum.append(delta);

            if (!headerEmitted) {
                int segKeyIdx = findTopLevelKeyIndex(rawJsonAccum, "segments");
                if (segKeyIdx > 0) {
                    int openBracket = findArrayOpenAfterKey(rawJsonAccum, segKeyIdx + "\"segments\"".length());
                    if (openBracket > 0) {
                        parseAndEmitHeaderBeforeSegments(rawJsonAccum.substring(0, segKeyIdx));
                        headerEmitted = true;
                        segmentsArrayBodyStart = openBracket + 1;
                        scanPos = segmentsArrayBodyStart;
                    }
                }
            }

            if (headerEmitted && scanPos >= 0) {
                scanAndEmitCompletedSegments();
            }
        }

        private void parseAndEmitHeaderBeforeSegments(String headerPrefixRaw) {
            try {
                String trimmed = headerPrefixRaw.trim();
                int firstBrace = trimmed.indexOf('{');
                if (firstBrace >= 0) {
                    trimmed = trimmed.substring(firstBrace);
                }
                while (trimmed.endsWith(",")) {
                    trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
                }
                String validHeaderJson = trimmed + "}";
                JSONObject hdr = new JSONObject(validHeaderJson);
                headerLang = hdr.optString("languageCode", "");
                headerVoice = hdr.optString("recommendedVoice", "");
                headerBgMusic = NarratorMusicCatalog.normalizeTrackId(hdr.optString("bgMusic", ""));
                headerBgVolume = NarratorMusicCatalog.clampCueVolume(hdr.optDouble("bgVolume", -1.0), 0.18f);
                VoiceFilterEngine.Params vf = VoiceFilterEngine.Params.fromJson(hdr.optJSONObject("voiceFilter"));
                if (vf != null && (!vf.isNeutral() || customPrompt.trim().isEmpty())) {
                    headerFilter = vf;
                }
            } catch (Throwable ignored) {
            }
            if (listener != null) {
                listener.onHeaderReady(headerLang, headerVoice, headerFilter, headerBgMusic, headerBgVolume);
            }
        }

        private void scanAndEmitCompletedSegments() {
            final int len = rawJsonAccum.length();
            int i = scanPos;
            while (i < len) {
                while (i < len) {
                    char c = rawJsonAccum.charAt(i);
                    if (Character.isWhitespace(c) || c == ',') {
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
                            if (j + 1 >= len) {
                                // Wait for next streamed char to confirm whether this quote closes the JSON string
                                scanPos = objStart;
                                return;
                            }
                            if (isGenuineJsonClosingQuote(rawJsonAccum, j, len)) {
                                inString = false;
                            }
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
                JSONObject s;
                try {
                    s = new JSONObject(segJson);
                } catch (Throwable parseErr) {
                    s = new JSONObject(healMalformedModelJson(segJson));
                }
                String sourceText = s.optString("text", "").trim();
                String text = expandResidualMathAndUnitsForTts(sourceText, headerLang);
                if (text.isEmpty()) {
                    return;
                }
                String kind = s.optString("kind", "text").trim().toLowerCase(Locale.US);
                boolean isVisual = "visual".equals(kind) || "image".equals(kind) || "figure".equals(kind);
                RectF rect = resolveSegmentBox(s, isVisual, visionUsed, anchorMap, anchorBlocks, glmModelActive);
                String segMusic = NarratorMusicCatalog.normalizeTrackId(s.optString("bgMusic", ""));
                double rawSegVol = s.optDouble("bgVolume", -1.0);
                float segVol = rawSegVol < 0.0 ? -1f : NarratorMusicCatalog.clampCueVolume(rawSegVol, headerBgVolume);
                String segVoice = s.optString("voice", "").trim();
                VoiceFilterEngine.Params segVf = VoiceFilterEngine.Params.fromJson(s.optJSONObject("voiceFilter"));
                String[] segHl = Segment.parseHlAnchors(s.optJSONArray("hl"));
                String[][] segMap = Segment.parsePhraseMap(s.optJSONArray("map"));
                if (headerBgMusic.isEmpty() && !segMusic.isEmpty()) {
                    headerBgMusic = segMusic;
                }
                Segment initial = new Segment(isVisual, text, sourceText, rect, segMusic, segVol, segVoice, segVf, segHl, segMap);
                List<Segment> toEmit = glmModelActive
                        ? repairGlmSegmentIfNeeded(s, initial, anchorBlocks, customPrompt, rawPageText, lockedPlainAnchorIds)
                        : Collections.singletonList(initial);
                toEmit = applyDialogueCastIfNeeded(toEmit, dialogueCastForPage());

                for (Segment candidate : toEmit) {
                    if (!emittedRawSegments.isEmpty()) {
                        Segment prev = emittedRawSegments.get(emittedRawSegments.size() - 1);
                        if (prev.isVisual && !candidate.isVisual && isRedundantVisualCaption(prev, candidate)) {
                            continue;
                        }
                    }
                    emittedRawSegments.add(candidate);

                    if (acceptedSegments.isEmpty() && !headerBgMusic.isEmpty() && candidate.bgMusic.isEmpty()) {
                        candidate = new Segment(
                                candidate.isVisual,
                                candidate.text,
                                candidate.sourceText,
                                candidate.box,
                                headerBgMusic,
                                candidate.bgVolume >= 0f ? candidate.bgVolume : headerBgVolume,
                                candidate.voice,
                                candidate.voiceFilter,
                                candidate.hlAnchors,
                                candidate.hlMap);
                    }
                    int idx = acceptedSegments.size();
                    acceptedSegments.add(candidate);
                    if (listener != null) {
                        listener.onSegmentReady(idx, candidate);
                    }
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
                PageResult fallback = parseJsonRootObject(
                        full, customPrompt, rawPageText, anchorMap, anchorBlocks, visionUsed, glmModelActive);
                if (fallback != null && !fallback.segments.isEmpty()) {
                    emitCachedResultToStreamListener(fallback, listener);
                    return fallback;
                }
            }
            return null;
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

    private static final ConcurrentHashMap<String, InFlightCall> inFlightCalls =
            new ConcurrentHashMap<String, InFlightCall>();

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
     * Real-time SSE streaming page preparation routed automatically under the hood:
     *   Cloudflare Worker Router -> Gemma 4 26B + Gemma 4 31B -> GLM-4.6V-Flash fallback,
     * with 15,000 TPM token compression and unlimited retry until a valid answer arrives.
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
        return analyzePageStreamingInternal(
                apiKey, bookPath, pageNumber, pageJpegBytes, rawText, anchorBlocks,
                configuredVoice, customPrompt, previousPageSpokenSummary, listener, cancel, false);
    }

    /**
     * Batch MP3 Audiobook Export entrypoint:
     * Uses local app disk cache first (verifying reader persona prompt hash), and on cache miss
     * prioritizes Z.ai `glm-4.6v-flash` FIRST with automatic fallback to `gemma-4-26b-a4b-it` -> `gemma-4-31b-it`!
     */
    public static PageResult analyzePageStreamingForMp3Export(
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
        return analyzePageStreamingInternal(
                apiKey, bookPath, pageNumber, pageJpegBytes, rawText, anchorBlocks,
                configuredVoice, customPrompt, previousPageSpokenSummary, listener, cancel, true);
    }

    private static PageResult analyzePageStreamingInternal(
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
            final EdgeTtsClient.CancelCheck cancel,
            final boolean preferGlmFirst) throws IOException {

        final String safeText = rawText == null ? "" : rawText.trim();
        final String safePrompt = GemmaVoicePersona.resolveEffectivePromptForCache(customPrompt);
        final boolean hasPageImage = pageJpegBytes != null && pageJpegBytes.length > 0;
        if (!hasPageImage && safeText.isEmpty()) {
            return new PageResult("", "", Collections.<Segment>emptyList());
        }

        final String diskKey = TtsPageDiskCache.buildGemmaKey(
                bookPath, pageNumber, safeText, safePrompt, configuredVoice);
        PageResult cached = memCache.get(diskKey);
        if (cached != null) {
            emitCachedResultToStreamListener(cached, listener);
            return cached;
        }
        PageResult diskCached = TtsPageDiskCache.getGemmaPage(diskKey, safePrompt);
        if (diskCached != null && !diskCached.segments.isEmpty()) {
            memCache.put(diskKey, diskCached);
            emitCachedResultToStreamListener(diskCached, listener);
            return diskCached;
        }

        List<UpstreamCandidate> initialCheck = buildRoutePlan(apiKey, 500, preferGlmFirst);
        if (initialCheck.isEmpty()) {
            throw new AuthException("No AI keys or Cloudflare Router available");
        }

        InFlightCall existing = inFlightCalls.get(diskKey);
        if (existing != null) {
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

        final int priority = preferGlmFirst
                ? PRIORITY_EXPORT
                : ((listener != null) ? PRIORITY_FOREGROUND : PRIORITY_PREFETCH);
        final Map<String, RectF> anchorMap = buildAnchorLookupMap(anchorBlocks);
        final int estTokens = estimatePageTokens(pageJpegBytes, safeText, safePrompt);

        try {
            int wave = 0;
            // Unlimited retry loop until a valid answer arrives (cycling across all available slots per wave!)
            while (true) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new CancelledException();
                }
                if (Thread.currentThread().isInterrupted()) {
                    throw new CancelledException();
                }
                wave++;
                String lastRetryAfter = null;

                List<UpstreamCandidate> candidates = buildRoutePlan(apiKey, estTokens, preferGlmFirst);
                int sameModelRetryAttempt = 0;
                String trackedSid = null;
                long trackedSinceMs = 0L;
                for (int cIdx = 0; cIdx < candidates.size(); cIdx++) {
                    if (cancel != null && cancel.isCancelled()) {
                        throw new CancelledException();
                    }
                    UpstreamCandidate cand = candidates.get(cIdx);
                    if (!cand.slotId.equals(trackedSid)) {
                        trackedSid = cand.slotId;
                        trackedSinceMs = System.currentTimeMillis();
                    }
                    boolean retrySameCandidate = false;
                    final boolean isZai = PROVIDER_ZAI.equals(cand.provider);
                    final boolean isCf = PROVIDER_CF.equals(cand.provider);
                    final String targetUrl = cand.streamUrl;
                    final String authHeaderValue = isCf
                            ? ""
                            : (isZai ? ("Bearer " + cand.apiKey) : cand.apiKey);

                    final String requestJson;
                    if (isCf) {
                        requestJson = buildCloudflarePageRouteJson(
                                diskKey, estTokens, pageJpegBytes, safeText, anchorBlocks,
                                configuredVoice, safePrompt, previousPageSpokenSummary, preferGlmFirst);
                    } else if (isZai) {
                        requestJson = buildZaiRequestJson(
                                ZAI_MODEL_ID, pageJpegBytes, safeText, anchorBlocks,
                                configuredVoice, safePrompt, previousPageSpokenSummary, true);
                    } else {
                        requestJson = buildGemmaRequestJson(
                                pageJpegBytes, safeText, anchorBlocks,
                                configuredVoice, safePrompt, previousPageSpokenSummary);
                    }

                    final AtomicReference<Call> callRef = new AtomicReference<Call>();
                    final AtomicBoolean firstTokenSeen = new AtomicBoolean(false);
                    final AtomicBoolean ttftTimedOut = new AtomicBoolean(false);
                    final IncrementalPageStreamParser streamParser = new IncrementalPageStreamParser(
                            safePrompt, safeText, listener, anchorMap, anchorBlocks, hasPageImage, isZai);

                    acquireZaiSlot(priority, cancel);
                    try {
                        diagLog("tts ai start: provider=" + cand.provider + " model=" + cand.modelId
                                + " page=" + pageNumber + " estTokens=" + estTokens + " wave=" + wave);
                        if (isZai) {
                            diagLog("tts zai start: model=" + cand.modelId + " page=" + pageNumber + " stream=true attempt=" + wave);
                        } else if (!isCf) {
                            diagLog("tts gemma start: model=" + cand.modelId + " page=" + pageNumber + " stream=true attempt=" + wave);
                        }

                        cand.quota.recordDispatch(System.currentTimeMillis(), estTokens);

                        int statusCode;
                        String errorBody = "";
                        String retryAfterHeader = null;
                        String routedModel = cand.modelId;

                        TestHttpTransport mockTransport = testTransportOverride;
                        if (mockTransport != null) {
                            MockHttpResponse mockResp = mockTransport.execute(
                                    targetUrl, authHeaderValue, requestJson, true);
                            statusCode = mockResp.statusCode;
                            retryAfterHeader = mockResp.retryAfterHeader;
                            if (!mockResp.routedModelHeader.isEmpty()) {
                                routedModel = mockResp.routedModelHeader;
                                if (routedModel.contains("glm")) {
                                    streamParser.setGlmModelActive(true);
                                }
                            }
                            if (mockResp.simulateTtftTimeout) {
                                ttftTimedOut.set(true);
                            } else if (statusCode >= 200 && statusCode < 300) {
                                String[] lines = mockResp.bodyOrSseLines.split("\n");
                                for (String line : lines) {
                                    if (cancel != null && cancel.isCancelled()) {
                                        throw new CancelledException();
                                    }
                                    if (line.startsWith("data:") && line.length() > 5) {
                                        firstTokenSeen.set(true);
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
                            if (PROVIDER_GEMMA.equals(cand.provider)) {
                                if (googleKeyUsesBearerAuth(cand.apiKey)) {
                                    rb.header("Authorization", "Bearer " + cand.apiKey);
                                } else {
                                    rb.header("x-goog-api-key", cand.apiKey);
                                }
                            } else if (isZai) {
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

                            final long ttftBudget = ttftBudgetMs();
                            Thread ttftWatch = new Thread(new Runnable() {
                                @Override
                                public void run() {
                                    long deadline = System.currentTimeMillis() + ttftBudget;
                                    while (!callFinished[0]) {
                                        if (firstTokenSeen.get()) {
                                            return;
                                        }
                                        if (System.currentTimeMillis() >= deadline) {
                                            if (!firstTokenSeen.get()) {
                                                ttftTimedOut.set(true);
                                                Call c = callRef.get();
                                                if (c != null) {
                                                    c.cancel();
                                                }
                                            }
                                            return;
                                        }
                                        try {
                                            Thread.sleep(50L);
                                        } catch (InterruptedException ignored) {
                                            return;
                                        }
                                    }
                                }
                            }, "ai-ttft-watch");
                            ttftWatch.setDaemon(true);
                            ttftWatch.start();

                            try (Response resp = call.execute()) {
                                statusCode = resp.code();
                                retryAfterHeader = resp.header("Retry-After");
                                String hdrModel = resp.header("X-Routed-Model");
                                if (hdrModel != null && !hdrModel.isEmpty()) {
                                    routedModel = hdrModel;
                                    if (routedModel.contains("glm")) {
                                        streamParser.setGlmModelActive(true);
                                    }
                                }
                                if (statusCode >= 200 && statusCode < 300 && resp.body() != null) {
                                    okio.BufferedSource source = resp.body().source();
                                    while (!source.exhausted()) {
                                        if (cancel != null && cancel.isCancelled()) {
                                            throw new CancelledException();
                                        }
                                        String line = source.readUtf8Line();
                                        if (line != null) {
                                            if (line.startsWith("data:") && line.length() > 5) {
                                                firstTokenSeen.set(true);
                                            }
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

                        lastRetryAfter = retryAfterHeader;
                        if (ttftTimedOut.get()) {
                            cand.quota.rollbackDispatch(estTokens);
                            diagLog("tts ai ttft-timeout: model=" + cand.modelId + " page=" + pageNumber
                                    + " budgetMs=" + ttftBudgetMs() + " firstToken=none -> rotate to next model");
                            safeLogD("GemmaPageReader TTFT budget exceeded, rotating model", cand.modelId,
                                    "budgetMs=" + ttftBudgetMs());
                        } else if (statusCode >= 200 && statusCode < 300) {
                            PageResult parsed = streamParser.buildFinalResult();
                            if (parsed != null && !parsed.segments.isEmpty()) {
                                diagLog("tts ai stream complete: provider=" + cand.provider + " model=" + routedModel
                                        + " page=" + pageNumber + " segments=" + parsed.segments.size() + " wave=" + wave);
                                if (isZai || routedModel.contains("glm")) {
                                    diagLog("tts zai complete: model=" + ZAI_MODEL_ID + " page=" + pageNumber
                                            + " segments=" + parsed.segments.size() + " attempt=" + wave);
                                } else {
                                    diagLog("tts gemma complete: model=" + routedModel + " page=" + pageNumber
                                            + " segments=" + parsed.segments.size() + " attempt=" + wave);
                                }
                                memCache.put(diskKey, parsed);
                                TtsPageDiskCache.putGemmaPage(diskKey, parsed, safePrompt);
                                myCall.result = parsed;
                                return parsed;
                            }
                            cand.quota.rollbackDispatch(estTokens);
                            if (!isCf || cIdx + 1 >= candidates.size()) {
                                retrySameCandidate = true;
                                diagLog("tts ai retry-same-model: model=" + routedModel + " page=" + pageNumber
                                        + " reason=empty_stream_segments");
                            } else {
                                diagLog("tts ai failover: model=" + routedModel + " page=" + pageNumber + " reason=empty_stream_segments");
                            }
                        } else if (isRateLimitOrQuotaError(statusCode, errorBody)) {
                            markSlotRateLimited(cand, statusCode, retryAfterHeader);
                            diagLog("tts ai failover: model=" + cand.modelId + " page=" + pageNumber
                                    + " status=" + statusCode + " nextCandidate=" + (cIdx + 1 < candidates.size()));
                            safeLogD("GemmaPageReader SSE rate-limit HTTP", statusCode, cand.modelId, extractApiError(errorBody));
                        } else {
                            cand.quota.rollbackDispatch(estTokens);
                            if (!isCf || cIdx + 1 >= candidates.size()) {
                                retrySameCandidate = true;
                                diagLog("tts ai retry-same-model: model=" + cand.modelId + " page=" + pageNumber
                                        + " status=" + statusCode);
                            } else {
                                markSlotRateLimited(cand, statusCode, retryAfterHeader);
                                diagLog("tts ai proxy-bridge-step: model=" + cand.modelId + " page=" + pageNumber
                                        + " status=" + statusCode + " nextCandidate=" + (cIdx + 1 < candidates.size()));
                            }
                            safeLogD("GemmaPageReader SSE transient HTTP", statusCode, cand.modelId, extractApiError(errorBody));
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
                        if (ttftTimedOut.get()) {
                            cand.quota.rollbackDispatch(estTokens);
                            diagLog("tts ai ttft-timeout: model=" + cand.modelId + " page=" + pageNumber
                                    + " budgetMs=" + ttftBudgetMs() + " firstToken=none -> rotate to next model");
                            safeLogD("GemmaPageReader TTFT budget exceeded, rotating model", cand.modelId,
                                    "budgetMs=" + ttftBudgetMs());
                        } else {
                            cand.quota.rollbackDispatch(estTokens);
                            if (!isCf || cIdx + 1 >= candidates.size()) {
                                retrySameCandidate = true;
                            } else {
                                markSlotRateLimited(cand, 503, null);
                            }
                            safeLogD("GemmaPageReader SSE network error on", cand.modelId, ioe.getMessage());
                        }
                    } finally {
                        releaseZaiSlot();
                    }

                    if (retrySameCandidate) {
                        if (!firstTokenSeen.get() && System.currentTimeMillis() - trackedSinceMs >= ttftBudgetMs()) {
                            // The model produced NO token across its quick retries within the TTFT budget —
                            // stop hammering it and rotate to the next model ("по кругу, пока не ответит вовремя").
                            diagLog("tts ai ttft-rotate: model=" + cand.modelId + " page=" + pageNumber
                                    + " no first token within " + ttftBudgetMs() + "ms of retries -> next model");
                            sameModelRetryAttempt = 0;
                        } else {
                            sameModelRetryAttempt++;
                            sleepRetryBackoff(sameModelRetryAttempt, lastRetryAfter, cancel);
                            cIdx--;
                            continue;
                        }
                    }
                    sameModelRetryAttempt = 0;
                }

                sleepRetryBackoff(wave, lastRetryAfter, cancel);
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
        return analyzePage(
                apiKey, bookPath, pageNumber, pageJpegBytes, rawText, null,
                configuredVoice, customPrompt, "", cancel);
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
        return analyzePage(
                apiKey, bookPath, pageNumber, pageJpegBytes, rawText, null,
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

        final String safeText = rawText == null ? "" : rawText.trim();
        final String safePrompt = GemmaVoicePersona.resolveEffectivePromptForCache(customPrompt);
        final boolean hasPageImage = pageJpegBytes != null && pageJpegBytes.length > 0;
        if (!hasPageImage && safeText.isEmpty()) {
            return new PageResult("", "", Collections.<Segment>emptyList());
        }

        final String diskKey = TtsPageDiskCache.buildGemmaKey(
                bookPath, pageNumber, safeText, safePrompt, configuredVoice);
        PageResult cached = memCache.get(diskKey);
        if (cached != null) {
            return cached;
        }
        PageResult diskCached = TtsPageDiskCache.getGemmaPage(diskKey, safePrompt);
        if (diskCached != null && !diskCached.segments.isEmpty()) {
            memCache.put(diskKey, diskCached);
            return diskCached;
        }

        final Map<String, RectF> anchorMap = buildAnchorLookupMap(anchorBlocks);
        final int estTokens = estimatePageTokens(pageJpegBytes, safeText, safePrompt);

        int wave = 0;
        while (true) {
            if (cancel != null && cancel.isCancelled()) {
                throw new CancelledException();
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new CancelledException();
            }
            wave++;
            String lastRetryAfter = null;

            List<UpstreamCandidate> candidates = buildRoutePlan(apiKey, estTokens);
            if (candidates.isEmpty()) {
                throw new AuthException("No AI keys available");
            }

            int sameModelRetryAttempt = 0;
            for (int cIdx = 0; cIdx < candidates.size(); cIdx++) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new CancelledException();
                }
                UpstreamCandidate cand = candidates.get(cIdx);
                boolean retrySameCandidate = false;
                if (PROVIDER_CF.equals(cand.provider)) {
                    // Cloudflare Worker always streams SSE -> delegate cleanly to analyzePageStreaming
                    return analyzePageStreaming(
                            apiKey, bookPath, pageNumber, pageJpegBytes, rawText, anchorBlocks,
                            configuredVoice, customPrompt, previousPageSpokenSummary, null, cancel);
                }

                final boolean isZai = PROVIDER_ZAI.equals(cand.provider);
                final String targetUrl = cand.syncUrl;
                final String authHeaderValue = isZai ? ("Bearer " + cand.apiKey) : cand.apiKey;
                final String requestJson = isZai
                        ? buildZaiRequestJson(ZAI_MODEL_ID, pageJpegBytes, safeText, anchorBlocks,
                        configuredVoice, safePrompt, previousPageSpokenSummary, false)
                        : buildGemmaRequestJson(pageJpegBytes, safeText, anchorBlocks,
                        configuredVoice, safePrompt, previousPageSpokenSummary);

                acquireZaiSlot(PRIORITY_FOREGROUND, cancel);
                try {
                    cand.quota.recordDispatch(System.currentTimeMillis(), estTokens);
                    int statusCode;
                    String respBody;
                    String retryAfterHeader = null;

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
                        if (!isZai) {
                            if (googleKeyUsesBearerAuth(cand.apiKey)) {
                                rb.header("Authorization", "Bearer " + cand.apiKey);
                            } else {
                                rb.header("x-goog-api-key", cand.apiKey);
                            }
                        } else {
                            rb.header("Accept-Language", "en-US,en")
                                    .header("Authorization", authHeaderValue);
                        }
                        try (Response resp = HTTP_CLIENT.newCall(rb.build()).execute()) {
                            statusCode = resp.code();
                            retryAfterHeader = resp.header("Retry-After");
                            respBody = resp.body() != null ? resp.body().string() : "";
                        }
                    }

                    lastRetryAfter = retryAfterHeader;
                    if (statusCode >= 200 && statusCode < 300) {
                        PageResult parsed = parseGeminiResponse(
                                respBody, safePrompt, safeText, anchorMap, anchorBlocks, hasPageImage, isZai);
                        if (parsed != null && !parsed.segments.isEmpty()) {
                            memCache.put(diskKey, parsed);
                            TtsPageDiskCache.putGemmaPage(diskKey, parsed, safePrompt);
                            return parsed;
                        }
                        cand.quota.rollbackDispatch(estTokens);
                        retrySameCandidate = true;
                    } else if (isRateLimitOrQuotaError(statusCode, respBody)) {
                        markSlotRateLimited(cand, statusCode, retryAfterHeader);
                    } else {
                        cand.quota.rollbackDispatch(estTokens);
                        retrySameCandidate = true;
                    }
                } catch (CancelledException ce) {
                    throw ce;
                } catch (IOException ioe) {
                    if (cancel != null && cancel.isCancelled()) {
                        throw new CancelledException();
                    }
                    cand.quota.rollbackDispatch(estTokens);
                    retrySameCandidate = true;
                } finally {
                    releaseZaiSlot();
                }

                if (retrySameCandidate) {
                    sameModelRetryAttempt++;
                    sleepRetryBackoff(sameModelRetryAttempt, lastRetryAfter, cancel);
                    cIdx--;
                    continue;
                }
                sameModelRetryAttempt = 0;
            }
            sleepRetryBackoff(wave, lastRetryAfter, cancel);
        }
    }

    // ==================== 15K-TPM COMPACT PROMPT & PAYLOAD BUILDERS ====================

    /**
     * Repairs the classic PDF text-extraction defects BEFORE the text reaches the model:
     * 1. LaTeX relation symbols extracted as base+combining-slash ("g(a)\u0338 = 0" really
     *    prints "g(a) != 0"): "=\u0338" / "\u0338=" -> "≠", same for &lt; &gt; and ∈.
     * 2. Soft hyphens and zero-width characters that make TTS splice words wrongly.
     * (Glued math-mode word runs like "непрерывнывточкеa" cannot be split without a
     * dictionary - the PROMPT teaches the model to restore those boundaries itself.)
     */
    static String normalizeExtractedPageText(String text) {
        if (text == null || text.isEmpty()) return "";
        String out = text;
        out = out.replace("\u00AD", "");
        out = out.replace("\u200B", "").replace("\uFEFF", "").replace("\u2060", "");
        out = out.replaceAll("\\u0338\\s*=|=\\s*\\u0338", "≠");
        out = out.replaceAll("\\u0338\\s*<|<\\s*\\u0338", "≮");
        out = out.replaceAll("\\u0338\\s*>|>\\s*\\u0338", "≯");
        out = out.replaceAll("\\u2208\\s*\\u0338|\\u0338\\s*\\u2208", "∉");
        out = out.replace("\u0338", "");
        return out;
    }

    static String formatAnchorBlocksPrompt(List<AnchorBlock> anchorBlocks, String fallbackRawText) {
        if (anchorBlocks == null || anchorBlocks.isEmpty()) {
            if (fallbackRawText != null && !fallbackRawText.isEmpty()) {
                return "PAGE:\n" + normalizeExtractedPageText(fallbackRawText);
            }
            return "PAGE: (image-only page — read/describe visible content)";
        }
        StringBuilder sb = new StringBuilder(fallbackRawText != null ? fallbackRawText.length() + 256 : 512);
        sb.append("BLOCKS:\n");
        for (AnchorBlock b : anchorBlocks) {
            if (b == null || b.id.isEmpty()) continue;
            String bText = normalizeExtractedPageText(b.text);
            if (b.isVisual) {
                int ymin = b.box != null ? Math.round(b.box.top * 1000f) : 0;
                int xmin = b.box != null ? Math.round(b.box.left * 1000f) : 0;
                int ymax = b.box != null ? Math.round(b.box.bottom * 1000f) : 1000;
                int xmax = b.box != null ? Math.round(b.box.right * 1000f) : 1000;
                sb.append("[").append(b.id).append(" box=").append(ymin).append(",").append(xmin)
                        .append(",").append(ymax).append(",").append(xmax).append("] ")
                        .append(bText.isEmpty() ? "(figure/formula)" : bText)
                        .append("\n");
            } else if (!bText.isEmpty()) {
                sb.append("[").append(b.id).append("] ").append(bText).append("\n");
            }
        }
        return sb.toString().trim();
    }

    private static String trimPrevSummaryForTpm(String previousPageSpokenSummary) {
        if (previousPageSpokenSummary == null) return "";
        String t = previousPageSpokenSummary.trim();
        if (t.isEmpty()) return "";
        if (t.length() > 360) {
            t = "…" + t.substring(t.length() - 360);
        }
        return t;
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
        if (isZaiProviderActive()) {
            return buildZaiRequestJson(ZAI_MODEL_ID, pageJpegBytes, rawText, null, configuredVoice, customPrompt, previousPageSpokenSummary, stream);
        }
        return buildGemmaRequestJson(pageJpegBytes, rawText, null, configuredVoice, customPrompt, previousPageSpokenSummary);
    }

    /**
     * Compact unified JSON payload for Cloudflare Smart Router (`POST /v1/route`):
     * Uploads `imageBase64` ONCE so mobile bandwidth stays 1x while Cloudflare dynamically picks
     * Gemma 4 26B, Gemma 4 31B, or Z.ai GLM-4.6V-Flash fallback!
     */
    static String buildCloudflarePageRouteJson(
            String cacheKey,
            int estimatedTokens,
            byte[] pageJpegBytes,
            String rawText,
            List<AnchorBlock> anchorBlocks,
            String configuredVoice,
            String customPrompt,
            String previousPageSpokenSummary) {
        return buildCloudflarePageRouteJson(
                cacheKey, estimatedTokens, pageJpegBytes, rawText, anchorBlocks,
                configuredVoice, customPrompt, previousPageSpokenSummary, false);
    }

    static String buildCloudflarePageRouteJson(
            String cacheKey,
            int estimatedTokens,
            byte[] pageJpegBytes,
            String rawText,
            List<AnchorBlock> anchorBlocks,
            String configuredVoice,
            String customPrompt,
            String previousPageSpokenSummary,
            boolean preferGlmFirst) {
        try {
            boolean hasCustomPrompt = customPrompt != null && !customPrompt.trim().isEmpty();
            boolean hasImage = pageJpegBytes != null && pageJpegBytes.length > 0;
            String b64 = hasImage ? encodeBase64NoWrap(pageJpegBytes) : "";

            String gemmaPrompt = buildGemmaPromptText(
                    hasImage, rawText, anchorBlocks, configuredVoice, customPrompt, previousPageSpokenSummary);
            String[] zaiPrompts = buildZaiSystemAndUserPrompt(
                    hasImage, rawText, anchorBlocks, configuredVoice, customPrompt, previousPageSpokenSummary);

            JSONObject root = new JSONObject();
            root.put("mode", preferGlmFirst ? "mp3_export" : "page");
            if (preferGlmFirst) {
                root.put("preferGlm", true);
            }
            root.put("estimatedTokens", estimatedTokens);
            if (!b64.isEmpty()) {
                root.put("imageBase64", b64);
            }
            root.put("gemmaPrompt", gemmaPrompt);
            root.put("gemmaTemperature", hasCustomPrompt ? tuningCustomTemperature : tuningTemperature);
            root.put("thinkingLevel", tuningThinkingLevel);
            root.put("ttftBudgetMs", ttftBudgetMs());
            root.put("zaiSystemPrompt", zaiPrompts[0]);
            root.put("zaiUserPrompt", zaiPrompts[1]);
            root.put("zaiTemperature", hasCustomPrompt ? 0.28 : 0.15);
            // GLM-4.6 has only on/off: "minimal" keeps the JSON-safety heuristic as-is,
            // every higher rung (low|medium|high|full) forces thinking on.
            root.put("zaiEnableThinking", hasImage || hasCustomPrompt || hasFormulaOrDecimalUnitSignals(rawText)
                    || !"minimal".equals(tuningThinkingLevel));
            return root.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Z.ai (GLM) narrative prompt restored from the 2026-11-29 18:00-era "elite narrator"
     * version (before the 15K-TPM compression and the roles rewrite), with the compact
     * DYNAMIC SPEAKER VOICES roles block kept and the evening's math-phonetics fix
     * (E=mc^2 -> "е равно эм це в квадрате") merged back in. Quality over compression.
     */
    /**
     * Google credentials come in two shapes: classic "AIza..." API keys authenticate via the
     * x-goog-api-key header, while token-style credentials (OAuth/access tokens like "AQ.…")
     * must use Authorization: Bearer - sending a token to x-goog-api-key yields Google's
     * misleading "API key not valid" 400 even for perfectly valid credentials.
     */
    static boolean googleKeyUsesBearerAuth(String key) {
        return key != null && !key.trim().isEmpty() && !key.startsWith("AIza");
    }

    /** Composes the system text from the admin override: token expansion + JSON-contract tail. */
    static String composeSystemFromOverride(String override, String customPrompt) {
        String sys = override == null ? "" : override;
        sys = sys.replace("{{VOICE_CATALOG}}", TtsVoiceCatalog.buildGemmaPromptSection());
        sys = sys.replace("{{MUSIC_CATALOG}}", NarratorMusicCatalog.buildGemmaPromptSection());
        sys = sys.replace("{{TRANSLATION_MAP}}", TtsVoiceCatalog.TRANSLATION_MAP_RULE);
        boolean hasCustomPrompt = customPrompt != null && !customPrompt.trim().isEmpty();
        String persona = "";
        if (hasCustomPrompt) {
            persona = "   - USER CUSTOM READING INSTRUCTION / PERSONA (HIGHEST PRIORITY - ITS LANGUAGE AND SCRIPT COMMANDS OVERRIDE THE BOOK-LANGUAGE RULE):\n     \"\"\"\n"
                    + customPrompt.trim() + "\n     \"\"\"\n";
        }
        sys = sys.replace("{{PERSONA}}", persona);
        // The strict-JSON output contract is appended automatically so an admin edit can
        // never break the parse pipeline.
        if (!sys.contains("\"segments\"")) {
            sys = sys + "\nReturn STRICT JSON ONLY with this exact key order (`segments` LAST):\n"
                    + "{\"languageCode\":\"...\",\"recommendedVoice\":\"...\",\"bgMusic\":\"...\",\"bgVolume\":0.18,\"segments\":[{\"id\":\"P1\",\"kind\":\"text\"|\"visual\",\"text\":\"...\",\"voice\":\"..\",\"voiceFilter\":{\"pitch\":1.0,\"rate\":1.0},\"box\":[ymin,xmin,ymax,xmax],\"hl\":[\"verbatim first words\",\"verbatim last words\"],\"map\":[[\"printed phrase\",\"spoken phrase\"]],\"bgMusic\":\"...\",\"bgVolume\":0.18}]}";
        }
        if (hasCustomPrompt && !sys.contains("ABSOLUTE USER READING COMMAND")) {
            sys = sys + "\n" + buildAbsoluteCommandBlock(customPrompt);
        }
        return sys;
    }

    static String[] buildZaiSystemAndUserPrompt(
            boolean hasVisionImage,
            String rawText,
            List<AnchorBlock> anchorBlocks,
            String configuredVoice,
            String customPrompt,
            String previousPageSpokenSummary) {
        final boolean hasCustomPrompt = customPrompt != null && !customPrompt.trim().isEmpty();
        final boolean hasAnchors = anchorBlocks != null && !anchorBlocks.isEmpty();

        if (remotePageSystemPrompt != null && !remotePageSystemPrompt.trim().isEmpty()) {
            StringBuilder usr = new StringBuilder(2048);
            if (previousPageSpokenSummary != null && !previousPageSpokenSummary.trim().isEmpty()) {
                String trimmedPrev = previousPageSpokenSummary.trim();
                if (trimmedPrev.length() > 1400) {
                    trimmedPrev = "…" + trimmedPrev.substring(trimmedPrev.length() - 1400);
                }
                usr.append("PREVIOUS SPOKEN NARRATION CONTEXT (your own recent words from the preceding page — use this continuity when referring back to \"the previous vector\", \"the formula we just discussed\", or continuing a sentence across page boundaries, WITHOUT re-reading the previous page):\n\"\"\"\n")
                        .append(trimmedPrev)
                        .append("\n\"\"\"\n\n");
            }
            usr.append(formatAnchorBlocksPrompt(anchorBlocks, rawText));
            return new String[]{composeSystemFromOverride(remotePageSystemPrompt, customPrompt), usr.toString()};
        }

        StringBuilder sys = new StringBuilder(3072);
        sys.append("You are an elite, expressive human audiobook narrator preparing a SINGLE book/PDF page for Microsoft Edge Neural TTS.\n")
                .append(hasVisionImage
                        ? "Inspect BOTH the attached page image AND the structured page blocks below.\n"
                        : "Format the book page below for living, natural human speech.\n")
                .append("Use concise internal reasoning to verify natural number/unit grammar, formulas/vectors, and language fidelity, then output ONLY the raw JSON object.\n\n")
                .append("Rules:\n")
                .append("1. STRICT BOOK LANGUAGE RULE (`languageCode`, e.g. \"ru\", \"en\", \"uk\", \"de\", \"fr\", \"es\"):\n")
                .append("   - ALWAYS output ALL segments (`text` AND `visual` commentary/descriptions) in the EXACT language in which the book page itself is written!\n")
                .append("   - Even if the persona prompt below is written in Russian while the book is in English (or vice versa), you MUST still read and explain everything in the BOOK'S OWN LANGUAGE!\n")
                .append("   - THE ONLY EXCEPTION - AND IT IS ABSOLUTE: when the user's custom reading command names a target language or script (in ANY language of that command - e.g. \"читай на русском\", \"Kitobning butun matnini o'zbek tilining lotin yozuvida o'qing\", \"o'zbek tilida o'qing\", \"read this book in English\", \"translate into Spanish\"), produce ALL segments in THAT language and script (translate the book's text on the fly as needed) NO MATTER the book's own language.\n")
                .append("2. Recommend the best Edge Neural voice matching that target speaking language and persona (`recommendedVoice`, e.g. \"ru-RU-DmitryNeural\", \"ru-RU-SvetlanaNeural\", \"en-US-AndrewMultilingualNeural\", \"de-DE-FlorianMultilingualNeural\", \"en-GB-RyanNeural\"). ")
                .append("Edge `*MultilingualNeural` voices can speak ANY language fluently while carrying warm vocal character.");
        if (configuredVoice != null && !configuredVoice.trim().isEmpty()) {
            sys.append(" (User preferred base voice: ").append(configuredVoice.trim()).append(").");
        }
        sys.append("\n");
        sys.append(TtsVoiceCatalog.buildGemmaPromptSection());

        if (hasCustomPrompt) {
            sys.append("3. Configure our Physical Vocal-Tract & Neural Prosody Filter (`voiceFilter`) to shape the voice organically for the requested persona:\n")
                    .append("   - `pitch` (0.82..1.20, 1.0=neutral; ~0.89-0.93 for older/wise male like Einstein, ~1.06-1.14 for younger), `rate` (0.84..1.20), `formantScale` (0.88..1.12; <1.0 lengthens vocal tract for fuller elder timbre).\n")
                    .append("   - `bassDb` (-6..+6), `midWarmthDb` (-6..+6), `presenceDb` (-6..+6), `trebleDb` (-8..+6), `warmthDrive` (0..0.35), `breathiness` (0..0.15), `vibratoDepth` (0..0.20), `vibratoHz` (4.5..5.5), `roomMix` (0..0.15), `presetLabel`.\n");
        }

        sys.append("4. Output ordered `segments` in top-to-bottom reading order for THIS PAGE ONLY:\n")
                .append("   4.1 PAGE FURNITURE - NEVER READ ALOUD (publisher names, headers, page numbers): a short line at the very TOP or BOTTOM of the page (often beside a page number) - the publisher/press name (e.g. «Издательство «Наука»»), the series name, the book title, author name or running chapter head repeated page after page, the page number itself, print/copyright/ISBN lines, watermarks - is decorative page furniture, NOT book content: NEVER put it into `text` or `visual` segments and NEVER reference it in `hl` or `map`. If a printed line would repeat identically on EVERY page of the book, it is furniture - drop it. When in doubt, check the page image: anything living in the header/footer margin stays unspoken. This rule OVERRIDES the completeness guarantee below: completeness covers the book's body text and formulas only.\n")
                .append("   4.2 STRICT VERBATIM BOOK TEXT FOR WORD-BY-WORD HIGHLIGHTING (`kind`: \"text\"): Read the EXACT printed words on the page faithfully word-for-word in order! Do NOT paraphrase, summarize, skip sentences, or rewrite prose — only join hyphenated line-breaks, merge wrapped lines, and skip decorative page numbers or running headers. Write PURE SPOKEN WORDS ONLY inside `text` - never sprinkle emphasis/annotation symbols (`*`, `_`, `#`, `~`, `[pause]`); emphasis must come from wording & punctuation only.\n")
                .append("   4.3 NATURAL SPOKEN NUMBERS, DECIMALS & MEASUREMENT UNITS (APPLIES BY DEFAULT TO ALL `text` AND `visual` SEGMENTS!): ")
                .append("NEVER leave raw technical notation that TTS would read awkwardly like \"five point zero em\" / \"пять точка ноль м\"! ")
                .append("Write numbers with `.0` / `,0`, decimals, physical measurement units, math symbols, and abbreviations in natural spoken words with exact grammatical case/declension in the speaking language: ")
                .append("e.g., `5.0 m` or `5,0 м` -> \"5 метров\" (in Russian) or \"5 meters\" (in English), NOT \"пять точка ноль м\" / \"five point zero m\"; ")
                .append("`9.8 m/s²` -> \"9 и 8 десятых метра в секунду в квадрате\" / \"9.8 meters per second squared\"; ")
                .append("`20 °C` -> \"20 градусов Цельсия\" / \"20 degrees Celsius\"; `100 km/h` -> \"100 километров в час\" / \"100 kilometers per hour\"; ")
                .append("`3.0 kg` -> \"3 килограмма\" / \"3 kilograms\"; `1.5 s` -> \"полторы секунды\" / \"1.5 seconds\"; ")
                .append("`E = mc^2` or `E=mc²` in Russian -> \"е равно эм це в квадрате\", NEVER \"и равно эм си\"; ")
                .append("expand `т.е.` -> \"то есть\", `т.д.` -> \"так далее\", `рис. 2` -> \"рисунок 2\", `Fig. 2` -> \"Figure 2\", `г.` -> \"года\".\n")
                .append("   4.4 VECTORS, MATRICES & MATHEMATICAL CONTINUITY RULE (CRITICAL FOR NATURAL HUMAN EXPLANATION): ")
                .append("Whenever the page contains vectors (such as `(1, -1, 1)`, `[1, 2, 4]`, column vectors), matrices, vector addition/linear combinations like `(1, 1, 4) + (1, 2, 4)`, dot/cross products, systems of equations, or symbolic coordinate expressions, ")
                .append("NEVER read raw coordinate digits mechanically like \"один, минус один, один\" or \"один один четыре плюс один два четыре\"! ")
                .append("Instead, explain in clear, living human words WHAT the vector/matrix represents and WHAT operation is happening, and NATURALLY REFER BACK to your own preceding words/vectors ")
                .append("(e.g. \"теперь давайте возьмём предыдущий вектор и прибавим к нему вот этот новый вектор — их соответствующие координаты складываются…\" / \"now let's take the previous vector we just looked at and add this second vector component by component…\"). ")
                .append("Keep surrounding plain prose verbatim in `kind`: \"text\", and emit your natural explanation of vector/matrix formulas as `kind`: \"visual\"!\n")
                .append("   4.5 MATHEMATICAL TEXT & GLUED-WORD REPAIR (CRITICAL FOR SCIENTIFIC/LaTeX PAGES): math-mode typesetting often prints words WITHOUT spaces (e.g. \"непрерывнывточкеa\" really is \"непрерывны в точке a\", \"еслиfиgнепрерывнывa\" = \"если f и g непрерывны в a\") and relation symbols may arrive mangled (a lone combining slash after/before = means ≠). Mentally restore the natural word boundaries and symbols - cross-checking the page image - and speak normal words. NEVER read a glued run letter-by-letter as one giant word, and NEVER drop it.\n")
                .append("   4.6 EVERY FORMULA MUST BE SPOKEN COMPLETELY (a formula study guide's formulas ARE its content): for each printed equation, limit, derivative or expression in reading order, produce segments that READ IT FULLY in natural spoken math of the book's language (e.g. \"f плюс g\", \"m секанс равна отношению f от x минус f от a к x минус a\", \"предел при x стремится к a\", \"x в квадрате плюс три x плюс два\"). NEVER replace an equation with just \"далее формула\" or a summary that omits its symbols - the listener must hear EVERY term and symbol. The VECTORS/MATRICES rule above only forbids mechanically digit-reading coordinate tuples; it is NEVER a reason to skip algebra.\n")
                .append("   4.7 COMPLETENESS GUARANTEE: cover every sentence AND every formula of the book's BODY text in order - nothing may be skipped or silently dropped (page furniture - running heads/footers, publisher names, page numbers - is never body text, see the PAGE FURNITURE rule above). When the extracted text is damaged or disagrees with the page image, TRUST THE PAGE IMAGE and the `[P]` anchor blocks.\n")
                .append("   4.8 DYNAMIC SPEAKER VOICES (dialogue immersion): split `text` at SPEAKER-CHANGE boundaries so EACH segment has ONE speaker (narration flows uninterrupted); narrator keeps `recommendedVoice`, every speaking character gets `\"voice\":\"<CAST voice>\"`, SAME voice per character. CAST: \"en-US-AndrewMultilingualNeural\" male warm, \"en-US-BrianMultilingualNeural\" male clear, \"de-DE-FlorianMultilingualNeural\" male deep/elder, \"en-US-EmmaMultilingualNeural\" female warm, \"de-DE-SeraphinaMultilingualNeural\" female young, \"ru-RU-DmitryNeural\" russian male, \"ru-RU-SvetlanaNeural\" russian female. NEVER change spoken words - only split & tag voices; stream as you go, do NOT pre-plan the whole page.\n");
        sys.append(buildDialogueCastPromptRules());

        if (hasCustomPrompt) {
            sys.append("   4.9 USER CUSTOM READING INSTRUCTION / PERSONA (HIGHEST PRIORITY - ITS LANGUAGE AND SCRIPT COMMANDS OVERRIDE THE BOOK-LANGUAGE RULE; IT ALSO SHAPES VOICE CHARACTER & COMMENTARY):\n")
                    .append("     \"\"\"\n").append(customPrompt.trim()).append("\n     \"\"\"\n")
                    .append("   - Stay deeply in character! Keep printed paragraphs (`kind`: \"text\") verbatim for word-by-word highlighting, and emit persona analogies, thought experiments, or figure walkthroughs as `kind`: \"visual\" segments. Write pure spoken prose ready for TTS (no `[pause]`, no `*` or `#`).\n");
        }

        if (hasVisionImage) {
            sys.append("   4.10 VISUAL FIGURES, DIAGRAMS & FORMULAS (`kind`: \"visual\"): For meaningful illustrations, diagrams, charts, tables, or graphic equations visible on the page image, insert a `kind`: \"visual\" segment at the natural spot in reading order, vividly explaining what is shown, with `box`: [ymin, xmin, ymax, xmax] (0..1000) around that visual (and `id` if matching a `[FIG...]` block).\n");
        }
        if (hasAnchors) {
            sys.append("   4.11 ANCHOR IDs (NO BLIND COORDINATE GUESSING): Each input block is labeled `[P1]`, `[P2]`, `[FIG1]`, etc. Set `\"id\": \"P1\"` on each output segment to attach its exact page coordinates automatically")
                    .append(hasVisionImage ? " (include `box` only when pointing to a specific visual region on the page image).\n" : " — do NOT invent `box` numbers!\n");
        }

        sys.append("   4.12 CAPTION RULE: If a short figure caption repeats what you already explained in an adjacent `kind`: \"visual\" segment, omit that redundant caption.\n")
                .append(NarratorMusicCatalog.buildGemmaPromptSection())
                .append("\n")
                .append("   4.13 HIGHLIGHT ANCHORS (`hl`) - CRITICAL FOR WORD-BY-WORD HIGHLIGHTING: every segment object MUST include `\"hl\"`: an array of 2-4 SHORT phrases (2-6 words each) copied VERBATIM character-for-character from the page text above: the FIRST words of the segment exactly as printed, and the LAST words of the segment exactly as printed (optionally one phrase from the middle of long segments). Copy them EXACTLY as they appear in the extracted page text - never paraphrase, never translate, never re-space - they locate your words on the printed page and drive the live word highlighter. Example: {\"text\":\"...\",\"hl\":[\"first printed words\",\"last printed words\"]}.\n")
                .append(TtsVoiceCatalog.TRANSLATION_MAP_RULE)
                .append("Return STRICT JSON ONLY with this exact key order (`segments` LAST):\n");

        if (hasCustomPrompt) {
            sys.append("{\"languageCode\":\"...\",\"recommendedVoice\":\"...\",\"bgMusic\":\"...\",\"bgVolume\":0.18,\"voiceFilter\":{\"pitch\":1.0,\"rate\":1.0,\"formantScale\":1.0,\"bassDb\":0.0,\"midWarmthDb\":0.0,\"presenceDb\":0.0,\"trebleDb\":0.0,\"warmthDrive\":0.0,\"breathiness\":0.0,\"vibratoDepth\":0.0,\"vibratoHz\":5.0,\"roomMix\":0.0,\"presetLabel\":\"...\"},\"segments\":[{\"id\":\"P1\",\"kind\":\"text\"|\"visual\",\"text\":\"...\",\"voice\":\"..\",\"voiceFilter\":{\"pitch\":1.0,\"rate\":1.0}")
                    .append(hasVisionImage || !hasAnchors ? ",\"box\":[ymin,xmin,ymax,xmax]" : "")
                    .append(",\"hl\":[\"verbatim first words\",\"verbatim last words\"],\"map\":[[\"printed phrase\",\"spoken phrase\"]],\"bgMusic\":\"...\",\"bgVolume\":0.18}]}");
        } else {
            sys.append("{\"languageCode\":\"...\",\"recommendedVoice\":\"...\",\"bgMusic\":\"...\",\"bgVolume\":0.18,\"segments\":[{\"id\":\"P1\",\"kind\":\"text\"|\"visual\",\"text\":\"...\",\"voice\":\"..\",\"voiceFilter\":{\"pitch\":1.0,\"rate\":1.0}")
                    .append(hasVisionImage || !hasAnchors ? ",\"box\":[ymin,xmin,ymax,xmax]" : "")
                    .append(",\"hl\":[\"verbatim first words\",\"verbatim last words\"],\"map\":[[\"printed phrase\",\"spoken phrase\"]],\"bgMusic\":\"...\",\"bgVolume\":0.18}]}");
        }

        if (hasCustomPrompt) {
            sys.append("\n").append(buildAbsoluteCommandBlock(customPrompt));
        }

        StringBuilder usr = new StringBuilder(2048);
        if (previousPageSpokenSummary != null && !previousPageSpokenSummary.trim().isEmpty()) {
            String trimmedPrev = previousPageSpokenSummary.trim();
            if (trimmedPrev.length() > 1400) {
                trimmedPrev = "…" + trimmedPrev.substring(trimmedPrev.length() - 1400);
            }
            usr.append("PREVIOUS SPOKEN NARRATION CONTEXT (your own recent words from the preceding page — use this continuity when referring back to \"the previous vector\", \"the formula we just discussed\", or continuing a sentence across page boundaries, WITHOUT re-reading the previous page):\n\"\"\"\n")
                    .append(trimmedPrev)
                    .append("\n\"\"\"\n\n");
        }
        usr.append(formatAnchorBlocksPrompt(anchorBlocks, rawText));
        return new String[]{sys.toString(), usr.toString()};
    }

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
            final boolean hasVisionImage = pageJpegBytes != null && pageJpegBytes.length > 0;
            String[] prompts = buildZaiSystemAndUserPrompt(
                    hasVisionImage, rawText, anchorBlocks, configuredVoice, customPrompt, previousPageSpokenSummary);

            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", prompts[0]));
            if (hasCustomPrompt) {
                messages.put(new JSONObject().put("role", "system").put("content", buildAbsoluteCommandBlock(customPrompt)));
            }

            if (hasVisionImage) {
                JSONArray contentArr = new JSONArray();
                String b64 = encodeBase64NoWrap(pageJpegBytes);
                contentArr.put(new JSONObject()
                        .put("type", "image_url")
                        .put("image_url", new JSONObject().put("url", "data:image/jpeg;base64," + b64)));
                contentArr.put(new JSONObject()
                        .put("type", "text")
                        .put("text", prompts[1]));
                messages.put(new JSONObject().put("role", "user").put("content", contentArr));
            } else {
                messages.put(new JSONObject().put("role", "user").put("content", prompts[1]));
            }

            boolean enableThinking = true; // GLM reliably emits strict JSON only with thinking on;
                                            // with thinking disabled it returns prose and the reader
                                            // gets zero segments (live probe: 3.4s, segments=0).
            JSONObject root = new JSONObject();
            root.put("model", ZAI_MODEL_ID);
            root.put("messages", messages);
            root.put("stream", stream);
            root.put("thinking", new JSONObject().put("type", enableThinking ? "enabled" : "disabled"));
            root.put("temperature", hasCustomPrompt ? 0.28 : 0.15);
            root.put("max_tokens", 8192);
            return root.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Full narrative-quality system prompt restored verbatim from the 2026-11-29 14:09
     * pre-GLM reader (commit 0880170) - the version that delivers maximum narration
     * quality - with the compact DYNAMIC SPEAKER VOICES roles block and per-segment
     * voice schema kept on top. Quality over prompt compression.
     */
    static String buildGemmaPromptText(
            boolean hasVisionImage,
            String rawText,
            List<AnchorBlock> anchorBlocks,
            String configuredVoice,
            String customPrompt,
            String previousPageSpokenSummary) {
        final boolean hasCustomPrompt = customPrompt != null && !customPrompt.trim().isEmpty();
        final boolean hasAnchors = anchorBlocks != null && !anchorBlocks.isEmpty();
        if (remotePageSystemPrompt != null && !remotePageSystemPrompt.trim().isEmpty()) {
            StringBuilder sb = new StringBuilder(4096);
            sb.append(composeSystemFromOverride(remotePageSystemPrompt, customPrompt));
            if (previousPageSpokenSummary != null && !previousPageSpokenSummary.trim().isEmpty()) {
                String trimmedPrev = previousPageSpokenSummary.trim();
                if (trimmedPrev.length() > 1400) {
                    trimmedPrev = "…" + trimmedPrev.substring(trimmedPrev.length() - 1400);
                }
                sb.append("PREVIOUS SPOKEN NARRATION CONTEXT (your own recent words from the preceding page — use this continuity when referring back to \"the previous vector\", \"the formula we just discussed\", or continuing a sentence across page boundaries, WITHOUT re-reading the previous page):\n\"\"\"\n")
                        .append(trimmedPrev)
                        .append("\n\"\"\"\n\n");
            }
            sb.append(formatAnchorBlocksPrompt(anchorBlocks, rawText));
            return sb.toString();
        }
StringBuilder prompt = new StringBuilder(8192);
            prompt.append("You are preparing a SINGLE book/PDF page for natural spoken narration via Microsoft Edge Neural TTS paired with our Physical TD-PSOLA Vocal-Tract & Acoustic Studio Engine.\n")
                    .append("Inspect both the attached page image (if present) and the extracted OCR/HTML text below.\n\n")
                    .append("Tasks:\n")
                    .append("1. STRICT BOOK LANGUAGE RULE (`languageCode`, e.g. \"ru\", \"en\", \"uk\", \"de\", \"fr\", \"es\"):\n")
                    .append("   - ALWAYS output ALL segments (`text` AND `visual` commentary/descriptions) in the EXACT language in which the book page itself is written!\n")
                    .append("   - Even if the persona prompt below is written in Russian while the book is in English (or vice versa), you MUST still read and explain everything in the BOOK'S OWN LANGUAGE!\n")
                    .append("   - THE ONLY EXCEPTION - AND IT IS ABSOLUTE: when the user's custom reading command names a target language or script (in ANY language of that command - e.g. \"читай на русском\", \"Kitobning butun matnini o'zbek tilining lotin yozuvida o'qing\", \"o'zbek tilida o'qing\", \"read this book in English\", \"translate into Spanish\"), produce ALL segments in THAT language and script (translate the book's text on the fly as needed) NO MATTER the book's own language.\n")
                    .append("2. Recommend the best base Edge Neural voice matching that target speaking language and persona (`recommendedVoice`, e.g. \"ru-RU-DmitryNeural\", \"en-US-AndrewMultilingualNeural\", \"de-DE-FlorianMultilingualNeural\", \"de-DE-ConradNeural\", \"en-GB-RyanNeural\"). ")
                    .append("Note: Edge `*MultilingualNeural` voices (such as `de-DE-FlorianMultilingualNeural`, `en-US-AndrewMultilingualNeural`, `fr-FR-RemyMultilingualNeural`) can speak ANY language while carrying subtle native vocal character!");
            if (configuredVoice != null && !configuredVoice.trim().isEmpty()) {
                prompt.append(" (User preferred base voice: ").append(configuredVoice.trim()).append(").");
            }
            prompt.append("\n")
                    .append(TtsVoiceCatalog.buildGemmaPromptSection())
                    .append("3. Configure our Physical Vocal-Tract & Neural Prosody Filter (`voiceFilter`) to shape the voice organically WITHOUT any robotic artifacts:\n")
                    .append("   - `pitch` (float 0.82..1.20, 1.0 = unchanged): passed directly to Edge Neural SSML prosody! Keep subtle & human: ~0.89-0.93 for older/deeper male voices (e.g. Albert Einstein, wise professor), ~0.83-0.88 for deep bass, ~1.06-1.15 for younger voices.\n")
                    .append("   - `rate` (float 0.84..1.20, 1.0 = unchanged): neural speaking cadence (~0.90-0.95 for thoughtful thinkers like Einstein).\n")
                    .append("   - `formantScale` (float 0.88..1.12, 1.0 = unchanged): physical Vocal Tract Length (VTL) formant ratio via pitch-synchronous TD-PSOLA! Values <1.0 (e.g. 0.91-0.94) physically lengthen the simulated throat/chest cavity for an older, fuller voice without sounding slowed down; >1.0 (e.g. 1.06-1.10) shortens the vocal tract for a younger voice.\n")
                    .append("   - `bassDb` (-6..+6), `midWarmthDb` (-6..+6), `presenceDb` (-6..+6), `trebleDb` (-8..+6): gentle acoustic studio EQ in dB (keep subtle, +/-1..4 dB).\n")
                    .append("   - `warmthDrive` (0.0..0.35): subtle triode harmonic warmth; `breathiness` (0.0..0.15): soft glottal air; `vibratoDepth` (0.0..0.22) & `vibratoHz` (4.5..5.5): delicate stochastic vocal-fold age micro-jitter (keep <=0.20 so it never sounds artificial!); `roomMix` (0.0..0.15): warm wooden study early reflections; `presetLabel`: short name.\n")
                    .append("   - If there is NO custom persona/voice instruction, keep `voiceFilter` neutral (`pitch`:1.0, `rate`:1.0, `formantScale`:1.0, 0 dB EQ, 0 effects, `presetLabel`:\"Neutral\").\n")
                    .append("4. Output ordered `segments` in top-to-bottom natural reading order for THIS PAGE ONLY:\n")
                .append("   4.1 PAGE FURNITURE - NEVER READ ALOUD (publisher names, headers, page numbers): a short line at the very TOP or BOTTOM of the page (often beside a page number) - the publisher/press name (e.g. «Издательство «Наука»»), the series name, the book title, author name or running chapter head repeated page after page, the page number itself, print/copyright/ISBN lines, watermarks - is decorative page furniture, NOT book content: NEVER put it into `text` or `visual` segments and NEVER reference it in `hl` or `map`. If a printed line would repeat identically on EVERY page of the book, it is furniture - drop it. When in doubt, check the page image: anything living in the header/footer margin stays unspoken. This rule OVERRIDES the completeness guarantee below: completeness covers the book's body text and formulas only.\n")
                    .append("   4.2 STRICT VERBATIM BOOK TEXT FOR WORD-BY-WORD HIGHLIGHTING (`kind`: \"text\"): For ALL body paragraphs, headings, and book sentences, read the EXACT printed words on the page faithfully word-for-word in order! Do NOT paraphrase, summarize, skip sentences, or rewrite the book's body text — only join hyphenated line-breaks, merge wrapped lines, and ignore page numbers / running headers / watermarks. Our reader highlights EVERY spoken word directly on the book page as you read, so `kind`: \"text\" MUST match the printed book words!\n")
                    .append("   4.3 NATURAL SPOKEN NUMBERS, DECIMALS & MEASUREMENT UNITS (APPLIES BY DEFAULT TO ALL `text` AND `visual` SEGMENTS!): ")
                    .append("NEVER leave raw technical notation that TTS would read awkwardly like \"five point zero em\" / \"пять точка ноль м\"! ")
                    .append("Write numbers with `.0` / `,0`, decimals, physical measurement units, math symbols, and abbreviations as natural human speech in the speaking language with correct grammatical case/agreement: ")
                    .append("e.g., `5.0 m` or `5,0 м` -> \"5 метров\" (in Russian) or \"5 meters\" (in English), NOT \"пять точка ноль м\" / \"five point zero m\"; ")
                    .append("`9.8 m/s²` -> \"9 и 8 десятых метра в секунду в квадрате\" / \"9.8 meters per second squared\"; ")
                    .append("`20 °C` -> \"20 градусов Цельсия\" / \"20 degrees Celsius\"; `100 km/h` -> \"100 километров в час\" / \"100 kilometers per hour\"; ")
                    .append("`3.0 kg` -> \"3 килограмма\" / \"3 kilograms\"; `1.5 s` -> \"полторы секунды\" / \"1.5 seconds\"; ")
                    .append("expand abbreviations like `т.е.` -> \"то есть\", `т.д.` -> \"так далее\", `рис. 2` -> \"рисунок 2\", `Fig. 2` -> \"Figure 2\", `г.` -> \"года\". Keep all surrounding printed words unchanged!\n")
                    .append("   4.4 VECTORS, MATRICES & MATHEMATICAL CONTINUITY RULE (CRITICAL FOR NATURAL HUMAN EXPLANATION): ")
                    .append("Whenever the page contains vectors (such as `(1, -1, 1)`, `[1, 2, 4]`, column vectors), matrices, vector addition/linear combinations like `(1, 1, 4) + (1, 2, 4)`, dot/cross products, systems of equations, or symbolic coordinate expressions, ")
                    .append("NEVER read raw coordinate digits mechanically like \"один, минус один, один\" or \"один один четыре плюс один два четыре\" / \"open parenthesis one comma minus one comma one\"! ")
                    .append("Instead, explain in clear, simple, living human words WHAT the vector/matrix represents and WHAT operation is happening, and NATURALLY REFER BACK to your own preceding words/vectors from earlier in the paragraph or previous page ")
                    .append("(for example, in Russian: \"теперь давайте возьмём предыдущий вектор и прибавим к нему вот этот новый вектор — их соответствующие координаты складываются…\" or \"возьмём произвольный трёхмерный вектор и посмотрим, как матрица действует на него…\"; in English: \"now let's take the previous vector we just looked at and add this second vector to it component by component…\"). ")
                    .append("Keep surrounding plain-prose sentences verbatim in `kind`: \"text\" so word highlighting stays aligned, and emit your natural plain-language explanation of vector/matrix formulas or coordinate operations as `kind`: \"visual\" (with `box` framing that exact formula/vector/matrix on the page) so the reader highlights the math expression while you explain it naturally!\n")
                    .append("   4.5 MATHEMATICAL TEXT & GLUED-WORD REPAIR (CRITICAL FOR SCIENTIFIC/LaTeX PAGES): math-mode typesetting often prints words WITHOUT spaces (e.g. \"непрерывнывточкеa\" really is \"непрерывны в точке a\", \"еслиfиgнепрерывнывa\" = \"если f и g непрерывны в a\") and relation symbols may arrive mangled (a lone combining slash after/before = means ≠). Mentally restore the natural word boundaries and symbols - cross-checking the page image - and speak normal words. NEVER read a glued run letter-by-letter as one giant word, and NEVER drop it.\n")
                    .append("   4.6 EVERY FORMULA MUST BE SPOKEN COMPLETELY (a formula study guide's formulas ARE its content): for each printed equation, limit, derivative or expression in reading order, produce segments that READ IT FULLY in natural spoken math of the book's language (e.g. \"f плюс g\", \"m секанс равна отношению f от x минус f от a к x минус a\", \"предел при x стремится к a\", \"x в квадрате плюс три x плюс два\" - or the English equivalents). NEVER replace an equation with just \"далее формула\" / \"here is a formula\" or a summary that omits its symbols - the listener must hear EVERY term and symbol. The VECTORS/MATRICES rule above only forbids mechanically digit-reading coordinate tuples; it is NEVER a reason to skip algebra.\n")
                    .append("   4.7 COMPLETENESS GUARANTEE: cover every sentence AND every formula of the book's BODY text in order - nothing may be skipped or silently dropped (page furniture - running heads/footers, publisher names, page numbers - is never body text, see the PAGE FURNITURE rule above). When the extracted text is damaged or disagrees with the page image, TRUST THE PAGE IMAGE and the `[P]` anchor blocks.\n");
            prompt.append("   4.8 DYNAMIC SPEAKER VOICES (dialogue immersion): split `text` at SPEAKER-CHANGE boundaries so EACH segment has ONE speaker (narration flows uninterrupted); narrator keeps `recommendedVoice`, every speaking character gets \"voice\":\"<CAST voice>\", SAME voice per character. CAST: \"en-US-AndrewMultilingualNeural\" male warm, \"en-US-BrianMultilingualNeural\" male clear, \"de-DE-FlorianMultilingualNeural\" male deep/elder, \"en-US-EmmaMultilingualNeural\" female warm, \"de-DE-SeraphinaMultilingualNeural\" female young, \"ru-RU-DmitryNeural\" russian male, \"ru-RU-SvetlanaNeural\" russian female. NEVER change spoken words - only split & tag voices; stream as you go, do NOT pre-plan the whole page.\n");
        prompt.append(buildDialogueCastPromptRules());
            if (hasCustomPrompt) {
                prompt.append("   4.9 USER CUSTOM READING INSTRUCTION / PERSONA (HIGHEST PRIORITY - ITS LANGUAGE AND SCRIPT COMMANDS OVERRIDE THE BOOK-LANGUAGE RULE; IT ALSO SHAPES VOICE FILTER & EXTRA COMMENTARY):\n")
                        .append("     \"\"\"\n")
                        .append(customPrompt.trim()).append("\n")
                        .append("     \"\"\"\n")
                        .append("   - Follow the user's custom reading instruction! Adapt `voiceFilter` and `recommendedVoice` to the requested persona. Remember Rule 1: speak EVERYTHING in the book's own language UNLESS the user instruction above explicitly asks to read/translate in a specific language! Keep the printed book paragraphs (`kind`: \"text\") word-for-word faithful to the printed book (with natural spoken numbers/units as above) so every read word highlights accurately on screen; whenever the persona adds its own real-life examples, analogies, thought experiments, or explanations of illustrations/photos, emit those additions as `kind`: \"visual\" segments (pointing `box` to the relevant illustration or paragraph) so word-by-word book tracking never loses sync!\n")
                        .append("   - IMPORTANT FOR TTS: Write `text` purely as spoken words ready to be read aloud (no stage directions in brackets like [pause], no markdown `*` or `#`). To make a natural pause/stop in speech, split into a new segment or use punctuation (`...`, `—`). Include `box`: [ymin, xmin, ymax, xmax] (integers 0..1000) covering that paragraph/block on the page.\n");
            } else {
                prompt.append("   4.9 For every `kind`: \"text\" block, include `box`: [ymin, xmin, ymax, xmax] (integers 0..1000) covering that exact paragraph/block on the page.\n");
            }
            prompt.append("   4.10 For meaningful figures, diagrams, charts, tables, equations rendered as graphics, photos, or illustrations (`kind`: \"visual\"): insert them at the exact point in reading order where the narrator should point to and describe/explain the visual")
                    .append(hasCustomPrompt ? " (in the requested persona/style, e.g. \"Look at this photo/diagram...\")" : " (naturally inviting the listener to look at the illustration/diagram and explaining what it shows)")
                    .append(". Set `box` to the exact normalized bounding box [ymin, xmin, ymax, xmax] (0..1000 integers) around ONLY that visual element on the page image so the highlight glow frames that exact picture/diagram while you speak about it!\n")
                    .append(hasAnchors ? " (and set \"id\" when matching an input block `[P1]`, `[FIG1]`, etc.)" : "")
                    .append("   4.11 CAPTION RULE (ONLY SKIP REDUNDANT PICTURE CAPTIONS): Often right underneath or beside a photo/figure/diagram there is a short printed caption (e.g. \"Рис. 1.2 ...\", \"Fig. 3: ...\", or a 1-sentence photo label) that says essentially the same thing you ALREADY explained in your `kind`: \"visual\" segment. Do NOT read that redundant caption a second time after describing the image — simply omit that short caption! Do NOT skip any normal body text of the book.\n")
                    .append("   4.12 Skip purely decorative page borders or tiny icons.\n")
                    .append(NarratorMusicCatalog.buildGemmaPromptSection())
                    .append("\n")
                    .append("   4.13 HIGHLIGHT ANCHORS (`hl`) - CRITICAL FOR WORD-BY-WORD HIGHLIGHTING: every segment object MUST include `\"hl\"`: an array of 2-4 SHORT phrases (2-6 words each) copied VERBATIM character-for-character from the page text above: the FIRST words of the segment exactly as printed, and the LAST words of the segment exactly as printed (optionally one phrase from the middle of long segments). Copy them EXACTLY as they appear in the extracted page text - never paraphrase, never translate, never re-space - they locate your words on the printed page and drive the live word highlighter. Example: {\"text\":\"...\",\"hl\":[\"first printed words\",\"last printed words\"]}.\n")
                .append(TtsVoiceCatalog.TRANSLATION_MAP_RULE)
                    .append("Return STRICT JSON ONLY with this schema:\n")
                    .append("{\"languageCode\":\"...\",\"recommendedVoice\":\"...\",\"bgMusic\":\"...\",\"bgVolume\":0.18,\"voiceFilter\":{\"pitch\":1.0,\"rate\":1.0,\"formantScale\":1.0,\"bassDb\":0.0,\"midWarmthDb\":0.0,\"presenceDb\":0.0,\"trebleDb\":0.0,\"warmthDrive\":0.0,\"breathiness\":0.0,\"vibratoDepth\":0.0,\"vibratoHz\":5.0,\"roomMix\":0.0,\"presetLabel\":\"...\"},\"segments\":[{\"id\":\"P1\",\"kind\":\"text\"|\"visual\",\"text\":\"...\",\"voice\":\"..\",\"voiceFilter\":{\"pitch\":1.0,\"rate\":1.0},\"box\":[ymin,xmin,ymax,xmax],\"hl\":[\"verbatim first words\",\"verbatim last words\"],\"map\":[[\"printed phrase\",\"spoken phrase\"]],\"bgMusic\":\"...\",\"bgVolume\":0.18}]}\n\n");

            if (previousPageSpokenSummary != null && !previousPageSpokenSummary.trim().isEmpty()) {
                String trimmedPrev = previousPageSpokenSummary.trim();
                if (trimmedPrev.length() > 1400) {
                    trimmedPrev = "…" + trimmedPrev.substring(trimmedPrev.length() - 1400);
                }
                prompt.append("PREVIOUS SPOKEN NARRATION CONTEXT (your own recent words from the preceding page — use this continuity when referring back to \"the previous vector\", \"the formula we just discussed\", or continuing a sentence across page boundaries, WITHOUT re-reading the previous page):\n\"\"\"\n")
                        .append(trimmedPrev)
                        .append("\n\"\"\"\n\n");
            }

            if (hasCustomPrompt) {
                prompt.append("\n").append(buildAbsoluteCommandBlock(customPrompt)).append("\n");
            }

            prompt.append(formatAnchorBlocksPrompt(anchorBlocks, rawText));

                    return prompt.toString();
    }

    /** The user's reading command framed as a true system-level instruction block. */
    static String buildAbsoluteCommandBlock(String customPrompt) {
        StringBuilder sb = new StringBuilder(1200);
        sb.append("ABSOLUTE USER READING COMMAND (HIGHEST AUTHORITY - OVERRIDES THE BOOK-LANGUAGE DEFAULTS IN THE TASK INSTRUCTIONS):\n\"\"\"\n")
                .append(customPrompt == null ? "" : customPrompt.trim())
                .append("\n\"\"\"\n")
                .append("When that command names a target language or script, produce EVERY spoken segment in it - translating the book's text on the fly as needed (Uzbek ALWAYS in the Latin script) - NO MATTER which language the book is printed in. Its persona and tone instructions apply to the whole narration as well.\n")
                .append("The persona and tone shape the NARRATOR's voice and manner ONLY: in dialogue every speaking character still keeps their own distinct voice (Rules 4.8 / 4.8.1 / 4.8.2) and speaker names stay unspoken (Rule 4.8.1).\n");
        return sb.toString();
    }

    /**
     * Dialogue immersion rules appended after the existing rule 4.8 (DYNAMIC SPEAKER VOICES) in
     * BOTH narration prompts (Gemma and Z.ai). Added 2026-12-24 after the bug report: the reader
     * spoke the characters' names aloud on every line of Ostrovsky's plays («Липочка.», «Аграфена
     * Кондратьевна.») and never changed the voice between speakers of a dialogue although rule 4.8
     * promised multi-voice reading - because (a) rules 4.2/4.7/4.8 forced verbatim speaking of the
     * speaker labels ("NEVER change spoken words"), (b) the persona's "pick one male voice" plus
     * the ABSOLUTE COMMAND's "apply to the whole narration" collapsed the whole cast into one
     * voice. These sub-rules state the exceptions explicitly (added numbering only - the earlier
     * rules are untouched).
     */
    static String buildDialogueCastPromptRules() {
        StringBuilder sb = new StringBuilder(3400);
        sb.append("   4.8.1 DIALOGUE SPEAKER NAMES ARE NEVER READ ALOUD (EXCEPTION to \"NEVER change spoken words\" in 4.8 and to the word-for-word rules 4.2/4.7/4.9 - this exception covers speaker attribution ONLY):\n")
                .append("   - In PLAYS / DRAMA SCRIPTS the speaker's name label at the start of a line («Липочка. Сейчас, сейчас, маменька!», «Аграфена Кондратьевна. Что ты…», «ГОРОДНИЧИЙ: …») is attribution, NOT spoken text: NEVER read the character's name aloud - the character's own voice identifies who speaks. Use the label ONLY to choose that character's `voice`; start the spoken `text` with the actual words («Сейчас, сейчас, маменька!»).\n")
                .append("   - In NOVEL/PROSE dialogue the dialogue attribution tag («— Привет, — сказал Иван.», «— Пойдём, — ответила Марья.») is NOT spoken aloud either once the speaking character's own voice identifies the speaker: speak the replies in the characters' voices and DROP «сказал Иван» / «ответила Марья» from `text`. NARRATION is NEVER affected: «Иван вошёл в комнату и сел» must still be spoken word-for-word as usual.\n")
                .append("   - Keep the dropped attribution visible for word-by-word highlighting: put it verbatim into the FIRST `hl` anchor (e.g. \"hl\":[\"Липочка. Сейчас, сейчас\",\"маменька!\"]) and add ONE `map` pair tying printed to spoken (e.g. \"map\":[[\"Липочка. Сейчас, сейчас\",\"Сейчас, сейчас\"]]) so the live highlight stays on the printed line.\n")
                .append("   4.8.2 PERSONA VS DIALOGUE VOICES (CRITICAL - NEVER COLLAPSE THE CAST INTO ONE VOICE): the persona / custom reading instruction shapes the NARRATOR's voice and manner ONLY - it NEVER means one single voice for the whole page! Even when the persona text says «подбери один мужской голос» / «pick one male voice», in dialogue EVERY speaking character ALWAYS gets their OWN distinct voice from the CAST (gender- and age-appropriate); the persona IS the narrator and the characters ARE their own people. EVERY dialogue segment MUST carry \"voice\":\"<CAST voice>\" (REQUIRED - never omitted); narration segments keep `recommendedVoice`. The SAME character keeps the SAME voice on every line of the page (and from page to page).\n")
                .append("   4.8.3 PLAYS & MULTI-CHARACTER DIALOGUE - REQUIRED OUTPUT EXAMPLE (imitate this exactly): printed play text «Липочка. Сейчас, сейчас, маменька! Аграфена Кондратьевна. Что ты, что ты, негодная!» MUST become TWO segments: {\"text\":\"Сейчас, сейчас, маменька!\",\"voice\":\"ru-RU-SvetlanaNeural\",\"voiceFilter\":{\"pitch\":1.10,\"rate\":1.03,\"formantScale\":1.07},\"hl\":[\"Липочка. Сейчас, сейчас,\",\"маменька!\"],\"map\":[[\"Липочка. Сейчас, сейчас\",\"Сейчас, сейчас\"]]} and {\"text\":\"Что ты, что ты, негодная!\",\"voice\":\"en-US-EmmaMultilingualNeural\",\"voiceFilter\":{\"pitch\":0.92,\"rate\":0.97,\"formantScale\":0.94},\"hl\":[\"Аграфена Кондратьевна. Что ты,\",\"негодная!\"],\"map\":[[\"Аграфена Кондратьевна. Что ты\",\"Что ты\"]]} - the names «Липочка» and «Аграфена Кондратьевна» are NEVER spoken and the two women speak with DIFFERENT voices AND DIFFERENT timbres. When a play has MORE characters than CAST voices, give the extra characters distinct per-segment `voiceFilter` timbres (pitch 0.90..1.14, formantScale 0.92..1.10, rate 0.90..1.08) on a CAST voice so every character sounds different. Stage directions in brackets/parentheses («(Липочка вбегает.)») are spoken by the narrator voice (or omitted) - never by a character voice.\n");
        return sb.toString();
    }

    static String buildGemmaRequestJson(
            byte[] pageJpegBytes,
            String rawText,
            List<AnchorBlock> anchorBlocks,
            String configuredVoice,
            String customPrompt,
            String previousPageSpokenSummary) {
        try {
            final boolean hasCustomPrompt = customPrompt != null && !customPrompt.trim().isEmpty();
            final boolean hasImage = pageJpegBytes != null && pageJpegBytes.length > 0;
            String prompt = buildGemmaPromptText(
                    hasImage, rawText, anchorBlocks, configuredVoice, customPrompt, previousPageSpokenSummary);

            JSONArray parts = new JSONArray();
            if (hasImage) {
                String b64 = encodeBase64NoWrap(pageJpegBytes);
                if (!b64.isEmpty()) {
                    JSONObject inlineData = new JSONObject();
                    inlineData.put("mimeType", "image/jpeg");
                    inlineData.put("data", b64);
                    parts.put(new JSONObject().put("inlineData", inlineData));
                }
            }
            parts.put(new JSONObject().put("text", prompt));

            JSONObject content = new JSONObject();
            content.put("role", "user");
            content.put("parts", parts);

            JSONObject genCfg = new JSONObject();
            genCfg.put("temperature", hasCustomPrompt ? tuningCustomTemperature : tuningTemperature);
            genCfg.put("responseMimeType", "application/json");
            // Site tuning ladder: minimal|low|medium|high add thinkingConfig.thinkingLevel;
            // "full" omits it entirely (the pre-GLM quality reader 0880170 behaviour).
            JSONObject thinkCfg = thinkingConfigForLevel(tuningThinkingLevel);
            if (thinkCfg != null) {
                genCfg.put("thinkingConfig", thinkCfg);
            }

            JSONObject root = new JSONObject();
            root.put("contents", new JSONArray().put(content));
            if (hasCustomPrompt) {
                JSONObject sysInst = new JSONObject();
                sysInst.put("parts", new JSONArray().put(new JSONObject()
                        .put("text", buildAbsoluteCommandBlock(customPrompt))));
                root.put("systemInstruction", sysInst);
            }
            root.put("generationConfig", genCfg);
            return root.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static PageResult parseGeminiResponse(String responseBody) {
        return parseGeminiResponse(responseBody, "", "", Collections.<String, RectF>emptyMap(), null, true, false);
    }

    static PageResult parseGeminiResponse(String responseBody, String customPrompt) {
        return parseGeminiResponse(responseBody, customPrompt, "", Collections.<String, RectF>emptyMap(), null, true, false);
    }

    static PageResult parseGeminiResponse(
            String responseBody,
            String customPrompt,
            Map<String, RectF> anchorMap,
            boolean visionUsed) {
        return parseGeminiResponse(responseBody, customPrompt, "", anchorMap, null, visionUsed, false);
    }

    static PageResult parseGeminiResponse(
            String responseBody,
            String customPrompt,
            String rawPageText,
            Map<String, RectF> anchorMap,
            List<AnchorBlock> anchorBlocks,
            boolean visionUsed,
            boolean forceGlmMode) {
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
                return parseJsonRootObject(jsonText, customPrompt, rawPageText, anchorMap, anchorBlocks, visionUsed, true);
            }

            // 2. Google v1beta format (Gemma 4 26B / 31B): candidates[0].content.parts
            JSONArray candidates = root.optJSONArray("candidates");
            if (candidates == null || candidates.length() == 0) {
                return null;
            }
            JSONObject first = candidates.optJSONObject(0);
            if (first == null) {
                return null;
            }
            JSONObject content = first.optJSONObject("content");
            if (content == null) {
                return null;
            }
            JSONArray parts = content.optJSONArray("parts");
            if (parts == null || parts.length() == 0) {
                return null;
            }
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
            return parseJsonRootObject(jsonText, customPrompt, rawPageText, anchorMap, anchorBlocks, visionUsed, forceGlmMode);
        } catch (Throwable t) {
            safeLogE(t);
            return null;
        }
    }

    static PageResult parseJsonRootObject(String jsonText, String customPrompt) {
        return parseJsonRootObject(jsonText, customPrompt, "", Collections.<String, RectF>emptyMap(), null, true, false);
    }

    static PageResult parseJsonRootObject(
            String jsonText,
            String customPrompt,
            Map<String, RectF> anchorMap,
            boolean visionUsed) {
        return parseJsonRootObject(jsonText, customPrompt, "", anchorMap, null, visionUsed, false);
    }

    static PageResult parseJsonRootObject(
            String jsonText,
            String customPrompt,
            String rawPageText,
            Map<String, RectF> anchorMap,
            List<AnchorBlock> anchorBlocks,
            boolean visionUsed,
            boolean glmMode) {
        try {
            if (jsonText == null || jsonText.isEmpty()) {
                return null;
            }
            JSONObject obj;
            try {
                obj = new JSONObject(jsonText);
            } catch (Throwable parseErr) {
                obj = new JSONObject(healMalformedModelJson(jsonText));
            }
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
            Set<String> lockedPlainAnchorIds = new HashSet<String>();
            if (segArr != null) {
                for (int i = 0; i < segArr.length(); i++) {
                    JSONObject s = segArr.optJSONObject(i);
                    if (s == null) continue;
                    String sourceText = s.optString("text", "").trim();
                    String text = expandResidualMathAndUnitsForTts(sourceText, lang);
                    if (text.isEmpty()) continue;
                    String kind = s.optString("kind", "text").trim().toLowerCase(Locale.US);
                    boolean isVisual = "visual".equals(kind) || "image".equals(kind) || "figure".equals(kind);
                    RectF rect = resolveSegmentBox(s, isVisual, visionUsed, anchorMap, anchorBlocks, glmMode);
                    String segMusic = NarratorMusicCatalog.normalizeTrackId(s.optString("bgMusic", ""));
                    double rawSegVol = s.optDouble("bgVolume", -1.0);
                    float segVol = rawSegVol < 0.0 ? -1f : NarratorMusicCatalog.clampCueVolume(rawSegVol, pageBgVolume);
                    String segVoice = s.optString("voice", "").trim();
                    VoiceFilterEngine.Params segVf = VoiceFilterEngine.Params.fromJson(s.optJSONObject("voiceFilter"));
                    if (pageBgMusic.isEmpty() && !segMusic.isEmpty()) {
                        pageBgMusic = segMusic;
                    }
                    Segment initial = new Segment(isVisual, text, sourceText, rect, segMusic, segVol, segVoice, segVf,
                            Segment.parseHlAnchors(s.optJSONArray("hl")),
                            Segment.parsePhraseMap(s.optJSONArray("map")));
                    if (glmMode) {
                        segments.addAll(repairGlmSegmentIfNeeded(
                                s, initial, anchorBlocks, customPrompt, rawPageText, lockedPlainAnchorIds));
                    } else {
                        segments.add(initial);
                    }
                }
            }
            segments = deduplicateAdjacentCaptionSegments(segments);
            if (!segments.isEmpty() && !pageBgMusic.isEmpty() && segments.get(0).bgMusic.isEmpty()) {
                Segment firstSeg = segments.get(0);
                segments.set(0, new Segment(
                        firstSeg.isVisual,
                        firstSeg.text,
                        firstSeg.sourceText,
                        firstSeg.box,
                        pageBgMusic,
                        firstSeg.bgVolume >= 0f ? firstSeg.bgVolume : pageBgVolume,
                        firstSeg.voice,
                        firstSeg.voiceFilter,
                        firstSeg.hlAnchors,
                        firstSeg.hlMap));
            }
            segments = applyDialogueCastIfNeeded(segments, buildDialogueCastFromPageText(rawPageText));
            return new PageResult(lang, voice, filterParams, pageBgMusic, pageBgVolume, segments);
        } catch (Throwable t) {
            safeLogE(t);
            return null;
        }
    }


    // ==================== DIALOGUE CAST FALLBACK (2026-12-24) ====================
    //
    // Deterministic safety net for drama/dialogue pages. The prompt rules (4.8 / 4.8.1-4.8.3) teach
    // the model to stop speaking the speaker names («Липочка.», «Аграфена Кондратьевна.») and to give
    // every character their own voice - but when the model STILL returns a play line with the speaker
    // label inside the spoken text (e.g. "Липочка. Сейчас, сейчас, маменька!" with no "voice"), this
    // fallback fixes the segment itself: it splits the line at each known speaker label of the printed
    // page, removes the label from the spoken words, and assigns every character a stable distinct
    // Edge Neural voice + timbre. Everything is derived from the printed page text and the speaker
    // name only, so the SAME character keeps the SAME voice on every line and page of the book.

    /** Edge Neural female voices used by the deterministic dialogue cast fallback. */
    private static final String[] CAST_FEMALE_VOICES = {
            "ru-RU-SvetlanaNeural",
            "en-US-EmmaMultilingualNeural",
            "de-DE-SeraphinaMultilingualNeural",
    };
    /** Edge Neural male voices used by the deterministic dialogue cast fallback. */
    private static final String[] CAST_MALE_VOICES = {
            "ru-RU-DmitryNeural",
            "en-US-AndrewMultilingualNeural",
            "de-DE-FlorianMultilingualNeural",
            "en-US-BrianMultilingualNeural",
            "en-GB-RyanNeural",
    };
    /** Male Russian/Ukrainian/Belarusian given names that end in -а/-я and would fool the suffix test. */
    private static final java.util.Set<String> CAST_MALE_NAME_EXCEPTIONS = new HashSet<String>(java.util.Arrays.asList(
            "никита", "илья", "кузьма", "фома", "савва", "лука", "миша", "ваня", "петя", "коля",
            "дима", "вася", "женя", "сережа", "серёжа", "боря", "гриша", "юра", "федя", "степа",
            "стёпа", "витя", "вова", "гоша", "даня", "саша", "паша", "рома", "толя",
            // Russian masculine nouns / titles ending in -а / -я must never get a female voice
            "князь", "судья", "староста", "слуга", "воевода", "батюшка", "владыка", "дядя",
            "мужчина", "юноша", "дедушка", "папа", "господин", "сударь", "пан", "герр"));
    /** Common English female given names (the Cyrillic -а/-я ending covers ru/uk/by names). */
    private static final java.util.Set<String> CAST_FEMALE_NAME_HINTS = new HashSet<String>(java.util.Arrays.asList(
            "mary", "anna", "anne", "sarah", "elizabeth", "jane", "emma", "kate", "alice", "margaret",
            "susan", "lisa", "helen", "nina", "vera", "daria", "sophia", "sophie", "martha", "clara",
            "julia", "charlotte", "olivia", "emilia", "natalie", "nadine", "rose", "rachel", "rebecca",
            "sofia", "victoria", "veronica", "polina", "galina", "irina", "larisa", "lyudmila", "valentina",
            // female titles / nouns of address in plays (they never end in -а/-я)
            "lady", "miss", "mrs", "ms", "madam", "madame", "dame", "queen", "princess", "duchess",
            "countess", "mistress", "frau", "fräulein", "senora", "signora", "миссис", "мисс",
            "мадам", "мадмуазель", "фрау", "леди", "королева", "княгиня", "графиня", "богиня"));

    /**
     * A play/dialogue speaker label in flat page text: «Липочка. Сейчас…», «Аграфена Кондратьевна. Что…»,
     * «ГОРОДНИЧИЙ: …», «LADY MACBETH. …». Anchored to the start of the text or to sentence-ending
     * punctuation so ordinary mid-sentence words are never mistaken for a speaker name.
     */
    private static final java.util.regex.Pattern SPEAKER_LABEL_PATTERN = java.util.regex.Pattern.compile(
            "(?:^|(?<=[.!?…»\"]))\\s*([А-ЯЁA-Z][\\wа-яёА-ЯЁA-Za-z'’\\-]{1,}(?:\\s+[А-ЯЁA-Z][\\wа-яёА-ЯЁA-Za-z'’\\-]{1,}){0,2})[.:]\\s+(?=[А-ЯЁA-Z«\"—0-9])");

    /** Known speakers of one printed page, each with a stable voice + timbre. */
    static final class DialogueCast {
        /** speaker name (as printed) -> Edge Neural voice id */
        final Map<String, String> nameToVoice = new HashMap<String, String>();
        /** speaker name (as printed) -> distinct timbre (Pitch/rate/formant variation) */
        final Map<String, VoiceFilterEngine.Params> nameToFilter = new HashMap<String, VoiceFilterEngine.Params>();
        /** known label pattern built from the detected names (null when not a dialogue page) */
        final java.util.regex.Pattern knownLabelPattern;

        DialogueCast(java.util.List<String> names) {
            // Assign voices in first-appearance order and RESOLVE COLLISIONS inside this page:
            // two different characters must never share one base voice when the pool still has a
            // free voice (2026-12-24: Липочка and Аграфена Кондратьевна both hashed to the same
            // voice - the listener heard no voice change between the two women). Characters with
            // the same voice on purpose (pool exhausted) still differ by their own voiceFilter
            // timbre from castFilterFor().
            java.util.Set<String> usedVoices = new HashSet<String>();
            for (int i = 0; i < names.size(); i++) {
                String n = names.get(i);
                if (nameToVoice.containsKey(n)) {
                    continue;
                }
                String voice = castVoiceFor(n);
                if (usedVoices.contains(voice)) {
                    String[] pool = isLikelyFemaleName(normalizeSpeakerName(n).toLowerCase(Locale.US))
                            ? CAST_FEMALE_VOICES : CAST_MALE_VOICES;
                    int start = -1;
                    for (int k = 0; k < pool.length; k++) {
                        if (pool[k].equals(voice)) { start = k; break; }
                    }
                    for (int k = 1; k <= pool.length && start >= 0; k++) {
                        String cand = pool[(start + k) % pool.length];
                        if (!usedVoices.contains(cand)) {
                            voice = cand;
                            break;
                        }
                    }
                }
                usedVoices.add(voice);
                nameToVoice.put(n, voice);
                nameToFilter.put(n, castFilterFor(n));
            }
            knownLabelPattern = names.isEmpty() ? null : buildKnownLabelPattern(names);
        }

        boolean isDialoguePage() {
            return knownLabelPattern != null && nameToVoice.size() >= 2;
        }
    }

    /** Builds the page's dialogue cast from the printed page text, or null when it is not dialogue. */
    static DialogueCast buildDialogueCastFromPageText(String rawPageText) {
        if (rawPageText == null || rawPageText.trim().length() < 12) {
            return null;
        }
        try {
            // Pause markers can sit where a sentence ends - treat them as sentence breaks so a label
            // right after «ttsPAUSE» is still recognized as a speaker change.
            String flat = rawPageText.replace("ttsPAUSE", ". ");
            java.util.regex.Matcher m = SPEAKER_LABEL_PATTERN.matcher(flat);
            java.util.LinkedHashMap<String, Integer> counts = new java.util.LinkedHashMap<String, Integer>();
            int total = 0;
            int maxOneName = 0;
            while (m.find()) {
                String name = normalizeSpeakerName(m.group(1));
                if (name.isEmpty()) continue;
                Integer c = counts.get(name);
                int nc = (c == null ? 0 : c) + 1;
                counts.put(name, nc);
                total++;
                if (nc > maxOneName) maxOneName = nc;
            }
            if (counts.size() < 2 || total < 3) {
                return null; // ordinary prose page - the model prompt rules handle its own dialogue
            }
            java.util.List<String> names = new ArrayList<String>(counts.keySet());
            return new DialogueCast(names);
        } catch (Throwable t) {
            safeLogE(t);
            return null;
        }
    }

    /** Strips and collapses whitespace so «Аграфена  Кондратьевна» and «Аграфена Кондратьевна» match. */
    static String normalizeSpeakerName(String name) {
        if (name == null) return "";
        return name.trim().replaceAll("\\s+", " ");
    }

    /** Deterministic stable voice for a character name - identical on every line and every page. */
    static String castVoiceFor(String name) {
        String key = normalizeSpeakerName(name).toLowerCase(Locale.US);
        String[] pool = isLikelyFemaleName(key) ? CAST_FEMALE_VOICES : CAST_MALE_VOICES;
        int h = key.hashCode();
        if (h == Integer.MIN_VALUE) h = 0;
        return pool[Math.abs(h) % pool.length];
    }

    /** Deterministic distinct timbre per character so same-pool voices still sound different. */
    static VoiceFilterEngine.Params castFilterFor(String name) {
        String key = normalizeSpeakerName(name).toLowerCase(Locale.US);
        int h = Math.abs(key.hashCode());
        float pitch = 0.90f + (h % 11) * 0.022f;          // 0.90 .. 1.12
        float formant = 0.92f + ((h / 11) % 9) * 0.02f;  // 0.92 .. 1.08
        float rate = 0.94f + ((h / 99) % 6) * 0.02f;     // 0.94 .. 1.04
        return new VoiceFilterEngine.Params(pitch, rate, formant,
                0f, 0f, 0f, 0f, 0f, 0f, 0f, 5.1f, 0f, "Cast:" + key);
    }

    /** Name-based gender heuristic for the fallback cast (the model path judges gender properly). */
    static boolean isLikelyFemaleName(String lowerName) {
        if (lowerName == null || lowerName.isEmpty()) return false;
        String first = lowerName.trim().split("\\s+")[0];
        if (CAST_MALE_NAME_EXCEPTIONS.contains(first)) return false;
        if (CAST_FEMALE_NAME_HINTS.contains(first)) return true;
        // Russian/Ukrainian/Belarusian female given names end in -а / -я (Липочка, Аграфена, Марья).
        return first.endsWith("а") || first.endsWith("я");
    }

    /** Regex that matches any KNOWN speaker label of this page at a sentence boundary. */
    private static java.util.regex.Pattern buildKnownLabelPattern(java.util.List<String> names) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("(?:^|(?<=[.!?…»\"]))\\s*(");
        java.util.List<String> sorted = new ArrayList<String>(names);
        Collections.sort(sorted, new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                return b.length() - a.length(); // longest names first: «Аграфена Кондратьевна» > «Аграфена»
            }
        });
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) sb.append('|');
            sb.append(java.util.regex.Pattern.quote(sorted.get(i)));
        }
        sb.append(")[.:]\\s+(?=[А-ЯЁA-Z«\"—0-9])");
        return java.util.regex.Pattern.compile(sb.toString());
    }

    /**
     * Applies the deterministic dialogue cast to parsed model segments: every non-visual text segment
     * that still speaks a KNOWN speaker label («Липочка. Сейчас, сейчас…») is split at the labels,
     * the labels are removed from the spoken words and every part gets its character's own voice.
     * Segments without known labels pass through untouched, so a model that already obeyed rules
     * 4.8/4.8.1-4.8.3 keeps full control of its own voices.
     */
    static List<Segment> applyDialogueCastIfNeeded(List<Segment> segments, DialogueCast cast) {
        if (cast == null || !cast.isDialoguePage() || segments == null || segments.isEmpty()) {
            return segments;
        }
        boolean changed = false;
        List<Segment> out = new ArrayList<Segment>(segments.size());
        for (int i = 0; i < segments.size(); i++) {
            Segment seg = segments.get(i);
            if (seg == null || seg.isVisual || seg.text == null || seg.text.trim().isEmpty()) {
                out.add(seg);
                continue;
            }
            List<Segment> split = splitSegmentAtSpeakerLabels(seg, cast);
            if (split.size() != 1 || split.get(0) != seg) {
                changed = true;
            }
            out.addAll(split);
        }
        return changed ? out : segments;
    }

    /** Splits ONE segment at every known speaker label inside its spoken text. */
    static List<Segment> splitSegmentAtSpeakerLabels(Segment seg, DialogueCast cast) {
        List<Segment> out = new ArrayList<Segment>();
        if (seg == null || seg.isVisual || seg.text == null || seg.text.trim().isEmpty()
                || cast == null || !cast.isDialoguePage()) {
            out.add(seg);
            return out;
        }
        try {
            java.util.regex.Matcher m = cast.knownLabelPattern.matcher(seg.text);
            List<Integer> nameStarts = new ArrayList<Integer>();
            List<Integer> labelEnds = new ArrayList<Integer>();
            List<String> labelNames = new ArrayList<String>();
            while (m.find()) {
                nameStarts.add(m.start(1));
                labelEnds.add(m.end());
                labelNames.add(m.group(1));
            }
            if (nameStarts.isEmpty()) {
                out.add(seg);
                return out;
            }
            boolean firstPart = true;
            // 1) leading narration before the first label keeps the original (narrator) voice
            int narrationEnd = nameStarts.get(0);
            String narration = seg.text.substring(0, narrationEnd).trim();
            if (!narration.isEmpty()) {
                String[] words = narration.split("\\s+");
                String firstAnchor = joinWords(words, 0, Math.min(3, words.length));
                String lastAnchor = joinWords(words, Math.max(0, words.length - 3), words.length);
                out.add(new Segment(false, narration, narration, seg.box,
                        firstPart ? seg.bgMusic : "", firstPart ? seg.bgVolume : -1f,
                        seg.voice, seg.voiceFilter,
                        new String[]{firstAnchor, lastAnchor}, null));
                firstPart = false;
            }
            // 2) every labelled turn becomes its own segment: the name is dropped from the spoken
            //    words, the character's own voice + timbre is applied, and the printed label stays
            //    inside the first `hl` anchor + the `map` pair so the word highlight still aligns.
            for (int i = 0; i < nameStarts.size(); i++) {
                int spokenStart = labelEnds.get(i);
                int spokenEnd = (i + 1 < nameStarts.size()) ? nameStarts.get(i + 1) : seg.text.length();
                String spoken = seg.text.substring(spokenStart, spokenEnd).trim();
                if (spoken.isEmpty()) continue;
                String labelName = labelNames.get(i);
                String printedLabel = seg.text.substring(nameStarts.get(i), labelEnds.get(i)).trim();
                String[] spokenWords = spoken.split("\\s+");
                String[] printedWords = (printedLabel + " " + spoken).trim().split("\\s+");
                String firstAnchor = joinWords(printedWords, 0, Math.min(4, printedWords.length));
                String lastAnchor = joinWords(spokenWords, Math.max(0, spokenWords.length - 3), spokenWords.length);
                String mapPrinted = joinWords(printedWords, 0, Math.min(3, printedWords.length));
                String mapSpoken = joinWords(spokenWords, 0, Math.min(2, spokenWords.length));
                String[][] map = (!mapSpoken.isEmpty() && !mapPrinted.isEmpty()
                        && !mapPrinted.equals(mapSpoken))
                        ? new String[][]{{mapPrinted, mapSpoken}}
                        : null;
                // use the collision-resolved voice from the page's cast (two characters must never
                // share one base voice while the pool still has a free one), hash-derived only when
                // the label is unknown to the cast
                String resolvedVoice = cast.nameToVoice.containsKey(labelName)
                        ? cast.nameToVoice.get(labelName) : castVoiceFor(labelName);
                VoiceFilterEngine.Params resolvedFilter = cast.nameToFilter.containsKey(labelName)
                        ? cast.nameToFilter.get(labelName) : castFilterFor(labelName);
                out.add(new Segment(false, spoken, spoken, seg.box,
                        firstPart ? seg.bgMusic : "", firstPart ? seg.bgVolume : -1f,
                        resolvedVoice, resolvedFilter,
                        new String[]{firstAnchor, lastAnchor}, map));
                firstPart = false;
            }
            if (out.isEmpty()) {
                out.add(seg);
            }
            return out;
        } catch (Throwable t) {
            safeLogE(t);
            out.clear();
            out.add(seg);
            return out;
        }
    }

    /** Joins words[from..to) with single spaces. */
    private static String joinWords(String[] words, int from, int to) {
        if (words == null || words.length == 0 || from >= to) return "";
        StringBuilder sb = new StringBuilder(64);
        for (int i = Math.max(0, from); i < Math.min(to, words.length); i++) {
            if (i > Math.max(0, from)) sb.append(' ');
            sb.append(words[i]);
        }
        return sb.toString().trim();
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
        return "рисунок".equals(w) || "рисунке".equals(w) || "схема".equals(w)
                || "таблица".equals(w) || "иллюстрация".equals(w) || "фото".equals(w)
                || "figure".equals(w) || "diagram".equals(w) || "table".equals(w)
                || "chart".equals(w) || "photo".equals(w) || "plate".equals(w)
                || "shown".equals(w) || "shows".equals(w) || "изображен".equals(w)
                || "показан".equals(w) || "показана".equals(w) || "показано".equals(w);
    }

    static RectF parseBoxYXYX(JSONArray arr) {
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

    static RectF parseBoxXYXY(JSONArray arr) {
        if (arr == null || arr.length() < 4) {
            return null;
        }
        float xmin = clamp01((float) arr.optDouble(0, 0) / 1000f);
        float ymin = clamp01((float) arr.optDouble(1, 0) / 1000f);
        float xmax = clamp01((float) arr.optDouble(2, 0) / 1000f);
        float ymax = clamp01((float) arr.optDouble(3, 0) / 1000f);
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

    /**
     * Determines whether the `"` at `quoteIdx` inside a JSON string is a genuine JSON closing quote
     * (followed by `:`, `}`, `]`, or `,` before another JSON key/element) vs an unescaped inner quote
     * emitted inside prose/formula speech (e.g. `"по формуле "Е равно эм це квадрат"."`).
     */
    static boolean isGenuineJsonClosingQuote(CharSequence s, int quoteIdx, int limit) {
        int k = quoteIdx + 1;
        while (k < limit && Character.isWhitespace(s.charAt(k))) {
            k++;
        }
        if (k >= limit) {
            return true;
        }
        char next = s.charAt(k);
        if (next == ':' || next == '}' || next == ']') {
            return true;
        }
        if (next == ',') {
            int m = k + 1;
            while (m < limit && Character.isWhitespace(s.charAt(m))) {
                m++;
            }
            if (m >= limit) {
                return true;
            }
            char afterComma = s.charAt(m);
            // In our JSON schema, a comma after a string value is followed by `"key"`, `{`, `}`, `]`, digit, `-`, `t`, `f`, `n`
            return afterComma == '"' || afterComma == '{' || afterComma == '}' || afterComma == ']'
                    || afterComma == '[' || afterComma == '-' || Character.isDigit(afterComma);
        }
        return false;
    }

    /**
     * Repairs common LLM JSON formatting glitches (unescaped inner double quotes inside `"text"`
     * values, raw control newlines inside strings, and trailing commas before `}` or `]`).
     */
    static String healMalformedModelJson(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        int len = raw.length();
        StringBuilder sb = new StringBuilder(len + 16);
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (inString) {
                if (escaped) {
                    sb.append(c);
                    escaped = false;
                } else if (c == '\\') {
                    sb.append(c);
                    escaped = true;
                } else if (c == '\n') {
                    sb.append("\\n");
                } else if (c == '\r') {
                    // skip raw CR inside string
                } else if (c == '"') {
                    if (isGenuineJsonClosingQuote(raw, i, len)) {
                        sb.append('"');
                        inString = false;
                    } else {
                        sb.append("\\\"");
                    }
                } else {
                    sb.append(c);
                }
            } else {
                if (c == '"') {
                    sb.append('"');
                    inString = true;
                } else if (c == ',') {
                    int m = i + 1;
                    while (m < len && Character.isWhitespace(raw.charAt(m))) {
                        m++;
                    }
                    if (m < len && (raw.charAt(m) == '}' || raw.charAt(m) == ']')) {
                        // Drop trailing comma before `}` or `]`
                        continue;
                    }
                    sb.append(',');
                } else {
                    sb.append(c);
                }
            }
        }
        return sb.toString();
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
