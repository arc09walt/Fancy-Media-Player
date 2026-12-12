package com.walter.videodownloader;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.webkit.CookieManager;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * v1.18: the player is the main screen. The stage, the seek bar
 * and the transport live here; everything else - the downloader,
 * the Music shelf, the Videos shelf - opens as a pop-up over it
 * and closes back into the playing. Tapping a row in a shelf
 * pop-up starts it and puts the pop-up away.
 */
public class MainActivity extends Activity {

    // The five Cards color schemes. The dot row picks one; it re-skins
    // every surface on the spot and is remembered between opens.
    private static class Theme {
        final String name; final int bg, card, a, b, text, muted;
        Theme(String name, int bg, int card, int a, int b, int text, int muted) {
            this.name = name; this.bg = bg; this.card = card; this.a = a; this.b = b;
            this.text = text; this.muted = muted;
        }
    }
    private static final Theme[] THEMES = {
        new Theme("Purple",  0xFF0B1026, 0xFF1D2447, 0xFF7C4DFF, 0xFF4D7CFE, 0xFFFFFFFF, 0xFF9AA3C7),
        new Theme("Amber",   0xFF171008, 0xFF2C1E10, 0xFFFFB300, 0xFFFF6D00, 0xFFFFF7EA, 0xFFC2A87F),
        new Theme("Emerald", 0xFF061511, 0xFF0F2C21, 0xFF00C853, 0xFF00BFA5, 0xFFEDFFF7, 0xFF92BCA9),
        new Theme("Crimson", 0xFF170608, 0xFF2D0F14, 0xFFFF1744, 0xFFFF6E40, 0xFFFFF0F1, 0xFFCB969D),
        new Theme("Steel",   0xFF0A0F14, 0xFF18242E, 0xFF4FC3F7, 0xFF90A4AE, 0xFFF2F8FB, 0xFF96A9B6),
    };
    private int themeIdx = 0;
    private Theme theme() { return THEMES[themeIdx]; }

    private LinearLayout root;
    private TextView titleView, statusView;
    private FrameLayout stage;
    private SurfaceView surfaceView;
    private TextView artTile;
    private VizView vizView;
    private android.media.audiofx.Visualizer viz;
    private int vizSession = -1;
    private TextView playerTitle, playerTime;
    private SeekBar seekBar;
    private Button playBtn, audioBtn, fsBtn;
    private Button dlCornerBtn;
    private final List<Button> playerBtns = new ArrayList<>();
    private final List<Button> shelfBtns = new ArrayList<>();
    private final List<View> swatches = new ArrayList<>();
    private final Handler handler = new Handler();
    private boolean audioOnly = false;
    private boolean userSeeking = false;
    private boolean keepScreenOn = false;
    private String lastPlayerStamp = null;

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    private GradientDrawable roundRect(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        themeIdx = getSharedPreferences("prefs", MODE_PRIVATE).getInt("theme", 0);
        if (themeIdx < 0 || themeIdx >= THEMES.length) themeIdx = 0;

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(18), dp(20), dp(16));

        // Header: the brand on the left, and the downloader as a
        // small quiet arrow in the top corner - no labelled door.
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        titleView = new TextView(this);
        titleView.setText("Fancy Media Player");
        titleView.setTextSize(27);
        titleView.setTypeface(null, Typeface.BOLD);
        header.addView(titleView, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        dlCornerBtn = new Button(this);
        dlCornerBtn.setText("\u2193");
        dlCornerBtn.setTextSize(20);
        dlCornerBtn.setPadding(0, 0, 0, dp(3));
        dlCornerBtn.setContentDescription("Download");
        dlCornerBtn.setOnClickListener(v -> showDownloadPopup());
        header.addView(dlCornerBtn, new LinearLayout.LayoutParams(dp(44), dp(44)));
        root.addView(header);

        LinearLayout swatchRow = new LinearLayout(this);
        swatchRow.setOrientation(LinearLayout.HORIZONTAL);
        swatchRow.setPadding(0, dp(10), 0, dp(6));
        for (int i = 0; i < THEMES.length; i++) {
            final int idx = i;
            View dot = new View(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(30), dp(30));
            lp.setMargins(0, 0, dp(10), 0);
            dot.setLayoutParams(lp);
            dot.setOnClickListener(v -> {
                themeIdx = idx;
                getSharedPreferences("prefs", MODE_PRIVATE).edit().putInt("theme", idx).apply();
                applyTheme();
            });
            swatches.add(dot);
            swatchRow.addView(dot);
        }
        root.addView(swatchRow);

        // The stage: the video's surface, or a big glyph tile for
        // audio and for the quiet before anything plays.
        stage = new FrameLayout(this);
        stage.setBackgroundColor(0xFF000000);
        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) {
                surfaceView.setKeepScreenOn(keepScreenOn);
                if (!audioOnly) PlayerService.setSurface(h.getSurface());
            }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {}
            @Override public void surfaceDestroyed(SurfaceHolder h) {
                PlayerService.setSurface(null);
            }
        });
        FrameLayout.LayoutParams svlp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        svlp.gravity = Gravity.CENTER;
        stage.addView(surfaceView, svlp);
        artTile = new TextView(this);
        artTile.setText("\u25B6");
        artTile.setTextColor(0xFFFFFFFF);
        artTile.setTextSize(84);
        artTile.setGravity(Gravity.CENTER);
        stage.addView(artTile, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        vizView = new VizView(this);
        vizView.setVisibility(View.GONE);
        stage.addView(vizView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(stage, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        playerTitle = new TextView(this);
        playerTitle.setTextSize(16);
        playerTitle.setTypeface(null, Typeface.BOLD);
        playerTitle.setMaxLines(2);
        playerTitle.setPadding(0, dp(12), 0, 0);
        playerTitle.setText("Nothing playing");
        root.addView(playerTitle);

        seekBar = new SeekBar(this);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser) {
                    playerTime.setText(timeText(progress) + " / " + timeText(PlayerService.durationMs));
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { userSeeking = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                userSeeking = false;
                PlayerService.seek(MainActivity.this, sb.getProgress());
            }
        });
        root.addView(seekBar);

        playerTime = new TextView(this);
        playerTime.setTextSize(12.5f);
        playerTime.setText("0:00 / 0:00");
        root.addView(playerTime);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setPadding(0, dp(10), 0, 0);
        Button prevBtn = playerButton("Prev");
        prevBtn.setOnClickListener(v -> PlayerService.command(this, PlayerService.ACTION_PREV));
        controls.addView(prevBtn);
        playBtn = playerButton("Play");
        playBtn.setOnClickListener(v -> PlayerService.command(this, PlayerService.ACTION_TOGGLE));
        controls.addView(playBtn);
        Button nextBtn = playerButton("Next");
        nextBtn.setOnClickListener(v -> PlayerService.command(this, PlayerService.ACTION_NEXT));
        controls.addView(nextBtn);
        Button stopBtn = playerButton("Stop");
        stopBtn.setOnClickListener(v -> PlayerService.command(this, PlayerService.ACTION_STOP));
        controls.addView(stopBtn);
        root.addView(controls);

        audioBtn = new Button(this);
        audioBtn.setText("Audio only");
        audioBtn.setTextSize(13.5f);
        audioBtn.setVisibility(View.GONE);
        audioBtn.setOnClickListener(v -> {
            audioOnly = !audioOnly;
            if (audioOnly) {
                // Drop the picture right where it stands; the
                // stream keeps playing untouched underneath.
                PlayerService.setSurface(null);
                audioBtn.setText("Show video");
            } else {
                audioBtn.setText("Audio only");
                if (surfaceView.getHolder().getSurface() != null
                        && surfaceView.getHolder().getSurface().isValid()) {
                    PlayerService.setSurface(surfaceView.getHolder().getSurface());
                }
            }
            lastPlayerStamp = null; // make the next poll restage
            updateKeepScreenOn();
        });
        LinearLayout.LayoutParams ablp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ablp.setMargins(0, dp(8), 0, 0);
        root.addView(audioBtn, ablp);

        fsBtn = new Button(this);
        fsBtn.setText("Full screen");
        fsBtn.setTextSize(13.5f);
        fsBtn.setVisibility(View.GONE);
        fsBtn.setOnClickListener(v -> {
            manualFs = !manualFs;
            applyOrientation(wantFs());
        });
        LinearLayout.LayoutParams fslp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        fslp.setMargins(0, dp(8), 0, 0);
        root.addView(fsBtn, fslp);
        // In full screen the button itself is hidden with the
        // rest of the face - tapping the stage is the way out
        // of a button-made full screen.
        stage.setOnClickListener(v -> {
            if (fullScreen && manualFs) {
                manualFs = false;
                applyOrientation(wantFs());
            }
        });

        statusView = new TextView(this);
        statusView.setPadding(0, dp(8), 0, 0);
        statusView.setTextSize(13.5f);
        root.addView(statusView);

        // The pop-up doors.
        LinearLayout doors = new LinearLayout(this);
        doors.setOrientation(LinearLayout.HORIZONTAL);
        doors.setPadding(0, dp(10), 0, 0);
        Button muBtn = shelfButton("Music");
        muBtn.setOnClickListener(v -> showShelfPopup(true));
        doors.addView(muBtn);
        Button viBtn = shelfButton("Videos");
        viBtn.setOnClickListener(v -> showShelfPopup(false));
        doors.addView(viBtn);
        Button seBtn = shelfButton("Search");
        seBtn.setOnClickListener(v -> showSearchPopup());
        doors.addView(seBtn);
        root.addView(doors);

        setContentView(root);
        applyTheme();
        requestMediaPerms();
        pollStatus();
        applyOrientation(wantFs());
        playerPoll();
        // Rescue sweep: Samsung locks the app folder away from the owner, so
        // any finished video still sitting there gets moved to Downloads.
        new Thread(() -> {
            File dir = downloadsDir();
            File[] files = dir.listFiles();
            if (files == null) return;
            for (File f : files) {
                String fn = f.getName();
                if (f.isFile() && !fn.endsWith(".part") && !fn.contains(".chunk")) {
                    try { MediaMove.moveToDownloads(this, f); }
                    catch (Exception ignored) {}
                }
            }
        }).start();
    }

    private Button playerButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(14.5f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), 0, dp(3), 0);
        b.setLayoutParams(lp);
        playerBtns.add(b);
        return b;
    }

    private Button shelfButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(15);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), 0, dp(3), 0);
        b.setLayoutParams(lp);
        shelfBtns.add(b);
        return b;
    }

    private void applyTheme() {
        Theme t = theme();
        root.setBackgroundColor(t.bg);
        titleView.setTextColor(t.text);
        playerTitle.setTextColor(t.text);
        playerTime.setTextColor(t.muted);
        statusView.setTextColor(t.muted);
        seekBar.setProgressTintList(ColorStateList.valueOf(t.a));
        seekBar.setThumbTintList(ColorStateList.valueOf(t.a));
        GradientDrawable art = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
            new int[]{t.a, t.b});
        artTile.setBackground(art);
        for (Button b : playerBtns) {
            b.setBackground(roundRect(t.card, dp(14)));
            b.setTextColor(t.text);
        }
        GradientDrawable pb = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{t.a, t.b});
        pb.setCornerRadius(dp(14));
        playBtn.setBackground(pb);
        playBtn.setTextColor(0xFFFFFFFF);
        audioBtn.setBackground(roundRect(t.card, dp(14)));
        audioBtn.setTextColor(t.text);
        for (Button b : shelfBtns) {
            GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{t.a, t.b});
            g.setCornerRadius(dp(16));
            b.setBackground(g);
            b.setTextColor(0xFFFFFFFF);
        }
        if (dlCornerBtn != null) {
            dlCornerBtn.setBackground(roundRect(t.card, dp(22)));
            dlCornerBtn.setTextColor(t.muted);
        }
        for (int i = 0; i < swatches.size(); i++) {
            GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{THEMES[i].a, THEMES[i].b});
            g.setShape(GradientDrawable.OVAL);
            if (i == themeIdx) { g.setStroke(dp(2), 0xFFFFFFFF); }
            swatches.get(i).setBackground(g);
            swatches.get(i).setAlpha(i == themeIdx ? 1.0f : 0.5f);
        }
        lastPlayerStamp = null;
    }

    private File downloadsDir() {
        return new File(getExternalFilesDir(null), "Downloads");
    }

    private void pollStatus() {
        statusView.setText(AppState.status);
        handler.postDelayed(this::pollStatus, 1000);
    }

    @Override
    protected void onDestroy() {
        releaseViz();
        super.onDestroy();
    }

    /* ---------------- full screen on rotate ----------------
     * Turn the phone sideways and the stage takes the whole
     * screen - every other part of the face hides, system bars
     * too. Turn it back and everything returns as it was. */

    private boolean fullScreen = false;
    private boolean manualFs = false;
    private final java.util.Map<View, Integer> savedVis = new java.util.HashMap<>();

    private boolean wantFs() {
        return manualFs || getResources().getConfiguration().orientation
            == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyOrientation(wantFs());
    }

    private void applyOrientation(boolean landscape) {
        if (landscape == fullScreen || root == null) return;
        fullScreen = landscape;
        if (landscape) {
            savedVis.clear();
            for (int i = 0; i < root.getChildCount(); i++) {
                View child = root.getChildAt(i);
                if (child == stage) continue;
                savedVis.put(child, child.getVisibility());
                child.setVisibility(View.GONE);
            }
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        } else {
            for (java.util.Map.Entry<View, Integer> e : savedVis.entrySet()) {
                e.getKey().setVisibility(e.getValue());
            }
            savedVis.clear();
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    /* ---------------- the player face ---------------- */

    private void updateKeepScreenOn() {
        boolean keep = PlayerService.active && PlayerService.playing
            && PlayerService.isVideo && !audioOnly;
        if (surfaceView != null) surfaceView.setKeepScreenOn(keep);
        if (stage != null) stage.setKeepScreenOn(keep);
        if (keep != keepScreenOn) {
            keepScreenOn = keep;
            if (keep) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        }
    }

    private void playerPoll() {
        updateKeepScreenOn();
        boolean act = PlayerService.active;
        String stamp = act + "|" + PlayerService.title + "|" + PlayerService.playing
            + "|" + PlayerService.isVideo + "|" + audioOnly + "|" + PlayerService.durationMs;
        if (!stamp.equals(lastPlayerStamp)) {
            lastPlayerStamp = stamp;
            playerTitle.setText(act ? PlayerService.title : "Nothing playing");
            playBtn.setText(PlayerService.playing ? "Pause" : "Play");
            audioBtn.setVisibility(act && PlayerService.isVideo ? View.VISIBLE : View.GONE);
            fsBtn.setVisibility(act ? View.VISIBLE : View.GONE);
            boolean showVideo = act && PlayerService.isVideo && !audioOnly;
            boolean showViz = act && PlayerService.playing && !showVideo && hasRecordPerm();
            surfaceView.setVisibility(showVideo ? View.VISIBLE : View.GONE);
            vizView.setVisibility(showViz ? View.VISIBLE : View.GONE);
            artTile.setVisibility(showVideo || showViz ? View.GONE : View.VISIBLE);
            vizTick(showViz);
            if (act) {
                String n = PlayerService.title.toLowerCase();
                artTile.setText(isAudioName(n) ? "\u266A" : "\u25B6");
            } else {
                artTile.setText("\u25B6");
            }
        }
        if (act && !userSeeking) {
            seekBar.setMax(Math.max(1, PlayerService.durationMs));
            seekBar.setProgress(PlayerService.positionMs);
            playerTime.setText(timeText(PlayerService.positionMs)
                + " / " + timeText(PlayerService.durationMs));
        }
        if (act && PlayerService.isVideo && !audioOnly
                && PlayerService.videoW > 0 && PlayerService.videoH > 0) {
            int W = stage.getWidth(), H = stage.getHeight();
            if (W > 0 && H > 0) {
                // Fit the picture inside the stage, its own shape kept.
                int w = W, h = W * PlayerService.videoH / PlayerService.videoW;
                if (h > H) { h = H; w = H * PlayerService.videoW / PlayerService.videoH; }
                ViewGroup.LayoutParams lp = surfaceView.getLayoutParams();
                if (lp.width != w || lp.height != h) {
                    lp.width = w;
                    lp.height = h;
                    surfaceView.setLayoutParams(lp);
                }
            }
        }
        handler.postDelayed(this::playerPoll, 250);
    }

    private static String timeText(int ms) {
        if (ms < 0) ms = 0;
        int s = ms / 1000;
        int h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        return h > 0 ? String.format("%d:%02d:%02d", h, m, sec)
                     : String.format("%d:%02d", m, sec);
    }

    private static boolean isAudioName(String n) {
        return n.endsWith(".mp3") || n.endsWith(".m4a") || n.endsWith(".aac")
            || n.endsWith(".ogg") || n.endsWith(".flac") || n.endsWith(".wav")
            || n.endsWith(".opus");
    }

    private static boolean isVideoName(String n) {
        return n.endsWith(".mp4") || n.endsWith(".webm") || n.endsWith(".mkv")
            || n.endsWith(".mov") || n.endsWith(".ts");
    }

    private static boolean playable(String name) {
        String n = name.toLowerCase();
        return isVideoName(n) || isAudioName(n);
    }

    /* ---------------- permissions ---------------- */

    private boolean hasMusicPermission() {
        String p = android.os.Build.VERSION.SDK_INT >= 33
            ? android.Manifest.permission.READ_MEDIA_AUDIO
            : android.Manifest.permission.READ_EXTERNAL_STORAGE;
        return checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasVideoPermission() {
        String p = android.os.Build.VERSION.SDK_INT >= 33
            ? android.Manifest.permission.READ_MEDIA_VIDEO
            : android.Manifest.permission.READ_EXTERNAL_STORAGE;
        return checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private void requestMediaPerms() {
        List<String> need = new ArrayList<>();
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            if (!hasMusicPermission()) need.add(android.Manifest.permission.READ_MEDIA_AUDIO);
            if (!hasVideoPermission()) need.add(android.Manifest.permission.READ_MEDIA_VIDEO);
        } else if (!hasMusicPermission()) {
            need.add(android.Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            need.add(android.Manifest.permission.RECORD_AUDIO);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 41);
    }

    private boolean hasRecordPerm() {
        return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
            == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /* ---------------- the visualizer ----------------
     * Real bars off the playing audio itself (Android's
     * Visualizer, FFT feed), drawn in the stage where the
     * plain tile sat - for songs, and for videos riding
     * audio-only. Android demands the microphone permission
     * for any visualizer; nothing is recorded, the feed is
     * only measured and drawn. Denied, the tile stays as it
     * was. */

    private void vizTick(boolean want) {
        if (want) {
            int sid = PlayerService.audioSession;
            if (sid >= 0 && (viz == null || sid != vizSession)) {
                releaseViz();
                try {
                    android.media.audiofx.Visualizer v =
                        new android.media.audiofx.Visualizer(sid);
                    v.setCaptureSize(android.media.audiofx.Visualizer.getCaptureSizeRange()[1]);
                    v.setDataCaptureListener(new android.media.audiofx.Visualizer.OnDataCaptureListener() {
                        @Override
                        public void onWaveFormDataCapture(android.media.audiofx.Visualizer vv,
                                byte[] waveform, int rate) {}
                        @Override
                        public void onFftDataCapture(android.media.audiofx.Visualizer vv,
                                byte[] fft, int rate) {
                            vizView.setFft(fft);
                        }
                    }, android.media.audiofx.Visualizer.getMaxCaptureRate() / 2, false, true);
                    v.setEnabled(true);
                    viz = v;
                    vizSession = sid;
                } catch (Exception e) {
                    viz = null;
                    vizSession = -1;
                }
            }
        } else if (viz != null) {
            releaseViz();
        }
    }

    private void releaseViz() {
        if (viz != null) {
            try { viz.setEnabled(false); } catch (Exception ignored) {}
            try { viz.release(); } catch (Exception ignored) {}
            viz = null;
        }
        vizSession = -1;
    }

    private class VizView extends View {
        private static final int BARS = 48;
        private final float[] bars = new float[BARS];
        private final android.graphics.Paint paint = new android.graphics.Paint();

        VizView(android.content.Context ctx) {
            super(ctx);
            paint.setStyle(android.graphics.Paint.Style.FILL);
        }

        void setFft(byte[] fft) {
            if (fft == null || fft.length < 4) return;
            int n = fft.length / 2;
            for (int i = 0; i < BARS; i++) {
                int bin = 2 + (int) (Math.exp(i * Math.log(n - 2) / BARS)) - 1;
                if (bin >= n) bin = n - 1;
                double re = fft[2 * bin], im = fft[2 * bin + 1];
                float target = (float) Math.min(1.0, Math.hypot(re, im) / 130.0);
                bars[i] += (target - bars[i]) * (target > bars[i] ? 0.55f : 0.16f);
            }
            postInvalidate();
        }

        @Override
        protected void onVisibilityChanged(View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            if (visibility == VISIBLE) invalidate();
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth(), h = getHeight();
            if (w == 0 || h == 0) return;
            // Neon in motion: every bar wears a hue off a wheel
            // that turns steady - a full turn about every seven
            // seconds - with the wheel also spread across the
            // field, so a wave of color keeps traveling the bars
            // and every color gets tossed around. Each bar is
            // drawn twice: a wide faint halo, then the bright core.
            float shift = (android.os.SystemClock.uptimeMillis() % 7200) / 20f;
            float slot = (float) w / BARS;
            float bw = slot * 0.62f;
            float base = h * 0.92f;
            float maxH = h * 0.84f;
            float[] hsv = new float[]{0f, 1f, 1f};
            for (int pass = 0; pass < 2; pass++) {
                for (int i = 0; i < BARS; i++) {
                    hsv[0] = (shift + i * 150f / BARS) % 360f;
                    paint.setColor(android.graphics.Color.HSVToColor(hsv));
                    paint.setAlpha(pass == 0 ? 64 : 255);
                    float bh = Math.max(h * 0.02f, bars[i] * maxH);
                    float x = i * slot + (slot - bw) / 2f;
                    if (pass == 0) {
                        canvas.drawRoundRect(x - bw * 0.5f, base - bh, x + bw * 1.5f, base,
                            bw / 2f, bw / 2f, paint);
                    } else {
                        canvas.drawRoundRect(x, base - bh, x + bw, base,
                            bw / 2f, bw / 2f, paint);
                    }
                }
            }
            paint.setAlpha(255);
            // Keep the wave moving while the bars are on stage.
            if (getVisibility() == VISIBLE) postInvalidateDelayed(40);
        }
    }

    /* ---------------- pop-ups ---------------- */

    private Dialog makePopup(LinearLayout body) {
        Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        body.setBackground(roundRect(theme().bg, dp(18)));
        body.setPadding(dp(16), dp(16), dp(16), dp(16));
        d.setContentView(body);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.92),
                (int) (getResources().getDisplayMetrics().heightPixels * 0.82));
        }
        return d;
    }

    private TextView popupTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(theme().text);
        tv.setTextSize(20);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, 0, 0, dp(10));
        return tv;
    }

    /** The shelf rows for one pop-up: the app's own downloads of
     *  this kind first, then a header, then the phone folder's. */
    private List<String[]> shelfRows(boolean music) {
        List<String[]> rows = new ArrayList<>();
        for (String[] r : MediaMove.listDownloads(this)) {
            String n = r[0].toLowerCase();
            if (music ? isAudioName(n) : isVideoName(n)) rows.add(r);
        }
        File dir = downloadsDir();
        File[] files = dir.listFiles();
        if (files != null) {
            Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
            for (File f : files) {
                String fn = f.getName();
                String n = fn.toLowerCase();
                if (f.isFile() && !fn.endsWith(".part") && !fn.contains(".chunk")
                        && (music ? isAudioName(n) : isVideoName(n))) {
                    rows.add(new String[]{fn, String.valueOf(f.length()), f.getAbsolutePath()});
                }
            }
        }
        if (music ? !hasMusicPermission() : !hasVideoPermission()) {
            rows.add(new String[]{"\u0001\u0002" + (music ? "Music" : "Movies")
                + " folder - tap to allow access", "allow", ""});
            return rows;
        }
        List<String[]> folder = music ? MediaMove.listMusic(this) : MediaMove.listMovies(this);
        if (!folder.isEmpty()) {
            rows.add(new String[]{"\u0001" + (music ? "Music folder" : "Movies folder"),
                music ? "music" : "movies", ""});
            rows.addAll(folder);
        }
        List<String[]> strays = MediaMove.listDownloadStrays(this, music);
        if (!strays.isEmpty()) {
            rows.add(new String[]{"\u0001Downloads folder", "dl", ""});
            rows.addAll(strays);
        }
        List<String[]> elsewhere = phoneRows(music);
        if (!elsewhere.isEmpty()) {
            // No duplicate recommendations: a file already
            // showing in any group above is not offered again.
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String[] r : rows) {
                if (!r[0].startsWith("\u0001")) seen.add(r[0] + "|" + r[1]);
            }
            elsewhere.removeIf(r -> seen.contains(r[0] + "|" + r[1]));
        }
        if (!elsewhere.isEmpty()) {
            rows.add(new String[]{"\u0001Elsewhere on the phone", "phone", ""});
            rows.addAll(elsewhere);
        }
        return rows;
    }

    // The Search pop-up is the manage surface: the two searches,
    // and under them every action on what is found - copies in
    // and restores, each labeled with how many are NEW. A group
    // holding nothing new says so in plain words instead of
    // offering a copy of the old ones. The shelves themselves
    // stay pure playable lists.
    private void showSearchPopup() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(popupTitle("Search"));
        Dialog d = new Dialog(this);
        String[] labels = {"Search the recycle bin", "Search the phone"};
        for (int i = 0; i < labels.length; i++) {
            final boolean bin = i == 0;
            Button b = searchActionButton(labels[i]);
            b.setOnClickListener(v -> {
                d.dismiss();
                if (bin) searchBin(); else searchPhone();
            });
            body.addView(b);
        }
        addManageButtons(body, d, true);
        addManageButtons(body, d, false);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        body.setBackground(roundRect(theme().bg, dp(18)));
        body.setPadding(dp(16), dp(16), dp(16), dp(16));
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(body);
        d.setContentView(scroll);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.92),
                (int) (getResources().getDisplayMetrics().heightPixels * 0.82));
        }
        d.show();
    }

    private Button searchActionButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(14.5f);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
            new int[]{theme().a, theme().b});
        g.setCornerRadius(dp(16));
        b.setBackground(g);
        b.setTextColor(0xFFFFFFFF);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(10), 0, 0);
        b.setLayoutParams(lp);
        return b;
    }

    private void manageNote(LinearLayout body, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(theme().muted);
        t.setTextSize(13.5f);
        t.setPadding(0, dp(10), 0, 0);
        body.addView(t);
    }

    private List<String[]> unheld(List<String[]> rows) {
        java.util.Set<String> owned = MediaMove.ownedKeys(this);
        List<String[]> out = new ArrayList<>();
        for (String[] r : rows) {
            if (!owned.contains(r[0] + "|" + r[1])) out.add(r);
        }
        return out;
    }

    private void addManageButtons(LinearLayout body, Dialog d, boolean music) {
        String unit = music ? "song" : "video";
        // Restore what the bin search found, of this kind.
        List<String[]> bin = binRows(music);
        if (!bin.isEmpty()) {
            Button b = searchActionButton("Restore " + bin.size() + " " + unit
                + (bin.size() == 1 ? "" : "s") + " from the recycle bin");
            b.setOnClickListener(v -> {
                d.dismiss();
                askRestore(bin);
            });
            body.addView(b);
        }
        // Copy groups: the kind's folder, the Downloads folder,
        // and the phone finds - new ones only, duplicates of
        // anything listed above left out.
        List<String[]> folder = music ? MediaMove.listMusic(this) : MediaMove.listMovies(this);
        List<String[]> strays = MediaMove.listDownloadStrays(this, music);
        List<String[]> phone = phoneRows(music);
        if (!phone.isEmpty()) {
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String[] r : folder) seen.add(r[0] + "|" + r[1]);
            for (String[] r : strays) seen.add(r[0] + "|" + r[1]);
            phone.removeIf(r -> seen.contains(r[0] + "|" + r[1]));
        }
        String[][] sources = {
            {(music ? "Music" : "Movies") + " folder", "folder"},
            {"Downloads folder", "strays"},
            {"phone", "phone"}};
        List<List<String[]>> groups = new ArrayList<>();
        groups.add(folder);
        groups.add(strays);
        groups.add(phone);
        for (int i = 0; i < groups.size(); i++) {
            List<String[]> rows = groups.get(i);
            if (rows.isEmpty()) continue;
            List<String[]> fresh = unheld(rows);
            if (fresh.isEmpty()) {
                manageNote(body, sources[i][0] + ": just the old ones - all already in the app.");
                continue;
            }
            String label = unit + (fresh.size() == 1 ? "" : "s");
            Button b = searchActionButton("Copy " + fresh.size() + " new " + label
                + " from the " + sources[i][0] + " into the app");
            b.setOnClickListener(v -> {
                d.dismiss();
                copyIn(label, fresh);
            });
            body.addView(b);
        }
    }

    private void showShelfPopup(boolean music) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(popupTitle(music ? "Music" : "Videos"));
        List<String[]> rows = shelfRows(music);
        ListView lv = new ListView(this);
        ShelfAdapter adapter = new ShelfAdapter(rows);
        lv.setAdapter(adapter);
        lv.setDivider(new ColorDrawable(Color.TRANSPARENT));
        lv.setDividerHeight(dp(9));
        body.addView(lv, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        Dialog d = makePopup(body);
        lv.setOnItemClickListener((parent, view, position, id) -> {
            String[] tapped = rows.get(position);
            if (tapped[0].startsWith("\u0001\u0002")) {
                requestMediaPerms();
                d.dismiss();
                return;
            }
            if (tapped[0].startsWith("\u0001")) return;
            d.dismiss();
            playFromShelf(rows, tapped);
        });
        lv.setOnItemLongClickListener((parent, view, position, id) -> {
            String[] held = rows.get(position);
            if (held[0].startsWith("\u0001")) return false;
            if (held.length < 3 || held[2].isEmpty()) return false;
            askDelete(held, music, d);
            return true;
        });
        if (rows.isEmpty()) {
            AppState.status = music ? "No music found yet." : "No videos found yet.";
        }
        d.show();
    }

    private void playFromShelf(List<String[]> rows, String[] tapped) {
        String name = tapped[0];
        if (!playable(name)) {
            AppState.status = "That file is not something the player can play.";
            return;
        }
        // An app-folder .ts gets repacked to MP4 first, then plays.
        if (TsRemux.isTs(name) && tapped.length > 2 && !tapped[2].startsWith("content://")) {
            File ts = new File(tapped[2]);
            AppState.status = "Repacking " + name + " to MP4 so it can play...";
            new Thread(() -> {
                try {
                    File mp4 = TsRemux.remux(ts);
                    runOnUiThread(() -> {
                        List<String[]> fresh = shelfRows(isVideoName(name.toLowerCase()));
                        for (String[] r : fresh) {
                            if (r[0].equals(mp4.getName())) {
                                playFromShelf(fresh, r);
                                return;
                            }
                        }
                        AppState.status = "Repacked to " + mp4.getName();
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> AppState.status = e.getMessage());
                }
            }).start();
            return;
        }
        // The queue is the WHOLE shelf - every playable row on
        // it, group after group - so once play begins the files
        // run one after the other through the entire shelf.
        List<String[]> queue = new ArrayList<>();
        int start = -1;
        for (String[] e : rows) {
            if (e[0].startsWith("\u0001")) continue;
            if (!playable(e[0]) || e.length < 3) continue;
            if (e == tapped) start = queue.size();
            String src = e[2].startsWith("content://") ? "u:" + e[2] : "f:" + e[2];
            queue.add(new String[]{e[0], src});
        }
        if (start < 0 || queue.isEmpty()) {
            AppState.status = "That file cannot be played from here.";
            return;
        }
        audioOnly = false;
        audioBtn.setText("Audio only");
        PlayerService.play(this, queue, start);
    }

    /* ---------------- delete, by hand ----------------
     * The one delete in the app, and it is the owner's own: a
     * long-press on a shelf row asks once, plainly, and then the
     * file is gone for good - it does not pass through the
     * recycle bin. Nothing anywhere else in the app removes a
     * file on its own. */

    private static final int REQ_DELETE = 79;
    private String pendingDeleteName;
    private boolean pendingDeleteMusic;

    private void askDelete(String[] row, boolean music, Dialog shelf) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(popupTitle("Delete this one?"));
        TextView name = new TextView(this);
        name.setText(row[0]);
        name.setTextColor(theme().text);
        name.setTextSize(15);
        body.addView(name);
        TextView note = new TextView(this);
        note.setText("It is removed from the phone for good - it does not go to the recycle bin.");
        note.setTextColor(theme().muted);
        note.setTextSize(13);
        note.setPadding(0, dp(6), 0, dp(12));
        body.addView(note);
        Dialog d = makePopup(body);
        Button del = searchActionButton("Delete it");
        del.setOnClickListener(v -> {
            d.dismiss();
            shelf.dismiss();
            deleteRow(row, music);
        });
        body.addView(del);
        Button keep = searchActionButton("Keep it");
        keep.setOnClickListener(v -> d.dismiss());
        body.addView(keep);
        d.show();
    }

    private void deleteRow(String[] row, boolean music) {
        String src = row[2];
        if (!src.startsWith("content://")) {
            File f = new File(src);
            AppState.status = f.delete()
                ? "Deleted " + row[0] + "."
                : "That one would not delete - it may already be gone.";
            showShelfPopup(music);
            return;
        }
        if (android.os.Build.VERSION.SDK_INT < 30) {
            try {
                int n = getContentResolver().delete(Uri.parse(src), null, null);
                AppState.status = n > 0
                    ? "Deleted " + row[0] + "."
                    : "That one would not delete - it may already be gone.";
            } catch (Exception e) {
                AppState.status = "Delete failed: " + e.getMessage();
            }
            showShelfPopup(music);
            return;
        }
        pendingDeleteName = row[0];
        pendingDeleteMusic = music;
        try {
            android.app.PendingIntent pi = android.provider.MediaStore.createDeleteRequest(
                getContentResolver(), java.util.Collections.singletonList(Uri.parse(src)));
            startIntentSenderForResult(pi.getIntentSender(), REQ_DELETE, null, 0, 0, 0);
        } catch (Exception e) {
            AppState.status = "Delete would not start: " + e.getMessage();
            pendingDeleteName = null;
            showShelfPopup(music);
        }
    }

    /* ---------------- the copy-in ----------------
     * The app holds a self-contained library: files from the
     * phone's folders are COPIED in, and the originals are never
     * touched by it. Nothing in the app deletes on its own; the
     * one delete is the owner's long-press on a shelf row. A
     * file the library already holds (same name and size) is
     * skipped, so copying never doubles anything. */

    private void copyIn(String unitLabel, List<String[]> folderRows) {
        AppState.status = "Copying " + folderRows.size() + " " + unitLabel + " into the app...";
        new Thread(() -> {
            java.util.Set<String> owned = MediaMove.ownedKeys(this);
            int copied = 0, skipped = 0;
            String fail = null;
            for (String[] r : folderRows) {
                if (owned.contains(r[0] + "|" + r[1])) { skipped++; continue; }
                try {
                    MediaMove.importUri(this, Uri.parse(r[2]), r[0]);
                    copied++;
                } catch (Exception e) {
                    fail = e.getMessage();
                    break;
                }
            }
            if (fail != null) {
                AppState.status = "Copy-in stopped: " + fail
                    + " - " + copied + " copied before it, originals untouched.";
            } else {
                AppState.status = "Copied " + copied + " " + unitLabel + " into the app"
                    + (skipped > 0 ? ", " + skipped + " already held" : "")
                    + " - the originals stay where they are.";
            }
        }).start();
    }

    /* ---------------- the recycle bin ----------------
     * A BUTTON, pressed by hand, searches the phone's recycle
     * areas for media and remembers what it found. Those finds
     * ride in the shelves as a Recycle bin group with a Restore
     * button - his press, the system's ask, the files come
     * back. Nothing searches on its own, ever. */

    private static final int REQ_RESTORE = 78;
    private List<Uri> pendingRestore;

    // Runs ONLY when he presses the button - nothing automatic.
    // The status line reports the count either way, so the
    // search can be seen to have run.
    private void searchBin() {
        AppState.status = "Searching the recycle bin...";
        new Thread(() -> {
            java.util.Set<String> prevBin = new java.util.HashSet<>();
            String prevSaved = getSharedPreferences("prefs", MODE_PRIVATE).getString("binFind", "");
            if (prevSaved != null && !prevSaved.isEmpty()) {
                for (String line : prevSaved.split("\n")) {
                    String[] p = line.split("\t");
                    if (p.length == 4) prevBin.add(p[3]);
                }
            }
            List<String> songs = new ArrayList<>();
            List<String> videos = new ArrayList<>();
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                songs = queryTrashed(true);
                videos = queryTrashed(false);
            }
            List<String> found = new ArrayList<>();
            found.addAll(songs);
            found.addAll(videos);
            getSharedPreferences("prefs", MODE_PRIVATE).edit()
                .putString("binFind", String.join("\n", found))
                .apply();
            int fresh = 0;
            for (String line : found) {
                String[] p = line.split("\t");
                if (p.length == 4 && !prevBin.contains(p[3])) fresh++;
            }
            AppState.status = "Recycle bin search: found " + songs.size() + " song"
                + (songs.size() == 1 ? "" : "s") + " and " + videos.size() + " video"
                + (videos.size() == 1 ? "" : "s") + " - " + fresh + " new one"
                + (fresh == 1 ? "" : "s") + ", " + (found.size() - fresh) + " old one"
                + (found.size() - fresh == 1 ? "" : "s")
                + (found.isEmpty() ? "." : " - restores live under Search.");
        }).start();
    }

    /* ---------------- the phone search ----------------
     * Also a BUTTON, pressed by hand: sweeps the phone's whole
     * media store for this kind, wherever the files live, and
     * remembers the ones that are not already in the library
     * or in the folder groups - they ride as an "Elsewhere on
     * the phone" group with a copy-in button. Tiny system
     * sounds under 100 KB are skipped. */

    private void searchPhone() {
        AppState.status = "Searching the phone...";
        new Thread(() -> {
            java.util.Set<String> prevPhone = new java.util.HashSet<>();
            String prevSaved = getSharedPreferences("prefs", MODE_PRIVATE).getString("phoneFind", "");
            if (prevSaved != null && !prevSaved.isEmpty()) {
                for (String line : prevSaved.split("\n")) {
                    String[] p = line.split("\t");
                    if (p.length == 4) prevPhone.add(p[3]);
                }
            }
            List<String> songs = queryPhone(true);
            List<String> videos = queryPhone(false);
            List<String> found = new ArrayList<>();
            found.addAll(songs);
            found.addAll(videos);
            getSharedPreferences("prefs", MODE_PRIVATE).edit()
                .putString("phoneFind", String.join("\n", found))
                .apply();
            int fresh = 0;
            for (String line : found) {
                String[] p = line.split("\t");
                if (p.length == 4 && !prevPhone.contains(p[3])) fresh++;
            }
            AppState.status = "Phone search: found " + songs.size() + " song"
                + (songs.size() == 1 ? "" : "s") + " and " + videos.size() + " video"
                + (videos.size() == 1 ? "" : "s") + " elsewhere on the phone - " + fresh + " new one"
                + (fresh == 1 ? "" : "s") + ", " + (found.size() - fresh) + " old one"
                + (found.size() - fresh == 1 ? "" : "s") + ".";
        }).start();
    }

    private List<String> queryPhone(boolean audio) {
        List<String> out = new ArrayList<>();
        try {
            Uri collection = audio
                ? android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                : android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
            String[] proj = {
                audio ? android.provider.MediaStore.Audio.Media.DISPLAY_NAME
                      : android.provider.MediaStore.Video.Media.DISPLAY_NAME,
                audio ? android.provider.MediaStore.Audio.Media.SIZE
                      : android.provider.MediaStore.Video.Media.SIZE,
                audio ? android.provider.MediaStore.Audio.Media._ID
                      : android.provider.MediaStore.Video.Media._ID,
                audio ? android.provider.MediaStore.Audio.Media.RELATIVE_PATH
                      : android.provider.MediaStore.Video.Media.RELATIVE_PATH};
            java.util.Set<String> owned = MediaMove.ownedKeys(this);
            try (android.database.Cursor c = getContentResolver().query(
                    collection, proj, null, null, null)) {
                if (c != null) {
                    while (c.moveToNext()) {
                        String name = c.getString(0);
                        long size = c.getLong(1);
                        String path = c.getString(3) == null ? "" : c.getString(3);
                        if (size < 102400) continue;
                        if (path.startsWith("Music/") || path.startsWith("Movies/")
                            || path.startsWith("Download/")) continue;
                        if (owned.contains(name + "|" + size)) continue;
                        Uri uri = android.content.ContentUris.withAppendedId(collection, c.getLong(2));
                        out.add((audio ? "a" : "v") + "\t" + name + "\t" + size + "\t" + uri.toString());
                    }
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private List<String[]> phoneRows(boolean audio) {
        List<String[]> rows = new ArrayList<>();
        String saved = getSharedPreferences("prefs", MODE_PRIVATE).getString("phoneFind", "");
        if (saved == null || saved.isEmpty()) return rows;
        for (String line : saved.split("\n")) {
            String[] p = line.split("\t");
            if (p.length == 4 && p[0].equals(audio ? "a" : "v")) {
                rows.add(new String[]{p[1], p[2], p[3]});
            }
        }
        return rows;
    }

    private List<String> queryTrashed(boolean audio) {
        List<String> out = new ArrayList<>();
        try {
            Uri collection = audio
                ? android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                : android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
            String[] proj = {
                audio ? android.provider.MediaStore.Audio.Media.DISPLAY_NAME
                      : android.provider.MediaStore.Video.Media.DISPLAY_NAME,
                audio ? android.provider.MediaStore.Audio.Media.SIZE
                      : android.provider.MediaStore.Video.Media.SIZE,
                audio ? android.provider.MediaStore.Audio.Media._ID
                      : android.provider.MediaStore.Video.Media._ID};
            android.os.Bundle args = new android.os.Bundle();
            args.putInt(android.provider.MediaStore.QUERY_ARG_MATCH_TRASHED,
                android.provider.MediaStore.MATCH_ONLY);
            try (android.database.Cursor c = getContentResolver().query(
                    collection, proj, args, null)) {
                if (c != null) {
                    while (c.moveToNext()) {
                        Uri uri = android.content.ContentUris.withAppendedId(collection, c.getLong(2));
                        out.add((audio ? "a" : "v") + "\t" + c.getString(0)
                            + "\t" + c.getLong(1) + "\t" + uri.toString());
                    }
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private List<String[]> binRows(boolean audio) {
        List<String[]> rows = new ArrayList<>();
        String saved = getSharedPreferences("prefs", MODE_PRIVATE).getString("binFind", "");
        if (saved == null || saved.isEmpty()) return rows;
        for (String line : saved.split("\n")) {
            String[] p = line.split("\t");
            if (p.length == 4 && p[0].equals(audio ? "a" : "v")) {
                rows.add(new String[]{p[1], p[2], p[3]});
            }
        }
        return rows;
    }

    private void askRestore(List<String[]> group) {
        List<Uri> uris = new ArrayList<>();
        for (String[] r : group) uris.add(Uri.parse(r[2]));
        if (uris.isEmpty()) return;
        if (android.os.Build.VERSION.SDK_INT < 30) {
            AppState.status = "This Android version gives the app no road back into the bin - My Files' recycle bin can restore them.";
            return;
        }
        pendingRestore = uris;
        try {
            android.app.PendingIntent pi = android.provider.MediaStore.createTrashRequest(
                getContentResolver(), uris, false);
            startIntentSenderForResult(pi.getIntentSender(), REQ_RESTORE, null, 0, 0, 0);
        } catch (Exception e) {
            AppState.status = "Restore would not start: " + e.getMessage();
            pendingRestore = null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        if (requestCode == REQ_DELETE) {
            AppState.status = resultCode == RESULT_OK
                ? "Deleted " + (pendingDeleteName != null ? pendingDeleteName : "it") + "."
                : "Delete cancelled - it's still there.";
            boolean m = pendingDeleteMusic;
            pendingDeleteName = null;
            showShelfPopup(m);
            return;
        }
        if (requestCode != REQ_RESTORE) return;
        if (resultCode == RESULT_OK && pendingRestore != null) {
            // Drop the restored from the remembered find.
            java.util.Set<String> gone = new java.util.HashSet<>();
            for (Uri u : pendingRestore) gone.add(u.toString());
            String saved = getSharedPreferences("prefs", MODE_PRIVATE).getString("binFind", "");
            List<String> keep = new ArrayList<>();
            if (saved != null && !saved.isEmpty()) {
                for (String line : saved.split("\n")) {
                    String[] p = line.split("\t");
                    if (p.length == 4 && !gone.contains(p[3])) keep.add(line);
                }
            }
            getSharedPreferences("prefs", MODE_PRIVATE).edit()
                .putString("binFind", String.join("\n", keep)).apply();
            AppState.status = "Restored - they're back in their folders, and they'll show in the shelves.";
        } else {
            AppState.status = "Restore cancelled - they're still in the recycle bin.";
        }
        pendingRestore = null;
    }

    private class ShelfAdapter extends ArrayAdapter<String[]> {
        ShelfAdapter(List<String[]> data) { super(MainActivity.this, 0, data); }
        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            String[] e = getItem(position);
            Theme t = theme();
            if (e[0].startsWith("\u0001")) {
                TextView head = new TextView(MainActivity.this);
                head.setText(e[0].replace("\u0001", "").replace("\u0002", ""));
                head.setTextColor(t.a);
                head.setTextSize(16);
                head.setTypeface(null, Typeface.BOLD);
                head.setPadding(dp(4), dp(12), 0, dp(4));
                return head;
            }
            LinearLayout card = new LinearLayout(MainActivity.this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setPadding(dp(10), dp(10), dp(10), dp(10));
            card.setBackground(roundRect(t.card, dp(16)));
            card.setGravity(Gravity.CENTER_VERTICAL);
            TextView tile = new TextView(MainActivity.this);
            tile.setText(glyphFor(e[0]));
            tile.setTextColor(0xFFFFFFFF);
            tile.setTextSize(22);
            tile.setGravity(Gravity.CENTER);
            GradientDrawable tg = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{t.a, t.b});
            tg.setCornerRadius(dp(12));
            tile.setBackground(tg);
            card.addView(tile, new LinearLayout.LayoutParams(dp(62), dp(62)));
            LinearLayout texts = new LinearLayout(MainActivity.this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setPadding(dp(12), 0, 0, 0);
            TextView name = new TextView(MainActivity.this);
            name.setText(e[0]);
            name.setTextColor(t.text);
            name.setTextSize(15);
            name.setMaxLines(2);
            texts.addView(name);
            TextView meta = new TextView(MainActivity.this);
            meta.setText(metaFor(e[0], Long.parseLong(e[1])));
            meta.setTextColor(t.muted);
            meta.setTextSize(12.5f);
            meta.setPadding(0, dp(3), 0, 0);
            texts.addView(meta);
            card.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            return card;
        }
    }

    private String glyphFor(String name) {
        String n = name.toLowerCase();
        if (isAudioName(n)) return "\u266A";
        if (n.endsWith(".srt") || n.endsWith(".vtt")) return "Cc";
        return "\u25B6";
    }

    private String metaFor(String name, long size) {
        String n = name.toLowerCase();
        String type;
        if (n.endsWith(".srt") || n.endsWith(".vtt")) type = "Subtitle file";
        else {
            int d = n.lastIndexOf('.');
            type = d > 0 ? n.substring(d + 1).toUpperCase() : "File";
        }
        return type + " \u2022 " + humanSize(size);
    }

    private static String humanSize(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return (n / 1024) + " KB";
        if (n < 1024L * 1024 * 1024) return String.format("%.1f MB", n / 1048576.0);
        return String.format("%.2f GB", n / 1073741824.0);
    }

    /* ---------------- the Download pop-up ---------------- */

    private void showDownloadPopup() {
        Theme t = theme();
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(popupTitle("Download"));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.TOP);
        EditText urlBox = new EditText(this);
        urlBox.setHint("Paste a link...");
        urlBox.setSingleLine(false);
        urlBox.setMaxLines(3);
        urlBox.setTextSize(15);
        urlBox.setPadding(dp(16), dp(10), dp(12), dp(10));
        urlBox.setTextColor(t.text);
        urlBox.setHintTextColor(t.muted);
        urlBox.setBackground(roundRect(t.card, dp(24)));
        topRow.addView(urlBox, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2.1f));
        Button goBtn = new Button(this);
        goBtn.setText(AppState.running ? "Add to Queue" : "Download");
        goBtn.setTextSize(15.5f);
        GradientDrawable btn = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{t.a, t.b});
        btn.setCornerRadius(dp(24));
        goBtn.setBackground(btn);
        goBtn.setTextColor(0xFFFFFFFF);
        LinearLayout.LayoutParams dblp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        dblp.setMargins(dp(10), 0, 0, 0);
        topRow.addView(goBtn, dblp);
        body.addView(topRow);

        LinearLayout mp3Row = new LinearLayout(this);
        mp3Row.setOrientation(LinearLayout.HORIZONTAL);
        mp3Row.setPadding(0, dp(10), 0, 0);
        Button signInBtn = new Button(this);
        boolean signedIn = Engine.hasYtCookies()
            || getSharedPreferences("prefs", MODE_PRIVATE).getString("yt_cookies", "").contains("SAPISID");
        signInBtn.setText(signedIn ? "YouTube: signed in" : "YouTube sign-in");
        signInBtn.setTextSize(13.5f);
        signInBtn.setTextColor(t.text);
        signInBtn.setBackground(roundRect(t.card, dp(20)));
        signInBtn.setOnClickListener(v -> showYouTubeSignIn(signInBtn));
        mp3Row.addView(signInBtn);
        View spacer = new View(this);
        mp3Row.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        LinearLayout mp3Pill = new LinearLayout(this);
        mp3Pill.setOrientation(LinearLayout.HORIZONTAL);
        mp3Pill.setGravity(Gravity.CENTER_VERTICAL);
        mp3Pill.setPadding(dp(14), dp(3), dp(8), dp(3));
        mp3Pill.setBackground(roundRect(t.card, dp(20)));
        TextView mp3Label = new TextView(this);
        mp3Label.setText("MP3 only");
        mp3Label.setTextSize(13.5f);
        mp3Label.setTextColor(t.text);
        mp3Pill.addView(mp3Label);
        Switch mp3Switch = new Switch(this);
        boolean mp3Saved = getSharedPreferences("prefs", MODE_PRIVATE).getBoolean("mp3", false);
        mp3Switch.setChecked(mp3Saved);
        AppState.mp3Only = mp3Saved;
        mp3Switch.setThumbTintList(ColorStateList.valueOf(0xFFFFFFFF));
        mp3Switch.setTrackTintList(ColorStateList.valueOf(t.a));
        mp3Switch.setOnCheckedChangeListener((b, checked) -> {
            AppState.mp3Only = checked;
            getSharedPreferences("prefs", MODE_PRIVATE).edit().putBoolean("mp3", checked).apply();
        });
        mp3Pill.addView(mp3Switch);
        mp3Row.addView(mp3Pill);
        body.addView(mp3Row);

        TextView dStatus = new TextView(this);
        dStatus.setPadding(0, dp(8), 0, dp(2));
        dStatus.setTextSize(13.5f);
        dStatus.setTextColor(t.muted);
        body.addView(dStatus);

        TextView wHead = new TextView(this);
        wHead.setText("Waiting");
        wHead.setTextColor(t.text);
        wHead.setTextSize(17);
        wHead.setTypeface(null, Typeface.BOLD);
        wHead.setPadding(0, dp(12), 0, dp(8));
        body.addView(wHead);

        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout waitingRow = new LinearLayout(this);
        waitingRow.setOrientation(LinearLayout.HORIZONTAL);
        scroll.addView(waitingRow);
        body.addView(scroll);

        Dialog d = makePopup(body);
        final boolean[] open = {true};
        final String[] lastShown = {null};
        final Runnable[] tick = new Runnable[1];
        tick[0] = () -> {
            if (!open[0]) return;
            dStatus.setText(AppState.status);
            goBtn.setText(AppState.running ? "Add to Queue" : "Download");
            java.util.List<String> snap = Queue.snapshot();
            String joined = String.join("\n", snap);
            if (!joined.equals(lastShown[0])) {
                lastShown[0] = joined;
                rebuildWaiting(waitingRow, snap);
            }
            handler.postDelayed(tick[0], 700);
        };
        goBtn.setOnClickListener(v -> startDownload(urlBox));
        d.setOnDismissListener(x -> open[0] = false);
        d.show();
        tick[0].run();
    }

    // Sign-in door: YouTube sometimes flags the phone and demands
    // sign-in to prove it is not a bot. Signing in here (a throwaway
    // account is plenty) hands the downloader cookies that clear it.
    private void showYouTubeSignIn(Button signInBtn) {
        Theme t = theme();
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(popupTitle("YouTube sign-in"));
        TextView note = new TextView(this);
        note.setText("Sign in once and the downloader carries the proof. A throwaway account works fine - it never posts anything.");
        note.setTextColor(t.muted);
        note.setTextSize(13.5f);
        note.setPadding(0, 0, 0, dp(8));
        body.addView(note);
        WebView web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(460)));
        Dialog d = makePopup(body);
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                String cookies = CookieManager.getInstance().getCookie("https://www.youtube.com");
                if (cookies != null && cookies.contains("SAPISID")) {
                    getSharedPreferences("prefs", MODE_PRIVATE).edit()
                        .putString("yt_cookies", cookies).apply();
                    Engine.setYtCookies(cookies);
                    signInBtn.setText("YouTube: signed in");
                    AppState.status = "YouTube sign-in saved - retry the download.";
                    d.dismiss();
                }
            }
        });
        body.addView(web);
        d.show();
        web.loadUrl("https://www.youtube.com/signin");
    }

    private void startDownload(EditText urlBox) {
        String text = urlBox.getText().toString().trim();
        if (text.isEmpty()) {
            AppState.status = "Paste a link first.";
            return;
        }
        java.util.List<String> urls = new java.util.ArrayList<>();
        for (String tok : text.split("\\s+")) {
            String u = tok.trim().replaceAll("[,;]+$", "");
            if (u.isEmpty() || !u.contains(".")) continue;
            if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://" + u;
            urls.add(u);
        }
        if (urls.isEmpty()) {
            AppState.status = "No links found in what you pasted.";
            return;
        }
        boolean startService;
        int accepted;
        synchronized (Queue.LOCK) {
            int waiting = Queue.remaining();
            int room = (AppState.running ? 12 : 13) - waiting;
            if (room <= 0) {
                AppState.status = "Queue is full - 12 already waiting. That link stays in the box.";
                return;
            }
            accepted = Math.min(room, urls.size());
            Queue.addAllLocked(urls.subList(0, accepted));
            startService = !AppState.running;
            if (startService) AppState.running = true;
        }
        if (accepted == urls.size()) urlBox.setText("");
        AppState.status = AppState.running && Queue.total > accepted
            ? "Added to the queue - " + Queue.remaining() + " waiting"
            : "Queued " + accepted + " video" + (accepted > 1 ? "s" : "")
                + (accepted < urls.size() ? " - queue full at 12 waiting, " + (urls.size() - accepted) + " didn't fit" : "");
        AppState.percent = -1;
        if (startService) {
            android.content.Intent i = new android.content.Intent(this, DownloadService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        }
    }

    private void rebuildWaiting(LinearLayout waitingRow, List<String> snap) {
        waitingRow.removeAllViews();
        Theme t = theme();
        if (snap.isEmpty()) {
            TextView none = new TextView(this);
            none.setText("(nothing waiting)");
            none.setTextColor(t.muted);
            none.setTextSize(14);
            none.setPadding(dp(2), dp(6), 0, dp(6));
            waitingRow.addView(none);
            return;
        }
        for (int i = 0; i < snap.size(); i++) {
            String url = snap.get(i);
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(8), dp(8), dp(8), dp(8));
            card.setBackground(roundRect(t.card, dp(14)));
            TextView tile = new TextView(this);
            tile.setText("\u25B6");
            tile.setTextColor(0xFFFFFFFF);
            tile.setTextSize(20);
            tile.setGravity(Gravity.CENTER);
            GradientDrawable tg = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{t.a, t.b});
            tg.setCornerRadius(dp(10));
            tile.setBackground(tg);
            card.addView(tile, new LinearLayout.LayoutParams(dp(96), dp(58)));
            TextView label = new TextView(this);
            label.setText(shortLink(url));
            label.setTextColor(t.text);
            label.setTextSize(11.5f);
            label.setMaxLines(2);
            label.setPadding(0, dp(6), 0, 0);
            card.addView(label, new LinearLayout.LayoutParams(dp(96), LinearLayout.LayoutParams.WRAP_CONTENT));
            TextView sub = new TextView(this);
            sub.setText("\u2193 Queued");
            sub.setTextColor(t.a);
            sub.setTextSize(11.5f);
            sub.setPadding(0, dp(2), 0, 0);
            card.addView(sub);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) clp.setMargins(dp(9), 0, 0, 0);
            waitingRow.addView(card, clp);
        }
    }

    private String shortLink(String url) {
        String s = url.replaceFirst("^https?://", "");
        if (s.length() > 34) s = s.substring(0, 34) + "...";
        return s;
    }
}
