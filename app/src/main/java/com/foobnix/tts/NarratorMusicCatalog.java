package com.foobnix.tts;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;

import com.foobnix.LibreraApp;
import com.foobnix.android.utils.LOG;
import com.foobnix.android.utils.TxtUtils;
import com.foobnix.model.AppState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Curated Background Music & Atmospheric Soundscape Studio for Narrators, directed dynamically
 * by Gemma 4 (or manually selected by the listener).
 *
 * <p>Features:
 * <ul>
 *   <li>16 studio-grade royalty-free instrumental & natural soundscape tracks bundled offline in
 *       {@code assets/ambient/} (Scott Buckley CC-BY 4.0, Kevin MacLeod CC-BY 4.0 / CC0, Blanket &
 *       AmbientSounds CC0/CC-BY).</li>
 *   <li>Dynamic per-segment mood & volume cueing from Gemma ({@code bgMusic} + {@code bgVolume}):
 *       Gemma chooses which track fits the scene/book and when to transition or fade to silence.</li>
 *   <li>Dual-deck equal-power crossfader (~1.6s smooth crossfade between tracks, gentle fade-in on
 *       Play, fade-out on Pause/Stop, and speech-friendly ducking so music never masks the voice).</li>
 * </ul>
 */
public final class NarratorMusicCatalog {

    private static final String TAG = "NarratorMusic";

    public static final String TRACK_NONE = "none";
    /** Pseudo-track id: the user's own MP3 file from the phone (AppState.ttsBgMusicFile). */
    public static final String TRACK_MY_FILE = "my_mp3_file";
    public static final String MODE_AUTO = "auto";
    public static final String MODE_OFF = "off";

    public static final class Track {
        public final String id;
        public final String assetPath;
        public final String titleEn;
        public final String titleRu;
        public final String artist;
        public final String license;
        public final String moodGuideForGemma;
        public final float baseGain; // Per-track loudness normalization (0.55..1.0)

        public Track(
                String id,
                String assetPath,
                String titleEn,
                String titleRu,
                String artist,
                String license,
                String moodGuideForGemma,
                float baseGain) {
            this.id = id;
            this.assetPath = assetPath;
            this.titleEn = titleEn;
            this.titleRu = titleRu;
            this.artist = artist;
            this.license = license;
            this.moodGuideForGemma = moodGuideForGemma;
            this.baseGain = baseGain;
        }

        public String getTitle(boolean ru) {
            return ru ? titleRu : titleEn;
        }
    }

    private static final List<Track> CATALOG;
    private static final Map<String, Track> BY_ID;
    private static final Map<String, String> ALIASES;

    static {
        List<Track> list = new ArrayList<Track>();

        // 1. Neoclassical & Contemplative Piano / Strings
        list.add(new Track(
                "contemplative_piano",
                "ambient/contemplative_piano.ogg",
                "Contemplative Piano & Strings (Cobalt)",
                "Задумчивое пианино и струнные (Cobalt)",
                "Scott Buckley",
                "CC BY 4.0",
                "calm, thoughtful, philosophical, science/non-fiction explanations, classic essays, introspective chapters",
                0.82f));

        list.add(new Track(
                "satie_gymnopedie",
                "ambient/satie_gymnopedie.mp3",
                "Erik Satie — Gymnopédie No. 1",
                "Эрик Сати — Гимнопедия №1 (классическое пианино)",
                "Kevin MacLeod (Erik Satie)",
                "CC BY 4.0",
                "timeless classical literature, art, poetry, Parisian/European atmosphere, serene intellectual elegance",
                0.85f));

        list.add(new Track(
                "dreamy_reverie",
                "ambient/dreamy_reverie.ogg",
                "Dreamy Reverie (Soft Ambient Pads)",
                "Мягкие грёзы и воспоминания (Reverie)",
                "Scott Buckley",
                "CC BY 4.0",
                "gentle memories, nostalgia, childhood, lyrical descriptions, quiet wonder, peaceful reflection",
                0.82f));

        list.add(new Track(
                "emotional_strings",
                "ambient/emotional_strings.ogg",
                "Emotional Piano & Strings (Long Way Home)",
                "Трогательная драма: пианино и струнные",
                "Scott Buckley",
                "CC BY 4.0",
                "heartfelt human drama, romance, farewell, reconciliation, poignant emotional turning points",
                0.78f));

        list.add(new Track(
                "uplifting_discovery",
                "ambient/uplifting_discovery.ogg",
                "Uplifting Wonder & Discovery (Skyward)",
                "Вдохновение и научное открытие (Skyward)",
                "Scott Buckley",
                "CC BY 4.0",
                "scientific breakthroughs, hope, inspiration, optimism, biographies of inventors/thinkers, triumph of ideas",
                0.76f));

        // 2. Sci-Fi, Mystery, Suspense & Noir
        list.add(new Track(
                "cosmic_scifi",
                "ambient/cosmic_scifi.ogg",
                "Deep Space & Futuristic Sci-Fi (Machina)",
                "Глубокий космос и фантастика (Machina)",
                "Scott Buckley",
                "CC BY 4.0",
                "astronomy, astrophysics, space exploration, futuristic technology, AI, science fiction",
                0.78f));

        list.add(new Track(
                "cyberpunk_noir",
                "ambient/cyberpunk_noir.ogg",
                "Late-Night Noir & Rainy Neon (Tears in Rain)",
                "Ночной нуар и неоновый дождь (Tears in Rain)",
                "Scott Buckley",
                "CC BY 4.0",
                "noir, cyberpunk, dystopia, lonely night city, existential solitude, bittersweet urban scenes",
                0.78f));

        list.add(new Track(
                "detective_mystery",
                "ambient/detective_mystery.ogg",
                "Sherlock & Intrigue (Hidden Agenda)",
                "Детектив, интрига и загадка (Hidden Agenda)",
                "Kevin MacLeod",
                "CC BY 4.0",
                "detective investigation, clues, puzzles, secret plots, Sherlock Holmes deduction, subtle intrigue",
                0.72f));

        list.add(new Track(
                "dark_suspense",
                "ambient/dark_suspense.ogg",
                "Dark Suspense & Thriller (Dark Times)",
                "Тревожный саспенс и напряжение (Dark Times)",
                "Kevin MacLeod",
                "CC BY 4.0",
                "danger, psychological tension, thriller, tragedy, ominous conflict, dark secrets, horror",
                0.72f));

        // 3. Historical, Fantasy, Epic & Zen
        list.add(new Track(
                "medieval_tale",
                "ambient/medieval_tale.ogg",
                "Ancient Bard & Folklore Harp (Teller of Tales)",
                "Древняя легенда: лютня и арфа сказителя",
                "Kevin MacLeod",
                "CC BY 4.0",
                "fantasy, fairy tales, medieval history, mythology, ancient chronicles, folklore",
                0.78f));

        list.add(new Track(
                "epic_adventure",
                "ambient/epic_adventure.ogg",
                "Epic Journey & Heroic Saga (Heroic Age)",
                "Эпическое путешествие и приключения",
                "Kevin MacLeod",
                "CC BY 4.0",
                "grand expeditions, heroic quests, decisive historical battles, epic climaxes, high adventure",
                0.68f));

        list.add(new Track(
                "zen_meditation",
                "ambient/zen_meditation.ogg",
                "Zen Stillness & Pure Harmony (Infinite Peace)",
                "Дзен, тишина ума и медитация",
                "Kevin MacLeod",
                "CC0 1.0",
                "psychology, mindfulness, Eastern philosophy, stoicism, spiritual calm, deep focus",
                0.85f));

        // 4. Pure Natural Soundscapes (when organic room/nature ambience fits better than melody)
        list.add(new Track(
                "cozy_fireplace",
                "ambient/cozy_fireplace.ogg",
                "Warm Crackling Fireplace",
                "Тёплый треск камина в кабинете",
                "Blanket / SoundBible",
                "Public Domain",
                "cozy study room, winter evening, fireside storytelling, intimate letters/diaries, calm home scenes",
                0.88f));

        list.add(new Track(
                "gentle_rain",
                "ambient/gentle_rain.ogg",
                "Soft Rain Outside the Window",
                "Спокойный дождь за окном",
                "AmbientSounds / D W",
                "CC BY 3.0",
                "rainy weather in the scene, melancholic reflection, quiet indoor reading atmosphere",
                0.74f));

        list.add(new Track(
                "distant_thunderstorm",
                "ambient/distant_thunderstorm.ogg",
                "Night Storm & Distant Thunder",
                "Ночная гроза и далёкие раскаты грома",
                "Blanket / Digifish",
                "CC BY 3.0",
                "stormy night, Gothic atmosphere, dramatic tempest at sea or in mountains, eerie tension",
                0.75f));

        list.add(new Track(
                "night_forest",
                "ambient/night_forest.ogg",
                "Quiet Summer Night & Crickets",
                "Тихая летняя ночь и сверчки",
                "Blanket / Lisa Redfern",
                "Public Domain",
                "outdoor night camp, starry sky, nature travelogue, countryside, pastoral evening",
                0.72f));

        CATALOG = Collections.unmodifiableList(list);
        Map<String, Track> map = new LinkedHashMap<String, Track>();
        for (Track t : list) {
            map.put(t.id, t);
        }
        BY_ID = Collections.unmodifiableMap(map);

        Map<String, String> al = new LinkedHashMap<String, String>();
        al.put("off", TRACK_NONE);
        al.put("silence", TRACK_NONE);
        al.put("silent", TRACK_NONE);
        al.put("mute", TRACK_NONE);
        al.put("piano", "contemplative_piano");
        al.put("cobalt", "contemplative_piano");
        al.put("classical", "satie_gymnopedie");
        al.put("gymnopedie", "satie_gymnopedie");
        al.put("satie", "satie_gymnopedie");
        al.put("reverie", "dreamy_reverie");
        al.put("dreamy", "dreamy_reverie");
        al.put("strings", "emotional_strings");
        al.put("emotional", "emotional_strings");
        al.put("romance", "emotional_strings");
        al.put("drama", "emotional_strings");
        al.put("uplifting", "uplifting_discovery");
        al.put("discovery", "uplifting_discovery");
        al.put("inspiring", "uplifting_discovery");
        al.put("scifi", "cosmic_scifi");
        al.put("sci-fi", "cosmic_scifi");
        al.put("space", "cosmic_scifi");
        al.put("cosmos", "cosmic_scifi");
        al.put("noir", "cyberpunk_noir");
        al.put("cyberpunk", "cyberpunk_noir");
        al.put("mystery", "detective_mystery");
        al.put("detective", "detective_mystery");
        al.put("suspense", "dark_suspense");
        al.put("thriller", "dark_suspense");
        al.put("dark", "dark_suspense");
        al.put("horror", "dark_suspense");
        al.put("medieval", "medieval_tale");
        al.put("fantasy", "medieval_tale");
        al.put("folklore", "medieval_tale");
        al.put("epic", "epic_adventure");
        al.put("adventure", "epic_adventure");
        al.put("heroic", "epic_adventure");
        al.put("zen", "zen_meditation");
        al.put("meditation", "zen_meditation");
        al.put("fireplace", "cozy_fireplace");
        al.put("fire", "cozy_fireplace");
        al.put("rain", "gentle_rain");
        al.put("storm", "distant_thunderstorm");
        al.put("thunder", "distant_thunderstorm");
        al.put("thunderstorm", "distant_thunderstorm");
        al.put("night", "night_forest");
        al.put("forest", "night_forest");
        al.put("crickets", "night_forest");
        ALIASES = Collections.unmodifiableMap(al);
    }

    private NarratorMusicCatalog() {
    }

    public static List<Track> getCatalog() {
        return CATALOG;
    }

    public static Track getTrack(String id) {
        String norm = normalizeTrackId(id);
        return BY_ID.get(norm);
    }

    /**
     * Normalizes any raw {@code bgMusic} string emitted by Gemma (or stored in preferences) into
     * either a valid catalog track ID or {@link #TRACK_NONE}. Returns {@code ""} if unspecified/empty
     * so callers know Gemma chose to keep the previous cue unchanged.
     */
    public static String normalizeTrackId(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim().toLowerCase(Locale.US)
                .replace('-', '_')
                .replace(' ', '_');
        if (s.isEmpty()) {
            return "";
        }
        if (TRACK_NONE.equals(s)) {
            return TRACK_NONE;
        }
        if (TRACK_MY_FILE.equals(s)) {
            return TRACK_MY_FILE;
        }
        if (BY_ID.containsKey(s)) {
            return s;
        }
        String aliased = ALIASES.get(s);
        if (aliased != null) {
            return aliased;
        }
        // Fuzzy substring match if Gemma returns e.g. "ambient/contemplative_piano.ogg" or "gentle_rain_loop"
        for (String key : BY_ID.keySet()) {
            if (s.contains(key)) {
                return key;
            }
        }
        for (Map.Entry<String, String> e : ALIASES.entrySet()) {
            if (e.getKey().length() >= 4 && s.contains(e.getKey())) {
                return e.getValue();
            }
        }
        return "";
    }

    public static float clampCueVolume(double rawVol, float defaultVal) {
        if (Double.isNaN(rawVol) || rawVol < 0.0) {
            return defaultVal;
        }
        if (rawVol <= 0.001) {
            return 0f;
        }
        // Gemma specifies subtle narrative underscore (typically 0.12..0.32); cap at 0.45 so speech
        // always stays crystal-clear in the foreground.
        return (float) Math.max(0.05, Math.min(0.45, rawVol));
    }

    /**
     * Ultra-compact (~55-token) Background Music Studio rule so we don't burn ~650 tokens out of
     * the 15,000 TPM budget on every single page. Returns empty string when Auto BgMusic is off!
     */
    public static String buildGemmaPromptSection() {
        try {
            AppState st = AppState.get();
            if (st != null) {
                if (!st.ttsBgMusicEnabled) {
                    return "";
                }
                String m = st.ttsBgMusicMode;
                if (m != null && !m.isEmpty() && !MODE_AUTO.equalsIgnoreCase(m)) {
                    return "";
                }
            }
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder(320);
        sb.append("   - BG MUSIC (`bgMusic` & `bgVolume` 0.12..0.28): pick best scene mood ID from [\"none\"");
        for (Track t : CATALOG) {
            sb.append(",\"").append(t.id).append("\"");
        }
        sb.append("]; optionally override on a segment only when scene mood genuinely shifts.\n");
        return sb.toString();
    }

    /**
     * Heuristic fallback track chooser when offline or when Gemma is disabled while Auto Background Music is on.
     */
    public static String inferFallbackTrackFromTextAndPrompt(String text, String personaPrompt) {
        String combined = ((personaPrompt == null ? "" : personaPrompt) + " " + (text == null ? "" : text))
                .toLowerCase(Locale.ROOT);
        if (containsAny(combined, "sherlock", "шерлок", "detective", "детектив", "clue", "улик", "murder", "убийств", "investigation", "расследован")) {
            return "detective_mystery";
        }
        if (containsAny(combined, "noir", "нуар", "neon", "cyberpunk", "киберпанк")) {
            return "cyberpunk_noir";
        }
        if (containsAny(combined, "galaxy", "галактик", "cosmos", "космос", "spacecraft", "звездолёт", "astrophys", "астрофиз", "planet", "планет", "sagan", "саган")) {
            return "cosmic_scifi";
        }
        if (containsAny(combined, "thunder", "гроз", "молния", "шторм", "tempest")) {
            return "distant_thunderstorm";
        }
        if (containsAny(combined, "rain ", "дождь", "дождли", "ливень")) {
            return "gentle_rain";
        }
        if (containsAny(combined, "fireplace", "камин", "у камина", "bedtime", "перед сном", "сказк")) {
            return "cozy_fireplace";
        }
        if (containsAny(combined, "zen", "дзен", "meditat", "медитац", "mindful", "стоицизм")) {
            return "zen_meditation";
        }
        if (containsAny(combined, "sword", "меч", "dragon", "дракон", "castle", "замок", "рыцар", "knight", "королевств")) {
            return "medieval_tale";
        }
        if (containsAny(combined, "horror", "ужас", "страх", "shadow", "тень", "danger", "опасност", "thriller", "триллер")) {
            return "dark_suspense";
        }
        if (containsAny(combined, "physics", "физик", "einstein", "эйнштейн", "feynman", "фейнман", "theorem", "теорем", "equation", "уравнен")) {
            return "contemplative_piano";
        }
        return "contemplative_piano";
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) {
                return true;
            }
        }
        return false;
    }

    public static String getModeDisplayLabel(Context c) {
        boolean ru = GemmaVoicePersona.isRussianLocale(c);
        String aiBrand = GemmaPageReader.getActiveModelBrandName();
        if (!AppState.get().ttsBgMusicEnabled) {
            return ru ? "Выкл." : "Off";
        }
        String mode = AppState.get().ttsBgMusicMode;
        if (TxtUtils.isEmpty(mode) || MODE_AUTO.equalsIgnoreCase(mode)) {
            Track active = getTrack(Player.get().getActiveTrackId());
            if (active != null) {
                return (ru ? ("Авто " + aiBrand + " · ") : (aiBrand + " Auto · ")) + active.getTitle(ru);
            }
            return ru
                    ? ("Авто (режиссура " + aiBrand + " по сценам)")
                    : ("Auto (" + aiBrand + " Scene Director)");
        }
        if (MODE_OFF.equalsIgnoreCase(mode) || TRACK_NONE.equalsIgnoreCase(mode)) {
            return ru ? "Выкл." : "Off";
        }
        if (TRACK_MY_FILE.equalsIgnoreCase(mode)) {
            String path = AppState.get().ttsBgMusicFile;
            String base = path == null ? "" : new java.io.File(path).getName();
            return (ru ? "Мой MP3: " : "My MP3: ")
                    + (base.isEmpty() ? (ru ? "(файл не выбран)" : "(no file)") : base);
        }
        Track fixed = getTrack(mode);
        if (fixed != null) {
            return fixed.getTitle(ru);
        }
        return ru
                ? ("Авто (режиссура " + aiBrand + " по сценам)")
                : ("Auto (" + aiBrand + " Scene Director)");
    }

    // =========================================================================
    // Real-Time Dual-Deck Crossfading Background Music Player
    // =========================================================================

    public static final class Player {
        private static final Player INSTANCE = new Player();

        private static final long CROSSFADE_MS = 1600L;
        private static final long PAUSE_FADE_MS = 450L;
        private static final long TICK_MS = 50L;

        public static Player get() {
            return INSTANCE;
        }

        private HandlerThread workerThread;
        private Handler workerHandler;

        private MediaPlayer activeMp;
        private String activeTrackId = "";
        private float activeGain = 0f;
        private float targetGain = 0f;

        private MediaPlayer fadingOutMp;
        private float fadingOutGain = 0f;

        private boolean narrationPaused = false;
        private volatile boolean liveTalkActive = false;
        private String lastRequestedCueTrack = "";
        private float lastRequestedCueVol = 0.18f;

        private Player() {
        }

        private synchronized Handler ensureHandler() {
            if (workerThread == null || !workerThread.isAlive()) {
                workerThread = new HandlerThread("NarratorBgMusicMixer");
                workerThread.setDaemon(true);
                workerThread.start();
                workerHandler = new Handler(workerThread.getLooper());
            }
            return workerHandler;
        }

        public synchronized String getActiveTrackId() {
            return activeTrackId;
        }

        /**
         * Called by {@code TTSService} right as a segment starts speaking (or when a page starts).
         * Respects user preferences ({@code ttsBgMusicEnabled}, {@code ttsBgMusicMode}, {@code ttsBgMusicVolume}).
         */
        public void applySegmentCue(final String gemmaTrackId, final float gemmaCueVol) {
            ensureHandler().post(new Runnable() {
                @Override
                public void run() {
                    applySegmentCueInternal(gemmaTrackId, gemmaCueVol);
                }
            });
        }

        /**
         * Live-updates volume or mode immediately when the user moves the Background Music slider
         * or changes the track selector in Reader Settings while TTS is playing.
         */
        public void refreshFromSettings() {
            ensureHandler().post(new Runnable() {
                @Override
                public void run() {
                    if (!AppState.get().ttsBgMusicEnabled
                            || MODE_OFF.equalsIgnoreCase(AppState.get().ttsBgMusicMode)) {
                        stopImmediateInternal();
                        return;
                    }
                    if (!narrationPaused && TTSEngine.get().isPlaying()) {
                        applySegmentCueInternal(lastRequestedCueTrack, lastRequestedCueVol);
                    }
                }
            });
        }

        /**
         * Previews a specific track for the user in the Background Music picker (even when TTS is idle).
         */
        public void previewTrack(final String trackId) {
            ensureHandler().post(new Runnable() {
                @Override
                public void run() {
                    String norm = normalizeTrackId(trackId);
                    if (norm.isEmpty() || TRACK_NONE.equals(norm)) {
                        stopImmediateInternal();
                        return;
                    }
                    narrationPaused = false;
                    float userMaster = Math.max(0.15f, Math.min(1.0f, AppState.get().ttsBgMusicVolume));
                    transitionToTrackInternal(norm, 0.32f * (0.5f + userMaster));
                }
            });
        }

        public void onLiveTalkStarted() {
            onLiveTalkPhaseChanged(1);
        }

        /**
         * Studio-grade conversational ducking across Live Talk phases:
         *  1 = LISTENING (extra-quiet 0.075f cue so microphone ASR gets pristine SNR with zero music bleed)
         *  2 = THINKING  (warm 0.15f gentle bridge while Gemma formulates her thought — zero dead air!)
         *  3 = SPEAKING  (clear 0.115f ducked accompaniment underneath Gemma's spoken reply)
         */
        public void onLiveTalkPhaseChanged(final int phase) {
            ensureHandler().post(new Runnable() {
                @Override
                public void run() {
                    liveTalkActive = true;
                    narrationPaused = false;
                    if (!AppState.get().ttsBgMusicEnabled
                            || MODE_OFF.equalsIgnoreCase(AppState.get().ttsBgMusicMode)
                            || TRACK_NONE.equalsIgnoreCase(AppState.get().ttsBgMusicMode)) {
                        return;
                    }
                    float baseCue = lastRequestedCueVol > 0f ? lastRequestedCueVol : 0.16f;
                    final float phaseCueVol;
                    if (phase == 1) {
                        phaseCueVol = Math.min(0.085f, baseCue * 0.48f);
                    } else if (phase == 2) {
                        phaseCueVol = Math.min(0.155f, Math.max(0.11f, baseCue * 0.85f));
                    } else {
                        phaseCueVol = Math.min(0.12f, baseCue * 0.68f);
                    }
                    applySegmentCueInternal(lastRequestedCueTrack, phaseCueVol);
                }
            });
        }

        public void onLiveTalkEnded(final boolean willResumeNarration) {
            ensureHandler().post(new Runnable() {
                @Override
                public void run() {
                    liveTalkActive = false;
                    if (willResumeNarration) {
                        if (AppState.get().ttsBgMusicEnabled
                                && !MODE_OFF.equalsIgnoreCase(AppState.get().ttsBgMusicMode)) {
                            applySegmentCueInternal(lastRequestedCueTrack, lastRequestedCueVol);
                        }
                    } else if (!TTSEngine.get().isPlaying()) {
                        narrationPaused = true;
                        targetGain = 0f;
                        scheduleFadeTick();
                    }
                }
            });
        }

        public void onNarrationPaused() {
            ensureHandler().post(new Runnable() {
                @Override
                public void run() {
                    if (liveTalkActive) {
                        // Keep ambient background music playing gently throughout Live Talk with Gemma!
                        return;
                    }
                    narrationPaused = true;
                    targetGain = 0f;
                    scheduleFadeTick();
                }
            });
        }

        public void onNarrationStopped() {
            ensureHandler().post(new Runnable() {
                @Override
                public void run() {
                    if (liveTalkActive) {
                        return;
                    }
                    narrationPaused = true;
                    lastRequestedCueTrack = "";
                    stopImmediateInternal();
                }
            });
        }

        private void applySegmentCueInternal(String gemmaTrackId, float gemmaCueVol) {
            if (!AppState.get().ttsBgMusicEnabled) {
                stopImmediateInternal();
                return;
            }
            String mode = AppState.get().ttsBgMusicMode;
            if (MODE_OFF.equalsIgnoreCase(mode) || TRACK_NONE.equalsIgnoreCase(mode)) {
                stopImmediateInternal();
                return;
            }

            if (gemmaTrackId != null && !gemmaTrackId.isEmpty()) {
                lastRequestedCueTrack = gemmaTrackId;
            }
            if (gemmaCueVol >= 0f) {
                lastRequestedCueVol = gemmaCueVol;
            }

            String effectiveTrackId;
            float cueVol;
            if (TxtUtils.isEmpty(mode) || MODE_AUTO.equalsIgnoreCase(mode)) {
                String norm = normalizeTrackId(lastRequestedCueTrack);
                if (norm.isEmpty()) {
                    // Keep currently playing track if one is already active; otherwise gentle default
                    effectiveTrackId = !activeTrackId.isEmpty() ? activeTrackId : "contemplative_piano";
                } else {
                    effectiveTrackId = norm;
                }
                cueVol = lastRequestedCueVol > 0f ? clampCueVolume(lastRequestedCueVol, 0.18f) : 0.18f;
            } else {
                // User manually locked a specific favorite background track
                effectiveTrackId = normalizeTrackId(mode);
                if (effectiveTrackId.isEmpty()) {
                    effectiveTrackId = "contemplative_piano";
                }
                cueVol = 0.22f;
            }

            if (TRACK_NONE.equals(effectiveTrackId)) {
                // Gemma requested silence for this dramatic/dry moment -> smooth fade out!
                narrationPaused = false;
                fadeOutActiveTrackInternal();
                return;
            }

            final boolean myFile = TRACK_MY_FILE.equals(effectiveTrackId);
            Track track = myFile ? null : BY_ID.get(effectiveTrackId);
            if (track == null && !myFile) {
                return;
            }

            narrationPaused = false;
            // Combine Gemma's scene dynamics (0.05..0.45) with user's Background Music slider (0..1.0, default 0.45)
            // Scaled so at default slider (0.45) + Gemma cue (0.18), final MediaPlayer gain is ~0.16 * baseGain —
            // warm, clearly audible, yet effortlessly underneath the narrator's voice!
            float userSlider = Math.max(0f, Math.min(1f, AppState.get().ttsBgMusicVolume));
            float computedGain = clamp01(cueVol * (userSlider / 0.45f) * (myFile ? 1.0f : track.baseGain));
            transitionToTrackInternal(effectiveTrackId, computedGain);
        }

        private void fadeOutActiveTrackInternal() {
            if (activeMp != null) {
                releaseQuietly(fadingOutMp);
                fadingOutMp = activeMp;
                fadingOutGain = activeGain;
                activeMp = null;
                activeTrackId = "";
                activeGain = 0f;
                targetGain = 0f;
                scheduleFadeTick();
            }
        }

        private void transitionToTrackInternal(String trackId, float desiredGain) {
            final boolean myFile = TRACK_MY_FILE.equals(trackId);
            Track track = myFile ? null : BY_ID.get(trackId);
            if (track == null && !myFile) {
                return;
            }
            if (trackId.equals(activeTrackId) && activeMp != null) {
                try {
                    if (!activeMp.isPlaying()) {
                        activeMp.start();
                    }
                    targetGain = desiredGain;
                    scheduleFadeTick();
                    return;
                } catch (Throwable ignored) {
                    releaseQuietly(activeMp);
                    activeMp = null;
                    activeTrackId = "";
                }
            }

            Context ctx = LibreraApp.context;
            if (ctx == null) {
                return;
            }

            MediaPlayer nextMp = myFile
                    ? createLoopingFilePlayer(ctx, AppState.get().ttsBgMusicFile)
                    : createLoopingAssetPlayer(ctx, track.assetPath);
            if (nextMp == null) {
                return;
            }

            // Move previous active deck to fading-out deck for smooth crossfade
            if (activeMp != null) {
                releaseQuietly(fadingOutMp);
                fadingOutMp = activeMp;
                fadingOutGain = activeGain;
            }

            activeMp = nextMp;
            activeTrackId = trackId;
            activeGain = 0.0f;
            targetGain = desiredGain;
            setVolumeSafe(activeMp, 0.0f);
            try {
                activeMp.start();
                android.util.Log.i("TtsDiag",
                        "tts bgMusic start: track=" + trackId + " targetGain=" + String.format(Locale.US, "%.3f", desiredGain));
            } catch (Throwable t) {
                LOG.e(t);
                releaseQuietly(activeMp);
                activeMp = null;
                activeTrackId = "";
                return;
            }
            scheduleFadeTick();
        }

        private MediaPlayer createLoopingFilePlayer(Context ctx, String filePath) {
            MediaPlayer mp = new MediaPlayer();
            try {
                if (filePath == null || filePath.trim().isEmpty()
                        || !new java.io.File(filePath).exists()) {
                    releaseQuietly(mp);
                    return null;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    mp.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build());
                } else {
                    mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
                }
                mp.setDataSource(filePath);
                mp.setLooping(true);
                mp.prepare();
                return mp;
            } catch (Throwable t) {
                LOG.d(TAG, "Failed to open user music file", filePath, t.getMessage());
                releaseQuietly(mp);
                return null;
            }
        }

        private MediaPlayer createLoopingAssetPlayer(Context ctx, String assetPath) {
            AssetFileDescriptor afd = null;
            MediaPlayer mp = new MediaPlayer();
            try {
                afd = ctx.getAssets().openFd(assetPath);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    mp.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build());
                } else {
                    mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
                }
                mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
                mp.setLooping(true);
                mp.prepare();
                return mp;
            } catch (Throwable t) {
                LOG.d(TAG, "Failed to open ambient asset", assetPath, t.getMessage());
                releaseQuietly(mp);
                return null;
            } finally {
                if (afd != null) {
                    try {
                        afd.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        private final Runnable fadeTickRunnable = new Runnable() {
            @Override
            public void run() {
                boolean needMoreTicks = false;
                float fadeStepIn = (float) TICK_MS / (float) CROSSFADE_MS;
                float fadeStepOut = (float) TICK_MS / (float) (narrationPaused ? PAUSE_FADE_MS : CROSSFADE_MS);

                // 1. Fade out outgoing deck
                if (fadingOutMp != null) {
                    fadingOutGain = Math.max(0f, fadingOutGain - Math.max(0.012f, fadeStepOut * 0.45f));
                    if (fadingOutGain <= 0.003f) {
                        releaseQuietly(fadingOutMp);
                        fadingOutMp = null;
                        fadingOutGain = 0f;
                    } else {
                        setVolumeSafe(fadingOutMp, fadingOutGain);
                        needMoreTicks = true;
                    }
                }

                // 2. Ramp active deck toward targetGain (or pause when faded to 0 on narration pause)
                if (activeMp != null) {
                    float diff = targetGain - activeGain;
                    if (Math.abs(diff) <= 0.004f) {
                        activeGain = targetGain;
                        setVolumeSafe(activeMp, activeGain);
                        if (narrationPaused && activeGain <= 0.001f) {
                            try {
                                if (activeMp.isPlaying()) {
                                    activeMp.pause();
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    } else {
                        float maxDelta = diff > 0
                                ? Math.max(0.008f, fadeStepIn * Math.max(0.25f, targetGain))
                                : Math.max(0.012f, fadeStepOut * Math.max(0.25f, activeGain));
                        if (Math.abs(diff) <= maxDelta) {
                            activeGain = targetGain;
                        } else {
                            activeGain += Math.copySign(maxDelta, diff);
                        }
                        activeGain = clamp01(activeGain);
                        setVolumeSafe(activeMp, activeGain);
                        needMoreTicks = true;
                    }
                }

                if (needMoreTicks && workerHandler != null) {
                    workerHandler.postDelayed(this, TICK_MS);
                }
            }
        };

        private void scheduleFadeTick() {
            Handler h = ensureHandler();
            h.removeCallbacks(fadeTickRunnable);
            h.post(fadeTickRunnable);
        }

        private void stopImmediateInternal() {
            if (workerHandler != null) {
                workerHandler.removeCallbacks(fadeTickRunnable);
            }
            releaseQuietly(fadingOutMp);
            fadingOutMp = null;
            fadingOutGain = 0f;
            releaseQuietly(activeMp);
            activeMp = null;
            activeTrackId = "";
            activeGain = 0f;
            targetGain = 0f;
        }

        private static void setVolumeSafe(MediaPlayer mp, float gain) {
            if (mp == null) return;
            float g = clamp01(gain);
            try {
                mp.setVolume(g, g);
            } catch (Throwable ignored) {
            }
        }

        private static void releaseQuietly(MediaPlayer mp) {
            if (mp == null) return;
            try {
                if (mp.isPlaying()) {
                    mp.stop();
                }
            } catch (Throwable ignored) {
            }
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
        }

        private static float clamp01(float v) {
            return Math.max(0f, Math.min(1f, v));
        }
    }
}
