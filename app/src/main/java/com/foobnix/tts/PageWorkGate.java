package com.foobnix.tts;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tracks BACKGROUND PAGE WORK (page analysis / processing) independently of the audio edge
 * session, so that a transient PAUSE of narration never cancels the in-flight page analysis:
 * the page keeps being processed in the background and lands in the disk cache, making the
 * resume instant. Work is cancelled ONLY when the reader moves to a different page (key
 * change) or narration fully stops ({@link #endAll()}).
 *
 * <p>Pure Java - unit tested in {@code TtsMarkerAndVoiceFilterTest}.</p>
 */
public final class PageWorkGate {

    private final AtomicLong generation = new AtomicLong();
    private final AtomicReference<String> key = new AtomicReference<>("");

    /**
     * Starts (or joins) the work for {@code workKey} (e.g. {@code bookPath#page}). Re-beginning
     * with the SAME key (quick pause -> resume on one page) keeps the token valid so running
     * work survives; a DIFFERENT key cancels the previous work.
     *
     * @return the token to capture inside a {@code CancelCheck}
     */
    public long begin(String workKey) {
        String k = workKey == null ? "" : workKey;
        String prev = key.getAndSet(k);
        if (!k.equals(prev)) {
            generation.incrementAndGet();
        }
        return generation.get();
    }

    /** Full stop / service teardown: cancels ALL outstanding work. */
    public void endAll() {
        key.set("");
        generation.incrementAndGet();
    }

    public boolean isCancelled(long token) {
        return generation.get() != token;
    }

    public long current() {
        return generation.get();
    }
}
