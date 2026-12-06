package com.xmarthost.blocker;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;

import java.nio.ByteBuffer;

/**
 * Screen capture for Android 9 and 10, where accessibility services cannot take screenshots.
 * Mirrors the screen into a tiny virtual display (the system does the downscaling) and keeps the
 * latest greyscale grid for ShortsBlockerService. Needs a one-time user consent
 * (ProjectionActivity); on Android 9 the dialog offers "Don't show again".
 */
public class CaptureService extends Service {

    static final String EXTRA_RESULT_CODE = "code";
    static final String EXTRA_DATA = "data";
    private static final int NOTIF_ID = 2;
    private static final String CHANNEL = "capture";
    private static final int OVERSAMPLE = 4;

    private static volatile CaptureService running;

    private HandlerThread thread;
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private int gw, gh;
    private int[] lastGrid;

    public static boolean isRunning() {
        return running != null && running.projection != null;
    }

    /** Latest grid of the screen, or null. Same grid again when the screen did not change. */
    public static int[] grab(int gridW, int gridH) {
        CaptureService s = running;
        return s == null ? null : s.grabGrid(gridW, gridH);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startInForeground();
        if (intent == null || projection != null) return START_NOT_STICKY;
        int code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        if (code != Activity.RESULT_OK || data == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            projection = mpm.getMediaProjection(code, data);
            if (projection == null) {
                stopSelf();
                return START_NOT_STICKY;
            }
            thread = new HandlerThread("xmart-capture");
            thread.start();
            Handler h = new Handler(thread.getLooper());
            projection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    DiagLog.log(CaptureService.this, "capture: stopped by the system");
                    stopSelf();
                }
            }, h);
            running = this;
            DiagLog.log(this, "capture: screen capture started");
        } catch (Throwable t) {
            DiagLog.log(this, "capture: could not start: " + t);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private synchronized int[] grabGrid(int gridW, int gridH) {
        if (projection == null) return null;
        if (reader == null || gw != gridW || gh != gridH) openDisplay(gridW, gridH);
        Image img = reader.acquireLatestImage();
        if (img == null) return lastGrid; // nothing changed on screen since the last frame
        try {
            int rw = gw * OVERSAMPLE;
            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int rowStride = plane.getRowStride();
            int px = plane.getPixelStride();
            int[] out = new int[gw * gh];
            for (int gy = 0; gy < gh; gy++) {
                for (int gx = 0; gx < gw; gx++) {
                    int sum = 0;
                    for (int dy = 0; dy < OVERSAMPLE; dy++) {
                        int row = (gy * OVERSAMPLE + dy) * rowStride;
                        for (int dx = 0; dx < OVERSAMPLE; dx++) {
                            int o = row + (gx * OVERSAMPLE + dx) * px;
                            if (o + 2 >= buf.limit() || gx * OVERSAMPLE + dx >= rw) continue;
                            int r = buf.get(o) & 0xff, g = buf.get(o + 1) & 0xff, b = buf.get(o + 2) & 0xff;
                            sum += (r * 299 + g * 587 + b * 114) / 1000;
                        }
                    }
                    out[gy * gw + gx] = sum / (OVERSAMPLE * OVERSAMPLE);
                }
            }
            lastGrid = out;
            return out;
        } finally {
            img.close();
        }
    }

    private void openDisplay(int gridW, int gridH) {
        closeDisplay();
        gw = gridW;
        gh = gridH;
        int w = gw * OVERSAMPLE, h = gh * OVERSAMPLE;
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
        display = projection.createVirtualDisplay("xmart-guard", w, h, 80,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, null);
        lastGrid = null;
    }

    private void closeDisplay() {
        if (display != null) display.release();
        if (reader != null) reader.close();
        display = null;
        reader = null;
    }

    private void startInForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Screen guard",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_shield_ok)
                .setContentTitle("XMart Blocker screen guard is on")
                .setContentText("Watching YouTube for Shorts on this TV")
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    @Override
    public void onDestroy() {
        if (running == this) running = null;
        synchronized (this) {
            closeDisplay();
            if (projection != null) {
                try {
                    projection.stop();
                } catch (Throwable ignored) {
                }
                projection = null;
            }
        }
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }

    /** Asks for capture consent (shows nothing if the user ticked "Don't show again"). */
    static void request(Context c) {
        Intent i = new Intent(c, ProjectionActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            c.startActivity(i);
        } catch (Throwable t) {
            DiagLog.log(c, "capture: cannot ask for permission: " + t);
        }
    }
}
