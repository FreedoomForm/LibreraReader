package com.foobnix.tts;

/**
 * Uzbek Cyrillic to the official Uzbek Latin script. The mapping is
 * deterministic (letter by letter, word count preserved), so text
 * transliterated for the cloud voices keeps its word boundaries.
 *
 * <p>Pure text logic with no Android dependencies so it can be unit tested on
 * the JVM. The Uzbek neural voices (uz-UZ-SardorNeural, uz-UZ-MadinaNeural)
 * are trained on the Latin script, so Uzbek Cyrillic books must be
 * transliterated before synthesis to be read with the right pronunciation.</p>
 */
public final class UzbekTranslit {

    private UzbekTranslit() {
    }

    /** Cyrillic vowels used to pick "Ye" vs "E" for the letter Е. */
    private static boolean isCyrillicVowel(final char c) {
        switch (Character.toLowerCase(c)) {
            case 'а':
            case 'е':
            case 'ё':
            case 'и':
            case 'о':
            case 'у':
            case 'ы':
            case 'э':
            case 'ю':
            case 'я':
            case 'ў':
                return true;
            default:
                return false;
        }
    }

    /**
     * Transliterates Uzbek Cyrillic text to Latin. Characters outside the
     * Uzbek Cyrillic alphabet (including already Latin text) pass through
     * unchanged.
     */
    public static String cyrillicToLatin(final String s) {
        if (s == null || s.isEmpty()) {
            return s;
        }
        final StringBuilder out = new StringBuilder(s.length() + 8);
        final int n = s.length();
        for (int i = 0; i < n; i++) {
            final char c = s.charAt(i);
            final boolean upper = Character.isUpperCase(c);
            switch (Character.toLowerCase(c)) {
                case 'а':
                    out.append(upper ? 'A' : 'a');
                    break;
                case 'б':
                    out.append(upper ? 'B' : 'b');
                    break;
                case 'в':
                    out.append(upper ? 'V' : 'v');
                    break;
                case 'г':
                    out.append(upper ? 'G' : 'g');
                    break;
                case 'д':
                    out.append(upper ? 'D' : 'd');
                    break;
                case 'е': {
                    // Е = Ye at the start of a word and after vowels, E elsewhere
                    final boolean wordStart = i == 0 || !Character.isLetter(s.charAt(i - 1));
                    final boolean afterVowel = i > 0 && isCyrillicVowel(s.charAt(i - 1));
                    if (wordStart || afterVowel) {
                        out.append(upper ? "Ye" : "ye");
                    } else {
                        out.append(upper ? 'E' : 'e');
                    }
                    break;
                }
                case 'ё':
                    out.append(upper ? "Yo" : "yo");
                    break;
                case 'ж':
                    out.append(upper ? 'J' : 'j');
                    break;
                case 'з':
                    out.append(upper ? 'Z' : 'z');
                    break;
                case 'и':
                    out.append(upper ? 'I' : 'i');
                    break;
                case 'й':
                    out.append(upper ? 'Y' : 'y');
                    break;
                case 'к':
                    out.append(upper ? 'K' : 'k');
                    break;
                case 'л':
                    out.append(upper ? 'L' : 'l');
                    break;
                case 'м':
                    out.append(upper ? 'M' : 'm');
                    break;
                case 'н':
                    out.append(upper ? 'N' : 'n');
                    break;
                case 'о':
                    out.append(upper ? 'O' : 'o');
                    break;
                case 'п':
                    out.append(upper ? 'P' : 'p');
                    break;
                case 'р':
                    out.append(upper ? 'R' : 'r');
                    break;
                case 'с':
                    out.append(upper ? 'S' : 's');
                    break;
                case 'т':
                    out.append(upper ? 'T' : 't');
                    break;
                case 'у':
                    out.append(upper ? 'U' : 'u');
                    break;
                case 'ф':
                    out.append(upper ? 'F' : 'f');
                    break;
                case 'х':
                    out.append(upper ? 'X' : 'x');
                    break;
                case 'ҳ':
                    out.append(upper ? 'H' : 'h');
                    break;
                case 'ч':
                    out.append(upper ? "Ch" : "ch");
                    break;
                case 'ш':
                    out.append(upper ? "Sh" : "sh");
                    break;
                case 'ъ':
                    // tutuq belgisi: represented by the apostrophe in Latin
                    out.append('\'');
                    break;
                case 'ь':
                    // dropped in the Latin script
                    break;
                case 'ю':
                    out.append(upper ? "Yu" : "yu");
                    break;
                case 'я':
                    out.append(upper ? "Ya" : "ya");
                    break;
                case 'ў':
                    out.append(upper ? "O\u02BB" : "o\u02BB");
                    break;
                case 'ғ':
                    out.append(upper ? "G\u02BB" : "g\u02BB");
                    break;
                case 'қ':
                    out.append(upper ? 'Q' : 'q');
                    break;
                default:
                    out.append(c);
                    break;
            }
        }
        return out.toString();
    }

    /** True when the text contains Uzbek Cyrillic letters (ў ғ ҳ қ). */
    public static boolean hasUzbekCyrillic(final String s) {
        if (s == null) {
            return false;
        }
        final int limit = Math.min(s.length(), 1500);
        for (int i = 0; i < limit; i++) {
            switch (Character.toLowerCase(s.charAt(i))) {
                case 'ў':
                case 'ғ':
                case 'ҳ':
                case 'қ':
                    return true;
                default:
                    break;
            }
        }
        return false;
    }
}
