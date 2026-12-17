package io.github.hhaouala.videosegmenter;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

public final class CompressionService extends Service {
    private static final String CHANNEL = "compression";
    private static final int NOTIFICATION = 31;
    static final String OPEN_COMPRESSION = "io.github.hhaouala.videosegmenter.OPEN_COMPRESSION";
    static final String OPEN_EXPORT = "io.github.hhaouala.videosegmenter.OPEN_EXPORT";
    static final String OPEN_MERGE = "io.github.hhaouala.videosegmenter.OPEN_MERGE";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private CompressionQueue queue;
    private MergeOperations merges;
    private ExportOperations exports;
    private NotificationManager notifications;

    static void start(Context context) {
        context.startForegroundService(new Intent(context, CompressionService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        queue = CompressionQueue.get(this);
        merges = MergeOperations.get(this);
        exports = ExportOperations.get(this);
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "Traitements vidéo",
                NotificationManager.IMPORTANCE_LOW));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        int type = Build.VERSION.SDK_INT >= 35 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
        try {
            String action = exports.list().stream().anyMatch(job -> job.state() == ExportOperations.State.QUEUED)
                    ? OPEN_EXPORT : merges.list().stream().anyMatch(job -> job.state() == MergeOperations.State.QUEUED)
                    || queue.list().stream().anyMatch(job -> job.isMerge() && job.state() == CompressionQueue.State.QUEUED)
                    ? OPEN_MERGE : OPEN_COMPRESSION;
            startForeground(NOTIFICATION, notification(0, 0, action), type);
            handler.removeCallbacks(update);
            handler.post(update);
        } catch (android.app.ForegroundServiceStartNotAllowedException error) {
            queue.suspend();
            merges.suspend();
            exports.suspend();
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private final Runnable update = new Runnable() {
        @Override public void run() {
            int active = queue.schedule() + merges.schedule() + exports.schedule();
            if (active == 0) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
                return;
            }
            int percent = 0;
            String action = OPEN_COMPRESSION;
            for (CompressionQueue.View job : queue.list()) {
                if (job.state() != CompressionQueue.State.RUNNING) continue;
                percent += job.percent();
                if (job.isMerge()) action = OPEN_MERGE;
            }
            for (MergeOperations.View job : merges.list()) {
                if (job.state() != MergeOperations.State.RUNNING) continue;
                percent += job.percent();
                action = OPEN_MERGE;
            }
            for (ExportOperations.View job : exports.list()) {
                if (job.state() != ExportOperations.State.RUNNING) continue;
                percent += job.percent();
                action = OPEN_EXPORT;
            }
            notifications.notify(NOTIFICATION, notification(active, percent / active, action));
            handler.postDelayed(this, 750);
        }
    };

    private Notification notification(int active, int percent, String action) {
        Intent open = new Intent(this, MainActivity.class).setAction(action)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("Video Segmenter").setContentText(active > 1 ? active + " opérations en cours"
                        : OPEN_EXPORT.equals(action) ? "Export en cours"
                        : OPEN_MERGE.equals(action) ? "Fusion ou compression en cours" : "Compression en cours")
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
                .setOnlyAlertOnce(true).setOngoing(true).setProgress(100, percent, active == 0)
                .build();
    }

    @Override public void onTimeout(int startId, int type) {
        handler.removeCallbacks(update);
        queue.suspend();
        merges.suspend();
        exports.suspend();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(update);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
