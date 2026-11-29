package com.foobnix.tts;

import android.annotation.TargetApi;
import android.app.Activity;
import android.app.PendingIntent;
import android.app.PendingIntent.CanceledException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateFormat;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.MenuItem.OnMenuItemClickListener;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.SeekBar;
import android.widget.SeekBar.OnSeekBarChangeListener;
import android.widget.TextView;
import android.widget.Toast;

import com.foobnix.android.utils.Apps;
import com.foobnix.android.utils.Dips;
import com.foobnix.android.utils.LOG;
import com.foobnix.android.utils.TxtUtils;
import com.foobnix.model.AppBookmark;
import com.foobnix.model.AppState;
import com.foobnix.pdf.info.Android6;
import com.foobnix.pdf.info.BookmarksData;
import com.foobnix.pdf.info.R;
import com.foobnix.pdf.info.TintUtil;
import com.foobnix.pdf.info.model.BookCSS;
import com.foobnix.pdf.info.view.DragingDialogs;
import com.foobnix.pdf.info.view.MyPopupMenu;
import com.foobnix.pdf.info.wrapper.DocumentController;
import com.foobnix.sys.TempHolder;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.io.File;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Hybrid Editorial + ElevenLabs AI Audio Player Dock.
 * Displays:
 * - Dusty-rose page progress scrubber + "28 / 928" & "[2.9%]" + sleep timer status
 * - 5-button transport row: Sleep Moon | Prev | Large Circle Play/Pause | Next | Speed (1.0x)
 * - Narrator & Persona bar: AI Sparkle Settings | Interactive Persona/Voice Pill | Quick Bookmark | Close
 */
public class TTSControlsView extends FrameLayout {

    Handler handler;
    private View view;
    private View ttsHybridRoot;
    private View ttsSheetHandle;
    private ImageView ttsPlayPause;
    private ImageView ttsLiveTalkBtn;
    private View ttsLiveTalkStrip;
    private View ttsLivePulseDot;
    private TextView ttsLiveStateLabel;
    private TextView ttsLiveSubtitleText;
    private View ttsMicLockBtn;
    private ImageView ttsMicLockIcon;
    private TextView ttsMicLockLabel;
    private ImageView ttsDialog;
    private ImageView ttsSleepButton;
    private ImageView ttsQuickBookmark;
    private ImageView ttsStop;
    private ImageView ttsPrev;
    private ImageView ttsNext;
    private ImageView ttsPrevPageBtn;
    private ImageView ttsNextPageBtn;
    private ImageView ttsFullscreenBtn;
    private TextView ttsSpeedPill;
    private View ttsPersonaPill;
    private TextView ttsPersonaAvatar;
    private TextView ttsPersonaName;
    private View ttsBookProgressSection;
    private SeekBar ttsPageSeek;
    private TextView ttsPageCounterText;
    private TextView ttsTimerStatusText;
    private TextView ttsPercentText;

    private DocumentController controller;
    private Runnable dialogRunnable;

    private View layoutMp3;
    private SeekBar seekMp3;
    private TextView seekCurrent;
    private TextView seekMax;
    private TextView trackName;
    private ImageView ttsPrevTrack;
    private ImageView ttsNextTrack;
    private int colorTint;
    private boolean compactDialogMode = false;

    Runnable update = new Runnable() {
        @Override
        public void run() {
            try {
                applyHybridTheme();

                if (TTSEngine.get().isMp3()) {
                    initMp3();
                    if (TTSEngine.get().mp != null) {
                        seekCurrent.setText(TxtUtils.getMp3TimeString(TTSEngine.get().mp.getCurrentPosition()));
                        seekMax.setText(TxtUtils.getMp3TimeString(TTSEngine.get().mp.getDuration()));
                        seekMp3.setMax(TTSEngine.get().mp.getDuration());
                        seekMp3.setProgress(TTSEngine.get().mp.getCurrentPosition());
                        udateButtons();
                    }
                } else {
                    if (layoutMp3 != null) layoutMp3.setVisibility(View.GONE);
                    if (trackName != null) trackName.setVisibility(View.GONE);
                }

                boolean playing = TTSEngine.get().isPlaying() && !GemmaLiveTalkController.get().isActive();
                LOG.d("TtsStatus-isPlaying", playing);
                ttsPlayPause.setImageResource(playing ? R.drawable.glyphicons_174_pause : R.drawable.glyphicons_175_play);
                TintUtil.setTintImageNoAlpha(ttsPlayPause, Color.WHITE);

                refreshSpeedAndPersona();
                refreshBookProgress();
                refreshSleepTimerState();
                refreshLiveTalkState();
            } catch (Exception e) {
                LOG.e(e);
            }
        }
    };

    @Override
    public void setBackgroundColor(int color) {
        if (color == Color.TRANSPARENT) {
            compactDialogMode = true;
            if (ttsHybridRoot != null) {
                ttsHybridRoot.setBackgroundColor(Color.TRANSPARENT);
                ttsHybridRoot.setElevation(0f);
                ttsHybridRoot.setPadding(Dips.dpToPx(4), Dips.dpToPx(4), Dips.dpToPx(4), Dips.dpToPx(4));
            }
            if (ttsSheetHandle != null) {
                ttsSheetHandle.setVisibility(View.GONE);
            }
            if (ttsBookProgressSection != null) {
                ttsBookProgressSection.setVisibility(View.GONE);
            }
        }
    }

    @TargetApi(Build.VERSION_CODES.JELLY_BEAN)
    public TTSControlsView(final Context context, AttributeSet attrs) {
        super(context, attrs);
        setTag("no_tint");

        view = LayoutInflater.from(getContext()).inflate(R.layout.tts_mp3_line, this, false);
        view.setTag("no_tint");
        addView(view);

        handler = new Handler(Looper.getMainLooper());

        ttsHybridRoot = view.findViewById(R.id.ttsHybridRoot);
        ttsSheetHandle = view.findViewById(R.id.ttsSheetHandle);
        ttsStop = (ImageView) view.findViewById(R.id.ttsStop);
        ttsPlayPause = (ImageView) view.findViewById(R.id.ttsPlay);
        ttsLiveTalkBtn = (ImageView) view.findViewById(R.id.ttsLiveTalkBtn);
        ttsLiveTalkStrip = view.findViewById(R.id.ttsLiveTalkStrip);
        ttsLivePulseDot = view.findViewById(R.id.ttsLivePulseDot);
        ttsLiveStateLabel = (TextView) view.findViewById(R.id.ttsLiveStateLabel);
        ttsLiveSubtitleText = (TextView) view.findViewById(R.id.ttsLiveSubtitleText);
        ttsMicLockBtn = view.findViewById(R.id.ttsMicLockBtn);
        ttsMicLockIcon = (ImageView) view.findViewById(R.id.ttsMicLockIcon);
        ttsMicLockLabel = (TextView) view.findViewById(R.id.ttsMicLockLabel);
        ttsNext = (ImageView) view.findViewById(R.id.ttsNext);
        ttsPrev = (ImageView) view.findViewById(R.id.ttsPrev);
        ttsPrevPageBtn = (ImageView) view.findViewById(R.id.ttsPrevPageBtn);
        ttsNextPageBtn = (ImageView) view.findViewById(R.id.ttsNextPageBtn);
        ttsFullscreenBtn = (ImageView) view.findViewById(R.id.ttsFullscreenBtn);
        ttsSleepButton = (ImageView) view.findViewById(R.id.ttsSleepButton);
        ttsSpeedPill = (TextView) view.findViewById(R.id.ttsSpeedPill);
        ttsDialog = (ImageView) view.findViewById(R.id.ttsDialog);
        ttsPersonaPill = view.findViewById(R.id.ttsPersonaPill);
        ttsPersonaAvatar = (TextView) view.findViewById(R.id.ttsPersonaAvatar);
        ttsPersonaName = (TextView) view.findViewById(R.id.ttsPersonaName);
        ttsQuickBookmark = (ImageView) view.findViewById(R.id.ttsQuickBookmark);

        ttsBookProgressSection = view.findViewById(R.id.ttsBookProgressSection);
        ttsPageSeek = (SeekBar) view.findViewById(R.id.ttsPageSeek);
        ttsPageCounterText = (TextView) view.findViewById(R.id.ttsPageCounterText);
        ttsTimerStatusText = (TextView) view.findViewById(R.id.ttsTimerStatusText);
        ttsPercentText = (TextView) view.findViewById(R.id.ttsPercentText);

        ttsPrevTrack = (ImageView) view.findViewById(R.id.ttsPrevTrack);
        ttsNextTrack = (ImageView) view.findViewById(R.id.ttsNextTrack);
        trackName = (TextView) view.findViewById(R.id.trackName);
        seekMp3 = (SeekBar) view.findViewById(R.id.seekMp3);
        seekCurrent = (TextView) view.findViewById(R.id.seekCurrent);
        seekMax = (TextView) view.findViewById(R.id.seekMax);
        layoutMp3 = view.findViewById(R.id.layoutMp3);

        ttsNext.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!TTSService.isTTSGranted(context)) {
                    return;
                }
                PendingIntent next = PendingIntent.getService(
                        context, 0,
                        new Intent(TTSNotification.TTS_NEXT, null, context, TTSService.class),
                        PendingIntent.FLAG_IMMUTABLE);
                try {
                    next.send();
                } catch (CanceledException e) {
                    LOG.d(e);
                }
            }
        });

        ttsPrev.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!TTSService.isTTSGranted(context)) {
                    return;
                }
                PendingIntent prev = PendingIntent.getService(
                        context, 0,
                        new Intent(TTSNotification.TTS_PREV, null, context, TTSService.class),
                        PendingIntent.FLAG_IMMUTABLE);
                try {
                    prev.send();
                } catch (CanceledException e) {
                    LOG.d(e);
                }
            }
        });

        ttsStop.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (GemmaLiveTalkController.get().isActive()) {
                    GemmaLiveTalkController.get().stopSession();
                }
                if (!TTSService.isTTSGranted(context)) {
                    return;
                }
                PendingIntent stopIntent = PendingIntent.getService(
                        context, 0,
                        new Intent(TTSNotification.TTS_STOP_DESTROY, null, context, TTSService.class),
                        PendingIntent.FLAG_IMMUTABLE);
                try {
                    stopIntent.send();
                } catch (CanceledException e) {
                    LOG.d(e);
                }
            }
        });

        ttsPlayPause.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (GemmaLiveTalkController.get().isActive()) {
                    GemmaLiveTalkController.get().stopSession();
                }
                if (!TTSService.isTTSGranted(context)) {
                    return;
                }
                TTSService.playPause(context, controller);
            }
        });

        if (ttsLiveTalkBtn != null) {
            ttsLiveTalkBtn.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (GemmaLiveTalkController.get().isActive()) {
                        GemmaLiveTalkController.get().stopSession();
                        refreshLiveTalkState();
                        return;
                    }
                    Activity act = controller != null ? controller.getActivity()
                            : (context instanceof Activity ? (Activity) context : null);
                    if (act != null) {
                        Android6.ensureRecordAudioPermission(act, new Runnable() {
                            @Override
                            public void run() {
                                GemmaLiveTalkController.get().startSession(context, controller);
                                refreshLiveTalkState();
                            }
                        });
                    } else {
                        GemmaLiveTalkController.get().startSession(context, controller);
                        refreshLiveTalkState();
                    }
                }
            });
        }

        if (ttsMicLockBtn != null) {
            ttsMicLockBtn.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    GemmaLiveTalkController.get().toggleMicLocked(context);
                    refreshLiveTalkState();
                }
            });
        }

        ttsPlayPause.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                TTSEngine.get().pauseMp3();
                TTSEngine.get().seekTo(0);
                return true;
            }
        });

        // Page Scrubber Seek
        if (ttsPageSeek != null) {
            ttsPageSeek.setOnSeekBarChangeListener(new OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (fromUser && controller != null) {
                        int total = Math.max(1, controller.getPageCount());
                        int page1 = Math.min(total, Math.max(1, progress + 1));
                        ttsPageCounterText.setText(page1 + " / " + total);
                        float pct = total > 0 ? (100f * page1 / total) : 0f;
                        ttsPercentText.setText(String.format(Locale.US, "[%.1f%%]", pct));
                    }
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {
                }

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                    if (AppState.get().ttsLockProgressBar) {
                        refreshBookProgress();
                        return;
                    }
                    if (controller != null) {
                        int targetPage0 = seekBar.getProgress();
                        controller.onGoToPage(targetPage0 + 1);
                        if (TTSEngine.get().isPlaying()) {
                            TTSService.playBookPage(
                                    targetPage0,
                                    controller.getCurrentBook().getPath(),
                                    "",
                                    controller.getBookWidth(),
                                    controller.getBookHeight(),
                                    BookCSS.get().fontSizeSp,
                                    controller.getTitle());
                        }
                    }
                }
            });
        }

        // Sleep Timer Button (App A + App B Moon)
        if (ttsSleepButton != null) {
            ttsSleepButton.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    PopupMenu popup = new PopupMenu(v.getContext(), v);
                    popup.getMenu().add(R.string.ai_sleep_timer_off).setOnMenuItemClickListener(new OnMenuItemClickListener() {
                        @Override
                        public boolean onMenuItemClick(MenuItem item) {
                            TempHolder.get().timerFinishTime = 0;
                            refreshSleepTimerState();
                            return false;
                        }
                    });
                    int[] mins = new int[]{10, 15, 30, 45, 60, 90, 120};
                    for (final int m : mins) {
                        String label = m + " " + context.getString(R.string.minutes).toLowerCase(Locale.getDefault());
                        popup.getMenu().add(label).setOnMenuItemClickListener(new OnMenuItemClickListener() {
                            @Override
                            public boolean onMenuItemClick(MenuItem item) {
                                AppState.get().ttsTimer = m;
                                TempHolder.get().timerFinishTime = System.currentTimeMillis() + m * 60_000L;
                                TTSService.updateTimer();
                                refreshSleepTimerState();
                                return false;
                            }
                        });
                    }
                    popup.show();
                }
            });
        }

        // Speed Multiplier Pill ("1x", "1.25x", "1.5x", ...)
        if (ttsSpeedPill != null) {
            ttsSpeedPill.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    MyPopupMenu speedMenu = new MyPopupMenu(v.getContext(), v);
                    final List<Float> speeds = Arrays.asList(0.75f, 0.9f, 1.0f, 1.15f, 1.25f, 1.5f, 1.75f, 2.0f, 2.5f);
                    for (final float spd : speeds) {
                        String label = formatSpeed(spd);
                        speedMenu.getMenu().add(label).setOnMenuItemClickListener(new OnMenuItemClickListener() {
                            @Override
                            public boolean onMenuItemClick(MenuItem item) {
                                boolean wasPlaying = TTSEngine.get().isPlaying();
                                AppState.get().ttsSpeed = spd;
                                if (controller != null && controller.getActivity() != null) {
                                    AppState.get().save(controller.getActivity());
                                }
                                refreshSpeedAndPersona();
                                if (wasPlaying && controller != null) {
                                    TTSEngine.get().stop();
                                    TTSService.playPause(context, controller);
                                }
                                return false;
                            }
                        });
                    }
                    speedMenu.show();
                }
            });
        }

        // Interactive Persona & Voice Pill -> Opens ElevenLabs-inspired Voice & Gemma Persona Selector!
        if (ttsPersonaPill != null) {
            ttsPersonaPill.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    Activity act = controller != null ? controller.getActivity()
                            : (context instanceof Activity ? (Activity) context : null);
                    if (act != null) {
                        VoiceSelectorDialog.show(act, controller, new Runnable() {
                            @Override
                            public void run() {
                                refreshSpeedAndPersona();
                            }
                        });
                    }
                }
            });
        }

        if (ttsPrevPageBtn != null) {
            ttsPrevPageBtn.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    if (controller != null) {
                        int p = Math.max(1, controller.getCurentPageFirst1() - 1);
                        controller.onGoToPage(p);
                        refreshBookProgress();
                    }
                }
            });
        }
        if (ttsNextPageBtn != null) {
            ttsNextPageBtn.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    if (controller != null) {
                        int p = Math.min(Math.max(1, controller.getPageCount()), controller.getCurentPageFirst1() + 1);
                        controller.onGoToPage(p);
                        refreshBookProgress();
                    }
                }
            });
        }
        if (ttsFullscreenBtn != null) {
            ttsFullscreenBtn.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    Activity act = controller != null ? controller.getActivity()
                            : (context instanceof Activity ? (Activity) context : null);
                    if (act != null) {
                        int mode = DocumentController.nextFullScreenMode(AppState.get().fullScreenMode);
                        AppState.get().fullScreenMode = mode;
                        DocumentController.chooseFullScreen(act, mode);
                    }
                }
            });
        }

        // Headphones icon -> Opens Reader Settings on Audio tab (09-12-12)
        if (ttsDialog != null) {
            ttsDialog.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    Activity act = controller != null ? controller.getActivity()
                            : (context instanceof Activity ? (Activity) context : null);
                    if (act != null) {
                        com.foobnix.pdf.info.view.EditorialReaderSheets.showReaderSettingsSheet(act, controller, 1, null);
                    } else if (dialogRunnable != null) {
                        dialogRunnable.run();
                    }
                }
            });
        }

        // Quick Bookmark button -> Opens Editorial Bookmarks modal on long click, saves on tap
        if (ttsQuickBookmark != null) {
            ttsQuickBookmark.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    Activity act = controller != null ? controller.getActivity()
                            : (context instanceof Activity ? (Activity) context : null);
                    if (act != null && controller != null) {
                        com.foobnix.pdf.info.view.EditorialReaderSheets.showBookmarksModal(act, controller, null);
                    }
                }
            });
        }

        if (layoutMp3 != null) layoutMp3.setVisibility(View.GONE);
        initMp3();

        ttsPrevTrack.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                String track = TTSTracks.getPrevTrack();
                if (track != null) {
                    BookCSS.get().mp3BookPath(track);
                    TTSEngine.get().loadMP3(track, true);
                    udateButtons();
                }
            }
        });

        ttsNextTrack.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                String track = TTSTracks.getNextTrack();
                if (track != null) {
                    BookCSS.get().mp3BookPath(track);
                    TTSEngine.get().loadMP3(track, true);
                    udateButtons();
                }
            }
        });

        if (TTSTracks.isMultyTracks()) {
            ttsPrevTrack.setVisibility(View.VISIBLE);
            ttsNextTrack.setVisibility(View.VISIBLE);
        } else {
            ttsPrevTrack.setVisibility(View.GONE);
            ttsNextTrack.setVisibility(View.GONE);
        }

        trackName.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                MyPopupMenu menu = new MyPopupMenu(v);
                for (final File file : TTSTracks.getAllMp3InFolder()) {
                    menu.getMenu().add(file.getName()).setOnMenuItemClickListener(new OnMenuItemClickListener() {
                        @Override
                        public boolean onMenuItemClick(MenuItem item) {
                            TTSEngine.get().stop();
                            BookCSS.get().mp3BookPath(file.getPath());
                            TTSEngine.get().loadMP3(file.getPath(), true);
                            udateButtons();
                            return false;
                        }
                    });
                }
                menu.show();
            }
        });

        Apps.accessibilityButtonSize(ttsPlayPause);
        Apps.accessibilityButtonSize(ttsNext);
        Apps.accessibilityButtonSize(ttsPrev);
        Apps.accessibilityButtonSize(ttsStop);

        applyHybridTheme();
        refreshSpeedAndPersona();
    }

    private void applyHybridTheme() {
        boolean isDark = AppState.get().appTheme == AppState.THEME_DARK
                || AppState.get().appTheme == AppState.THEME_DARK_OLED
                || !AppState.get().isDayNotInvert;

        int inkPrimary = isDark ? Color.parseColor("#F3F1F2") : Color.parseColor("#231F20");
        int inkSecondary = isDark ? Color.parseColor("#A59FA2") : Color.parseColor("#736B6D");
        int roseAccent = TintUtil.color;

        if (!compactDialogMode && ttsHybridRoot != null) {
            ttsHybridRoot.setBackgroundResource(
                    isDark ? R.drawable.bg_tts_player_sheet_dark : R.drawable.bg_tts_player_sheet);
        }
        if (ttsPersonaPill != null) {
            ttsPersonaPill.setBackgroundResource(
                    isDark ? R.drawable.bg_persona_pill_dark : R.drawable.bg_persona_pill);
        }
        if (ttsPlayPause != null) {
            GradientDrawable playCircle = new GradientDrawable();
            playCircle.setShape(GradientDrawable.OVAL);
            playCircle.setColor(isDark ? roseAccent : Color.parseColor("#302C2D"));
            ttsPlayPause.setBackground(playCircle);
            TintUtil.setTintImageNoAlpha(ttsPlayPause, Color.WHITE);
        }

        for (ImageView iv : new ImageView[]{ttsPrev, ttsNext, ttsPrevPageBtn, ttsNextPageBtn, ttsQuickBookmark}) {
            if (iv != null) {
                TintUtil.setTintImageNoAlpha(iv, inkPrimary);
            }
        }
        for (ImageView iv : new ImageView[]{ttsDialog, ttsFullscreenBtn}) {
            if (iv != null) {
                TintUtil.setTintImageNoAlpha(iv, inkSecondary);
            }
        }
        if (ttsStop != null) {
            TintUtil.setTintImageNoAlpha(ttsStop, inkSecondary);
        }
        if (ttsSpeedPill != null) {
            ttsSpeedPill.setTextColor(inkPrimary);
        }
        if (ttsPersonaName != null) {
            ttsPersonaName.setTextColor(inkPrimary);
        }
        if (ttsPageCounterText != null) {
            ttsPageCounterText.setTextColor(inkSecondary);
        }
        if (ttsPercentText != null) {
            ttsPercentText.setTextColor(inkSecondary);
        }
        if (ttsTimerStatusText != null) {
            ttsTimerStatusText.setTextColor(roseAccent);
        }
        if (ttsPageSeek != null) {
            TintUtil.setDrawableTint(ttsPageSeek.getProgressDrawable(), roseAccent, 245);
            if (Build.VERSION.SDK_INT >= 16 && ttsPageSeek.getThumb() != null) {
                TintUtil.setDrawableTint(ttsPageSeek.getThumb(), roseAccent, 255);
            }
        }
    }

    private static String formatSpeed(float spd) {
        if (Math.abs(spd - Math.round(spd)) < 0.01f) {
            return String.format(Locale.US, "%dx", Math.round(spd));
        }
        String s = String.format(Locale.US, "%.2f", spd);
        if (s.endsWith("0")) {
            s = s.substring(0, s.length() - 1);
        }
        return s + "x";
    }

    public void refreshSpeedAndPersona() {
        if (ttsSpeedPill != null) {
            ttsSpeedPill.setText(formatSpeed(AppState.get().ttsSpeed));
        }
        if (ttsPersonaName != null) {
            ttsPersonaName.setText(VoiceSelectorDialog.getActivePersonaLabel(getContext()));
        }
        if (ttsPersonaAvatar != null) {
            ttsPersonaAvatar.setText(VoiceSelectorDialog.getActiveAvatarInitials(getContext()));
        }
    }

    public void refreshBookProgress() {
        if (controller == null || ttsPageSeek == null || compactDialogMode) {
            return;
        }
        int total = Math.max(1, controller.getPageCount());
        int current1 = Math.min(total, Math.max(1, controller.getCurentPageFirst1()));
        ttsPageSeek.setMax(Math.max(0, total - 1));
        ttsPageSeek.setProgress(current1 - 1);
        if (ttsPageCounterText != null) {
            ttsPageCounterText.setText(current1 + " / " + total);
        }
        if (ttsPercentText != null) {
            float pct = total > 0 ? (100f * current1 / total) : 0f;
            ttsPercentText.setText(String.format(Locale.US, "[%.1f%%]", pct));
        }
    }

    private void refreshLiveTalkState() {
        boolean isDark = AppState.get().appTheme == AppState.THEME_DARK
                || AppState.get().appTheme == AppState.THEME_DARK_OLED
                || !AppState.get().isDayNotInvert;
        int roseAccent = TintUtil.color != 0 ? TintUtil.color : Color.parseColor("#B46973");
        int inkPrimary = isDark ? Color.parseColor("#F3F1F2") : Color.parseColor("#231F20");
        int inkSecondary = isDark ? Color.parseColor("#A59FA2") : Color.parseColor("#6E6A6B");

        GemmaLiveTalkController.State liveState = GemmaLiveTalkController.get().getState();
        boolean liveActive = liveState != GemmaLiveTalkController.State.IDLE;
        boolean micLocked = GemmaLiveTalkController.get().isMicLocked();
        String subText = GemmaLiveTalkController.get().getCurrentSubtitle();

        if (ttsLiveTalkBtn != null) {
            GradientDrawable micCircle = new GradientDrawable();
            micCircle.setShape(GradientDrawable.OVAL);
            if (liveActive) {
                micCircle.setColor(roseAccent);
                micCircle.setStroke(Dips.dpToPx(2), isDark ? Color.parseColor("#F7CBD1") : Color.parseColor("#EAD1D5"));
                ttsLiveTalkBtn.setBackground(micCircle);
                ttsLiveTalkBtn.setImageResource(R.drawable.ic_editorial_close);
                TintUtil.setTintImageNoAlpha(ttsLiveTalkBtn, Color.WHITE);
            } else {
                micCircle.setColor(isDark ? Color.parseColor("#2E282A") : Color.parseColor("#EFE5E7"));
                micCircle.setStroke(Dips.dpToPx(1), isDark ? Color.parseColor("#4C4144") : Color.parseColor("#DEC8CC"));
                ttsLiveTalkBtn.setBackground(micCircle);
                ttsLiveTalkBtn.setImageResource(R.drawable.ic_editorial_mic);
                TintUtil.setTintImageNoAlpha(ttsLiveTalkBtn, isDark ? Color.parseColor("#F3DCE0") : roseAccent);
            }
        }

        if (ttsLiveTalkStrip != null) {
            ttsLiveTalkStrip.setVisibility(liveActive ? View.VISIBLE : View.GONE);
            if (liveActive) {
                GradientDrawable stripBg = new GradientDrawable();
                stripBg.setCornerRadius(Dips.dpToPx(14));
                stripBg.setColor(isDark ? Color.parseColor("#262123") : Color.parseColor("#F6ECEE"));
                stripBg.setStroke(Dips.dpToPx(1), isDark ? Color.parseColor("#443A3D") : Color.parseColor("#E3CFD3"));
                ttsLiveTalkStrip.setBackground(stripBg);

                if (ttsLivePulseDot != null) {
                    GradientDrawable dot = new GradientDrawable();
                    dot.setShape(GradientDrawable.OVAL);
                    int dotCol = liveState == GemmaLiveTalkController.State.LISTENING
                            ? Color.parseColor("#C95163")
                            : (liveState == GemmaLiveTalkController.State.THINKING
                            ? Color.parseColor("#C98E4B")
                            : roseAccent);
                    dot.setColor(dotCol);
                    ttsLivePulseDot.setBackground(dot);
                }

                if (ttsLiveStateLabel != null) {
                    int stateRes = R.string.ai_live_listening;
                    if (liveState == GemmaLiveTalkController.State.THINKING) {
                        stateRes = R.string.ai_live_thinking;
                    } else if (liveState == GemmaLiveTalkController.State.SPEAKING) {
                        stateRes = R.string.ai_live_speaking;
                    }
                    ttsLiveStateLabel.setText(stateRes);
                    ttsLiveStateLabel.setTextColor(inkPrimary);
                }

                if (ttsLiveSubtitleText != null) {
                    if (TxtUtils.isNotEmpty(subText)) {
                        ttsLiveSubtitleText.setText(subText);
                        ttsLiveSubtitleText.setTextColor(inkSecondary);
                        ttsLiveSubtitleText.setVisibility(View.VISIBLE);
                    } else {
                        ttsLiveSubtitleText.setText("");
                        ttsLiveSubtitleText.setVisibility(View.GONE);
                    }
                }

                if (ttsMicLockBtn != null) {
                    GradientDrawable lockBg = new GradientDrawable();
                    lockBg.setCornerRadius(Dips.dpToPx(15));
                    if (micLocked) {
                        lockBg.setColor(roseAccent);
                        ttsMicLockBtn.setBackground(lockBg);
                        if (ttsMicLockIcon != null) {
                            ttsMicLockIcon.setImageResource(R.drawable.ic_editorial_mic_lock);
                            TintUtil.setTintImageNoAlpha(ttsMicLockIcon, Color.WHITE);
                        }
                        if (ttsMicLockLabel != null) {
                            ttsMicLockLabel.setText(R.string.ai_live_mic_locked);
                            ttsMicLockLabel.setTextColor(Color.WHITE);
                        }
                    } else {
                        lockBg.setColor(isDark ? Color.parseColor("#342D30") : Color.parseColor("#EBE0E2"));
                        lockBg.setStroke(Dips.dpToPx(1), isDark ? Color.parseColor("#54484C") : Color.parseColor("#D6C0C4"));
                        ttsMicLockBtn.setBackground(lockBg);
                        if (ttsMicLockIcon != null) {
                            ttsMicLockIcon.setImageResource(R.drawable.ic_editorial_mic_unlock);
                            TintUtil.setTintImageNoAlpha(ttsMicLockIcon, inkPrimary);
                        }
                        if (ttsMicLockLabel != null) {
                            ttsMicLockLabel.setText(R.string.ai_live_mic_lock);
                            ttsMicLockLabel.setTextColor(inkPrimary);
                        }
                    }
                }
            }
        }
    }

    private void refreshSleepTimerState() {
        boolean timerActive = TempHolder.get().timerFinishTime > System.currentTimeMillis();
        if (ttsSleepButton != null) {
            boolean isDark = AppState.get().appTheme == AppState.THEME_DARK
                    || AppState.get().appTheme == AppState.THEME_DARK_OLED
                    || !AppState.get().isDayNotInvert;
            int normalColor = isDark ? Color.parseColor("#F3F1F2") : Color.parseColor("#231F20");
            TintUtil.setTintImageNoAlpha(ttsSleepButton, timerActive ? TintUtil.color : normalColor);
        }
        if (ttsTimerStatusText != null) {
            if (timerActive) {
                ttsTimerStatusText.setText("🌙 " + DateFormat.getTimeFormat(getContext()).format(TempHolder.get().timerFinishTime));
            } else {
                ttsTimerStatusText.setText("");
            }
        }
    }

    public void setTintColor(int color) {
        colorTint = color;
        applyHybridTheme();
    }

    public void setDC(DocumentController dc) {
        controller = dc;
        refreshBookProgress();
        refreshSpeedAndPersona();
    }

    public void hideStop() {
        // Keep the subtle dismiss button available on the dock so the user can cleanly close TTS playback anytime
    }

    public void addOnDialogRunnable(final Runnable run) {
        this.dialogRunnable = run;
    }

    public void initMp3() {
        if (TTSEngine.get().isMp3() && layoutMp3 != null && layoutMp3.getVisibility() == View.GONE) {
            layoutMp3.setVisibility(View.VISIBLE);
            trackName.setVisibility(View.VISIBLE);
            udateButtons();
            seekMp3.setOnSeekBarChangeListener(new OnSeekBarChangeListener() {
                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {}

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {}

                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (fromUser && TTSEngine.get().mp != null) {
                        LOG.d("Seek-onProgressChanged", progress);
                        TTSEngine.get().mp.seekTo(progress);
                    }
                }
            });
        }
    }

    public void udateButtons() {
        if (trackName != null) {
            trackName.setText("☰ " + TTSTracks.getCurrentTrackName());
        }
        boolean isMulty = TTSTracks.isMultyTracks();
        if (ttsPrevTrack != null) ttsPrevTrack.setVisibility(TxtUtils.visibleIf(isMulty));
        if (ttsNextTrack != null) ttsNextTrack.setVisibility(TxtUtils.visibleIf(isMulty));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!EventBus.getDefault().isRegistered(this)) {
            EventBus.getDefault().register(this);
        }
        update.run();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (EventBus.getDefault().isRegistered(this)) {
            EventBus.getDefault().unregister(this);
        }
        handler.removeCallbacksAndMessages(null);
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onTTSStatus(TtsStatus status) {
        if (ttsPlayPause != null) {
            handler.removeCallbacksAndMessages(null);
            handler.postDelayed(update, 150);
        }
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onLiveTalkStatus(GemmaLiveTalkController.StatusEvent event) {
        refreshLiveTalkState();
        if (ttsPlayPause != null) {
            boolean playing = TTSEngine.get().isPlaying() && !GemmaLiveTalkController.get().isActive();
            ttsPlayPause.setImageResource(playing ? R.drawable.glyphicons_174_pause : R.drawable.glyphicons_175_play);
            TintUtil.setTintImageNoAlpha(ttsPlayPause, Color.WHITE);
        }
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onPageNumber(MessagePageNumber event) {
        if (ttsPageSeek != null) {
            handler.postDelayed(update, 100);
        }
    }

    public void reset() {
        TTSEngine.get().loadMP3(BookCSS.get().mp3BookPathGet());
        update.run();
    }
}
