package com.walter.videodownloader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * The Jukebox's playback heart, stripped to the base model and
 * seated in the Downloader: one MediaPlayer on its own thread, a
 * media-playback foreground service, a real MediaSession so the
 * shade and lock screen carry the controls, and the house
 * step-back (duck deep for an alarm or a call, never pause).
 * No decks, no crossfade, no ear, no tabs - it plays the files
 * this app downloaded, in the order the Downloaded list shows
 * them, and keeps playing with the screen off.
 *
 * The video rides the same player: the activity hands over its
 * surface when the picture should show and takes it back when
 * it should not. The player never stops for either - dropping
 * the picture drops it at the exact spot, and bringing it back
 * picks up at the exact spot, because it is the same playing
 * stream throughout.
 */
public class PlayerService extends Service {

    public static final String ACTION_TOGGLE = "com.walter.videodownloader.PLAYER_TOGGLE";
    public static final String ACTION_NEXT = "com.walter.videodownloader.PLAYER_NEXT";
    public static final String ACTION_PREV = "com.walter.videodownloader.PLAYER_PREV";
    public static final String ACTION_STOP = "com.walter.videodownloader.PLAYER_STOP";
    public static final String ACTION_SEEK = "com.walter.videodownloader.PLAYER_SEEK";
    public static final String EXTRA_POS = "pos";

    private static final String CHANNEL_ID = "playback";
    private static final int NOTIF_ID = 7;
    private static final String STATE_PREFS = "player_state";
    private static final String STATE_QUEUE = "queue";
    private static final String STATE_INDEX = "index";
    private static final String STATE_POSITION = "position";
    private static final String STATE_PLAYING = "playing";

    /* Live state, read by MainActivity's poll. Written only on
       the player thread, except positionMs/durationMs which the
       ticker keeps fresh. */
    public static volatile boolean active = false;
    public static volatile boolean playing = false;
    public static volatile boolean isVideo = false;
    public static volatile String title = "";
    public static volatile int positionMs = 0;
    public static volatile int durationMs = 0;
    public static volatile int videoW = 0;
    public static volatile int videoH = 0;
    public static volatile int queueIndex = 0;
    public static volatile int queueSize = 0;

    /* The queue: parallel lists of display names and data
       sources. A source is "u:" + a content Uri string (a file
       in the shared Downloads folder) or "f:" + a plain path
       (a file still in the app's own folder). */
    private static final List<String> qNames = new ArrayList<>();
    private static final List<String> qSources = new ArrayList<>();

    /** Start (or restart) playback: items are {name, source}
     *  rows in Downloaded-list order; start is the tapped row. */
    public static void play(Context ctx, List<String[]> items, int start) {
        synchronized (qNames) {
            qNames.clear();
            qSources.clear();
            for (String[] it : items) {
                qNames.add(it[0]);
                qSources.add(it[1]);
            }
        }
        Intent i = new Intent(ctx, PlayerService.class);
        i.setAction("com.walter.videodownloader.PLAYER_PLAY");
        i.putExtra("start", start);
        ctx.startForegroundService(i);
    }

    public static void command(Context ctx, String action) {
        Intent i = new Intent(ctx, PlayerService.class);
        i.setAction(action);
        ctx.startService(i);
    }

    public static void seek(Context ctx, int posMs) {
        Intent i = new Intent(ctx, PlayerService.class);
        i.setAction(ACTION_SEEK);
        i.putExtra(EXTRA_POS, posMs);
        ctx.startService(i);
    }

    private HandlerThread thread;
    private Handler handler;
    private MediaPlayer player;
    public static volatile int audioSession = -1;
    private Surface surface;
    private MediaSession session;
    private PowerManager.WakeLock wakeLock;
    private boolean foreground = false;
    private boolean prepared = false;
    private int pendingStartPositionMs = 0;
    private boolean pendingAutoplay = true;
    private long lastStateSaveMs = 0;

    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean focusHeld = false;
    private boolean pausedByFocus = false; // v1.36: a focus pause owes a resume
    private volatile float duck = 1f;      // settled: 1, or DUCK while stepped back
    private float duckLive = 1f;           // eased toward duck by the ticker
    private static final float DUCK = 0.12f;

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            duck = DUCK; // step back deep, never pause (house law)
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            focusHeld = true;
            duck = 1f;
            if (pausedByFocus) {
                // the phone took the sound and has now given it
                // back (Bluetooth renegotiation does this): resume
                // on our own, no press needed (v1.36)
                pausedByFocus = false;
                if (handler != null) handler.post(() -> {
                    AppState.status = "Resumed - the phone gave the sound back.";
                    resumePlayer();
                });
            }
        } else if (change == AudioManager.AUDIOFOCUS_LOSS) {
            focusHeld = false;
            duck = 1f;
            if (handler != null) handler.post(() -> {
                pausedByFocus = true;
                AppState.status = "Paused - the phone took the sound for something else. It will resume when the phone gives it back.";
                pausePlayer();
            });
        }
    };

    private int lastTickPos = -1;
    private long lastAdvanceMs = 0;
    private int stallSaves = 0;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            MediaPlayer p = player;
            if (p == null) return;
            // Ease the step-back so the volume never jumps.
            if (duckLive != duck) {
                float step = 0.22f;
                duckLive = duckLive < duck
                    ? Math.min(duck, duckLive + step)
                    : Math.max(duck, duckLive - step);
                try { p.setVolume(duckLive, duckLive); } catch (Exception ignored) {}
            }
            if (prepared) {
                try {
                    positionMs = p.getCurrentPosition();
                    int d = p.getDuration();
                    if (d > 0) durationMs = d;
                    long now = System.currentTimeMillis();
                    if (playing && now - lastStateSaveMs >= 5000) {
                        savePlaybackState(positionMs, true);
                    }
                    // Watchdog: playing, prepared, nowhere near the
                    // end - but the position has not moved in 3.5s.
                    // The decoder has wedged. Restart this track at
                    // the frozen spot instead of sitting silent.
                    if (playing) {
                        if (positionMs != lastTickPos) {
                            lastTickPos = positionMs;
                            lastAdvanceMs = now;
                        } else if (lastAdvanceMs > 0
                                && now - lastAdvanceMs > 3500
                                && durationMs > 0
                                && positionMs < durationMs - 1500) {
                            if (stallSaves < 3) {
                                stallSaves++;
                                AppState.status = "Player stalled at "
                                    + (positionMs / 1000) + "s - restarted"
                                    + " the track from there.";
                                pendingStartPositionMs = positionMs;
                                pendingAutoplay = true;
                                watchdogLoad = true;
                                lastTickPos = -1;
                                lastAdvanceMs = 0;
                                load(queueIndex);
                                return;
                            } else {
                                AppState.status = "Player kept stalling"
                                    + " - skipped to the next track.";
                                stallSaves = 0;
                                step(1);
                                return;
                            }
                        }
                    } else {
                        lastTickPos = -1;
                        lastAdvanceMs = 0;
                    }
                } catch (Exception ignored) {}
            }
            handler.postDelayed(this, 250);
        }
    };

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                "Playback", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shown while the Downloader is playing something it downloaded");
            nm.createNotificationChannel(ch);
        }
        thread = new HandlerThread("DownloaderPlayer");
        thread.start();
        handler = new Handler(thread.getLooper());
        try {
            session = new MediaSession(this, "VideoDownloader");
            session.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() { handler.post(PlayerService.this::resumePlayer); }
                @Override public void onPause() { handler.post(() -> { pausedByFocus = false; AppState.status = "Paused by a button or device command."; pausePlayer(); }); }
                @Override public void onSkipToNext() { handler.post(() -> step(1)); }
                @Override public void onSkipToPrevious() { handler.post(() -> step(-1)); }
                @Override public void onStop() { handler.post(PlayerService.this::stopPlayer); }
                @Override public void onSeekTo(long pos) { handler.post(() -> seekPlayer((int) pos)); }
            }, handler);
            session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            session.setActive(true);
        } catch (Exception ignored) {
            session = null; // the notification's own buttons still work
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) {
            return restoreSavedState() ? START_STICKY : START_NOT_STICKY;
        }
        String a = intent.getAction();
        switch (a) {
            case "com.walter.videodownloader.PLAYER_PLAY": {
                final int start = intent.getIntExtra("start", 0);
                pendingStartPositionMs = 0;
                pendingAutoplay = true;
                ensureForeground();
                handler.post(() -> load(start));
                break;
            }
            case ACTION_TOGGLE:
                handler.post(() -> { if (playing) { pausedByFocus = false; pausePlayer(); } else resumePlayer(); });
                break;
            case ACTION_NEXT:
                handler.post(() -> step(1));
                break;
            case ACTION_PREV:
                handler.post(() -> step(-1));
                break;
            case ACTION_STOP:
                handler.post(this::stopPlayer);
                break;
            case ACTION_SEEK: {
                final int pos = intent.getIntExtra(EXTRA_POS, 0);
                handler.post(() -> seekPlayer(pos));
                break;
            }
        }
        return START_STICKY;
    }

    /* -------- surface handoff (called from the activity) ------ */

    /** The picture should show on this surface now. Safe to call
     *  any time; if the player is mid-load the surface is applied
     *  when it is ready. Passing null drops the picture and keeps
     *  the sound - the stream does not move. */
    public static void setSurface(Surface s) {
        PlayerService self = instance;
        if (self == null) return;
        self.handler.post(() -> {
            self.surface = s;
            // Audio tracks have no picture to move. Touching the
            // surface of an audio player when the screen sleeps can
            // wedge it on some phones - so for audio, hands off.
            if (!self.isVideo) return;
            MediaPlayer p = self.player;
            if (p != null) {
                try { p.setSurface(s); } catch (Exception ignored) {}
            }
        });
    }

    private static volatile PlayerService instance;

    /* ------------------------- playback ----------------------- */

    private boolean watchdogLoad = false;

    private void load(int idx) {
        final int startPositionMs = pendingStartPositionMs;
        final boolean autoplay = pendingAutoplay;
        pendingStartPositionMs = 0;
        pendingAutoplay = true;
        if (!watchdogLoad) stallSaves = 0;
        watchdogLoad = false;
        lastTickPos = -1;
        lastAdvanceMs = 0;
        String name, src;
        synchronized (qNames) {
            if (qNames.isEmpty()) { stopPlayer(); return; }
            idx = Math.max(0, Math.min(idx, qNames.size() - 1));
            queueIndex = idx;
            queueSize = qNames.size();
            name = qNames.get(idx);
            src = qSources.get(idx);
        }
        releasePlayer();
        title = name;
        isVideo = isVideoName(name);
        positionMs = 0;
        durationMs = 0;
        videoW = 0;
        videoH = 0;
        prepared = false;
        ensureAudioFocus();
        MediaPlayer p = new MediaPlayer();
        player = p;
        try {
            p.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
        } catch (Exception ignored) {}
        audioSession = p.getAudioSessionId();
        p.setAudioAttributes(new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build());
        p.setOnPreparedListener(mp -> {
            prepared = true;
            if (surface != null && isVideo) {
                try { mp.setSurface(surface); } catch (Exception ignored) {}
            }
            try { mp.setVolume(duckLive, duckLive); } catch (Exception ignored) {}
            int d = 0;
            try { d = mp.getDuration(); } catch (Exception ignored) {}
            if (d > 0) durationMs = d;
            if (startPositionMs > 0) {
                int seekTo = d > 1000
                    ? Math.min(startPositionMs, d - 1000)
                    : startPositionMs;
                try {
                    mp.seekTo(Math.max(0, seekTo));
                    positionMs = Math.max(0, seekTo);
                } catch (Exception ignored) {}
            }
            active = true;
            if (autoplay) {
                try { mp.start(); } catch (Exception ignored) {}
                playing = true;
                holdWakeLock(true);
            } else {
                playing = false;
                holdWakeLock(false);
            }
            savePlaybackState(positionMs, autoplay);
            syncSession();
            refreshNotification();
        });
        p.setOnCompletionListener(mp -> step(1));
        p.setOnVideoSizeChangedListener((mp, w, h) -> { videoW = w; videoH = h; });
        p.setOnErrorListener((mp, what, extra) -> {
            AppState.status = "Could not play " + name + " - the phone's player refused it.";
            stopPlayer();
            return true;
        });
        try {
            if (src.startsWith("u:")) p.setDataSource(this, Uri.parse(src.substring(2)));
            else p.setDataSource(src.substring(2));
            if (surface != null && isVideo) p.setSurface(surface);
            p.prepareAsync();
            active = true;
            playing = false;
            savePlaybackState(startPositionMs, autoplay);
            handler.removeCallbacks(ticker);
            handler.post(ticker);
            syncSession();
            refreshNotification();
        } catch (Exception e) {
            AppState.status = "Could not play " + name + " - " + e.getMessage();
            stopPlayer();
        }
    }

    private void step(int dir) {
        int next;
        synchronized (qNames) {
            if (qNames.isEmpty()) {
                stopPlayer();
                return;
            }
            // One after the other, and around again at the end -
            // once play begins it keeps going until he stops it.
            next = queueIndex + dir;
            if (next < 0) next = 0;
            if (next >= qNames.size()) next = 0;
        }
        load(next);
    }

    private void pausePlayer() {
        MediaPlayer p = player;
        if (p != null && prepared) {
            try {
                positionMs = p.getCurrentPosition();
                p.pause();
            } catch (Exception ignored) {}
        }
        playing = false;
        holdWakeLock(false);
        savePlaybackState(positionMs, false);
        syncSession();
        refreshNotification();
    }

    private void resumePlayer() {
        pausedByFocus = false;
        MediaPlayer p = player;
        if (p == null) return;
        ensureAudioFocus();
        if (prepared) {
            try { p.start(); } catch (Exception ignored) {}
            playing = true;
            holdWakeLock(true);
            savePlaybackState(positionMs, true);
        }
        syncSession();
        refreshNotification();
    }

    private void seekPlayer(int posMs) {
        MediaPlayer p = player;
        if (p != null && prepared) {
            try {
                p.seekTo(posMs);
                positionMs = posMs;
                savePlaybackState(positionMs, playing);
            } catch (Exception ignored) {}
        }
    }

    private void stopPlayer() {
        clearSavedState();
        releasePlayer();
        active = false;
        playing = false;
        prepared = false;
        positionMs = 0;
        durationMs = 0;
        title = "";
        holdWakeLock(false);
        abandonAudioFocus();
        syncSession();
        if (foreground) {
            stopForeground(true);
            foreground = false;
        }
        stopSelf();
    }

    private void releasePlayer() {
        handler.removeCallbacks(ticker);
        MediaPlayer p = player;
        player = null;
        audioSession = -1;
        if (p != null) {
            try { p.reset(); } catch (Exception ignored) {}
            try { p.release(); } catch (Exception ignored) {}
        }
    }

    /* ------------- persisted playback state ----------------
     * If Android or the phone maker kills the process anyway,
     * a sticky restart can pick the same queue back up at the
     * saved spot instead of leaving the workbench silent. */

    private void savePlaybackState(int posMs, boolean shouldPlay) {
        try {
            JSONArray saved = new JSONArray();
            synchronized (qNames) {
                if (qNames.isEmpty()) {
                    clearSavedState();
                    return;
                }
                for (int i = 0; i < qNames.size(); i++) {
                    JSONObject item = new JSONObject();
                    item.put("name", qNames.get(i));
                    item.put("source", qSources.get(i));
                    saved.put(item);
                }
            }
            getSharedPreferences(STATE_PREFS, MODE_PRIVATE).edit()
                .putString(STATE_QUEUE, saved.toString())
                .putInt(STATE_INDEX, queueIndex)
                .putInt(STATE_POSITION, Math.max(0, posMs))
                .putBoolean(STATE_PLAYING, shouldPlay)
                .apply();
            lastStateSaveMs = System.currentTimeMillis();
        } catch (Exception ignored) {}
    }

    private void clearSavedState() {
        try {
            getSharedPreferences(STATE_PREFS, MODE_PRIVATE).edit().clear().apply();
        } catch (Exception ignored) {}
        lastStateSaveMs = 0;
    }

    private boolean restoreSavedState() {
        if (player != null || active) return true;
        try {
            SharedPreferences prefs = getSharedPreferences(STATE_PREFS, MODE_PRIVATE);
            String raw = prefs.getString(STATE_QUEUE, null);
            if (raw == null || raw.isEmpty()) return false;
            JSONArray saved = new JSONArray(raw);
            synchronized (qNames) {
                qNames.clear();
                qSources.clear();
                for (int i = 0; i < saved.length(); i++) {
                    JSONObject item = saved.getJSONObject(i);
                    qNames.add(item.getString("name"));
                    qSources.add(item.getString("source"));
                }
            }
            if (qNames.isEmpty()) return false;
            int idx = prefs.getInt(STATE_INDEX, 0);
            pendingStartPositionMs = prefs.getInt(STATE_POSITION, 0);
            pendingAutoplay = prefs.getBoolean(STATE_PLAYING, true);
            ensureForeground();
            handler.post(() -> load(idx));
            return true;
        } catch (Exception ignored) {
            clearSavedState();
            return false;
        }
    }

    private static boolean isVideoName(String name) {
        String n = name.toLowerCase();
        return n.endsWith(".mp4") || n.endsWith(".webm") || n.endsWith(".mkv")
            || n.endsWith(".mov") || n.endsWith(".ts");
    }

    /* -------------------- focus + wake lock ------------------- */

    private void ensureAudioFocus() {
        if (focusHeld) return;
        try {
            if (audioManager == null) {
                audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            }
            if (audioManager == null) return;
            if (focusRequest == null) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener(focusListener, handler)
                    .build();
            }
            if (audioManager.requestAudioFocus(focusRequest)
                    == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                focusHeld = true;
                duck = 1f;
            }
        } catch (Exception ignored) {
            // Focus bookkeeping must never cost the playback its start.
        }
    }

    private void abandonAudioFocus() {
        try {
            if (audioManager != null && focusRequest != null && focusHeld) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            }
        } catch (Exception ignored) {}
        focusHeld = false;
        duck = 1f;
        duckLive = 1f;
    }

    private void holdWakeLock(boolean hold) {
        try {
            if (hold) {
                if (wakeLock == null) {
                    PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        "videodownloader:playback");
                }
                if (!wakeLock.isHeld()) wakeLock.acquire();
            } else if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {}
    }

    /* ---------------- session + notification ------------------ */

    private void syncSession() {
        if (session == null) return;
        try {
            long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_STOP
                | PlaybackState.ACTION_SEEK_TO;
            int st = !active ? PlaybackState.STATE_STOPPED
                : playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED;
            session.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(st, positionMs, 1.0f)
                .build());
            MediaMetadata.Builder mb = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title);
            if (durationMs > 0) mb.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs);
            session.setMetadata(mb.build());
        } catch (Exception ignored) {}
    }

    private void ensureForeground() {
        instance = this;
        Notification n = buildNotification();
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, n);
            }
            foreground = true;
        } catch (Exception ignored) {}
    }

    private void refreshNotification() {
        if (!foreground) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification());
        syncSession();
    }

    private PendingIntent serviceAction(String action, int code) {
        Intent i = new Intent(this, PlayerService.class);
        i.setAction(action);
        return PendingIntent.getService(this, code, i,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title.isEmpty() ? "Fancy Media Player" : title)
            .setContentText(playing ? "Playing" : "Paused")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(contentIntent)
            .addAction(android.R.drawable.ic_media_previous, "Previous",
                serviceAction(ACTION_PREV, 1))
            .addAction(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                playing ? "Pause" : "Play", serviceAction(ACTION_TOGGLE, 2))
            .addAction(android.R.drawable.ic_media_next, "Next",
                serviceAction(ACTION_NEXT, 3))
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC);
        if (session != null) {
            b.setStyle(new Notification.MediaStyle()
                .setMediaSession(session.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2));
            b.setCategory(Notification.CATEGORY_TRANSPORT);
        }
        return b.build();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (active) savePlaybackState(positionMs, playing);
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        if (active) savePlaybackState(positionMs, playing);
        releasePlayer();
        holdWakeLock(false);
        abandonAudioFocus();
        if (session != null) {
            try { session.release(); } catch (Exception ignored) {}
            session = null;
        }
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }
}
