package com.foobnix.tts;

import android.Manifest;
import android.annotation.TargetApi;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.PendingIntent.CanceledException;
import android.app.Service;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.AudioManager.OnAudioFocusChangeListener;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.PowerManager.WakeLock;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.TextToSpeech.OnUtteranceCompletedListener;
import android.speech.tts.UtteranceProgressListener;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.support.v4.media.MediaBrowserCompat;
import android.support.v4.media.MediaDescriptionCompat;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import android.view.KeyEvent;

import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;
import androidx.media.session.MediaButtonReceiver;

import com.foobnix.LibreraApp;
import com.foobnix.android.utils.Apps;
import com.foobnix.android.utils.LOG;
import com.foobnix.android.utils.TxtUtils;
import com.foobnix.pdf.info.ExtUtils;
import com.foobnix.ui2.AppDB;
import com.foobnix.pdf.info.IMG;
import com.foobnix.dao2.FileMeta;
import com.foobnix.android.utils.Vibro;
import com.foobnix.model.AppBook;
import com.foobnix.model.AppData;
import org.ebookdroid.common.settings.SettingsManager;
import com.foobnix.model.AppProfile;
import com.foobnix.model.AppSP;
import com.foobnix.model.AppState;
import com.foobnix.pdf.info.R;
import com.foobnix.pdf.info.model.BookCSS;
import com.foobnix.pdf.info.wrapper.DocumentController;
import com.foobnix.sys.ImageExtractor;
import com.foobnix.sys.TempHolder;

import org.ebookdroid.common.settings.books.SharedBooks;
import org.ebookdroid.core.codec.CodecDocument;
import org.ebookdroid.core.codec.CodecPage;
import org.ebookdroid.droids.mupdf.codec.TextWord;
import org.greenrobot.eventbus.EventBus;

import java.io.IOException;
import java.util.Arrays;
import androidx.media.MediaBrowserServiceCompat;

import java.util.ArrayList;
import android.graphics.RectF;
import android.media.PlaybackParams;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

@TargetApi(Build.VERSION_CODES.O) public class TTSService extends MediaBrowserServiceCompat {
    public static final String EXTRA_PATH = "EXTRA_PATH";
    public static final String EXTRA_ANCHOR = "EXTRA_ANCHOR";
    public static final String EXTRA_INT = "INT";
    private static final String TAG = "TTSService";
    public static String ACTION_PLAY_CURRENT_PAGE = "ACTION_PLAY_CURRENT_PAGE";
    public static final String ACTION_KEEP_ALIVE = "ACTION_KEEP_ALIVE";
    public static final String EXTRA_W = "EXTRA_W";
    public static final String EXTRA_H = "EXTRA_H";
    private final BroadcastReceiver blueToothReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            LOG.d("blueToothReceiver", intent);
            stopMediaSesstionAndReleaweWakeLock();
            TTSNotification.showLast();
        }
    };
    int width;
    int height;
    AudioManager mAudioManager;
    MediaSessionCompat mMediaSessionCompat;

    private static volatile MediaSessionCompat sessionRef;
    private static volatile TTSService serviceRef;

    public static void abandonAudioFocusCompat() {
        final TTSService service = serviceRef;
        if (service == null || service.mAudioManager == null) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (service.audioFocusRequest != null) {
                    service.mAudioManager.abandonAudioFocusRequest(
                            (AudioFocusRequest) service.audioFocusRequest);
                }
            } else {
                service.mAudioManager.abandonAudioFocus(service.listener);
            }
            LOG.d(TAG, "audio focus abandoned");
        } catch (Exception e) {
            LOG.e(e);
        }
    }


    private static final double CHARS_PER_SECOND = 15.0;

    private static final long MIN_PAGE_MS = 1_500L;
    private static final long MAX_PAGE_MS = 30 * 60 * 1_000L;

    private static volatile long pageStartMs = 0;
    private static volatile long avgPageMs = 0;
    private static volatile int lastPageChars = 0;

    static void onPageSpeechStarted(String text) {
        pageStartMs = System.currentTimeMillis();
        lastPageChars = text != null ? text.length() : 0;
    }

    static void onPageSpeechFinished() {
        final long start = pageStartMs;
        if (start <= 0) {
            return;
        }
        final long elapsed = System.currentTimeMillis() - start;
        if (elapsed < MIN_PAGE_MS || elapsed > MAX_PAGE_MS) {
            return;
        }
        // Exponential moving average so the estimate settles quickly but still adapts when the
        // speech rate changes mid-book.
        avgPageMs = avgPageMs <= 0 ? elapsed : (avgPageMs * 3 + elapsed) / 4;
        LOG.d(TAG, "page spoken in", elapsed, "avg", avgPageMs);
    }

    private static long estimatedPageMs() {
        if (avgPageMs > 0) {
            return avgPageMs;
        }
        if (lastPageChars > 0) {
            float speed = AppState.get().ttsSpeed;
            if (speed <= 0) {
                speed = 1f;
            }
            return (long) (lastPageChars / (CHARS_PER_SECOND * speed) * 1000);
        }
        return 0;
    }

    static long bookDurationMs() {
        final long perPage = estimatedPageMs();
        final int pages = AppSP.get().lastBookPageCount;
        if (perPage <= 0 || pages <= 0) {
            return 0;
        }
        return perPage * pages;
    }
    boolean isActivated;
    boolean isPlaying;
    Object audioFocusRequest;
    volatile boolean isStartForeground = false;
    CodecDocument cache;
    String path;
    int wh;
    int emptyPageCount = 0;
    final OnAudioFocusChangeListener listener = new OnAudioFocusChangeListener() {
        @Override public void onAudioFocusChange(int focusChange) {
            LOG.d("onAudioFocusChange", focusChange);
            if (AppState.get().isEnableAccessibility) {
                return;
            }

            if (!AppState.get().stopReadingOnCall) {
                return;
            }
            if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                LOG.d("Ingore Duck");
                return;
            }

            if (focusChange < 0) {
                isPlaying = TTSEngine.get()
                                     .isPlaying();
                LOG.d("onAudioFocusChange", "Is playing", isPlaying);
                stopMediaSesstionAndReleaweWakeLock();
                TTSNotification.showLast();
            } else {
                if (isPlaying) {
                    playPage("", AppSP.get().lastBookPage, null);
                }
            }
        }
    };
    private WakeLock wakeLock;
    private static final long WAKE_LOCK_TIMEOUT = 2 * 60 * 1000L; // 2 min timeout per page

    {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(
                                                                                                   new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                                                                                                                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                                                                                                                .setLegacyStreamType(AudioManager.STREAM_MUSIC)
                                                                                                                                .build())
                                                                                           .setAcceptsDelayedFocusGain(
                                                                                                   true)
                                                                                           .setWillPauseWhenDucked(
                                                                                                   false)
                                                                                           .setOnAudioFocusChangeListener(
                                                                                                   listener)
                                                                                           .build();
        }
    }

    public TTSService() {
        LOG.d(TAG, "Create constructor");
    }

    public static void playLastBook() {
        playBookPage(AppSP.get().lastBookPage, AppSP.get().lastBookPath, "", AppSP.get().lastBookWidth,
                AppSP.get().lastBookHeight, AppSP.get().lastFontSize, AppSP.get().lastBookTitle);
    }

    public static void updateTimer() {
        TempHolder.get().timerFinishTime = System.currentTimeMillis() + AppState.get().ttsTimer * 60 * 1000;
        LOG.d("Update-timer", TempHolder.get().timerFinishTime, AppState.get().ttsTimer);
    }

    public static void openSettingsIntent(Context a) {
        TTSEngine.get()
                 .stop();
        TTSEngine.get()
                 .stopDestroy();

        Intent intent = new Intent();
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.setAction("com.android.settings.TTS_SETTINGS");
        a.startActivity(intent);
    }

    private static void openNotificationSettings(Context context) {
        try {
            Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.getPackageName());
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Exception e) {
            LOG.e(e);
        }
    }

    public static boolean isTTSGranted(Context context) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {

            final Activity activity = context instanceof Activity ? (Activity) context : null;

            if (activity == null) {
                openNotificationSettings(context);
            } else if (ActivityCompat.shouldShowRequestPermissionRationale(activity,
                    Manifest.permission.POST_NOTIFICATIONS)) {
                openNotificationSettings(context);
            } else {
                // permanently denied: the system dialog never shows and Play
                // would do nothing at all - at least tell the user why
                android.widget.Toast.makeText(context, R.string.tts_notif_permission,
                        android.widget.Toast.LENGTH_LONG).show();
                ActivityCompat.requestPermissions(activity,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS}, 11);
            }
            return false;
        }
        if (TTSEngine.get()
                     .isInit() && TTSEngine.get()
                                           .getCurrentLang()
                                           .equals("---")) {
            openSettingsIntent(context);
            return false;
        }
        return true;
    }

    public static void playPause(Context context, DocumentController controller) {

        if (!isTTSGranted(context)) {
            return;
        }

        if (TTSEngine.get()
                     .isPlaying()) {
            PendingIntent next = PendingIntent.getService(context, 0,
                    new Intent(TTSNotification.TTS_PAUSE, null, context, TTSService.class),
                    PendingIntent.FLAG_IMMUTABLE);
            try {
                next.send();
            } catch (CanceledException e) {
                LOG.d(e);
            }
        } else {
            if (controller != null) {
                TTSService.playBookPage(controller.getCurentPageFirst1() - 1, controller.getCurrentBook()
                                                                                        .getPath(), "",
                        controller.getBookWidth(), controller.getBookHeight(), BookCSS.get().fontSizeSp,
                        controller.getTitle());
            }
        }
    }

    /**
     * Resumes book narration from the exact stopped segment & word on the current page
     * (used after Live Talk 5-second silence auto-resume or manual microphone turn-off).
     */
    public static void resumeFromExactStop(Context context, DocumentController controller) {
        if (context == null || !isTTSGranted(context)) {
            return;
        }
        if (TTSEngine.get().isPlaying()) {
            return;
        }
        if (controller != null && controller.getCurrentBook() != null) {
            playBookPage(
                    Math.max(0, controller.getCurentPageFirst1() - 1),
                    controller.getCurrentBook().getPath(),
                    "",
                    controller.getBookWidth(),
                    controller.getBookHeight(),
                    BookCSS.get().fontSizeSp,
                    controller.getTitle());
            return;
        }
        if (TxtUtils.isNotEmpty(AppSP.get().lastBookPath) && AppSP.get().lastBookPage >= 0) {
            playBookPage(
                    AppSP.get().lastBookPage,
                    AppSP.get().lastBookPath,
                    "",
                    AppSP.get().lastBookWidth > 0 ? AppSP.get().lastBookWidth : 1080,
                    AppSP.get().lastBookHeight > 0 ? AppSP.get().lastBookHeight : 2400,
                    AppSP.get().lastFontSize > 0 ? AppSP.get().lastFontSize : BookCSS.get().fontSizeSp,
                    AppSP.get().lastBookTitle != null ? AppSP.get().lastBookTitle : "");
        }
    }

    @TargetApi(26)
    public static void playBookPage(int page, String path, String anchor, int width, int height, int fontSize,
                                    String title) {
        LOG.d(TAG, "playBookPage1", page, path, width, height);

        TTSEngine.get()
                 .stop(null);

        AppSP.get().lastBookWidth = width;
        AppSP.get().lastBookHeight = height;
        AppSP.get().lastFontSize = fontSize;
        AppSP.get().lastBookTitle = title;
        AppSP.get().lastBookPage = page;

        Intent intent = playBookIntent(page, path, anchor);

        try {
            if (Build.VERSION.SDK_INT >= 26) {
                LibreraApp.context.startForegroundService(intent);
            } else {
                LibreraApp.context.startService(intent);
            }
        } catch (Exception e) {
            LOG.e(e);
        }
    }

    /**
     * Promotes the app to a foreground service WITHOUT touching current playback.
     * Called when the user leaves the reading screen while TTS is playing
     * (back key / hide app): reading continues in the background and the
     * notification keeps play/pause/stop controls alive.
     */
    public static void startKeepAlive() {
        try {
            if (!TTSEngine.get().isPlaying() && !TTSEngine.get().isTempPausing()) {
                LOG.d(TAG, "keep-alive skipped: TTS is not playing");
                return;
            }
            Intent intent = new Intent(LibreraApp.context, TTSService.class);
            intent.setAction(ACTION_KEEP_ALIVE);
            if (Build.VERSION.SDK_INT >= 26) {
                LibreraApp.context.startForegroundService(intent);
            } else {
                LibreraApp.context.startService(intent);
            }
            TTSNotification.showLast();
        } catch (Exception e) {
            LOG.e(e);
        }
    }

    private static Intent playBookIntent(int page, String path, String anchor) {
        Intent intent = new Intent(LibreraApp.context, TTSService.class);
        intent.setAction(TTSService.ACTION_PLAY_CURRENT_PAGE);
        intent.putExtra(EXTRA_INT, page);
        intent.putExtra(EXTRA_PATH, path);
        intent.putExtra(EXTRA_ANCHOR, anchor);
        return intent;
    }

    @Override public void onCreate() {
        super.onCreate();
        serviceRef = this;
        LOG.d(TAG, "onCreate:TTS playBookPage1");
        //startMyForeground();
        //

        //try without wakeLock
        PowerManager myPowerManager = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = myPowerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Librera:TTSServiceLock");
        wakeLock.setReferenceCounted(false);

        AppProfile.init(getApplicationContext());

        mAudioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

        //mAudioManager.setRingerMode(AudioManager.RINGER_MODE_VIBRATE);

        Intent mediaButtonIntent = new Intent(Intent.ACTION_MEDIA_BUTTON);
        PendingIntent pendingIntent1 =
                PendingIntent.getBroadcast(getApplicationContext(), 0, mediaButtonIntent, PendingIntent.FLAG_IMMUTABLE);

        mMediaSessionCompat = new MediaSessionCompat(getApplicationContext(), "Tag", null, pendingIntent1);
        mMediaSessionCompat.setFlags(
                MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS | MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mMediaSessionCompat.setCallback(new MediaSessionCompat.Callback() {
            @Override public boolean onMediaButtonEvent(Intent intent) {
                KeyEvent event = (KeyEvent) intent.getExtras()
                                                  .get(Intent.EXTRA_KEY_EVENT);

                boolean isPlaying = TTSEngine.get()
                                             .isPlaying();

                LOG.d(TAG, "onMediaButtonEvent", "isActivated", isActivated, "isPlaying", isPlaying, "event", event);

                final List<Integer> list =
                        Arrays.asList(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                                KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE);

                if (KeyEvent.ACTION_DOWN == event.getAction()) {
                    if (list.contains(event.getKeyCode())) {
                        LOG.d(TAG, "onMediaButtonEvent", "isPlaying", isPlaying, "isFastBookmarkByTTS",
                                AppState.get().isFastBookmarkByTTS);

                        if (AppState.get().isFastBookmarkByTTS) {
                            if (isPlaying) {
                                TTSEngine.get()
                                         .fastTTSBookmakr(getBaseContext(), AppSP.get().lastBookPath,
                                                 AppSP.get().lastBookPage + 1, AppSP.get().lastBookPageCount);
                            } else {
                                playPage("", AppSP.get().lastBookPage, null);
                            }
                        } else {
                            if (isPlaying) {
                                stopMediaSesstionAndReleaweWakeLock();
                            } else {
                                playPage("", AppSP.get().lastBookPage, null);
                            }
                        }
                    } else if (KeyEvent.KEYCODE_MEDIA_NEXT == event.getKeyCode()) {
                        playPage("", AppSP.get().lastBookPage + 1, null);
                    } else if (KeyEvent.KEYCODE_MEDIA_PREVIOUS == event.getKeyCode()) {
                        playPage("", AppSP.get().lastBookPage - 1, null);
                    }
                }

                EventBus.getDefault()
                        .post(new TtsStatus());
                TTSNotification.showLast();
                //  }
                return true;
            }

            @Override public void onPlayFromMediaId(String mediaId, Bundle extras) {
                LOG.d(TAG, "onPlayFromMediaId", mediaId);
                if (TxtUtils.isNotEmpty(mediaId) && !mediaId.equals(AppSP.get().lastBookPath)) {
                    // Switching books: start the newly chosen one from its saved position.
                    AppSP.get().lastBookPath = mediaId;
                    // Resume where the book was left off. The position is stored in AppBook as a
                    // fraction, so it needs the page count from the library metadata to resolve.
                    int page = 0;
                    try {
                        final FileMeta meta = AppDB.get().getOrCreate(mediaId);
                        final AppBook bs = SettingsManager.getBookSettings(mediaId);
                        final Integer pages = meta != null ? meta.getPages() : null;
                        if (bs != null && pages != null && pages > 0) {
                            page = bs.getCurrentPage(pages).viewIndex;
                        }
                    } catch (Exception e) {
                        LOG.e(e);
                    }
                    AppSP.get().lastBookPage = page;
                    cache = null;
                }
                playPage("", AppSP.get().lastBookPage, null);
                EventBus.getDefault()
                        .post(new TtsStatus());
                TTSNotification.showLast();
            }

            @Override public void onPlay() {
                dispatchAction(TTSNotification.TTS_PLAY);
            }

            @Override public void onPause() {
                dispatchAction(TTSNotification.TTS_PAUSE);
            }

            @Override public void onStop() {
                dispatchAction(TTSNotification.TTS_STOP_DESTROY);
            }

            @Override public void onSkipToNext() {
                dispatchAction(TTSNotification.TTS_NEXT);
            }

            @Override public void onSkipToPrevious() {
                dispatchAction(TTSNotification.TTS_PREV);
            }

            @Override public void onSeekTo(long pos) {
                // The bar is in estimated listening time; convert it back into a page.
                final int maxPages = AppSP.get().lastBookPageCount;
                final long perPage = estimatedPageMs();
                int page = perPage > 0 ? (int) (pos / perPage) : 0;
                if (page < 0) {
                    page = 0;
                }
                if (maxPages > 0 && page > maxPages - 1) {
                    page = maxPages - 1;
                }
                LOG.d(TAG, "onSeekTo", pos, "page", page);
                playPage("", page, null);
                EventBus.getDefault()
                        .post(new TtsStatus());
                TTSNotification.showLast();
            }
        });

        Intent intent = new Intent(Intent.ACTION_MEDIA_BUTTON);
        mediaButtonIntent.setClass(this, MediaButtonReceiver.class);
        PendingIntent pendingIntent = PendingIntent.getBroadcast(this, 0, intent, PendingIntent.FLAG_IMMUTABLE);
        try {
            mMediaSessionCompat.setMediaButtonReceiver(pendingIntent);
        } catch (Exception e) {
            LOG.e(e);
        }

        // Publishing the token is what lets Android Auto (and the Assistant) attach to this
        // session once they have connected to the browser service.
        setSessionToken(mMediaSessionCompat.getSessionToken());
        sessionRef = mMediaSessionCompat;
        updatePlaybackState();

        // mMediaSessionCompat.setPlaybackState(new
        // PlaybackStateCompat.Builder().setActions(PlaybackStateCompat.ACTION_PLAY_PAUSE).setState(PlaybackStateCompat.STATE_CONNECTING,
        // 0, 0f).build());

        TTSEngine.get()
                 .getTTS();

        if (Build.VERSION.SDK_INT >= 24) {
            MediaPlayer mp = new MediaPlayer();
            try {
                final AssetFileDescriptor afd = getAssets().openFd("silence.mp3");
                mp.setDataSource(afd);
                mp.prepareAsync();
                mp.start();
                mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                    @Override public void onCompletion(MediaPlayer mp) {
                        try {
                            afd.close();
                        } catch (IOException e) {
                            LOG.e(e);
                        }
                    }
                });

                LOG.d("silence");
            } catch (IOException e) {
                LOG.d("silence error");
                LOG.e(e);
            }
        }

        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        registerReceiver(blueToothReceiver, filter);
    }

    @Override public IBinder onBind(Intent intent) {
        // MediaBrowserServiceCompat handles the browser-service binding itself; returning null
        // here would stop Android Auto from ever connecting.
        return super.onBind(intent);
    }

    private static final String MEDIA_ROOT_ID = "librera_tts_root";
    /**
     * Browse items travel to Android Auto over a Binder transaction with a ~1MB ceiling, and each
     * item carries a cover bitmap, so the recent list is capped and the covers kept small.
     */
    private static final int MAX_BROWSE_ITEMS = 20;
    private static final int BROWSE_COVER_PX = 128;

    @Override public BrowserRoot onGetRoot(String clientPackageName, int clientUid, Bundle rootHints) {
        LOG.d(TAG, "onGetRoot", clientPackageName, clientUid);
        return new BrowserRoot(MEDIA_ROOT_ID, null);
    }

    @Override public void onLoadChildren(String parentId,
            Result<List<MediaBrowserCompat.MediaItem>> result) {
        if (!MEDIA_ROOT_ID.equals(parentId)) {
            result.sendResult(new ArrayList<MediaBrowserCompat.MediaItem>());
            return;
        }
        // Reading the database and decoding covers is far too slow for the main thread, so the
        // result is detached and delivered once the list is built.
        result.detach();
        new Thread(new Runnable() {
            @Override public void run() {
                result.sendResult(loadRecentBooks());
            }
        }, "tts-browse").start();
    }

    private List<MediaBrowserCompat.MediaItem> loadRecentBooks() {
        final List<MediaBrowserCompat.MediaItem> items = new ArrayList<>();
        try {
            final List<FileMeta> recent = AppData.get().getAllRecent(true);
            if (recent == null) {
                return items;
            }
            for (FileMeta meta : recent) {
                if (items.size() >= MAX_BROWSE_ITEMS) {
                    break;
                }
                if (meta == null || TxtUtils.isEmpty(meta.getPath())) {
                    continue;
                }
                final String path = meta.getPath();

                String title = meta.getTitle();
                if (TxtUtils.isEmpty(title)) {
                    title = ExtUtils.getFileName(path);
                }

                final MediaDescriptionCompat.Builder description = new MediaDescriptionCompat.Builder()
                        .setMediaId(path)
                        .setTitle(title)
                        .setSubtitle(meta.getAuthor());

                final Bitmap cover = loadCover(path);
                if (cover != null) {
                    description.setIconBitmap(cover);
                }

                items.add(new MediaBrowserCompat.MediaItem(description.build(),
                        MediaBrowserCompat.MediaItem.FLAG_PLAYABLE));
            }
        } catch (Exception e) {
            LOG.e(e);
        }
        LOG.d(TAG, "loadRecentBooks", items.size());
        return items;
    }

    private Bitmap loadCover(String path) {
        try {
            return IMG.getCoverPageWithEffect(getApplicationContext(), path, null)
                      .submit(BROWSE_COVER_PX, BROWSE_COVER_PX)
                      .get();
        } catch (Throwable e) {
            LOG.d(TAG, "loadCover failed", path);
            return null;
        }
    }

    public boolean startMyForeground() {
        if (!isStartForeground) {
            startServiceWithNotification();
            isStartForeground = true;
        }
        return isStartForeground;
    }

    private String placeholderText() {
        try {
            final String path = AppSP.get().lastBookPath;
            if (TxtUtils.isNotEmpty(path)) {
                return ExtUtils.getFileName(path);
            }
        } catch (Exception e) {
            LOG.e(e);
        }
        return getString(R.string.please_wait);
    }

    private void startServiceWithNotification() {
        PendingIntent stopDestroy = PendingIntent.getService(this, 0,
                new Intent(TTSNotification.TTS_STOP_DESTROY, null, this, TTSService.class),
                PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new NotificationCompat.Builder(this, TTSNotification.CHANNEL_PLAYBACK) //
                                                                                                  .setSmallIcon(
                                                                                                          R.drawable.ic_notification_librera) //
                                                                                                  .setContentTitle(
                                                                                                          Apps.getApplicationName(
                                                                                                                  this)) //
                                                                                                  .setContentText(
                                                                                                          placeholderText())
                                                                                                  .addAction(
                                                                                                          R.drawable.glyphicons_599_menu_close,
                                                                                                          getString(
                                                                                                                  R.string.stop),
                                                                                                          stopDestroy)//
                                                                                                  .setPriority(
                                                                                                          NotificationCompat.PRIORITY_DEFAULT)//
                                                                                                  .build();

//        if (Build.VERSION.SDK_INT >= 29) {
//            startForeground(TTSNotification.NOT_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
//        } else {
//            startForeground(TTSNotification.NOT_ID, notification);
//
//        }
        ServiceCompat.startForeground(this, TTSNotification.NOT_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
    }

    public static boolean isServiceRunning(Class<?> serviceClass, Context context) {
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        for (ActivityManager.RunningServiceInfo service : manager.getRunningServices(Integer.MAX_VALUE)) {
            if (serviceClass.getName()
                            .equals(service.service.getClassName())) {
                return true;
            }
        }
        return false;
    }

    @TargetApi(Build.VERSION_CODES.ICE_CREAM_SANDWICH_MR1) @Override
    public int onStartCommand(Intent intent, int flags, int startId) {

        startMyForeground();

        LOG.d(TAG, "onStartCommand", intent);
        if (intent == null) {
            return START_STICKY;
        }

        if (ACTION_KEEP_ALIVE.equals(intent.getAction())) {
            LOG.d(TAG, "keep-alive: TTS continues in background");
            TTSNotification.showLast();
            EventBus.getDefault().post(new TtsStatus());
            return START_STICKY;
        }

        updateTimer();
        MediaButtonReceiver.handleIntent(mMediaSessionCompat, intent);

        LOG.d(TAG, "onStartCommand", intent.getAction());
        if (intent.getExtras() != null) {
            LOG.d(TAG, "onStartCommand", intent.getAction(), intent.getExtras());
            for (String key : intent.getExtras()
                                    .keySet()) {
                LOG.d(TAG, key, "=>", intent.getExtras()
                                            .get(key));
            }
        }

        if (TTSNotification.TTS_STOP_DESTROY.equals(intent.getAction())) {
            TTSEngine.get()
                     .mp3Destroy();
            BookCSS.get()
                   .mp3BookPath(null);
            AppState.get().mp3seek = 0;
            stopMediaSesstionAndReleaweWakeLock(true);

            resetEdgeResumeState();
            TTSEngine.get()
                     .stopDestroy();

            EventBus.getDefault()
                    .post(new TtsStatus());

            TTSNotification.hideNotification();
            stopForeground(true);
            stopSelf();

            return START_STICKY;
        }

        if (TTSNotification.TTS_PLAY_PAUSE.equals(intent.getAction())) {

            if (TTSEngine.get()
                         .isMp3PlayPause()) {
                return START_STICKY;
            }

            if (TTSEngine.get()
                         .isPlaying()) {
                stopMediaSesstionAndReleaweWakeLock();
            } else {
                playPage("", AppSP.get().lastBookPage, null);
            }
            TTSNotification.showLast();
        }
        if (TTSNotification.TTS_PAUSE.equals(intent.getAction())) {

            if (TTSEngine.get()
                         .isMp3PlayPause()) {
                return START_STICKY;
            }

            stopMediaSesstionAndReleaweWakeLock();
            TTSNotification.showLast();
        }

        if (TTSNotification.TTS_PLAY.equals(intent.getAction())) {

            if (TTSEngine.get()
                         .isMp3PlayPause()) {

                return START_STICKY;
            }

            playPage("", AppSP.get().lastBookPage, null);
            TTSNotification.showLast();
        }
        if (TTSNotification.TTS_NEXT.equals(intent.getAction())) {

            if (TTSEngine.get()
                         .isMp3()) {
                TTSEngine.get()
                         .mp3Next();
                return START_STICKY;
            }

            resetEdgeResumeState();
            TTSEngine.get().clearReadingMarker();
            AppSP.get().lastBookParagraph = 0;
            playPage("", AppSP.get().lastBookPage + 1, null);
        }
        if (TTSNotification.TTS_PREV.equals(intent.getAction())) {

            if (TTSEngine.get()
                         .isMp3()) {
                TTSEngine.get()
                         .mp3Prev();
                return START_STICKY;
            }

            resetEdgeResumeState();
            TTSEngine.get().clearReadingMarker();
            AppSP.get().lastBookParagraph = 0;
            //stopMediaSesstionAndReleaweWakeLock();
            playPage("", Math.max(0, AppSP.get().lastBookPage - 1), null);
        }

        if (TTSNotification.TTS_NEXT_ELEMENT.equals(intent.getAction())) {
            stepReadingElement(this, null, 1);
            return START_STICKY;
        }
        if (TTSNotification.TTS_PREV_ELEMENT.equals(intent.getAction())) {
            stepReadingElement(this, null, -1);
            return START_STICKY;
        }

        if (ACTION_PLAY_CURRENT_PAGE.equals(intent.getAction())) {
            if (TTSEngine.get()
                         .isMp3PlayPause()) {
                TTSNotification.show(AppSP.get().lastBookPath, -1, -1);
                return START_STICKY;
            }

            int pageNumber = intent.getIntExtra(EXTRA_INT, -1);
            AppSP.get().lastBookPath = intent.getStringExtra(EXTRA_PATH);
            String anchor = intent.getStringExtra(EXTRA_ANCHOR);
            int extraW = intent.getIntExtra(EXTRA_W, -1);
            if (AppSP.get().liveReaderWidth > 0
                    && AppSP.get().liveReaderHeight > 0
                    && AppSP.get().lastBookPath != null
                    && AppSP.get().lastBookPath.equals(AppSP.get().liveReaderPath)) {
                AppSP.get().lastBookWidth = AppSP.get().liveReaderWidth;
                AppSP.get().lastBookHeight = AppSP.get().liveReaderHeight;
            } else if (extraW > 0) {
                AppSP.get().lastBookWidth = extraW;
                AppSP.get().lastBookHeight = intent.getIntExtra(EXTRA_H, 2400);
            }

            if (pageNumber != -1) {
                boolean hasPageMarker = TxtUtils.isEmpty(anchor)
                        && TTSEngine.get().hasReadingMarkerForPage(AppSP.get().lastBookPath, pageNumber);
                boolean hasEdgeResume = TxtUtils.isEmpty(anchor)
                        && AppSP.get().lastBookPath != null
                        && AppSP.get().lastBookPath.equals(edgeResumeBookPath)
                        && pageNumber == edgeResumePage
                        && (edgeResumeSegIdx > 0 || edgeResumeBoundaryIdx > 0);
                if (!hasPageMarker && !hasEdgeResume) {
                    resetEdgeResumeState();
                    TTSEngine.get().clearReadingMarker();
                    AppSP.get().lastBookParagraph = 0;
                }
                playPage("", pageNumber, anchor);
            }
        }

        EventBus.getDefault()
                .post(new TtsStatus());

        return START_STICKY;
    }

    private void stopMediaSesstionAndReleaweWakeLock() {
        stopMediaSesstionAndReleaweWakeLock(false);
    }

    private void stopMediaSesstionAndReleaweWakeLock(boolean clearMarker) {
        // 2026-12-01: a transient PAUSE must never cancel background page processing -
        // the in-flight analysis keeps running (and lands in the disk cache) so the page
        // is ready the moment the user resumes. Only a FULL stop tears work down.
        if (clearMarker) {
            cancelNextPagePrefetch();
            pageWork.endAll();
        }
        if (clearMarker) {
            NarratorMusicCatalog.Player.get().onNarrationStopped();
        } else {
            NarratorMusicCatalog.Player.get().onNarrationPaused();
        }
        TTSEngine.get()
                 .stop(mMediaSessionCompat);
        if (clearMarker) {
            TTSEngine.get().clearReadingMarker();
            try {
                EventBus.getDefault().post(new MessageTTSWord(AppSP.get().lastBookPage, -1));
            } catch (Throwable ignored) {}
        } else if (TTSEngine.get().hasReadingMarkerForPage(AppSP.get().lastBookPath, AppSP.get().lastBookPage)) {
            // Re-post the active reading marker on pause so the visual word highlight remains pinned
            try {
                EventBus.getDefault().post(new MessageTTSWord(
                        AppSP.get().lastBookPage,
                        TTSEngine.get().getReadingMarkerWordIndex(),
                        TTSEngine.get().getReadingMarkerWordRect(),
                        TTSEngine.get().getReadingMarkerSentenceRects()));
            } catch (Throwable ignored) {}
        }
        releaseWakeLock();
        updatePlaybackState();
        EventBus.getDefault()
                .post(new TtsStatus());
    }

    private final Object dcLock = new Object();

    public CodecDocument getDC() {
        synchronized (dcLock) {
            try {
                // A background TTS load must not inherit a stale UI-side cancel flag
                // (LibreraApp flips it on memory cleanup); otherwise openDocument
                // silently returns null and background reading never starts.
                TempHolder.get().loadingCancelled.set(false);

                if (AppSP.get().lastBookPath != null && AppSP.get().lastBookPath.equals(
                        path) && cache != null && wh == AppSP.get().lastBookWidth + AppSP.get().lastBookHeight) {
                    LOG.d(TAG, "CodecDocument from cache", AppSP.get().lastBookPath);
                    return cache;
                }
                if (cache != null) {
                    cache.recycle();
                    cache = null;
                }
                path = AppSP.get().lastBookPath;
                LOG.d(TAG, "CodecDocument", "loadingCancelled", TempHolder.get().loadingCancelled);
                cache = ImageExtractor.singleCodecContext(AppSP.get().lastBookPath, "");
                if (cache == null) {
                    TTSNotification.hideNotification();
                    return null;
                }
                cache.getPageCount(AppSP.get().lastBookWidth, AppSP.get().lastBookHeight, BookCSS.get().fontSizeSp);
                wh = AppSP.get().lastBookWidth + AppSP.get().lastBookHeight;
                LOG.d(TAG, "CodecDocument new", AppSP.get().lastBookPath, AppSP.get().lastBookWidth,
                        AppSP.get().lastBookHeight);
                return cache;
            } catch (Exception e) {
                LOG.e(e);
                return null;
            }
        }
    }

    /**
     * Token of the running session, or null when the service is not up. Used by TTSNotification.
     */
    public static MediaSessionCompat.Token getMediaSessionToken() {
        final MediaSessionCompat session = sessionRef;
        return session != null ? session.getSessionToken() : null;
    }

    /**
     * Publishes the play/pause state to the media session. Without a PlaybackState the system
     * media controls (lock screen, quick settings, Bluetooth, Android Auto) have no actions to
     * show, so the session token on its own would not be enough.
     */
    /** Elapsed listening time: whole pages already read plus progress through the current one. */
    private static long currentPositionMs() {
        final long perPage = estimatedPageMs();
        if (perPage <= 0) {
            return 0L;
        }
        long position = Math.max(0, AppSP.get().lastBookPage) * perPage;
        final long start = pageStartMs;
        if (start > 0 && TTSEngine.get().isPlaying()) {
            position += Math.min(System.currentTimeMillis() - start, perPage);
        }
        final long duration = bookDurationMs();
        return duration > 0 ? Math.min(position, duration) : position;
    }

    static void updatePlaybackState() {
        try {
            final MediaSessionCompat session = sessionRef;
            if (session == null) {
                return;
            }
            final boolean playing = TTSEngine.get().isPlaying();
            // Keep the session active even while paused. Android 13+ renders a MediaStyle
            // notification only through the media controls, and hides it completely when the
            // session is inactive - TTSEngine.stop() deactivates it on pause, which would
            // otherwise make the notification vanish instead of showing a paused player.
            session.setActive(true);
            session.setPlaybackState(new PlaybackStateCompat.Builder()
                    .setActions(PlaybackStateCompat.ACTION_PLAY
                            | PlaybackStateCompat.ACTION_PAUSE
                            | PlaybackStateCompat.ACTION_PLAY_PAUSE
                            | PlaybackStateCompat.ACTION_STOP
                            | PlaybackStateCompat.ACTION_SKIP_TO_NEXT
                            | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                            | PlaybackStateCompat.ACTION_SEEK_TO)
                    // The timeline is now real time, so let the system extrapolate while playing -
                    // that keeps the bar moving smoothly between page updates.
                    .setState(playing ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED,
                            currentPositionMs(), playing ? 1f : 0f)
                    .build());
        } catch (Exception e) {
            LOG.e(e);
        }
    }

    /**
     * Routes a media-session transport callback through the same intent handling that the
     * notification buttons use, so both paths behave identically (mp3 mode included).
     */
    void dispatchAction(String action) {
        try {
            startService(new Intent(action, null, this, TTSService.class));
        } catch (Exception e) {
            LOG.e(e);
        }
    }

    /**
     * Publishes what the system media view shows: cover, title and - through DURATION - the length
     * of the seek bar. Without a duration Android draws no seek bar at all.
     */
    public static void updateMediaMetadata(String title, String subTitle, Bitmap cover) {
        try {
            final MediaSessionCompat session = sessionRef;
            if (session == null) {
                return;
            }
            final MediaMetadataCompat.Builder b = new MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, subTitle)
                    .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, subTitle)
                    .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, bookDurationMs());
            if (cover != null) {
                b.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, cover);
            }
            session.setMetadata(b.build());
        } catch (Exception e) {
            LOG.e(e);
        }
    }

    @TargetApi(Build.VERSION_CODES.ICE_CREAM_SANDWICH_MR1)
    private void playPage(String preText, int pageNumber, String anchor) {
        //releaseWakeLock();
        acquireWakeLock();
        mMediaSessionCompat.setActive(true);
        updatePlaybackState();

        if (!AppState.get().allowOtherMusic) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                mAudioManager.requestAudioFocus((AudioFocusRequest) audioFocusRequest);
            } else {
                mAudioManager.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        }

        LOG.d("playPage", preText, pageNumber, anchor);
        if (pageNumber != -1) {
            TTSEngine.get().stopEdgePlayback();
            isActivated = true;
            EventBus.getDefault()
                    .post(new MessagePageNumber(pageNumber));
            AppSP.get().lastBookPage = pageNumber;

            // Document open + page text extraction are expensive (up to seconds on
            // large PDFs) and used to run on the service main thread, freezing the
            // UI every time Play was pressed. Run the heavy tail on a worker.
            ttsWorker.execute(new Runnable() {
                public void run() {
                    playPageHeavy(preText, pageNumber, anchor);
                }
            });
        }
    
    }

    /** Single worker for TTS document work: keeps Play responsive. */
    private final java.util.concurrent.ExecutorService ttsWorker = java.util.concurrent.Executors.newSingleThreadExecutor();

    /** log tag of the TTS pipeline diagnostics (always-on, visible in release builds) */
    private static final String TTS_DIAG = "TtsDiag";

    /** posts the on-page word highlight for the flat word index (the system
     *  voice's onRangeStart drives it) */
    private void fireWordHighlight(final int idx) {
        if (idx < 0) {
            return;
        }
        final RectF wordRect = TTSEngine.get().getTTSWordRect(idx);
        final List<RectF> sentenceRects = TTSEngine.get().getTTSSentenceLineRects(idx);
        TTSEngine.get().setReadingMarker(
                AppSP.get().lastBookPath,
                AppSP.get().lastBookPage,
                idx,
                wordRect,
                sentenceRects);
        EventBus.getDefault()
                .post(new MessageTTSWord(AppSP.get().lastBookPage, idx, wordRect, sentenceRects));
        android.util.Log.i(TTS_DIAG,
                "tts word event: page=" + AppSP.get().lastBookPage
                        + " idx=" + idx + " rect=" + (wordRect != null));
    }

    private void fireDirectBoxHighlight(final int pageNumber, final int idx, final RectF rect) {
        if (idx < 0 || rect == null) {
            return;
        }
        EventBus.getDefault()
                .post(new MessageTTSWord(pageNumber, idx, new RectF(rect)));
        android.util.Log.i(TTS_DIAG,
                "tts word event: page=" + pageNumber
                        + " idx=" + idx + " rect=true");
    }

    private volatile String edgeResumeBookPath = null;
    private volatile int edgeResumePage = -1;
    private volatile int edgeResumeSegIdx = 0;
    private volatile int edgeResumeBoundaryIdx = 0;
    private volatile String activeEdgeBookPath = null;
    private volatile int activeEdgePage = -1;
    private volatile List<GemmaPageReader.Segment> activeEdgeSegments =
            java.util.Collections.emptyList();
    private static final ExecutorService elementNavExec = Executors.newSingleThreadExecutor();

    /** Parallel lookahead pool for pre-analyzing & pre-synthesizing upcoming pages (N+1, N+2) while page N plays. */
    private final ExecutorService nextPagePrefetchExec = Executors.newFixedThreadPool(4);
    private final java.util.concurrent.atomic.AtomicLong prefetchGeneration =
            new java.util.concurrent.atomic.AtomicLong(0);
    /** Pages whose background preparation is already scheduled this session (time-scheduled). */
    private final java.util.Map<Integer, Long> prefetchScheduled =
            java.util.Collections.synchronizedMap(new java.util.HashMap<Integer, Long>());
    /** A background prefetch task gives up after this many ms so one stuck AI retry can never
     *  clog an executor thread - the page becomes eligible again via the schedule TTL. */
    private static final long PREFETCH_TASK_DEADLINE_MS = 150_000L;
    /** Small per-page stagger so P+1 always reaches the AI gate before P+2..P+4. */
    private static final long PREFETCH_STAGGER_MS = 1_500L;

    /** BACKGROUND PAGE WORK gate: page analysis survives audio pause; cancelled only on
     *  page change / full stop (see PageWorkGate). 2026-12-01. */
    private final PageWorkGate pageWork = new PageWorkGate();
    private volatile String lastSpokenPageBookPath = null;
    private volatile int lastSpokenPageNumber = -2;
    private volatile String lastSpokenPageSummary = "";

    private void cancelNextPagePrefetch() {
        prefetchGeneration.incrementAndGet();
        synchronized (prefetchScheduled) {
            prefetchScheduled.clear();
        }
    }

    /**
     * While Edge TTS is actively speaking {@code currentPage}, asynchronously extracts the upcoming
     * pages ({@code currentPage + 1} and {@code currentPage + 2}) in parallel batches, streams/caches
     * Gemma's analysis, and pre-synthesizes their initial Edge TTS segments into {@link TtsPageDiskCache}
     * so page transitions start in 0 ms!
     */
    private void triggerNextPagePrefetchAsync(
            final String bookPath,
            final int currentPage,
            final int totalPages,
            final String currentSpokenSummary) {
        if (TxtUtils.isEmpty(bookPath) || currentPage + 1 >= totalPages) {
            return;
        }
        // A window refill must NOT cancel sibling pages that are still being prepared - that
        // was the "prefetch works only once" bug: every page start killed the in-flight
        // preparation of the very page needed next. Only a full stop invalidates running work.
        final long gen = prefetchGeneration.get();
        final EdgeTtsClient.CancelCheck prefetchCancel = new EdgeTtsClient.CancelCheck() {
            @Override
            public boolean isCancelled() {
                return prefetchGeneration.get() != gen || TTSEngine.get().isShutdown();
            }
        };

        // Rolling lookahead window (2026-12-20): prepare up to 4 upcoming pages in the
        // background on every page start so the listener never waits on the AI pipeline.
        for (final int nextPage : GemmaPageReader.planPrefetchPages(currentPage, totalPages,
                prefetchScheduled, System.currentTimeMillis(), GemmaPageReader.PREFETCH_SCHEDULE_TTL_MS)) {
            prefetchScheduled.put(nextPage, System.currentTimeMillis());
            final String prevSummaryHint = (nextPage == currentPage + 1) ? currentSpokenSummary : "";
            // Per-task deadline + stagger: a stuck retry gives up after 2.5 minutes and the
            // closer page always wins the single-flight AI gate over deeper window pages.
            final long taskStartMs = System.currentTimeMillis();
            final EdgeTtsClient.CancelCheck pageCancel = new EdgeTtsClient.CancelCheck() {
                @Override
                public boolean isCancelled() {
                    return prefetchCancel.isCancelled()
                            || System.currentTimeMillis() - taskStartMs > PREFETCH_TASK_DEADLINE_MS;
                }
            };
            nextPagePrefetchExec.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(PREFETCH_STAGGER_MS * (nextPage - currentPage - 1));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (pageCancel.isCancelled()) {
                        return;
                    }
                    try {
                        final boolean useGemma = AppState.get().ttsUseGemma;
                        final String customPrompt = AppState.get().ttsGemmaPrompt;
                        final String apiKey = useGemma ? GemmaPageReader.getEffectiveApiKey() : "";
                        final boolean hasGeminiKey = TxtUtils.isNotEmpty(apiKey)
                                || GemmaPageReader.hasAiAccess();

                        String nextRawText = "";
                        String nextCleanedText = "";
                        byte[] nextJpeg = null;
                        List<GemmaPageReader.AnchorBlock> nextAnchors = null;

                        CodecDocument dc = getDC();
                        if (dc == null || pageCancel.isCancelled()) {
                            return;
                        }
                        synchronized (dcLock) {
                            if (pageCancel.isCancelled() || nextPage >= dc.getPageCount()) {
                                return;
                            }
                            CodecPage np = dc.getPage(nextPage);
                            if (np == null) {
                                return;
                            }
                            try {
                                nextRawText = TxtUtils.replaceHTMLforTTS(np.getPageHTML());
                                nextCleanedText = AppState.get().ttsCleanText
                                        ? TtsTextCleaner.clean(nextRawText)
                                        : nextRawText;
                                boolean alreadyCached = useGemma && GemmaPageReader.isPageCachedOnDisk(
                                        bookPath, nextPage, nextRawText, customPrompt);
                                if (useGemma && hasGeminiKey && !alreadyCached) {
                                    List<TextWord> nextFlat = new ArrayList<TextWord>();
                                    try {
                                        TextWord[][] w2d = np.getText();
                                        if (w2d != null) {
                                            for (TextWord[] ln : w2d) {
                                                if (ln == null) continue;
                                                for (TextWord w : ln) {
                                                    if (w != null && TxtUtils.isNotEmpty(w.getWord())) {
                                                        nextFlat.add(w);
                                                    }
                                                }
                                            }
                                        }
                                        if (AppState.get().ttsCleanText) {
                                            TtsTextCleaner.dropUnspokenWords(nextFlat, nextCleanedText);
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                    List<RectF> nextVisualGaps = TtsPageElementNavigator.detectVisualFigureGaps(np, nextFlat);
                                    nextAnchors = TtsPageElementNavigator.buildAnchorBlocksForAi(nextFlat, nextVisualGaps);
                                    boolean needsVision = TtsPageElementNavigator.pageLikelyNeedsVision(nextRawText, nextVisualGaps);
                                    if (GemmaPageReader.shouldCapturePageVision(needsVision, nextRawText)) {
                                        nextJpeg = capturePageJpeg(np, nextRawText);
                                    }
                                }
                            } finally {
                                np.recycle();
                            }
                        }

                        if (pageCancel.isCancelled()) {
                            return;
                        }

                        String detectedLang = "";
                        String gemmaVoice = "";
                        VoiceFilterEngine.Params nextFilter = (useGemma && TxtUtils.isNotEmpty(customPrompt))
                                ? VoiceFilterEngine.Params.inferFromPrompt(customPrompt)
                                : VoiceFilterEngine.Params.NEUTRAL;
                        List<GemmaPageReader.Segment> nextSegments = null;

                        if (useGemma && (hasGeminiKey
                                || GemmaPageReader.isPageCachedOnDisk(bookPath, nextPage, nextRawText, customPrompt))) {
                            android.util.Log.i(TTS_DIAG,
                                    "tts prefetch next page start: page=" + nextPage);
                            GemmaPageReader.PageResult res = GemmaPageReader.analyzePageStreaming(
                                    apiKey,
                                    bookPath,
                                    nextPage,
                                    nextJpeg,
                                    nextRawText,
                                    nextAnchors,
                                    AppState.get().ttsEdgeVoice,
                                    customPrompt,
                                    prevSummaryHint,
                                    null,
                                    pageCancel);
                            if (pageCancel.isCancelled()) {
                                return;
                            }
                            if (res != null && !res.segments.isEmpty()) {
                                detectedLang = res.languageCode;
                                gemmaVoice = res.recommendedVoice;
                                if (res.voiceFilter != null) {
                                    nextFilter = res.voiceFilter;
                                }
                                nextSegments = res.segments;
                            }
                        }

                        if (pageCancel.isCancelled()) {
                            return;
                        }
                        if (nextSegments == null || nextSegments.isEmpty()) {
                            nextSegments = splitTextSegments(nextCleanedText);
                        }
                        if (nextSegments.isEmpty()) {
                            return;
                        }

                        // Pre-synthesize the first TWO spoken segments of upcoming pages into TtsPageDiskCache
                        int preSynthCount = 0;
                        for (int si = 0; si < nextSegments.size() && preSynthCount < 2 && !pageCancel.isCancelled(); si++) {
                            GemmaPageReader.Segment seg = nextSegments.get(si);
                            if (seg == null || seg.text == null || seg.text.trim().isEmpty()) {
                                continue;
                            }
                            String nextVoice = EdgeTtsClient.resolveSegmentVoice(
                                    AppState.get().ttsEdgeVoice, detectedLang,
                                    seg.voice, gemmaVoice, seg.text);
                            VoiceFilterEngine.Params f = seg.hasSpeakerVoiceFilter()
                                    ? seg.voiceFilter
                                    : (nextFilter != null ? nextFilter : VoiceFilterEngine.Params.NEUTRAL);
                            float effSpeed = Math.max(0.25f, Math.min(2.5f, AppState.get().ttsSpeed * f.rate));
                            float effPitch = Math.max(0.5f, Math.min(2.0f, AppState.get().ttsPitch * f.pitch));
                            File prefetchTmp = new File(getCacheDir(), "edge_tts/prefetch_p" + nextPage + "_s" + si + ".mp3");
                            EdgeTtsClient.synthesize(
                                    seg.text,
                                    nextVoice,
                                    detectedLang,
                                    effSpeed,
                                    effPitch,
                                    prefetchTmp,
                                    false,
                                    pageCancel);
                            try {
                                prefetchTmp.delete();
                            } catch (Throwable ignored) {}
                            preSynthCount++;
                        }
                        android.util.Log.i(TTS_DIAG,
                                "tts prefetch next page ready: page=" + nextPage);
                    } catch (GemmaPageReader.CancelledException ignored) {
                    } catch (Throwable t) {
                        LOG.d(TAG, "Next-page prefetch skipped:", t.getMessage());
                    }
                }
            });
        }
    }

    private void resetEdgeResumeState() {
        edgeResumeBookPath = null;
        edgeResumePage = -1;
        edgeResumeSegIdx = 0;
        edgeResumeBoundaryIdx = 0;
    }

    public static void clearEdgeResumeStateStatic() {
        final TTSService svc = serviceRef;
        if (svc != null) {
            svc.resetEdgeResumeState();
        }
    }

    /**
     * Called when the user explicitly taps on page text to place a new reading marker.
     * Clears any previous mid-segment Edge resume pointer and records the exact word marker.
     */
    public static void placeUserReadingMarker(
            String bookPath,
            int page,
            int wordIndex,
            RectF wordRect,
            List<RectF> sentenceRects) {
        final TTSService svc = serviceRef;
        if (svc != null) {
            svc.resetEdgeResumeState();
        }
        AppSP.get().lastBookParagraph = 0;
        TTSEngine.get().setReadingMarker(bookPath, page, wordIndex, wordRect, sentenceRects);
        EventBus.getDefault().post(new MessageTTSWord(page, wordIndex, wordRect, sentenceRects));
        android.util.Log.i(TTS_DIAG,
                "tts marker placed by tap: page=" + page + " idx=" + wordIndex);
    }

    /**
     * Outer transport buttons (`<` / `>`): moves backward or forward between pages.
     */
    public static void stepReadingPage(
            final Context context,
            final DocumentController controller,
            final int pageDelta) {
        if (GemmaLiveTalkController.get().isActive()) {
            GemmaLiveTalkController.get().stopSession();
        }
        if (TTSEngine.get().isMp3()) {
            if (pageDelta > 0) {
                TTSEngine.get().mp3Next();
            } else {
                TTSEngine.get().mp3Prev();
            }
            return;
        }
        final boolean wasPlaying = TTSEngine.get().isPlaying();
        int curPage0 = controller != null
                ? Math.max(0, controller.getCurentPageFirst1() - 1)
                : Math.max(0, AppSP.get().lastBookPage);
        int totalPages = controller != null
                ? Math.max(1, controller.getPageCount())
                : Math.max(1, AppSP.get().lastBookPageCount);
        int targetPage0 = Math.max(0, Math.min(totalPages - 1, curPage0 + pageDelta));
        if (targetPage0 == curPage0 && !wasPlaying) {
            return;
        }

        clearEdgeResumeStateStatic();
        TTSEngine.get().clearReadingMarker();
        AppSP.get().lastBookParagraph = 0;
        AppSP.get().lastBookPage = targetPage0;

        if (controller != null) {
            controller.onGoToPage(targetPage0 + 1);
        }
        try {
            EventBus.getDefault().post(new MessageTTSWord(targetPage0, -1));
        } catch (Throwable ignored) {}

        if (wasPlaying && context != null && isTTSGranted(context)) {
            if (controller != null && controller.getCurrentBook() != null) {
                playBookPage(
                        targetPage0,
                        controller.getCurrentBook().getPath(),
                        "",
                        controller.getBookWidth(),
                        controller.getBookHeight(),
                        BookCSS.get().fontSizeSp,
                        controller.getTitle());
            } else {
                final TTSService svc = serviceRef;
                if (svc != null) {
                    svc.playPage("", targetPage0, null);
                }
            }
        }
    }

    /**
     * Inner transport buttons right next to Play (`↺` / `↻`): steps the reading pointer
     * to the previous or next paragraph OR illustration/image on the page (wrapping across
     * page boundaries if at the first/last element), updating both highlight and playback!
     */
    public static void stepReadingElement(
            final Context context,
            final DocumentController controller,
            final int elementDelta) {
        if (GemmaLiveTalkController.get().isActive()) {
            GemmaLiveTalkController.get().stopSession();
        }
        if (TTSEngine.get().isMp3() && TTSEngine.get().mp != null) {
            try {
                int pos = TTSEngine.get().mp.getCurrentPosition();
                int dur = TTSEngine.get().mp.getDuration();
                int target = Math.max(0, Math.min(dur, pos + (elementDelta > 0 ? 10_000 : -10_000)));
                TTSEngine.get().mp.seekTo(target);
            } catch (Throwable ignored) {}
            return;
        }

        final boolean wasPlaying = TTSEngine.get().isPlaying();
        final Handler uiHandler = new Handler(Looper.getMainLooper());

        elementNavExec.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final TTSService svc = serviceRef;
                    String bookPath = (controller != null && controller.getCurrentBook() != null)
                            ? controller.getCurrentBook().getPath()
                            : AppSP.get().lastBookPath;
                    if (TxtUtils.isEmpty(bookPath)) {
                        return;
                    }
                    int curPage0 = controller != null
                            ? Math.max(0, controller.getCurentPageFirst1() - 1)
                            : Math.max(0, AppSP.get().lastBookPage);
                    int totalPages = controller != null
                            ? Math.max(1, controller.getPageCount())
                            : Math.max(1, AppSP.get().lastBookPageCount);

                    CodecDocument doc = controller != null
                            ? controller.getCodecDocument()
                            : (svc != null ? svc.getDC() : null);
                    if (doc == null) {
                        return;
                    }

                    List<GemmaPageReader.Segment> activeSegs = null;
                    int activeSegIdx = -1;
                    if (svc != null
                            && bookPath.equals(svc.activeEdgeBookPath)
                            && svc.activeEdgePage == curPage0
                            && !svc.activeEdgeSegments.isEmpty()) {
                        activeSegs = svc.activeEdgeSegments;
                        if (bookPath.equals(svc.edgeResumeBookPath) && svc.edgeResumePage == curPage0) {
                            activeSegIdx = svc.edgeResumeSegIdx;
                        }
                    }

                    boolean markerOnCurPage = TTSEngine.get().hasReadingMarkerForPage(bookPath, curPage0);
                    int curWordIdx = markerOnCurPage ? TTSEngine.get().getReadingMarkerWordIndex() : -1;
                    RectF curMarkerRect = markerOnCurPage ? TTSEngine.get().getReadingMarkerWordRect() : null;

                    List<TtsPageElementNavigator.NavElement> elems =
                            TtsPageElementNavigator.extractPageElements(doc, bookPath, curPage0, activeSegs);
                    int curIdx = TtsPageElementNavigator.findCurrentElementIndex(
                            elems, curWordIdx, curMarkerRect, activeSegIdx);

                    int nextIdx;
                    if (curIdx < 0) {
                        nextIdx = elementDelta > 0 ? 0 : (elems.size() - 1);
                    } else {
                        nextIdx = curIdx + elementDelta;
                    }

                    int targetPage0 = curPage0;
                    TtsPageElementNavigator.NavElement targetElem = null;
                    if (!elems.isEmpty() && nextIdx >= 0 && nextIdx < elems.size()) {
                        targetElem = elems.get(nextIdx);
                    } else {
                        int adjPage0 = curPage0 + (elementDelta > 0 ? 1 : -1);
                        if (adjPage0 < 0 || adjPage0 >= totalPages) {
                            return;
                        }
                        targetPage0 = adjPage0;
                        List<TtsPageElementNavigator.NavElement> adjElems =
                                TtsPageElementNavigator.extractPageElements(doc, bookPath, adjPage0, null);
                        if (!adjElems.isEmpty()) {
                            targetElem = adjElems.get(elementDelta > 0 ? 0 : (adjElems.size() - 1));
                        }
                    }

                    final int finalPage0 = targetPage0;
                    final String finalBookPath = bookPath;
                    final TtsPageElementNavigator.NavElement chosen = targetElem;

                    AppSP.get().lastBookPage = finalPage0;
                    AppSP.get().lastBookParagraph = 0;

                    if (chosen != null) {
                        TTSEngine.get().setReadingMarker(
                                finalBookPath,
                                finalPage0,
                                chosen.firstWordIndex,
                                chosen.focusRect,
                                chosen.lineRects);
                        if (svc != null) {
                            if (chosen.gemmaSegmentIndex >= 0 && finalPage0 == curPage0) {
                                svc.edgeResumeBookPath = finalBookPath;
                                svc.edgeResumePage = finalPage0;
                                svc.edgeResumeSegIdx = chosen.gemmaSegmentIndex;
                                svc.edgeResumeBoundaryIdx = 0;
                            } else {
                                svc.resetEdgeResumeState();
                            }
                        }
                        android.util.Log.i(TTS_DIAG,
                                "tts step element: page=" + finalPage0
                                        + " isImage=" + chosen.isImage
                                        + " wordIdx=" + chosen.firstWordIndex);
                    } else {
                        TTSEngine.get().clearReadingMarker();
                        if (svc != null) {
                            svc.resetEdgeResumeState();
                        }
                    }

                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (controller != null && controller.getCurentPageFirst1() != finalPage0 + 1) {
                                controller.onGoToPage(finalPage0 + 1);
                            }
                            if (chosen != null) {
                                EventBus.getDefault().post(new MessageTTSWord(
                                        finalPage0,
                                        chosen.firstWordIndex,
                                        chosen.focusRect,
                                        chosen.lineRects));
                            } else {
                                EventBus.getDefault().post(new MessageTTSWord(finalPage0, -1));
                            }
                            if (wasPlaying && context != null && isTTSGranted(context)) {
                                if (controller != null && controller.getCurrentBook() != null) {
                                    playBookPage(
                                            finalPage0,
                                            finalBookPath,
                                            "",
                                            controller.getBookWidth(),
                                            controller.getBookHeight(),
                                            BookCSS.get().fontSizeSp,
                                            controller.getTitle());
                                } else if (svc != null) {
                                    svc.playPage("", finalPage0, null);
                                }
                            }
                        }
                    });
                } catch (Throwable t) {
                    LOG.e(t);
                }
            }
        });
    }

    private byte[] capturePageJpeg(CodecPage page, String rawPageText) {
        if (page == null) {
            return null;
        }
        try {
            int pw = page.getWidth();
            int ph = page.getHeight();
            if (pw <= 0 || ph <= 0) {
                return null;
            }
            // Quality parity with the pre-GLM reader (0880170): 768px thumbnail, cap 1024, JPEG q72
            // — now overridable live from the site tuning panel.
            int thumbPx = GemmaPageReader.tuningImageThumb;
            if (GemmaPageReader.hasFormulaOrDecimalUnitSignals(rawPageText)) {
                // 2026-12-01: dense math pages need a sharper render - at 768px the vision
                // model cannot read small formula glyphs and skipped/misread ~half the
                // symbols. Boost to at least 1024px (bounded by the site imageMaxDim).
                thumbPx = Math.max(thumbPx, Math.min(1024, GemmaPageReader.tuningImageMaxDim));
            }
            Bitmap bmp = page.renderThumbnail(thumbPx);
            if (bmp == null) {
                return null;
            }
            Bitmap scaled = bmp;
            try {
                int w = bmp.getWidth();
                int h = bmp.getHeight();
                if (Math.max(w, h) > GemmaPageReader.tuningImageMaxDim) {
                    float scale = ((float) GemmaPageReader.tuningImageMaxDim) / Math.max(w, h);
                    scaled = Bitmap.createScaledBitmap(
                            bmp,
                            Math.max(1, Math.round(w * scale)),
                            Math.max(1, Math.round(h * scale)),
                            true);
                }
                ByteArrayOutputStream baos = new ByteArrayOutputStream(65536);
                scaled.compress(Bitmap.CompressFormat.JPEG, GemmaPageReader.tuningImageQuality, baos);
                return baos.toByteArray();
            } finally {
                if (scaled != null && scaled != bmp) {
                    scaled.recycle();
                }
            }
        } catch (Throwable t) {
            LOG.e(t);
            return null;
        }
    }

    private void showToastAsync(final String msg) {
        if (TxtUtils.isEmpty(msg)) {
            return;
        }
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {}
            }
        });
    }

    private void cleanEdgeTempDir() {
        try {
            File dir = new File(getCacheDir(), "edge_tts");
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    f.delete();
                }
            }
        } catch (Throwable ignored) {}
    }

    private List<GemmaPageReader.Segment> splitTextSegments(String text) {
        List<GemmaPageReader.Segment> out = new ArrayList<GemmaPageReader.Segment>();
        if (TxtUtils.isEmpty(text)) {
            return out;
        }
        String clean = text.replace(TxtUtils.TTS_PAUSE, " ").replaceAll("\\s+", " ").trim();
        if (clean.isEmpty()) {
            return out;
        }
        final int maxChunk = 1400;
        int pos = 0;
        while (pos < clean.length()) {
            int end = Math.min(clean.length(), pos + maxChunk);
            if (end < clean.length()) {
                int breakAt = -1;
                for (int i = end; i > pos + 400; i--) {
                    char ch = clean.charAt(i - 1);
                    if (ch == '.' || ch == '!' || ch == '?' || ch == '\n') {
                        breakAt = i;
                        break;
                    }
                }
                if (breakAt < 0) {
                    int space = clean.lastIndexOf(' ', end);
                    if (space > pos + 200) {
                        breakAt = space;
                    }
                }
                if (breakAt > pos) {
                    end = breakAt;
                }
            }
            String piece = clean.substring(pos, end).trim();
            if (!piece.isEmpty()) {
                out.add(new GemmaPageReader.Segment(false, piece, null));
            }
            pos = end;
        }
        return out;
    }

    private void playPageHeavy(String preText, int pageNumber, String anchor) {
        
            CodecDocument dc = getDC();
            if (dc == null) {
                LOG.d(TAG, "CodecDocument", "is NULL");
                TTSNotification.hideNotification();
                stopMediaSesstionAndReleaweWakeLock();
                return;
            }

            int totalPageCount;
            String rawPageText;
            String pageHTML;
            List<TextWord> capturedFlat = null;
            List<GemmaPageReader.AnchorBlock> pageAnchors = null;
            byte[] pageJpegBytes = null;
            final boolean wantEdgeAi = AppState.get().ttsUseEdgeAi && !AppState.get().isEnableAccessibility;
            final boolean wantGemma = wantEdgeAi && AppState.get().ttsUseGemma;
            final String apiKey = wantGemma ? GemmaPageReader.getEffectiveApiKey() : "";
            final boolean hasGeminiKey = TxtUtils.isNotEmpty(apiKey)
                    || GemmaPageReader.hasAiAccess();
            boolean gemmaCachedOnDisk = false;

            if (wantEdgeAi) {
                EdgeTtsClient.prewarmPoolAsync(2);
                if (wantGemma && hasGeminiKey) {
                    GemmaPageReader.prewarmConnectionAsync();
                }
            }

            synchronized (dcLock) {
                totalPageCount = dc.getPageCount();
                AppSP.get().lastBookPageCount = totalPageCount;
                LOG.d(TAG, "CodecDocument PageCount", pageNumber, AppSP.get().lastBookPageCount);
                if (pageNumber >= AppSP.get().lastBookPageCount) {
                    Vibro.vibrateFinish();
                    LOG.d(TAG, "CodecDocument Book is Finished");
                    EventBus.getDefault()
                            .post(new TtsStatus());

                    stopMediaSesstionAndReleaweWakeLock();
                    stopSelf();
                    return;
                }

                CodecPage page = dc.getPage(pageNumber);
                if (page == null) {
                    EventBus.getDefault()
                            .post(new TtsStatus());

                    stopMediaSesstionAndReleaweWakeLock();
                    stopSelf();
                    return;
                }
                try {
                    rawPageText = TxtUtils.replaceHTMLforTTS(page.getPageHTML());
                    pageHTML = rawPageText;
                    if (AppState.get().ttsCleanText) {
                        pageHTML = TtsTextCleaner.clean(pageHTML);
                    }
                    try {
                        TextWord[][] words2d = page.getText();
                        List<TextWord> flat = new ArrayList<TextWord>();
                        if (words2d != null) {
                            for (TextWord[] line : words2d) {
                                if (line == null) {
                                    continue;
                                }
                                for (TextWord w : line) {
                                    if (w == null || TxtUtils.isEmpty(w.getWord())) {
                                        continue;
                                    }
                                    flat.add(w);
                                }
                            }
                        }
                        if (AppState.get().ttsCleanText) {
                            TtsTextCleaner.dropUnspokenWords(flat, pageHTML);
                        }
                        capturedFlat = flat;
                        final int offset = TTSEngine.countAlignerTokens(preText);
                        TTSEngine.get().setTTSSourceWords(flat, offset, 0);
                        android.util.Log.i(TTS_DIAG,
                                "tts words: captured=" + flat.size() + " offset=" + offset);
                    } catch (Throwable t) {
                        LOG.e(t);
                        android.util.Log.i(TTS_DIAG,
                                "tts words FAILED: " + t);
                        TTSEngine.get().setTTSSourceWords(null, 0, 0);
                    }

                    // Build real paragraph/figure anchors and capture JPEG when Gemma 4 or Z.ai glm-4.6v-flash needs vision
                    gemmaCachedOnDisk = wantGemma && GemmaPageReader.isPageCachedOnDisk(
                            AppSP.get().lastBookPath, pageNumber, rawPageText, AppState.get().ttsGemmaPrompt);
                    if (wantGemma && hasGeminiKey && !gemmaCachedOnDisk) {
                        List<RectF> visualGaps = TtsPageElementNavigator.detectVisualFigureGaps(page, capturedFlat);
                        pageAnchors = TtsPageElementNavigator.buildAnchorBlocksForAi(capturedFlat, visualGaps);
                        boolean needsVision = TtsPageElementNavigator.pageLikelyNeedsVision(rawPageText, visualGaps);
                        if (GemmaPageReader.shouldCapturePageVision(needsVision, rawPageText)) {
                            pageJpegBytes = capturePageJpeg(page, rawPageText);
                        }
                    }
                } finally {
                    page.recycle();
                }
            }

            // Determine if we are resuming from an active word marker (paused word or user-tapped word)
            int resumeWordIdx = 0;
            if (TxtUtils.isEmpty(anchor)
                    && TTSEngine.get().hasReadingMarkerForPage(AppSP.get().lastBookPath, pageNumber)) {
                int rawMarkerIdx = TTSEngine.get().getReadingMarkerWordIndex();
                RectF markerRect = TTSEngine.get().getReadingMarkerWordRect();
                if (capturedFlat != null && !capturedFlat.isEmpty()) {
                    if (markerRect != null) {
                        // Resolve against cleaned flat list by exact rectangle center so TtsTextCleaner
                        // junk-word removal never shifts the tapped word index!
                        float cx = markerRect.centerX();
                        float cy = markerRect.centerY();
                        int bestIdx = -1;
                        float bestDist = Float.MAX_VALUE;
                        for (int wi = 0; wi < capturedFlat.size(); wi++) {
                            TextWord tw = capturedFlat.get(wi);
                            if (tw != null) {
                                if (tw.contains(cx, cy)) {
                                    bestIdx = wi;
                                    break;
                                }
                                float dx = tw.centerX() - cx;
                                float dy = tw.centerY() - cy;
                                float d2 = dx * dx + dy * dy;
                                if (d2 < bestDist) {
                                    bestDist = d2;
                                    bestIdx = wi;
                                }
                            }
                        }
                        if (bestIdx >= 0) {
                            resumeWordIdx = bestIdx;
                        } else {
                            resumeWordIdx = Math.max(0, Math.min(rawMarkerIdx, capturedFlat.size() - 1));
                        }
                    } else {
                        resumeWordIdx = Math.max(0, Math.min(rawMarkerIdx, capturedFlat.size() - 1));
                    }
                }
            }

            if (TxtUtils.isNotEmpty(anchor)) {
                int indexOf = pageHTML.indexOf(anchor);
                if (indexOf > 0) {
                    String beforeAnchor = pageHTML.substring(0, indexOf);
                    int anchorWordOffset = TTSEngine.countAlignerTokens(beforeAnchor);
                    pageHTML = pageHTML.substring(indexOf);
                    if (capturedFlat != null) {
                        TTSEngine.get().setTTSSourceWords(
                                capturedFlat,
                                TTSEngine.countAlignerTokens(preText),
                                anchorWordOffset);
                        resumeWordIdx = anchorWordOffset;
                    }
                    LOG.d("find anchor new text", pageHTML);
                }
                int rawIdx = rawPageText != null ? rawPageText.indexOf(anchor) : -1;
                if (rawIdx > 0) {
                    rawPageText = rawPageText.substring(rawIdx);
                }
                gemmaCachedOnDisk = wantGemma && GemmaPageReader.isPageCachedOnDisk(
                        AppSP.get().lastBookPath, pageNumber, rawPageText, AppState.get().ttsGemmaPrompt);
            }

            LOG.d(TAG, pageHTML);

            if (TxtUtils.isEmpty(pageHTML) && !(wantGemma && (gemmaCachedOnDisk
                    || (hasGeminiKey && GemmaPageReader.isVisionSupported() && pageJpegBytes != null)))) {
                LOG.d("empty page play next one", emptyPageCount);
                emptyPageCount++;
                if (emptyPageCount < 3) {
                    TTSEngine.get().clearReadingMarker();
                    playPage("", AppSP.get().lastBookPage + 1, null);
                } else {
                    stopMediaSesstionAndReleaweWakeLock();
                }
                return;
            }
            emptyPageCount = 0;

            if (wantEdgeAi && playPageWithEdgeAi(totalPageCount, pageNumber, preText, rawPageText, pageHTML, pageJpegBytes, pageAnchors, resumeWordIdx)) {
                return;
            }
            if (TxtUtils.isEmpty(pageHTML)) {
                LOG.d("empty page after EdgeAi fallback, play next one");
                TTSEngine.get().clearReadingMarker();
                playPage("", AppSP.get().lastBookPage + 1, null);
                return;
            }

            // System TTS path: if resuming from a word marker on this page, slice pageHTML from that exact word!
            if (resumeWordIdx >= 0 && capturedFlat != null && !capturedFlat.isEmpty()) {
                if (resumeWordIdx > 0) {
                    int[] matchedIdx = new int[]{0};
                    String sliced = TTSEngine.sliceTextFromWordIndex(pageHTML, capturedFlat, resumeWordIdx, matchedIdx);
                    if (TxtUtils.isNotEmpty(sliced) && matchedIdx[0] > 0) {
                        pageHTML = sliced;
                        preText = "";
                        AppSP.get().lastBookParagraph = 0;
                        TTSEngine.get().setTTSSourceWords(capturedFlat, 0, matchedIdx[0]);
                        android.util.Log.i(TTS_DIAG,
                                "tts resume system from wordIdx=" + matchedIdx[0]);
                    }
                } else {
                    android.util.Log.i(TTS_DIAG,
                            "tts resume system from wordIdx=0");
                }
            }

            String[] parts = TxtUtils.getParts(pageHTML);
            String firstPart =
                    pageNumber + 1 >= AppSP.get().lastBookPageCount || AppState.get().ttsTunnOnLastWord ? pageHTML :
                            parts[0];
            final String secondPart =
                    pageNumber + 1 >= AppSP.get().lastBookPageCount || AppState.get().ttsTunnOnLastWord ? "" : parts[1];

            if (TxtUtils.isNotEmpty(preText)) {
                char last = preText.charAt(preText.length() - 1);
                if (last == '-') {
                    preText = TxtUtils.replaceLast(preText, "-", "");
                    firstPart = preText + firstPart;
                } else {
                    firstPart = preText + " " + firstPart;
                }
            }
            final String preText1 = preText;

            if (Build.VERSION.SDK_INT >= 15) {
                TTSEngine.get()
                         .setUtteranceProgressListenerCompat(new UtteranceProgressListener() {
                             @Override public void onStart(String utteranceId) {
                                 LOG.d(TAG, "onUtteranceCompleted onStart", utteranceId);
                             }

                             /**
                              * Continuous reading with the system voice: Google TTS
                              * reports the spoken char range per word - map it to
                              * the page's word boxes and highlight it (API 26+).
                              */
                             @Override public void onRangeStart(String utteranceId, int start,
                                     int end, int frame) {
                                 LOG.d(TAG, "onRangeStart", utteranceId, start, end);
                                 if (utteranceId == null || !AppState.get().ttsWordHighlight) {
                                     return;
                                 }
                                 fireWordHighlight(
                                         TTSEngine.get().flatForRangeStart(utteranceId, start));
                             }

                             @Override public void onError(String utteranceId) {
                                 LOG.d(TAG, "onUtteranceCompleted onError", utteranceId);
                                 if (!utteranceId.equals(TTSEngine.UTTERANCE_ID_DONE)) {
                                     return;
                                 }
                                 stopMediaSesstionAndReleaweWakeLock();
                                 EventBus.getDefault()
                                         .post(new TtsStatus());
                             }

                             @Override public void onDone(String utteranceId) {

                                 LOG.d(TAG, "onUtteranceCompleted", utteranceId);
                                 if (utteranceId.startsWith(TTSEngine.STOP_SIGNAL)) {
                                     stopMediaSesstionAndReleaweWakeLock();

                                     return;
                                 }
                                 if (utteranceId.startsWith(TTSEngine.FINISHED_SIGNAL)) {
                                     if (TxtUtils.isNotEmpty(preText1)) {
                                         AppSP.get().lastBookParagraph =
                                                 Integer.parseInt(utteranceId.replace(TTSEngine.FINISHED_SIGNAL, ""));
                                     } else {
                                         AppSP.get().lastBookParagraph = Integer.parseInt(
                                                 utteranceId.replace(TTSEngine.FINISHED_SIGNAL, "")) + 1;
                                     }
                                     return;
                                 }

                                 if (!utteranceId.equals(TTSEngine.UTTERANCE_ID_DONE)) {
                                     LOG.d(TAG, "onUtteranceCompleted skip", utteranceId);
                                     return;
                                 }

                                 if (System.currentTimeMillis() > TempHolder.get().timerFinishTime) {
                                     LOG.d(TAG, "Update-timer-Stop1");
                                     stopMediaSesstionAndReleaweWakeLock();
                                     stopSelf();
                                     return;
                                 }

                                 onPageSpeechFinished();
                                 TTSEngine.get().clearReadingMarker();
                                 AppSP.get().lastBookParagraph = 0;
                                 playPage(secondPart, AppSP.get().lastBookPage + 1, null);
                             }
                         });
            } else {
                TTSEngine.get()
                         .setLegacyUtteranceListenerCompat(new OnUtteranceCompletedListener() {
                             @Override public void onUtteranceCompleted(String utteranceId) {
                                 if (utteranceId.startsWith(TTSEngine.STOP_SIGNAL)) {
                                     stopMediaSesstionAndReleaweWakeLock();

                                     return;
                                 }
                                 if (utteranceId.startsWith(TTSEngine.FINISHED_SIGNAL)) {
                                     if (TxtUtils.isNotEmpty(preText1)) {
                                         AppSP.get().lastBookParagraph =
                                                 Integer.parseInt(utteranceId.replace(TTSEngine.FINISHED_SIGNAL, ""));
                                     } else {
                                         AppSP.get().lastBookParagraph = Integer.parseInt(
                                                 utteranceId.replace(TTSEngine.FINISHED_SIGNAL, "")) + 1;
                                     }
                                     return;
                                 }

                                 if (!utteranceId.equals(TTSEngine.UTTERANCE_ID_DONE)) {
                                     LOG.d(TAG, "onUtteranceCompleted skip", "");
                                     return;
                                 }

                                 LOG.d(TAG, "onUtteranceCompleted", utteranceId);
                                 if (System.currentTimeMillis() > TempHolder.get().timerFinishTime) {
                                     LOG.d(TAG, "Update-timer-Stop2");
                                     stopMediaSesstionAndReleaweWakeLock();
                                     stopSelf();
                                     return;
                                 }

                                 onPageSpeechFinished();
                                 TTSEngine.get().clearReadingMarker();
                                 AppSP.get().lastBookParagraph = 0;
                                 playPage(secondPart, AppSP.get().lastBookPage + 1, null);
                             }
                         });
            }

            onPageSpeechStarted(firstPart);
            NarratorMusicCatalog.Player.get().applySegmentCue(
                    NarratorMusicCatalog.inferFallbackTrackFromTextAndPrompt(firstPart, AppState.get().ttsGemmaPrompt),
                    0.18f);

            TTSEngine.get()
                     .speek(firstPart);

            TTSNotification.show(AppSP.get().lastBookPath, pageNumber + 1, dc.getPageCount());
            LOG.d("TtsStatus send");
            EventBus.getDefault()
                    .post(new TtsStatus());

            TTSNotification.showLast();

            new Thread(() -> {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                }
                AppBook load = SharedBooks.load(AppSP.get().lastBookPath);
                load.currentPageChanged(pageNumber + 1, AppSP.get().lastBookPageCount);

                SharedBooks.saveAsync(load);
                AppProfile.save(this);
            }, "@T TTS Save").start();
            }

    private boolean playPageWithEdgeAi(
            final int totalPages,
            final int pageNumber,
            final String preText,
            final String rawPageText,
            final String cleanedPageText,
            final byte[] pageJpegBytes,
            final List<GemmaPageReader.AnchorBlock> pageAnchors,
            final int resumeWordIdx) {
        final long sessionToken = TTSEngine.get().beginEdgeSession();
        final EdgeTtsClient.CancelCheck cancel = new EdgeTtsClient.CancelCheck() {
            @Override
            public boolean isCancelled() {
                return !TTSEngine.get().isEdgeSessionValid(sessionToken);
            }
        };

        TTSNotification.show(AppSP.get().lastBookPath, pageNumber + 1, totalPages);
        EventBus.getDefault().post(new TtsStatus());
        updatePlaybackState();
        TTSNotification.showLast();

        // BACKGROUND PAGE WORK (2026-12-01): the page ANALYSIS below must survive audio
        // pause (edge-session teardown silences playback only). It is cancelled when the
        // reader moves to another page or narration fully stops - never by a brief pause.
        final long workGen = pageWork.begin(AppSP.get().lastBookPath + "#" + pageNumber);
        final EdgeTtsClient.CancelCheck workCancel = new EdgeTtsClient.CancelCheck() {
            @Override
            public boolean isCancelled() {
                return pageWork.isCancelled(workGen)
                        || (TTSEngine.get() != null && TTSEngine.get().isShutdown());
            }
        };

        final String bookPath = AppSP.get().lastBookPath;
        final String bookTitleHint = placeholderText();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ignored) {}
                try {
                    AppBook load = SharedBooks.load(bookPath);
                    load.currentPageChanged(pageNumber + 1, AppSP.get().lastBookPageCount);
                    SharedBooks.saveAsync(load);
                    AppProfile.save(TTSService.this);
                } catch (Throwable ignored) {}
                // Backfill up to the previous 10 pages in NarratorContextTracker so Live Voice Conversation
                // always has the complete 10-page reading history even if narration started mid-book!
                backfillPreviousTenPagesForLiveContext(bookPath, pageNumber);
            }
        }, "@T TTS Save").start();

        final boolean useGemma = AppState.get().ttsUseGemma;
        final String customPrompt = AppState.get().ttsGemmaPrompt;
        VoiceFilterEngine.Params initialFilter = VoiceFilterEngine.Params.NEUTRAL;
        if (useGemma && TxtUtils.isNotEmpty(customPrompt)) {
            initialFilter = VoiceFilterEngine.Params.inferFromPrompt(customPrompt);
        }
        final String prevContext = (bookPath != null
                && bookPath.equals(lastSpokenPageBookPath)
                && lastSpokenPageNumber == pageNumber - 1)
                ? lastSpokenPageSummary
                : "";
        final String apiKey = useGemma ? GemmaPageReader.getEffectiveApiKey() : "";
        final boolean canStreamGemma = useGemma && (TxtUtils.isNotEmpty(apiKey)
                || GemmaPageReader.hasAiAccess()
                || GemmaPageReader.isPageCachedOnDisk(bookPath, pageNumber, rawPageText, customPrompt));

        final File cacheDir = new File(getCacheDir(), "edge_tts");
        if (!cacheDir.exists()) {
            cacheDir.mkdirs();
        }

        // Parallel batch synthesis pool (3 concurrent Edge TTS WebSocket workers) + real-time SSE streaming
        // state so Segment 0 synthesizes & speaks immediately while Gemma streams Segments 1..N!
        final ExecutorService batchSynthExec = Executors.newFixedThreadPool(3);
        final ExecutorService gemmaStreamExec = Executors.newSingleThreadExecutor();
        final Object streamLock = new Object();
        final List<GemmaPageReader.Segment> streamedSegments = new ArrayList<GemmaPageReader.Segment>();
        final java.util.Map<Integer, Future<EdgeTtsClient.SynthesisResult>> preSynthMap =
                new java.util.concurrent.ConcurrentHashMap<Integer, Future<EdgeTtsClient.SynthesisResult>>();
        final String[] headerLangHolder = new String[]{""};
        final String[] headerVoiceHolder = new String[]{""};
        final String[] pageBgMusicHolder = new String[]{""};
        final float[] pageBgVolumeHolder = new float[]{0.18f};
        final VoiceFilterEngine.Params[] filterHolder = new VoiceFilterEngine.Params[]{initialFilter};
        final boolean[] streamDoneHolder = new boolean[]{false};

        final boolean isCleanPageStart = resumeWordIdx <= 0 && !(bookPath != null
                && bookPath.equals(edgeResumeBookPath)
                && pageNumber == edgeResumePage
                && (edgeResumeSegIdx > 0 || edgeResumeBoundaryIdx > 0));

        if (canStreamGemma) {
            gemmaStreamExec.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        GemmaPageReader.PageResult res = GemmaPageReader.analyzePageStreaming(
                                apiKey,
                                bookPath,
                                pageNumber,
                                pageJpegBytes,
                                rawPageText,
                                pageAnchors,
                                AppState.get().ttsEdgeVoice,
                                customPrompt,
                                prevContext,
                                new GemmaPageReader.StreamListener() {
                                    @Override
                                    public void onHeaderReady(
                                            String languageCode,
                                            String recommendedVoice,
                                            VoiceFilterEngine.Params vf,
                                            String bgMusic,
                                            float bgVolume) {
                                        synchronized (streamLock) {
                                            if (TxtUtils.isNotEmpty(languageCode)) {
                                                headerLangHolder[0] = languageCode;
                                            }
                                            if (TxtUtils.isNotEmpty(recommendedVoice)) {
                                                headerVoiceHolder[0] = recommendedVoice;
                                            }
                                            if (vf != null) {
                                                filterHolder[0] = vf;
                                            }
                                            if (TxtUtils.isNotEmpty(bgMusic)) {
                                                pageBgMusicHolder[0] = bgMusic;
                                            }
                                            pageBgVolumeHolder[0] = bgVolume;
                                            streamLock.notifyAll();
                                        }
                                    }

                                    @Override
                                    public void onSegmentReady(final int index, final GemmaPageReader.Segment segment) {
                                        if (segment == null || segment.text == null || segment.text.trim().isEmpty()) {
                                            return;
                                        }
                                        final String segVoice;
                                        final String segLang;
                                        final float segSpeed;
                                        final float segPitch;
                                        final int assignedIdx;
                                        synchronized (streamLock) {
                                            assignedIdx = streamedSegments.size();
                                            streamedSegments.add(segment);
                                            segLang = headerLangHolder[0];
                                            segVoice = EdgeTtsClient.resolveSegmentVoice(
                                                    AppState.get().ttsEdgeVoice,
                                                    segLang,
                                                    segment.voice,
                                                    headerVoiceHolder[0],
                                                    segment.text);
                                            VoiceFilterEngine.Params vf = segment.hasSpeakerVoiceFilter()
                                                    ? segment.voiceFilter
                                                    : (filterHolder[0] != null
                                                            ? filterHolder[0] : VoiceFilterEngine.Params.NEUTRAL);
                                            segSpeed = Math.max(0.25f, Math.min(2.5f, AppState.get().ttsSpeed * vf.rate));
                                            segPitch = Math.max(0.5f, Math.min(2.0f, AppState.get().ttsPitch * vf.pitch));
                                            NarratorContextTracker.get().onSegmentlistExpanded(
                                                    streamedSegments, segVoice, segLang, vf);
                                            activeEdgeBookPath = bookPath;
                                            activeEdgePage = pageNumber;
                                            activeEdgeSegments = new ArrayList<GemmaPageReader.Segment>(streamedSegments);
                                            streamLock.notifyAll();
                                        }
                                        // Immediately kick off parallel Edge TTS synthesis on the batch pool as soon
                                        // as each segment streams out of Gemma!
                                        if (!cancel.isCancelled() && !batchSynthExec.isShutdown()) {
                                            try {
                                                Future<EdgeTtsClient.SynthesisResult> fut = batchSynthExec.submit(
                                                        new Callable<EdgeTtsClient.SynthesisResult>() {
                                                            @Override
                                                            public EdgeTtsClient.SynthesisResult call() throws Exception {
                                                                File out = new File(cacheDir,
                                                                        "seg_" + sessionToken + "_" + assignedIdx + ".mp3");
                                                                return EdgeTtsClient.synthesize(
                                                                        segment.text,
                                                                        segVoice,
                                                                        segLang,
                                                                        segSpeed,
                                                                        segPitch,
                                                                        out,
                                                                        false,
                                                                        cancel);
                                                            }
                                                        });
                                                preSynthMap.put(assignedIdx, fut);
                                            } catch (Throwable ignored) {
                                            }
                                        }
                                    }
                                },
                                workCancel);

                        synchronized (streamLock) {
                            if (res != null && !res.segments.isEmpty()) {
                                if (TxtUtils.isNotEmpty(res.languageCode)) headerLangHolder[0] = res.languageCode;
                                if (TxtUtils.isNotEmpty(res.recommendedVoice)) headerVoiceHolder[0] = res.recommendedVoice;
                                if (res.voiceFilter != null) filterHolder[0] = res.voiceFilter;
                                if (TxtUtils.isNotEmpty(res.bgMusic)) pageBgMusicHolder[0] = res.bgMusic;
                                pageBgVolumeHolder[0] = res.bgVolume;
                                if (streamedSegments.isEmpty()) {
                                    streamedSegments.addAll(res.segments);
                                }
                            }
                        }
                    } catch (GemmaPageReader.CancelledException ignored) {
                    } catch (Throwable t) {
                        LOG.e(t);
                    } finally {
                        synchronized (streamLock) {
                            streamDoneHolder[0] = true;
                            streamLock.notifyAll();
                        }
                    }
                }
            });

            // Wait ONLY until Segment 0 arrives (for clean page start) or until enough segments arrive
            // to locate a mid-page resume marker — NEVER blocking on the full page when starting fresh!
            synchronized (streamLock) {
                while (!cancel.isCancelled() && !streamDoneHolder[0]) {
                    if (isCleanPageStart && !streamedSegments.isEmpty()) {
                        break;
                    }
                    try {
                        streamLock.wait(120);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } else {
            streamDoneHolder[0] = true;
        }

        if (cancel.isCancelled()) {
            gemmaStreamExec.shutdownNow();
            batchSynthExec.shutdownNow();
            return true;
        }

        synchronized (streamLock) {
            if (streamedSegments.isEmpty() && streamDoneHolder[0]) {
                String fallbackText = cleanedPageText;
                if (TxtUtils.isNotEmpty(preText) && TxtUtils.isNotEmpty(fallbackText)) {
                    fallbackText = preText + " " + fallbackText;
                }
                List<GemmaPageReader.Segment> fbSegs = splitTextSegments(fallbackText);
                streamedSegments.addAll(fbSegs);
                if (!streamedSegments.isEmpty() && pageBgMusicHolder[0].isEmpty()) {
                    pageBgMusicHolder[0] = NarratorMusicCatalog.inferFallbackTrackFromTextAndPrompt(
                            fallbackText, customPrompt);
                }
            }
            if (streamedSegments.isEmpty()) {
                gemmaStreamExec.shutdownNow();
                batchSynthExec.shutdownNow();
                TTSEngine.get().stopEdgePlayback();
                return false;
            }
        }

        final String detectedLang;
        final String gemmaVoice;
        final String pageBgMusic;
        final float pageBgVolume;
        final VoiceFilterEngine.Params activeVoiceFilter;
        final List<GemmaPageReader.Segment> snapshotSegments;
        synchronized (streamLock) {
            detectedLang = headerLangHolder[0];
            gemmaVoice = headerVoiceHolder[0];
            pageBgMusic = pageBgMusicHolder[0];
            pageBgVolume = pageBgVolumeHolder[0];
            activeVoiceFilter = filterHolder[0] != null ? filterHolder[0] : VoiceFilterEngine.Params.NEUTRAL;
            snapshotSegments = new ArrayList<GemmaPageReader.Segment>(streamedSegments);
        }

        final String sample = snapshotSegments.get(0).text;
        activeEdgeBookPath = bookPath;
        activeEdgePage = pageNumber;
        activeEdgeSegments = snapshotSegments;
        final String voice = EdgeTtsClient.resolveVoice(
                AppState.get().ttsEdgeVoice, detectedLang, gemmaVoice, sample);

        int tmpStartIdx = 0;
        int tmpStartBoundaryIdx = 0;
        int initialAlignPtr = 0;

        boolean hasMidSegPause = bookPath != null
                && bookPath.equals(edgeResumeBookPath)
                && pageNumber == edgeResumePage
                && (edgeResumeSegIdx > 0 || edgeResumeBoundaryIdx > 0 || resumeWordIdx >= 0)
                && edgeResumeSegIdx < snapshotSegments.size();

        if (hasMidSegPause) {
            tmpStartIdx = edgeResumeSegIdx;
            tmpStartBoundaryIdx = Math.max(0, edgeResumeBoundaryIdx);
            initialAlignPtr = Math.max(0, resumeWordIdx);
            android.util.Log.i(TTS_DIAG,
                    "tts resume edge paused state: seg=" + tmpStartIdx
                            + " boundary=" + tmpStartBoundaryIdx + " wordIdx=" + initialAlignPtr);
        } else if (resumeWordIdx > 0) {
            final List<TextWord> srcWords = TTSEngine.get().getTTSSourceWords();
            int walkPtr = 0;
            boolean located = false;
            boolean prevWasVisual = false;
            for (int sIdx = 0; sIdx < snapshotSegments.size(); sIdx++) {
                GemmaPageReader.Segment cand = snapshotSegments.get(sIdx);
                if (cand == null || TxtUtils.isEmpty(cand.text)) {
                    continue;
                }
                if (cand.isVisual) {
                    prevWasVisual = true;
                    continue;
                }
                List<EdgeTtsClient.WordBoundary> pseudoWbs = new ArrayList<EdgeTtsClient.WordBoundary>();
                for (String tok : cand.text.split("\\s+")) {
                    if (TxtUtils.isEmpty(tok) || TTSEngine.normalizeWordToken(tok).isEmpty()) {
                        continue;
                    }
                    pseudoWbs.add(new EdgeTtsClient.WordBoundary(0L, 0L, tok));
                }
                int[] nextWalkPtr = new int[]{walkPtr};
                int[] segMap = TTSEngine.preAlignSegmentBoundaries(
                        srcWords, pseudoWbs, walkPtr, prevWasVisual, nextWalkPtr);
                prevWasVisual = false;
                for (int wordOrd = 0; wordOrd < segMap.length; wordOrd++) {
                    int m = segMap[wordOrd];
                    if (m >= resumeWordIdx) {
                        tmpStartIdx = sIdx;
                        tmpStartBoundaryIdx = wordOrd;
                        initialAlignPtr = m;
                        located = true;
                        break;
                    }
                }
                walkPtr = nextWalkPtr[0];
                if (located) {
                    break;
                }
            }
            if (!located && snapshotSegments.size() > 1) {
                RectF markerRect = TTSEngine.get().getReadingMarkerWordRect();
                if (markerRect != null) {
                    float cy = markerRect.centerY();
                    for (int sIdx = 0; sIdx < snapshotSegments.size(); sIdx++) {
                        RectF sb = snapshotSegments.get(sIdx).box;
                        if (sb != null && cy >= sb.top - 0.02f && cy <= sb.bottom + 0.02f) {
                            tmpStartIdx = sIdx;
                            tmpStartBoundaryIdx = 0;
                            initialAlignPtr = resumeWordIdx >= TtsPageElementNavigator.IMAGE_MARKER_BASE_INDEX
                                    ? 0 : resumeWordIdx;
                            break;
                        }
                    }
                }
            } else if (!located) {
                initialAlignPtr = resumeWordIdx >= TtsPageElementNavigator.IMAGE_MARKER_BASE_INDEX
                        ? 0 : resumeWordIdx;
            }
            edgeResumeBookPath = bookPath;
            edgeResumePage = pageNumber;
            edgeResumeSegIdx = tmpStartIdx;
            edgeResumeBoundaryIdx = tmpStartBoundaryIdx;
            android.util.Log.i(TTS_DIAG,
                    "tts resume edge from marker: wordIdx=" + resumeWordIdx
                            + " -> seg=" + tmpStartIdx + " boundary=" + tmpStartBoundaryIdx);
        } else {
            edgeResumeBookPath = bookPath;
            edgeResumePage = pageNumber;
            edgeResumeSegIdx = 0;
            edgeResumeBoundaryIdx = 0;
        }
        final int startIdx = tmpStartIdx;
        final int firstSegStartBoundaryIdx = tmpStartBoundaryIdx;

        NarratorContextTracker.get().onPageSessionStarted(
                bookPath,
                bookTitleHint,
                pageNumber,
                totalPages,
                snapshotSegments,
                startIdx,
                firstSegStartBoundaryIdx,
                voice,
                detectedLang,
                activeVoiceFilter);

        onPageSpeechStarted(cleanedPageText != null ? cleanedPageText : sample);
        // Kick off parallel lookahead of upcoming pages (N+1, N+2) while streaming & speaking current page!
        triggerNextPagePrefetchAsync(
                bookPath,
                pageNumber,
                totalPages,
                cleanedPageText != null ? cleanedPageText : sample);

        final float effectiveEdgeSpeed = Math.max(0.25f, Math.min(2.5f,
                AppState.get().ttsSpeed * activeVoiceFilter.rate));
        final float effectiveEdgePitch = Math.max(0.5f, Math.min(2.0f,
                AppState.get().ttsPitch * activeVoiceFilter.pitch));

        final int[] alignPtr = new int[]{initialAlignPtr};
        final String synthLang = detectedLang;

        try {
            // Ensure fallback (non-streamed) segments are also queued on the parallel batch pool
            synchronized (streamLock) {
                for (int bi = startIdx; bi < streamedSegments.size(); bi++) {
                    if (!preSynthMap.containsKey(bi)) {
                        final int batchIdx = bi;
                        final GemmaPageReader.Segment bSeg = streamedSegments.get(bi);
                        if (bSeg != null && bSeg.text != null && !bSeg.text.trim().isEmpty()) {
                            preSynthMap.put(batchIdx, batchSynthExec.submit(
                                    new Callable<EdgeTtsClient.SynthesisResult>() {
                                        @Override
                                        public EdgeTtsClient.SynthesisResult call() throws Exception {
                                            File out = new File(cacheDir, "seg_" + sessionToken + "_" + batchIdx + ".mp3");
                                            // Per-speaker voice (dialogue character) must WIN over the
                                            // configured narrator voice - resolveVoice(configured,...)
                                            // would short-circuit to the configured voice otherwise.
                                            String bVoice = bSeg.hasSpeakerVoice()
                                                    ? EdgeTtsClient.resolveVoice(
                                                            "", synthLang, bSeg.voice, bSeg.text)
                                                    : voice;
                                            float bSpeed = effectiveEdgeSpeed;
                                            float bPitch = effectiveEdgePitch;
                                            if (bSeg.hasSpeakerVoiceFilter()) {
                                                bSpeed = Math.max(0.25f, Math.min(2.5f,
                                                        AppState.get().ttsSpeed * bSeg.voiceFilter.rate));
                                                bPitch = Math.max(0.5f, Math.min(2.0f,
                                                        AppState.get().ttsPitch * bSeg.voiceFilter.pitch));
                                            }
                                            return EdgeTtsClient.synthesize(
                                                    bSeg.text,
                                                    bVoice,
                                                    synthLang,
                                                    bSpeed,
                                                    bPitch,
                                                    out,
                                                    false,
                                                    cancel);
                                        }
                                    }));
                        }
                    }
                }
            }

            boolean prevSegWasVisual = false;
            String activePageCueTrack = pageBgMusic == null ? "" : pageBgMusic;
            float activePageCueVol = pageBgVolume;
            synchronized (streamLock) {
                for (int ps = 0; ps < startIdx && ps < streamedSegments.size(); ps++) {
                    GemmaPageReader.Segment prior = streamedSegments.get(ps);
                    if (prior != null && prior.text != null && !prior.text.trim().isEmpty()) {
                        prevSegWasVisual = prior.isVisual;
                        if (prior.bgMusic != null && !prior.bgMusic.isEmpty()) {
                            activePageCueTrack = prior.bgMusic;
                        }
                        if (prior.bgVolume >= 0f) {
                            activePageCueVol = prior.bgVolume;
                        }
                    }
                }
            }

            int i = startIdx;
            while (!cancel.isCancelled()) {
                final GemmaPageReader.Segment seg;
                synchronized (streamLock) {
                    while (i >= streamedSegments.size() && !streamDoneHolder[0] && !cancel.isCancelled()) {
                        try {
                            streamLock.wait(100);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    if (cancel.isCancelled()) {
                        return true;
                    }
                    if (i >= streamedSegments.size()) {
                        // Stream finished and all segments played!
                        break;
                    }
                    seg = streamedSegments.get(i);
                }

                if (seg == null || seg.text == null || seg.text.trim().isEmpty()) {
                    i++;
                    continue;
                }
                if (seg.bgMusic != null && !seg.bgMusic.isEmpty()) {
                    activePageCueTrack = seg.bgMusic;
                }
                if (seg.bgVolume >= 0f) {
                    activePageCueVol = seg.bgVolume;
                }
                final String segCueTrack = activePageCueTrack;
                final float segCueVol = activePageCueVol;
                edgeResumeBookPath = bookPath;
                edgeResumePage = pageNumber;
                edgeResumeSegIdx = i;
                final int segStartBoundary = (i == startIdx) ? firstSegStartBoundaryIdx : 0;
                edgeResumeBoundaryIdx = segStartBoundary;
                NarratorContextTracker.get().onWordSpoken(pageNumber, i, segStartBoundary, "");

                int playAttempt = 0;
                while (!cancel.isCancelled()) {
                    playAttempt++;
                    TTSEngine.get().setEdgePreparing(sessionToken, true);
                    EventBus.getDefault().post(new TtsStatus());
                    updatePlaybackState();

                    EdgeTtsClient.SynthesisResult currentAudio = null;
                    try {
                        Future<EdgeTtsClient.SynthesisResult> batchFut =
                                (playAttempt == 1) ? preSynthMap.remove(i) : null;
                        if (batchFut != null) {
                            currentAudio = batchFut.get();
                        } else {
                            File out = new File(cacheDir, "seg_" + sessionToken + "_" + i + "_r" + playAttempt + ".mp3");
                            // Per-speaker voice (dialogue character) must WIN over the configured
                            // narrator voice - resolveVoice(configured,...) would short-circuit
                            // to the configured voice otherwise (2026-12-24 multi-voice bug).
                            String pVoice = seg.hasSpeakerVoice()
                                    ? EdgeTtsClient.resolveVoice(
                                            "", synthLang, seg.voice, seg.text)
                                    : voice;
                            float pSpeed = effectiveEdgeSpeed;
                            float pPitch = effectiveEdgePitch;
                            if (seg.hasSpeakerVoiceFilter()) {
                                pSpeed = Math.max(0.25f, Math.min(2.5f,
                                        AppState.get().ttsSpeed * seg.voiceFilter.rate));
                                pPitch = Math.max(0.5f, Math.min(2.0f,
                                        AppState.get().ttsPitch * seg.voiceFilter.pitch));
                            }
                            currentAudio = EdgeTtsClient.synthesize(
                                    seg.text,
                                    pVoice,
                                    synthLang,
                                    pSpeed,
                                    pPitch,
                                    out,
                                    playAttempt > 1,
                                    cancel);
                        }
                    } catch (Throwable synthErr) {
                        if (cancel.isCancelled()) {
                            return true;
                        }
                        LOG.e(synthErr);
                        sleepInterruptiblyForRetry(playAttempt, cancel);
                        continue;
                    }

                    if (cancel.isCancelled()) {
                        return true;
                    }

                    boolean playedOk = playEdgeAudioSegment(
                            sessionToken,
                            pageNumber,
                            i,
                            seg,
                            prevSegWasVisual,
                            currentAudio,
                            segStartBoundary,
                            activeVoiceFilter,
                            segCueTrack,
                            segCueVol,
                            alignPtr,
                            cancel);

                    if (playedOk || cancel.isCancelled()) {
                        break;
                    }

                    LOG.d(TAG, "Edge segment playback failed, re-synthesizing segment", i, "attempt", playAttempt);
                    sleepInterruptiblyForRetry(playAttempt, cancel);
                }

                if (cancel.isCancelled()) {
                    return true;
                }
                prevSegWasVisual = seg.isVisual;
                i++;
            }

            // Record complete spoken page text into rolling 10-page history & continuity summary
            StringBuilder fullSpokenBuilder = new StringBuilder();
            synchronized (streamLock) {
                for (GemmaPageReader.Segment s : streamedSegments) {
                    if (s != null && TxtUtils.isNotEmpty(s.text)) {
                        if (fullSpokenBuilder.length() > 0) fullSpokenBuilder.append(' ');
                        fullSpokenBuilder.append(s.text);
                    }
                }
            }
            String fullSpokenPageText = fullSpokenBuilder.toString();
            lastSpokenPageBookPath = bookPath;
            lastSpokenPageNumber = pageNumber;
            lastSpokenPageSummary = fullSpokenPageText;
            NarratorContextTracker.get().recordCompletedOrBackfilledPage(bookPath, pageNumber, fullSpokenPageText);
        } finally {
            gemmaStreamExec.shutdownNow();
            batchSynthExec.shutdownNow();
            if (!cancel.isCancelled()) {
                resetEdgeResumeState();
            }
        }

        if (cancel.isCancelled()) {
            return true;
        }

        if (System.currentTimeMillis() > TempHolder.get().timerFinishTime) {
            LOG.d(TAG, "Update-timer-Stop Edge");
            stopMediaSesstionAndReleaweWakeLock();
            stopSelf();
            return true;
        }

        onPageSpeechFinished();
        TTSEngine.get().clearReadingMarker();
        AppSP.get().lastBookParagraph = 0;
        TTSEngine.get().stopEdgePlayback();
        playPage("", pageNumber + 1, null);
        return true;
    }

    private void backfillPreviousTenPagesForLiveContext(String bookPath, int currentPage0) {
        if (TxtUtils.isEmpty(bookPath) || currentPage0 <= 0) {
            return;
        }
        try {
            int startP = Math.max(0, currentPage0 - NarratorContextTracker.MAX_PREVIOUS_PAGES);
            boolean needAny = false;
            for (int p = startP; p < currentPage0; p++) {
                if (!NarratorContextTracker.get().hasRecordedPage(bookPath, p)) {
                    needAny = true;
                    break;
                }
            }
            if (!needAny) {
                return;
            }
            CodecDocument dc = getDC();
            if (dc == null) {
                return;
            }
            for (int p = startP; p < currentPage0; p++) {
                if (NarratorContextTracker.get().hasRecordedPage(bookPath, p)) {
                    continue;
                }
                String extracted = "";
                synchronized (dcLock) {
                    if (p < 0 || p >= dc.getPageCount()) {
                        continue;
                    }
                    CodecPage cp = dc.getPage(p);
                    if (cp != null) {
                        try {
                            String raw = TxtUtils.replaceHTMLforTTS(cp.getPageHTML());
                            extracted = AppState.get().ttsCleanText ? TtsTextCleaner.clean(raw) : raw;
                        } finally {
                            cp.recycle();
                        }
                    }
                }
                if (TxtUtils.isNotEmpty(extracted)) {
                    NarratorContextTracker.get().recordCompletedOrBackfilledPage(bookPath, p, extracted);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void sleepInterruptiblyForRetry(int attempt, EdgeTtsClient.CancelCheck cancel) {
        long delayMs = Math.min(8_000L, 1_000L * (1L << Math.min(Math.max(0, attempt - 1), 3)));
        long end = System.currentTimeMillis() + delayMs;
        while (System.currentTimeMillis() < end) {
            if (cancel != null && cancel.isCancelled()) {
                return;
            }
            try {
                Thread.sleep(150);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private boolean playEdgeAudioSegment(
            final long sessionToken,
            final int pageNumber,
            final int segIdx,
            final GemmaPageReader.Segment seg,
            final boolean prevSegWasVisual,
            final EdgeTtsClient.SynthesisResult syn,
            final int startBoundaryIdx,
            final VoiceFilterEngine.Params voiceFilter,
            final String bgMusicCueTrack,
            final float bgMusicCueVol,
            final int[] alignPtr,
            final EdgeTtsClient.CancelCheck cancel) {
        if (syn == null || syn.audioFile == null || !syn.audioFile.isFile()) {
            return false;
        }
        final List<EdgeTtsClient.WordBoundary> boundaries = syn.wordBoundaries;
        final int clampedStartWb = (boundaries != null && !boundaries.isEmpty())
                ? Math.max(0, Math.min(startBoundaryIdx, boundaries.size() - 1))
                : 0;
        final long startSeekMs = VoiceFilterEngine.findAudioSeekMsForBoundaryIndex(boundaries, clampedStartWb);
        final float combinedReqSpeed = AppState.get().ttsSpeed
                * (voiceFilter != null ? voiceFilter.rate : 1.0f);
        final float extraSpeed = combinedReqSpeed > 2.5f
                ? Math.min(2.4f, combinedReqSpeed / 2.5f)
                : 1.0f;
        final VoiceFilterEngine.Params effectiveFilter = voiceFilter != null
                ? voiceFilter : VoiceFilterEngine.Params.NEUTRAL;

        final List<TextWord> pageWords = TTSEngine.get().getTTSSourceWords();
        final boolean hasPageWords = pageWords != null && !pageWords.isEmpty();

        // Pre-align the entire spoken segment's word boundaries monotonically against the page's
        // word boxes (starting from clampedStartWb so mid-segment resume aligns from alignPtr[0]).
        // Unmatched tokens (numbers spoken as multiple words, abbreviations, symbols) stay -1 so the
        // highlight holds smoothly on the current word and NEVER jumps to another paragraph or flashes seg.box!
        final int[] wbMappedIndices;
        if (!seg.isVisual && hasPageWords && boundaries != null && !boundaries.isEmpty()) {
            // Provenance mapping (2026-12-19 drift fix v2): spoken tokens are routed through
            // their SOURCE words (pre-expansion model output) to the page boxes, so words
            // injected by symbol/unit expansion ("\u0431\u043e\u043b\u044c\u0448\u0435 \u0438\u043b\u0438 \u0440\u0430\u0432\u043d\u043e" for "\u2265", "\u043c\u0435\u0442\u0440\u043e\u0432" for "\u043c")
            // ride their source word's box and can never false-match printed words further
            // down the page (which raced the highlight cursor ahead of the speech).
            wbMappedIndices = TTSEngine.mapSegmentBoundariesToPage(
                    pageWords, boundaries, seg.sourceText, alignPtr[0], prevSegWasVisual, null,
                    clampedStartWb, seg.box, seg.hlAnchors, seg.hlMap);
        } else {
            wbMappedIndices = null;
        }

        final int[] wbIdxHolder = new int[]{clampedStartWb};
        final boolean[] firedScannedBoxFallback = new boolean[]{false};

        final Runnable onPlaybackStarted = new Runnable() {
            @Override
            public void run() {
                TTSEngine.get().setEdgePreparing(sessionToken, false);
                NarratorMusicCatalog.Player.get().applySegmentCue(bgMusicCueTrack, bgMusicCueVol);
                EventBus.getDefault().post(new TtsStatus());
                updatePlaybackState();
                TTSNotification.showLast();
                if (AppState.get().ttsWordHighlight && seg.isVisual && seg.box != null) {
                    fireDirectBoxHighlight(pageNumber, 100000 + segIdx, seg.box);
                } else if (AppState.get().ttsWordHighlight && !seg.isVisual && !hasPageWords && seg.box != null) {
                    // Purely scanned image-only PDF page with zero extracted TextWords: highlight paragraph box
                    fireDirectBoxHighlight(pageNumber, 100000 + segIdx, seg.box);
                    firedScannedBoxFallback[0] = true;
                }
            }
        };

        final VoiceFilterEngine.PositionCallback onPosition = new VoiceFilterEngine.PositionCallback() {
            @Override
            public void onPositionMs(long posMs) {
                if (seg.isVisual || boundaries == null) {
                    return;
                }
                while (wbIdxHolder[0] < boundaries.size()
                        && boundaries.get(wbIdxHolder[0]).offsetMs <= posMs) {
                    int curWbIdx = wbIdxHolder[0]++;
                    edgeResumeBoundaryIdx = curWbIdx;
                    EdgeTtsClient.WordBoundary wbItem = boundaries.get(curWbIdx);
                    NarratorContextTracker.get().onWordSpoken(
                            pageNumber,
                            segIdx,
                            curWbIdx,
                            wbItem != null ? wbItem.text : "");
                    int match = (wbMappedIndices != null && curWbIdx < wbMappedIndices.length)
                            ? wbMappedIndices[curWbIdx]
                            : -1;
                    if (match >= 0) {
                        alignPtr[0] = match + 1;
                        if (AppState.get().ttsWordHighlight) {
                            fireWordHighlight(match);
                        } else {
                            TTSEngine.get().setReadingMarker(
                                    AppSP.get().lastBookPath,
                                    AppSP.get().lastBookPage,
                                    match,
                                    TTSEngine.get().getTTSWordRect(match),
                                    TTSEngine.get().getTTSSentenceLineRects(match));
                        }
                    } else if (!hasPageWords && AppState.get().ttsWordHighlight
                            && !firedScannedBoxFallback[0] && seg.box != null) {
                        fireDirectBoxHighlight(pageNumber, Math.max(0, alignPtr[0]), seg.box);
                        firedScannedBoxFallback[0] = true;
                    }
                }
            }
        };

        // Primary path when physical Vocal-Tract / Studio EQ filter is active: TD-PSOLA formant
        // warper + 4-band studio EQ + triode warmth + wooden room early reflections
        if (!effectiveFilter.isDspNeutral() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                boolean dspPlayed = VoiceFilterEngine.playFilteredAudioFile(
                        sessionToken,
                        syn.audioFile,
                        startSeekMs,
                        extraSpeed,
                        effectiveFilter,
                        onPlaybackStarted,
                        onPosition,
                        cancel);
                if (dspPlayed) {
                    try {
                        syn.audioFile.delete();
                    } catch (Throwable ignored) {}
                    return true;
                }
            } catch (Throwable dspErr) {
                LOG.e(dspErr);
            }
        }

        // Standard / fallback MediaPlayer path (with hardware Equalizer + PlaybackParams + seekTo)
        MediaPlayer mp = new MediaPlayer();
        android.media.audiofx.Equalizer hwEq = null;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                mp.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());
            } else {
                mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            }
            mp.setDataSource(syn.audioFile.getAbsolutePath());
            mp.prepare();

            if (startSeekMs > 0) {
                try {
                    mp.seekTo((int) startSeekMs);
                } catch (Throwable ignored) {}
            }

            hwEq = VoiceFilterEngine.applyToMediaPlayerFallback(mp, extraSpeed, effectiveFilter);

            final boolean[] completed = new boolean[]{false};
            final boolean[] errored = new boolean[]{false};
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer m) {
                    completed[0] = true;
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer m, int what, int extra) {
                    errored[0] = true;
                    return true;
                }
            });

            if (cancel.isCancelled()) {
                mp.release();
                return false;
            }

            TTSEngine.get().setEdgeMediaPlayer(sessionToken, mp);
            mp.start();
            onPlaybackStarted.run();

            final int durationMs = Math.max(0, mp.getDuration());
            final long playbackDeadlineMs = System.currentTimeMillis()
                    + Math.max(30_000L, (long) durationMs * 2L + 15_000L);

            while (!cancel.isCancelled() && !completed[0] && !errored[0]) {
                if (System.currentTimeMillis() > playbackDeadlineMs) {
                    LOG.d(TAG, "Edge MediaPlayer watchdog triggered after", durationMs, "ms");
                    break;
                }
                int posMs;
                try {
                    posMs = mp.getCurrentPosition();
                } catch (Throwable t) {
                    break;
                }
                onPosition.onPositionMs(posMs);
                try {
                    Thread.sleep(35);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (completed[0] && !errored[0] && !cancel.isCancelled()) {
                onPosition.onPositionMs(Long.MAX_VALUE / 2);
            }
            return !errored[0];
        } catch (Throwable t) {
            LOG.e(t);
            return false;
        } finally {
            if (hwEq != null) {
                try {
                    hwEq.release();
                } catch (Throwable ignored) {}
            }
            TTSEngine.get().clearEdgeMediaPlayer(mp);
            try {
                syn.audioFile.delete();
            } catch (Throwable ignored) {}
        }
    }

    @Override public void onDestroy() {
        super.onDestroy();

        isStartForeground = false;
        // the reader no longer needs the word highlight
        try {
            EventBus.getDefault().post(new MessageTTSWord(AppSP.get().lastBookPage, -1));
        } catch (Throwable t) {
            LOG.e(t);
        }
        try {
            unregisterReceiver(blueToothReceiver);
        } catch (Exception e) {
            LOG.e(e);
        }

        cancelNextPagePrefetch();
        nextPagePrefetchExec.shutdownNow();
        NarratorMusicCatalog.Player.get().onNarrationStopped();
        stopMediaSesstionAndReleaweWakeLock(true);
        resetEdgeResumeState();
        cleanEdgeTempDir();
        TTSEngine.get()
                 .shutdown();

        TTSNotification.hideNotification();

        isActivated = false;

        //mAudioManager.abandonAudioFocus(listener);

        abandonAudioFocusCompat();

        //mMediaSessionCompat.setCallback(null);
        sessionRef = null;
        serviceRef = null;
        mMediaSessionCompat.release();

        if (cache != null) {
            cache.recycle();
        }
        path = null;
        LOG.d(TAG, "onDestroy:TTS playBookPage1");
    }

    Object lock = new Object();

    private void acquireWakeLock() {
        try {

            if (wakeLock != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    wakeLock.acquire(WAKE_LOCK_TIMEOUT);
                } else {
                    wakeLock.acquire();
                }
                LOG.d(TAG, "WakeLock acquired");
            }

        } catch (Exception e) {
            LOG.e(e);
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null) {
                wakeLock.release();
                LOG.d(TAG, "WakeLock released");
            }
        } catch (Exception e) {
            LOG.e(e);
        }
    }
}
