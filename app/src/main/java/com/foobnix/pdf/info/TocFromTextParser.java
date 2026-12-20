package com.foobnix.pdf.info;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds a table of contents from the text of the printed "Содержание" pages of a
 * book that has no embedded PDF outline, so the contents dialog is never blank.
 *
 * <p>Pure text parsing with no Android dependencies so it can be unit tested on the
 * JVM. A printed row looks like {@code "3.1. Задача о назначениях …… 15"}: an
 * optional leading section number, a title (optionally followed by dot leaders)
 * and the printed page number at the end of the line.</p>
 */
public final class TocFromTextParser {

    /** One parsed table-of-contents row. */
    public static final class TocEntry {
        /** Row title as printed (the leading section number is kept). */
        public final String title;
        /** 1-based real page number inside the document. */
        public final int realPage;
        /** 0 = top level entry, 1 = "3.1" style subsection, ... */
        public final int level;

        public TocEntry(final String title, final int realPage, final int level) {
            this.title = title;
            this.realPage = realPage;
            this.level = level;
        }
    }

    /** Leading "3.1." style section number: the level is the number of dots. */
    private static final Pattern LEADING_NUMBER = Pattern.compile("^(\\d+(?:\\.\\d+)*)\\.?\\s+(.+)$");
    /** A printed page number at the very end of the row. */
    private static final Pattern TRAILING_PAGE = Pattern.compile("^(.*\\S)\\s+(\\d{1,4})$");
    /** Dot leaders between the title and the printed page number. */
    private static final Pattern LEADERS = Pattern.compile("[.\\u2026\\s]+$");
    /** A lone number: the printed page footer of a page. */
    private static final Pattern FOOTER = Pattern.compile("^\\d{1,4}$");

    /** Minimum rows on one page for the page to be recognised as a TOC page. */
    static final int MIN_TOC_ROWS = 4;
    /** Continuation TOC pages need at least this many rows. */
    static final int MIN_TOC_ROWS_MORE = 3;

    private TocFromTextParser() {
    }

    /**
     * Parses the printed TOC rows of one page.
     *
     * @param pageText      text of the page
     * @param pageCount     total pages of the document (sanity bound for the numbers)
     * @param printedOffset printed + offset = real 1-based page
     */
    public static List<TocEntry> parsePage(final String pageText, final int pageCount, final int printedOffset) {
        final List<TocEntry> out = new ArrayList<TocEntry>();
        if (pageText == null || pageText.isEmpty()) {
            return out;
        }
        for (final String raw : pageText.split("\n")) {
            final TocEntry entry = parseLine(raw, pageCount, printedOffset);
            if (entry != null) {
                out.add(entry);
            }
        }
        return out;
    }

    /** Parses a single printed TOC row; returns null for body text and footers. */
    static TocEntry parseLine(final String raw, final int pageCount, final int printedOffset) {
        final String line = raw == null ? "" : raw.trim();
        if (line.isEmpty()) {
            return null;
        }

        final Matcher tail = TRAILING_PAGE.matcher(line);
        if (!tail.matches()) {
            return null;
        }

        final int printed;
        try {
            printed = Integer.parseInt(tail.group(2));
        } catch (NumberFormatException e) {
            return null;
        }
        // The printed page number must look like a real one.
        if (printed < 1 || printed > Math.max(pageCount, 1) + 25) {
            return null;
        }

        final String title = LEADERS.matcher(tail.group(1)).replaceAll("").trim();
        if (title.length() < 3) {
            // bare numbers (page footers) and one-letter noise
            return null;
        }

        int level = 0;
        final Matcher head = LEADING_NUMBER.matcher(title);
        if (head.matches()) {
            level = head.group(1).split("\\.").length - 1;
        }

        int realPage = printed + printedOffset;
        if (realPage < 1) {
            realPage = 1;
        }
        return new TocEntry(title, realPage, level);
    }

    /**
     * Scans the extracted texts of the leading pages and returns the printed
     * table of contents with pages mapped to real document pages.
     *
     * @param pageTexts pageTexts[i] = text of the real page i + 1
     * @param pageCount total number of pages in the document
     */
    public static List<TocEntry> buildTocFromTexts(final List<String> pageTexts, final int pageCount) {
        final List<TocEntry> out = new ArrayList<TocEntry>();
        if (pageTexts == null || pageTexts.isEmpty()) {
            return out;
        }

        for (int i = 0; i < pageTexts.size(); i++) {
            List<TocEntry> rows = parsePage(pageTexts.get(i), pageCount, 0);
            if (rows.size() < MIN_TOC_ROWS || !isMonotonic(rows)) {
                continue;
            }

            final int offset = inferPrintedOffset(pageTexts, i);
            out.addAll(parsePage(pageTexts.get(i), pageCount, offset));
            for (int j = i + 1; j < pageTexts.size(); j++) {
                final List<TocEntry> more = parsePage(pageTexts.get(j), pageCount, offset);
                if (more.size() < MIN_TOC_ROWS_MORE || !isMonotonic(more) || !isMonotonic(out, more)) {
                    break;
                }
                out.addAll(more);
            }
            return out;
        }
        return out;
    }

    /** Printed page numbers of real TOC rows never run backwards. */
    static boolean isMonotonic(final List<TocEntry> rows) {
        return isMonotonic(rows, null);
    }

    static boolean isMonotonic(final List<TocEntry> rows, final List<TocEntry> more) {
        int prev = Integer.MIN_VALUE;
        for (final TocEntry e : rows) {
            if (e.realPage < prev) {
                return false;
            }
            prev = e.realPage;
        }
        if (more != null) {
            for (final TocEntry e : more) {
                if (e.realPage < prev) {
                    return false;
                }
                prev = e.realPage;
            }
        }
        return true;
    }

    /**
     * The rows carry printed page numbers; map them to real pages using the
     * numeric footers of the scanned pages (printed + offset = real, 1-based).
     * Falls back to 0 (printed == real) when no footer is found.
     */
    static int inferPrintedOffset(final List<String> pageTexts, final int tocIndex) {
        final Integer toc = footerOf(pageTexts.get(tocIndex));
        if (toc != null) {
            return (tocIndex + 1) - toc;
        }
        for (int k = tocIndex - 1; k >= 0; k--) {
            final Integer f = footerOf(pageTexts.get(k));
            if (f != null) {
                return (k + 1) - f;
            }
        }
        for (int k = tocIndex + 1; k < pageTexts.size(); k++) {
            final Integer f = footerOf(pageTexts.get(k));
            if (f != null) {
                return (k + 1) - f;
            }
        }
        return 0;
    }

    /** The printed page number: a lone number on the last content line of the page. */
    static Integer footerOf(final String pageText) {
        if (pageText == null) {
            return null;
        }
        final String[] lines = pageText.split("\n");
        for (int i = lines.length - 1; i >= 0 && i >= lines.length - 3; i--) {
            final String t = lines[i].trim();
            if (t.isEmpty()) {
                continue;
            }
            if (FOOTER.matcher(t).matches()) {
                try {
                    return Integer.parseInt(t);
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            return null;
        }
        return null;
    }
}
