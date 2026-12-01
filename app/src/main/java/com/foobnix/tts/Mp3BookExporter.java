package com.foobnix.tts;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Environment;

import com.foobnix.android.utils.LOG;
import com.foobnix.android.utils.TxtUtils;
import com.foobnix.model.AppSP;
import com.foobnix.model.AppState;
import com.foobnix.pdf.info.model.BookCSS;
import com.foobnix.sys.ImageExtractor;
import com.github.axet.lamejni.Lame;

import org.ebookdroid.core.codec.CodecDocument;
import org.ebookdroid.core.codec.CodecPage;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * High-throughput parallel batch MP3 audiobook exporter.
 *
 * Key guarantees:
 *  - Respects user toggles strictly: NEVER invokes Gemma AI if {@code useGemma == false},
 *    and NEVER mixes background music if {@code useBgMusic == false}.
 *  - Processes pages & segments in parallel batches (3-worker Gemma pool when enabled +
 *    6-worker Edge TTS synthesis pool) so multi-page exports finish several times faster
 *    than sequential synthesis.
 *  - Fast zero-reencode CBR MP3 concatenation when VoiceFilter & BgMusic are disabled,
 *    or streaming MediaCodec PCM + VoiceFilterEngine DSP + NarratorMusicCatalog ambient mix +
 *    native Lame JNI MP3 encoding when enabled.
 */
public final class Mp3BookExporter {

    private static final String TAG = "Mp3BookExporter";
    private static final int TARGET_SAMPLE_RATE = 24000;
    private static final int GEMMA_PARALLELISM = 3;
    private static final int EDGE_TTS_PARALLELISM = 6;
    private static final int BATCH_WINDOW_PAGES = 6;

    public static final class ExportOptions {
        public final String bookPath;
        public final String bookTitle;
        public final int startPage1; // 1-based inclusive
        public final int endPage1;   // 1-based inclusive
        public final boolean useGemma;
        public final String customGemmaPrompt;
        public final boolean cleanText;
        public final String voiceId;
        public final float speed;
        public final float pitch;
        public final boolean useVoiceFilter;
        public final VoiceFilterEngine.Params voiceFilterParams;
        public final boolean useBgMusic;
        public final String bgMusicMode; // "auto" or specific track id
        public final float bgMusicMasterVolume;
        public final File outputFile;

        public ExportOptions(
                String bookPath,
                String bookTitle,
                int startPage1,
                int endPage1,
                boolean useGemma,
                String customGemmaPrompt,
                boolean cleanText,
                String voiceId,
                float speed,
                float pitch,
                boolean useVoiceFilter,
                VoiceFilterEngine.Params voiceFilterParams,
                boolean useBgMusic,
                String bgMusicMode,
                float bgMusicMasterVolume,
                File outputFile) {
            this.bookPath = bookPath;
            this.bookTitle = bookTitle;
            this.startPage1 = startPage1;
            this.endPage1 = endPage1;
            this.useGemma = useGemma;
            this.customGemmaPrompt = customGemmaPrompt == null ? "" : customGemmaPrompt;
            this.cleanText = cleanText;
            this.voiceId = voiceId;
            this.speed = Math.max(0.5f, Math.min(2.2f, speed));
            this.pitch = Math.max(0.5f, Math.min(1.8f, pitch));
            this.useVoiceFilter = useVoiceFilter;
            this.voiceFilterParams = voiceFilterParams != null
                    ? voiceFilterParams : VoiceFilterEngine.Params.NEUTRAL;
            this.useBgMusic = useBgMusic;
            this.bgMusicMode = TxtUtils.isEmpty(bgMusicMode) ? NarratorMusicCatalog.MODE_AUTO : bgMusicMode;
            this.bgMusicMasterVolume = Math.max(0.05f, Math.min(1.0f, bgMusicMasterVolume));
            this.outputFile = outputFile;
        }
    }

    public interface ProgressListener {
        void onProgress(
                int currentPage1,
                int startPage1,
                int endPage1,
                int completedPages,
                int totalPagesToProcess,
                String stageMessage);

        void onCompleted(File outputFile, int exportedPages, long elapsedMs);

        void onCancelled();

        void onError(String message);
    }

    public static final class ExportHandle {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        public void cancel() {
            cancelled.set(true);
        }

        public boolean isCancelled() {
            return cancelled.get();
        }
    }

    private static final class PreparedSegment {
        final String text;
        final String voice;
        final float rate;
        final float pitch;
        final VoiceFilterEngine.Params filter;
        final String bgTrackId;
        final float bgCueVol;
        Future<EdgeTtsClient.SynthesisResult> synthFuture;

        PreparedSegment(
                String text,
                String voice,
                float rate,
                float pitch,
                VoiceFilterEngine.Params filter,
                String bgTrackId,
                float bgCueVol) {
            this.text = text;
            this.voice = voice;
            this.rate = rate;
            this.pitch = pitch;
            this.filter = filter;
            this.bgTrackId = bgTrackId;
            this.bgCueVol = bgCueVol;
        }
    }

    private static final class PreparedPage {
        final int page1;
        final List<PreparedSegment> segments;

        PreparedPage(int page1, List<PreparedSegment> segments) {
            this.page1 = page1;
            this.segments = segments;
        }
    }

    private Mp3BookExporter() {
    }

    public static int[] clampPageRange(int requestedStart1, int requestedEnd1, int totalPages) {
        int safeTotal = Math.max(1, totalPages);
        int s = Math.max(1, Math.min(safeTotal, requestedStart1));
        int e = Math.max(1, Math.min(safeTotal, requestedEnd1));
        if (s > e) {
            int tmp = s;
            s = e;
            e = tmp;
        }
        return new int[]{s, e};
    }

    public static File buildDefaultOutputFile(Context context, String bookPath, String bookTitle, int start1, int end1, int totalPages) {
        File baseDir = null;
        try {
            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (dl != null) {
                baseDir = new File(dl, "Librera Audiobooks");
                if (!baseDir.exists()) {
                    baseDir.mkdirs();
                }
            }
        } catch (Throwable ignored) {}
        if (baseDir == null || (!baseDir.exists() && !baseDir.mkdirs())) {
            File ext = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC);
            baseDir = ext != null ? ext : new File(context.getFilesDir(), "audiobooks");
            if (!baseDir.exists()) {
                baseDir.mkdirs();
            }
        }

        String rawName = TxtUtils.isNotEmpty(bookTitle) ? bookTitle : new File(bookPath).getName();
        int dot = rawName.lastIndexOf('.');
        if (dot > 0) {
            rawName = rawName.substring(0, dot);
        }
        String safeName = rawName.replaceAll("[\\\\/:*?\"<>|\\s]+", "_").trim();
        if (safeName.length() > 48) {
            safeName = safeName.substring(0, 48);
        }
        if (safeName.isEmpty()) {
            safeName = "Audiobook";
        }
        String suffix = (start1 == 1 && end1 >= totalPages)
                ? "_full"
                : ("_p" + start1 + "-" + end1);
        return new File(baseDir, safeName + suffix + ".mp3");
    }

    /**
     * Strips leading ID3v2 header and trailing 128-byte ID3v1 tag from an MP3 buffer so
     * raw CBR MP3 chunks concatenate seamlessly into one valid stream without mid-stream headers.
     */
    public static int[] computeMp3PayloadBounds(byte[] mp3Bytes) {
        if (mp3Bytes == null || mp3Bytes.length == 0) {
            return new int[]{0, 0};
        }
        int offset = 0;
        if (mp3Bytes.length >= 10
                && mp3Bytes[0] == 'I'
                && mp3Bytes[1] == 'D'
                && mp3Bytes[2] == '3') {
            int size = ((mp3Bytes[6] & 0x7F) << 21)
                    | ((mp3Bytes[7] & 0x7F) << 14)
                    | ((mp3Bytes[8] & 0x7F) << 7)
                    | (mp3Bytes[9] & 0x7F);
            int headerLen = 10 + size;
            if ((mp3Bytes[5] & 0x10) != 0) {
                headerLen += 10; // footer present
            }
            if (headerLen < mp3Bytes.length) {
                offset = headerLen;
            }
        }
        int end = mp3Bytes.length;
        if (end - offset >= 128
                && mp3Bytes[end - 128] == 'T'
                && mp3Bytes[end - 127] == 'A'
                && mp3Bytes[end - 126] == 'G') {
            end -= 128;
        }
        return new int[]{offset, Math.max(0, end - offset)};
    }

    /**
     * Splits raw page prose into natural sentence-aligned chunks (~750 chars max) so multiple
     * chunks within each page synthesize concurrently across the Edge TTS worker pool.
     */
    public static List<String> splitRawPageIntoChunks(String text, int maxCharsPerChunk) {
        if (text == null) {
            return Collections.emptyList();
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return Collections.emptyList();
        }
        int limit = Math.max(180, maxCharsPerChunk);
        List<String> out = new ArrayList<String>();
        int start = 0;
        int n = trimmed.length();
        while (start < n) {
            while (start < n && Character.isWhitespace(trimmed.charAt(start))) {
                start++;
            }
            if (start >= n) break;
            if (n - start <= limit) {
                out.add(trimmed.substring(start).trim());
                break;
            }
            int end = Math.min(n, start + limit);
            int splitAt = -1;
            for (int i = end - 1; i > start + (limit / 3); i--) {
                char c = trimmed.charAt(i);
                if (c == '.' || c == '!' || c == '?' || c == '\n' || c == ';') {
                    splitAt = i + 1;
                    break;
                }
            }
            if (splitAt < 0) {
                for (int i = end - 1; i > start + (limit / 3); i--) {
                    if (Character.isWhitespace(trimmed.charAt(i))) {
                        splitAt = i + 1;
                        break;
                    }
                }
            }
            if (splitAt <= start) {
                splitAt = end;
            }
            String piece = trimmed.substring(start, splitAt).trim();
            if (!piece.isEmpty()) {
                out.add(piece);
            }
            start = splitAt;
        }
        return out;
    }

    /**
     * Mixes looping ambient soundtrack samples into mono voice PCM with soft-knee headroom limiting.
     * Returns the updated loop cursor inside {@code musicMonoPcm}.
     */
    public static int mixAmbientIntoVoiceInPlace(
            short[] voicePcm,
            int offset,
            int length,
            short[] musicMonoPcm,
            int musicCursor,
            float effectiveMusicGain) {
        if (voicePcm == null || musicMonoPcm == null || musicMonoPcm.length == 0
                || length <= 0 || effectiveMusicGain <= 0.001f) {
            return musicCursor;
        }
        int mLen = musicMonoPcm.length;
        int cur = ((musicCursor % mLen) + mLen) % mLen;
        for (int i = 0; i < length; i++) {
            float v = voicePcm[offset + i];
            float m = musicMonoPcm[cur] * effectiveMusicGain;
            cur++;
            if (cur >= mLen) {
                cur = 0;
            }
            float sum = v + m;
            if (sum > 32760f) sum = 32760f;
            else if (sum < -32760f) sum = -32760f;
            voicePcm[offset + i] = (short) Math.round(sum);
        }
        return cur;
    }

    /**
     * Starts asynchronous parallel batch MP3 export and returns an {@link ExportHandle} for cancellation.
     */
    public static ExportHandle startExportAsync(
            final Context appContext,
            final CodecDocument sharedOpenDoc,
            final ExportOptions options,
            final ProgressListener listener) {
        final ExportHandle handle = new ExportHandle();
        final boolean ru = GemmaVoicePersona.isRussianLocale(appContext);

        // Pre-warm all 6 pooled Edge TTS WebSockets (+ Gemma HTTP/2 if enabled) before Batch 0 starts!
        EdgeTtsClient.prewarmPoolAsync(EDGE_TTS_PARALLELISM);
        if (options != null && options.useGemma) {
            GemmaPageReader.prewarmConnectionAsync();
        }

        new Thread(new Runnable() {
            @Override
            public void run() {
                long startedAtMs = System.currentTimeMillis();
                ExecutorService gemmaPool = null;
                ExecutorService synthPool = null;
                CodecDocument privateDoc = null;
                BufferedOutputStream mp3Out = null;
                Lame lame = null;
                File tempOutFile = null;

                final EdgeTtsClient.CancelCheck cancelCheck = new EdgeTtsClient.CancelCheck() {
                    @Override
                    public boolean isCancelled() {
                        return handle.isCancelled();
                    }
                };

                try {
                    CodecDocument doc = (sharedOpenDoc != null && !sharedOpenDoc.isRecycled())
                            ? sharedOpenDoc : null;
                    if (doc == null) {
                        privateDoc = ImageExtractor.singleCodecContext(options.bookPath, "");
                        if (privateDoc == null) {
                            listener.onError(ru ? "Не удалось открыть книгу для экспорта."
                                    : "Could not open book for export.");
                            return;
                        }
                        int w = AppSP.get().lastBookWidth > 0 ? AppSP.get().lastBookWidth : 1080;
                        int h = AppSP.get().lastBookHeight > 0 ? AppSP.get().lastBookHeight : 1920;
                        privateDoc.getPageCount(w, h, BookCSS.get().fontSizeSp);
                        doc = privateDoc;
                    }

                    int docTotalPages = Math.max(1, doc.getPageCount());
                    int[] range = clampPageRange(options.startPage1, options.endPage1, docTotalPages);
                    final int start1 = range[0];
                    final int end1 = range[1];
                    final int totalToExport = end1 - start1 + 1;

                    File parentDir = options.outputFile.getParentFile();
                    if (parentDir != null && !parentDir.exists()) {
                        parentDir.mkdirs();
                    }
                    tempOutFile = new File(options.outputFile.getAbsolutePath() + ".part");
                    if (tempOutFile.exists()) {
                        tempOutFile.delete();
                    }

                    final File workTempDir = new File(appContext.getCacheDir(), "mp3_export_work");
                    if (!workTempDir.exists()) {
                        workTempDir.mkdirs();
                    }

                    final String apiKey = options.useGemma ? GemmaPageReader.getEffectiveApiKey() : "";
                    final boolean effectiveUseGemma = options.useGemma
                            && (TxtUtils.isNotEmpty(apiKey) || !GemmaPageReader.getEffectiveCloudflareRouterUrl().isEmpty());

                    gemmaPool = effectiveUseGemma
                            ? Executors.newFixedThreadPool(GEMMA_PARALLELISM)
                            : null;
                    synthPool = Executors.newFixedThreadPool(EDGE_TTS_PARALLELISM);

                    final boolean needPcmPipeline = options.useBgMusic
                            || (options.useVoiceFilter && !options.voiceFilterParams.isDspNeutral());

                    mp3Out = new BufferedOutputStream(new FileOutputStream(tempOutFile), 65536);
                    if (needPcmPipeline) {
                        lame = new Lame();
                        lame.open(1, TARGET_SAMPLE_RATE, 96, 4);
                    }

                    Map<String, short[]> decodedMusicCache = new HashMap<String, short[]>();
                    int musicLoopCursor = 0;
                    String activeMusicTrackId = NarratorMusicCatalog.TRACK_NONE;
                    int exportedNonEmptyPages = 0;
                    final AtomicInteger synthCounter = new AtomicInteger(0);

                    final CodecDocument finalDoc = doc;
                    final ExecutorService finalSynthPool = synthPool;

                    for (int batchStart1 = start1; batchStart1 <= end1; batchStart1 += BATCH_WINDOW_PAGES) {
                        if (handle.isCancelled()) {
                            break;
                        }
                        int batchEnd1 = Math.min(end1, batchStart1 + BATCH_WINDOW_PAGES - 1);

                        listener.onProgress(
                                batchStart1,
                                start1,
                                end1,
                                batchStart1 - start1,
                                totalToExport,
                                ru ? ("Подготовка пакета страниц " + batchStart1 + "–" + batchEnd1 + "…")
                                        : ("Preparing page batch " + batchStart1 + "–" + batchEnd1 + "…"));

                        // Step 1: Extract page text (+ optional JPEG only if Gemma is enabled!) sequentially on CodecDocument,
                        // and submit parallel Gemma + parallel Edge TTS tasks immediately!
                        List<Future<PreparedPage>> pageFutures = new ArrayList<Future<PreparedPage>>();

                        for (int p1 = batchStart1; p1 <= batchEnd1; p1++) {
                            if (handle.isCancelled()) {
                                break;
                            }
                            final int page1 = p1;
                            final int page0 = p1 - 1;
                            String rawText = "";
                            byte[] jpegBytes = null;
                            List<GemmaPageReader.AnchorBlock> anchorBlocks = null;

                            CodecPage cp = null;
                            try {
                                synchronized (finalDoc) {
                                    cp = finalDoc.getPage(page0);
                                        if (cp != null && !cp.isRecycled()) {
                                            rawText = TxtUtils.replaceHTMLforTTS(cp.getPageHTML());
                                            if (effectiveUseGemma) {
                                                List<org.ebookdroid.droids.mupdf.codec.TextWord> flat =
                                                        new ArrayList<org.ebookdroid.droids.mupdf.codec.TextWord>();
                                                try {
                                                    org.ebookdroid.droids.mupdf.codec.TextWord[][] w2d = cp.getText();
                                                    if (w2d != null) {
                                                        for (org.ebookdroid.droids.mupdf.codec.TextWord[] ln : w2d) {
                                                            if (ln == null) continue;
                                                            for (org.ebookdroid.droids.mupdf.codec.TextWord w : ln) {
                                                                if (w != null && TxtUtils.isNotEmpty(w.getWord())) {
                                                                    flat.add(w);
                                                                }
                                                            }
                                                        }
                                                    }
                                                } catch (Throwable ignored) {}
                                                List<android.graphics.RectF> gaps =
                                                        TtsPageElementNavigator.detectVisualFigureGaps(cp, flat);
                                                anchorBlocks = TtsPageElementNavigator.buildAnchorBlocksForAi(flat, gaps);
                                                boolean needsVision = TtsPageElementNavigator.pageLikelyNeedsVision(rawText, gaps);
                                                if (GemmaPageReader.shouldCapturePageVision(needsVision, rawText)) {
                                                    jpegBytes = renderExportPageJpeg(cp);
                                                }
                                            }
                                        }
                                }
                            } catch (Throwable pageErr) {
                                LOG.e(pageErr);
                            } finally {
                                if (cp != null && !cp.isRecycled()) {
                                    try {
                                        cp.recycle();
                                    } catch (Throwable ignored) {}
                                }
                            }

                            final String extractedRaw = rawText == null ? "" : rawText;
                            final byte[] extractedJpeg = jpegBytes;
                            final List<GemmaPageReader.AnchorBlock> extractedAnchors = anchorBlocks;

                            Callable<PreparedPage> prepareTask = new Callable<PreparedPage>() {
                                @Override
                                public PreparedPage call() {
                                    if (handle.isCancelled()) {
                                        return new PreparedPage(page1, Collections.<PreparedSegment>emptyList());
                                    }
                                    List<PreparedSegment> segs = buildPageSegmentsAndScheduleSynth(
                                            options,
                                            effectiveUseGemma,
                                            apiKey,
                                            page0,
                                            extractedRaw,
                                            extractedJpeg,
                                            extractedAnchors,
                                            workTempDir,
                                            finalSynthPool,
                                            synthCounter,
                                            cancelCheck);
                                    return new PreparedPage(page1, segs);
                                }
                            };

                            if (gemmaPool != null) {
                                pageFutures.add(gemmaPool.submit(prepareTask));
                            } else {
                                // Fast direct submission without Gemma overhead!
                                pageFutures.add(completedFuture(prepareTask.call()));
                            }
                        }

                        // Step 2: Drain prepared pages in exact reading order while Edge TTS threads synthesize ahead!
                        for (int idx = 0; idx < pageFutures.size(); idx++) {
                            if (handle.isCancelled()) {
                                break;
                            }
                            Future<PreparedPage> pf = pageFutures.get(idx);
                            if (pf == null) continue;
                            PreparedPage prep = pf.get();
                            int curP1 = prep.page1;
                            int doneSoFar = curP1 - start1;

                            listener.onProgress(
                                    curP1,
                                    start1,
                                    end1,
                                    doneSoFar,
                                    totalToExport,
                                    ru ? ("Обрабатывается страница " + curP1 + " из " + end1)
                                            : ("Processing page " + curP1 + " of " + end1));

                            if (prep.segments.isEmpty()) {
                                continue;
                            }

                            boolean wroteAnyOnPage = false;
                            for (int s = 0; s < prep.segments.size(); s++) {
                                if (handle.isCancelled()) {
                                    break;
                                }
                                PreparedSegment seg = prep.segments.get(s);
                                EdgeTtsClient.SynthesisResult syn = seg.synthFuture != null
                                        ? seg.synthFuture.get() : null;
                                if (syn == null || syn.audioFile == null || !syn.audioFile.exists()) {
                                    continue;
                                }
                                try {
                                    if (!needPcmPipeline) {
                                        // Ultra-fast zero-reencode MP3 stream append!
                                        byte[] rawMp3 = readAllBytes(syn.audioFile);
                                        int[] bounds = computeMp3PayloadBounds(rawMp3);
                                        if (bounds[1] > 0) {
                                            mp3Out.write(rawMp3, bounds[0], bounds[1]);
                                            wroteAnyOnPage = true;
                                        }
                                    } else {
                                        // Decode PCM -> optional VoiceFilter DSP -> optional BgMusic mix -> Lame MP3
                                        short[] voiceMono = decodeMp3FileToMono24k(syn.audioFile);
                                        if (voiceMono != null && voiceMono.length > 0) {
                                            VoiceFilterEngine.Params activeVf = options.useVoiceFilter
                                                    ? seg.filter : VoiceFilterEngine.Params.NEUTRAL;
                                            if (options.useVoiceFilter && activeVf != null && !activeVf.isDspNeutral()) {
                                                VoiceFilterEngine.PcmDspChain dsp =
                                                        new VoiceFilterEngine.PcmDspChain(activeVf, TARGET_SAMPLE_RATE);
                                                dsp.processInPlace(voiceMono, 0, voiceMono.length, 1);
                                            }
                                            if (options.useBgMusic) {
                                                String wantTrack = resolveExportMusicTrackId(options, seg.bgTrackId, seg.text);
                                                if (!wantTrack.equals(activeMusicTrackId)) {
                                                    activeMusicTrackId = wantTrack;
                                                    musicLoopCursor = 0;
                                                }
                                                short[] musicPcm = getOrDecodeMusicAsset24k(
                                                        appContext, activeMusicTrackId, decodedMusicCache);
                                                NarratorMusicCatalog.Track tr =
                                                        NarratorMusicCatalog.getTrack(activeMusicTrackId);
                                                float trackGain = tr != null ? tr.baseGain : 0.8f;
                                                float effGain = Math.min(0.32f,
                                                        seg.bgCueVol * options.bgMusicMasterVolume * trackGain);
                                                musicLoopCursor = mixAmbientIntoVoiceInPlace(
                                                        voiceMono, 0, voiceMono.length,
                                                        musicPcm, musicLoopCursor, effGain);
                                            }
                                            byte[] encoded = lame.encode(voiceMono, 0, voiceMono.length);
                                            if (encoded != null && encoded.length > 0) {
                                                mp3Out.write(encoded);
                                            }
                                            // Add subtle 180ms natural breath pause between paragraphs
                                            short[] pause = new short[TARGET_SAMPLE_RATE * 18 / 100];
                                            if (options.useBgMusic && !NarratorMusicCatalog.TRACK_NONE.equals(activeMusicTrackId)) {
                                                short[] musicPcm = getOrDecodeMusicAsset24k(
                                                        appContext, activeMusicTrackId, decodedMusicCache);
                                                NarratorMusicCatalog.Track tr =
                                                        NarratorMusicCatalog.getTrack(activeMusicTrackId);
                                                float effGain = Math.min(0.32f,
                                                        seg.bgCueVol * options.bgMusicMasterVolume
                                                                * (tr != null ? tr.baseGain : 0.8f));
                                                musicLoopCursor = mixAmbientIntoVoiceInPlace(
                                                        pause, 0, pause.length, musicPcm, musicLoopCursor, effGain);
                                            }
                                            byte[] pauseEnc = lame.encode(pause, 0, pause.length);
                                            if (pauseEnc != null && pauseEnc.length > 0) {
                                                mp3Out.write(pauseEnc);
                                            }
                                            wroteAnyOnPage = true;
                                        }
                                    }
                                } finally {
                                    try {
                                        syn.audioFile.delete();
                                    } catch (Throwable ignored) {}
                                }
                            }
                            if (wroteAnyOnPage) {
                                exportedNonEmptyPages++;
                            }
                        }
                    }

                    if (handle.isCancelled()) {
                        closeQuietly(mp3Out);
                        mp3Out = null;
                        if (lame != null) {
                            try { lame.close(); } catch (Throwable ignored) {}
                            lame = null;
                        }
                        if (tempOutFile != null && tempOutFile.exists()) {
                            tempOutFile.delete();
                        }
                        listener.onCancelled();
                        return;
                    }

                    if (lame != null) {
                        byte[] flush = lame.close();
                        lame = null;
                        if (flush != null && flush.length > 0) {
                            mp3Out.write(flush);
                        }
                    }
                    mp3Out.flush();
                    mp3Out.close();
                    mp3Out = null;

                    if (exportedNonEmptyPages == 0 || tempOutFile.length() == 0) {
                        tempOutFile.delete();
                        listener.onError(ru ? "В выбранном диапазоне страниц нет текста для озвучки."
                                : "No speakable text found in the selected page range.");
                        return;
                    }

                    if (options.outputFile.exists()) {
                        options.outputFile.delete();
                    }
                    if (!tempOutFile.renameTo(options.outputFile)) {
                        copyFile(tempOutFile, options.outputFile);
                        tempOutFile.delete();
                    }

                    long elapsed = System.currentTimeMillis() - startedAtMs;
                    listener.onProgress(
                            end1,
                            start1,
                            end1,
                            totalToExport,
                            totalToExport,
                            ru ? "Экспорт MP3 завершён!" : "MP3 export completed!");
                    listener.onCompleted(options.outputFile, exportedNonEmptyPages, elapsed);
                } catch (Throwable t) {
                    LOG.e(t);
                    if (handle.isCancelled()) {
                        listener.onCancelled();
                    } else {
                        listener.onError((ru ? "Ошибка экспорта MP3: " : "MP3 export error: ")
                                + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
                    }
                } finally {
                    closeQuietly(mp3Out);
                    if (lame != null) {
                        try { lame.close(); } catch (Throwable ignored) {}
                    }
                    if (synthPool != null) {
                        synthPool.shutdownNow();
                    }
                    if (gemmaPool != null) {
                        gemmaPool.shutdownNow();
                    }
                    if (privateDoc != null) {
                        try { privateDoc.recycle(); } catch (Throwable ignored) {}
                    }
                }
            }
        }, "LibreraMp3BatchExporter").start();

        return handle;
    }

    private static List<PreparedSegment> buildPageSegmentsAndScheduleSynth(
            final ExportOptions options,
            final boolean effectiveUseGemma,
            final String apiKey,
            final int page0,
            final String rawPageText,
            final byte[] pageJpegBytes,
            final List<GemmaPageReader.AnchorBlock> anchorBlocks,
            final File workTempDir,
            final ExecutorService synthPool,
            final AtomicInteger synthCounter,
            final EdgeTtsClient.CancelCheck cancelCheck) {

        final List<PreparedSegment> prepared = new ArrayList<PreparedSegment>();
        String cleanedText = options.cleanText
                ? TtsTextCleaner.clean(rawPageText)
                : rawPageText;

        final VoiceFilterEngine.Params baseFilter = options.useVoiceFilter
                ? options.voiceFilterParams
                : VoiceFilterEngine.Params.NEUTRAL;

        if (effectiveUseGemma) {
            final String[] liveLang = new String[]{""};
            final String[] liveVoice = new String[]{""};
            final String[] livePageBg = new String[]{""};
            final float[] livePageBgVol = new float[]{0.22f};
            final VoiceFilterEngine.Params[] livePageVf = new VoiceFilterEngine.Params[]{baseFilter};

            try {
                // MP3 Export uses GLM-4.6V-Flash as primary model and Gemma 4 (26B -> 31B) as fallback!
                GemmaPageReader.PageResult res = GemmaPageReader.analyzePageStreamingForMp3Export(
                        apiKey,
                        options.bookPath,
                        page0,
                        pageJpegBytes,
                        rawPageText,
                        anchorBlocks,
                        options.voiceId,
                        options.customGemmaPrompt,
                        "",
                        new GemmaPageReader.StreamListener() {
                            @Override
                            public void onHeaderReady(
                                    String languageCode,
                                    String recommendedVoice,
                                    VoiceFilterEngine.Params voiceFilter,
                                    String bgMusic,
                                    float bgVolume) {
                                liveLang[0] = languageCode != null ? languageCode : "";
                                liveVoice[0] = recommendedVoice != null ? recommendedVoice : "";
                                livePageBg[0] = bgMusic != null ? bgMusic : "";
                                if (bgVolume > 0f) {
                                    livePageBgVol[0] = bgVolume;
                                }
                                if (options.useVoiceFilter && voiceFilter != null) {
                                    livePageVf[0] = voiceFilter;
                                }
                            }

                            @Override
                            public void onSegmentReady(int index, GemmaPageReader.Segment seg) {
                                if (index == 0 && !prepared.isEmpty()) {
                                    prepared.clear();
                                }
                                if (seg == null || TxtUtils.isEmpty(seg.text)) {
                                    return;
                                }
                                String v = EdgeTtsClient.resolveVoice(
                                        options.voiceId, liveLang[0],
                                        seg.hasSpeakerVoice() ? seg.voice : liveVoice[0], seg.text);
                                VoiceFilterEngine.Params segVf = seg.hasSpeakerVoiceFilter()
                                        ? seg.voiceFilter : livePageVf[0];
                                float rate = Math.max(0.25f, Math.min(2.5f,
                                        options.speed * (segVf != null ? segVf.rate : 1.0f)));
                                float pitch = Math.max(0.5f, Math.min(2.0f,
                                        options.pitch * (segVf != null ? segVf.pitch : 1.0f)));
                                String bgTrack = TxtUtils.isNotEmpty(seg.bgMusic) ? seg.bgMusic : livePageBg[0];
                                float bgVol = seg.bgVolume > 0f ? seg.bgVolume : livePageBgVol[0];
                                final PreparedSegment ps = new PreparedSegment(
                                        seg.text, v, rate, pitch, segVf, bgTrack, bgVol);
                                final int id = synthCounter.incrementAndGet();
                                ps.synthFuture = synthPool.submit(new Callable<EdgeTtsClient.SynthesisResult>() {
                                    @Override
                                    public EdgeTtsClient.SynthesisResult call() throws Exception {
                                        if (cancelCheck.isCancelled()) {
                                            return null;
                                        }
                                        File out = new File(workTempDir, "exp_" + page0 + "_" + id + ".mp3");
                                        return EdgeTtsClient.synthesize(
                                                ps.text, ps.voice, ps.rate, ps.pitch, out, cancelCheck);
                                    }
                                });
                                prepared.add(ps);
                            }
                        },
                        cancelCheck);

                if (prepared.isEmpty() && res != null && res.segments != null && !res.segments.isEmpty()) {
                    VoiceFilterEngine.Params pageVf = options.useVoiceFilter && res.voiceFilter != null
                            ? res.voiceFilter : baseFilter;
                    for (GemmaPageReader.Segment seg : res.segments) {
                        if (seg == null || TxtUtils.isEmpty(seg.text)) continue;
                        String v = EdgeTtsClient.resolveVoice(
                                options.voiceId, res.languageCode,
                                seg.hasSpeakerVoice() ? seg.voice : res.recommendedVoice, seg.text);
                        VoiceFilterEngine.Params effVf = seg.hasSpeakerVoiceFilter() ? seg.voiceFilter : pageVf;
                        float rate = Math.max(0.25f, Math.min(2.5f,
                                options.speed * (effVf != null ? effVf.rate : 1.0f)));
                        float pitch = Math.max(0.5f, Math.min(2.0f,
                                options.pitch * (effVf != null ? effVf.pitch : 1.0f)));
                        String bgTrack = TxtUtils.isNotEmpty(seg.bgMusic) ? seg.bgMusic : res.bgMusic;
                        float bgVol = seg.bgVolume > 0f ? seg.bgVolume
                                : (res.bgVolume > 0f ? res.bgVolume : 0.22f);
                        prepared.add(new PreparedSegment(seg.text, v, rate, pitch, effVf, bgTrack, bgVol));
                    }
                }
            } catch (Throwable gErr) {
                LOG.e(gErr);
            }
        }

        // Direct non-AI path (or fallback if AI returned nothing): NEVER forces AI!
        if (prepared.isEmpty() && TxtUtils.isNotEmpty(cleanedText)) {
            List<String> chunks = splitRawPageIntoChunks(cleanedText, 720);
            for (String chunk : chunks) {
                String v = EdgeTtsClient.resolveVoice(options.voiceId, "", "", chunk);
                float rate = Math.max(0.25f, Math.min(2.5f, options.speed * baseFilter.rate));
                float pitch = Math.max(0.5f, Math.min(2.0f, options.pitch * baseFilter.pitch));
                prepared.add(new PreparedSegment(
                        chunk, v, rate, pitch, baseFilter, NarratorMusicCatalog.MODE_AUTO, 0.20f));
            }
        }

        // Schedule synthesis for any segments that weren't already dispatched live during streaming
        for (final PreparedSegment seg : prepared) {
            if (seg.synthFuture != null) {
                continue;
            }
            final int id = synthCounter.incrementAndGet();
            seg.synthFuture = synthPool.submit(new Callable<EdgeTtsClient.SynthesisResult>() {
                @Override
                public EdgeTtsClient.SynthesisResult call() throws Exception {
                    if (cancelCheck.isCancelled()) {
                        return null;
                    }
                    File out = new File(workTempDir, "exp_" + page0 + "_" + id + ".mp3");
                    return EdgeTtsClient.synthesize(
                            seg.text, seg.voice, seg.rate, seg.pitch, out, cancelCheck);
                }
            });
        }

        return prepared;
    }

    private static String resolveExportMusicTrackId(ExportOptions options, String gemmaSuggestedId, String textSample) {
        if (!options.useBgMusic) {
            return NarratorMusicCatalog.TRACK_NONE;
        }
        if (!NarratorMusicCatalog.MODE_AUTO.equalsIgnoreCase(options.bgMusicMode)
                && !NarratorMusicCatalog.MODE_OFF.equalsIgnoreCase(options.bgMusicMode)) {
            return NarratorMusicCatalog.normalizeTrackId(options.bgMusicMode);
        }
        String normGemma = NarratorMusicCatalog.normalizeTrackId(gemmaSuggestedId);
        if (!NarratorMusicCatalog.TRACK_NONE.equals(normGemma)) {
            return normGemma;
        }
        return NarratorMusicCatalog.inferFallbackTrackFromTextAndPrompt(textSample, options.customGemmaPrompt);
    }

    private static short[] getOrDecodeMusicAsset24k(
            Context context,
            String trackId,
            Map<String, short[]> cache) {
        if (TxtUtils.isEmpty(trackId) || NarratorMusicCatalog.TRACK_NONE.equals(trackId)) {
            return null;
        }
        if (cache.containsKey(trackId)) {
            return cache.get(trackId);
        }
        NarratorMusicCatalog.Track track = NarratorMusicCatalog.getTrack(trackId);
        if (track == null || TxtUtils.isEmpty(track.assetPath)) {
            cache.put(trackId, null);
            return null;
        }
        AssetFileDescriptor afd = null;
        try {
            afd = context.getAssets().openFd(track.assetPath);
            MediaExtractor extractor = new MediaExtractor();
            extractor.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            short[] pcm = decodeExtractorToMono24k(extractor, TARGET_SAMPLE_RATE * 90);
            cache.put(trackId, pcm);
            return pcm;
        } catch (Throwable t) {
            LOG.e(t);
            cache.put(trackId, null);
            return null;
        } finally {
            if (afd != null) {
                try { afd.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static short[] decodeMp3FileToMono24k(File audioFile) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(audioFile.getAbsolutePath());
            return decodeExtractorToMono24k(extractor, TARGET_SAMPLE_RATE * 300);
        } catch (Throwable t) {
            LOG.e(t);
            try { extractor.release(); } catch (Throwable ignored) {}
            return null;
        }
    }

    private static short[] decodeExtractorToMono24k(MediaExtractor extractor, int maxSamples) {
        MediaCodec codec = null;
        try {
            int trackIndex = -1;
            MediaFormat format = null;
            String mime = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) {
                    trackIndex = i;
                    format = f;
                    mime = m;
                    break;
                }
            }
            if (trackIndex < 0 || format == null || mime == null) {
                return null;
            }
            extractor.selectTrack(trackIndex);
            int srcRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : TARGET_SAMPLE_RATE;
            int srcChannels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? Math.max(1, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)) : 1;

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            short[] monoAccum = new short[Math.min(maxSamples, TARGET_SAMPLE_RATE * 16)];
            int monoLen = 0;
            short[] frameScratch = new short[8192];

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;

            while (!outputDone && monoLen < maxSamples) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10_000L);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            inBuf.clear();
                            int read = extractor.readSampleData(inBuf, 0);
                            if (read < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                long pts = extractor.getSampleTime();
                                codec.queueInputBuffer(inIdx, 0, read, Math.max(0L, pts), 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                int outIdx = codec.dequeueOutputBuffer(info, 10_000L);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        srcChannels = Math.max(1, outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
                    }
                } else if (outIdx >= 0) {
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        int shortCount = info.size / 2;
                        if (frameScratch.length < shortCount) {
                            frameScratch = new short[shortCount + 1024];
                        }
                        outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(frameScratch, 0, shortCount);
                        int frames = shortCount / srcChannels;
                        int outFrames = (srcRate == TARGET_SAMPLE_RATE)
                                ? frames
                                : Math.max(1, Math.round((frames * (long) TARGET_SAMPLE_RATE) / (float) srcRate));
                        if (monoLen + outFrames > monoAccum.length) {
                            int nextCap = Math.min(maxSamples, Math.max(monoAccum.length * 2, monoLen + outFrames + 4096));
                            short[] grown = new short[nextCap];
                            System.arraycopy(monoAccum, 0, grown, 0, monoLen);
                            monoAccum = grown;
                        }
                        int room = Math.min(outFrames, monoAccum.length - monoLen);
                        if (srcRate == TARGET_SAMPLE_RATE && srcChannels == 1) {
                            System.arraycopy(frameScratch, 0, monoAccum, monoLen, room);
                            monoLen += room;
                        } else {
                            for (int f = 0; f < room; f++) {
                                int srcFrame = (srcRate == TARGET_SAMPLE_RATE)
                                        ? f
                                        : Math.min(frames - 1, (int) ((f * (long) srcRate) / TARGET_SAMPLE_RATE));
                                int base = srcFrame * srcChannels;
                                int sum = 0;
                                for (int c = 0; c < srcChannels; c++) {
                                    sum += frameScratch[base + c];
                                }
                                monoAccum[monoLen++] = (short) (sum / srcChannels);
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                }
            }

            short[] exact = new short[monoLen];
            System.arraycopy(monoAccum, 0, exact, 0, monoLen);
            return exact;
        } catch (Throwable t) {
            LOG.e(t);
            return null;
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Throwable ignored) {}
                try { codec.release(); } catch (Throwable ignored) {}
            }
            try { extractor.release(); } catch (Throwable ignored) {}
        }
    }

    private static byte[] renderExportPageJpeg(CodecPage page) {
        try {
            Bitmap bmp = page.renderThumbnail(540);
            if (bmp == null) return null;
            Bitmap scaled = bmp;
            try {
                int w = bmp.getWidth();
                int h = bmp.getHeight();
                if (Math.max(w, h) > 768) {
                    float scale = 768f / Math.max(w, h);
                    scaled = Bitmap.createScaledBitmap(
                            bmp,
                            Math.max(1, Math.round(w * scale)),
                            Math.max(1, Math.round(h * scale)),
                            true);
                }
                ByteArrayOutputStream bos = new ByteArrayOutputStream(32768);
                scaled.compress(Bitmap.CompressFormat.JPEG, 76, bos);
                return bos.toByteArray();
            } finally {
                if (scaled != null && scaled != bmp) {
                    scaled.recycle();
                }
                bmp.recycle();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static <T> Future<T> completedFuture(final T value) {
        return new Future<T>() {
            @Override public boolean cancel(boolean mayInterruptIfRunning) { return false; }
            @Override public boolean isCancelled() { return false; }
            @Override public boolean isDone() { return true; }
            @Override public T get() { return value; }
            @Override public T get(long timeout, java.util.concurrent.TimeUnit unit) { return value; }
        };
    }

    private static byte[] readAllBytes(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.max(1024L, f.length()));
        FileInputStream fis = new FileInputStream(f);
        try {
            byte[] buf = new byte[16384];
            int r;
            while ((r = fis.read(buf)) > 0) {
                bos.write(buf, 0, r);
            }
        } finally {
            fis.close();
        }
        return bos.toByteArray();
    }

    private static void copyFile(File src, File dst) throws Exception {
        FileInputStream in = new FileInputStream(src);
        FileOutputStream out = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[32768];
            int r;
            while ((r = in.read(buf)) > 0) {
                out.write(buf, 0, r);
            }
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
            try { out.close(); } catch (Throwable ignored) {}
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try { c.close(); } catch (Throwable ignored) {}
        }
    }

    public static String formatDurationSec(long elapsedMs) {
        long sec = Math.max(1L, elapsedMs / 1000L);
        if (sec < 60L) {
            return sec + "s";
        }
        return String.format(Locale.US, "%dm %02ds", sec / 60L, sec % 60L);
    }
}
