package com.foobnix.tts;

import org.ebookdroid.droids.mupdf.codec.TextWord;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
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
}
