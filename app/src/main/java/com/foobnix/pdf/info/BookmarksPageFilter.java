package com.foobnix.pdf.info;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Filtering and ordering helpers for the bookmarks list: the search box filters
 * by the page inside the book where the bookmark sits ("4", "стр. 4", "4-10")
 * in addition to the plain text of the bookmark, and the list can be ordered by
 * that page within each book. Pure text logic with no Android dependencies so it
 * can be unit tested on the JVM.
 */
public final class BookmarksPageFilter {

    /** "4", "стр. 4", "с. 4", "p4", "page 4", "#4", "4-10", "стр 4-10" (case-insensitive). */
    private static final Pattern PAGE_QUERY = Pattern.compile(
            "^(?:стр\\.?|с\\.?|page|p|#)?\\s*(\\d{1,4})(?:\\s*[-\\u2013\\u2014]\\s*(\\d{1,4}))?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private BookmarksPageFilter() {
    }

    /** Parsed page part of a query; from == to for an exact page. */
    public static final class PageSpec {
        public final boolean valid;
        public final int from;
        public final int to;

        PageSpec(final boolean valid, final int from, final int to) {
            this.valid = valid;
            this.from = from;
            this.to = to;
        }
    }

    /** Parses the whole query as a page (range) specification. */
    public static PageSpec parsePageSpec(final String rawQuery) {
        if (rawQuery == null) {
            return new PageSpec(false, 0, 0);
        }
        final String q = rawQuery.trim();
        if (q.isEmpty()) {
            return new PageSpec(false, 0, 0);
        }
        final Matcher m = PAGE_QUERY.matcher(q);
        if (!m.matches()) {
            return new PageSpec(false, 0, 0);
        }
        try {
            int from = Integer.parseInt(m.group(1));
            int to = m.group(2) != null ? Integer.parseInt(m.group(2)) : from;
            if (to < from) {
                final int t = from;
                from = to;
                to = t;
            }
            return new PageSpec(true, from, to);
        } catch (NumberFormatException e) {
            return new PageSpec(false, 0, 0);
        }
    }

    /**
     * True when the query is a page specification and the bookmark sits on one
     * of those pages. Non page queries never match here; the caller falls back
     * to {@link #matchesText}.
     *
     * @param page page of the bookmark inside its book, or -1 when unknown
     */
    public static boolean matchesPage(final String rawQuery, final int page) {
        final PageSpec spec = parsePageSpec(rawQuery);
        return spec.valid && page >= spec.from && page <= spec.to;
    }

    /** True when the query occurs in the bookmark text or in the book name. */
    public static boolean matchesText(final String rawQuery, final String bookName, final String bookmarkText) {
        final String q = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.US);
        if (q.isEmpty()) {
            return true;
        }
        if (bookmarkText != null && bookmarkText.toLowerCase(Locale.US).contains(q)) {
            return true;
        }
        return bookName != null && bookName.toLowerCase(Locale.US).contains(q);
    }

    /**
     * Orders bookmarks by the page inside their book; books stay grouped and
     * ties fall back to the book name so the result is stable.
     */
    public static int compareByBookPage(final String bookA, final int pageA, final String bookB, final int pageB,
                                        final boolean desc) {
        final int byBook = bookA == null ? (bookB == null ? 0 : -1) : (bookB == null ? 1 : bookA.compareToIgnoreCase(bookB));
        if (byBook != 0) {
            return byBook;
        }
        return desc ? Integer.compare(pageB, pageA) : Integer.compare(pageA, pageB);
    }
}
