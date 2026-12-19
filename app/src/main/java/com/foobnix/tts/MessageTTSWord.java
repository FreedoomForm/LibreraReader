package com.foobnix.tts;

import android.graphics.RectF;

import java.util.Collections;
import java.util.List;

/**
 * Fired by the TTS service when a word starts being spoken in the
 * word-by-word mode. The reader view highlights both the active sentence
 * lines (soft editorial wash) and the active word pill on the page.
 */
public class MessageTTSWord {
    private final int page;
    private final int wordIndex;
    private final RectF rect;
    private final List<RectF> sentenceRects;

    public MessageTTSWord(int page, int wordIndex) {
        this(page, wordIndex, null, null);
    }

    public MessageTTSWord(int page, int wordIndex, RectF rect) {
        this(page, wordIndex, rect, null);
    }

    public MessageTTSWord(int page, int wordIndex, RectF rect, List<RectF> sentenceRects) {
        this.page = page;
        this.wordIndex = wordIndex;
        this.rect = rect;
        this.sentenceRects = sentenceRects != null ? sentenceRects : Collections.<RectF>emptyList();
    }

    public int getPage() {
        return page;
    }

    public int getWordIndex() {
        return wordIndex;
    }

    public RectF getRect() {
        return rect;
    }

    public List<RectF> getSentenceRects() {
        return sentenceRects;
    }
}
