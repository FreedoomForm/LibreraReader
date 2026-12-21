package com.foobnix.tts;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Version history of the user's AI reading-command ("role") prompt. Pure
 * string-in/string-out logic (unit-testable): the blob lives in
 * {@code AppState.ttsGemmaPromptVersions} as a JSON array
 * [{"t": epochMs, "x": promptText}, ...] newest first, capped at {@link #MAX_VERSIONS}.
 * Identical consecutive texts are never duplicated, so every distinct user edit
 * becomes its own restore point the user can return to at any time.
 */
public class PromptVersionStore {

    public static final int MAX_VERSIONS = 30;

    private PromptVersionStore() {}

    /** One saved version of the role prompt. */
    public static final class Entry {
        public final long ts;
        public final String text;

        public Entry(long ts, String text) {
            this.ts = ts;
            this.text = text == null ? "" : text;
        }
    }

    /** All versions, newest first. Never null. */
    public static java.util.List<Entry> list(String blob) {
        java.util.ArrayList<Entry> out = new java.util.ArrayList<Entry>();
        if (blob == null || blob.trim().isEmpty()) {
            return out;
        }
        try {
            JSONArray arr = new JSONArray(blob);
            for (int i = 0; i < arr.length() && i < MAX_VERSIONS; i++) {
                JSONObject o = arr.getJSONObject(i);
                out.add(new Entry(o.optLong("t", 0L), o.optString("x", "")));
            }
        } catch (Throwable ignored) {
            // corrupt history -> start clean, never crash the settings UI
        }
        return out;
    }

    /**
     * Snapshot {@code text} as the newest version and return the updated blob.
     * Empty text is never versioned (empty = "default" role); a text identical to
     * the newest version is not duplicated; older entries beyond {@link #MAX_VERSIONS}
     * are dropped.
     */
    public static String snapshot(String blob, String text, long nowMs) {
        String t = text == null ? "" : text;
        if (t.trim().isEmpty()) {
            return blob == null ? "" : blob;
        }
        java.util.List<Entry> entries = list(blob);
        if (!entries.isEmpty() && entries.get(0).text.equals(t)) {
            return blob == null ? "" : blob;
        }
        JSONArray arr = new JSONArray();
        try {
            arr.put(new JSONObject().put("t", nowMs).put("x", t));
            for (int i = 0; i < entries.size() && i < MAX_VERSIONS - 1; i++) {
                arr.put(new JSONObject().put("t", entries.get(i).ts).put("x", entries.get(i).text));
            }
        } catch (Throwable ignored) {
        }
        return arr.toString();
    }

    /** Delete the version at {@code index} (newest-first) and return the updated blob. */
    public static String delete(String blob, int index) {
        java.util.List<Entry> entries = list(blob);
        if (index < 0 || index >= entries.size()) {
            return blob == null ? "" : blob;
        }
        entries.remove(index);
        JSONArray arr = new JSONArray();
        try {
            for (Entry e : entries) {
                arr.put(new JSONObject().put("t", e.ts).put("x", e.text));
            }
        } catch (Throwable ignored) {
        }
        return arr.toString();
    }
}
