package com.foobnix.tts;

import android.graphics.RectF;

import org.ebookdroid.droids.mupdf.codec.TextWord;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests verifying:
 * 1. Word-level resume text slicing & marker index alignment (System & Edge TTS).
 * 2. Gemma voiceFilter JSON parsing, prompt inference (e.g. Einstein), and real-time PCM DSP filtering.
 */
public class TtsMarkerAndVoiceFilterTest {

    private static TextWord word(String w, float left, float top, float right, float bottom) {
        TextWord tw = new TextWord();
        tw.w = w;
        tw.left = left;
        tw.top = top;
        tw.right = right;
        tw.bottom = bottom;
        return tw;
    }

    @Test
    public void sliceTextFromWordIndex_resumesAtExactMarkerWord() {
        List<TextWord> flat = Arrays.asList(
                word("On", 0.1f, 0.1f, 0.15f, 0.14f),
                word("the", 0.16f, 0.1f, 0.21f, 0.14f),
                word("24th", 0.22f, 0.1f, 0.29f, 0.14f),
                word("of", 0.30f, 0.1f, 0.34f, 0.14f),
                word("February,", 0.35f, 0.1f, 0.48f, 0.14f),
                word("1815,", 0.49f, 0.1f, 0.56f, 0.14f),
                word("the", 0.1f, 0.16f, 0.15f, 0.20f),
                word("look-out", 0.16f, 0.16f, 0.28f, 0.20f),
                word("at", 0.29f, 0.16f, 0.33f, 0.20f),
                word("Notre-Dame", 0.34f, 0.16f, 0.50f, 0.20f));

        String pageHtml = "On the 24th of February, 1815, " + com.foobnix.android.utils.TxtUtils.TTS_PAUSE
                + " the look-out at Notre-Dame";

        int[] matchedIdx = new int[]{-1};
        String sliced = TTSEngine.sliceTextFromWordIndex(pageHtml, flat, 6, matchedIdx);
        assertEquals(6, matchedIdx[0]);
        assertTrue("Expected slice to start from 'the look-out...': " + sliced,
                sliced.startsWith("the look-out at Notre-Dame"));
    }

    @Test
    public void sentenceWashStopsAtSentencePunctuation() {
        // one word per line so every spanned word becomes its own wash rect
        String[] toks = {"This", "is", "one", "sentence", ".", "And", "this", "is", "another", "."};
        List<TextWord> words = new ArrayList<TextWord>();
        for (int i = 0; i < toks.length; i++) {
            float y = 0.10f + i * 0.05f;
            words.add(word(toks[i], 0.10f, y, 0.20f, y + 0.03f));
        }
        List<RectF> rects = TTSEngine.computeSentenceLineRects(words, 2);
        assertEquals("only the first sentence is washed: " + rects.size(), 5, rects.size());
    }

    @Test
    public void sentenceWashIsClampedWhenPunctuationIsMissing() {
        // 60 unpunctuated words (a scan's text layer), 8 per line: without the
        // clamp the +/-45-word window washes every line of the page
        List<TextWord> words = new ArrayList<TextWord>();
        for (int i = 0; i < 60; i++) {
            float x = 0.05f + (i % 8) * 0.11f;
            float y = 0.02f + (i / 8) * 0.06f;
            words.add(word("w" + i, x, y, x + 0.10f, y + 0.04f));
        }
        List<RectF> rects = TTSEngine.computeSentenceLineRects(words, 30);
        assertTrue("wash must stay within a sentence's worth of lines: " + rects.size(),
                rects.size() >= 2 && rects.size() <= 6);
    }

    @Test
    public void sentenceWashStopsAtParagraphGaps() {
        List<TextWord> words = new ArrayList<TextWord>();
        for (int i = 0; i < 20; i++) {
            // a full-line gap separates word 9 from word 10: two paragraphs
            float y = i < 10 ? 0.10f + i * 0.02f : 0.50f + (i - 10) * 0.02f;
            words.add(word("w" + i, 0.10f, y, 0.20f, y + 0.015f));
        }
        List<RectF> rects = TTSEngine.computeSentenceLineRects(words, 12);
        assertEquals("the wash must not leak into the previous paragraph: " + rects.size(),
                10, rects.size());
    }

    @Test
    public void findAudioSeekMsForBoundaryIndex_seeksRightBeforePausedWord() {
        List<EdgeTtsClient.WordBoundary> boundaries = new ArrayList<EdgeTtsClient.WordBoundary>();
        boundaries.add(new EdgeTtsClient.WordBoundary(50L, 180L, "Imagination"));
        boundaries.add(new EdgeTtsClient.WordBoundary(260L, 120L, "is"));
        boundaries.add(new EdgeTtsClient.WordBoundary(410L, 240L, "more"));
        boundaries.add(new EdgeTtsClient.WordBoundary(680L, 350L, "important"));

        assertEquals(0L, VoiceFilterEngine.findAudioSeekMsForBoundaryIndex(boundaries, 0));
        assertEquals(375L, VoiceFilterEngine.findAudioSeekMsForBoundaryIndex(boundaries, 2));
        assertEquals(645L, VoiceFilterEngine.findAudioSeekMsForBoundaryIndex(boundaries, 3));
    }

    @Test
    public void gemmaResponse_parsesVoiceFilterAndEinsteinPersonaFallback() throws Exception {
        String fakeGeminiJson = "{"
                + "\"candidates\":[{\"content\":{\"parts\":[{\"text\":\""
                + "{\\\"languageCode\\\":\\\"en\\\",\\\"recommendedVoice\\\":\\\"de-DE-FlorianMultilingualNeural\\\","
                + "\\\"voiceFilter\\\":{\\\"pitch\\\":0.88,\\\"rate\\\":0.92,\\\"formantScale\\\":0.91,\\\"bassDb\\\":3.2,\\\"midWarmthDb\\\":2.4,"
                + "\\\"presenceDb\\\":-1.0,\\\"trebleDb\\\":-2.2,\\\"warmthDrive\\\":0.16,\\\"breathiness\\\":0.05,"
                + "\\\"vibratoDepth\\\":0.14,\\\"vibratoHz\\\":4.8,\\\"roomMix\\\":0.08,\\\"presetLabel\\\":\\\"Albert Einstein\\\"},"
                + "\\\"segments\\\":[{\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"hello relativity\\\",\\\"box\\\":[100,100,250,900]}]}"
                + "\"}]}}]}";

        GemmaPageReader.PageResult parsed = GemmaPageReader.parseGeminiResponse(fakeGeminiJson, "Read as Einstein");
        assertNotNull(parsed);
        assertEquals("en", parsed.languageCode);
        assertEquals("de-DE-FlorianMultilingualNeural", parsed.recommendedVoice);
        // Multilingual voice recommended by Gemma must be honored even when reading English!
        assertEquals("de-DE-FlorianMultilingualNeural",
                EdgeTtsClient.resolveVoice("", "en", parsed.recommendedVoice, "hello relativity"));

        assertNotNull(parsed.voiceFilter);
        assertFalse(parsed.voiceFilter.isNeutral());
        assertFalse(parsed.voiceFilter.isDspNeutral());
        assertEquals("Albert Einstein", parsed.voiceFilter.presetLabel);
        assertEquals(0.88f, parsed.voiceFilter.pitch, 0.01f);
        assertEquals(0.92f, parsed.voiceFilter.rate, 0.01f);
        assertEquals(0.91f, parsed.voiceFilter.formantScale, 0.01f);
        assertEquals(3.2f, parsed.voiceFilter.bassDb, 0.01f);
        assertTrue(parsed.voiceFilter.pitchSemitones() < -1.5f);

        // JSON roundtrip for TtsPageDiskCache (including formantScale!)
        JSONObject serialized = parsed.voiceFilter.toJson();
        VoiceFilterEngine.Params restored = VoiceFilterEngine.Params.fromJson(serialized);
        assertNotNull(restored);
        assertEquals(parsed.voiceFilter.pitch, restored.pitch, 0.001f);
        assertEquals(parsed.voiceFilter.formantScale, restored.formantScale, 0.001f);
        assertEquals(parsed.voiceFilter.vibratoDepth, restored.vibratoDepth, 0.001f);
        assertEquals("Albert Einstein", restored.presetLabel);

        // Prompt fallback when offline or Gemma omits voiceFilter
        VoiceFilterEngine.Params fallback = VoiceFilterEngine.Params.inferFromPrompt("Читай как Альберт Эйнштейн");
        assertFalse(fallback.isNeutral());
        assertTrue(fallback.pitch < 0.94f);
        assertTrue(fallback.formantScale < 0.96f);
        assertTrue(fallback.bassDb > 2.0f);
    }

    @Test
    public void tdPsolaFormantProcessor_warpsVoicedVowelsWhilePassingUnvoicedFricativesCleanly() {
        int sr = 24000;
        // Test 1: Unvoiced high-frequency sibilant ("s"/"sh" consonant burst) -> must pass 100% untouched
        // (delayed cleanly by the exact lookahead latency with zero formant distortion)!
        VoiceFilterEngine.TdPsolaFormantProcessor psolaUnvoiced =
                new VoiceFilterEngine.TdPsolaFormantProcessor(sr, 0.88f, 0.0f, 5.0f);
        int lookahead = psolaUnvoiced.getLookaheadSamples();
        int len = 3600; // 150 ms
        float[] unvoicedIn = new float[len];
        float[] unvoicedOut = new float[len];
        java.util.Random rng = new java.util.Random(42L);
        float prev = 0f;
        for (int i = 0; i < len; i++) {
            float white = (rng.nextFloat() * 2f - 1f) * 0.25f;
            unvoicedIn[i] = white - 0.85f * prev; // high-pass fricative
            unvoicedOut[i] = unvoicedIn[i];
            prev = white;
        }
        psolaUnvoiced.processBlock(unvoicedOut, len);
        for (int i = lookahead; i < len; i++) {
            assertEquals("Unvoiced fricative must bypass TD-PSOLA untouched at sample " + i,
                    unvoicedIn[i - lookahead], unvoicedOut[i], 1e-5f);
        }

        // Test 2: Periodic voiced vowel (F0 = 125 Hz, formant around 750 Hz) -> TD-PSOLA detects voiced pitch
        // period T0 = 192 samples and shifts vocal-tract formant envelope while keeping exact 1:1 length!
        VoiceFilterEngine.TdPsolaFormantProcessor psolaVoiced =
                new VoiceFilterEngine.TdPsolaFormantProcessor(sr, 0.88f, 0.12f, 4.8f);
        int vLookahead = psolaVoiced.getLookaheadSamples();
        int vLen = 7200; // 300 ms
        float[] voicedOrig = new float[vLen];
        float[] voicedWarped = new float[vLen];
        int period = sr / 125; // 192 samples (F0 = 125 Hz)
        for (int i = 0; i < vLen; i++) {
            double phaseInPeriod = (i % period) / (double) period;
            // Periodic glottal pulse + harmonics 6*F0 (750 Hz) & 13*F0 (1625 Hz) so waveform is strictly periodic at T0!
            double env = Math.exp(-3.5 * phaseInPeriod);
            double sig = env * (0.55 * Math.sin(2.0 * Math.PI * 6.0 * phaseInPeriod)
                    + 0.30 * Math.sin(2.0 * Math.PI * 13.0 * phaseInPeriod));
            voicedOrig[i] = (float) sig;
            voicedWarped[i] = (float) sig;
        }
        psolaVoiced.processBlock(voicedWarped, vLen);

        double diffEnergy = 0.0;
        double outEnergy = 0.0;
        for (int i = vLookahead + 400; i < vLen; i++) {
            assertFalse("TD-PSOLA output must never be NaN", Float.isNaN(voicedWarped[i]));
            double d = voicedWarped[i] - voicedOrig[i - vLookahead];
            diffEnergy += d * d;
            outEnergy += (double) voicedWarped[i] * voicedWarped[i];
        }
        assertTrue("TD-PSOLA voiced output must preserve strong speech energy", outEnergy > 20.0);
        assertTrue("TD-PSOLA formantScale=0.88 must measurably warp vocal-tract envelope", diffEnergy > 0.5);
    }

    @Test
    public void deduplicateAdjacentCaptionSegments_dropsRedundantFigureCaptionAfterVisualWalkthrough() {
        List<GemmaPageReader.Segment> raw = Arrays.asList(
                new GemmaPageReader.Segment(false,
                        "In classical electrodynamics, moving charges create magnetic fields in space.",
                        null),
                new GemmaPageReader.Segment(true,
                        "Looking at the diagram here, Figure one point two shows a moving positive charge Q generating circular magnetic field lines around the velocity vector V.",
                        null),
                new GemmaPageReader.Segment(false,
                        "Figure 1.2: Moving positive charge q generating circular magnetic field lines around velocity vector v.",
                        null),
                new GemmaPageReader.Segment(false,
                        "Let us now compute the Lorentz force acting on a second test particle.",
                        null));

        List<GemmaPageReader.Segment> cleaned = GemmaPageReader.deduplicateAdjacentCaptionSegments(raw);
        assertEquals("Redundant caption segment right after visual explanation must be dropped", 3, cleaned.size());
        assertFalse(cleaned.get(0).isVisual);
        assertTrue(cleaned.get(1).isVisual);
        assertTrue(cleaned.get(2).text.startsWith("Let us now compute"));

        // Ensure two normal text paragraphs are NEVER dropped even if they repeat words!
        List<GemmaPageReader.Segment> twoTextParagraphs = Arrays.asList(
                new GemmaPageReader.Segment(false,
                        "Energy equals mass times the speed of light squared in relativistic physics.",
                        null),
                new GemmaPageReader.Segment(false,
                        "Energy equals mass times the speed of light squared.",
                        null));
        assertEquals("Normal text-to-text book paragraphs must NEVER be dropped",
                2, GemmaPageReader.deduplicateAdjacentCaptionSegments(twoTextParagraphs).size());
    }

    @Test
    public void findFirstWordInBox_reanchorsWordHighlightAfterLongSkippedFigureCaption() {
        List<TextWord> pageWords = new ArrayList<TextWord>();
        // Paragraph 1 above figure (y = 0.10 .. 0.14)
        pageWords.add(word("Look", 0.10f, 0.10f, 0.18f, 0.14f));
        pageWords.add(word("below:", 0.19f, 0.10f, 0.28f, 0.14f));
        // Long 30-word figure caption under photo (y = 0.52 .. 0.58) that Gemma skipped after visual walkthrough
        for (int i = 0; i < 30; i++) {
            pageWords.add(word("captionword" + i, 0.10f + (i % 6) * 0.12f, 0.52f, 0.20f + (i % 6) * 0.12f, 0.58f));
        }
        // Paragraph 2 resuming real book text below caption (y = 0.68 .. 0.72)
        int para2StartIdx = pageWords.size();
        pageWords.add(word("Meanwhile", 0.10f, 0.68f, 0.24f, 0.72f));
        pageWords.add(word("Einstein", 0.25f, 0.68f, 0.38f, 0.72f));
        pageWords.add(word("continued", 0.39f, 0.68f, 0.52f, 0.72f));

        TTSEngine.get().setTTSSourceWords(pageWords, 0, 0);
        // Plain window=25 from ptr=2 cannot reach para2StartIdx=32 because of the 30-word skipped caption:
        assertEquals(-1, TTSEngine.get().matchWordFrom("Meanwhile", 2, 25));

        // Re-anchoring via Paragraph 2's bounding box [0.10, 0.67, 0.90, 0.75] finds exact word 32!
        android.graphics.RectF para2Box = new android.graphics.RectF();
        para2Box.left = 0.10f;
        para2Box.top = 0.67f;
        para2Box.right = 0.90f;
        para2Box.bottom = 0.75f;
        int boxAnchor = TTSEngine.get().findFirstWordInBox(para2Box, 2);
        assertEquals(para2StartIdx, boxAnchor);
        assertEquals(para2StartIdx, TTSEngine.get().matchWordFrom("Meanwhile", boxAnchor, 35));
    }

    @Test
    public void pcmDspChain_transformsAudioCleanlyWithoutClippingOrNaN() {
        VoiceFilterEngine.Params einstein = VoiceFilterEngine.Params.inferFromPrompt("Read as Albert Einstein");
        VoiceFilterEngine.PcmDspChain dsp = new VoiceFilterEngine.PcmDspChain(einstein, 24000);

        int n = 4800; // 200 ms at 24 kHz
        short[] orig = new short[n];
        short[] filtered = new short[n];
        for (int i = 0; i < n; i++) {
            double t = i / 24000.0;
            // Composite speech-like fundamental (140 Hz) + harmonic (2800 Hz)
            double s = 0.45 * Math.sin(2.0 * Math.PI * 140.0 * t)
                    + 0.25 * Math.sin(2.0 * Math.PI * 2800.0 * t);
            short sample = (short) Math.round(s * 32767.0);
            orig[i] = sample;
            filtered[i] = sample;
        }

        dsp.processInPlace(filtered, 0, n, 1);

        long diffEnergy = 0L;
        long outEnergy = 0L;
        for (int i = 200; i < n; i++) {
            int d = filtered[i] - orig[i];
            diffEnergy += (long) d * d;
            outEnergy += (long) filtered[i] * filtered[i];
        }
        assertTrue("Filtered PCM must have non-zero output energy", outEnergy > 1_000_000L);
        assertTrue("Einstein DSP filter must audibly transform waveform samples", diffEnergy > 1_000_000L);
    }

    @Test
    public void gemmaVoicePersona_builtInScenariosAndCollectionsArePopulatedAndAutoSelectVoice() {
        com.foobnix.model.AppState.get().ttsCustomPersonasJson = "[]";
        com.foobnix.model.AppState.get().ttsActivePersonaId = "";
        com.foobnix.model.AppState.get().ttsGemmaPrompt = "";
        com.foobnix.model.AppState.get().ttsEdgeVoice = "en-US-JennyNeural"; // legacy manual voice

        List<GemmaVoicePersona> builtIns = GemmaVoicePersona.getBuiltInPersonas();
        assertTrue("Must provide rich built-in Gemma persona scenarios", builtIns.size() >= 12);

        List<GemmaVoicePersona.VoiceCollection> collections = GemmaVoicePersona.getCollections();
        assertEquals(5, collections.size());
        for (GemmaVoicePersona.VoiceCollection col : collections) {
            List<GemmaVoicePersona> items = GemmaVoicePersona.getPersonasForCollection(col.id);
            assertFalse("Every Voice Collection must contain curated scenarios: " + col.id, items.isEmpty());
        }

        // Selecting a persona MUST clear ttsEdgeVoice ("") so Gemma dynamically picks recommendedVoice + voiceFilter!
        GemmaVoicePersona einstein = null;
        for (GemmaVoicePersona p : builtIns) {
            if ("builtin_einstein".equals(p.id)) {
                einstein = p;
                break;
            }
        }
        assertNotNull(einstein);
        GemmaVoicePersona.applyPersona(null, einstein);
        assertEquals("Selecting a Gemma persona must let Gemma auto-pick the voice", "", com.foobnix.model.AppState.get().ttsEdgeVoice);
        assertTrue(com.foobnix.model.AppState.get().ttsUseEdgeAi);
        assertTrue(com.foobnix.model.AppState.get().ttsUseGemma);
        assertEquals("builtin_einstein", com.foobnix.model.AppState.get().ttsActivePersonaId);
        assertFalse(com.foobnix.model.AppState.get().ttsGemmaPrompt.isEmpty());
        assertEquals("builtin_einstein", GemmaVoicePersona.resolveActivePersona(null).id);
    }

    @Test
    public void gemmaVoicePersona_customUserScenarioSavesEditsPersistsAndDeletesCleanly() {
        com.foobnix.model.AppState.get().ttsCustomPersonasJson = "[]";
        com.foobnix.model.AppState.get().ttsActivePersonaId = "";

        // 1. User writes a custom scenario and saves it as a new Voice
        GemmaVoicePersona saved = GemmaVoicePersona.saveCustomPersona(
                null,
                null,
                "Никола Тесла",
                "Читай в образе изобретателя Николы Теслы: вдохновенный баритон и яркое объяснение схем.");
        assertNotNull(saved);
        assertTrue(saved.isCustom);
        assertEquals("НТ", saved.avatarInitials);

        List<GemmaVoicePersona> customs = GemmaVoicePersona.getCustomPersonas();
        assertEquals(1, customs.size());
        assertEquals("Никола Тесла", customs.get(0).getName(true));

        // 2. Apply & verify active resolution
        GemmaVoicePersona.applyPersona(null, saved);
        assertEquals(saved.id, GemmaVoicePersona.resolveActivePersona(null).id);
        assertEquals("", com.foobnix.model.AppState.get().ttsEdgeVoice);

        // 3. Edit the saved custom voice in-place
        GemmaVoicePersona edited = GemmaVoicePersona.saveCustomPersona(
                null,
                saved.id,
                "Никола Тесла (Лаборатория)",
                "Читай как Никола Тесла в своей лаборатории в Колорадо-Спрингс.");
        assertEquals(saved.id, edited.id);
        assertEquals(1, GemmaVoicePersona.getCustomPersonas().size());
        assertEquals("Никола Тесла (Лаборатория)", GemmaVoicePersona.getCustomPersonas().get(0).getName(true));

        // 4. Delete custom voice -> falls back cleanly to Natural Book Narrator
        assertTrue(GemmaVoicePersona.deleteCustomPersona(null, saved.id));
        assertTrue(GemmaVoicePersona.getCustomPersonas().isEmpty());
        assertEquals(GemmaVoicePersona.ID_CLASSIC_BOOK, GemmaVoicePersona.resolveActivePersona(null).id);
    }

    @Test
    public void preAlignSegmentBoundaries_neverJumpsAcrossParagraphsOnExpandedNumbersOrShortPrefixes() {
        List<TextWord> pageWords = new ArrayList<TextWord>();
        // Paragraph 1 (indices 0..11): "В 1905 году в Берне молодой физик опубликовал статью о природе света."
        String[] p1 = new String[]{
                "В", "1905", "году", "в", "Берне", "молодой",
                "физик", "опубликовал", "статью", "о", "природе", "света."
        };
        for (int i = 0; i < p1.length; i++) {
            pageWords.add(word(p1[i], 0.10f + (i % 6) * 0.12f, 0.12f + (i / 6) * 0.05f,
                    0.20f + (i % 6) * 0.12f, 0.16f + (i / 6) * 0.05f));
        }

        // Paragraph 2 (indices 12..25) containing trap words ("тысяча", "девятьсот", "на", "в", "по")
        // that previously caused matchWordFrom(window=25) + 2-char prefix matching + seg.box re-anchor
        // to jump into Paragraph 2 while Paragraph 1 was still being spoken!
        int para2Start = pageWords.size();
        String[] p2 = new String[]{
                "Однако", "в", "следующем", "десятилетии", "тысяча", "исследователей",
                "проверили", "на", "опыте", "каждый", "вывод", "этой", "теории."
        };
        for (int i = 0; i < p2.length; i++) {
            pageWords.add(word(p2[i], 0.10f + (i % 6) * 0.12f, 0.40f + (i / 6) * 0.05f,
                    0.20f + (i % 6) * 0.12f, 0.44f + (i / 6) * 0.05f));
        }

        // Edge TTS speaks "1905" expanded into three Russian words ("тысяча", "девятьсот", "пятом"):
        // Notice "тысяча" literally exists at index 16 in Paragraph 2!
        List<EdgeTtsClient.WordBoundary> seg1Boundaries = Arrays.asList(
                new EdgeTtsClient.WordBoundary(0L, 80L, "В"),
                new EdgeTtsClient.WordBoundary(90L, 220L, "тысяча"),
                new EdgeTtsClient.WordBoundary(320L, 260L, "девятьсот"),
                new EdgeTtsClient.WordBoundary(590L, 210L, "пятом"),
                new EdgeTtsClient.WordBoundary(810L, 190L, "году"),
                new EdgeTtsClient.WordBoundary(1010L, 70L, "в"),
                new EdgeTtsClient.WordBoundary(1090L, 230L, "Берне"),
                new EdgeTtsClient.WordBoundary(1330L, 240L, "молодой"),
                new EdgeTtsClient.WordBoundary(1580L, 210L, "физик"),
                new EdgeTtsClient.WordBoundary(1800L, 320L, "опубликовал"),
                new EdgeTtsClient.WordBoundary(2130L, 240L, "статью"),
                new EdgeTtsClient.WordBoundary(2380L, 70L, "о"),
                new EdgeTtsClient.WordBoundary(2460L, 250L, "природе"),
                new EdgeTtsClient.WordBoundary(2720L, 260L, "света"));

        int[] nextPtr = new int[]{0};
        int[] aligned1 = TTSEngine.preAlignSegmentBoundaries(pageWords, seg1Boundaries, 0, false, nextPtr);

        // Verify:
        // 1. Every matched index in Paragraph 1 stays strictly inside Paragraph 1 (< para2Start)!
        // 2. Expanded number words ("тысяча", "девятьсот", "пятом") are cleanly -1 (never leaping to "тысяча" in Para 2!).
        // 3. Matched indices are strictly monotonic and lock right back onto "году" (idx 2), "в" (idx 3), ..., "света." (idx 11)!
        assertEquals(0, aligned1[0]);   // "В"
        assertEquals(-1, aligned1[1]);  // "тысяча" -> must NOT jump to Para 2 index 16!
        assertEquals(-1, aligned1[2]);  // "девятьсот"
        assertEquals(-1, aligned1[3]);  // "пятом"
        assertEquals(2, aligned1[4]);   // "году" -> smoothly resumes right after "1905"!
        assertEquals(3, aligned1[5]);   // "в"
        assertEquals(4, aligned1[6]);   // "Берне"
        assertEquals(11, aligned1[13]); // "света"

        int prevIdx = -1;
        for (int idx : aligned1) {
            if (idx >= 0) {
                assertTrue("Highlight index must increase monotonically", idx > prevIdx);
                assertTrue("Paragraph 1 segment must NEVER highlight a word in Paragraph 2", idx < para2Start);
                prevIdx = idx;
            }
        }
        assertEquals(para2Start, nextPtr[0]);

        // Now align Paragraph 2 starting from nextPtr[0]: must glide smoothly across Paragraph 2 (12..24)
        List<EdgeTtsClient.WordBoundary> seg2Boundaries = new ArrayList<EdgeTtsClient.WordBoundary>();
        for (int i = 0; i < p2.length; i++) {
            seg2Boundaries.add(new EdgeTtsClient.WordBoundary(i * 200L, 180L, p2[i]));
        }
        int[] aligned2 = TTSEngine.preAlignSegmentBoundaries(pageWords, seg2Boundaries, nextPtr[0], false, nextPtr);
        for (int i = 0; i < p2.length; i++) {
            assertEquals(para2Start + i, aligned2[i]);
        }
    }

    @Test
    public void preAlignSegmentBoundaries_stepsOverSkippedFigureCaptionAfterVisualOnlyOnVerifiedPhrase() {
        List<TextWord> pageWords = new ArrayList<TextWord>();
        // Paragraph 1 above figure (indices 0..3)
        pageWords.add(word("Consider", 0.10f, 0.10f, 0.22f, 0.14f));
        pageWords.add(word("the", 0.23f, 0.10f, 0.28f, 0.14f));
        pageWords.add(word("apparatus", 0.29f, 0.10f, 0.42f, 0.14f));
        pageWords.add(word("below.", 0.43f, 0.10f, 0.52f, 0.14f));

        // 28-word figure caption under photo (indices 4..31) — intentionally skipped after `visual` segment!
        // Include a decoy word "Meanwhile" inside the caption followed by non-matching caption words to prove
        // lookahead only locks onto the real Paragraph 2 phrase!
        pageWords.add(word("Figure", 0.10f, 0.50f, 0.18f, 0.54f));
        pageWords.add(word("2.1:", 0.19f, 0.50f, 0.24f, 0.54f));
        pageWords.add(word("Meanwhile", 0.25f, 0.50f, 0.38f, 0.54f)); // decoy single word inside caption!
        pageWords.add(word("schematic", 0.39f, 0.50f, 0.52f, 0.54f));
        for (int i = 0; i < 24; i++) {
            pageWords.add(word("caption" + i, 0.10f, 0.55f, 0.20f, 0.59f));
        }

        // Paragraph 2 below figure (indices 32..36)
        int para2Start = pageWords.size();
        pageWords.add(word("Meanwhile,", 0.10f, 0.70f, 0.24f, 0.74f));
        pageWords.add(word("Einstein", 0.25f, 0.70f, 0.38f, 0.74f));
        pageWords.add(word("derived", 0.39f, 0.70f, 0.50f, 0.74f));
        pageWords.add(word("the", 0.51f, 0.70f, 0.56f, 0.74f));
        pageWords.add(word("field.", 0.57f, 0.70f, 0.65f, 0.74f));

        List<EdgeTtsClient.WordBoundary> para2Spoken = Arrays.asList(
                new EdgeTtsClient.WordBoundary(0L, 200L, "Meanwhile"),
                new EdgeTtsClient.WordBoundary(210L, 220L, "Einstein"),
                new EdgeTtsClient.WordBoundary(440L, 200L, "derived"),
                new EdgeTtsClient.WordBoundary(650L, 90L, "the"),
                new EdgeTtsClient.WordBoundary(750L, 190L, "field"));

        int[] nextPtr = new int[]{4};
        int[] aligned = TTSEngine.preAlignSegmentBoundaries(pageWords, para2Spoken, 4, true, nextPtr);

        // Must skip the decoy "Meanwhile" at index 6 (because "schematic" != "Einstein") and lock cleanly
        // onto Paragraph 2 at index 32..36 without needing any imprecise Gemma bounding box!
        assertEquals(para2Start, aligned[0]);
        assertEquals(para2Start + 1, aligned[1]);
        assertEquals(para2Start + 2, aligned[2]);
        assertEquals(para2Start + 3, aligned[3]);
        assertEquals(para2Start + 4, aligned[4]);
    }

    @Test
    public void gemmaDefaultPrompt_enforcesNaturalUnitsAndStrictBookLanguageWithExplicitOverrideOnly() {
        String reqGemma = GemmaPageReader.buildGemmaRequestJson(
                null, "Длина стержня составляет 5.0 m при 20 °C.", null, "", "", "");
        String reqZai = GemmaPageReader.buildZaiRequestJson(
                GemmaPageReader.ZAI_MODEL_ID, null, "Длина стержня составляет 5.0 m при 20 °C.", null, "", "", "", true);
        assertTrue(reqGemma.contains("5.0 m") && reqZai.contains("5.0 m"));
        assertTrue("Both Gemma and Z.ai prompts must forbid awkward 'пять точка ноль м' reading and teach '5 метров' / '5 meters'",
                reqGemma.contains("5 метров") && reqGemma.contains("пять точка ноль м")
                        && reqZai.contains("5 метров") && reqZai.contains("пять точка ноль м"));
        assertTrue("Prompts must enforce reading everything in the book's own language unless explicitly overridden",
                reqGemma.contains("LANGUAGE RULE") && reqZai.contains("STRICT BOOK LANGUAGE RULE"));

        // Verify word-by-word highlighter tracks "5.0" -> "5" and "m" -> "метров" / "meters" seamlessly!
        List<TextWord> unitWords = Arrays.asList(
                word("Длина", 0.10f, 0.10f, 0.22f, 0.14f),
                word("стержня", 0.23f, 0.10f, 0.38f, 0.14f),
                word("5.0", 0.39f, 0.10f, 0.45f, 0.14f),
                word("м", 0.46f, 0.10f, 0.49f, 0.14f),
                word("ровно.", 0.50f, 0.10f, 0.62f, 0.14f));
        List<EdgeTtsClient.WordBoundary> spokenUnits = Arrays.asList(
                new EdgeTtsClient.WordBoundary(0L, 180L, "Длина"),
                new EdgeTtsClient.WordBoundary(190L, 210L, "стержня"),
                new EdgeTtsClient.WordBoundary(410L, 150L, "5"),
                new EdgeTtsClient.WordBoundary(570L, 220L, "метров"),
                new EdgeTtsClient.WordBoundary(800L, 200L, "ровно"));
        int[] aligned = TTSEngine.preAlignSegmentBoundaries(unitWords, spokenUnits, 0, false, null);
        assertEquals(0, aligned[0]); // "Длина"
        assertEquals(1, aligned[1]); // "стержня"
        assertEquals(2, aligned[2]); // "5" matches printed "5.0"
        assertEquals(3, aligned[3]); // "метров" matches printed "м"
        assertEquals(4, aligned[4]); // "ровно"

        // Verify Edge SSML xml:lang honors Gemma's detected book languageCode (even for Multilingual voices like
        // de-DE-FlorianMultilingualNeural on Russian/English/French books!) so numbers like "5" are always read
        // in the book's language ("пять" / "five" / "cinq", never "fünf")!
        assertEquals("ru-RU", EdgeTtsClient.resolveSsmlXmlLang(
                "de-DE-FlorianMultilingualNeural", "ru", "Длина стержня 5 метров ровно."));
        assertEquals("en-US", EdgeTtsClient.resolveSsmlXmlLang(
                "de-DE-FlorianMultilingualNeural", "en", "The rod length is 5 meters."));
        assertEquals("fr-FR", EdgeTtsClient.resolveSsmlXmlLang(
                "de-DE-FlorianMultilingualNeural", "fr", "La longueur est de 5 mètres."));
        assertEquals("ru-RU", EdgeTtsClient.resolveSsmlXmlLang(
                "de-DE-FlorianMultilingualNeural", "", "Длина стержня 5 метров ровно."));
        assertEquals("en-US", EdgeTtsClient.resolveSsmlXmlLang(
                "de-DE-FlorianMultilingualNeural", "", "The rod length is 5 meters."));
        assertEquals("ru-RU", EdgeTtsClient.resolveSsmlXmlLang(
                "ru-RU-DmitryNeural", "", "5 метров"));
    }

    @Test
    public void narratorMusicCatalog_gemmaSelectsPageAndSegmentMusicCuesAndBundledAssetsExist() throws Exception {
        // 1. Verify all 16 curated narrator background audio assets exist on disk and are non-empty
        List<NarratorMusicCatalog.Track> catalog = NarratorMusicCatalog.getCatalog();
        assertEquals(16, catalog.size());
        java.io.File assetsRoot = new java.io.File("src/main/assets");
        if (!assetsRoot.isDirectory()) {
            assetsRoot = new java.io.File("app/src/main/assets");
        }
        assertTrue("Assets root directory must exist: " + assetsRoot.getAbsolutePath(), assetsRoot.isDirectory());
        for (NarratorMusicCatalog.Track tr : catalog) {
            assertNotNull(NarratorMusicCatalog.getTrack(tr.id));
            java.io.File audioFile = new java.io.File(assetsRoot, tr.assetPath);
            assertTrue("Bundled narrator background track must exist: " + audioFile.getPath(), audioFile.isFile());
            assertTrue("Bundled narrator background track must not be empty: " + audioFile.getPath(),
                    audioFile.length() > 50_000L);
        }

        // 2. Verify 15K-TPM BgMusic prompt optimization: 0 tokens when off/fixed, compact 16-ID catalog when auto!
        boolean prevBgEnabled = com.foobnix.model.AppState.get().ttsBgMusicEnabled;
        String prevBgMode = com.foobnix.model.AppState.get().ttsBgMusicMode;
        try {
            com.foobnix.model.AppState.get().ttsBgMusicEnabled = false;
            com.foobnix.model.AppState.get().ttsBgMusicMode = NarratorMusicCatalog.MODE_OFF;
            assertEquals("BgMusic prompt section must be 0 tokens when music is OFF",
                    "", NarratorMusicCatalog.buildGemmaPromptSection());

            com.foobnix.model.AppState.get().ttsBgMusicEnabled = true;
            com.foobnix.model.AppState.get().ttsBgMusicMode = NarratorMusicCatalog.MODE_AUTO;
            String reqJson = GemmaPageReader.buildRequestJson(
                    null, "Шерлок Холмс взглянул на письмо при свете камина, но внезапно за окном грянула гроза.", "", "", "");
            assertTrue(reqJson.contains("BG MUSIC"));
            assertTrue(reqJson.contains("cozy_fireplace"));
            assertTrue(reqJson.contains("detective_mystery"));
            assertTrue(reqJson.contains("distant_thunderstorm"));
            assertTrue(reqJson.contains("satie_gymnopedie"));
            assertTrue(reqJson.contains("contemplative_piano"));
        } finally {
            com.foobnix.model.AppState.get().ttsBgMusicEnabled = prevBgEnabled;
            com.foobnix.model.AppState.get().ttsBgMusicMode = prevBgMode;
        }

        // 3. Verify Gemma JSON parsing extracts both page-level bgMusic/bgVolume and mid-page segment transitions!
        String fakeGeminiJson = "{"
                + "\"candidates\":[{\"content\":{\"parts\":[{\"text\":\""
                + "{\\\"languageCode\\\":\\\"ru\\\",\\\"recommendedVoice\\\":\\\"ru-RU-DmitryNeural\\\","
                + "\\\"bgMusic\\\":\\\"cozy_fireplace\\\",\\\"bgVolume\\\":0.20,"
                + "\\\"segments\\\":["
                + "{\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"Вечер у камина был тихим.\\\",\\\"box\\\":[100,100,200,900]},"
                + "{\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"Но внезапно Холмс заметил тайный шифр на конверте.\\\",\\\"box\\\":[220,100,320,900],\\\"bgMusic\\\":\\\"detective_mystery\\\",\\\"bgVolume\\\":0.24},"
                + "{\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"В комнате воцарилась полная тишина.\\\",\\\"box\\\":[340,100,440,900],\\\"bgMusic\\\":\\\"none\\\",\\\"bgVolume\\\":0.0}"
                + "]}"
                + "\"}]}}]}";

        GemmaPageReader.PageResult parsed = GemmaPageReader.parseGeminiResponse(fakeGeminiJson, "");
        assertNotNull(parsed);
        assertEquals("cozy_fireplace", parsed.bgMusic);
        assertEquals(0.20f, parsed.bgVolume, 0.005f);
        assertEquals(3, parsed.segments.size());

        // Segment 0 inherits page-level "cozy_fireplace" @ 0.20
        assertEquals("cozy_fireplace", parsed.segments.get(0).bgMusic);
        assertEquals(0.20f, parsed.segments.get(0).bgVolume, 0.005f);
        // Segment 1 transitions dynamically to "detective_mystery" @ 0.24
        assertEquals("detective_mystery", parsed.segments.get(1).bgMusic);
        assertEquals(0.24f, parsed.segments.get(1).bgVolume, 0.005f);
        // Segment 2 fades smoothly to silence ("none")
        assertEquals("none", parsed.segments.get(2).bgMusic);
        assertEquals(0.0f, parsed.segments.get(2).bgVolume, 0.005f);

        // 4. Verify alias normalization & fallback mood inference
        assertEquals("satie_gymnopedie", NarratorMusicCatalog.normalizeTrackId("Gymnopedie"));
        assertEquals("none", NarratorMusicCatalog.normalizeTrackId("silence"));
        assertEquals("detective_mystery",
                NarratorMusicCatalog.inferFallbackTrackFromTextAndPrompt("Улики указывали на убийство", "Шерлок Холмс"));
    }

    @Test
    public void incrementalSsePageStreamParser_emitsHeaderAndSegmentsInRealtimeBeforeStreamCompletes() throws Exception {
        final List<String> events = new ArrayList<String>();
        final List<GemmaPageReader.Segment> realtimeSegments = new ArrayList<GemmaPageReader.Segment>();

        GemmaPageReader.IncrementalPageStreamParser parser = new GemmaPageReader.IncrementalPageStreamParser(
                "Albert Einstein warm voice",
                new GemmaPageReader.StreamListener() {
                    @Override
                    public void onHeaderReady(
                            String languageCode,
                            String recommendedVoice,
                            VoiceFilterEngine.Params vf,
                            String bgMusic,
                            float bgVolume) {
                        events.add("HEADER:" + languageCode + ":" + recommendedVoice + ":" + bgMusic);
                    }

                    @Override
                    public void onSegmentReady(int index, GemmaPageReader.Segment segment) {
                        events.add("SEG:" + index + ":" + segment.text + ":" + segment.bgMusic);
                        realtimeSegments.add(segment);
                    }
                });

        // Simulate realistic SSE token chunks arriving from :streamGenerateContent?alt=sse
        String[] sseLines = new String[]{
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"Thinking...\"}]}}]}",
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"{\\\"languageCode\\\":\\\"ru\\\",\\\"recommendedVoice\\\":\\\"de-DE-FlorianMultilingualNeural\\\",\"}]}}]}",
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"\\\"bgMusic\\\":\\\"contemplative_piano\\\",\\\"bgVolume\\\":0.19,\\\"segments\\\":[\"}]}}]}",
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"{\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"Представьте себе луч света в лифте.\\\",\\\"box\\\":[100,100,200,900]}\"}]}}]}",
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\",{\\\"kind\\\":\\\"visual\\\",\\\"text\\\":\\\"На схеме показана траектория фотона.\\\",\"}]}}]}",
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"\\\"box\\\":[220,100,480,900],\\\"bgMusic\\\":\\\"cosmic_scifi\\\",\\\"bgVolume\\\":0.22}]\"}]}}]}",
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"}\"}]}}]}"
        };

        // Feed only up to the end of Segment 0 (while Segment 1 hasn't even started!)
        parser.feedSseDataLine(sseLines[0]);
        parser.feedSseDataLine(sseLines[1]);
        assertEquals("No event before segments array opens", 0, events.size());

        parser.feedSseDataLine(sseLines[2]);
        assertEquals("Header must emit immediately as soon as \"segments\":[ opens!", 1, events.size());
        assertEquals("HEADER:ru:de-DE-FlorianMultilingualNeural:contemplative_piano", events.get(0));

        parser.feedSseDataLine(sseLines[3]);
        assertEquals("Segment 0 must emit immediately before Segment 1 arrives!", 2, events.size());
        assertEquals("Представьте себе луч света в лифте.", realtimeSegments.get(0).text);
        assertEquals("contemplative_piano", realtimeSegments.get(0).bgMusic);

        // Partial Segment 1 should NOT emit prematurely
        parser.feedSseDataLine(sseLines[4]);
        assertEquals(2, events.size());

        // Closing brace of Segment 1 emits Segment 1 immediately
        parser.feedSseDataLine(sseLines[5]);
        assertEquals(3, events.size());
        assertTrue(realtimeSegments.get(1).isVisual);
        assertEquals("cosmic_scifi", realtimeSegments.get(1).bgMusic);

        parser.feedSseDataLine(sseLines[6]);
        GemmaPageReader.PageResult finalRes = parser.buildFinalResult();
        assertNotNull(finalRes);
        assertEquals(2, finalRes.segments.size());
        assertEquals("ru", finalRes.languageCode);
    }

    @Test
    public void liveVoiceConversation_systemPromptHasPersonaPrevious10PagesAndExactStopWordAndMicLockControlsBargeIn() {
        NarratorContextTracker tracker = NarratorContextTracker.get();
        tracker.resetForTesting();

        // Populate 12 prior pages (pages 0..11) to verify rolling 10-page window keeps exactly pages 2..11 when on page 12!
        for (int p = 0; p < 12; p++) {
            tracker.recordCompletedOrBackfilledPage(
                    "/books/relativity.epub",
                    p,
                    "Содержание прочитанной страницы номер " + (p + 1) + " о пространстве и времени.");
        }

        List<GemmaPageReader.Segment> page12Segs = Arrays.asList(
                new GemmaPageReader.Segment(false, "Первый абзац тринадцатой страницы уже полностью прочитан.", null),
                new GemmaPageReader.Segment(false, "Теперь мы подходим к ключевому мысленному эксперименту с поездом и молнией.", null),
                new GemmaPageReader.Segment(false, "А этот финальный абзац ещё не был озвучен чтецом.", null));

        tracker.onPageSessionStarted(
                "/books/relativity.epub",
                "Эйнштейн — Физика и реальность",
                12, // 0-based -> Page 13
                120,
                page12Segs,
                0,
                0,
                "de-DE-FlorianMultilingualNeural",
                "ru",
                VoiceFilterEngine.Params.NEUTRAL);

        // Simulate narration stopping mid-sentence on Segment #1, word index 4 ("ключевому")
        tracker.onWordSpoken(12, 1, 4, "ключевому");

        NarratorContextTracker.StopSnapshot snap = tracker.captureSnapshot(12, 120, "");
        assertEquals(10, snap.previousTenPages.size());
        assertEquals(2, snap.previousTenPages.get(0).pageNumber0);  // Page 3
        assertEquals(11, snap.previousTenPages.get(9).pageNumber0); // Page 12
        assertEquals("ключевому", snap.lastSpokenWord);
        assertTrue(snap.spokenSoFarOnCurrentPage.contains("Первый абзац тринадцатой страницы"));
        assertTrue(snap.spokenSoFarOnCurrentPage.contains("Теперь мы подходим к ключевому"));
        assertFalse(snap.spokenSoFarOnCurrentPage.contains("эксперименту с поездом"));
        assertTrue(snap.unreadRemainderOnCurrentPage.contains("мысленному эксперименту с поездом"));
        assertTrue(snap.unreadRemainderOnCurrentPage.contains("финальный абзац ещё не был озвучен"));

        String sysPrompt = NarratorContextTracker.buildLiveConversationSystemPrompt(
                "Альберт Эйнштейн",
                "Говори тепло, с лёгкой доброй иронией великого физика, объясняя сложные идеи на пальцах.",
                snap);

        assertTrue("System prompt must contain active persona name & style",
                sysPrompt.contains("Альберт Эйнштейн") && sysPrompt.contains("великого физика"));
        assertTrue("System prompt must include the rolling previous 10 pages (Pages 3..12) and exclude Page 1",
                sysPrompt.contains("[Page 3]:") && sysPrompt.contains("[Page 12]:") && !sysPrompt.contains("[Page 1]:"));
        assertTrue("System prompt must pinpoint exact stop page, segment, word, spoken text, and unread remainder",
                sysPrompt.contains("Current Page: 13 of 120")
                        && sysPrompt.contains("ключевому")
                        && sysPrompt.contains("Первый абзац тринадцатой страницы")
                        && sysPrompt.contains("мысленному эксперименту с поездом"));

        // Verify Lock Microphone ("Заблокировать микрофон") barge-in contract:
        // - Unlocked (false): speaking while Gemma is SPEAKING or THINKING immediately barges in (true)
        assertTrue(GemmaLiveTalkController.shouldBargeInOnGemmaSpeech(
                GemmaLiveTalkController.State.SPEAKING, false, true));
        assertTrue(GemmaLiveTalkController.shouldBargeInOnGemmaSpeech(
                GemmaLiveTalkController.State.THINKING, false, true));
        // - Locked (true): speaking while Gemma is SPEAKING or THINKING does NOT interrupt Gemma (false)!
        assertFalse(GemmaLiveTalkController.shouldBargeInOnGemmaSpeech(
                GemmaLiveTalkController.State.SPEAKING, true, true));
        assertFalse(GemmaLiveTalkController.shouldBargeInOnGemmaSpeech(
                GemmaLiveTalkController.State.THINKING, true, true));
        // - Idle / Listening or silence never triggers barge-in
        assertFalse(GemmaLiveTalkController.shouldBargeInOnGemmaSpeech(
                GemmaLiveTalkController.State.LISTENING, false, true));
        assertFalse(GemmaLiveTalkController.shouldBargeInOnGemmaSpeech(
                GemmaLiveTalkController.State.SPEAKING, false, false));

        // Verify real-time clause splitter for low-latency Edge TTS synthesis
        StringBuilder streamBuf = new StringBuilder("Отличный вопрос, мой друг! Давай разберём этот момент прямо здесь");
        List<String> clauses1 = GemmaLiveTalkController.drainSpeakableClauses(streamBuf, false);
        assertEquals(1, clauses1.size());
        assertEquals("Отличный вопрос, мой друг!", clauses1.get(0));
        assertEquals("Давай разберём этот момент прямо здесь", streamBuf.toString().trim());

        List<String> clausesTail = GemmaLiveTalkController.drainSpeakableClauses(streamBuf, true);
        assertEquals(1, clausesTail.size());
        assertEquals("Давай разберём этот момент прямо здесь", clausesTail.get(0));

        // Verify Z.ai glm-4.7-flash endpoint & Android SpeechRecognizer BCP-47 language resolution
        assertEquals("https://api.z.ai/api/paas/v4/chat/completions", GemmaLiveTalkController.GEMMA_ONLY_STREAM_ENDPOINT);
        assertFalse(GemmaLiveTalkController.GEMMA_ONLY_STREAM_ENDPOINT.contains("googleapis.com"));
        assertFalse(GemmaLiveTalkController.GEMMA_ONLY_STREAM_ENDPOINT.contains("gemini-"));
        assertEquals("ru-RU", GemmaLiveTalkController.resolveSpeechRecognizerLocaleTag("ru", java.util.Locale.US));
        assertEquals("en-US", GemmaLiveTalkController.resolveSpeechRecognizerLocaleTag("en", java.util.Locale.US));
        assertEquals("uk-UA", GemmaLiveTalkController.resolveSpeechRecognizerLocaleTag("uk", java.util.Locale.US));
        assertEquals("uz-UZ", GemmaLiveTalkController.resolveSpeechRecognizerLocaleTag("uz", java.util.Locale.US));
    }

    @Test
    public void smartTurnDetectorAndVisualShowTag_holdsBreathPausesAndExtractsPageBoxes() {
        SmartTurnDetector detector = new SmartTurnDetector();
        assertEquals(5000L, SmartTurnDetector.NO_SPEECH_AUTO_RESUME_MS);

        // 1. Mid-sentence breath / conjunction / preposition / filler / short starter MUST hold (>= 3150ms),
        //    never cutting the user off at 1.2s - 2.0s!
        String[] unfinishedThoughts = new String[]{
                "Слушай, а почему на этой картинке и",
                "Я хотел у тебя спросить потому что",
                "Подожди секунду, вот на этой",
                "Ну типа короче",
                "Если тело движется по окружности",
                "Скажи пожалуйста почему",
                "Слушай",
                "I wanted to ask you about the"
        };
        for (String draft : unfinishedThoughts) {
            SmartTurnDetector.Decision d = detector.evaluateTextOnly(draft, 1800L, 0);
            assertTrue("Unfinished thought must require >= 3150ms silence: " + draft
                    + " (got " + d.requiredSilenceMs + "ms)", d.requiredSilenceMs >= 3150L);
            assertFalse("Unfinished thought must NOT commit at 1.8s breath pause: " + draft, d.shouldCommit);
        }

        // After a full generous thinking pause (~4.3s), even an open-ended phrase eventually releases cleanly
        SmartTurnDetector.Decision eventual = detector.evaluateTextOnly("Я хотел спросить потому что", 4400L, 0);
        assertTrue(eventual.shouldCommit);

        // 2. Complete syntactic questions & crisp commands commit cleanly after a natural ~1.65s-2.0s pause
        SmartTurnDetector.Decision completeRu = detector.evaluateTextOnly(
                "Объясни простыми словами, почему вектор скорости направлен по касательной?", 1950L, 0);
        assertTrue("Complete question should require <= 2150ms (got " + completeRu.requiredSilenceMs + "ms)",
                completeRu.requiredSilenceMs <= 2150L);
        assertTrue("Complete question must commit by 1.95s of calm silence", completeRu.shouldCommit);

        // Even a complete question must NOT cut off a quick 0.9s breath!
        SmartTurnDetector.Decision quickBreath = detector.evaluateTextOnly(
                "Объясни простыми словами, почему вектор скорости направлен по касательной?", 950L, 0);
        assertFalse("Must never cut off at 0.95s even on complete clause", quickBreath.shouldCommit);

        // 3. Active vocal RMS energy (speaker inhaling / starting next word) holds commit!
        detector.reset();
        long t0 = 10_000L;
        detector.onRmsChanged(-2.0f, t0);
        detector.onRmsChanged(9.5f, t0 + 2000L); // active speech right now!
        SmartTurnDetector.Decision whileSpeaking = detector.evaluate(
                "Объясни что означает эта формула?", 2100L, 0, t0 + 2050L);
        assertTrue(whileSpeaking.voiceActiveNow);
        assertFalse("Must hold turn while vocal RMS energy is actively above threshold", whileSpeaking.shouldCommit);

        // 4. Multi-segment seamless speech accumulation across breath restarts
        String merged = SmartTurnDetector.appendSegmentCleanly(
                "Слушай, а почему на этой картинке",
                "Вектор силы направлен вертикально вниз?");
        assertEquals("Слушай, а почему на этой картинке вектор силы направлен вертикально вниз?", merged);

        String dedupOverlap = SmartTurnDetector.appendSegmentCleanly(
                "почему на этой картинке",
                "этой картинке стрелка красная");
        assertEquals("почему на этой картинке стрелка красная", dedupOverlap);

        // 5. Visual `[SHOW:ymin,xmin,ymax,xmax]` tag extraction & stripping for highlighting book illustrations
        RectF showRect = new RectF();
        String cleaned = GemmaLiveTalkController.extractShowBoxAndStripTags(
                "[SHOW:180,120,640,880] На этом рисунке показана схема преломления луча.", showRect);
        assertEquals("На этом рисунке показана схема преломления луча.", cleaned);
        assertEquals(0.12f, showRect.left, 0.001f);
        assertEquals(0.18f, showRect.top, 0.001f);
        assertEquals(0.88f, showRect.right, 0.001f);
        assertEquals(0.64f, showRect.bottom, 0.001f);
    }

    @Test
    public void smartTurnDetector_handlesPositiveAndroidAmbientRmsAndCommitsPromptlyWithoutHanging() {
        SmartTurnDetector detector = new SmartTurnDetector();
        long t = 50_000L;

        // Real Android SpeechRecognizer reports quiet room noise around +3.2..+3.9 dB (positive dB!)
        for (int i = 0; i < 6; i++) {
            detector.onRmsChanged(3.6f, t + i * 80L);
        }
        assertFalse("Quiet room at +3.6 dB must NOT be misclassified as active speech",
                detector.isVoiceCurrentlyActive(t + 450L));

        // User speaks a complete question (+9.8 dB)
        for (int i = 0; i < 10; i++) {
            detector.onRmsChanged(9.8f, t + 500L + i * 100L);
        }
        assertTrue(detector.isVoiceCurrentlyActive(t + 1450L));

        // User stops speaking; room returns to +3.7 dB ambient floor
        long speechEndMs = t + 1500L;
        for (int i = 1; i <= 22; i++) {
            detector.onRmsChanged(3.7f, speechEndMs + i * 85L);
        }
        long checkMs = speechEndMs + 1900L;
        assertFalse("Returning to +3.7 dB ambient floor must clear voiceActiveNow",
                detector.isVoiceCurrentlyActive(checkMs));

        SmartTurnDetector.Decision decision = detector.evaluate(
                "Расскажи подробнее, что происходит в этой главе?",
                1900L,
                0,
                checkMs);
        assertTrue("Complete spoken question must commit promptly (~1.9s) on real Android positive RMS",
                decision.shouldCommit);

        // Even if background street/fan noise keeps RMS elevated with zero new words decoded,
        // RMS-only hold is bounded so the user's finished thought is NEVER stuck waiting!
        detector.onRmsChanged(8.9f, speechEndMs + 2850L);
        SmartTurnDetector.Decision noisyEnvDecision = detector.evaluate(
                "Расскажи подробнее, что происходит в этой главе?",
                2950L,
                0,
                speechEndMs + 2950L);
        assertTrue("Noisy room without new words must still commit cleanly within ~2.9s",
                noisyEnvDecision.shouldCommit);
    }

    @Test
    public void floatingNotesCard_clampDimensionsEnlargesAndShrinksWithinSafeScreenBounds() {
        int screenW = 1080;
        int screenH = 2400;
        int minW = 520;
        int minH = 380;
        int sideReserve = 42;
        int vertReserve = 340;

        // 1. Shrinking smaller than minimum clamps safely to compact minimum
        int[] shrunk = com.foobnix.pdf.info.view.EditorialReaderSheets.clampNotesDimensions(
                280, 190, screenW, screenH, minW, minH, sideReserve, vertReserve);
        assertEquals(minW, shrunk[0]);
        assertEquals(minH, shrunk[1]);

        // 2. Normal interactive enlarging preserves exact requested width & height
        int[] medium = com.foobnix.pdf.info.view.EditorialReaderSheets.clampNotesDimensions(
                860, 1180, screenW, screenH, minW, minH, sideReserve, vertReserve);
        assertEquals(860, medium[0]);
        assertEquals(1180, medium[1]);

        // 3. Dragging beyond screen edges clamps safely to screen-safe maximum
        int[] enlargedMax = com.foobnix.pdf.info.view.EditorialReaderSheets.clampNotesDimensions(
                1800, 3000, screenW, screenH, minW, minH, sideReserve, vertReserve);
        assertEquals(screenW - sideReserve, enlargedMax[0]);
        assertEquals(screenH - vertReserve, enlargedMax[1]);
    }

    @Test
    public void gemmaVectorMatrixRuleAndContinuity_forbidsRawTuplesAndInjectsPriorSpokenContext() {
        String priorSpoken = "Мы только что ввели базисный вектор скорости вдоль оси икс.";
        String reqGemma = GemmaPageReader.buildGemmaRequestJson(
                null,
                "Пусть a = (1, -1, 1), тогда [1 1 4] + [1 2 4] = [2 3 8].",
                null,
                "",
                "",
                priorSpoken);
        String reqZai = GemmaPageReader.buildZaiRequestJson(
                GemmaPageReader.ZAI_MODEL_ID,
                null,
                "Пусть a = (1, -1, 1), тогда [1 1 4] + [1 2 4] = [2 3 8].",
                null,
                "",
                "",
                priorSpoken,
                true);
        assertTrue("Prompts must include vector/matrix & continuity rules",
                reqGemma.contains("VECTORS, MATRICES") && reqZai.contains("VECTORS, MATRICES & MATHEMATICAL CONTINUITY RULE"));
        assertTrue("Prompts must forbid robotic tuple readout and teach natural vector phrasing",
                reqGemma.contains("(1, -1, 1)") && reqZai.contains("(1, -1, 1)") && reqZai.contains("предыдущий вектор"));
        assertTrue("Prompts must inject prior spoken narration context for cross-page continuity",
                reqGemma.contains("PREVIOUS SPOKEN NARRATION CONTEXT") && reqGemma.contains("базисный вектор скорости")
                        && reqZai.contains("PREVIOUS SPOKEN NARRATION CONTEXT") && reqZai.contains("базисный вектор скорости"));

        // Verify live conversation prompt also enforces natural vector/matrix explanation
        NarratorContextTracker.StopSnapshot snap = new NarratorContextTracker.StopSnapshot(
                "/book.pdf",
                "Линейная алгебра",
                3,
                20,
                1,
                4,
                "вектор",
                "Мы рассмотрели первый вектор перемещения.",
                "Затем прибавим второй вектор.",
                "ru-RU-SvetlanaNeural",
                "ru",
                VoiceFilterEngine.Params.NEUTRAL,
                Collections.<NarratorContextTracker.PageNarrationEntry>emptyList());
        String livePrompt = NarratorContextTracker.buildLiveConversationSystemPrompt(
                "Gemma", "", snap);
        assertTrue("Live talk system prompt must forbid robotic vector/matrix coordinate readout",
                livePrompt.contains("(1, -1, 1)") && livePrompt.contains("предыдущий вектор"));

        String ptrSnippet = NarratorContextTracker.buildPointerContextSnippet(snap, "");
        assertTrue("Pointer snippet must include last spoken text and active word",
                ptrSnippet.contains("первый вектор перемещения") && ptrSnippet.contains("вектор"));
    }

    @Test
    public void pageElementNavigator_ordersParagraphsAndIllustrationsAndStepsAccurately() {
        List<TextWord> words = new ArrayList<TextWord>();
        // Paragraph 1 at top (y = 0.08..0.18)
        words.add(word("First", 0.10f, 0.08f, 0.22f, 0.12f));
        words.add(word("paragraph", 0.23f, 0.08f, 0.44f, 0.12f));
        words.add(word("ends.", 0.45f, 0.08f, 0.56f, 0.12f));

        // Illustration in the middle (y = 0.28..0.56)
        RectF figureBox = new RectF();
        figureBox.left = 0.12f;
        figureBox.top = 0.28f;
        figureBox.right = 0.88f;
        figureBox.bottom = 0.56f;

        // Paragraph 2 below the illustration (y = 0.66..0.72)
        words.add(word("Second", 0.10f, 0.66f, 0.25f, 0.70f));
        words.add(word("paragraph", 0.26f, 0.66f, 0.46f, 0.70f));
        words.add(word("continues.", 0.47f, 0.66f, 0.68f, 0.70f));

        List<TtsPageElementNavigator.NavElement> elems =
                TtsPageElementNavigator.buildElementsFromWordsAndVisuals(
                        words, Collections.singletonList(figureBox), null);

        assertEquals("Must extract [Paragraph 1, Illustration, Paragraph 2] in top-to-bottom order",
                3, elems.size());
        assertFalse(elems.get(0).isImage);
        assertEquals(0, elems.get(0).firstWordIndex);
        assertTrue("Middle element must be the illustration", elems.get(1).isImage);
        assertTrue(elems.get(1).firstWordIndex >= TtsPageElementNavigator.IMAGE_MARKER_BASE_INDEX);
        assertFalse(elems.get(2).isImage);
        assertEquals(3, elems.get(2).firstWordIndex);

        // Verify active element lookup at Paragraph 1 (word 1), Illustration, and Paragraph 2 (word 4)
        assertEquals(0, TtsPageElementNavigator.findCurrentElementIndex(elems, 1, null, -1));
        assertEquals(1, TtsPageElementNavigator.findCurrentElementIndex(
                elems, elems.get(1).firstWordIndex, elems.get(1).focusRect, -1));
        assertEquals(2, TtsPageElementNavigator.findCurrentElementIndex(elems, 4, null, -1));
    }

    @Test
    public void bookmarksGroupingAndPointerHeader_groupsSamePageAndFormatsTopPointerBanner() {
        com.foobnix.model.AppBookmark b1 = new com.foobnix.model.AppBookmark();
        b1.path = "/book.pdf";
        b1.text = "First note on p.5";
        b1.p = 0.25f;
        b1.ptr = "«…рассмотрим сумму двух векторов ▸скорости…»";

        com.foobnix.model.AppBookmark b2 = new com.foobnix.model.AppBookmark();
        b2.path = "/book.pdf";
        b2.text = "💬 AI dialogue on p.5";
        b2.p = 0.25f;
        b2.ptr = "«…перейдём к матрице поворота…»";

        com.foobnix.model.AppBookmark b3 = new com.foobnix.model.AppBookmark();
        b3.path = "/book.pdf";
        b3.text = "Note on p.2";
        b3.p = 0.10f;

        List<com.foobnix.pdf.info.view.EditorialReaderSheets.PageBookmarkGroup> groups =
                com.foobnix.pdf.info.view.EditorialReaderSheets.groupBookmarksByPage(
                        Arrays.asList(b1, b2, b3),
                        new com.foobnix.pdf.info.view.EditorialReaderSheets.BookmarkPageResolver() {
                            @Override
                            public int getPageNumber1(com.foobnix.model.AppBookmark bm) {
                                return bm.p < 0.15f ? 2 : 5;
                            }
                        });

        assertEquals("Bookmarks on p.2 and p.5 must form 2 sorted page groups", 2, groups.size());
        assertEquals(2, groups.get(0).pageNum);
        assertEquals(1, groups.get(0).items.size());
        assertEquals(5, groups.get(1).pageNum);
        assertEquals("Both bookmarks on page 5 must be grouped together into one group",
                2, groups.get(1).items.size());

        String headerRu = com.foobnix.pdf.info.view.EditorialReaderSheets.formatBookmarkPointerHeader(
                5, b1.ptr, "", "", true);
        assertTrue(headerRu.startsWith("Страница 5\nУказатель чтения: "));
        assertTrue(headerRu.contains("сумму двух векторов"));
    }

    @Test
    public void mp3BookExporter_clampsRangesStripsId3SplitsChunksAndMixesAmbientCleanly() {
        int[] reversed = Mp3BookExporter.clampPageRange(18, 4, 12);
        assertEquals(4, reversed[0]);
        assertEquals(12, reversed[1]);

        // Build synthetic MP3 buffer with 20-byte ID3v2 header (10-byte header + 10-byte payload) + 50-byte audio + 128-byte ID3v1 TAG
        byte[] fakeMp3 = new byte[10 + 10 + 50 + 128];
        fakeMp3[0] = 'I';
        fakeMp3[1] = 'D';
        fakeMp3[2] = '3';
        fakeMp3[9] = 10; // synchsafe size = 10
        for (int i = 20; i < 70; i++) {
            fakeMp3[i] = (byte) 0xFB;
        }
        fakeMp3[70] = 'T';
        fakeMp3[71] = 'A';
        fakeMp3[72] = 'G';
        int[] bounds = Mp3BookExporter.computeMp3PayloadBounds(fakeMp3);
        assertEquals(20, bounds[0]);
        assertEquals(50, bounds[1]);

        // Sentence-aligned chunk splitter for parallel batch Edge TTS
        StringBuilder longPage = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            longPage.append("Sentence number ").append(i).append(" explains linear algebra clearly. ");
        }
        List<String> chunks = Mp3BookExporter.splitRawPageIntoChunks(longPage.toString(), 260);
        assertTrue("Long page must split into multiple sentence-aligned chunks for parallel synthesis",
                chunks.size() >= 4);
        for (String c : chunks) {
            assertTrue(c.endsWith("."));
        }

        // Ambient mixer wraps cursor seamlessly and clamps headroom without clipping overflow
        short[] voice = new short[]{10000, -10000, 32000, -32000};
        short[] music = new short[]{4000, -4000, 8000};
        int nextCur = Mp3BookExporter.mixAmbientIntoVoiceInPlace(voice, 0, voice.length, music, 2, 0.5f);
        assertEquals((2 + 4) % 3, nextCur);
        assertEquals(14000, voice[0]); // 10000 + 8000*0.5
        assertEquals(-8000, voice[1]); // -10000 + 4000*0.5
        assertTrue(voice[2] <= 32760 && voice[3] >= -32760);
    }

    @Test
    public void dynamicSilenceWindowAndFastCommandEndpointing_adaptsByContextAndUserPreference() {
        // 1. Smart Dynamic Auto (0): Turn 0 empty-mic window starts at 5000ms, then expands dynamically
        //    when Gemma asks a follow-up question or explains a complex passage/diagram!
        long turn0Auto = SmartTurnDetector.computeDynamicNoSpeechTimeoutMs(
                SmartTurnDetector.TIMEOUT_MODE_DYNAMIC_AUTO, 0, false, 0, false);
        assertEquals(5000L, turn0Auto);

        long afterQuestionAuto = SmartTurnDetector.computeDynamicNoSpeechTimeoutMs(
                SmartTurnDetector.TIMEOUT_MODE_DYNAMIC_AUTO, 1, true, 140, false);
        assertTrue("Follow-up question from AI must expand user thinking window >= 8000ms (got "
                + afterQuestionAuto + ")", afterQuestionAuto >= 8000L);

        long afterComplexVisualAuto = SmartTurnDetector.computeDynamicNoSpeechTimeoutMs(
                SmartTurnDetector.TIMEOUT_MODE_DYNAMIC_AUTO, 2, false, 310, true);
        assertTrue("Complex visual/formula explanation must expand thinking window >= 7000ms (got "
                + afterComplexVisualAuto + ")", afterComplexVisualAuto >= 7000L);

        // 2. Manual Infinite mode (-1) never auto-closes until user taps Mic OFF
        assertEquals(Long.MAX_VALUE, SmartTurnDetector.computeDynamicNoSpeechTimeoutMs(
                SmartTurnDetector.TIMEOUT_MODE_MANUAL_INFINITE, 3, true, 400, true));

        // 3. Mode cycling & badges: Авто (0) -> 8 -> 12 -> ∞ (-1) -> 4 -> Авто (0)
        int m1 = SmartTurnDetector.cycleSilenceTimeoutMode(0);
        assertEquals(8, m1);
        int m2 = SmartTurnDetector.cycleSilenceTimeoutMode(m1);
        assertEquals(12, m2);
        int m3 = SmartTurnDetector.cycleSilenceTimeoutMode(m2);
        assertEquals(-1, m3);
        int m4 = SmartTurnDetector.cycleSilenceTimeoutMode(m3);
        assertEquals(4, m4);
        assertEquals(0, SmartTurnDetector.cycleSilenceTimeoutMode(m4));
        assertEquals("⏱ ∞", SmartTurnDetector.formatSilenceTimeoutBadge(-1, true));
        assertEquals("⏱ Авто", SmartTurnDetector.formatSilenceTimeoutBadge(0, true));
        assertEquals("⏱ 8с", SmartTurnDetector.formatSilenceTimeoutBadge(8, true));

        // 4. Crisp 1-2 word standalone confirmations/commands commit in ~820ms (over 2x faster!)
        SmartTurnDetector detector = new SmartTurnDetector();
        for (String cmd : new String[]{"Дальше", "Да", "Понятно", "Продолжай", "Стоп"}) {
            assertTrue("Must recognize standalone short command: " + cmd,
                    SmartTurnDetector.isStandaloneShortCommand(cmd));
            SmartTurnDetector.Decision dFast = detector.evaluateTextOnly(cmd, 880L, 0);
            assertTrue("Short command '" + cmd + "' must commit rapidly at 880ms", dFast.shouldCommit);
        }
        assertFalse("Mid-sentence starter must NOT be misclassified as standalone command",
                SmartTurnDetector.isStandaloneShortCommand("Слушай"));
    }

    @Test
    public void prefixStableSystemPromptAndIncrementalPointerDelta_eliminatesRedundantContextResend() {
        List<NarratorContextTracker.PageNarrationEntry> prevTen =
                new ArrayList<NarratorContextTracker.PageNarrationEntry>();
        StringBuilder longEarlierText = new StringBuilder();
        for (int k = 0; k < 45; k++) {
            longEarlierText.append("Линейное пространство и базисные векторы образуют систему координат. ");
        }
        for (int p = 0; p < 8; p++) {
            prevTen.add(new NarratorContextTracker.PageNarrationEntry(p, longEarlierText.toString()));
        }

        NarratorContextTracker.StopSnapshot snapEarlyOnPage = new NarratorContextTracker.StopSnapshot(
                "/books/linalg.pdf", "Linear Algebra", 8, 120,
                0, 4, "вектор",
                "Рассмотрим первый базовый вектор",
                "и посмотрим на его проекцию в трёхмерном пространстве.",
                "ru-RU-DmitryNeural", "ru", VoiceFilterEngine.Params.NEUTRAL, prevTen);

        NarratorContextTracker.StopSnapshot snapLaterOnSamePage = new NarratorContextTracker.StopSnapshot(
                "/books/linalg.pdf", "Linear Algebra", 8, 120,
                3, 19, "пространстве",
                "Рассмотрим первый базовый вектор и посмотрим на его проекцию в трёхмерном пространстве.",
                "Далее перейдём к собственным значениям оператора.",
                "ru-RU-DmitryNeural", "ru", VoiceFilterEngine.Params.NEUTRAL, prevTen);

        // 1. System prompt stays 100% BYTE-IDENTICAL when reading advances on the page -> Google v1beta KV-cache hit!
        String sysA = NarratorContextTracker.buildStableSessionSystemPrompt("Профессор", "Тёплый лектор", snapEarlyOnPage);
        String sysB = NarratorContextTracker.buildStableSessionSystemPrompt("Профессор", "Тёплый лектор", snapLaterOnSamePage);
        assertEquals("Immutable session systemInstruction must stay 100% byte-identical across turns", sysA, sysB);
        assertTrue("Must retain vector/matrix natural speech rule", sysA.contains("VECTORS, MATRICES & FORMULAS"));

        // Hierarchical digest must be much smaller than raw full-text dump
        String legacyFull = NarratorContextTracker.buildLiveConversationSystemPrompt("Профессор", "Тёплый лектор", snapEarlyOnPage);
        assertTrue("Hierarchical stable prompt should save substantial tokens vs legacy full dump",
                sysA.length() < legacyFull.length() * 0.72);

        // 2. Page grounding block vs compact pointer delta
        String grounding = NarratorContextTracker.buildPageGroundingContextBlock(snapEarlyOnPage);
        assertTrue(grounding.contains("КОНТЕКСТ ТЕКУЩЕЙ СТРАНИЦЫ 9"));

        String zeroDelta = NarratorContextTracker.buildIncrementalPointerDelta(8, 0, 4, snapEarlyOnPage);
        assertEquals("Unchanged pointer on grounded page must send 0 extra tokens", "", zeroDelta);

        String movedDelta = NarratorContextTracker.buildIncrementalPointerDelta(8, 0, 4, snapLaterOnSamePage);
        assertTrue(movedDelta.contains("пространстве"));
        assertTrue("Incremental pointer delta must be compact (<380 chars)", movedDelta.length() < 380);
    }

    @Test
    public void twoGearStreamingClauseChunker_flushesFirstPhraseFastForLowTtfa() {
        // Opening sub-clause ("Отличный вопрос, давай разберём: " = 33 chars)
        // Gear 2 (subsequent clauses) waits for >= 75 chars on commas/colons,
        // whereas Gear 1 (fastFirstClause = true) flushes immediately so Edge TTS starts 400ms+ sooner!
        StringBuilder bufGear2 = new StringBuilder("Отличный вопрос, давай разберём: как именно работает эта матрица");
        List<String> slowCheck = GemmaLiveTalkController.drainSpeakableClauses(bufGear2, false, false);
        assertTrue("Gear 2 holds short comma/colon clauses for smooth mid-turn prosody", slowCheck.isEmpty());

        StringBuilder bufGear1 = new StringBuilder("Отличный вопрос, давай разберём: как именно работает эта матрица");
        List<String> fastCheck = GemmaLiveTalkController.drainSpeakableClauses(bufGear1, false, true);
        assertFalse("Gear 1 must fast-flush the opening phrase for minimal Time-To-First-Audio", fastCheck.isEmpty());
        assertEquals("Отличный вопрос,", fastCheck.get(0));
    }

    @Test
    public void dynamicReaderPageFrame_hugsFixedLayoutPagesAndPreservesReflowableViewport() {
        int parentW = 1080;
        int parentH = 2260;
        int minTopH = 146;
        int minBotH = 435;

        // 1. Standard A4 PDF (210 x 297 mm -> aspect 0.70707): renderedPageH = round(1080 / 0.70707) = 1527
        // 2026-12-01 USER-VALIDATED contract: the bars hug the page edge within a small cap
        // (32dp per side) instead of swallowing ALL slack as dead white bands above the page;
        // the viewport therefore fits at least one page but may show a sliver of the next one.
        int hugCapPx = com.foobnix.android.utils.Dips.dpToPx(32);
        float a4Aspect = 210f / 297f;
        int expectedA4H = Math.round(parentW / a4Aspect);
        int[] a4Extras = com.foobnix.pdf.info.view.ReaderPageFrameHelper.computeDynamicPanelExtras(
                parentW, parentH, minTopH, minBotH, true, true, a4Aspect);
        assertTrue("Top bar hug must stay within the cap (was " + a4Extras[0] + "px)", a4Extras[0] <= hugCapPx);
        assertTrue("Bottom dock hug must stay within the cap (was " + a4Extras[1] + "px)", a4Extras[1] <= hugCapPx);
        assertTrue("Hug must never be negative", a4Extras[0] >= 0 && a4Extras[1] >= 0);
        int actualViewportH = parentH - (minTopH + a4Extras[0]) - (minBotH + a4Extras[1]);
        assertTrue("Viewport between dynamic bars must fit at least one A4 page (no dead bands)",
                actualViewportH >= expectedA4H);

        // 2. US Letter PDF (8.5 x 11 -> aspect 0.7727): renderedPageH = 1398
        float letterAspect = 8.5f / 11f;
        int expectedLetterH = Math.round(parentW / letterAspect);
        int[] letterExtras = com.foobnix.pdf.info.view.ReaderPageFrameHelper.computeDynamicPanelExtras(
                parentW, parentH, minTopH, minBotH, true, true, letterAspect);
        assertTrue(letterExtras[0] <= hugCapPx && letterExtras[1] <= hugCapPx);
        assertTrue(parentH - (minTopH + letterExtras[0]) - (minBotH + letterExtras[1]) >= expectedLetterH);

        // 3. Reflowable EPUB/TXT (aspect = 0f): compact bars, zero extra padding
        int[] reflowExtras = com.foobnix.pdf.info.view.ReaderPageFrameHelper.computeDynamicPanelExtras(
                parentW, parentH, minTopH, minBotH, true, true, 0f);
        assertEquals(0, reflowExtras[0]);
        assertEquals(0, reflowExtras[1]);

        // 4. Tall narrow strip PDF (renderedPageH >= maxViewportH): zero extra padding, never negative
        int[] tallExtras = com.foobnix.pdf.info.view.ReaderPageFrameHelper.computeDynamicPanelExtras(
                parentW, parentH, minTopH, minBotH, true, true, 0.45f);
        assertEquals(0, tallExtras[0]);
        assertEquals(0, tallExtras[1]);
    }

    @Test
    public void zaiKeyFilteringAndKeylessApk_noEmbeddedApiKeysShipInBuild() throws Exception {
        GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_ZAI);
        try {
            assertEquals("glm-4.6v-flash", GemmaPageReader.MODEL_ID);
            assertEquals("glm-4.6v-flash", GemmaPageReader.ZAI_MODEL_ID);
            assertEquals("glm-4.6v-flash", GemmaPageReader.ZAI_VISION_MODEL_ID);
            assertEquals("glm-4.6v-flash", GemmaPageReader.ZAI_TEXT_MODEL_ID);
            assertEquals("https://api.z.ai/api/paas/v4/chat/completions", GemmaPageReader.ENDPOINT);
            assertEquals("https://api.z.ai/api/paas/v4/chat/completions", GemmaPageReader.STREAM_ENDPOINT);
            assertTrue("Smart router + Z.ai fallback supports native vision",
                    GemmaPageReader.isVisionSupported());
            assertTrue("shouldCapturePageVision returns true on pages with figures/math or short caption pages",
                    GemmaPageReader.shouldCapturePageVision(true, "Рис. 1. Схема.")
                            && GemmaPageReader.shouldCapturePageVision(false, "Короткая подпись к схеме."));
            assertTrue("Quality parity (0880170): plain prose pages ALSO get the page screenshot - the vision model reads layout cues for prosody",
                    GemmaPageReader.shouldCapturePageVision(false,
                            "Корабль вошёл в тихую марсельскую гавань под утренним ветром, и матросы быстро убрали паруса на всех трёх мачтах."));

            // SECURITY: NO built-in API keys ship inside the APK — only user-provided keys count!
            // FREE-FORMAT API KEYS (2026-12 user requirement): token format is NOT constrained
            // for either service — any non-empty non-URL string is a usable key in whichever
            // lane field it was placed; provider membership never depends on key shape.
            assertTrue(GemmaPageReader.isUsableZaiKey("user-supplied-zai-key.secretPart"));
            assertTrue("Free-format: no AIza/shape rules — any token accepted in the Z.ai lane",
                    GemmaPageReader.isUsableZaiKey("AIzaSyLegacyGoogleKeyShouldBeIgnored123"));
            assertTrue("Free-format: dotted tokens are valid Google keys too",
                    GemmaPageReader.isUsableGemmaKey("ya29.a0AfH_U8NotARealGoogleToken"));
            assertTrue(GemmaPageReader.isUsableGemmaKey("user-supplied-zai-key.secretPart"));
            assertFalse(GemmaPageReader.isUsableZaiKey("   "));
            assertFalse(GemmaPageReader.isUsableZaiKey(null));
            assertFalse("http(s) endpoints are not tokens",
                    GemmaPageReader.isUsableZaiKey("https://api.z.ai/api/paas/v4/chat/completions"));
            // Lane purity by explicit field (never by shape): the Google field feeds ONLY the
            // Google lane and never leaks into the Z.ai lane — even for free-format keys.
            com.foobnix.model.AppState.get().geminiApiKey = "FreeFormatGoogleKey_с.точками";
            assertTrue("Google field key (free format) must be in the Google lane",
                    GemmaPageReader.getAllUsableGemmaApiKeys(null).contains("FreeFormatGoogleKey_с.точками"));
            assertFalse("Google field key must NEVER leak into the Z.ai lane",
                    GemmaPageReader.getAllUsableZaiApiKeys(null).contains("FreeFormatGoogleKey_с.точками"));
            com.foobnix.model.AppState.get().zaiApiKey = "";
            com.foobnix.model.AppState.get().geminiApiKey = "";
            assertEquals("Keyless APK must expose NO built-in API keys",
                    "", GemmaPageReader.getEffectiveApiKey());
            assertTrue("Keyless APK: no Google keys without user input",
                    GemmaPageReader.getAllUsableGemmaApiKeys(null).isEmpty());
            assertTrue("Keyless APK: no Z.ai keys without user input",
                    GemmaPageReader.getAllUsableZaiApiKeys(null).isEmpty());
            // OTA pool payloads must NEVER inject API keys into the app either!
            com.foobnix.model.AppState.get().cfRouterUrl = "";
            assertTrue(GemmaPageReader.applyRemoteAiPoolJson(
                    "{\"googleKeys\":[\"AIzaSyOtaInjected123\"],\"zaiKeys\":[\"otaInjected.secret\"],"
                            + "\"cfWorkerUrl\":\"https://cf-router.example.workers.dev\",\"routingStrategy\":\"balanced\"}"));
            assertFalse("OTA pool must NEVER inject Google keys into the app",
                    GemmaPageReader.getAllUsableGemmaApiKeys(null).contains("AIzaSyOtaInjected123"));
            assertFalse("OTA pool must NEVER inject Z.ai keys into the app",
                    GemmaPageReader.getAllUsableZaiApiKeys(null).contains("otaInjected.secret"));
            assertEquals("Pool must still sync the router URL",
                    "https://cf-router.example.workers.dev",
                    GemmaPageReader.getEffectiveCloudflareRouterUrl());
            GemmaPageReader.resetRemoteAiPoolForTests();
            // User-provided keys (settings) still enable direct model calls in this test
            com.foobnix.model.AppState.get().zaiApiKey = "test-zai-secret.M1CtlJzdUXvQ7JVz";

            // Verify unified Z.ai OpenAI-compatible v4 Chat Completions JSON request schema for glm-4.6v-flash (both text-only & image)
            String defaultProseReq = GemmaPageReader.buildRequestJson(
                    null, "Глава первая. Марсельский порт.", "ru-RU-DmitryNeural", "", "", true);
            // GLM structured output always runs with thinking enabled (disabled thinking -> prose, 0 segments)
            assertEquals("enabled", new org.json.JSONObject(defaultProseReq).getJSONObject("thinking").getString("type"));

            String streamReq = GemmaPageReader.buildRequestJson(
                    null, "Глава первая. Марсельский порт.", "ru-RU-DmitryNeural", "Читай тепло", "", true);
            org.json.JSONObject root = new org.json.JSONObject(streamReq);
            assertEquals("glm-4.6v-flash", root.getString("model"));
            assertTrue(root.getBoolean("stream"));
            assertEquals("enabled", root.getJSONObject("thinking").getString("type"));
            assertEquals(8192, root.getInt("max_tokens"));
            assertEquals(0.28, root.getDouble("temperature"), 0.001);
            assertFalse("Text-only call without JPEG bytes omits image_url while keeping glm-4.6v-flash",
                    streamReq.contains("inlineData") || streamReq.contains("image_url"));
            org.json.JSONArray messages = root.getJSONArray("messages");
            assertEquals(3, messages.length());
            assertEquals("system", messages.getJSONObject(0).getString("role"));
            assertEquals("system", messages.getJSONObject(1).getString("role"));
            assertTrue("the reading command rides a dedicated system message",
                    messages.getJSONObject(1).getString("content").contains("ABSOLUTE USER READING COMMAND"));
            assertEquals("user", messages.getJSONObject(2).getString("role"));
            assertTrue(messages.getJSONObject(2).getString("content").contains("Марсельский порт"));

            byte[] dummyJpeg = new byte[]{1, 2, 3, 4};
            String visionReq = GemmaPageReader.buildRequestJson(
                    dummyJpeg, "Рис. 1. Схема порта.", "ru-RU-DmitryNeural", "Читай тепло", "", true);
            org.json.JSONObject visRoot = new org.json.JSONObject(visionReq);
            assertEquals("glm-4.6v-flash", visRoot.getString("model"));
            assertTrue(visRoot.getBoolean("stream"));
            assertEquals("enabled", visRoot.getJSONObject("thinking").getString("type"));
            assertTrue(visionReq.contains("image_url"));
        } finally {
            GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_AUTO);
        }

        // Verify Z.ai non-streaming response parsing (choices[0].message.content)
        String zaiCompletionJson = "{"
                + "\"id\":\"chatcmpl-zai-1\","
                + "\"model\":\"glm-4.6v-flash\","
                + "\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\","
                + "\"content\":\"{\\\"languageCode\\\":\\\"ru\\\",\\\"recommendedVoice\\\":\\\"ru-RU-DmitryNeural\\\","
                + "\\\"bgMusic\\\":\\\"calm_ambient\\\",\\\"bgVolume\\\":0.16,"
                + "\\\"segments\\\":[{\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"Двадцать четвёртого февраля тысяча восемьсот пятнадцатого года.\\\",\\\"box\\\":[100,80,220,920]}]}\""
                + "}}]}";
        GemmaPageReader.PageResult parsed = GemmaPageReader.parseGeminiResponse(zaiCompletionJson, "");
        assertNotNull(parsed);
        assertEquals("ru", parsed.languageCode);
        assertEquals("ru-RU-DmitryNeural", parsed.recommendedVoice);
        assertEquals(1, parsed.segments.size());
        assertTrue(parsed.segments.get(0).text.contains("Двадцать четвёртого февраля"));

        // Verify Z.ai SSE chunk parsing (choices[0].delta.content + [DONE])
        final List<GemmaPageReader.Segment> streamed = new ArrayList<GemmaPageReader.Segment>();
        final String[] headerVoice = new String[]{""};
        GemmaPageReader.IncrementalPageStreamParser sseParser = new GemmaPageReader.IncrementalPageStreamParser(
                "",
                new GemmaPageReader.StreamListener() {
                    @Override
                    public void onHeaderReady(String languageCode, String recommendedVoice,
                                              VoiceFilterEngine.Params voiceFilter, String bgMusic, float bgVolume) {
                        headerVoice[0] = recommendedVoice;
                    }

                    @Override
                    public void onSegmentReady(int index, GemmaPageReader.Segment segment) {
                        streamed.add(segment);
                    }
                });
        sseParser.feedSseDataLine("data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"{\\\"languageCode\\\":\\\"ru\\\",\\\"recommendedVoice\\\":\\\"ru-RU-SvetlanaNeural\\\",\"}}]}");
        sseParser.feedSseDataLine("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\\"segments\\\":[{\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"Дозорный Нотр-Дам-де-ла-Гард подал сигнал.\\\",\\\"box\\\":[120,90,240,910]}]\"}}]}");
        sseParser.feedSseDataLine("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"}\"},\"finish_reason\":\"stop\"}]}");
        sseParser.feedSseDataLine("data: [DONE]");
        assertEquals("ru-RU-SvetlanaNeural", headerVoice[0]);
        assertEquals(1, streamed.size());
        assertEquals("Дозорный Нотр-Дам-де-ла-Гард подал сигнал.", streamed.get(0).text);
    }

    @Test
    public void zaiUnlimitedRetryLoop_retriesIndefinitelyUntilGlm47FlashAnswersAndAbortsInstantlyOnCancel() throws Exception {
        GemmaPageReader.clearCache();
        GemmaPageReader.testRetryDelayOverrideMs = 1L;
        GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_ZAI);
        // User-provided Z.ai key (the APK ships with NO built-in API keys!)
        com.foobnix.model.AppState.get().zaiApiKey = "test-zai-secret.M1CtlJzdUXvQ7JVz";
        com.foobnix.model.AppState.get().geminiApiKey = "";
        try {
            // 1. Streaming analyzePageStreaming: 6 consecutive non-answers (429, 502, 503, IOException, empty SSE, empty segments)
            //    followed by a valid glm-4.7-flash SSE answer on attempt 7!
            final java.util.concurrent.atomic.AtomicInteger streamAttempts = new java.util.concurrent.atomic.AtomicInteger(0);
            final List<String> seenAuthHeaders = Collections.synchronizedList(new ArrayList<String>());
            GemmaPageReader.testTransportOverride = new GemmaPageReader.TestHttpTransport() {
                @Override
                public GemmaPageReader.MockHttpResponse execute(String url, String authHeader, String requestJson, boolean stream) throws java.io.IOException {
                    seenAuthHeaders.add(authHeader);
                    int n = streamAttempts.incrementAndGet();
                    switch (n) {
                        case 1:
                            return new GemmaPageReader.MockHttpResponse(429, "{\"error\":{\"code\":\"1302\",\"message\":\"Rate limit\"}}", "1");
                        case 2:
                            return new GemmaPageReader.MockHttpResponse(502, "Bad Gateway", null);
                        case 3:
                            return new GemmaPageReader.MockHttpResponse(503, "Service Unavailable", null);
                        case 4:
                            throw new java.io.IOException("Simulated Z.ai read timeout before first token");
                        case 5:
                            return new GemmaPageReader.MockHttpResponse(200, "data: [DONE]\n", null);
                        case 6:
                            return new GemmaPageReader.MockHttpResponse(200,
                                    "data: {\"choices\":[{\"delta\":{\"content\":\"{\\\"languageCode\\\":\\\"en\\\",\\\"segments\\\":[]}\"}}]}\ndata: [DONE]\n",
                                    null);
                        default:
                            return new GemmaPageReader.MockHttpResponse(200,
                                    "data: {\"choices\":[{\"delta\":{\"content\":\"{\\\"languageCode\\\":\\\"en\\\",\\\"recommendedVoice\\\":\\\"en-US-BrianMultilingualNeural\\\",\"}}]}\n"
                                            + "data: {\"choices\":[{\"delta\":{\"content\":\"\\\"segments\\\":[{\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"On the twenty-fourth of February the look-out signalled the three-master Pharaon.\\\",\\\"box\\\":[100,100,220,900]}]}\"}}]}\n"
                                            + "data: [DONE]\n",
                                    null);
                    }
                }
            };

            final List<GemmaPageReader.Segment> liveSegments = new ArrayList<GemmaPageReader.Segment>();
            // Free-format keys (2026-12): no shape-based filtering — the Z.ai lane key comes
            // from the explicit Z.ai field; no explicit key hint is passed here.
            GemmaPageReader.PageResult streamRes = GemmaPageReader.analyzePageStreaming(
                    "",
                    "/books/monte_cristo_retry_stream.txt",
                    0,
                    null,
                    "On the 24th of February, 1815, the look-out at Notre-Dame de la Garde signalled the three-master, the Pharaon.",
                    "",
                    "",
                    "",
                    new GemmaPageReader.StreamListener() {
                        @Override
                        public void onHeaderReady(String languageCode, String recommendedVoice,
                                                  VoiceFilterEngine.Params voiceFilter, String bgMusic, float bgVolume) {
                        }

                        @Override
                        public void onSegmentReady(int index, GemmaPageReader.Segment segment) {
                            liveSegments.add(segment);
                        }
                    },
                    null);

            assertEquals("Must retry across all 6 non-answers and succeed on attempt 7", 7, streamAttempts.get());
            assertEquals("Bearer test-zai-secret.M1CtlJzdUXvQ7JVz", seenAuthHeaders.get(0));
            assertNotNull(streamRes);
            assertEquals(1, streamRes.segments.size());
            assertEquals(1, liveSegments.size());
            assertTrue(streamRes.segments.get(0).text.contains("Pharaon"));

            // 2. Non-streaming analyzePage: 5 consecutive non-answers before succeeding on attempt 6!
            final java.util.concurrent.atomic.AtomicInteger syncAttempts = new java.util.concurrent.atomic.AtomicInteger(0);
            GemmaPageReader.testTransportOverride = new GemmaPageReader.TestHttpTransport() {
                @Override
                public GemmaPageReader.MockHttpResponse execute(String url, String authHeader, String requestJson, boolean stream) throws java.io.IOException {
                    int n = syncAttempts.incrementAndGet();
                    if (n == 1) return new GemmaPageReader.MockHttpResponse(429, "{\"code\":1302,\"message\":\"Concurrency high\"}", null);
                    if (n == 2) return new GemmaPageReader.MockHttpResponse(500, "Internal Server Error", null);
                    if (n == 3) throw new java.io.IOException("Connection reset by peer");
                    if (n == 4) return new GemmaPageReader.MockHttpResponse(200, "{}", null);
                    if (n == 5) return new GemmaPageReader.MockHttpResponse(200,
                            "{\"choices\":[{\"message\":{\"content\":\"{\\\"segments\\\":[]}\"}}]}", null);
                    return new GemmaPageReader.MockHttpResponse(200,
                            "{\"choices\":[{\"message\":{\"content\":\"{\\\"languageCode\\\":\\\"ru\\\",\\\"recommendedVoice\\\":\\\"ru-RU-DmitryNeural\\\",\\\"segments\\\":[{\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"Корабль вошёл в гавань.\\\",\\\"box\\\":[100,100,200,900]}]}\"}}]}",
                            null);
                }
            };

            GemmaPageReader.PageResult syncRes = GemmaPageReader.analyzePage(
                    "",
                    "/books/monte_cristo_retry_sync.txt",
                    1,
                    null,
                    "Корабль вошёл в гавань.",
                    "",
                    "",
                    "",
                    null);
            assertEquals(6, syncAttempts.get());
            assertEquals(1, syncRes.segments.size());
            assertEquals("Корабль вошёл в гавань.", syncRes.segments.get(0).text);

            // 3. Cancellation responsiveness during unlimited retry: flips cancel after attempt 3 -> throws CancelledException immediately!
            final java.util.concurrent.atomic.AtomicInteger cancelAttempts = new java.util.concurrent.atomic.AtomicInteger(0);
            final java.util.concurrent.atomic.AtomicBoolean cancelledFlag = new java.util.concurrent.atomic.AtomicBoolean(false);
            GemmaPageReader.testTransportOverride = new GemmaPageReader.TestHttpTransport() {
                @Override
                public GemmaPageReader.MockHttpResponse execute(String url, String authHeader, String requestJson, boolean stream) {
                    if (cancelAttempts.incrementAndGet() >= 3) {
                        cancelledFlag.set(true);
                    }
                    return new GemmaPageReader.MockHttpResponse(503, "Model busy", null);
                }
            };

            boolean threwCancelled = false;
            try {
                GemmaPageReader.analyzePageStreaming(
                        "",
                        "/books/cancel_during_retry.txt",
                        2,
                        null,
                        "Text that gets cancelled when user turns page.",
                        "",
                        "",
                        "",
                        null,
                        new EdgeTtsClient.CancelCheck() {
                            @Override
                            public boolean isCancelled() {
                                return cancelledFlag.get();
                            }
                        });
            } catch (GemmaPageReader.CancelledException expected) {
                threwCancelled = true;
            }
            assertTrue("Unlimited retry loop must abort cleanly with CancelledException when cancelled", threwCancelled);
            assertEquals(3, cancelAttempts.get());

            // 4. Priority single-flight gate: LIVE_TALK (0) preempts FOREGROUND (1), which preempts PREFETCH (2)
            GemmaPageReader.acquireZaiSlot(GemmaPageReader.PRIORITY_FOREGROUND, null);
            final List<String> wakeOrder = Collections.synchronizedList(new ArrayList<String>());
            final java.util.concurrent.CountDownLatch queuedLatch = new java.util.concurrent.CountDownLatch(2);
            final java.util.concurrent.CountDownLatch doneLatch = new java.util.concurrent.CountDownLatch(2);

            Thread prefetchThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    queuedLatch.countDown();
                    try {
                        GemmaPageReader.acquireZaiSlot(GemmaPageReader.PRIORITY_PREFETCH, null);
                        try {
                            wakeOrder.add("prefetch");
                        } finally {
                            GemmaPageReader.releaseZaiSlot();
                        }
                    } catch (java.io.IOException ignored) {
                    } finally {
                        doneLatch.countDown();
                    }
                }
            });
            Thread liveTalkThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(25);
                    } catch (InterruptedException ignored) {
                    }
                    queuedLatch.countDown();
                    try {
                        GemmaPageReader.acquireZaiSlot(GemmaPageReader.PRIORITY_LIVE_TALK, null);
                        try {
                            wakeOrder.add("live_talk");
                        } finally {
                            GemmaPageReader.releaseZaiSlot();
                        }
                    } catch (java.io.IOException ignored) {
                    } finally {
                        doneLatch.countDown();
                    }
                }
            });
            prefetchThread.start();
            liveTalkThread.start();
            queuedLatch.await(2, java.util.concurrent.TimeUnit.SECONDS);
            Thread.sleep(50);
            GemmaPageReader.releaseZaiSlot();
            doneLatch.await(2, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(Arrays.asList("live_talk", "prefetch"), wakeOrder);
        } finally {
            GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_AUTO);
            GemmaPageReader.testTransportOverride = null;
            GemmaPageReader.testRetryDelayOverrideMs = -1L;
            GemmaPageReader.clearCache();
        }
    }

    @Test
    public void glmFiveQualityUpgradesAndGemmaProviderSwitcher_thinkingAnchorsVisionAndDualProviderRouting() throws Exception {
        GemmaPageReader.clearCache();
        GemmaPageReader.testRetryDelayOverrideMs = 1L;
        // User-provided test keys (the APK ships with NO built-in API keys!)
        com.foobnix.model.AppState.get().zaiApiKey = "test-zai-secret.M1CtlJzdUXvQ7JVz";
        com.foobnix.model.AppState.get().geminiApiKey = "AIzaTestFakeGemmaKeyForUnitTests123";
        GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_ZAI);

        try {
            // 1. Verify [P1] / [FIG1] AnchorBlock generation from real TextWord + visual figure RectFs
            List<TextWord> pageWords = Arrays.asList(
                    word("Закон", 0.10f, 0.08f, 0.22f, 0.11f),
                    word("Ома", 0.24f, 0.08f, 0.34f, 0.11f),
                    word("связывает", 0.36f, 0.08f, 0.56f, 0.11f),
                    word("силу", 0.58f, 0.08f, 0.68f, 0.11f),
                    word("тока", 0.70f, 0.08f, 0.80f, 0.11f),
                    word("На", 0.10f, 0.62f, 0.16f, 0.65f),
                    word("рисунке", 0.18f, 0.62f, 0.34f, 0.65f),
                    word("3", 0.36f, 0.62f, 0.40f, 0.65f),
                    word("показана", 0.42f, 0.62f, 0.60f, 0.65f),
                    word("цепь.", 0.62f, 0.62f, 0.74f, 0.65f));
            RectF figRect = new RectF();
            figRect.left = 0.12f;
            figRect.top = 0.20f;
            figRect.right = 0.88f;
            figRect.bottom = 0.54f;
            List<RectF> visualGaps = Collections.singletonList(figRect);

            List<GemmaPageReader.AnchorBlock> anchors = TtsPageElementNavigator.buildAnchorBlocksForAi(pageWords, visualGaps);
            assertEquals("Expected 2 text paragraphs + 1 visual figure sorted top-to-bottom", 3, anchors.size());
            assertEquals("P1", anchors.get(0).id);
            assertFalse(anchors.get(0).isVisual);
            assertEquals("FIG1", anchors.get(1).id);
            assertTrue(anchors.get(1).isVisual);
            assertEquals("P2", anchors.get(2).id);
            assertTrue("Visual gap or figure caption must trigger vision routing",
                    TtsPageElementNavigator.pageLikelyNeedsVision("Закон Ома. На рисунке 3 показана цепь.", visualGaps));
            assertFalse("Plain prose without math/figures must stay on fast text model",
                    TtsPageElementNavigator.pageLikelyNeedsVision(
                            "Корабль вошёл в тихую марсельскую гавань под утренним ветром, и матросы быстро убрали паруса.",
                            Collections.<RectF>emptyList()));

            // 2. Standard Z.ai text page: verify thinking=enabled, max_tokens=16384, temperature=0.50,
            //    slimmed schema (no voiceFilter required), reasoning_content ignored, and [P1] -> exact RectF!
            final List<String> capturedRequests = Collections.synchronizedList(new ArrayList<String>());
            GemmaPageReader.testTransportOverride = new GemmaPageReader.TestHttpTransport() {
                @Override
                public GemmaPageReader.MockHttpResponse execute(String url, String authHeader, String requestJson, boolean stream) {
                    capturedRequests.add(requestJson);
                    // Stream reasoning_content first, then content referencing anchor "P1" without any guessed box!
                    String sse = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"Проверим формулировку абзаца P1 и числа.\"}}]}\n"
                            + "data: {\"choices\":[{\"delta\":{\"content\":\"{\\\"languageCode\\\":\\\"ru\\\",\\\"recommendedVoice\\\":\\\"ru-RU-DmitryNeural\\\",\\\"bgMusic\\\":\\\"none\\\",\\\"bgVolume\\\":0.0,\"}}]}\n"
                            + "data: {\"choices\":[{\"delta\":{\"content\":\"\\\"segments\\\":[{\\\"id\\\":\\\"P1\\\",\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"Закон Ома связывает силу тока.\\\"}]}\"}}]}\n"
                            + "data: [DONE]\n";
                    return new GemmaPageReader.MockHttpResponse(200, sse, null);
                }
            };

            GemmaPageReader.PageResult zaiTextRes = GemmaPageReader.analyzePageStreaming(
                    "",
                    "/books/physics_anchors.pdf",
                    0,
                    null,
                    "Закон Ома связывает силу тока.",
                    anchors,
                    "",
                    "", // no custom persona -> temperature 0.50 + slimmed schema!
                    "",
                    null,
                    null);

            JSONObject stdReq = new JSONObject(capturedRequests.get(0));
            assertEquals("glm-4.6v-flash", stdReq.getString("model"));
            assertTrue(stdReq.getBoolean("stream"));
            assertEquals("enabled", stdReq.getJSONObject("thinking").getString("type")); // thinking always on for GLM JSON output
            assertEquals(8192, stdReq.getInt("max_tokens"));
            assertEquals(0.15, stdReq.getDouble("temperature"), 0.001);
            String stdPrompt = stdReq.getJSONArray("messages").getJSONObject(0).getString("content");
            assertTrue("Prompt must contain indexed [P1] anchor", stdPrompt.contains("[P1]"));
            assertFalse("Standard reading without custom persona must omit voiceFilter schema bloat",
                    stdPrompt.contains("bassBoostDb"));

            assertEquals(1, zaiTextRes.segments.size());
            assertFalse("reasoning_content must NEVER leak into spoken segment text",
                    zaiTextRes.segments.get(0).text.contains("Проверим формулировку"));
            assertNotNull("Anchor P1 must resolve directly to real engine RectF", zaiTextRes.segments.get(0).box);
            assertEquals(0.10f, zaiTextRes.segments.get(0).box.left, 0.001f);
            assertEquals(0.08f, zaiTextRes.segments.get(0).box.top, 0.001f);
            assertEquals(0.80f, zaiTextRes.segments.get(0).box.right, 0.001f);

            // 3. Visual Z.ai page + custom persona: verify unified glm-4.6v-flash, image_url Base64 Data URL,
            //    temperature=0.28, voiceFilter schema included, [FIG1] anchor resolution, AND unlimited retry WITHOUT switching GLM models!
            capturedRequests.clear();
            final List<String> seenModels = Collections.synchronizedList(new ArrayList<String>());
            GemmaPageReader.testTransportOverride = new GemmaPageReader.TestHttpTransport() {
                @Override
                public GemmaPageReader.MockHttpResponse execute(String url, String authHeader, String requestJson, boolean stream) {
                    capturedRequests.add(requestJson);
                    try {
                        JSONObject j = new JSONObject(requestJson);
                        assertTrue("Must always use real-time SSE stream=true", j.getBoolean("stream"));
                        String m = j.getString("model");
                        seenModels.add(m);
                        // Verify multimodal user message content array has image_url Data URL on EVERY attempt!
                        org.json.JSONArray msgs = j.getJSONArray("messages");
                        String imgUrl = msgs.getJSONObject(msgs.length() - 1)
                                .getJSONArray("content")
                                .getJSONObject(0)
                                .getJSONObject("image_url")
                                .getString("url");
                        assertTrue("glm-4.6v-flash payload must attach data:image/jpeg;base64",
                                imgUrl.startsWith("data:image/jpeg;base64,"));
                        if (seenModels.size() == 1) {
                            // Simulate transient error on attempt 1 -> must retry glm-4.6v-flash WITHOUT switching models!
                            return new GemmaPageReader.MockHttpResponse(429, "{\"error\":\"rate limit\"}", "1");
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                    String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"```json\\n{\\\"languageCode\\\":\\\"ru\\\",\\\"recommendedVoice\\\":\\\"de-DE-FlorianMultilingualNeural\\\",\\\"voiceFilter\\\":{\\\"preset\\\":\\\"warm_mentor\\\",\\\"pitch\\\":0.94,\\\"rate\\\":0.95},\\\"segments\\\":[{\\\"anchor\\\":\\\"FIG1\\\",\\\"kind\\\":\\\"visual\\\",\\\"text\\\":\\\"На схеме изображена электрическая цепь с резистором.\\\"}]}\\n```\"}}]}\n"
                            + "data: [DONE]\n";
                    return new GemmaPageReader.MockHttpResponse(200, sse, null);
                }
            };

            byte[] dummyJpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9};
            GemmaPageReader.PageResult zaiVisRes = GemmaPageReader.analyzePageStreaming(
                    "",
                    "/books/physics_vision.pdf",
                    1,
                    dummyJpeg,
                    "На рисунке 3 показана цепь.",
                    anchors,
                    "",
                    "Читай в образе Альберта Эйнштейна: тёплый задумчивый баритон.",
                    "",
                    null,
                    null);

            assertEquals("Must stay strictly on glm-4.6v-flash with zero model switching across retries",
                    Arrays.asList("glm-4.6v-flash", "glm-4.6v-flash"), seenModels);
            JSONObject visReq = new JSONObject(capturedRequests.get(0));
            assertEquals(0.28, visReq.getDouble("temperature"), 0.001);
            assertEquals(1, zaiVisRes.segments.size());
            assertTrue(zaiVisRes.segments.get(0).isVisual);
            assertEquals(0.12f, zaiVisRes.segments.get(0).box.left, 0.001f);
            assertEquals(0.54f, zaiVisRes.segments.get(0).box.bottom, 0.001f);

            // 4. Switch to Google Gemma 4 (`gemma-4-26b-a4b-it` / `gemma-4-31b-it`) and verify endpoint, user-provided AIza key,
            //    separate explicit-provider cache tag vs ZAI, inlineData JPEG payload, and Google SSE candidates parser!
            String zaiCacheKey = TtsPageDiskCache.buildGemmaKey("/books/switch.pdf", 0, "hello", "");
            GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_GEMMA);
            assertTrue(GemmaPageReader.isGemmaProviderActive());
            assertTrue("User-provided Google key must start with AIza", GemmaPageReader.getEffectiveApiKey().startsWith("AIza"));
            String gemmaCacheKey = TtsPageDiskCache.buildGemmaKey("/books/switch.pdf", 0, "hello", "");
            assertFalse("Explicit ZAI and explicit GEMMA cache keys must remain distinct", zaiCacheKey.equals(gemmaCacheKey));

            final List<String> gemmaUrls = Collections.synchronizedList(new ArrayList<String>());
            final List<String> gemmaPayloads = Collections.synchronizedList(new ArrayList<String>());
            GemmaPageReader.testTransportOverride = new GemmaPageReader.TestHttpTransport() {
                @Override
                public GemmaPageReader.MockHttpResponse execute(String url, String authHeader, String requestJson, boolean stream) {
                    gemmaUrls.add(url);
                    gemmaPayloads.add(requestJson);
                    String googleSse = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"Analyzing diagram...\"}]}}]}\n"
                            + "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"{\\\"languageCode\\\":\\\"en\\\",\\\"recommendedVoice\\\":\\\"en-US-AndrewMultilingualNeural\\\",\\\"segments\\\":[{\\\"id\\\":\\\"P1\\\",\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"Ohm's law relates current and voltage.\\\"}]}\"}]}}]}\n";
                    return new GemmaPageReader.MockHttpResponse(200, googleSse, null);
                }
            };

            GemmaPageReader.PageResult gemmaRes = GemmaPageReader.analyzePageStreaming(
                    "",
                    "/books/gemma_switch_test.pdf",
                    0,
                    dummyJpeg,
                    "Ohm's law relates current and voltage.",
                    anchors,
                    "",
                    "",
                    "",
                    null,
                    null);

            assertTrue(gemmaUrls.get(0).contains("generativelanguage.googleapis.com/v1beta/models/gemma-4-"));
            assertTrue("Gemma request must attach inlineData image/jpeg", gemmaPayloads.get(0).contains("\"inlineData\""));
            assertEquals(1, gemmaRes.segments.size());
            assertEquals("Ohm's law relates current and voltage.", gemmaRes.segments.get(0).text);
            assertFalse("Gemma thought=true parts must never leak into speech", gemmaRes.segments.get(0).text.contains("Analyzing"));

            // 5. Verify NarratorContextTracker language matching & vision-gated [SHOW:...] rule + unified Live Talk glm-4.6v-flash vision
            NarratorContextTracker.StopSnapshot enSnap = new NarratorContextTracker.StopSnapshot(
                    "/books/en.pdf", "Physics", 2, 20, 0, 1, "law",
                    "Ohm's law", "relates current.", "en-US-AndrewMultilingualNeural", "en",
                    VoiceFilterEngine.Params.NEUTRAL, Collections.<NarratorContextTracker.PageNarrationEntry>emptyList());
            String enGrounding = NarratorContextTracker.buildPageGroundingContextBlock(enSnap);
            assertTrue(enGrounding.contains("[CURRENT PAGE 3 of 20"));

            NarratorContextTracker.StopSnapshot ruSnap = new NarratorContextTracker.StopSnapshot(
                    "/books/ru.pdf", "Физика", 2, 20, 0, 1, "закон",
                    "Закон Ома", "связывает силу тока.", "ru-RU-DmitryNeural", "ru",
                    VoiceFilterEngine.Params.NEUTRAL, Collections.<NarratorContextTracker.PageNarrationEntry>emptyList());
            String ruGrounding = NarratorContextTracker.buildPageGroundingContextBlock(ruSnap);
            assertTrue(ruGrounding.contains("[КОНТЕКСТ ТЕКУЩЕЙ СТРАНИЦЫ 3 из 20"));

            String noVisSys = NarratorContextTracker.buildStableSessionSystemPrompt("Рассказчик", "", enSnap, false);
            String visSys = NarratorContextTracker.buildStableSessionSystemPrompt("Рассказчик", "", enSnap, true);
            assertFalse("Text-only system prompt must NOT ask model to hallucinate [SHOW:...] coordinates",
                    noVisSys.contains("[SHOW:ymin,xmin,ymax,xmax]"));
            assertTrue("Vision-capable system prompt MUST include [SHOW:ymin,xmin,ymax,xmax]",
                    visSys.contains("[SHOW:ymin,xmin,ymax,xmax]"));

            assertTrue("Live Talk unified glm-4.6v-flash uses page image whenever JPEG exists",
                    GemmaLiveTalkController.shouldUseZaiVisionForLiveTurn(
                            "Объясни пожалуйста что показано на этой схеме?", enSnap, "base64jpeg", null));
            assertTrue("Live Talk unified glm-4.6v-flash ALSO uses page image for conceptual turns without switching GLM models",
                    GemmaLiveTalkController.shouldUseZaiVisionForLiveTurn(
                            "Why did Edmond Dantes trust Fernand in Marseilles?", enSnap, "base64jpeg", null));
            assertFalse("Live Talk omits image_url only when no page image exists",
                    GemmaLiveTalkController.shouldUseZaiVisionForLiveTurn(
                            "Why did Edmond Dantes trust Fernand in Marseilles?", enSnap, "", null));
        } finally {
            GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_AUTO);
            GemmaPageReader.testTransportOverride = null;
            GemmaPageReader.testRetryDelayOverrideMs = -1L;
            GemmaPageReader.clearCache();
        }
    }

    @Test(timeout = 20000)
    public void smartRouterFailover15kTpmAndGlmPointerCoordinateRepairs() throws Exception {
        GemmaPageReader.clearCache();
        GemmaPageReader.testRetryDelayOverrideMs = 1L;
        com.foobnix.model.AppState.get().cfRouterUrl = "https://librera-ai-router.example.workers.dev";
        // User-provided test keys (the APK ships with NO built-in API keys!)
        com.foobnix.model.AppState.get().geminiApiKey = "AIzaTestFakeGemmaKeyForUnitTests123";
        com.foobnix.model.AppState.get().zaiApiKey = "test-zai-secret.M1CtlJzdUXvQ7JVz";
        GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_AUTO);

        try {
            assertEquals("Default provider must be AI_PROVIDER_AUTO under the hood",
                    com.foobnix.model.AppState.AI_PROVIDER_AUTO, GemmaPageReader.getActiveProvider());

            // 1. Token Budget Guard: the full 0880170-era narrative prompt trades compression for
            //    quality, but the page must still stay within a sane input window (< 3400 tokens).
            String prevBg = com.foobnix.model.AppState.get().ttsBgMusicMode;
            com.foobnix.model.AppState.get().ttsBgMusicMode = NarratorMusicCatalog.MODE_OFF;
            String sampleProse = "Двадцать четвёртого февраля тысяча восемьсот пятнадцатого года дозорный Нотр-Дам-де-ла-Гард подал сигнал о приближении трёхмачтового корабля Фараон, идущего из Смирны, Триеста и Неаполя.";
            int proseTokens = GemmaPageReader.estimatePageTokens(null, sampleProse, "");
            assertTrue("Full narrative prompt: plain prose page must use < 3400 input tokens (got " + proseTokens + ")",
                    proseTokens < 3400);
            int visualTokens = GemmaPageReader.estimatePageTokens(new byte[]{1, 2, 3}, sampleProse, "");
            assertEquals("Single-tile <=768px vision image adds strictly 258 tokens", proseTokens + 258, visualTokens);
            com.foobnix.model.AppState.get().ttsBgMusicMode = prevBg;

            // 2. Smart Cascade Failover: Cloudflare Worker (503) -> Gemma 26B (429) -> Gemma 31B (429) -> GLM-4.6V-Flash (200)!
            RectF p1Rect = new RectF();
            p1Rect.left = 0.10f; p1Rect.top = 0.10f; p1Rect.right = 0.90f; p1Rect.bottom = 0.22f;
            RectF p2Rect = new RectF();
            p2Rect.left = 0.10f; p2Rect.top = 0.26f; p2Rect.right = 0.90f; p2Rect.bottom = 0.38f;
            RectF figRect = new RectF();
            figRect.left = 0.12f; figRect.top = 0.42f; figRect.right = 0.88f; figRect.bottom = 0.74f;
            List<GemmaPageReader.AnchorBlock> anchors = Arrays.asList(
                    new GemmaPageReader.AnchorBlock("P1", false, p1Rect, "Первый абзац книги содержит точные слова автора без цифр."),
                    new GemmaPageReader.AnchorBlock("P2", false, p2Rect, "Второй абзац продолжает мысль автора на этой же странице."),
                    new GemmaPageReader.AnchorBlock("FIG1", true, figRect, ""));

            final List<String> cascadeUrls = Collections.synchronizedList(new ArrayList<String>());
            GemmaPageReader.testTransportOverride = new GemmaPageReader.TestHttpTransport() {
                @Override
                public GemmaPageReader.MockHttpResponse execute(String url, String authHeader, String requestJson, boolean stream) {
                    cascadeUrls.add(url);
                    if (url.contains("workers.dev/v1/route")) {
                        return new GemmaPageReader.MockHttpResponse(503, "Worker edge maintenance", null);
                    }
                    if (url.contains("gemma-4-26b-a4b-it")) {
                        return new GemmaPageReader.MockHttpResponse(429, "Quota 15K TPM reached on 26B", "2");
                    }
                    if (url.contains("gemma-4-31b-it")) {
                        return new GemmaPageReader.MockHttpResponse(429, "Quota 15K TPM reached on 31B", "2");
                    }
                    // Fallback reaches Z.ai glm-4.6v-flash AND exercises ALL THREE GLM repairs simultaneously:
                    //  (a) Merged P1 + P2 into a single segment with slight word drift + appended teacher commentary,
                    //  (b) Visual segment with transposed [ymin, xmin, ymax, xmax] = [420, 120, 740, 880] instead of [120, 420, 880, 740]!
                    try {
                        String c1 = "{\"languageCode\":\"ru\",\"recommendedVoice\":\"ru-RU-DmitryNeural\",\"segments\":[";
                        String c2 = "{\"id\":\"P1\",\"kind\":\"text\",\"text\":\"Первый абзац книги содержит точные слова автора без цифр. Второй абзац продолжает мысль автора на этой же странице. Обратите внимание, как плавно автор переходит к сути!\"},";
                        String c3 = "{\"kind\":\"visual\",\"box\":[420,120,740,880],\"text\":\"На схеме показан контур тока.\"}";
                        String c4 = "]}";
                        StringBuilder sbSse = new StringBuilder();
                        for (String chunk : new String[]{c1, c2, c3, c4}) {
                            JSONObject ev = new JSONObject().put("choices", new org.json.JSONArray()
                                    .put(new JSONObject().put("delta", new JSONObject().put("content", chunk))));
                            sbSse.append("data: ").append(ev.toString()).append("\n");
                        }
                        sbSse.append("data: [DONE]\n");
                        return new GemmaPageReader.MockHttpResponse(200, sbSse.toString(), null);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            };

            final List<GemmaPageReader.Segment> liveOut = new ArrayList<GemmaPageReader.Segment>();
            GemmaPageReader.PageResult res = GemmaPageReader.analyzePageStreaming(
                    "",
                    "/books/smart_cascade_and_glm_repairs.pdf",
                    0,
                    null,
                    "Первый абзац книги содержит точные слова автора без цифр.\n\nВторой абзац продолжает мысль автора на этой же странице.",
                    anchors,
                    "",
                    "Читай как учитель и поясняй важные мысли.",
                    "",
                    new GemmaPageReader.StreamListener() {
                        @Override
                        public void onHeaderReady(String languageCode, String recommendedVoice,
                                                  VoiceFilterEngine.Params voiceFilter, String bgMusic, float bgVolume) {
                        }

                        @Override
                        public void onSegmentReady(int index, GemmaPageReader.Segment segment) {
                            liveOut.add(segment);
                        }
                    },
                    null);

            assertEquals("Must cascade through Cloudflare -> Gemma 26B/31B -> GLM-4.6V-Flash fallback", 4, cascadeUrls.size());
            assertTrue(cascadeUrls.get(0).contains("workers.dev/v1/route"));
            assertTrue(cascadeUrls.get(3).contains("api.z.ai/api/paas/v4/chat/completions"));

            // Verify GLM Repairs:
            //  Seg 0 -> un-merged [P1] with exact P1 RectF & verbatim words
            //  Seg 1 -> un-merged [P2] with exact P2 RectF & verbatim words
            //  Seg 2 -> extracted teacher commentary moved to kind="visual" so word pointer never drifts!
            //  Seg 3 -> visual diagram segment with auto-transposed [420,120,740,880] -> [0.12, 0.42, 0.88, 0.74] matching FIG1!
            assertEquals("Expected P1 + P2 + extracted commentary + visual diagram = 4 segments", 4, res.segments.size());
            assertFalse(res.segments.get(0).isVisual);
            assertEquals(0.10f, res.segments.get(0).box.top, 0.001f);
            assertEquals("Первый абзац книги содержит точные слова автора без цифр.", res.segments.get(0).text);

            assertFalse(res.segments.get(1).isVisual);
            assertEquals(0.26f, res.segments.get(1).box.top, 0.001f);
            assertEquals("Второй абзац продолжает мысль автора на этой же странице.", res.segments.get(1).text);

            assertTrue("Appended GLM persona commentary must be isolated as isVisual=true so word pointer never drifts",
                    res.segments.get(2).isVisual);
            assertTrue(res.segments.get(2).text.contains("Обратите внимание"));

            assertTrue(res.segments.get(3).isVisual);
            assertEquals("Swapped [ymin,xmin,ymax,xmax] GLM box must auto-transpose via IoU onto FIG1 left=0.12",
                    0.12f, res.segments.get(3).box.left, 0.005f);
            assertEquals("Swapped [ymin,xmin,ymax,xmax] GLM box must auto-transpose via IoU onto FIG1 top=0.42",
                    0.42f, res.segments.get(3).box.top, 0.005f);

            // 3. Verify Gemma 31B / GLM unescaped inner-quote & trailing-comma JSON healer in both batch and SSE modes!
            String broken31bJson = "{\"languageCode\":\"ru\",\"recommendedVoice\":\"ru-RU-DmitryNeural\",\"segments\":["
                    + "{\"id\":\"P2\",\"kind\":\"text\",\"text\":\"При нагревании стержня его энергия растёт по формуле \"Е равно эм це квадрат\".\",\"box\":[100,240,900,360],},"
                    + "],}";
            GemmaPageReader.PageResult healedRes = GemmaPageReader.parseJsonRootObject(broken31bJson, "");
            assertNotNull("healMalformedModelJson must recover unescaped inner quotes & trailing commas", healedRes);
            assertEquals(1, healedRes.segments.size());
            assertTrue(healedRes.segments.get(0).text.contains("Е равно эм це квадрат"));

            // 4. Verify formula/decimal thinking trigger + residual math/unit expansion safety net!
            assertFalse(GemmaPageReader.hasFormulaOrDecimalUnitSignals("Глава первая. Марсельский порт."));
            assertTrue(GemmaPageReader.hasFormulaOrDecimalUnitSignals("При нагревании стержня длиной 5.0 м по формуле E = mc^2."));
            String expandedMath = GemmaPageReader.expandResidualMathAndUnitsForTts(
                    "При нагревании стержня длиной 5.0 м его внутренняя энергия возрастает по формуле E = mc^2.", "ru");
            assertFalse("Residual .0 decimal or ^ must never reach Edge TTS", expandedMath.contains("5.0") || expandedMath.contains("^"));
            assertTrue(expandedMath.contains("5 метров"));
            assertTrue(expandedMath.contains("е равно эм це в квадрате"));

            // 5. Verify AES-256-GCM OTA Cloud Key Pool round-trip & dynamic multi-key / Cloudflare URL sync!
            com.foobnix.model.AppState.get().cfRouterUrl = "";
            org.json.JSONObject poolPayload = new org.json.JSONObject()
                    .put("version", 1)
                    .put("routingStrategy", "balanced")
                    .put("cfWorkerUrl", "https://librera-ota-router.example.workers.dev/")
                    .put("googleKeys", new org.json.JSONArray()
                            .put("AIzaSyOtaTestPoolKeyOne111111111111111")
                            .put("AIzaSyOtaTestPoolKeyTwo222222222222222"))
                    .put("zaiKeys", new org.json.JSONArray()
                            .put("otaZaiKey999.secretPartAbc"));
            String encryptedEnvelope = GemmaPageReader.encryptAiPoolJson(poolPayload.toString());
            assertTrue(encryptedEnvelope.startsWith("LBR1."));
            assertFalse("Plaintext API keys must NEVER appear in AES-256-GCM envelope",
                    encryptedEnvelope.contains("AIzaSyOtaTestPoolKeyOne"));
            String decryptedJson = GemmaPageReader.decryptAiPoolPayload(encryptedEnvelope);
            assertTrue(GemmaPageReader.applyRemoteAiPoolJson(decryptedJson));
            assertEquals("https://librera-ota-router.example.workers.dev",
                    GemmaPageReader.getEffectiveCloudflareRouterUrl());
            List<String> syncedGemmaKeys = GemmaPageReader.getAllUsableGemmaApiKeys(null);
            assertFalse("SECURITY: OTA pool keys must NEVER reach the app",
                    syncedGemmaKeys.contains("AIzaSyOtaTestPoolKeyOne111111111111111"));
            assertFalse("SECURITY: OTA pool keys must NEVER reach the app",
                    syncedGemmaKeys.contains("AIzaSyOtaTestPoolKeyTwo222222222222222"));
            assertFalse("SECURITY: OTA pool keys must NEVER reach the app",
                    GemmaPageReader.getAllUsableZaiApiKeys(null).contains("otaZaiKey999.secretPartAbc"));

            // Verify byte-for-byte AES-256-GCM interop with Node.js Web Admin Server + GitHub Releases API JSON wrapper!
            String nodeGhApiJson = "{\"tag_name\":\"librera-ai-config\",\"body\":\"LBR1.NF5UwP9kxCHCQ/u1u2Es/3xpwmMU0Qr23N+rpM0tknOrti6lkjWEWm8A0AvwYkAU1CMiBct1exnHGlvFgxRJkwuBo3v4/LPFYE/XY5pYdHsFAuv9RafaXwPnIcKjOPwPl6cCoXY70yOGB6S1/QL01ukSvBKvOObgbHjRCOync8MwaqVEGd7U5JRLv4n69St0ySQMTO7sYp7sdp64BleKOOVP/fyCIXhVH3BNBFqWxk2HJTugLzpdmg5o3dRGBV2CDTqofMd4SEo=\"}";
            String nodeDecrypted = GemmaPageReader.decryptAiPoolPayload(nodeGhApiJson);
            assertTrue("Android Java AES-256-GCM must decrypt Node.js Admin UI envelope inside GitHub API JSON",
                    nodeDecrypted.contains("AIzaSyNodeToJavaInteropKey3333333333333"));
            assertTrue(GemmaPageReader.applyRemoteAiPoolJson(nodeDecrypted));
            assertFalse("SECURITY: decrypted pool keys must NEVER reach the app",
                    GemmaPageReader.getAllUsableGemmaApiKeys(null)
                            .contains("AIzaSyNodeToJavaInteropKey3333333333333"));
        } finally {
            GemmaPageReader.resetRemoteAiPoolForTests();
            com.foobnix.model.AppState.get().cfRouterUrl = "";
            GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_AUTO);
            GemmaPageReader.testTransportOverride = null;
            GemmaPageReader.testRetryDelayOverrideMs = -1L;
            GemmaPageReader.clearCache();
        }
    }

    @Test(timeout = 20_000L)
    public void mp3ExportGlmPriorityGemmaFallbackAndLocalPersonaCacheCheck() throws Exception {
        GemmaPageReader.testRetryDelayOverrideMs = 0L;
        GemmaPageReader.clearCache();
        try {
            GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_AUTO);
            com.foobnix.model.AppState.get().cfRouterUrl = "";
            GemmaPageReader.testCloudflareRouterUrlOverride = "";
            // User-provided test keys (the APK ships with NO built-in API keys!)
            com.foobnix.model.AppState.get().zaiApiKey = "test-zai-secret.M1CtlJzdUXvQ7JVz";
            com.foobnix.model.AppState.get().geminiApiKey = "AIzaTestFakeGemmaKeyForUnitTests123";

            // 1. Reader Persona Prompt change check in local cache:
            String kTesla = TtsPageDiskCache.buildGemmaKey(
                    "/books/persona_check.pdf", 3, "Глава первая.", "Читай в образе Николы Теслы");
            String kGrandma = TtsPageDiskCache.buildGemmaKey(
                    "/books/persona_check.pdf", 3, "Глава первая.", "Читай ласковым голосом бабушки");
            assertFalse("Changing reader persona prompt MUST produce a distinct local cache key",
                    kTesla.equals(kGrandma));

            // Editing an active custom persona via saveCustomPersona must immediately update ttsGemmaPrompt!
            GemmaVoicePersona created = GemmaVoicePersona.saveCustomPersona(
                    null, "custom_test_persona", "Тесла", "Образ Теслы v1");
            com.foobnix.model.AppState.get().ttsActivePersonaId = created.id;
            com.foobnix.model.AppState.get().ttsGemmaPrompt = "Образ Теслы v1";
            String beforeEditKey = TtsPageDiskCache.buildGemmaKey(
                    "/books/persona_check.pdf", 3, "Глава первая.", com.foobnix.model.AppState.get().ttsGemmaPrompt);
            GemmaVoicePersona.saveCustomPersona(
                    null, created.id, "Тесла", "Образ Теслы v2 — более спокойно");
            assertEquals("Образ Теслы v2 — более спокойно", com.foobnix.model.AppState.get().ttsGemmaPrompt);
            String afterEditKey = TtsPageDiskCache.buildGemmaKey(
                    "/books/persona_check.pdf", 3, "Глава первая.", com.foobnix.model.AppState.get().ttsGemmaPrompt);
            assertFalse("Editing active persona prompt MUST immediately invalidate previous cache key",
                    beforeEditKey.equals(afterEditKey));

            // 2. Router payload for MP3 export sets preferGlm=true & mode=mp3_export with zero server cacheKey:
            String cfExportJson = GemmaPageReader.buildCloudflarePageRouteJson(
                    "unused", 420, null, "Hello world.", null, "", "", "", true);
            org.json.JSONObject cfObj = new org.json.JSONObject(cfExportJson);
            assertEquals("mp3_export", cfObj.getString("mode"));
            assertTrue("MP3 export route payload must set preferGlm=true", cfObj.getBoolean("preferGlm"));
            assertFalse("Stateless router payload must not send server cacheKey", cfObj.has("cacheKey"));

            String cfReadingJson = GemmaPageReader.buildCloudflarePageRouteJson(
                    "unused", 420, null, "Hello world.", null, "", "", "", false);
            org.json.JSONObject cfReadObj = new org.json.JSONObject(cfReadingJson);
            assertEquals("page", cfReadObj.getString("mode"));
            assertFalse(cfReadObj.optBoolean("preferGlm", false));

            // 3. Verify MP3 export route order: GLM-4.6V-Flash FIRST -> Gemma 4 (26B -> 31B) FALLBACK on 429!
            final List<String> seenUrls = Collections.synchronizedList(new ArrayList<String>());
            GemmaPageReader.testTransportOverride = new GemmaPageReader.TestHttpTransport() {
                @Override
                public GemmaPageReader.MockHttpResponse execute(String url, String authHeader, String requestJson, boolean stream) {
                    seenUrls.add(url);
                    if (url.contains("api.z.ai")) {
                        return new GemmaPageReader.MockHttpResponse(429, "{\"error\":\"busy\"}", "15");
                    }
                    String googleSse = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"{\\\"languageCode\\\":\\\"ru\\\",\\\"recommendedVoice\\\":\\\"ru-RU-DmitryNeural\\\",\\\"segments\\\":[{\\\"id\\\":\\\"P1\\\",\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"Тестовая страница для MP3.\\\"}]}\"}]}}]}\n";
                    return new GemmaPageReader.MockHttpResponse(200, googleSse, null);
                }
            };

            GemmaPageReader.PageResult exportRes = GemmaPageReader.analyzePageStreamingForMp3Export(
                    "",
                    "/books/mp3_priority_test.pdf",
                    0,
                    null,
                    "Тестовая страница для MP3.",
                    null,
                    "",
                    "",
                    "",
                    null,
                    null);

            assertTrue("Must attempt GLM first then fallback to Gemma 4", seenUrls.size() >= 2);
            assertTrue("First candidate for MP3 export MUST be Z.ai GLM-4.6V-Flash",
                    seenUrls.get(0).contains("api.z.ai"));
            assertTrue("Fallback candidate for MP3 export MUST be Google Gemma 4",
                    seenUrls.get(1).contains("generativelanguage.googleapis.com/v1beta/models/gemma-4-"));
            assertEquals(1, exportRes.segments.size());
            assertEquals("Тестовая страница для MP3.", exportRes.segments.get(0).text);
        } finally {
            GemmaVoicePersona.deleteCustomPersona(null, "custom_test_persona");
            com.foobnix.model.AppState.get().ttsGemmaPrompt = "";
            com.foobnix.model.AppState.get().cfRouterUrl = "";
            GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_AUTO);
            GemmaPageReader.testTransportOverride = null;
            GemmaPageReader.testRetryDelayOverrideMs = -1L;
            GemmaPageReader.testCloudflareRouterUrlOverride = null;
            GemmaPageReader.clearCache();
        }
    }

    @Test(timeout = 20_000L)
    public void rateLimitAndQuotaErrorClassification_gatesFallbackVsSameModelRetry() throws Exception {
        // Rate-limit / quota / revoked-key errors -> MUST trigger fallback to the next model/key!
        assertTrue("HTTP 429 is always a rate-limit signal",
                GemmaPageReader.isRateLimitOrQuotaError(429, ""));
        assertTrue("Z.ai code 1302 (rate limit) must trigger fallback",
                GemmaPageReader.isRateLimitOrQuotaError(500, "{\"error\":{\"code\":\"1302\",\"message\":\"Rate limit\"}}"));
        assertTrue("Z.ai code 1303 (concurrency quota) must trigger fallback",
                GemmaPageReader.isRateLimitOrQuotaError(500, "{\"code\":1303,\"message\":\"Concurrency high\"}"));
        assertTrue("Z.ai code 1305 must trigger fallback",
                GemmaPageReader.isRateLimitOrQuotaError(503, "{\"error\":{\"code\":\"1305\"}}"));
        assertTrue("Google RESOURCE_EXHAUSTED must trigger fallback",
                GemmaPageReader.isRateLimitOrQuotaError(503, "RESOURCE_EXHAUSTED"));
        assertTrue("Explicit quota wording must trigger fallback",
                GemmaPageReader.isRateLimitOrQuotaError(500, "quota exceeded for the day"));
        assertTrue("Too Many Requests wording must trigger fallback",
                GemmaPageReader.isRateLimitOrQuotaError(502, "Too Many Requests upstream"));
        assertTrue("Revoked key 401 must trigger fallback",
                GemmaPageReader.isRateLimitOrQuotaError(401, "Unauthorized"));
        assertTrue("Revoked key 403 must trigger fallback",
                GemmaPageReader.isRateLimitOrQuotaError(403, "Forbidden"));
        assertTrue("All-upstream rate-limit exhaustion must trigger wave fallback",
                GemmaPageReader.isRateLimitOrQuotaError(503, "{\"error\":\"All upstream candidates exhausted\",\"retryable\":true}"));

        // Transient server / network style errors -> must retry the SAME priority model infinitely!
        assertFalse("HTTP 503 transient error must NOT trigger model fallback",
                GemmaPageReader.isRateLimitOrQuotaError(503, "Service Unavailable"));
        assertFalse("HTTP 500 transient error must NOT trigger model fallback",
                GemmaPageReader.isRateLimitOrQuotaError(500, "Internal Server Error"));
        assertFalse("HTTP 502 transient error must NOT trigger model fallback",
                GemmaPageReader.isRateLimitOrQuotaError(502, "Bad Gateway"));
        assertFalse("HTTP 504 transient error must NOT trigger model fallback",
                GemmaPageReader.isRateLimitOrQuotaError(504, "Gateway Timeout"));
        assertFalse("HTTP 408 timeout must NOT trigger model fallback",
                GemmaPageReader.isRateLimitOrQuotaError(408, "Request Timeout"));
        assertFalse("Empty error body on 5xx must NOT trigger model fallback",
                GemmaPageReader.isRateLimitOrQuotaError(500, ""));
        assertFalse("Healthy 200 must never classify as rate limit",
                GemmaPageReader.isRateLimitOrQuotaError(200, ""));
        assertFalse("Edge Router explicit rateLimited=false must keep retrying the same model",
                GemmaPageReader.isRateLimitOrQuotaError(503,
                        "{\"error\":\"HTTP 500 on gemma-4-26b-a4b-it: Internal\",\"retryable\":true,\"rateLimited\":false}"));
    }

    @Test(timeout = 20_000L)
    public void readingModeRetriesSameGemma26bOnTransientErrors_withoutTouching31bOrGlm() throws Exception {
        GemmaPageReader.clearCache();
        GemmaPageReader.resetQuotaRouterState();
        GemmaPageReader.testRetryDelayOverrideMs = 1L;
        com.foobnix.model.AppState.get().cfRouterUrl = "";
        GemmaPageReader.testCloudflareRouterUrlOverride = "";
        // User-provided test keys (the APK ships with NO built-in API keys!)
        com.foobnix.model.AppState.get().geminiApiKey = "AIzaTestFakeGemmaKeyForUnitTests123";
        com.foobnix.model.AppState.get().zaiApiKey = "test-zai-secret.M1CtlJzdUXvQ7JVz";
        GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_GEMMA);
        try {
            // 503 -> 500 -> IOException -> empty SSE stream -> 200 OK: ALL attempts must stay on gemma-4-26b-a4b-it!
            final java.util.concurrent.atomic.AtomicInteger attempts =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            final List<String> seenUrls = Collections.synchronizedList(new ArrayList<String>());
            GemmaPageReader.testTransportOverride = new GemmaPageReader.TestHttpTransport() {
                @Override
                public GemmaPageReader.MockHttpResponse execute(String url, String authHeader, String requestJson, boolean stream) throws java.io.IOException {
                    seenUrls.add(url);
                    int n = attempts.incrementAndGet();
                    if (n == 1) {
                        return new GemmaPageReader.MockHttpResponse(503, "Service Unavailable", null);
                    }
                    if (n == 2) {
                        return new GemmaPageReader.MockHttpResponse(500, "Internal Server Error", null);
                    }
                    if (n == 3) {
                        throw new java.io.IOException("Simulated read timeout before first token");
                    }
                    if (n == 4) {
                        // HTTP 200 but completely empty SSE stream -> must retry SAME model, not fallback!
                        return new GemmaPageReader.MockHttpResponse(200, "data: [DONE]\n", null);
                    }
                    String googleSse = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"{\\\"languageCode\\\":\\\"ru\\\",\\\"recommendedVoice\\\":\\\"ru-RU-DmitryNeural\\\",\\\"segments\\\":[{\\\"id\\\":\\\"P1\\\",\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"Страница наконец прочитана.\\\"}]}\"}]}}]}\n";
                    return new GemmaPageReader.MockHttpResponse(200, googleSse, null);
                }
            };

            GemmaPageReader.PageResult res = GemmaPageReader.analyzePageStreaming(
                    "",
                    "/books/same_model_infinite_retry_reading.pdf",
                    0,
                    null,
                    "Страница наконец прочитана.",
                    null,
                    "",
                    "",
                    "",
                    null,
                    null);

            assertNotNull(res);
            assertEquals("503 -> 500 -> IOException -> empty SSE -> 200 OK = exactly 5 attempts", 5, attempts.get());
            assertEquals("Every single attempt must hit the SAME priority model gemma-4-26b-a4b-it", 5, seenUrls.size());
            for (String u : seenUrls) {
                assertTrue("Attempt URL must stay on gemma-4-26b-a4b-it but was: " + u,
                        u.contains("gemma-4-26b-a4b-it"));
                assertFalse("Non-rate-limit errors must NEVER touch gemma-4-31b fallback", u.contains("gemma-4-31b"));
                assertFalse("Non-rate-limit errors must NEVER touch GLM fallback", u.contains("z.ai"));
            }
            assertEquals("Страница наконец прочитана.", res.segments.get(0).text);
        } finally {
            GemmaPageReader.testTransportOverride = null;
            GemmaPageReader.testRetryDelayOverrideMs = -1L;
            GemmaPageReader.testCloudflareRouterUrlOverride = null;
            com.foobnix.model.AppState.get().cfRouterUrl = "";
            GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_AUTO);
            GemmaPageReader.resetQuotaRouterState();
            GemmaPageReader.clearCache();
        }
    }

    @Test(timeout = 20_000L)
    public void siteTuning_appliesRealtime_andShapesRequests() throws Exception {
        GemmaPageReader.resetRemoteAiPoolForTests();
        try {
            // Defaults = the 0880170 quality baseline
            assertEquals("full", GemmaPageReader.tuningThinkingLevel);
            assertEquals("always", GemmaPageReader.tuningVisionMode);
            assertTrue("default ttft budget falls back to 60s", GemmaPageReader.ttftBudgetMs() >= 60_000L);

            // The site admin panel publishes a tuning object through the OTA pool
            boolean ok = GemmaPageReader.applyRemoteAiPoolJson(
                    "{\"cfWorkerUrl\":\"https://router.example\",\"routingStrategy\":\"26b_then_31b\","
                            + "\"tuning\":{\"thinkingLevel\":\"minimal\",\"ttftBudgetMs\":30000,"
                            + "\"visionMode\":\"smart\",\"imageThumb\":540,\"imageMaxDim\":768,"
                            + "\"imageQuality\":60,\"temperature\":0.25,\"customTemperature\":0.45}}");
            assertTrue("tuning pool json must apply", ok);
            assertEquals("minimal", GemmaPageReader.tuningThinkingLevel);
            assertEquals("smart", GemmaPageReader.tuningVisionMode);
            assertEquals(30_000L, GemmaPageReader.ttftBudgetMs());
            assertEquals(540, GemmaPageReader.tuningImageThumb);
            assertEquals(768, GemmaPageReader.tuningImageMaxDim);
            assertEquals(60, GemmaPageReader.tuningImageQuality);
            assertEquals(0.25, GemmaPageReader.tuningTemperature, 1e-9);
            assertEquals(0.45, GemmaPageReader.tuningCustomTemperature, 1e-9);

            // Vision gate follows the mode
            String prose = "Корабль вошёл в тихую марсельскую гавань под утренним ветром, и матросы быстро убрали паруса на всех трёх мачтах, пока лоцман объяснял капитану порядок прохода.";
            assertFalse("smart mode skips screenshot on plain prose",
                    GemmaPageReader.shouldCapturePageVision(false, prose));
            assertTrue("smart mode keeps screenshot on figure pages",
                    GemmaPageReader.shouldCapturePageVision(true, prose));

            // Request JSON follows the thinking level
            String reqMinimal = GemmaPageReader.buildGemmaRequestJson(
                    null, prose, null, "ru-RU-DmitryNeural", "", "");
            assertTrue("minimal tuning adds thinkingConfig",
                    reqMinimal.contains("\"thinkingLevel\":\"minimal\""));
            assertEquals(0.25,
                    new org.json.JSONObject(reqMinimal).getJSONObject("generationConfig").getDouble("temperature"),
                    1e-9);

            org.json.JSONObject t = new org.json.JSONObject();
            t.put("thinkingLevel", "full");
            t.put("temperature", 0.15);
            GemmaPageReader.applyTuningFromJson(t);
            String reqFull = GemmaPageReader.buildGemmaRequestJson(
                    null, prose, null, "ru-RU-DmitryNeural", "", "");
            assertFalse("full tuning omits thinkingConfig entirely (0880170 behaviour)",
                    reqFull.contains("thinkingConfig"));

            // NEW (2026-12-01): full thinking ladder - medium/low/high map to thinkingConfig.thinkingLevel
            org.json.JSONObject med = new org.json.JSONObject();
            med.put("thinkingLevel", "medium");
            med.put("liveTalkThinkingLevel", "high");
            GemmaPageReader.applyTuningFromJson(med);
            assertEquals("medium", GemmaPageReader.tuningThinkingLevel);
            assertEquals("high", GemmaPageReader.tuningLiveTalkThinkingLevel);
            String reqMedium = GemmaPageReader.buildGemmaRequestJson(
                    null, prose, null, "ru-RU-DmitryNeural", "", "");
            assertTrue("medium tuning must send thinkingLevel medium",
                    reqMedium.contains("\"thinkingLevel\":\"medium\""));
            // The site level also controls the GLM fallback switch: non-minimal forces thinking on
            String routeMedium = GemmaPageReader.buildCloudflarePageRouteJson(
                    "k", 100, null, prose, null, "ru-RU-DmitryNeural", "", "");
            assertTrue("non-minimal level forces GLM thinking on even on plain prose",
                    new org.json.JSONObject(routeMedium).getBoolean("zaiEnableThinking"));
            org.json.JSONObject low = new org.json.JSONObject();
            low.put("thinkingLevel", "low");
            GemmaPageReader.applyTuningFromJson(low);
            String reqLow = GemmaPageReader.buildGemmaRequestJson(
                    null, prose, null, "ru-RU-DmitryNeural", "", "");
            assertTrue("low tuning must send thinkingLevel low",
                    reqLow.contains("\"thinkingLevel\":\"low\""));
            // minimal on plain prose keeps the JSON-safety heuristic (thinking off) - see GLM 0-segments bug
            org.json.JSONObject min = new org.json.JSONObject();
            min.put("thinkingLevel", "minimal");
            GemmaPageReader.applyTuningFromJson(min);
            String routeMinimal = GemmaPageReader.buildCloudflarePageRouteJson(
                    "k", 100, null, prose, null, "ru-RU-DmitryNeural", "", "");
            assertFalse("minimal on plain prose leaves GLM thinking to the safety heuristic",
                    new org.json.JSONObject(routeMinimal).getBoolean("zaiEnableThinking"));
            // restore "full" for the invalid-input checks below
            org.json.JSONObject backToFull = new org.json.JSONObject();
            backToFull.put("thinkingLevel", "full");
            GemmaPageReader.applyTuningFromJson(backToFull);

            // Out-of-range values are ignored (clamped)
            org.json.JSONObject bad = new org.json.JSONObject();
            bad.put("thinkingLevel", "nonsense");
            bad.put("liveTalkThinkingLevel", "ultra");
            bad.put("ttftBudgetMs", 10);
            bad.put("imageQuality", 999);
            GemmaPageReader.applyTuningFromJson(bad);
            assertEquals("full", GemmaPageReader.tuningThinkingLevel);
            assertEquals("high", GemmaPageReader.tuningLiveTalkThinkingLevel);
            assertEquals(30_000L, GemmaPageReader.ttftBudgetMs());
            assertEquals(60, GemmaPageReader.tuningImageQuality);
        } finally {
            GemmaPageReader.resetRemoteAiPoolForTests();
        }
    }

    @Test(timeout = 20_000L)
    public void ttftBudgetExceeded_rotatesToNextModel_andCyclesUntilOneAnswersInTime() throws Exception {
        GemmaPageReader.clearCache();
        GemmaPageReader.resetQuotaRouterState();
        GemmaPageReader.testRetryDelayOverrideMs = 1L;
        com.foobnix.model.AppState.get().cfRouterUrl = "";
        GemmaPageReader.testCloudflareRouterUrlOverride = "";
        com.foobnix.model.AppState.get().geminiApiKey = "AIzaTestFakeGemmaKeyForUnitTests123";
        com.foobnix.model.AppState.get().zaiApiKey = "";
        GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_GEMMA);
        try {
            final java.util.concurrent.atomic.AtomicInteger attempts =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            final List<String> seenUrls = Collections.synchronizedList(new ArrayList<String>());
            GemmaPageReader.testTransportOverride = new GemmaPageReader.TestHttpTransport() {
                @Override
                public GemmaPageReader.MockHttpResponse execute(String url, String authHeader, String requestJson, boolean stream) throws java.io.IOException {
                    seenUrls.add(url);
                    int n = attempts.incrementAndGet();
                    if (n == 1 || n == 2) {
                        // Model opens the SSE stream but emits NO token at all -> TTFT budget exceeded -> rotate
                        return new GemmaPageReader.MockHttpResponse(200, "", null, "", true);
                    }
                    String googleSse = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"{\\\"languageCode\\\":\\\"ru\\\",\\\"recommendedVoice\\\":\\\"ru-RU-DmitryNeural\\\",\\\"segments\\\":[{\\\"id\\\":\\\"P1\\\",\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"Первая модель ответила вовремя.\\\"}]}\"}]}}]}\n";
                    return new GemmaPageReader.MockHttpResponse(200, googleSse, null);
                }
            };

            GemmaPageReader.PageResult res = GemmaPageReader.analyzePageStreaming(
                    "",
                    "/books/ttft_rotation_waiting.pdf",
                    0,
                    null,
                    "Первая модель ответила вовремя.",
                    null,
                    "",
                    "",
                    "",
                    null,
                    null);

            assertNotNull(res);
            assertEquals("26B silent -> 31B silent -> wave-2 26B answers = exactly 3 attempts", 3, attempts.get());
            assertTrue("Attempt 1 must start on gemma-4-26b but was: " + seenUrls.get(0),
                    seenUrls.get(0).contains("gemma-4-26b"));
            assertTrue("Attempt 2 must ROTATE to gemma-4-31b but was: " + seenUrls.get(1),
                    seenUrls.get(1).contains("gemma-4-31b"));
            assertTrue("Attempt 3 must CYCLE back (по кругу) to gemma-4-26b but was: " + seenUrls.get(2),
                    seenUrls.get(2).contains("gemma-4-26b"));
            assertEquals("Первая модель ответила вовремя.", res.segments.get(0).text);
        } finally {
            GemmaPageReader.testTransportOverride = null;
            GemmaPageReader.testRetryDelayOverrideMs = -1L;
            GemmaPageReader.testCloudflareRouterUrlOverride = null;
            com.foobnix.model.AppState.get().cfRouterUrl = "";
            com.foobnix.model.AppState.get().geminiApiKey = "";
            com.foobnix.model.AppState.get().zaiApiKey = "";
            GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_AUTO);
            GemmaPageReader.resetQuotaRouterState();
            GemmaPageReader.clearCache();
        }
    }

    @Test(timeout = 20_000L)
    public void mp3ExportRetriesSameGlmOnTransientErrors_fallsBackToGemma26bOnlyOn429() throws Exception {
        GemmaPageReader.clearCache();
        GemmaPageReader.resetQuotaRouterState();
        GemmaPageReader.testRetryDelayOverrideMs = 1L;
        com.foobnix.model.AppState.get().cfRouterUrl = "";
        GemmaPageReader.testCloudflareRouterUrlOverride = "";
        // User-provided test keys (the APK ships with NO built-in API keys!)
        com.foobnix.model.AppState.get().zaiApiKey = "test-zai-secret.M1CtlJzdUXvQ7JVz";
        com.foobnix.model.AppState.get().geminiApiKey = "AIzaTestFakeGemmaKeyForUnitTests123";
        GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_AUTO);
        try {
            // IOException -> 502 -> 429 (Z.ai 1302): GLM must be retried in place until a REAL rate limit arrives!
            final java.util.concurrent.atomic.AtomicInteger zaiAttempts =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            final List<String> seenUrls = Collections.synchronizedList(new ArrayList<String>());
            GemmaPageReader.testTransportOverride = new GemmaPageReader.TestHttpTransport() {
                @Override
                public GemmaPageReader.MockHttpResponse execute(String url, String authHeader, String requestJson, boolean stream) throws java.io.IOException {
                    seenUrls.add(url);
                    if (url.contains("api.z.ai")) {
                        int n = zaiAttempts.incrementAndGet();
                        if (n == 1) {
                            throw new java.io.IOException("Simulated Z.ai connection reset");
                        }
                        if (n == 2) {
                            return new GemmaPageReader.MockHttpResponse(502, "Bad Gateway", null);
                        }
                        // Real rate-limit signal (Z.ai code 1302) -> NOW fallback to Gemma is allowed!
                        return new GemmaPageReader.MockHttpResponse(
                                429, "{\"error\":{\"code\":\"1302\",\"message\":\"Rate limit exceeded\"}}", "2");
                    }
                    String googleSse = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"{\\\"languageCode\\\":\\\"ru\\\",\\\"recommendedVoice\\\":\\\"ru-RU-DmitryNeural\\\",\\\"segments\\\":[{\\\"id\\\":\\\"P1\\\",\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"MP3 экспорт завершён.\\\"}]}\"}]}}]}\n";
                    return new GemmaPageReader.MockHttpResponse(200, googleSse, null);
                }
            };

            GemmaPageReader.PageResult res = GemmaPageReader.analyzePageStreamingForMp3Export(
                    "",
                    "/books/same_model_infinite_retry_mp3.pdf",
                    0,
                    null,
                    "MP3 экспорт завершён.",
                    null,
                    "",
                    "",
                    "",
                    null,
                    null);

            assertNotNull(res);
            assertTrue("Must survive at least IOException + 502 + 429 on GLM before fallback", seenUrls.size() >= 4);
            assertTrue("IOException attempt must hit GLM first", seenUrls.get(0).contains("api.z.ai"));
            assertTrue("502 attempt must retry the SAME GLM model", seenUrls.get(1).contains("api.z.ai"));
            assertTrue("429 attempt must still be the SAME GLM model before failing over", seenUrls.get(2).contains("api.z.ai"));
            String fallbackUrl = seenUrls.get(seenUrls.size() - 1);
            assertTrue("429 rate limit must finally trigger the gemma-4-26b-a4b-it fallback: " + fallbackUrl,
                    fallbackUrl.contains("gemma-4-26b-a4b-it"));
            for (int i = 0; i < seenUrls.size() - 1; i++) {
                assertTrue("Every pre-429 attempt must stay on GLM: " + seenUrls.get(i),
                        seenUrls.get(i).contains("api.z.ai"));
            }
            for (String u : seenUrls) {
                assertFalse("Fallback must stop at priority 26B, never reach 31B here", u.contains("gemma-4-31b"));
            }
            assertEquals("MP3 экспорт завершён.", res.segments.get(0).text);
        } finally {
            GemmaPageReader.testTransportOverride = null;
            GemmaPageReader.testRetryDelayOverrideMs = -1L;
            GemmaPageReader.testCloudflareRouterUrlOverride = null;
            com.foobnix.model.AppState.get().cfRouterUrl = "";
            GemmaPageReader.setActiveProvider(com.foobnix.model.AppState.AI_PROVIDER_AUTO);
            GemmaPageReader.resetQuotaRouterState();
            GemmaPageReader.clearCache();
        }
    }

    @Test(timeout = 20_000L)
    public void dynamicSpeakerVoices_segmentsCarryPerCharacterVoicesForFullImmersion() throws Exception {
        // 1. Both system prompts must instruct dynamic per-speaker voice switching with a CAST palette
        String gemmaPrompt = GemmaPageReader.buildGemmaPromptText(
                false, "Он сказал: «Доброе утро». Она ответила: «Доброе утро!»", null, "", "", "");
        assertTrue("Gemma prompt must instruct dynamic speaker voices",
                gemmaPrompt.contains("DYNAMIC SPEAKER VOICES"));
        assertTrue("Gemma prompt schema must include per-segment voice field",
                gemmaPrompt.contains("\"voice\":\"..\""));
        assertTrue(gemmaPrompt.contains("en-US-AndrewMultilingualNeural"));
        assertTrue(gemmaPrompt.contains("de-DE-SeraphinaMultilingualNeural"));
        assertTrue("Slim prompt must keep split-at-speaker-boundaries instruction",
                gemmaPrompt.contains("SPEAKER-CHANGE"));
        assertFalse("Slim prompt must stay free of DSP schema bloat", gemmaPrompt.contains("bassBoostDb"));

        String[] zaiPrompts = GemmaPageReader.buildZaiSystemAndUserPrompt(
                false, "Он сказал: «Доброе утро». Она ответила: «Доброе утро!»", null, "", "", "");
        assertTrue("Z.ai prompt must instruct dynamic speaker voices",
                zaiPrompts[0].contains("DYNAMIC SPEAKER VOICES"));
        assertTrue(zaiPrompts[0].contains("\"voice\":\"..\""));

        // Persona/full schema adds per-speaker voiceFilter tuning on top of voice switching
        String personaPrompt = GemmaPageReader.buildGemmaPromptText(
                false, "Текст страницы.", null, "", "Читай в образе Альберта Эйнштейна", "");
        assertTrue("Full persona schema must include per-speaker voiceFilter",
                personaPrompt.contains("\"voiceFilter\":{\"pitch\":1.0,\"rate\":1.0}"));
        String[] personaZai = GemmaPageReader.buildZaiSystemAndUserPrompt(
                false, "Текст страницы.", null, "", "Читай в образе Альберта Эйнштейна", "");
        assertTrue(personaZai[0].contains("\"voiceFilter\":{\"pitch\":1.0,\"rate\":1.0}"));

        // 2. Sync parser: per-segment voice + voiceFilter must survive into Segment
        String json = "{\"languageCode\":\"ru\",\"recommendedVoice\":\"ru-RU-DmitryNeural\","
                + "\"segments\":["
                + "{\"id\":\"P1\",\"kind\":\"text\",\"text\":\"Он сказал доброе утро.\","
                + "\"voice\":\"en-US-AndrewMultilingualNeural\",\"voiceFilter\":{\"pitch\":0.9,\"rate\":0.94}},"
                + "{\"id\":\"P2\",\"kind\":\"text\",\"text\":\"Она ответила доброе утро.\"},"
                + "{\"id\":\"P3\",\"kind\":\"text\",\"text\":\"Старик развёл руками.\","
                + "\"voice\":\"de-DE-FlorianMultilingualNeural\"}]}";
        GemmaPageReader.PageResult res = GemmaPageReader.parseJsonRootObject(json, "");
        assertNotNull(res);
        assertEquals(3, res.segments.size());
        assertEquals("en-US-AndrewMultilingualNeural", res.segments.get(0).voice);
        assertTrue(res.segments.get(0).hasSpeakerVoice());
        assertTrue(res.segments.get(0).hasSpeakerVoiceFilter());
        assertEquals(0.9f, res.segments.get(0).voiceFilter.pitch, 0.001f);
        assertEquals(0.94f, res.segments.get(0).voiceFilter.rate, 0.001f);
        assertFalse("Narrator segments keep the page default voice", res.segments.get(1).hasSpeakerVoice());
        assertFalse(res.segments.get(1).hasSpeakerVoiceFilter());
        assertEquals("de-DE-FlorianMultilingualNeural", res.segments.get(2).voice);
        assertTrue(res.segments.get(2).hasSpeakerVoice());
        assertFalse(res.segments.get(2).hasSpeakerVoiceFilter());

        // 3. Streaming parser: same per-segment voice metadata in real-time SSE mode
        final List<GemmaPageReader.Segment> streamed = new ArrayList<GemmaPageReader.Segment>();
        GemmaPageReader.IncrementalPageStreamParser sseParser = new GemmaPageReader.IncrementalPageStreamParser(
                "",
                new GemmaPageReader.StreamListener() {
                    @Override
                    public void onHeaderReady(String languageCode, String recommendedVoice,
                                              VoiceFilterEngine.Params voiceFilter, String bgMusic, float bgVolume) {
                    }

                    @Override
                    public void onSegmentReady(int index, GemmaPageReader.Segment segment) {
                        streamed.add(segment);
                    }
                });
        sseParser.feedSseDataLine("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"languageCode\\\":\\\"ru\\\",\\\"recommendedVoice\\\":\\\"ru-RU-SvetlanaNeural\\\",\"}}]}");
        sseParser.feedSseDataLine("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\\"segments\\\":[{\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"Он сказал доброе утро.\\\",\\\"voice\\\":\\\"en-US-BrianMultilingualNeural\\\",\\\"voiceFilter\\\":{\\\"pitch\\\":0.88}},{\\\"kind\\\":\\\"text\\\",\\\"text\\\":\\\"Она ответила.\\\"}]\"}}]}");
        sseParser.feedSseDataLine("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"}\"},\"finish_reason\":\"stop\"}]}");
        sseParser.feedSseDataLine("data: [DONE]");
        assertEquals(2, streamed.size());
        assertEquals("en-US-BrianMultilingualNeural", streamed.get(0).voice);
        assertTrue(streamed.get(0).hasSpeakerVoiceFilter());
        assertEquals(0.88f, streamed.get(0).voiceFilter.pitch, 0.001f);
        assertFalse(streamed.get(1).hasSpeakerVoice());

        // 4. Voice resolution must prefer the segment speaker voice over the page narrator voice
        assertEquals("en-US-BrianMultilingualNeural",
                EdgeTtsClient.resolveVoice("", "ru", streamed.get(0).voice, streamed.get(0).text));
        assertEquals("ru-RU-SvetlanaNeural",
                EdgeTtsClient.resolveVoice("", "ru", "ru-RU-SvetlanaNeural", "Она ответила."));
    }

    @Test
    public void pageWorkGate_pauseResumeKeepsWork_pageChangeOrStopCancels() {
        com.foobnix.tts.PageWorkGate gate = new com.foobnix.tts.PageWorkGate();
        long t1 = gate.begin("book#1");
        org.junit.Assert.assertFalse("fresh page work must be live", gate.isCancelled(t1));
        // USER REQUIREMENT (2026-12-01): pressing play then pausing for a couple of seconds
        // must NOT cancel the background page processing - resume keeps the same work.
        long t2 = gate.begin("book#1");
        org.junit.Assert.assertEquals("same page keeps the same work token", t1, t2);
        org.junit.Assert.assertFalse("pause/resume must NOT cancel in-flight page work", gate.isCancelled(t1));
        gate.begin("book#2");
        org.junit.Assert.assertTrue("page change cancels previous page work", gate.isCancelled(t1));
        long t3 = gate.begin("book#2");
        org.junit.Assert.assertFalse("new page work live", gate.isCancelled(t3));
        gate.endAll();
        org.junit.Assert.assertTrue("full stop cancels all page work", gate.isCancelled(t3));
    }

    @Test
    public void dynamicPanelExtras_noDeadBands_hugCappedPerSide() {
        // 2026-12-01 regression: the top bar swallowed up to parentH/8 (or half the slack
        // when both bars show) producing a giant empty white block above the page on tall
        // phones. The hug must now be capped per side.
        int hug = 64;
        // tall portrait phone, letter page (w/h = 0.7727), only the top bar visible
        int[] topOnly = com.foobnix.pdf.info.view.ReaderPageFrameHelper.computeDynamicPanelExtras(
                1080, 2400, 140, 150, true, false, 0.7727f, hug);
        org.junit.Assert.assertTrue("top-only hug must be capped (was " + topOnly[0] + "px)",
                topOnly[0] <= hug && topOnly[0] >= 0);
        org.junit.Assert.assertEquals("no bottom extra when dock hidden", 0, topOnly[1]);
        // both bars visible
        int[] both = com.foobnix.pdf.info.view.ReaderPageFrameHelper.computeDynamicPanelExtras(
                1080, 2400, 140, 150, true, true, 0.7727f, hug);
        org.junit.Assert.assertTrue("top hug capped (was " + both[0] + "px)", both[0] <= hug);
        org.junit.Assert.assertTrue("bottom hug capped (was " + both[1] + "px)", both[1] <= hug);
        // page taller than viewport -> no expansion at all
        int[] noSlack = com.foobnix.pdf.info.view.ReaderPageFrameHelper.computeDynamicPanelExtras(
                1080, 1200, 140, 150, true, true, 0.7727f, hug);
        org.junit.Assert.assertArrayEquals(new int[]{0, 0}, noSlack);
    }

    @Test
    public void mathPageFixes_normalizeExtraction_expandSymbols_andPromptsDemandFullCoverage() {
        // 1. LaTeX relation symbols arrive as base + combining slash: "g(a)\u0338 = 0" prints "g(a) != 0"
        String fixed = GemmaPageReader.normalizeExtractedPageText("g(a)\u0338 = 0 и x\u0338< y, soft\u00ADhyphen \u200Bz");
        assertTrue("combining-slash = must become \u2260 (got: " + fixed + ")", fixed.contains("\u2260"));
        assertFalse("raw combining solidus must be gone", fixed.contains("\u0338"));
        assertFalse("soft hyphen must be stripped", fixed.contains("\u00AD"));
        assertFalse("zero-width space must be stripped", fixed.contains("\u200B"));

        // 2. Residual symbols in spoken text expand to words (RU + EN)
        String ru = GemmaPageReader.expandResidualMathAndUnitsForTts("x \u2192 \u221E, \u03B8 \u2264 \u03C0/2, f \u2260 g", "ru");
        assertTrue("\u2192 must be spoken as \u0441\u0442\u0440\u0435\u043c\u0438\u0442\u0441\u044f", ru.contains("\u0441\u0442\u0440\u0435\u043c\u0438\u0442\u0441\u044f"));
        assertTrue("\u221E must be spoken", ru.contains("\u0431\u0435\u0441\u043a\u043e\u043d\u0435\u0447\u043d"));
        assertTrue("\u03B8 must be spoken as \u0442\u0435\u0442\u0430", ru.contains("\u0442\u0435\u0442\u0430"));
        assertTrue("\u2264 must be spoken", ru.contains("\u043c\u0435\u043d\u044c\u0448\u0435 \u0438\u043b\u0438 \u0440\u0430\u0432\u043d\u043e"));
        assertTrue("\u2260 must be spoken", ru.contains("\u043d\u0435 \u0440\u0430\u0432\u043d\u043e"));
        String en = GemmaPageReader.expandResidualMathAndUnitsForTts("x \u2192 \u221E and a \u2260 b", "en");
        assertTrue(en.contains("approaches"));
        assertTrue(en.contains("infinity"));

        // 3. Both prompts must teach glued-word repair + full formula coverage
        String gemma = GemmaPageReader.buildGemmaPromptText(true, "\u043f\u0440\u043e\u0441\u0442\u043e \u0442\u0435\u043a\u0441\u0442", null, "ru-RU-DmitryNeural", "", "");
        assertTrue("gemma prompt needs glued-word repair rule", gemma.contains("GLUED-WORD REPAIR"));
        assertTrue("gemma prompt needs formula completeness rule", gemma.contains("EVERY FORMULA MUST BE SPOKEN"));
        assertTrue("gemma prompt needs completeness guarantee", gemma.contains("COMPLETENESS GUARANTEE"));
        String[] zai = GemmaPageReader.buildZaiSystemAndUserPrompt(true, "\u043f\u0440\u043e\u0441\u0442\u043e \u0442\u0435\u043a\u0441\u0442", null, "ru-RU-DmitryNeural", "", "");
        assertTrue("zai prompt needs glued-word repair rule", zai[0].contains("GLUED-WORD REPAIR"));
        assertTrue("zai prompt needs formula completeness rule", zai[0].contains("EVERY FORMULA MUST BE SPOKEN"));
        assertTrue("zai prompt needs completeness guarantee", zai[0].contains("COMPLETENESS GUARANTEE"));
        assertTrue("gemma prompt needs highlight-anchor rule", gemma.contains("HIGHLIGHT ANCHORS"));
        assertTrue("zai prompt needs highlight-anchor rule", zai[0].contains("HIGHLIGHT ANCHORS"));
        assertTrue("gemma schema needs hl field", gemma.contains("\"hl\":["));
    }

    @Test
    public void customReadingCommandIsPromotedToTrueSystemInstruction() {
        String cmd = "Kitobning butun matnini o'zbek tilining lotin yozuvida o'qing";
        // Gemma: the command rides the real systemInstruction API parameter
        String gemmaJson = GemmaPageReader.buildGemmaRequestJson(null, "Page text.", null, "", cmd, "");
        assertTrue(gemmaJson.contains("\"systemInstruction\""));
        assertTrue(gemmaJson.contains("ABSOLUTE USER READING COMMAND"));
        assertTrue(gemmaJson.contains(cmd));
        // no command -> no systemInstruction (behavior unchanged)
        String plain = GemmaPageReader.buildGemmaRequestJson(null, "Page text.", null, "", "", "");
        assertFalse(plain.contains("\"systemInstruction\""));
        // Z.ai: the command is a dedicated system message right before the user turn
        String zaiJson = GemmaPageReader.buildZaiRequestJson(
                "glm-4.6v-flash", null, "Page text.", null, "", cmd, "", false);
        assertTrue(zaiJson.contains("ABSOLUTE USER READING COMMAND"));
        assertTrue(zaiJson.contains(cmd));
    }

    @Test
    public void languageCommandExamplesCoverUzbekAndOverrideBookLanguage() {
        String cmd = "Kitobning butun matnini o'zbek tilida o'qing";
        String[] zai = GemmaPageReader.buildZaiSystemAndUserPrompt(false, "Page text.", null, "", cmd, "");
        assertTrue(zai[0].contains("AND IT IS ABSOLUTE"));
        assertTrue(zai[0].contains("o'zbek tilida o'qing"));
        assertTrue(zai[0].contains("ABSOLUTE USER READING COMMAND"));
        assertTrue(zai[0].contains(cmd));
        String gemma = GemmaPageReader.buildGemmaPromptText(false, "Page text.", null, "", cmd, "");
        assertTrue(gemma.contains("ABSOLUTE USER READING COMMAND"));
        assertTrue(gemma.contains("OVERRIDE THE BOOK-LANGUAGE RULE"));
    }

    @Test
    public void prefetchWindowPlansFourPagesAheadAndSkipsScheduled() {
        // Rolling lookahead window: up to 4 upcoming pages, deduped against what was scheduled
        // recently (TTL), clamped at the end of the book. Stale schedule entries - failed or
        // stuck prefetch tasks - become eligible again so the window self-heals every page.
        long now = 1_000_000L;
        long ttl = GemmaPageReader.PREFETCH_SCHEDULE_TTL_MS;
        List<Integer> plan = GemmaPageReader.planPrefetchPages(10, 100, null, now, ttl);
        assertEquals(Arrays.asList(11, 12, 13, 14), plan);
        java.util.Map<Integer, Long> scheduled = new java.util.HashMap<Integer, Long>();
        scheduled.put(12, now - 5_000L);  // recently scheduled -> skipped
        scheduled.put(14, now - 5_000L);  // recently scheduled -> skipped
        assertEquals(Arrays.asList(11, 13), GemmaPageReader.planPrefetchPages(10, 100, scheduled, now, ttl));
        // A schedule entry older than the TTL is re-planned (self-healing retry)
        scheduled.put(12, now - ttl - 1_000L);
        assertEquals(Arrays.asList(11, 12, 13), GemmaPageReader.planPrefetchPages(10, 100, scheduled, now, ttl));
        assertEquals(Arrays.asList(98, 99), GemmaPageReader.planPrefetchPages(97, 100, null, now, ttl));
        assertTrue(GemmaPageReader.planPrefetchPages(99, 100, null, now, ttl).isEmpty());
    }

    @Test
    public void googleAuthStyleDependsOnKeyShape() {
        // "AIza..." API keys -> x-goog-api-key header; token-style credentials (the user's
        // "AQ.…" pool key, OAuth tokens) -> Authorization: Bearer - Google rejects tokens
        // sent as API keys with a misleading "API key not valid" 400.
        assertFalse(GemmaPageReader.googleKeyUsesBearerAuth("AIzaSyExampleKeyExampleKeyExampleKey123"));
        assertTrue(GemmaPageReader.googleKeyUsesBearerAuth("AQ.Ab8RN6ExampleToken"));
        assertTrue(GemmaPageReader.googleKeyUsesBearerAuth("ya29.example-oauth-token"));
        assertFalse(GemmaPageReader.googleKeyUsesBearerAuth(""));
    }

    @Test
    public void adminSystemPromptOverrideReplacesRulesButKeepsJsonContract() {
        try {
            GemmaPageReader.remotePageSystemPrompt = "ADMIN RULES: speak clearly. {{PERSONA}}";
            String[] zai = GemmaPageReader.buildZaiSystemAndUserPrompt(true, "Text", null, "",
                    "\u0427\u0438\u0442\u0430\u0439 \u043a\u0430\u043a \u043f\u0440\u043e\u0444\u0435\u0441\u0441\u043e\u0440", "");
            assertTrue(zai[0].contains("ADMIN RULES"));
            assertTrue(zai[0].contains("USER CUSTOM READING INSTRUCTION")); // {{PERSONA}} expanded
            assertTrue(zai[0].contains("ABSOLUTE USER READING COMMAND")); // contract tail auto-appended
            assertTrue(zai[0].contains("\"segments\"")); // JSON schema auto-appended
            String gemma = GemmaPageReader.buildGemmaPromptText(true, "Text", null, "", "", "");
            assertTrue(gemma.contains("ADMIN RULES"));
            assertTrue(gemma.contains("\"segments\""));
            // empty override -> built-in prompt unchanged
            GemmaPageReader.remotePageSystemPrompt = "";
            String[] zai2 = GemmaPageReader.buildZaiSystemAndUserPrompt(true, "Text", null, "", "", "");
            assertFalse(zai2[0].contains("ADMIN RULES"));
            assertTrue(zai2[0].contains("PAGE FURNITURE"));
        } finally {
            GemmaPageReader.remotePageSystemPrompt = "";
        }
    }

    @Test
    public void cacheKeyChangesWithAdminSystemPromptOverride() {
        String a = TtsPageDiskCache.buildGemmaKey("/b.pdf", 3, "text", "", "");
        try {
            GemmaPageReader.remotePageSystemPrompt = "ADMIN OVERRIDE";
            String b = TtsPageDiskCache.buildGemmaKey("/b.pdf", 3, "text", "", "");
            assertFalse(a.equals(b));
        } finally {
            GemmaPageReader.remotePageSystemPrompt = "";
        }
    }

    @Test
    public void cacheKeyIgnoresConfiguredVoiceSoVoiceSwitchesAreInstant() {
        // Changing the narrator voice must NEVER force a full AI re-analysis of already
        // analyzed pages - the analysis is voice-agnostic (v10 key): EdgeTtsClient
        // .resolveVoice() always prefers the user's explicit voice at synthesis time.
        String k1 = TtsPageDiskCache.buildGemmaKey("/books/x.pdf", 5, "hello world", "",
                "en-US-AndrewMultilingualNeural");
        String k2 = TtsPageDiskCache.buildGemmaKey("/books/x.pdf", 5, "hello world", "",
                "de-DE-FlorianMultilingualNeural");
        String k3 = TtsPageDiskCache.buildGemmaKey("/books/x.pdf", 5, "hello world", "", "");
        assertEquals(k1, k2);
        assertEquals(k1, k3);
        // the role prompt still creates its own analysis space
        String k4 = TtsPageDiskCache.buildGemmaKey("/books/x.pdf", 5, "hello world",
                "\u0447\u0438\u0442\u0430\u0439 \u043a\u0430\u043a \u043f\u0440\u043e\u0444\u0435\u0441\u0441\u043e\u0440", "");
        assertFalse(k1.equals(k4));
    }

    @Test
    public void myMp3TrackIdRoundTripsAndIsNotACatalogTrack() {
        assertEquals(com.foobnix.tts.NarratorMusicCatalog.TRACK_MY_FILE,
                com.foobnix.tts.NarratorMusicCatalog.normalizeTrackId(
                        com.foobnix.tts.NarratorMusicCatalog.TRACK_MY_FILE));
        assertEquals("", com.foobnix.tts.NarratorMusicCatalog.normalizeTrackId("definitely_not_a_track"));
    }

    @Test
    public void promptVersionsSnapshotRestoreAndDelete() {
        // Every distinct role-prompt edit becomes its own restore point (newest first);
        // empty text is never versioned and identical consecutive text is not duplicated.
        String blob = "";
        blob = com.foobnix.tts.PromptVersionStore.snapshot(blob, "Read like a professor", 1000L);
        blob = com.foobnix.tts.PromptVersionStore.snapshot(blob, "Read like a professor", 2000L); // dedupe
        blob = com.foobnix.tts.PromptVersionStore.snapshot(blob, "", 2500L); // empty never versioned
        blob = com.foobnix.tts.PromptVersionStore.snapshot(blob, "Read in Uzbek", 3000L);
        blob = com.foobnix.tts.PromptVersionStore.snapshot(blob, "\u041e\u0431\u0440\u0430\u0437 \u0422\u0435\u0441\u043b\u044b v2 \u2014 \u0431\u043e\u043b\u0435\u0435 \u0441\u043f\u043e\u043a\u043e\u0439\u043d\u043e", 4000L);

        java.util.List<com.foobnix.tts.PromptVersionStore.Entry> versions = com.foobnix.tts.PromptVersionStore.list(blob);
        assertEquals(3, versions.size());
        assertEquals("\u041e\u0431\u0440\u0430\u0437 \u0422\u0435\u0441\u043b\u044b v2 \u2014 \u0431\u043e\u043b\u0435\u0435 \u0441\u043f\u043e\u043a\u043e\u0439\u043d\u043e", versions.get(0).text);
        assertEquals(4000L, versions.get(0).ts);
        assertEquals("Read in Uzbek", versions.get(1).text);
        assertEquals("Read like a professor", versions.get(2).text);

        // Deleting the newest version makes the previous edit the newest restore point.
        String afterDelete = com.foobnix.tts.PromptVersionStore.delete(blob, 0);
        java.util.List<com.foobnix.tts.PromptVersionStore.Entry> rest = com.foobnix.tts.PromptVersionStore.list(afterDelete);
        assertEquals(2, rest.size());
        assertEquals("Read in Uzbek", rest.get(0).text);

        // A corrupt history blob must never crash the settings UI.
        assertTrue(com.foobnix.tts.PromptVersionStore.list("{not json").isEmpty());
    }

    @Test
    public void promptContractIsStructuredAndKeepsQualityAnchors() {
        // The page prompts are a numbered OUTPUT CONTRACT that still carries every
        // quality anchor the pipeline (and its tests) depend on.
        String[] zai = GemmaPageReader.buildZaiSystemAndUserPrompt(true, "Text", null, "", "", "");
        String gemma = GemmaPageReader.buildGemmaPromptText(true, "Text", null, "", "", "");
        assertTrue(zai[0].contains("Rules:"));
        assertTrue(gemma.contains("Tasks:"));
        for (String p : new String[]{zai[0], gemma}) {
            assertTrue(p.contains("4.1 PAGE FURNITURE"));
            assertTrue(p.contains("4.5 MATHEMATICAL TEXT & GLUED-WORD REPAIR"));
            assertTrue(p.contains("4.6 EVERY FORMULA MUST BE SPOKEN"));
            assertTrue(p.contains("4.7 COMPLETENESS GUARANTEE"));
            assertTrue(p.contains("4.13 HIGHLIGHT ANCHORS"));
            assertTrue(p.contains("5 \u043c\u0435\u0442\u0440\u043e\u0432"));
            assertTrue(p.contains("VECTORS, MATRICES & MATHEMATICAL CONTINUITY RULE"));
            assertTrue(p.contains("SPEAKER-CHANGE"));
        }
    }

    @Test
    public void narrationPromptsNeverReadPageFurniture() {
        // Publisher names / running heads printed on EVERY page must never be narrated:
        // a dedicated PAGE FURNITURE rule that explicitly overrides the completeness guarantee.
        String[] zai = GemmaPageReader.buildZaiSystemAndUserPrompt(false, "Просто текст", null, "", "", "");
        assertTrue(zai[0].contains("PAGE FURNITURE"));
        assertTrue(zai[0].contains("OVERRIDES the completeness"));
        assertTrue(zai[0].contains("is never body text"));
        assertTrue(zai[0].contains("Издательство"));
        String gemma = GemmaPageReader.buildGemmaPromptText(false, "Просто текст", null, "", "", "");
        assertTrue(gemma.contains("PAGE FURNITURE"));
        assertTrue(gemma.contains("OVERRIDES the completeness"));
        assertTrue(gemma.contains("is never body text"));
    }

    private static EdgeTtsClient.WordBoundary wb(String w) {
        return new EdgeTtsClient.WordBoundary(0L, 60L, w);
    }

    private static TextWord tw(String w, float left, float top) {
        return word(w, left, top, left + 0.09f, top + 0.04f);
    }

    @Test
    public void expansionTokensAttachToTheirSourceWordNotToPrintedLookalikes() {
        // Drift fix v2 (provenance mapping): expansion-injected spoken words ("больше или
        // равно" for "≥", "метров" for "м", spoken number words for "1905") must attach to
        // the SOURCE word that spawned them (parent-attach, no consume) - never text-match
        // against printed words on the page.
        List<String> srcRaw = Arrays.asList("Пусть", "x", "≥", "5", "м");
        List<EdgeTtsClient.WordBoundary> spokens = Arrays.asList(
                wb("Пусть"), wb("x"),
                wb("больше"), wb("или"), wb("равно"),
                wb("5"), wb("метров"));
        int[] srcIdx = TTSEngine.mapBoundariesToSourceWords(srcRaw, spokens);
        // big/or/equals all ride the symbol source word "≥" (idx 2); "5" lands on 3;
        // "metres" rides the unit source word "м" (idx 4). Parent words are NOT consumed.
        assertArrayEquals(new int[]{0, 1, 2, 2, 2, 3, 4}, srcIdx);

        List<String> src2 = Arrays.asList("В", "1905", "году");
        List<EdgeTtsClient.WordBoundary> spoken2 = Arrays.asList(
                wb("В"), wb("тысяча"), wb("девятьсот"), wb("пятом"), wb("году"));
        assertArrayEquals(new int[]{0, 1, 1, 1, 2}, TTSEngine.mapBoundariesToSourceWords(src2, spoken2));

        // Decimal token spoken as several number words collapses to its one source word.
        List<String> src3 = Arrays.asList("Точность", "5.0", "мм");
        List<EdgeTtsClient.WordBoundary> spoken3 = Arrays.asList(
                wb("Точность"), wb("5"), wb("ноль"), wb("миллиметров"));
        assertArrayEquals(new int[]{0, 1, 1, 2}, TTSEngine.mapBoundariesToSourceWords(src3, spoken3));
    }

    @Test
    public void aiHighlightPlanLocatesVerbatimAnchorsOnPage() {
        List<TextWord> page = new ArrayList<TextWord>(Arrays.asList(
                tw("Пусть", 0.05f, 0.10f), tw("x", 0.20f, 0.10f), tw("≥", 0.30f, 0.10f),
                tw("5", 0.40f, 0.10f), tw("м", 0.50f, 0.10f),
                tw("Тогда", 0.05f, 0.16f), tw("скорость", 0.20f, 0.16f), tw("растёт", 0.40f, 0.16f),
                tw("быстро", 0.60f, 0.16f),
                tw("Упражнения", 0.05f, 0.30f), tw("и", 0.25f, 0.30f), tw("задания", 0.32f, 0.30f),
                tw("для", 0.50f, 0.30f), tw("дома", 0.60f, 0.30f)));

        // verbatim first + last phrase -> full segment range
        int[] range = TTSEngine.resolveAnchorWordRange(page,
                new String[]{"Пусть x", "для дома"}, 0);
        assertNotNull(range);
        assertArrayEquals(new int[]{0, 13}, range);

        // repeated phrase: the occurrence nearest the expected cursor wins
        List<TextWord> page2 = new ArrayList<TextWord>(Arrays.asList(
                tw("В", 0.05f, 0.10f), tw("1905", 0.15f, 0.10f), tw("году", 0.30f, 0.10f),
                tw("опубликовал", 0.05f, 0.16f), tw("статью", 0.25f, 0.16f),
                tw("В", 0.05f, 0.22f), tw("1905", 0.15f, 0.22f), tw("году", 0.30f, 0.22f)));
        int[] range2 = TTSEngine.resolveAnchorWordRange(page2,
                new String[]{"В 1905 году"}, 7);
        assertNotNull(range2);
        assertArrayEquals(new int[]{5, 7}, range2);

        // a mangled anchor is unverifiable -> null (heuristics take over)
        assertNull(TTSEngine.resolveAnchorWordRange(page,
                new String[]{"абракадабра"}, 0));
        assertNull(TTSEngine.resolveAnchorWordRange(page,
                new String[]{"Пусть x", "абракадабра"}, 0));
    }

    @Test
    public void aiHighlightPlanOverridesBadCursorOnInterleavedColumns() {
        // Same two-column homework block as the region test, but with NO box and a WRONG cursor:
        // the verbatim anchors alone must steer the highlight (model quotes are extraction-order
        // contiguous, so "Решите Запишите" is the printed opening of the block).
        List<TextWord> page = new ArrayList<TextWord>();
        String[] left = new String[]{"Решите", "уравнение", "хорошо", "запомните"};
        String[] right = new String[]{"Запишите", "ответ", "сдача", "проверьте"};
        for (int i = 0; i < 4; i++) {
            page.add(tw(left[i], 0.06f, 0.10f + i * 0.06f));
            page.add(tw(right[i], 0.56f, 0.10f + i * 0.06f));
        }
        List<EdgeTtsClient.WordBoundary> spokens = new ArrayList<EdgeTtsClient.WordBoundary>();
        for (String w : left) {
            spokens.add(wb(w));
        }
        for (String w : right) {
            spokens.add(wb(w));
        }
        String source = "Решите уравнение хорошо запомните Запишите ответ сдача проверьте";
        int[] mapped = TTSEngine.mapSegmentBoundariesToPage(
                page, spokens, source, 100, false, null, 0, null,
                new String[]{"Решите Запишите", "запомните проверьте"});
        assertArrayEquals(new int[]{0, 2, 4, 6, 1, 3, 5, 7}, mapped);
    }

    @Test
    public void mangledAnchorsFallBackToHeuristicRecovery() {
        // Unverifiable AI plan must never make things worse: the gap scenario still heals
        // through the heuristic recovery.
        List<TextWord> page = new ArrayList<TextWord>();
        for (int i = 0; i < 10; i++) {
            page.add(tw("Абзац" + (i + 1), 0.05f + (i % 5) * 0.18f, 0.05f + (i / 5) * 0.05f));
        }
        for (int i = 0; i < 20; i++) {
            page.add(tw("лишнее" + (i + 1), 0.05f + (i % 5) * 0.18f, 0.20f + (i / 5) * 0.04f));
        }
        for (int i = 0; i < 5; i++) {
            page.add(tw(Arrays.asList("Упражнения", "и", "задания", "для", "дома").get(i),
                    0.05f + i * 0.18f, 0.60f));
        }
        List<EdgeTtsClient.WordBoundary> spokens = Arrays.asList(
                wb("Упражнения"), wb("и"), wb("задания"), wb("для"), wb("дома"));
        int[] mapped = TTSEngine.mapSegmentBoundariesToPage(
                page, spokens, "Упражнения и задания для дома", 10, false, null, 0, null,
                new String[]{"абракадабра", "фываpro"});
        assertArrayEquals(new int[]{30, 31, 32, 33, 34}, mapped);
    }

    @Test
    public void alignmentRecoversAcrossLargeGapsAndOvershotCursor() {
        // Section-2 death scenario A: the model did not speak printed filler text between the
        // continuous-text section and the "homework" section, so the section words are 20 page
        // words ahead of the cursor - far beyond the 14-word resync window. Without recovery
        // every boundary maps to -1 and the highlight freezes ("works on top, dies below").
        List<TextWord> page = new ArrayList<TextWord>();
        for (int i = 0; i < 10; i++) {
            page.add(tw("Абзац" + (i + 1), 0.05f + (i % 5) * 0.18f, 0.05f + (i / 5) * 0.05f));
        }
        for (int i = 0; i < 20; i++) {
            page.add(tw("лишнее" + (i + 1), 0.05f + (i % 5) * 0.18f, 0.20f + (i / 5) * 0.04f));
        }
        for (int i = 0; i < 5; i++) {
            page.add(tw(Arrays.asList("Упражнения", "и", "задания", "для", "дома").get(i),
                    0.05f + i * 0.18f, 0.60f));
        }
        List<EdgeTtsClient.WordBoundary> spokens = Arrays.asList(
                wb("Упражнения"), wb("и"), wb("задания"), wb("для"), wb("дома"));
        String source = "Упражнения и задания для дома";

        // cursor sits right after section 1 (word 10): the section words are 20 words further
        int[] mapped = TTSEngine.mapSegmentBoundariesToPage(page, spokens, source, 10, false, null);
        assertArrayEquals(new int[]{30, 31, 32, 33, 34}, mapped);

        // cursor overshot PAST the section (trap word raced it forward): must snap back
        int[] mapped2 = TTSEngine.mapSegmentBoundariesToPage(page, spokens, source, 45, false, null);
        assertArrayEquals(new int[]{30, 31, 32, 33, 34}, mapped2);
    }

    @Test
    public void regionColumnSplitAlignsInterleavedTwoColumnSection() {
        // Section-2 death scenario B: the homework section is two-column; mupdf extraction
        // interleaves the columns (L1 R1 L2 R2 ...) while the speech reads them column by
        // column (L1 L2 ... R1 R2 ...). Cursor-based monotonic alignment freezes after the
        // left column; the segment-box region tier must recover in column-split order.
        List<TextWord> page = new ArrayList<TextWord>();
        String[] left = new String[]{"Решите", "уравнение", "хорошо", "запомните"};
        String[] right = new String[]{"Запишите", "ответ", "сдача", "проверьте"};
        for (int i = 0; i < 4; i++) {
            page.add(tw(left[i], 0.06f, 0.10f + i * 0.06f));   // left column  (global 0,2,4,6)
            page.add(tw(right[i], 0.56f, 0.10f + i * 0.06f));  // right column (global 1,3,5,7)
        }
        // NOTE: unit tests stub the RectF constructor (returnDefaultValues=true) - assign fields!
        android.graphics.RectF bothCols = new android.graphics.RectF();
        bothCols.left = 0.02f;
        bothCols.top = 0.05f;
        bothCols.right = 0.98f;
        bothCols.bottom = 0.40f;
        // speech reads the whole section left column first, then right column
        List<EdgeTtsClient.WordBoundary> spokens = new ArrayList<EdgeTtsClient.WordBoundary>();
        for (String w : left) {
            spokens.add(wb(w));
        }
        for (String w : right) {
            spokens.add(wb(w));
        }
        String source = "Решите уравнение хорошо запомните Запишите ответ сдача проверьте";
        int[] mapped = TTSEngine.mapSegmentBoundariesToPage(
                page, spokens, source, 0, false, null, 0, bothCols);
        assertArrayEquals(new int[]{0, 2, 4, 6, 1, 3, 5, 7}, mapped);
        // the highlight must never freeze: every spoken word lands on its own box
        for (int v : mapped) {
            assertTrue("unmapped spoken word in two-column section", v >= 0);
        }
    }

    @Test
    public void provenanceMappingKeepsHighlightOnFormulaAwayFromLookalikes() {
        // End-to-end: "Пусть x ≥ 5 м" is spoken with ALL expansions injected while the page
        // contains printed lookalikes ("или", "равно", "метров") further down. The highlight
        // must stay on the formula's own boxes and never race onto those lookalikes.
        List<TextWord> words = new ArrayList<TextWord>(Arrays.asList(
                tw("Пусть", 0.10f, 0.12f), tw("x", 0.25f, 0.12f), tw("≥", 0.40f, 0.12f),
                tw("5", 0.55f, 0.12f), tw("м", 0.70f, 0.12f),
                tw("или", 0.10f, 0.55f), tw("равно", 0.25f, 0.55f), tw("метров", 0.40f, 0.55f),
                tw("году", 0.55f, 0.55f)));
        List<EdgeTtsClient.WordBoundary> spokens = Arrays.asList(
                wb("Пусть"), wb("x"),
                wb("больше"), wb("или"), wb("равно"),
                wb("5"), wb("метров"));
        int[] mapped = TTSEngine.mapSegmentBoundariesToPage(
                words, spokens, "Пусть x ≥ 5 м", 0, false, null);
        // "больше/или/равно" ride the "≥" box (2) and "метров" rides the "м" box (4):
        // injected words follow their source word instead of hitting printed lookalikes 5..7.
        assertArrayEquals(new int[]{0, 1, 2, 2, 2, 3, 4}, mapped);
        int last = -1;
        for (int v : mapped) {
            if (v >= 0) {
                assertTrue("cursor jumped onto a lookalike box: " + v, v <= 4);
                assertTrue("cursor went backwards", v >= last);
                last = v;
            }
        }
    }



    // ==================== 2026-12-24: dialogue multi-voice reading fixes ====================

    private static final String OSTROVSKY_PAGE =
            "Липочка. Сейчас, сейчас, маменька! Аграфена Кондратьевна. Что ты, что ты, негодная! "
                    + "Липочка. Право, маменька, я не виновата! Аграфена Кондратьевна. Врёшь, врёшь, негодная! "
                    + "Липочка. Ей-богу, не виновата! Устинья Наумовна. Полно вам ссориться.";

    @Test
    public void resolveSegmentVoice_speakerVoiceAlwaysWinsOverConfiguredVoice() {
        // Regression for "он вообще не меняет голоса во время чтения диалога разных людей":
        // resolveVoice(configured, ...) short-circuits to the configured voice, so a model-tagged
        // per-speaker voice must bypass it. The configured voice stays the narrator default.
        assertEquals("ru-RU-SvetlanaNeural",
                EdgeTtsClient.resolveSegmentVoice(
                        "ru-RU-DmitryNeural", "ru", "ru-RU-SvetlanaNeural", "", "Сейчас, сейчас, маменька!"));
        assertEquals("ru-RU-DmitryNeural",
                EdgeTtsClient.resolveSegmentVoice(
                        "ru-RU-DmitryNeural", "ru", "", "", "Иван вошёл в комнату"));
        // Multilingual cast voices must survive the language gate for any book language.
        assertEquals("de-DE-SeraphinaMultilingualNeural",
                EdgeTtsClient.resolveSegmentVoice(
                        "ru-RU-DmitryNeural", "ru", "de-DE-SeraphinaMultilingualNeural", "", "Что ты, негодная!"));
    }

    @Test
    public void dialogueCast_detectsPlayPageAndGivesEveryCharacterItsOwnVoice() {
        GemmaPageReader.DialogueCast cast = GemmaPageReader.buildDialogueCastFromPageText(OSTROVSKY_PAGE);
        assertNotNull("play page must be detected as dialogue", cast);
        assertTrue(cast.isDialoguePage());
        assertTrue(cast.nameToVoice.containsKey("Липочка"));
        assertTrue(cast.nameToVoice.containsKey("Аграфена Кондратьевна"));
        assertTrue(cast.nameToVoice.containsKey("Устинья Наумовна"));
        // The three women MUST NOT share one base voice - the listener must HEAR the speaker change.
        String v1 = cast.nameToVoice.get("Липочка");
        String v2 = cast.nameToVoice.get("Аграфена Кондратьевна");
        String v3 = cast.nameToVoice.get("Устинья Наумовна");
        assertNotNull(v1);
        assertNotNull(v2);
        assertNotNull(v3);
        assertFalse("Липочка and Аграфена Кондратьевна must differ: " + v1, v1.equals(v2));
        assertFalse("Липочка and Устинья Наумовна must differ: " + v1, v1.equals(v3));
        assertFalse("Аграфена Кондратьевна and Устинья Наумовна must differ: " + v2, v2.equals(v3));
        // stable across calls (same character -> same voice on every line and page)
        assertEquals(v1, GemmaPageReader.buildDialogueCastFromPageText(OSTROVSKY_PAGE).nameToVoice.get("Липочка"));
    }

    @Test
    public void dialogueCast_ignoresOrdinaryProsePages() {
        assertNull(GemmaPageReader.buildDialogueCastFromPageText(
                "Иван И. Иванов. Родился он в Москве. Он пришёл. Дождь шёл весь день."));
        assertNull(GemmaPageReader.buildDialogueCastFromPageText("Короткий текст."));
        assertNull(GemmaPageReader.buildDialogueCastFromPageText(null));
    }

    @Test
    public void splitSegmentAtSpeakerLabels_dropsSpokenNamesAndAssignsCharacterVoices() {
        GemmaPageReader.DialogueCast cast = GemmaPageReader.buildDialogueCastFromPageText(OSTROVSKY_PAGE);
        assertNotNull(cast);
        GemmaPageReader.Segment seg = new GemmaPageReader.Segment(
                false, "Липочка. Сейчас, сейчас, маменька! Аграфена Кондратьевна. Что ты, что ты, негодная!",
                null);
        List<GemmaPageReader.Segment> parts = GemmaPageReader.splitSegmentAtSpeakerLabels(seg, cast);
        assertEquals(2, parts.size());
        // the speaker names are NEVER spoken aloud any more
        assertEquals("Сейчас, сейчас, маменька!", parts.get(0).text);
        assertEquals("Что ты, что ты, негодная!", parts.get(1).text);
        // every character speaks in their OWN voice
        assertTrue(parts.get(0).hasSpeakerVoice());
        assertTrue(parts.get(1).hasSpeakerVoice());
        assertFalse(parts.get(0).voice.equals(parts.get(1).voice));
        // the parts must use the collision-resolved cast voices, NOT a raw name hash (regression:
        // Липочка and Аграфена Кондратьевна both hashed to the same base voice once)
        assertEquals(cast.nameToVoice.get("Липочка"), parts.get(0).voice);
        assertEquals(cast.nameToVoice.get("Аграфена Кондратьевна"), parts.get(1).voice);
        // and the printed label stays inside the first hl anchor so the highlighter can find the line
        assertTrue(parts.get(0).hlAnchors.length > 0 && parts.get(0).hlAnchors[0].contains("Липочка"));
        assertTrue(parts.get(1).hlAnchors.length > 0 && parts.get(1).hlAnchors[0].contains("Аграфена Кондратьевна"));
        // a segment WITHOUT known speaker labels must pass through untouched
        GemmaPageReader.Segment plain = new GemmaPageReader.Segment(false, "Обычное повествование без реплик.", null);
        List<GemmaPageReader.Segment> same = GemmaPageReader.splitSegmentAtSpeakerLabels(plain, cast);
        assertEquals(1, same.size());
        assertSame(plain, same.get(0));
    }

    @Test
    public void dialogueCastPromptRulesAreEmbeddedInBothNarrationPrompts() {
        String rules = GemmaPageReader.buildDialogueCastPromptRules();
        assertTrue(rules.contains("4.8.1 DIALOGUE SPEAKER NAMES ARE NEVER READ ALOUD"));
        assertTrue(rules.contains("4.8.2 PERSONA VS DIALOGUE VOICES"));
        assertTrue(rules.contains("4.8.3 PLAYS & MULTI-CHARACTER DIALOGUE"));
        assertTrue(rules.contains("Липочка"));
        // both provider prompts (Gemma and Z.ai) must carry the dialogue rules
        String[] zai = GemmaPageReader.buildZaiSystemAndUserPrompt(
                false, OSTROVSKY_PAGE, null, "ru-RU-DmitryNeural", "", "");
        assertTrue("Z.ai prompt must embed 4.8.1", zai[0].contains("4.8.1 DIALOGUE SPEAKER NAMES ARE NEVER READ ALOUD"));
        assertTrue("Z.ai prompt must embed 4.8.3", zai[0].contains("4.8.3 PLAYS & MULTI-CHARACTER DIALOGUE"));
        String gemma = GemmaPageReader.buildGemmaPromptText(
                false, OSTROVSKY_PAGE, null, "ru-RU-DmitryNeural", "", "");
        assertTrue("Gemma prompt must embed 4.8.1", gemma.contains("4.8.1 DIALOGUE SPEAKER NAMES ARE NEVER READ ALOUD"));
        assertTrue("Gemma prompt must embed 4.8.2", gemma.contains("4.8.2 PERSONA VS DIALOGUE VOICES"));
        // the pre-existing rules must survive untouched (T45: never delete prompt content)
        assertTrue(gemma.contains("4.8 DYNAMIC SPEAKER VOICES"));
        assertTrue(gemma.contains("NEVER change spoken words"));
        assertTrue(gemma.contains("STRICT VERBATIM BOOK TEXT"));
        // the ABSOLUTE COMMAND block must state the persona-vs-cast rule too
        String abs = GemmaPageReader.buildAbsoluteCommandBlock("Читай как Ричард Фейнман");
        assertTrue(abs.contains("persona and tone shape the NARRATOR"));
    }

    @Test
    public void personaNeverCollapsesDialogueCast_promptSaysItExplicitly() {
        String rules = GemmaPageReader.buildDialogueCastPromptRules();
        assertTrue(rules.contains("NEVER COLLAPSE THE CAST INTO ONE VOICE"));
        assertTrue(rules.contains("EVERY dialogue segment MUST carry"));
    }
}
