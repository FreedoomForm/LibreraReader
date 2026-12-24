package com.foobnix.tts;

import com.foobnix.android.utils.LOG;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

public final class EdgeTtsClient {

    public static final String TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4";
    public static final String WSS_URL = "wss://api.msedgeservices.com/tts/cognitiveservices/websocket/v1";
    public static final String WSS_FALLBACK_URL = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1";
    public static final String VOICES_URL = "https://speech.platform.bing.com/consumer/speech/synthesize/readaloud/voices/list";
    public static final String HEAD_URL = "https://api.msedgeservices.com/";
    public static final String HEAD_FALLBACK_URL = "https://speech.platform.bing.com/";
    public static final String VERSION_MS_GEC = "1-143.0.3650.75";
    public static final String OUTPUT_FORMAT = "audio-24khz-48kbitrate-mono-mp3";
    public static final String ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold";
    public static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0";

    private static final Pattern PATH_PATTERN = Pattern.compile("Path:([^\\r\\n]*)", Pattern.CASE_INSENSITIVE);
    private static final long WIN_EPOCH_SEC = 11644473600L;
    private static final SecureRandom RANDOM = new SecureRandom();

    private static volatile long clockOffsetMs = 0L;
    private static volatile List<EdgeVoice> cachedVoices = null;
    private static volatile long cachedVoicesExpiryMs = 0L;

    private static final OkHttpClient WS_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build();

    private static final OkHttpClient HTTP_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build();

    public interface CancelCheck {
        boolean isCancelled();
    }

    public static final class WordBoundary {
        public final long offsetMs;
        public final long durationMs;
        public final String text;

        public WordBoundary(long offsetMs, long durationMs, String text) {
            this.offsetMs = offsetMs;
            this.durationMs = durationMs;
            this.text = text;
        }
    }

    public static final class SynthesisResult {
        public final File audioFile;
        public final List<WordBoundary> wordBoundaries;

        public SynthesisResult(File audioFile, List<WordBoundary> wordBoundaries) {
            this.audioFile = audioFile;
            this.wordBoundaries = wordBoundaries;
        }
    }

    public static final class EdgeVoice {
        public final String shortName;
        public final String locale;
        public final String gender;
        public final String friendlyName;

        public EdgeVoice(String shortName, String locale, String gender, String friendlyName) {
            this.shortName = shortName;
            this.locale = locale;
            this.gender = gender;
            this.friendlyName = friendlyName;
        }
    }

    private EdgeTtsClient() {
    }

    public static String generateSecMsGec(long nowMs) {
        try {
            long ticks = (nowMs / 1000L) + WIN_EPOCH_SEC;
            long rounded = ticks - (ticks % 300L);
            long windowsTicks = rounded * 10_000_000L;
            String raw = windowsTicks + TRUSTED_CLIENT_TOKEN;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02X", b & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String randomHex32Upper() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02X", b & 0xFF));
        }
        return sb.toString();
    }

    private static String randomHex32Lower() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }

    private static String nowTimestamp() {
        SimpleDateFormat fmt = new SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date(System.currentTimeMillis() + clockOffsetMs));
    }

    private static boolean refreshClockOffset() {
        String[] urls = new String[]{HEAD_URL, HEAD_FALLBACK_URL};
        for (String headUrl : urls) {
            try {
                Request req = new Request.Builder()
                        .url(headUrl)
                        .head()
                        .header("User-Agent", USER_AGENT)
                        .build();
                try (Response resp = HTTP_CLIENT.newCall(req).execute()) {
                    String dateStr = resp.header("Date");
                    if (dateStr != null) {
                        SimpleDateFormat rfc1123 = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
                        Date serverDate = rfc1123.parse(dateStr);
                        if (serverDate != null) {
                            clockOffsetMs = serverDate.getTime() - System.currentTimeMillis();
                            return true;
                        }
                    }
                }
            } catch (Throwable t) {
                LOG.e(t);
            }
        }
        return false;
    }

    public static SynthesisResult synthesize(
            final String text,
            final String voiceName,
            final float speed,
            final float pitch,
            final File outFile,
            final CancelCheck cancel) throws IOException {
        return synthesize(text, voiceName, speed, pitch, outFile, false, cancel);
    }

    public static SynthesisResult synthesize(
            final String text,
            final String voiceName,
            final float speed,
            final float pitch,
            final File outFile,
            final boolean bypassDiskCache,
            final CancelCheck cancel) throws IOException {
        return synthesize(text, voiceName, "", speed, pitch, outFile, bypassDiskCache, cancel);
    }

    public static SynthesisResult synthesize(
            String text,
            final String voiceName,
            final String languageCode,
            final float speed,
            final float pitch,
            final File outFile,
            final boolean bypassDiskCache,
            final CancelCheck cancel) throws IOException {
        if (text == null || text.trim().isEmpty()) {
            throw new IOException("Empty text for Edge TTS");
        }
        if (cancel != null && cancel.isCancelled()) {
            throw new IOException("Cancelled");
        }
        // The Uzbek neural voices (uz-UZ-...) are trained on the Latin script:
        // transliterate Uzbek Cyrillic before synthesis so the pronunciation is
        // right. The mapping is letter-by-letter, so the word count - and with
        // it the word-boundary sync - stays unchanged.
        if (wantsUzbekLatin(voiceName, languageCode, text)) {
            text = UzbekTranslit.cyrillicToLatin(text);
        }
        final String resolvedLang = resolveSsmlXmlLang(voiceName, languageCode, text);
        final String primaryCacheKey = TtsPageDiskCache.buildEdgeAudioKey(
                text + "|lang=" + resolvedLang, voiceName, speed, pitch);
        if (!bypassDiskCache) {
            SynthesisResult cached = TtsPageDiskCache.getEdgeAudio(primaryCacheKey, outFile);
            if (cached != null) {
                LOG.d("EdgeTtsClient disk cache HIT", primaryCacheKey);
                return cached;
            }
        } else {
            TtsPageDiskCache.invalidateAudioEntry(primaryCacheKey);
        }

        int attempt = 0;
        while (true) {
            if (cancel != null && cancel.isCancelled()) {
                throw new IOException("Cancelled");
            }
            attempt++;
            boolean useFallbackEndpoint = (attempt % 2 == 0);
            // If a customized/recommended voice keeps failing repeatedly, fall back to a reliable default voice
            String attemptVoice = voiceName;
            if (attempt >= 4 && (attempt % 3 == 1)) {
                String fallbackLang = (languageCode != null && !languageCode.trim().isEmpty())
                        ? languageCode : detectLanguageFromText(text);
                attemptVoice = resolveVoice("", fallbackLang, "", text);
            }
            try {
                return synthesizeOnce(
                        text, attemptVoice, resolvedLang, speed, pitch, outFile,
                        useFallbackEndpoint, primaryCacheKey, cancel);
            } catch (HandshakeRetryException retryEx) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new IOException("Cancelled");
                }
                LOG.d("EdgeTtsClient handshake error on attempt", attempt, retryEx.getMessage());
                refreshClockOffset();
            } catch (IOException ioe) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new IOException("Cancelled");
                }
                if ("Cancelled".equals(ioe.getMessage())) {
                    throw ioe;
                }
                LOG.d("EdgeTtsClient retryable error on attempt", attempt, ioe.getMessage());
                if (attempt % 3 == 0) {
                    refreshClockOffset();
                }
            } catch (Throwable t) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new IOException("Cancelled");
                }
                LOG.e(t);
            }

            // Exponential backoff capped at 8s, sliced into 150ms checks so Pause/Stop reacts immediately
            long delayMs = Math.min(8_000L, 1_000L * (1L << Math.min(attempt - 1, 3)));
            long end = System.currentTimeMillis() + delayMs;
            while (System.currentTimeMillis() < end) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new IOException("Cancelled");
                }
                try {
                    Thread.sleep(150);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Cancelled", ie);
                }
            }
        }
    }

    private static final class HandshakeRetryException extends IOException {
        HandshakeRetryException(String msg, Throwable cause) {
            super(msg, cause);
        }
    }

    // =====================================================================
    // Persistent Warm WebSocket Connection Pool (0ms TLS/WSS Handshake Reuse)
    // =====================================================================
    private static final int MAX_IDLE_POOL_SIZE = 6;
    private static final long IDLE_SOCKET_TTL_MS = 42_000L;
    private static final int MAX_TURNS_PER_SOCKET = 24;

    private static final java.util.concurrent.ConcurrentLinkedDeque<PooledEdgeSocket> IDLE_SOCKET_POOL =
            new java.util.concurrent.ConcurrentLinkedDeque<PooledEdgeSocket>();
    private static final java.util.concurrent.atomic.AtomicInteger PREWARM_IN_FLIGHT =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.ExecutorService PREWARM_EXEC =
            java.util.concurrent.Executors.newCachedThreadPool(new java.util.concurrent.ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "edge-ws-prewarm");
                    t.setDaemon(true);
                    return t;
                }
            });

    private static final class ActiveWsTurn {
        final String requestId;
        final CancelCheck cancel;
        final ByteArrayOutputStream audioOut = new ByteArrayOutputStream(32768);
        final List<WordBoundary> boundaries = Collections.synchronizedList(new ArrayList<WordBoundary>());
        final CountDownLatch doneLatch = new CountDownLatch(1);
        final AtomicReference<Throwable> failureRef = new AtomicReference<Throwable>();
        final java.util.concurrent.atomic.AtomicLong lastActivityMs =
                new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
        volatile boolean turnEnded = false;

        ActiveWsTurn(String requestId, CancelCheck cancel) {
            this.requestId = requestId;
            this.cancel = cancel;
        }
    }

    private static final class PooledEdgeSocket {
        final boolean fallbackEndpoint;
        final CountDownLatch openLatch = new CountDownLatch(1);
        final AtomicReference<Throwable> openErrorRef = new AtomicReference<Throwable>();
        volatile WebSocket ws;
        volatile ActiveWsTurn currentTurn;
        volatile boolean open = false;
        volatile boolean closed = false;
        volatile long lastUsedAtMs = System.currentTimeMillis();
        int completedTurns = 0;

        PooledEdgeSocket(boolean fallbackEndpoint) {
            this.fallbackEndpoint = fallbackEndpoint;
        }

        boolean isHealthyForReuse(boolean wantFallback, long nowMs) {
            return open && !closed && ws != null
                    && fallbackEndpoint == wantFallback
                    && completedTurns < MAX_TURNS_PER_SOCKET
                    && (nowMs - lastUsedAtMs) < IDLE_SOCKET_TTL_MS;
        }

        void closeQuietly() {
            closed = true;
            open = false;
            WebSocket w = ws;
            if (w != null) {
                try {
                    w.close(1000, "idle");
                } catch (Throwable ignored) {
                    try {
                        w.cancel();
                    } catch (Throwable ignored2) {
                    }
                }
            }
        }

        void cancelHard() {
            closed = true;
            open = false;
            WebSocket w = ws;
            if (w != null) {
                try {
                    w.cancel();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Asynchronously pre-opens and negotiates up to {@code desiredCount} warm Edge TTS WebSockets
     * (e.g. while the user is speaking into the Live Talk microphone or right as TTS / MP3 Export starts),
     * shaving ~220-450ms of TCP + TLS 1.3 + WSS Upgrade handshake latency off the critical path.
     */
    public static void prewarmPoolAsync(final int desiredCount) {
        final int target = Math.max(1, Math.min(MAX_IDLE_POOL_SIZE, desiredCount));
        evictExpiredIdleSockets();
        int currentReady = IDLE_SOCKET_POOL.size() + PREWARM_IN_FLIGHT.get();
        int toCreate = target - currentReady;
        for (int i = 0; i < toCreate; i++) {
            PREWARM_IN_FLIGHT.incrementAndGet();
            PREWARM_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (IDLE_SOCKET_POOL.size() >= target) {
                            return;
                        }
                        PooledEdgeSocket sock = openNewPooledSocket(false, null);
                        offerSocketToPool(sock);
                    } catch (Throwable ignored) {
                        // Best-effort speculative warm-up; live synthesis retries on demand
                    } finally {
                        PREWARM_IN_FLIGHT.decrementAndGet();
                    }
                }
            });
        }
    }

    private static void evictExpiredIdleSockets() {
        long now = System.currentTimeMillis();
        java.util.Iterator<PooledEdgeSocket> it = IDLE_SOCKET_POOL.iterator();
        while (it.hasNext()) {
            PooledEdgeSocket s = it.next();
            if (!s.isHealthyForReuse(s.fallbackEndpoint, now)) {
                it.remove();
                s.closeQuietly();
            }
        }
    }

    private static PooledEdgeSocket borrowIdleSocket(boolean useFallbackEndpoint) {
        long now = System.currentTimeMillis();
        java.util.Iterator<PooledEdgeSocket> it = IDLE_SOCKET_POOL.iterator();
        while (it.hasNext()) {
            PooledEdgeSocket s = it.next();
            if (!s.isHealthyForReuse(useFallbackEndpoint, now)) {
                it.remove();
                s.closeQuietly();
                continue;
            }
            if (IDLE_SOCKET_POOL.remove(s)) {
                return s;
            }
        }
        return null;
    }

    private static void offerSocketToPool(PooledEdgeSocket sock) {
        if (sock == null || !sock.isHealthyForReuse(sock.fallbackEndpoint, System.currentTimeMillis())) {
            if (sock != null) sock.closeQuietly();
            return;
        }
        sock.currentTurn = null;
        sock.lastUsedAtMs = System.currentTimeMillis();
        if (IDLE_SOCKET_POOL.size() >= MAX_IDLE_POOL_SIZE) {
            PooledEdgeSocket oldest = IDLE_SOCKET_POOL.pollFirst();
            if (oldest != null) {
                oldest.closeQuietly();
            }
        }
        IDLE_SOCKET_POOL.offerLast(sock);
    }

    private static PooledEdgeSocket openNewPooledSocket(
            final boolean useFallbackEndpoint,
            final CancelCheck cancel) throws IOException {
        final String connectionId = randomHex32Lower();
        final String secMsGec = generateSecMsGec(System.currentTimeMillis() + clockOffsetMs);
        final String url = useFallbackEndpoint
                ? (WSS_FALLBACK_URL
                    + "?TrustedClientToken=" + TRUSTED_CLIENT_TOKEN
                    + "&Sec-MS-GEC=" + secMsGec
                    + "&Sec-MS-GEC-Version=" + VERSION_MS_GEC
                    + "&ConnectionId=" + connectionId)
                : (WSS_URL
                    + "?Ocp-Apim-Subscription-Key=" + TRUSTED_CLIENT_TOKEN
                    + "&Sec-MS-GEC=" + secMsGec
                    + "&Sec-MS-GEC-Version=" + VERSION_MS_GEC
                    + "&ConnectionId=" + connectionId);

        final String timestamp = nowTimestamp();
        final String configMsg = "X-Timestamp:" + timestamp
                + "\r\nContent-Type:application/json; charset=utf-8"
                + "\r\nPath:speech.config\r\n\r\n"
                + "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{\"sentenceBoundaryEnabled\":true,\"wordBoundaryEnabled\":true},\"outputFormat\":\""
                + OUTPUT_FORMAT + "\"}}}}";

        final Request request = new Request.Builder()
                .url(url)
                .header("Pragma", "no-cache")
                .header("Cache-Control", "no-cache")
                .header("Origin", ORIGIN)
                .header("User-Agent", USER_AGENT)
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Cookie", "MUID=" + randomHex32Upper())
                .build();

        final PooledEdgeSocket holder = new PooledEdgeSocket(useFallbackEndpoint);
        holder.ws = WS_CLIENT.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                if (cancel != null && cancel.isCancelled()) {
                    holder.closed = true;
                    webSocket.cancel();
                    holder.openErrorRef.compareAndSet(null, new IOException("Cancelled"));
                    holder.openLatch.countDown();
                    return;
                }
                boolean sent = webSocket.send(configMsg);
                if (!sent) {
                    holder.closed = true;
                    holder.openErrorRef.compareAndSet(null, new IOException("Failed sending speech.config"));
                } else {
                    holder.open = true;
                    holder.lastUsedAtMs = System.currentTimeMillis();
                }
                holder.openLatch.countDown();
            }

            @Override
            public void onMessage(WebSocket webSocket, String msgText) {
                holder.lastUsedAtMs = System.currentTimeMillis();
                ActiveWsTurn turn = holder.currentTurn;
                if (turn == null) {
                    return;
                }
                turn.lastActivityMs.set(holder.lastUsedAtMs);
                if (turn.cancel != null && turn.cancel.isCancelled()) {
                    holder.cancelHard();
                    turn.doneLatch.countDown();
                    return;
                }
                int split = msgText.indexOf("\r\n\r\n");
                String head = split >= 0 ? msgText.substring(0, split) : msgText;
                String body = split >= 0 ? msgText.substring(split + 4) : "";
                String path = extractPath(head);
                if ("audio.metadata".equalsIgnoreCase(path)) {
                    parseMetadata(body, turn.boundaries);
                } else if ("turn.end".equalsIgnoreCase(path)) {
                    turn.turnEnded = true;
                    holder.completedTurns++;
                    turn.doneLatch.countDown();
                }
            }

            @Override
            public void onMessage(WebSocket webSocket, ByteString bytes) {
                holder.lastUsedAtMs = System.currentTimeMillis();
                ActiveWsTurn turn = holder.currentTurn;
                if (turn == null) {
                    return;
                }
                turn.lastActivityMs.set(holder.lastUsedAtMs);
                if (turn.cancel != null && turn.cancel.isCancelled()) {
                    holder.cancelHard();
                    turn.doneLatch.countDown();
                    return;
                }
                byte[] data = bytes.toByteArray();
                if (data.length < 2) {
                    return;
                }
                int headerLen = ((data[0] & 0xFF) << 8) | (data[1] & 0xFF);
                if (headerLen < 0 || 2 + headerLen > data.length) {
                    return;
                }
                String head = new String(data, 2, headerLen, StandardCharsets.UTF_8);
                String path = extractPath(head);
                if ("audio".equalsIgnoreCase(path)) {
                    int audioLen = data.length - 2 - headerLen;
                    if (audioLen > 0) {
                        synchronized (turn.audioOut) {
                            turn.audioOut.write(data, 2 + headerLen, audioLen);
                        }
                    }
                }
            }

            @Override
            public void onClosing(WebSocket webSocket, int code, String reason) {
                holder.closed = true;
                holder.open = false;
                try {
                    webSocket.close(code, reason);
                } catch (Throwable ignored) {
                }
                ActiveWsTurn turn = holder.currentTurn;
                if (turn != null) {
                    if (!turn.turnEnded) {
                        turn.failureRef.compareAndSet(null,
                                new IOException("Edge TTS closed prematurely (" + code + "): " + reason));
                    }
                    turn.doneLatch.countDown();
                }
                holder.openLatch.countDown();
            }

            @Override
            public void onClosed(WebSocket webSocket, int code, String reason) {
                holder.closed = true;
                holder.open = false;
                ActiveWsTurn turn = holder.currentTurn;
                if (turn != null) {
                    if (!turn.turnEnded) {
                        turn.failureRef.compareAndSet(null,
                                new IOException("Edge TTS closed before turn.end (" + code + "): " + reason));
                    }
                    turn.doneLatch.countDown();
                }
                holder.openLatch.countDown();
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                boolean wasOpened = holder.open;
                holder.closed = true;
                holder.open = false;
                Throwable mapped;
                if (!wasOpened && response != null && (response.code() == 403 || response.code() == 401)) {
                    mapped = new HandshakeRetryException("Edge TTS handshake " + response.code(), t);
                } else {
                    mapped = t != null ? t : new IOException("Edge TTS websocket error");
                }
                holder.openErrorRef.compareAndSet(null, mapped);
                ActiveWsTurn turn = holder.currentTurn;
                if (turn != null) {
                    turn.failureRef.compareAndSet(null, mapped);
                    turn.doneLatch.countDown();
                }
                holder.openLatch.countDown();
            }
        });

        try {
            long openDeadline = System.currentTimeMillis() + 14_000L;
            while (!holder.openLatch.await(120, TimeUnit.MILLISECONDS)) {
                if (cancel != null && cancel.isCancelled()) {
                    holder.cancelHard();
                    throw new IOException("Cancelled");
                }
                if (System.currentTimeMillis() > openDeadline) {
                    holder.cancelHard();
                    throw new IOException("Edge TTS handshake timeout");
                }
            }
        } catch (InterruptedException e) {
            holder.cancelHard();
            Thread.currentThread().interrupt();
            throw new IOException("Cancelled", e);
        }

        Throwable openErr = holder.openErrorRef.get();
        if (openErr instanceof HandshakeRetryException) {
            throw (HandshakeRetryException) openErr;
        }
        if (openErr != null) {
            throw new IOException(openErr.getMessage(), openErr);
        }
        if (!holder.open) {
            throw new IOException("Edge TTS socket failed to open");
        }
        return holder;
    }

    private static SynthesisResult synthesizeOnce(
            final String text,
            final String voiceName,
            final String ssmlXmlLangOverride,
            final float speed,
            final float pitch,
            final File outFile,
            final boolean useFallbackEndpoint,
            final String diskCacheKey,
            final CancelCheck cancel) throws IOException {

        final String safeVoice = (voiceName != null && !voiceName.trim().isEmpty())
                ? voiceName.trim()
                : "en-US-AndrewMultilingualNeural";

        final float clampedSpeed = Math.max(0.25f, Math.min(2.5f, speed));
        final int ratePct = Math.round((clampedSpeed - 1.0f) * 100f);
        final String rateAttr = (ratePct >= 0 ? "+" : "") + ratePct + "%";

        final float clampedPitch = Math.max(0.5f, Math.min(2.0f, pitch));
        final String pitchAttr;
        if (Math.abs(clampedPitch - 1.0f) < 0.01f) {
            pitchAttr = "+0Hz";
        } else {
            double semitones = 12.0 * Math.log(clampedPitch) / Math.log(2.0);
            semitones = Math.max(-9.0, Math.min(9.0, semitones));
            pitchAttr = String.format(Locale.US, "%+.1fst", semitones);
        }

        final String ssmlXmlLang = (ssmlXmlLangOverride != null && !ssmlXmlLangOverride.isEmpty())
                ? ssmlXmlLangOverride
                : resolveSsmlXmlLang(safeVoice, "", text);
        final boolean needInnerLangWrap = safeVoice.contains("Multilingual")
                && !safeVoice.toLowerCase(Locale.US).startsWith(ssmlXmlLang.toLowerCase(Locale.US).substring(0, 2) + "-");
        final String innerBody = needInnerLangWrap
                ? ("<lang xml:lang=\"" + escapeXml(ssmlXmlLang) + "\">" + escapeXml(text) + "</lang>")
                : escapeXml(text);
        final String ssml = "<speak version=\"1.0\" xmlns=\"http://www.w3.org/2001/10/synthesis\" "
                + "xmlns:mstts=\"https://www.w3.org/2001/mstts\" xml:lang=\"" + escapeXml(ssmlXmlLang) + "\">"
                + "<voice name=\"" + escapeXml(safeVoice) + "\">"
                + "<prosody pitch=\"" + pitchAttr + "\" rate=\"" + rateAttr + "\" volume=\"+0%\">"
                + innerBody
                + "</prosody></voice></speak>";

        // Fast path: reuse an already-open warm PooledEdgeSocket (0ms handshake); if stale, seamlessly
        // fall back to a freshly opened socket on attempt 1 without wasting an outer retry.
        ActiveWsTurn completedTurn = null;
        for (int poolAttempt = 0; poolAttempt < 2; poolAttempt++) {
            PooledEdgeSocket borrowed = (poolAttempt == 0) ? borrowIdleSocket(useFallbackEndpoint) : null;
            final boolean wasPooled = (borrowed != null);
            final PooledEdgeSocket sock = wasPooled
                    ? borrowed
                    : openNewPooledSocket(useFallbackEndpoint, cancel);

            final String requestId = randomHex32Lower();
            final String ssmlMsg = "X-RequestId:" + requestId
                    + "\r\nContent-Type:application/ssml+xml"
                    + "\r\nX-Timestamp:" + nowTimestamp()
                    + "\r\nPath:ssml\r\n\r\n" + ssml;

            final ActiveWsTurn turn = new ActiveWsTurn(requestId, cancel);
            sock.currentTurn = turn;
            boolean sentOk = sock.ws != null && sock.ws.send(ssmlMsg);
            if (!sentOk) {
                sock.cancelHard();
                if (wasPooled) {
                    continue; // Stale pooled socket -> retry immediately on a fresh socket!
                }
                throw new IOException("Failed sending SSML over Edge TTS WebSocket");
            }

            try {
                long hardDeadlineMs = System.currentTimeMillis() + 60_000L;
                while (!turn.doneLatch.await(120, TimeUnit.MILLISECONDS)) {
                    if (cancel != null && cancel.isCancelled()) {
                        sock.cancelHard();
                        throw new IOException("Cancelled");
                    }
                    long now = System.currentTimeMillis();
                    if (now > hardDeadlineMs || (now - turn.lastActivityMs.get() > 15_000L)) {
                        sock.cancelHard();
                        throw new IOException("Edge TTS synthesis timeout");
                    }
                }
            } catch (InterruptedException e) {
                sock.cancelHard();
                Thread.currentThread().interrupt();
                throw new IOException("Cancelled", e);
            }

            if (cancel != null && cancel.isCancelled()) {
                sock.cancelHard();
                throw new IOException("Cancelled");
            }

            Throwable err = turn.failureRef.get();
            if (err != null || !turn.turnEnded) {
                sock.cancelHard();
                if (wasPooled && turn.audioOut.size() == 0) {
                    // Server had silently idled out the warm socket before our turn -> instant fresh retry!
                    continue;
                }
                if (err instanceof HandshakeRetryException) {
                    throw (HandshakeRetryException) err;
                }
                if (err != null) {
                    throw new IOException(err.getMessage(), err);
                }
                throw new IOException("Edge TTS stream incomplete (missing turn.end)");
            }

            // Turn succeeded cleanly! Return open socket back to the warm pool for the next clause!
            offerSocketToPool(sock);
            completedTurn = turn;
            break;
        }

        if (completedTurn == null) {
            throw new IOException("Edge TTS failed to execute turn");
        }
        byte[] mp3 = completedTurn.audioOut.toByteArray();
        if (mp3.length == 0) {
            throw new IOException("Edge TTS returned empty audio for voice " + safeVoice);
        }

        File parent = outFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            fos.write(mp3);
        }
        List<WordBoundary> sorted;
        synchronized (completedTurn.boundaries) {
            sorted = new ArrayList<WordBoundary>(completedTurn.boundaries);
        }
        Collections.sort(sorted, new Comparator<WordBoundary>() {
            @Override
            public int compare(WordBoundary a, WordBoundary b) {
                return Long.compare(a.offsetMs, b.offsetMs);
            }
        });
        if (diskCacheKey != null && !diskCacheKey.isEmpty()) {
            TtsPageDiskCache.putEdgeAudio(diskCacheKey, mp3, sorted);
        }
        return new SynthesisResult(outFile, sorted);
    }

    public static List<EdgeVoice> fetchVoices() {
        long now = System.currentTimeMillis();
        if (cachedVoices != null && now < cachedVoicesExpiryMs && !cachedVoices.isEmpty()) {
            return new ArrayList<EdgeVoice>(cachedVoices);
        }
        try {
            String secMsGec = generateSecMsGec(now + clockOffsetMs);
            String url = VOICES_URL
                    + "?TrustedClientToken=" + TRUSTED_CLIENT_TOKEN
                    + "&Sec-MS-GEC=" + secMsGec
                    + "&Sec-MS-GEC-Version=" + VERSION_MS_GEC;
            Request req = new Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "*/*")
                    .header("Accept-Encoding", "identity")
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .header("Cookie", "MUID=" + randomHex32Upper())
                    .build();
            try (Response resp = HTTP_CLIENT.newCall(req).execute()) {
                if (resp.isSuccessful() && resp.body() != null) {
                    String body = resp.body().string();
                    JSONArray arr = new JSONArray(body);
                    List<EdgeVoice> out = new ArrayList<EdgeVoice>(arr.length());
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String shortName = o.optString("ShortName", "");
                        if (shortName.isEmpty()) continue;
                        String locale = o.optString("Locale", "");
                        String gender = o.optString("Gender", "");
                        String friendly = o.optString("FriendlyName", shortName);
                        out.add(new EdgeVoice(shortName, locale, gender, friendly));
                    }
                    Collections.sort(out, new Comparator<EdgeVoice>() {
                        @Override
                        public int compare(EdgeVoice a, EdgeVoice b) {
                            int c = a.locale.compareToIgnoreCase(b.locale);
                            return c != 0 ? c : a.shortName.compareToIgnoreCase(b.shortName);
                        }
                    });
                    if (!out.isEmpty()) {
                        cachedVoices = out;
                        cachedVoicesExpiryMs = System.currentTimeMillis() + 10 * 60_000L;
                        return new ArrayList<EdgeVoice>(out);
                    }
                }
            }
        } catch (Throwable t) {
            LOG.e(t);
        }
        return builtInFallbackVoices();
    }

    public static List<EdgeVoice> builtInFallbackVoices() {
        List<EdgeVoice> list = new ArrayList<EdgeVoice>();
        list.add(new EdgeVoice("ru-RU-DmitryNeural", "ru-RU", "Male", "Dmitry (Russian)"));
        list.add(new EdgeVoice("ru-RU-SvetlanaNeural", "ru-RU", "Female", "Svetlana (Russian)"));
        list.add(new EdgeVoice("en-US-AndrewMultilingualNeural", "en-US", "Male", "Andrew Multilingual (English)"));
        list.add(new EdgeVoice("en-US-AvaMultilingualNeural", "en-US", "Female", "Ava Multilingual (English)"));
        list.add(new EdgeVoice("en-US-JennyNeural", "en-US", "Female", "Jenny (English US)"));
        list.add(new EdgeVoice("en-GB-RyanNeural", "en-GB", "Male", "Ryan (English UK)"));
        list.add(new EdgeVoice("uk-UA-OstapNeural", "uk-UA", "Male", "Ostap (Ukrainian)"));
        list.add(new EdgeVoice("uk-UA-PolinaNeural", "uk-UA", "Female", "Polina (Ukrainian)"));
        list.add(new EdgeVoice("de-DE-ConradNeural", "de-DE", "Male", "Conrad (German)"));
        list.add(new EdgeVoice("fr-FR-HenriNeural", "fr-FR", "Male", "Henri (French)"));
        list.add(new EdgeVoice("es-ES-AlvaroNeural", "es-ES", "Male", "Alvaro (Spanish)"));
        list.add(new EdgeVoice("it-IT-DiegoNeural", "it-IT", "Male", "Diego (Italian)"));
        list.add(new EdgeVoice("pt-BR-AntonioNeural", "pt-BR", "Male", "Antonio (Portuguese)"));
        list.add(new EdgeVoice("pl-PL-MarekNeural", "pl-PL", "Male", "Marek (Polish)"));
        list.add(new EdgeVoice("zh-CN-XiaoxiaoNeural", "zh-CN", "Female", "Xiaoxiao (Chinese)"));
        list.add(new EdgeVoice("ja-JP-NanamiNeural", "ja-JP", "Female", "Nanami (Japanese)"));
        list.add(new EdgeVoice("ko-KR-SunHiNeural", "ko-KR", "Female", "SunHi (Korean)"));
        return list;
    }

    /**
     * Resolves the effective Edge Neural voice for ONE narration segment. When the model tagged
     * the segment with its own per-speaker voice (dynamic multi-voice cast: dialogue characters),
     * THAT speaker voice always wins over the configured base/narrator voice - passing the
     * configured voice as {@link #resolveVoice}'s first argument would short-circuit and return
     * it immediately, silently collapsing every dialogue character into one single voice
     * (2026-12-24 bug report: "он вообще не меняет голоса во время чтения диалога разных людей").
     * The configured voice stays the default narrator voice for segments without a speaker voice.
     */
    public static String resolveSegmentVoice(
            String configuredVoice,
            String languageCode,
            String speakerVoice,
            String fallbackRecommendedVoice,
            String sampleText) {
        if (speakerVoice != null && !speakerVoice.trim().isEmpty()) {
            return resolveVoice("", languageCode, speakerVoice.trim(), sampleText);
        }
        return resolveVoice(configuredVoice, languageCode, fallbackRecommendedVoice, sampleText);
    }

    public static String resolveVoice(String configuredVoice, String languageCode, String gemmaRecommendedVoice, String sampleText) {
        if (configuredVoice != null && !configuredVoice.trim().isEmpty()) {
            return configuredVoice.trim();
        }
        String detectedLang = normalizeLang(languageCode);
        // Uzbek text evidence wins: a book may carry another language tag while
        // its text is Uzbek (Cyrillic or Latin).
        if (!"uz".equals(detectedLang) && "uz".equals(detectLanguageFromText(sampleText))) {
            detectedLang = "uz";
        }
        if (detectedLang.isEmpty()) {
            detectedLang = detectLanguageFromText(sampleText);
        }
        if (gemmaRecommendedVoice != null && gemmaRecommendedVoice.contains("Neural")) {
            String rec = gemmaRecommendedVoice.trim();
            if (detectedLang.isEmpty()
                    || rec.toLowerCase(Locale.US).startsWith(detectedLang + "-")
                    || rec.contains("MultilingualNeural")) {
                return rec;
            }
        }
        switch (detectedLang) {
            case "uz": return "uz-UZ-SardorNeural";
            case "ru": return "ru-RU-DmitryNeural";
            case "uk": return "uk-UA-OstapNeural";
            case "de": return "de-DE-ConradNeural";
            case "fr": return "fr-FR-HenriNeural";
            case "es": return "es-ES-AlvaroNeural";
            case "it": return "it-IT-DiegoNeural";
            case "pt": return "pt-BR-AntonioNeural";
            case "pl": return "pl-PL-MarekNeural";
            case "tr": return "tr-TR-AhmetNeural";
            case "ar": return "ar-EG-SalmaNeural";
            case "he": return "he-IL-HilaNeural";
            case "hi": return "hi-IN-SwaraNeural";
            case "zh": return "zh-CN-XiaoxiaoNeural";
            case "ja": return "ja-JP-NanamiNeural";
            case "ko": return "ko-KR-SunHiNeural";
            default: return "en-US-AndrewMultilingualNeural";
        }
    }

    /** True when the synthesis should use the Uzbek Latin script. */
    private static boolean wantsUzbekLatin(final String voiceName, final String languageCode, final String text) {
        if (voiceName != null && voiceName.startsWith("uz-UZ")) {
            return true;
        }
        if (languageCode != null && "uz".equals(normalizeLang(languageCode))) {
            return true;
        }
        return "uz".equals(detectLanguageFromText(text));
    }

    private static String normalizeLang(String lang) {
        if (lang == null) return "";
        String l = lang.trim().toLowerCase(Locale.US);
        int dash = l.indexOf('-');
        if (dash > 0) l = l.substring(0, dash);
        int under = l.indexOf('_');
        if (under > 0) l = l.substring(0, under);
        return l;
    }

    static String resolveSsmlXmlLang(String voiceName, String languageCode, String text) {
        // 1. If Gemma explicitly detected the speaking languageCode (e.g. "en" on an English book while using
        //    "de-DE-FlorianMultilingualNeural" for Einstein!), honor that exact language so numbers like "5"
        //    are spoken in English ("five") and NOT German ("fünf")!
        String normLang = normalizeLang(languageCode);
        if (!normLang.isEmpty()) {
            switch (normLang) {
                case "ru": return "ru-RU";
                case "en": return "en-US";
                case "uk": return "uk-UA";
                case "de": return "de-DE";
                case "fr": return "fr-FR";
                case "es": return "es-ES";
                case "it": return "it-IT";
                case "pt": return "pt-BR";
                case "pl": return "pl-PL";
                case "tr": return "tr-TR";
                case "ar": return "ar-EG";
                case "he": return "he-IL";
                case "hi": return "hi-IN";
                case "zh": return "zh-CN";
                case "ja": return "ja-JP";
                case "ko": return "ko-KR";
                case "uz": return "uz-UZ";
            }
        }
        // 2. For non-Multilingual voices (e.g. "ru-RU-DmitryNeural", "de-DE-ConradNeural"), use the voice's own locale.
        if (voiceName != null && !voiceName.contains("Multilingual")) {
            String v = voiceName.trim();
            int firstDash = v.indexOf('-');
            if (firstDash > 0) {
                int secondDash = v.indexOf('-', firstDash + 1);
                if (secondDash > firstDash + 1) {
                    return v.substring(0, secondDash);
                }
            }
        }
        // 3. For *MultilingualNeural voices without explicit languageCode, derive xml:lang from text script
        String detected = detectLanguageFromText(text);
        switch (detected) {
            case "ru": return "ru-RU";
            case "uk": return "uk-UA";
            case "ja": return "ja-JP";
            case "ko": return "ko-KR";
            case "zh": return "zh-CN";
            case "ar": return "ar-EG";
            case "he": return "he-IL";
            case "uz": return "uz-UZ";
            default: return "en-US";
        }
    }

    static String detectLanguageFromText(String text) {
        if (text == null || text.isEmpty()) return "en";
        int cyr = 0, ukr = 0, cjk = 0, jp = 0, ko = 0, ar = 0, he = 0, latin = 0;
        int uzStrong = 0, uzWeak = 0, uzLatin = 0, rus = 0;
        int limit = Math.min(text.length(), 1500);
        for (int i = 0; i < limit; i++) {
            char c = text.charAt(i);
            if (c >= '\u0400' && c <= '\u04FF') {
                cyr++;
                if (c == 'і' || c == 'І' || c == 'ї' || c == 'Ї' || c == 'є' || c == 'Є' || c == 'ґ' || c == 'Ґ') {
                    ukr++;
                }
                char cl = Character.toLowerCase(c);
                if (cl == 'ғ' || cl == 'ҳ' || cl == 'қ') {
                    uzStrong++;
                } else if (cl == 'ў') {
                    uzWeak++;
                } else if (cl == 'ы' || cl == 'э') {
                    rus++;
                }
            } else if ((c >= '\u3040' && c <= '\u30FF')) {
                jp++;
            } else if (c >= '\uAC00' && c <= '\uD7AF') {
                ko++;
            } else if (c >= '\u4E00' && c <= '\u9FFF') {
                cjk++;
            } else if (c >= '\u0600' && c <= '\u06FF') {
                ar++;
            } else if (c >= '\u0590' && c <= '\u05FF') {
                he++;
            } else if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
                latin++;
                if ((c == 'o' || c == 'O' || c == 'g' || c == 'G') && i + 1 < limit) {
                    char nx = text.charAt(i + 1);
                    if (nx == '\u02BB' || nx == '\u02BC' || nx == '\'') {
                        uzLatin++;
                    }
                }
            }
        }
        // Uzbek: Cyrillic (ў ғ ҳ қ) or Latin (oʻ/gʻ) - before the generic Cyrillic rule.
        // ғ ҳ қ never occur in Russian/Ukrainian/Belarusian texts; ў also exists in
        // Belarusian, so it only counts when ы/і are absent.
        if (uzStrong >= 2 || (uzStrong >= 1 && cyr > 4)) return "uz";
        if (uzWeak >= 2 && rus == 0 && ukr == 0 && cyr > 4) return "uz";
        if (uzLatin >= 2) return "uz";
        if (cyr > latin && cyr > 4) return ukr >= 2 ? "uk" : "ru";
        if (jp > 3) return "ja";
        if (ko > 3) return "ko";
        if (cjk > 4) return "zh";
        if (ar > 4) return "ar";
        if (he > 4) return "he";
        return "en";
    }

    private static String extractPath(String head) {
        Matcher m = PATH_PATTERN.matcher(head);
        return m.find() ? m.group(1).trim() : "";
    }

    private static void parseMetadata(String body, List<WordBoundary> out) {
        try {
            JSONObject obj = new JSONObject(body);
            JSONArray meta = obj.optJSONArray("Metadata");
            if (meta == null) return;
            for (int i = 0; i < meta.length(); i++) {
                JSONObject item = meta.optJSONObject(i);
                if (item == null) continue;
                String type = item.optString("Type", "");
                if (!"WordBoundary".equals(type)) continue;
                JSONObject data = item.optJSONObject("Data");
                if (data == null) continue;
                long offsetMs = data.optLong("Offset", 0L) / 10_000L;
                long durationMs = data.optLong("Duration", 0L) / 10_000L;
                JSONObject txtObj = data.optJSONObject("text");
                String word = txtObj != null ? txtObj.optString("Text", "") : "";
                if (!word.isEmpty()) {
                    out.add(new WordBoundary(offsetMs, durationMs, word));
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static String escapeXml(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': sb.append("&amp;"); break;
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '"': sb.append("&quot;"); break;
                case '\'': sb.append("&apos;"); break;
                default:
                    if (c >= 0x20 || c == '\t' || c == '\n' || c == '\r') {
                        sb.append(c);
                    }
                    break;
            }
        }
        return sb.toString();
    }
}
