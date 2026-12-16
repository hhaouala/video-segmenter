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
    static final String OPEN_MERGE = "io.github.hhaouala.videosegmenter.OPEN_MERGE";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private CompressionQueue queue;
    private MergeOperations merges;
    private NotificationManager notifications;

    static void start(Context context) {
        context.startForegroundService(new Intent(context, CompressionService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        queue = CompressionQueue.get(this);
        merges = MergeOperations.get(this);
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "Traitements vidéo",
                NotificationManager.IMPORTANCE_LOW));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        int type = Build.VERSION.SDK_INT >= 35 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
        try {
            startForeground(NOTIFICATION, notification(0, 0, merges.list().stream().anyMatch(job -> job.state() == MergeOperations.State.QUEUED)
                    || queue.list().stream().filter(job -> job.state() == CompressionQueue.State.QUEUED
                    || job.state() == CompressionQueue.State.RUNNING).findFirst().map(CompressionQueue.View::isMerge).orElse(false)), type);
            handler.removeCallbacks(update);
            handler.post(update);
        } catch (android.app.ForegroundServiceStartNotAllowedException error) {
            queue.suspend();
            merges.suspend();
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private final Runnable update = new Runnable() {
        @Override public void run() {
            int active = queue.schedule() + merges.schedule();
            if (active == 0) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
                return;
            }
            int percent = 0;
            boolean merge = false;
            for (CompressionQueue.View job : queue.list()) {
                if (job.state() != CompressionQueue.State.RUNNING) continue;
                percent += job.percent();
                merge |= job.isMerge();
            }
            for (MergeOperations.View job : merges.list()) {
                if (job.state() != MergeOperations.State.RUNNING) continue;
                percent += job.percent();
                merge = true;
            }
            notifications.notify(NOTIFICATION, notification(active, percent / active, merge));
            handler.postDelayed(this, 750);
        }
    };

    private Notification notification(int active, int percent, boolean merge) {
        Intent open = new Intent(this, MainActivity.class).setAction(merge ? OPEN_MERGE : OPEN_COMPRESSION)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("Video Segmenter").setContentText(active > 1 ? active + " opérations en cours"
                        : merge ? "Fusion ou compression en cours" : "Compression en cours")
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
                .setOnlyAlertOnce(true).setOngoing(true).setProgress(100, percent, active == 0)
                .build();
    }

    @Override public void onTimeout(int startId, int type) {
        handler.removeCallbacks(update);
        queue.suspend();
        merges.suspend();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(update);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
