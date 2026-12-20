package com.foobnix.tts;

import com.foobnix.android.utils.TxtUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Thread-safe tracker of what the AI narrator has already read across the previous 10 pages,
 * plus the exact stopping point on the current page (exact page number, segment index, word offset,
 * spoken text up to the pause/interruption point, and unread remainder on the current page).
 *
 * Used to construct the default persona system prompt for Live Voice Conversation with Gemma so
 * Gemma responds in-character knowing everything it narrated over the last 10 pages and the exact
 * sentence/word where narration stopped!
 */
public final class NarratorContextTracker {

    public static final int MAX_PREVIOUS_PAGES = 10;
    private static final int MAX_CHARS_PER_HISTORY_PAGE = 2600;
    private static final int MAX_CHARS_CURRENT_SIDE = 3200;

    public static final class PageNarrationEntry {
        public final int pageNumber0;
        public final String spokenText;

        public PageNarrationEntry(int pageNumber0, String spokenText) {
            this.pageNumber0 = pageNumber0;
            this.spokenText = trimMiddleOrTail(spokenText, MAX_CHARS_PER_PAGE_SAFE());
        }

        private static int MAX_CHARS_PER_PAGE_SAFE() {
            return MAX_CHARS_PER_HISTORY_PAGE;
        }
    }

    public static final class StopSnapshot {
        public final String bookPath;
        public final String bookTitle;
        public final int currentPage0;
        public final int totalPages;
        public final int segmentIndex;
        public final int wordOffsetInSegment;
        public final String lastSpokenWord;
        public final String spokenSoFarOnCurrentPage;
        public final String unreadRemainderOnCurrentPage;
        public final String activeVoiceId;
        public final String detectedLanguageCode;
        public final VoiceFilterEngine.Params activeVoiceFilter;
        public final List<PageNarrationEntry> previousTenPages;

        public StopSnapshot(
                String bookPath,
                String bookTitle,
                int currentPage0,
                int totalPages,
                int segmentIndex,
                int wordOffsetInSegment,
                String lastSpokenWord,
                String spokenSoFarOnCurrentPage,
                String unreadRemainderOnCurrentPage,
                String activeVoiceId,
                String detectedLanguageCode,
                VoiceFilterEngine.Params activeVoiceFilter,
                List<PageNarrationEntry> previousTenPages) {
            this.bookPath = nonNull(bookPath);
            this.bookTitle = nonNull(bookTitle);
            this.currentPage0 = Math.max(0, currentPage0);
            this.totalPages = Math.max(1, totalPages);
            this.segmentIndex = Math.max(0, segmentIndex);
            this.wordOffsetInSegment = Math.max(0, wordOffsetInSegment);
            this.lastSpokenWord = nonNull(lastSpokenWord);
            this.spokenSoFarOnCurrentPage = trimTail(spokenSoFarOnCurrentPage, MAX_CHARS_CURRENT_SIDE);
            this.unreadRemainderOnCurrentPage = trimHead(unreadRemainderOnCurrentPage, MAX_CHARS_CURRENT_SIDE);
            this.activeVoiceId = nonNull(activeVoiceId);
            this.detectedLanguageCode = nonNull(detectedLanguageCode);
            this.activeVoiceFilter = activeVoiceFilter != null ? activeVoiceFilter : VoiceFilterEngine.Params.NEUTRAL;
            this.previousTenPages = previousTenPages != null
                    ? Collections.unmodifiableList(new ArrayList<PageNarrationEntry>(previousTenPages))
                    : Collections.<PageNarrationEntry>emptyList();
        }
    }

    private static final NarratorContextTracker INSTANCE = new NarratorContextTracker();

    public static NarratorContextTracker get() {
        return INSTANCE;
    }

    private final Object lock = new Object();
    private String currentBookPath = "";
    private String currentBookTitle = "";
    private int currentPage0 = 0;
    private int totalPages = 1;
    private List<String> currentPageSegmentTexts = new ArrayList<String>();
    private int activeSegIdx = 0;
    private int activeWordIdxInSeg = 0;
    private String lastSpokenWord = "";
    private String activeVoiceId = "";
    private String detectedLang = "";
    private VoiceFilterEngine.Params activeFilter = VoiceFilterEngine.Params.NEUTRAL;

    // Ordered map pageNumber0 -> spoken text, capped cleanly around recent pages
    private final LinkedHashMap<Integer, String> narratedPagesByNum =
            new LinkedHashMap<Integer, String>(24, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, String> eldest) {
                    return size() > 32;
                }
            };

    private NarratorContextTracker() {
    }

    public void resetForTesting() {
        synchronized (lock) {
            currentBookPath = "";
            currentBookTitle = "";
            currentPage0 = 0;
            totalPages = 1;
            currentPageSegmentTexts.clear();
            activeSegIdx = 0;
            activeWordIdxInSeg = 0;
            lastSpokenWord = "";
            activeVoiceId = "";
            detectedLang = "";
            activeFilter = VoiceFilterEngine.Params.NEUTRAL;
            narratedPagesByNum.clear();
        }
    }

    public void onPageSessionStarted(
            String bookPath,
            String bookTitle,
            int page0,
            int totalPageCount,
            List<GemmaPageReader.Segment> segments,
            int startSegIdx,
            int startWordBoundaryIdx,
            String voiceId,
            String langCode,
            VoiceFilterEngine.Params filter) {
        synchronized (lock) {
            String safeBook = nonNull(bookPath);
            if (!safeBook.isEmpty() && !safeBook.equals(currentBookPath)) {
                narratedPagesByNum.clear();
                currentBookPath = safeBook;
            }
            if (!nonNull(bookTitle).isEmpty()) {
                currentBookTitle = bookTitle.trim();
            }
            currentPage0 = Math.max(0, page0);
            if (totalPageCount > 0) {
                totalPages = totalPageCount;
            }
            currentPageSegmentTexts = new ArrayList<String>();
            if (segments != null) {
                for (GemmaPageReader.Segment s : segments) {
                    currentPageSegmentTexts.add(s != null && s.text != null ? s.text.trim() : "");
                }
            }
            activeSegIdx = Math.max(0, startSegIdx);
            activeWordIdxInSeg = Math.max(0, startWordBoundaryIdx);
            lastSpokenWord = "";
            if (!nonNull(voiceId).isEmpty()) {
                activeVoiceId = voiceId.trim();
            }
            if (!nonNull(langCode).isEmpty()) {
                detectedLang = langCode.trim();
            }
            if (filter != null) {
                activeFilter = filter;
            }
        }
    }

    public void onSegmentlistExpanded(List<GemmaPageReader.Segment> segments, String voiceId, String langCode, VoiceFilterEngine.Params filter) {
        synchronized (lock) {
            currentPageSegmentTexts = new ArrayList<String>();
            if (segments != null) {
                for (GemmaPageReader.Segment s : segments) {
                    currentPageSegmentTexts.add(s != null && s.text != null ? s.text.trim() : "");
                }
            }
            if (!nonNull(voiceId).isEmpty()) {
                activeVoiceId = voiceId.trim();
            }
            if (!nonNull(langCode).isEmpty()) {
                detectedLang = langCode.trim();
            }
            if (filter != null) {
                activeFilter = filter;
            }
        }
    }

    public void onWordSpoken(int page0, int segIdx, int wordIdxInSeg, String wordText) {
        synchronized (lock) {
            if (page0 >= 0) {
                currentPage0 = page0;
            }
            activeSegIdx = Math.max(0, segIdx);
            activeWordIdxInSeg = Math.max(0, wordIdxInSeg);
            if (wordText != null && !wordText.trim().isEmpty()) {
                lastSpokenWord = wordText.trim();
            }
        }
    }

    public void recordCompletedOrBackfilledPage(String bookPath, int page0, String spokenText) {
        if (page0 < 0 || spokenText == null || spokenText.trim().isEmpty()) {
            return;
        }
        synchronized (lock) {
            String safeBook = nonNull(bookPath);
            if (!safeBook.isEmpty() && !safeBook.equals(currentBookPath)) {
                narratedPagesByNum.clear();
                currentBookPath = safeBook;
            }
            narratedPagesByNum.put(page0, trimHead(spokenText.trim(), MAX_CHARS_PER_HISTORY_PAGE));
        }
    }

    public boolean hasRecordedPage(String bookPath, int page0) {
        synchronized (lock) {
            if (!nonNull(bookPath).equals(currentBookPath)) {
                return false;
            }
            String v = narratedPagesByNum.get(page0);
            return v != null && !v.isEmpty();
        }
    }

    public StopSnapshot captureSnapshot(int fallbackPage0, int fallbackTotalPages, String fallbackCurrentPageFullText) {
        synchronized (lock) {
            int p0 = currentPageSegmentTexts.isEmpty() && fallbackPage0 >= 0 ? fallbackPage0 : currentPage0;
            int tot = totalPages > 1 ? totalPages : Math.max(1, fallbackTotalPages);

            StringBuilder spokenBuilder = new StringBuilder();
            StringBuilder unreadBuilder = new StringBuilder();

            if (!currentPageSegmentTexts.isEmpty()) {
                int clampedSeg = Math.min(activeSegIdx, currentPageSegmentTexts.size() - 1);
                for (int i = 0; i < clampedSeg; i++) {
                    String s = currentPageSegmentTexts.get(i);
                    if (!s.isEmpty()) {
                        if (spokenBuilder.length() > 0) spokenBuilder.append(' ');
                        spokenBuilder.append(s);
                    }
                }
                String midSeg = currentPageSegmentTexts.get(clampedSeg);
                if (!midSeg.isEmpty()) {
                    String[] tokens = midSeg.split("\\s+");
                    int splitWordCount = Math.min(tokens.length, activeWordIdxInSeg + (lastSpokenWord.isEmpty() ? 0 : 1));
                    for (int w = 0; w < splitWordCount; w++) {
                        if (spokenBuilder.length() > 0) spokenBuilder.append(' ');
                        spokenBuilder.append(tokens[w]);
                    }
                    for (int w = splitWordCount; w < tokens.length; w++) {
                        if (unreadBuilder.length() > 0) unreadBuilder.append(' ');
                        unreadBuilder.append(tokens[w]);
                    }
                }
                for (int i = clampedSeg + 1; i < currentPageSegmentTexts.size(); i++) {
                    String s = currentPageSegmentTexts.get(i);
                    if (!s.isEmpty()) {
                        if (unreadBuilder.length() > 0) unreadBuilder.append(' ');
                        unreadBuilder.append(s);
                    }
                }
            } else if (fallbackCurrentPageFullText != null && !fallbackCurrentPageFullText.trim().isEmpty()) {
                // Reader was opened on this page before TTS ran or in system TTS mode
                unreadBuilder.append(fallbackCurrentPageFullText.trim());
            }

            List<PageNarrationEntry> prevTen = new ArrayList<PageNarrationEntry>();
            int startHistPage = Math.max(0, p0 - MAX_PREVIOUS_PAGES);
            for (int hp = startHistPage; hp < p0; hp++) {
                String txt = narratedPagesByNum.get(hp);
                if (txt != null && !txt.isEmpty()) {
                    prevTen.add(new PageNarrationEntry(hp, txt));
                }
            }

            return new StopSnapshot(
                    currentBookPath,
                    currentBookTitle,
                    p0,
                    tot,
                    activeSegIdx,
                    activeWordIdxInSeg,
                    lastSpokenWord,
                    spokenBuilder.toString(),
                    unreadBuilder.toString(),
                    activeVoiceId,
                    detectedLang,
                    activeFilter,
                    prevTen);
        }
    }

    /**
     * Builds the default rich system prompt for Gemma Live Conversation containing:
     * 1. Exact persona / character scenario Gemma was following during narration,
     * 2. Rolling content of the previous 10 pages already narrated,
     * 3. Exact stopping location on the current page (spoken text up to the exact word where paused + unread remainder).
     */
    public static String buildLiveConversationSystemPrompt(
            String personaName,
            String personaScenarioPrompt,
            StopSnapshot snapshot) {
        StringBuilder sb = new StringBuilder(6144);
        String safePersonaName = nonNull(personaName).isEmpty() ? "Book Narrator" : personaName.trim();
        String safeScenario = nonNull(personaScenarioPrompt);

        sb.append("You are in a LIVE, real-time voice conversation with the reader/listener right inside their book reader.\n")
                .append("The listener just paused/interrupted your live audiobook narration to speak with you directly by voice.\n\n")
                .append("=== 1. YOUR ACTIVE NARRATOR PERSONA & VOICE CHARACTER ===\n")
                .append("Persona Name: ").append(safePersonaName).append("\n");
        if (!safeScenario.isEmpty()) {
            sb.append("Persona Instructions & Style (STAY 100% IN THIS EXACT CHARACTER, TIMBRE, AND MANNER OF SPEAKING):\n")
                    .append(safeScenario).append("\n");
        } else {
            sb.append("Persona Style: Warm, perceptive, natural audiobook narrator and thoughtful reading companion.\n");
        }

        sb.append("\n").append(TtsVoiceCatalog.buildGemmaPromptSection());
        sb.append("\n=== 2. PREVIOUS 10 PAGES YOU ALREADY NARRATED TO THE LISTENER ===\n");
        if (snapshot != null && !snapshot.bookTitle.isEmpty()) {
            sb.append("Book: ").append(snapshot.bookTitle).append("\n");
        }
        if (snapshot != null && !snapshot.previousTenPages.isEmpty()) {
            for (PageNarrationEntry entry : snapshot.previousTenPages) {
                sb.append("[Page ").append(entry.pageNumber0 + 1).append("]: ")
                        .append(entry.spokenText).append("\n\n");
            }
        } else {
            sb.append("(Narration began on the current page — no earlier pages precede this point.)\n\n");
        }

        sb.append("=== 3. EXACT PLACE WHERE YOU STOPPED READING ===\n");
        if (snapshot != null) {
            sb.append("Current Page: ").append(snapshot.currentPage0 + 1)
                    .append(" of ").append(snapshot.totalPages)
                    .append(" (Segment #").append(snapshot.segmentIndex + 1)
                    .append(", Word #").append(snapshot.wordOffsetInSegment + 1);
            if (!snapshot.lastSpokenWord.isEmpty()) {
                sb.append(", stopped right on the word \"").append(snapshot.lastSpokenWord).append("\"");
            }
            sb.append(").\n");

            if (!snapshot.spokenSoFarOnCurrentPage.isEmpty()) {
                sb.append("Text you ALREADY READ ALOUD on Page ").append(snapshot.currentPage0 + 1)
                        .append(" right before stopping:\n\"\"\"\n")
                        .append(snapshot.spokenSoFarOnCurrentPage)
                        .append("\n\"\"\"\n");
            } else {
                sb.append("You stopped right at the beginning of Page ").append(snapshot.currentPage0 + 1).append(".\n");
            }

            if (!snapshot.unreadRemainderOnCurrentPage.isEmpty()) {
                sb.append("Upcoming text on Page ").append(snapshot.currentPage0 + 1)
                        .append(" NOT YET read aloud (avoid spoiling surprises unless the listener asks):\n\"\"\"\n")
                        .append(snapshot.unreadRemainderOnCurrentPage)
                        .append("\n\"\"\"\n");
            }
        }

        sb.append("\n=== LIVE VOICE CONVERSATION RULES ===\n")
                .append("- Answer the listener naturally in real-time spoken prose (NO markdown asterisks, NO bullet lists, NO JSON, NO stage directions) because your words are synthesized directly into speech via Microsoft Edge Neural TTS.\n")
                .append("- VECTORS, MATRICES & FORMULAS: Never read raw coordinate tuples mechanically like \"(1, -1, 1)\" -> \"один минус один один\" or \"1 1 4 + 1 2 4\". Always explain in simple, intuitive human words what the vector or matrix means and what operation is happening, referring back naturally to your own previous words (e.g. \"давайте возьмём предыдущий вектор и прибавим к нему этот новый вектор…\" or \"возьмём произвольный вектор и посмотрим, как матрица его преобразует…\").\n")
                .append("- VISUAL POINTING ON THE BOOK PAGE: When you explain or point out an illustration, diagram, chart, figure, or formula visible on the current page image, prefix your spoken explanation with a single tag `[SHOW:ymin,xmin,ymax,xmax]` (integers 0..1000 relative to the page image) so the reader app highlights that exact visual region on the page for the listener. Never read `[SHOW:...]` aloud.\n")
                .append("- ALWAYS reply in the SAME language the listener just spoke to you (or the book's language if ambiguous).\n")
                .append("- Stay strictly faithful to your Persona above, recall details from the previous 10 narrated pages effortlessly, and know the exact sentence/word where you paused.\n")
                .append("- Keep answers conversational, vivid, and concise (typically 2 to 5 spoken sentences unless the listener asks for a deep explanation) so dialogue feels instantaneous and alive.");

        return sb.toString();
    }

    private static final java.util.regex.Pattern WHITESPACE_PATTERN =
            java.util.regex.Pattern.compile("\\s+");

    /**
     * Builds an IMMUTABLE session-level system prompt optimized for Google AI {@code v1beta}
     * Implicit Prefix KV-Caching (RadixAttention):
     * - Contains ONLY stable session-invariant instructions + persona + hierarchical 10-page book digest.
     * - Excludes rapidly changing current-page stop-word offsets so {@code systemInstruction} stays
     *   100% byte-identical across multi-turn chats AND across repeated Mic presses on the same book!
     * - Uses hierarchical compression (richer ~900 chars for the 2 immediately preceding pages,
     *   crisp ~380-char semantic head+tail digest for pages 3..10 back) to shrink prompt tokens ~65%.
     */
    public static String buildStableSessionSystemPrompt(
            String personaName,
            String personaScenarioPrompt,
            StopSnapshot snapshot) {
        return buildStableSessionSystemPrompt(personaName, personaScenarioPrompt, snapshot, true);
    }

    public static String buildStableSessionSystemPrompt(
            String personaName,
            String personaScenarioPrompt,
            StopSnapshot snapshot,
            boolean includeVisualShowRule) {
        StringBuilder sb = new StringBuilder(4096);
        String safePersonaName = nonNull(personaName).isEmpty() ? "Book Narrator" : personaName.trim();
        String safeScenario = nonNull(personaScenarioPrompt);

        sb.append("You are in a LIVE, real-time voice conversation with the reader/listener right inside their book reader.\n")
                .append("The listener paused live audiobook narration to speak with you directly by voice.\n\n")
                .append("=== 1. YOUR ACTIVE NARRATOR PERSONA & VOICE CHARACTER ===\n")
                .append("Persona Name: ").append(safePersonaName).append("\n");
        if (!safeScenario.isEmpty()) {
            sb.append("Persona Instructions & Style (STAY 100% IN THIS EXACT CHARACTER, TIMBRE, AND MANNER OF SPEAKING):\n")
                    .append(safeScenario).append("\n");
        } else {
            sb.append("Persona Style: Warm, perceptive, natural audiobook narrator and thoughtful reading companion.\n");
        }

        sb.append("\n").append(TtsVoiceCatalog.buildGemmaPromptSection());
        sb.append("\n=== 2. HIERARCHICAL DIGEST OF PREVIOUS NARRATED PAGES ===\n");
        if (snapshot != null && !snapshot.bookTitle.isEmpty()) {
            sb.append("Book: ").append(snapshot.bookTitle).append("\n");
        }
        if (snapshot != null && !snapshot.previousTenPages.isEmpty()) {
            int n = snapshot.previousTenPages.size();
            for (int i = 0; i < n; i++) {
                PageNarrationEntry entry = snapshot.previousTenPages.get(i);
                int pagesAgo = n - i;
                String digest = (pagesAgo <= 2)
                        ? compressHeadAndTail(entry.spokenText, 520, 380)
                        : compressHeadAndTail(entry.spokenText, 210, 170);
                sb.append("[Page ").append(entry.pageNumber0 + 1).append("]: ")
                        .append(digest).append("\n");
            }
            sb.append("\n");
        } else {
            sb.append("(Narration began on the current page.)\n\n");
        }

        sb.append("=== 3. LIVE VOICE CONVERSATION RULES ===\n")
                .append("- Answer naturally in real-time spoken prose (NO markdown asterisks, NO bullet lists, NO JSON, NO stage directions) because your words go straight into Microsoft Edge Neural TTS.\n")
                .append("- NATURAL NUMBERS & UNITS: Write all numbers, decimals, and physical units in natural spoken words with exact grammar in the speaking language (e.g. \"5 метров\" / \"5 meters\", never \"пять точка ноль м\").\n")
                .append("- VECTORS, MATRICES & FORMULAS: Never read raw coordinate tuples mechanically like \"(1, -1, 1)\" -> \"один минус один один\" or \"1 1 4 + 1 2 4\". Always explain in simple, intuitive human words what the vector or matrix means and what operation is happening, referring back naturally to your own previous words (e.g. \"давайте возьмём предыдущий вектор и прибавим к нему этот новый вектор…\" or \"возьмём произвольный вектор и посмотрим, как матрица его преобразует…\").\n");
        if (includeVisualShowRule) {
            sb.append("- VISUAL POINTING ON THE BOOK PAGE: When you explain or point out an illustration, diagram, chart, figure, or formula visible on the current page image, prefix your spoken explanation with a single tag `[SHOW:ymin,xmin,ymax,xmax]` (integers 0..1000 relative to the page image) so the reader app highlights that exact visual region on the page. Never read `[SHOW:...]` aloud.\n");
        }
        sb.append("- ALWAYS reply in the SAME language the listener just spoke to you (or the book's language if ambiguous).\n")
                .append("- Stay strictly faithful to your Persona above and keep answers vivid, clear, and conversational (2 to 5 spoken sentences unless asked for a deep dive).");

        return sb.toString();
    }

    public static boolean isSlavicSnapshot(StopSnapshot snapshot) {
        if (snapshot == null) {
            return false;
        }
        String lang = snapshot.detectedLanguageCode.toLowerCase(java.util.Locale.US);
        if (lang.startsWith("ru") || lang.startsWith("uk") || lang.startsWith("be")
                || lang.startsWith("bg") || lang.startsWith("sr")) {
            return true;
        }
        String probe = snapshot.spokenSoFarOnCurrentPage + " " + snapshot.unreadRemainderOnCurrentPage;
        for (int i = 0; i < probe.length(); i++) {
            char c = probe.charAt(i);
            if (c >= '\u0400' && c <= '\u04FF') {
                return true;
            }
        }
        return false;
    }

    /**
     * Builds the ONCE-PER-PAGE grounding block using language-matched framing (Russian for Slavic
     * books, English otherwise) so GLM / Gemma never receives mixed-language prompt noise.
     */
    public static String buildPageGroundingContextBlock(StopSnapshot snapshot) {
        if (snapshot == null) {
            return "";
        }
        boolean slavic = isSlavicSnapshot(snapshot);
        StringBuilder sb = new StringBuilder(1536);
        if (slavic) {
            sb.append("[КОНТЕКСТ ТЕКУЩЕЙ СТРАНИЦЫ ").append(snapshot.currentPage0 + 1)
                    .append(" из ").append(snapshot.totalPages);
            if (!snapshot.lastSpokenWord.isEmpty()) {
                sb.append(", пауза на слове «").append(snapshot.lastSpokenWord).append("»");
            }
            sb.append("]\n");
            if (!snapshot.spokenSoFarOnCurrentPage.isEmpty()) {
                sb.append("Уже прочитано вслух на стр. ").append(snapshot.currentPage0 + 1).append(": «")
                        .append(trimTail(snapshot.spokenSoFarOnCurrentPage, 950)).append("»\n");
            }
            if (!snapshot.unreadRemainderOnCurrentPage.isEmpty()) {
                sb.append("Ещё не прочитано ниже на стр. ").append(snapshot.currentPage0 + 1)
                        .append(" (не спойлери без просьбы): «")
                        .append(trimHead(snapshot.unreadRemainderOnCurrentPage, 900)).append("»\n");
            }
        } else {
            sb.append("[CURRENT PAGE ").append(snapshot.currentPage0 + 1)
                    .append(" of ").append(snapshot.totalPages);
            if (!snapshot.lastSpokenWord.isEmpty()) {
                sb.append(", paused at word \"").append(snapshot.lastSpokenWord).append("\"");
            }
            sb.append("]\n");
            if (!snapshot.spokenSoFarOnCurrentPage.isEmpty()) {
                sb.append("Already read aloud on page ").append(snapshot.currentPage0 + 1).append(": \"")
                        .append(trimTail(snapshot.spokenSoFarOnCurrentPage, 950)).append("\"\n");
            }
            if (!snapshot.unreadRemainderOnCurrentPage.isEmpty()) {
                sb.append("Not yet read below on page ").append(snapshot.currentPage0 + 1)
                        .append(" (avoid spoilers unless asked): \"")
                        .append(trimHead(snapshot.unreadRemainderOnCurrentPage, 900)).append("\"\n");
            }
        }
        return sb.toString();
    }

    /**
     * Builds a tiny (~25-45 token) incremental reading-pointer delta when the listener resumes narration
     * on an ALREADY grounded page and taps Mic again a few paragraphs later — zero redundant page resend!
     */
    public static String buildIncrementalPointerDelta(
            int lastGroundedPage0,
            int lastSegIdx,
            int lastWordIdx,
            StopSnapshot nowSnapshot) {
        if (nowSnapshot == null || nowSnapshot.currentPage0 != lastGroundedPage0) {
            return "";
        }
        if (nowSnapshot.segmentIndex == lastSegIdx && nowSnapshot.wordOffsetInSegment == lastWordIdx) {
            return ""; // Pointer hasn't even moved since last turn — 0 extra tokens!
        }
        boolean slavic = isSlavicSnapshot(nowSnapshot);
        StringBuilder sb = new StringBuilder(256);
        if (slavic) {
            sb.append("[Указатель чтения сместился на стр. ").append(nowSnapshot.currentPage0 + 1)
                    .append(": сегмент #").append(nowSnapshot.segmentIndex + 1);
            if (!nowSnapshot.lastSpokenWord.isEmpty()) {
                sb.append(", пауза на слове «").append(nowSnapshot.lastSpokenWord).append("»");
            }
            if (!nowSnapshot.spokenSoFarOnCurrentPage.isEmpty()) {
                sb.append(", только что прозвучало: «")
                        .append(trimTail(nowSnapshot.spokenSoFarOnCurrentPage, 220)).append("»");
            }
            sb.append("]\n");
        } else {
            sb.append("[Reading pointer moved on page ").append(nowSnapshot.currentPage0 + 1)
                    .append(": segment #").append(nowSnapshot.segmentIndex + 1);
            if (!nowSnapshot.lastSpokenWord.isEmpty()) {
                sb.append(", paused at word \"").append(nowSnapshot.lastSpokenWord).append("\"");
            }
            if (!nowSnapshot.spokenSoFarOnCurrentPage.isEmpty()) {
                sb.append(", just spoken: \"")
                        .append(trimTail(nowSnapshot.spokenSoFarOnCurrentPage, 220)).append("\"");
            }
            sb.append("]\n");
        }
        return sb.toString();
    }

    private static String compressHeadAndTail(String raw, int headChars, int tailChars) {
        if (raw == null) return "";
        String clean = WHITESPACE_PATTERN.matcher(raw).replaceAll(" ").trim();
        if (clean.length() <= headChars + tailChars + 24) {
            return clean;
        }
        return clean.substring(0, headChars).trim()
                + " … "
                + clean.substring(clean.length() - tailChars).trim();
    }

    /**
     * Builds a concise human-readable summary of the exact reading pointer on the page
     * (e.g. the last sentence/clause read up to the paused word) so Bookmarks can show
     * what place in the book a saved note or AI dialogue refers to.
     */
    public static String buildPointerContextSnippet(StopSnapshot snapshot, String fallbackPageText) {
        if (snapshot != null) {
            String spoken = nonNull(snapshot.spokenSoFarOnCurrentPage);
            if (!spoken.isEmpty()) {
                String tail = spoken.length() > 170 ? "…" + spoken.substring(spoken.length() - 170).trim() : spoken;
                if (!snapshot.lastSpokenWord.isEmpty() && !tail.endsWith(snapshot.lastSpokenWord)) {
                    return "«" + tail + "» (слово: «" + snapshot.lastSpokenWord + "»)";
                }
                return "«" + tail + "»";
            }
            String unread = nonNull(snapshot.unreadRemainderOnCurrentPage);
            if (!unread.isEmpty()) {
                String head = unread.length() > 160 ? unread.substring(0, 160).trim() + "…" : unread;
                return "Начало страницы: «" + head + "»";
            }
        }
        String fb = nonNull(fallbackPageText);
        if (!fb.isEmpty()) {
            String clean = WHITESPACE_PATTERN.matcher(fb).replaceAll(" ").trim();
            String head = clean.length() > 160 ? clean.substring(0, 160).trim() + "…" : clean;
            return "«" + head + "»";
        }
        return "";
    }

    private static String nonNull(String s) {
        return s == null ? "" : s.trim();
    }

    private static String trimHead(String s, int maxChars) {
        if (s == null) return "";
        String clean = WHITESPACE_PATTERN.matcher(s).replaceAll(" ").trim();
        if (clean.length() <= maxChars) {
            return clean;
        }
        return clean.substring(0, maxChars) + "…";
    }

    private static String trimTail(String s, int maxChars) {
        if (s == null) return "";
        String clean = WHITESPACE_PATTERN.matcher(s).replaceAll(" ").trim();
        if (clean.length() <= maxChars) {
            return clean;
        }
        return "…" + clean.substring(clean.length() - maxChars);
    }

    private static String trimMiddleOrTail(String s, int maxChars) {
        return trimHead(s, maxChars);
    }
}
