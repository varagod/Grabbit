package com.grabbit.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Keeps downloads alive while the app is in the background and shows a progress notification.
 * The actual downloading is done by MainActivity's pool; this service only holds the process
 * in the foreground and reports progress.
 */
public class DlService extends Service {

    private static final String CH = "grabbit_dl";
    private static final int ID_PROGRESS = 77;
    private static final int ID_DONE = 78;

    private static final AtomicInteger total = new AtomicInteger();
    private static final AtomicInteger ok = new AtomicInteger();
    private static final AtomicInteger bad = new AtomicInteger();
    private static volatile boolean running = false;

    private static void ensureChannel(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && nm.getNotificationChannel(CH) == null) {
            NotificationChannel ch = new NotificationChannel(CH, "Downloads", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Download progress");
            nm.createNotificationChannel(ch);
        }
    }

    private static Notification build(Context c, String title, String text, boolean ongoing, int max, int cur) {
        Intent open = new Intent(c, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(c, CH)
                .setSmallIcon(ongoing ? android.R.drawable.stat_sys_download : android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(pi)
                .setOnlyAlertOnce(true)
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing);
        if (ongoing) b.setProgress(max, cur, max <= 0);
        return b.build();
    }

    /** Called when new downloads are queued. */
    public static synchronized void add(Context c, int n) {
        total.addAndGet(n);
        ensureChannel(c);
        if (!running) {
            running = true;
            Intent i = new Intent(c, DlService.class);
            try {
                c.startForegroundService(i);
            } catch (Exception e) {
                running = false;
            }
        } else {
            push(c);
        }
    }

    /** Called after each file finished (success or error). */
    public static synchronized void report(Context c, boolean success) {
        if (success) ok.incrementAndGet(); else bad.incrementAndGet();
        int done = ok.get() + bad.get();
        if (done >= total.get()) {
            int o = ok.get(), f = bad.get();
            total.set(0); ok.set(0); bad.set(0);
            running = false;
            c.stopService(new Intent(c, DlService.class));
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                ensureChannel(c);
                String text = f == 0 ? (o + " saved to your gallery") : (o + " saved, " + f + " failed");
                nm.notify(ID_DONE, build(c, "Grabbit", text, false, 0, 0));
            }
        } else {
            push(c);
        }
    }

    private static void push(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        int done = ok.get() + bad.get();
        nm.notify(ID_PROGRESS, build(c, "Grabbit", "Downloading " + done + " / " + total.get(), true, total.get(), done));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ensureChannel(this);
        int done = ok.get() + bad.get();
        Notification n = build(this, "Grabbit", "Downloading " + done + " / " + total.get(), true, total.get(), done);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(ID_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(ID_PROGRESS, n);
        }
        if (!running) { // everything already finished before the service came up
            stopForeground(true);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
