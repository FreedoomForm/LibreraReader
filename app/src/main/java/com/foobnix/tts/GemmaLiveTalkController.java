package com.foobnix.tts;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.RectF;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Base64;

import com.foobnix.android.utils.LOG;
import com.foobnix.android.utils.MyMath;
import com.foobnix.android.utils.TxtUtils;
import com.foobnix.model.AppBookmark;
import com.foobnix.model.AppSP;
import com.foobnix.model.AppState;
import com.foobnix.pdf.info.BookmarksData;
import com.foobnix.pdf.info.PageUrl;
import com.foobnix.pdf.info.view.EditorialReaderSheets;
import com.foobnix.pdf.info.wrapper.DocumentController;
import com.foobnix.sys.ImageExtractor;

import org.greenrobot.eventbus.EventBus;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.ref.WeakReference;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSource;

/**
 * Pure-Gemma Real-Time Voice Conversation Engine (`gemma-4-26b-a4b-it` ONLY + Edge Neural TTS).
 *
 * Key UX & Architecture:
 * 1. Zero Gemini quota consumption:
 *    - Uses Android's built-in system {@link SpeechRecognizer} (`EXTRA_PARTIAL_RESULTS = true`),
 *      making ZERO calls to `gemini-3.5-transcribe-live` or any `gemini-*` model.
 *    - Calls ONLY `gemma-4-26b-a4b-it:streamGenerateContent?alt=sse`.
 * 2. Clean Microphone ON/OFF Toggle + 5-Second Silence Auto-Resume:
 *    - Tapping the Microphone button turns the mic ON (pauses book narration at exact word/segment,
 *      opens the compact bottom-right Notes window, and listens).
 *    - Tapping the Microphone button again turns the mic OFF (if user already spoke a draft, sends
 *      it first; once AI finishes or immediately if idle, resumes book narration from exact stop).
 *    - If the mic is open waiting for user speech and the user says nothing for 5.0 seconds,
 *      Live Talk automatically closes and resumes book reading from the exact stopped spot!
 * 3. Smart Neural Breath & Thinking-Pause Detector ({@link SmartTurnDetector}):
 *    - Accumulates speech across multiple {@link SpeechRecognizer} breath segments instead of
 *      cutting the user off on the first short pause.
 *    - Evaluates a local 2-layer neural End-of-Turn classifier + real-time RMS voice envelope
 *      so mid-sentence breaths, conjunctions, fillers, and thinking pauses wait up to ~4.2s
 *      for the user to continue seamlessly.
 * 4. Compact Bottom-Right Notes Persistence & Visual Page Pointing:
 *    - Streams both the user's live words and Gemma's live reply into the bottom-right Notes window
 *      and persists all page conversations into {@link BookmarksData} ({@link AppBookmark}).
 *    - Attaches the current page thumbnail image so Gemma can see illustrations/diagrams and
 *      highlight them directly on the page via `[SHOW:ymin,xmin,ymax,xmax]`.
 */
public final class GemmaLiveTalkController {

    public enum State {
        IDLE,
        LISTENING,
        THINKING,
        SPEAKING
    }

    public static final String AI_NOTE_PREFIX_RU = "💬 Диалог с ИИ";
    public static final String AI_NOTE_PREFIX_EN = "💬 AI Dialogue";

    private static final Pattern SHOW_BOX_PATTERN = Pattern.compile(
            "\\[(?:SHOW|BOX)\\s*:\\s*(\\d{1,4})\\s*,\\s*(\\d{1,4})\\s*,\\s*(\\d{1,4})\\s*,\\s*(\\d{1,4})\\s*\\]",
            Pattern.CASE_INSENSITIVE);

    public static final class StatusEvent {
        public final State state;
        public final boolean micEnabled;
        public final String subtitleText;
        public final String liveUserText;
        public final String liveAiText;
        public final int remainingSilenceSec;
        public final boolean pausingForThought;

        public StatusEvent(
                State state,
                boolean micEnabled,
                String subtitleText,
                String liveUserText,
                String liveAiText,
                int remainingSilenceSec,
                boolean pausingForThought) {
            this.state = state;
            this.micEnabled = micEnabled;
            this.subtitleText = subtitleText == null ? "" : subtitleText;
            this.liveUserText = liveUserText == null ? "" : liveUserText;
            this.liveAiText = liveAiText == null ? "" : liveAiText;
            this.remainingSilenceSec = remainingSilenceSec;
            this.pausingForThought = pausingForThought;
        }
    }

    /** Fired when Gemma highlights an illustration/formula box on the current page so Notes can dodge it. */
    public static final class VisualFocusEvent {
        public final int page0;
        public final RectF normalizedBox;

        public VisualFocusEvent(int page0, RectF normalizedBox) {
            this.page0 = page0;
            this.normalizedBox = normalizedBox;
        }
    }

    /** Fired whenever a conversation turn is saved/updated in BookmarksData for the current page. */
    public static final class NotesSavedEvent {
        public final String bookPath;
        public final int page1;

        public NotesSavedEvent(String bookPath, int page1) {
            this.bookPath = bookPath;
            this.page1 = page1;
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
    private final SmartTurnDetector smartTurnDetector = new SmartTurnDetector();

    private volatile State currentState = State.IDLE;
    private volatile boolean micEnabled = false;
    private volatile boolean awaitingMicOffFlush = false;
    private volatile String currentSubtitle = "";
    private volatile String liveUserTranscript = "";
    private volatile String liveAiTranscript = "";
    private volatile int lastRemainingSilenceSec = 5;
    private volatile boolean lastPausingForThought = false;

    private volatile ExecutorService replyExec;
    private volatile MediaPlayer activeReplyPlayer;
    private final Object replyAudioLock = new Object();

    // Main-thread Android system SpeechRecognizer + multi-breath utterance accumulator
    private SpeechRecognizer speechRecognizer;
    private long recognizerEpoch = 0L;
    private boolean recognizerListening = false;
    private boolean userSpeechInProgress = false;
    private long speechSegmentBeganMs = 0L;
    private String accumulatedUserDraft = "";
    private String latestPartialHyp = "";
    private int breathPauseCount = 0;
    private long lastSpeechWordUpdateMs = 0L;
    private long listeningIdleStartMs = 0L;

    private Context sessionAppContext;
    private WeakReference<DocumentController> controllerRef = new WeakReference<DocumentController>(null);
    private volatile boolean resumeBookOnFinish = true;

    // Page & Bookmark context for saving all page conversations into BookmarksData
    private volatile String activeBookPath = "";
    private volatile int activePage0 = 0;
    private volatile int activeTotalPages = 1;
    private volatile String activePersonaDisplayName = "ИИ";
    private volatile boolean activeRuLocale = true;
    private volatile String activePageImageBase64 = "";
    private volatile String activePointerSnippet = "";
    private volatile AppBookmark activePageConversationBookmark = null;
    private final Object bookmarkSaveLock = new Object();

    // Session context captured when the user taps Live Talk
    private volatile String activeSystemPrompt = "";
    private volatile String activeVoiceId = "";
    private volatile String activeLangCode = "";
    private volatile VoiceFilterEngine.Params activeVoiceFilter = VoiceFilterEngine.Params.NEUTRAL;
    private final List<ChatTurn> conversationHistory = new ArrayList<ChatTurn>();

    private final Runnable restartRecognizerRunnable = new Runnable() {
        @Override
        public void run() {
            ensureSystemRecognizerStateOnMain();
        }
    };

    /**
     * Periodic 120ms smart turn-taking & 5-second silence auto-resume loop on main thread.
     * - When user has NOT spoken any words yet: counts down 5.0 seconds; if 5.0s elapses with
     *   no user speech, automatically closes Live Talk and resumes reading the book from exact stop!
     * - When user HAS spoken words: evaluates {@link SmartTurnDetector} so mid-sentence breaths
     *   and thinking pauses are respected (~1.65s for complete questions up to ~4.2s for open clauses).
     */
    private final Runnable smartTurnLoopRunnable = new Runnable() {
        @Override
        public void run() {
            mainHandler.removeCallbacks(this);
            if (!isActive()) {
                return;
            }
            long now = SystemClock.elapsedRealtime();

            if (currentState == State.LISTENING && micEnabled) {
                String fullDraft = buildCombinedDraftOnMain();
                if (fullDraft.isEmpty()) {
                    // User has not emitted recognized text yet -> check 5.0-second auto-resume timer!
                    if (listeningIdleStartMs <= 0L) {
                        listeningIdleStartMs = now;
                    }
                    // Never expire the 5s idle timeout while OEM SpeechRecognizer reports active speech!
                    if (userSpeechInProgress && (now - speechSegmentBeganMs) < 18_000L) {
                        listeningIdleStartMs = now - 1000L;
                        mainHandler.postDelayed(this, 120L);
                        return;
                    }
                    if (smartTurnDetector.isVoiceCurrentlyActive(now)
                            && (now - listeningIdleStartMs) < SmartTurnDetector.NO_SPEECH_AUTO_RESUME_MS + 900L) {
                        mainHandler.postDelayed(this, 120L);
                        return;
                    }
                    long elapsedIdle = now - listeningIdleStartMs;
                    if (lastPausingForThought) {
                        lastPausingForThought = false;
                        postStatus(State.LISTENING, "");
                    }
                    if (elapsedIdle >= SmartTurnDetector.NO_SPEECH_AUTO_RESUME_MS) {
                        LOG.d("GemmaLiveTalk: 5s no user speech -> auto-resuming book narration from exact stop!");
                        stopSessionInternal(true);
                        return;
                    }
                } else {
                    // User HAS spoken words! Evaluate local neural SmartTurnDetector!
                    long silenceMs = Math.max(0L, now - lastSpeechWordUpdateMs);
                    SmartTurnDetector.Decision decision = smartTurnDetector.evaluate(
                            fullDraft, silenceMs, breathPauseCount, now);
                    boolean holdingForThought = silenceMs >= 650L && !decision.shouldCommit;
                    if (holdingForThought != lastPausingForThought || !fullDraft.equals(liveUserTranscript)) {
                        liveUserTranscript = fullDraft;
                        lastPausingForThought = holdingForThought;
                        postStatus(State.LISTENING, "“" + fullDraft + "”");
                    }
                    if (decision.shouldCommit) {
                        commitPendingDraftOnMain();
                        return;
                    }
                    // Keep SpeechRecognizer alive across brief breath pauses so continuation words flow in!
                    if (!recognizerListening) {
                        ensureSystemRecognizerStateOnMain();
                    }
                }
            }

            mainHandler.postDelayed(this, 120L);
        }
    };

    private GemmaLiveTalkController() {
    }

    public State getState() {
        return currentState;
    }

    public boolean isActive() {
        return currentState != State.IDLE;
    }

    public boolean isMicEnabled() {
        return isActive() && micEnabled;
    }

    public String getCurrentSubtitle() {
        return currentSubtitle;
    }

    public String getLiveUserTranscript() {
        return liveUserTranscript;
    }

    public String getLiveAiTranscript() {
        return liveAiTranscript;
    }

    public int getRemainingSilenceSec() {
        return lastRemainingSilenceSec;
    }

    public boolean isPausingForThought() {
        return lastPausingForThought;
    }

    /**
     * Toggles the Microphone ON or OFF when the user presses the Microphone button next to Play.
     */
    public void toggleMicrophone(final Context context, final DocumentController controller) {
        if (isMicEnabled()) {
            disableMicrophoneAndMaybeResume();
        } else {
            enableMicrophone(context, controller);
        }
    }

    /**
     * Enables the microphone:
     * - If Live Talk is currently IDLE, starts a new session (pauses book narration, opens the
     *   compact bottom-right Notes window, and begins listening with 5s silence auto-resume).
     * - If Gemma is currently answering with mic turned off, re-enables the microphone so the
     *   listener can speak a follow-up or barge in.
     */
    public void enableMicrophone(final Context context, final DocumentController controller) {
        if (controller != null) {
            controllerRef = new WeakReference<DocumentController>(controller);
        }
        if (isActive()) {
            micEnabled = true;
            awaitingMicOffFlush = false;
            mainHandler.removeCallbacks(finishMicOffFlushRunnable);
            listeningIdleStartMs = SystemClock.elapsedRealtime();
            lastRemainingSilenceSec = 5;
            openBottomRightNotesWindowIfPossible(context, controller);
            postStatus(currentState, currentSubtitle);
            mainHandler.post(restartRecognizerRunnable);
            mainHandler.post(smartTurnLoopRunnable);
            return;
        }
        startSession(context, controller);
    }

    private final Runnable finishMicOffFlushRunnable = new Runnable() {
        @Override
        public void run() {
            completeMicOffFlushOnMain();
        }
    };

    private void completeMicOffFlushOnMain() {
        mainHandler.removeCallbacks(finishMicOffFlushRunnable);
        awaitingMicOffFlush = false;
        String pending = buildCombinedDraftOnMain();
        destroyRecognizerOnMain();
        accumulatedUserDraft = "";
        latestPartialHyp = "";
        lastSpeechWordUpdateMs = 0L;
        breathPauseCount = 0;

        if (!isActive()) {
            return;
        }
        if (currentState == State.LISTENING) {
            if (TxtUtils.isNotEmpty(pending)) {
                dispatchFinalUserUtterance(pending);
            } else {
                stopSessionInternal(resumeBookOnFinish);
            }
        } else {
            postStatus(currentState, currentSubtitle);
        }
    }

    /**
     * Turns the microphone OFF immediately:
     * - If the user just spoke uncommitted words before tapping Mic OFF, flushes any buffered
     *   SpeechRecognizer audio and dispatches those words to Gemma with mic OFF (resuming book
     *   narration right after Gemma answers!).
     * - If Gemma is currently answering (`THINKING` / `SPEAKING`), turns off the microphone so
     *   nothing interrupts Gemma's answer, then automatically resumes reading the book when done!
     * - If idle in `LISTENING` with no spoken draft, immediately exits Live Talk and resumes
     *   reading the book from the exact stopped word!
     */
    public void disableMicrophoneAndMaybeResume() {
        if (!isActive()) {
            micEnabled = false;
            awaitingMicOffFlush = false;
            return;
        }
        micEnabled = false;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!isActive()) {
                    awaitingMicOffFlush = false;
                    return;
                }
                if (currentState == State.LISTENING
                        && speechRecognizer != null
                        && recognizerListening
                        && (userSpeechInProgress || TxtUtils.isNotEmpty(latestPartialHyp))) {
                    awaitingMicOffFlush = true;
                    try {
                        speechRecognizer.stopListening();
                        mainHandler.removeCallbacks(finishMicOffFlushRunnable);
                        mainHandler.postDelayed(finishMicOffFlushRunnable, 650L);
                        return;
                    } catch (Throwable t) {
                        awaitingMicOffFlush = false;
                    }
                }
                completeMicOffFlushOnMain();
            }
        });
    }

    /**
     * Interrupts Gemma's current spoken answer and immediately opens the microphone for a follow-up question.
     */
    public void interruptReplyAndListenNow() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!isActive()) {
                    return;
                }
                micEnabled = true;
                awaitingMicOffFlush = false;
                interruptCurrentReplyPlayback();
                accumulatedUserDraft = "";
                latestPartialHyp = "";
                lastSpeechWordUpdateMs = 0L;
                breathPauseCount = 0;
                listeningIdleStartMs = SystemClock.elapsedRealtime();
                lastRemainingSilenceSec = 5;
                smartTurnDetector.reset();
                postStatus(State.LISTENING, "");
                mainHandler.removeCallbacks(restartRecognizerRunnable);
                mainHandler.postDelayed(restartRecognizerRunnable, 140L);
                mainHandler.postDelayed(smartTurnLoopRunnable, 180L);
            }
        });
    }

    /**
     * Allows instant 0ms manual send if the user taps the quick "Send" chip during a thinking pause.
     */
    public void forceCommitUserDraftNow() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (isActive() && currentState == State.LISTENING) {
                    commitPendingDraftOnMain();
                }
            }
        });
    }

    public void startSession(final Context context, final DocumentController controller) {
        if (context == null) {
            return;
        }
        final Context appCtx = context.getApplicationContext();
        this.sessionAppContext = appCtx;
        if (controller != null) {
            this.controllerRef = new WeakReference<DocumentController>(controller);
        }

        // Remember to resume book reading on 5s silence or when mic is turned off
        this.resumeBookOnFinish = true;
        this.micEnabled = true;
        this.awaitingMicOffFlush = false;
        mainHandler.removeCallbacks(finishMicOffFlushRunnable);

        // Keep ambient background music playing softly throughout Live Talk!
        NarratorMusicCatalog.Player.get().onLiveTalkStarted();

        // 1. Immediately pause book narration while preserving exact reading marker & resume pointer!
        pauseBookNarratorImmediately(appCtx);

        // 2. Open compact bottom-right Notes window so user sees live words & saved page notes!
        openBottomRightNotesWindowIfPossible(context, controller);

        // 3. Snapshot 10-page reading history + exact stop position + active Gemma persona
        final long mySession = sessionGen.incrementAndGet();
        replyTurnGen.incrementAndGet();

        int fallbackPage0 = Math.max(0, AppSP.get().lastBookPage);
        int fallbackTotal = Math.max(1, AppSP.get().lastBookPageCount);
        String fallbackPageText = "";
        String bookPath = AppSP.get().lastBookPath != null ? AppSP.get().lastBookPath : "";

        if (controller != null) {
            try {
                fallbackPage0 = Math.max(0, controller.getCurentPageFirst1() - 1);
                fallbackTotal = Math.max(1, controller.getPageCount());
                fallbackPageText = TxtUtils.replaceHTMLforTTS(controller.getTextForPage(fallbackPage0));
                if (controller.getCurrentBook() != null) {
                    bookPath = controller.getCurrentBook().getPath();
                }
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

        activeBookPath = bookPath != null ? bookPath : "";
        activePage0 = fallbackPage0;
        activeTotalPages = Math.max(1, fallbackTotal);
        activePageImageBase64 = "";
        synchronized (bookmarkSaveLock) {
            activePageConversationBookmark = findExistingAiBookmarkForPage(
                    activeBookPath, activePage0 + 1, activeTotalPages, controller);
        }

        NarratorContextTracker.StopSnapshot snap =
                NarratorContextTracker.get().captureSnapshot(fallbackPage0, fallbackTotal, fallbackPageText);
        activePointerSnippet = NarratorContextTracker.buildPointerContextSnippet(snap, fallbackPageText);
        GemmaVoicePersona persona = GemmaVoicePersona.resolveActivePersona(appCtx);
        boolean ruLocale = GemmaVoicePersona.isRussianLocale(appCtx);
        activeRuLocale = ruLocale;
        String personaName = persona != null ? persona.getName(ruLocale) : (ruLocale ? "Рассказчик" : "Book Narrator");
        activePersonaDisplayName = personaName;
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

        // Capture current page JPEG asynchronously so Gemma can see diagrams/illustrations on this page!
        final String pageImgBookPath = activeBookPath;
        final int pageImgIndex0 = activePage0;
        if (TxtUtils.isNotEmpty(pageImgBookPath)) {
            replyExec.submit(new Runnable() {
                @Override
                public void run() {
                    if (sessionGen.get() != mySession) return;
                    activePageImageBase64 = capturePageThumbnailBase64(appCtx, pageImgBookPath, pageImgIndex0);
                }
            });
        }

        smartTurnDetector.reset();
        liveUserTranscript = "";
        liveAiTranscript = "";
        lastRemainingSilenceSec = 5;
        lastPausingForThought = false;
        listeningIdleStartMs = SystemClock.elapsedRealtime();

        postStatus(State.LISTENING, "");

        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (sessionGen.get() != mySession) {
                    return;
                }
                accumulatedUserDraft = "";
                latestPartialHyp = "";
                breathPauseCount = 0;
                userSpeechInProgress = false;
                listeningIdleStartMs = SystemClock.elapsedRealtime();
                destroyRecognizerOnMain();
                // Allow 160ms for TTSService AudioTrack to release audio focus cleanly before mic opens
                mainHandler.postDelayed(restartRecognizerRunnable, 160L);
                mainHandler.post(smartTurnLoopRunnable);
            }
        });
    }

    /**
     * Stops Live Talk immediately WITHOUT auto-starting book playback (used when pressing Stop or Play,
     * where the caller handles TTS state directly).
     */
    public void stopSession() {
        stopSessionInternal(false);
    }

    private void stopSessionInternal(final boolean autoResumeBook) {
        sessionGen.incrementAndGet();
        micEnabled = false;
        awaitingMicOffFlush = false;
        interruptCurrentReplyPlayback();
        ExecutorService exec = replyExec;
        replyExec = null;
        if (exec != null) {
            exec.shutdownNow();
        }
        mainHandler.removeCallbacks(finishMicOffFlushRunnable);
        mainHandler.removeCallbacks(restartRecognizerRunnable);
        mainHandler.removeCallbacks(smartTurnLoopRunnable);
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                accumulatedUserDraft = "";
                latestPartialHyp = "";
                breathPauseCount = 0;
                destroyRecognizerOnMain();
            }
        });
        liveUserTranscript = "";
        liveAiTranscript = "";
        lastPausingForThought = false;
        NarratorMusicCatalog.Player.get().onLiveTalkEnded(autoResumeBook);
        postStatus(State.IDLE, "");

        if (autoResumeBook && sessionAppContext != null) {
            final Context appCtx = sessionAppContext;
            final DocumentController dc = controllerRef != null ? controllerRef.get() : null;
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!isActive()) {
                        TTSService.resumeFromExactStop(appCtx, dc);
                    }
                }
            }, 120L);
        }
    }

    private void openBottomRightNotesWindowIfPossible(final Context context, final DocumentController controller) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                DocumentController dc = controller != null ? controller
                        : (controllerRef != null ? controllerRef.get() : null);
                Activity act = dc != null ? dc.getActivity()
                        : (context instanceof Activity ? (Activity) context : null);
                if (act != null && dc != null && !act.isFinishing()) {
                    EditorialReaderSheets.showBookmarksModal(act, dc, null);
                }
            }
        });
    }

    /**
     * Checks whether incoming microphone speech while Gemma is speaking should barge in and stop Gemma.
     * When the microphone is turned OFF (`!micEnabled`), barge-in is disabled so Gemma speaks undisturbed.
     */
    public static boolean shouldBargeInOnGemmaSpeech(
            State currentState,
            boolean micOffOrLocked,
            boolean speechDetected) {
        if (currentState != State.SPEAKING && currentState != State.THINKING) {
            return false;
        }
        if (micOffOrLocked) {
            return false;
        }
        return speechDetected;
    }

    /**
     * Resolves a BCP-47 speech recognition locale tag matching the book/persona language.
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

    private String buildCombinedDraftOnMain() {
        return SmartTurnDetector.appendSegmentCleanly(accumulatedUserDraft, latestPartialHyp);
    }

    private void commitPendingDraftOnMain() {
        String fullText = buildCombinedDraftOnMain();
        accumulatedUserDraft = "";
        latestPartialHyp = "";
        breathPauseCount = 0;
        userSpeechInProgress = false;
        lastPausingForThought = false;
        // Destroy SpeechRecognizer cleanly (never leave a cancelled instance wedged on OEM Androids,
        // and prevent any stale callback or phone speaker audio from cancelling Gemma's reply!)
        destroyRecognizerOnMain();
        if (TxtUtils.isNotEmpty(fullText)) {
            dispatchFinalUserUtterance(fullText);
        } else {
            listeningIdleStartMs = SystemClock.elapsedRealtime();
            ensureSystemRecognizerStateOnMain();
        }
    }

    private void ensureSystemRecognizerStateOnMain() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(restartRecognizerRunnable);
            return;
        }
        // Strictly keep SpeechRecognizer OFF during THINKING and SPEAKING so Gemma's request & speaker
        // audio are NEVER self-interrupted by breaths, echoes, or late recognizer callbacks!
        if (!isActive() || !micEnabled || currentState != State.LISTENING || sessionAppContext == null) {
            destroyRecognizerOnMain();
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
                final long boundEpoch = ++recognizerEpoch;
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(sessionAppContext);
                speechRecognizer.setRecognitionListener(createRecognitionListener(boundEpoch));
            }

            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 2);
            if (TxtUtils.isNotEmpty(activeLangCode)) {
                String langTag = resolveSpeechRecognizerLocaleTag(activeLangCode, Locale.getDefault());
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag);
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag);
            }
            intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, sessionAppContext.getPackageName());
            // Balanced recognizer silence hints so OEM engines finalize promptly on silence while our
            // Multi-Segment Accumulator + SmartTurnDetector seamlessly stitches breath pauses together!
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L);
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1100L);

            latestPartialHyp = "";
            recognizerListening = true;
            speechRecognizer.startListening(intent);
        } catch (Throwable t) {
            recognizerListening = false;
            LOG.e(t);
        }
    }

    private RecognitionListener createRecognitionListener(final long listenerEpoch) {
        return new RecognitionListener() {
            @Override
            public void onReadyForSpeech(Bundle params) {
                if (listenerEpoch != recognizerEpoch) return;
                recognizerListening = true;
            }

            @Override
            public void onBeginningOfSpeech() {
                if (listenerEpoch != recognizerEpoch || currentState != State.LISTENING) return;
                long now = SystemClock.elapsedRealtime();
                userSpeechInProgress = true;
                speechSegmentBeganMs = now;
                smartTurnDetector.onSpeechBegan(now);
                if (buildCombinedDraftOnMain().isEmpty()) {
                    listeningIdleStartMs = now;
                }
            }

            @Override
            public void onRmsChanged(float rmsdB) {
                if (listenerEpoch != recognizerEpoch || currentState != State.LISTENING) return;
                smartTurnDetector.onRmsChanged(rmsdB, SystemClock.elapsedRealtime());
            }

            @Override
            public void onBufferReceived(byte[] buffer) {
            }

            @Override
            public void onEndOfSpeech() {
                if (listenerEpoch != recognizerEpoch) return;
                recognizerListening = false;
                userSpeechInProgress = false;
                // Give OEM recognizers that only deliver text in onResults plenty of time before 5s idle timeout
                long now = SystemClock.elapsedRealtime();
                if (buildCombinedDraftOnMain().isEmpty()) {
                    listeningIdleStartMs = Math.max(
                            listeningIdleStartMs,
                            now - (SmartTurnDetector.NO_SPEECH_AUTO_RESUME_MS - 1800L));
                }
            }

            @Override
            public void onError(int error) {
                if (listenerEpoch != recognizerEpoch) return;
                recognizerListening = false;
                userSpeechInProgress = false;
                if (awaitingMicOffFlush) {
                    if (TxtUtils.isNotEmpty(latestPartialHyp)) {
                        accumulatedUserDraft = SmartTurnDetector.appendSegmentCleanly(
                                accumulatedUserDraft, latestPartialHyp);
                        latestPartialHyp = "";
                    }
                    completeMicOffFlushOnMain();
                    return;
                }
                if (!isActive() || !micEnabled || currentState != State.LISTENING) {
                    return;
                }
                // Preserve any partial words into the multi-breath accumulator rather than losing or cutting off!
                if (TxtUtils.isNotEmpty(latestPartialHyp)) {
                    accumulatedUserDraft = SmartTurnDetector.appendSegmentCleanly(
                            accumulatedUserDraft, latestPartialHyp);
                    if (lastSpeechWordUpdateMs <= 0L) {
                        lastSpeechWordUpdateMs = SystemClock.elapsedRealtime();
                    }
                    latestPartialHyp = "";
                    breathPauseCount++;
                    liveUserTranscript = accumulatedUserDraft;
                    mainHandler.post(smartTurnLoopRunnable);
                }
                if (error == 12 || error == 13) {
                    // ERROR_LANGUAGE_NOT_SUPPORTED / UNAVAILABLE -> fall back to device default language
                    activeLangCode = "";
                }
                // Destroy & recreate fresh SpeechRecognizer after client/busy/audio errors so it never wedges
                if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    destroyRecognizerOnMain();
                }
                long retryDelayMs = (error == SpeechRecognizer.ERROR_NO_MATCH
                        || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                        ? 110L
                        : 650L;
                mainHandler.removeCallbacks(restartRecognizerRunnable);
                mainHandler.postDelayed(restartRecognizerRunnable, retryDelayMs);
            }

            @Override
            public void onResults(Bundle results) {
                if (listenerEpoch != recognizerEpoch) return;
                recognizerListening = false;
                userSpeechInProgress = false;
                if (awaitingMicOffFlush) {
                    String flushedSegment = extractBestTranscript(results);
                    if (TxtUtils.isEmpty(flushedSegment)) {
                        flushedSegment = latestPartialHyp;
                    }
                    latestPartialHyp = "";
                    if (TxtUtils.isNotEmpty(flushedSegment)) {
                        accumulatedUserDraft = SmartTurnDetector.appendSegmentCleanly(
                                accumulatedUserDraft, flushedSegment);
                    }
                    completeMicOffFlushOnMain();
                    return;
                }
                if (!isActive() || !micEnabled || currentState != State.LISTENING) {
                    latestPartialHyp = "";
                    return;
                }
                String prevCombinedNorm = normalizeForWordChangeCheck(buildCombinedDraftOnMain());
                String segmentText = extractBestTranscript(results);
                if (TxtUtils.isEmpty(segmentText)) {
                    segmentText = latestPartialHyp;
                }
                latestPartialHyp = "";

                if (TxtUtils.isNotEmpty(segmentText)) {
                    long now = SystemClock.elapsedRealtime();
                    if (!accumulatedUserDraft.isEmpty()) {
                        breathPauseCount++;
                    }
                    accumulatedUserDraft = SmartTurnDetector.appendSegmentCleanly(
                            accumulatedUserDraft, segmentText);
                    String nextNorm = normalizeForWordChangeCheck(accumulatedUserDraft);
                    if (lastSpeechWordUpdateMs <= 0L || !nextNorm.equals(prevCombinedNorm)) {
                        lastSpeechWordUpdateMs = now;
                    }
                    liveUserTranscript = accumulatedUserDraft;
                    postStatus(State.LISTENING, "“" + accumulatedUserDraft + "”");

                    // Immediately restart SpeechRecognizer (<50ms) so if the user just took a breath or
                    // paused to think, their next words seamlessly append to `accumulatedUserDraft`!
                    mainHandler.removeCallbacks(restartRecognizerRunnable);
                    mainHandler.postDelayed(restartRecognizerRunnable, 45L);
                    mainHandler.post(smartTurnLoopRunnable);
                } else {
                    mainHandler.postDelayed(restartRecognizerRunnable, 90L);
                }
            }

            @Override
            public void onPartialResults(Bundle partialResults) {
                if (listenerEpoch != recognizerEpoch || !isActive() || !micEnabled || currentState != State.LISTENING) {
                    return;
                }
                String partial = extractBestTranscript(partialResults);
                if (TxtUtils.isEmpty(partial)) {
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                String prevCombinedNorm = normalizeForWordChangeCheck(buildCombinedDraftOnMain());
                latestPartialHyp = partial.trim();
                String combined = buildCombinedDraftOnMain();
                String nextCombinedNorm = normalizeForWordChangeCheck(combined);

                // Only reset silence timer when actual spoken words changed (Google Speech Services
                // frequently re-emits identical partial hypotheses with updated confidence scores!)
                if (lastSpeechWordUpdateMs <= 0L || !nextCombinedNorm.equals(prevCombinedNorm)) {
                    lastSpeechWordUpdateMs = now;
                    lastPausingForThought = false;
                }

                liveUserTranscript = combined;
                postStatus(State.LISTENING, "“" + combined + "”");
                mainHandler.post(smartTurnLoopRunnable);
            }

            @Override
            public void onEvent(int eventType, Bundle params) {
            }
        };
    }

    private static String normalizeForWordChangeCheck(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return s.toLowerCase(Locale.ROOT)
                .replace('ё', 'е')
                .replaceAll("[^\\p{L}\\p{N}]+", " ")
                .trim();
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

    private void dispatchFinalUserUtterance(final String userText) {
        if (TxtUtils.isEmpty(userText) || !isActive()) {
            if (isActive() && micEnabled) {
                listeningIdleStartMs = SystemClock.elapsedRealtime();
                mainHandler.postDelayed(restartRecognizerRunnable, 120L);
            }
            return;
        }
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

        liveUserTranscript = userText;
        liveAiTranscript = "";
        lastPausingForThought = false;
        postStatus(State.THINKING, "“" + userText + "”");

        if (micEnabled) {
            mainHandler.postDelayed(restartRecognizerRunnable, 180L);
        }

        exec.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    streamGemmaReplyAndSpeakRealtime(appCtx, mySession, myTurn, apiKey, userText, turnCancel);
                } catch (Throwable t) {
                    LOG.e(t);
                    if (!turnCancel.isCancelled() && sessionGen.get() == mySession) {
                        onGemmaReplyFinished(mySession);
                    }
                }
            }
        });
    }

    private void onGemmaReplyFinished(final long mySession) {
        if (sessionGen.get() != mySession || !isActive()) {
            return;
        }
        TTSEngine.get().stopEdgePlayback();
        if (!micEnabled) {
            // User turned Mic OFF -> immediately resume reading the book from exact stop!
            stopSessionInternal(resumeBookOnFinish);
            return;
        }
        // Mic is ON -> listen for user follow-up for 5.0 seconds; if no reply in 5s, auto-resume book!
        listeningIdleStartMs = SystemClock.elapsedRealtime();
        lastRemainingSilenceSec = 5;
        lastPausingForThought = false;
        liveUserTranscript = "";
        postStatus(State.LISTENING, "");
        mainHandler.post(restartRecognizerRunnable);
        mainHandler.post(smartTurnLoopRunnable);
    }

    /**
     * Extracts `[SHOW:ymin,xmin,ymax,xmax]` (0..1000 normalized page box) if present, populates
     * {@code outBox} (in 0..1 coordinates), and returns the text with all `[SHOW:...]` tags stripped.
     */
    public static String extractShowBoxAndStripTags(String text, RectF outBox) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        Matcher m = SHOW_BOX_PATTERN.matcher(text);
        boolean found = false;
        while (m.find()) {
            if (!found && outBox != null) {
                try {
                    int ymin = Math.max(0, Math.min(1000, Integer.parseInt(m.group(1))));
                    int xmin = Math.max(0, Math.min(1000, Integer.parseInt(m.group(2))));
                    int ymax = Math.max(0, Math.min(1000, Integer.parseInt(m.group(3))));
                    int xmax = Math.max(0, Math.min(1000, Integer.parseInt(m.group(4))));
                    if (ymax > ymin && xmax > xmin) {
                        outBox.left = xmin / 1000f;
                        outBox.top = ymin / 1000f;
                        outBox.right = xmax / 1000f;
                        outBox.bottom = ymax / 1000f;
                        found = true;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return m.replaceAll("").trim();
    }

    /**
     * Splits streaming Gemma text into low-latency natural spoken clauses for pipelined Edge TTS.
     * Holds back any incomplete `[SHOW:...` prefix until its closing `]` arrives.
     */
    static List<String> drainSpeakableClauses(StringBuilder pendingBuffer, boolean flushRemainder) {
        List<String> out = new ArrayList<String>();
        if (pendingBuffer == null || pendingBuffer.length() == 0) {
            return out;
        }
        // Wait if buffer is currently mid-tag `[SHOW:120,30...` without closing `]`
        if (!flushRemainder) {
            int openBracket = pendingBuffer.lastIndexOf("[");
            if (openBracket >= 0 && pendingBuffer.indexOf("]", openBracket) < 0
                    && pendingBuffer.length() - openBracket < 32) {
                return out;
            }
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
        String noTags = extractShowBoxAndStripTags(s, null);
        return noTags.replace("*", "")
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

    private static String capturePageThumbnailBase64(Context appCtx, String bookPath, int page0) {
        try {
            PageUrl url = PageUrl.buildSmall(bookPath, page0);
            Bitmap bmp = ImageExtractor.getInstance(appCtx).proccessOtherPage(url);
            if (bmp == null || bmp.isRecycled()) {
                return "";
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(49152);
            bmp.compress(Bitmap.CompressFormat.JPEG, 72, baos);
            byte[] jpeg = baos.toByteArray();
            if (jpeg == null || jpeg.length == 0) {
                return "";
            }
            return Base64.encodeToString(jpeg, Base64.NO_WRAP);
        } catch (Throwable t) {
            LOG.d("GemmaLiveTalk page thumbnail skip:", t.getMessage());
            return "";
        }
    }

    private static AppBookmark findExistingAiBookmarkForPage(
            String bookPath, int page1, int totalPages, DocumentController dc) {
        if (TxtUtils.isEmpty(bookPath)) {
            return null;
        }
        try {
            List<AppBookmark> all = BookmarksData.get().getBookmarksByBook(bookPath);
            for (AppBookmark bm : all) {
                if (bm == null || bm.getText() == null) continue;
                String txt = bm.getText();
                if (!txt.startsWith("💬")) continue;
                int bmPage = dc != null ? dc.getBookmarkPage(bm) : Math.round(bm.getPercent() * totalPages);
                if (bmPage == page1) {
                    return bm;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Persists a completed (or updated) user + AI dialogue exchange into {@link BookmarksData}
     * (`AppBookmark`) associated with the current page of the book.
     */
    public static AppBookmark persistConversationExchangeToBookmarks(
            String bookPath,
            int page1,
            int totalPages,
            boolean ruLocale,
            String personaName,
            String userText,
            String aiReplyText,
            AppBookmark existingPageAiBookmark) {
        return persistConversationExchangeToBookmarks(
                bookPath, page1, totalPages, ruLocale, personaName, userText, aiReplyText, "", existingPageAiBookmark);
    }

    public static AppBookmark persistConversationExchangeToBookmarks(
            String bookPath,
            int page1,
            int totalPages,
            boolean ruLocale,
            String personaName,
            String userText,
            String aiReplyText,
            String pointerSnippet,
            AppBookmark existingPageAiBookmark) {
        if (TxtUtils.isEmpty(bookPath) || (TxtUtils.isEmpty(userText) && TxtUtils.isEmpty(aiReplyText))) {
            return existingPageAiBookmark;
        }
        String safeUser = userText == null ? "" : userText.trim();
        String safeAi = aiReplyText == null ? "" : aiReplyText.trim();
        String userLabel = ruLocale ? "Вы: " : "You: ";
        String aiLabel = (TxtUtils.isNotEmpty(personaName) ? personaName.trim() : (ruLocale ? "ИИ" : "AI")) + ": ";

        StringBuilder turnBlock = new StringBuilder();
        if (!safeUser.isEmpty()) {
            turnBlock.append(userLabel).append(safeUser);
        }
        if (!safeAi.isEmpty()) {
            if (turnBlock.length() > 0) turnBlock.append("\n");
            turnBlock.append(aiLabel).append(safeAi);
        }

        float pct = MyMath.percent(Math.max(1, page1), Math.max(1, totalPages));
        AppBookmark target = existingPageAiBookmark;
        if (target == null) {
            String header = (ruLocale ? AI_NOTE_PREFIX_RU : AI_NOTE_PREFIX_EN)
                    + (ruLocale ? " (Стр. " : " (Page ") + Math.max(1, page1) + ")\n";
            target = new AppBookmark(bookPath, header + turnBlock.toString(), pct);
        } else {
            String prev = target.getText() == null ? "" : target.getText().trim();
            target.text = prev + "\n\n" + turnBlock.toString();
            target.p = pct;
        }
        if (TxtUtils.isNotEmpty(pointerSnippet)) {
            target.ptr = pointerSnippet.trim();
        }
        BookmarksData.get().add(target);
        return target;
    }

    private void saveTurnToPageNotes(final String userText, final String aiReplyText) {
        if (TxtUtils.isEmpty(activeBookPath)) {
            return;
        }
        final int page1 = activePage0 + 1;
        synchronized (bookmarkSaveLock) {
            activePageConversationBookmark = persistConversationExchangeToBookmarks(
                    activeBookPath,
                    page1,
                    activeTotalPages,
                    activeRuLocale,
                    activePersonaDisplayName,
                    userText,
                    aiReplyText,
                    activePointerSnippet,
                    activePageConversationBookmark);
        }
        final String bPath = activeBookPath;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    EventBus.getDefault().post(new NotesSavedEvent(bPath, page1));
                } catch (Throwable ignored) {}
            }
        });
    }

    private void fireVisualShowHighlightOnPage(final int page0, final RectF box) {
        if (box == null) return;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    EventBus.getDefault().post(new MessageTTSWord(page0, 200000, new RectF(box)));
                    EventBus.getDefault().post(new VisualFocusEvent(page0, new RectF(box)));
                } catch (Throwable ignored) {}
            }
        });
    }

    private void streamGemmaReplyAndSpeakRealtime(
            final Context appCtx,
            final long mySession,
            final long myTurn,
            final String apiKey,
            final String userUtterance,
            final EdgeTtsClient.CancelCheck turnCancel) throws Exception {
        if (TxtUtils.isEmpty(apiKey)) {
            onGemmaReplyFinished(mySession);
            return;
        }

        // Snapshot clean alternating history WITHOUT prematurely adding `user` before `model` succeeds!
        final List<ChatTurn> historySnapshot = new ArrayList<ChatTurn>();
        final boolean hasPageImageAvailable;
        synchronized (conversationHistory) {
            hasPageImageAvailable = conversationHistory.isEmpty() && TxtUtils.isNotEmpty(activePageImageBase64);
            int startHist = Math.max(0, conversationHistory.size() - 12);
            // Guarantee snapshot starts on "user" and ends on "model" (even length)
            if ((conversationHistory.size() - startHist) % 2 != 0 && startHist < conversationHistory.size()) {
                startHist++;
            }
            for (int i = startHist; i < conversationHistory.size(); i++) {
                historySnapshot.add(conversationHistory.get(i));
            }
        }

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

        final StringBuilder rawModelAccum = new StringBuilder();
        final boolean[] firedVisualBox = new boolean[]{false};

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
        int lastHttpErrorCode = 0;
        try {
            // Up to 2 attempts: Attempt 0 includes page thumbnail if available; Attempt 1 retries fast text-only
            for (int attempt = 0; attempt < 2 && !combinedCancel.isCancelled(); attempt++) {
                if (attempt > 0) {
                    try {
                        Thread.sleep(450L);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
                JSONObject reqRoot = new JSONObject();
                JSONObject sysInst = new JSONObject();
                sysInst.put("parts", new JSONArray().put(new JSONObject().put("text", activeSystemPrompt)));
                reqRoot.put("systemInstruction", sysInst);

                JSONArray contentsArr = new JSONArray();
                for (ChatTurn t : historySnapshot) {
                    JSONObject c = new JSONObject();
                    c.put("role", t.role);
                    c.put("parts", new JSONArray().put(new JSONObject().put("text", t.text)));
                    contentsArr.put(c);
                }

                JSONArray userParts = new JSONArray();
                if (attempt == 0 && hasPageImageAvailable) {
                    JSONObject inlineData = new JSONObject();
                    inlineData.put("mimeType", "image/jpeg");
                    inlineData.put("data", activePageImageBase64);
                    userParts.put(new JSONObject().put("inlineData", inlineData));
                }
                userParts.put(new JSONObject().put("text", userUtterance));
                JSONObject userContent = new JSONObject();
                userContent.put("role", "user");
                userContent.put("parts", userParts);
                contentsArr.put(userContent);
                reqRoot.put("contents", contentsArr);

                JSONObject genCfg = new JSONObject();
                genCfg.put("temperature", 0.55);
                JSONObject thinkingCfg = new JSONObject();
                thinkingCfg.put("thinkingLevel", "minimal");
                genCfg.put("thinkingConfig", thinkingCfg);
                reqRoot.put("generationConfig", genCfg);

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
                                rawModelAccum.append(delta);

                                if (!firedVisualBox[0]) {
                                    RectF box = new RectF();
                                    extractShowBoxAndStripTags(rawModelAccum.toString(), box);
                                    if ((box.right - box.left) > 0f && (box.bottom - box.top) > 0f) {
                                        firedVisualBox[0] = true;
                                        fireVisualShowHighlightOnPage(activePage0, box);
                                    }
                                }

                                liveAiTranscript = sanitizeSpokenReplyChunk(rawModelAccum.toString());
                                List<String> readyClauses = drainSpeakableClauses(pendingClause, false);
                                for (final String clause : readyClauses) {
                                    final int cIdx = clauseCounter++;
                                    postStatus(State.SPEAKING, clause);
                                    synthQueue.offer(submitLiveClauseSynthesis(
                                            ttsSynthPool, liveDir, myTurn, cIdx, clause, combinedCancel));
                                }
                                if (readyClauses.isEmpty() && !liveAiTranscript.isEmpty()) {
                                    postStatus(State.SPEAKING, liveAiTranscript);
                                }
                            }
                        }
                    } else {
                        lastHttpErrorCode = resp.code();
                        String errBody = resp.body() != null ? resp.body().string() : "";
                        LOG.d("GemmaLiveTalk HTTP " + lastHttpErrorCode + " (attempt " + attempt + "): " + errBody);
                    }
                } catch (Throwable netErr) {
                    LOG.e(netErr, "GemmaLiveTalk stream attempt " + attempt);
                }

                if (rawModelAccum.length() > 0) {
                    break;
                }
            }
            httpDone[0] = true;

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

            String fullReply = sanitizeSpokenReplyChunk(rawModelAccum.toString());
            if (!fullReply.isEmpty()) {
                liveAiTranscript = fullReply;
                // Atomically record BOTH user and model turns together so alternation NEVER breaks!
                synchronized (conversationHistory) {
                    conversationHistory.add(new ChatTurn("user", userUtterance));
                    conversationHistory.add(new ChatTurn("model", fullReply));
                }
                // Persist user question + AI narrator answer into BookmarksData for this page immediately!
                saveTurnToPageNotes(userUtterance, fullReply);
            } else if (!combinedCancel.isCancelled()) {
                String fallbackErr = activeRuLocale
                        ? "⚠️ Не удалось получить ответ от Gemma"
                        + (lastHttpErrorCode > 0 ? " (код " + lastHttpErrorCode + ")." : " (проверьте сеть).")
                        : "⚠️ Could not get a reply from Gemma"
                        + (lastHttpErrorCode > 0 ? " (HTTP " + lastHttpErrorCode + ")." : " (check network).");
                liveAiTranscript = fallbackErr;
                postStatus(State.SPEAKING, fallbackErr);
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException ignored) {}
            }

            playerThread.join();
        } finally {
            httpDone[0] = true;
            ttsSynthPool.shutdownNow();
            if (!combinedCancel.isCancelled() && sessionGen.get() == mySession && replyTurnGen.get() == myTurn) {
                onGemmaReplyFinished(mySession);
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
        final boolean micOn = isActive() && micEnabled;
        final String uTxt = liveUserTranscript;
        final String aTxt = liveAiTranscript;
        final int remSec = lastRemainingSilenceSec;
        final boolean holdThought = lastPausingForThought;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    EventBus.getDefault().post(new StatusEvent(
                            state, micOn, currentSubtitle, uTxt, aTxt, remSec, holdThought));
                } catch (Throwable ignored) {}
            }
        });
    }
}
