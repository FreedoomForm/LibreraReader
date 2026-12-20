package com.foobnix.pdf.info;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The bookmarks search filters by the page inside the book where the bookmark
 * sits ("4", "стр. 4", "4-10") and the list can be ordered by that page within
 * each book - the field report asked for filter and sort by page in the book.
 */
public class BookmarksPageFilterTest {

    @Test
    public void parsesExactPageQueries() {
        assertEquals(4, BookmarksPageFilter.parsePageSpec("4").from);
        assertEquals(4, BookmarksPageFilter.parsePageSpec("4").to);
        assertTrue(BookmarksPageFilter.parsePageSpec("стр. 4").valid);
        assertEquals(4, BookmarksPageFilter.parsePageSpec("стр. 4").from);
        assertTrue(BookmarksPageFilter.parsePageSpec("СТР 4").valid);
        assertTrue(BookmarksPageFilter.parsePageSpec("p4").valid);
        assertTrue(BookmarksPageFilter.parsePageSpec("page 4").valid);
        assertTrue(BookmarksPageFilter.parsePageSpec("#4").valid);
    }

    @Test
    public void parsesPageRangesAndNormalisesOrder() {
        BookmarksPageFilter.PageSpec spec = BookmarksPageFilter.parsePageSpec("4-10");
        assertTrue(spec.valid);
        assertEquals(4, spec.from);
        assertEquals(10, spec.to);

        spec = BookmarksPageFilter.parsePageSpec("стр 10-4");
        assertTrue(spec.valid);
        assertEquals(4, spec.from);
        assertEquals(10, spec.to);

        assertTrue(BookmarksPageFilter.parsePageSpec("4–10").valid); // en dash
    }

    @Test
    public void textQueriesAreNotPageSpecs() {
        assertFalse(BookmarksPageFilter.parsePageSpec("фейнман").valid);
        assertFalse(BookmarksPageFilter.parsePageSpec("").valid);
        assertFalse(BookmarksPageFilter.parsePageSpec("   ").valid);
        assertFalse(BookmarksPageFilter.parsePageSpec("4-10-20").valid);
        assertFalse(BookmarksPageFilter.parsePageSpec("модель 3").valid);
    }

    @Test
    public void pageFilterHitsOnlyTheRightPages() {
        assertTrue(BookmarksPageFilter.matchesPage("4", 4));
        assertFalse(BookmarksPageFilter.matchesPage("4", 5));
        assertTrue(BookmarksPageFilter.matchesPage("4-10", 7));
        assertFalse(BookmarksPageFilter.matchesPage("4-10", 11));
        assertFalse(BookmarksPageFilter.matchesPage("4", -1)); // unknown page
        assertFalse(BookmarksPageFilter.matchesPage("фейнман", 4)); // not a page query
    }

    @Test
    public void textFilterMatchesBookmarkTextAndBookName() {
        assertTrue(BookmarksPageFilter.matchesText("фейнман", "70448671.a6.pdf",
                "💬 Диалог с ИИ (Стр. 4)\nРичард Фейнман: слушайте"));
        assertTrue(BookmarksPageFilter.matchesText("7044", "70448671.a6.pdf", "любой текст"));
        assertFalse(BookmarksPageFilter.matchesText("фейнман", "другая.pdf", "никаких совпадений"));
        assertTrue(BookmarksPageFilter.matchesText("", "книга.pdf", "текст")); // empty matches all
    }

    @Test
    public void compareGroupsBooksAndOrdersByPage() {
        // different books: grouped by book name
        assertTrue(BookmarksPageFilter.compareByBookPage("a.pdf", 9, "b.pdf", 1, false) < 0);
        // same book: pages ascending / descending
        assertTrue(BookmarksPageFilter.compareByBookPage("a.pdf", 3, "a.pdf", 9, false) < 0);
        assertTrue(BookmarksPageFilter.compareByBookPage("a.pdf", 3, "a.pdf", 9, true) > 0);
        assertEquals(0, BookmarksPageFilter.compareByBookPage("A.pdf", 3, "a.pdf", 3, false));
    }
}
