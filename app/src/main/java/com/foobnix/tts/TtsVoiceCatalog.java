package com.foobnix.tts;

/**
 * Single source of truth for the Edge Neural TTS voices the app can use.
 * <p>
 * The catalog is embedded into every AI narration / live-talk prompt so the
 * model itself picks the speaking language and the voice and prepares the text
 * for it (translation on request, Uzbek Cyrillic -> Latin script) - without any
 * manual language configuration. The offline fallbacks (detectLanguageFromText,
 * UzbekTranslit) stay for the no-AI path.
 */
public final class TtsVoiceCatalog {

    private TtsVoiceCatalog() {
    }

    /**
     * Prompt section listing every available voice plus the script rules.
     * Mirrors {@link NarratorMusicCatalog#buildGemmaPromptSection()}.
     */
    public static String buildGemmaPromptSection() {
        StringBuilder sb = new StringBuilder(1800);
        sb.append("   - SPEAKING VOICES CATALOG (you choose the speaking language AND the `recommendedVoice` yourself - there are NO manual language settings; match the book text and the reader's instructions):\n")
                .append("     uz: \"uz-UZ-SardorNeural\" (male), \"uz-UZ-MadinaNeural\" (female); ru: \"ru-RU-DmitryNeural\", \"ru-RU-SvetlanaNeural\"; uk: \"uk-UA-OstapNeural\"; de: \"de-DE-ConradNeural\", \"de-DE-FlorianMultilingualNeural\", \"de-DE-SeraphinaMultilingualNeural\"; fr: \"fr-FR-HenriNeural\", \"fr-FR-RemyMultilingualNeural\"; es: \"es-ES-AlvaroNeural\"; it: \"it-IT-DiegoNeural\"; pt: \"pt-BR-AntonioNeural\"; pl: \"pl-PL-MarekNeural\"; tr: \"tr-TR-AhmetNeural\"; ar: \"ar-EG-SalmaNeural\"; he: \"he-IL-HilaNeural\"; hi: \"hi-IN-SwaraNeural\"; zh: \"zh-CN-XiaoxiaoNeural\"; ja: \"ja-JP-NanamiNeural\"; ko: \"ko-KR-SunHiNeural\"; en: \"en-US-AndrewMultilingualNeural\", \"en-US-BrianMultilingualNeural\", \"en-US-EmmaMultilingualNeural\", \"en-GB-RyanNeural\". Any other language: an `*MultilingualNeural` voice (they speak ANY language). Prefer a language's native catalog voice over a Multilingual one.\n")
                .append("     UZBEK SCRIPT (CRITICAL): the Uzbek voices are trained on the Uzbek LATIN script - whenever the speaking language is Uzbek, write `text` (and `visual`) in the Latin alphabet, transliterating Uzbek Cyrillic letter-by-letter (Ў/ў -> Oʻ/oʻ, Ғ/ғ -> Gʻ/gʻ, Ҳ/ҳ -> H/h, Қ/қ -> Q/q, Ъ/ъ -> apostrophe, Ь/ь dropped, Е/е -> Ye word-initially or after a vowel else E, Ё/ё -> Yo, Ю/ю -> Yu, Я/я -> Ya), e.g. «Математика тўплами» -> «Matematika toʻplami». Uzbek text that is already in the Latin script passes unchanged.\n")
                .append("     TRANSLATION ON REQUEST (REAL-TIME): when the reader asks to read/translate the book or page into another language (e.g. «читай на русском», «немецкую книгу на русском», «на узбекском», «translate into English»), translate ALL spoken words into THAT language, write them in its script (Uzbek -> Latin!), and pick its catalog voice - the narration then flows in that language seamlessly.\n");
        return sb.toString();
    }

    /**
     * The default catalog voice for a language code ("uz" -> "uz-UZ-SardorNeural").
     * Delegates to {@link EdgeTtsClient#resolveVoice} so the prompt catalog and
     * the synthesis fallback can never drift apart.
     */
    public static String pickVoiceFor(String langCode) {
        return EdgeTtsClient.resolveVoice("", langCode == null ? "" : langCode, "", "");
    }
}
