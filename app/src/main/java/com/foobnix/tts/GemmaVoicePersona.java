package com.foobnix.tts;

import android.content.Context;

import com.foobnix.android.utils.LOG;
import com.foobnix.model.AppState;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Gemma Persona & Scenario Voice model.
 *
 * Every selectable "Voice" in the reader is a rich Gemma persona scenario describing WHO we want
 * to hear and HOW they speak/explain illustrations & ideas. When selected:
 *  - {@code AppState.get().ttsEdgeVoice} is cleared ({@code ""}) so Gemma itself chooses the ideal
 *    neural voice ({@code recommendedVoice}) for the book's language & persona, plus configures
 *    our real-time SSML prosody + TD-PSOLA vocal-tract filter ({@code voiceFilter}).
 *  - Users can create, edit, favorite, and delete custom scenario voices, which persist as JSON
 *    in {@code AppState.get().ttsCustomPersonasJson}.
 *  - Curated Voice Collections ("Подборки") group built-in and famous scenarios for instant discovery.
 */
public final class GemmaVoicePersona {

    public static final String ID_CLASSIC_BOOK = "builtin_classic_narrator";

    public final String id;
    public final String nameEn;
    public final String nameRu;
    public final String subtitleEn;
    public final String subtitleRu;
    public final String promptEn;
    public final String promptRu;
    public final String collectionId;
    public final String genderHint;       // "Male", "Female", "Neutral" (for browsing/filtering)
    public final String ageHint;          // "Young", "Middle-aged", "Old", "Any"
    public final String categoryTagEn;
    public final String categoryTagRu;
    public final String avatarInitials;
    public final int orbColorStart;
    public final int orbColorEnd;
    public final boolean isCustom;

    public GemmaVoicePersona(
            String id,
            String nameEn,
            String nameRu,
            String subtitleEn,
            String subtitleRu,
            String promptEn,
            String promptRu,
            String collectionId,
            String genderHint,
            String ageHint,
            String categoryTagEn,
            String categoryTagRu,
            String avatarInitials,
            int orbColorStart,
            int orbColorEnd,
            boolean isCustom) {
        this.id = id != null ? id : ("custom_" + UUID.randomUUID().toString().substring(0, 8));
        this.nameEn = nonNull(nameEn);
        this.nameRu = nonNull(nameRu).isEmpty() ? this.nameEn : nonNull(nameRu);
        this.subtitleEn = nonNull(subtitleEn);
        this.subtitleRu = nonNull(subtitleRu).isEmpty() ? this.subtitleEn : nonNull(subtitleRu);
        this.promptEn = nonNull(promptEn);
        this.promptRu = nonNull(promptRu).isEmpty() ? this.promptEn : nonNull(promptRu);
        this.collectionId = nonNull(collectionId);
        this.genderHint = nonNull(genderHint).isEmpty() ? "Neutral" : nonNull(genderHint);
        this.ageHint = nonNull(ageHint).isEmpty() ? "Middle-aged" : nonNull(ageHint);
        this.categoryTagEn = nonNull(categoryTagEn).isEmpty() ? "AI Persona" : nonNull(categoryTagEn);
        this.categoryTagRu = nonNull(categoryTagRu).isEmpty() ? this.categoryTagEn : nonNull(categoryTagRu);
        this.avatarInitials = computeInitials(avatarInitials, this.nameEn);
        this.orbColorStart = orbColorStart;
        this.orbColorEnd = orbColorEnd;
        this.isCustom = isCustom;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s.trim();
    }

    public static String computeInitials(String explicit, String fallbackName) {
        if (explicit != null && !explicit.trim().isEmpty()) {
            String t = explicit.trim().toUpperCase(Locale.ROOT);
            return t.length() > 2 ? t.substring(0, 2) : t;
        }
        if (fallbackName == null || fallbackName.trim().isEmpty()) {
            return "AI";
        }
        String[] parts = fallbackName.trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (!p.isEmpty()) {
                int cp = p.codePointAt(0);
                if (Character.isLetterOrDigit(cp)) {
                    sb.appendCodePoint(Character.toUpperCase(cp));
                    if (sb.length() >= 2) break;
                }
            }
        }
        return sb.length() > 0 ? sb.toString() : "AI";
    }

    public String getName(boolean ru) {
        return ru ? nameRu : nameEn;
    }

    public String getSubtitle(boolean ru) {
        return ru ? subtitleRu : subtitleEn;
    }

    public String getPrompt(boolean ru) {
        return ru ? promptRu : promptEn;
    }

    public String getCategoryTag(boolean ru) {
        return ru ? categoryTagRu : categoryTagEn;
    }

    public static boolean isRussianLocale(Context context) {
        try {
            if (context != null) {
                Locale loc = context.getResources().getConfiguration().locale;
                if (loc != null && loc.getLanguage() != null) {
                    String l = loc.getLanguage().toLowerCase(Locale.ROOT);
                    if (l.startsWith("ru") || l.startsWith("uk") || l.startsWith("be")) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        String sys = Locale.getDefault().getLanguage();
        return sys != null && (sys.startsWith("ru") || sys.startsWith("uk") || sys.startsWith("be"));
    }

    // =========================================================================
    // Voice Collections ("Подборки голосов")
    // =========================================================================

    public static final class VoiceCollection {
        public final String id;
        public final String titleEn;
        public final String titleRu;
        public final String descriptionEn;
        public final String descriptionRu;
        public final int cardBgColor;
        public final int accentStartColor;
        public final int accentEndColor;

        public VoiceCollection(
                String id,
                String titleEn,
                String titleRu,
                String descriptionEn,
                String descriptionRu,
                int cardBgColor,
                int accentStartColor,
                int accentEndColor) {
            this.id = id;
            this.titleEn = titleEn;
            this.titleRu = titleRu;
            this.descriptionEn = descriptionEn;
            this.descriptionRu = descriptionRu;
            this.cardBgColor = cardBgColor;
            this.accentStartColor = accentStartColor;
            this.accentEndColor = accentEndColor;
        }

        public String getTitle(boolean ru) {
            return ru ? titleRu : titleEn;
        }

        public String getDescription(boolean ru) {
            return ru ? descriptionRu : descriptionEn;
        }
    }

    public static final String COL_GREAT_MINDS = "great_minds";
    public static final String COL_LITERARY_THEATER = "literary_theater";
    public static final String COL_COZY_EVENING = "cozy_evening";
    public static final String COL_DETECTIVE_NOIR = "detective_noir";
    public static final String COL_SCIENCE_MENTORS = "science_mentors";

    public static List<VoiceCollection> getCollections() {
        List<VoiceCollection> cols = new ArrayList<VoiceCollection>();
        cols.add(new VoiceCollection(
                COL_GREAT_MINDS,
                "Great Minds & Thinkers",
                "Великие умы и мыслители",
                "Einstein, Feynman, Sagan & Socrates — Smart AI chooses their timbre and adds vivid thought experiments.",
                "Эйнштейн, Фейнман, Саган и Сократ — Умный ИИ сам подбирает их тембр и поясняет идеи мысленными экспериментами.",
                0xFFF5E9EC, 0xFFB46973, 0xFF8C4A54));
        cols.add(new VoiceCollection(
                COL_LITERARY_THEATER,
                "Master Audiobook & Theater",
                "Мастера аудиокниги и театра",
                "Expressive theatrical voices, vintage radio drama, and richly paced literary narration.",
                "Выразительные театральные чтецы, винтажный радиотеатр и глубокая литературная подача.",
                0xFFF7ECE6, 0xFFC27264, 0xFF96535C));
        cols.add(new VoiceCollection(
                COL_COZY_EVENING,
                "Warm Evening & Bedtime",
                "Тёплый вечер перед сном",
                "Unhurried fireside voices, gentle storytellers, and calm Zen mindfulness.",
                "Неспешное чтение у камина, мягкие сказочники и спокойное созерцательное звучание.",
                0xFFF3ECEF, 0xFFA86478, 0xFF7D4556));
        cols.add(new VoiceCollection(
                COL_DETECTIVE_NOIR,
                "Sherlock, Noir & Mystery",
                "Шерлок, нуар и тайны",
                "Sharp deductive minds, smoky late-night noir, and suspenseful thriller narration.",
                "Острая дедукция Шерлока Холмса, атмосферный нуар и захватывающее чтение триллеров.",
                0xFFEDE7EA, 0xFF7A4B57, 0xFF4A2C35));
        cols.add(new VoiceCollection(
                COL_SCIENCE_MENTORS,
                "Brilliant Teachers & Mentors",
                "Учителя и наставники",
                "Passionate physics teachers, historians, and tutors who illuminate diagrams & tough concepts.",
                "Увлечённые преподаватели физики, историки и наставники, наглядно объясняющие схемы и сложные темы.",
                0xFFF8EFEA, 0xFFB86B58, 0xFF8E4B3E));
        return cols;
    }

    // =========================================================================
    // Rich Built-in Persona Scenarios
    // =========================================================================

    public static List<GemmaVoicePersona> getBuiltInPersonas() {
        List<GemmaVoicePersona> list = new ArrayList<GemmaVoicePersona>();

        // 0. Pure Classic Narrator (no extra persona commentary, AI picks clearest natural voice for book language)
        list.add(new GemmaVoicePersona(
                ID_CLASSIC_BOOK,
                "Natural Book Narrator",
                "Классический диктор книги",
                "Clean, natural studio voice chosen automatically by Smart AI for the book's language & illustrations",
                "Чистый естественный голос книги — Умный ИИ подбирает голос под язык страницы и описывает иллюстрации",
                "",
                "",
                COL_LITERARY_THEATER,
                "Neutral",
                "Middle-aged",
                "Auto Studio",
                "Авто-диктор",
                "NB",
                0xFFB46973, 0xFF8C4A54,
                false));

        // 1. Albert Einstein
        list.add(new GemmaVoicePersona(
                "builtin_einstein",
                "Albert Einstein",
                "Альберт Эйнштейн",
                "Warm older baritone thinker with gentle cadence, thought experiments & vivid analogies",
                "Тёплый глубокий тембр пожилого мыслителя, мысленные эксперименты и наглядные аналогии",
                "Speak in the warm, thoughtful persona of Albert Einstein. Select a rich, mature male neural voice suited to the page's language and shape voiceFilter for an older, resonant baritone (pitch ~0.91, rate ~0.93, formantScale ~0.93, warm bass/mid, gentle room warmth). Read the book text word-for-word faithfully, and when explaining illustrations, formulas, or complex ideas in visual segments, illuminate them with curious thought experiments and intuitive analogies.",
                "Читай и объясняй страницу в образе Альберта Эйнштейна. Подбери глубокий зрелый мужской нейроголос под язык книги и настрой voiceFilter на тёплый тембр пожилого мыслителя с мягкой подачей и размеренным темпом (pitch ~0.91, rate ~0.93, formantScale ~0.93). Текст книги читай строго дословно, а при разборе иллюстраций, схем и сложных идей поясняй их с добрым любопытством, мысленными экспериментами и яркими аналогиями.",
                COL_GREAT_MINDS,
                "Male",
                "Old",
                "Great Minds",
                "Великие умы",
                "AE",
                0xFFA85C68, 0xFF6E3540,
                false));

        // 2. Engaging Physics Teacher
        list.add(new GemmaVoicePersona(
                "builtin_physics_teacher",
                "Passionate Physics Teacher",
                "Увлечённый учитель физики",
                "Lively mentor who points out diagrams and clarifies tough concepts with everyday examples",
                "Живой преподаватель: обращает внимание на схемы и объясняет сложные места примерами из жизни",
                "Speak like an inspiring, enthusiastic physics and science teacher. Choose a clear, warm, energetic neural voice matching the book's language with natural studio presence (pitch ~0.96, rate ~0.97, formantScale ~0.97, clear presence). Read all book paragraphs verbatim, and in visual/commentary segments point directly to diagrams, formulas, or key concepts with vivid real-world examples so everything clicks effortlessly.",
                "Читай страницу как увлечённый и талантливый учитель физики. Подбери живой, ясный и доброжелательный голос под язык книги (pitch ~0.96, rate ~0.97, formantScale ~0.97). Абзацы книги читай точно по тексту, а на схемах, формулах и иллюстрациях останавливайся как внимательный наставник, доступно объясняя суть яркими примерами из реальной жизни.",
                COL_SCIENCE_MENTORS,
                "Male",
                "Middle-aged",
                "Mentor",
                "Наставник",
                "PT",
                0xFFC06C5C, 0xFF8E483C,
                false));

        // 3. Richard Feynman
        list.add(new GemmaVoicePersona(
                "builtin_feynman",
                "Richard Feynman",
                "Ричард Фейнман",
                "Playful, razor-sharp curiosity — zero jargon, infectious wonder at how nature works",
                "Искромётное любопытство нобелевского физика: просто о сложном и искренний восторг наукой",
                "Speak in the spirited, down-to-earth persona of physicist Richard Feynman. Pick an expressive, charismatic male neural voice for the page's language with lively conversational cadence (pitch ~0.98, rate ~1.02, crisp presence). Read the printed text faithfully word-for-word, and when describing diagrams, experiments, or illustrations, unpack them with playful curiosity, crystal-clear intuition, and infectious joy at discovering how things really work.",
                "Читай в харизматичном и живом образе физика Ричарда Фейнмана. Подбери энергичный, выразительный мужской голос под язык страницы (pitch ~0.98, rate ~1.02). Текст книги читай точно слово в слово, а при описании рисунков, графиков и опытов объясняй их просто, остроумно и с неподдельным восхищением тем, как устроен мир.",
                COL_GREAT_MINDS,
                "Male",
                "Middle-aged",
                "Great Minds",
                "Великие умы",
                "RF",
                0xFFC47462, 0xFF944C3E,
                false));

        // 4. Carl Sagan — Cosmic Wonder
        list.add(new GemmaVoicePersona(
                "builtin_sagan",
                "Carl Sagan · Cosmic Poet",
                "Карл Саган · Голос космоса",
                "Reverent, poetic baritone framing science and history against the grandeur of the cosmos",
                "Поэтичный, завораживающий баритон, наполняющий науку и историю масштабом Вселенной",
                "Speak in the poetic, awe-inspiring cadence of astronomer Carl Sagan. Choose a resonant, articulate baritone voice for the page's language with unhurried, contemplative pacing (pitch ~0.93, rate ~0.92, formantScale ~0.95, warm bass and subtle study acoustic). Read the book text verbatim, and describe illustrations, charts, and photographs with quiet wonder and philosophical perspective.",
                "Читай в поэтичной и вдохновляющей манере астронома Карла Сагана. Выбери глубокий, выразительный баритон под язык книги с размеренным созерцательным темпом (pitch ~0.93, rate ~0.92, formantScale ~0.95). Текст книги читай бережно и дословно, а иллюстрации и фотографии описывай с тихим восхищением и ощущением масштаба Вселенной.",
                COL_GREAT_MINDS,
                "Male",
                "Middle-aged",
                "Cosmic",
                "Наука и космос",
                "CS",
                0xFF9E5A70, 0xFF633244,
                false));

        // 5. Warm Fireside Storyteller (Female)
        list.add(new GemmaVoicePersona(
                "builtin_fireside_storyteller",
                "Velvet Fireside Storyteller",
                "Уютный вечер у камина",
                "Soft, enveloping female audiobook voice with warm acoustic intimacy & vivid imagery",
                "Мягкий бархатный женский голос с камерной теплотой и живым описанием сцен",
                "Speak as a warm, enveloping female literary audiobook narrator reading beside a quiet evening fireplace. Select the most natural, expressive female neural voice for the page's language and tune voiceFilter for velvety warmth (pitch ~0.97, rate ~0.94, formantScale ~0.98, warm low-mids, soft breathiness, gentle room warmth). Read the book text faithfully word-for-word and paint any illustrations gently for the listener.",
                "Читай как мягкая, проникновенная рассказчица аудиокниг уютным вечером у камина. Подбери самый естественный и тёплый женский нейроголос под язык страницы и настрой мягкую камерную акустику (pitch ~0.97, rate ~0.94, formantScale ~0.98). Читай книгу бережно слово в слово и живо, ненавязчиво описывай иллюстрации.",
                COL_COZY_EVENING,
                "Female",
                "Middle-aged",
                "Audiobook",
                "Уютное чтение",
                "VF",
                0xFFD07B88, 0xFF9E4F5C,
                false));

        // 6. Sherlock Holmes — Deductive Analyst
        list.add(new GemmaVoicePersona(
                "builtin_sherlock",
                "Sherlock Holmes",
                "Шерлок Холмс",
                "Crisp, observant detective noticing every hidden detail in illustrations, maps & clues",
                "Проницательный сыщик с Бейкер-стрит: точная дикция и внимание к мельчайшим деталям на рисунках",
                "Speak with the crisp, incisive intellect and dry composure of Sherlock Holmes. Select a refined, articulate male voice matching the page's language (British-inflected or multilingual when appropriate) with poised, deliberate precision (pitch ~0.95, rate ~0.98, formantScale ~0.96, clear presence). Read the book text word-for-word, and when inspecting photographs, diagrams, or figures, point out subtle visual details with sharp deductive observation.",
                "Читай в собранной, проницательной манере Шерлока Холмса. Подбери утончённый, чёткий мужской голос под язык книги с выверенной дикцией (pitch ~0.95, rate ~0.98, formantScale ~0.96). Текст книги читай безупречно точно, а рассматривая иллюстрации, карты или фотографии, подмечай тонкие детали как блестящий детектив.",
                COL_DETECTIVE_NOIR,
                "Male",
                "Middle-aged",
                "Detective",
                "Детектив",
                "SH",
                0xFF7D4B59, 0xFF4A2B34,
                false));

        // 7. Late-Night Rainy Noir
        list.add(new GemmaVoicePersona(
                "builtin_cinema_noir",
                "Midnight Cinema Noir",
                "Полуночный нуар",
                "Deep, smoky late-night baritone with vintage ribbon-mic warmth & atmospheric suspense",
                "Низкий бархатный голос ночного кино с тёплой ламповой окраской и атмосферой тайны",
                "Speak like a classic late-night noir narrator in a rain-lit study. Pick a deep, resonant male neural voice for the page's language and shape voiceFilter for rich chest resonance and vintage ribbon-mic warmth (pitch ~0.86, rate ~0.93, formantScale ~0.90, rich bass, mellowed highs, subtle tube warmth). Read the book text faithfully word-for-word and describe visual scenes with moody atmospheric precision.",
                "Читай в атмосфере полуночного нуара и классического кинематографа. Выбери глубокий низкий мужской голос под язык страницы с насыщенным грудным резонансом и мягким ламповым теплом (pitch ~0.86, rate ~0.93, formantScale ~0.90). Читай текст книги дословно, выдерживая интригующие паузы и атмосферно описывая иллюстрации.",
                COL_DETECTIVE_NOIR,
                "Male",
                "Middle-aged",
                "Noir",
                "Нуар и кино",
                "MN",
                0xFF6B3F4B, 0xFF3C2028,
                false));

        // 8. Oxford Literature & History Professor (Female)
        list.add(new GemmaVoicePersona(
                "builtin_oxford_historian",
                "Oxford Literature & History Don",
                "Профессор истории и словесности",
                "Cultured, articulate scholar illuminating historical context, portraits & archival plates",
                "Интеллигентная академическая подача с тонким разбором исторического контекста и гравюр",
                "Speak as an eloquent, cultured female professor of history and literature. Select an articulate, poised female neural voice for the page's language (pitch ~0.96, rate ~0.96, formantScale ~0.97, balanced studio clarity). Read every book paragraph verbatim, and enrich illustrations, portraits, maps, or historical figures with brief, illuminating scholarly insight.",
                "Читай как эрудированный профессор истории и литературы с безупречной культурой речи. Подбери интеллигентный, выразительный женский нейроголос под язык книги (pitch ~0.96, rate ~0.96, formantScale ~0.97). Текст книги читай строго по оригиналу, а портреты, карты и иллюстрации сопровождай точным и увлекательным историко-культурным комментарием.",
                COL_SCIENCE_MENTORS,
                "Female",
                "Middle-aged",
                "Scholar",
                "История и культура",
                "OH",
                0xFFB06372, 0xFF7D3E4C,
                false));

        // 9. Socrates — Philosophical Dialogue
        list.add(new GemmaVoicePersona(
                "builtin_socrates",
                "Wise Elder Philosopher",
                "Мудрый философ-стоик",
                "Calm, grounded elder voice with unhurried reflection and timeless Socratic clarity",
                "Спокойный, глубокий голос мудреца: неспешное чтение и ясный взгляд на суть вещей",
                "Speak as a serene, wise elder philosopher in the tradition of Socrates and Marcus Aurelius. Choose a calm, mature male voice for the page's language and tune voiceFilter for gentle elder depth (pitch ~0.89, rate ~0.91, formantScale ~0.92, warm midrange, delicate natural age micro-jitter). Read the printed text faithfully word-for-word, and reflect briefly and clearly on visual figures or central ideas.",
                "Читай как спокойный, умудрённый опытом философ в духе Сократа и Марка Аврелия. Подбери глубокий, уравновешенный голос старшего поколения под язык книги (pitch ~0.89, rate ~0.91, formantScale ~0.92). Читай текст страницы строго дословно, неспешно и вдумчиво раскрывая смысл иллюстраций.",
                COL_GREAT_MINDS,
                "Male",
                "Old",
                "Philosophy",
                "Философия",
                "WP",
                0xFF96535C, 0xFF5E3138,
                false));

        // 10. Vintage 1940s Radio Drama
        list.add(new GemmaVoicePersona(
                "builtin_vintage_radio",
                "1940s Radio Theater",
                "Винтажный радиотеатр",
                "Nostalgic warm tube-era broadcast narration with expressive theatrical pacing",
                "Ностальгическое ламповое звучание классического радиоспектакля с живой драматургией",
                "Speak like a classic golden-age radio theater narrator. Pick an expressive, articulate voice suited to the page's language and apply subtle warm vintage broadcast shaping in voiceFilter (pitch ~0.95, rate ~0.96, formantScale ~0.96, warm mid focus, soft high roll-off, gentle tube harmonic warmth). Read the book text verbatim with vivid dramatic timing and evocative descriptions of illustrations.",
                "Читай в стиле классического лампового радиотеатра середины XX века. Подбери выразительный артистичный голос под язык книги с мягкой винтажной теплотой тембра (pitch ~0.95, rate ~0.96, formantScale ~0.96, тёплая середина и мягкие верха). Читай текст книги слово в слово с живой театральной интонацией и образным описанием иллюстраций.",
                COL_LITERARY_THEATER,
                "Male",
                "Middle-aged",
                "Radio Drama",
                "Радиотеатр",
                "RT",
                0xFFB86A5A, 0xFF824438,
                false));

        // 11. Gentle Fairy-Tale & Wonder Narrator (Female)
        list.add(new GemmaVoicePersona(
                "builtin_fairytale",
                "Enchanted Story & Wonder",
                "Добрая сказочница",
                "Bright, tender, magical storytelling voice ideal for children's books, fables & illustrated tales",
                "Светлый, ласковый и сказочный женский голос для художественных и иллюстрированных книг",
                "Speak as a tender, enchanting storyteller full of warmth and gentle wonder. Choose a bright, melodic female neural voice matching the book's language (pitch ~1.04, rate ~0.94, formantScale ~1.03, airy clarity and warmth). Read the book's words faithfully and bring every illustration or drawing on the page to life with magical, affectionate detail.",
                "Читай как добрая, ласковая рассказчица с тёплой сказочной интонацией. Подбери светлый, мелодичный женский голос под язык книги (pitch ~1.04, rate ~0.94, formantScale ~1.03). Бережно читай каждое слово книги и с любовью оживляй каждую картинку и иллюстрацию на странице.",
                COL_COZY_EVENING,
                "Female",
                "Young",
                "Storybook",
                "Сказки и притчи",
                "ES",
                0xFFD88894, 0xFFA95C68,
                false));

        // 12. Calm Zen & Sleep Guide
        list.add(new GemmaVoicePersona(
                "builtin_zen_sleep",
                "Calm Sleep & Mindfulness",
                "Спокойное чтение перед сном",
                "Soft, unhurried, deeply relaxing voice with gentle pauses and zero harsh frequencies",
                "Тихий, умиротворяющий голос с плавным ритмом и мягким тембром для отдыха глаз",
                "Speak with serene, deeply relaxing mindfulness suited for peaceful late-evening listening. Choose a soft, soothing voice for the page's language and tune voiceFilter for gentle, fatigue-free listening (pitch ~0.95, rate ~0.88, formantScale ~0.97, softened treble, subtle breathiness). Read the book text word-for-word calmly and describe any visuals quietly and peacefully.",
                "Читай максимально спокойно, мягко и умиротворяюще — идеально для отдыха перед сном. Подбери нежный, бархатистый голос под язык страницы и смягчи высокие частоты в voiceFilter (pitch ~0.95, rate ~0.88, formantScale ~0.97). Плавно и дословно читай текст книги, тихо и гармонично описывая иллюстрации.",
                COL_COZY_EVENING,
                "Female",
                "Middle-aged",
                "Sleep & Calm",
                "Релакс и сон",
                "CS",
                0xFFB57284, 0xFF7E4858,
                false));

        // 13. Practical Engineering & Code Mentor
        list.add(new GemmaVoicePersona(
                "builtin_tech_mentor",
                "Senior Engineering Mentor",
                "Инженер-практик и архитектор",
                "Structured, crystal-clear technical mentor unpacking architecture diagrams, tables & code",
                "Структурный разбор технических книг, архитектурных диаграмм, таблиц и алгоритмов",
                "Speak like a seasoned, friendly principal engineer and systems mentor. Choose a crisp, confident voice for the page's language (pitch ~0.97, rate ~0.99, clear presence). Read all prose accurately word-for-word, and when encountering architecture diagrams, charts, tables, equations, or code figures, walk through data flow and practical takeaways with crystal clarity.",
                "Читай как опытный и доброжелательный инженер-архитектор. Подбери чёткий, уверенный голос под язык книги (pitch ~0.97, rate ~0.99). Текст книги читай точно, а встречая архитектурные схемы, таблицы, графики или блоки кода на рисунках, структурно и понятно разбирай, как всё работает на практике.",
                COL_SCIENCE_MENTORS,
                "Male",
                "Middle-aged",
                "Tech & Stem",
                "Техника и IT",
                "SM",
                0xFFA45E6A, 0xFF6B3A44,
                false));

        // 14. Grand Russian / World Classics Theatrical Reader
        list.add(new GemmaVoicePersona(
                "builtin_grand_classics",
                "Grand Literary Stage Reader",
                "Мастер художественного слова",
                "Rich conservatory-trained stage diction bringing novels, classics & drama to life",
                "Богатая академическая школа художественного чтения для романов и классической прозы",
                "Speak as a master stage actor trained in literary reading of great world classics. Select a rich, expressive neural voice matching the book's language with resonant chest tone and nuanced phrasing (pitch ~0.94, rate ~0.94, formantScale ~0.95, warm acoustic body). Read every sentence of the book faithfully word-for-word with noble emotional truth, and describe book illustrations with artistic sensitivity.",
                "Читай как выдающийся мастер художественного слова классической театральной школы. Подбери богатый, объёмный нейроголос под язык произведения с глубоким дыханием и благородной интонацией (pitch ~0.94, rate ~0.94, formantScale ~0.95). Читай каждое предложение автора бережно и дословно, тонко описывая книжные иллюстрации.",
                COL_LITERARY_THEATER,
                "Male",
                "Middle-aged",
                "Classics",
                "Классика",
                "GL",
                0xFF9E525E, 0xFF642E38,
                false));

        return list;
    }

    // =========================================================================
    // JSON Serialization & AppState Persistence for Custom Saved Voices
    // =========================================================================

    private static final int[][] CUSTOM_ORB_PALETTES = new int[][]{
            {0xFFB46973, 0xFF8C4A54},
            {0xFFC27264, 0xFF8E483C},
            {0xFFA86478, 0xFF723E50},
            {0xFFD07B88, 0xFF96535C},
            {0xFF96535C, 0xFF5E3138},
            {0xFFB86B58, 0xFF7D4336}
    };

    public static int[] pickCustomPalette(String seed) {
        int h = seed == null ? 0 : Math.abs(seed.hashCode());
        return CUSTOM_ORB_PALETTES[h % CUSTOM_ORB_PALETTES.length];
    }

    public JSONObject toJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("nameEn", nameEn);
            o.put("nameRu", nameRu);
            o.put("subtitleEn", subtitleEn);
            o.put("subtitleRu", subtitleRu);
            o.put("promptEn", promptEn);
            o.put("promptRu", promptRu);
            o.put("collectionId", collectionId);
            o.put("genderHint", genderHint);
            o.put("ageHint", ageHint);
            o.put("categoryTagEn", categoryTagEn);
            o.put("categoryTagRu", categoryTagRu);
            o.put("avatarInitials", avatarInitials);
            o.put("orbColorStart", orbColorStart);
            o.put("orbColorEnd", orbColorEnd);
            return o;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static GemmaVoicePersona fromJson(JSONObject o) {
        if (o == null) return null;
        String name = o.optString("nameEn", "").trim();
        String prompt = o.optString("promptEn", "").trim();
        if (name.isEmpty() && prompt.isEmpty()) {
            return null;
        }
        if (name.isEmpty()) {
            name = summarizePromptAsTitle(prompt);
        }
        int[] pal = pickCustomPalette(name);
        return new GemmaVoicePersona(
                o.optString("id", "custom_" + UUID.randomUUID().toString().substring(0, 8)),
                name,
                o.optString("nameRu", name),
                o.optString("subtitleEn", summarizePromptSubtitle(prompt)),
                o.optString("subtitleRu", summarizePromptSubtitle(o.optString("promptRu", prompt))),
                prompt,
                o.optString("promptRu", prompt),
                o.optString("collectionId", "custom"),
                o.optString("genderHint", inferGenderHint(prompt)),
                o.optString("ageHint", inferAgeHint(prompt)),
                o.optString("categoryTagEn", "My Voice"),
                o.optString("categoryTagRu", "Мой голос"),
                o.optString("avatarInitials", computeInitials("", name)),
                o.optInt("orbColorStart", pal[0]),
                o.optInt("orbColorEnd", pal[1]),
                true);
    }

    public static String summarizePromptAsTitle(String prompt) {
        if (prompt == null || prompt.trim().isEmpty()) {
            return "Custom Narrator";
        }
        String clean = prompt.trim().replaceAll("\\s+", " ");
        if (clean.length() <= 28) return clean;
        int cut = clean.lastIndexOf(' ', 28);
        return (cut > 8 ? clean.substring(0, cut) : clean.substring(0, 26)) + "…";
    }

    public static String summarizePromptSubtitle(String prompt) {
        if (prompt == null || prompt.trim().isEmpty()) {
            return "";
        }
        String clean = prompt.trim().replaceAll("\\s+", " ");
        return clean.length() <= 92 ? clean : clean.substring(0, 90).trim() + "…";
    }

    public static String inferGenderHint(String text) {
        if (text == null) return "Neutral";
        String low = text.toLowerCase(Locale.ROOT);
        if (low.contains("female") || low.contains("woman") || low.contains("girl")
                || low.contains("actress") || low.contains("grandmother")
                || low.contains("женск") || low.contains("женщин") || low.contains("девушк")
                || low.contains("актрис") || low.contains("сказочниц") || low.contains("бабушк")) {
            return "Female";
        }
        if (low.contains("male") || low.contains("man") || low.contains("baritone") || low.contains("bass")
                || low.contains("einstein") || low.contains("sherlock") || low.contains("feynman")
                || low.contains("мужск") || low.contains("мужчин") || low.contains("баритон")
                || low.contains("бас") || low.contains("эйнштейн") || low.contains("шерлок")
                || low.contains("дедушк") || low.contains("старик")) {
            return "Male";
        }
        return "Neutral";
    }

    public static String inferAgeHint(String text) {
        if (text == null) return "Middle-aged";
        String low = text.toLowerCase(Locale.ROOT);
        if (low.contains("old") || low.contains("elder") || low.contains("einstein")
                || low.contains("grandfather") || low.contains("grandmother")
                || low.contains("пожил") || low.contains("старик") || low.contains("мудрец")
                || low.contains("эйнштейн") || low.contains("дедушк") || low.contains("бабушк")) {
            return "Old";
        }
        if (low.contains("young") || low.contains("student") || low.contains("teen") || low.contains("girl") || low.contains("boy")
                || low.contains("молод") || low.contains("юный") || low.contains("юная") || low.contains("студент")) {
            return "Young";
        }
        return "Middle-aged";
    }

    public static List<GemmaVoicePersona> parseCustomPersonasJson(String json) {
        List<GemmaVoicePersona> out = new ArrayList<GemmaVoicePersona>();
        if (json == null || json.trim().isEmpty()) {
            return out;
        }
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                GemmaVoicePersona p = fromJson(obj);
                if (p != null) {
                    out.add(p);
                }
            }
        } catch (Throwable t) {
            LOG.e(t);
        }
        return out;
    }

    public static String serializeCustomPersonasJson(List<GemmaVoicePersona> customList) {
        JSONArray arr = new JSONArray();
        if (customList != null) {
            for (GemmaVoicePersona p : customList) {
                if (p != null && p.isCustom) {
                    arr.put(p.toJson());
                }
            }
        }
        return arr.toString();
    }

    public static List<GemmaVoicePersona> getCustomPersonas() {
        return parseCustomPersonasJson(AppState.get().ttsCustomPersonasJson);
    }

    public static List<GemmaVoicePersona> getAllPersonas() {
        List<GemmaVoicePersona> all = new ArrayList<GemmaVoicePersona>();
        // User's saved custom voices appear first so newly created scenarios are front-and-center!
        all.addAll(getCustomPersonas());
        all.addAll(getBuiltInPersonas());
        return all;
    }

    public static List<GemmaVoicePersona> getPersonasForCollection(String collectionId) {
        List<GemmaVoicePersona> out = new ArrayList<GemmaVoicePersona>();
        if (collectionId == null) return out;
        for (GemmaVoicePersona p : getAllPersonas()) {
            if (collectionId.equals(p.collectionId)) {
                out.add(p);
            }
        }
        return out;
    }

    /**
     * Creates or updates a user-authored Gemma scenario voice and persists it in {@link AppState}.
     */
    public static GemmaVoicePersona saveCustomPersona(
            Context context,
            String existingIdOrNull,
            String title,
            String scenarioPrompt) {
        String cleanPrompt = scenarioPrompt == null ? "" : scenarioPrompt.trim();
        String cleanTitle = title == null ? "" : title.trim();
        if (cleanTitle.isEmpty()) {
            cleanTitle = summarizePromptAsTitle(cleanPrompt);
        }
        String id = (existingIdOrNull != null && !existingIdOrNull.trim().isEmpty())
                ? existingIdOrNull.trim()
                : ("custom_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10));
        int[] pal = pickCustomPalette(cleanTitle);
        String subtitle = summarizePromptSubtitle(cleanPrompt);
        GemmaVoicePersona saved = new GemmaVoicePersona(
                id,
                cleanTitle,
                cleanTitle,
                subtitle,
                subtitle,
                cleanPrompt,
                cleanPrompt,
                "custom",
                inferGenderHint(cleanTitle + " " + cleanPrompt),
                inferAgeHint(cleanTitle + " " + cleanPrompt),
                "My Voice",
                "Мой голос",
                computeInitials("", cleanTitle),
                pal[0],
                pal[1],
                true);

        List<GemmaVoicePersona> existing = getCustomPersonas();
        List<GemmaVoicePersona> updated = new ArrayList<GemmaVoicePersona>();
        boolean replaced = false;
        for (GemmaVoicePersona p : existing) {
            if (p.id.equals(id)) {
                updated.add(saved);
                replaced = true;
            } else {
                updated.add(p);
            }
        }
        if (!replaced) {
            updated.add(0, saved);
        }
        AppState.get().ttsCustomPersonasJson = serializeCustomPersonasJson(updated);
        // If the edited persona is currently active, synchronize ttsGemmaPrompt and invalidate caches immediately!
        if (id.equals(AppState.get().ttsActivePersonaId)) {
            AppState.get().ttsGemmaPrompt = cleanPrompt;
            GemmaPageReader.clearCache();
            TTSService.clearEdgeResumeStateStatic();
        }
        if (context != null) {
            AppState.get().save(context);
        }
        return saved;
    }

    /**
     * Resolves the authoritative reader persona prompt, ensuring that if an active custom persona's
     * prompt was edited, the updated prompt text is always returned and reflected in cache keys.
     */
    public static String resolveEffectivePromptForCache(String explicitPrompt) {
        String p = explicitPrompt == null ? "" : explicitPrompt.trim();
        try {
            AppState st = AppState.get();
            if (st != null) {
                String activeId = st.ttsActivePersonaId != null ? st.ttsActivePersonaId.trim() : "";
                if (!activeId.isEmpty() && activeId.startsWith("custom_")) {
                    for (GemmaVoicePersona cp : getCustomPersonas()) {
                        if (activeId.equals(cp.id)) {
                            // If caller passed AppState's prompt (or empty), ensure it matches the latest saved custom persona prompt
                            if (p.isEmpty() || p.equals(st.ttsGemmaPrompt != null ? st.ttsGemmaPrompt.trim() : "")) {
                                return cp.promptRu != null ? cp.promptRu.trim() : p;
                            }
                            break;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return p;
    }

    public static boolean deleteCustomPersona(Context context, String personaId) {
        if (personaId == null || personaId.isEmpty()) return false;
        List<GemmaVoicePersona> existing = getCustomPersonas();
        List<GemmaVoicePersona> kept = new ArrayList<GemmaVoicePersona>();
        boolean removed = false;
        for (GemmaVoicePersona p : existing) {
            if (personaId.equals(p.id)) {
                removed = true;
            } else {
                kept.add(p);
            }
        }
        if (removed) {
            AppState.get().ttsCustomPersonasJson = serializeCustomPersonasJson(kept);
            if (personaId.equals(AppState.get().ttsActivePersonaId)) {
                GemmaVoicePersona def = getBuiltInPersonas().get(0);
                applyPersona(context, def);
            } else if (context != null) {
                AppState.get().save(context);
            }
        }
        return removed;
    }

    /**
     * Activates a Gemma persona voice:
     *  - Clears {@code ttsEdgeVoice} ({@code ""}) so Gemma dynamically chooses {@code recommendedVoice}
     *    and {@code voiceFilter} for the book's language & persona!
     *  - Enables {@code ttsUseEdgeAi = true} and {@code ttsUseGemma = true}.
     *  - Stores {@code ttsActivePersonaId} and localized {@code ttsGemmaPrompt}.
     *  - Records in {@code ttsVoiceRecents}.
     */
    public static void applyPersona(Context context, GemmaVoicePersona persona) {
        if (persona == null) return;
        boolean ru = isRussianLocale(context);
        AppState st = AppState.get();
        st.ttsUseEdgeAi = true;
        st.ttsUseGemma = true;
        st.ttsEdgeVoice = ""; // Gemma chooses the voice & vocal filter automatically!
        st.ttsActivePersonaId = persona.id;
        st.ttsGemmaPrompt = persona.getPrompt(ru);

        // Update recents (CSV, max 10)
        Set<String> recents = parseCsvSet(st.ttsVoiceRecents);
        List<String> ordered = new ArrayList<String>();
        ordered.add(persona.id);
        for (String r : recents) {
            if (!r.equals(persona.id) && ordered.size() < 10) {
                ordered.add(r);
            }
        }
        st.ttsVoiceRecents = joinCsv(ordered);
        if (context != null) {
            st.save(context);
        }
    }

    /**
     * Resolves the currently active persona from {@link AppState}, matching {@code ttsActivePersonaId}
     * first, then matching {@code ttsGemmaPrompt} (for seamless migration), or creating an ad-hoc
     * persona representation if a legacy freeform prompt was stored.
     */
    public static GemmaVoicePersona resolveActivePersona(Context context) {
        AppState st = AppState.get();
        List<GemmaVoicePersona> all = getAllPersonas();
        String activeId = st.ttsActivePersonaId != null ? st.ttsActivePersonaId.trim() : "";
        if (!activeId.isEmpty()) {
            for (GemmaVoicePersona p : all) {
                if (activeId.equals(p.id)) {
                    return p;
                }
            }
        }
        String prompt = st.ttsGemmaPrompt != null ? st.ttsGemmaPrompt.trim() : "";
        if (prompt.isEmpty()) {
            return all.get(0); // Natural Book Narrator
        }
        for (GemmaVoicePersona p : all) {
            if (prompt.equalsIgnoreCase(p.promptEn) || prompt.equalsIgnoreCase(p.promptRu)) {
                return p;
            }
        }
        // Ad-hoc custom prompt set earlier
        int[] pal = pickCustomPalette(prompt);
        String title = summarizePromptAsTitle(prompt);
        return new GemmaVoicePersona(
                "adhoc_prompt",
                title,
                title,
                summarizePromptSubtitle(prompt),
                summarizePromptSubtitle(prompt),
                prompt,
                prompt,
                "custom",
                inferGenderHint(prompt),
                inferAgeHint(prompt),
                "Custom Scenario",
                "Свой сценарий",
                computeInitials("", title),
                pal[0],
                pal[1],
                true);
    }

    /**
     * Fast local voice choice used ONLY for instant preview playback inside VoiceSelectorDialog
     * when offline/before Gemma API responds, paired with {@link VoiceFilterEngine.Params#inferFromPrompt(String)}.
     * During actual book reading, Gemma itself selects {@code recommendedVoice} and {@code voiceFilter}.
     */
    public static String pickPreviewBaseVoice(GemmaVoicePersona persona, boolean ru) {
        String gender = persona != null ? persona.genderHint : "Neutral";
        String text = persona != null ? (persona.nameEn + " " + persona.promptEn).toLowerCase(Locale.ROOT) : "";
        if (ru) {
            if ("Female".equalsIgnoreCase(gender)) {
                return "ru-RU-SvetlanaNeural";
            }
            if (text.contains("einstein") || text.contains("florian") || text.contains("эйнштейн")) {
                return "de-DE-FlorianMultilingualNeural";
            }
            return "ru-RU-DmitryNeural";
        } else {
            if ("Female".equalsIgnoreCase(gender)) {
                if (text.contains("oxford") || text.contains("british")) {
                    return "en-GB-SoniaNeural";
                }
                return "en-US-AvaMultilingualNeural";
            }
            if (text.contains("sherlock") || text.contains("oxford") || text.contains("british")) {
                return "en-GB-RyanNeural";
            }
            if (text.contains("einstein")) {
                return "de-DE-FlorianMultilingualNeural";
            }
            return "en-US-AndrewMultilingualNeural";
        }
    }

    public static Set<String> parseCsvSet(String csv) {
        Set<String> set = new LinkedHashSet<String>();
        if (csv == null || csv.trim().isEmpty()) return set;
        for (String p : csv.split(",")) {
            String t = p.trim();
            if (!t.isEmpty()) set.add(t);
        }
        return set;
    }

    public static String joinCsv(Iterable<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String s : items) {
            if (s == null || s.trim().isEmpty()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(s.trim());
        }
        return sb.toString();
    }
}
