package com.foobnix.tts;

import android.annotation.TargetApi;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.media.audiofx.Equalizer;
import android.os.Build;

import com.foobnix.android.utils.LOG;

import org.json.JSONObject;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Locale;

/**
 * Real-time AI Voice Character DSP Filter layered over Microsoft Edge TTS.
 *
 * Gemma designs {@link Params} from the user's persona prompt (for example,
 * "Einstein" -> deeper fundamental pitch, measured pace, warm chest resonance,
 * softer sibilance, subtle elder vocal micro-tremor/vibrato, gentle room study
 * ambience, and soft analog warmth). During playback, decoded MP3 PCM frames
 * pass through a zero-latency biquad EQ + analog warmth saturator + vocal
 * vibrato/breathiness + Schroeder room ambience chain in real time before
 * entering {@link AudioTrack} (with {@link PlaybackParams} pitch/speed morphing).
 */
public final class VoiceFilterEngine {

    private static final String TAG = "VoiceFilterEngine";
    public static final String DIAG_TAG = "TtsDiag";

    private VoiceFilterEngine() {
    }

    public interface PositionCallback {
        void onPositionMs(long sourcePositionMs);
    }

    /**
     * Immutable DSP parameter set produced by Gemma (or heuristic persona fallback).
     */
    public static final class Params {
        /** Fundamental pitch multiplier (0.70 = deep baritone, 1.0 = neutral, 1.35 = higher). */
        public final float pitch;
        /** Cadence/tempo multiplier relative to user speed (0.75 = deliberate, 1.25 = brisk). */
        public final float rate;
        /** Low-shelf bass/chest resonance in dB (-10 .. +10 dB around 140 Hz). */
        public final float bassDb;
        /** Warmth / body peaking EQ in dB (-10 .. +10 dB around 420 Hz). */
        public final float midWarmthDb;
        /** Vocal presence / formant clarity peaking EQ in dB (-10 .. +10 dB around 2600 Hz). */
        public final float presenceDb;
        /** High-shelf air / sibilance roll-off in dB (-12 .. +10 dB around 6000 Hz). */
        public final float trebleDb;
        /** Soft tube/tape harmonic saturation (0.0 .. 1.0) for vintage/aged vocal richness. */
        public final float warmthDrive;
        /** Subtle elder/raspy breathiness & vocal texture (0.0 .. 0.6). */
        public final float breathiness;
        /** Subtle vocal micro-tremor / vibrato depth (0.0 .. 1.0, e.g. 0.28 for older voice). */
        public final float vibratoDepth;
        /** Vibrato LFO rate in Hz (3.5 .. 7.5 Hz; ~5.2 Hz sounds natural for aged vocal cords). */
        public final float vibratoHz;
        /** Acoustic room/study ambience wet mix (0.0 .. 0.55). */
        public final float roomMix;
        /** Optional human-readable label for diagnostics/UI (e.g. "Albert Einstein"). */
        public final String presetLabel;

        public static final Params NEUTRAL = new Params(
                1.0f, 1.0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 5.2f, 0f, "Neutral");

        public Params(
                float pitch,
                float rate,
                float bassDb,
                float midWarmthDb,
                float presenceDb,
                float trebleDb,
                float warmthDrive,
                float breathiness,
                float vibratoDepth,
                float vibratoHz,
                float roomMix,
                String presetLabel) {
            this.pitch = clamp(pitch, 0.70f, 1.35f);
            this.rate = clamp(rate, 0.75f, 1.30f);
            this.bassDb = clamp(bassDb, -10f, 10f);
            this.midWarmthDb = clamp(midWarmthDb, -10f, 10f);
            this.presenceDb = clamp(presenceDb, -10f, 10f);
            this.trebleDb = clamp(trebleDb, -12f, 10f);
            this.warmthDrive = clamp(warmthDrive, 0f, 1f);
            this.breathiness = clamp(breathiness, 0f, 0.6f);
            this.vibratoDepth = clamp(vibratoDepth, 0f, 1f);
            this.vibratoHz = clamp(vibratoHz, 3.5f, 7.5f);
            this.roomMix = clamp(roomMix, 0f, 0.55f);
            this.presetLabel = presetLabel == null ? "" : presetLabel.trim();
        }

        public boolean isNeutral() {
            return Math.abs(pitch - 1.0f) < 0.02f
                    && Math.abs(rate - 1.0f) < 0.02f
                    && Math.abs(bassDb) < 0.4f
                    && Math.abs(midWarmthDb) < 0.4f
                    && Math.abs(presenceDb) < 0.4f
                    && Math.abs(trebleDb) < 0.4f
                    && warmthDrive < 0.03f
                    && breathiness < 0.02f
                    && vibratoDepth < 0.03f
                    && roomMix < 0.02f;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("pitch", pitch);
                o.put("rate", rate);
                o.put("bassDb", bassDb);
                o.put("midWarmthDb", midWarmthDb);
                o.put("presenceDb", presenceDb);
                o.put("trebleDb", trebleDb);
                o.put("warmthDrive", warmthDrive);
                o.put("breathiness", breathiness);
                o.put("vibratoDepth", vibratoDepth);
                o.put("vibratoHz", vibratoHz);
                o.put("roomMix", roomMix);
                if (!presetLabel.isEmpty()) {
                    o.put("presetLabel", presetLabel);
                }
            } catch (Throwable ignored) {
            }
            return o;
        }

        public static Params fromJson(JSONObject o) {
            if (o == null) {
                return null;
            }
            try {
                float pitch = (float) o.optDouble("pitch", 1.0);
                float rate = (float) o.optDouble("rate", 1.0);
                float bassDb = (float) o.optDouble("bassDb", 0.0);
                float midWarmthDb = (float) o.optDouble("midWarmthDb", 0.0);
                float presenceDb = (float) o.optDouble("presenceDb", 0.0);
                float trebleDb = (float) o.optDouble("trebleDb", 0.0);
                float warmthDrive = (float) o.optDouble("warmthDrive", 0.0);
                float breathiness = (float) o.optDouble("breathiness", 0.0);
                float vibratoDepth = (float) o.optDouble("vibratoDepth", 0.0);
                float vibratoHz = (float) o.optDouble("vibratoHz", 5.2);
                float roomMix = (float) o.optDouble("roomMix", 0.0);
                String label = o.optString("presetLabel", "");
                return new Params(
                        pitch, rate, bassDb, midWarmthDb, presenceDb, trebleDb,
                        warmthDrive, breathiness, vibratoDepth, vibratoHz, roomMix, label);
            } catch (Throwable t) {
                return null;
            }
        }

        /**
         * Fallback character profile inferred from a custom prompt when Gemma is offline
         * or returned neutral values despite an explicit character request.
         */
        public static Params inferFromPrompt(String customPrompt) {
            if (customPrompt == null || customPrompt.trim().isEmpty()) {
                return NEUTRAL;
            }
            String low = customPrompt.toLowerCase(Locale.ROOT);
            if (low.contains("einstein") || low.contains("эйнштейн")) {
                return new Params(
                        0.87f,   // deeper older baritone pitch
                        0.92f,   // thoughtful, unhurried cadence
                        4.2f,    // warm chest resonance
                        3.5f,    // rich lower-mid body
                        -1.5f,   // softened upper-mid harshness
                        -3.8f,   // gentle vintage roll-off
                        0.32f,   // warm analog harmonic saturation
                        0.12f,   // subtle elder vocal texture
                        0.26f,   // gentle natural vocal micro-tremor
                        5.1f,    // 5.1 Hz elder vocal tremor
                        0.14f,   // cozy wooden study room ambience
                        "Albert Einstein");
            }
            if (low.contains("old") || low.contains("elder") || low.contains("wise")
                    || low.contains("grandfather") || low.contains("старик") || low.contains("мудрец")
                    || low.contains("дедушк")) {
                return new Params(0.86f, 0.90f, 3.8f, 3.0f, -1.2f, -3.5f, 0.30f, 0.14f, 0.30f, 5.0f, 0.12f, "Wise Elder");
            }
            if (low.contains("physic") || low.contains("professor") || low.contains("teacher")
                    || low.contains("физик") || low.contains("профессор") || low.contains("учител")) {
                return new Params(0.95f, 0.97f, 2.2f, 1.8f, 2.0f, 0.5f, 0.14f, 0.02f, 0.05f, 5.4f, 0.10f, "Physics Professor");
            }
            if (low.contains("story") || low.contains("audiobook") || low.contains("narrator")
                    || low.contains("рассказ") || low.contains("диктор") || low.contains("сказоч")) {
                return new Params(0.94f, 0.95f, 3.5f, 2.4f, 1.8f, -1.0f, 0.22f, 0.04f, 0.06f, 5.2f, 0.15f, "Warm Storyteller");
            }
            if (low.contains("deep") || low.contains("noir") || low.contains("movie trailer")
                    || low.contains("бас") || low.contains("низк")) {
                return new Params(0.80f, 0.92f, 6.0f, 3.5f, 1.5f, -2.0f, 0.35f, 0.08f, 0.08f, 4.8f, 0.18f, "Deep Cinema");
            }
            if (low.contains("radio") || low.contains("vintage") || low.contains("1940")
                    || low.contains("радио") || low.contains("винтаж")) {
                return new Params(0.93f, 0.96f, -5.0f, 4.5f, 3.5f, -7.5f, 0.48f, 0.16f, 0.12f, 5.3f, 0.08f, "Vintage Radio");
            }
            return NEUTRAL;
        }

        @Override
        public String toString() {
            return String.format(Locale.US,
                    "VoiceFilter[label=%s, pitch=%.2f, rate=%.2f, eq=(%.1f,%.1f,%.1f,%.1f)dB, warmth=%.2f, breath=%.2f, vib=%.2f, room=%.2f]",
                    presetLabel, pitch, rate, bassDb, midWarmthDb, presenceDb, trebleDb,
                    warmthDrive, breathiness, vibratoDepth, roomMix);
        }
    }

    private static float clamp(float v, float lo, float hi) {
        if (Float.isNaN(v) || Float.isInfinite(v)) {
            return lo;
        }
        return Math.max(lo, Math.min(hi, v));
    }

    // =====================================================================
    // Real-time PCM DSP Processor (Zero-Allocation Inner Loop)
    // =====================================================================

    public static final class PcmDspChain {
        private final Params params;
        private final int sampleRate;
        private final Biquad lowShelf;
        private final Biquad midPeak;
        private final Biquad presencePeak;
        private final Biquad highShelf;

        // Fractional-delay vibrato ring buffer (up to 12 ms)
        private final float[] vibBuf;
        private int vibWriteIdx = 0;
        private double vibPhase = 0.0;
        private final double vibPhaseInc;
        private final float vibBaseDelaySamples;
        private final float vibModSamples;

        // Compact 2-comb + 1-allpass warm room ambience
        private final float[] comb1;
        private final float[] comb2;
        private final float[] allpass;
        private int c1Idx = 0;
        private int c2Idx = 0;
        private int apIdx = 0;
        private float c1Lp = 0f;
        private float c2Lp = 0f;

        // Breathiness PRNG & high-pass state
        private int rngState = 0x6D2B79F5;
        private float breathPrev = 0f;
        private float envFollower = 0f;

        public PcmDspChain(Params params, int sampleRate) {
            this.params = params != null ? params : Params.NEUTRAL;
            this.sampleRate = Math.max(8000, sampleRate);

            this.lowShelf = Biquad.lowShelf(this.sampleRate, 145.0, 0.707, this.params.bassDb);
            this.midPeak = Biquad.peaking(this.sampleRate, 420.0, 0.90, this.params.midWarmthDb);
            this.presencePeak = Biquad.peaking(this.sampleRate, 2650.0, 1.10, this.params.presenceDb);
            this.highShelf = Biquad.highShelf(this.sampleRate, 5800.0, 0.707, this.params.trebleDb);

            int maxVibSamples = Math.max(64, (int) (this.sampleRate * 0.012f));
            this.vibBuf = new float[maxVibSamples];
            this.vibBaseDelaySamples = this.sampleRate * 0.0035f;
            this.vibModSamples = this.sampleRate * 0.0018f * this.params.vibratoDepth;
            this.vibPhaseInc = (2.0 * Math.PI * this.params.vibratoHz) / this.sampleRate;

            this.comb1 = new float[Math.max(64, (int) (this.sampleRate * 0.0297f))];
            this.comb2 = new float[Math.max(64, (int) (this.sampleRate * 0.0371f))];
            this.allpass = new float[Math.max(32, (int) (this.sampleRate * 0.0089f))];
        }

        /**
         * Processes 16-bit signed PCM samples in place. Supports mono or interleaved stereo.
         */
        public void processInPlace(short[] pcm, int offset, int sampleCount, int channels) {
            if (pcm == null || sampleCount <= 0 || params.isNeutral()) {
                return;
            }
            final int ch = Math.max(1, channels);
            final float drive = 1.0f + params.warmthDrive * 1.65f;
            final float driveNorm = 1.0f / fastTanh(drive);
            final boolean doVibrato = params.vibratoDepth >= 0.02f;
            final boolean doBreath = params.breathiness >= 0.015f;
            final boolean doWarmth = params.warmthDrive >= 0.02f;
            final boolean doRoom = params.roomMix >= 0.015f;
            final float roomWet = params.roomMix * 0.42f;
            final float roomDry = 1.0f - roomWet * 0.35f;

            for (int i = offset, end = offset + sampleCount; i < end; i += ch) {
                float x = pcm[i] * (1.0f / 32768.0f);
                if (ch > 1 && i + 1 < end) {
                    x = 0.5f * (x + pcm[i + 1] * (1.0f / 32768.0f));
                }

                // 1. Subtle vocal vibrato / elder micro-tremor
                if (doVibrato) {
                    vibBuf[vibWriteIdx] = x;
                    float lfo = (float) Math.sin(vibPhase);
                    vibPhase += vibPhaseInc;
                    if (vibPhase > Math.PI * 2.0) {
                        vibPhase -= Math.PI * 2.0;
                    }
                    float delay = vibBaseDelaySamples + vibModSamples * lfo;
                    float readPos = vibWriteIdx - delay;
                    if (readPos < 0f) {
                        readPos += vibBuf.length;
                    }
                    int idx0 = ((int) readPos) % vibBuf.length;
                    int idx1 = (idx0 + 1) % vibBuf.length;
                    float frac = readPos - (int) readPos;
                    float delayed = vibBuf[idx0] + frac * (vibBuf[idx1] - vibBuf[idx0]);
                    // Subtle amplitude shimmer paired with pitch micro-tremor
                    float ampTrem = 1.0f - (0.07f * params.vibratoDepth * (0.5f + 0.5f * lfo));
                    x = delayed * ampTrem;
                    vibWriteIdx = (vibWriteIdx + 1) % vibBuf.length;
                }

                // 2. 4-band formant & character biquad EQ
                x = lowShelf.process(x);
                x = midPeak.process(x);
                x = presencePeak.process(x);
                x = highShelf.process(x);

                // 3. Envelope-modulated vocal breathiness / texture (only when voice is speaking)
                if (doBreath) {
                    float absX = Math.abs(x);
                    envFollower = absX > envFollower
                            ? (envFollower * 0.96f + absX * 0.04f)
                            : (envFollower * 0.995f + absX * 0.005f);
                    rngState ^= (rngState << 13);
                    rngState ^= (rngState >>> 17);
                    rngState ^= (rngState << 5);
                    float white = (rngState * (1.0f / 2147483648.0f));
                    float hpNoise = white - breathPrev;
                    breathPrev = white * 0.82f + breathPrev * 0.18f;
                    x += hpNoise * envFollower * params.breathiness * 0.28f;
                }

                // 4. Analog tube/tape harmonic warmth saturation
                if (doWarmth) {
                    x = fastTanh(x * drive) * driveNorm;
                }

                // 5. Subtle wooden study / room ambience
                if (doRoom) {
                    float c1Out = comb1[c1Idx];
                    c1Lp = c1Out * 0.55f + c1Lp * 0.45f;
                    comb1[c1Idx] = x + c1Lp * 0.46f;
                    c1Idx = (c1Idx + 1) % comb1.length;

                    float c2Out = comb2[c2Idx];
                    c2Lp = c2Out * 0.55f + c2Lp * 0.45f;
                    comb2[c2Idx] = x + c2Lp * 0.42f;
                    c2Idx = (c2Idx + 1) % comb2.length;

                    float wet = 0.5f * (c1Out + c2Out);
                    float bufOut = allpass[apIdx];
                    float apIn = wet + bufOut * 0.5f;
                    allpass[apIdx] = apIn;
                    apIdx = (apIdx + 1) % allpass.length;
                    float apOut = bufOut - apIn * 0.5f;

                    x = x * roomDry + apOut * roomWet;
                }

                // Soft limiter to prevent clipping regardless of EQ boost
                if (x > 0.96f || x < -0.96f) {
                    x = fastTanh(x);
                }
                short outSample = (short) Math.max(-32767, Math.min(32767, Math.round(x * 32767.0f)));
                for (int c = 0; c < ch && i + c < end; c++) {
                    pcm[i + c] = outSample;
                }
            }
        }

        private static float fastTanh(float x) {
            if (x > 3.0f) return 1.0f;
            if (x < -3.0f) return -1.0f;
            float x2 = x * x;
            return x * (27.0f + x2) / (27.0f + 9.0f * x2);
        }
    }

    private static final class Biquad {
        private final float b0, b1, b2, a1, a2;
        private float z1 = 0f, z2 = 0f;

        private Biquad(double b0, double b1, double b2, double a0, double a1, double a2) {
            this.b0 = (float) (b0 / a0);
            this.b1 = (float) (b1 / a0);
            this.b2 = (float) (b2 / a0);
            this.a1 = (float) (a1 / a0);
            this.a2 = (float) (a2 / a0);
        }

        float process(float x) {
            float y = b0 * x + z1;
            z1 = b1 * x - a1 * y + z2;
            z2 = b2 * x - a2 * y;
            return y;
        }

        static Biquad identity() {
            return new Biquad(1, 0, 0, 1, 0, 0);
        }

        static Biquad lowShelf(int fs, double freqHz, double q, float gainDb) {
            if (Math.abs(gainDb) < 0.1f) return identity();
            double A = Math.pow(10.0, gainDb / 40.0);
            double w0 = 2.0 * Math.PI * Math.min(freqHz, fs * 0.45) / fs;
            double cosW = Math.cos(w0);
            double sinW = Math.sin(w0);
            double alpha = sinW / (2.0 * q);
            double twoSqrtAAlpha = 2.0 * Math.sqrt(A) * alpha;

            double b0 = A * ((A + 1.0) - (A - 1.0) * cosW + twoSqrtAAlpha);
            double b1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cosW);
            double b2 = A * ((A + 1.0) - (A - 1.0) * cosW - twoSqrtAAlpha);
            double a0 = (A + 1.0) + (A - 1.0) * cosW + twoSqrtAAlpha;
            double a1 = -2.0 * ((A - 1.0) + (A + 1.0) * cosW);
            double a2 = (A + 1.0) + (A - 1.0) * cosW - twoSqrtAAlpha;
            return new Biquad(b0, b1, b2, a0, a1, a2);
        }

        static Biquad highShelf(int fs, double freqHz, double q, float gainDb) {
            if (Math.abs(gainDb) < 0.1f) return identity();
            double A = Math.pow(10.0, gainDb / 40.0);
            double w0 = 2.0 * Math.PI * Math.min(freqHz, fs * 0.45) / fs;
            double cosW = Math.cos(w0);
            double sinW = Math.sin(w0);
            double alpha = sinW / (2.0 * q);
            double twoSqrtAAlpha = 2.0 * Math.sqrt(A) * alpha;

            double b0 = A * ((A + 1.0) + (A - 1.0) * cosW + twoSqrtAAlpha);
            double b1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cosW);
            double b2 = A * ((A + 1.0) + (A - 1.0) * cosW - twoSqrtAAlpha);
            double a0 = (A + 1.0) - (A - 1.0) * cosW + twoSqrtAAlpha;
            double a1 = 2.0 * ((A - 1.0) - (A + 1.0) * cosW);
            double a2 = (A + 1.0) - (A - 1.0) * cosW - twoSqrtAAlpha;
            return new Biquad(b0, b1, b2, a0, a1, a2);
        }

        static Biquad peaking(int fs, double freqHz, double q, float gainDb) {
            if (Math.abs(gainDb) < 0.1f) return identity();
            double A = Math.pow(10.0, gainDb / 40.0);
            double w0 = 2.0 * Math.PI * Math.min(freqHz, fs * 0.45) / fs;
            double cosW = Math.cos(w0);
            double sinW = Math.sin(w0);
            double alpha = sinW / (2.0 * q);

            double b0 = 1.0 + alpha * A;
            double b1 = -2.0 * cosW;
            double b2 = 1.0 - alpha * A;
            double a0 = 1.0 + alpha / A;
            double a1 = -2.0 * cosW;
            double a2 = 1.0 - alpha / A;
            return new Biquad(b0, b1, b2, a0, a1, a2);
        }
    }

    // =====================================================================
    // Streaming MP3 -> MediaCodec -> PcmDspChain -> AudioTrack Player
    // =====================================================================

    /**
     * Decodes {@code audioFile} from {@code startSeekMs}, applies {@code filterParams}
     * in real time over PCM frames, plays via {@link AudioTrack}, and invokes
     * {@code positionCallback} with exact source-audio timestamps (ms) so
     * {@link EdgeTtsClient.WordBoundary} word highlighting stays locked to every word.
     *
     * @return {@code true} if decoded and played cleanly (or cancelled cleanly),
     *         {@code false} if MediaCodec/AudioTrack could not open the stream so
     *         the caller can fall back to MediaPlayer + hardware Equalizer.
     */
    @TargetApi(Build.VERSION_CODES.LOLLIPOP)
    public static boolean playFilteredAudioFile(
            final long sessionToken,
            final File audioFile,
            final long startSeekMs,
            final float extraPlaybackSpeed,
            final Params filterParams,
            final Runnable onStarted,
            final PositionCallback positionCallback,
            final EdgeTtsClient.CancelCheck cancel) {

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP
                || audioFile == null || !audioFile.isFile()) {
            return false;
        }

        final Params effective = filterParams != null ? filterParams : Params.NEUTRAL;
        MediaExtractor extractor = null;
        MediaCodec codec = null;
        AudioTrack audioTrack = null;

        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(audioFile.getAbsolutePath());

            int trackIndex = -1;
            MediaFormat inputFormat = null;
            String mime = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String m = fmt.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) {
                    trackIndex = i;
                    inputFormat = fmt;
                    mime = m;
                    break;
                }
            }
            if (trackIndex < 0 || inputFormat == null || mime == null) {
                return false;
            }

            extractor.selectTrack(trackIndex);
            if (startSeekMs > 0) {
                extractor.seekTo(startSeekMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
            }

            int sampleRate = inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    : 24000;
            int channels = inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    : 1;

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(inputFormat, null, null, 0);
            codec.start();

            PcmDspChain dsp = new PcmDspChain(effective, sampleRate);
            boolean started = false;
            boolean inputDone = false;
            boolean outputDone = false;
            short[] pcmScratch = new short[8192];
            long totalFramesWritten = 0L;
            long basePtsUs = startSeekMs * 1000L;
            boolean capturedBasePts = false;

            final float combinedSpeed = clamp(extraPlaybackSpeed * effective.rate, 0.50f, 2.40f);
            final float combinedPitch = clamp(effective.pitch, 0.70f, 1.35f);

            android.util.Log.i(DIAG_TAG, "voice filter stream start: " + effective
                    + " seekMs=" + startSeekMs + " speed=" + combinedSpeed);

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            while (!outputDone && (cancel == null || !cancel.isCancelled())) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10_000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            inBuf.clear();
                            int read = extractor.readSampleData(inBuf, 0);
                            if (read < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                long ptsUs = extractor.getSampleTime();
                                codec.queueInputBuffer(inIdx, 0, read, Math.max(0L, ptsUs), 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                int outIdx = codec.dequeueOutputBuffer(info, 10_000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    dsp = new PcmDspChain(effective, sampleRate);
                } else if (outIdx >= 0) {
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0) {
                        if (!capturedBasePts) {
                            basePtsUs = Math.max(startSeekMs * 1000L, info.presentationTimeUs);
                            capturedBasePts = true;
                        }

                        if (audioTrack == null) {
                            int channelOut = channels <= 1
                                    ? AudioFormat.CHANNEL_OUT_MONO
                                    : AudioFormat.CHANNEL_OUT_STEREO;
                            int minBuf = AudioTrack.getMinBufferSize(
                                    sampleRate, channelOut, AudioFormat.ENCODING_PCM_16BIT);
                            int bufBytes = Math.max(minBuf * 2, sampleRate * channels * 2 / 4);

                            AudioAttributes attrs = new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build();
                            AudioFormat fmt = new AudioFormat.Builder()
                                    .setSampleRate(sampleRate)
                                    .setChannelMask(channelOut)
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .build();
                            audioTrack = new AudioTrack(
                                    attrs, fmt, bufBytes, AudioTrack.MODE_STREAM,
                                    AudioManager.AUDIO_SESSION_ID_GENERATE);

                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                                    && (Math.abs(combinedPitch - 1.0f) >= 0.02f
                                        || Math.abs(combinedSpeed - 1.0f) >= 0.02f)) {
                                try {
                                    PlaybackParams pp = new PlaybackParams();
                                    pp.allowDefaults();
                                    pp.setPitch(combinedPitch);
                                    pp.setSpeed(combinedSpeed);
                                    audioTrack.setPlaybackParams(pp);
                                } catch (Throwable ppErr) {
                                    LOG.e(ppErr);
                                }
                            }

                            TTSEngine.get().setEdgeAudioTrack(sessionToken, audioTrack);
                            audioTrack.play();
                            started = true;
                            if (onStarted != null) {
                                onStarted.run();
                            }
                        }

                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        int shortCount = info.size / 2;
                        if (pcmScratch.length < shortCount) {
                            pcmScratch = new short[shortCount + 1024];
                        }
                        outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcmScratch, 0, shortCount);

                        // Skip any pre-roll samples prior to startSeekMs after sync-frame seek
                        int skipShorts = 0;
                        if (startSeekMs > 0 && info.presentationTimeUs < startSeekMs * 1000L) {
                            long diffUs = (startSeekMs * 1000L) - info.presentationTimeUs;
                            int skipFrames = (int) ((diffUs * sampleRate) / 1_000_000L);
                            skipShorts = Math.min(shortCount, Math.max(0, skipFrames * channels));
                        }

                        int playShorts = shortCount - skipShorts;
                        if (playShorts > 0) {
                            dsp.processInPlace(pcmScratch, skipShorts, playShorts, channels);

                            int written = 0;
                            while (written < playShorts && (cancel == null || !cancel.isCancelled())) {
                                int chunk = Math.min(2048, playShorts - written);
                                int w = audioTrack.write(pcmScratch, skipShorts + written, chunk);
                                if (w <= 0) {
                                    break;
                                }
                                written += w;
                                totalFramesWritten += (w / Math.max(1, channels));

                                if (positionCallback != null) {
                                    long playedFrames = getPlayedFramesSafe(audioTrack, totalFramesWritten);
                                    // PlaybackParams speed consumes frames faster, mapping 1:1 to source audio frames!
                                    long sourcePosMs = (basePtsUs / 1000L)
                                            + (playedFrames * 1000L / Math.max(1, sampleRate));
                                    positionCallback.onPositionMs(sourcePosMs);
                                }
                            }
                        }
                    }

                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                }
            }

            // Wait for AudioTrack hardware ring buffer to finish draining remaining frames
            if (started && audioTrack != null && (cancel == null || !cancel.isCancelled())) {
                long drainDeadline = System.currentTimeMillis() + 3000L;
                while ((cancel == null || !cancel.isCancelled())
                        && System.currentTimeMillis() < drainDeadline) {
                    long played = getPlayedFramesSafe(audioTrack, totalFramesWritten);
                    if (positionCallback != null) {
                        long sourcePosMs = (basePtsUs / 1000L)
                                + (played * 1000L / Math.max(1, sampleRate));
                        positionCallback.onPositionMs(sourcePosMs);
                    }
                    if (played >= totalFramesWritten - (sampleRate / 40)) {
                        break;
                    }
                    try {
                        Thread.sleep(25);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }

            return true;
        } catch (Throwable t) {
            LOG.e(t);
            return false;
        } finally {
            if (audioTrack != null) {
                TTSEngine.get().clearEdgeAudioTrack(audioTrack);
                try {
                    audioTrack.pause();
                    audioTrack.flush();
                } catch (Throwable ignored) {}
                try {
                    audioTrack.release();
                } catch (Throwable ignored) {}
            }
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Throwable ignored) {}
                try {
                    codec.release();
                } catch (Throwable ignored) {}
            }
            if (extractor != null) {
                try {
                    extractor.release();
                } catch (Throwable ignored) {}
            }
        }
    }

    private static long getPlayedFramesSafe(AudioTrack track, long maxFrames) {
        try {
            long head = track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
            return Math.min(maxFrames, Math.max(0L, head));
        } catch (Throwable ignored) {
            return maxFrames;
        }
    }

    /**
     * Applies PlaybackParams (pitch/rate) + hardware Equalizer onto a fallback {@link MediaPlayer}
     * if {@link MediaCodec} decoding is unavailable on a device.
     */
    public static Equalizer applyToMediaPlayerFallback(MediaPlayer mp, float extraSpeed, Params params) {
        if (mp == null || params == null) {
            return null;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                float spd = clamp(extraSpeed * params.rate, 0.50f, 2.40f);
                float pit = clamp(params.pitch, 0.70f, 1.35f);
                if (Math.abs(spd - 1.0f) >= 0.02f || Math.abs(pit - 1.0f) >= 0.02f) {
                    PlaybackParams pp = mp.getPlaybackParams();
                    pp.allowDefaults();
                    pp.setSpeed(spd);
                    pp.setPitch(pit);
                    mp.setPlaybackParams(pp);
                }
            } catch (Throwable ignored) {
            }
        }
        if (params.isNeutral()) {
            return null;
        }
        try {
            int sessionId = mp.getAudioSessionId();
            if (sessionId != 0) {
                Equalizer eq = new Equalizer(0, sessionId);
                eq.setEnabled(true);
                short bands = eq.getNumberOfBands();
                short[] range = eq.getBandLevelRange();
                short minMb = range != null && range.length >= 2 ? range[0] : -1200;
                short maxMb = range != null && range.length >= 2 ? range[1] : 1200;
                for (short b = 0; b < bands; b++) {
                    int centerHz = eq.getCenterFreq(b) / 1000;
                    float targetDb;
                    if (centerHz < 250) {
                        targetDb = params.bassDb;
                    } else if (centerHz < 1000) {
                        targetDb = params.midWarmthDb;
                    } else if (centerHz < 4000) {
                        targetDb = params.presenceDb;
                    } else {
                        targetDb = params.trebleDb;
                    }
                    int mb = Math.round(targetDb * 100f);
                    short clamped = (short) Math.max(minMb, Math.min(maxMb, mb));
                    eq.setBandLevel(b, clamped);
                }
                return eq;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Given a list of Edge TTS {@link EdgeTtsClient.WordBoundary} items and the starting word index
     * within a segment, returns the audio offset in ms where playback should seek so that reading
     * resumes cleanly right before that word.
     */
    public static long findAudioSeekMsForBoundaryIndex(
            List<EdgeTtsClient.WordBoundary> boundaries, int boundaryIndex) {
        if (boundaries == null || boundaries.isEmpty() || boundaryIndex <= 0) {
            return 0L;
        }
        int clamped = Math.min(boundaryIndex, boundaries.size() - 1);
        long offsetMs = boundaries.get(clamped).offsetMs;
        return Math.max(0L, offsetMs - 35L);
    }
}
