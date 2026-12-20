package com.foobnix.tts;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * T38: the AI must KNOW which TTS voices exist and prepare the text for the
 * chosen voice itself (Uzbek -> Latin script, translation on request), instead
 * of relying on automatic language detection.
 */
public class TtsVoiceCatalogTest {

    @Test
    public void catalogListsUzbekVoicesAndLatinScriptRule() {
        String s = TtsVoiceCatalog.buildGemmaPromptSection();
        assertTrue(s.contains("uz-UZ-SardorNeural"));
        assertTrue(s.contains("uz-UZ-MadinaNeural"));
        assertTrue(s.contains("UZBEK SCRIPT"));
        assertTrue(s.contains("LATIN"));
        assertTrue(s.contains("Matematika toʻplami"));
    }

    @Test
    public void catalogCarriesTranslationOnRequestRule() {
        String s = TtsVoiceCatalog.buildGemmaPromptSection();
        assertTrue(s.contains("TRANSLATION ON REQUEST"));
        assertTrue(s.contains("читай на русском"));
        assertTrue(s.contains("немецкую книгу на русском"));
    }

    @Test
    public void catalogListsNativeVoicesAndMultilingualFallback() {
        String s = TtsVoiceCatalog.buildGemmaPromptSection();
        assertTrue(s.contains("ru-RU-DmitryNeural"));
        assertTrue(s.contains("ja-JP-NanamiNeural"));
        assertTrue(s.contains("MultilingualNeural"));
        assertFalse("catalog must stay free of DSP schema bloat", s.contains("bassBoostDb"));
    }

    @Test
    public void pagePreparationPromptsEmbedTheCatalog() {
        String[] zai = GemmaPageReader.buildZaiSystemAndUserPrompt(
                false, "Он сказал: «Доброе утро».", null, "ru-RU-DmitryNeural", "", "");
        assertTrue(zai[0].contains("uz-UZ-SardorNeural"));
        assertTrue("existing speaker rule must survive", zai[0].contains("DYNAMIC SPEAKER VOICES"));

        String gemma = GemmaPageReader.buildGemmaPromptText(
                false, "Он сказал: «Доброе утро».", null, "ru-RU-DmitryNeural", "", "");
        assertTrue(gemma.contains("uz-UZ-SardorNeural"));
        assertTrue(gemma.contains("Matematika toʻplami"));
    }

    @Test
    public void liveTalkPromptsEmbedTheCatalog() {
        String live = NarratorContextTracker.buildLiveConversationSystemPrompt("Narrator", "", null);
        assertTrue(live.contains("uz-UZ-SardorNeural"));
        assertTrue(live.contains("TRANSLATION ON REQUEST"));

        String stable = NarratorContextTracker.buildStableSessionSystemPrompt("Narrator", "", null, false);
        assertTrue(stable.contains("uz-UZ-SardorNeural"));
    }

    @Test
    public void pickVoiceForMapsLanguagesToCatalogVoices() {
        assertEquals("uz-UZ-SardorNeural", TtsVoiceCatalog.pickVoiceFor("uz"));
        assertEquals("ru-RU-DmitryNeural", TtsVoiceCatalog.pickVoiceFor("ru"));
        assertEquals("en-US-AndrewMultilingualNeural", TtsVoiceCatalog.pickVoiceFor("sv"));
    }
}
