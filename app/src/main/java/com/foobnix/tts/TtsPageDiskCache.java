package com.foobnix.tts;

import android.content.Context;
import android.graphics.RectF;

import com.foobnix.LibreraApp;
import com.foobnix.android.utils.LOG;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Persistent disk cache for Gemma page analysis results and synthesized Edge TTS audio segments
 * (MP3 + word boundaries), so previously read pages play back instantaneously on subsequent
 * launches without waiting for network calls.
 */
public final class TtsPageDiskCache {

    private static final String DIR_GEMMA = "tts_gemma_cache";
    private static final String DIR_AUDIO = "tts_edge_audio_cache";

    private static final int MAX_GEMMA_FILES = 1000;
    private static final long MAX_AUDIO_CACHE_BYTES = 250L * 1024L * 1024L; // 250 MB

    private TtsPageDiskCache() {
    }

    private static File getBaseCacheDir() {
        Context ctx = LibreraApp.context;
        if (ctx == null) {
            return null;
        }
        return ctx.getCacheDir();
    }

    private static File getDir(String sub) {
        File base = getBaseCacheDir();
        if (base == null) {
            return null;
        }
        File d = new File(base, sub);
        if (!d.exists()) {
            d.mkdirs();
        }
        return d;
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input == null ? 0 : input.hashCode());
        }
    }

    // ==================== LOCAL AI PAGE CACHE (WITH READER PERSONA PROMPT VERIFICATION) ====================

    public static String buildGemmaKey(String bookPath, int pageNumber, String rawText, String customPrompt) {
        String configuredVoice = "";
        try {
            if (com.foobnix.model.AppState.get() != null && com.foobnix.model.AppState.get().ttsEdgeVoice != null) {
                configuredVoice = com.foobnix.model.AppState.get().ttsEdgeVoice.trim();
            }
        } catch (Throwable ignored) {
        }
        return buildGemmaKey(bookPath, pageNumber, rawText, customPrompt, configuredVoice);
    }

    public static String buildGemmaKey(
            String bookPath,
            int pageNumber,
            String rawText,
            String customPrompt,
            String configuredVoice) {
        // The configured voice is deliberately NOT part of the key (v10): the page
        // analysis is voice-agnostic - EdgeTtsClient.resolveVoice() always prefers the
        // user's explicit voice at synthesis time. Keeping the voice in the key made
        // every voice switch a full AI re-analysis of already-read pages (5+ minute
        // waits); now switching voice reuses the cached analysis instantly.
        // v11 (2026-12-24 dialogue fix): the page ANALYSIS itself changed - speaker
        // labels are no longer spoken aloud and every dialogue segment now carries its
        // own per-character voice - so every v10 cache entry (names spoken, single
        // voice) must be re-analyzed once under the new prompt rules.
        String safeText = rawText == null ? "" : rawText.trim();
        String safePrompt = GemmaVoicePersona.resolveEffectivePromptForCache(customPrompt);
        String raw = "v11|" + GemmaPageReader.getActiveCacheModelTag()
                + "|b=" + (bookPath == null ? "" : bookPath)
                + "|p=" + pageNumber
                + "|t=" + sha256Hex(safeText) + ":" + safeText.length()
                + "|pr=" + sha256Hex(safePrompt) + ":" + safePrompt
                + "|sov=" + sha256Hex(GemmaPageReader.remotePageSystemPrompt == null
                        ? "" : GemmaPageReader.remotePageSystemPrompt.trim());
        return sha256Hex(raw);
    }

    public static boolean hasGemmaPage(String key) {
        return hasGemmaPage(key, null);
    }

    public static boolean hasGemmaPage(String key, String expectedCustomPrompt) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        File dir = getDir(DIR_GEMMA);
        if (dir == null) {
            return false;
        }
        File f = new File(dir, key + ".json");
        if (!f.isFile() || f.length() <= 2) {
            return false;
        }
        if (expectedCustomPrompt != null) {
            try {
                JSONObject obj = new JSONObject(readUtf8(f));
                String savedHash = obj.optString("promptHash", "");
                if (!savedHash.isEmpty()) {
                    String wantHash = sha256Hex(GemmaVoicePersona.resolveEffectivePromptForCache(expectedCustomPrompt));
                    if (!savedHash.equals(wantHash)) {
                        return false;
                    }
                }
            } catch (Throwable t) {
                return false;
            }
        }
        return true;
    }

    public static GemmaPageReader.PageResult getGemmaPage(String key) {
        return getGemmaPage(key, null);
    }

    public static GemmaPageReader.PageResult getGemmaPage(String key, String expectedCustomPrompt) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        File dir = getDir(DIR_GEMMA);
        if (dir == null) {
            return null;
        }
        File f = new File(dir, key + ".json");
        if (!f.isFile() || f.length() <= 2) {
            return null;
        }
        try {
            String jsonStr = readUtf8(f);
            JSONObject obj = new JSONObject(jsonStr);
            if (expectedCustomPrompt != null) {
                String savedHash = obj.optString("promptHash", "");
                if (!savedHash.isEmpty()) {
                    String wantHash = sha256Hex(GemmaVoicePersona.resolveEffectivePromptForCache(expectedCustomPrompt));
                    if (!savedHash.equals(wantHash)) {
                        return null;
                    }
                }
            }
            String lang = obj.optString("languageCode", "");
            String voice = obj.optString("recommendedVoice", "");
            String bgMusic = obj.optString("bgMusic", "");
            float bgVolume = (float) obj.optDouble("bgVolume", 0.18);
            VoiceFilterEngine.Params voiceFilter = VoiceFilterEngine.Params.fromJson(obj.optJSONObject("voiceFilter"));
            JSONArray segArr = obj.optJSONArray("segments");
            if (segArr == null || segArr.length() == 0) {
                return null;
            }
            List<GemmaPageReader.Segment> segments = new ArrayList<GemmaPageReader.Segment>(segArr.length());
            for (int i = 0; i < segArr.length(); i++) {
                JSONObject s = segArr.optJSONObject(i);
                if (s == null) continue;
                String text = s.optString("text", "").trim();
                if (text.isEmpty()) continue;
                String sourceText = s.optString("sourceText", text).trim();
                boolean isVisual = s.optBoolean("isVisual", false);
                RectF box = null;
                JSONArray boxArr = s.optJSONArray("box");
                if (boxArr != null && boxArr.length() == 4) {
                    float left = (float) boxArr.optDouble(0, -1);
                    float top = (float) boxArr.optDouble(1, -1);
                    float right = (float) boxArr.optDouble(2, -1);
                    float bottom = (float) boxArr.optDouble(3, -1);
                    if (left >= 0f && top >= 0f && right > left && bottom > top) {
                        box = new RectF(left, top, right, bottom);
                    }
                }
                String segBgMusic = s.optString("bgMusic", "");
                float segBgVolume = (float) s.optDouble("bgVolume", -1.0);
                String segVoice = s.optString("voice", "").trim();
                VoiceFilterEngine.Params segVf = VoiceFilterEngine.Params.fromJson(s.optJSONObject("voiceFilter"));
                segments.add(new GemmaPageReader.Segment(isVisual, text, sourceText, box, segBgMusic, segBgVolume, segVoice, segVf,
                        GemmaPageReader.Segment.parseHlAnchors(s.optJSONArray("hl")),
                        GemmaPageReader.Segment.parsePhraseMap(s.optJSONArray("map"))));
            }
            if (segments.isEmpty()) {
                return null;
            }
            // Touch file for LRU
            try {
                f.setLastModified(System.currentTimeMillis());
            } catch (Throwable ignored) {}
            return new GemmaPageReader.PageResult(lang, voice, voiceFilter, bgMusic, bgVolume, segments);
        } catch (Throwable t) {
            LOG.e(t);
            return null;
        }
    }

    public static void putGemmaPage(String key, GemmaPageReader.PageResult result) {
        putGemmaPage(key, result, null);
    }

    public static void putGemmaPage(String key, GemmaPageReader.PageResult result, String customPrompt) {
        if (key == null || key.isEmpty() || result == null || result.segments == null || result.segments.isEmpty()) {
            return;
        }
        File dir = getDir(DIR_GEMMA);
        if (dir == null) {
            return;
        }
        try {
            JSONObject obj = new JSONObject();
            if (customPrompt != null) {
                obj.put("promptHash", sha256Hex(GemmaVoicePersona.resolveEffectivePromptForCache(customPrompt)));
            }
            obj.put("languageCode", result.languageCode == null ? "" : result.languageCode);
            obj.put("recommendedVoice", result.recommendedVoice == null ? "" : result.recommendedVoice);
            obj.put("bgMusic", result.bgMusic == null ? "" : result.bgMusic);
            obj.put("bgVolume", result.bgVolume);
            if (result.voiceFilter != null) {
                obj.put("voiceFilter", result.voiceFilter.toJson());
            }
            JSONArray segArr = new JSONArray();
            for (GemmaPageReader.Segment s : result.segments) {
                if (s == null || s.text == null || s.text.trim().isEmpty()) continue;
                JSONObject so = new JSONObject();
                so.put("isVisual", s.isVisual);
                so.put("text", s.text);
                if (s.sourceText != null && !s.sourceText.equals(s.text)) {
                    so.put("sourceText", s.sourceText);
                }
                if (s.hlAnchors != null && s.hlAnchors.length > 0) {
                    JSONArray hl = new JSONArray();
                    for (String a : s.hlAnchors) {
                        hl.put(a);
                    }
                    so.put("hl", hl);
                }
                if (s.hlMap != null && s.hlMap.length > 0) {
                    JSONArray mp = new JSONArray();
                    for (String[] pair : s.hlMap) {
                        JSONArray p = new JSONArray();
                        p.put(pair[0]);
                        p.put(pair[1]);
                        mp.put(p);
                    }
                    so.put("map", mp);
                }
                if (s.bgMusic != null && !s.bgMusic.isEmpty()) {
                    so.put("bgMusic", s.bgMusic);
                }
                if (s.bgVolume >= 0f) {
                    so.put("bgVolume", s.bgVolume);
                }
                if (s.voice != null && !s.voice.isEmpty()) {
                    so.put("voice", s.voice);
                }
                if (s.voiceFilter != null && !s.voiceFilter.isNeutral()) {
                    so.put("voiceFilter", s.voiceFilter.toJson());
                }
                if (s.box != null) {
                    JSONArray b = new JSONArray();
                    b.put(s.box.left);
                    b.put(s.box.top);
                    b.put(s.box.right);
                    b.put(s.box.bottom);
                    so.put("box", b);
                }
                segArr.put(so);
            }
            obj.put("segments", segArr);

            File tmp = new File(dir, key + ".tmp");
            File dst = new File(dir, key + ".json");
            writeBytes(tmp, obj.toString().getBytes(StandardCharsets.UTF_8));
            if (dst.exists()) {
                dst.delete();
            }
            tmp.renameTo(dst);
            pruneGemmaCacheIfNeeded(dir);
        } catch (Throwable t) {
            LOG.e(t);
        }
    }

    private static void pruneGemmaCacheIfNeeded(File dir) {
        try {
            File[] files = dir.listFiles();
            if (files == null || files.length <= MAX_GEMMA_FILES) {
                return;
            }
            Arrays.sort(files, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return Long.compare(a.lastModified(), b.lastModified());
                }
            });
            int toDelete = files.length - (MAX_GEMMA_FILES * 4 / 5);
            for (int i = 0; i < toDelete && i < files.length; i++) {
                files[i].delete();
            }
        } catch (Throwable ignored) {}
    }

    // ==================== EDGE TTS AUDIO SEGMENT CACHE ====================

    public static String buildEdgeAudioKey(String text, String voiceName, float speed, float pitch) {
        String safeVoice = (voiceName != null && !voiceName.trim().isEmpty())
                ? voiceName.trim()
                : "en-US-AndrewMultilingualNeural";
        int speedKey = Math.round(Math.max(0.25f, Math.min(2.5f, speed)) * 100f);
        int pitchKey = Math.round(Math.max(0.5f, Math.min(2.0f, pitch)) * 100f);
        String raw = "v2|voice=" + safeVoice
                + "|spd=" + speedKey
                + "|pit=" + pitchKey
                + "|txt=" + (text == null ? "" : text.trim());
        return sha256Hex(raw);
    }

    public static EdgeTtsClient.SynthesisResult getEdgeAudio(String key, File targetOutFile) {
        if (key == null || key.isEmpty() || targetOutFile == null) {
            return null;
        }
        File dir = getDir(DIR_AUDIO);
        if (dir == null) {
            return null;
        }
        File mp3File = new File(dir, key + ".mp3");
        File metaFile = new File(dir, key + ".json");
        if (!mp3File.isFile() || mp3File.length() == 0) {
            return null;
        }
        try {
            byte[] mp3Bytes = readBytes(mp3File);
            if (mp3Bytes.length == 0) {
                return null;
            }
            File parent = targetOutFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            writeBytes(targetOutFile, mp3Bytes);

            List<EdgeTtsClient.WordBoundary> boundaries = new ArrayList<EdgeTtsClient.WordBoundary>();
            if (metaFile.isFile() && metaFile.length() > 0) {
                try {
                    JSONArray arr = new JSONArray(readUtf8(metaFile));
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        long off = o.optLong("o", 0L);
                        long dur = o.optLong("d", 0L);
                        String w = o.optString("t", "");
                        if (!w.isEmpty()) {
                            boundaries.add(new EdgeTtsClient.WordBoundary(off, dur, w));
                        }
                    }
                } catch (Throwable ignored) {}
            }

            long now = System.currentTimeMillis();
            try {
                mp3File.setLastModified(now);
                if (metaFile.exists()) metaFile.setLastModified(now);
            } catch (Throwable ignored) {}

            return new EdgeTtsClient.SynthesisResult(targetOutFile, boundaries);
        } catch (Throwable t) {
            LOG.e(t);
            return null;
        }
    }

    public static void putEdgeAudio(String key, byte[] mp3Bytes, List<EdgeTtsClient.WordBoundary> boundaries) {
        if (key == null || key.isEmpty() || mp3Bytes == null || mp3Bytes.length == 0) {
            return;
        }
        File dir = getDir(DIR_AUDIO);
        if (dir == null) {
            return;
        }
        try {
            File tmpMp3 = new File(dir, key + ".mp3.tmp");
            File dstMp3 = new File(dir, key + ".mp3");
            writeBytes(tmpMp3, mp3Bytes);
            if (dstMp3.exists()) dstMp3.delete();
            tmpMp3.renameTo(dstMp3);

            JSONArray arr = new JSONArray();
            if (boundaries != null) {
                for (EdgeTtsClient.WordBoundary wb : boundaries) {
                    if (wb == null || wb.text == null || wb.text.isEmpty()) continue;
                    JSONObject o = new JSONObject();
                    o.put("o", wb.offsetMs);
                    o.put("d", wb.durationMs);
                    o.put("t", wb.text);
                    arr.put(o);
                }
            }
            File tmpMeta = new File(dir, key + ".json.tmp");
            File dstMeta = new File(dir, key + ".json");
            writeBytes(tmpMeta, arr.toString().getBytes(StandardCharsets.UTF_8));
            if (dstMeta.exists()) dstMeta.delete();
            tmpMeta.renameTo(dstMeta);

            pruneAudioCacheIfNeeded(dir);
        } catch (Throwable t) {
            LOG.e(t);
        }
    }

    public static void invalidateAudioEntry(String key) {
        if (key == null || key.isEmpty()) {
            return;
        }
        File dir = getDir(DIR_AUDIO);
        if (dir == null) {
            return;
        }
        try {
            new File(dir, key + ".mp3").delete();
            new File(dir, key + ".json").delete();
        } catch (Throwable ignored) {}
    }

    public static void clearAll() {
        deleteDirContents(getDir(DIR_GEMMA));
        deleteDirContents(getDir(DIR_AUDIO));
    }

    private static void deleteDirContents(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            try {
                f.delete();
            } catch (Throwable ignored) {}
        }
    }

    private static void pruneAudioCacheIfNeeded(File dir) {
        try {
            File[] files = dir.listFiles();
            if (files == null || files.length == 0) {
                return;
            }
            long totalBytes = 0L;
            for (File f : files) {
                totalBytes += f.length();
            }
            if (totalBytes <= MAX_AUDIO_CACHE_BYTES) {
                return;
            }
            Arrays.sort(files, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return Long.compare(a.lastModified(), b.lastModified());
                }
            });
            long targetBytes = (MAX_AUDIO_CACHE_BYTES * 4L) / 5L;
            for (File f : files) {
                if (totalBytes <= targetBytes) {
                    break;
                }
                long len = f.length();
                if (f.delete()) {
                    totalBytes -= len;
                }
            }
        } catch (Throwable ignored) {}
    }

    private static byte[] readBytes(File f) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream((int) Math.min(f.length(), 2 * 1024 * 1024));
        byte[] buf = new byte[16384];
        try (FileInputStream fis = new FileInputStream(f)) {
            int n;
            while ((n = fis.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
        }
        return baos.toByteArray();
    }

    private static String readUtf8(File f) throws Exception {
        return new String(readBytes(f), StandardCharsets.UTF_8);
    }

    private static void writeBytes(File f, byte[] data) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
        }
    }
}
