package com.foobnix.tts;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.foobnix.android.utils.LOG;
import com.foobnix.pdf.info.R;
import com.foobnix.ui2.MainTabs2;

import java.io.File;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Foreground Android Service that runs parallel batch MP3 audiobook generation in the background
 * so exporting continues uninterrupted when the user closes the dialog, switches apps, locks the
 * screen, or exits the Reader Activity.
 */
public class Mp3ExportService extends Service {

    private static final String TAG = "Mp3ExportService";
    public static final String CHANNEL_ID = "librera_mp3_export";

    public static final String ACTION_START_EXPORT = "com.foobnix.tts.action.MP3_EXPORT_START";
    public static final String ACTION_CANCEL_EXPORT = "com.foobnix.tts.action.MP3_EXPORT_CANCEL";

    private static final int NOTIF_ID_PROGRESS = 4201;
    private static final int NOTIF_ID_RESULT = 4202;

    public static final class ExportSnapshot {
        public final long jobId;
        public final String bookPath;
        public final String bookTitle;
        public final boolean running;
        public final boolean completed;
        public final boolean cancelled;
        public final String errorMessage;
        public final int currentPage1;
        public final int startPage1;
        public final int endPage1;
        public final int completedPages;
        public final int totalPagesToProcess;
        public final String stageMessage;
        public final long startedAtMs;
        public final long elapsedMs;
        public final int exportedPages;
        public final File outputFile;

        public ExportSnapshot(
                long jobId,
                String bookPath,
                String bookTitle,
                boolean running,
                boolean completed,
                boolean cancelled,
                String errorMessage,
                int currentPage1,
                int startPage1,
                int endPage1,
                int completedPages,
                int totalPagesToProcess,
                String stageMessage,
                long startedAtMs,
                long elapsedMs,
                int exportedPages,
                File outputFile) {
            this.jobId = jobId;
            this.bookPath = bookPath == null ? "" : bookPath;
            this.bookTitle = bookTitle == null ? "" : bookTitle;
            this.running = running;
            this.completed = completed;
            this.cancelled = cancelled;
            this.errorMessage = errorMessage == null ? "" : errorMessage;
            this.currentPage1 = currentPage1;
            this.startPage1 = startPage1;
            this.endPage1 = endPage1;
            this.completedPages = completedPages;
            this.totalPagesToProcess = Math.max(1, totalPagesToProcess);
            this.stageMessage = stageMessage == null ? "" : stageMessage;
            this.startedAtMs = startedAtMs;
            this.elapsedMs = elapsedMs;
            this.exportedPages = exportedPages;
            this.outputFile = outputFile;
        }
    }

    public interface UiObserver {
        void onSnapshotChanged(ExportSnapshot snapshot);
    }

    private static final Object STATE_LOCK = new Object();
    private static final AtomicLong JOB_SEQ = new AtomicLong(1L);
    private static final CopyOnWriteArrayList<UiObserver> OBSERVERS = new CopyOnWriteArrayList<UiObserver>();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static volatile Mp3BookExporter.ExportOptions pendingOptions;
    private static volatile Mp3BookExporter.ExportHandle activeHandle;
    private static volatile ExportSnapshot latestSnapshot;

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private long lastNotifUpdateMs = 0L;

    public static void startBackgroundExport(Context context, Mp3BookExporter.ExportOptions options) {
        if (context == null || options == null) {
            return;
        }
        final Context appCtx = context.getApplicationContext();
        final boolean ru = GemmaVoicePersona.isRussianLocale(appCtx);
        final long jobId = JOB_SEQ.incrementAndGet();
        final long now = System.currentTimeMillis();

        synchronized (STATE_LOCK) {
            if (activeHandle != null) {
                activeHandle.cancel();
                activeHandle = null;
            }
            pendingOptions = options;
            int total = Math.max(1, options.endPage1 - options.startPage1 + 1);
            latestSnapshot = new ExportSnapshot(
                    jobId,
                    options.bookPath,
                    options.bookTitle,
                    true,
                    false,
                    false,
                    "",
                    options.startPage1,
                    options.startPage1,
                    options.endPage1,
                    0,
                    total,
                    ru ? "Запуск фоновой генерации MP3…" : "Starting background MP3 export…",
                    now,
                    0L,
                    0,
                    options.outputFile);
        }
        notifyObservers(latestSnapshot);

        Intent svc = new Intent(appCtx, Mp3ExportService.class);
        svc.setAction(ACTION_START_EXPORT);
        svc.putExtra("jobId", jobId);
        try {
            ContextCompat.startForegroundService(appCtx, svc);
        } catch (Throwable t) {
            LOG.e(t);
            // Fallback if OS blocks foreground service start from an unusual state: still start worker directly
            startWorkerDirectly(appCtx, jobId, options, null);
        }
    }

    public static void cancelActiveExport(Context context) {
        synchronized (STATE_LOCK) {
            if (activeHandle != null) {
                activeHandle.cancel();
            }
        }
        if (context != null) {
            try {
                Intent cancelIntent = new Intent(context.getApplicationContext(), Mp3ExportService.class);
                cancelIntent.setAction(ACTION_CANCEL_EXPORT);
                context.getApplicationContext().startService(cancelIntent);
            } catch (Throwable ignored) {
            }
        }
    }

    public static boolean isExportRunning() {
        ExportSnapshot snap = latestSnapshot;
        return snap != null && snap.running;
    }

    public static ExportSnapshot getLatestSnapshot() {
        return latestSnapshot;
    }

    public static void attachUiObserver(UiObserver observer) {
        if (observer == null) return;
        OBSERVERS.addIfAbsent(observer);
        final ExportSnapshot snap = latestSnapshot;
        if (snap != null) {
            MAIN_HANDLER.post(new Runnable() {
                @Override
                public void run() {
                    observer.onSnapshotChanged(snap);
                }
            });
        }
    }

    public static void detachUiObserver(UiObserver observer) {
        if (observer == null) return;
        OBSERVERS.remove(observer);
    }

    private static void notifyObservers(final ExportSnapshot snap) {
        if (snap == null || OBSERVERS.isEmpty()) {
            return;
        }
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                for (UiObserver obs : OBSERVERS) {
                    try {
                        obs.onSnapshotChanged(snap);
                    } catch (Throwable t) {
                        LOG.e(t);
                    }
                }
            }
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureNotificationChannel(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : "";
        if (ACTION_CANCEL_EXPORT.equals(action)) {
            synchronized (STATE_LOCK) {
                if (activeHandle != null) {
                    activeHandle.cancel();
                }
            }
            releaseLocks();
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }

        final Mp3BookExporter.ExportOptions opts;
        final ExportSnapshot initialSnap;
        synchronized (STATE_LOCK) {
            opts = pendingOptions;
            initialSnap = latestSnapshot;
        }

        if (opts == null || initialSnap == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        Notification fgNotif = buildProgressNotification(this, initialSnap);
        promoteToForeground(fgNotif);
        acquireLocks();

        final long myJobId = initialSnap.jobId;
        startWorkerDirectly(getApplicationContext(), myJobId, opts, this);
        return START_NOT_STICKY;
    }

    private static void startWorkerDirectly(
            final Context appCtx,
            final long jobId,
            final Mp3BookExporter.ExportOptions opts,
            @Nullable final Mp3ExportService serviceInstance) {

        final long startedAtMs = System.currentTimeMillis();
        // Always pass sharedOpenDoc = null so Mp3BookExporter opens its own dedicated private CodecDocument
        // that remains valid even when the user closes the book or exits the Reader Activity!
        Mp3BookExporter.ExportHandle handle = Mp3BookExporter.startExportAsync(
                appCtx,
                null,
                opts,
                new Mp3BookExporter.ProgressListener() {
                    @Override
                    public void onProgress(
                            int currentPage1,
                            int startPage1,
                            int endPage1,
                            int completedPages,
                            int totalPagesToProcess,
                            String stageMessage) {
                        ExportSnapshot cur = latestSnapshot;
                        if (cur != null && cur.jobId != jobId) return;
                        ExportSnapshot snap = new ExportSnapshot(
                                jobId,
                                opts.bookPath,
                                opts.bookTitle,
                                true,
                                false,
                                false,
                                "",
                                currentPage1,
                                startPage1,
                                endPage1,
                                completedPages,
                                totalPagesToProcess,
                                stageMessage,
                                startedAtMs,
                                System.currentTimeMillis() - startedAtMs,
                                completedPages,
                                opts.outputFile);
                        latestSnapshot = snap;
                        notifyObservers(snap);
                        if (serviceInstance != null) {
                            serviceInstance.updateProgressNotificationThrottled(snap);
                        }
                    }

                    @Override
                    public void onCompleted(File outputFile, int exportedPages, long elapsedMs) {
                        synchronized (STATE_LOCK) {
                            ExportSnapshot cur = latestSnapshot;
                            if (cur != null && cur.jobId != jobId) return;
                            activeHandle = null;
                            int total = Math.max(1, opts.endPage1 - opts.startPage1 + 1);
                            latestSnapshot = new ExportSnapshot(
                                    jobId,
                                    opts.bookPath,
                                    opts.bookTitle,
                                    false,
                                    true,
                                    false,
                                    "",
                                    opts.endPage1,
                                    opts.startPage1,
                                    opts.endPage1,
                                    total,
                                    total,
                                    "",
                                    startedAtMs,
                                    elapsedMs,
                                    exportedPages,
                                    outputFile);
                        }
                        notifyObservers(latestSnapshot);
                        postFinishedNotification(appCtx, latestSnapshot);
                        if (serviceInstance != null) {
                            serviceInstance.finishServiceCleanly();
                        }
                    }

                    @Override
                    public void onCancelled() {
                        synchronized (STATE_LOCK) {
                            ExportSnapshot cur = latestSnapshot;
                            if (cur != null && cur.jobId != jobId) return;
                            activeHandle = null;
                            latestSnapshot = new ExportSnapshot(
                                    jobId,
                                    opts.bookPath,
                                    opts.bookTitle,
                                    false,
                                    false,
                                    true,
                                    "",
                                    opts.startPage1,
                                    opts.startPage1,
                                    opts.endPage1,
                                    0,
                                    Math.max(1, opts.endPage1 - opts.startPage1 + 1),
                                    "",
                                    startedAtMs,
                                    System.currentTimeMillis() - startedAtMs,
                                    0,
                                    opts.outputFile);
                        }
                        notifyObservers(latestSnapshot);
                        if (serviceInstance != null) {
                            serviceInstance.finishServiceCleanly();
                        }
                    }

                    @Override
                    public void onError(String message) {
                        synchronized (STATE_LOCK) {
                            ExportSnapshot cur = latestSnapshot;
                            if (cur != null && cur.jobId != jobId) return;
                            activeHandle = null;
                            latestSnapshot = new ExportSnapshot(
                                    jobId,
                                    opts.bookPath,
                                    opts.bookTitle,
                                    false,
                                    false,
                                    false,
                                    message,
                                    opts.startPage1,
                                    opts.startPage1,
                                    opts.endPage1,
                                    0,
                                    Math.max(1, opts.endPage1 - opts.startPage1 + 1),
                                    message,
                                    startedAtMs,
                                    System.currentTimeMillis() - startedAtMs,
                                    0,
                                    opts.outputFile);
                        }
                        notifyObservers(latestSnapshot);
                        postFinishedNotification(appCtx, latestSnapshot);
                        if (serviceInstance != null) {
                            serviceInstance.finishServiceCleanly();
                        }
                    }
                });

        synchronized (STATE_LOCK) {
            ExportSnapshot cur = latestSnapshot;
            if (cur == null || cur.jobId == jobId) {
                activeHandle = handle;
            } else {
                handle.cancel();
            }
        }
    }

    private void promoteToForeground(Notification notif) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID_PROGRESS, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID_PROGRESS, notif);
            }
        } catch (Throwable t) {
            LOG.e(t);
            try {
                startForeground(NOTIF_ID_PROGRESS, notif);
            } catch (Throwable ignored) {
            }
        }
    }

    private void updateProgressNotificationThrottled(ExportSnapshot snap) {
        long now = System.currentTimeMillis();
        if (now - lastNotifUpdateMs < 500L && snap.completedPages < snap.totalPagesToProcess) {
            return;
        }
        lastNotifUpdateMs = now;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID_PROGRESS, buildProgressNotification(this, snap));
            }
        } catch (Throwable t) {
            LOG.e(t);
        }
    }

    private void finishServiceCleanly() {
        releaseLocks();
        stopForegroundCompat();
        stopSelf();
    }

    @SuppressWarnings("deprecation")
    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && (wakeLock == null || !wakeLock.isHeld())) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "librera:mp3_export_wakelock");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(4L * 60L * 60L * 1000L); // 4h max safety bound
            }
        } catch (Throwable t) {
            LOG.e(t);
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null && (wifiLock == null || !wifiLock.isHeld())) {
                int mode = Build.VERSION.SDK_INT >= 29
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock = wm.createWifiLock(mode, "librera:mp3_export_wifilock");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Throwable t) {
            LOG.e(t);
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onDestroy() {
        releaseLocks();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static void ensureNotificationChannel(Context context) {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            boolean ru = GemmaVoicePersona.isRussianLocale(context);
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    ru ? "Экспорт аудиокниг MP3" : "MP3 Audiobook Export",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        } catch (Throwable t) {
            LOG.e(t);
        }
    }

    private static Notification buildProgressNotification(Context context, ExportSnapshot snap) {
        ensureNotificationChannel(context);
        boolean ru = GemmaVoicePersona.isRussianLocale(context);
        int pct = Math.min(99, Math.max(2,
                (int) Math.round((snap.completedPages * 100.0) / Math.max(1, snap.totalPagesToProcess))));

        String title = (ru ? "Скачивание MP3 (" + pct + "%): " : "MP3 Export (" + pct + "%): ") + snap.bookTitle;
        String sub = snap.stageMessage;
        if (snap.completedPages > 0 && snap.completedPages < snap.totalPagesToProcess && snap.elapsedMs > 250L) {
            double msPerPage = snap.elapsedMs / (double) snap.completedPages;
            long remMs = Math.round(msPerPage * (snap.totalPagesToProcess - snap.completedPages));
            sub = (ru ? "Стр. " + snap.currentPage1 + " из " + snap.endPage1 + " · осталось ~"
                    : "Page " + snap.currentPage1 + " of " + snap.endPage1 + " · ETA ~")
                    + Mp3BookExporter.formatDurationSec(remMs);
        }

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);

        Intent openIntent = new Intent(context, MainTabs2.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(context, 4201, openIntent, piFlags);

        Intent cancelIntent = new Intent(context, Mp3ExportService.class);
        cancelIntent.setAction(ACTION_CANCEL_EXPORT);
        PendingIntent cancelPi = PendingIntent.getService(context, 4202, cancelIntent, piFlags);

        return new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_librera)
                .setContentTitle(title)
                .setContentText(sub)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, pct, false)
                .setContentIntent(contentPi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                        ru ? "Остановить" : "Stop", cancelPi)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }

    private static void postFinishedNotification(Context context, ExportSnapshot snap) {
        if (context == null || snap == null) return;
        ensureNotificationChannel(context);
        boolean ru = GemmaVoicePersona.isRussianLocale(context);
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;

            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
            Intent openIntent = new Intent(context, MainTabs2.class);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent contentPi = PendingIntent.getActivity(context, 4203, openIntent, piFlags);

            String title;
            String body;
            if (snap.completed && snap.outputFile != null) {
                long kb = Math.max(1L, snap.outputFile.length() / 1024L);
                String sizeLabel = kb >= 1024L
                        ? String.format(Locale.US, "%.1f MB", kb / 1024.0)
                        : (kb + " KB");
                title = (ru ? "✓ MP3 готов: " : "✓ MP3 Ready: ") + snap.bookTitle;
                body = snap.outputFile.getAbsolutePath() + " (" + sizeLabel + ")";
            } else {
                title = (ru ? "Ошибка экспорта MP3: " : "MP3 Export Failed: ") + snap.bookTitle;
                body = snap.errorMessage;
            }

            Notification done = new NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_notification_librera)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                    .setAutoCancel(true)
                    .setContentIntent(contentPi)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .build();
            nm.notify(NOTIF_ID_RESULT, done);
        } catch (Throwable t) {
            LOG.e(t);
        }
    }
}
