package com.foobnix.tts;

import android.graphics.Bitmap;
import android.graphics.RectF;

import com.foobnix.android.utils.LOG;
import com.foobnix.android.utils.TxtUtils;

import org.ebookdroid.core.codec.CodecDocument;
import org.ebookdroid.core.codec.CodecPage;
import org.ebookdroid.droids.mupdf.codec.TextWord;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Computes ordered navigable reading elements (paragraphs AND illustrations/figures) on a book page
 * so the inner transport buttons next to Play (`↺` / `↻`) smoothly step the reading pointer
 * backward or forward across paragraphs and images, while the outer buttons (`<` / `>`) step pages.
 */
public final class TtsPageElementNavigator {

    public static final int IMAGE_MARKER_BASE_INDEX = 100_000;

    public static final class NavElement {
        public final boolean isImage;
        public final int firstWordIndex; // >= 0 for paragraphs; IMAGE_MARKER_BASE_INDEX + k for standalone images
        public final int gemmaSegmentIndex; // >= 0 when mapped to a GemmaPageReader.Segment, else -1
        public final RectF focusRect; // word rect for paragraph start, or full figure rect for image
        public final RectF blockRect; // full paragraph or image bounding box (normalized 0..1)
        public final List<RectF> lineRects; // line wash rects for paragraph highlight (empty for standalone image)
        public final String previewText;

        public NavElement(
                boolean isImage,
                int firstWordIndex,
                int gemmaSegmentIndex,
                RectF focusRect,
                RectF blockRect,
                List<RectF> lineRects,
                String previewText) {
            this.isImage = isImage;
            this.firstWordIndex = firstWordIndex;
            this.gemmaSegmentIndex = gemmaSegmentIndex;
            this.focusRect = copyRect(focusRect);
            this.blockRect = copyRect(blockRect);
            this.lineRects = lineRects != null
                    ? Collections.unmodifiableList(new ArrayList<RectF>(lineRects))
                    : Collections.<RectF>emptyList();
            this.previewText = previewText == null ? "" : previewText;
        }
    }

    private static final class WordLine {
        int firstWordIdx;
        int lastWordIdx;
        float left;
        float top;
        float right;
        float bottom;
        String lastToken = "";
        final StringBuilder text = new StringBuilder();
    }

    private TtsPageElementNavigator() {
    }

    public static RectF copyRect(RectF src) {
        if (src == null) return null;
        RectF r = new RectF();
        r.left = src.left;
        r.top = src.top;
        r.right = src.right;
        r.bottom = src.bottom;
        return r;
    }

    /**
     * Builds sorted top-to-bottom navigable elements (paragraphs + illustrations) from page words
     * and optional visual bounding boxes (from Gemma segments and/or bitmap figure gap scan).
     */
    public static List<NavElement> buildElementsFromWordsAndVisuals(
            List<TextWord> flatWords,
            List<RectF> visualBoxes,
            List<GemmaPageReader.Segment> gemmaSegments) {

        List<NavElement> elements = new ArrayList<NavElement>();

        // 1. Group flat page words into visual text lines, then split lines into paragraphs
        List<WordLine> lines = new ArrayList<WordLine>();
        float maxRight = 0f;
        if (flatWords != null) {
            WordLine cur = null;
            for (int i = 0; i < flatWords.size(); i++) {
                TextWord w = flatWords.get(i);
                if (w == null || TxtUtils.isEmpty(w.getWord())) {
                    continue;
                }
                float ww = w.right - w.left;
                float wh = w.bottom - w.top;
                if (ww <= 0f || wh <= 0f) {
                    continue;
                }
                if (w.right > maxRight) {
                    maxRight = w.right;
                }
                if (cur == null) {
                    cur = new WordLine();
                    cur.firstWordIdx = i;
                    cur.lastWordIdx = i;
                    cur.left = w.left;
                    cur.top = w.top;
                    cur.right = w.right;
                    cur.bottom = w.bottom;
                    cur.lastToken = w.getWord();
                    cur.text.append(w.getWord());
                } else {
                    float curH = Math.max(0.005f, cur.bottom - cur.top);
                    float curMidY = (cur.top + cur.bottom) * 0.5f;
                    float wMidY = (w.top + w.bottom) * 0.5f;
                    if (Math.abs(wMidY - curMidY) <= curH * 0.65f && w.left >= cur.left - curH * 2.5f) {
                        cur.lastWordIdx = i;
                        if (w.left < cur.left) cur.left = w.left;
                        if (w.top < cur.top) cur.top = w.top;
                        if (w.right > cur.right) cur.right = w.right;
                        if (w.bottom > cur.bottom) cur.bottom = w.bottom;
                        cur.lastToken = w.getWord();
                        if (cur.text.length() < 200) {
                            cur.text.append(' ').append(w.getWord());
                        }
                    } else {
                        lines.add(cur);
                        cur = new WordLine();
                        cur.firstWordIdx = i;
                        cur.lastWordIdx = i;
                        cur.left = w.left;
                        cur.top = w.top;
                        cur.right = w.right;
                        cur.bottom = w.bottom;
                        cur.lastToken = w.getWord();
                        cur.text.append(w.getWord());
                    }
                }
            }
            if (cur != null) {
                lines.add(cur);
            }
        }

        // Group lines into coherent paragraphs
        if (!lines.isEmpty()) {
            int pStart = 0;
            for (int i = 1; i <= lines.size(); i++) {
                boolean split = (i == lines.size());
                if (!split) {
                    WordLine prev = lines.get(i - 1);
                    WordLine next = lines.get(i);
                    float lineH = Math.max(0.008f, prev.bottom - prev.top);
                    float vGap = next.top - prev.bottom;
                    boolean bigVerticalGap = vGap > lineH * 0.48f || next.top < prev.top - lineH;
                    boolean indentedStart = (next.left - prev.left) > lineH * 1.15f
                            && endsSentenceish(prev.lastToken);
                    boolean shortPrevLineEnd = maxRight > 0.3f
                            && prev.right < (maxRight - lineH * 3.0f)
                            && endsSentenceish(prev.lastToken);
                    if (bigVerticalGap || indentedStart || shortPrevLineEnd) {
                        split = true;
                    }
                }
                if (split) {
                    WordLine firstLine = lines.get(pStart);
                    int firstWordIdx = firstLine.firstWordIdx;
                    TextWord fw = flatWords.get(firstWordIdx);
                    RectF focus = copyRect(fw);
                    RectF union = new RectF();
                    union.left = firstLine.left;
                    union.top = firstLine.top;
                    union.right = firstLine.right;
                    union.bottom = firstLine.bottom;
                    List<RectF> pLineRects = new ArrayList<RectF>();
                    StringBuilder preview = new StringBuilder();
                    for (int k = pStart; k < i; k++) {
                        WordLine wl = lines.get(k);
                        RectF lr = new RectF();
                        lr.left = wl.left;
                        lr.top = wl.top;
                        lr.right = wl.right;
                        lr.bottom = wl.bottom;
                        pLineRects.add(lr);
                        if (wl.left < union.left) union.left = wl.left;
                        if (wl.top < union.top) union.top = wl.top;
                        if (wl.right > union.right) union.right = wl.right;
                        if (wl.bottom > union.bottom) union.bottom = wl.bottom;
                        if (preview.length() < 160) {
                            if (preview.length() > 0) preview.append(' ');
                            preview.append(wl.text);
                        }
                    }
                    int mappedSeg = matchGemmaSegmentForBox(gemmaSegments, false, union);
                    elements.add(new NavElement(
                            false,
                            firstWordIdx,
                            mappedSeg,
                            focus != null ? focus : union,
                            union,
                            pLineRects,
                            preview.toString()));
                    pStart = i;
                }
            }
        }

        // 2. Collect deduplicated illustration / visual boxes (from Gemma visual segments + detected figure gaps)
        List<RectF> mergedVisuals = new ArrayList<RectF>();
        List<Integer> mergedVisualSegIdx = new ArrayList<Integer>();
        if (gemmaSegments != null) {
            for (int s = 0; s < gemmaSegments.size(); s++) {
                GemmaPageReader.Segment seg = gemmaSegments.get(s);
                if (seg != null && seg.isVisual && seg.box != null
                        && (seg.box.right - seg.box.left) > 0.04f
                        && (seg.box.bottom - seg.box.top) > 0.03f) {
                    mergedVisuals.add(copyRect(seg.box));
                    mergedVisualSegIdx.add(s);
                }
            }
        }
        if (visualBoxes != null) {
            for (RectF vb : visualBoxes) {
                if (vb == null || (vb.right - vb.left) <= 0.05f || (vb.bottom - vb.top) <= 0.04f) {
                    continue;
                }
                boolean overlapsExisting = false;
                for (RectF ex : mergedVisuals) {
                    if (iou(ex, vb) > 0.25f) {
                        overlapsExisting = true;
                        break;
                    }
                }
                if (!overlapsExisting) {
                    mergedVisuals.add(copyRect(vb));
                    mergedVisualSegIdx.add(matchGemmaSegmentForBox(gemmaSegments, true, vb));
                }
            }
        }

        for (int v = 0; v < mergedVisuals.size(); v++) {
            RectF box = mergedVisuals.get(v);
            int segIdx = mergedVisualSegIdx.get(v);
            String vText = (segIdx >= 0 && gemmaSegments != null && segIdx < gemmaSegments.size())
                    ? gemmaSegments.get(segIdx).text
                    : "[Illustration]";
            elements.add(new NavElement(
                    true,
                    IMAGE_MARKER_BASE_INDEX + v,
                    segIdx,
                    box,
                    box,
                    Collections.<RectF>emptyList(),
                    vText));
        }

        // 3. Sort all paragraphs & illustrations in natural top-to-bottom reading order
        Collections.sort(elements, new Comparator<NavElement>() {
            @Override
            public int compare(NavElement a, NavElement b) {
                float ay = a.blockRect != null ? a.blockRect.top : 0f;
                float by = b.blockRect != null ? b.blockRect.top : 0f;
                int cmp = Float.compare(ay, by);
                if (cmp != 0) return cmp;
                float ax = a.blockRect != null ? a.blockRect.left : 0f;
                float bx = b.blockRect != null ? b.blockRect.left : 0f;
                return Float.compare(ax, bx);
            }
        });

        return elements;
    }

    /**
     * Resolves which element in {@code elements} currently owns the active reading marker (or -1 if none).
     */
    public static int findCurrentElementIndex(
            List<NavElement> elements,
            int activeWordIdx,
            RectF activeMarkerRect,
            int activeGemmaSegIdx) {
        if (elements == null || elements.isEmpty()) {
            return -1;
        }
        if (activeGemmaSegIdx >= 0) {
            for (int i = 0; i < elements.size(); i++) {
                if (elements.get(i).gemmaSegmentIndex == activeGemmaSegIdx) {
                    return i;
                }
            }
        }
        if (activeWordIdx >= IMAGE_MARKER_BASE_INDEX) {
            for (int i = 0; i < elements.size(); i++) {
                if (elements.get(i).isImage && elements.get(i).firstWordIndex == activeWordIdx) {
                    return i;
                }
            }
        }
        if (activeMarkerRect != null && activeWordIdx >= IMAGE_MARKER_BASE_INDEX) {
            float cy = (activeMarkerRect.top + activeMarkerRect.bottom) * 0.5f;
            for (int i = 0; i < elements.size(); i++) {
                RectF b = elements.get(i).blockRect;
                if (b != null && cy >= b.top - 0.02f && cy <= b.bottom + 0.02f) {
                    return i;
                }
            }
        }
        if (activeWordIdx >= 0 && activeWordIdx < IMAGE_MARKER_BASE_INDEX) {
            int bestParagraphIdx = -1;
            for (int i = 0; i < elements.size(); i++) {
                NavElement el = elements.get(i);
                if (!el.isImage && el.firstWordIndex <= activeWordIdx) {
                    bestParagraphIdx = i;
                }
            }
            if (bestParagraphIdx >= 0) {
                return bestParagraphIdx;
            }
        }
        if (activeMarkerRect != null) {
            float cy = (activeMarkerRect.top + activeMarkerRect.bottom) * 0.5f;
            int closest = 0;
            float bestDist = Float.MAX_VALUE;
            for (int i = 0; i < elements.size(); i++) {
                RectF b = elements.get(i).blockRect;
                if (b == null) continue;
                float mid = (b.top + b.bottom) * 0.5f;
                float d = Math.abs(cy - mid);
                if (d < bestDist) {
                    bestDist = d;
                    closest = i;
                }
            }
            return closest;
        }
        return -1;
    }

    /**
     * Fast offline figure/illustration detector on a rendered thumbnail of {@code CodecPage}:
     * scans vertical text-free bands (>= 11% of page height) for non-uniform visual artwork/diagrams.
     */
    public static List<RectF> detectVisualFigureGaps(CodecPage page, List<TextWord> flatWords) {
        List<RectF> figures = new ArrayList<RectF>();
        if (page == null) {
            return figures;
        }
        // Collect occupied text Y intervals
        List<float[]> textBands = new ArrayList<float[]>();
        if (flatWords != null) {
            for (TextWord w : flatWords) {
                if (w == null || (w.bottom - w.top) <= 0f) continue;
                textBands.add(new float[]{Math.max(0f, w.top - 0.008f), Math.min(1f, w.bottom + 0.008f)});
            }
        }
        Collections.sort(textBands, new Comparator<float[]>() {
            @Override
            public int compare(float[] a, float[] b) {
                return Float.compare(a[0], b[0]);
            }
        });

        List<float[]> candidateGaps = new ArrayList<float[]>();
        float cursorY = 0.05f;
        for (float[] b : textBands) {
            if (b[0] - cursorY >= 0.11f) {
                candidateGaps.add(new float[]{cursorY, b[0]});
            }
            if (b[1] > cursorY) {
                cursorY = b[1];
            }
        }
        if (0.94f - cursorY >= 0.12f) {
            candidateGaps.add(new float[]{cursorY, 0.94f});
        }
        if (candidateGaps.isEmpty()) {
            return figures;
        }

        Bitmap bmp = null;
        try {
            int tw = 120;
            int th = 168;
            org.ebookdroid.common.bitmaps.BitmapRef ref =
                    page.renderBitmap(tw, th, new RectF(0f, 0f, 1f, 1f), false);
            bmp = ref != null ? ref.getBitmap() : null;
            if (bmp == null || bmp.isRecycled()) {
                return figures;
            }
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int[] pixels = new int[w * h];
            bmp.getPixels(pixels, 0, w, 0, 0, w, h);
            // Sample corner background luminance
            int bgPixel = pixels[Math.min(pixels.length - 1, w * 2 + 2)];
            int bgR = (bgPixel >> 16) & 0xFF;
            int bgG = (bgPixel >> 8) & 0xFF;
            int bgB = bgPixel & 0xFF;

            for (float[] gap : candidateGaps) {
                int y0 = Math.max(2, Math.round(gap[0] * h));
                int y1 = Math.min(h - 2, Math.round(gap[1] * h));
                if (y1 - y0 < 12) continue;

                int minX = w, maxX = 0, minY = h, maxY = 0, inkCount = 0;
                int xPad = Math.max(4, w / 16);
                for (int y = y0; y < y1; y++) {
                    int rowOff = y * w;
                    for (int x = xPad; x < w - xPad; x++) {
                        int c = pixels[rowOff + x];
                        int dr = Math.abs(((c >> 16) & 0xFF) - bgR);
                        int dg = Math.abs(((c >> 8) & 0xFF) - bgG);
                        int db = Math.abs((c & 0xFF) - bgB);
                        if (dr + dg + db > 42) {
                            inkCount++;
                            if (x < minX) minX = x;
                            if (x > maxX) maxX = x;
                            if (y < minY) minY = y;
                            if (y > maxY) maxY = y;
                        }
                    }
                }
                int area = Math.max(1, (y1 - y0) * (w - 2 * xPad));
                if (inkCount > area * 0.035f && (maxX - minX) > w * 0.16f && (maxY - minY) > h * 0.07f) {
                    RectF fig = new RectF();
                    fig.left = Math.max(0.04f, (minX / (float) w) - 0.02f);
                    fig.top = Math.max(0.02f, (minY / (float) h) - 0.015f);
                    fig.right = Math.min(0.96f, (maxX / (float) w) + 0.02f);
                    fig.bottom = Math.min(0.96f, (maxY / (float) h) + 0.015f);
                    figures.add(fig);
                }
            }
        } catch (Throwable t) {
            LOG.d("detectVisualFigureGaps", t.getMessage());
        }
        return figures;
    }

    private static final int PAGE_ELEMENTS_CACHE_MAX = 6;
    private static final java.util.Map<String, List<NavElement>> PAGE_ELEMENTS_LRU =
            Collections.synchronizedMap(new java.util.LinkedHashMap<String, List<NavElement>>(8, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, List<NavElement>> eldest) {
                    return size() > PAGE_ELEMENTS_CACHE_MAX;
                }
            });

    /**
     * Convenience helper extracting flat words + figure boxes directly from an open {@code CodecDocument},
     * backed by a 6-page LRU cache so consecutive `↺` / `↻` element-step taps execute in <0.1ms!
     */
    public static List<NavElement> extractPageElements(
            CodecDocument doc,
            String bookPath,
            int page0,
            List<GemmaPageReader.Segment> activeSegments) {
        if (doc == null || page0 < 0 || page0 >= doc.getPageCount()) {
            return Collections.emptyList();
        }
        int segCount = activeSegments != null ? activeSegments.size() : 0;
        String cacheKey = TxtUtils.isNotEmpty(bookPath)
                ? (bookPath + "#" + page0 + "#" + segCount + "#" + com.foobnix.model.AppState.get().ttsCleanText)
                : "";
        if (!cacheKey.isEmpty()) {
            List<NavElement> cachedList = PAGE_ELEMENTS_LRU.get(cacheKey);
            if (cachedList != null && !cachedList.isEmpty()) {
                return cachedList;
            }
        }

        CodecPage page = null;
        try {
            page = doc.getPage(page0);
            if (page == null || page.isRecycled()) {
                return Collections.emptyList();
            }
            String rawHtml = TxtUtils.replaceHTMLforTTS(page.getPageHTML());
            String cleaned = com.foobnix.model.AppState.get().ttsCleanText
                    ? TtsTextCleaner.clean(rawHtml)
                    : rawHtml;
            List<TextWord> flat = new ArrayList<TextWord>();
            TextWord[][] words2d = page.getText();
            if (words2d != null) {
                for (TextWord[] line : words2d) {
                    if (line == null) continue;
                    for (TextWord w : line) {
                        if (w != null && TxtUtils.isNotEmpty(w.getWord())) {
                            flat.add(w);
                        }
                    }
                }
            }
            if (com.foobnix.model.AppState.get().ttsCleanText) {
                TtsTextCleaner.dropUnspokenWords(flat, cleaned);
            }

            List<GemmaPageReader.Segment> segs = activeSegments;
            if ((segs == null || segs.isEmpty()) && TxtUtils.isNotEmpty(bookPath)) {
                String diskKey = TtsPageDiskCache.buildGemmaKey(
                        bookPath, page0, rawHtml == null ? "" : rawHtml.trim(),
                        com.foobnix.model.AppState.get().ttsGemmaPrompt);
                GemmaPageReader.PageResult cached = TtsPageDiskCache.getGemmaPage(diskKey);
                if (cached != null && cached.segments != null) {
                    segs = cached.segments;
                }
            }

            List<RectF> visuals = detectVisualFigureGaps(page, flat);
            List<NavElement> built = Collections.unmodifiableList(
                    buildElementsFromWordsAndVisuals(flat, visuals, segs));
            if (!cacheKey.isEmpty() && !built.isEmpty()) {
                PAGE_ELEMENTS_LRU.put(cacheKey, built);
            }
            return built;
        } catch (Throwable t) {
            LOG.e(t);
            return Collections.emptyList();
        } finally {
            if (page != null && !page.isRecycled()) {
                try {
                    page.recycle();
                } catch (Throwable ignored) {}
            }
        }
    }

    private static int matchGemmaSegmentForBox(
            List<GemmaPageReader.Segment> segs,
            boolean wantVisual,
            RectF box) {
        if (segs == null || segs.isEmpty() || box == null) {
            return -1;
        }
        int bestIdx = -1;
        float bestOverlap = 0.15f;
        for (int i = 0; i < segs.size(); i++) {
            GemmaPageReader.Segment s = segs.get(i);
            if (s == null || s.box == null || s.isVisual != wantVisual) continue;
            float ov = verticalOverlapRatio(box, s.box);
            if (ov > bestOverlap) {
                bestOverlap = ov;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private static float verticalOverlapRatio(RectF a, RectF b) {
        float top = Math.max(a.top, b.top);
        float bot = Math.min(a.bottom, b.bottom);
        if (bot <= top) return 0f;
        float minH = Math.max(0.01f, Math.min(a.bottom - a.top, b.bottom - b.top));
        return (bot - top) / minH;
    }

    private static float iou(RectF a, RectF b) {
        float ix0 = Math.max(a.left, b.left);
        float iy0 = Math.max(a.top, b.top);
        float ix1 = Math.min(a.right, b.right);
        float iy1 = Math.min(a.bottom, b.bottom);
        if (ix1 <= ix0 || iy1 <= iy0) return 0f;
        float inter = (ix1 - ix0) * (iy1 - iy0);
        float areaA = Math.max(0f, (a.right - a.left) * (a.bottom - a.top));
        float areaB = Math.max(0f, (b.right - b.left) * (b.bottom - b.top));
        float denom = areaA + areaB - inter;
        return denom > 0f ? (inter / denom) : 0f;
    }

    private static boolean endsSentenceish(String s) {
        if (s == null || s.isEmpty()) return false;
        char c = s.charAt(s.length() - 1);
        return c == '.' || c == '!' || c == '?' || c == ':' || c == ';' || c == '»' || c == '"' || c == '”';
    }

    /**
     * Heuristic check for whether a page contains detected illustration/figure bands, dense math/matrix
     * formulas, or lacks extracted text (scanned PDF), signaling that Z.ai should route the page to
     * its multimodal Vision model ({@code glm-4.6v-flash}) instead of text-only {@code glm-4.7-flash}.
     */
    public static boolean pageLikelyNeedsVision(String rawText, List<RectF> visualBoxes) {
        if (visualBoxes != null && !visualBoxes.isEmpty()) {
            return true;
        }
        String trimmed = rawText == null ? "" : rawText.trim();
        if (trimmed.length() < 45) {
            return true;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '∑' || c == '∫' || c == '√' || c == '≈' || c == '≠' || c == '≤' || c == '≥'
                    || c == '±' || c == '∂' || c == '∇' || c == '∞' || c == '∈' || c == '∀') {
                return true;
            }
        }
        return false;
    }

    /**
     * Builds ordered, full-text paragraph and figure {@link GemmaPageReader.AnchorBlock}s with
     * real normalized [0..1] bounding boxes directly from Librera's {@link TextWord} layout so
     * AI narrators receive clean `[P1]`, `[P2]`, `[FIG1]` blocks without guessing coordinates!
     */
    public static List<GemmaPageReader.AnchorBlock> buildAnchorBlocksForAi(
            List<TextWord> flatWords,
            List<RectF> visualBoxes) {
        List<GemmaPageReader.AnchorBlock> out = new ArrayList<GemmaPageReader.AnchorBlock>();

        // 1. Group flat words into untruncated visual lines
        final class FullLine {
            float left, top, right, bottom;
            String lastToken = "";
            final StringBuilder fullText = new StringBuilder();
        }
        List<FullLine> lines = new ArrayList<FullLine>();
        float maxRight = 0f;
        if (flatWords != null) {
            FullLine cur = null;
            for (int i = 0; i < flatWords.size(); i++) {
                TextWord w = flatWords.get(i);
                if (w == null || TxtUtils.isEmpty(w.getWord())) continue;
                float ww = w.right - w.left;
                float wh = w.bottom - w.top;
                if (ww <= 0f || wh <= 0f) continue;
                if (w.right > maxRight) maxRight = w.right;
                String tok = w.getWord().trim();
                if (tok.isEmpty()) continue;
                if (cur == null) {
                    cur = new FullLine();
                    cur.left = w.left;
                    cur.top = w.top;
                    cur.right = w.right;
                    cur.bottom = w.bottom;
                    cur.lastToken = tok;
                    cur.fullText.append(tok);
                } else {
                    float curH = Math.max(0.005f, cur.bottom - cur.top);
                    float curMidY = (cur.top + cur.bottom) * 0.5f;
                    float wMidY = (w.top + w.bottom) * 0.5f;
                    if (Math.abs(wMidY - curMidY) <= curH * 0.65f && w.left >= cur.left - curH * 2.5f) {
                        if (w.left < cur.left) cur.left = w.left;
                        if (w.top < cur.top) cur.top = w.top;
                        if (w.right > cur.right) cur.right = w.right;
                        if (w.bottom > cur.bottom) cur.bottom = w.bottom;
                        cur.lastToken = tok;
                        cur.fullText.append(' ').append(tok);
                    } else {
                        lines.add(cur);
                        cur = new FullLine();
                        cur.left = w.left;
                        cur.top = w.top;
                        cur.right = w.right;
                        cur.bottom = w.bottom;
                        cur.lastToken = tok;
                        cur.fullText.append(tok);
                    }
                }
            }
            if (cur != null) {
                lines.add(cur);
            }
        }

        final class RawElem {
            final boolean isVisual;
            final RectF box;
            final String text;

            RawElem(boolean isVisual, RectF box, String text) {
                this.isVisual = isVisual;
                this.box = box;
                this.text = text;
            }
        }
        List<RawElem> rawElems = new ArrayList<RawElem>();

        if (!lines.isEmpty()) {
            int pStart = 0;
            for (int i = 1; i <= lines.size(); i++) {
                boolean split = (i == lines.size());
                if (!split) {
                    FullLine prev = lines.get(i - 1);
                    FullLine next = lines.get(i);
                    float lineH = Math.max(0.008f, prev.bottom - prev.top);
                    float vGap = next.top - prev.bottom;
                    boolean bigVerticalGap = vGap > lineH * 0.48f || next.top < prev.top - lineH;
                    boolean indentedStart = (next.left - prev.left) > lineH * 1.15f
                            && endsSentenceish(prev.lastToken);
                    boolean shortPrevLineEnd = maxRight > 0.3f
                            && prev.right < (maxRight - lineH * 3.0f)
                            && endsSentenceish(prev.lastToken);
                    if (bigVerticalGap || indentedStart || shortPrevLineEnd) {
                        split = true;
                    }
                }
                if (split) {
                    FullLine first = lines.get(pStart);
                    RectF union = new RectF();
                    union.left = first.left;
                    union.top = first.top;
                    union.right = first.right;
                    union.bottom = first.bottom;
                    StringBuilder paraText = new StringBuilder();
                    for (int k = pStart; k < i; k++) {
                        FullLine fl = lines.get(k);
                        if (fl.left < union.left) union.left = fl.left;
                        if (fl.top < union.top) union.top = fl.top;
                        if (fl.right > union.right) union.right = fl.right;
                        if (fl.bottom > union.bottom) union.bottom = fl.bottom;
                        String lineStr = fl.fullText.toString().trim();
                        if (lineStr.isEmpty()) continue;
                        if (paraText.length() > 0) {
                            char lastCh = paraText.charAt(paraText.length() - 1);
                            if ((lastCh == '-' || lastCh == '\u00AD')
                                    && paraText.length() >= 2
                                    && Character.isLetter(paraText.charAt(paraText.length() - 2))
                                    && Character.isLowerCase(lineStr.charAt(0))) {
                                paraText.setLength(paraText.length() - 1);
                                paraText.append(lineStr);
                            } else {
                                paraText.append(' ').append(lineStr);
                            }
                        } else {
                            paraText.append(lineStr);
                        }
                    }
                    if (paraText.length() > 0) {
                        rawElems.add(new RawElem(false, union, paraText.toString()));
                    }
                    pStart = i;
                }
            }
        }

        if (visualBoxes != null) {
            for (RectF vb : visualBoxes) {
                if (vb == null || (vb.right - vb.left) <= 0.05f || (vb.bottom - vb.top) <= 0.04f) {
                    continue;
                }
                rawElems.add(new RawElem(true, copyRect(vb), ""));
            }
        }

        Collections.sort(rawElems, new Comparator<RawElem>() {
            @Override
            public int compare(RawElem a, RawElem b) {
                float ay = a.box != null ? a.box.top : 0f;
                float by = b.box != null ? b.box.top : 0f;
                int cmp = Float.compare(ay, by);
                if (cmp != 0) return cmp;
                float ax = a.box != null ? a.box.left : 0f;
                float bx = b.box != null ? b.box.left : 0f;
                return Float.compare(ax, bx);
            }
        });

        int pCounter = 0;
        int figCounter = 0;
        for (RawElem el : rawElems) {
            String id = el.isVisual ? ("FIG" + (++figCounter)) : ("P" + (++pCounter));
            out.add(new GemmaPageReader.AnchorBlock(id, el.isVisual, el.box, el.text));
        }
        return out;
    }
}
