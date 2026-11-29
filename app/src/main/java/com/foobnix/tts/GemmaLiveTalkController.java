package com.foobnix.tts;

import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import com.foobnix.android.utils.LOG;
import com.foobnix.android.utils.TxtUtils;
import com.foobnix.model.AppSP;
import com.foobnix.model.AppState;
import com.foobnix.pdf.info.wrapper.DocumentController;

import org.greenrobot.eventbus.EventBus;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSource;

/**
 * Pure-Gemma Real-Time Full-Duplex Voice Conversation Engine (`gemma-4-26b-a4b-it` ONLY + Edge Neural TTS).
 *
 * Zero Gemini quota consumption:
 * - Speech-to-Text runs 100% via Android's built-in system {@link SpeechRecognizer} (`EXTRA_PARTIAL_RESULTS = true`),
 *   using ZERO requests to `gemini-3.5-transcribe-live` or any `gemini-*` model!
 * - The ONLY API model ever called is `gemma-4-26b-a4b-it` (`:streamGenerateContent?alt=sse`).
 *
 * Capabilities:
 * 1. Immediately pauses book narration when activated via the Live Talk button right next to Play.
 * 2. Captures the user's voice in real time via Android {@link SpeechRecognizer} with live interim captions
 *    and automatic end-of-speech pause detection.
 * 3. Builds the rich default system prompt via {@link NarratorContextTracker#buildLiveConversationSystemPrompt}:
 *    - Active Gemma narrator persona/style,
 *    - Rolling narrated content of the previous 10 pages,
 *    - Exact stopping point (page, segment, word, spoken text so far + unread remainder).
 * 4. Streams Gemma's conversational answer via {@code gemma-4-26b-a4b-it:streamGenerateContent?alt=sse},
 *    splitting into spoken clauses in real time and synthesizing concurrently via {@link EdgeTtsClient}
 *    + {@link VoiceFilterEngine} so Gemma speaks in character with sub-second latency.
 * 5. Full-duplex parallel listening while Gemma speaks + Lock Microphone (`ttsLiveMicLocked`) control:
 *    - When Mic Lock is ON: `SpeechRecognizer` is paused while Gemma speaks/thinks so user speech or
 *      room audio NEVER interrupts Gemma.
 *    - When Mic Lock is OFF (default): `SpeechRecognizer` listens in parallel while Gemma speaks; if the
 *      user starts speaking mid-reply, Gemma immediately stops speaking (barge-in) and listens!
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

    /**
     * Strictly uses ONLY Gemma (`gemma-4-26b-a4b-it`) — never calls any `gemini-*` model!
     */
    public static final String GEMMA_ONLY_STREAM_ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models/" + GemmaPageReader.MODEL_ID + ":streamGenerateContent?alt=sse";
    private static final MediaType JSON_MEDIA = MediaType.parse("application/json; charset=utf-8");
    private static final int SAMPLE_RATE_HZ = 16000;

    private static final GemmaLiveTalkController INSTANCE = new GemmaLiveTalkController();

    public static GemmaLiveTalkController get() {
        return INSTANCE;
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicLong sessionGen = new AtomicLong(0);
    private final AtomicLong replyTurnGen = new AtomicLong(0);
    private volatile State currentState = State.IDLE;
    private volatile String currentSubtitle = "";
    private volatile ExecutorService replyExec;
    private volatile MediaPlayer activeReplyPlayer;
    private final Object replyAudioLock = new Object();

    // Main-thread Android system SpeechRecognizer state (0 API quota!)
    private SpeechRecognizer speechRecognizer;
    private boolean recognizerListening = false;
    private String latestPartialHyp = "";
    private Context sessionAppContext;
    private final Runnable restartRecognizerRunnable = new Runnable() {
        @Override
        public void run() {
            ensureSystemRecognizerStateOnMain();
        }
    };
    private final Runnable silenceCommitRunnable = new Runnable() {
        @Override
        public void run() {
            // Safety commit if device recognizer emitted partial words and user paused for ~1.25s without onResults firing yet
            if (!isActive() || TxtUtils.isEmpty(latestPartialHyp)) {
                return;
            }
            if (isMicLocked() && (currentState == State.SPEAKING || currentState == State.THINKING)) {
                latestPartialHyp = "";
                return;
            }
            String committed = latestPartialHyp.trim();
            latestPartialHyp = "";
            try {
                if (speechRecognizer != null) {
                    speechRecognizer.cancel();
                }
            } catch (Throwable ignored) {}
            recognizerListening = false;
            onFinalUserSpeechRecognized(committed);
        }
    };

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
        mainHandler.post(restartRecognizerRunnable);
    }

    public void toggleMicLocked(Context context) {
        setMicLocked(context, !isMicLocked());
    }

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
        this.sessionAppContext = appCtx;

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
                String bookPath = controller.getCurrentBook() != null
                        ? controller.getCurrentBook().getPath()
                        : AppSP.get().lastBookPath;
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

        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (sessionGen.get() != mySession) {
                    return;
                }
                destroyRecognizerOnMain();
                ensureSystemRecognizerStateOnMain();
            }
        });
    }

    public void stopSession() {
        sessionGen.incrementAndGet();
        interruptCurrentReplyPlayback();
        ExecutorService exec = replyExec;
        replyExec = null;
        if (exec != null) {
            exec.shutdownNow();
        }
        mainHandler.removeCallbacks(restartRecognizerRunnable);
        mainHandler.removeCallbacks(silenceCommitRunnable);
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                destroyRecognizerOnMain();
            }
        });
        postStatus(State.IDLE, "");
    }

    /**
     * Checks whether incoming microphone speech while Gemma is speaking should barge in and stop Gemma.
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
     * Resolves a BCP-47 speech recognition locale tag matching the book/persona language so Android's
     * system {@link SpeechRecognizer} accurately recognizes Russian, English, Ukrainian, German, French, etc.
     */
    public static String resolveSpeechRecognizerLocaleTag(String bookLangCode, Locale deviceDefault) {
        if (bookLangCode != null && !bookLangCode.trim().isEmpty()) {
            String lc = bookLangCode.trim().toLowerCase(Locale.ROOT);
            if (lc.startsWith("ru")) return "ru-RU";
            if (lc.startsWith("en")) return "en-US";
            if (lc.startsWith("uk")) return "uk-UA";
            if (lc.startsWith("de")) return "de-DE";
            if (lc.startsWith("fr")) return "fr-FR";
            if (lc.startsWith("es")) return "es-ES";
            if (lc.startsWith("it")) return "it-IT";
            if (lc.startsWith("pt")) return "pt-BR";
            if (lc.startsWith("zh")) return "zh-CN";
            if (lc.startsWith("ja")) return "ja-JP";
            if (lc.startsWith("ko")) return "ko-KR";
            if (lc.startsWith("tr")) return "tr-TR";
            if (lc.startsWith("pl")) return "pl-PL";
            if (lc.startsWith("uz")) return "uz-UZ";
            if (lc.contains("-")) return bookLangCode.trim();
        }
        Locale def = deviceDefault != null ? deviceDefault : Locale.getDefault();
        if (Build.VERSION.SDK_INT >= 21 && def != null) {
            String tag = def.toLanguageTag();
            if (tag != null && !tag.isEmpty() && !"und".equalsIgnoreCase(tag)) {
                return tag;
            }
        }
        return "ru-RU";
    }

    private void ensureSystemRecognizerStateOnMain() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(restartRecognizerRunnable);
            return;
        }
        if (!isActive() || sessionAppContext == null) {
            destroyRecognizerOnMain();
            return;
        }

        State st = currentState;
        boolean locked = isMicLocked();

        // When Mic Lock ("Заблокировать микрофон") is ON while Gemma is speaking or thinking,
        // keep the microphone completely off so user speech NEVER interrupts Gemma!
        if (locked && (st == State.SPEAKING || st == State.THINKING)) {
            mainHandler.removeCallbacks(silenceCommitRunnable);
            latestPartialHyp = "";
            if (recognizerListening && speechRecognizer != null) {
                try {
                    speechRecognizer.cancel();
                } catch (Throwable ignored) {}
                recognizerListening = false;
            }
            return;
        }

        if (recognizerListening && speechRecognizer != null) {
            return;
        }

        try {
            if (speechRecognizer == null) {
                if (!SpeechRecognizer.isRecognitionAvailable(sessionAppContext)) {
                    LOG.d("GemmaLiveTalk: Android SpeechRecognizer service not available on this device");
                    return;
                }
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(sessionAppContext);
                speechRecognizer.setRecognitionListener(createRecognitionListener());
            }

            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 2);
            String langTag = resolveSpeechRecognizerLocaleTag(activeLangCode, Locale.getDefault());
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag);
            intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, sessionAppContext.getPackageName());
            // Natural ~850ms pause detection so Gemma responds right after the user finishes a thought
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 850L);
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 750L);

            latestPartialHyp = "";
            recognizerListening = true;
            speechRecognizer.startListening(intent);
        } catch (Throwable t) {
            recognizerListening = false;
            LOG.e(t);
        }
    }

    private RecognitionListener createRecognitionListener() {
        return new RecognitionListener() {
            @Override
            public void onReadyForSpeech(Bundle params) {
                recognizerListening = true;
            }

            @Override
            public void onBeginningOfSpeech() {
                // If Mic is unlocked and user starts speaking while Gemma speaks -> instant Barge-In!
                if (shouldBargeInOnGemmaSpeech(currentState, isMicLocked(), true)) {
                    LOG.d("GemmaLiveTalk BARGE-IN onBeginningOfSpeech: stopping Gemma playback immediately");
                    interruptCurrentReplyPlayback();
                    postStatus(State.LISTENING, "");
                }
            }

            @Override
            public void onRmsChanged(float rmsdB) {
            }

            @Override
            public void onBufferReceived(byte[] buffer) {
            }

            @Override
            public void onEndOfSpeech() {
                recognizerListening = false;
            }

            @Override
            public void onError(int error) {
                recognizerListening = false;
                mainHandler.removeCallbacks(silenceCommitRunnable);
                if (!isActive()) {
                    return;
                }
                // If partial words were captured right before a timeout/no-match edge case, commit them!
                if (TxtUtils.isNotEmpty(latestPartialHyp)
                        && !(isMicLocked() && (currentState == State.SPEAKING || currentState == State.THINKING))) {
                    String salvaged = latestPartialHyp.trim();
                    latestPartialHyp = "";
                    onFinalUserSpeechRecognized(salvaged);
                    return;
                }
                latestPartialHyp = "";
                // Automatically re-arm continuous listening loop unless Mic Lock is holding during Gemma speech
                long retryDelayMs = (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) ? 450L : 180L;
                mainHandler.removeCallbacks(restartRecognizerRunnable);
                mainHandler.postDelayed(restartRecognizerRunnable, retryDelayMs);
            }

            @Override
            public void onResults(Bundle results) {
                recognizerListening = false;
                mainHandler.removeCallbacks(silenceCommitRunnable);
                if (!isActive()) {
                    return;
                }
                if (isMicLocked() && (currentState == State.SPEAKING || currentState == State.THINKING)) {
                    latestPartialHyp = "";
                    return;
                }
                String text = extractBestTranscript(results);
                if (TxtUtils.isEmpty(text)) {
                    text = latestPartialHyp;
                }
                latestPartialHyp = "";
                if (TxtUtils.isNotEmpty(text)) {
                    onFinalUserSpeechRecognized(text.trim());
                } else {
                    mainHandler.postDelayed(restartRecognizerRunnable, 120L);
                }
            }

            @Override
            public void onPartialResults(Bundle partialResults) {
                if (!isActive()) {
                    return;
                }
                if (isMicLocked() && (currentState == State.SPEAKING || currentState == State.THINKING)) {
                    return;
                }
                String partial = extractBestTranscript(partialResults);
                if (TxtUtils.isEmpty(partial)) {
                    return;
                }
                latestPartialHyp = partial.trim();

                // Confirmed recognized words while Gemma is speaking & Mic is unlocked -> guaranteed real speech barge-in!
                if (shouldBargeInOnGemmaSpeech(currentState, isMicLocked(), true)) {
                    LOG.d("GemmaLiveTalk BARGE-IN onPartialResults:", latestPartialHyp);
                    interruptCurrentReplyPlayback();
                    postStatus(State.LISTENING, "“" + latestPartialHyp + "”");
                } else if (currentState == State.LISTENING) {
                    postStatus(State.LISTENING, "“" + latestPartialHyp + "”");
                }

                // Reset 1.25s pause-commit watchdog so even recognizers with slow onResults respond snappily
                mainHandler.removeCallbacks(silenceCommitRunnable);
                mainHandler.postDelayed(silenceCommitRunnable, 1250L);
            }

            @Override
            public void onEvent(int eventType, Bundle params) {
            }
        };
    }

    private static String extractBestTranscript(Bundle bundle) {
        if (bundle == null) {
            return "";
        }
        ArrayList<String> list = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (list != null) {
            for (String s : list) {
                if (s != null && !s.trim().isEmpty()) {
                    return s.trim();
                }
            }
        }
        return "";
    }

    private void destroyRecognizerOnMain() {
        mainHandler.removeCallbacks(restartRecognizerRunnable);
        mainHandler.removeCallbacks(silenceCommitRunnable);
        recognizerListening = false;
        latestPartialHyp = "";
        if (speechRecognizer != null) {
            try {
                speechRecognizer.cancel();
            } catch (Throwable ignored) {}
            try {
                speechRecognizer.destroy();
            } catch (Throwable ignored) {}
            speechRecognizer = null;
        }
    }

    private void onFinalUserSpeechRecognized(final String userText) {
        if (TxtUtils.isEmpty(userText) || !isActive()) {
            mainHandler.postDelayed(restartRecognizerRunnable, 150L);
            return;
        }
        // Interrupt any prior Gemma speech before answering the new utterance
        interruptCurrentReplyPlayback();

        final Context appCtx = sessionAppContext;
        final long mySession = sessionGen.get();
        final String apiKey = GemmaPageReader.getEffectiveApiKey();
        final ExecutorService exec = replyExec;
        if (appCtx == null || exec == null || exec.isShutdown()) {
            return;
        }

        final long myTurn = replyTurnGen.incrementAndGet();
        final EdgeTtsClient.CancelCheck turnCancel = new EdgeTtsClient.CancelCheck() {
            @Override
            public boolean isCancelled() {
                return sessionGen.get() != mySession || replyTurnGen.get() != myTurn;
            }
        };

        postStatus(State.THINKING, "“" + userText + "”");
        // Immediately re-arm parallel listening (if Mic is unlocked) so the user can barge in anytime!
        mainHandler.postDelayed(restartRecognizerRunnable, 200L);

        exec.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    streamGemmaReplyAndSpeakRealtime(appCtx, mySession, myTurn, apiKey, userText, turnCancel);
                } catch (Throwable t) {
                    LOG.e(t);
                    if (!turnCancel.isCancelled() && sessionGen.get() == mySession) {
                        postStatus(State.LISTENING, "");
                        mainHandler.post(restartRecognizerRunnable);
                    }
                }
            }
        });
    }

    /**
     * Splits streaming Gemma text into low-latency natural spoken clauses for pipelined Edge TTS.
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
        if (len >= 75) {
            for (int i = 45; i < len; i++) {
                char c = buf.charAt(i);
                if ((c == ';' || c == ':' || c == '—' || c == ',') && i + 1 < len && Character.isWhitespace(buf.charAt(i + 1))) {
                    return i + 1;
                }
            }
        }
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

    static byte[] wrapPcm16kMonoAsWav(byte[] pcmData) {
        int dataLen = pcmData != null ? pcmData.length : 0;
        ByteBuffer header = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN);
        header.put(new byte[]{'R', 'I', 'F', 'F'});
        header.putInt(36 + dataLen);
        header.put(new byte[]{'W', 'A', 'V', 'E'});
        header.put(new byte[]{'f', 'm', 't', ' '});
        header.putInt(16);
        header.putShort((short) 1);
        header.putShort((short) 1);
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

    private void pauseBookNarratorImmediately(Context appCtx) {
        try {
            TTSEngine.get().stopEdgePlayback();
            NarratorMusicCatalog.Player.get().onNarrationPaused();
            Intent pauseIntent = new Intent(TTSNotification.TTS_PAUSE, null, appCtx, TTSService.class);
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

    private void streamGemmaReplyAndSpeakRealtime(
            final Context appCtx,
            final long mySession,
            final long myTurn,
            final String apiKey,
            final String userUtterance,
            final EdgeTtsClient.CancelCheck turnCancel) throws Exception {
        if (TxtUtils.isEmpty(apiKey)) {
            postStatus(State.LISTENING, "");
            mainHandler.post(restartRecognizerRunnable);
            return;
        }

        // Build multi-turn Gemma 4 SSE request (`gemma-4-26b-a4b-it` ONLY)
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
                        mainHandler.post(restartRecognizerRunnable);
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
                    .url(GEMMA_ONLY_STREAM_ENDPOINT)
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
                mainHandler.post(restartRecognizerRunnable);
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
