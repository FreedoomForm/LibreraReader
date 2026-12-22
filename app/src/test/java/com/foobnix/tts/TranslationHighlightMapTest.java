package com.foobnix.tts;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.ebookdroid.droids.mupdf.codec.TextWord;
import org.json.JSONArray;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * T39: when the narrator translates on request (German book read in Russian),
 * the AI's [printed, spoken] phrase map must keep the live word-by-word
 * highlight running across the printed page.
 */
public class TranslationHighlightMapTest {

    private static TextWord word(String w, float left, float top) {
        TextWord tw = new TextWord();
        tw.w = w;
        tw.left = left;
        tw.top = top;
        tw.right = left + 0.09f;
        tw.bottom = top + 0.04f;
        return tw;
    }

    private static EdgeTtsClient.WordBoundary wb(String w) {
        return new EdgeTtsClient.WordBoundary(0L, 0L, w);
    }

    private static List<TextWord> germanPage() {
        return new ArrayList<TextWord>(Arrays.asList(
                word("Das", 0.05f, 0.10f), word("ist", 0.15f, 0.10f), word("ein", 0.24f, 0.10f),
                word("Buch", 0.33f, 0.10f), word("über", 0.45f, 0.10f), word("die", 0.56f, 0.10f),
                word("Natur", 0.64f, 0.10f)));
    }

    @Test
    public void translationMapDrivesWordHighlightOnPrintedPage() {
        List<TextWord> page = germanPage();
        List<EdgeTtsClient.WordBoundary> spokens = new ArrayList<EdgeTtsClient.WordBoundary>(Arrays.asList(
                wb("Это"), wb("удивительная"), wb("книга"), wb("о"), wb("природе")));
        String source = "Это удивительная книга о природе";
        String[][] map = {
                {"Das ist ein", "Это удивительная"},
                {"Buch über die Natur", "книга о природе"}};
        int[] mapped = TTSEngine.mapSegmentBoundariesToPage(
                page, spokens, source, 0, false, null, 0, null, null, map);
        assertNotNull(mapped);
        // pair 1: spoken [0..1] over printed [0..2] -> words 0, 2 (endpoints)
        // pair 2: spoken [2..4] over printed [3..6] -> words 3, 4, 6 (endpoints + middle)
        assertArrayEquals(new int[]{0, 2, 3, 4, 6}, mapped);
    }

    @Test
    public void unverifiablePrintedPhraseRejectsWholeMap() {
        List<String> src = new ArrayList<String>(Arrays.asList("Это", "книга"));
        assertNull(TTSEngine.buildTranslationMapAlignment(germanPage(), src,
                new String[][]{{"абракадабра", "Это"}}, 0));
        // malformed pair shapes are rejected too -> heuristic tiers take over
        assertNull(TTSEngine.buildTranslationMapAlignment(germanPage(), src,
                new String[][]{{"Das"}}, 0));
        assertNull(TTSEngine.buildTranslationMapAlignment(germanPage(), src,
                new String[][]{{"", ""}}, 0));
    }

    @Test
    public void partialMapKeepsHighlightAliveAcrossBadPairs() {
        // ONE bad pair must not freeze the segment: the verified pair places its words and the
        // unverified tail holds on the last verified word
        List<EdgeTtsClient.WordBoundary> spokens = new ArrayList<EdgeTtsClient.WordBoundary>(Arrays.asList(
                wb("Это"), wb("удивительная"), wb("книга"), wb("о"), wb("природе")));
        String[][] map = {
                {"Das ist ein", "Это удивительная"},
                {"абракадабра", "книга о природе"}};
        int[] mapped = TTSEngine.mapSegmentBoundariesToPage(
                germanPage(), spokens, "Это удивительная книга о природе", 0, false, null, 0, null, null, map);
        assertArrayEquals(new int[]{0, 2, 2, 2, 2}, mapped);
    }

    @Test
    public void unverifiedPairsInterpolateBetweenVerifiedNeighbours() {
        List<EdgeTtsClient.WordBoundary> spokens = new ArrayList<EdgeTtsClient.WordBoundary>(Arrays.asList(
                wb("Это"), wb("удивительная"), wb("книга"), wb("о"), wb("природе")));
        String[][] map = {
                {"Das ist", "Это удивительная"},
                {"абракадабра", "книга о"},
                {"die Natur", "природе"}};
        int[] mapped = TTSEngine.mapSegmentBoundariesToPage(
                germanPage(), spokens, "Это удивительная книга о природе", 0, false, null, 0, null, null, map);
        // bad middle pair interpolates monotonically between Das|ist (0,1) and die|Natur (5,6)
        assertArrayEquals(new int[]{0, 1, 2, 4, 5}, mapped);
    }

    @Test
    public void spokenSideFallsBackToWordCountEstimationWhenAiReworded() {
        List<EdgeTtsClient.WordBoundary> spokens = new ArrayList<EdgeTtsClient.WordBoundary>(Arrays.asList(
                wb("Это"), wb("удивительная"), wb("книга"), wb("о"), wb("природе")));
        String[][] map = {{"Das ist ein", "Это совершенно другое"}};
        int[] mapped = TTSEngine.mapSegmentBoundariesToPage(
                germanPage(), spokens, "Это удивительная книга о природе", 0, false, null, 0, null, null, map);
        // the reworded spoken phrase is estimated by word count over the verified printed range
        assertArrayEquals(new int[]{0, 1, 2, 2, 2}, mapped);
    }

    @Test
    public void anchorRegionSweepWhenWholeMapFails() {
        List<EdgeTtsClient.WordBoundary> spokens = new ArrayList<EdgeTtsClient.WordBoundary>(Arrays.asList(
                wb("Это"), wb("удивительная"), wb("книга"), wb("о"), wb("природе")));
        String[][] map = {
                {"абракадабра", "Это удивительная"},
                {"абракадабра два", "книга о природе"}};
        int[] mapped = TTSEngine.mapSegmentBoundariesToPage(
                germanPage(), spokens, "Это удивительная книга о природе", 0, false, null, 0, null,
                new String[]{"Das ist ein", "Buch über die Natur"}, map);
        // whole map unverifiable -> the hl anchors' region [0..6] still sweeps monotonically
        assertArrayEquals(new int[]{0, 1, 3, 4, 6}, mapped);
    }

    @Test
    public void mapSurvivesMidSegmentResume() {
        List<TextWord> page = germanPage();
        List<EdgeTtsClient.WordBoundary> spokens = new ArrayList<EdgeTtsClient.WordBoundary>(Arrays.asList(
                wb("Это"), wb("удивительная"), wb("книга"), wb("о"), wb("природе")));
        String[][] map = {
                {"Das ist ein", "Это удивительная"},
                {"Buch über die Natur", "книга о природе"}};
        // resume from boundary 3 ("о"): earlier boundaries stay unmapped (-1), the rest
        // still land on their printed words through the map
        int[] mapped = TTSEngine.mapSegmentBoundariesToPage(
                page, spokens, "Это удивительная книга о природе", 0, false, null, 3, null, null, map);
        assertArrayEquals(new int[]{-1, -1, -1, 4, 6}, mapped);
    }

    @Test
    public void parsePhraseMapSkipsMalformedEntries() {
        JSONArray arr = new JSONArray();
        JSONArray p1 = new JSONArray();
        p1.put("Das ist");
        p1.put("Это");
        arr.put(p1);
        JSONArray bad = new JSONArray();
        bad.put("only one side");
        arr.put(bad);
        arr.put("not a pair");
        String[][] parsed = GemmaPageReader.Segment.parsePhraseMap(arr);
        assertEquals(1, parsed.length);
        assertEquals("Das ist", parsed[0][0]);
        assertEquals("Это", parsed[0][1]);
    }

    @Test
    public void segmentDefaultsToEmptyMap() {
        GemmaPageReader.Segment seg = new GemmaPageReader.Segment(false, "текст", null);
        assertEquals(0, seg.hlMap.length);
    }

    @Test
    public void narrationPromptsTeachTheTranslationWordMap() {
        String[] zai = GemmaPageReader.buildZaiSystemAndUserPrompt(false, "Текст.", null, "", "", "");
        assertTrue(zai[0].contains("TRANSLATION WORD MAP"));
        assertTrue(zai[0].contains("OMIT `map`"));
        assertTrue(zai[0].contains("\"map\":[[\"printed phrase\",\"spoken phrase\"]]"));

        String gemma = GemmaPageReader.buildGemmaPromptText(false, "Текст.", null, "", "", "");
        assertTrue(gemma.contains("TRANSLATION WORD MAP"));
        assertTrue(gemma.contains("OMIT `map`"));
    }
}
