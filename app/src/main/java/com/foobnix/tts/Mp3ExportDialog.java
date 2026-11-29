package com.foobnix.tts;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import com.foobnix.LibreraApp;
import com.foobnix.android.utils.Dips;
import com.foobnix.android.utils.LOG;
import com.foobnix.android.utils.TxtUtils;
import com.foobnix.dao2.FileMeta;
import com.foobnix.model.AppSP;
import com.foobnix.model.AppState;
import com.foobnix.pdf.info.model.BookCSS;
import com.foobnix.pdf.info.wrapper.DocumentController;
import com.foobnix.sys.ImageExtractor;
import com.foobnix.ui2.AppDB;

import org.ebookdroid.core.codec.CodecDocument;

import java.io.File;
import java.util.List;
import java.util.Locale;

/**
 * Warm Editorial Rose dialog for configuring & running parallel batch MP3 audiobook export
 * from either the Reader Audio tab or the Library book menu.
 */
public final class Mp3ExportDialog {

    private static final int COLOR_SURFACE = Color.parseColor("#FFFDFC");
    private static final int COLOR_BG_ALT = Color.parseColor("#FAF6F3");
    private static final int COLOR_BORDER = Color.parseColor("#EBE3DF");
    private static final int COLOR_INK = Color.parseColor("#1C191A");
    private static final int COLOR_INK_SEC = Color.parseColor("#6E6668");
    private static final int COLOR_ACCENT = Color.parseColor("#C87D87");
    private static final int COLOR_ACCENT_DARK = Color.parseColor("#B06570");
    private static final int COLOR_ACCENT_SOFT = Color.parseColor("#F5E6E8");

    private Mp3ExportDialog() {
    }

    public static void showForReader(final Activity activity, final DocumentController controller) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        String bookPath = (controller != null && controller.getCurrentBook() != null)
                ? controller.getCurrentBook().getPath()
                : AppSP.get().lastBookPath;
        if (TxtUtils.isEmpty(bookPath)) {
            return;
        }
        String title = controller != null ? controller.getTitle() : new File(bookPath).getName();
        int totalPages = controller != null
                ? Math.max(1, controller.getPageCount())
                : Math.max(1, AppSP.get().lastBookPageCount);
        int currentPage1 = controller != null
                ? Math.max(1, controller.getCurentPageFirst1())
                : Math.max(1, AppSP.get().lastBookPage + 1);
        CodecDocument sharedDoc = controller != null ? controller.getCodecDocument() : null;
        showInternal(activity, bookPath, title, totalPages, currentPage1, sharedDoc, totalPages > 0);
    }

    public static void showForBookFile(final Activity activity, final File bookFile) {
        if (activity == null || activity.isFinishing() || bookFile == null) {
            return;
        }
        String path = bookFile.getAbsolutePath();
        String title = bookFile.getName();
        try {
            FileMeta meta = AppDB.get().getOrCreate(path);
            if (meta != null && TxtUtils.isNotEmpty(meta.getTitle())) {
                title = meta.getTitle();
            }
        } catch (Throwable ignored) {}
        showInternal(activity, path, title, 1, 1, null, false);
    }

    private static void showInternal(
            final Activity activity,
            final String bookPath,
            final String bookTitle,
            final int initialTotalPages,
            final int initialCurrentPage1,
            final CodecDocument sharedDoc,
            final boolean pageCountKnown) {

        final boolean ru = GemmaVoicePersona.isRussianLocale(activity);
        final Handler ui = new Handler(Looper.getMainLooper());
        final int[] totalPagesHolder = new int[]{Math.max(1, initialTotalPages)};
        final boolean[] allPagesMode = new boolean[]{true};

        String curBgMode = AppState.get().ttsBgMusicMode;
        boolean defaultBgOn = AppState.get().ttsBgMusicEnabled
                && !NarratorMusicCatalog.MODE_OFF.equalsIgnoreCase(curBgMode)
                && !NarratorMusicCatalog.TRACK_NONE.equalsIgnoreCase(curBgMode);
        final String[] chosenBgMode = new String[]{
                defaultBgOn && TxtUtils.isNotEmpty(curBgMode) ? curBgMode : NarratorMusicCatalog.MODE_AUTO
        };

        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(true);

        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(Dips.dpToPx(20), Dips.dpToPx(18), Dips.dpToPx(20), Dips.dpToPx(18));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(COLOR_SURFACE);
        cardBg.setCornerRadius(Dips.dpToPx(24));
        cardBg.setStroke(Dips.dpToPx(1), COLOR_BORDER);
        root.setBackground(cardBg);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Title header
        TextView headerTv = new TextView(activity);
        headerTv.setText(ru ? "Скачать аудиокнигу (MP3)" : "Download Audiobook (MP3)");
        headerTv.setTextColor(COLOR_INK);
        headerTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        headerTv.setTypeface(Typeface.SERIF, Typeface.BOLD);
        root.addView(headerTv);

        final TextView subtitleTv = new TextView(activity);
        subtitleTv.setText(bookTitle + (pageCountKnown
                ? (ru ? " · " + totalPagesHolder[0] + " стр." : " · " + totalPagesHolder[0] + " pages")
                : (ru ? " · подсчёт страниц…" : " · counting pages…")));
        subtitleTv.setTextColor(COLOR_INK_SEC);
        subtitleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Dips.dpToPx(4);
        subLp.bottomMargin = Dips.dpToPx(14);
        root.addView(subtitleTv, subLp);

        // ================= CONFIG VIEW =================
        final LinearLayout configContainer = new LinearLayout(activity);
        configContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(configContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView rangeLabel = makeSectionLabel(activity,
                ru ? "СТРАНИЦЫ ДЛЯ ЭКСПОРТА" : "PAGES TO EXPORT");
        configContainer.addView(rangeLabel);

        LinearLayout modeRow = new LinearLayout(activity);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams modeRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        modeRowLp.topMargin = Dips.dpToPx(6);
        modeRowLp.bottomMargin = Dips.dpToPx(10);
        configContainer.addView(modeRow, modeRowLp);

        final TextView allPagesChip = makeModeChip(activity,
                ru ? ("Все страницы (1–" + totalPagesHolder[0] + ")")
                        : ("All pages (1–" + totalPagesHolder[0] + ")"),
                true);
        final TextView customRangeChip = makeModeChip(activity,
                ru ? "Диапазон страниц" : "Page range",
                false);

        LinearLayout.LayoutParams chipLp1 = new LinearLayout.LayoutParams(
                0, Dips.dpToPx(38), 1f);
        chipLp1.rightMargin = Dips.dpToPx(6);
        LinearLayout.LayoutParams chipLp2 = new LinearLayout.LayoutParams(
                0, Dips.dpToPx(38), 1f);
        chipLp2.leftMargin = Dips.dpToPx(6);
        modeRow.addView(allPagesChip, chipLp1);
        modeRow.addView(customRangeChip, chipLp2);

        final LinearLayout rangeInputsRow = new LinearLayout(activity);
        rangeInputsRow.setOrientation(LinearLayout.HORIZONTAL);
        rangeInputsRow.setGravity(Gravity.CENTER_VERTICAL);
        rangeInputsRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams rangeInLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rangeInLp.bottomMargin = Dips.dpToPx(12);
        configContainer.addView(rangeInputsRow, rangeInLp);

        TextView fromLbl = new TextView(activity);
        fromLbl.setText(ru ? "От стр.:" : "From:");
        fromLbl.setTextColor(COLOR_INK_SEC);
        fromLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        rangeInputsRow.addView(fromLbl);

        final EditText fromInput = makeNumberInput(activity, String.valueOf(initialCurrentPage1));
        LinearLayout.LayoutParams inLp1 = new LinearLayout.LayoutParams(
                0, Dips.dpToPx(40), 1f);
        inLp1.leftMargin = Dips.dpToPx(8);
        inLp1.rightMargin = Dips.dpToPx(12);
        rangeInputsRow.addView(fromInput, inLp1);

        TextView toLbl = new TextView(activity);
        toLbl.setText(ru ? "До стр.:" : "To:");
        toLbl.setTextColor(COLOR_INK_SEC);
        toLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        rangeInputsRow.addView(toLbl);

        final EditText toInput = makeNumberInput(activity, String.valueOf(totalPagesHolder[0]));
        LinearLayout.LayoutParams inLp2 = new LinearLayout.LayoutParams(
                0, Dips.dpToPx(40), 1f);
        inLp2.leftMargin = Dips.dpToPx(8);
        rangeInputsRow.addView(toInput, inLp2);

        allPagesChip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                allPagesMode[0] = true;
                styleModeChip(allPagesChip, true);
                styleModeChip(customRangeChip, false);
                rangeInputsRow.setVisibility(View.GONE);
            }
        });
        customRangeChip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                allPagesMode[0] = false;
                styleModeChip(allPagesChip, false);
                styleModeChip(customRangeChip, true);
                rangeInputsRow.setVisibility(View.VISIBLE);
            }
        });

        // Feature toggles section (strictly optional — never forced!)
        TextView optsLabel = makeSectionLabel(activity,
                ru ? "ОБРАБОТКА И АТМОСФЕРА (ПО ВЫБОРУ)" : "PROCESSING & ATMOSPHERE (OPTIONAL)");
        LinearLayout.LayoutParams optsLblLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        optsLblLp.topMargin = Dips.dpToPx(4);
        optsLblLp.bottomMargin = Dips.dpToPx(6);
        configContainer.addView(optsLabel, optsLblLp);

        final Switch gemmaSwitch = new Switch(activity);
        gemmaSwitch.setChecked(AppState.get().ttsUseGemma);
        configContainer.addView(makeToggleRow(
                activity,
                ru ? "Умный пересказ формул и схем с ИИ" : "AI Adaptation (math, tables & figures)",
                ru ? "Если выключено — быстрый прямой синтез текста без ИИ"
                        : "When off — fast direct text synthesis without AI",
                gemmaSwitch));

        final LinearLayout aiModelRow = new LinearLayout(activity);
        aiModelRow.setOrientation(LinearLayout.HORIZONTAL);
        aiModelRow.setVisibility(gemmaSwitch.isChecked() ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams aiModelRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aiModelRowLp.bottomMargin = Dips.dpToPx(8);
        configContainer.addView(aiModelRow, aiModelRowLp);

        boolean initGemma = GemmaPageReader.isGemmaProviderActive();
        final TextView exportGlmChip = makeModeChip(activity, "✦ GLM-4.7 + Vision", !initGemma);
        final TextView exportGemmaChip = makeModeChip(activity, "✦ Gemma 4 26B", initGemma);
        LinearLayout.LayoutParams emLp1 = new LinearLayout.LayoutParams(0, Dips.dpToPx(36), 1f);
        emLp1.rightMargin = Dips.dpToPx(5);
        LinearLayout.LayoutParams emLp2 = new LinearLayout.LayoutParams(0, Dips.dpToPx(36), 1f);
        emLp2.leftMargin = Dips.dpToPx(5);
        aiModelRow.addView(exportGlmChip, emLp1);
        aiModelRow.addView(exportGemmaChip, emLp2);

        exportGlmChip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                GemmaPageReader.setActiveProvider(AppState.AI_PROVIDER_ZAI);
                AppState.get().save(activity);
                styleModeChip(exportGlmChip, true);
                styleModeChip(exportGemmaChip, false);
            }
        });
        exportGemmaChip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                GemmaPageReader.setActiveProvider(AppState.AI_PROVIDER_GEMMA);
                AppState.get().save(activity);
                styleModeChip(exportGlmChip, false);
                styleModeChip(exportGemmaChip, true);
            }
        });
        gemmaSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                aiModelRow.setVisibility(isChecked ? View.VISIBLE : View.GONE);
            }
        });

        final VoiceFilterEngine.Params savedVf =
                VoiceFilterEngine.Params.inferFromPrompt(AppState.get().ttsGemmaPrompt);
        final Switch vfSwitch = new Switch(activity);
        vfSwitch.setChecked(!savedVf.isDspNeutral());
        configContainer.addView(makeToggleRow(
                activity,
                ru ? "Студийный тембр голоса (DSP)" : "Studio Voice Timbre Filter (DSP)",
                ru ? "Применить ваши настройки тембра и эквалайзера"
                        : "Apply your configured vocal timbre & studio EQ",
                vfSwitch));

        final Switch bgMusicSwitch = new Switch(activity);
        bgMusicSwitch.setChecked(defaultBgOn);
        configContainer.addView(makeToggleRow(
                activity,
                ru ? "Фоновая музыка" : "Background Music",
                ru ? "Если выключено — чистый голос без фоновой музыки"
                        : "When off — pure voice with zero background music",
                bgMusicSwitch));

        final TextView musicTrackBtn = new TextView(activity);
        musicTrackBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        musicTrackBtn.setTextColor(COLOR_INK);
        musicTrackBtn.setPadding(Dips.dpToPx(12), Dips.dpToPx(9), Dips.dpToPx(12), Dips.dpToPx(9));
        GradientDrawable mtBg = new GradientDrawable();
        mtBg.setColor(COLOR_BG_ALT);
        mtBg.setCornerRadius(Dips.dpToPx(12));
        mtBg.setStroke(Dips.dpToPx(1), COLOR_BORDER);
        musicTrackBtn.setBackground(mtBg);
        updateMusicTrackBtnLabel(activity, musicTrackBtn, chosenBgMode[0], ru);
        musicTrackBtn.setVisibility(defaultBgOn ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams mtLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mtLp.topMargin = Dips.dpToPx(4);
        mtLp.bottomMargin = Dips.dpToPx(8);
        configContainer.addView(musicTrackBtn, mtLp);

        bgMusicSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                musicTrackBtn.setVisibility(isChecked ? View.VISIBLE : View.GONE);
            }
        });
        musicTrackBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showTrackPickerPopup(activity, ru, chosenBgMode, musicTrackBtn);
            }
        });

        TextView batchBadge = new TextView(activity);
        batchBadge.setText(ru
                ? "⚡ Параллельная пакетная генерация (6 потоков синтеза одновременно)"
                : "⚡ Parallel batch synthesis (6 concurrent audio workers)");
        batchBadge.setTextColor(COLOR_ACCENT_DARK);
        batchBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.topMargin = Dips.dpToPx(6);
        badgeLp.bottomMargin = Dips.dpToPx(14);
        configContainer.addView(batchBadge, badgeLp);

        LinearLayout actionRow = new LinearLayout(activity);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        configContainer.addView(actionRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView cancelConfigBtn = makeActionButton(activity, ru ? "Отмена" : "Cancel", false);
        final TextView startExportBtn = makeActionButton(
                activity, ru ? "⬇ Скачать MP3" : "⬇ Download MP3", true);
        startExportBtn.setId(com.foobnix.pdf.info.R.id.ttsExportMp3ConfirmBtn);
        LinearLayout.LayoutParams startLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Dips.dpToPx(42));
        startLp.leftMargin = Dips.dpToPx(10);
        actionRow.addView(cancelConfigBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Dips.dpToPx(42)));
        actionRow.addView(startExportBtn, startLp);

        // ================= PROGRESS / LOADING VIEW =================
        final LinearLayout progressContainer = new LinearLayout(activity);
        progressContainer.setOrientation(LinearLayout.VERTICAL);
        progressContainer.setVisibility(View.GONE);
        root.addView(progressContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView pageProgressTitle = new TextView(activity);
        pageProgressTitle.setId(com.foobnix.pdf.info.R.id.ttsExportMp3ProgressText);
        pageProgressTitle.setTextColor(COLOR_INK);
        pageProgressTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        pageProgressTitle.setTypeface(Typeface.DEFAULT_BOLD);
        progressContainer.addView(pageProgressTitle);

        final TextView stageSubTv = new TextView(activity);
        stageSubTv.setTextColor(COLOR_INK_SEC);
        stageSubTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        LinearLayout.LayoutParams stSubLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stSubLp.topMargin = Dips.dpToPx(4);
        stSubLp.bottomMargin = Dips.dpToPx(12);
        progressContainer.addView(stageSubTv, stSubLp);

        final ProgressBar progressBar = new ProgressBar(
                activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Dips.dpToPx(10));
        pbLp.bottomMargin = Dips.dpToPx(16);
        progressContainer.addView(progressBar, pbLp);

        final LinearLayout progressBtnRow = new LinearLayout(activity);
        progressBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        progressBtnRow.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        progressContainer.addView(progressBtnRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView shareResultBtn = makeActionButton(
                activity, ru ? "Поделиться MP3" : "Share MP3", false);
        shareResultBtn.setVisibility(View.GONE);
        final TextView stopOrCloseBtn = makeActionButton(
                activity, ru ? "Остановить" : "Stop", true);
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Dips.dpToPx(42));
        closeLp.leftMargin = Dips.dpToPx(10);
        progressBtnRow.addView(shareResultBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Dips.dpToPx(42)));
        progressBtnRow.addView(stopOrCloseBtn, closeLp);

        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setView(scroll)
                .create();
        dialog.setCanceledOnTouchOutside(false);

        final Mp3BookExporter.ExportHandle[] activeHandle = new Mp3BookExporter.ExportHandle[]{null};
        final File[] finishedFile = new File[]{null};

        // Resolve page count asynchronously when opened from Library
        if (!pageCountKnown) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    CodecDocument tmpDoc = null;
                    try {
                        tmpDoc = ImageExtractor.singleCodecContext(bookPath, "");
                        if (tmpDoc != null) {
                            int w = AppSP.get().lastBookWidth > 0 ? AppSP.get().lastBookWidth : 1080;
                            int h = AppSP.get().lastBookHeight > 0 ? AppSP.get().lastBookHeight : 1920;
                            final int count = Math.max(1, tmpDoc.getPageCount(w, h, BookCSS.get().fontSizeSp));
                            ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    totalPagesHolder[0] = count;
                                    subtitleTv.setText(bookTitle + (ru ? " · " + count + " стр." : " · " + count + " pages"));
                                    allPagesChip.setText(ru
                                            ? ("Все страницы (1–" + count + ")")
                                            : ("All pages (1–" + count + ")"));
                                    toInput.setText(String.valueOf(count));
                                }
                            });
                        }
                    } catch (Throwable t) {
                        LOG.e(t);
                    } finally {
                        if (tmpDoc != null) {
                            try { tmpDoc.recycle(); } catch (Throwable ignored) {}
                        }
                    }
                }
            }, "Mp3PageCountProbe").start();
        }

        cancelConfigBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });

        startExportBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int total = Math.max(1, totalPagesHolder[0]);
                int s1 = 1;
                int e1 = total;
                if (!allPagesMode[0]) {
                    s1 = parsePositiveInt(fromInput.getText().toString(), 1);
                    e1 = parsePositiveInt(toInput.getText().toString(), total);
                }
                int[] clamped = Mp3BookExporter.clampPageRange(s1, e1, total);
                final int start1 = clamped[0];
                final int end1 = clamped[1];

                File outFile = Mp3BookExporter.buildDefaultOutputFile(
                        activity, bookPath, bookTitle, start1, end1, total);

                Mp3BookExporter.ExportOptions opts = new Mp3BookExporter.ExportOptions(
                        bookPath,
                        bookTitle,
                        start1,
                        end1,
                        gemmaSwitch.isChecked(),      // Strictly respects user toggle!
                        AppState.get().ttsGemmaPrompt,
                        AppState.get().ttsCleanText,
                        AppState.get().ttsEdgeVoice,
                        AppState.get().ttsSpeed,
                        AppState.get().ttsPitch,
                        vfSwitch.isChecked(),         // Strictly respects user toggle!
                        savedVf,
                        bgMusicSwitch.isChecked(),    // Strictly respects user toggle!
                        chosenBgMode[0],
                        AppState.get().ttsBgMusicVolume,
                        outFile);

                configContainer.setVisibility(View.GONE);
                progressContainer.setVisibility(View.VISIBLE);
                pageProgressTitle.setText(ru
                        ? ("Обрабатывается страница " + start1 + " из " + end1)
                        : ("Processing page " + start1 + " of " + end1));
                stageSubTv.setText(ru
                        ? "Запуск параллельной пакетной генерации…"
                        : "Starting parallel batch synthesis…");
                progressBar.setProgress(2);

                final long exportStartedAtMs = System.currentTimeMillis();
                activeHandle[0] = Mp3BookExporter.startExportAsync(
                        LibreraApp.context != null ? LibreraApp.context : activity.getApplicationContext(),
                        sharedDoc,
                        opts,
                        new Mp3BookExporter.ProgressListener() {
                            @Override
                            public void onProgress(
                                    final int currentPage1,
                                    final int sp1,
                                    final int ep1,
                                    final int completedPages,
                                    final int totalPagesToProcess,
                                    final String stageMessage) {
                                ui.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        pageProgressTitle.setText(ru
                                                ? ("Обрабатывается страница " + currentPage1
                                                        + " (диапазон " + sp1 + "–" + ep1 + ")")
                                                : ("Processing page " + currentPage1
                                                        + " (range " + sp1 + "–" + ep1 + ")"));
                                        String telemetry = "";
                                        if (completedPages > 0 && completedPages < totalPagesToProcess) {
                                            long elapsedMs = Math.max(250L, System.currentTimeMillis() - exportStartedAtMs);
                                            double msPerPage = elapsedMs / (double) completedPages;
                                            long remMs = Math.round(msPerPage * (totalPagesToProcess - completedPages));
                                            telemetry = ru
                                                    ? ("\nОсталось ~" + Mp3BookExporter.formatDurationSec(remMs)
                                                            + " · готово " + completedPages + "/" + totalPagesToProcess)
                                                    : ("\nETA ~" + Mp3BookExporter.formatDurationSec(remMs)
                                                            + " · done " + completedPages + "/" + totalPagesToProcess);
                                        }
                                        stageSubTv.setText(stageMessage + telemetry);
                                        int pct = Math.min(99, Math.max(4,
                                                (int) Math.round((completedPages * 100.0) / Math.max(1, totalPagesToProcess))));
                                        progressBar.setProgress(pct);
                                    }
                                });
                            }

                            @Override
                            public void onCompleted(final File outputFile, final int exportedPages, final long elapsedMs) {
                                ui.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        activeHandle[0] = null;
                                        finishedFile[0] = outputFile;
                                        progressBar.setProgress(100);
                                        long kb = Math.max(1L, outputFile.length() / 1024L);
                                        String sizeLabel = kb >= 1024L
                                                ? String.format(Locale.US, "%.1f MB", kb / 1024.0)
                                                : (kb + " KB");
                                        pageProgressTitle.setText(ru
                                                ? ("✓ Готово! Сохранено страниц: " + exportedPages)
                                                : ("✓ Done! Exported pages: " + exportedPages));
                                        stageSubTv.setText(outputFile.getAbsolutePath()
                                                + "\n" + sizeLabel + " · " + Mp3BookExporter.formatDurationSec(elapsedMs));
                                        stopOrCloseBtn.setText(ru ? "Готово" : "Done");
                                        shareResultBtn.setVisibility(View.VISIBLE);
                                    }
                                });
                            }

                            @Override
                            public void onCancelled() {
                                ui.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        activeHandle[0] = null;
                                        Toast.makeText(activity,
                                                ru ? "Экспорт MP3 отменён" : "MP3 export cancelled",
                                                Toast.LENGTH_SHORT).show();
                                        if (dialog.isShowing()) {
                                            dialog.dismiss();
                                        }
                                    }
                                });
                            }

                            @Override
                            public void onError(final String message) {
                                ui.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        activeHandle[0] = null;
                                        pageProgressTitle.setText(ru ? "Не удалось завершить экспорт" : "Export failed");
                                        stageSubTv.setText(message);
                                        stopOrCloseBtn.setText(ru ? "Закрыть" : "Close");
                                    }
                                });
                            }
                        });
            }
        });

        stopOrCloseBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (activeHandle[0] != null) {
                    activeHandle[0].cancel();
                } else {
                    dialog.dismiss();
                }
            }
        });

        shareResultBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (finishedFile[0] == null || !finishedFile[0].exists()) {
                    return;
                }
                try {
                    com.foobnix.pdf.info.ExtUtils.sendFileTo(activity, finishedFile[0]);
                } catch (Throwable t) {
                    LOG.e(t);
                    Toast.makeText(activity, finishedFile[0].getAbsolutePath(), Toast.LENGTH_LONG).show();
                }
            }
        });

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (activeHandle[0] != null) {
                    activeHandle[0].cancel();
                }
            }
        });

        dialog.show();
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        }
    }

    private static void showTrackPickerPopup(
            final Activity activity,
            final boolean ru,
            final String[] chosenBgMode,
            final TextView musicTrackBtn) {
        final List<NarratorMusicCatalog.Track> catalog = NarratorMusicCatalog.getCatalog();
        final String[] labels = new String[catalog.size() + 1];
        labels[0] = ru ? "✨ Автоподбор под настроение текста" : "✨ Auto-match book mood";
        for (int i = 0; i < catalog.size(); i++) {
            NarratorMusicCatalog.Track t = catalog.get(i);
            labels[i + 1] = "♪ " + t.getTitle(ru) + " (" + t.artist + ")";
        }
        new AlertDialog.Builder(activity)
                .setTitle(ru ? "Выберите фоновую музыку" : "Choose Background Music")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            chosenBgMode[0] = NarratorMusicCatalog.MODE_AUTO;
                        } else {
                            chosenBgMode[0] = catalog.get(which - 1).id;
                        }
                        updateMusicTrackBtnLabel(activity, musicTrackBtn, chosenBgMode[0], ru);
                    }
                })
                .show();
    }

    private static void updateMusicTrackBtnLabel(Context ctx, TextView tv, String mode, boolean ru) {
        if (NarratorMusicCatalog.MODE_AUTO.equalsIgnoreCase(mode)) {
            tv.setText(ru ? "♪ Мелодия: Автоподбор ▾" : "♪ Track: Auto-match ▾");
        } else {
            NarratorMusicCatalog.Track t = NarratorMusicCatalog.getTrack(mode);
            String title = t != null ? t.getTitle(ru) : mode;
            tv.setText((ru ? "♪ Мелодия: " : "♪ Track: ") + title + " ▾");
        }
    }

    private static TextView makeSectionLabel(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(COLOR_INK_SEC);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private static TextView makeModeChip(Context ctx, String text, boolean active) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        styleModeChip(tv, active);
        return tv;
    }

    private static void styleModeChip(TextView tv, boolean active) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(Dips.dpToPx(12));
        if (active) {
            bg.setColor(COLOR_ACCENT_SOFT);
            bg.setStroke(Dips.dpToPx(2), COLOR_ACCENT);
            tv.setTextColor(COLOR_ACCENT_DARK);
        } else {
            bg.setColor(COLOR_BG_ALT);
            bg.setStroke(Dips.dpToPx(1), COLOR_BORDER);
            tv.setTextColor(COLOR_INK_SEC);
        }
        tv.setBackground(bg);
    }

    private static EditText makeNumberInput(Context ctx, String initial) {
        EditText et = new EditText(ctx);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setText(initial);
        et.setTextColor(COLOR_INK);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        et.setGravity(Gravity.CENTER);
        et.setPadding(Dips.dpToPx(8), Dips.dpToPx(4), Dips.dpToPx(8), Dips.dpToPx(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_BG_ALT);
        bg.setCornerRadius(Dips.dpToPx(10));
        bg.setStroke(Dips.dpToPx(1), COLOR_BORDER);
        et.setBackground(bg);
        return et;
    }

    private static LinearLayout makeToggleRow(
            Context ctx,
            String title,
            String subtitle,
            Switch sw) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Dips.dpToPx(12), Dips.dpToPx(10), Dips.dpToPx(12), Dips.dpToPx(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_BG_ALT);
        bg.setCornerRadius(Dips.dpToPx(14));
        bg.setStroke(Dips.dpToPx(1), COLOR_BORDER);
        row.setBackground(bg);

        LinearLayout textCol = new LinearLayout(ctx);
        textCol.setOrientation(LinearLayout.VERTICAL);
        TextView t1 = new TextView(ctx);
        t1.setText(title);
        t1.setTextColor(COLOR_INK);
        t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        t1.setTypeface(Typeface.DEFAULT_BOLD);
        textCol.addView(t1);

        TextView t2 = new TextView(ctx);
        t2.setText(subtitle);
        t2.setTextColor(COLOR_INK_SEC);
        t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        textCol.addView(t2);

        row.addView(textCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(sw, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = Dips.dpToPx(8);
        row.setLayoutParams(rowLp);
        return row;
    }

    private static TextView makeActionButton(Context ctx, String text, boolean primary) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(Dips.dpToPx(18), 0, Dips.dpToPx(18), 0);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(Dips.dpToPx(14));
        if (primary) {
            bg.setColor(COLOR_ACCENT);
            tv.setTextColor(Color.WHITE);
        } else {
            bg.setColor(COLOR_BG_ALT);
            bg.setStroke(Dips.dpToPx(1), COLOR_BORDER);
            tv.setTextColor(COLOR_INK);
        }
        tv.setBackground(bg);
        return tv;
    }

    private static int parsePositiveInt(String raw, int fallback) {
        if (raw == null) return fallback;
        try {
            int v = Integer.parseInt(raw.trim());
            return v > 0 ? v : fallback;
        } catch (Throwable t) {
            return fallback;
        }
    }
}
