package com.foobnix.tts;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Uzbek Cyrillic for the cloud (Edge) TTS: the text must be detected as Uzbek
 * (not Russian), routed to the uz-UZ neural voices, tagged with xml:lang
 * uz-UZ, and transliterated to the Latin script the voices are trained on.
 */
public class UzbekCloudTtsTest {

    private static final String UZ_CYRILLIC =
            "Математика фанидан масалалар тўплами, ўқув қўлланма. Ўзбекистон Республикаси.";

    @Test
    public void detectsUzbekCyrillicNotRussian() {
        assertEquals("uz", EdgeTtsClient.detectLanguageFromText(UZ_CYRILLIC));
        assertEquals("uz", EdgeTtsClient.detectLanguageFromText("Келажак учун ҳамма ғоялар бор"));
        assertEquals("uz", EdgeTtsClient.detectLanguageFromText("Тошкент шаҳри"));
    }

    @Test
    public void keepsRussianAndUkrainianDetection() {
        assertEquals("ru", EdgeTtsClient.detectLanguageFromText("Простой текст по-русски о математике"));
        assertEquals("uk", EdgeTtsClient.detectLanguageFromText("Це український текст про математику і фізику"));
        assertEquals("en", EdgeTtsClient.detectLanguageFromText("A simple English text about mathematics"));
    }

    @Test
    public void belarusianShortUIsNotUzbek() {
        // Belarusian also uses ў, but together with ы/і it is not Uzbek
        assertFalse("uz".equals(EdgeTtsClient.detectLanguageFromText("Ўсе добра, у нас ўсё атрымаецца, вынік")));
    }

    @Test
    public void detectsUzbekLatin() {
        assertEquals("uz", EdgeTtsClient.detectLanguageFromText("Oʻzbekiston oʻqituvchisi gʻalati kitob"));
        assertEquals("uz", EdgeTtsClient.detectLanguageFromText("Oʻqituvchi oʻquvchiga gʻalati kitob berdi"));
    }

    @Test
    public void transliteratesUzbekCyrillicToLatin() {
        assertEquals("Matematika fanidan masalalar toʻplami",
                UzbekTranslit.cyrillicToLatin("Математика фанидан масалалар тўплами"));
        assertEquals("Oʻzbekiston Respublikasi",
                UzbekTranslit.cyrillicToLatin("Ўзбекистон Республикаси"));
        // ъ (tutuq belgisi) maps to the apostrophe, like in "ma'lumot"
        assertEquals("moʻ'jiza", UzbekTranslit.cyrillicToLatin("мўъжиза"));
        assertEquals("Toshkent shahri", UzbekTranslit.cyrillicToLatin("Тошкент шаҳри"));
        assertEquals("muallim", UzbekTranslit.cyrillicToLatin("муаллим"));
        assertEquals("GʻALLA", UzbekTranslit.cyrillicToLatin("ҒАЛЛА"));
    }

    @Test
    public void transliterationIsPassthroughForLatin() {
        assertEquals("Oʻzbekiston", UzbekTranslit.cyrillicToLatin("Oʻzbekiston"));
        assertTrue(UzbekTranslit.hasUzbekCyrillic("ўқув"));
        assertFalse(UzbekTranslit.hasUzbekCyrillic("обычный текст"));
    }

    @Test
    public void resolveVoiceRoutesUzbekToSardor() {
        assertEquals("uz-UZ-SardorNeural", EdgeTtsClient.resolveVoice("", "uz", "", "qandaydir matn"));
        assertEquals("uz-UZ-SardorNeural", EdgeTtsClient.resolveVoice("", "", "", UZ_CYRILLIC));
        // Uzbek text evidence wins over a wrong language tag
        assertEquals("uz-UZ-SardorNeural", EdgeTtsClient.resolveVoice("", "ru", "", UZ_CYRILLIC));
        // ...but plain Russian still gets the Russian voice
        assertEquals("ru-RU-DmitryNeural",
                EdgeTtsClient.resolveVoice("", "ru", "", "Простой текст по-русски"));
    }

    @Test
    public void gemmaRecommendedUzbekVoiceIsHonored() {
        assertEquals("uz-UZ-MadinaNeural",
                EdgeTtsClient.resolveVoice("", "uz", "uz-UZ-MadinaNeural", UZ_CYRILLIC));
    }

    @Test
    public void ssmlLangIsUzbek() {
        assertEquals("uz-UZ", EdgeTtsClient.resolveSsmlXmlLang("uz-UZ-SardorNeural", "", "matn"));
        assertEquals("uz-UZ", EdgeTtsClient.resolveSsmlXmlLang("en-US-AndrewMultilingualNeural", "uz", "matn"));
        assertEquals("uz-UZ",
                EdgeTtsClient.resolveSsmlXmlLang("en-US-AndrewMultilingualNeural", "", UZ_CYRILLIC));
    }
}
