package com.walter.videodownloader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.File;

public class DownloadService extends Service {

    private static final String CHANNEL = "downloads";
    private PowerManager.WakeLock wakeLock;
    private Thread worker;
    private volatile String lastFail = null;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (worker != null && worker.isAlive()) return START_NOT_STICKY;
        AppState.running = true;
        AppState.mp3Only = getSharedPreferences("prefs", MODE_PRIVATE).getBoolean("mp3", AppState.mp3Only);
        Engine.setYtCookies(getSharedPreferences("prefs", MODE_PRIVATE).getString("yt_cookies", null));
        createChannel();
        startForeground(1, buildNotification("Starting...", -1));
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "videodownloader:download");
        wakeLock.acquire();
        File outDir = new File(getExternalFilesDir(null), "Downloads");
        worker = new Thread(() -> {
            try {
                while (true) {
                    String url;
                    synchronized (Queue.LOCK) {
                        url = Queue.poll();
                        if (url == null) {
                            AppState.running = false;
                            break;
                        }
                    }
                    int mine = Queue.doneCount + Queue.failedCount + 1;
                    String prefix = mine > 1 || Queue.remaining() > 0 ? "Video " + mine + ": " : "";
                    try {
                        java.io.File finished = Engine.download(url, outDir, (msg, pct) -> {
                            AppState.status = prefix + msg;
                            AppState.percent = pct;
                            NotificationManager nm = getSystemService(NotificationManager.class);
                            if (nm != null) nm.notify(1, buildNotification(AppState.status, pct));
                        });
                        if (TsRemux.isTs(finished.getName())) {
                            // A .ts lands in MP4 clothing so the built-in
                            // player (and everything else) can play it.
                            AppState.status = prefix + "Repacking to MP4: " + finished.getName();
                            AppState.percent = -1;
                            try {
                                // Both are kept - the engine deletes nothing on its own.
                                File mp4 = TsRemux.remux(finished);
                                finished = mp4;
                            } catch (Exception remuxErr) {
                                AppState.status = prefix + remuxErr.getMessage();
                            }
                        }
                        if (AppState.mp3Only) {
                            AppState.status = prefix + "Converting to MP3: " + finished.getName();
                            AppState.percent = -1;
                            try {
                                File mp3 = Mp3Convert.convert(finished, (msg, pct) -> {
                                    AppState.status = prefix + msg;
                                    AppState.percent = pct;
                                });
                                finished.delete();
                                finished = mp3;
                            } catch (Exception convErr) {
                                AppState.status = prefix + "MP3 failed - keeping the video";
                            }
                        }
                        // Subtitle sidecars saved beside the video go too.
                        File[] sidecars = finished.getParentFile().listFiles();
                        String landed = MediaMove.moveToDownloads(this, finished);
                        if (sidecars != null) {
                            String vbase = landed;
                            int vdot = vbase.lastIndexOf('.');
                            if (vdot > 0) vbase = vbase.substring(0, vdot);
                            for (File sc : sidecars) {
                                String sn = sc.getName().toLowerCase();
                                if (sc.isFile() && sc.getName().startsWith(vbase)
                                    && (sn.endsWith(".srt") || sn.endsWith(".vtt"))) {
                                    try { MediaMove.moveToDownloads(this, sc); } catch (Exception ignored) {}
                                }
                            }
                        }
                        Queue.doneCount++;
                        AppState.status = prefix + "Saved " + landed + " to Downloads";
                        AppState.percent = 100;
                    } catch (Exception e) {
                        lastFail = e.getMessage();
                        Queue.failedCount++;
                        AppState.status = prefix + "Failed: " + e.getMessage()
                            + (Queue.remaining() > 0 ? " - moving to the next one" : "");
                        AppState.percent = -1;
                    }
                }
                if (Queue.doneCount + Queue.failedCount > 1 || Queue.failedCount > 0) {
                    AppState.status = "Queue done: " + Queue.doneCount + " saved"
                        + (Queue.failedCount > 0 ? ", " + Queue.failedCount + " failed" : "")
                        + (Queue.failedCount > 0 && lastFail != null ? " - " + lastFail : " - all in Downloads");
                }
            } finally {
                synchronized (Queue.LOCK) { AppState.running = false; }
                worker = null;
                if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
                stopForeground(true);
                stopSelf();
            }
        });
        worker.start();
        return START_NOT_STICKY;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW));
            }
        }
    }

    private Notification buildNotification(String text, int pct) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CHANNEL)
            : new Notification.Builder(this);
        b.setContentTitle("Fancy Media Player")
         .setContentText(text)
         .setSmallIcon(android.R.drawable.stat_sys_download)
         .setOngoing(true);
        if (pct >= 0) b.setProgress(100, pct, false);
        else b.setProgress(0, 0, true);
        return b.build();
    }
}
