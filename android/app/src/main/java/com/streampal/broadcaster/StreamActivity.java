package com.streampal.broadcaster;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.pedro.common.ConnectChecker;
import com.pedro.library.rtmp.RtmpCamera2;
import com.pedro.library.util.BitrateAdapter;
import com.pedro.library.view.OpenGlView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Timer;
import java.util.TimerTask;

public class StreamActivity extends AppCompatActivity
        implements ConnectChecker, SurfaceHolder.Callback {

    private RtmpCamera2 rtmpCamera;
    private static final boolean BG_TEST = true;
    private BackgroundMaskFilterRender bgFilterRef;
    private int bgMode = 0;
    private volatile boolean needBgReapply = false;
    private View overlayView;
    private boolean swallowTouch = false;
    private final Runnable hideControlsRunnable = this::hideControls;
    private volatile boolean userStopped = false;
    private volatile boolean everConnected = false;
    private volatile boolean reconnecting = false;
    private String      rtmpUrl;
    private int         width, height, fps, maxBitrate;
    private boolean     muted  = false;
    private boolean     isLive = false;
    private boolean     isRecording = false;
    private Uri         recordUri;
    private ParcelFileDescriptor recordPfd;

    private BitrateAdapter bitrateAdapter;

    private Timer   statsTimer;
    private Handler mainHandler;
    private BroadcastReceiver controlReceiver;

    private static final int PERM_REQUEST = 100;
    private OpenGlView openGlView;

    private TextView bitrateLabel;
    private Button   muteBtn;
    private Button   recordBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        mainHandler = new Handler(Looper.getMainLooper());

        Intent i = getIntent();
        rtmpUrl    = i.getStringExtra("url");
        width      = i.getIntExtra("width",   1280);
        height     = i.getIntExtra("height",  720);
        fps        = i.getIntExtra("fps",     30);
        maxBitrate = i.getIntExtra("bitrate", 1500 * 1024);

        if (hasPermissions()) {
            initCameraView();
        } else {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO},
                    PERM_REQUEST);
        }
    }

    private boolean hasPermissions() {
        boolean camOk   = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)       == PackageManager.PERMISSION_GRANTED;
        boolean audioOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        return camOk && audioOk;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == PERM_REQUEST) {
            if (hasPermissions()) {
                initCameraView();
            } else {
                sendEvent(RtmpPlugin.ACTION_FAILED, "Camera and microphone permissions required");
                finish();
            }
        }
    }

    private void initCameraView() {
        // Adaptive bitrate: starts at maxBitrate ceiling, steps down under
        // congestion / low real throughput, steps back up as conditions allow.
        bitrateAdapter = new BitrateAdapter(bitrate -> {
            if (rtmpCamera != null) rtmpCamera.setVideoBitrateOnFly(bitrate);
        });
        bitrateAdapter.setMaxBitrate(maxBitrate);

        FrameLayout root = new FrameLayout(this);

        openGlView = new OpenGlView(this);
        root.addView(openGlView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        root.addView(buildOverlay());

        setContentView(root);
        openGlView.getHolder().addCallback(this);

        rtmpCamera = new RtmpCamera2(openGlView, this);
        if (BG_TEST) {
            try {
                BackgroundMaskFilterRender bgFilter = new BackgroundMaskFilterRender();
                bgFilterRef = bgFilter;
                android.graphics.Bitmap startBg = null;
                String savedUri = getSharedPreferences("streampal_bg", MODE_PRIVATE).getString("uri", null);
                if (savedUri != null) {
                    try { startBg = BackgroundMaskFilterRender.loadFromUri(this, Uri.parse(savedUri), 1920); } catch (Exception ignored) { }
                }
                if (startBg == null) startBg = BackgroundMaskFilterRender.loadFromAssets(this, "test_background.jpg", 1920);
                bgFilter.setBackground(startBg);
                bgFilter.setMask(BackgroundMaskFilterRender.makeTestOvalMask());
                rtmpCamera.getGlInterface().setFilter(bgFilter);
            } catch (Exception e) {
                android.util.Log.e("BGTEST", "background filter failed", e);
            }
        }
        registerControlReceiver();
    }

    private View buildOverlay() {
        int pad = dp(12);

        bitrateLabel = new TextView(this);
        bitrateLabel.setText("— kbps");
        bitrateLabel.setTextColor(Color.WHITE);
        bitrateLabel.setTextSize(12);
        bitrateLabel.setPadding(dp(10), dp(6), dp(10), dp(6));
        bitrateLabel.setBackgroundColor(Color.parseColor("#88000000"));
        FrameLayout.LayoutParams bitrateParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        bitrateParams.gravity = Gravity.TOP | Gravity.END;
        bitrateParams.setMargins(0, dp(24), dp(16), 0);

        FrameLayout topRight = new FrameLayout(this);
        topRight.addView(bitrateLabel);
        topRight.setLayoutParams(bitrateParams);

        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER);
        bottomBar.setPadding(pad, pad, pad, dp(32));
        bottomBar.setBackgroundColor(Color.parseColor("#88000000"));

        Button stopBtn = makeButton("⬛ Stop", "#dc2626");
        stopBtn.setOnClickListener(v -> { stopStream(); finish(); });

        Button flipBtn = makeButton("🔄 Flip", "#374151");
        flipBtn.setOnClickListener(v -> { if (rtmpCamera != null) rtmpCamera.switchCamera(); });

        Button bgBtn = makeButton("BG: Off", "#374151");
        bgBtn.setOnClickListener(v -> {
            if (bgFilterRef == null) return;
            bgMode = (bgMode + 1) % 3;
            bgFilterRef.setMode(bgMode == 2 ? BackgroundMaskFilterRender.MODE_PIP : bgMode);
            bgBtn.setText(bgMode == 0 ? "BG: Off" : (bgMode == 1 ? "BG: Oval" : "BG: Inset"));
        });

        muteBtn = makeButton("🎤 Mute", "#374151");
        muteBtn.setOnClickListener(v -> {
            muted = !muted;
            if (rtmpCamera != null) {
                if (muted) rtmpCamera.disableAudio(); else rtmpCamera.enableAudio();
            }
            muteBtn.setText(muted ? "🔇 Muted" : "🎤 Mute");
        });

        recordBtn = makeButton("⏺️ Record", "#374151");
        recordBtn.setOnClickListener(v -> {
            if (isRecording) stopRecording(); else startRecording();
            recordBtn.setText(isRecording ? "⏺️ Stop Rec" : "⏺️ Record");
        });

        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        btnParams.setMargins(dp(4), 0, dp(4), 0);

        bottomBar.addView(flipBtn, btnParams);
        bottomBar.addView(bgBtn, btnParams);
        Button picBtn = makeButton("Pic", "#374151");
        picBtn.setOnClickListener(v -> pickBackground());
        bottomBar.addView(picBtn, btnParams);
        bottomBar.addView(muteBtn, btnParams);
        bottomBar.addView(recordBtn, btnParams);
        bottomBar.addView(stopBtn, btnParams);

        FrameLayout.LayoutParams bottomParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        bottomParams.gravity = Gravity.BOTTOM;
        bottomBar.setLayoutParams(bottomParams);

        FrameLayout overlay = new FrameLayout(this);
        overlay.addView(bottomBar);
        overlay.addView(topRight);
        overlayView = overlay;
        overlay.postDelayed(hideControlsRunnable, 5000);
        return overlay;
    }

    private void showControls() {
        if (overlayView == null) return;
        overlayView.removeCallbacks(hideControlsRunnable);
        overlayView.animate().cancel();
        overlayView.setVisibility(View.VISIBLE);
        overlayView.setAlpha(1f);
        overlayView.postDelayed(hideControlsRunnable, 5000);
    }

    private void hideControls() {
        if (overlayView == null) return;
        if (reconnecting) { overlayView.postDelayed(hideControlsRunnable, 2000); return; }
        overlayView.animate().alpha(0f).setDuration(700)
                .withEndAction(() -> overlayView.setVisibility(View.INVISIBLE));
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (overlayView != null) {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                boolean hidden = overlayView.getVisibility() != View.VISIBLE || overlayView.getAlpha() < 0.5f;
                swallowTouch = hidden;
                showControls();
                if (hidden) return true;
            } else if (swallowTouch) {
                return true;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    private static final int REQ_PICK_BG = 7411;

    private void pickBackground() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_PICK_BG);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_BG || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        getSharedPreferences("streampal_bg", MODE_PRIVATE).edit().putString("uri", uri.toString()).apply();
        try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) { }
        new Thread(() -> {
            android.graphics.Bitmap bmp = BackgroundMaskFilterRender.loadFromUri(this, uri, 1920);
            if (bmp != null && bgFilterRef != null) {
                bgFilterRef.setBackground(bmp);
                getSharedPreferences("streampal_bg", MODE_PRIVATE).edit().putString("uri", uri.toString()).apply();
            } else {
                runOnUiThread(() -> android.widget.Toast.makeText(this, "Could not load that picture", android.widget.Toast.LENGTH_SHORT).show());
            }
        }).start();
    }

    private Button makeButton(String label, String colorHex) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12);
        b.setAllCaps(false);
        b.setBackgroundColor(Color.parseColor(colorHex));
        return b;
    }

    private int dp(int value) {
        float density = getResources().getDisplayMetrics().density;
        return Math.round(value * density);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (rtmpCamera != null) {
            rtmpCamera.setZoom(event);
        }
        return true;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopStream();
        if (controlReceiver != null) unregisterReceiver(controlReceiver);
        if (statsTimer != null) statsTimer.cancel();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        startPreviewAndStream();
    }

    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {}
    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        needBgReapply = true;
        if (rtmpCamera.isStreaming()) rtmpCamera.stopStream();
        if (rtmpCamera.isOnPreview()) rtmpCamera.stopPreview();
    }

    private void reapplyBackgroundFilter() {
        if (!BG_TEST || rtmpCamera == null) return;
        try {
            BackgroundMaskFilterRender f = new BackgroundMaskFilterRender();
            android.graphics.Bitmap bg = null;
            String savedUri = getSharedPreferences("streampal_bg", MODE_PRIVATE).getString("uri", null);
            if (savedUri != null) {
                try { bg = BackgroundMaskFilterRender.loadFromUri(this, Uri.parse(savedUri), 1920); } catch (Exception ignored) { }
            }
            if (bg == null) bg = BackgroundMaskFilterRender.loadFromAssets(this, "test_background.jpg", 1920);
            f.setBackground(bg);
            f.setMask(BackgroundMaskFilterRender.makeTestOvalMask());
            f.setMode(bgMode == 2 ? BackgroundMaskFilterRender.MODE_PIP : bgMode);
            bgFilterRef = f;
            rtmpCamera.getGlInterface().setFilter(f);
        } catch (Exception e) {
            android.util.Log.e("BGTEST", "background filter re-apply failed", e);
        }
    }

    private void startPreviewAndStream() {
        if (needBgReapply) { needBgReapply = false; reapplyBackgroundFilter(); }
        try {
            if (!rtmpCamera.isOnPreview()) {
                rtmpCamera.startPreview(width, height);
            }
            if (rtmpCamera.prepareAudio() && rtmpCamera.prepareVideo(width, height, fps, maxBitrate, 0)) {
                userStopped = false;
                if (!everConnected) rtmpCamera.getStreamClient().setReTries(3);
                rtmpCamera.startStream(rtmpUrl);
                isLive = true;
                startStatsTimer();
            } else {
                sendEvent(RtmpPlugin.ACTION_FAILED, "Prepare failed");
            }
        } catch (Exception e) {
            sendEvent(RtmpPlugin.ACTION_FAILED, e.getMessage());
        }
    }

    private void startRecording() {
        if (isRecording || rtmpCamera == null) return;
        try {
            String filename = "StreamPal_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, filename);
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/StreamPal");
            values.put(MediaStore.Video.Media.IS_PENDING, 1);

            recordUri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
            if (recordUri == null) {
                sendEvent(RtmpPlugin.ACTION_FAILED, "Could not create recording file");
                return;
            }
            recordPfd = getContentResolver().openFileDescriptor(recordUri, "rw");
            if (recordPfd == null) {
                sendEvent(RtmpPlugin.ACTION_FAILED, "Could not open recording file");
                return;
            }
            rtmpCamera.startRecord(recordPfd.getFileDescriptor());
            isRecording = true;
            sendRecordEvent(true);
        } catch (Exception e) {
            isRecording = false;
            sendEvent(RtmpPlugin.ACTION_FAILED, "Recording failed: " + e.getMessage());
        }
    }

    private void stopRecording() {
        if (!isRecording) return;
        try {
            rtmpCamera.stopRecord();
        } catch (Exception ignored) {}

        isRecording = false;

        if (recordUri != null) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.IS_PENDING, 0);
            getContentResolver().update(recordUri, values, null, null);
            recordUri = null;
        }
        if (recordPfd != null) {
            try { recordPfd.close(); } catch (Exception ignored) {}
            recordPfd = null;
        }
        sendRecordEvent(false);
    }

    private void sendRecordEvent(boolean recording) {
        Intent intent = new Intent(RtmpPlugin.ACTION_RECORD_STATE);
        intent.putExtra("recording", recording);
        sendBroadcast(intent);
    }

    private void stopStream() {
        userStopped = true;
        isLive = false;
        stopRecording();
        if (statsTimer != null) { statsTimer.cancel(); statsTimer = null; }
        if (rtmpCamera != null) {
            if (rtmpCamera.isStreaming()) rtmpCamera.stopStream();
            if (rtmpCamera.isOnPreview()) rtmpCamera.stopPreview();
        }
    }

    @Override public void onConnectionStarted(String url) {}
    @Override public void onConnectionSuccess() {
        everConnected = true;
        reconnecting = false;
        if (rtmpCamera != null) rtmpCamera.getStreamClient().setReTries(1000000);
        sendEvent(RtmpPlugin.ACTION_CONNECTED, null);
    }
    @Override public void onConnectionFailed(String reason) {
        if (!userStopped && rtmpCamera != null && rtmpCamera.getStreamClient().reTry(3000, reason)) {
            reconnecting = true; mainHandler.post(this::showControls);
            return;
        }
        reconnecting = false;
        sendEvent(RtmpPlugin.ACTION_FAILED, reason);
        mainHandler.post(this::finish);
    }
    @Override public void onDisconnect() {
        if (!userStopped) return; // stopped by minimizing, not by the user
        sendEvent(RtmpPlugin.ACTION_DISCONNECTED, null);
        mainHandler.post(this::finish);
    }
    @Override public void onAuthError() { sendEvent(RtmpPlugin.ACTION_FAILED, "Auth error"); }
    @Override public void onAuthSuccess() {}
    @Override
    public void onNewBitrate(long bitrate) {
        if (rtmpCamera != null && bitrateAdapter != null) {
            bitrateAdapter.adaptBitrate(bitrate, rtmpCamera.getStreamClient().hasCongestion());
        }
    }

    private void startStatsTimer() {
        statsTimer = new Timer();
        statsTimer.scheduleAtFixedRate(new TimerTask() {
            @Override
            public void run() {
                if (!isLive) return;
                final long currentBitrate = rtmpCamera.getBitrate();
                mainHandler.post(() -> {
                    if (bitrateLabel != null) {
                        bitrateLabel.setText(reconnecting ? "Reconnecting..." : Math.round(currentBitrate / 1024f) + " kbps");
                    }
                });
                Intent intent = new Intent(RtmpPlugin.ACTION_STATS);
                intent.putExtra("bitrate", currentBitrate);
                intent.putExtra("fps",     fps);
                intent.putExtra("dropped", 0);
                sendBroadcast(intent);
            }
        }, 2000, 2000);
    }

    private void registerControlReceiver() {
        controlReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                String action = intent.getAction();
                if (RtmpPlugin.ACTION_STOP.equals(action)) {
                    stopStream(); finish();
                } else if (RtmpPlugin.ACTION_FLIP.equals(action)) {
                    rtmpCamera.switchCamera();
                } else if (RtmpPlugin.ACTION_MUTE.equals(action)) {
                    muted = !muted;
                    if (muted) rtmpCamera.disableAudio();
                    else       rtmpCamera.enableAudio();
                } else if (RtmpPlugin.ACTION_TOGGLE_RECORD.equals(action)) {
                    if (isRecording) stopRecording();
                    else             startRecording();
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(RtmpPlugin.ACTION_STOP);
        filter.addAction(RtmpPlugin.ACTION_FLIP);
        filter.addAction(RtmpPlugin.ACTION_MUTE);
        filter.addAction(RtmpPlugin.ACTION_TOGGLE_RECORD);
        registerReceiver(controlReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
    }

    private void sendEvent(String action, String reason) {
        Intent intent = new Intent(action);
        if (reason != null) intent.putExtra("reason", reason);
        sendBroadcast(intent);
    }
}
