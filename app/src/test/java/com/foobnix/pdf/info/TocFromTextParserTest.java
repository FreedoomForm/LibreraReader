package com.foobnix.pdf.info;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.foobnix.pdf.info.TocFromTextParser.TocEntry;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

/**
 * Parses the printed table of contents of a book without PDF bookmarks so the
 * contents dialog is never blank. The samples mirror the real "Math I" book the
 * user reported (its PDF has zero embedded outline items).
 */
public class TocFromTextParserTest {

    private static final String MATH_TOC_PAGE = ""
            + "Math I — недели 5–7 Вопросы · Формулы · Решения\n"
            + "Содержание\n"
            + "1 Карта курса и как пользоваться документом 2\n"
            + "2 Неделя 5 — Непрерывность и обратные функции (Math I) 2\n"
            + "3 Неделя 6 — Производные (Math I) 18\n"
            + "4 Неделя 7 — Связанные скорости и повторение главы 3 (Math I) 30\n"
            + "1";

    @Test
    public void parsesMathStyleTocPage() {
        List<TocEntry> rows = TocFromTextParser.parsePage(MATH_TOC_PAGE, 43, 1);
        assertEquals(4, rows.size());

        assertEquals("1 Карта курса и как пользоваться документом", rows.get(0).title);
        assertEquals(3, rows.get(0).realPage);
        assertEquals(0, rows.get(0).level);

        assertEquals("4 Неделя 7 — Связанные скорости и повторение главы 3 (Math I)", rows.get(3).title);
        assertEquals(31, rows.get(3).realPage);
    }

    @Test
    public void buildTocFindsPageAndMapsPrintedPagesByFooter() {
        // Real pages 1..4: cover, TOC page (printed footer "1"), chapter start (footer "2").
        List<String> texts = Arrays.asList(
                "Math I — недели 5–7 Вопросы · Формулы · Решения\nОбложка",
                MATH_TOC_PAGE,
                "Math I — недели 5–7 Вопросы · Формулы · Решения\n"
                        + "1 Карта курса и как пользоваться документом\n"
                        + "Неделя Math I\n"
                        + "5 Непрерывность: три условия в точке, типы разрывов,\n"
                        + "непрерывность на интервале, теоремы о пределе сложной\n"
                        + "2");

        List<TocEntry> toc = TocFromTextParser.buildTocFromTexts(texts, 43);
        assertEquals(4, toc.size());
        // footer of the TOC page is "1" at real page 2 -> offset 1 -> printed 2 -> real 3
        assertEquals(3, toc.get(0).realPage);
        assertEquals(19, toc.get(2).realPage);
    }

    @Test
    public void detectsSubsectionsWithDottedLeaders() {
        List<TocEntry> rows = TocFromTextParser.parsePage(
                "Содержание\n"
                        + "1 Основные определения 4\n"
                        + "2 Оценка сложности алгоритмов 5\n"
                        + "3 Комбинаторные задачи 10\n"
                        + "3.1. Задача о назначениях ......... 15\n",
                47, 0);
        assertEquals(4, rows.size());
        assertEquals("3.1. Задача о назначениях", rows.get(3).title);
        assertEquals(1, rows.get(3).level);
        assertEquals(15, rows.get(3).realPage);
        assertEquals(0, rows.get(2).level);
    }

    @Test
    public void skipsHeadersFootersAndBodyNumbers() {
        List<TocEntry> rows = TocFromTextParser.parsePage(
                "Math I — недели 5–7 Вопросы · Формулы · Решения\n"
                        + "Это условие содержит три требования: (1)f(a) определена;\n"
                        + "существует; (3) предел равен значению функции.\n"
                        + "1",
                43, 1);
        assertTrue(rows.isEmpty());
    }

    @Test
    public void bodyPageWithFewRowsIsNotAToc() {
        List<String> texts = Arrays.asList(
                "Теорема 1\nОбозначение 2\nЛемма 3",
                "Пусть f непрерывна. Определение 3\nТеорема 12\nЗамечание 7");
        assertTrue(TocFromTextParser.buildTocFromTexts(texts, 40).isEmpty());
    }

    @Test
    public void randomBodyNumbersAreNotMonotonicAndRejected() {
        // Four line-level matches, but the trailing numbers run backwards.
        List<String> texts = Arrays.asList(
                "Пример 30\nТеорема 12\nЗамечание 7\nОпределение 5");
        assertTrue(TocFromTextParser.buildTocFromTexts(texts, 40).isEmpty());
    }

    @Test
    public void keepsOnlyMonotonicRuns() {
        // The first page has descending page numbers -> not a TOC despite 4 rows.
        List<String> texts = Arrays.asList(
                "Название один 40\nНазвание два 30\nНазвание три 20\nНазвание четыре 10",
                MATH_TOC_PAGE);
        List<TocEntry> toc = TocFromTextParser.buildTocFromTexts(texts, 43);
        assertEquals(4, toc.size());
        assertTrue(toc.get(0).title.startsWith("1 Карта курса"));
    }

    @Test
    public void continuesTocOnFollowingPages() {
        List<String> texts = Arrays.asList(
                MATH_TOC_PAGE,
                "5 Приложения 35\n6 Словарь терминов 38\n7 Ответы 40",
                "Обычный текст страницы без оглавления\nещё строка");
        List<TocEntry> toc = TocFromTextParser.buildTocFromTexts(texts, 43);
        assertEquals(7, toc.size());
        assertEquals("7 Ответы", toc.get(6).title);
    }

    @Test
    public void footerUsesTheLastContentLineOnly() {
        assertEquals(Integer.valueOf(12), TocFromTextParser.footerOf("текст\nещё\n12"));
        assertEquals(null, TocFromTextParser.footerOf("текст 12\nещё строка"));
        assertEquals(null, TocFromTextParser.footerOf("5–7"));
    }
}
