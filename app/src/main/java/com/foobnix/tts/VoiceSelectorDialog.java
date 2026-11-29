package com.foobnix.tts;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.foobnix.android.utils.Dips;
import com.foobnix.android.utils.Keyboards;
import com.foobnix.android.utils.LOG;
import com.foobnix.android.utils.TxtUtils;
import com.foobnix.model.AppState;
import com.foobnix.pdf.info.R;
import com.foobnix.pdf.info.TintUtil;
import com.foobnix.pdf.info.wrapper.DocumentController;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Warm Editorial Gemma Persona & Scenario Voice Studio.
 *
 * Instead of picking raw Edge TTS voices manually, every selectable Voice IS a Gemma persona
 * scenario describing WHO the reader wants to hear and HOW they speak & explain illustrations.
 * Gemma itself chooses the ideal neural voice ({@code recommendedVoice}) for the book's language
 * plus configures our real-time SSML prosody + TD-PSOLA vocal-tract filter ({@code voiceFilter}).
 *
 * Capabilities:
 *  - Deck 0 (Explore / Recents / Favorites / My Voices):
 *      * Gemma Auto-Voice Studio banner confirming Gemma chooses the best voice & timbre per book.
 *      * Expandable "Design your own narrator" Studio: write a name + custom Gemma scenario,
 *        preview its vocal character, and SAVE it permanently as a reusable Voice in My Voices
 *        (with edit & delete support).
 *      * Built-in & Custom Persona Scenarios with live vocal preview (▶/■), favorite heart, and selection.
 *      * Interactive Voice Collections ("Подборки голосов") cards opening Deck 3 with curated
 *        famous persona packs (Great Minds, Master Audiobook & Theater, Warm Evening, Sherlock & Noir, Mentors).
 *  - Deck 1 (Search personas & scenarios) + Deck 2 (Filters by Gender / Age / Category).
 *  - Deck 3 (Collection Drill-Down sheet).
 */
public final class VoiceSelectorDialog {

    private static final int TAB_EXPLORE = 0;
    private static final int TAB_MY_VOICES = 1;
    private static final int TAB_RECENTS = 2;
    private static final int TAB_FAVORITES = 3;

    // Warm Editorial Rose Palette (zero cold blue hexes)
    private static final int BG_CREAM = Color.parseColor("#FAF7F7");
    private static final int SURFACE_CARD = Color.parseColor("#FFFFFF");
    private static final int SURFACE_WARM_PILL = Color.parseColor("#F3ECEE");
    private static final int BORDER_WARM = Color.parseColor("#E8DFE2");
    private static final int ROSE_PRIMARY = Color.parseColor("#B46973");
    private static final int ROSE_DARK = Color.parseColor("#8C4A54");
    private static final int ROSE_SOFT_BG = Color.parseColor("#F9EEF0");
    private static final int INK_PRIMARY = Color.parseColor("#231F20");
    private static final int INK_SECONDARY = Color.parseColor("#736B6D");

    private VoiceSelectorDialog() {
    }

    public static String getActivePersonaLabel(Context c) {
        if (!AppState.get().ttsUseEdgeAi) {
            return c.getString(R.string.tts_engine_google_local);
        }
        boolean ru = GemmaVoicePersona.isRussianLocale(c);
        GemmaVoicePersona active = GemmaVoicePersona.resolveActivePersona(c);
        return active.getName(ru);
    }

    public static String getActiveAvatarInitials(Context c) {
        if (!AppState.get().ttsUseEdgeAi) {
            return "TTS";
        }
        GemmaVoicePersona active = GemmaVoicePersona.resolveActivePersona(c);
        return active.avatarInitials;
    }

    public static String formatShortVoiceName(String shortName, Context c) {
        if (TxtUtils.isEmpty(shortName)) {
            return getActivePersonaLabel(c);
        }
        String s = shortName.trim();
        int lastDash = s.lastIndexOf('-');
        if (lastDash > 0 && lastDash + 1 < s.length()) {
            s = s.substring(lastDash + 1);
        }
        return s.replace("MultilingualNeural", " Multilingual")
                .replace("Neural", "")
                .trim();
    }

    // =========================================================================
    // Live Persona Preview Controller (Edge Neural + TD-PSOLA Vocal-Tract DSP)
    // =========================================================================

    private static final class PreviewPlayer {
        private final Activity activity;
        private final Handler mainHandler = new Handler(Looper.getMainLooper());
        private final AtomicInteger previewToken = new AtomicInteger(0);
        private volatile String playingPersonaId = null;
        private volatile MediaPlayer fallbackMp = null;
        private Runnable onStateChanged;

        PreviewPlayer(Activity activity) {
            this.activity = activity;
        }

        void setOnStateChanged(Runnable r) {
            this.onStateChanged = r;
        }

        boolean isPlaying(String personaId) {
            return personaId != null && personaId.equals(playingPersonaId);
        }

        void stop() {
            previewToken.incrementAndGet();
            playingPersonaId = null;
            MediaPlayer mp = fallbackMp;
            fallbackMp = null;
            if (mp != null) {
                try {
                    if (mp.isPlaying()) mp.stop();
                } catch (Throwable ignored) {}
                try {
                    mp.release();
                } catch (Throwable ignored) {}
            }
            notifyUi();
        }

        void togglePreview(final GemmaVoicePersona persona) {
            if (persona == null) return;
            if (persona.id.equals(playingPersonaId)) {
                stop();
                return;
            }
            stop();
            final int myToken = previewToken.incrementAndGet();
            playingPersonaId = persona.id;
            notifyUi();

            final boolean ru = GemmaVoicePersona.isRussianLocale(activity);
            final String sampleText = buildPreviewSampleText(persona, ru);
            final String prompt = persona.getPrompt(ru);
            final VoiceFilterEngine.Params filter = VoiceFilterEngine.Params.inferFromPrompt(
                    persona.nameEn + " " + prompt);
            final String previewVoice = GemmaVoicePersona.pickPreviewBaseVoice(persona, ru);

            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        EdgeTtsClient.CancelCheck cancel = new EdgeTtsClient.CancelCheck() {
                            @Override
                            public boolean isCancelled() {
                                return previewToken.get() != myToken;
                            }
                        };
                        File dir = new File(activity.getCacheDir(), "persona_preview");
                        if (!dir.exists()) dir.mkdirs();
                        File mp3 = new File(dir, "prev_" + Math.abs(persona.id.hashCode()) + "_" + (ru ? "ru" : "en") + ".mp3");

                        EdgeTtsClient.SynthesisResult res = EdgeTtsClient.synthesize(
                                sampleText,
                                previewVoice,
                                Math.max(0.75f, Math.min(1.30f, filter.rate)),
                                Math.max(0.75f, Math.min(1.25f, filter.pitch)),
                                mp3,
                                cancel);

                        if (cancel.isCancelled() || res == null || res.audioFile == null || !res.audioFile.exists()) {
                            return;
                        }

                        boolean ok = false;
                        if (!filter.isDspNeutral()) {
                            ok = VoiceFilterEngine.playFilteredAudioFile(
                                    -1L,
                                    res.audioFile,
                                    0L,
                                    1.0f,
                                    filter,
                                    null,
                                    null,
                                    cancel);
                        }
                        if (!ok && !cancel.isCancelled()) {
                            playViaMediaPlayer(res.audioFile, myToken);
                            return;
                        }
                    } catch (Throwable err) {
                        LOG.e(err);
                    } finally {
                        if (previewToken.get() == myToken) {
                            playingPersonaId = null;
                            notifyUi();
                        }
                    }
                }
            }, "PersonaPreviewThread");
            t.setDaemon(true);
            t.start();
        }

        private void playViaMediaPlayer(File mp3, final int token) {
            try {
                final MediaPlayer mp = new MediaPlayer();
                fallbackMp = mp;
                mp.setDataSource(mp3.getAbsolutePath());
                mp.prepare();
                if (previewToken.get() != token) {
                    mp.release();
                    return;
                }
                final Object waitLock = new Object();
                mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                    @Override
                    public void onCompletion(MediaPlayer player) {
                        synchronized (waitLock) {
                            waitLock.notifyAll();
                        }
                    }
                });
                mp.start();
                synchronized (waitLock) {
                    while (previewToken.get() == token && mp.isPlaying()) {
                        waitLock.wait(100L);
                    }
                }
                mp.release();
            } catch (Throwable t) {
                LOG.e(t);
            } finally {
                fallbackMp = null;
            }
        }

        private void notifyUi() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (onStateChanged != null && !activity.isFinishing()) {
                        onStateChanged.run();
                    }
                }
            });
        }

        private static String buildPreviewSampleText(GemmaVoicePersona p, boolean ru) {
            String low = (p.id + " " + p.nameEn).toLowerCase(Locale.ROOT);
            if (ru) {
                if (low.contains("einstein")) {
                    return "Представьте себе луч света рядом с вами... Давайте вместе неспешно разберём эту страницу и каждую схему на ней.";
                }
                if (low.contains("physics") || low.contains("feynman")) {
                    return "Посмотрите, как удивительно устроена природа! Я прочитаю книгу слово в слово и доступно объясню каждую формулу и рисунок.";
                }
                if (low.contains("sherlock") || low.contains("noir")) {
                    return "Вглядитесь в мельчайшие детали на этой странице. Ни одна улика и ни одна иллюстрация не ускользнёт от нашего внимания.";
                }
                return "Привет! Я — «" + p.getName(true) + "». " + GemmaPageReader.getActiveModelBrandName() + " сама подберёт идеальный голос и тембр под язык вашей книги.";
            } else {
                if (low.contains("einstein")) {
                    return "Imagine riding alongside a beam of light... Let us read this page faithfully together and explore its ideas with curiosity.";
                }
                if (low.contains("physics") || low.contains("feynman")) {
                    return "Look at how fascinating nature really is! I will read every word of your book and make every diagram click effortlessly.";
                }
                if (low.contains("sherlock") || low.contains("noir")) {
                    return "Observe the subtle details on this page. Not a single clue or illustration will escape our attention.";
                }
                return "Hello, I am " + p.getName(false) + ". " + GemmaPageReader.getActiveModelBrandName() + " will automatically match my voice and timbre to your book's language.";
            }
        }
    }

    // =========================================================================
    // Main Dialog Entry Point
    // =========================================================================

    public static void show(final Activity activity,
                            final DocumentController dc,
                            final Runnable onSaved) {
        if (activity == null || activity.isFinishing()) {
            return;
        }

        final boolean ru = GemmaVoicePersona.isRussianLocale(activity);
        final GemmaVoicePersona initialActive = GemmaVoicePersona.resolveActivePersona(activity);

        final String[] selectedPersonaId = new String[]{initialActive.id};
        final GemmaVoicePersona[] selectedPersonaObj = new GemmaVoicePersona[]{initialActive};
        final boolean[] useLocalSystemTts = new boolean[]{!AppState.get().ttsUseEdgeAi};

        final int[] activeTab = new int[]{TAB_EXPLORE};
        final boolean[] showAllPersonas = new boolean[]{false};
        final String[] searchQuery = new String[]{""};
        final String[] filterGender = new String[]{"Any"};
        final String[] filterAge = new String[]{"Any"};
        final String[] filterCollection = new String[]{"Any"};

        final Set<String> favSet = GemmaVoicePersona.parseCsvSet(AppState.get().ttsVoiceFavorites);
        final Set<String> recentSet = GemmaVoicePersona.parseCsvSet(AppState.get().ttsVoiceRecents);

        // Studio form state (supports both creating a new saved voice AND editing an existing custom voice)
        final String[] editingCustomId = new String[]{null};

        final Dialog dialog = new Dialog(activity, android.R.style.Theme_Light_NoTitleBar);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final PreviewPlayer previewPlayer = new PreviewPlayer(activity);
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                previewPlayer.stop();
            }
        });

        final FrameLayout deckRoot = new FrameLayout(activity);
        deckRoot.setBackgroundColor(BG_CREAM);

        final LinearLayout exploreDeck = new LinearLayout(activity);
        final LinearLayout searchDeck = new LinearLayout(activity);
        final LinearLayout filterDeck = new LinearLayout(activity);
        final LinearLayout collectionDeck = new LinearLayout(activity);

        final Runnable[] rebuildListsRef = new Runnable[1];
        final Runnable[] refreshCollectionDeckRef = new Runnable[1];
        final GemmaVoicePersona.VoiceCollection[] openedCollection = new GemmaVoicePersona.VoiceCollection[]{null};

        final Runnable showDeck0 = new Runnable() {
            @Override public void run() {
                exploreDeck.setVisibility(View.VISIBLE);
                searchDeck.setVisibility(View.GONE);
                filterDeck.setVisibility(View.GONE);
                collectionDeck.setVisibility(View.GONE);
                Keyboards.hideNavigation(activity);
            }
        };
        final Runnable showDeck1Search = new Runnable() {
            @Override public void run() {
                exploreDeck.setVisibility(View.GONE);
                searchDeck.setVisibility(View.VISIBLE);
                filterDeck.setVisibility(View.GONE);
                collectionDeck.setVisibility(View.GONE);
            }
        };
        final Runnable showDeck2Filters = new Runnable() {
            @Override public void run() {
                exploreDeck.setVisibility(View.GONE);
                searchDeck.setVisibility(View.GONE);
                filterDeck.setVisibility(View.VISIBLE);
                collectionDeck.setVisibility(View.GONE);
            }
        };
        final Runnable showDeck3Collection = new Runnable() {
            @Override public void run() {
                if (refreshCollectionDeckRef[0] != null) {
                    refreshCollectionDeckRef[0].run();
                }
                exploreDeck.setVisibility(View.GONE);
                searchDeck.setVisibility(View.GONE);
                filterDeck.setVisibility(View.GONE);
                collectionDeck.setVisibility(View.VISIBLE);
            }
        };

        // =========================================================================
        // DECK 0: EXPLORE + STUDIO + PERSONA LIBRARY + COLLECTIONS
        // =========================================================================
        exploreDeck.setOrientation(LinearLayout.VERTICAL);
        exploreDeck.setBackgroundColor(BG_CREAM);

        // Top Bar: "Select a voice" + [Search] + [Close]
        LinearLayout topBar = new LinearLayout(activity);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(Dips.dpToPx(20), Dips.dpToPx(16), Dips.dpToPx(16), Dips.dpToPx(10));

        TextView titleView = new TextView(activity);
        titleView.setText(R.string.ai_select_voice_title);
        titleView.setTypeface(Typeface.SERIF, Typeface.BOLD);
        titleView.setTextSize(22);
        titleView.setTextColor(INK_PRIMARY);
        topBar.addView(titleView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView searchBtn = createCircleButton(activity, R.drawable.glyphicons_28_search, SURFACE_WARM_PILL, INK_PRIMARY);
        searchBtn.setContentDescription("Search voices");
        LinearLayout.LayoutParams sBtnLp = new LinearLayout.LayoutParams(Dips.dpToPx(38), Dips.dpToPx(38));
        sBtnLp.rightMargin = Dips.dpToPx(10);
        searchBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showDeck1Search.run();
            }
        });
        topBar.addView(searchBtn, sBtnLp);

        ImageView closeBtn = createCircleButton(activity, R.drawable.glyphicons_599_menu_close, SURFACE_WARM_PILL, INK_PRIMARY);
        closeBtn.setContentDescription("Close voices");
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dialog.dismiss();
            }
        });
        topBar.addView(closeBtn, new LinearLayout.LayoutParams(Dips.dpToPx(38), Dips.dpToPx(38)));
        exploreDeck.addView(topBar);

        // Tabs Row: [Explore] [My Voices] [Recents] [Favorites]
        HorizontalScrollView tabsScroll = new HorizontalScrollView(activity);
        tabsScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout tabsRow = new LinearLayout(activity);
        tabsRow.setOrientation(LinearLayout.HORIZONTAL);
        tabsRow.setPadding(Dips.dpToPx(20), Dips.dpToPx(4), Dips.dpToPx(20), Dips.dpToPx(10));

        final TextView tabExplore = createPillTab(activity, activity.getString(R.string.ai_filter_all));
        final TextView tabMyVoices = createPillTab(activity, activity.getString(R.string.ai_filter_my_voices));
        final TextView tabRecents = createPillTab(activity, activity.getString(R.string.ai_filter_recents));
        final TextView tabFavorites = createPillTab(activity, activity.getString(R.string.ai_filter_favorites));

        final Runnable updateTabStyles = new Runnable() {
            @Override public void run() {
                TextView[] tabs = new TextView[]{tabExplore, tabMyVoices, tabRecents, tabFavorites};
                for (int i = 0; i < tabs.length; i++) {
                    boolean sel = (activeTab[0] == i);
                    GradientDrawable bg = new GradientDrawable();
                    bg.setColor(sel ? ROSE_PRIMARY : SURFACE_WARM_PILL);
                    bg.setCornerRadius(Dips.dpToPx(20));
                    if (!sel) {
                        bg.setStroke(Dips.dpToPx(1), BORDER_WARM);
                    }
                    tabs[i].setBackground(bg);
                    tabs[i].setTextColor(sel ? Color.WHITE : INK_PRIMARY);
                }
            }
        };
        updateTabStyles.run();

        View.OnClickListener tabClick = new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (v == tabExplore) activeTab[0] = TAB_EXPLORE;
                else if (v == tabMyVoices) activeTab[0] = TAB_MY_VOICES;
                else if (v == tabRecents) activeTab[0] = TAB_RECENTS;
                else if (v == tabFavorites) activeTab[0] = TAB_FAVORITES;
                updateTabStyles.run();
                if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
            }
        };
        for (TextView t : new TextView[]{tabExplore, tabMyVoices, tabRecents, tabFavorites}) {
            t.setOnClickListener(tabClick);
            LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Dips.dpToPx(38));
            tLp.rightMargin = Dips.dpToPx(8);
            tabsRow.addView(t, tLp);
        }
        tabsScroll.addView(tabsRow);
        exploreDeck.addView(tabsScroll);

        // Main Scrollable Body
        final ScrollView exploreScroll = new ScrollView(activity);
        exploreScroll.setFillViewport(true);
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(Dips.dpToPx(20), Dips.dpToPx(4), Dips.dpToPx(20), Dips.dpToPx(24));

        // 0. AI Model Switcher Card: GLM-4.6V-Flash (Z.ai) <-> Gemma 4 26B Vision (Google)
        LinearLayout modelSwitcherCard = new LinearLayout(activity);
        modelSwitcherCard.setOrientation(LinearLayout.VERTICAL);
        modelSwitcherCard.setPadding(Dips.dpToPx(14), Dips.dpToPx(11), Dips.dpToPx(14), Dips.dpToPx(12));
        GradientDrawable msCardBg = new GradientDrawable();
        msCardBg.setColor(SURFACE_CARD);
        msCardBg.setCornerRadius(Dips.dpToPx(16));
        msCardBg.setStroke(Dips.dpToPx(1), Color.parseColor("#E5D4D8"));
        modelSwitcherCard.setBackground(msCardBg);

        TextView msTitle = new TextView(activity);
        msTitle.setText(ru
                ? "МОДЕЛЬ ИИ ДЛЯ ЧТЕНИЯ И ЖИВОГО ДИАЛОГА"
                : "AI MODEL FOR READING & LIVE TALK");
        msTitle.setTextSize(11f);
        msTitle.setTypeface(Typeface.DEFAULT_BOLD);
        msTitle.setTextColor(INK_SECONDARY);
        msTitle.setPadding(Dips.dpToPx(2), 0, 0, Dips.dpToPx(8));
        modelSwitcherCard.addView(msTitle);

        LinearLayout msPillRow = new LinearLayout(activity);
        msPillRow.setOrientation(LinearLayout.HORIZONTAL);
        final TextView glmPill = new TextView(activity);
        glmPill.setText(ru ? "✦ GLM-4.6V-Flash (Z.ai)" : "✦ GLM-4.6V-Flash (Z.ai)");
        glmPill.setGravity(Gravity.CENTER);
        glmPill.setTextSize(12.5f);
        glmPill.setTypeface(Typeface.DEFAULT_BOLD);
        glmPill.setPadding(Dips.dpToPx(8), Dips.dpToPx(8), Dips.dpToPx(8), Dips.dpToPx(8));

        final TextView gemmaPill = new TextView(activity);
        gemmaPill.setText(ru ? "✦ Gemma 4 26B (Google)" : "✦ Gemma 4 26B (Google)");
        gemmaPill.setGravity(Gravity.CENTER);
        gemmaPill.setTextSize(12.5f);
        gemmaPill.setTypeface(Typeface.DEFAULT_BOLD);
        gemmaPill.setPadding(Dips.dpToPx(8), Dips.dpToPx(8), Dips.dpToPx(8), Dips.dpToPx(8));

        LinearLayout.LayoutParams mpLp1 = new LinearLayout.LayoutParams(0, Dips.dpToPx(38), 1f);
        mpLp1.rightMargin = Dips.dpToPx(6);
        LinearLayout.LayoutParams mpLp2 = new LinearLayout.LayoutParams(0, Dips.dpToPx(38), 1f);
        mpLp2.leftMargin = Dips.dpToPx(6);
        msPillRow.addView(glmPill, mpLp1);
        msPillRow.addView(gemmaPill, mpLp2);
        modelSwitcherCard.addView(msPillRow);

        LinearLayout.LayoutParams msCardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        msCardLp.bottomMargin = Dips.dpToPx(10);
        body.addView(modelSwitcherCard, msCardLp);

        // 1. AI Auto-Voice Studio Badge Banner
        LinearLayout autoBadge = new LinearLayout(activity);
        autoBadge.setOrientation(LinearLayout.HORIZONTAL);
        autoBadge.setGravity(Gravity.CENTER_VERTICAL);
        autoBadge.setPadding(Dips.dpToPx(14), Dips.dpToPx(10), Dips.dpToPx(14), Dips.dpToPx(10));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(ROSE_SOFT_BG);
        badgeBg.setCornerRadius(Dips.dpToPx(14));
        badgeBg.setStroke(Dips.dpToPx(1), Color.parseColor("#E8CCD1"));
        autoBadge.setBackground(badgeBg);

        TextView sparkleIcon = new TextView(activity);
        sparkleIcon.setText("✦");
        sparkleIcon.setTextSize(15);
        sparkleIcon.setTextColor(ROSE_PRIMARY);
        sparkleIcon.setPadding(0, 0, Dips.dpToPx(10), 0);
        autoBadge.addView(sparkleIcon);

        final TextView autoBadgeText = new TextView(activity);
        autoBadgeText.setTextSize(12.5f);
        autoBadgeText.setTypeface(Typeface.DEFAULT_BOLD);
        autoBadgeText.setTextColor(ROSE_DARK);
        autoBadge.addView(autoBadgeText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.bottomMargin = Dips.dpToPx(14);
        body.addView(autoBadge, badgeLp);

        // 2. "Design your own narrator" — Create & Save New Voice Scenario Studio Card
        LinearLayout studioCard = new LinearLayout(activity);
        studioCard.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable studioCardBg = new GradientDrawable();
        studioCardBg.setColor(SURFACE_CARD);
        studioCardBg.setCornerRadius(Dips.dpToPx(18));
        studioCardBg.setStroke(Dips.dpToPx(1), Color.parseColor("#E5D4D8"));
        studioCard.setBackground(studioCardBg);

        LinearLayout designHeader = new LinearLayout(activity);
        designHeader.setOrientation(LinearLayout.HORIZONTAL);
        designHeader.setGravity(Gravity.CENTER_VERTICAL);
        designHeader.setPadding(Dips.dpToPx(16), Dips.dpToPx(15), Dips.dpToPx(16), Dips.dpToPx(15));

        TextView plusCircle = new TextView(activity);
        plusCircle.setText("+");
        plusCircle.setTextSize(20);
        plusCircle.setTypeface(Typeface.DEFAULT_BOLD);
        plusCircle.setTextColor(Color.WHITE);
        plusCircle.setGravity(Gravity.CENTER);
        GradientDrawable plusBg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{ROSE_PRIMARY, ROSE_DARK});
        plusBg.setShape(GradientDrawable.OVAL);
        plusCircle.setBackground(plusBg);
        designHeader.addView(plusCircle, new LinearLayout.LayoutParams(Dips.dpToPx(42), Dips.dpToPx(42)));

        LinearLayout designTextCol = new LinearLayout(activity);
        designTextCol.setOrientation(LinearLayout.VERTICAL);
        designTextCol.setPadding(Dips.dpToPx(14), 0, Dips.dpToPx(8), 0);

        final TextView dTitle = new TextView(activity);
        dTitle.setText(R.string.ai_design_narrator_title);
        dTitle.setTypeface(Typeface.DEFAULT_BOLD);
        dTitle.setTextSize(15.5f);
        dTitle.setTextColor(INK_PRIMARY);
        designTextCol.addView(dTitle);

        final TextView dSub = new TextView(activity);
        dSub.setTextSize(12.5f);
        dSub.setTextColor(INK_SECONDARY);
        designTextCol.addView(dSub);

        designHeader.addView(designTextCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView expandArrow = new TextView(activity);
        expandArrow.setText("▾");
        expandArrow.setTextSize(16);
        expandArrow.setTextColor(ROSE_PRIMARY);
        designHeader.addView(expandArrow);
        studioCard.addView(designHeader);

        // Expandable Studio Form
        final LinearLayout gemmaStudio = new LinearLayout(activity);
        gemmaStudio.setOrientation(LinearLayout.VERTICAL);
        gemmaStudio.setVisibility(View.GONE);
        gemmaStudio.setPadding(Dips.dpToPx(16), Dips.dpToPx(4), Dips.dpToPx(16), Dips.dpToPx(16));

        // Voice Name Input
        final EditText voiceNameInput = new EditText(activity);
        voiceNameInput.setHint(R.string.ai_voice_name_hint);
        voiceNameInput.setSingleLine(true);
        voiceNameInput.setTextSize(14f);
        voiceNameInput.setTextColor(INK_PRIMARY);
        voiceNameInput.setHintTextColor(INK_SECONDARY);
        voiceNameInput.setPadding(Dips.dpToPx(14), Dips.dpToPx(11), Dips.dpToPx(14), Dips.dpToPx(11));
        GradientDrawable inputBg1 = new GradientDrawable();
        inputBg1.setColor(BG_CREAM);
        inputBg1.setCornerRadius(Dips.dpToPx(12));
        inputBg1.setStroke(Dips.dpToPx(1), BORDER_WARM);
        voiceNameInput.setBackground(inputBg1);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nameLp.bottomMargin = Dips.dpToPx(10);
        gemmaStudio.addView(voiceNameInput, nameLp);

        // Scenario Prompt Input
        final EditText scenarioInput = new EditText(activity);
        scenarioInput.setHint(R.string.ai_voice_scenario_hint);
        scenarioInput.setMinLines(3);
        scenarioInput.setMaxLines(6);
        scenarioInput.setGravity(Gravity.TOP | Gravity.START);
        scenarioInput.setTextSize(13.5f);
        scenarioInput.setTextColor(INK_PRIMARY);
        scenarioInput.setHintTextColor(INK_SECONDARY);
        scenarioInput.setPadding(Dips.dpToPx(14), Dips.dpToPx(11), Dips.dpToPx(14), Dips.dpToPx(11));
        GradientDrawable inputBg2 = new GradientDrawable();
        inputBg2.setColor(BG_CREAM);
        inputBg2.setCornerRadius(Dips.dpToPx(12));
        inputBg2.setStroke(Dips.dpToPx(1), BORDER_WARM);
        scenarioInput.setBackground(inputBg2);
        gemmaStudio.addView(scenarioInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Quick Idea Starter Chips
        HorizontalScrollView starterScroll = new HorizontalScrollView(activity);
        starterScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout starterRow = new LinearLayout(activity);
        starterRow.setOrientation(LinearLayout.HORIZONTAL);
        starterRow.setPadding(0, Dips.dpToPx(10), 0, Dips.dpToPx(12));

        final String[][] quickIdeas = ru ? new String[][]{
                {"Никола Тесла", "Читай в образе гениального изобретателя Николы Теслы: вдохновенный баритон, живое воображение и яркое объяснение электрических и физических схем."},
                {"Добрая бабушка", "Читай ласковым, тёплым голосом любимой бабушки у вечерней лампы: мягкий тембр, душевная интонация и заботливое описание каждой картинки."},
                {"Капитан дальнего плавания", "Читай низким, обветренным морским баритоном опытного капитана: уверенный ритм и живое внимание к картам и деталям."},
                {"Научный журналист", "Читай динамично и увлекательно, как ведущий научно-популярной программы: чёткая дикция и наглядные жизненные примеры."}
        } : new String[][]{
                {"Nikola Tesla", "Speak as visionary inventor Nikola Tesla: charismatic resonant baritone, electric imagination, illuminating diagrams and inventions vividly."},
                {"Cozy Grandmother", "Speak with the tender, loving warmth of a grandmother reading by lamplight: gentle elder female timbre and affectionate descriptions of illustrations."},
                {"Sea Captain", "Speak in a weathered, adventurous baritone of an old sea captain: steady cadence and keen eye for maps, ships, and horizons."},
                {"Science Host", "Speak like an engaging documentary science host: crisp studio clarity, lively pacing, and relatable everyday analogies."}
        };

        for (final String[] idea : quickIdeas) {
            TextView chip = new TextView(activity);
            chip.setText("✦ " + idea[0]);
            chip.setTextSize(12);
            chip.setTypeface(Typeface.DEFAULT_BOLD);
            chip.setTextColor(ROSE_DARK);
            chip.setPadding(Dips.dpToPx(12), Dips.dpToPx(6), Dips.dpToPx(12), Dips.dpToPx(6));
            GradientDrawable cBg = new GradientDrawable();
            cBg.setColor(ROSE_SOFT_BG);
            cBg.setCornerRadius(Dips.dpToPx(14));
            cBg.setStroke(Dips.dpToPx(1), Color.parseColor("#E6C8CE"));
            chip.setBackground(cBg);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    editingCustomId[0] = null;
                    voiceNameInput.setText(idea[0]);
                    scenarioInput.setText(idea[1]);
                    scenarioInput.setSelection(idea[1].length());
                }
            });
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cLp.rightMargin = Dips.dpToPx(8);
            starterRow.addView(chip, cLp);
        }
        starterScroll.addView(starterRow);
        gemmaStudio.addView(starterScroll);

        // Studio Action Buttons Row: [Preview] + [Save as Voice & Select]
        LinearLayout studioActions = new LinearLayout(activity);
        studioActions.setOrientation(LinearLayout.HORIZONTAL);
        studioActions.setGravity(Gravity.CENTER_VERTICAL);

        final TextView previewDraftBtn = new TextView(activity);
        previewDraftBtn.setText(ru ? "▶ Прослушать" : "▶ Preview");
        previewDraftBtn.setGravity(Gravity.CENTER);
        previewDraftBtn.setTypeface(Typeface.DEFAULT_BOLD);
        previewDraftBtn.setTextSize(13f);
        previewDraftBtn.setTextColor(ROSE_DARK);
        previewDraftBtn.setPadding(Dips.dpToPx(14), 0, Dips.dpToPx(14), 0);
        GradientDrawable prevDraftBg = new GradientDrawable();
        prevDraftBg.setColor(ROSE_SOFT_BG);
        prevDraftBg.setCornerRadius(Dips.dpToPx(20));
        prevDraftBg.setStroke(Dips.dpToPx(1), Color.parseColor("#E4C5CB"));
        previewDraftBtn.setBackground(prevDraftBg);
        previewDraftBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String draftName = voiceNameInput.getText().toString().trim();
                String draftPrompt = scenarioInput.getText().toString().trim();
                if (draftPrompt.isEmpty() && draftName.isEmpty()) {
                    Toast.makeText(activity, R.string.ai_voice_scenario_hint, Toast.LENGTH_SHORT).show();
                    return;
                }
                int[] pal = GemmaVoicePersona.pickCustomPalette(draftName);
                GemmaVoicePersona draft = new GemmaVoicePersona(
                        "draft_preview",
                        draftName.isEmpty() ? (ru ? "Новый образ" : "New Persona") : draftName,
                        draftName.isEmpty() ? "Новый образ" : draftName,
                        draftPrompt, draftPrompt, draftPrompt, draftPrompt,
                        "custom",
                        GemmaVoicePersona.inferGenderHint(draftName + " " + draftPrompt),
                        GemmaVoicePersona.inferAgeHint(draftName + " " + draftPrompt),
                        "My Voice", "Мой голос", "AI", pal[0], pal[1], true);
                previewPlayer.togglePreview(draft);
            }
        });
        LinearLayout.LayoutParams pdLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Dips.dpToPx(42));
        pdLp.rightMargin = Dips.dpToPx(10);
        studioActions.addView(previewDraftBtn, pdLp);

        final TextView savePersonaBtn = new TextView(activity);
        savePersonaBtn.setText(R.string.ai_save_new_voice_btn);
        savePersonaBtn.setGravity(Gravity.CENTER);
        savePersonaBtn.setTypeface(Typeface.DEFAULT_BOLD);
        savePersonaBtn.setTextSize(13.5f);
        savePersonaBtn.setTextColor(Color.WHITE);
        GradientDrawable savePersonaBg = new GradientDrawable();
        savePersonaBg.setColor(ROSE_PRIMARY);
        savePersonaBg.setCornerRadius(Dips.dpToPx(21));
        savePersonaBtn.setBackground(savePersonaBg);
        savePersonaBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String nameText = voiceNameInput.getText().toString().trim();
                String promptText = scenarioInput.getText().toString().trim();
                if (promptText.isEmpty() && nameText.isEmpty()) {
                    Toast.makeText(activity, R.string.ai_voice_scenario_hint, Toast.LENGTH_SHORT).show();
                    return;
                }
                if (promptText.isEmpty()) {
                    promptText = ru
                            ? ("Читай и объясняй иллюстрации в образе: " + nameText)
                            : ("Speak and explain illustrations in the persona of: " + nameText);
                }
                GemmaVoicePersona saved = GemmaVoicePersona.saveCustomPersona(
                        activity, editingCustomId[0], nameText, promptText);
                editingCustomId[0] = null;
                voiceNameInput.setText("");
                scenarioInput.setText("");
                dTitle.setText(R.string.ai_design_narrator_title);
                savePersonaBtn.setText(R.string.ai_save_new_voice_btn);
                gemmaStudio.setVisibility(View.GONE);
                expandArrow.setText("▾");

                selectedPersonaId[0] = saved.id;
                selectedPersonaObj[0] = saved;
                useLocalSystemTts[0] = false;
                recentSet.add(saved.id);
                Keyboards.close(scenarioInput);
                Toast.makeText(activity, R.string.ai_voice_saved_toast, Toast.LENGTH_SHORT).show();
                if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
            }
        });
        studioActions.addView(savePersonaBtn, new LinearLayout.LayoutParams(
                0, Dips.dpToPx(42), 1f));
        gemmaStudio.addView(studioActions);

        // Optional Z.ai & Google Gemini/Gemma API key link inside Studio + dynamic AI model pill states
        final TextView apiKeyLink = new TextView(activity);
        apiKeyLink.setTextSize(12f);
        apiKeyLink.setTextColor(INK_SECONDARY);
        apiKeyLink.setPadding(0, Dips.dpToPx(12), 0, 0);

        final Runnable refreshModelUi = new Runnable() {
            @Override public void run() {
                boolean isGemma = GemmaPageReader.isGemmaProviderActive();
                GradientDrawable glmBg = new GradientDrawable();
                glmBg.setColor(!isGemma ? ROSE_PRIMARY : BG_CREAM);
                glmBg.setCornerRadius(Dips.dpToPx(14));
                if (isGemma) {
                    glmBg.setStroke(Dips.dpToPx(1), BORDER_WARM);
                }
                glmPill.setBackground(glmBg);
                glmPill.setTextColor(!isGemma ? Color.WHITE : INK_PRIMARY);

                GradientDrawable gemmaBg = new GradientDrawable();
                gemmaBg.setColor(isGemma ? ROSE_PRIMARY : BG_CREAM);
                gemmaBg.setCornerRadius(Dips.dpToPx(14));
                if (!isGemma) {
                    gemmaBg.setStroke(Dips.dpToPx(1), BORDER_WARM);
                }
                gemmaPill.setBackground(gemmaBg);
                gemmaPill.setTextColor(isGemma ? Color.WHITE : INK_PRIMARY);

                if (isGemma) {
                    autoBadgeText.setText(ru
                            ? "Gemma 4 26B Vision определяет язык книги, разбирает схемы и подбирает голос автоматически"
                            : "Gemma 4 26B Vision detects book language, reads diagrams & matches voice automatically");
                    dSub.setText(ru
                            ? "Опишите характер или роль — Gemma 4 26B настроит голос, тембр и подачу"
                            : "Describe a persona or scenario — Gemma 4 26B shapes voice, timbre & style");
                } else {
                    autoBadgeText.setText(ru
                            ? "GLM-4.6V-Flash (с мышлением и зрением) разбирает текст, схемы и подбирает голос"
                            : "GLM-4.6V-Flash (Vision + Thinking) reads text, diagrams & matches voice automatically");
                    dSub.setText(ru
                            ? "Опишите характер или роль — GLM-4.6V-Flash настроит голос, тембр и живую подачу"
                            : "Describe a persona or scenario — GLM-4.6V-Flash shapes voice, timbre & style");
                }

                boolean hasKey = !GemmaPageReader.getEffectiveApiKey().isEmpty();
                String keyName = isGemma ? "Google Gemini (Gemma 4)" : "Z.ai (GLM-4.6V-Flash)";
                apiKeyLink.setText(ru
                        ? (hasKey
                                ? ("✓ Ключ API " + keyName + " активен (настроить ключи Z.ai / Gemma)")
                                : ("⚙ Указать свой ключ API " + keyName))
                        : (hasKey
                                ? ("✓ " + keyName + " API key active (configure Z.ai / Gemma keys)")
                                : ("⚙ Set custom " + keyName + " API key")));
            }
        };
        refreshModelUi.run();

        glmPill.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                useLocalSystemTts[0] = false;
                AppState.get().ttsUseEdgeAi = true;
                AppState.get().ttsUseGemma = true;
                GemmaPageReader.setActiveProvider(AppState.AI_PROVIDER_ZAI);
                AppState.get().save(activity);
                refreshModelUi.run();
                if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
                if (onSaved != null) onSaved.run();
            }
        });
        gemmaPill.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                useLocalSystemTts[0] = false;
                AppState.get().ttsUseEdgeAi = true;
                AppState.get().ttsUseGemma = true;
                GemmaPageReader.setActiveProvider(AppState.AI_PROVIDER_GEMMA);
                AppState.get().save(activity);
                refreshModelUi.run();
                if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
                if (onSaved != null) onSaved.run();
            }
        });

        apiKeyLink.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showApiKeyDialog(activity, ru, refreshModelUi);
            }
        });
        gemmaStudio.addView(apiKeyLink);

        designHeader.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean open = gemmaStudio.getVisibility() != View.VISIBLE;
                gemmaStudio.setVisibility(open ? View.VISIBLE : View.GONE);
                expandArrow.setText(open ? "▴" : "▾");
                if (!open) {
                    editingCustomId[0] = null;
                    dTitle.setText(R.string.ai_design_narrator_title);
                    savePersonaBtn.setText(R.string.ai_save_new_voice_btn);
                    Keyboards.close(scenarioInput);
                }
            }
        });
        studioCard.addView(gemmaStudio);

        LinearLayout.LayoutParams studioLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        studioLp.bottomMargin = Dips.dpToPx(20);
        body.addView(studioCard, studioLp);

        // Helper callback when user taps "Edit" on one of their saved custom voices
        final PersonaEditCallback onEditCustom = new PersonaEditCallback() {
            @Override
            public void onEdit(GemmaVoicePersona p) {
                editingCustomId[0] = p.id;
                voiceNameInput.setText(p.getName(ru));
                scenarioInput.setText(p.getPrompt(ru));
                dTitle.setText(ru ? ("Редактирование: " + p.getName(true)) : ("Editing: " + p.getName(false)));
                savePersonaBtn.setText(R.string.ai_update_voice_btn);
                gemmaStudio.setVisibility(View.VISIBLE);
                expandArrow.setText("▴");
                exploreScroll.smoothScrollTo(0, 0);
            }

            @Override
            public void onDelete(GemmaVoicePersona p) {
                if (GemmaVoicePersona.deleteCustomPersona(activity, p.id)) {
                    favSet.remove(p.id);
                    recentSet.remove(p.id);
                    if (p.id.equals(selectedPersonaId[0])) {
                        GemmaVoicePersona def = GemmaVoicePersona.getBuiltInPersonas().get(0);
                        selectedPersonaId[0] = def.id;
                        selectedPersonaObj[0] = def;
                    }
                    Toast.makeText(activity, R.string.ai_voice_deleted_toast, Toast.LENGTH_SHORT).show();
                    if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
                }
            }
        };

        // 3. "My Saved Voices" Section (shown automatically whenever user has saved custom voices in Explore tab)
        final LinearLayout mySavedSection = new LinearLayout(activity);
        mySavedSection.setOrientation(LinearLayout.VERTICAL);
        body.addView(mySavedSection);

        // 4. Built-in Gemma Persona Scenarios Header + List
        LinearLayout personasHeader = new LinearLayout(activity);
        personasHeader.setOrientation(LinearLayout.HORIZONTAL);
        personasHeader.setGravity(Gravity.CENTER_VERTICAL);
        personasHeader.setPadding(0, Dips.dpToPx(4), 0, Dips.dpToPx(10));

        final TextView personasSectionTitle = new TextView(activity);
        personasSectionTitle.setText(R.string.ai_trending_voices_title);
        personasSectionTitle.setTypeface(Typeface.SERIF, Typeface.BOLD);
        personasSectionTitle.setTextSize(18);
        personasSectionTitle.setTextColor(INK_PRIMARY);
        personasHeader.addView(personasSectionTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView seeAllBtn = new TextView(activity);
        seeAllBtn.setText(ru ? "Все →" : "See all →");
        seeAllBtn.setTypeface(Typeface.DEFAULT_BOLD);
        seeAllBtn.setTextSize(13.5f);
        seeAllBtn.setTextColor(ROSE_PRIMARY);
        seeAllBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showAllPersonas[0] = !showAllPersonas[0];
                seeAllBtn.setText(showAllPersonas[0]
                        ? (ru ? "Свернуть" : "Show less")
                        : (ru ? "Все →" : "See all →"));
                if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
            }
        });
        personasHeader.addView(seeAllBtn);
        body.addView(personasHeader);

        final LinearLayout exploreVoicesContainer = new LinearLayout(activity);
        exploreVoicesContainer.setOrientation(LinearLayout.VERTICAL);
        body.addView(exploreVoicesContainer);

        // 5. Interactive "Voice Collections" ("Подборки голосов") Section
        final LinearLayout collectionsWrapper = new LinearLayout(activity);
        collectionsWrapper.setOrientation(LinearLayout.VERTICAL);

        TextView collectionsTitle = new TextView(activity);
        collectionsTitle.setText(R.string.ai_voice_collections_title);
        collectionsTitle.setTypeface(Typeface.SERIF, Typeface.BOLD);
        collectionsTitle.setTextSize(18);
        collectionsTitle.setTextColor(INK_PRIMARY);
        collectionsTitle.setPadding(0, Dips.dpToPx(20), 0, Dips.dpToPx(12));
        collectionsWrapper.addView(collectionsTitle);

        for (final GemmaVoicePersona.VoiceCollection col : GemmaVoicePersona.getCollections()) {
            List<GemmaVoicePersona> colItems = GemmaVoicePersona.getPersonasForCollection(col.id);
            View card = buildCollectionCard(activity, col, colItems, ru, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openedCollection[0] = col;
                    showDeck3Collection.run();
                }
            });
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cardLp.bottomMargin = Dips.dpToPx(12);
            collectionsWrapper.addView(card, cardLp);
        }
        body.addView(collectionsWrapper);

        // 6. Offline Local Device TTS Fallback Option Card (quietly tucked at bottom for offline mode)
        final LinearLayout localTtsCard = new LinearLayout(activity);
        localTtsCard.setOrientation(LinearLayout.HORIZONTAL);
        localTtsCard.setGravity(Gravity.CENTER_VERTICAL);
        localTtsCard.setPadding(Dips.dpToPx(14), Dips.dpToPx(12), Dips.dpToPx(14), Dips.dpToPx(12));
        final Runnable styleLocalCard = new Runnable() {
            @Override public void run() {
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(useLocalSystemTts[0] ? ROSE_SOFT_BG : SURFACE_CARD);
                bg.setCornerRadius(Dips.dpToPx(14));
                bg.setStroke(Dips.dpToPx(useLocalSystemTts[0] ? 2 : 1),
                        useLocalSystemTts[0] ? ROSE_PRIMARY : BORDER_WARM);
                localTtsCard.setBackground(bg);
            }
        };
        styleLocalCard.run();

        TextView offlineTitle = new TextView(activity);
        offlineTitle.setText(ru
                ? "Локальный офлайн-синтезатор устройства (без интернета и ИИ)"
                : "Offline Device Synthesizer (no internet / no AI)");
        offlineTitle.setTextSize(13f);
        offlineTitle.setTextColor(INK_SECONDARY);
        localTtsCard.addView(offlineTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        localTtsCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                useLocalSystemTts[0] = !useLocalSystemTts[0];
                styleLocalCard.run();
                if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
            }
        });
        LinearLayout.LayoutParams offLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        offLp.topMargin = Dips.dpToPx(10);
        body.addView(localTtsCard, offLp);

        exploreScroll.addView(body);
        exploreDeck.addView(exploreScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Sticky Footer: [Reset] + [Save]
        View div0 = new View(activity);
        div0.setBackgroundColor(BORDER_WARM);
        exploreDeck.addView(div0, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        LinearLayout footer = new LinearLayout(activity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setBackgroundColor(SURFACE_CARD);
        footer.setPadding(Dips.dpToPx(20), Dips.dpToPx(12), Dips.dpToPx(20), Dips.dpToPx(16));

        TextView resetBtn = new TextView(activity);
        resetBtn.setText(R.string.ai_reset);
        resetBtn.setGravity(Gravity.CENTER);
        resetBtn.setTypeface(Typeface.DEFAULT_BOLD);
        resetBtn.setTextSize(15);
        resetBtn.setTextColor(INK_PRIMARY);
        GradientDrawable resetBg = new GradientDrawable();
        resetBg.setColor(SURFACE_WARM_PILL);
        resetBg.setCornerRadius(Dips.dpToPx(24));
        resetBg.setStroke(Dips.dpToPx(1), BORDER_WARM);
        resetBtn.setBackground(resetBg);
        resetBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                GemmaVoicePersona classic = GemmaVoicePersona.getBuiltInPersonas().get(0);
                selectedPersonaId[0] = classic.id;
                selectedPersonaObj[0] = classic;
                useLocalSystemTts[0] = false;
                styleLocalCard.run();
                if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
            }
        });
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(0, Dips.dpToPx(48), 1f);
        resetLp.rightMargin = Dips.dpToPx(12);
        footer.addView(resetBtn, resetLp);

        final Runnable commitAndClose = new Runnable() {
            @Override public void run() {
                previewPlayer.stop();
                AppState.get().ttsVoiceFavorites = GemmaVoicePersona.joinCsv(favSet);
                if (useLocalSystemTts[0]) {
                    AppState.get().ttsUseEdgeAi = false;
                    AppState.get().save(activity);
                } else {
                    GemmaVoicePersona chosen = selectedPersonaObj[0];
                    if (chosen == null) {
                        chosen = GemmaVoicePersona.getBuiltInPersonas().get(0);
                    }
                    GemmaVoicePersona.applyPersona(activity, chosen);
                }
                GemmaPageReader.clearCache();
                TTSService.clearEdgeResumeStateStatic();
                if (TTSEngine.get().isPlaying() && dc != null) {
                    TTSEngine.get().stop();
                    TTSService.playPause(activity, dc);
                }
                if (onSaved != null) {
                    onSaved.run();
                }
                dialog.dismiss();
            }
        };

        TextView saveBtn = new TextView(activity);
        saveBtn.setText(R.string.ai_apply_save);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        saveBtn.setTextSize(15);
        saveBtn.setTextColor(Color.WHITE);
        GradientDrawable saveBg = new GradientDrawable();
        saveBg.setColor(ROSE_PRIMARY);
        saveBg.setCornerRadius(Dips.dpToPx(24));
        saveBtn.setBackground(saveBg);
        saveBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                // If user typed a custom scenario into the open Studio box and tapped the bottom Save button directly,
                // save that new voice automatically too so their work is never lost!
                String pendingPrompt = scenarioInput.getText().toString().trim();
                String pendingName = voiceNameInput.getText().toString().trim();
                if (gemmaStudio.getVisibility() == View.VISIBLE && (!pendingPrompt.isEmpty() || !pendingName.isEmpty())) {
                    if (pendingPrompt.isEmpty()) {
                        pendingPrompt = ru
                                ? ("Читай и объясняй иллюстрации в образе: " + pendingName)
                                : ("Speak and explain illustrations in the persona of: " + pendingName);
                    }
                    GemmaVoicePersona autoSaved = GemmaVoicePersona.saveCustomPersona(
                            activity, editingCustomId[0], pendingName, pendingPrompt);
                    selectedPersonaId[0] = autoSaved.id;
                    selectedPersonaObj[0] = autoSaved;
                    useLocalSystemTts[0] = false;
                }
                commitAndClose.run();
            }
        });
        footer.addView(saveBtn, new LinearLayout.LayoutParams(0, Dips.dpToPx(48), 1f));
        exploreDeck.addView(footer);

        // =========================================================================
        // DECK 1: SEARCH VIEW
        // =========================================================================
        searchDeck.setOrientation(LinearLayout.VERTICAL);
        searchDeck.setBackgroundColor(BG_CREAM);
        searchDeck.setVisibility(View.GONE);

        LinearLayout searchTop = new LinearLayout(activity);
        searchTop.setOrientation(LinearLayout.HORIZONTAL);
        searchTop.setGravity(Gravity.CENTER_VERTICAL);
        searchTop.setPadding(Dips.dpToPx(16), Dips.dpToPx(14), Dips.dpToPx(16), Dips.dpToPx(12));

        ImageView backFromSearch = createCircleButton(activity, R.drawable.ic_editorial_arrow_back, SURFACE_WARM_PILL, INK_PRIMARY);
        backFromSearch.setContentDescription("Back from search");
        backFromSearch.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                searchQuery[0] = "";
                showDeck0.run();
                if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
            }
        });
        searchTop.addView(backFromSearch, new LinearLayout.LayoutParams(Dips.dpToPx(40), Dips.dpToPx(40)));

        final EditText searchInput = new EditText(activity);
        searchInput.setHint(R.string.ai_search_voices_hint);
        searchInput.setSingleLine(true);
        searchInput.setTextSize(15);
        searchInput.setTextColor(INK_PRIMARY);
        searchInput.setHintTextColor(INK_SECONDARY);
        searchInput.setPadding(Dips.dpToPx(16), 0, Dips.dpToPx(16), 0);
        GradientDrawable sBoxBg = new GradientDrawable();
        sBoxBg.setColor(SURFACE_CARD);
        sBoxBg.setCornerRadius(Dips.dpToPx(22));
        sBoxBg.setStroke(Dips.dpToPx(1), BORDER_WARM);
        searchInput.setBackground(sBoxBg);
        LinearLayout.LayoutParams sInLp = new LinearLayout.LayoutParams(0, Dips.dpToPx(42), 1f);
        sInLp.leftMargin = Dips.dpToPx(10);
        sInLp.rightMargin = Dips.dpToPx(10);
        searchTop.addView(searchInput, sInLp);

        ImageView filterBtn = createCircleButton(activity, R.drawable.ic_editorial_sliders, SURFACE_WARM_PILL, ROSE_DARK);
        filterBtn.setContentDescription("Voice filters");
        filterBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Keyboards.close(searchInput);
                showDeck2Filters.run();
            }
        });
        searchTop.addView(filterBtn, new LinearLayout.LayoutParams(Dips.dpToPx(40), Dips.dpToPx(40)));
        searchDeck.addView(searchTop);

        ScrollView searchScroll = new ScrollView(activity);
        searchScroll.setFillViewport(true);
        final LinearLayout searchResultsContainer = new LinearLayout(activity);
        searchResultsContainer.setOrientation(LinearLayout.VERTICAL);
        searchResultsContainer.setPadding(Dips.dpToPx(20), Dips.dpToPx(8), Dips.dpToPx(20), Dips.dpToPx(24));
        searchScroll.addView(searchResultsContainer);
        searchDeck.addView(searchScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                searchQuery[0] = s == null ? "" : s.toString().trim();
                if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
            }
        });

        // =========================================================================
        // DECK 2: FILTERS VIEW
        // =========================================================================
        filterDeck.setOrientation(LinearLayout.VERTICAL);
        filterDeck.setBackgroundColor(BG_CREAM);
        filterDeck.setVisibility(View.GONE);

        LinearLayout filterTop = new LinearLayout(activity);
        filterTop.setOrientation(LinearLayout.HORIZONTAL);
        filterTop.setGravity(Gravity.CENTER_VERTICAL);
        filterTop.setPadding(Dips.dpToPx(16), Dips.dpToPx(14), Dips.dpToPx(20), Dips.dpToPx(12));

        ImageView closeFilterBtn = createCircleButton(activity, R.drawable.ic_editorial_close, SURFACE_WARM_PILL, INK_PRIMARY);
        closeFilterBtn.setContentDescription("Close voice filters");
        closeFilterBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showDeck1Search.run();
            }
        });
        filterTop.addView(closeFilterBtn, new LinearLayout.LayoutParams(Dips.dpToPx(38), Dips.dpToPx(38)));

        TextView filterTitle = new TextView(activity);
        filterTitle.setText(R.string.ai_filters_title);
        filterTitle.setTypeface(Typeface.SERIF, Typeface.BOLD);
        filterTitle.setTextSize(20);
        filterTitle.setTextColor(INK_PRIMARY);
        filterTitle.setGravity(Gravity.CENTER);
        filterTop.addView(filterTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View spacerRight = new View(activity);
        filterTop.addView(spacerRight, new LinearLayout.LayoutParams(Dips.dpToPx(38), Dips.dpToPx(38)));
        filterDeck.addView(filterTop);

        ScrollView filterScroll = new ScrollView(activity);
        LinearLayout filterBody = new LinearLayout(activity);
        filterBody.setOrientation(LinearLayout.VERTICAL);
        filterBody.setPadding(Dips.dpToPx(20), Dips.dpToPx(8), Dips.dpToPx(20), Dips.dpToPx(24));

        addFilterPillGroup(activity, filterBody,
                ru ? "Тембр образа" : "Persona Voice",
                filterGender,
                new String[]{"Any", "Male", "Female", "Neutral"},
                new String[]{
                        ru ? "Любой" : "Any",
                        ru ? "Мужской" : "Male",
                        ru ? "Женский" : "Female",
                        ru ? "Авто" : "Auto"
                });

        addFilterPillGroup(activity, filterBody,
                ru ? "Возраст образа" : "Persona Age",
                filterAge,
                new String[]{"Any", "Young", "Middle-aged", "Old"},
                new String[]{
                        ru ? "Любой" : "Any",
                        ru ? "Молодой" : "Young",
                        ru ? "Зрелый" : "Mature",
                        ru ? "Мудрец / Старший" : "Elder / Wise"
                });

        addFilterPillGroup(activity, filterBody,
                ru ? "Подборка" : "Collection",
                filterCollection,
                new String[]{"Any",
                        GemmaVoicePersona.COL_GREAT_MINDS,
                        GemmaVoicePersona.COL_LITERARY_THEATER,
                        GemmaVoicePersona.COL_COZY_EVENING,
                        GemmaVoicePersona.COL_DETECTIVE_NOIR,
                        GemmaVoicePersona.COL_SCIENCE_MENTORS,
                        "custom"},
                new String[]{
                        ru ? "Все" : "All",
                        ru ? "Великие умы" : "Great Minds",
                        ru ? "Театр и классика" : "Audiobook & Theater",
                        ru ? "Тёплый вечер" : "Warm Evening",
                        ru ? "Шерлок и нуар" : "Sherlock & Noir",
                        ru ? "Учителя" : "Mentors",
                        ru ? "Мои голоса" : "My Voices"
                });

        filterScroll.addView(filterBody);
        filterDeck.addView(filterScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout filterFooter = new LinearLayout(activity);
        filterFooter.setOrientation(LinearLayout.HORIZONTAL);
        filterFooter.setBackgroundColor(SURFACE_CARD);
        filterFooter.setPadding(Dips.dpToPx(20), Dips.dpToPx(12), Dips.dpToPx(20), Dips.dpToPx(16));

        TextView resetFilterBtn = new TextView(activity);
        resetFilterBtn.setText(R.string.ai_reset);
        resetFilterBtn.setGravity(Gravity.CENTER);
        resetFilterBtn.setTypeface(Typeface.DEFAULT_BOLD);
        resetFilterBtn.setTextSize(15);
        resetFilterBtn.setTextColor(INK_PRIMARY);
        resetFilterBtn.setBackground(resetBg.getConstantState().newDrawable());
        resetFilterBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                filterGender[0] = "Any";
                filterAge[0] = "Any";
                filterCollection[0] = "Any";
                if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
                showDeck1Search.run();
            }
        });
        LinearLayout.LayoutParams rfLp = new LinearLayout.LayoutParams(0, Dips.dpToPx(48), 1f);
        rfLp.rightMargin = Dips.dpToPx(12);
        filterFooter.addView(resetFilterBtn, rfLp);

        TextView applyFilterBtn = new TextView(activity);
        applyFilterBtn.setText(R.string.ai_apply);
        applyFilterBtn.setGravity(Gravity.CENTER);
        applyFilterBtn.setTypeface(Typeface.DEFAULT_BOLD);
        applyFilterBtn.setTextSize(15);
        applyFilterBtn.setTextColor(Color.WHITE);
        GradientDrawable applyBg = new GradientDrawable();
        applyBg.setColor(ROSE_PRIMARY);
        applyBg.setCornerRadius(Dips.dpToPx(24));
        applyFilterBtn.setBackground(applyBg);
        applyFilterBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
                showDeck1Search.run();
            }
        });
        filterFooter.addView(applyFilterBtn, new LinearLayout.LayoutParams(0, Dips.dpToPx(48), 1f));
        filterDeck.addView(filterFooter);

        // =========================================================================
        // DECK 3: COLLECTION DRILL-DOWN SHEET ("Подборки голосов")
        // =========================================================================
        collectionDeck.setOrientation(LinearLayout.VERTICAL);
        collectionDeck.setBackgroundColor(BG_CREAM);
        collectionDeck.setVisibility(View.GONE);

        LinearLayout colTop = new LinearLayout(activity);
        colTop.setOrientation(LinearLayout.HORIZONTAL);
        colTop.setGravity(Gravity.CENTER_VERTICAL);
        colTop.setPadding(Dips.dpToPx(16), Dips.dpToPx(16), Dips.dpToPx(16), Dips.dpToPx(12));

        ImageView backFromCol = createCircleButton(activity, R.drawable.ic_editorial_arrow_back, SURFACE_WARM_PILL, INK_PRIMARY);
        backFromCol.setContentDescription("Back from collection");
        backFromCol.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showDeck0.run();
                if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
            }
        });
        colTop.addView(backFromCol, new LinearLayout.LayoutParams(Dips.dpToPx(40), Dips.dpToPx(40)));

        final TextView colHeaderTitle = new TextView(activity);
        colHeaderTitle.setTypeface(Typeface.SERIF, Typeface.BOLD);
        colHeaderTitle.setTextSize(20);
        colHeaderTitle.setTextColor(INK_PRIMARY);
        colHeaderTitle.setPadding(Dips.dpToPx(14), 0, Dips.dpToPx(8), 0);
        colTop.addView(colHeaderTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        collectionDeck.addView(colTop);

        ScrollView colScroll = new ScrollView(activity);
        colScroll.setFillViewport(true);
        final LinearLayout colBody = new LinearLayout(activity);
        colBody.setOrientation(LinearLayout.VERTICAL);
        colBody.setPadding(Dips.dpToPx(20), Dips.dpToPx(4), Dips.dpToPx(20), Dips.dpToPx(24));
        colScroll.addView(colBody);
        collectionDeck.addView(colScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout colFooter = new LinearLayout(activity);
        colFooter.setOrientation(LinearLayout.HORIZONTAL);
        colFooter.setBackgroundColor(SURFACE_CARD);
        colFooter.setPadding(Dips.dpToPx(20), Dips.dpToPx(12), Dips.dpToPx(20), Dips.dpToPx(16));

        TextView colSaveBtn = new TextView(activity);
        colSaveBtn.setText(R.string.ai_apply_save);
        colSaveBtn.setGravity(Gravity.CENTER);
        colSaveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        colSaveBtn.setTextSize(15);
        colSaveBtn.setTextColor(Color.WHITE);
        GradientDrawable colSaveBg = new GradientDrawable();
        colSaveBg.setColor(ROSE_PRIMARY);
        colSaveBg.setCornerRadius(Dips.dpToPx(24));
        colSaveBtn.setBackground(colSaveBg);
        colSaveBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                commitAndClose.run();
            }
        });
        colFooter.addView(colSaveBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Dips.dpToPx(48)));
        collectionDeck.addView(colFooter);

        // =========================================================================
        // Dynamic List Rendering
        // =========================================================================
        refreshCollectionDeckRef[0] = new Runnable() {
            @Override
            public void run() {
                colBody.removeAllViews();
                GemmaVoicePersona.VoiceCollection col = openedCollection[0];
                if (col == null) return;
                colHeaderTitle.setText(col.getTitle(ru));

                // Hero description banner
                LinearLayout hero = new LinearLayout(activity);
                hero.setOrientation(LinearLayout.VERTICAL);
                hero.setPadding(Dips.dpToPx(18), Dips.dpToPx(16), Dips.dpToPx(18), Dips.dpToPx(16));
                GradientDrawable heroBg = new GradientDrawable();
                heroBg.setColor(col.cardBgColor);
                heroBg.setCornerRadius(Dips.dpToPx(18));
                heroBg.setStroke(Dips.dpToPx(1), BORDER_WARM);
                hero.setBackground(heroBg);

                TextView desc = new TextView(activity);
                desc.setText(col.getDescription(ru));
                desc.setTextSize(13.5f);
                desc.setTextColor(INK_PRIMARY);
                hero.addView(desc);

                LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                hLp.bottomMargin = Dips.dpToPx(16);
                colBody.addView(hero, hLp);

                List<GemmaVoicePersona> items = GemmaVoicePersona.getPersonasForCollection(col.id);
                for (final GemmaVoicePersona p : items) {
                    colBody.addView(buildPersonaRow(
                            activity, p, ru,
                            !useLocalSystemTts[0] && p.id.equals(selectedPersonaId[0]),
                            favSet.contains(p.id),
                            previewPlayer,
                            new Runnable() {
                                @Override public void run() {
                                    selectedPersonaId[0] = p.id;
                                    selectedPersonaObj[0] = p;
                                    useLocalSystemTts[0] = false;
                                    styleLocalCard.run();
                                    recentSet.add(p.id);
                                    refreshCollectionDeckRef[0].run();
                                    if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
                                }
                            },
                            new Runnable() {
                                @Override public void run() {
                                    toggleFav(favSet, p.id);
                                    refreshCollectionDeckRef[0].run();
                                    if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
                                }
                            },
                            onEditCustom));
                }
            }
        };

        rebuildListsRef[0] = new Runnable() {
            @Override
            public void run() {
                mySavedSection.removeAllViews();
                exploreVoicesContainer.removeAllViews();
                searchResultsContainer.removeAllViews();

                List<GemmaVoicePersona> customPersonas = GemmaVoicePersona.getCustomPersonas();
                List<GemmaVoicePersona> builtInPersonas = GemmaVoicePersona.getBuiltInPersonas();
                List<GemmaVoicePersona> allPersonas = new ArrayList<GemmaVoicePersona>();
                allPersonas.addAll(customPersonas);
                allPersonas.addAll(builtInPersonas);

                // Keep selectedPersonaObj synced
                for (GemmaVoicePersona p : allPersonas) {
                    if (p.id.equals(selectedPersonaId[0])) {
                        selectedPersonaObj[0] = p;
                        break;
                    }
                }

                // 1. Explore Deck rendering by activeTab
                if (activeTab[0] == TAB_EXPLORE) {
                    collectionsWrapper.setVisibility(View.VISIBLE);
                    seeAllBtn.setVisibility(View.VISIBLE);
                    personasSectionTitle.setText(R.string.ai_trending_voices_title);

                    if (!customPersonas.isEmpty()) {
                        TextView myHdr = new TextView(activity);
                        myHdr.setText(R.string.ai_my_saved_voices_title);
                        myHdr.setTypeface(Typeface.SERIF, Typeface.BOLD);
                        myHdr.setTextSize(18);
                        myHdr.setTextColor(INK_PRIMARY);
                        myHdr.setPadding(0, 0, 0, Dips.dpToPx(8));
                        mySavedSection.addView(myHdr);

                        for (final GemmaVoicePersona cp : customPersonas) {
                            mySavedSection.addView(buildPersonaRow(
                                    activity, cp, ru,
                                    !useLocalSystemTts[0] && cp.id.equals(selectedPersonaId[0]),
                                    favSet.contains(cp.id),
                                    previewPlayer,
                                    selectAction(cp, selectedPersonaId, selectedPersonaObj, useLocalSystemTts, styleLocalCard, recentSet, rebuildListsRef),
                                    favAction(favSet, cp.id, rebuildListsRef),
                                    onEditCustom));
                        }
                        View sp = new View(activity);
                        mySavedSection.addView(sp, new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, Dips.dpToPx(12)));
                    }

                    int limit = showAllPersonas[0] ? builtInPersonas.size() : Math.min(6, builtInPersonas.size());
                    for (int i = 0; i < limit; i++) {
                        final GemmaVoicePersona bp = builtInPersonas.get(i);
                        exploreVoicesContainer.addView(buildPersonaRow(
                                activity, bp, ru,
                                !useLocalSystemTts[0] && bp.id.equals(selectedPersonaId[0]),
                                favSet.contains(bp.id),
                                previewPlayer,
                                selectAction(bp, selectedPersonaId, selectedPersonaObj, useLocalSystemTts, styleLocalCard, recentSet, rebuildListsRef),
                                favAction(favSet, bp.id, rebuildListsRef),
                                onEditCustom));
                    }
                } else {
                    collectionsWrapper.setVisibility(View.GONE);
                    seeAllBtn.setVisibility(View.GONE);

                    List<GemmaVoicePersona> tabList = new ArrayList<GemmaVoicePersona>();
                    if (activeTab[0] == TAB_MY_VOICES) {
                        personasSectionTitle.setText(R.string.ai_my_saved_voices_title);
                        tabList.addAll(customPersonas);
                    } else if (activeTab[0] == TAB_RECENTS) {
                        personasSectionTitle.setText(R.string.ai_filter_recents);
                        for (String rId : recentSet) {
                            for (GemmaVoicePersona p : allPersonas) {
                                if (p.id.equals(rId)) tabList.add(p);
                            }
                        }
                    } else if (activeTab[0] == TAB_FAVORITES) {
                        personasSectionTitle.setText(R.string.ai_filter_favorites);
                        for (GemmaVoicePersona p : allPersonas) {
                            if (favSet.contains(p.id)) tabList.add(p);
                        }
                    }

                    if (tabList.isEmpty()) {
                        TextView empty = new TextView(activity);
                        empty.setText(activeTab[0] == TAB_MY_VOICES
                                ? (ru ? "У вас пока нет сохранённых голосов. Нажмите «Создать свой голос-сценарий» выше!"
                                      : "No saved custom voices yet. Tap 'Design your own narrator' above to create one!")
                                : (ru ? "Список пока пуст." : "Nothing here yet."));
                        empty.setTextSize(13.5f);
                        empty.setTextColor(INK_SECONDARY);
                        empty.setPadding(0, Dips.dpToPx(16), 0, Dips.dpToPx(20));
                        exploreVoicesContainer.addView(empty);
                    } else {
                        for (final GemmaVoicePersona p : tabList) {
                            exploreVoicesContainer.addView(buildPersonaRow(
                                    activity, p, ru,
                                    !useLocalSystemTts[0] && p.id.equals(selectedPersonaId[0]),
                                    favSet.contains(p.id),
                                    previewPlayer,
                                    selectAction(p, selectedPersonaId, selectedPersonaObj, useLocalSystemTts, styleLocalCard, recentSet, rebuildListsRef),
                                    favAction(favSet, p.id, rebuildListsRef),
                                    onEditCustom));
                        }
                    }
                }

                // 2. Search + Filter Deck Results
                String q = searchQuery[0].toLowerCase(Locale.ROOT);
                for (final GemmaVoicePersona p : allPersonas) {
                    if (!"Any".equals(filterGender[0]) && !filterGender[0].equalsIgnoreCase(p.genderHint)) {
                        continue;
                    }
                    if (!"Any".equals(filterAge[0]) && !filterAge[0].equalsIgnoreCase(p.ageHint)) {
                        continue;
                    }
                    if (!"Any".equals(filterCollection[0]) && !filterCollection[0].equalsIgnoreCase(p.collectionId)) {
                        continue;
                    }
                    if (!q.isEmpty()) {
                        String hay = (p.nameEn + " " + p.nameRu + " " + p.subtitleEn + " " + p.subtitleRu
                                + " " + p.categoryTagEn + " " + p.categoryTagRu + " " + p.promptEn + " " + p.promptRu)
                                .toLowerCase(Locale.ROOT);
                        if (!hay.contains(q)) continue;
                    }
                    searchResultsContainer.addView(buildPersonaRow(
                            activity, p, ru,
                            !useLocalSystemTts[0] && p.id.equals(selectedPersonaId[0]),
                            favSet.contains(p.id),
                            previewPlayer,
                            new Runnable() {
                                @Override public void run() {
                                    selectedPersonaId[0] = p.id;
                                    selectedPersonaObj[0] = p;
                                    useLocalSystemTts[0] = false;
                                    styleLocalCard.run();
                                    recentSet.add(p.id);
                                    showDeck0.run();
                                    if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
                                }
                            },
                            favAction(favSet, p.id, rebuildListsRef),
                            onEditCustom));
                }
            }
        };

        previewPlayer.setOnStateChanged(new Runnable() {
            @Override
            public void run() {
                if (collectionDeck.getVisibility() == View.VISIBLE && refreshCollectionDeckRef[0] != null) {
                    refreshCollectionDeckRef[0].run();
                } else if (rebuildListsRef[0] != null) {
                    rebuildListsRef[0].run();
                }
            }
        });

        rebuildListsRef[0].run();

        deckRoot.addView(exploreDeck, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        deckRoot.addView(searchDeck, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        deckRoot.addView(filterDeck, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        deckRoot.addView(collectionDeck, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        dialog.setContentView(deckRoot);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            w.setBackgroundDrawable(new ColorDrawable(BG_CREAM));
        }
        dialog.show();
    }

    // =========================================================================
    // UI Builders & Helpers
    // =========================================================================

    private interface PersonaEditCallback {
        void onEdit(GemmaVoicePersona persona);
        void onDelete(GemmaVoicePersona persona);
    }

    private static void toggleFav(Set<String> favSet, String id) {
        if (favSet.contains(id)) favSet.remove(id);
        else favSet.add(id);
        AppState.get().ttsVoiceFavorites = GemmaVoicePersona.joinCsv(favSet);
    }

    private static Runnable selectAction(
            final GemmaVoicePersona p,
            final String[] selectedPersonaId,
            final GemmaVoicePersona[] selectedPersonaObj,
            final boolean[] useLocalSystemTts,
            final Runnable styleLocalCard,
            final Set<String> recentSet,
            final Runnable[] rebuildListsRef) {
        return new Runnable() {
            @Override
            public void run() {
                selectedPersonaId[0] = p.id;
                selectedPersonaObj[0] = p;
                useLocalSystemTts[0] = false;
                styleLocalCard.run();
                recentSet.add(p.id);
                if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
            }
        };
    }

    private static Runnable favAction(
            final Set<String> favSet,
            final String id,
            final Runnable[] rebuildListsRef) {
        return new Runnable() {
            @Override
            public void run() {
                toggleFav(favSet, id);
                if (rebuildListsRef[0] != null) rebuildListsRef[0].run();
            }
        };
    }

    private static View buildPersonaRow(
            final Context c,
            final GemmaVoicePersona persona,
            final boolean ru,
            final boolean isSelected,
            final boolean isFav,
            final PreviewPlayer previewPlayer,
            final Runnable onSelect,
            final Runnable onToggleFav,
            final PersonaEditCallback editCallback) {

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Dips.dpToPx(12), Dips.dpToPx(12), Dips.dpToPx(10), Dips.dpToPx(12));

        GradientDrawable rowBg = new GradientDrawable();
        rowBg.setCornerRadius(Dips.dpToPx(16));
        if (isSelected) {
            rowBg.setColor(ROSE_SOFT_BG);
            rowBg.setStroke(Dips.dpToPx(2), ROSE_PRIMARY);
        } else {
            rowBg.setColor(SURFACE_CARD);
            rowBg.setStroke(Dips.dpToPx(1), BORDER_WARM);
        }
        row.setBackground(rowBg);

        // Warm Gradient Persona Orb (tapping orb toggles live vocal preview!)
        final boolean playingNow = previewPlayer != null && previewPlayer.isPlaying(persona.id);
        FrameLayout orbWrap = new FrameLayout(c);
        GradientDrawable orbGrad = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{persona.orbColorStart, persona.orbColorEnd});
        orbGrad.setShape(GradientDrawable.OVAL);
        orbWrap.setBackground(orbGrad);

        TextView orbText = new TextView(c);
        orbText.setText(playingNow ? "■" : persona.avatarInitials);
        orbText.setTypeface(Typeface.DEFAULT_BOLD);
        orbText.setTextSize(13f);
        orbText.setTextColor(Color.WHITE);
        orbText.setGravity(Gravity.CENTER);
        orbWrap.addView(orbText, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        orbWrap.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (previewPlayer != null) {
                    previewPlayer.togglePreview(persona);
                }
            }
        });
        row.addView(orbWrap, new LinearLayout.LayoutParams(Dips.dpToPx(46), Dips.dpToPx(46)));

        // Center Title + Tag Badge + Scenario Subtitle
        LinearLayout textCol = new LinearLayout(c);
        textCol.setOrientation(LinearLayout.VERTICAL);
        textCol.setPadding(Dips.dpToPx(12), 0, Dips.dpToPx(8), 0);

        LinearLayout nameRow = new LinearLayout(c);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView nameTv = new TextView(c);
        nameTv.setText(persona.getName(ru));
        nameTv.setTypeface(Typeface.DEFAULT_BOLD);
        nameTv.setTextSize(15f);
        nameTv.setTextColor(INK_PRIMARY);
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nameRow.addView(nameTv, nameLp);

        TextView tagPill = new TextView(c);
        tagPill.setText(persona.getCategoryTag(ru));
        tagPill.setTextSize(10.5f);
        tagPill.setTypeface(Typeface.DEFAULT_BOLD);
        tagPill.setTextColor(ROSE_DARK);
        tagPill.setSingleLine(true);
        tagPill.setPadding(Dips.dpToPx(7), Dips.dpToPx(2), Dips.dpToPx(7), Dips.dpToPx(2));
        GradientDrawable tagBg = new GradientDrawable();
        tagBg.setColor(SURFACE_WARM_PILL);
        tagBg.setCornerRadius(Dips.dpToPx(8));
        tagPill.setBackground(tagBg);
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tagLp.leftMargin = Dips.dpToPx(8);
        nameRow.addView(tagPill, tagLp);

        textCol.addView(nameRow);

        TextView subTv = new TextView(c);
        subTv.setText(persona.getSubtitle(ru));
        subTv.setTextSize(12.5f);
        subTv.setTextColor(INK_SECONDARY);
        subTv.setMaxLines(2);
        subTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        subTv.setPadding(0, Dips.dpToPx(2), 0, 0);
        textCol.addView(subTv);

        // Edit / Delete links for custom user-saved voices
        if (persona.isCustom && !"adhoc_prompt".equals(persona.id) && editCallback != null) {
            LinearLayout customActions = new LinearLayout(c);
            customActions.setOrientation(LinearLayout.HORIZONTAL);
            customActions.setPadding(0, Dips.dpToPx(6), 0, 0);

            TextView editLink = new TextView(c);
            editLink.setText(ru ? "✎ Изменить" : "✎ Edit");
            editLink.setTextSize(11.5f);
            editLink.setTypeface(Typeface.DEFAULT_BOLD);
            editLink.setTextColor(ROSE_PRIMARY);
            editLink.setPadding(0, 0, Dips.dpToPx(14), 0);
            editLink.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    editCallback.onEdit(persona);
                }
            });
            customActions.addView(editLink);

            TextView delLink = new TextView(c);
            delLink.setText(ru ? "✕ Удалить" : "✕ Delete");
            delLink.setTextSize(11.5f);
            delLink.setTextColor(INK_SECONDARY);
            delLink.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    editCallback.onDelete(persona);
                }
            });
            customActions.addView(delLink);
            textCol.addView(customActions);
        }

        row.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Preview Button (▶ / ■)
        TextView playBtn = new TextView(c);
        playBtn.setText(playingNow ? "■" : "▶");
        playBtn.setTextSize(13f);
        playBtn.setGravity(Gravity.CENTER);
        playBtn.setTextColor(playingNow ? Color.WHITE : ROSE_DARK);
        GradientDrawable playBg = new GradientDrawable();
        playBg.setShape(GradientDrawable.OVAL);
        playBg.setColor(playingNow ? ROSE_PRIMARY : SURFACE_WARM_PILL);
        playBtn.setBackground(playBg);
        playBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (previewPlayer != null) {
                    previewPlayer.togglePreview(persona);
                }
            }
        });
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(Dips.dpToPx(34), Dips.dpToPx(34));
        pLp.rightMargin = Dips.dpToPx(4);
        row.addView(playBtn, pLp);

        // Favorite Heart Button
        TextView heartBtn = new TextView(c);
        heartBtn.setText(isFav ? "♥" : "♡");
        heartBtn.setTextSize(19);
        heartBtn.setGravity(Gravity.CENTER);
        heartBtn.setTextColor(isFav ? ROSE_PRIMARY : INK_SECONDARY);
        heartBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                onToggleFav.run();
            }
        });
        row.addView(heartBtn, new LinearLayout.LayoutParams(Dips.dpToPx(34), Dips.dpToPx(36)));

        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                onSelect.run();
            }
        });

        LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wrapLp.bottomMargin = Dips.dpToPx(8);
        row.setLayoutParams(wrapLp);
        return row;
    }

    private static View buildCollectionCard(
            Context c,
            GemmaVoicePersona.VoiceCollection col,
            List<GemmaVoicePersona> items,
            boolean ru,
            View.OnClickListener onClick) {

        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(Dips.dpToPx(18), Dips.dpToPx(16), Dips.dpToPx(16), Dips.dpToPx(16));
        card.setClickable(true);
        card.setFocusable(true);

        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(col.cardBgColor);
        cardBg.setCornerRadius(Dips.dpToPx(18));
        cardBg.setStroke(Dips.dpToPx(1), BORDER_WARM);
        card.setBackground(cardBg);

        LinearLayout leftCol = new LinearLayout(c);
        leftCol.setOrientation(LinearLayout.VERTICAL);

        TextView cTitle = new TextView(c);
        cTitle.setText(col.getTitle(ru));
        cTitle.setTypeface(Typeface.SERIF, Typeface.BOLD);
        cTitle.setTextSize(16f);
        cTitle.setTextColor(INK_PRIMARY);
        leftCol.addView(cTitle);

        TextView cDesc = new TextView(c);
        cDesc.setText(col.getDescription(ru));
        cDesc.setTextSize(12.5f);
        cDesc.setTextColor(INK_SECONDARY);
        cDesc.setMaxLines(2);
        cDesc.setPadding(0, Dips.dpToPx(3), 0, Dips.dpToPx(6));
        leftCol.addView(cDesc);

        TextView countChip = new TextView(c);
        countChip.setText(c.getString(R.string.ai_collection_voices_count, items.size()) + "  →");
        countChip.setTextSize(12f);
        countChip.setTypeface(Typeface.DEFAULT_BOLD);
        countChip.setTextColor(ROSE_DARK);
        leftCol.addView(countChip);

        card.addView(leftCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Overlapping Persona Orbs Cluster on the right
        FrameLayout cluster = new FrameLayout(c);
        int showOrbs = Math.min(3, items.size());
        for (int i = 0; i < showOrbs; i++) {
            GemmaVoicePersona p = items.get(i);
            TextView miniOrb = new TextView(c);
            miniOrb.setText(p.avatarInitials);
            miniOrb.setTextSize(11f);
            miniOrb.setTypeface(Typeface.DEFAULT_BOLD);
            miniOrb.setTextColor(Color.WHITE);
            miniOrb.setGravity(Gravity.CENTER);
            GradientDrawable g = new GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    new int[]{p.orbColorStart, p.orbColorEnd});
            g.setShape(GradientDrawable.OVAL);
            g.setStroke(Dips.dpToPx(2), col.cardBgColor);
            miniOrb.setBackground(g);

            int size = Dips.dpToPx(i == showOrbs - 1 ? 42 : 36);
            FrameLayout.LayoutParams fLp = new FrameLayout.LayoutParams(size, size);
            fLp.gravity = Gravity.CENTER_VERTICAL | Gravity.START;
            fLp.leftMargin = Dips.dpToPx(i * 22);
            cluster.addView(miniOrb, fLp);
        }
        LinearLayout.LayoutParams clLp = new LinearLayout.LayoutParams(
                Dips.dpToPx(92), Dips.dpToPx(50));
        clLp.leftMargin = Dips.dpToPx(10);
        card.addView(cluster, clLp);

        card.setOnClickListener(onClick);
        return card;
    }

    private static void showApiKeyDialog(final Activity activity, boolean ru, final Runnable afterSave) {
        final Dialog keyDlg = new Dialog(activity);
        keyDlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Dips.dpToPx(22), Dips.dpToPx(20), Dips.dpToPx(22), Dips.dpToPx(18));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(BG_CREAM);
        bg.setCornerRadius(Dips.dpToPx(20));
        bg.setStroke(Dips.dpToPx(1), BORDER_WARM);
        box.setBackground(bg);

        TextView title = new TextView(activity);
        title.setText(ru ? "Ключи API (Z.ai и Google Gemma)" : "API Keys (Z.ai & Google Gemma)");
        title.setTypeface(Typeface.SERIF, Typeface.BOLD);
        title.setTextSize(17.5f);
        title.setTextColor(INK_PRIMARY);
        box.addView(title);

        TextView note = new TextView(activity);
        note.setText(ru
                ? "Оба встроенных ключа уже включены. Оставьте поле пустым, чтобы использовать встроенный ключ."
                : "Built-in keys are included for both models. Leave blank to use the built-in key.");
        note.setTextSize(12f);
        note.setTextColor(INK_SECONDARY);
        note.setPadding(0, Dips.dpToPx(4), 0, Dips.dpToPx(10));
        box.addView(note);

        TextView zaiLabel = new TextView(activity);
        zaiLabel.setText(ru ? "Ключ Z.ai (GLM-4.6V-Flash)" : "Z.ai API Key (GLM-4.6V-Flash)");
        zaiLabel.setTypeface(Typeface.DEFAULT_BOLD);
        zaiLabel.setTextSize(12.5f);
        zaiLabel.setTextColor(INK_PRIMARY);
        box.addView(zaiLabel);

        final EditText zaiInput = new EditText(activity);
        zaiInput.setHint(ru ? "Встроенный ключ Z.ai активен" : "Built-in Z.ai key active");
        zaiInput.setText(AppState.get().zaiApiKey == null ? "" : AppState.get().zaiApiKey);
        zaiInput.setSingleLine(true);
        zaiInput.setTextSize(13.5f);
        zaiInput.setTextColor(INK_PRIMARY);
        zaiInput.setHintTextColor(INK_SECONDARY);
        zaiInput.setPadding(Dips.dpToPx(14), Dips.dpToPx(10), Dips.dpToPx(14), Dips.dpToPx(10));
        GradientDrawable inBg1 = new GradientDrawable();
        inBg1.setColor(SURFACE_CARD);
        inBg1.setCornerRadius(Dips.dpToPx(12));
        inBg1.setStroke(Dips.dpToPx(1), BORDER_WARM);
        zaiInput.setBackground(inBg1);
        LinearLayout.LayoutParams inLp1 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inLp1.topMargin = Dips.dpToPx(6);
        inLp1.bottomMargin = Dips.dpToPx(12);
        box.addView(zaiInput, inLp1);

        TextView gemmaLabel = new TextView(activity);
        gemmaLabel.setText(ru ? "Ключ Google Gemini (Gemma 4 26B)" : "Google Gemini API Key (Gemma 4 26B)");
        gemmaLabel.setTypeface(Typeface.DEFAULT_BOLD);
        gemmaLabel.setTextSize(12.5f);
        gemmaLabel.setTextColor(INK_PRIMARY);
        box.addView(gemmaLabel);

        final EditText gemmaInput = new EditText(activity);
        gemmaInput.setHint(ru ? "Встроенный ключ Google активен (AIza...)" : "Built-in Google key active (AIza...)");
        gemmaInput.setText(AppState.get().geminiApiKey == null ? "" : AppState.get().geminiApiKey);
        gemmaInput.setSingleLine(true);
        gemmaInput.setTextSize(13.5f);
        gemmaInput.setTextColor(INK_PRIMARY);
        gemmaInput.setHintTextColor(INK_SECONDARY);
        gemmaInput.setPadding(Dips.dpToPx(14), Dips.dpToPx(10), Dips.dpToPx(14), Dips.dpToPx(10));
        GradientDrawable inBg2 = new GradientDrawable();
        inBg2.setColor(SURFACE_CARD);
        inBg2.setCornerRadius(Dips.dpToPx(12));
        inBg2.setStroke(Dips.dpToPx(1), BORDER_WARM);
        gemmaInput.setBackground(inBg2);
        LinearLayout.LayoutParams inLp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inLp2.topMargin = Dips.dpToPx(6);
        inLp2.bottomMargin = Dips.dpToPx(16);
        box.addView(gemmaInput, inLp2);

        LinearLayout btns = new LinearLayout(activity);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.END);

        TextView cancel = new TextView(activity);
        cancel.setText(R.string.cancel);
        cancel.setTextColor(INK_SECONDARY);
        cancel.setTypeface(Typeface.DEFAULT_BOLD);
        cancel.setPadding(Dips.dpToPx(16), Dips.dpToPx(10), Dips.dpToPx(16), Dips.dpToPx(10));
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                keyDlg.dismiss();
            }
        });
        btns.addView(cancel);

        TextView save = new TextView(activity);
        save.setText(R.string.tts_save);
        save.setTextColor(Color.WHITE);
        save.setTypeface(Typeface.DEFAULT_BOLD);
        save.setPadding(Dips.dpToPx(20), Dips.dpToPx(10), Dips.dpToPx(20), Dips.dpToPx(10));
        GradientDrawable sBg = new GradientDrawable();
        sBg.setColor(ROSE_PRIMARY);
        sBg.setCornerRadius(Dips.dpToPx(18));
        save.setBackground(sBg);
        save.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                AppState.get().zaiApiKey = zaiInput.getText().toString().trim();
                AppState.get().geminiApiKey = gemmaInput.getText().toString().trim();
                AppState.get().save(activity);
                if (afterSave != null) {
                    afterSave.run();
                }
                keyDlg.dismiss();
            }
        });
        btns.addView(save);
        box.addView(btns);

        keyDlg.setContentView(box);
        if (keyDlg.getWindow() != null) {
            keyDlg.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            keyDlg.getWindow().setLayout(Dips.dpToPx(340), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        keyDlg.show();
    }

    private static void addFilterPillGroup(
            final Context c,
            LinearLayout parent,
            String label,
            final String[] state,
            final String[] optionValues,
            final String[] optionLabels) {

        TextView heading = new TextView(c);
        heading.setText(label);
        heading.setTypeface(Typeface.SERIF, Typeface.BOLD);
        heading.setTextSize(15);
        heading.setTextColor(INK_PRIMARY);
        heading.setPadding(0, Dips.dpToPx(14), 0, Dips.dpToPx(8));
        parent.addView(heading);

        HorizontalScrollView hs = new HorizontalScrollView(c);
        hs.setHorizontalScrollBarEnabled(false);
        final LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);

        final List<TextView> pills = new ArrayList<TextView>();
        final Runnable refresh = new Runnable() {
            @Override public void run() {
                for (int i = 0; i < pills.size(); i++) {
                    boolean active = optionValues[i].equals(state[0]);
                    GradientDrawable bg = new GradientDrawable();
                    bg.setColor(active ? ROSE_PRIMARY : SURFACE_CARD);
                    bg.setCornerRadius(Dips.dpToPx(18));
                    if (!active) {
                        bg.setStroke(Dips.dpToPx(1), BORDER_WARM);
                    }
                    pills.get(i).setBackground(bg);
                    pills.get(i).setTextColor(active ? Color.WHITE : INK_PRIMARY);
                }
            }
        };

        for (int i = 0; i < optionValues.length; i++) {
            final String val = optionValues[i];
            TextView p = createPillTab(c, optionLabels[i]);
            p.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    state[0] = val;
                    refresh.run();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Dips.dpToPx(36));
            lp.rightMargin = Dips.dpToPx(8);
            row.addView(p, lp);
            pills.add(p);
        }
        refresh.run();
        hs.addView(row);
        parent.addView(hs);
    }

    private static ImageView createCircleButton(Context c, int iconRes, int bgColor, int tintColor) {
        ImageView iv = new ImageView(c);
        iv.setImageResource(iconRes);
        int pad = Dips.dpToPx(9);
        iv.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(bgColor);
        bg.setStroke(Dips.dpToPx(1), BORDER_WARM);
        iv.setBackground(bg);
        TintUtil.setTintImageNoAlpha(iv, tintColor);
        return iv;
    }

    private static TextView createPillTab(Context c, String text) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextSize(13.5f);
        tv.setPadding(Dips.dpToPx(16), 0, Dips.dpToPx(16), 0);
        return tv;
    }
}
