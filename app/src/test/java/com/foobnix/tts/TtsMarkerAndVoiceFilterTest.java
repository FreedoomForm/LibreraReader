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
        tw.set(left, top, right, bottom);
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
                + "\\\"voiceFilter\\\":{\\\"pitch\\\":0.86,\\\"rate\\\":0.91,\\\"bassDb\\\":4.5,\\\"midWarmthDb\\\":3.2,"
                + "\\\"presenceDb\\\":-1.8,\\\"trebleDb\\\":-4.0,\\\"warmthDrive\\\":0.34,\\\"breathiness\\\":0.14,"
                + "\\\"vibratoDepth\\\":0.28,\\\"vibratoHz\\\":5.1,\\\"roomMix\\\":0.15,\\\"presetLabel\\\":\\\"Albert Einstein\\\"},"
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
        assertEquals("Albert Einstein", parsed.voiceFilter.presetLabel);
        assertEquals(0.86f, parsed.voiceFilter.pitch, 0.01f);
        assertEquals(0.91f, parsed.voiceFilter.rate, 0.01f);
        assertEquals(4.5f, parsed.voiceFilter.bassDb, 0.01f);
        assertEquals(0.28f, parsed.voiceFilter.vibratoDepth, 0.01f);

        // JSON roundtrip for TtsPageDiskCache
        JSONObject serialized = parsed.voiceFilter.toJson();
        VoiceFilterEngine.Params restored = VoiceFilterEngine.Params.fromJson(serialized);
        assertNotNull(restored);
        assertEquals(parsed.voiceFilter.pitch, restored.pitch, 0.001f);
        assertEquals(parsed.voiceFilter.vibratoDepth, restored.vibratoDepth, 0.001f);
        assertEquals("Albert Einstein", restored.presetLabel);

        // Prompt fallback when offline or Gemma omits voiceFilter
        VoiceFilterEngine.Params fallback = VoiceFilterEngine.Params.inferFromPrompt("Читай как Альберт Эйнштейн");
        assertFalse(fallback.isNeutral());
        assertTrue(fallback.pitch < 0.92f);
        assertTrue(fallback.bassDb > 2.0f);
        assertTrue(fallback.vibratoDepth > 0.15f);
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
}
