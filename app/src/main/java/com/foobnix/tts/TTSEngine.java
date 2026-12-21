package com.foobnix.tts;

import android.annotation.TargetApi;
import android.content.Context;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.media.MediaPlayer.OnCompletionListener;
import android.provider.Settings;
import android.os.Build;
import android.speech.tts.TextToSpeech;
import android.speech.tts.TextToSpeech.EngineInfo;
import android.speech.tts.TextToSpeech.OnInitListener;
import android.speech.tts.TextToSpeech.OnUtteranceCompletedListener;
import android.speech.tts.UtteranceProgressListener;
import android.support.v4.media.session.MediaSessionCompat;
import android.widget.Toast;

import com.foobnix.android.utils.IO;
import com.foobnix.android.utils.LOG;
import com.foobnix.android.utils.MyMath;
import com.foobnix.android.utils.ResultResponse;
import com.foobnix.android.utils.TxtUtils;
import com.foobnix.android.utils.Vibro;
import com.foobnix.mobi.parser.IOUtils;
import com.foobnix.mobi.parser.MobiParserIS;
import com.foobnix.model.AppBookmark;
import com.foobnix.model.AppSP;
import com.foobnix.model.AppState;
import com.foobnix.pdf.info.BookmarksData;
import com.foobnix.pdf.info.R;
import com.foobnix.pdf.info.model.BookCSS;
import com.foobnix.pdf.info.wrapper.DocumentController;
import com.foobnix.sys.TempHolder;
import com.github.axet.lamejni.Lame;

import com.foobnix.LibreraApp;

import org.greenrobot.eventbus.EventBus;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.DecimalFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Timer;
import java.util.TimerTask;

public class TTSEngine {

    public static final String FINISHED_SIGNAL = "Finished";
    public static final String STOP_SIGNAL = "Stoped";
    public static final String UTTERANCE_ID_DONE = "LirbiReader";
    public static final String WAV = ".wav";
    public static final String MP3 = ".mp3";
    private static final String TAG = "TTSEngine";
    private static TTSEngine INSTANCE = new TTSEngine();
    volatile TextToSpeech ttsEngine;
    volatile MediaPlayer mp;
    volatile UtteranceProgressListener utteranceListener;
    volatile OnUtteranceCompletedListener legacyListener;
    Timer mTimer;
    Object helpObject = new Object();
    HashMap<String, String> map = new HashMap<String, String>();
    HashMap<String, String> mapTemp = new HashMap<String, String>();
    /** char start of every readable token + its flat page word index per
     *  utterance id - used by onRangeStart to highlight the word being
     *  spoken in continuous (not word-by-word) reading with the system voice */
    private final java.util.Map<String, int[][]> ttsRangeIndex =
            new java.util.concurrent.ConcurrentHashMap<String, int[][]>();
    /** true after the system engine reported a successful init */
    private volatile boolean systemTtsReady = false;

    public boolean isInit() {
        return ttsEngine != null;
    }

    OnInitListener listener = new OnInitListener() {

        @Override public void onInit(int status) {
            LOG.d(TAG, "onInit", "SUCCESS", status == TextToSpeech.SUCCESS);
            systemTtsReady = status == TextToSpeech.SUCCESS;
            if (status == TextToSpeech.ERROR) {
                Toast.makeText(LibreraApp.context, R.string.msg_unexpected_error, Toast.LENGTH_LONG)
                     .show();
            }

        }
    };
    private String text = "";

    {
        map.put(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, UTTERANCE_ID_DONE);
    }

    {
        mapTemp.put(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "Temp");
    }

    public static TTSEngine get() {
        return INSTANCE;
    }

    public static String resolveCurrentPagePointerSnippet(DocumentController dc, int page0) {
        try {
            String bookPath = (dc != null && dc.getCurrentBook() != null)
                    ? dc.getCurrentBook().getPath()
                    : AppSP.get().lastBookPath;
            int totalPages = dc != null ? Math.max(1, dc.getPageCount()) : Math.max(1, AppSP.get().lastBookPageCount);
            String rawPageText = "";
            if (dc != null) {
                try {
                    rawPageText = TxtUtils.replaceHTMLforTTS(dc.getTextForPage(page0));
                } catch (Throwable ignored) {}
            }

            if (TxtUtils.isNotEmpty(bookPath) && TTSEngine.get().hasReadingMarkerForPage(bookPath, page0)) {
                int wIdx = TTSEngine.get().getReadingMarkerWordIndex();
                if (wIdx >= TtsPageElementNavigator.IMAGE_MARKER_BASE_INDEX) {
                    boolean ru = GemmaVoicePersona.isRussianLocale(dc != null ? dc.getActivity() : null);
                    return ru ? "Иллюстрация / схема на странице " + (page0 + 1)
                            : "Illustration / figure on page " + (page0 + 1);
                }
                List<org.ebookdroid.droids.mupdf.codec.TextWord> src = TTSEngine.get().getTTSSourceWords();
                if (src != null && wIdx >= 0 && wIdx < src.size()) {
                    int s = Math.max(0, wIdx - 10);
                    int e = Math.min(src.size() - 1, wIdx + 14);
                    StringBuilder sb = new StringBuilder();
                    for (int k = s; k <= e; k++) {
                        org.ebookdroid.droids.mupdf.codec.TextWord tw = src.get(k);
                        if (tw != null && TxtUtils.isNotEmpty(tw.getWord())) {
                            if (sb.length() > 0) sb.append(' ');
                            if (k == wIdx) sb.append('▸').append(tw.getWord());
                            else sb.append(tw.getWord());
                        }
                    }
                    if (sb.length() > 0) {
                        return "«" + sb.toString() + "»";
                    }
                }
            }

            NarratorContextTracker.StopSnapshot snap =
                    NarratorContextTracker.get().captureSnapshot(page0, totalPages, rawPageText);
            return NarratorContextTracker.buildPointerContextSnippet(snap, rawPageText);
        } catch (Throwable t) {
            return "";
        }
    }

    public static AppBookmark fastTTSBookmakr(DocumentController dc) {
        AppBookmark bookmark = fastTTSBookmakr(dc.getActivity(), dc.getCurrentBook()
                                                                   .getPath(), dc.getCurentPageFirst1(), dc.getPageCount());
        if (bookmark != null) {
            bookmark.pt = dc.getBookmarkText();
            bookmark.ptr = resolveCurrentPagePointerSnippet(dc, Math.max(0, dc.getCurentPageFirst1() - 1));
            BookmarksData.get().add(bookmark);
        }
        return bookmark;
    }

    public static AppBookmark fastTTSBookmakr(Context c, String bookPath, int page, int pages) {
        LOG.d("fastTTSBookmakr", page, pages);

        if (pages == 0) {
            LOG.d("fastTTSBookmakr skip");
            return null;
        }
        boolean hasBookmark = BookmarksData.get()
                                           .hasBookmark(bookPath, page, pages);

        if (!hasBookmark) {
            final AppBookmark bookmark =
                    new AppBookmark(bookPath, c.getString(R.string.fast_bookmark), MyMath.percent(page, pages));
            BookmarksData.get()
                         .add(bookmark);

            String TEXT = c.getString(R.string.fast_bookmark) + " " + TxtUtils.LONG_DASH1 + " " + c.getString(
                    R.string.page) + " " + page + "";
            Toast.makeText(c, TEXT, Toast.LENGTH_SHORT)
                 .show();
            return bookmark;
        }
        Vibro.vibrate();
        return null;

    }

    public static String engineToString(EngineInfo info) {
        return info.label;
    }

    public void shutdown() {
        LOG.d(TAG, "shutdown");
        synchronized (helpObject) {
            if (ttsEngine != null) {

                ttsEngine.shutdown();
            }
            ttsEngine = null;
        }

    }

    public TextToSpeech getTTS() {
        return getTTS(null);
    }

    public TextToSpeech getTTS(OnInitListener onLisnter) {
        if (LibreraApp.context == null) {
            return null;
        }

        synchronized (helpObject) {

            if (TTSEngine.get()
                         .isMp3() && mp == null) {
                TTSEngine.get()
                         .loadMP3(BookCSS.get()
                                         .mp3BookPathGet());
            }

            if (ttsEngine != null) {
                return ttsEngine;
            }
            if (onLisnter == null) {
                onLisnter = listener;
            }
            // The system default engine can point at a package that is no longer installed
            // (Android then logs "is not allowed to bind to private engine" and stays silent).
            // In that case pick an engine that is actually present instead of inheriting the
            // broken default.
            final String fallback = resolveUsableEngine(LibreraApp.context);
            if (fallback != null) {
                LOG.d(TAG, "default TTS engine unusable, falling back to", fallback);
                ttsEngine = new TextToSpeech(LibreraApp.context, onLisnter, fallback);
            } else {
                ttsEngine = new TextToSpeech(LibreraApp.context, onLisnter);
            }
            // A listener registered BEFORE the engine existed (setUtteranceProgress
            // ListenerCompat skipped the attach because ttsEngine was null) must
            // not be lost: word highlight depends on it from the very first page.
            if (utteranceListener != null) {
                try {
                    ttsEngine.setOnUtteranceProgressListener(utteranceListener);
                } catch (Throwable t) {
                    LOG.e(t);
                }
            }
        }

        return ttsEngine;

    }

    /**
     * @return package of an installed engine to use, or null when the system default is fine.
     */
    static String resolveUsableEngine(Context c) {
        try {
            final List<ResolveInfo> installed = c.getPackageManager()
                    .queryIntentServices(new Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0);
            if (installed == null || installed.isEmpty()) {
                return null;
            }

            String defaultEngine = null;
            try {
                defaultEngine = Settings.Secure.getString(c.getContentResolver(),
                        Settings.Secure.TTS_DEFAULT_SYNTH);
            } catch (Exception e) {
                LOG.e(e);
            }

            String google = null;
            String first = null;
            for (ResolveInfo info : installed) {
                if (info == null || info.serviceInfo == null) {
                    continue;
                }
                final String pkg = info.serviceInfo.packageName;
                if (first == null) {
                    first = pkg;
                }
                if ("com.google.android.tts".equals(pkg)) {
                    google = pkg;
                }
                if (pkg.equals(defaultEngine)) {
                    // The configured default is installed - leave the system to use it.
                    return null;
                }
            }
            return google != null ? google : first;
        } catch (Exception e) {
            LOG.e(e);
            return null;
        }
    }

    public synchronized boolean isShutdown() {
        return ttsEngine == null;
    }

    public void stop() {
        stop(null);
    }

    public boolean isSystemTtsReady() {
        return systemTtsReady && ttsEngine != null;
    }

    @TargetApi(Build.VERSION_CODES.ICE_CREAM_SANDWICH_MR1) public void stop(MediaSessionCompat mediaSessionCompat) {
        if (mediaSessionCompat != null) {
            mediaSessionCompat.setActive(false);
        }
        if (!AppState.get().allowOtherMusic) {
            try {

                TTSService.abandonAudioFocusCompat();
            } catch (Exception e) {
                LOG.e(e);
            }
        }

        LOG.d(TAG, "stop");
        stopEdgePlayback();
        ttsRangeIndex.clear();
        synchronized (helpObject) {

            if (ttsEngine != null) {
                if (Build.VERSION.SDK_INT >= 15) {
                    ttsEngine.setOnUtteranceProgressListener(null);
                } else {
                    ttsEngine.setOnUtteranceCompletedListener(null);
                }
                ttsEngine.stop();
            }
            EventBus.getDefault()
                    .post(new TtsStatus());
        }
    }

    public void stopDestroy() {
        LOG.d(TAG, "stop");
        stopEdgePlayback();
        clearReadingMarker();
        TxtUtils.dictHash = "";
        ttsRangeIndex.clear();
        systemTtsReady = false;
        synchronized (helpObject) {
            if (ttsEngine != null) {
                ttsEngine.shutdown();
            }
            ttsEngine = null;
        }
        AppSP.get().lastBookParagraph = 0;
    }

    public TextToSpeech setTTSWithEngine(String engine) {
        shutdown();
        synchronized (helpObject) {
            ttsEngine = new TextToSpeech(LibreraApp.context, listener, engine);
        }
        return ttsEngine;
    }

    /**
     * Stores the service's utterance listener (word highlight + page turns)
     * and forwards it to the system TextToSpeech.
     */
    public void setUtteranceProgressListenerCompat(UtteranceProgressListener l) {
        utteranceListener = l;
        if (ttsEngine != null) {
            if (Build.VERSION.SDK_INT >= 15) {
                ttsEngine.setOnUtteranceProgressListener(l);
            }
        }
    }

    public void setLegacyUtteranceListenerCompat(OnUtteranceCompletedListener l) {
        legacyListener = l;
        if (ttsEngine != null) {
            ttsEngine.setOnUtteranceCompletedListener(l);
        }
    }

    /**
     * Word boxes of the page currently being read (flat, reading order) plus
     * the number of leading tokens carried over from the previous page
     * (preText) - used to highlight the word being spoken in the book.
     */
    private volatile java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> ttsSourceWords;
    private volatile int ttsSourceOffset = 0;
    private volatile int ttsInitialPageWordOffset = 0;
    /** Active reading marker (word where playback paused or where user tapped on page). */
    private volatile String markerBookPath = null;
    private volatile int markerPage = -1;
    private volatile int markerWordIndex = -1;
    private volatile android.graphics.RectF markerWordRect = null;
    private volatile java.util.List<android.graphics.RectF> markerSentenceRects = null;

    /** bumped whenever the source word list is replaced (page change) - stale
     *  highlight events are dropped instead of marking the wrong page */
    private final java.util.concurrent.atomic.AtomicLong ttsWordEpoch =
            new java.util.concurrent.atomic.AtomicLong(0);

    private final java.util.concurrent.atomic.AtomicLong edgeSessionToken =
            new java.util.concurrent.atomic.AtomicLong(0);
    private final Object edgeLock = new Object();
    private volatile boolean edgeActive = false;
    private volatile boolean edgePreparing = false;
    private volatile MediaPlayer edgeMp = null;
    private volatile AudioTrack edgeAudioTrack = null;

    public long beginEdgeSession() {
        long token = edgeSessionToken.incrementAndGet();
        synchronized (edgeLock) {
            releaseEdgeMediaPlayerLocked();
            releaseEdgeAudioTrackLocked();
            edgeActive = true;
            edgePreparing = true;
        }
        return token;
    }

    public boolean isEdgeSessionValid(long token) {
        return edgeActive && edgeSessionToken.get() == token;
    }

    public void setEdgePreparing(long token, boolean preparing) {
        if (edgeSessionToken.get() == token) {
            edgePreparing = preparing;
        }
    }

    public void setEdgeMediaPlayer(long token, MediaPlayer player) {
        synchronized (edgeLock) {
            if (edgeSessionToken.get() != token || !edgeActive) {
                try {
                    if (player != null) player.release();
                } catch (Throwable ignored) {}
                return;
            }
            releaseEdgeMediaPlayerLocked();
            edgeMp = player;
        }
    }

    public void clearEdgeMediaPlayer(MediaPlayer expected) {
        synchronized (edgeLock) {
            if (edgeMp == expected) {
                releaseEdgeMediaPlayerLocked();
            }
        }
    }

    public void setEdgeAudioTrack(long token, AudioTrack track) {
        synchronized (edgeLock) {
            if (edgeSessionToken.get() != token || !edgeActive) {
                try {
                    if (track != null) track.release();
                } catch (Throwable ignored) {}
                return;
            }
            releaseEdgeAudioTrackLocked();
            edgeAudioTrack = track;
            edgePreparing = false;
        }
    }

    public void clearEdgeAudioTrack(AudioTrack expected) {
        synchronized (edgeLock) {
            if (edgeAudioTrack == expected) {
                edgeAudioTrack = null;
            }
        }
    }

    public void stopEdgePlayback() {
        edgeSessionToken.incrementAndGet();
        synchronized (edgeLock) {
            edgeActive = false;
            edgePreparing = false;
            releaseEdgeMediaPlayerLocked();
            releaseEdgeAudioTrackLocked();
        }
    }

    private void releaseEdgeAudioTrackLocked() {
        AudioTrack cur = edgeAudioTrack;
        edgeAudioTrack = null;
        if (cur != null) {
            try {
                cur.pause();
                cur.flush();
            } catch (Throwable ignored) {}
        }
    }

    private void releaseEdgeMediaPlayerLocked() {
        MediaPlayer cur = edgeMp;
        edgeMp = null;
        if (cur != null) {
            try {
                if (cur.isPlaying()) {
                    cur.stop();
                }
            } catch (Throwable ignored) {}
            try {
                cur.reset();
            } catch (Throwable ignored) {}
            try {
                cur.release();
            } catch (Throwable ignored) {}
        }
    }

    public void setReadingMarker(
            String bookPath,
            int page,
            int wordIndex,
            android.graphics.RectF wordRect,
            java.util.List<android.graphics.RectF> sentenceRects) {
        this.markerBookPath = bookPath;
        this.markerPage = page;
        this.markerWordIndex = wordIndex;
        this.markerWordRect = wordRect != null ? new android.graphics.RectF(wordRect) : null;
        if (sentenceRects != null && !sentenceRects.isEmpty()) {
            java.util.List<android.graphics.RectF> copy = new java.util.ArrayList<android.graphics.RectF>(sentenceRects.size());
            for (android.graphics.RectF r : sentenceRects) {
                if (r != null) copy.add(new android.graphics.RectF(r));
            }
            this.markerSentenceRects = copy;
        } else {
            this.markerSentenceRects = null;
        }
    }

    public void clearReadingMarker() {
        this.markerBookPath = null;
        this.markerPage = -1;
        this.markerWordIndex = -1;
        this.markerWordRect = null;
        this.markerSentenceRects = null;
    }

    public boolean hasReadingMarkerForPage(String bookPath, int page) {
        if (markerWordIndex < 0 || markerPage != page) {
            return false;
        }
        if (bookPath == null || markerBookPath == null) {
            return true;
        }
        return bookPath.equals(markerBookPath);
    }

    public int getReadingMarkerWordIndex() {
        return markerWordIndex;
    }

    public int getReadingMarkerPage() {
        return markerPage;
    }

    public android.graphics.RectF getReadingMarkerWordRect() {
        return markerWordRect;
    }

    public java.util.List<android.graphics.RectF> getReadingMarkerSentenceRects() {
        return markerSentenceRects;
    }

    public void setTTSSourceWords(final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> words,
                                  final int preTextTokens) {
        setTTSSourceWords(words, preTextTokens, 0);
    }

    public void setTTSSourceWords(final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> words,
                                  final int preTextTokens,
                                  final int initialPageWordOffset) {
        this.ttsSourceWords = words;
        this.ttsSourceOffset = Math.max(0, preTextTokens);
        this.ttsInitialPageWordOffset = Math.max(0, initialPageWordOffset);
        this.ttsWordEpoch.incrementAndGet();
    }

    public java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> getTTSSourceWords() {
        return ttsSourceWords;
    }

    /** epoch of the current page word list (changes on every page change) */
    public long getTTSWordEpoch() {
        return ttsWordEpoch.get();
    }

    /**
     * @return a copy of the page-word rectangle for the flat index, or null -
     * used to highlight the exact word being spoken without re-reading the
     * page on the UI thread.
     */
    public android.graphics.RectF getTTSWordRect(final int flat) {
        final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> src = ttsSourceWords;
        if (src == null || flat < 0 || flat >= src.size()) {
            return null;
        }
        return new android.graphics.RectF(src.get(flat));
    }

    /**
     * Computes merged line rectangles for the active sentence containing {@code flat},
     * enabling dual-layer TTS highlighting (soft sentence wash + active word pill).
     */
    public java.util.List<android.graphics.RectF> getTTSSentenceLineRects(final int flat) {
        return computeSentenceLineRects(ttsSourceWords, flat);
    }

    public static java.util.List<android.graphics.RectF> computeSentenceLineRects(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> src,
            final int flat) {
        final java.util.List<android.graphics.RectF> lines = new java.util.ArrayList<android.graphics.RectF>();
        if (src == null || flat < 0 || flat >= src.size()) {
            return lines;
        }
        // On pages whose text layer carries no sentence punctuation (scans, broken
        // extractions) a plain punctuation walk would wash the whole window - several
        // sentences at once. Clamp the span to one sentence's worth of words and stop
        // at paragraph gaps as well as at sentence punctuation.
        final int window = 16;
        int start = flat;
        int minStart = Math.max(0, flat - window);
        while (start > minStart) {
            String prev = src.get(start - 1).getWord();
            if (endsSentenceToken(prev) || isParagraphGap(src.get(start - 1), src.get(start))) {
                break;
            }
            start--;
        }
        int end = flat;
        int maxEnd = Math.min(src.size() - 1, flat + window);
        while (end < maxEnd) {
            String cur = src.get(end).getWord();
            if (endsSentenceToken(cur)) {
                break;
            }
            if (isParagraphGap(src.get(end), src.get(end + 1))) {
                break;
            }
            end++;
        }
        android.graphics.RectF curLine = null;
        for (int i = start; i <= end; i++) {
            org.ebookdroid.droids.mupdf.codec.TextWord w = src.get(i);
            if (w == null || w.right - w.left <= 0 || w.bottom - w.top <= 0) {
                continue;
            }
            if (curLine == null) {
                curLine = copyRect(w);
            } else {
                float midY = (w.top + w.bottom) * 0.5f;
                float lineH = Math.max(curLine.bottom - curLine.top, w.bottom - w.top);
                float curMidY = (curLine.top + curLine.bottom) * 0.5f;
                if (Math.abs(midY - curMidY) <= lineH * 0.65f && w.left >= curLine.left - lineH * 2f) {
                    curLine.union(w);
                } else {
                    lines.add(curLine);
                    curLine = copyRect(w);
                }
            }
        }
        if (curLine != null) {
            lines.add(curLine);
        }
        return lines;
    }

    /** field-wise copy: RectF's copy constructor is not usable in unit tests */
    private static android.graphics.RectF copyRect(final org.ebookdroid.droids.mupdf.codec.TextWord w) {
        final android.graphics.RectF r = new android.graphics.RectF();
        r.left = w.left;
        r.top = w.top;
        r.right = w.right;
        r.bottom = w.bottom;
        return r;
    }

    /** true when the vertical gap between two stacked words is a paragraph break,
     *  not a line wrap - a reliable sentence-ish boundary on pages with no
     *  sentence punctuation in the text layer */
    private static boolean isParagraphGap(final org.ebookdroid.droids.mupdf.codec.TextWord a,
                                          final org.ebookdroid.droids.mupdf.codec.TextWord b) {
        if (a == null || b == null) {
            return false;
        }
        float h = Math.max(a.bottom - a.top, b.bottom - b.top);
        return h > 0 && (b.top - a.bottom) > h * 1.2f;
    }

    /**
     * Slices {@code pageHTML} so reading begins at the {@code targetWordIdx}-th
     * word of {@code flatWords}, keeping word-highlight alignment 1:1 with the page.
     *
     * @return the sliced text starting at {@code targetWordIdx}, or {@code pageHTML}
     *         unchanged when {@code targetWordIdx <= 0} or no match is found.
     */
    public static String sliceTextFromWordIndex(
            final String pageHTML,
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> flatWords,
            final int targetWordIdx,
            final int[] matchedWordIdxOut) {
        if (matchedWordIdxOut != null && matchedWordIdxOut.length > 0) {
            matchedWordIdxOut[0] = 0;
        }
        if (TxtUtils.isEmpty(pageHTML) || flatWords == null || flatWords.isEmpty() || targetWordIdx <= 0) {
            return pageHTML;
        }
        final int clampedTarget = Math.min(targetWordIdx, flatWords.size() - 1);
        int pagePtr = 0;
        int scan = 0;
        final int len = pageHTML.length();
        while (scan < len) {
            while (scan < len && Character.isWhitespace(pageHTML.charAt(scan))) {
                scan++;
            }
            if (scan >= len) {
                break;
            }
            int tokenEnd = scan;
            while (tokenEnd < len && !Character.isWhitespace(pageHTML.charAt(tokenEnd))) {
                tokenEnd++;
            }
            String token = pageHTML.substring(scan, tokenEnd);
            if (!token.equals(TxtUtils.TTS_PAUSE)
                    && !token.equals(TxtUtils.TTS_SKIP)
                    && !token.equals(TxtUtils.TTS_STOP)
                    && !token.equals(TxtUtils.TTS_NEXT)) {
                String norm = normalizeWord(token);
                if (!norm.isEmpty()) {
                    int matched = matchWordInList(flatWords, norm, pagePtr, 6);
                    if (matched >= 0) {
                        if (matched >= clampedTarget) {
                            if (matchedWordIdxOut != null && matchedWordIdxOut.length > 0) {
                                matchedWordIdxOut[0] = matched;
                            }
                            return pageHTML.substring(scan);
                        }
                        pagePtr = matched + 1;
                    }
                }
            }
            scan = tokenEnd;
        }
        return pageHTML;
    }

    public static int matchWordInList(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> src,
            final String normToken,
            final int ptr,
            final int window) {
        if (src == null || normToken == null || normToken.isEmpty() || ptr < 0 || ptr >= src.size()) {
            return -1;
        }
        final int limit = Math.min(src.size(), ptr + Math.max(1, window));
        for (int k = ptr; k < limit; k++) {
            org.ebookdroid.droids.mupdf.codec.TextWord tw = src.get(k);
            if (tw == null) continue;
            String wn = normalizeWord(tw.getWord());
            if (wn.isEmpty()) continue;
            if (tokensMatchAtOffset(normToken, wn, k - ptr)) {
                return k;
            }
        }
        return -1;
    }

    /**
     * Safe token comparison that prevents short words ("и", "в", "на", "по", "не", "of", "in", "to")
     * or expanded numbers/abbreviations from prefix-matching unrelated longer words further down the page!
     * Prefix matching is allowed strictly on adjacent/hyphen-split words (offset <= 2) or >=4-char stems.
     */
    static boolean tokensMatchAtOffset(final String spokenNorm, final String sourceNorm, final int offset) {
        if (spokenNorm == null || sourceNorm == null || spokenNorm.isEmpty() || sourceNorm.isEmpty()) {
            return false;
        }
        if (spokenNorm.equals(sourceNorm)) {
            return true;
        }
        // Decimal integer equivalence (e.g. Gemma normalizes printed "5.0" / "5,0" -> spoken "5")
        if (offset <= 2 && spokenNorm.length() < sourceNorm.length()
                && isAllDigits(spokenNorm) && isAllDigits(sourceNorm)
                && sourceNorm.startsWith(spokenNorm) && isAllZerosFrom(sourceNorm, spokenNorm.length())) {
            return true;
        }
        final int minLen = Math.min(spokenNorm.length(), sourceNorm.length());
        if (offset <= 2) {
            // Immediate neighbor: allow >=3-char prefix (or 2-char hyphen fragment when the other half isn't huge)
            if (minLen >= 3 && (spokenNorm.startsWith(sourceNorm) || sourceNorm.startsWith(spokenNorm))) {
                return true;
            }
            if (minLen == 2 && Math.max(spokenNorm.length(), sourceNorm.length()) <= 7
                    && (spokenNorm.startsWith(sourceNorm) || sourceNorm.startsWith(spokenNorm))) {
                return true;
            }
            // Single-letter unit symbol expansion right at the unit position (e.g. "m" -> "meters",
            // "м" -> "метров", "s" -> "seconds", "с" -> "секунд", "g" -> "grams")
            if (minLen == 1 && sourceNorm.length() == 1 && spokenNorm.length() >= 4
                    && Character.isLetter(sourceNorm.charAt(0))
                    && spokenNorm.charAt(0) == sourceNorm.charAt(0)) {
                return true;
            }
            return false;
        }
        // Beyond immediate neighbor (offset > 2): require substantial >=4-char shared stem to avoid jumping!
        return minLen >= 4 && (spokenNorm.startsWith(sourceNorm) || sourceNorm.startsWith(spokenNorm));
    }

    private static boolean isAllDigits(final String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static boolean isAllZerosFrom(final String s, final int fromIdx) {
        if (fromIdx >= s.length()) return false;
        for (int i = fromIdx; i < s.length(); i++) {
            if (s.charAt(i) != '0') return false;
        }
        return true;
    }

    /**
     * Maps every Edge TTS word-boundary token to its SOURCE word index (the pre-expansion
     * model output, whitespace tokens in order). Expansion-injected spoken words (symbol/unit
     * phrases like "\u0431\u043e\u043b\u044c\u0448\u0435 \u0438\u043b\u0438 \u0440\u0430\u0432\u043d\u043e" for "\u2265", "\u043c\u0435\u0442\u0440\u043e\u0432" for "\u043c", spoken number
     * words for "1905") attach to the source word that spawned them WITHOUT consuming it, so
     * they inherit that word's page position instead of being text-matched against printed
     * words. Direct text-matching of injected words is exactly what raced the highlight cursor
     * ahead of the speech (2026-12-19 "reads the top, highlights the bottom" bug).
     *
     * @return array of length {@code boundaries.size()}; each entry is a source word index or -1
     */
    public static int[] mapBoundariesToSourceWords(
            final java.util.List<String> srcRaw,
            final java.util.List<EdgeTtsClient.WordBoundary> boundaries) {
        final int m = boundaries == null ? 0 : boundaries.size();
        final int[] srcIdx = new int[m];
        java.util.Arrays.fill(srcIdx, -1);
        final int n = srcRaw == null ? 0 : srcRaw.size();
        if (m == 0 || n == 0) {
            return srcIdx;
        }
        final String[] srcNorms = new String[n];
        for (int k = 0; k < n; k++) {
            srcNorms[k] = normalizeWord(srcRaw.get(k));
        }
        int i = 0;
        int lastMatch = -1;
        boolean lastMatchLoose = false;
        for (int j = 0; j < m; j++) {
            EdgeTtsClient.WordBoundary wb = boundaries.get(j);
            String bn = wb != null ? normalizeWord(wb.text) : "";
            if (bn.isEmpty()) {
                continue;
            }
            if (i < n && diffWordsLooselyEqual(srcNorms[i], bn)) {
                lastMatchLoose = !srcNorms[i].equals(bn); // loose = decimal-tail/stem ("5.0" -> "5")
                lastMatch = i;
                srcIdx[j] = i;
                i++;
                continue;
            }
            int found = -1;
            int lim = Math.min(n, i + 3);
            for (int k = i + 1; k < lim; k++) {
                if (diffWordsLooselyEqual(srcNorms[k], bn)) {
                    found = k;
                    break;
                }
            }
            if (found >= 0) {
                lastMatchLoose = !srcNorms[found].equals(bn);
                lastMatch = found;
                srcIdx[j] = found;
                i = found + 1;
            } else if (lastMatchLoose && lastMatch == i - 1) {
                // Tail of a loose/decimal match: "5.0" is spoken "5" + "\u043d\u043e\u043b\u044c" - the tail words ride
                // the ALREADY-consumed parent ("5.0"), not the upcoming word ("\u043c\u043c").
                srcIdx[j] = lastMatch;
                lastMatchLoose = false;
            } else {
                // Expansion-injected (or TTS-split) token: attach to the CURRENT source word
                // without consuming it - several injected words share one parent ("\u0431\u043e\u043b\u044c\u0448\u0435", "\u0438\u043b\u0438",
                // "\u0440\u0430\u0432\u043d\u043e" all ride the symbol word they were expanded from).
                srcIdx[j] = i < n ? i : -1;
            }
        }
        return srcIdx;
    }

    /**
     * Full spoken-token -> page-word mapping for one narration segment: boundaries are routed
     * through their SOURCE words ({@link #mapBoundariesToSourceWords}), and the source words -
     * which are near-verbatim with the printed page - are aligned to the page word boxes in a
     * single monotonic pass. Injected words therefore follow their source word's page box
     * (highlighting "\u043c" while "\u043c\u0435\u0442\u0440\u043e\u0432" is spoken) and can never false-match printed words
     * elsewhere on the page.
     */
    public static int[] mapSegmentBoundariesToPage(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> pageWords,
            final java.util.List<EdgeTtsClient.WordBoundary> boundaries,
            final String sourceText,
            final int startPtr,
            final boolean afterVisual,
            final int[] nextPtrOut) {
        return mapSegmentBoundariesToPage(pageWords, boundaries, sourceText, startPtr,
                afterVisual, nextPtrOut, 0);
    }

    /**
     * @param startBoundaryIdx resume support: alignment of source words anchors at the SOURCE
     *                         word of the first boundary from this index (mid-segment resume),
     *                         never at source word 0, so earlier source words cannot consume
     *                         page boxes at/after the resume point and shift the mapping.
     */
    public static int[] mapSegmentBoundariesToPage(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> pageWords,
            final java.util.List<EdgeTtsClient.WordBoundary> boundaries,
            final String sourceText,
            final int startPtr,
            final boolean afterVisual,
            final int[] nextPtrOut,
            final int startBoundaryIdx) {
        return mapSegmentBoundariesToPage(pageWords, boundaries, sourceText, startPtr,
                afterVisual, nextPtrOut, startBoundaryIdx, null);
    }

    /**
     * @param segBox the segment's own paragraph box on the page (normalized 0..1, may be null).
     *               When the cursor-based alignment freezes (new section of the page, two-column
     *               exercise lists whose extracted order interleaves columns while the speech
     *               reads them column by column), the segment's words are re-aligned inside this
     *               box - in extraction order, line order, and column-split orders - so the
     *               highlight follows the spoken column instead of freezing at the section start.
     */
    public static int[] mapSegmentBoundariesToPage(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> pageWords,
            final java.util.List<EdgeTtsClient.WordBoundary> boundaries,
            final String sourceText,
            final int startPtr,
            final boolean afterVisual,
            final int[] nextPtrOut,
            final int startBoundaryIdx,
            final android.graphics.RectF segBox) {
        return mapSegmentBoundariesToPage(pageWords, boundaries, sourceText, startPtr,
                afterVisual, nextPtrOut, startBoundaryIdx, segBox, null);
    }

    /**
     * @param hlAnchors the AI highlight plan: 2-4 phrases copied verbatim from the printed page
     *                  (the segment's first/last printed words). When they verify against the
     *                  page, they are AUTHORITATIVE: the segment's words are confined to the
     *                  resolved range and aligned there in four orders. Unverifiable plans fall
     *                  back to the heuristic pipeline below.
     */
    public static int[] mapSegmentBoundariesToPage(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> pageWords,
            final java.util.List<EdgeTtsClient.WordBoundary> boundaries,
            final String sourceText,
            final int startPtr,
            final boolean afterVisual,
            final int[] nextPtrOut,
            final int startBoundaryIdx,
            final android.graphics.RectF segBox,
            final String[] hlAnchors) {
        return mapSegmentBoundariesToPage(pageWords, boundaries, sourceText, startPtr, afterVisual,
                nextPtrOut, startBoundaryIdx, segBox, hlAnchors, null);
    }

    /**
     * @param hlMap translation word map: [printed phrase, spoken phrase] pairs (translation
     *              mode). The printed side locates page words verbatim, the spoken side ties
     *              them to the translated narration, so the word-by-word highlight survives
     *              the language gap (German book read in Russian etc.).
     */
    public static int[] mapSegmentBoundariesToPage(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> pageWords,
            final java.util.List<EdgeTtsClient.WordBoundary> boundaries,
            final String sourceText,
            final int startPtr,
            final boolean afterVisual,
            final int[] nextPtrOut,
            final int startBoundaryIdx,
            final android.graphics.RectF segBox,
            final String[] hlAnchors,
            final String[][] hlMap) {
        final int m = boundaries == null ? 0 : boundaries.size();
        final int[] mapped = new int[m];
        java.util.Arrays.fill(mapped, -1);
        if (m == 0) {
            return mapped;
        }
        final java.util.ArrayList<String> srcRaw = new java.util.ArrayList<String>();
        if (sourceText != null && !sourceText.trim().isEmpty()) {
            for (final String w : sourceText.trim().split("\\s+")) {
                if (!w.isEmpty()) {
                    srcRaw.add(w);
                }
            }
        }
        // Safety valve: when the source has no words (unknown provenance) or the tokenizations
        // are wildly different (CJK source "words" are whole clauses split differently by the
        // TTS - boundaries far outnumber source tokens), fall back to the legacy direct
        // text-matching pipeline on the resume slice.
        if (srcRaw.isEmpty() || pageWords == null || pageWords.isEmpty()
                || m > srcRaw.size() * 2 + 2) {
            List<EdgeTtsClient.WordBoundary> slice = startBoundaryIdx > 0
                    ? boundaries.subList(Math.min(startBoundaryIdx, m), m)
                    : boundaries;
            int[] legacy = preAlignSegmentBoundaries(pageWords, slice, startPtr, afterVisual, nextPtrOut);
            if (startBoundaryIdx == 0) {
                return legacy;
            }
            System.arraycopy(legacy, 0, mapped, Math.min(startBoundaryIdx, m), legacy.length);
            return mapped;
        }

        // PASS 2 first: spoken boundaries -> source words (full streams, order-true).
        int[] srcIdx = mapBoundariesToSourceWords(srcRaw, boundaries);

        // Resume anchor: the earliest source word spoken from startBoundaryIdx onward.
        int s0 = Integer.MAX_VALUE;
        for (int j2 = Math.max(0, Math.min(startBoundaryIdx, m - 1)); j2 < m; j2++) {
            if (srcIdx[j2] >= 0 && srcIdx[j2] < s0) {
                s0 = srcIdx[j2];
            }
        }
        if (s0 == Integer.MAX_VALUE) {
            s0 = 0;
        }

        // TIER 0a - translation word map (translation mode): the model attached [printed,
        // spoken] phrase pairs tying the translated narration to the printed page words, so a
        // German book read in Russian keeps the live word-by-word highlight on the German text.
        if (hlMap != null && hlMap.length > 0 && pageWords != null && !pageWords.isEmpty()) {
            int[] mapPageOfSrc = buildTranslationMapAlignment(pageWords, srcRaw, hlMap, startPtr);
            if (mapPageOfSrc == null && hlAnchors != null && hlAnchors.length > 0) {
                mapPageOfSrc = sweepAnchorRegionForTranslation(pageWords, srcRaw.size(), hlAnchors, startPtr);
            }
            if (mapPageOfSrc != null) {
                int from = Math.max(0, Math.min(s0, srcRaw.size()));
                int[] mapTail = java.util.Arrays.copyOfRange(mapPageOfSrc, from, srcRaw.size());
                int maxG = -1;
                for (int v : mapTail) {
                    if (v > maxG) {
                        maxG = v;
                    }
                }
                if (nextPtrOut != null && nextPtrOut.length > 0 && maxG >= 0) {
                    nextPtrOut[0] = Math.max(nextPtrOut[0], Math.max(startPtr, maxG + 1));
                }
                for (int j = 0; j < m; j++) {
                    int s = srcIdx[j];
                    if (s >= from && s - from < mapTail.length && mapTail[s - from] >= 0) {
                        mapped[j] = mapTail[s - from];
                    }
                }
                return mapped;
            }
        }

        // PASS 1 input: source words [s0..] as pseudo boundaries. Source words include symbol
        // tokens (">=", "^2"), matched positionally against identical symbol words on the page
        // (empty-norm zip inside preAlignSegmentBoundaries).
        java.util.List<EdgeTtsClient.WordBoundary> pseudo =
                new java.util.ArrayList<EdgeTtsClient.WordBoundary>(srcRaw.size() - s0);
        for (int k = s0; k < srcRaw.size(); k++) {
            pseudo.add(new EdgeTtsClient.WordBoundary(0L, 0L, srcRaw.get(k)));
        }
        final String[] srcNormsTail = new String[pseudo.size()];
        for (int t = 0; t < pseudo.size(); t++) {
            srcNormsTail[t] = normalizeWord(pseudo.get(t).text);
        }

        // TIER 0 - AI highlight plan (authoritative when verifiable): the model attached
        // verbatim phrases of the printed page to this segment; they locate the segment's own
        // words exactly - including two-column exercise blocks and sections after big gaps -
        // so no cursor guessing is involved at all.
        int[] planMap = null;
        int planEnd = -1;
        if (hlAnchors != null && hlAnchors.length > 0 && pageWords != null) {
            int[] range = resolveAnchorWordRange(pageWords, hlAnchors, startPtr);
            if (range != null) {
                java.util.ArrayList<Integer> planRegion = new java.util.ArrayList<Integer>();
                for (int g = Math.max(0, range[0]); g <= range[1] && g < pageWords.size(); g++) {
                    if (pageWords.get(g) != null) {
                        planRegion.add(g);
                    }
                }
                planMap = bestRegionAlignment(pageWords, planRegion, pseudo, afterVisual, srcNormsTail);
                planEnd = range[1];
            }
        }

        final int[] nextPtr1 = new int[]{0};
        int[] pageOfSrcTail;
        if (planMap != null && !alignmentNeedsRecovery(planMap, srcNormsTail)) {
            pageOfSrcTail = planMap;
            nextPtr1[0] = Math.max(startPtr, planEnd + 1);
        } else {
            pageOfSrcTail = preAlignSegmentBoundaries(pageWords, pseudo, startPtr, afterVisual, nextPtr1);

            // TIER 2 - region confinement: if the cursor-based alignment froze (section boundary,
            // overshot cursor, or a two-column exercise list whose extraction order interleaves the
            // columns while the speech reads column-by-column), re-align the source words inside
            // the segment's own box in four orders.
            if (segBox != null && alignmentNeedsRecovery(pageOfSrcTail, srcNormsTail)) {
                final float pad = 0.012f;
                final float cl = segBox.left - pad, cr = segBox.right + pad;
                final float ct = segBox.top - pad, cb = segBox.bottom + pad;
                final java.util.ArrayList<Integer> regionGlobal = new java.util.ArrayList<Integer>();
                for (int g = 0; g < pageWords.size(); g++) {
                    org.ebookdroid.droids.mupdf.codec.TextWord tw = pageWords.get(g);
                    if (tw == null) {
                        continue;
                    }
                    float cx = (tw.left + tw.right) / 2f;
                    float cy = (tw.top + tw.bottom) / 2f;
                    if (cx >= cl && cx <= cr && cy >= ct && cy <= cb) {
                        regionGlobal.add(g);
                    }
                }
                int[] regionMap = bestRegionAlignment(pageWords, regionGlobal, pseudo, afterVisual, srcNormsTail);
                if (regionMap != null
                        && matchedNonEmptyCount(regionMap, srcNormsTail)
                                > matchedNonEmptyCount(pageOfSrcTail, srcNormsTail)) {
                    pageOfSrcTail = regionMap;
                    int maxG = -1;
                    for (int v : pageOfSrcTail) {
                        if (v > maxG) {
                            maxG = v;
                        }
                    }
                    nextPtr1[0] = Math.max(nextPtr1[0], maxG + 1);
                }
            }

            // If the AI plan produced MORE matches than the heuristic pipeline (e.g. the box was
            // wrong but the anchors were right), the plan still wins.
            if (planMap != null
                    && matchedNonEmptyCount(planMap, srcNormsTail)
                            > matchedNonEmptyCount(pageOfSrcTail, srcNormsTail)) {
                pageOfSrcTail = planMap;
                nextPtr1[0] = Math.max(nextPtr1[0], planEnd + 1);
            }
        }
        if (nextPtrOut != null && nextPtrOut.length > 0) {
            nextPtrOut[0] = Math.max(nextPtrOut[0], nextPtr1[0]);
        }

        // Compose: boundary -> source word -> page word.
        for (int j = 0; j < m; j++) {
            int s = srcIdx[j];
            if (s >= s0 && s - s0 < pageOfSrcTail.length && pageOfSrcTail[s - s0] >= 0) {
                mapped[j] = pageOfSrcTail[s - s0];
            }
        }
        return mapped;
    }

    /**
     * Translation-mode alignment: {@code hlMap} holds [printed phrase (verbatim from the page),
     * spoken phrase (verbatim from the translated narration)] pairs in reading order. Each
     * printed phrase resolves to its page word range (the occurrence nearest the running hint)
     * and each spoken phrase to its source-word span; the span is distributed monotonically
     * over the range (first word -> range start, last word -> range end).
     *
     * @return one page index per source word ({@code -1} where unmapped), or {@code null} when
     *         any pair fails to verify (malformed map or mangled quotes) so the heuristic
     *         tiers take over.
     */
    static int[] buildTranslationMapAlignment(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> pageWords,
            final java.util.List<String> srcRaw,
            final String[][] hlMap,
            final int hintPtr) {
        final int n = srcRaw == null ? 0 : srcRaw.size();
        if (n == 0 || hlMap == null || hlMap.length == 0 || pageWords == null || pageWords.isEmpty()) {
            return null;
        }
        final String[] srcNorms = new String[n];
        for (int i = 0; i < n; i++) {
            srcNorms[i] = normalizeWord(srcRaw.get(i));
        }
        // Phase 1: locate every pair's source span. Only the PRINTED side must verify against
        // the page - the spoken side may be reworded slightly by the model, so it falls back to
        // word-count estimation at the cursor (the pairs cover the segment in reading order).
        // Rows: {srcStart, srcLen, pageStart, pageEnd}; pageStart == -1 for unverified pairs.
        final java.util.ArrayList<int[]> rows = new java.util.ArrayList<int[]>();
        int srcCursor = 0;
        int pageHint = Math.max(0, hintPtr);
        int goodCount = 0;
        for (String[] pair : hlMap) {
            if (pair == null || pair.length < 2) {
                continue;
            }
            String printed = pair[0] == null ? "" : pair[0].trim();
            String spoken = pair[1] == null ? "" : pair[1].trim();
            if (printed.isEmpty() || spoken.isEmpty() || srcCursor >= n) {
                continue;
            }
            java.util.ArrayList<String> spokenWords = new java.util.ArrayList<String>();
            for (String w : spoken.split("\\s+")) {
                if (!w.isEmpty()) {
                    spokenWords.add(w);
                }
            }
            if (spokenWords.isEmpty()) {
                continue;
            }
            final String[] spokenNorms = new String[spokenWords.size()];
            for (int i = 0; i < spokenWords.size(); i++) {
                spokenNorms[i] = normalizeWord(spokenWords.get(i));
            }
            int spanStart = locateSpan(srcNorms, spokenNorms, srcCursor);
            if (spanStart < 0) {
                spanStart = srcCursor;
            }
            int spanLen = Math.min(spokenNorms.length, n - spanStart);
            if (spanLen <= 0) {
                continue;
            }
            int[] printedRange = resolveAnchorWordRange(pageWords, new String[]{printed}, pageHint);
            int pStart = -1;
            int pEnd = -1;
            if (printedRange != null) {
                pStart = printedRange[0];
                pEnd = printedRange[1];
                pageHint = pEnd + 1;
                goodCount++;
            }
            rows.add(new int[]{spanStart, spanLen, pStart, pEnd});
            srcCursor = spanStart + spanLen;
        }
        if (goodCount == 0) {
            return null;
        }
        // Phase 2: place the verified pairs, then fill the unverified gaps monotonically
        // between them (or hold at the nearest verified word at the segment edges). ONE bad
        // pair can no longer freeze the whole segment's highlight.
        final int[] pageOfSrc = new int[n];
        java.util.Arrays.fill(pageOfSrc, -1);
        int lastGoodSrc = -1;
        int lastGoodPage = -1;
        int firstGoodSrc = -1;
        int firstGoodPage = -1;
        for (int[] row : rows) {
            if (row[2] < 0) {
                continue;
            }
            final int s0r = row[0], spanLen = row[1], pStart = row[2], pLen = row[3] - row[2] + 1;
            for (int i = 0; i < spanLen; i++) {
                int offset = spanLen == 1 ? 0 : (int) ((long) i * (pLen - 1) / (spanLen - 1));
                pageOfSrc[s0r + i] = pStart + offset;
            }
            if (firstGoodSrc < 0) {
                firstGoodSrc = s0r;
                firstGoodPage = pStart;
            }
            if (lastGoodSrc >= 0 && s0r > lastGoodSrc + 1) {
                fillTranslationGap(pageOfSrc, lastGoodSrc + 1, s0r - 1, lastGoodPage, pStart);
            }
            lastGoodSrc = s0r + spanLen - 1;
            lastGoodPage = pStart + pLen - 1;
        }
        for (int i = 0; i < n; i++) {
            if (pageOfSrc[i] < 0) {
                pageOfSrc[i] = i < firstGoodSrc ? firstGoodPage : lastGoodPage;
            }
        }
        return pageOfSrc;
    }

    /** Fills an unverified source span monotonically between two verified page anchors. */
    private static void fillTranslationGap(int[] pageOfSrc, int srcFrom, int srcTo, int pageFrom, int pageTo) {
        final int spanLen = srcTo - srcFrom + 1;
        final int lo = pageFrom + 1;
        final int hi = pageTo - 1;
        for (int i = 0; i < spanLen; i++) {
            final int idx = srcFrom + i;
            if (idx < 0 || idx >= pageOfSrc.length) {
                break;
            }
            if (hi < lo) {
                pageOfSrc[idx] = pageFrom;
            } else {
                int offset = spanLen == 1 ? 0 : (int) ((long) i * (hi - lo) / (spanLen - 1));
                pageOfSrc[idx] = lo + offset;
            }
        }
    }

    /** Contiguous loose-word span search; -1 when the phrase cannot be found from the cursor. */
    private static int locateSpan(final String[] srcNorms, final String[] spokenNorms, final int from) {
        final int n = srcNorms.length;
        for (int p = Math.max(0, from); p + spokenNorms.length <= n; p++) {
            boolean hit = true;
            for (int i = 0; i < spokenNorms.length; i++) {
                if (!diffWordsLooselyEqual(srcNorms[p + i], spokenNorms[i])) {
                    hit = false;
                    break;
                }
            }
            if (hit) {
                return p;
            }
        }
        return -1;
    }

    /**
     * Last-resort translation-mode alignment: when EVERY `map` pair failed to verify, the `hl`
     * anchors still locate the segment's page region - sweep the spoken words monotonically
     * across that region (first word at the region start, last word at its end) so the live
     * highlight keeps moving instead of freezing on a bad model output.
     */
    static int[] sweepAnchorRegionForTranslation(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> pageWords,
            final int srcCount,
            final String[] hlAnchors,
            final int hintPtr) {
        if (srcCount <= 0 || pageWords == null || hlAnchors == null || hlAnchors.length == 0) {
            return null;
        }
        int[] range = resolveAnchorWordRange(pageWords, hlAnchors, Math.max(0, hintPtr));
        if (range == null) {
            return null;
        }
        final int pStart = Math.max(0, range[0]);
        final int pEnd = Math.min(pageWords.size() - 1, range[1]);
        if (pEnd < pStart) {
            return null;
        }
        final int[] pageOfSrc = new int[srcCount];
        for (int i = 0; i < srcCount; i++) {
            int offset = srcCount == 1 ? 0 : (int) ((long) i * (pEnd - pStart) / (srcCount - 1));
            pageOfSrc[i] = pStart + offset;
        }
        return pageOfSrc;
    }

    /** Loose equality for the source-vs-spoken word diff (exact, decimal-tail, or >=3-char stem). */
    static boolean diffWordsLooselyEqual(final String aNorm, final String bNorm) {
        if (aNorm == null || bNorm == null || aNorm.isEmpty() || bNorm.isEmpty()) {
            return false;
        }
        if (aNorm.equals(bNorm)) {
            return true;
        }
        if (isAllDigits(aNorm) && isAllDigits(bNorm)) {
            String s = aNorm.length() <= bNorm.length() ? aNorm : bNorm;
            String l = aNorm.length() <= bNorm.length() ? bNorm : aNorm;
            return l.startsWith(s) && isAllZerosFrom(l, s.length());
        }
        final int minLen = Math.min(aNorm.length(), bNorm.length());
        return minLen >= 3 && (aNorm.startsWith(bNorm) || bNorm.startsWith(aNorm));
    }

    /**
     * Pre-aligns an ordered list of Edge TTS {@link EdgeTtsClient.WordBoundary} tokens for a single
     * spoken {@code text} segment against the page's {@code TextWord} boxes starting at {@code startPtr}.
     *
     * <p>Why pre-alignment fixes paragraph jumping:
     * <ul>
     *   <li>Unmatched spoken tokens (numbers expanded into multiple words like "1905" -> "тысяча девятьсот пятом",
     *       abbreviations, symbols) return {@code -1} (hold previous word pill) instead of scanning 25-35 words
     *       into the next paragraph or flashing an imprecise paragraph {@code seg.box}.</li>
     *   <li>Any candidate jump of {@code >= 4} source words (e.g. skipping an unread figure caption between
     *       paragraphs) is accepted ONLY when corroborated by lookahead: at least one of the next two spoken
     *       boundaries must match within the next 4 source words after the jump target! A stray short word
     *       ("в", "на", "и", "the") in the next paragraph can never pull the highlight across paragraphs.</li>
     *   <li>Guaranteed strictly monotonic non-decreasing page word indices across the entire segment and page.</li>
     * </ul>
     *
     * @param src           page word boxes in reading order
     * @param boundaries    Edge TTS word boundaries for the segment
     * @param startPtr      current page word pointer (from end of previous text segment or marker)
     * @param afterVisual   true if a {@code visual} illustration segment was spoken right before this segment
     *                      (meaning a figure caption of up to ~40 words may have been intentionally skipped)
     * @param nextPtrOut    optional 1-element array receiving the updated {@code alignPtr} after this segment
     * @return array of length {@code boundaries.size()} mapping each boundary index to a {@code src} index or {@code -1}
     */
    public static int[] preAlignSegmentBoundaries(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> src,
            final java.util.List<EdgeTtsClient.WordBoundary> boundaries,
            final int startPtr,
            final boolean afterVisual,
            final int[] nextPtrOut) {
        int[] mapped = preAlignCore(src, boundaries, startPtr, afterVisual, nextPtrOut);
        final String[] norms = wordNorms(boundaries);
        if (alignmentNeedsRecovery(mapped, norms)) {
            // The segment essentially failed to anchor at/after the cursor: the cursor may have
            // overshot earlier (a trap word matched ahead with corroboration), or printed text the
            // model did not speak created a gap wider than the resync window (a new section on the
            // page). Re-anchor on the best matching window of the whole page - this is what keeps
            // the highlight alive when the narration moves into the next section.
            final int anchorIdx = findBestAnchorWindow(src, norms, startPtr);
            if (anchorIdx >= 0 && anchorIdx != startPtr) {
                int[] retryPtr = new int[]{anchorIdx};
                int[] retry = preAlignCore(src, boundaries, anchorIdx, afterVisual, retryPtr);
                if (matchedNonEmptyCount(retry, norms) > matchedNonEmptyCount(mapped, norms)) {
                    if (nextPtrOut != null && nextPtrOut.length > 0) {
                        nextPtrOut[0] = retryPtr[0];
                    }
                    return retry;
                }
            }
        }
        return mapped;
    }

    private static int[] preAlignCore(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> src,

            final java.util.List<EdgeTtsClient.WordBoundary> boundaries,
            final int startPtr,
            final boolean afterVisual,
            final int[] nextPtrOut) {
        final int n = boundaries == null ? 0 : boundaries.size();
        final int[] mapped = new int[n];
        java.util.Arrays.fill(mapped, -1);
        int ptr = Math.max(0, startPtr);
        if (nextPtrOut != null && nextPtrOut.length > 0) {
            nextPtrOut[0] = ptr;
        }
        if (n == 0 || src == null || src.isEmpty() || ptr >= src.size()) {
            return mapped;
        }

        final String[] norms = new String[n];
        for (int i = 0; i < n; i++) {
            EdgeTtsClient.WordBoundary wb = boundaries.get(i);
            norms[i] = wb != null ? normalizeWord(wb.text) : "";
        }

        boolean allowCaptionSkip = afterVisual;
        for (int i = 0; i < n && ptr < src.size(); i++) {
            final String norm = norms[i];
            if (norm.isEmpty()) {
                // Symbol/punctuation token ("\u2265", "\u00b2", ","): zip positionally with an identical
                // symbol word on the page so formula tokens anchor exactly where they belong.
                org.ebookdroid.droids.mupdf.codec.TextWord atPtr = src.get(ptr);
                if (atPtr != null && atPtr.getWord() != null
                        && normalizeWord(atPtr.getWord()).isEmpty()
                        && atPtr.getWord().trim().equals(boundaries.get(i) != null
                                ? String.valueOf(boundaries.get(i).text).trim() : "")) {
                    mapped[i] = ptr;
                    ptr++;
                }
                continue;
            }

            // 1. Tight local window [ptr, ptr + 4): normal word-by-word sequential progression
            //    (handles joined hyphenations, punctuation tokens, and 1-2 word OCR splits).
            //    Note: When `allowCaptionSkip` is true (the very first words of a paragraph right after
            //    a `visual` segment where a figure caption at `ptr` may have been skipped), any jump of
            //    >= 1 word (or any match inside a caption that starts with "Рис." / "Fig.") MUST still
            //    pass phrase lookahead so a stray word inside the skipped caption never traps `ptr`!
            int localWindow = allowCaptionSkip ? 1 : 4;
            int localMatch = matchWordInList(src, norm, ptr, localWindow);
            if (localMatch >= 0 && (!allowCaptionSkip || isCorroboratedByLookahead(src, norms, i, localMatch))) {
                // Guard against a short common word ("и", "в", "the") at offset 2..3 stealing a match
                // when the NEXT spoken token actually matches right at ptr or ptr + 1 (e.g. "1905" skipped)!
                if (localMatch > ptr + 1 && norm.length() <= 3 && i + 1 < n && !norms[i + 1].isEmpty()) {
                    int nextImmediate = matchWordInList(src, norms[i + 1], ptr, localMatch - ptr);
                    if (nextImmediate >= 0) {
                        continue;
                    }
                }
                mapped[i] = localMatch;
                ptr = localMatch + 1;
                allowCaptionSkip = false;
                continue;
            }

            // 2. Medium/wide resync window ONLY when corroborated by phrase lookahead!
            //    - Normal text: up to 14 words ahead (handles multi-token citations/formulas or dropped junk).
            //    - Right after a `visual` illustration segment: up to 48 words ahead so an intentionally
            //      skipped figure caption ("Рис. 1.2: ...") is cleanly stepped over ONLY when the next
            //      paragraph's opening phrase genuinely matches!
            final int scanStart = allowCaptionSkip ? ptr : (ptr + 4);
            final int maxWindow = allowCaptionSkip ? 48 : 14;
            final int searchEnd = Math.min(src.size(), ptr + maxWindow);
            int verifiedMatch = -1;
            for (int cand = scanStart; cand < searchEnd; cand++) {
                org.ebookdroid.droids.mupdf.codec.TextWord tw = src.get(cand);
                if (tw == null) continue;
                String wn = normalizeWord(tw.getWord());
                if (wn.isEmpty()) continue;
                if (!tokensMatchAtOffset(norm, wn, cand - ptr)) {
                    continue;
                }
                if (isCorroboratedByLookahead(src, norms, i, cand)) {
                    verifiedMatch = cand;
                    break;
                }
            }
            if (verifiedMatch >= 0) {
                mapped[i] = verifiedMatch;
                ptr = verifiedMatch + 1;
                allowCaptionSkip = false;
            }
            // Otherwise: leave mapped[i] = -1! The spoken token is an expanded number ("тысяча", "девятьсот"),
            // symbol, or minor TTS normalization; the highlight stays calmly on the current word until the
            // next real printed word at `ptr` is spoken.
        }

        if (nextPtrOut != null && nextPtrOut.length > 0) {
            nextPtrOut[0] = ptr;
        }
        return mapped;
    }

    /**
     * Resolves the AI highlight plan to an inclusive page word range: every anchor phrase must
     * appear VERBATIM (after normalization) as a contiguous run of page words. Runs are chained
     * in order with minimal spread, preferring a chain near {@code preferPtr}. Returns
     * {@code {firstWordIdx, lastWordIdx}} or {@code null} when the plan cannot be verified on
     * this page (the caller then falls back to the heuristic alignment).
     */
    public static int[] resolveAnchorWordRange(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> pageWords,
            final String[] anchors,
            final int preferPtr) {
        if (pageWords == null || pageWords.isEmpty() || anchors == null || anchors.length == 0) {
            return null;
        }
        final String[] pn = new String[pageWords.size()];
        for (int i = 0; i < pn.length; i++) {
            org.ebookdroid.droids.mupdf.codec.TextWord tw = pageWords.get(i);
            pn[i] = tw != null ? normalizeWord(tw.getWord()) : "";
        }
        java.util.ArrayList<java.util.ArrayList<int[]>> occ = new java.util.ArrayList<java.util.ArrayList<int[]>>();
        int nonEmptyAnchors = 0;
        for (String a : anchors) {
            java.util.ArrayList<String> at = new java.util.ArrayList<String>();
            if (a != null) {
                for (String w : a.trim().split("\\s+")) {
                    String nw = normalizeWord(w);
                    if (!nw.isEmpty()) {
                        at.add(nw);
                    }
                }
            }
            if (at.isEmpty()) {
                continue;
            }
            nonEmptyAnchors++;
            occ.add(findRunOccurrences(pn, at));
        }
        if (nonEmptyAnchors == 0) {
            return null;
        }
        // Chain occurrences in increasing order: maximize matched anchors, then minimize the
        // covered span, then prefer a start near the expected cursor.
        int[] best = new int[]{-1, -1, 0, Integer.MAX_VALUE}; // start, end, matched, spread
        long bestScore = Long.MIN_VALUE;
        int cap = Math.min(occ.size(), 4);
        for (int c0 = 0; c0 < occ.size(); c0++) {
            for (int[] first : occ.get(c0)) {
                int start = first[0], end = first[1], matched = 1;
                int lastEnd = end;
                for (int c = c0 + 1; c < cap; c++) {
                    int[] foundNext = null;
                    for (int[] cand : occ.get(c)) {
                        if (cand[0] > lastEnd && (foundNext == null || cand[0] < foundNext[0])) {
                            foundNext = cand;
                        }
                    }
                    if (foundNext == null) {
                        continue; // mangled anchor - skip it, keep chaining
                    }
                    matched++;
                    lastEnd = foundNext[1];
                    end = foundNext[1];
                }
                int spread = Math.max(0, end - start);
                long score = matched * 1_000_000L - spread * 100L
                        - Math.min(3000L, Math.abs((long) start - (long) Math.max(0, preferPtr)));
                if (score > bestScore) {
                    bestScore = score;
                    best[0] = start;
                    best[1] = end;
                    best[2] = matched;
                    best[3] = spread;
                }
            }
        }
        // Accept only a verifiable plan: >= 2 anchors confirmed, or every requested anchor.
        if (best[0] < 0 || (best[2] < 2 && best[2] < nonEmptyAnchors)) {
            return null;
        }
        return new int[]{best[0], best[1]};
    }

    /** All contiguous page-word runs matching the normalized anchor tokens, as {start,end}. */
    private static java.util.ArrayList<int[]> findRunOccurrences(final String[] pn, final java.util.List<String> at) {
        java.util.ArrayList<int[]> out = new java.util.ArrayList<int[]>();
        final int runLen = at.size();
        for (int i = 0; i + runLen <= pn.length; i++) {
            boolean ok = true;
            for (int j = 0; j < runLen; j++) {
                if (pn[i + j].isEmpty() || !tokensMatchAtOffset(at.get(j), pn[i + j], j)) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                out.add(new int[]{i, i + runLen - 1});
                if (out.size() >= 40) {
                    break;
                }
            }
        }
        return out;
    }

    /**
     * Best alignment of {@code boundaries} inside a confined region of the page (the AI plan
     * range or the segment box). Four orders are tried - extraction, visual line order, left
     * column first, right column first - and the one that matches most tokens wins. Returns
     * page indices parallel to {@code boundaries} (-1 = unmatched) or null when nothing matched.
     */
    static int[] bestRegionAlignment(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> pageWords,
            final java.util.List<Integer> regionGlobal,
            final java.util.List<EdgeTtsClient.WordBoundary> boundaries,
            final boolean afterVisual,
            final String[] norms) {
        if (regionGlobal == null || regionGlobal.size() < 2 || boundaries == null || boundaries.isEmpty()) {
            return null;
        }
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        for (int gi : regionGlobal) {
            org.ebookdroid.droids.mupdf.codec.TextWord tw = pageWords.get(gi);
            float cx = (tw.left + tw.right) / 2f;
            minX = Math.min(minX, cx);
            maxX = Math.max(maxX, cx);
        }
        final float xmid = (minX + maxX) / 2f;
        int[] bestMap = null;
        int bestMatched = -1;
        for (int order = 0; order < 4; order++) {
            final java.util.ArrayList<Integer> ordGlobal = new java.util.ArrayList<Integer>();
            final java.util.ArrayList<org.ebookdroid.droids.mupdf.codec.TextWord> ordWords =
                    new java.util.ArrayList<org.ebookdroid.droids.mupdf.codec.TextWord>();
            if (order == 0) {
                ordGlobal.addAll(regionGlobal);
            } else if (order == 1) {
                java.util.ArrayList<Integer> sorted = new java.util.ArrayList<Integer>(regionGlobal);
                java.util.Collections.sort(sorted, new java.util.Comparator<Integer>() {
                    @Override
                    public int compare(Integer a, Integer b) {
                        org.ebookdroid.droids.mupdf.codec.TextWord wa = pageWords.get(a);
                        org.ebookdroid.droids.mupdf.codec.TextWord wb = pageWords.get(b);
                        long la = Math.round(wa.top * 60.0);
                        long lb = Math.round(wb.top * 60.0);
                        if (la != lb) {
                            return Long.compare(la, lb);
                        }
                        return Float.compare(wa.left, wb.left);
                    }
                });
                ordGlobal.addAll(sorted);
            } else {
                java.util.ArrayList<Integer> first = new java.util.ArrayList<Integer>();
                java.util.ArrayList<Integer> second = new java.util.ArrayList<Integer>();
                for (int gi : regionGlobal) {
                    org.ebookdroid.droids.mupdf.codec.TextWord tw = pageWords.get(gi);
                    if ((tw.left + tw.right) / 2f < xmid) {
                        first.add(gi);
                    } else {
                        second.add(gi);
                    }
                }
                if (order == 3) {
                    java.util.ArrayList<Integer> tmp = first;
                    first = second;
                    second = tmp;
                }
                ordGlobal.addAll(first);
                ordGlobal.addAll(second);
            }
            for (int gi : ordGlobal) {
                ordWords.add(pageWords.get(gi));
            }
            int[] local = preAlignSegmentBoundaries(ordWords, boundaries, 0, afterVisual, null);
            int candMatched = matchedNonEmptyCount(local, norms);
            if (candMatched > bestMatched) {
                bestMatched = candMatched;
                int[] asGlobal = new int[local.length];
                for (int t = 0; t < local.length; t++) {
                    asGlobal[t] = local[t] >= 0 ? ordGlobal.get(local[t]) : -1;
                }
                bestMap = asGlobal;
            }
        }
        return bestMatched > 0 ? bestMap : null;
    }

    /** Normalized words of a boundary list ("" for null/empty-norm tokens). */
    static String[] wordNorms(final java.util.List<EdgeTtsClient.WordBoundary> boundaries) {
        final int n = boundaries == null ? 0 : boundaries.size();
        final String[] norms = new String[n];
        for (int i = 0; i < n; i++) {
            EdgeTtsClient.WordBoundary wb = boundaries.get(i);
            norms[i] = wb != null ? normalizeWord(wb.text) : "";
        }
        return norms;
    }

    /** Count of non-empty tokens that got a page word. */
    static int matchedNonEmptyCount(final int[] mapped, final String[] norms) {
        int matched = 0;
        for (int i = 0; i < norms.length; i++) {
            if (!norms[i].isEmpty() && mapped != null && i < mapped.length && mapped[i] >= 0) {
                matched++;
            }
        }
        return matched;
    }

    /** Longest run of consecutive non-empty tokens without a page word (the "frozen highlight"). */
    static int longestUnmatchedRun(final int[] mapped, final String[] norms) {
        int best = 0, run = 0;
        for (int i = 0; i < norms.length; i++) {
            if (norms[i].isEmpty()) {
                continue;
            }
            if (mapped != null && i < mapped.length && mapped[i] >= 0) {
                run = 0;
            } else {
                run++;
                if (run > best) {
                    best = run;
                }
            }
        }
        return best;
    }

    /** A highlight freeze of >= 3 spoken words (or a fully unanchored segment) needs recovery. */
    static boolean alignmentNeedsRecovery(final int[] mapped, final String[] norms) {
        int nonEmpty = 0;
        for (String n : norms) {
            if (!n.isEmpty()) {
                nonEmpty++;
            }
        }
        if (nonEmpty < 3) {
            return false;
        }
        return matchedNonEmptyCount(mapped, norms) == 0 || longestUnmatchedRun(mapped, norms) >= 3;
    }

    /**
     * Finds the page word index whose neighborhood best matches the OPENING of the spoken pattern
     * (first up-to-8 non-empty tokens, matched as an ordered subsequence with gaps). Score is
     * biased toward the expected cursor so a nearby window wins ties - but a window that matches
     * strictly more opening words always wins. Returns -1 when nothing anchors (fewer than 2
     * pattern words match anywhere).
     */
    static int findBestAnchorWindow(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> src,
            final String[] norms,
            final int preferPtr) {
        if (src == null || src.isEmpty() || norms == null) {
            return -1;
        }
        final java.util.ArrayList<String> pat = new java.util.ArrayList<String>();
        for (int i = 0; i < norms.length && pat.size() < 8; i++) {
            if (!norms[i].isEmpty()) {
                pat.add(norms[i]);
            }
        }
        if (pat.size() < 2) {
            return -1;
        }
        final int cap = src.size();
        int best = -1;
        long bestScore = Long.MIN_VALUE;
        for (int s = 0; s < cap; s++) {
            final int[] spanOut = new int[]{0};
            int seq = orderedMatchScore(src, pat, s, spanOut);
            if (seq < 2) {
                continue;
            }
            // Tight clusters win: penalize the spread between the window start and its last
            // match so a far-flung set of scattered matches never beats the words' real home.
            long score = seq * 100L
                    - Math.min(120L, (long) spanOut[0] * 3L)
                    - Math.min(50L, Math.abs((long) s - (long) Math.max(0, preferPtr)));
            if (score > bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best;
    }

    /**
     * Ordered-subsequence score: how many pattern words match in order within src[s .. limit].
     * {@code spanOut[0]} receives the distance from {@code s} to the last match - a real anchor
     * has a small span (the segment's words are neighbors on the page).
     */
    static int orderedMatchScore(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> src,
            final java.util.List<String> pat,
            final int s,
            final int[] spanOut) {
        final int limit = Math.min(src.size(), s + pat.size() * 3 + 4);
        int pi = 0;
        int score = 0;
        int lastMatch = s;
        for (int k = Math.max(0, s); k < limit && pi < pat.size(); k++) {
            org.ebookdroid.droids.mupdf.codec.TextWord tw = src.get(k);
            if (tw == null) {
                continue;
            }
            String wn = normalizeWord(tw.getWord());
            if (wn.isEmpty()) {
                continue;
            }
            if (tokensMatchAtOffset(pat.get(pi), wn, k - Math.max(0, s))) {
                score++;
                lastMatch = k;
                pi++;
            }
        }
        if (spanOut != null && spanOut.length > 0) {
            spanOut[0] = Math.max(0, lastMatch - Math.max(0, s));
        }
        return score;
    }

    private static boolean isCorroboratedByLookahead(
            final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> src,
            final String[] norms,
            final int curIdx,
            final int candSrcIdx) {
        // Collect the next up to 2 non-empty spoken tokens
        int next1 = -1;
        int next2 = -1;
        for (int j = curIdx + 1; j < norms.length; j++) {
            if (!norms[j].isEmpty()) {
                if (next1 < 0) {
                    next1 = j;
                } else {
                    next2 = j;
                    break;
                }
            }
        }
        if (next1 < 0) {
            // Last token of the segment: only allow a jump if the word itself is long & distinctive (>=7 chars)
            return norms[curIdx].length() >= 7;
        }
        int m1 = matchWordInList(src, norms[next1], candSrcIdx + 1, 3);
        if (m1 < 0) {
            return false;
        }
        // If both matched words are very short (<=2 chars), require a 3rd word match too
        if (norms[curIdx].length() <= 2 && norms[next1].length() <= 2 && next2 >= 0) {
            return matchWordInList(src, norms[next2], m1 + 1, 3) >= 0;
        }
        return true;
    }

    public static String normalizeWordToken(String w) {
        return normalizeWord(w);
    }

    private static boolean endsSentenceToken(String word) {
        if (word == null || word.isEmpty()) {
            return false;
        }
        for (int i = word.length() - 1; i >= 0; i--) {
            char c = word.charAt(i);
            if (c == '"' || c == '\'' || c == '”' || c == '»' || c == ')' || c == ']') {
                continue;
            }
            return c == '.' || c == '!' || c == '?' || c == '…' || c == ';' || c == '\n';
        }
        return false;
    }

    /**
     * Finds the first word index in {@code ttsSourceWords} at or after {@code minPtr} whose vertical
     * center lies inside {@code [box.top - margin, box.bottom + margin]} (normalized 0..1 page coordinates).
     * Used when transitioning from a skipped figure caption (after a {@code visual} segment) to the next
     * real printed paragraph so word-by-word highlighting re-locks immediately onto the book text!
     */
    public int findFirstWordInBox(final android.graphics.RectF box, final int minPtr) {
        final java.util.List<org.ebookdroid.droids.mupdf.codec.TextWord> src = ttsSourceWords;
        if (src == null || box == null || src.isEmpty()) {
            return -1;
        }
        final int start = Math.max(0, minPtr);
        final float top = box.top - 0.025f;
        final float bottom = box.bottom + 0.025f;
        final float left = box.left - 0.05f;
        final float right = box.right + 0.05f;
        for (int k = start; k < src.size(); k++) {
            org.ebookdroid.droids.mupdf.codec.TextWord tw = src.get(k);
            if (tw == null) continue;
            float cy = (tw.top + tw.bottom) * 0.5f;
            float cx = (tw.left + tw.right) * 0.5f;
            if (cy >= top && cy <= bottom && cx >= left && cx <= right) {
                return k;
            }
        }
        return -1;
    }

    /**
     * Finds the page word matching the spoken token starting at {@code ptr}.
     * Tolerant matching (punctuation/case stripped, hyphenated line breaks
     * joined by MuPdf on one side only). Returns -1 when nothing matches.
     */
    public int matchWordFrom(final String token, final int ptr, final int window) {
        return matchWordInList(ttsSourceWords, normalizeWord(token), ptr, window);
    }

    private int matchSourceWord(final String token, final int ptr) {
        return matchWordInList(ttsSourceWords, normalizeWord(token), ptr, 4);
    }

    private static String normalizeWord(String w) {
        if (w == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(w.length());
        for (int i = 0; i < w.length(); i++) {
            final char ch = w.charAt(i);
            if (Character.isLetterOrDigit(ch)) {
                out.append(Character.toLowerCase(ch));
            }
        }
        return out.toString();
    }

    /**
     * Number of tokens the word aligner (forEachWordToken) actually consumes
     * from the given text: TTS_PAUSE markers split paragraphs first and
     * punctuation-only tokens are skipped - the exact inverse of WordAlign,
     * so the carried-over (preText) offset never drifts.
     */
    public static int countAlignerTokens(final String text) {
        if (TxtUtils.isEmpty(text)) {
            return 0;
        }
        int n = 0;
        for (final String part : text.split(TxtUtils.TTS_PAUSE)) {
            for (final String w : part.split("\\s+")) {
                if (TxtUtils.isEmpty(w) || normalizeWord(w).isEmpty()) {
                    continue;
                }
                n++;
            }
        }
        return n;
    }

    @TargetApi(Build.VERSION_CODES.LOLLIPOP) public void speek(final String text) {
        synchronized (helpObject) {
            speekLocked(text);
        }
    }

    @TargetApi(Build.VERSION_CODES.LOLLIPOP) private void speekLocked(final String text) {
        this.text = text;
        // utterance ids repeat from page to page - drop the previous page's
        // word offsets so onRangeStart can never highlight a stale word
        ttsRangeIndex.clear();

        if (AppSP.get().tempBookPage != AppSP.get().lastBookPage) {
            AppSP.get().tempBookPage = AppSP.get().lastBookPage;
            AppSP.get().lastBookParagraph = 0;
        }

        LOG.d(TAG, "speek", AppSP.get().lastBookPage, "par", AppSP.get().lastBookParagraph);

        if (TxtUtils.isEmpty(text)) {
            return;
        }
        if (ttsEngine == null) {
            LOG.d("getTTS-status was null");
        } else {
            LOG.d("getTTS-status not null");
        }

        ttsEngine = getTTS(new OnInitListener() {

            @Override public void onInit(int status) {
                LOG.d("getTTS-status", status);
                if (status == TextToSpeech.SUCCESS) {
                    systemTtsReady = true;
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                    }
                    speek(text);
                } else {
                    // a dead system engine used to fail silently: no sound, no message
                    LOG.e(new IllegalStateException("system TTS init failed: " + status));
                    try {
                        Toast.makeText(LibreraApp.context, R.string.tts_system_init_failed, Toast.LENGTH_LONG).show();
                    } catch (Throwable t) {
                    }
                }
            }
        });

        if (ttsEngine == null) {
            LOG.d(TAG, "speek: no TTS engine available");
            try {
                Toast.makeText(LibreraApp.context, R.string.tts_system_init_failed, Toast.LENGTH_LONG).show();
            } catch (Throwable t) {
            }
            return;
        }

        // selected system voice + custom voice filter pitch (safe to call
        // before the engine finishes init: the params are applied on connect)
        applyVoiceSettings();
        if (AppState.get().ttsSpeed == 0.0f) {
            AppState.get().ttsSpeed = 0.01f;
        }
        ttsEngine.setSpeechRate(AppState.get().ttsSpeed);
        LOG.d(TAG, "Speek s", AppState.get().ttsSpeed);
        LOG.d(TAG, "Speek AppSP.get().lastBookParagraph", AppSP.get().lastBookParagraph);

        if (AppState.get().ttsPauseDuration > 0 && text.contains(TxtUtils.TTS_PAUSE)) {
            String[] parts = text.split(TxtUtils.TTS_PAUSE);
            ttsEngine.playSilence(0l, TextToSpeech.QUEUE_FLUSH, mapTemp);
            final WordAlign sysAlign = new WordAlign(ttsSourceOffset, ttsInitialPageWordOffset);
            // resuming mid-page: advance the word matcher over the paragraphs
            // before the resume point (they belong to earlier highlights)
            for (int i = 0; i < AppSP.get().lastBookParagraph && i < parts.length; i++) {
                advanceAlign(parts[i] == null ? "" : parts[i], sysAlign);
            }
            for (int i = AppSP.get().lastBookParagraph; i < parts.length; i++) {

                String big = parts[i];
                big = big.trim();

                if (TxtUtils.isNotEmpty(big)) {
                    if (big.length() == 1 && !Character.isLetterOrDigit(big.charAt(0))) {
                        LOG.d("Skip: " + big);
                        continue;

                    }
                    if (big.contains(TxtUtils.TTS_SKIP)) {
                        continue;
                    }

                    if (big.contains(TxtUtils.TTS_STOP)) {
                        HashMap<String, String> mapStop = new HashMap<String, String>();
                        mapStop.put(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, STOP_SIGNAL);
                        ttsEngine.playSilence(AppState.get().ttsPauseDuration, TextToSpeech.QUEUE_ADD, mapStop);
                        LOG.d("Add stop signal");
                    }
                    if (big.contains(TxtUtils.TTS_NEXT)) {
                        ttsEngine.playSilence(0L, TextToSpeech.QUEUE_ADD, map);
                        LOG.d("next-page signal");
                        break;
                    }

                    HashMap<String, String> mapTemp1 = new HashMap<String, String>();
                    mapTemp1.put(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, FINISHED_SIGNAL + i);
                    // continuous reading: register the word offsets so
                    // onRangeStart can highlight the word being spoken
                    registerRangeIndex(FINISHED_SIGNAL + i, big, sysAlign);

                    ttsEngine.speak(big, TextToSpeech.QUEUE_ADD, mapTemp1);
                    ttsEngine.playSilence(AppState.get().ttsPauseDuration, TextToSpeech.QUEUE_ADD, mapTemp);
                    LOG.d("pageHTML-parts", i, big);
                }
            }
            ttsEngine.playSilence(0L, TextToSpeech.QUEUE_ADD, map);
        } else {
            String textToPlay = text.replace(TxtUtils.TTS_PAUSE, "");
            LOG.d("pageHTML-parts-single", text);
            final WordAlign sysAlign = new WordAlign(ttsSourceOffset, ttsInitialPageWordOffset);
            registerRangeIndex(UTTERANCE_ID_DONE, textToPlay, sysAlign);
            ttsEngine.speak(textToPlay, TextToSpeech.QUEUE_FLUSH, map);
        }

    }

    public void speakToFile(final DocumentController controller, final ResultResponse<String> info, int from, int to) {
        File dirFolder = new File(BookCSS.get().ttsSpeakPath, "TTS_" + controller.getCurrentBook()
                                                                                 .getName());
        if (!dirFolder.exists()) {
            dirFolder.mkdirs();
        }
        if (!dirFolder.exists()) {
            info.onResultRecive(controller.getActivity()
                                          .getString(R.string.file_not_found) + " " + dirFolder.getPath());
            return;
        }

        String path = dirFolder.getPath();
        speakToFile(controller, from - 1, path, info, from - 1, to);
    }

    public void speakToFile(final DocumentController controller, final int page, final String folder,
                            final ResultResponse<String> info, int from, int to) {
        LOG.d("speakToFile", page, controller.getPageCount());
        if (ttsEngine == null) {
            LOG.d("TTS is null");
            if (controller != null && controller.getActivity() != null) {
                Toast.makeText(controller.getActivity(), R.string.msg_unexpected_error, Toast.LENGTH_SHORT)
                     .show();
            }
            return;
        }

        ttsEngine.setPitch(AppState.get().ttsPitch);
        ttsEngine.setSpeechRate(AppState.get().ttsSpeed);

        if (page >= to || !TempHolder.isRecordTTS) {
            LOG.d("speakToFile finish", page, controller.getPageCount());
            info.onResultRecive((controller.getActivity()
                                           .getString(R.string.success)));
            TempHolder.isRecordTTS = false;
            return;
        }

        info.onResultRecive((page + 1) + " / " + to);

        DecimalFormat df = new DecimalFormat("0000");
        String pageName = "page-" + df.format(page + 1);
        final String wav = new File(folder, pageName + WAV).getPath();
        String fileText = controller.getTextForPage(page);
        controller.recyclePage(page);

        LOG.d("synthesizeToFile", fileText);
        if (TxtUtils.isEmpty(fileText)) {
            speakToFile(controller, page + 1, folder, info, from, to);
        } else {

            if (fileText.length() > 3950) {
                fileText =
                        TxtUtils.substringSmart(fileText, 3950) + " " + controller.getString(R.string.text_is_too_long);
                LOG.d("Text-too-long", page);
            }

            ttsEngine.synthesizeToFile(fileText, map, wav);

            TTSEngine.get()
                     .getTTS()
                     .setOnUtteranceCompletedListener(new OnUtteranceCompletedListener() {

                         @Override public void onUtteranceCompleted(String utteranceId) {
                             LOG.d("speakToFile onUtteranceCompleted", page, controller.getPageCount());

                             if (AppState.get().isConvertToMp3) {
                                 try {
                                     File file = new File(wav);
                                     Lame lame = new Lame();

                                     InputStream input = new BufferedInputStream(new FileInputStream(file));
                                     input.mark(44);
                                     int bitrate = MobiParserIS.asInt_LITTLE_ENDIAN(input, 24, 4);
                                     LOG.d("bitrate", bitrate);
                                     input.close();
                                     input = new FileInputStream(file);

                                     byte[] bytes = IOUtils.toByteArray(input);

                                     short[] shorts = new short[bytes.length / 2];
                                     ByteBuffer.wrap(bytes)
                                               .order(ByteOrder.LITTLE_ENDIAN)
                                               .asShortBuffer()
                                               .get(shorts);

                                     lame.open(1, bitrate, 128, 4);
                                     byte[] res = lame.encode(shorts, 44, shorts.length);
                                     lame.close();
                                     File toFile = new File(wav.replace(".wav", ".mp3"));
                                     toFile.delete();
                                     IO.copyFile(new ByteArrayInputStream(res), toFile);
                                     input.close();
                                     file.delete();

                                 } catch (Exception e) {
                                     LOG.e(e);
                                 }
                             }
                             //lame.encode();

                             speakToFile(controller, page + 1, folder, info, from, to);
                         }

                     });
        }

    }

    public boolean isTempPausing() {
        if (AppState.get().isEnableAccessibility) {
            return true;
        }
        return edgeActive || mp != null || ttsEngine != null;
    }

    public boolean isPlaying() {
        if (TempHolder.isRecordTTS) {
            return false;
        }
        if (isMp3()) {
            return mp != null && mp.isPlaying();
        }
        if (edgeActive) {
            if (edgePreparing) {
                return true;
            }
            AudioTrack curTrack = edgeAudioTrack;
            if (curTrack != null) {
                try {
                    if (curTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                        return true;
                    }
                } catch (Throwable ignored) {}
            }
            MediaPlayer curEdge = edgeMp;
            try {
                return curEdge != null && curEdge.isPlaying();
            } catch (Throwable ignored) {
                return false;
            }
        }

        synchronized (helpObject) {
            if (ttsEngine == null) {
                return false;
            }
            return ttsEngine != null && ttsEngine.isSpeaking();
        }
    }

    public boolean hasNoEngines() {
        try {
            return ttsEngine != null && (ttsEngine.getEngines() == null || ttsEngine.getEngines()
                                                                                    .size() == 0);
        } catch (Exception e) {
            return true;
        }
    }

    @TargetApi(Build.VERSION_CODES.LOLLIPOP) public String getCurrentLang() {
        try {
            if (Build.VERSION.SDK_INT >= 21 && ttsEngine != null && ttsEngine.getDefaultVoice() != null && ttsEngine.getDefaultVoice()
                                                                                                                    .getLocale() != null) {
                return ttsEngine.getDefaultVoice()
                                .getLocale()
                                .getDisplayLanguage();
            }
        } catch (Exception e) {
            LOG.e(e);
        }
        return "---";
    }

    public int getEngineCount() {
        try {
            if (ttsEngine == null || ttsEngine.getEngines() == null) {
                return -1;
            }

            return ttsEngine.getEngines()
                            .size();
        } catch (Exception e) {
            LOG.e(e);
        }
        return 0;
    }

    public String getCurrentEngineName() {
        try {
            if (ttsEngine != null) {
                String enginePackage = ttsEngine.getDefaultEngine();
                List<EngineInfo> engines = ttsEngine.getEngines();
                for (final EngineInfo eInfo : engines) {
                    if (eInfo.name.equals(enginePackage)) {
                        return engineToString(eInfo);
                    }
                }
            }
        } catch (Exception e) {
            LOG.e(e);
        }
        return "---";
    }

    public void loadMP3(String ttsPlayMp3Path) {
        loadMP3(ttsPlayMp3Path, false);
    }

    public void loadMP3(String ttsPlayMp3Path, final boolean play) {
        LOG.d("loadMP3-", ttsPlayMp3Path);
        if (TxtUtils.isEmpty(ttsPlayMp3Path) || !new File(ttsPlayMp3Path).isFile()) {
            LOG.d("loadMP3-skip mp3");
            return;
        }
        try {
            mp3Destroy();
            mp = new MediaPlayer();
            mp.setDataSource(ttsPlayMp3Path);
            mp.prepare();
            mp.setOnCompletionListener(new OnCompletionListener() {

                @Override public void onCompletion(MediaPlayer mp) {
                    mp.pause();
                }
            });
            if (play) {
                mp.start();
            }

            mTimer = new Timer();

            mTimer.schedule(new TimerTask() {

                @Override public void run() {
                    AppState.get().mp3seek = mp.getCurrentPosition();
                    //LOG.d("Run timer-task");
                    EventBus.getDefault()
                            .post(new TtsStatus());
                }

                ;
            }, 1000, 1000);

        } catch (Exception e) {
            LOG.e(e);
        }
    }

    public MediaPlayer getMP() {
        return mp;
    }

    public void mp3Destroy() {
        if (mp != null) {
            mp.stop();
            mp.reset();
            mp = null;
            if (mTimer != null) {
                mTimer.purge();
                mTimer.cancel();
                mTimer = null;
            }
        }
        LOG.d("mp3Desproy");
    }

    public void mp3Next() {
        int seek = mp.getCurrentPosition();
        mp.seekTo(seek + 5 * 1000);
    }

    public void mp3Prev() {
        int seek = mp.getCurrentPosition();
        mp.seekTo(seek - 5 * 1000);
    }

    public boolean isMp3PlayPause() {
        if (isMp3()) {
            if (mp == null) {
                loadMP3(BookCSS.get()
                               .mp3BookPathGet());
            }
            if (mp == null) {
                return false;
            }
            if (mp.isPlaying()) {
                mp.pause();
            } else {
                mp.start();
            }
            TTSNotification.showLast();
            return true;
        }
        return false;
    }

    public void playMp3() {
        if (mp != null) {
            mp.start();
        }
    }

    public void pauseMp3() {
        if (mp != null) {
            mp.pause();
        }
    }

    public boolean isMp3() {
        return TxtUtils.isNotEmpty(BookCSS.get()
                                          .mp3BookPathGet());
    }

    public void seekTo(int i) {
        if (mp != null) {
            mp.seekTo(i);
        }

    }


    /** Rolling state for matching spoken tokens to the page's word boxes. */
    private static final class WordAlign {
        int pagePtr;
        int preLeft;

        WordAlign(int preLeft, int initialPagePtr) {
            this.preLeft = preLeft;
            this.pagePtr = Math.max(0, initialPagePtr);
        }
    }

    /** consumer of one readable word token with its flat page index */
    private interface WordSink {
        void accept(final String word, final int flat);
    }

    /**
     * Walks the readable tokens of a paragraph in reading order and feeds each
     * one to the sink together with its flat index in the page's word list
     * (-1 for tokens carried over from the previous page or unmatched).
     */
    private void forEachWordToken(final String paragraph, final WordAlign align, final WordSink sink) {
        for (final String w : paragraph.split("\\s+")) {
            if (TxtUtils.isEmpty(w)) {
                continue;
            }
            if (normalizeWord(w).isEmpty()) {
                // punctuation-only token: the synthesizers produce no audio for
                // it - just skip it
                continue;
            }
            final int flat;
            if (align.preLeft > 0) {
                align.preLeft--;
                flat = -1;
            } else {
                flat = matchSourceWord(w, align.pagePtr);
                if (flat >= 0) {
                    align.pagePtr = flat + 1;
                }
            }
            sink.accept(w, flat);
        }
    }

    /** advances the aligner over every token of the given text (resume support) */
    private void advanceAlign(final String text, final WordAlign align) {
        forEachWordToken(text, align, new WordSink() {
            @Override public void accept(final String word, final int flat) {
            }
        });
    }

    /**
     * Continuous reading with the SYSTEM voice: the word highlight is driven
     * by UtteranceProgressListener.onRangeStart (API 26+, supported by Google
     * TTS). This registers the char offset of every readable token of one
     * utterance together with its flat page word index; onRangeStart then maps
     * the spoken range to the word that is being heard - no separate audio per
     * word, the sentence is spoken continuously.
     */
    private void registerRangeIndex(final String utteranceId, final String spokenText,
                                    final WordAlign align) {
        if (TxtUtils.isEmpty(spokenText)) {
            return;
        }
        final java.util.List<Integer> starts = new java.util.ArrayList<Integer>();
        final java.util.List<Integer> flats = new java.util.ArrayList<Integer>();
        int scan = 0;
        for (final String w : spokenText.split("\\s+")) {
            if (TxtUtils.isEmpty(w)) {
                continue;
            }
            final int at = spokenText.indexOf(w, scan);
            if (at < 0) {
                continue;
            }
            scan = at + w.length();
            if (normalizeWord(w).isEmpty()) {
                // punctuation-only token: produces no audio and no range event
                continue;
            }
            if (align.preLeft > 0) {
                align.preLeft--;
                continue;
            }
            final int flat = matchSourceWord(w, align.pagePtr);
            if (flat >= 0) {
                align.pagePtr = flat + 1;
            }
            starts.add(at);
            flats.add(flat);
        }
        if (!starts.isEmpty()) {
            ttsRangeIndex.put(utteranceId, new int[][]{toIntArray(starts), toIntArray(flats)});
        }
    }

    /**
     * @return the flat page word index of the token that covers the given
     * char start of the utterance (onRangeStart), -1 when nothing matches
     */
    public int flatForRangeStart(final String utteranceId, final int charStart) {
        final int[][] idx = ttsRangeIndex.get(utteranceId);
        if (idx == null) {
            return -1;
        }
        final int[] starts = idx[0];
        final int[] flats = idx[1];
        int lo = 0, hi = starts.length - 1, res = -1;
        while (lo <= hi) {
            final int mid = (lo + hi) >>> 1;
            if (starts[mid] <= charStart) {
                res = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return res < 0 ? -1 : flats[res];
    }

    /**
     * Applies the selected system voice (AppState.ttsSystemVoice) and the
     * pitch of the custom voice filter. Safe to call before the engine
     * finishes init: TextToSpeech applies the params on connect.
     */
    public void applyVoiceSettings() {
        final TextToSpeech t = ttsEngine;
        if (t == null) {
            return;
        }
        try {
            final String want = AppState.get().ttsSystemVoice;
            if (TxtUtils.isNotEmpty(want) && t.getVoices() != null) {
                for (final android.speech.tts.Voice v : t.getVoices()) {
                    if (v != null && want.equals(v.getName())) {
                        t.setVoice(v);
                        break;
                    }
                }
            }
            t.setPitch(effectiveSystemPitch());
        } catch (final Throwable e) {
            LOG.e(e);
        }
    }

    /** system voice pitch: the user's pitch setting, clamped to the engine range */
    private float effectiveSystemPitch() {
        return Math.max(0.5f, Math.min(2.0f, AppState.get().ttsPitch));
    }

    /**
     * @return the voices of the system engine (may be empty before init),
     * locally synthesized ones first
     */
    public java.util.List<android.speech.tts.Voice> listSystemVoices() {
        final java.util.List<android.speech.tts.Voice> out =
                new java.util.ArrayList<android.speech.tts.Voice>();
        final TextToSpeech t = ttsEngine;
        if (t == null) {
            return out;
        }
        try {
            final java.util.Set<android.speech.tts.Voice> voices = t.getVoices();
            if (voices != null) {
                out.addAll(voices);
            }
            java.util.Collections.sort(out, new java.util.Comparator<android.speech.tts.Voice>() {
                @Override public int compare(final android.speech.tts.Voice a,
                                             final android.speech.tts.Voice b) {
                    final int na = a == null || a.isNetworkConnectionRequired() ? 1 : 0;
                    final int nb = b == null || b.isNetworkConnectionRequired() ? 1 : 0;
                    if (na != nb) {
                        return na - nb;
                    }
                    final String sa = a == null ? "" : String.valueOf(a.getLocale()) + a.getName();
                    final String sb = b == null ? "" : String.valueOf(b.getLocale()) + b.getName();
                    return sa.compareTo(sb);
                }
            });
        } catch (final Throwable e) {
            LOG.e(e);
        }
        return out;
    }

    private static int[] toIntArray(final java.util.List<Integer> list) {
        final int[] a = new int[list.size()];
        for (int i = 0; i < a.length; i++) {
            a[i] = list.get(i);
        }
        return a;
    }


}
