package com.foobnix.tts;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import com.foobnix.android.utils.LOG;
import com.foobnix.android.utils.TxtUtils;
import com.foobnix.model.AppSP;
import com.foobnix.model.AppState;
import com.foobnix.pdf.info.wrapper.DocumentController;

import org.greenrobot.eventbus.EventBus;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.BufferedSource;

/**
 * Real-Time Full-Duplex Voice Conversation Engine with Gemma 4 (`gemma-4-26b-a4b-it`) + Edge Neural TTS.
 *
 * Capabilities:
 * 1. Immediately pauses book narration when activated via the Live Talk button right next to Play.
 * 2. Streams 16kHz PCM microphone audio (with hardware {@link AcousticEchoCanceler} & {@link NoiseSuppressor})
 *    over WebSocket to {@code gemini-3.5-transcribe-live} for live real-time speech capture + interim captions
 *    (with automatic WAV fallback to {@code gemini-3.5-flash-lite} if WebSocket closes early).
 * 3. Builds the rich default system prompt via {@link NarratorContextTracker#buildLiveConversationSystemPrompt}:
 *    - Active Gemma narrator persona/style,
 *    - Rolling narrated content of the previous 10 pages,
 *    - Exact stopping point (page, segment, word, spoken text so far + unread remainder).
 * 4. Streams Gemma's conversational answer via {@code gemma-4-26b-a4b-it:streamGenerateContent?alt=sse},
 *    splitting into spoken clauses in real time and synthesizing concurrently via {@link EdgeTtsClient}
 *    + {@link VoiceFilterEngine} so Gemma speaks in character with sub-second latency.
 * 5. Full-duplex parallel listening while Gemma speaks + Lock Microphone (`ttsLiveMicLocked`) control:
 *    - When Mic Lock is ON: user speech mid-reply does NOT interrupt Gemma.
 *    - When Mic Lock is OFF (default): speaking mid-reply immediately interrupts (barges in on) Gemma's
 *      voice output and switches cleanly to listening to the user's new utterance!
 */
public final class GemmaLiveTalkController {

    public enum State {
        IDLE,
        LISTENING,
        THINKING,
        SPEAKING
    }

    public static final class StatusEvent {
        public final State state;
        public final boolean micLocked;
        public final String subtitleText;

        public StatusEvent(State state, boolean micLocked, String subtitleText) {
            this.state = state;
            this.micLocked = micLocked;
            this.subtitleText = subtitleText == null ? "" : subtitleText;
        }
    }

    private static final class ChatTurn {
        final String role; // "user" or "model"
        final String text;

        ChatTurn(String role, String text) {
            this.role = role;
            this.text = text;
        }
    }

    private static final String LIVE_TRANSCRIBE_MODEL = "models/gemini-3.5-transcribe-live";
    private static final String LIVE_WS_BASE =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=";
    private static final String AUDIO_FALLBACK_ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent";
    private static final String GEMMA_STREAM_ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models/" + GemmaPageReader.MODEL_ID + ":streamGenerateContent?alt=sse";
    private static final MediaType JSON_MEDIA = MediaType.parse("application/json; charset=utf-8");

    private static final int SAMPLE_RATE_HZ = 16000;
    private static final int CHUNK_SAMPLES = 1600; // 100 ms per chunk at 16 kHz

    private static final OkHttpClient WS_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build();

    private static final GemmaLiveTalkController INSTANCE = new GemmaLiveTalkController();

    public static GemmaLiveTalkController get() {
        return INSTANCE;
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicLong sessionGen = new AtomicLong(0);
    private final AtomicLong replyTurnGen = new AtomicLong(0);
    private volatile State currentState = State.IDLE;
    private volatile String currentSubtitle = "";
    private volatile Thread micThread;
    private volatile ExecutorService replyExec;
    private volatile MediaPlayer activeReplyPlayer;
    private final Object replyAudioLock = new Object();

    // Session context captured when the user taps Live Talk
    private volatile String activeSystemPrompt = "";
    private volatile String activeVoiceId = "";
    private volatile String activeLangCode = "";
    private volatile VoiceFilterEngine.Params activeVoiceFilter = VoiceFilterEngine.Params.NEUTRAL;
    private final List<ChatTurn> conversationHistory = new ArrayList<ChatTurn>();

    private GemmaLiveTalkController() {
    }

    public State getState() {
        return currentState;
    }

    public boolean isActive() {
        return currentState != State.IDLE;
    }

    public String getCurrentSubtitle() {
        return currentSubtitle;
    }

    public boolean isMicLocked() {
        return AppState.get().ttsLiveMicLocked;
    }

    public void setMicLocked(Context context, boolean locked) {
        AppState.get().ttsLiveMicLocked = locked;
        if (context != null) {
            try {
                AppState.get().save(context);
            } catch (Throwable ignored) {}
        }
        postStatus(currentState, currentSubtitle);
    }

    public void toggleMicLocked(Context context) {
        setMicLocked(context, !isMicLocked());
    }

    /**
     * Toggles the Live Voice Conversation session:
     * - If currently IDLE: immediately pauses the book narrator, snapshots the 10-page context + exact
     *   stopping word, and starts real-time voice capture.
     * - If already active: stops the live conversation cleanly so the user can press Play anytime to
     *   resume book narration right where they paused.
     */
    public void toggleLiveSession(final Context context, final DocumentController controller) {
        if (isActive()) {
            stopSession();
        } else {
            startSession(context, controller);
        }
    }

    public void startSession(final Context context, final DocumentController controller) {
        if (context == null) {
            return;
        }
        final Context appCtx = context.getApplicationContext();

        // 1. Immediately pause book narration while preserving exact reading marker & resume pointer!
        pauseBookNarratorImmediately(appCtx);

        // 2. Snapshot 10-page reading history + exact stop position + active Gemma persona
        final long mySession = sessionGen.incrementAndGet();
        replyTurnGen.incrementAndGet();

        int fallbackPage0 = AppSP.get().lastBookPage;
        int fallbackTotal = Math.max(1, AppSP.get().lastBookPageCount);
        String fallbackPageText = "";
        if (controller != null) {
            try {
                fallbackPage0 = Math.max(0, controller.getCurentPageFirst1() - 1);
                fallbackTotal = Math.max(1, controller.getPageCount());
                fallbackPageText = TxtUtils.replaceHTMLforTTS(controller.getTextForPage(fallbackPage0));
                // Also ensure up to 10 previous pages from DocumentController are populated if not yet cached
                String bookPath = controller.getCurrentBook() != null ? controller.getCurrentBook().getPath() : AppSP.get().lastBookPath;
                int startHist = Math.max(0, fallbackPage0 - NarratorContextTracker.MAX_PREVIOUS_PAGES);
                for (int hp = startHist; hp < fallbackPage0; hp++) {
                    if (!NarratorContextTracker.get().hasRecordedPage(bookPath, hp)) {
                        String pTxt = TxtUtils.replaceHTMLforTTS(controller.getTextForPage(hp));
                        if (TxtUtils.isNotEmpty(pTxt)) {
                            NarratorContextTracker.get().recordCompletedOrBackfilledPage(bookPath, hp, pTxt);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        NarratorContextTracker.StopSnapshot snap =
                NarratorContextTracker.get().captureSnapshot(fallbackPage0, fallbackTotal, fallbackPageText);
        GemmaVoicePersona persona = GemmaVoicePersona.resolveActivePersona(appCtx);
        boolean ruLocale = GemmaVoicePersona.isRussianLocale(appCtx);
        String personaName = persona != null ? persona.getName(ruLocale) : "Book Narrator";
        String scenarioPrompt = TxtUtils.isNotEmpty(AppState.get().ttsGemmaPrompt)
                ? AppState.get().ttsGemmaPrompt
                : (persona != null ? persona.getPrompt(ruLocale) : "");

        activeSystemPrompt = NarratorContextTracker.buildLiveConversationSystemPrompt(
                personaName, scenarioPrompt, snap);
        activeLangCode = TxtUtils.isNotEmpty(snap.detectedLanguageCode)
                ? snap.detectedLanguageCode
                : (ruLocale ? "ru" : "en");
        activeVoiceId = TxtUtils.isNotEmpty(snap.activeVoiceId)
                ? snap.activeVoiceId
                : EdgeTtsClient.resolveVoice(
                        AppState.get().ttsEdgeVoice,
                        activeLangCode,
                        persona != null ? GemmaVoicePersona.pickPreviewBaseVoice(persona, "ru".equalsIgnoreCase(activeLangCode)) : "",
                        snap.spokenSoFarOnCurrentPage);
        activeVoiceFilter = !snap.activeVoiceFilter.isNeutral()
                ? snap.activeVoiceFilter
                : VoiceFilterEngine.Params.inferFromPrompt(scenarioPrompt);

        synchronized (conversationHistory) {
            conversationHistory.clear();
        }

        if (replyExec != null) {
            replyExec.shutdownNow();
        }
        replyExec = Executors.newCachedThreadPool();

        postStatus(State.LISTENING, "");

        micThread = new Thread(new Runnable() {
            @Override
            public void run() {
                runFullDuplexMicLoop(appCtx, mySession);
            }
        }, "gemma-live-mic");
        micThread.start();
    }

    public void stopSession() {
        sessionGen.incrementAndGet();
        interruptCurrentReplyPlayback();
        Thread t = micThread;
        micThread = null;
        if (t != null) {
            t.interrupt();
        }
        ExecutorService exec = replyExec;
        replyExec = null;
        if (exec != null) {
            exec.shutdownNow();
        }
        postStatus(State.IDLE, "");
    }

    /**
     * Checks whether incoming microphone speech while Gemma is speaking should barge in and stop Gemma.
     * Extracted as a pure deterministic helper so unit tests verify the Lock Microphone contract directly.
     */
    public static boolean shouldBargeInOnGemmaSpeech(
            State currentState,
            boolean micLocked,
            boolean speechDetected) {
        if (currentState != State.SPEAKING && currentState != State.THINKING) {
            return false;
        }
        if (micLocked) {
            return false;
        }
        return speechDetected;
    }

    /**
     * Splits streaming Gemma text into low-latency natural spoken clauses for pipelined Edge TTS.
     * Extracted as a package-visible static helper for unit testing.
     */
    static List<String> drainSpeakableClauses(StringBuilder pendingBuffer, boolean flushRemainder) {
        List<String> out = new ArrayList<String>();
        if (pendingBuffer == null || pendingBuffer.length() == 0) {
            return out;
        }
        while (pendingBuffer.length() > 0) {
            int splitIdx = findBestClauseBreak(pendingBuffer, flushRemainder);
            if (splitIdx < 0) {
                break;
            }
            String rawPiece = pendingBuffer.substring(0, splitIdx);
            pendingBuffer.delete(0, splitIdx);
            String cleaned = sanitizeSpokenReplyChunk(rawPiece);
            if (!cleaned.isEmpty()) {
                out.add(cleaned);
            }
        }
        return out;
    }

    private static int findBestClauseBreak(CharSequence buf, boolean flushRemainder) {
        int len = buf.length();
        // 1. Primary sentence terminators (. ! ? … \n) once we have >= 18 chars
        for (int i = 0; i < len; i++) {
            char c = buf.charAt(i);
            if (c == '\n') {
                if (i >= 6) return i + 1;
            }
            if ((c == '.' || c == '!' || c == '?' || c == '…') && i >= 18) {
                if (i + 1 < len) {
                    char next = buf.charAt(i + 1);
                    if (Character.isWhitespace(next) || next == '"' || next == '»' || next == ')') {
                        return i + 1;
                    }
                } else if (flushRemainder) {
                    return len;
                }
            }
        }
        // 2. Clause punctuation (; : — ,) if buffer grew >= 75 chars so first audio starts ultra-fast
        if (len >= 75) {
            for (int i = 45; i < len; i++) {
                char c = buf.charAt(i);
                if ((c == ';' || c == ':' || c == '—' || c == ',') && i + 1 < len && Character.isWhitespace(buf.charAt(i + 1))) {
                    return i + 1;
                }
            }
        }
        // 3. Hard word-boundary cap at ~160 chars
        if (len >= 160) {
            for (int i = 155; i >= 80; i--) {
                if (Character.isWhitespace(buf.charAt(i))) {
                    return i + 1;
                }
            }
            return len;
        }
        if (flushRemainder && len > 0) {
            return len;
        }
        return -1;
    }

    static String sanitizeSpokenReplyChunk(String s) {
        if (s == null) return "";
        return s.replace("*", "")
                .replace("#", "")
                .replace("`", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private void pauseBookNarratorImmediately(Context appCtx) {
        try {
            TTSEngine.get().stopEdgePlayback();
            NarratorMusicCatalog.Player.get().onNarrationPaused();
            android.content.Intent pauseIntent = new android.content.Intent(
                    TTSNotification.TTS_PAUSE, null, appCtx, TTSService.class);
            appCtx.startService(pauseIntent);
        } catch (Throwable t) {
            LOG.e(t);
        }
    }

    private void interruptCurrentReplyPlayback() {
        replyTurnGen.incrementAndGet();
        TTSEngine.get().stopEdgePlayback();
        synchronized (replyAudioLock) {
            if (activeReplyPlayer != null) {
                try {
                    activeReplyPlayer.stop();
                } catch (Throwable ignored) {}
                try {
                    activeReplyPlayer.release();
                } catch (Throwable ignored) {}
                activeReplyPlayer = null;
            }
        }
    }

    private void runFullDuplexMicLoop(final Context appCtx, final long mySession) {
        AudioRecord recorder = null;
        AcousticEchoCanceler aec = null;
        NoiseSuppressor ns = null;
        WebSocket liveWs = null;

        final AtomicBoolean wsReady = new AtomicBoolean(false);
        final AtomicReference<String> interimTranscriptRef = new AtomicReference<String>("");
        final LinkedBlockingQueue<String> finalizedServerTranscripts = new LinkedBlockingQueue<String>();

        final String apiKey = GemmaPageReader.getEffectiveApiKey();

        try {
            int minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) {
                minBuf = SAMPLE_RATE_HZ * 2;
            }
            int bufferSize = Math.max(minBuf * 2, CHUNK_SAMPLES * 8);

            // VOICE_COMMUNICATION activates hardware Acoustic Echo Cancellation & voice DSP on Android!
            try {
                recorder = new AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        SAMPLE_RATE_HZ,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize);
            } catch (Throwable fallbackMic) {
                recorder = new AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        SAMPLE_RATE_HZ,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize);
            }

            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                LOG.d("GemmaLiveTalk AudioRecord failed to initialize");
                stopSession();
                return;
            }

            int audioSessionId = recorder.getAudioSessionId();
            if (Build.VERSION.SDK_INT >= 16) {
                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        aec = AcousticEchoCanceler.create(audioSessionId);
                        if (aec != null) aec.setEnabled(true);
                    }
                } catch (Throwable ignored) {}
                try {
                    if (NoiseSuppressor.isAvailable()) {
                        ns = NoiseSuppressor.create(audioSessionId);
                        if (ns != null) ns.setEnabled(true);
                    }
                } catch (Throwable ignored) {}
            }

            // Connect real-time streaming Gemini Live Transcription WebSocket (`gemini-3.5-transcribe-live`)
            if (TxtUtils.isNotEmpty(apiKey)) {
                liveWs = openLiveTranscribeWebSocket(
                        apiKey.trim(), mySession, wsReady, interimTranscriptRef, finalizedServerTranscripts);
            }

            recorder.startRecording();

            short[] pcmShorts = new short[CHUNK_SAMPLES];
            byte[] pcmBytes = new byte[CHUNK_SAMPLES * 2];
            ByteArrayOutputStream currentUtterancePcm = new ByteArrayOutputStream(SAMPLE_RATE_HZ * 2 * 8);

            double noiseFloorRms = 180.0;
            boolean inSpeech = false;
            int consecutiveSpeechFrames = 0;
            int silenceFramesAfterSpeech = 0;

            while (sessionGen.get() == mySession && !Thread.currentThread().isInterrupted()) {
                int read = recorder.read(pcmShorts, 0, CHUNK_SAMPLES);
                if (read <= 0) {
                    Thread.sleep(20);
                    continue;
                }

                // Compute frame RMS energy & little-endian 16-bit PCM bytes
                double sumSq = 0.0;
                for (int i = 0; i < read; i++) {
                    short s = pcmShorts[i];
                    sumSq += (double) s * (double) s;
                    pcmBytes[i * 2] = (byte) (s & 0xFF);
                    pcmBytes[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
                }
                double rms = Math.sqrt(sumSq / read);

                State st = currentState;
                boolean locked = isMicLocked();

                // When Mic Lock is ON while Gemma is speaking/thinking, completely ignore mic input so
                // background noise or user remarks NEVER interrupt Gemma or pollute the next turn!
                if (locked && (st == State.SPEAKING || st == State.THINKING)) {
                    inSpeech = false;
                    consecutiveSpeechFrames = 0;
                    silenceFramesAfterSpeech = 0;
                    currentUtterancePcm.reset();
                    interimTranscriptRef.set("");
                    finalizedServerTranscripts.clear();
                    continue;
                }

                // Adaptive VAD threshold (slightly higher during SPEAKING to reject residual speaker bleed)
                double speechThreshold = (st == State.SPEAKING)
                        ? Math.max(680.0, noiseFloorRms * 3.4)
                        : Math.max(320.0, noiseFloorRms * 2.4);

                boolean frameHasVoice = rms >= speechThreshold;
                if (!frameHasVoice && !inSpeech) {
                    noiseFloorRms = 0.94 * noiseFloorRms + 0.06 * Math.min(rms, 500.0);
                }

                if (frameHasVoice) {
                    consecutiveSpeechFrames++;
                    silenceFramesAfterSpeech = 0;
                } else if (inSpeech) {
                    silenceFramesAfterSpeech++;
                } else {
                    consecutiveSpeechFrames = 0;
                }

                // Trigger Barge-In if user speaks >= 200ms (2 frames) while Gemma is speaking and Mic is UNLOCKED
                int requiredStartFrames = (st == State.SPEAKING) ? 2 : 1;
                if (!inSpeech && consecutiveSpeechFrames >= requiredStartFrames) {
                    if (shouldBargeInOnGemmaSpeech(st, locked, true)) {
                        LOG.d("GemmaLiveTalk BARGE-IN triggered! Stopping Gemma speech immediately.");
                        interruptCurrentReplyPlayback();
                        postStatus(State.LISTENING, "");
                    }
                    inSpeech = true;
                    currentUtterancePcm.reset();
                    interimTranscriptRef.set("");
                    finalizedServerTranscripts.clear();
                }

                // Reconnect WebSocket if it dropped between turns
                if (TxtUtils.isNotEmpty(apiKey) && (liveWs == null || !wsReady.get()) && inSpeech && currentUtterancePcm.size() == 0) {
                    try {
                        if (liveWs != null) liveWs.cancel();
                    } catch (Throwable ignored) {}
                    liveWs = openLiveTranscribeWebSocket(
                            apiKey.trim(), mySession, wsReady, interimTranscriptRef, finalizedServerTranscripts);
                }

                // Stream real-time PCM audio frame to Gemini Live API while user speaks (or pre-roll)
                if (inSpeech || st == State.LISTENING) {
                    if (inSpeech && currentUtterancePcm.size() < SAMPLE_RATE_HZ * 2 * 45) {
                        currentUtterancePcm.write(pcmBytes, 0, read * 2);
                    }
                    if (liveWs != null && wsReady.get()) {
                        sendRealtimePcmChunk(liveWs, pcmBytes, read * 2);
                    }
                }

                // Check if server already finalized a turn or if client VAD detected ~750ms pause after speech
                String serverFinal = finalizedServerTranscripts.poll();
                boolean clientPauseReached = inSpeech && silenceFramesAfterSpeech >= 8; // ~800ms natural speech pause

                if (TxtUtils.isNotEmpty(serverFinal) || clientPauseReached) {
                    if (clientPauseReached && liveWs != null && wsReady.get()) {
                        sendAudioStreamEnd(liveWs);
                        if (TxtUtils.isEmpty(serverFinal)) {
                            try {
                                serverFinal = finalizedServerTranscripts.poll(420, TimeUnit.MILLISECONDS);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }

                    byte[] utterancePcmCopy = currentUtterancePcm.toByteArray();
                    String bestTranscript = TxtUtils.isNotEmpty(serverFinal)
                            ? serverFinal.trim()
                            : interimTranscriptRef.get().trim();

                    inSpeech = false;
                    consecutiveSpeechFrames = 0;
                    silenceFramesAfterSpeech = 0;
                    currentUtterancePcm.reset();
                    interimTranscriptRef.set("");

                    if (TxtUtils.isNotEmpty(bestTranscript) || utterancePcmCopy.length >= SAMPLE_RATE_HZ * 2 / 2) {
                        dispatchUserUtteranceToGemmaAsync(
                                appCtx,
                                mySession,
                                apiKey,
                                bestTranscript,
                                utterancePcmCopy);
                    }
                }
            }
        } catch (InterruptedException ignored) {
        } catch (Throwable t) {
            LOG.e(t);
        } finally {
            if (liveWs != null) {
                try {
                    liveWs.close(1000, "bye");
                } catch (Throwable ignored) {}
            }
            if (aec != null) {
                try {
                    aec.release();
                } catch (Throwable ignored) {}
            }
            if (ns != null) {
                try {
                    ns.release();
                } catch (Throwable ignored) {}
            }
            if (recorder != null) {
                try {
                    recorder.stop();
                } catch (Throwable ignored) {}
                try {
                    recorder.release();
                } catch (Throwable ignored) {}
            }
        }
    }

    private WebSocket openLiveTranscribeWebSocket(
            final String apiKey,
            final long mySession,
            final AtomicBoolean wsReady,
            final AtomicReference<String> interimRef,
            final LinkedBlockingQueue<String> finalQueue) {
        try {
            wsReady.set(false);
            Request req = new Request.Builder()
                    .url(LIVE_WS_BASE + apiKey)
                    .build();
            final CountDownLatch setupLatch = new CountDownLatch(1);
            WebSocket ws = WS_CLIENT.newWebSocket(req, new WebSocketListener() {
                @Override
                public void onOpen(WebSocket webSocket, Response response) {
                    try {
                        JSONObject setupRoot = new JSONObject();
                        JSONObject setup = new JSONObject();
                        setup.put("model", LIVE_TRANSCRIBE_MODEL);
                        JSONObject genCfg = new JSONObject();
                        genCfg.put("responseModalities", new JSONArray().put("TEXT"));
                        setup.put("generationConfig", genCfg);
                        JSONObject transCfg = new JSONObject();
                        transCfg.put("languageCodes", new JSONArray());
                        setup.put("inputAudioTranscription", transCfg);
                        setupRoot.put("setup", setup);
                        webSocket.send(setupRoot.toString());
                    } catch (Throwable t) {
                        LOG.e(t);
                    }
                }

                @Override
                public void onMessage(WebSocket webSocket, String text) {
                    handleWsTextFrame(text);
                }

                @Override
                public void onMessage(WebSocket webSocket, okio.ByteString bytes) {
                    if (bytes != null) {
                        handleWsTextFrame(bytes.utf8());
                    }
                }

                private void handleWsTextFrame(String text) {
                    if (sessionGen.get() != mySession || TxtUtils.isEmpty(text)) {
                        return;
                    }
                    try {
                        JSONObject msg = new JSONObject(text);
                        if (msg.has("setupComplete")) {
                            wsReady.set(true);
                            setupLatch.countDown();
                            return;
                        }
                        JSONObject sc = msg.optJSONObject("serverContent");
                        if (sc == null) {
                            return;
                        }
                        JSONObject interim = sc.optJSONObject("interimInputTranscription");
                        if (interim != null) {
                            String it = interim.optString("text", "").trim();
                            if (!it.isEmpty()) {
                                interimRef.set(it);
                                // If Gemma was speaking and Mic is unlocked, interim speech transcript also triggers instant barge-in!
                                if (shouldBargeInOnGemmaSpeech(currentState, isMicLocked(), true)) {
                                    interruptCurrentReplyPlayback();
                                }
                                if (currentState == State.LISTENING) {
                                    postStatus(State.LISTENING, "“" + it + "”");
                                }
                            }
                        }
                        JSONObject fin = sc.optJSONObject("inputTranscription");
                        if (fin != null) {
                            String ft = fin.optString("text", "").trim();
                            if (!ft.isEmpty()) {
                                finalQueue.offer(ft);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }

                @Override
                public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                    wsReady.set(false);
                    setupLatch.countDown();
                }

                @Override
                public void onClosed(WebSocket webSocket, int code, String reason) {
                    wsReady.set(false);
                    setupLatch.countDown();
                }
            });
            // Wait briefly (up to 900ms) for setupComplete so initial syllables stream cleanly
            setupLatch.await(900, TimeUnit.MILLISECONDS);
            return ws;
        } catch (Throwable t) {
            LOG.d("GemmaLiveTalk WebSocket connect fallback:", t.getMessage());
            return null;
        }
    }

    private static void sendRealtimePcmChunk(WebSocket ws, byte[] pcmBytes, int byteLen) {
        try {
            String b64 = Base64.encodeToString(pcmBytes, 0, byteLen, Base64.NO_WRAP);
            String json = "{\"realtimeInput\":{\"audio\":{\"data\":\"" + b64 + "\",\"mimeType\":\"audio/pcm;rate=16000\"}}}";
            ws.send(json);
        } catch (Throwable ignored) {}
    }

    private static void sendAudioStreamEnd(WebSocket ws) {
        try {
            ws.send("{\"realtimeInput\":{\"audioStreamEnd\":true}}");
        } catch (Throwable ignored) {}
    }

    private void dispatchUserUtteranceToGemmaAsync(
            final Context appCtx,
            final long mySession,
            final String apiKey,
            final String liveTranscript,
            final byte[] rawPcm16kMono) {
        final ExecutorService exec = replyExec;
        if (exec == null || exec.isShutdown() || sessionGen.get() != mySession) {
            return;
        }
        final long myTurn = replyTurnGen.incrementAndGet();
        final EdgeTtsClient.CancelCheck turnCancel = new EdgeTtsClient.CancelCheck() {
            @Override
            public boolean isCancelled() {
                return sessionGen.get() != mySession || replyTurnGen.get() != myTurn;
            }
        };

        postStatus(State.THINKING, TxtUtils.isNotEmpty(liveTranscript) ? "“" + liveTranscript + "”" : "");

        exec.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    String userText = liveTranscript;
                    if (TxtUtils.isEmpty(userText) && rawPcm16kMono != null && rawPcm16kMono.length > 0 && TxtUtils.isNotEmpty(apiKey)) {
                        userText = transcribeWavViaFlashLiteFallback(apiKey.trim(), rawPcm16kMono, turnCancel);
                    }
                    if (turnCancel.isCancelled()) {
                        return;
                    }
                    if (TxtUtils.isEmpty(userText)) {
                        if (!turnCancel.isCancelled() && sessionGen.get() == mySession) {
                            postStatus(State.LISTENING, "");
                        }
                        return;
                    }

                    postStatus(State.THINKING, "“" + userText + "”");
                    streamGemmaReplyAndSpeakRealtime(appCtx, mySession, myTurn, apiKey, userText, turnCancel);
                } catch (Throwable t) {
                    LOG.e(t);
                    if (!turnCancel.isCancelled() && sessionGen.get() == mySession) {
                        postStatus(State.LISTENING, "");
                    }
                }
            }
        });
    }

    private static String transcribeWavViaFlashLiteFallback(
            String apiKey,
            byte[] pcm16kMono,
            EdgeTtsClient.CancelCheck cancel) {
        try {
            byte[] wav = wrapPcm16kMonoAsWav(pcm16kMono);
            JSONObject inlineData = new JSONObject();
            inlineData.put("mimeType", "audio/wav");
            inlineData.put("data", Base64.encodeToString(wav, Base64.NO_WRAP));

            JSONArray parts = new JSONArray();
            parts.put(new JSONObject().put("inlineData", inlineData));
            parts.put(new JSONObject().put("text",
                    "Transcribe the speaker's exact words into plain text in their spoken language. Return ONLY the transcript text, or empty string if only silence/noise."));

            JSONObject content = new JSONObject();
            content.put("role", "user");
            content.put("parts", parts);

            JSONObject root = new JSONObject();
            root.put("contents", new JSONArray().put(content));
            root.put("generationConfig", new JSONObject().put("temperature", 0.0));

            Request req = new Request.Builder()
                    .url(AUDIO_FALLBACK_ENDPOINT)
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", apiKey)
                    .post(RequestBody.create(JSON_MEDIA, root.toString()))
                    .build();

            Call call = GemmaPageReader.getSharedHttpClient().newCall(req);
            try (Response resp = call.execute()) {
                if (cancel.isCancelled() || !resp.isSuccessful() || resp.body() == null) {
                    return "";
                }
                JSONObject json = new JSONObject(resp.body().string());
                JSONArray cands = json.optJSONArray("candidates");
                if (cands == null || cands.length() == 0) return "";
                JSONObject c0 = cands.optJSONObject(0);
                if (c0 == null) return "";
                JSONObject cnt = c0.optJSONObject("content");
                if (cnt == null) return "";
                JSONArray pArr = cnt.optJSONArray("parts");
                if (pArr == null) return "";
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < pArr.length(); i++) {
                    JSONObject p = pArr.optJSONObject(i);
                    if (p != null && !p.optBoolean("thought", false)) {
                        sb.append(p.optString("text", ""));
                    }
                }
                return sb.toString().trim();
            }
        } catch (Throwable t) {
            LOG.d("GemmaLiveTalk audio fallback error:", t.getMessage());
            return "";
        }
    }

    static byte[] wrapPcm16kMonoAsWav(byte[] pcmData) {
        int dataLen = pcmData != null ? pcmData.length : 0;
        ByteBuffer header = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN);
        header.put(new byte[]{'R', 'I', 'F', 'F'});
        header.putInt(36 + dataLen);
        header.put(new byte[]{'W', 'A', 'V', 'E'});
        header.put(new byte[]{'f', 'm', 't', ' '});
        header.putInt(16);
        header.putShort((short) 1); // PCM
        header.putShort((short) 1); // Mono
        header.putInt(SAMPLE_RATE_HZ);
        header.putInt(SAMPLE_RATE_HZ * 2);
        header.putShort((short) 2);
        header.putShort((short) 16);
        header.put(new byte[]{'d', 'a', 't', 'a'});
        header.putInt(dataLen);
        if (dataLen > 0) {
            header.put(pcmData);
        }
        return header.array();
    }

    private void streamGemmaReplyAndSpeakRealtime(
            final Context appCtx,
            final long mySession,
            final long myTurn,
            final String apiKey,
            final String userUtterance,
            final EdgeTtsClient.CancelCheck turnCancel) throws Exception {
        if (TxtUtils.isEmpty(apiKey)) {
            postStatus(State.LISTENING, "");
            return;
        }

        // Build multi-turn Gemma 4 SSE request with active persona + 10-page context + exact stop point
        JSONObject reqRoot = new JSONObject();
        JSONObject sysInst = new JSONObject();
        sysInst.put("parts", new JSONArray().put(new JSONObject().put("text", activeSystemPrompt)));
        reqRoot.put("systemInstruction", sysInst);

        JSONArray contentsArr = new JSONArray();
        synchronized (conversationHistory) {
            int startHist = Math.max(0, conversationHistory.size() - 12);
            for (int i = startHist; i < conversationHistory.size(); i++) {
                ChatTurn t = conversationHistory.get(i);
                JSONObject c = new JSONObject();
                c.put("role", t.role);
                c.put("parts", new JSONArray().put(new JSONObject().put("text", t.text)));
                contentsArr.put(c);
            }
            conversationHistory.add(new ChatTurn("user", userUtterance));
        }
        JSONObject userContent = new JSONObject();
        userContent.put("role", "user");
        userContent.put("parts", new JSONArray().put(new JSONObject().put("text", userUtterance)));
        contentsArr.put(userContent);
        reqRoot.put("contents", contentsArr);

        JSONObject genCfg = new JSONObject();
        genCfg.put("temperature", 0.55);
        JSONObject thinkingCfg = new JSONObject();
        thinkingCfg.put("thinkingLevel", "minimal");
        genCfg.put("thinkingConfig", thinkingCfg);
        reqRoot.put("generationConfig", genCfg);

        final File liveDir = new File(appCtx.getCacheDir(), "edge_live");
        if (!liveDir.exists()) {
            liveDir.mkdirs();
        }

        final ExecutorService ttsSynthPool = Executors.newFixedThreadPool(2);
        final LinkedBlockingQueue<Future<EdgeTtsClient.SynthesisResult>> synthQueue =
                new LinkedBlockingQueue<Future<EdgeTtsClient.SynthesisResult>>();
        final Future<EdgeTtsClient.SynthesisResult> POISON = Executors.newSingleThreadExecutor().submit(
                new Callable<EdgeTtsClient.SynthesisResult>() {
                    @Override
                    public EdgeTtsClient.SynthesisResult call() {
                        return null;
                    }
                });

        final long edgePlaybackToken = TTSEngine.get().beginEdgeSession();
        final EdgeTtsClient.CancelCheck combinedCancel = new EdgeTtsClient.CancelCheck() {
            @Override
            public boolean isCancelled() {
                return turnCancel.isCancelled() || !TTSEngine.get().isEdgeSessionValid(edgePlaybackToken);
            }
        };

        // Dedicated real-time playback consumer thread: speaks each clause immediately as soon as synthesized!
        final StringBuilder spokenModelHistory = new StringBuilder();
        Thread playerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    while (!combinedCancel.isCancelled()) {
                        Future<EdgeTtsClient.SynthesisResult> fut = synthQueue.poll(120, TimeUnit.MILLISECONDS);
                        if (fut == null) {
                            continue;
                        }
                        if (fut == POISON) {
                            break;
                        }
                        EdgeTtsClient.SynthesisResult syn = fut.get();
                        if (syn == null || syn.audioFile == null || combinedCancel.isCancelled()) {
                            continue;
                        }
                        postStatus(State.SPEAKING, currentSubtitle);
                        playSingleLiveClauseAudio(edgePlaybackToken, syn.audioFile, activeVoiceFilter, combinedCancel);
                    }
                } catch (InterruptedException ignored) {
                } catch (Throwable t) {
                    LOG.d("GemmaLiveTalk playback error:", t.getMessage());
                }
            }
        }, "gemma-live-speaker");
        playerThread.start();

        final AtomicReference<Call> callRef = new AtomicReference<Call>();
        final boolean[] httpDone = new boolean[]{false};
        Thread cancelWatcher = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!httpDone[0]) {
                    if (combinedCancel.isCancelled()) {
                        Call c = callRef.get();
                        if (c != null) c.cancel();
                        return;
                    }
                    try {
                        Thread.sleep(80);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                }
            }
        }, "gemma-live-cancel");
        cancelWatcher.start();

        int clauseCounter = 0;
        StringBuilder pendingClause = new StringBuilder();
        try {
            Request req = new Request.Builder()
                    .url(GEMMA_STREAM_ENDPOINT)
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .header("x-goog-api-key", apiKey.trim())
                    .post(RequestBody.create(JSON_MEDIA, reqRoot.toString()))
                    .build();

            Call call = GemmaPageReader.getSharedHttpClient().newCall(req);
            callRef.set(call);

            try (Response resp = call.execute()) {
                if (resp.isSuccessful() && resp.body() != null) {
                    BufferedSource src = resp.body().source();
                    while (!src.exhausted() && !combinedCancel.isCancelled()) {
                        String line = src.readUtf8Line();
                        if (line == null) continue;
                        String trimmed = line.trim();
                        if (!trimmed.startsWith("data:")) continue;
                        String payload = trimmed.substring(5).trim();
                        if (payload.isEmpty() || "[DONE]".equals(payload)) continue;
                        String delta = GemmaPageReader.IncrementalPageStreamParser
                                .extractTextDeltaFromSsePayload(payload);
                        if (!delta.isEmpty()) {
                            pendingClause.append(delta);
                            spokenModelHistory.append(delta);
                            List<String> readyClauses = drainSpeakableClauses(pendingClause, false);
                            for (final String clause : readyClauses) {
                                final int cIdx = clauseCounter++;
                                postStatus(State.SPEAKING, clause);
                                synthQueue.offer(submitLiveClauseSynthesis(
                                        ttsSynthPool, liveDir, myTurn, cIdx, clause, combinedCancel));
                            }
                        }
                    }
                }
            } finally {
                httpDone[0] = true;
            }

            if (!combinedCancel.isCancelled()) {
                List<String> tailClauses = drainSpeakableClauses(pendingClause, true);
                for (final String clause : tailClauses) {
                    final int cIdx = clauseCounter++;
                    postStatus(State.SPEAKING, clause);
                    synthQueue.offer(submitLiveClauseSynthesis(
                            ttsSynthPool, liveDir, myTurn, cIdx, clause, combinedCancel));
                }
            }
            synthQueue.offer(POISON);
            playerThread.join();

            String fullReply = sanitizeSpokenReplyChunk(spokenModelHistory.toString());
            if (!fullReply.isEmpty()) {
                synchronized (conversationHistory) {
                    conversationHistory.add(new ChatTurn("model", fullReply));
                }
            }
        } finally {
            httpDone[0] = true;
            ttsSynthPool.shutdownNow();
            if (!combinedCancel.isCancelled() && sessionGen.get() == mySession && replyTurnGen.get() == myTurn) {
                TTSEngine.get().stopEdgePlayback();
                postStatus(State.LISTENING, "");
            }
        }
    }

    private Future<EdgeTtsClient.SynthesisResult> submitLiveClauseSynthesis(
            ExecutorService pool,
            final File liveDir,
            final long turnId,
            final int clauseIdx,
            final String clauseText,
            final EdgeTtsClient.CancelCheck cancel) {
        final VoiceFilterEngine.Params vf = activeVoiceFilter != null ? activeVoiceFilter : VoiceFilterEngine.Params.NEUTRAL;
        final float speed = Math.max(0.25f, Math.min(2.5f, AppState.get().ttsSpeed * vf.rate));
        final float pitch = Math.max(0.5f, Math.min(2.0f, AppState.get().ttsPitch * vf.pitch));
        final String resolvedVoice = EdgeTtsClient.resolveVoice(
                AppState.get().ttsEdgeVoice, activeLangCode, activeVoiceId, clauseText);
        final String langHint = activeLangCode;

        return pool.submit(new Callable<EdgeTtsClient.SynthesisResult>() {
            @Override
            public EdgeTtsClient.SynthesisResult call() throws Exception {
                File out = new File(liveDir, "live_" + turnId + "_" + clauseIdx + ".mp3");
                return EdgeTtsClient.synthesize(
                        clauseText,
                        resolvedVoice,
                        langHint,
                        speed,
                        pitch,
                        out,
                        true,
                        cancel);
            }
        });
    }

    private void playSingleLiveClauseAudio(
            long edgeToken,
            File mp3File,
            VoiceFilterEngine.Params filter,
            EdgeTtsClient.CancelCheck cancel) {
        if (mp3File == null || !mp3File.isFile() || cancel.isCancelled()) {
            return;
        }
        try {
            if (filter != null && !filter.isDspNeutral() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                boolean ok = VoiceFilterEngine.playFilteredAudioFile(
                        edgeToken,
                        mp3File,
                        0L,
                        1.0f,
                        filter,
                        null,
                        null,
                        cancel);
                if (ok) {
                    return;
                }
            }

            MediaPlayer mp = new MediaPlayer();
            android.media.audiofx.Equalizer eq = null;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    mp.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build());
                } else {
                    mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
                }
                mp.setDataSource(mp3File.getAbsolutePath());
                mp.prepare();
                eq = VoiceFilterEngine.applyToMediaPlayerFallback(
                        mp, 1.0f, filter != null ? filter : VoiceFilterEngine.Params.NEUTRAL);

                final CountDownLatch done = new CountDownLatch(1);
                mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                    @Override
                    public void onCompletion(MediaPlayer m) {
                        done.countDown();
                    }
                });
                mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                    @Override
                    public boolean onError(MediaPlayer m, int what, int extra) {
                        done.countDown();
                        return true;
                    }
                });

                synchronized (replyAudioLock) {
                    if (cancel.isCancelled()) {
                        mp.release();
                        return;
                    }
                    activeReplyPlayer = mp;
                }
                mp.start();
                while (!done.await(45, TimeUnit.MILLISECONDS)) {
                    if (cancel.isCancelled()) {
                        break;
                    }
                }
            } finally {
                if (eq != null) {
                    try {
                        eq.release();
                    } catch (Throwable ignored) {}
                }
                synchronized (replyAudioLock) {
                    if (activeReplyPlayer == mp) {
                        activeReplyPlayer = null;
                    }
                }
                try {
                    mp.release();
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            LOG.d("GemmaLiveTalk clause audio error:", t.getMessage());
        } finally {
            try {
                mp3File.delete();
            } catch (Throwable ignored) {}
        }
    }

    private void postStatus(final State state, final String subtitle) {
        currentState = state;
        currentSubtitle = subtitle == null ? "" : subtitle;
        final boolean locked = isMicLocked();
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    EventBus.getDefault().post(new StatusEvent(state, locked, currentSubtitle));
                } catch (Throwable ignored) {}
            }
        });
    }
}
