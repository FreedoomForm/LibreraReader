package com.foobnix.pdf.info.view;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.foobnix.android.utils.Dips;
import com.foobnix.android.utils.Keyboards;
import com.foobnix.android.utils.MyMath;
import com.foobnix.android.utils.ResultResponse;
import com.foobnix.android.utils.TxtUtils;
import com.foobnix.model.AppBookmark;
import com.foobnix.model.AppSP;
import com.foobnix.model.AppState;
import com.foobnix.pdf.info.BookmarksData;
import com.foobnix.pdf.info.ExtUtils;
import com.foobnix.pdf.info.IMG;
import com.foobnix.pdf.info.PageUrl;
import com.foobnix.pdf.info.R;
import com.foobnix.pdf.info.TintUtil;
import com.foobnix.pdf.info.model.BookCSS;
import com.foobnix.pdf.info.presentation.PageThumbnailAdapter;
import com.foobnix.pdf.info.wrapper.DocumentController;
import com.foobnix.pdf.info.wrapper.MagicHelper;
import com.foobnix.sys.TempHolder;
import com.foobnix.tts.GemmaLiveTalkController;
import com.foobnix.tts.GemmaPageReader;
import com.foobnix.tts.GemmaVoicePersona;
import com.foobnix.tts.MessagePageNumber;
import com.foobnix.tts.Mp3ExportDialog;
import com.foobnix.tts.TTSEngine;
import com.foobnix.tts.TTSService;
import com.foobnix.tts.TtsPageDiskCache;
import com.foobnix.tts.VoiceSelectorDialog;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.io.File;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Pixel-faithful Warm Editorial Rose Reader Sheets & Modals:
 * 1. showReaderSettingsSheet (09-12-08 Display, 09-12-12 Audio, 09-12-16 Controls)
 * 2. showSearchBookModal (09-12-30)
 * 3. showPagesModal (09-12-33)
 * 4. showBookmarksModal (09-12-39)
 */
public final class EditorialReaderSheets {

    private static final int ROSE = Color.parseColor("#B46973");
    private static final int CREAM = Color.parseColor("#FAF7F7");
    private static final int INK = Color.parseColor("#2A2728");
    private static final int INK_SUB = Color.parseColor("#6E6A6B");
    private static final int DIVIDER = Color.parseColor("#E6DFE1");

    /** All 20 reading themes from Reference 09-12-08: {Label, BgHex, TextHex, isDay("1"/"0")} */
    public static final String[][] READING_THEMES = new String[][]{
            {"LIGHT", "#FFFFFF", "#2A2728", "1"},
            {"PAPER", "#FBF7F0", "#2F2A26", "1"},
            {"SEPIA", "#F4ECD8", "#433422", "1"},
            {"DARK", "#18181A", "#E6E1E2", "0"},
            {"AMOLED", "#000000", "#EAEAEA", "0"},
            {"SAGE", "#E6EFE9", "#24352B", "1"},
            {"OCEAN", "#E4EEF5", "#1F3342", "1"},
            {"ROSE", "#F7E9EC", "#3D2429", "1"},
            {"LAVENDER", "#EFEBF7", "#2F2640", "1"},
            {"MINT", "#E4F5EE", "#1F3B30", "1"},
            {"PEACH", "#FAEDE4", "#422C1F", "1"},
            {"SKY", "#E6F2FA", "#1E3445", "1"},
            {"BLUSH", "#F9EAEF", "#42252F", "1"},
            {"HONEY", "#F9F2DF", "#42371E", "1"},
            {"CLOUD", "#F1F3F6", "#2B3038", "1"},
            {"MIDNIGHT", "#141B29", "#DCE4F2", "0"},
            {"FOREST", "#16241C", "#D8E8DF", "0"},
            {"ESPRESSO", "#211A17", "#EAE0DB", "0"},
            {"PLUM", "#221724", "#EADCEB", "0"},
            {"SLATES", "#1D2228", "#DFE4EA", "0"}
    };

    private EditorialReaderSheets() {
    }

    public static void showReaderSettingsSheet(final Activity activity,
                                               final DocumentController dc,
                                               final int initialTab,
                                               final Runnable onRefreshDoc) {
        if (activity == null || activity.isFinishing()) {
            return;
        }

        final Dialog sheet = new Dialog(activity);
        sheet.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(CREAM);
        float r = Dips.dpToPx(26);
        sheetBg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        root.setBackground(sheetBg);
        root.setPadding(0, Dips.dpToPx(12), 0, Dips.dpToPx(16));

        // Drag pill
        View handle = new View(activity);
        GradientDrawable hBg = new GradientDrawable();
        hBg.setColor(Color.parseColor("#D6CFD1"));
        hBg.setCornerRadius(Dips.dpToPx(3));
        handle.setBackground(hBg);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(Dips.dpToPx(40), Dips.dpToPx(4));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.bottomMargin = Dips.dpToPx(12);
        root.addView(handle, hLp);

        // Title "Reader Settings" + Close X
        LinearLayout titleRow = new LinearLayout(activity);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.setPadding(Dips.dpToPx(22), 0, Dips.dpToPx(16), Dips.dpToPx(12));

        TextView title = new TextView(activity);
        title.setText(R.string.editorial_reader_settings);
        title.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        title.setTextSize(20);
        title.setTextColor(INK);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView closeSheetBtn = new ImageView(activity);
        closeSheetBtn.setImageResource(R.drawable.ic_editorial_close);
        closeSheetBtn.setContentDescription("Close settings");
        TintUtil.setTintImageNoAlpha(closeSheetBtn, INK_SUB);
        int cp = Dips.dpToPx(6);
        closeSheetBtn.setPadding(cp, cp, cp, cp);
        closeSheetBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                sheet.dismiss();
            }
        });
        titleRow.addView(closeSheetBtn, new LinearLayout.LayoutParams(Dips.dpToPx(32), Dips.dpToPx(32)));
        root.addView(titleRow);

        // 3 Tabs: Display | Audio | Controls with rose underline
        LinearLayout tabStrip = new LinearLayout(activity);
        tabStrip.setOrientation(LinearLayout.HORIZONTAL);
        tabStrip.setPadding(Dips.dpToPx(14), 0, Dips.dpToPx(14), 0);

        String[] tabNames = new String[]{
                activity.getString(R.string.editorial_tab_display),
                activity.getString(R.string.editorial_tab_audio),
                activity.getString(R.string.editorial_tab_controls)
        };
        final TextView[] tabLabels = new TextView[3];
        final View[] tabIndicators = new View[3];

        for (int i = 0; i < 3; i++) {
            LinearLayout tabCol = new LinearLayout(activity);
            tabCol.setOrientation(LinearLayout.VERTICAL);
            tabCol.setGravity(Gravity.CENTER);

            TextView tv = new TextView(activity);
            tv.setText(tabNames[i]);
            tv.setTypeface(Typeface.SERIF, Typeface.NORMAL);
            tv.setTextSize(15.5f);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(0, Dips.dpToPx(8), 0, Dips.dpToPx(10));
            tabLabels[i] = tv;
            tabCol.addView(tv);

            View ind = new View(activity);
            tabIndicators[i] = ind;
            tabCol.addView(ind, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Dips.dpToPx(3)));

            tabStrip.addView(tabCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        root.addView(tabStrip);

        View tabDivider = new View(activity);
        tabDivider.setBackgroundColor(DIVIDER);
        root.addView(tabDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Dips.DP_1));

        // Tab content deck
        final ScrollView contentScroll = new ScrollView(activity);
        contentScroll.setVerticalScrollBarEnabled(false);
        final FrameLayout deck = new FrameLayout(activity);

        final View displayPane = buildDisplayTab(activity, dc, sheet, onRefreshDoc);
        final View audioPane = buildAudioTab(activity, dc, sheet);
        final View controlsPane = buildControlsTab(activity, dc, onRefreshDoc);

        deck.addView(displayPane);
        deck.addView(audioPane);
        deck.addView(controlsPane);
        contentScroll.addView(deck);
        root.addView(contentScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (Dips.screenHeight() * 0.62f)));

        final int[] currentTab = new int[]{Math.max(0, Math.min(2, initialTab))};
        final Runnable updateTabs = new Runnable() {
            @Override public void run() {
                for (int i = 0; i < 3; i++) {
                    boolean active = (i == currentTab[0]);
                    tabLabels[i].setTextColor(active ? ROSE : INK_SUB);
                    tabLabels[i].setTypeface(Typeface.SERIF, active ? Typeface.BOLD : Typeface.NORMAL);
                    tabIndicators[i].setBackgroundColor(active ? ROSE : Color.TRANSPARENT);
                }
                displayPane.setVisibility(currentTab[0] == 0 ? View.VISIBLE : View.GONE);
                audioPane.setVisibility(currentTab[0] == 1 ? View.VISIBLE : View.GONE);
                controlsPane.setVisibility(currentTab[0] == 2 ? View.VISIBLE : View.GONE);
                contentScroll.scrollTo(0, 0);
            }
        };
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            ((View) tabLabels[i].getParent()).setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    currentTab[0] = idx;
                    updateTabs.run();
                }
            });
        }
        updateTabs.run();

        sheet.setContentView(root);
        styleBottomSheetWindow(sheet, 0.78f);
        sheet.show();
    }

    // =============================================================================================
    // TAB 1: DISPLAY (Screenshot 09-12-08) — 3-col grid of all 20 reading themes + Typography
    // =============================================================================================
    private static View buildDisplayTab(final Activity activity,
                                        final DocumentController dc,
                                        final Dialog sheet,
                                        final Runnable onRefreshDoc) {
        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(Dips.dpToPx(20), Dips.dpToPx(16), Dips.dpToPx(20), Dips.dpToPx(24));

        addSectionHeader(activity, col, "READING THEME");

        final List<LinearLayout> cards = new ArrayList<LinearLayout>();
        final int currentBg = AppState.get().isDayNotInvert ? AppState.get().colorDayBg : AppState.get().colorNigthBg;

        LinearLayout currentRow = null;
        for (int i = 0; i < READING_THEMES.length; i++) {
            if (i % 3 == 0) {
                currentRow = new LinearLayout(activity);
                currentRow.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.bottomMargin = Dips.dpToPx(10);
                col.addView(currentRow, rlp);
            }
            final String[] th = READING_THEMES[i];
            final int bgCol = Color.parseColor(th[1]);
            final int fgCol = Color.parseColor(th[2]);
            final boolean isDay = "1".equals(th[3]);
            boolean selected = (bgCol == currentBg);

            final LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER);
            card.setPadding(Dips.dpToPx(6), Dips.dpToPx(12), Dips.dpToPx(6), Dips.dpToPx(12));
            styleThemeCard(card, bgCol, selected);
            cards.add(card);

            TextView aa = new TextView(activity);
            aa.setText("Aa");
            aa.setTypeface(Typeface.SERIF, Typeface.NORMAL);
            aa.setTextSize(19);
            aa.setTextColor(fgCol);
            aa.setGravity(Gravity.CENTER);
            card.addView(aa);

            TextView name = new TextView(activity);
            name.setText(th[0]);
            name.setTypeface(Typeface.SERIF, Typeface.NORMAL);
            name.setTextSize(10.5f);
            name.setLetterSpacing(0.05f);
            name.setTextColor(fgCol);
            name.setAlpha(0.82f);
            name.setPadding(0, Dips.dpToPx(4), 0, 0);
            card.addView(name);

            final int cardIdx = i;
            card.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    AppState.get().isDayNotInvert = isDay;
                    if (isDay) {
                        AppState.get().isUseBGImageDay = false;
                        AppState.get().colorDayBg = bgCol;
                        AppState.get().colorDayText = fgCol;
                    } else {
                        AppState.get().isUseBGImageNight = false;
                        AppState.get().colorNigthBg = bgCol;
                        AppState.get().colorNigthText = fgCol;
                    }
                    AppState.get().save(activity);
                    IMG.clearMemoryCache();
                    IMG.clearDiscCache();
                    for (int k = 0; k < cards.size(); k++) {
                        styleThemeCard(cards.get(k), Color.parseColor(READING_THEMES[k][1]), k == cardIdx);
                    }
                    if (onRefreshDoc != null) {
                        onRefreshDoc.run();
                    } else if (dc != null) {
                        dc.restartActivity();
                    }
                }
            });

            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, Dips.dpToPx(74), 1f);
            if (i % 3 != 2) clp.rightMargin = Dips.dpToPx(10);
            currentRow.addView(card, clp);
        }
        // Pad final row if 20 % 3 != 0 (20 = 6*3 + 2 -> add 1 invisible spacer)
        if (currentRow != null && READING_THEMES.length % 3 != 0) {
            int rem = 3 - (READING_THEMES.length % 3);
            for (int s = 0; s < rem; s++) {
                View sp = new View(activity);
                currentRow.addView(sp, new LinearLayout.LayoutParams(0, Dips.dpToPx(74), 1f));
            }
        }

        // Typography controls: Font Size & Page Margins
        addSectionHeader(activity, col, "TYPOGRAPHY & LAYOUT");

        LinearLayout fontRow = new LinearLayout(activity);
        fontRow.setOrientation(LinearLayout.HORIZONTAL);
        fontRow.setGravity(Gravity.CENTER_VERTICAL);
        fontRow.setPadding(0, Dips.dpToPx(6), 0, Dips.dpToPx(10));

        TextView fontLbl = new TextView(activity);
        fontLbl.setText(R.string.font_size);
        fontLbl.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        fontLbl.setTextSize(15.5f);
        fontLbl.setTextColor(INK);
        fontRow.addView(fontLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView minusBtn = createOutlinePillButton(activity, "A−");
        final TextView fontVal = new TextView(activity);
        fontVal.setText(BookCSS.get().fontSizeSp + " pt");
        fontVal.setTypeface(Typeface.SERIF, Typeface.BOLD);
        fontVal.setTextSize(14.5f);
        fontVal.setTextColor(INK);
        fontVal.setPadding(Dips.dpToPx(14), 0, Dips.dpToPx(14), 0);
        TextView plusBtn = createOutlinePillButton(activity, "A+");

        minusBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                BookCSS.get().fontSizeSp = Math.max(10, BookCSS.get().fontSizeSp - 2);
                fontVal.setText(BookCSS.get().fontSizeSp + " pt");
                if (onRefreshDoc != null) onRefreshDoc.run();
            }
        });
        plusBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                BookCSS.get().fontSizeSp = Math.min(60, BookCSS.get().fontSizeSp + 2);
                fontVal.setText(BookCSS.get().fontSizeSp + " pt");
                if (onRefreshDoc != null) onRefreshDoc.run();
            }
        });
        fontRow.addView(minusBtn);
        fontRow.addView(fontVal);
        fontRow.addView(plusBtn);
        col.addView(fontRow);

        return col;
    }

    private static void styleThemeCard(LinearLayout card, int bgCol, boolean selected) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgCol);
        gd.setCornerRadius(Dips.dpToPx(14));
        gd.setStroke(Dips.dpToPx(selected ? 3 : 1), selected ? ROSE : Color.parseColor("#DED7D9"));
        card.setBackground(gd);
    }

    // =============================================================================================
    // TAB 2: AUDIO (Screenshot 09-12-12) — Profiles, Speed, Pitch, Engine, Language, Voice
    // =============================================================================================
    private static View buildAudioTab(final Activity activity,
                                      final DocumentController dc,
                                      final Dialog parentSheet) {
        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(Dips.dpToPx(20), Dips.dpToPx(16), Dips.dpToPx(20), Dips.dpToPx(24));

        addSectionHeader(activity, col, activity.getString(R.string.editorial_voice_settings_book));

        // Profile chips: [✓ Default] [+ New]
        HorizontalScrollView profScroll = new HorizontalScrollView(activity);
        profScroll.setHorizontalScrollBarEnabled(false);
        final LinearLayout profRow = new LinearLayout(activity);
        profRow.setOrientation(LinearLayout.HORIZONTAL);
        profRow.setPadding(0, Dips.dpToPx(4), 0, Dips.dpToPx(14));

        final Runnable[] renderProfiles = new Runnable[1];
        renderProfiles[0] = new Runnable() {
            @Override public void run() {
                profRow.removeAllViews();
                String raw = TxtUtils.isEmpty(AppState.get().ttsCustomProfiles) ? "Default" : AppState.get().ttsCustomProfiles;
                for (final String pName : raw.split(",")) {
                    final String trimmed = pName.trim();
                    if (trimmed.isEmpty()) continue;
                    boolean active = trimmed.equals(AppState.get().ttsActiveProfileName);
                    TextView chip = new TextView(activity);
                    chip.setText((active ? "✓  " : "") + trimmed);
                    chip.setTypeface(Typeface.SERIF, active ? Typeface.BOLD : Typeface.NORMAL);
                    chip.setTextSize(13.5f);
                    chip.setTextColor(active ? Color.WHITE : INK);
                    chip.setPadding(Dips.dpToPx(16), Dips.dpToPx(8), Dips.dpToPx(16), Dips.dpToPx(8));
                    GradientDrawable bg = new GradientDrawable();
                    bg.setColor(active ? ROSE : Color.WHITE);
                    bg.setCornerRadius(Dips.dpToPx(20));
                    if (!active) bg.setStroke(Dips.dpToPx(1), DIVIDER);
                    chip.setBackground(bg);
                    chip.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            AppState.get().ttsActiveProfileName = trimmed;
                            AppState.get().save(activity);
                            renderProfiles[0].run();
                        }
                    });
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp.rightMargin = Dips.dpToPx(10);
                    profRow.addView(chip, lp);
                }

                TextView newChip = new TextView(activity);
                newChip.setText("+  New");
                newChip.setTypeface(Typeface.SERIF, Typeface.NORMAL);
                newChip.setTextSize(13.5f);
                newChip.setTextColor(INK);
                newChip.setPadding(Dips.dpToPx(16), Dips.dpToPx(8), Dips.dpToPx(16), Dips.dpToPx(8));
                GradientDrawable nBg = new GradientDrawable();
                nBg.setColor(Color.TRANSPARENT);
                nBg.setCornerRadius(Dips.dpToPx(20));
                nBg.setStroke(Dips.dpToPx(1), Color.parseColor("#CFC7C9"));
                newChip.setBackground(nBg);
                newChip.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        final EditText input = new EditText(activity);
                        input.setHint("Profile name");
                        new AlertDialog.Builder(activity)
                                .setTitle("New Voice Profile")
                                .setView(input)
                                .setPositiveButton(R.string.add, new DialogInterface.OnClickListener() {
                                    @Override public void onClick(DialogInterface d, int w) {
                                        String n = input.getText().toString().trim().replace(",", "");
                                        if (!n.isEmpty()) {
                                            AppState.get().ttsCustomProfiles += "," + n;
                                            AppState.get().ttsActiveProfileName = n;
                                            AppState.get().save(activity);
                                            renderProfiles[0].run();
                                        }
                                    }
                                })
                                .setNegativeButton(R.string.cancel, null)
                                .show();
                    }
                });
                profRow.addView(newChip);
            }
        };
        renderProfiles[0].run();
        profScroll.addView(profRow);
        col.addView(profScroll);

        // Speed slider (0.5x .. 2.5x)
        final TextView speedVal = new TextView(activity);
        speedVal.setText(String.format(Locale.US, "%.1fx", AppState.get().ttsSpeed));
        addRoseSliderRow(activity, col, "Speed", speedVal, 5, 25, Math.round(AppState.get().ttsSpeed * 10f),
                new SeekBar.OnSeekBarChangeListener() {
                    @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                        float sp = Math.max(5, p) / 10f;
                        speedVal.setText(String.format(Locale.US, "%.1fx", sp));
                        if (fromUser) {
                            AppState.get().ttsSpeed = sp;
                            if (TTSEngine.get().getTTS() != null) {
                                TTSEngine.get().getTTS().setSpeechRate(sp);
                            }
                        }
                    }
                    @Override public void onStartTrackingTouch(SeekBar sb) {}
                    @Override public void onStopTrackingTouch(SeekBar sb) {
                        AppState.get().save(activity);
                    }
                });

        // Pitch slider (0.5x .. 2.0x)
        final TextView pitchVal = new TextView(activity);
        pitchVal.setText(String.format(Locale.US, "%.1fx", AppState.get().ttsPitch));
        addRoseSliderRow(activity, col, "Pitch", pitchVal, 5, 20, Math.round(AppState.get().ttsPitch * 10f),
                new SeekBar.OnSeekBarChangeListener() {
                    @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                        float pt = Math.max(5, p) / 10f;
                        pitchVal.setText(String.format(Locale.US, "%.1fx", pt));
                        if (fromUser) {
                            AppState.get().ttsPitch = pt;
                            TTSEngine.get().applyVoiceSettings();
                        }
                    }
                    @Override public void onStartTrackingTouch(SeekBar sb) {}
                    @Override public void onStopTrackingTouch(SeekBar sb) {
                        AppState.get().save(activity);
                    }
                });

        // Engine row (Smart AI Narrator + Edge Neural Online <-> Local Offline; AI model routing is fully automatic under the hood)
        final boolean ru = com.foobnix.tts.GemmaVoicePersona.isRussianLocale(activity);
        final TextView engineSub = new TextView(activity);
        final TextView langSub = new TextView(activity);
        final TextView voiceSub = new TextView(activity);
        final TextView bgMusicSub = new TextView(activity);
        final Runnable refreshBgMusicLabel = new Runnable() {
            @Override public void run() {
                bgMusicSub.setText(com.foobnix.tts.NarratorMusicCatalog.getModeDisplayLabel(activity));
            }
        };
        final Runnable refreshVoiceLabels = new Runnable() {
            @Override public void run() {
                engineSub.setText(AppState.get().ttsUseEdgeAi
                        ? (ru ? "Умный ИИ + Edge Neural (Онлайн)" : "Smart AI + Edge Neural Speech (Online)")
                        : (ru ? "Локальный синтезатор устройства (Офлайн)" : "Local Device Speech Synthesizer (Offline)"));
                langSub.setText(AppState.get().ttsUseEdgeAi
                        ? (ru ? "Авто (определяется ИИ по языку книги)" : "Auto (matched by Smart AI to book language)")
                        : Locale.getDefault().getDisplayLanguage());
                voiceSub.setText(VoiceSelectorDialog.getActivePersonaLabel(activity));
                refreshBgMusicLabel.run();
            }
        };
        refreshVoiceLabels.run();

        final Runnable restartTtsIfPlaying = new Runnable() {
            @Override public void run() {
                com.foobnix.tts.TTSService.clearEdgeResumeStateStatic();
                if (com.foobnix.tts.TTSEngine.get().isPlaying() && dc != null) {
                    com.foobnix.tts.TTSEngine.get().stop();
                    com.foobnix.tts.TTSService.playPause(activity, dc);
                }
            }
        };

        addSelectorRow(activity, col, ru ? "Голосовой движок" : "Engine", engineSub, new View.OnClickListener() {
            @Override public void onClick(View v) {
                String[] items = new String[]{
                        ru ? "✦ Умный ИИ + Edge Neural (Онлайн)"
                                : "✦ Smart AI + Edge Neural (Online)",
                        ru ? "Локальный синтезатор устройства (Офлайн)"
                                : "Local Device Speech Synthesizer (Offline)"
                };
                int checkedIdx = AppState.get().ttsUseEdgeAi ? 0 : 1;
                new AlertDialog.Builder(activity)
                        .setTitle(ru ? "Голосовой движок" : "TTS Engine")
                        .setSingleChoiceItems(items, checkedIdx,
                                new DialogInterface.OnClickListener() {
                                    @Override public void onClick(DialogInterface d, int which) {
                                        if (which == 0) {
                                            AppState.get().ttsUseEdgeAi = true;
                                            AppState.get().ttsUseGemma = true;
                                            AppState.get().ttsEdgeVoice = "";
                                            com.foobnix.tts.GemmaPageReader.setActiveProvider(AppState.AI_PROVIDER_AUTO);
                                        } else {
                                            AppState.get().ttsUseEdgeAi = false;
                                        }
                                        AppState.get().save(activity);
                                        refreshVoiceLabels.run();
                                        restartTtsIfPlaying.run();
                                        d.dismiss();
                                    }
                                })
                        .show();
            }
        });

        // Language row -> auto-detected by active AI model per book
        addSelectorRow(activity, col, ru ? "Язык книги" : "Book Language", langSub, new View.OnClickListener() {
            @Override public void onClick(View v) {
                VoiceSelectorDialog.show(activity, dc, refreshVoiceLabels);
            }
        });

        // Voice & AI Persona row -> opens AI Persona Voice Studio
        addSelectorRow(activity, col, ru ? "Голос и образ ИИ" : "Voice & Persona", voiceSub, new View.OnClickListener() {
            @Override public void onClick(View v) {
                VoiceSelectorDialog.show(activity, dc, refreshVoiceLabels);
            }
        });

        addSectionDivider(activity, col);

        // Background Music & Atmospheric Soundscape (AI Scene Director + 16 studio tracks)
        addEditorialToggleRow(activity, col,
                ru ? "Фоновая музыка для чтеца" : "Narrator Background Music",
                ru ? "Умный ИИ-режиссёр сам выбирает фоновую музыку и атмосферу под каждую сцену"
                        : "Smart AI Director dynamically selects ambient music & soundscapes for each scene",
                AppState.get().ttsBgMusicEnabled,
                new ResultResponse<Boolean>() {
                    @Override public boolean onResultRecive(Boolean checked) {
                        AppState.get().ttsBgMusicEnabled = checked;
                        AppState.get().save(activity);
                        com.foobnix.tts.NarratorMusicCatalog.Player.get().refreshFromSettings();
                        refreshBgMusicLabel.run();
                        return false;
                    }
                });

        addSelectorRow(activity, col,
                ru ? "Подборка фонового аудио" : "Atmosphere & Track Mode",
                bgMusicSub,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        final List<com.foobnix.tts.NarratorMusicCatalog.Track> tracks =
                                com.foobnix.tts.NarratorMusicCatalog.getCatalog();
                        final String[] labels = new String[tracks.size() + 3];
                        final String[] ids = new String[tracks.size() + 3];
                        String curBrand = com.foobnix.tts.GemmaPageReader.getActiveModelBrandName();
                        labels[0] = ru
                                ? ("✦ Авто — режиссура " + curBrand + " по сценам книги")
                                : ("✦ Auto — " + curBrand + " Scene-by-Scene Director");
                        ids[0] = com.foobnix.tts.NarratorMusicCatalog.MODE_AUTO;
                        labels[1] = ru ? "Без музыки (тишина)" : "Off (Pure Silence)";
                        ids[1] = com.foobnix.tts.NarratorMusicCatalog.MODE_OFF;
                        labels[2] = ru ? "♪ Мой MP3-файл с телефона…" : "♪ My MP3 file from this phone…";
                        ids[2] = com.foobnix.tts.NarratorMusicCatalog.TRACK_MY_FILE;
                        int checkedIdx = 0;
                        String curMode = AppState.get().ttsBgMusicEnabled
                                ? AppState.get().ttsBgMusicMode
                                : com.foobnix.tts.NarratorMusicCatalog.MODE_OFF;
                        if (com.foobnix.tts.NarratorMusicCatalog.MODE_OFF.equalsIgnoreCase(curMode)) {
                            checkedIdx = 1;
                        }
                        if (com.foobnix.tts.NarratorMusicCatalog.TRACK_MY_FILE.equalsIgnoreCase(curMode)) {
                            checkedIdx = 2;
                        }
                        for (int i = 0; i < tracks.size(); i++) {
                            com.foobnix.tts.NarratorMusicCatalog.Track tr = tracks.get(i);
                            labels[i + 3] = tr.getTitle(ru) + "  ·  " + tr.artist;
                            ids[i + 3] = tr.id;
                            if (tr.id.equalsIgnoreCase(curMode)) {
                                checkedIdx = i + 3;
                            }
                        }
                        new AlertDialog.Builder(activity)
                                .setTitle(ru ? "Фоновое аудио для нарратора" : "Narrator Background Audio")
                                .setSingleChoiceItems(labels, checkedIdx, new DialogInterface.OnClickListener() {
                                    @Override public void onClick(DialogInterface d, int which) {
                                        String chosen = ids[which];
                                        if (com.foobnix.tts.NarratorMusicCatalog.TRACK_MY_FILE.equals(chosen)) {
                                            // Pick an MP3 from the phone -> it becomes the background
                                            // music track (looped & ducked under narration, volume =
                                            // the "Громкость фона" slider below).
                                            d.dismiss();
                                            com.foobnix.pdf.info.widget.ChooserDialogFragment
                                                    .chooseFileorFolder((androidx.fragment.app.FragmentActivity) dc.getActivity(),
                                                            activity.getString(R.string.open_file))
                                                    .setOnSelectListener(new com.foobnix.android.utils.ResultResponse2<String, Dialog>() {
                                                        @Override
                                                        public boolean onResultRecive(String result1, Dialog result2) {
                                                            if (com.foobnix.pdf.info.ExtUtils.isAudioContent(result1)
                                                                    && new java.io.File(result1).isFile()) {
                                                                AppState.get().ttsBgMusicFile = result1;
                                                                AppState.get().ttsBgMusicEnabled = true;
                                                                AppState.get().ttsBgMusicMode = com.foobnix.tts.NarratorMusicCatalog.TRACK_MY_FILE;
                                                                AppState.get().save(activity);
                                                                com.foobnix.tts.NarratorMusicCatalog.Player.get().previewTrack(
                                                                        com.foobnix.tts.NarratorMusicCatalog.TRACK_MY_FILE);
                                                                refreshBgMusicLabel.run();
                                                            } else {
                                                                android.widget.Toast.makeText(activity,
                                                                        R.string.incorrect_value,
                                                                        android.widget.Toast.LENGTH_SHORT).show();
                                                            }
                                                            result2.dismiss();
                                                            return false;
                                                        }
                                                    });
                                            return;
                                        }
                                        if (com.foobnix.tts.NarratorMusicCatalog.MODE_OFF.equals(chosen)) {
                                            AppState.get().ttsBgMusicEnabled = false;
                                            AppState.get().ttsBgMusicMode = com.foobnix.tts.NarratorMusicCatalog.MODE_AUTO;
                                            com.foobnix.tts.NarratorMusicCatalog.Player.get().onNarrationStopped();
                                        } else {
                                            AppState.get().ttsBgMusicEnabled = true;
                                            AppState.get().ttsBgMusicMode = chosen;
                                            if (!com.foobnix.tts.NarratorMusicCatalog.MODE_AUTO.equals(chosen)) {
                                                com.foobnix.tts.NarratorMusicCatalog.Player.get().previewTrack(chosen);
                                            } else {
                                                com.foobnix.tts.NarratorMusicCatalog.Player.get().refreshFromSettings();
                                            }
                                        }
                                        AppState.get().save(activity);
                                        refreshBgMusicLabel.run();
                                    }
                                })
                                .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                                    @Override public void onClick(DialogInterface d, int which) {
                                        if (!TTSEngine.get().isPlaying()) {
                                            com.foobnix.tts.NarratorMusicCatalog.Player.get().onNarrationPaused();
                                        } else {
                                            com.foobnix.tts.NarratorMusicCatalog.Player.get().refreshFromSettings();
                                        }
                                    }
                                })
                                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                                    @Override public void onCancel(DialogInterface d) {
                                        if (!TTSEngine.get().isPlaying()) {
                                            com.foobnix.tts.NarratorMusicCatalog.Player.get().onNarrationPaused();
                                        }
                                    }
                                })
                                .show();
                    }
                });

        final TextView bgVolVal = new TextView(activity);
        bgVolVal.setText(Math.round(AppState.get().ttsBgMusicVolume * 100f) + "%");
        addRoseSliderRow(activity, col,
                ru ? "Громкость фона" : "Music Balance",
                bgVolVal, 5, 100, Math.round(AppState.get().ttsBgMusicVolume * 100f),
                new SeekBar.OnSeekBarChangeListener() {
                    @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                        int clamped = Math.max(5, Math.min(100, p));
                        bgVolVal.setText(clamped + "%");
                        if (fromUser) {
                            AppState.get().ttsBgMusicVolume = clamped / 100f;
                            com.foobnix.tts.NarratorMusicCatalog.Player.get().refreshFromSettings();
                        }
                    }
                    @Override public void onStartTrackingTouch(SeekBar sb) {}
                    @Override public void onStopTrackingTouch(SeekBar sb) {
                        AppState.get().save(activity);
                    }
                });

        addSectionDivider(activity, col);

        // Live Talk Microphone Silence Window (Dynamic Auto 5-10s / 8s / 12s / Manual Infinite / 4s)
        LinearLayout micTimeoutRow = new LinearLayout(activity);
        micTimeoutRow.setOrientation(LinearLayout.HORIZONTAL);
        micTimeoutRow.setGravity(Gravity.CENTER_VERTICAL);
        micTimeoutRow.setPadding(Dips.dpToPx(14), Dips.dpToPx(11), Dips.dpToPx(14), Dips.dpToPx(11));
        GradientDrawable micTimeoutBg = new GradientDrawable();
        micTimeoutBg.setColor(Color.WHITE);
        micTimeoutBg.setCornerRadius(Dips.dpToPx(12));
        micTimeoutBg.setStroke(Dips.dpToPx(1), DIVIDER);
        micTimeoutRow.setBackground(micTimeoutBg);

        LinearLayout micTimeoutTextCol = new LinearLayout(activity);
        micTimeoutTextCol.setOrientation(LinearLayout.VERTICAL);
        TextView micTimeoutTitle = new TextView(activity);
        micTimeoutTitle.setText(ru ? "Ожидание речи (живой микрофон)" : "Live Mic Silence Window");
        micTimeoutTitle.setTypeface(Typeface.SERIF, Typeface.BOLD);
        micTimeoutTitle.setTextSize(13.5f);
        micTimeoutTitle.setTextColor(INK);
        micTimeoutTextCol.addView(micTimeoutTitle);

        final TextView micTimeoutDesc = new TextView(activity);
        micTimeoutDesc.setText(com.foobnix.tts.SmartTurnDetector.formatSilenceTimeoutDescription(
                AppState.get().ttsLiveSilenceTimeoutSec, ru));
        micTimeoutDesc.setTextSize(11.5f);
        micTimeoutDesc.setTextColor(INK_SUB);
        micTimeoutTextCol.addView(micTimeoutDesc);
        micTimeoutRow.addView(micTimeoutTextCol,
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView micTimeoutPill = new TextView(activity);
        micTimeoutPill.setText(com.foobnix.tts.SmartTurnDetector.formatSilenceTimeoutBadge(
                AppState.get().ttsLiveSilenceTimeoutSec, ru));
        micTimeoutPill.setTypeface(Typeface.SERIF, Typeface.BOLD);
        micTimeoutPill.setTextSize(12f);
        micTimeoutPill.setTextColor(ROSE);
        micTimeoutPill.setPadding(Dips.dpToPx(10), Dips.dpToPx(5), Dips.dpToPx(10), Dips.dpToPx(5));
        GradientDrawable micPillBg = new GradientDrawable();
        micPillBg.setColor(Color.parseColor("#F5EAEB"));
        micPillBg.setCornerRadius(Dips.dpToPx(10));
        micTimeoutPill.setBackground(micPillBg);
        micTimeoutRow.addView(micTimeoutPill);

        micTimeoutRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int nextMode = com.foobnix.tts.GemmaLiveTalkController.get().cycleSilenceTimeoutAndRefresh();
                AppState.get().save(activity);
                micTimeoutPill.setText(com.foobnix.tts.SmartTurnDetector.formatSilenceTimeoutBadge(nextMode, ru));
                micTimeoutDesc.setText(com.foobnix.tts.SmartTurnDetector.formatSilenceTimeoutDescription(nextMode, ru));
            }
        });
        LinearLayout.LayoutParams micRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        micRowLp.bottomMargin = Dips.dpToPx(10);
        col.addView(micTimeoutRow, micRowLp);

        // Download / Export Book as MP3 Audiobook (All pages or Page range, parallel batch synthesis)
        TextView exportMp3Btn = new TextView(activity);
        exportMp3Btn.setId(R.id.ttsExportMp3AudioTabBtn);
        exportMp3Btn.setText(ru ? "⬇ Скачать аудиокнигу (MP3)" : "⬇ Download Audiobook (MP3)");
        exportMp3Btn.setTypeface(Typeface.SERIF, Typeface.BOLD);
        exportMp3Btn.setTextSize(14.5f);
        exportMp3Btn.setTextColor(Color.WHITE);
        exportMp3Btn.setGravity(Gravity.CENTER);
        exportMp3Btn.setPadding(Dips.dpToPx(18), Dips.dpToPx(12), Dips.dpToPx(18), Dips.dpToPx(12));
        GradientDrawable expBg = new GradientDrawable();
        expBg.setColor(ROSE);
        expBg.setCornerRadius(Dips.dpToPx(14));
        exportMp3Btn.setBackground(expBg);
        LinearLayout.LayoutParams expLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        expLp.topMargin = Dips.dpToPx(6);
        exportMp3Btn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (parentSheet != null) {
                    parentSheet.dismiss();
                }
                Mp3ExportDialog.showForReader(activity, dc);
            }
        });
        col.addView(exportMp3Btn, expLp);

        // Clear AI & TTS disk cache action
        TextView clearCacheBtn = new TextView(activity);
        clearCacheBtn.setText(R.string.tts_clear_page_cache);
        clearCacheBtn.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        clearCacheBtn.setTextColor(ROSE);
        clearCacheBtn.setTextSize(14f);
        clearCacheBtn.setPadding(0, Dips.dpToPx(18), 0, Dips.dpToPx(6));
        clearCacheBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                GemmaPageReader.clearCache();
                TtsPageDiskCache.clearAll();
                Toast.makeText(activity, R.string.tts_page_cache_cleared, Toast.LENGTH_SHORT).show();
            }
        });
        col.addView(clearCacheBtn);

        return col;
    }

    // =============================================================================================
    // TAB 3: CONTROLS (Screenshot 09-12-16) — Custom Editorial Pill Switches
    // =============================================================================================
    private static View buildControlsTab(final Activity activity,
                                         final DocumentController dc,
                                         final Runnable onRefreshDoc) {
        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(Dips.dpToPx(20), Dips.dpToPx(16), Dips.dpToPx(20), Dips.dpToPx(24));

        // Sleep Timer row
        final TextView sleepSub = new TextView(activity);
        sleepSub.setText(AppState.get().ttsTimer >= 240 ? "Off" : (AppState.get().ttsTimer + " min"));
        addSelectorRow(activity, col, "Sleep Timer", sleepSub, new View.OnClickListener() {
            @Override public void onClick(View v) {
                final int[] mins = new int[]{240, 15, 30, 45, 60};
                final String[] names = new String[]{"Off", "15 minutes", "30 minutes", "45 minutes", "60 minutes"};
                new AlertDialog.Builder(activity)
                        .setTitle("Sleep Timer")
                        .setItems(names, new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                AppState.get().ttsTimer = mins[w];
                                AppState.get().save(activity);
                                sleepSub.setText(mins[w] >= 240 ? "Off" : (mins[w] + " min"));
                            }
                        })
                        .show();
            }
        });

        addSectionDivider(activity, col);

        // Toggle 1: Highlight vs Underline
        addEditorialToggleRow(activity, col,
                "Highlight vs Underline",
                "Highlight spoken sentence and word instead of underlining",
                !AppState.get().ttsUnderlineOnly,
                new ResultResponse<Boolean>() {
                    @Override public boolean onResultRecive(Boolean checked) {
                        AppState.get().ttsUnderlineOnly = !checked;
                        AppState.get().save(activity);
                        return false;
                    }
                });

        // Toggle 2: Lock progress bar
        addEditorialToggleRow(activity, col,
                "Lock progress bar",
                "Prevent accidental scrubbing on the bottom progress slider",
                AppState.get().ttsLockProgressBar,
                new ResultResponse<Boolean>() {
                    @Override public boolean onResultRecive(Boolean checked) {
                        AppState.get().ttsLockProgressBar = checked;
                        AppState.get().save(activity);
                        return false;
                    }
                });

        // Toggle 3: Auto-fullscreen
        addEditorialToggleRow(activity, col,
                "Auto-fullscreen",
                "Hide reader chrome automatically when playback starts",
                AppState.get().ttsAutoFullscreen,
                new ResultResponse<Boolean>() {
                    @Override public boolean onResultRecive(Boolean checked) {
                        AppState.get().ttsAutoFullscreen = checked;
                        AppState.get().fullScreenMode = checked ? AppState.FULL_SCREEN_FULLSCREEN : AppState.FULL_SCREEN_NORMAL;
                        DocumentController.chooseFullScreen(activity, AppState.get().fullScreenMode);
                        AppState.get().save(activity);
                        return false;
                    }
                });

        // Toggle 4: Skip PDF headers/footers
        addEditorialToggleRow(activity, col,
                "Skip PDF headers/footers",
                "Omit running headers, footers, and page numbers during TTS",
                AppState.get().ttsSkipPdfHeaders,
                new ResultResponse<Boolean>() {
                    @Override public boolean onResultRecive(Boolean checked) {
                        AppState.get().ttsSkipPdfHeaders = checked;
                        AppState.get().save(activity);
                        return false;
                    }
                });

        return col;
    }

    // =============================================================================================
    // MODAL 2: SEARCH BOOK (Screenshot 09-12-30) — Dusty-Rose Header + Cream Body
    // =============================================================================================
    public static void showSearchBookModal(final Activity activity, final DocumentController dc) {
        if (activity == null || dc == null || activity.isFinishing()) return;

        final Dialog dlg = new Dialog(activity);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = createRoseModalShell(activity, activity.getString(R.string.editorial_search_book_title), dlg);

        // Search input row inside body
        LinearLayout searchBox = new LinearLayout(activity);
        searchBox.setOrientation(LinearLayout.HORIZONTAL);
        searchBox.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable sBg = new GradientDrawable();
        sBg.setColor(Color.WHITE);
        sBg.setCornerRadius(Dips.dpToPx(14));
        sBg.setStroke(Dips.dpToPx(1), DIVIDER);
        searchBox.setBackground(sBg);
        searchBox.setPadding(Dips.dpToPx(14), Dips.dpToPx(6), Dips.dpToPx(10), Dips.dpToPx(6));

        ImageView sIcon = new ImageView(activity);
        sIcon.setImageResource(R.drawable.glyphicons_28_search);
        TintUtil.setTintImageNoAlpha(sIcon, INK_SUB);
        searchBox.addView(sIcon, new LinearLayout.LayoutParams(Dips.dpToPx(18), Dips.dpToPx(18)));

        final EditText input = new EditText(activity);
        input.setHint(R.string.editorial_search_book_hint);
        input.setHintTextColor(Color.parseColor("#9A9294"));
        input.setTextColor(INK);
        input.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        input.setTextSize(15.5f);
        input.setSingleLine(true);
        input.setBackgroundColor(Color.TRANSPARENT);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        input.setPadding(Dips.dpToPx(10), Dips.dpToPx(6), Dips.dpToPx(6), Dips.dpToPx(6));
        searchBox.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView goBtn = new TextView(activity);
        goBtn.setText(R.string.search);
        goBtn.setTypeface(Typeface.SERIF, Typeface.BOLD);
        goBtn.setTextSize(13.5f);
        goBtn.setTextColor(ROSE);
        goBtn.setPadding(Dips.dpToPx(10), Dips.dpToPx(6), Dips.dpToPx(8), Dips.dpToPx(6));
        searchBox.addView(goBtn);

        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.setMargins(Dips.dpToPx(18), Dips.dpToPx(16), Dips.dpToPx(18), Dips.dpToPx(10));
        card.addView(searchBox, sbLp);

        final TextView statusTv = new TextView(activity);
        statusTv.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        statusTv.setTextColor(INK_SUB);
        statusTv.setTextSize(14f);
        statusTv.setGravity(Gravity.CENTER);
        statusTv.setText("Enter a word or phrase to search across all pages.");
        statusTv.setPadding(Dips.dpToPx(20), Dips.dpToPx(18), Dips.dpToPx(20), Dips.dpToPx(10));
        card.addView(statusTv);

        final List<Integer> hitPages = new ArrayList<Integer>();
        GridView hitsGrid = new GridView(activity);
        hitsGrid.setNumColumns(4);
        hitsGrid.setHorizontalSpacing(Dips.dpToPx(8));
        hitsGrid.setVerticalSpacing(Dips.dpToPx(8));
        hitsGrid.setPadding(Dips.dpToPx(18), Dips.dpToPx(6), Dips.dpToPx(18), Dips.dpToPx(18));

        final BaseAdapter hitsAdapter = new BaseAdapter() {
            @Override public int getCount() { return hitPages.size(); }
            @Override public Object getItem(int p) { return hitPages.get(p); }
            @Override public long getItemId(int p) { return p; }
            @Override public View getView(int p, View cv, ViewGroup parent) {
                final int page1 = hitPages.get(p) + 1;
                TextView pill = new TextView(activity);
                pill.setText("p. " + page1);
                pill.setTypeface(Typeface.SERIF, Typeface.BOLD);
                pill.setTextSize(13.5f);
                pill.setTextColor(INK);
                pill.setGravity(Gravity.CENTER);
                pill.setPadding(0, Dips.dpToPx(10), 0, Dips.dpToPx(10));
                GradientDrawable pBg = new GradientDrawable();
                pBg.setColor(Color.WHITE);
                pBg.setCornerRadius(Dips.dpToPx(10));
                pBg.setStroke(Dips.dpToPx(1), DIVIDER);
                pill.setBackground(pBg);
                pill.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        dc.onGoToPage(page1);
                        dlg.dismiss();
                    }
                });
                return pill;
            }
        };
        hitsGrid.setAdapter(hitsAdapter);
        card.addView(hitsGrid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Dips.dpToPx(250)));

        final Handler ui = new Handler(Looper.getMainLooper());
        final Runnable runSearch = new Runnable() {
            @Override public void run() {
                String q = input.getText().toString().trim();
                if (q.isEmpty()) return;
                Keyboards.close(input);
                hitPages.clear();
                hitsAdapter.notifyDataSetChanged();
                statusTv.setVisibility(View.VISIBLE);
                statusTv.setText(R.string.searching_please_wait_);
                TempHolder.isSeaching = true;
                dc.doSearch(q, new ResultResponse<Integer>() {
                    @Override public boolean onResultRecive(final Integer pageNumber) {
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (pageNumber >= 0) {
                                    hitPages.add(PageUrl.realToFake(pageNumber));
                                    statusTv.setText(hitPages.size() + " matches found");
                                    hitsAdapter.notifyDataSetChanged();
                                } else if (pageNumber == -1 && hitPages.isEmpty()) {
                                    statusTv.setText(R.string.msg_no_text_found);
                                }
                            }
                        });
                        return false;
                    }
                }, 1, dc.getPageCount());
            }
        };
        goBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { runSearch.run(); }
        });
        EditTextHelper.enableKeyboardSearch(input, runSearch);

        showCenteredModal(dlg, card);
    }

    // =============================================================================================
    // MODAL 3: PAGES THUMBNAIL GRID (Screenshot 09-12-33) — "Per row 1 | 2 | 3"
    // =============================================================================================
    public static void showPagesModal(final Activity activity, final DocumentController dc) {
        if (activity == null || dc == null || activity.isFinishing()) return;

        final Dialog dlg = new Dialog(activity);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = createRoseModalShell(activity, activity.getString(R.string.editorial_pages_title), dlg);

        // Top row: "Per row" + segmented [ 1 | 2 | 3 ]
        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(Dips.dpToPx(18), Dips.dpToPx(12), Dips.dpToPx(18), Dips.dpToPx(10));

        TextView perRowLbl = new TextView(activity);
        perRowLbl.setText(R.string.editorial_per_row);
        perRowLbl.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        perRowLbl.setTextSize(14.5f);
        perRowLbl.setTextColor(INK_SUB);
        bar.addView(perRowLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout segGroup = new LinearLayout(activity);
        segGroup.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable segBg = new GradientDrawable();
        segBg.setColor(Color.parseColor("#EFE9EB"));
        segBg.setCornerRadius(Dips.dpToPx(10));
        segGroup.setBackground(segBg);
        segGroup.setPadding(Dips.dpToPx(3), Dips.dpToPx(3), Dips.dpToPx(3), Dips.dpToPx(3));

        final GridView grid = new GridView(activity);
        grid.setHorizontalSpacing(Dips.dpToPx(10));
        grid.setVerticalSpacing(Dips.dpToPx(10));
        grid.setPadding(Dips.dpToPx(16), Dips.dpToPx(6), Dips.dpToPx(16), Dips.dpToPx(16));

        final TextView[] colBtns = new TextView[3];
        final Runnable updateCols = new Runnable() {
            @Override public void run() {
                int cols = Math.max(1, Math.min(3, AppState.get().editorialPagesPerRow));
                grid.setNumColumns(cols);
                for (int i = 0; i < 3; i++) {
                    boolean active = ((i + 1) == cols);
                    GradientDrawable bBg = new GradientDrawable();
                    bBg.setColor(active ? ROSE : Color.TRANSPARENT);
                    bBg.setCornerRadius(Dips.dpToPx(8));
                    colBtns[i].setBackground(bBg);
                    colBtns[i].setTextColor(active ? Color.WHITE : INK);
                }
            }
        };
        for (int i = 0; i < 3; i++) {
            final int cVal = i + 1;
            TextView b = new TextView(activity);
            b.setText(String.valueOf(cVal));
            b.setTypeface(Typeface.SERIF, Typeface.BOLD);
            b.setTextSize(13.5f);
            b.setGravity(Gravity.CENTER);
            b.setPadding(Dips.dpToPx(14), Dips.dpToPx(5), Dips.dpToPx(14), Dips.dpToPx(5));
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    AppState.get().editorialPagesPerRow = cVal;
                    updateCols.run();
                }
            });
            colBtns[i] = b;
            segGroup.addView(b);
        }
        bar.addView(segGroup);
        card.addView(bar);

        final File currentBook = dc.getCurrentBook();
        if (ExtUtils.isValidFile(currentBook)) {
            PageThumbnailAdapter adapter = new PageThumbnailAdapter(
                    activity, dc.getPageCount(), Math.max(0, dc.getCurentPageFirst1() - 1)) {
                @Override public PageUrl getPageUrl(int page) {
                    return PageUrl.buildSmall(currentBook.getPath(), page);
                }
            };
            grid.setAdapter(adapter);
            grid.setSelection(Math.max(0, dc.getCurentPageFirst1() - 1));
        }
        grid.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                dc.onGoToPage(pos + 1);
                dlg.dismiss();
            }
        });
        updateCols.run();

        card.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (Dips.screenHeight() * 0.56f)));

        showCenteredModal(dlg, card);
    }

    // =============================================================================================
    // MODAL 4: COMPACT BOTTOM-RIGHT NOTES & LIVE AI CONVERSATION WINDOW
    // Positioned compactly at bottom-right above the TTS dock (non-dimming, non-blocking, draggable,
    // collapsible, and auto-dodging highlighted book illustrations) while persisting all page
    // conversations in BookmarksData!
    // =============================================================================================
    public static int[] clampNotesDimensions(
            int requestedW,
            int requestedH,
            int screenW,
            int screenH,
            int minW,
            int minH,
            int sideReservePx,
            int vertReservePx) {
        int safeMinW = Math.max(120, minW);
        int safeMinH = Math.max(110, minH);
        int maxW = Math.max(safeMinW, screenW - Math.max(0, sideReservePx));
        int maxH = Math.max(safeMinH, screenH - Math.max(0, vertReservePx));
        int clampedW = Math.max(safeMinW, Math.min(maxW, requestedW));
        int clampedH = Math.max(safeMinH, Math.min(maxH, requestedH));
        return new int[]{clampedW, clampedH};
    }

    public interface BookmarkPageResolver {
        int getPageNumber1(AppBookmark bookmark);
    }

    public static final class PageBookmarkGroup {
        public final int pageNum;
        public final List<AppBookmark> items;

        public PageBookmarkGroup(int pageNum, List<AppBookmark> items) {
            this.pageNum = pageNum;
            this.items = items;
        }
    }

    /**
     * Groups all bookmarks belonging to the same page into a single {@link PageBookmarkGroup},
     * sorted ascending by page number so every page's bookmarks appear together as one group.
     */
    public static List<PageBookmarkGroup> groupBookmarksByPage(
            List<AppBookmark> allBookmarks,
            BookmarkPageResolver resolver) {
        List<PageBookmarkGroup> groups = new ArrayList<PageBookmarkGroup>();
        if (allBookmarks == null || allBookmarks.isEmpty()) {
            return groups;
        }
        java.util.Map<Integer, List<AppBookmark>> byPage =
                new java.util.TreeMap<Integer, List<AppBookmark>>();
        for (AppBookmark bm : allBookmarks) {
            if (bm == null) continue;
            int p = resolver != null ? Math.max(1, resolver.getPageNumber1(bm)) : 1;
            List<AppBookmark> bucket = byPage.get(p);
            if (bucket == null) {
                bucket = new ArrayList<AppBookmark>();
                byPage.put(p, bucket);
            }
            bucket.add(bm);
        }
        for (java.util.Map.Entry<Integer, List<AppBookmark>> entry : byPage.entrySet()) {
            groups.add(new PageBookmarkGroup(entry.getKey(), entry.getValue()));
        }
        return groups;
    }

    /**
     * Builds the top context header displayed above a bookmark's body in the Bookmark Detail View:
     * Page number + last reading pointer on that page so the user immediately sees where in the book
     * the bookmark was anchored.
     */
    public static String formatBookmarkPointerHeader(
            int pageNum1,
            String savedPtr,
            String legacyPageText,
            String liveFallbackPtr,
            boolean ru) {
        String pointer = savedPtr != null ? savedPtr.trim() : "";
        if (pointer.isEmpty() && liveFallbackPtr != null) {
            pointer = liveFallbackPtr.trim();
        }
        if (pointer.isEmpty() && legacyPageText != null && !legacyPageText.trim().isEmpty()) {
            String clean = legacyPageText.trim().replaceAll("\\s+", " ");
            if (clean.length() > 140) {
                clean = clean.substring(0, 139).trim() + "…";
            }
            pointer = "«" + clean + "»";
        }
        String pageLine = ru ? ("Страница " + pageNum1) : ("Page " + pageNum1);
        if (pointer.isEmpty()) {
            return pageLine;
        }
        return pageLine + "\n"
                + (ru ? "Указатель чтения: " : "Reading pointer: ")
                + pointer;
    }

    public static void showBookmarksModal(final Activity activity,
                                          final DocumentController dc,
                                          final Runnable onRefreshUI) {
        if (activity == null || dc == null || activity.isFinishing()) return;

        final View contentView = activity.findViewById(android.R.id.content);
        if (!(contentView instanceof ViewGroup)) {
            return;
        }
        final ViewGroup contentRoot = (ViewGroup) contentView;

        View existing = contentRoot.findViewById(R.id.editorialNotesOverlayCard);
        if (existing instanceof FloatingPageNotesCard) {
            FloatingPageNotesCard existingCard = (FloatingPageNotesCard) existing;
            existingCard.bindController(dc, onRefreshUI);
            existingCard.setMinimized(false);
            existingCard.refreshAll();
            existingCard.bringToFront();
            return;
        }

        final FloatingPageNotesCard notesCard = new FloatingPageNotesCard(activity, dc, onRefreshUI);
        FrameLayout.LayoutParams lp = notesCard.createInitialOverlayLayoutParams();
        contentRoot.addView(notesCard, lp);
        notesCard.restoreSavedPositionIfAny();
        notesCard.bringToFront();
    }

    public static final class FloatingPageNotesCard extends FrameLayout {
        private static final String PREFS_NAME = "EditorialFloatingNotesPrefs";
        private static final String KEY_HAS_CUSTOM_SIZE = "has_custom_size";
        private static final String KEY_CUSTOM_W = "custom_w";
        private static final String KEY_CUSTOM_H = "custom_h";
        private static final String KEY_CUSTOM_TX = "custom_tx";
        private static final String KEY_CUSTOM_TY = "custom_ty";

        private final Activity activity;
        private DocumentController dc;
        private Runnable onRefreshUI;

        private final LinearLayout mainColumn;
        private final TextView headerTitleTv;
        private final TextView sizePresetBtn;
        private final TextView minimizeBtn;
        private final LinearLayout bodyContainer;
        private final View resizeTopLeft;
        private final View resizeBottomLeft;
        private final View resizeBottomRight;

        // Live voice conversation section
        private final LinearLayout liveSection;
        private final View liveDotView;
        private final TextView liveStatusTv;
        private final TextView liveTimeoutChip;
        private final TextView sendNowBtn;
        private final TextView liveUserTv;
        private final TextView liveAiTv;

        // Saved bookmarks / page notes section (grouped by page + in-card detail view)
        private final LinearLayout topAction;
        private final TextView countTv;
        private final TextView emptyHintTv;
        private final ListView listView;
        private final BaseAdapter bAdapter;
        private final List<AppBookmark> bookmarks = new ArrayList<AppBookmark>();
        private final List<PageBookmarkGroup> bookmarkGroups = new ArrayList<PageBookmarkGroup>();

        // In-card Bookmark Detail View (shows Page + Last Reading Pointer above full bookmark text)
        private final LinearLayout detailSection;
        private final TextView detailBackBtn;
        private final TextView detailJumpBtn;
        private final TextView detailPointerHeaderTv;
        private final TextView detailBodyTv;
        private AppBookmark selectedDetailBookmark = null;
        private boolean liveConversationActive = false;

        private boolean minimized = false;
        private boolean manuallyDragged = false;
        private int customWidthPx = -1;
        private int customHeightPx = -1;

        private float dragDownRawX;
        private float dragDownRawY;
        private float startTransX;
        private float startTransY;

        private final ScaleGestureDetector pinchDetector;
        private boolean pinching = false;

        FloatingPageNotesCard(final Activity activity, DocumentController dc, Runnable onRefreshUI) {
            super(activity);
            this.activity = activity;
            this.dc = dc;
            this.onRefreshUI = onRefreshUI;

            loadSavedSizePreferences();

            setId(R.id.editorialNotesOverlayCard);
            setTag("no_tint");
            setClickable(true);
            if (Build.VERSION.SDK_INT >= 21) {
                setElevation(Dips.dpToPx(16));
                setClipToOutline(true);
            }

            GradientDrawable cardBg = new GradientDrawable();
            cardBg.setColor(CREAM);
            cardBg.setCornerRadius(Dips.dpToPx(18));
            cardBg.setStroke(Dips.dpToPx(1), Color.parseColor("#DECACF"));
            setBackground(cardBg);

            mainColumn = new LinearLayout(activity);
            mainColumn.setOrientation(LinearLayout.VERTICAL);
            addView(mainColumn, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    customHeightPx > 0 ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT));

            // 1. Compact Draggable Dusty-Rose Header (#B46973)
            LinearLayout header = new LinearLayout(activity);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable hBg = new GradientDrawable();
            hBg.setColor(ROSE);
            float r = Dips.dpToPx(18);
            hBg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
            header.setBackground(hBg);
            header.setPadding(Dips.dpToPx(16), Dips.dpToPx(8), Dips.dpToPx(8), Dips.dpToPx(8));

            headerTitleTv = new TextView(activity);
            headerTitleTv.setTypeface(Typeface.SERIF, Typeface.BOLD);
            headerTitleTv.setTextSize(14f);
            headerTitleTv.setTextColor(Color.WHITE);
            headerTitleTv.setSingleLine(true);
            header.addView(headerTitleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            sizePresetBtn = new TextView(activity);
            sizePresetBtn.setId(R.id.editorialNotesSizePresetBtn);
            sizePresetBtn.setText(isExpandedPresetSize() ? "⤡" : "⤢");
            sizePresetBtn.setContentDescription(activity.getString(R.string.ai_notes_toggle_size_desc));
            sizePresetBtn.setGravity(Gravity.CENTER);
            sizePresetBtn.setTextColor(Color.WHITE);
            sizePresetBtn.setTextSize(13.5f);
            sizePresetBtn.setTypeface(Typeface.DEFAULT_BOLD);
            sizePresetBtn.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggleCompactOrExpandedPreset();
                }
            });
            header.addView(sizePresetBtn, new LinearLayout.LayoutParams(Dips.dpToPx(28), Dips.dpToPx(28)));

            minimizeBtn = new TextView(activity);
            minimizeBtn.setId(R.id.editorialNotesMinimizeBtn);
            minimizeBtn.setText("—");
            minimizeBtn.setGravity(Gravity.CENTER);
            minimizeBtn.setTextColor(Color.WHITE);
            minimizeBtn.setTextSize(14f);
            minimizeBtn.setTypeface(Typeface.DEFAULT_BOLD);
            minimizeBtn.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    setMinimized(!minimized);
                }
            });
            header.addView(minimizeBtn, new LinearLayout.LayoutParams(Dips.dpToPx(28), Dips.dpToPx(28)));

            ImageView closeBtn = new ImageView(activity);
            closeBtn.setId(R.id.editorialNotesCloseBtn);
            closeBtn.setImageResource(R.drawable.ic_editorial_close);
            closeBtn.setContentDescription("Close modal");
            TintUtil.setTintImageNoAlpha(closeBtn, Color.WHITE);
            int cPad = Dips.dpToPx(5);
            closeBtn.setPadding(cPad, cPad, cPad, cPad);
            closeBtn.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    dismissOverlay();
                }
            });
            header.addView(closeBtn, new LinearLayout.LayoutParams(Dips.dpToPx(28), Dips.dpToPx(28)));

            // Drag gesture on header so the user can reposition the Notes card anywhere if desired
            header.setOnTouchListener(new OnTouchListener() {
                @Override
                public boolean onTouch(View v, MotionEvent ev) {
                    if (ev.getPointerCount() > 1) {
                        return false;
                    }
                    switch (ev.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            dragDownRawX = ev.getRawX();
                            dragDownRawY = ev.getRawY();
                            startTransX = getTranslationX();
                            startTransY = getTranslationY();
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            float dx = ev.getRawX() - dragDownRawX;
                            float dy = ev.getRawY() - dragDownRawY;
                            if (Math.abs(dx) > Dips.dpToPx(4) || Math.abs(dy) > Dips.dpToPx(4)) {
                                manuallyDragged = true;
                                setTranslationX(clampTranslationX(startTransX + dx, getEffectiveCardWidth()));
                                setTranslationY(clampTranslationY(startTransY + dy, getEffectiveCardHeight()));
                            }
                            return true;
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            if (manuallyDragged) {
                                persistSizeAndPosition();
                            }
                            return true;
                    }
                    return false;
                }
            });
            mainColumn.addView(header, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // 2. Collapsible Body Container (stretches smoothly when customHeightPx > 0)
            bodyContainer = new LinearLayout(activity);
            bodyContainer.setOrientation(LinearLayout.VERTICAL);
            mainColumn.addView(bodyContainer, createBodyLayoutParams());

            // 2a. Live Real-Time Voice Conversation Panel (User words + AI Narrator words)
            liveSection = new LinearLayout(activity);
            liveSection.setId(R.id.editorialNotesLiveSection);
            liveSection.setOrientation(LinearLayout.VERTICAL);
            liveSection.setPadding(Dips.dpToPx(10), Dips.dpToPx(8), Dips.dpToPx(10), Dips.dpToPx(8));
            GradientDrawable liveBg = new GradientDrawable();
            liveBg.setColor(Color.parseColor("#F5E8EB"));
            liveBg.setCornerRadius(Dips.dpToPx(12));
            liveBg.setStroke(Dips.dpToPx(1), Color.parseColor("#DFC3C9"));
            liveSection.setBackground(liveBg);
            LinearLayout.LayoutParams liveLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            liveLp.setMargins(Dips.dpToPx(8), Dips.dpToPx(8), Dips.dpToPx(8), Dips.dpToPx(2));

            LinearLayout liveHeaderRow = new LinearLayout(activity);
            liveHeaderRow.setOrientation(LinearLayout.HORIZONTAL);
            liveHeaderRow.setGravity(Gravity.CENTER_VERTICAL);

            liveDotView = new View(activity);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(Color.parseColor("#C45565"));
            liveDotView.setBackground(dotBg);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(Dips.dpToPx(8), Dips.dpToPx(8));
            dotLp.rightMargin = Dips.dpToPx(6);
            liveHeaderRow.addView(liveDotView, dotLp);

            liveStatusTv = new TextView(activity);
            liveStatusTv.setId(R.id.editorialNotesLiveStatus);
            liveStatusTv.setTypeface(Typeface.SERIF, Typeface.BOLD);
            liveStatusTv.setTextSize(11.5f);
            liveStatusTv.setTextColor(INK);
            liveHeaderRow.addView(liveStatusTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            final boolean ruUi = GemmaVoicePersona.isRussianLocale(activity);
            liveTimeoutChip = new TextView(activity);
            liveTimeoutChip.setId(R.id.editorialNotesLiveTimeoutChip);
            liveTimeoutChip.setText(com.foobnix.tts.SmartTurnDetector.formatSilenceTimeoutBadge(
                    AppState.get().ttsLiveSilenceTimeoutSec, ruUi));
            liveTimeoutChip.setTypeface(Typeface.SERIF, Typeface.BOLD);
            liveTimeoutChip.setTextSize(10f);
            liveTimeoutChip.setTextColor(ROSE);
            liveTimeoutChip.setPadding(Dips.dpToPx(7), Dips.dpToPx(2), Dips.dpToPx(7), Dips.dpToPx(2));
            GradientDrawable timeoutChipBg = new GradientDrawable();
            timeoutChipBg.setColor(Color.WHITE);
            timeoutChipBg.setCornerRadius(Dips.dpToPx(9));
            timeoutChipBg.setStroke(Dips.dpToPx(1), DIVIDER);
            liveTimeoutChip.setBackground(timeoutChipBg);
            LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            chipLp.rightMargin = Dips.dpToPx(5);
            liveTimeoutChip.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean ruNow = GemmaVoicePersona.isRussianLocale(activity);
                    int nextMode = GemmaLiveTalkController.get().cycleSilenceTimeoutAndRefresh();
                    AppState.get().save(activity);
                    liveTimeoutChip.setText(com.foobnix.tts.SmartTurnDetector.formatSilenceTimeoutBadge(nextMode, ruNow));
                }
            });
            liveHeaderRow.addView(liveTimeoutChip, chipLp);

            sendNowBtn = new TextView(activity);
            sendNowBtn.setId(R.id.editorialNotesSendNowBtn);
            sendNowBtn.setText(R.string.ai_live_send_now);
            sendNowBtn.setTypeface(Typeface.SERIF, Typeface.BOLD);
            sendNowBtn.setTextSize(10.5f);
            sendNowBtn.setTextColor(Color.WHITE);
            sendNowBtn.setPadding(Dips.dpToPx(8), Dips.dpToPx(3), Dips.dpToPx(8), Dips.dpToPx(3));
            GradientDrawable sendBg = new GradientDrawable();
            sendBg.setColor(ROSE);
            sendBg.setCornerRadius(Dips.dpToPx(10));
            sendNowBtn.setBackground(sendBg);
            sendNowBtn.setVisibility(GONE);
            sendNowBtn.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (GemmaLiveTalkController.get().getState() == GemmaLiveTalkController.State.SPEAKING) {
                        GemmaLiveTalkController.get().interruptReplyAndListenNow();
                    } else {
                        GemmaLiveTalkController.get().forceCommitUserDraftNow();
                    }
                }
            });
            liveHeaderRow.addView(sendNowBtn);
            liveSection.addView(liveHeaderRow);

            liveUserTv = new TextView(activity);
            liveUserTv.setId(R.id.editorialNotesLiveUserText);
            liveUserTv.setTypeface(Typeface.SERIF, Typeface.NORMAL);
            liveUserTv.setTextSize(12f);
            liveUserTv.setTextColor(INK);
            liveUserTv.setPadding(0, Dips.dpToPx(4), 0, 0);
            liveUserTv.setMaxLines(4);
            liveUserTv.setVisibility(GONE);
            liveSection.addView(liveUserTv);

            liveAiTv = new TextView(activity);
            liveAiTv.setId(R.id.editorialNotesLiveAiText);
            liveAiTv.setTypeface(Typeface.SERIF, Typeface.ITALIC);
            liveAiTv.setTextSize(12f);
            liveAiTv.setTextColor(Color.parseColor("#61363E"));
            liveAiTv.setPadding(0, Dips.dpToPx(4), 0, 0);
            liveAiTv.setMaxLines(5);
            liveAiTv.setVisibility(GONE);
            liveSection.addView(liveAiTv);

            bodyContainer.addView(liveSection, liveLp);

            // 2b. Top "+ Bookmark current page" action bar (hidden during active Live Talk & Detail View)
            topAction = new LinearLayout(activity);
            topAction.setOrientation(LinearLayout.HORIZONTAL);
            topAction.setGravity(Gravity.CENTER_VERTICAL);
            topAction.setPadding(Dips.dpToPx(12), Dips.dpToPx(6), Dips.dpToPx(12), Dips.dpToPx(4));

            countTv = new TextView(activity);
            countTv.setTypeface(Typeface.SERIF, Typeface.NORMAL);
            countTv.setTextSize(11.5f);
            countTv.setTextColor(INK_SUB);
            topAction.addView(countTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView addBtn = new TextView(activity);
            addBtn.setId(R.id.editorialNotesAddBookmarkBtn);
            addBtn.setText(GemmaVoicePersona.isRussianLocale(activity)
                    ? "+ Закладка на стр."
                    : "+ Bookmark current page");
            addBtn.setTypeface(Typeface.SERIF, Typeface.BOLD);
            addBtn.setTextSize(11.5f);
            addBtn.setTextColor(ROSE);
            addBtn.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    addManualPageBookmark();
                }
            });
            topAction.addView(addBtn);
            bodyContainer.addView(topAction, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            emptyHintTv = new TextView(activity);
            emptyHintTv.setText(R.string.ai_notes_empty_hint);
            emptyHintTv.setTypeface(Typeface.SERIF, Typeface.ITALIC);
            emptyHintTv.setTextSize(11f);
            emptyHintTv.setTextColor(INK_SUB);
            emptyHintTv.setPadding(Dips.dpToPx(12), Dips.dpToPx(2), Dips.dpToPx(12), Dips.dpToPx(14));
            bodyContainer.addView(emptyHintTv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // 2c. Grouped-by-Page Bookmarks & Saved AI Conversations List
            listView = new ListView(activity);
            listView.setId(R.id.editorialNotesList);
            listView.setDivider(new ColorDrawable(Color.TRANSPARENT));
            listView.setDividerHeight(Dips.dpToPx(8));
            listView.setPadding(Dips.dpToPx(10), Dips.dpToPx(4), Dips.dpToPx(10), Dips.dpToPx(16));
            listView.setClipToPadding(false);

            bAdapter = new BaseAdapter() {
                @Override
                public int getCount() {
                    return bookmarkGroups.size();
                }

                @Override
                public Object getItem(int p) {
                    return bookmarkGroups.get(p);
                }

                @Override
                public long getItemId(int p) {
                    return bookmarkGroups.get(p).pageNum;
                }

                @Override
                public View getView(int p, View cv, ViewGroup parent) {
                    final PageBookmarkGroup group = bookmarkGroups.get(p);
                    final int pageNum = group.pageNum;
                    final int currentPage1 = FloatingPageNotesCard.this.dc != null
                            ? Math.max(1, FloatingPageNotesCard.this.dc.getCurentPageFirst1())
                            : 1;
                    final boolean isCurrentPage = (pageNum == currentPage1);
                    final boolean ru = GemmaVoicePersona.isRussianLocale(activity);

                    LinearLayout groupCard = new LinearLayout(activity);
                    groupCard.setOrientation(LinearLayout.VERTICAL);
                    groupCard.setPadding(Dips.dpToPx(10), Dips.dpToPx(8), Dips.dpToPx(10), Dips.dpToPx(8));
                    GradientDrawable gBg = new GradientDrawable();
                    gBg.setColor(isCurrentPage ? Color.parseColor("#FFFDFD") : Color.WHITE);
                    gBg.setCornerRadius(Dips.dpToPx(14));
                    gBg.setStroke(Dips.dpToPx(1), isCurrentPage ? Color.parseColor("#D89CA5") : DIVIDER);
                    groupCard.setBackground(gBg);

                    // Group Header: "Страница X · N закл." / "Page X · N bookmarks"
                    LinearLayout gHeader = new LinearLayout(activity);
                    gHeader.setOrientation(LinearLayout.HORIZONTAL);
                    gHeader.setGravity(Gravity.CENTER_VERTICAL);
                    gHeader.setPadding(Dips.dpToPx(2), 0, Dips.dpToPx(2), Dips.dpToPx(5));

                    TextView pTitle = new TextView(activity);
                    String countBadge = group.items.size() > 1
                            ? (" · " + group.items.size() + (ru ? " закл." : " items"))
                            : "";
                    pTitle.setText((ru ? ("Страница " + pageNum) : ("Page " + pageNum)) + countBadge);
                    pTitle.setTypeface(Typeface.SERIF, Typeface.BOLD);
                    pTitle.setTextSize(12.5f);
                    pTitle.setTextColor(isCurrentPage ? ROSE : INK);
                    gHeader.addView(pTitle, new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    groupCard.addView(gHeader);

                    // Render all bookmarks belonging to this page inside this single Page Group!
                    for (int k = 0; k < group.items.size(); k++) {
                        final AppBookmark bm = group.items.get(k);
                        final boolean isAiNote = bm.getText() != null && bm.getText().startsWith("💬");

                        if (k > 0) {
                            View sep = new View(activity);
                            sep.setBackgroundColor(Color.parseColor("#F0E9EB"));
                            LinearLayout.LayoutParams sepLp = new LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, Dips.DP_1);
                            sepLp.topMargin = Dips.dpToPx(5);
                            sepLp.bottomMargin = Dips.dpToPx(5);
                            groupCard.addView(sep, sepLp);
                        }

                        LinearLayout itemRow = new LinearLayout(activity);
                        itemRow.setOrientation(LinearLayout.HORIZONTAL);
                        itemRow.setGravity(Gravity.TOP);
                        itemRow.setPadding(Dips.dpToPx(4), Dips.dpToPx(4), Dips.dpToPx(2), Dips.dpToPx(4));

                        ImageView bIcon = new ImageView(activity);
                        bIcon.setImageResource(isAiNote
                                ? R.drawable.ic_editorial_mic
                                : R.drawable.glyphicons_73_bookmark);
                        TintUtil.setTintImageNoAlpha(bIcon, ROSE);
                        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(
                                Dips.dpToPx(15), Dips.dpToPx(15));
                        iLp.rightMargin = Dips.dpToPx(7);
                        iLp.topMargin = Dips.dpToPx(2);
                        itemRow.addView(bIcon, iLp);

                        LinearLayout textCol = new LinearLayout(activity);
                        textCol.setOrientation(LinearLayout.VERTICAL);

                        TextView sub = new TextView(activity);
                        String snippet = TxtUtils.isEmpty(bm.getText())
                                ? DateFormat.getDateInstance().format(new Date(bm.getTime()))
                                : bm.getText();
                        sub.setText(snippet);
                        sub.setTypeface(Typeface.SERIF, Typeface.NORMAL);
                        sub.setTextSize(11.5f);
                        sub.setTextColor(isAiNote ? INK : INK_SUB);
                        sub.setMaxLines(2);
                        textCol.addView(sub);

                        if (TxtUtils.isNotEmpty(bm.ptr)) {
                            TextView ptrHint = new TextView(activity);
                            ptrHint.setText("↳ " + bm.ptr);
                            ptrHint.setTypeface(Typeface.SERIF, Typeface.ITALIC);
                            ptrHint.setTextSize(10.5f);
                            ptrHint.setTextColor(Color.parseColor("#8C7A7F"));
                            ptrHint.setMaxLines(1);
                            textCol.addView(ptrHint);
                        }

                        itemRow.addView(textCol, new LinearLayout.LayoutParams(
                                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                        ImageView del = new ImageView(activity);
                        del.setImageResource(R.drawable.ic_editorial_trash);
                        TintUtil.setTintImageNoAlpha(del, INK_SUB);
                        int pad = Dips.dpToPx(4);
                        del.setPadding(pad, pad, pad, pad);
                        del.setOnClickListener(new OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                BookmarksData.get().remove(bm);
                                if (selectedDetailBookmark == bm) {
                                    selectedDetailBookmark = null;
                                }
                                reloadBookmarks();
                                if (FloatingPageNotesCard.this.onRefreshUI != null) {
                                    FloatingPageNotesCard.this.onRefreshUI.run();
                                }
                            }
                        });
                        itemRow.addView(del, new LinearLayout.LayoutParams(
                                Dips.dpToPx(24), Dips.dpToPx(24)));

                        // Tapping a bookmark opens the Bookmark Detail View (with Page + Pointer header)
                        // instead of jumping away from the current book page!
                        itemRow.setOnClickListener(new OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                openBookmarkDetail(bm);
                            }
                        });
                        groupCard.addView(itemRow);
                    }
                    return groupCard;
                }
            };
            listView.setAdapter(bAdapter);
            bodyContainer.addView(listView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Dips.dpToPx(150)));

            // 2d. In-Card Bookmark Detail View (Page + Last Reading Pointer banner above full bookmark text)
            detailSection = new LinearLayout(activity);
            detailSection.setId(R.id.editorialNotesDetailSection);
            detailSection.setOrientation(LinearLayout.VERTICAL);
            detailSection.setPadding(Dips.dpToPx(10), Dips.dpToPx(8), Dips.dpToPx(10), Dips.dpToPx(12));
            detailSection.setVisibility(GONE);

            LinearLayout detailNavRow = new LinearLayout(activity);
            detailNavRow.setOrientation(LinearLayout.HORIZONTAL);
            detailNavRow.setGravity(Gravity.CENTER_VERTICAL);
            detailNavRow.setPadding(0, 0, 0, Dips.dpToPx(6));

            detailBackBtn = new TextView(activity);
            detailBackBtn.setId(R.id.editorialNotesDetailBackBtn);
            detailBackBtn.setTypeface(Typeface.SERIF, Typeface.BOLD);
            detailBackBtn.setTextSize(11.5f);
            detailBackBtn.setTextColor(ROSE);
            detailBackBtn.setPadding(Dips.dpToPx(4), Dips.dpToPx(4), Dips.dpToPx(8), Dips.dpToPx(4));
            detailBackBtn.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectedDetailBookmark = null;
                    updateContentVisibilityAndHeight();
                }
            });
            detailNavRow.addView(detailBackBtn, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            detailJumpBtn = new TextView(activity);
            detailJumpBtn.setId(R.id.editorialNotesDetailJumpBtn);
            detailJumpBtn.setTypeface(Typeface.SERIF, Typeface.BOLD);
            detailJumpBtn.setTextSize(11f);
            detailJumpBtn.setTextColor(Color.WHITE);
            detailJumpBtn.setPadding(Dips.dpToPx(10), Dips.dpToPx(4), Dips.dpToPx(10), Dips.dpToPx(4));
            GradientDrawable jumpBg = new GradientDrawable();
            jumpBg.setColor(ROSE);
            jumpBg.setCornerRadius(Dips.dpToPx(10));
            detailJumpBtn.setBackground(jumpBg);
            detailNavRow.addView(detailJumpBtn);
            detailSection.addView(detailNavRow);

            // Top Pointer Context Banner (Page + Last Reading Pointer on that page ABOVE bookmark text!)
            detailPointerHeaderTv = new TextView(activity);
            detailPointerHeaderTv.setId(R.id.editorialNotesDetailPointerHeader);
            detailPointerHeaderTv.setTypeface(Typeface.SERIF, Typeface.BOLD);
            detailPointerHeaderTv.setTextSize(11.5f);
            detailPointerHeaderTv.setTextColor(Color.parseColor("#543138"));
            detailPointerHeaderTv.setPadding(Dips.dpToPx(10), Dips.dpToPx(8), Dips.dpToPx(10), Dips.dpToPx(8));
            GradientDrawable ptrBg = new GradientDrawable();
            ptrBg.setColor(Color.parseColor("#F6E9EC"));
            ptrBg.setCornerRadius(Dips.dpToPx(10));
            ptrBg.setStroke(Dips.dpToPx(1), Color.parseColor("#DFC3C9"));
            detailPointerHeaderTv.setBackground(ptrBg);
            LinearLayout.LayoutParams ptrLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ptrLp.bottomMargin = Dips.dpToPx(8);
            detailSection.addView(detailPointerHeaderTv, ptrLp);

            ScrollView detailScroll = new ScrollView(activity);
            detailScroll.setFillViewport(true);
            detailBodyTv = new TextView(activity);
            detailBodyTv.setId(R.id.editorialNotesDetailBody);
            detailBodyTv.setTypeface(Typeface.SERIF, Typeface.NORMAL);
            detailBodyTv.setTextSize(12.5f);
            detailBodyTv.setTextColor(INK);
            detailBodyTv.setPadding(Dips.dpToPx(10), Dips.dpToPx(8), Dips.dpToPx(10), Dips.dpToPx(10));
            GradientDrawable bodyBg = new GradientDrawable();
            bodyBg.setColor(Color.WHITE);
            bodyBg.setCornerRadius(Dips.dpToPx(12));
            bodyBg.setStroke(Dips.dpToPx(1), DIVIDER);
            detailBodyTv.setBackground(bodyBg);
            detailScroll.addView(detailBodyTv, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            detailSection.addView(detailScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Dips.dpToPx(126), 1f));

            bodyContainer.addView(detailSection, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // 3. Interactive Corner Resize Handles (matching Librera's DragingPopup + top-left grip!)
            int gripPx = Dips.dpToPx(26);

            resizeTopLeft = new View(activity);
            resizeTopLeft.setId(R.id.editorialNotesResizeTopLeft);
            resizeTopLeft.setContentDescription(activity.getString(R.string.ai_notes_resize_desc));
            GradientDrawable tlArc = new GradientDrawable();
            tlArc.setColor(Color.parseColor("#30FFFFFF"));
            float tlR = Dips.dpToPx(18);
            tlArc.setCornerRadii(new float[]{tlR, tlR, 0, 0, Dips.dpToPx(14), Dips.dpToPx(14), 0, 0});
            resizeTopLeft.setBackground(tlArc);
            attachCornerResizeTouch(resizeTopLeft, true, true);
            addView(resizeTopLeft, new FrameLayout.LayoutParams(gripPx, gripPx, Gravity.TOP | Gravity.START));

            resizeBottomLeft = new View(activity);
            resizeBottomLeft.setId(R.id.editorialNotesResizeBottomLeft);
            resizeBottomLeft.setContentDescription(activity.getString(R.string.ai_notes_resize_desc));
            resizeBottomLeft.setBackgroundResource(R.drawable.bg_triangle_left);
            attachCornerResizeTouch(resizeBottomLeft, true, false);
            addView(resizeBottomLeft, new FrameLayout.LayoutParams(gripPx, gripPx, Gravity.BOTTOM | Gravity.START));

            resizeBottomRight = new View(activity);
            resizeBottomRight.setId(R.id.editorialNotesResizeBottomRight);
            resizeBottomRight.setContentDescription(activity.getString(R.string.ai_notes_resize_desc));
            resizeBottomRight.setBackgroundResource(R.drawable.bg_triangle_right);
            attachCornerResizeTouch(resizeBottomRight, false, false);
            addView(resizeBottomRight, new FrameLayout.LayoutParams(gripPx, gripPx, Gravity.BOTTOM | Gravity.END));

            // 4. Two-finger pinch-to-resize anywhere on the Notes window
            pinchDetector = new ScaleGestureDetector(activity, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScaleBegin(ScaleGestureDetector detector) {
                    if (minimized) {
                        return false;
                    }
                    pinching = true;
                    return true;
                }

                @Override
                public boolean onScale(ScaleGestureDetector detector) {
                    if (minimized) {
                        return false;
                    }
                    float factor = detector.getScaleFactor();
                    if (Math.abs(factor - 1.0f) < 0.008f) {
                        return false;
                    }
                    int baseW = getEffectiveCardWidth();
                    int baseH = getEffectiveCardHeight();
                    applyInteractiveResize(
                            Math.round(baseW * factor),
                            Math.round(baseH * factor),
                            getTranslationX(),
                            getTranslationY());
                    return true;
                }

                @Override
                public void onScaleEnd(ScaleGestureDetector detector) {
                    pinching = false;
                    persistSizeAndPosition();
                }
            });

            refreshAll();
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            if (!minimized && ev.getPointerCount() >= 2) {
                pinchDetector.onTouchEvent(ev);
                return true;
            }
            return super.onInterceptTouchEvent(ev);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (!minimized && (pinching || ev.getPointerCount() >= 2)) {
                pinchDetector.onTouchEvent(ev);
                if (ev.getActionMasked() == MotionEvent.ACTION_UP
                        || ev.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                    pinching = false;
                }
                return true;
            }
            return super.onTouchEvent(ev);
        }

        private void attachCornerResizeTouch(final View grip, final boolean isLeftEdge, final boolean isTopEdge) {
            grip.setOnTouchListener(new OnTouchListener() {
                private float downRawX;
                private float downRawY;
                private int startW;
                private int startH;
                private float downTransX;
                private float downTransY;

                @Override
                public boolean onTouch(View v, MotionEvent ev) {
                    if (minimized && !isTopEdge) {
                        return false;
                    }
                    switch (ev.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            if (v.getParent() != null) {
                                v.getParent().requestDisallowInterceptTouchEvent(true);
                            }
                            if (minimized) {
                                setMinimized(false);
                            }
                            downRawX = ev.getRawX();
                            downRawY = ev.getRawY();
                            startW = getEffectiveCardWidth();
                            startH = getEffectiveCardHeight();
                            downTransX = getTranslationX();
                            downTransY = getTranslationY();
                            return true;

                        case MotionEvent.ACTION_MOVE:
                            int dx = Math.round(ev.getRawX() - downRawX);
                            int dy = Math.round(ev.getRawY() - downRawY);

                            int reqW = isLeftEdge ? (startW - dx) : (startW + dx);
                            int reqH = isTopEdge ? (startH - dy) : (startH + dy);
                            int[] clamped = clampToScreenBounds(reqW, reqH);
                            int newW = clamped[0];
                            int newH = clamped[1];

                            // Keep the opposite edge anchored steadily under the finger!
                            float targetTx = isLeftEdge
                                    ? downTransX
                                    : (downTransX + (newW - startW));
                            float targetTy = isTopEdge
                                    ? downTransY
                                    : (downTransY + (newH - startH));

                            manuallyDragged = true;
                            applyInteractiveResize(newW, newH, targetTx, targetTy);
                            return true;

                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            persistSizeAndPosition();
                            return true;
                    }
                    return false;
                }
            });
        }

        FrameLayout.LayoutParams createInitialOverlayLayoutParams() {
            int defaultW = getDefaultCompactWidthPx();
            int initW = customWidthPx > 0 ? customWidthPx : defaultW;
            int initH = (customHeightPx > 0 && !minimized)
                    ? customHeightPx
                    : ViewGroup.LayoutParams.WRAP_CONTENT;
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    initW,
                    initH,
                    Gravity.BOTTOM | Gravity.END);
            lp.rightMargin = Dips.dpToPx(10);
            lp.bottomMargin = ReaderPageFrameHelper.computeFloatingCardBottomMargin(activity);
            return lp;
        }

        void restoreSavedPositionIfAny() {
            SharedPreferences sp = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            if (sp.getBoolean(KEY_HAS_CUSTOM_SIZE, false)) {
                float savedTx = sp.getFloat(KEY_CUSTOM_TX, 0f);
                float savedTy = sp.getFloat(KEY_CUSTOM_TY, 0f);
                int w = customWidthPx > 0 ? customWidthPx : getDefaultCompactWidthPx();
                int h = customHeightPx > 0 ? customHeightPx : Dips.dpToPx(240);
                setTranslationX(clampTranslationX(savedTx, w));
                setTranslationY(clampTranslationY(savedTy, h));
            }
        }

        private void loadSavedSizePreferences() {
            SharedPreferences sp = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            if (sp.getBoolean(KEY_HAS_CUSTOM_SIZE, false)) {
                int savedW = sp.getInt(KEY_CUSTOM_W, -1);
                int savedH = sp.getInt(KEY_CUSTOM_H, -1);
                if (savedW > 0 && savedH > 0) {
                    int[] clamped = clampToScreenBounds(savedW, savedH);
                    customWidthPx = clamped[0];
                    customHeightPx = clamped[1];
                }
            }
        }

        private void persistSizeAndPosition() {
            SharedPreferences.Editor ed = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit();
            if (customWidthPx > 0 && customHeightPx > 0) {
                ed.putBoolean(KEY_HAS_CUSTOM_SIZE, true);
                ed.putInt(KEY_CUSTOM_W, customWidthPx);
                ed.putInt(KEY_CUSTOM_H, customHeightPx);
            }
            ed.putFloat(KEY_CUSTOM_TX, getTranslationX());
            ed.putFloat(KEY_CUSTOM_TY, getTranslationY());
            ed.apply();
        }

        private int getDefaultCompactWidthPx() {
            return Math.min(Dips.dpToPx(302), (int) (Dips.screenWidth() * 0.76f));
        }

        private int getEffectiveCardWidth() {
            if (getWidth() > 0) return getWidth();
            return customWidthPx > 0 ? customWidthPx : getDefaultCompactWidthPx();
        }

        private int getEffectiveCardHeight() {
            if (getHeight() > 0) return getHeight();
            return customHeightPx > 0 ? customHeightPx : Dips.dpToPx(236);
        }

        private int[] clampToScreenBounds(int reqW, int reqH) {
            return clampNotesDimensions(
                    reqW,
                    reqH,
                    Dips.screenWidth(),
                    Dips.screenHeight(),
                    Dips.dpToPx(208),
                    Dips.dpToPx(148),
                    Dips.dpToPx(16),
                    Dips.dpToPx(132));
        }

        private float clampTranslationX(float tx, int cardW) {
            float maxLeft = -Math.max(0, Dips.screenWidth() - cardW - Dips.dpToPx(16));
            return Math.max(maxLeft, Math.min(Dips.dpToPx(6), tx));
        }

        private float clampTranslationY(float ty, int cardH) {
            float maxUp = -Math.max(0, Dips.screenHeight() - cardH - Dips.dpToPx(216));
            return Math.max(maxUp, Math.min(Dips.dpToPx(148), ty));
        }

        private LinearLayout.LayoutParams createBodyLayoutParams() {
            if (customHeightPx > 0) {
                return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            }
            return new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        private boolean isExpandedPresetSize() {
            return customWidthPx >= (int) (Dips.screenWidth() * 0.80f)
                    || customHeightPx >= (int) (Dips.screenHeight() * 0.44f);
        }

        private void toggleCompactOrExpandedPreset() {
            if (minimized) {
                setMinimized(false);
            }
            if (isExpandedPresetSize() || customHeightPx > Dips.dpToPx(295)) {
                // Reset to clean compact bottom-right default
                resetToCompactDefault();
            } else {
                // Expand to generous reading & notes view
                int targetW = Math.round(Dips.screenWidth() * 0.90f);
                int targetH = Math.round(Dips.screenHeight() * 0.54f);
                int[] clamped = clampToScreenBounds(targetW, targetH);
                applyInteractiveResize(clamped[0], clamped[1], 0f, 0f);
                persistSizeAndPosition();
            }
        }

        void resetToCompactDefault() {
            customWidthPx = -1;
            customHeightPx = -1;
            manuallyDragged = false;
            SharedPreferences.Editor ed = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit();
            ed.clear().apply();

            ViewGroup.LayoutParams rawLp = getLayoutParams();
            if (rawLp != null) {
                rawLp.width = getDefaultCompactWidthPx();
                rawLp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                setLayoutParams(rawLp);
            }
            ViewGroup.LayoutParams colLp = mainColumn.getLayoutParams();
            if (colLp != null) {
                colLp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                mainColumn.setLayoutParams(colLp);
            }
            bodyContainer.setLayoutParams(createBodyLayoutParams());
            setTranslationX(0f);
            setTranslationY(0f);
            sizePresetBtn.setText("⤢");
            updateAdaptiveTranscriptLines();
            updateListHeight();
        }

        void applyInteractiveResize(int requestedW, int requestedH, float rawTx, float rawTy) {
            int[] clamped = clampToScreenBounds(requestedW, requestedH);
            customWidthPx = clamped[0];
            customHeightPx = clamped[1];

            ViewGroup.LayoutParams rawLp = getLayoutParams();
            if (rawLp != null) {
                rawLp.width = customWidthPx;
                rawLp.height = minimized ? ViewGroup.LayoutParams.WRAP_CONTENT : customHeightPx;
                setLayoutParams(rawLp);
            }
            ViewGroup.LayoutParams colLp = mainColumn.getLayoutParams();
            if (colLp != null) {
                colLp.height = minimized
                        ? ViewGroup.LayoutParams.WRAP_CONTENT
                        : ViewGroup.LayoutParams.MATCH_PARENT;
                mainColumn.setLayoutParams(colLp);
            }
            bodyContainer.setLayoutParams(createBodyLayoutParams());
            setTranslationX(clampTranslationX(rawTx, customWidthPx));
            setTranslationY(clampTranslationY(rawTy, customHeightPx));
            sizePresetBtn.setText(isExpandedPresetSize() ? "⤡" : "⤢");
            updateAdaptiveTranscriptLines();
            updateListHeight();
        }

        private void updateAdaptiveTranscriptLines() {
            if (customHeightPx >= Dips.dpToPx(340)) {
                liveUserTv.setMaxLines(8);
                liveAiTv.setMaxLines(11);
            } else if (customHeightPx > 0 && customHeightPx <= Dips.dpToPx(220)) {
                liveUserTv.setMaxLines(3);
                liveAiTv.setMaxLines(3);
            } else {
                liveUserTv.setMaxLines(4);
                liveAiTv.setMaxLines(5);
            }
        }

        void bindController(DocumentController newDc, Runnable newOnRefresh) {
            if (newDc != null) {
                this.dc = newDc;
            }
            if (newOnRefresh != null) {
                this.onRefreshUI = newOnRefresh;
            }
        }

        void setMinimized(boolean min) {
            this.minimized = min;
            bodyContainer.setVisibility(min ? GONE : VISIBLE);
            resizeBottomLeft.setVisibility(min ? GONE : VISIBLE);
            resizeBottomRight.setVisibility(min ? GONE : VISIBLE);
            minimizeBtn.setText(min ? "▢" : "—");

            ViewGroup.LayoutParams rawLp = getLayoutParams();
            if (rawLp != null) {
                rawLp.height = (!min && customHeightPx > 0)
                        ? customHeightPx
                        : ViewGroup.LayoutParams.WRAP_CONTENT;
                setLayoutParams(rawLp);
            }
            ViewGroup.LayoutParams colLp = mainColumn.getLayoutParams();
            if (colLp != null) {
                colLp.height = (!min && customHeightPx > 0)
                        ? ViewGroup.LayoutParams.MATCH_PARENT
                        : ViewGroup.LayoutParams.WRAP_CONTENT;
                mainColumn.setLayoutParams(colLp);
            }
        }

        void dismissOverlay() {
            if (getParent() instanceof ViewGroup) {
                ((ViewGroup) getParent()).removeView(this);
            }
        }

        private void openBookmarkDetail(final AppBookmark bm) {
            if (bm == null) return;
            selectedDetailBookmark = bm;
            boolean ru = GemmaVoicePersona.isRussianLocale(activity);
            final int pageNum = dc != null ? Math.max(1, dc.getBookmarkPage(bm)) : 1;

            String liveFallback = "";
            if (TxtUtils.isEmpty(bm.ptr) && dc != null) {
                liveFallback = TTSEngine.resolveCurrentPagePointerSnippet(dc, pageNum - 1);
            }
            detailBackBtn.setText(ru ? "← Все закладки" : "← All bookmarks");
            detailJumpBtn.setText(ru ? ("К стр. " + pageNum + " →") : ("Go to p. " + pageNum + " →"));
            detailJumpBtn.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (dc != null) {
                        dc.onGoToPage(pageNum);
                    }
                }
            });

            detailPointerHeaderTv.setText(formatBookmarkPointerHeader(
                    pageNum, bm.ptr, bm.pt, liveFallback, ru));

            String fullText = TxtUtils.isEmpty(bm.getText())
                    ? DateFormat.getDateInstance().format(new Date(bm.getTime()))
                    : bm.getText();
            detailBodyTv.setText(fullText);

            updateContentVisibilityAndHeight();
        }

        private void addManualPageBookmark() {
            if (dc == null || dc.getCurrentBook() == null) return;
            int page1 = Math.max(1, dc.getCurentPageFirst1());
            int pages = Math.max(1, dc.getPageCount());
            String ptrSnippet = TTSEngine.resolveCurrentPagePointerSnippet(dc, page1 - 1);
            String label = activity.getString(R.string.fast_bookmark);
            if (TxtUtils.isNotEmpty(ptrSnippet)) {
                String shortPtr = ptrSnippet.length() > 72
                        ? (ptrSnippet.substring(0, 71).trim() + "…")
                        : ptrSnippet;
                label = label + " — " + shortPtr;
            }
            AppBookmark manual = new AppBookmark(
                    dc.getCurrentBook().getPath(),
                    label,
                    MyMath.percent(page1, pages));
            manual.pt = dc.getBookmarkText();
            manual.ptr = ptrSnippet;
            BookmarksData.get().add(manual);

            selectedDetailBookmark = null;
            reloadBookmarks();
            if (onRefreshUI != null) {
                onRefreshUI.run();
            }
        }

        void refreshAll() {
            updateHeaderPageLabel();
            updateAdaptiveTranscriptLines();
            reloadBookmarks();
            GemmaLiveTalkController ctrl = GemmaLiveTalkController.get();
            applyLiveTalkStatus(new GemmaLiveTalkController.StatusEvent(
                    ctrl.getState(),
                    ctrl.isMicEnabled(),
                    ctrl.getCurrentSubtitle(),
                    ctrl.getLiveUserTranscript(),
                    ctrl.getLiveAiTranscript(),
                    ctrl.getRemainingSilenceSec(),
                    ctrl.isPausingForThought()));
        }

        private void updateHeaderPageLabel() {
            int curPage1 = dc != null ? Math.max(1, dc.getCurentPageFirst1()) : 1;
            boolean ru = GemmaVoicePersona.isRussianLocale(activity);
            if (liveConversationActive) {
                headerTitleTv.setText((ru ? "💬 Диалог с ИИ • стр. " : "💬 Live Talk • p. ") + curPage1);
            } else {
                headerTitleTv.setText(activity.getString(R.string.bookmarks) + " • " + curPage1);
            }
        }

        private void reloadBookmarks() {
            bookmarks.clear();
            bookmarkGroups.clear();
            if (dc != null && dc.getCurrentBook() != null) {
                bookmarks.addAll(BookmarksData.get().getBookmarksByBook(dc.getCurrentBook()));
            }
            bookmarkGroups.addAll(groupBookmarksByPage(bookmarks, new BookmarkPageResolver() {
                @Override
                public int getPageNumber1(AppBookmark bookmark) {
                    return dc != null ? dc.getBookmarkPage(bookmark) : 1;
                }
            }));
            if (selectedDetailBookmark != null && !bookmarks.contains(selectedDetailBookmark)) {
                selectedDetailBookmark = null;
            }
            boolean ru = GemmaVoicePersona.isRussianLocale(activity);
            countTv.setText(bookmarks.size() + (ru ? " закл." : " saved"));
            bAdapter.notifyDataSetChanged();
            updateContentVisibilityAndHeight();

            // Auto-focus current page's group card if present
            if (dc != null && !bookmarkGroups.isEmpty() && selectedDetailBookmark == null && !liveConversationActive) {
                int curPage1 = Math.max(1, dc.getCurentPageFirst1());
                for (int i = 0; i < bookmarkGroups.size(); i++) {
                    if (bookmarkGroups.get(i).pageNum == curPage1) {
                        final int targetIdx = i;
                        listView.post(new Runnable() {
                            @Override
                            public void run() {
                                listView.setSelection(targetIdx);
                            }
                        });
                        break;
                    }
                }
            }
        }

        private void updateListHeight() {
            updateContentVisibilityAndHeight();
        }

        private void updateContentVisibilityAndHeight() {
            LinearLayout.LayoutParams listLp = (LinearLayout.LayoutParams) listView.getLayoutParams();
            LinearLayout.LayoutParams emptyLp = (LinearLayout.LayoutParams) emptyHintTv.getLayoutParams();
            LinearLayout.LayoutParams detailLp = (LinearLayout.LayoutParams) detailSection.getLayoutParams();
            LinearLayout.LayoutParams liveLp = (LinearLayout.LayoutParams) liveSection.getLayoutParams();
            if (listLp == null || emptyLp == null || detailLp == null || liveLp == null) return;

            // Feature 4: During active AI conversation, show ONLY the current conversation —
            // hide all saved bookmarks, action bar, and detail views so nothing strains the eye!
            if (liveConversationActive) {
                liveSection.setVisibility(VISIBLE);
                topAction.setVisibility(GONE);
                emptyHintTv.setVisibility(GONE);
                listView.setVisibility(GONE);
                detailSection.setVisibility(GONE);
                if (customHeightPx > 0) {
                    liveLp.height = 0;
                    liveLp.weight = 1f;
                } else {
                    liveLp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    liveLp.weight = 0f;
                }
                liveLp.bottomMargin = Dips.dpToPx(10);
                liveSection.setLayoutParams(liveLp);
                return;
            }

            liveSection.setVisibility(GONE);
            liveLp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            liveLp.weight = 0f;
            liveLp.bottomMargin = Dips.dpToPx(2);
            liveSection.setLayoutParams(liveLp);

            // Feature 5: In-Card Bookmark Detail View (opened when tapping a bookmark)
            if (selectedDetailBookmark != null) {
                topAction.setVisibility(GONE);
                emptyHintTv.setVisibility(GONE);
                listView.setVisibility(GONE);
                detailSection.setVisibility(VISIBLE);
                if (customHeightPx > 0) {
                    detailLp.height = 0;
                    detailLp.weight = 1f;
                } else {
                    detailLp.height = Dips.dpToPx(204);
                    detailLp.weight = 0f;
                }
                detailSection.setLayoutParams(detailLp);
                return;
            }

            detailSection.setVisibility(GONE);
            topAction.setVisibility(VISIBLE);

            if (bookmarkGroups.isEmpty()) {
                emptyHintTv.setVisibility(VISIBLE);
                listView.setVisibility(GONE);
                if (customHeightPx > 0) {
                    emptyLp.height = 0;
                    emptyLp.weight = 1f;
                } else {
                    emptyLp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    emptyLp.weight = 0f;
                }
                emptyHintTv.setLayoutParams(emptyLp);
                return;
            }

            emptyHintTv.setVisibility(GONE);
            emptyLp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            emptyLp.weight = 0f;
            emptyHintTv.setLayoutParams(emptyLp);

            listView.setVisibility(VISIBLE);
            if (customHeightPx > 0) {
                listLp.height = 0;
                listLp.weight = 1f;
            } else {
                int targetDp = (bookmarkGroups.size() == 1 && bookmarks.size() == 1) ? 124 : 176;
                listLp.height = Dips.dpToPx(targetDp);
                listLp.weight = 0f;
            }
            listView.setLayoutParams(listLp);
        }

        private void applyLiveTalkStatus(GemmaLiveTalkController.StatusEvent ev) {
            if (ev == null || ev.state == GemmaLiveTalkController.State.IDLE) {
                boolean wasLive = liveConversationActive;
                liveConversationActive = false;
                updateHeaderPageLabel();
                updateAdaptiveTranscriptLines();
                if (wasLive) {
                    reloadBookmarks();
                } else {
                    updateContentVisibilityAndHeight();
                }
                return;
            }
            liveConversationActive = true;
            updateHeaderPageLabel();
            liveUserTv.setMaxLines(customHeightPx >= Dips.dpToPx(320) ? 9 : 6);
            liveAiTv.setMaxLines(customHeightPx >= Dips.dpToPx(320) ? 14 : 9);
            boolean ru = GemmaVoicePersona.isRussianLocale(activity);

            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            if (ev.state == GemmaLiveTalkController.State.LISTENING) {
                dotBg.setColor(ev.micEnabled ? Color.parseColor("#C45565") : INK_SUB);
            } else if (ev.state == GemmaLiveTalkController.State.THINKING) {
                dotBg.setColor(Color.parseColor("#C98E4B"));
            } else {
                dotBg.setColor(ROSE);
            }
            liveDotView.setBackground(dotBg);

            liveTimeoutChip.setText(com.foobnix.tts.SmartTurnDetector.formatSilenceTimeoutBadge(
                    AppState.get().ttsLiveSilenceTimeoutSec, ru));
            liveTimeoutChip.setVisibility(ev.micEnabled ? VISIBLE : GONE);

            if (ev.state == GemmaLiveTalkController.State.LISTENING) {
                sendNowBtn.setText(R.string.ai_live_send_now);
                if (ev.pausingForThought && TxtUtils.isNotEmpty(ev.liveUserText)) {
                    liveStatusTv.setText(R.string.ai_live_pause_for_thought);
                    sendNowBtn.setVisibility(VISIBLE);
                } else if (TxtUtils.isEmpty(ev.liveUserText) && ev.micEnabled) {
                    if (ev.remainingSilenceSec < 0 || AppState.get().ttsLiveSilenceTimeoutSec < 0) {
                        liveStatusTv.setText(ru
                                ? "Слушаю вас… (без авто-паузы ∞)"
                                : "Listening… (manual mic off ∞)");
                    } else {
                        liveStatusTv.setText(activity.getString(
                                R.string.ai_live_listening_countdown, Math.max(1, ev.remainingSilenceSec)));
                    }
                    sendNowBtn.setVisibility(GONE);
                } else {
                    liveStatusTv.setText(R.string.ai_live_listening);
                    sendNowBtn.setVisibility(TxtUtils.isNotEmpty(ev.liveUserText) ? VISIBLE : GONE);
                }
            } else if (ev.state == GemmaLiveTalkController.State.THINKING) {
                liveStatusTv.setText(R.string.ai_live_thinking);
                sendNowBtn.setVisibility(GONE);
            } else {
                liveStatusTv.setText(R.string.ai_live_speaking);
                sendNowBtn.setText(R.string.ai_live_ask_more);
                sendNowBtn.setVisibility(VISIBLE);
            }

            if (TxtUtils.isNotEmpty(ev.liveUserText)) {
                liveUserTv.setText((ru ? "Вы: " : "You: ") + ev.liveUserText);
                liveUserTv.setVisibility(VISIBLE);
            } else {
                liveUserTv.setText("");
                liveUserTv.setVisibility(GONE);
            }

            if (TxtUtils.isNotEmpty(ev.liveAiText)) {
                liveAiTv.setText((ru ? "ИИ: " : "AI: ") + ev.liveAiText);
                liveAiTv.setVisibility(VISIBLE);
            } else {
                liveAiTv.setText("");
                liveAiTv.setVisibility(GONE);
            }

            updateContentVisibilityAndHeight();
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (!EventBus.getDefault().isRegistered(this)) {
                EventBus.getDefault().register(this);
            }
            refreshAll();
        }

        @Override
        protected void onDetachedFromWindow() {
            if (EventBus.getDefault().isRegistered(this)) {
                EventBus.getDefault().unregister(this);
            }
            super.onDetachedFromWindow();
        }

        @Subscribe(threadMode = ThreadMode.MAIN)
        public void onLiveStatus(GemmaLiveTalkController.StatusEvent event) {
            applyLiveTalkStatus(event);
        }

        @Subscribe(threadMode = ThreadMode.MAIN)
        public void onNotesSaved(GemmaLiveTalkController.NotesSavedEvent event) {
            reloadBookmarks();
            if (onRefreshUI != null) {
                onRefreshUI.run();
            }
        }

        @Subscribe(threadMode = ThreadMode.MAIN)
        public void onPageChanged(MessagePageNumber event) {
            updateHeaderPageLabel();
            reloadBookmarks();
            if (!manuallyDragged && Math.abs(getTranslationY()) > 1f) {
                animate().translationY(0f).setDuration(200).start();
            }
        }

        @Subscribe(threadMode = ThreadMode.MAIN)
        public void onVisualFocus(GemmaLiveTalkController.VisualFocusEvent event) {
            if (manuallyDragged || event == null || event.normalizedBox == null) {
                return;
            }
            // If Gemma highlights an image/diagram in the bottom-right area of the page,
            // smoothly dodge upward (or collapse if full-height image) so the image is 100% visible!
            if (event.normalizedBox.bottom > 0.46f && event.normalizedBox.right > 0.34f) {
                if (event.normalizedBox.top > 0.32f) {
                    float shiftUp = -(Dips.screenHeight() - getHeight() - Dips.dpToPx(236));
                    animate().translationY(Math.min(-Dips.dpToPx(120), shiftUp)).setDuration(240).start();
                } else {
                    setMinimized(true);
                }
            } else if (Math.abs(getTranslationY()) > 1f) {
                animate().translationY(0f).setDuration(220).start();
            }
        }
    }

    // =============================================================================================
    // SHARED EDITORIAL UI BUILDERS
    // =============================================================================================
    private static LinearLayout createRoseModalShell(Context c, String titleText, final Dialog dlg) {
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(CREAM);
        cardBg.setCornerRadius(Dips.dpToPx(22));
        card.setBackground(cardBg);
        card.setClipToOutline(true);

        // Dusty-rose top header bar (#B46973) with white serif title + X
        LinearLayout header = new LinearLayout(c);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable hBg = new GradientDrawable();
        hBg.setColor(ROSE);
        float r = Dips.dpToPx(22);
        hBg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        header.setBackground(hBg);
        header.setPadding(Dips.dpToPx(20), Dips.dpToPx(14), Dips.dpToPx(14), Dips.dpToPx(14));

        TextView tv = new TextView(c);
        tv.setText(titleText);
        tv.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        tv.setTextSize(19);
        tv.setTextColor(Color.WHITE);
        header.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView x = new ImageView(c);
        x.setImageResource(R.drawable.ic_editorial_close);
        x.setContentDescription("Close modal");
        TintUtil.setTintImageNoAlpha(x, Color.WHITE);
        int p = Dips.dpToPx(6);
        x.setPadding(p, p, p, p);
        x.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dlg.dismiss(); }
        });
        header.addView(x, new LinearLayout.LayoutParams(Dips.dpToPx(34), Dips.dpToPx(34)));

        card.addView(header);
        return card;
    }

    private static void showCenteredModal(Dialog dlg, View card) {
        dlg.setContentView(card);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout((int) (Dips.screenWidth() * 0.92f), WindowManager.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.CENTER);
            w.setDimAmount(0.42f);
        }
        dlg.show();
    }

    private static void styleBottomSheetWindow(Dialog sheet, float maxHeightRatio) {
        Window w = sheet.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.gravity = Gravity.BOTTOM;
            lp.width = WindowManager.LayoutParams.MATCH_PARENT;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            w.setAttributes(lp);
            w.setDimAmount(0.38f);
        }
    }

    private static void addSectionHeader(Context c, LinearLayout parent, String text) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        tv.setTextSize(11.5f);
        tv.setLetterSpacing(0.07f);
        tv.setTextColor(INK_SUB);
        tv.setPadding(0, Dips.dpToPx(6), 0, Dips.dpToPx(10));
        parent.addView(tv);
    }

    private static void addSectionDivider(Context c, LinearLayout parent) {
        View d = new View(c);
        d.setBackgroundColor(DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Dips.DP_1);
        lp.topMargin = Dips.dpToPx(8);
        lp.bottomMargin = Dips.dpToPx(8);
        parent.addView(d, lp);
    }

    private static TextView createOutlinePillButton(Context c, String text) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setTypeface(Typeface.SERIF, Typeface.BOLD);
        tv.setTextSize(14f);
        tv.setTextColor(INK);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(Dips.dpToPx(16), Dips.dpToPx(7), Dips.dpToPx(16), Dips.dpToPx(7));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(Dips.dpToPx(18));
        bg.setStroke(Dips.dpToPx(1), DIVIDER);
        tv.setBackground(bg);
        return tv;
    }

    private static void addRoseSliderRow(Context c,
                                         LinearLayout parent,
                                         String label,
                                         TextView valView,
                                         final int min,
                                         int max,
                                         int current,
                                         final SeekBar.OnSeekBarChangeListener listener) {
        LinearLayout head = new LinearLayout(c);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, Dips.dpToPx(6), 0, Dips.dpToPx(2));

        TextView lbl = new TextView(c);
        lbl.setText(label);
        lbl.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        lbl.setTextSize(15.5f);
        lbl.setTextColor(INK);
        head.addView(lbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        valView.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        valView.setTextSize(14.5f);
        valView.setTextColor(INK_SUB);
        head.addView(valView);
        parent.addView(head);

        SeekBar sb = new SeekBar(c);
        sb.setMax(max);
        sb.setProgress(Math.max(min, Math.min(max, current)));
        sb.setProgressTintList(android.content.res.ColorStateList.valueOf(ROSE));
        sb.setThumbTintList(android.content.res.ColorStateList.valueOf(ROSE));
        sb.setOnSeekBarChangeListener(listener);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.bottomMargin = Dips.dpToPx(10);
        parent.addView(sb, sLp);
    }

    private static void addSelectorRow(Context c,
                                       LinearLayout parent,
                                       String title,
                                       TextView subtitleView,
                                       View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Dips.dpToPx(12), 0, Dips.dpToPx(12));
        row.setOnClickListener(onClick);

        LinearLayout textCol = new LinearLayout(c);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView t = new TextView(c);
        t.setText(title);
        t.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        t.setTextSize(15.5f);
        t.setTextColor(INK);
        textCol.addView(t);

        subtitleView.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        subtitleView.setTextSize(13f);
        subtitleView.setTextColor(INK_SUB);
        subtitleView.setPadding(0, Dips.dpToPx(2), 0, 0);
        textCol.addView(subtitleView);

        row.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView chev = new ImageView(c);
        chev.setImageResource(R.drawable.ic_editorial_chevron_right);
        TintUtil.setTintImageNoAlpha(chev, INK_SUB);
        row.addView(chev, new LinearLayout.LayoutParams(Dips.dpToPx(20), Dips.dpToPx(20)));

        parent.addView(row);
    }

    /** Custom Warm Editorial Pill Switch matching Screenshot 09-12-16 */
    private static void addEditorialToggleRow(final Context c,
                                              LinearLayout parent,
                                              String title,
                                              String subtitle,
                                              boolean initialChecked,
                                              final ResultResponse<Boolean> onToggle) {
        final boolean[] state = new boolean[]{initialChecked};

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Dips.dpToPx(12), 0, Dips.dpToPx(12));

        LinearLayout textCol = new LinearLayout(c);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView t = new TextView(c);
        t.setText(title);
        t.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        t.setTextSize(15.5f);
        t.setTextColor(INK);
        textCol.addView(t);

        TextView sub = new TextView(c);
        sub.setText(subtitle);
        sub.setTypeface(Typeface.SERIF, Typeface.NORMAL);
        sub.setTextSize(12.5f);
        sub.setTextColor(INK_SUB);
        sub.setPadding(0, Dips.dpToPx(2), Dips.dpToPx(12), 0);
        textCol.addView(sub);

        row.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Custom 50x28dp pill switch
        final FrameLayout pill = new FrameLayout(c);
        final View thumb = new View(c);
        final Runnable paintSwitch = new Runnable() {
            @Override public void run() {
                GradientDrawable track = new GradientDrawable();
                track.setCornerRadius(Dips.dpToPx(15));
                if (state[0]) {
                    track.setColor(ROSE);
                } else {
                    track.setColor(Color.parseColor("#ECE6E8"));
                    track.setStroke(Dips.dpToPx(2), Color.parseColor("#6E6A6B"));
                }
                pill.setBackground(track);

                GradientDrawable knob = new GradientDrawable();
                knob.setShape(GradientDrawable.OVAL);
                knob.setColor(state[0] ? Color.WHITE : Color.parseColor("#5C5658"));
                thumb.setBackground(knob);

                int sz = state[0] ? Dips.dpToPx(22) : Dips.dpToPx(16);
                FrameLayout.LayoutParams klp = new FrameLayout.LayoutParams(sz, sz);
                klp.gravity = Gravity.CENTER_VERTICAL | (state[0] ? Gravity.END : Gravity.START);
                klp.leftMargin = Dips.dpToPx(5);
                klp.rightMargin = Dips.dpToPx(4);
                thumb.setLayoutParams(klp);
            }
        };
        pill.addView(thumb);
        paintSwitch.run();

        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                state[0] = !state[0];
                paintSwitch.run();
                if (onToggle != null) onToggle.onResultRecive(state[0]);
            }
        });

        row.addView(pill, new LinearLayout.LayoutParams(Dips.dpToPx(50), Dips.dpToPx(28)));
        parent.addView(row);
    }

    /**
     * Wires the shared Warm Editorial Rose reader header (`editorial_reader_header.xml`)
     * in both HorizontalViewActivity and DocumentWrapperUI (VerticalViewActivity).
     */
    public static void bindEditorialReaderHeader(
            final Activity activity,
            final DocumentController dc,
            final FrameLayout anchor,
            final Runnable onCloseAction,
            final Runnable onRefreshDoc) {
        if (activity == null) return;
        final View headerRoot = activity.findViewById(R.id.editorialReaderHeader);
        if (headerRoot == null) return;

        applyEditorialHeaderTheme(activity);

        View backBtn = headerRoot.findViewById(R.id.editorialBackBtn);
        if (backBtn != null) {
            backBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (onCloseAction != null) {
                        onCloseAction.run();
                    } else if (dc != null) {
                        dc.saveCurrentPageAsync();
                        dc.closeActivity();
                    } else {
                        activity.finish();
                    }
                }
            });
        }

        final TextView titleTv = headerRoot.findViewById(R.id.editorialBookTitle);
        if (titleTv != null) {
            updateEditorialHeaderTitle(activity, dc);
            titleTv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (dc != null && anchor != null) {
                        DragingDialogs.dialogShowContent(anchor, dc);
                    }
                }
            });
        }

        View searchBtn = headerRoot.findViewById(R.id.editorialSearchBtn);
        if (searchBtn != null) {
            searchBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    showSearchBookModal(activity, dc);
                }
            });
        }

        View pagesBtn = headerRoot.findViewById(R.id.editorialPagesBtn);
        if (pagesBtn != null) {
            pagesBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    showPagesModal(activity, dc);
                }
            });
        }

        View displayBtn = headerRoot.findViewById(R.id.editorialDisplayBtn);
        if (displayBtn != null) {
            displayBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    showReaderSettingsSheet(activity, dc, 0, onRefreshDoc);
                }
            });
        }

        View settingsBtn = headerRoot.findViewById(R.id.editorialSettingsBtn);
        if (settingsBtn != null) {
            settingsBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    showReaderSettingsSheet(activity, dc, 2, onRefreshDoc);
                }
            });
        }

        View overflowBtn = headerRoot.findViewById(R.id.editorialOverflowBtn);
        if (overflowBtn != null) {
            overflowBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    showEditorialOverflowPopup(activity, v, dc, anchor, onRefreshDoc);
                }
            });
        }
    }

    public static void updateEditorialHeaderTitle(Activity activity, DocumentController dc) {
        updateEditorialHeaderTitle(activity, dc, null);
    }

    public static void updateEditorialHeaderTitle(Activity activity, DocumentController dc, String explicitTitle) {
        if (activity == null) return;
        TextView titleTv = activity.findViewById(R.id.editorialBookTitle);
        if (titleTv == null) return;
        String title = TxtUtils.isNotEmpty(explicitTitle) ? explicitTitle : "";
        try {
            if (TxtUtils.isEmpty(title) && dc != null && dc.getCurrentBook() != null) {
                com.foobnix.dao2.FileMeta fm = com.foobnix.ui2.AppDB.get().getOrCreate(dc.getCurrentBook().getPath());
                if (fm != null && TxtUtils.isNotEmpty(fm.getTitle())) {
                    title = fm.getTitle();
                } else {
                    title = com.foobnix.pdf.info.ExtUtils.getFileNameWithoutExt(dc.getCurrentBook().getName());
                }
            }
        } catch (Exception ignored) {
        }
        if (TxtUtils.isNotEmpty(title)) {
            title = title.replace('_', ' ');
            titleTv.setText(title);
        }
    }

    public static void applyEditorialHeaderTheme(Activity activity) {
        if (activity == null) return;
        View headerRoot = activity.findViewById(R.id.editorialReaderHeader);
        if (headerRoot == null) return;
        boolean dark = !AppState.get().isDayNotInvert;
        int bg = dark ? Color.parseColor("#1D1A1C") : CREAM;
        int ink = dark ? Color.parseColor("#F5F0F1") : INK;
        int iconColor = dark ? Color.parseColor("#CFC7C9") : Color.parseColor("#555052");
        int div = dark ? Color.parseColor("#322C2F") : DIVIDER;

        headerRoot.setBackgroundColor(bg);
        View statusBarHack = activity.findViewById(R.id.systemBarHack);
        if (statusBarHack != null) {
            statusBarHack.setBackgroundColor(bg);
        }
        try {
            androidx.core.view.WindowInsetsControllerCompat wic =
                    androidx.core.view.WindowCompat.getInsetsController(activity.getWindow(), activity.getWindow().getDecorView());
            if (wic != null) {
                wic.setAppearanceLightStatusBars(!dark);
                wic.setAppearanceLightNavigationBars(!dark);
            }
        } catch (Exception ignored) {
        }
        TextView titleTv = headerRoot.findViewById(R.id.editorialBookTitle);
        if (titleTv != null) titleTv.setTextColor(ink);
        View divider = headerRoot.findViewById(R.id.editorialHeaderDivider);
        if (divider != null) divider.setBackgroundColor(div);

        int[] iconIds = {
                R.id.editorialBackBtn,
                R.id.editorialSearchBtn,
                R.id.editorialPagesBtn,
                R.id.editorialDisplayBtn,
                R.id.editorialSettingsBtn,
                R.id.editorialOverflowBtn
        };
        for (int id : iconIds) {
            ImageView iv = headerRoot.findViewById(id);
            if (iv != null) TintUtil.setTintImageNoAlpha(iv, iconColor);
        }
    }

    private static void showEditorialOverflowPopup(
            final Activity activity,
            View anchorView,
            final DocumentController dc,
            final FrameLayout dialogAnchor,
            final Runnable onRefreshDoc) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(0, Dips.dpToPx(6), 0, Dips.dpToPx(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(Dips.dpToPx(14));
        bg.setStroke(Dips.dpToPx(1), DIVIDER);
        card.setBackground(bg);
        if (Build.VERSION.SDK_INT >= 21) card.setElevation(Dips.dpToPx(10));

        final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                card, Dips.dpToPx(225), ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setOutsideTouchable(true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));

        String[] labels = {
                activity.getString(R.string.text_to_speech),
                activity.getString(R.string.ai_select_voice_title),
                activity.getString(R.string.bookmarks),
                activity.getString(R.string.content_of_book),
                activity.getString(R.string.editorial_tab_audio)
        };
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView row = new TextView(activity);
            row.setText(labels[i]);
            row.setTypeface(Typeface.SERIF, Typeface.NORMAL);
            row.setTextSize(14.5f);
            row.setTextColor(INK);
            row.setPadding(Dips.dpToPx(18), Dips.dpToPx(12), Dips.dpToPx(18), Dips.dpToPx(12));
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    popup.dismiss();
                    if (idx == 0 && dc != null) {
                        com.foobnix.tts.TTSService.playPause(activity, dc);
                    } else if (idx == 1) {
                        VoiceSelectorDialog.show(activity, dc, null);
                    } else if (idx == 2) {
                        showBookmarksModal(activity, dc, null);
                    } else if (idx == 3 && dc != null && dialogAnchor != null) {
                        DragingDialogs.dialogShowContent(dialogAnchor, dc);
                    } else if (idx == 4) {
                        showReaderSettingsSheet(activity, dc, 1, onRefreshDoc);
                    }
                }
            });
            card.addView(row);
        }
        popup.showAsDropDown(anchorView, -Dips.dpToPx(180), Dips.dpToPx(4));
    }
}
