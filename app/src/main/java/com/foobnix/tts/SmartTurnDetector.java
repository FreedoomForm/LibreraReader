package com.foobnix.tts;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * On-Device Compact Neural End-of-Turn, Adaptive Speaker-Pace & Dynamic Silence Window Detector.
 *
 * Solves both premature speech cutoffs AND sluggish fixed-timeout dead air:
 * - Combines a compact 2-layer local neural network (14 linguistic, syntactic, punctuation, and
 *   prosodic features -> 10 tanh hidden units -> sigmoid End-of-Turn probability P(EOT)) with a
 *   real-time acoustic RMS energy / voice-activity envelope.
 * - Adapts turn-commit latency dynamically across 4 regimes:
 *     1. Crisp 1-2 word commands / confirmations ("Дальше", "Да", "Понятно", "Стоп"): ~820ms
 *     2. Syntactically & prosodically complete questions/requests: ~1,320ms - 1,650ms
 *     3. Neutral clauses + per-speaker adaptive pause EMA: ~1,850ms - 2,450ms
 *     4. Mid-thought conjunctions, fillers, prepositions, open conditionals: ~3,150ms - 4,200ms
 * - Dynamically computes the no-speech auto-resume window (`computeDynamicNoSpeechTimeoutMs`)
 *   from user preference (`Авто` / `4s` / `8s` / `12s` / `∞` manual) + conversational context
 *   (extending automatically when Gemma asked a follow-up question or explained a complex figure/formula).
 */
public final class SmartTurnDetector {

    /** Fast endpointing (ms) for crisp 1-2 word standalone confirmations & commands ("Да", "Дальше", "Стоп"). */
    public static final long FAST_COMMAND_SILENCE_MS = 820L;
    /** Minimum silence window (ms) for a clearly finished multi-word question — prevents 0.95s breath cutoffs while saving ~330ms dead air. */
    public static final long MIN_COMPLETE_SILENCE_MS = 1320L;
    /** Default silence window (ms) for neutral complete-looking clauses without punctuation. */
    public static final long NEUTRAL_SILENCE_MS = 2150L;
    /** Extended silence window (ms) when speaker pauses mid-clause, on a connector/filler, or to think. */
    public static final long MAX_THINKING_SILENCE_MS = 4200L;
    /** Hard upper cap (ms) if continuous background noise falsely holds RMS high after words stopped. */
    public static final long HARD_MAX_HOLD_MS = 6200L;
    /** Baseline Turn-0 auto-resume timeout (ms) in Smart Dynamic mode when mic opens and user says nothing. */
    public static final long NO_SPEECH_AUTO_RESUME_MS = 5000L;

    /** Mode constants for {@code AppState.get().ttsLiveSilenceTimeoutSec}. */
    public static final int TIMEOUT_MODE_DYNAMIC_AUTO = 0;
    public static final int TIMEOUT_MODE_MANUAL_INFINITE = -1;

    private static final Pattern PUNCT_SPLIT_PATTERN =
            Pattern.compile("[,:;?!.\"«»()\\[\\]…—–-]+");
    private static final Pattern WHITESPACE_PATTERN =
            Pattern.compile("\\s+");
    private static final Pattern EDGE_NON_ALNUM_PATTERN =
            Pattern.compile("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$");

    public static final class Decision {
        public final double eotProbability;
        public final long requiredSilenceMs;
        public final boolean voiceActiveNow;
        public final boolean shouldCommit;

        public Decision(double eotProbability, long requiredSilenceMs, boolean voiceActiveNow, boolean shouldCommit) {
            this.eotProbability = eotProbability;
            this.requiredSilenceMs = requiredSilenceMs;
            this.voiceActiveNow = voiceActiveNow;
            this.shouldCommit = shouldCommit;
        }
    }

    /**
     * Dynamically computes how long the open microphone waits for user speech before smoothly
     * resuming book narration:
     *  - {@code configuredModeSec == -1}: {@code Long.MAX_VALUE} (Manual Only / Infinite thinking time!)
     *  - {@code configuredModeSec == 0}: Smart Dynamic mode (5.0s on Turn 0, automatically expanding to
     *    8.0s - 10.5s when Gemma just asked a follow-up question, highlighted a diagram, or gave a deep
     *    mathematical explanation so the reader has comfortable time to reflect).
     *  - {@code configuredModeSec > 0}: User's chosen base seconds, still boosted gently (+35%) when
     *    Gemma asks a direct question.
     */
    public static long computeDynamicNoSpeechTimeoutMs(
            int configuredModeSec,
            int completedTurnsInSession,
            boolean aiEndedWithQuestion,
            int lastAiReplyChars,
            boolean hadVisualFocus) {
        if (configuredModeSec < 0) {
            return Long.MAX_VALUE;
        }
        long baseMs = configuredModeSec > 0
                ? (configuredModeSec * 1000L)
                : NO_SPEECH_AUTO_RESUME_MS;

        if (completedTurnsInSession <= 0 && !aiEndedWithQuestion && lastAiReplyChars <= 0 && !hadVisualFocus) {
            return Math.max(3000L, Math.min(30_000L, baseMs));
        }

        double dynamicMs = baseMs;
        if (aiEndedWithQuestion) {
            dynamicMs *= (configuredModeSec == 0 ? 1.65 : 1.35);
        }
        if (lastAiReplyChars >= 240 || hadVisualFocus) {
            dynamicMs += 1600.0;
        }
        if (completedTurnsInSession >= 2 && configuredModeSec == 0) {
            dynamicMs += 1000.0;
        }
        long rounded = Math.round(dynamicMs / 500.0) * 500L;
        return Math.max(3000L, Math.min(25_000L, rounded));
    }

    /**
     * Cycles through user-friendly microphone silence modes on quick header chip tap:
     * Авто (0) -> 8с -> 12с -> ∞ (-1) -> 4с -> Авто (0).
     */
    public static int cycleSilenceTimeoutMode(int currentModeSec) {
        if (currentModeSec == TIMEOUT_MODE_DYNAMIC_AUTO) return 8;
        if (currentModeSec == 8) return 12;
        if (currentModeSec == 12) return TIMEOUT_MODE_MANUAL_INFINITE;
        if (currentModeSec < 0) return 4;
        return TIMEOUT_MODE_DYNAMIC_AUTO;
    }

    public static String formatSilenceTimeoutBadge(int modeSec, boolean ru) {
        if (modeSec < 0) {
            return "⏱ ∞";
        }
        if (modeSec == 0) {
            return ru ? "⏱ Авто" : "⏱ Auto";
        }
        return "⏱ " + modeSec + (ru ? "с" : "s");
    }

    public static String formatSilenceTimeoutDescription(int modeSec, boolean ru) {
        if (modeSec < 0) {
            return ru ? "Вручную (∞ без авто-выключения)" : "Manual only (∞ never auto-close)";
        }
        if (modeSec == 0) {
            return ru ? "Умный динамический (5–10 сек по контексту)" : "Smart Dynamic (5–10s by context)";
        }
        return modeSec + (ru ? " сек (адаптивно)" : " sec (adaptive)");
    }

    // --- Russian & English trailing conjunctions (strong mid-thought signal) ---
    private static final Set<String> TRAILING_CONJUNCTIONS = new HashSet<String>(Arrays.asList(
            "и", "а", "но", "или", "либо", "да", "зато", "однако", "же",
            "что", "чтобы", "чтоб", "как", "когда", "пока", "если", "хотя", "раз",
            "потому", "так", "ведь", "будто", "словно", "поскольку", "причём", "причем", "нежели",
            "and", "but", "or", "nor", "so", "yet", "because", "if", "when", "while",
            "although", "though", "since", "unless", "whether", "whereas"
    ));

    // --- Trailing prepositions, articles, relative pronouns & pointers ---
    private static final Set<String> TRAILING_PREPOSITIONS_AND_POINTERS = new HashSet<String>(Arrays.asList(
            "в", "во", "на", "с", "со", "к", "ко", "о", "об", "обо", "про", "из", "изо",
            "за", "для", "по", "от", "ото", "до", "у", "при", "через", "между", "над", "под",
            "перед", "пред", "без", "около", "вокруг", "среди", "после", "вместо", "кроме", "сквозь",
            "этот", "эта", "это", "эти", "этого", "этой", "этом", "эту",
            "тот", "та", "то", "те", "того", "той", "том",
            "такой", "такая", "такое", "такие", "какой-то", "какая-то", "какое-то",
            "который", "которая", "которое", "которые", "которого", "которой", "котором", "чей", "чья",
            "мой", "моя", "моё", "мои", "наш", "наша", "его", "её", "их", "свой", "своя",
            "in", "on", "at", "to", "for", "with", "from", "by", "about", "into", "onto",
            "of", "over", "under", "between", "through", "without", "before", "after",
            "the", "a", "an", "this", "that", "these", "those", "which", "whose", "my", "our", "his", "her", "their"
    ));

    // --- Hesitation markers, discourse fillers & attention starters ---
    private static final Set<String> TRAILING_FILLERS = new HashSet<String>(Arrays.asList(
            "ну", "вот", "типа", "короче", "значит", "допустим", "скажем", "например",
            "слушай", "слушайте", "смотри", "смотрите", "подожди", "погоди", "кстати", "вообще",
            "собственно", "вроде", "мол", "дескать", "эм", "э", "мм", "хм", "аа", "ээ", "угу",
            "well", "like", "um", "uh", "hmm", "er", "ah", "actually", "basically", "literally",
            "honestly", "wait", "look", "listen", "anyway"
    ));

    // --- Multi-word trailing phrases that strongly signal unfinished thought ---
    private static final String[] TRAILING_OPEN_PHRASES = new String[]{
            "потому что", "так как", "то есть", "как бы", "в общем", "на самом деле",
            "дело в том", "дело в том что", "с одной стороны", "с другой стороны",
            "по поводу", "в плане", "несмотря на", "для того чтобы", "перед тем как",
            "после того как", "а именно", "к примеру", "судя по", "исходя из",
            "for example", "such as", "because of", "in order to", "as well as",
            "i mean", "you know", "kind of", "sort of", "what about", "according to"
    };

    // --- Unfinished modal / auxiliary / reporting verbs at end of clause ---
    private static final Set<String> TRAILING_MODALS = new HashSet<String>(Arrays.asList(
            "хочу", "хотел", "хотела", "могу", "можешь", "может", "буду", "будет", "будем",
            "надо", "нужно", "можно", "должен", "должна", "должны", "стал", "стала", "начал", "начала",
            "думаю", "кажется", "считаю", "говорят", "написано", "сказано", "означает", "значит",
            "понять", "узнать", "спросить", "сказать", "посмотреть",
            "want", "wants", "wanted", "can", "could", "will", "would", "should", "must",
            "need", "needs", "think", "means"
    ));

    // --- Question / imperative words ---
    private static final Set<String> QUESTION_OR_IMPERATIVE_WORDS = new HashSet<String>(Arrays.asList(
            "что", "кто", "где", "куда", "откуда", "когда", "почему", "зачем", "отчего", "как",
            "какой", "какая", "какое", "какие", "каким", "сколько", "чей", "чья", "ли",
            "объясни", "объясните", "расскажи", "расскажите", "скажи", "скажите", "покажи", "покажите",
            "поясни", "переведи", "напомни", "повтори", "прочитай", "сравни", "помоги",
            "what", "who", "where", "when", "why", "how", "which", "whose",
            "explain", "tell", "show", "clarify", "translate", "remind", "repeat", "summarize"
    ));

    // --- Conditional / temporal clause openers (need a second half if short!) ---
    private static final Set<String> CONDITIONAL_OPENERS = new HashSet<String>(Arrays.asList(
            "если", "когда", "пока", "хотя", "допустим", "представь", "предположим", "раз", "поскольку",
            "if", "when", "while", "although", "suppose", "assuming", "since"
    ));

    // --- Standalone complete 1-2 word voice commands ---
    private static final Set<String> SHORT_COMPLETE_COMMANDS = new HashSet<String>(Arrays.asList(
            "стоп", "хватит", "дальше", "читай", "продолжай", "повтори", "спасибо", "понятно", "ясно", "да", "нет",
            "stop", "next", "continue", "repeat", "thanks", "yes", "no", "okay", "ok"
    ));

    private static final double[][] W1 = new double[][]{
            {-0.35,  2.20,  2.00,  1.60,  2.40,  1.50,  1.50, -0.75, -0.90,  1.75,  1.45, -0.20, -0.25,  1.10},
            {-0.55,  1.20,  1.15,  2.20,  1.65,  1.65,  1.75, -0.65, -0.70,  1.40,  1.55, -0.25, -0.20,  1.65},
            { 0.55, -2.40, -2.30, -2.00, -2.50, -1.90, -1.80,  2.15,  1.30, -1.95, -1.70,  0.30,  0.25, -1.50},
            { 0.35, -2.10, -2.00, -1.80, -2.20, -1.60, -1.60,  1.10,  0.95, -1.80, -1.50,  0.65,  1.15, -1.20},
            {-0.40,  1.30,  0.90,  0.85,  1.35,  1.10,  2.35, -0.60, -0.85,  1.25,  0.95, -0.15, -0.35,  0.90},
            { 0.85, -2.20, -2.20, -1.90, -2.30, -1.75, -1.65,  1.05,  1.15, -1.85, -1.65,  0.25,  0.35, -1.55},
            {-0.25,  1.35,  1.40,  1.10,  1.45,  0.90,  0.80, -0.45, -0.60,  1.15,  1.15, -1.10, -0.50,  0.85},
            { 0.15, -2.20, -2.20, -2.00, -2.30, -1.90, -1.80,  1.45,  1.95, -2.00, -1.70,  0.25,  0.25, -1.85},
            { 0.25, -0.35, -0.35, -0.30, -0.40, -0.25, -0.30,  0.30,  0.25, -0.35, -0.30,  0.25,  1.85, -0.25},
            {-0.65,  1.05,  1.15,  1.15,  1.20,  2.25,  1.15, -0.50, -0.80,  1.10,  1.15, -0.20, -0.25,  1.35}
    };

    private static final double[] B1 = new double[]{
            -0.45, -0.40, -0.95, -0.85, -0.60, -0.75,  0.15, -0.85, -0.95, -0.50
    };

    private static final double[] W2 = new double[]{
            -1.45, -1.20, 1.45, 1.05, -1.05, 0.90, -0.85, 1.25, 0.95, -0.95
    };

    private static final double B2 = -1.65;

    // --- Real-time Acoustic Prosody + Per-Speaker Adaptive Pause EMA ---
    private boolean noiseFloorInitialized = false;
    private double noiseFloorDb = 2.0;
    private double peakSpeechDb = 8.0;
    private double recentSpeechDb = 2.0;
    private double lastRmsDb = 2.0;
    private long lastVoiceActiveAtMs = 0L;
    private boolean voiceCurrentlyActive = false;
    private double adaptivePauseScale = 1.0; // adapts in [0.85 .. 1.25] to speaker's natural rhythm

    public synchronized void reset() {
        noiseFloorInitialized = false;
        noiseFloorDb = 2.0;
        peakSpeechDb = 8.0;
        recentSpeechDb = 2.0;
        lastRmsDb = 2.0;
        lastVoiceActiveAtMs = 0L;
        voiceCurrentlyActive = false;
        adaptivePauseScale = 1.0;
    }

    /**
     * Records an observed intra-turn pause duration (ms) when the speaker resumed talking after a pause,
     * smoothly adapting the endpointer's pace multiplier to fast vs contemplative speakers.
     */
    public synchronized void recordInterSegmentPauseMs(long observedPauseMs) {
        if (observedPauseMs < 180L || observedPauseMs > 4500L) {
            return;
        }
        double targetScale = Math.max(0.86, Math.min(1.24, observedPauseMs / 1050.0));
        adaptivePauseScale = 0.70 * adaptivePauseScale + 0.30 * targetScale;
    }

    public synchronized void onSpeechBegan(long nowMs) {
        voiceCurrentlyActive = true;
        lastVoiceActiveAtMs = nowMs;
    }

    public synchronized void onRmsChanged(float rmsdB, long nowMs) {
        if (Float.isNaN(rmsdB) || Float.isInfinite(rmsdB)) {
            return;
        }
        lastRmsDb = rmsdB;
        if (!noiseFloorInitialized) {
            noiseFloorInitialized = true;
            noiseFloorDb = Math.min(rmsdB, 4.5);
            peakSpeechDb = Math.max(noiseFloorDb + 5.5, rmsdB);
            recentSpeechDb = rmsdB;
        } else if (rmsdB <= noiseFloorDb + 2.0) {
            noiseFloorDb = 0.86 * noiseFloorDb + 0.14 * rmsdB;
        } else {
            noiseFloorDb = 0.975 * noiseFloorDb + 0.025 * Math.min(rmsdB, noiseFloorDb + 3.5);
        }

        double speechThreshold = Math.max(noiseFloorDb + 4.4, 5.2);
        if (rmsdB >= speechThreshold) {
            voiceCurrentlyActive = true;
            lastVoiceActiveAtMs = nowMs;
            recentSpeechDb = 0.65 * recentSpeechDb + 0.35 * rmsdB;
            if (rmsdB > peakSpeechDb) {
                peakSpeechDb = 0.7 * peakSpeechDb + 0.3 * rmsdB;
            }
        } else {
            if (nowMs - lastVoiceActiveAtMs > 200L) {
                voiceCurrentlyActive = false;
            }
        }
    }

    public synchronized boolean isVoiceCurrentlyActive(long nowMs) {
        return voiceCurrentlyActive && (nowMs - lastVoiceActiveAtMs <= 260L);
    }

    public synchronized double getProsodicCadenceCompletion() {
        double dynamicRange = Math.max(3.0, peakSpeechDb - noiseFloorDb);
        double endRelative = (recentSpeechDb - noiseFloorDb) / dynamicRange;
        double dropScore = 1.0 - Math.max(0.0, Math.min(1.0, endRelative * 0.85));
        return Math.max(0.15, Math.min(0.95, 0.30 + 0.65 * dropScore));
    }

    public Decision evaluate(String accumulatedDraft, long silenceMs, int breathPauseCount, long nowMs) {
        if (accumulatedDraft == null || accumulatedDraft.trim().isEmpty()) {
            return new Decision(0.0, NO_SPEECH_AUTO_RESUME_MS, false, false);
        }

        boolean activeVoice;
        double cadenceScore;
        double speakerScale;
        synchronized (this) {
            activeVoice = isVoiceCurrentlyActive(nowMs);
            cadenceScore = getProsodicCadenceCompletion();
            speakerScale = adaptivePauseScale;
        }

        // Fast-path check for crisp 1-2 word standalone confirmations/commands ("Да", "Дальше", "Стоп")
        if (isStandaloneShortCommand(accumulatedDraft)) {
            long fastReq = Math.round(FAST_COMMAND_SILENCE_MS * speakerScale);
            boolean fastCommit = silenceMs >= HARD_MAX_HOLD_MS
                    || (!activeVoice && silenceMs >= fastReq)
                    || (activeVoice && silenceMs >= fastReq + 750L);
            return new Decision(0.94, fastReq, activeVoice, fastCommit);
        }

        double[] features = extractFeatures(accumulatedDraft, silenceMs, cadenceScore);
        double eotProb = forwardMlp(features);

        double[] baseFeatures = Arrays.copyOf(features, features.length);
        baseFeatures[12] = 0.25;
        double baseReadiness = forwardMlp(baseFeatures);

        double clamped = Math.max(0.0, Math.min(1.0, baseReadiness));
        long requiredMs = Math.round(
                (MAX_THINKING_SILENCE_MS - clamped * (MAX_THINKING_SILENCE_MS - MIN_COMPLETE_SILENCE_MS))
                        * speakerScale);

        if (features[1] > 0.5 || features[2] > 0.5 || features[4] > 0.5 || features[9] > 0.5) {
            requiredMs = Math.max(requiredMs, 3600L);
        } else if (features[3] > 0.5 || features[5] > 0.5 || features[6] > 0.5 || features[10] > 0.5 || features[13] > 0.5) {
            requiredMs = Math.max(requiredMs, 3150L);
        }

        if (breathPauseCount > 0) {
            requiredMs = Math.min(MAX_THINKING_SILENCE_MS + 250L, requiredMs + 220L);
        }

        requiredMs = Math.max(MIN_COMPLETE_SILENCE_MS, Math.min(MAX_THINKING_SILENCE_MS + 250L, requiredMs));

        boolean commit;
        if (silenceMs >= HARD_MAX_HOLD_MS) {
            commit = true;
        } else if (activeVoice && silenceMs < requiredMs + 850L) {
            commit = false;
        } else {
            commit = silenceMs >= requiredMs;
        }

        return new Decision(eotProb, requiredMs, activeVoice, commit);
    }

    public Decision evaluateTextOnly(String accumulatedDraft, long silenceMs, int breathPauseCount) {
        synchronized (this) {
            voiceCurrentlyActive = false;
            recentSpeechDb = noiseFloorDb + 1.0;
            peakSpeechDb = noiseFloorDb + 7.0;
        }
        return evaluate(accumulatedDraft, silenceMs, breathPauseCount, System.currentTimeMillis());
    }

    public static boolean isStandaloneShortCommand(String rawText) {
        if (rawText == null) return false;
        String norm = WHITESPACE_PATTERN.matcher(
                PUNCT_SPLIT_PATTERN.matcher(rawText.toLowerCase(Locale.ROOT).replace('ё', 'е')).replaceAll(" "))
                .replaceAll(" ").trim();
        if (norm.isEmpty()) return false;
        String[] w = WHITESPACE_PATTERN.split(norm);
        if (w.length == 1) {
            // Note: bare "да" can also be a conjunction only mid-sentence, alone it is affirmative "Yes"
            return SHORT_COMPLETE_COMMANDS.contains(w[0]);
        }
        if (w.length == 2) {
            return SHORT_COMPLETE_COMMANDS.contains(w[0]) && SHORT_COMPLETE_COMMANDS.contains(w[1]);
        }
        return false;
    }

    public static String appendSegmentCleanly(String existingDraft, String nextSegment) {
        String a = existingDraft == null ? "" : existingDraft.trim();
        String b = nextSegment == null ? "" : nextSegment.trim();
        if (b.isEmpty()) {
            return a;
        }
        if (a.isEmpty()) {
            return b;
        }

        String aLower = a.toLowerCase(Locale.ROOT);
        String bLower = b.toLowerCase(Locale.ROOT);
        if (aLower.equals(bLower) || aLower.endsWith(" " + bLower)) {
            return a;
        }
        if (bLower.startsWith(aLower + " ")) {
            return b;
        }

        String[] aWords = WHITESPACE_PATTERN.split(a);
        String[] bWords = WHITESPACE_PATTERN.split(b);
        int maxOverlap = Math.min(3, Math.min(aWords.length, bWords.length));
        int overlap = 0;
        for (int k = maxOverlap; k >= 1; k--) {
            boolean match = true;
            for (int i = 0; i < k; i++) {
                String aw = stripPunct(aWords[aWords.length - k + i]);
                String bw = stripPunct(bWords[i]);
                if (aw.isEmpty() || !aw.equals(bw)) {
                    match = false;
                    break;
                }
            }
            if (match) {
                overlap = k;
                break;
            }
        }

        if (overlap > 0) {
            if (overlap >= bWords.length) {
                return a;
            }
            StringBuilder rest = new StringBuilder();
            for (int i = overlap; i < bWords.length; i++) {
                if (rest.length() > 0) rest.append(' ');
                rest.append(bWords[i]);
            }
            b = rest.toString();
        }

        char lastChar = a.charAt(a.length() - 1);
        boolean sentenceEnded = (lastChar == '.' || lastChar == '!' || lastChar == '?')
                && !a.endsWith("...");
        if (!sentenceEnded && b.length() > 1
                && Character.isUpperCase(b.charAt(0))
                && Character.isLowerCase(b.charAt(1))
                && !"I".equals(bWords[0])) {
            b = Character.toLowerCase(b.charAt(0)) + b.substring(1);
        }

        return a + " " + b;
    }

    static double[] extractFeatures(String rawText, long silenceMs, double cadenceScore) {
        String trimmed = rawText == null ? "" : rawText.trim();
        int len = trimmed.length();

        char lastChar = len > 0 ? trimmed.charAt(len - 1) : ' ';
        boolean endsEllipsis = trimmed.endsWith("...") || trimmed.endsWith("…");
        boolean endsTerminalPunct = !endsEllipsis && (lastChar == '?' || lastChar == '!' || lastChar == '.');
        boolean endsOpenPunct = endsEllipsis || lastChar == ',' || lastChar == ':' || lastChar == ';'
                || lastChar == '-' || lastChar == '—' || lastChar == '–';

        String normalized = WHITESPACE_PATTERN.matcher(
                PUNCT_SPLIT_PATTERN.matcher(trimmed.toLowerCase(Locale.ROOT).replace('ё', 'е')).replaceAll(" "))
                .replaceAll(" ").trim();

        String[] words = normalized.isEmpty() ? new String[0] : WHITESPACE_PATTERN.split(normalized);
        int n = words.length;
        String firstWord = n > 0 ? words[0] : "";
        String lastWord = n > 0 ? words[n - 1] : "";

        boolean trailingConj = TRAILING_CONJUNCTIONS.contains(lastWord)
                || "причем".equals(lastWord);
        boolean trailingPrep = TRAILING_PREPOSITIONS_AND_POINTERS.contains(lastWord)
                || "мое".equals(lastWord) || "ее".equals(lastWord);
        boolean trailingFiller = TRAILING_FILLERS.contains(lastWord);
        boolean trailingModal = TRAILING_MODALS.contains(lastWord);

        boolean trailingOpenPhrase = false;
        for (String phrase : TRAILING_OPEN_PHRASES) {
            if (normalized.equals(phrase) || normalized.endsWith(" " + phrase)) {
                trailingOpenPhrase = true;
                break;
            }
        }

        boolean trailingBareQuestion = n <= 3
                && ("почему".equals(lastWord) || "зачем".equals(lastWord) || "как".equals(lastWord)
                || "где".equals(lastWord) || "куда".equals(lastWord) || "когда".equals(lastWord)
                || "какой".equals(lastWord) || "какая".equals(lastWord) || "какие".equals(lastWord)
                || "сколько".equals(lastWord) || "что".equals(lastWord) || "кто".equals(lastWord)
                || "why".equals(lastWord) || "how".equals(lastWord) || "where".equals(lastWord)
                || "what".equals(lastWord) || "which".equals(lastWord));

        boolean unresolvedConditional = CONDITIONAL_OPENERS.contains(firstWord) && n < 8 && !endsTerminalPunct;

        boolean hasQuestionOrImperativeCue = false;
        for (String w : words) {
            if (QUESTION_OR_IMPERATIVE_WORDS.contains(w)) {
                hasQuestionOrImperativeCue = true;
                break;
            }
        }
        boolean completeQuestionOrImperative = (hasQuestionOrImperativeCue && n >= 4
                && !trailingConj && !trailingPrep && !trailingFiller && !trailingOpenPhrase && !trailingModal)
                || (n == 1 && SHORT_COMPLETE_COMMANDS.contains(firstWord))
                || (n == 2 && SHORT_COMPLETE_COMMANDS.contains(lastWord) && !trailingConj);

        boolean veryShortNonCommand = n <= 2 && !SHORT_COMPLETE_COMMANDS.contains(firstWord)
                && !(n == 2 && SHORT_COMPLETE_COMMANDS.contains(lastWord))
                && !endsTerminalPunct;

        double[] x = new double[14];
        x[0] = Math.tanh(n / 6.0);
        x[1] = trailingConj ? 1.0 : 0.0;
        x[2] = trailingPrep ? 1.0 : 0.0;
        x[3] = trailingFiller ? 1.0 : 0.0;
        x[4] = trailingOpenPhrase ? 1.0 : 0.0;
        x[5] = trailingBareQuestion ? 1.0 : 0.0;
        x[6] = unresolvedConditional ? 1.0 : 0.0;
        x[7] = completeQuestionOrImperative ? 1.0 : 0.0;
        x[8] = endsTerminalPunct ? 1.0 : 0.0;
        x[9] = endsOpenPunct ? 1.0 : 0.0;
        x[10] = trailingModal ? 1.0 : 0.0;
        x[11] = Math.max(0.0, Math.min(1.0, cadenceScore));
        x[12] = Math.tanh(Math.max(0L, silenceMs) / 2600.0);
        x[13] = veryShortNonCommand ? 1.0 : 0.0;
        return x;
    }

    private static double forwardMlp(double[] x) {
        double logit = B2;
        for (int h = 0; h < W1.length; h++) {
            double z = B1[h];
            double[] wh = W1[h];
            for (int i = 0; i < x.length; i++) {
                z += wh[i] * x[i];
            }
            double act = Math.tanh(z);
            logit += W2[h] * act;
        }
        return 1.0 / (1.0 + Math.exp(-logit));
    }

    private static String stripPunct(String s) {
        if (s == null) return "";
        return EDGE_NON_ALNUM_PATTERN.matcher(s.toLowerCase(Locale.ROOT).replace('ё', 'е')).replaceAll("");
    }
}
