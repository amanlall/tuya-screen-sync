package com.lightcamera.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;

/**
 * Keeps the bulb following the camera, this phone's screen or the music while
 * the app is in the background or the phone is locked. Android only allows
 * that from a "foreground service", which must show a notification.
 */
public class SyncService extends Service {
    static final String ACTION_START = "com.lightcamera.app.START";
    static final String ACTION_STOP = "com.lightcamera.app.STOP";
    static final String MODE_CAMERA = "camera", MODE_SCREEN = "screen", MODE_MUSIC = "music";
    static final String EXTRA_MODE = "mode", EXTRA_RESULT = "result", EXTRA_DATA = "data";

    private static final String CHANNEL = "sync";
    private static final int NOTIFICATION = 1;
    // Seconds between pictures looked at: normally, with battery saver on,
    // and once nothing has changed for STILL_AFTER seconds.
    private static final double PACE = 0.1, SAVER_PACE = 0.25, STILL_PACE = 0.4, STILL_AFTER = 5;
    // How much a 4x4-grid fingerprint must change (0-255) to count as a new scene.
    private static final int CHANGED = 10;

    /** The app's page, while it is on screen. */
    interface Listener {
        void status(String json);

        void preview(String jpegDataUrl);
    }

    static volatile Listener listener;
    private static volatile SyncService running;
    private static volatile Settings settings = new Settings(new JSONObject());
    private static volatile String lastProblem = "";

    /** What the page chose: the bulb, the box on the camera picture, the calibration. */
    static final class Settings {
        final String ip, name, restore;
        final boolean whiteOnly, saver;
        final double[] box;
        final Core.Calibration calibration;
        final JSONObject json;

        Settings(JSONObject j) {
            json = j;
            ip = j.isNull("ip") ? null : j.optString("ip");
            name = j.optString("name", "");
            JSONObject was = j.optJSONObject("restore");
            restore = was == null ? null : was.toString();
            whiteOnly = j.optBoolean("whiteOnly");
            saver = j.optBoolean("saver");
            JSONObject b = j.optJSONObject("box");
            double x = 0.2, y = 0.2, w = 0.6, h = 0.6;
            if (b != null) {
                x = b.optDouble("x", x);
                y = b.optDouble("y", y);
                w = b.optDouble("w", w);
                h = b.optDouble("h", h);
            }
            x = Math.max(0, Math.min(0.95, x));
            y = Math.max(0, Math.min(0.95, y));
            box = new double[] {x, y, Math.max(0.05, Math.min(1 - x, w)), Math.max(0.05, Math.min(1 - y, h))};
            calibration = calibration(j.optJSONObject("calibration"));
        }

        private static Core.Calibration calibration(JSONObject c) {
            try {
                JSONArray black = c.getJSONArray("black"), matrix = c.getJSONArray("matrix");
                double[] b = new double[3];
                double[][] m = new double[3][3];
                for (int i = 0; i < 3; i++) {
                    b[i] = black.getDouble(i);
                    for (int k = 0; k < 3; k++) m[i][k] = matrix.getJSONArray(i).getDouble(k);
                }
                return new Core.Calibration(b, m);
            } catch (Exception e) {
                return new Core.Calibration(null, null);
            }
        }
    }

    /* ------------------------------------------------- called by the page */

    static void configure(String json) {
        try {
            settings = new Settings(new JSONObject(json));
        } catch (Exception ignored) {
            // A broken message from the page changes nothing.
        }
    }

    static String status() {
        SyncService s = running;
        return s != null ? s.statusJson() : idleStatus();
    }

    /** The camera's view of the box, before calibration: 64x36 RGB bytes in base64, or "". */
    static String thumb() {
        SyncService s = running;
        int[] t = s == null ? null : s.lastThumb;
        if (t == null) return "";
        byte[] bytes = new byte[t.length];
        for (int i = 0; i < t.length; i++) bytes[i] = (byte) t[i];
        return Base64.encodeToString(bytes, Base64.NO_WRAP);
    }

    /** Pause sending and darken the bulb (true), or carry on (false). */
    static void calibrating(boolean on) {
        SyncService s = running;
        if (s == null) return;
        synchronized (s.sync) {
            if (on) s.sync.startCalibration(600);
            else s.sync.endCalibration();
        }
    }

    /** Send nothing for a while, e.g. while the bulb blinks; 0 to carry on. */
    static void hold(double seconds) {
        SyncService s = running;
        if (s == null) return;
        synchronized (s.sync) {
            s.sync.hold(seconds);
        }
    }

    /**
     * With white on the screen: let the camera settle, darken it if white is
     * blown out, then freeze exposure and white balance. Blocks for a few
     * seconds; call it off the main thread. "locked", "unlockable" or "none".
     */
    static String lockOnWhite() {
        SyncService s = running;
        if (s == null || s.camera == null) return "none";
        final CameraFeed camera = s.camera;
        s.handler.post(camera::resetExposure);
        pause(1500);
        for (int i = 0; i < 12 && brightest(s.lastThumb) > 235; i++) {
            final boolean[] went = new boolean[1];
            post(s, () -> went[0] = camera.darker());
            if (!went[0]) break;
            pause(500);
        }
        final boolean[] locked = new boolean[1];
        post(s, () -> locked[0] = camera.setLocked(true));
        pause(500);
        return locked[0] ? "locked" : "unlockable";
    }

    static void unlockCamera() {
        SyncService s = running;
        if (s != null && s.camera != null) s.handler.post(s.camera::resetExposure);
    }

    /** Run on the service's thread and wait for it (up to a second). */
    private static void post(SyncService s, Runnable job) {
        final Object done = new Object();
        final boolean[] finished = new boolean[1];
        s.handler.post(() -> {
            job.run();
            synchronized (done) {
                finished[0] = true;
                done.notifyAll();
            }
        });
        synchronized (done) {
            long end = SystemClock.uptimeMillis() + 1000;
            while (!finished[0] && SystemClock.uptimeMillis() < end) {
                try {
                    done.wait(Math.max(1, end - SystemClock.uptimeMillis()));
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static double brightest(int[] thumb) {
        if (thumb == null) return 0;
        double[] totals = new double[3];
        for (int i = 0; i < thumb.length; i++) totals[i % 3] += thumb[i];
        return Math.max(totals[0], Math.max(totals[1], totals[2])) / (thumb.length / 3.0);
    }

    private static String idleStatus() {
        try {
            JSONObject j = new JSONObject();
            j.put("running", false);
            j.put("problem", lastProblem);
            return j.toString();
        } catch (Exception e) {
            return "{\"running\":false}";
        }
    }

    /* ---------------------------------------------------------- the work */

    private HandlerThread thread;
    private Handler handler;
    private final Core.Sync sync = new Core.Sync(this::sendToBulb, () -> settings.ip != null,
            0.5, () -> SystemClock.elapsedRealtime() / 1000.0);
    private Settings applied;

    private String mode;
    private volatile CameraFeed camera;
    private volatile ScreenFeed screen;
    private Thread microphone;
    private volatile boolean listening;
    private final Music music = new Music();

    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    private volatile int[] lastThumb;
    private int[] reference;
    private double changedAt, lastLooked = -1, lastPreview, statusFrom;
    private int looked;
    private boolean still, hot;
    private int[] shown;
    private String rate = "";

    @Override
    public void onCreate() {
        super.onCreate();
        thread = new HandlerThread("light-camera");
        thread.start();
        handler = new Handler(thread.getLooper());

        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        // Keeps the processor awake with the screen off. Light: the screen stays off.
        wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LightCamera:sync");
        wake.setReferenceCounted(false);
        // Without this, Wi-Fi naps with the screen off and colours arrive late.
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "LightCamera:sync");
        wifi.setReferenceCounted(false);

        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "Light sync",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Shown while the bulb follows the camera, screen or music.");
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            // Also when Android restarts a killed service: it cannot pick the camera back up.
            stopAll(true, "");
            return START_NOT_STICKY;
        }
        String wanted = intent.getStringExtra(EXTRA_MODE);
        if (!MODE_CAMERA.equals(wanted) && !MODE_SCREEN.equals(wanted) && !MODE_MUSIC.equals(wanted)) {
            return START_NOT_STICKY;
        }
        // Must come first: Android stops apps that start a service and then do not show it.
        try {
            goForeground(wanted);
        } catch (RuntimeException e) {
            lastProblem = "Android did not allow running in the background: " + e.getMessage();
            stopSelf();
            return START_NOT_STICKY;
        }
        running = this;
        lastProblem = "";
        wake.acquire();
        wifi.acquire();

        MediaProjection projection = null;
        if (MODE_SCREEN.equals(wanted)) {
            MediaProjectionManager projections =
                    (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            Intent data = intent.getParcelableExtra(EXTRA_DATA);
            try {
                projection = data == null ? null
                        : projections.getMediaProjection(intent.getIntExtra(EXTRA_RESULT, 0), data);
            } catch (RuntimeException e) {
                projection = null;
            }
            if (projection == null) {
                stopAll(false, "Screen sharing was not allowed.");
                return START_NOT_STICKY;
            }
        }
        final MediaProjection granted = projection;
        handler.post(() -> begin(wanted, granted));
        return START_NOT_STICKY;
    }

    private void goForeground(String wanted) {
        Notification note = notification(wanted);
        if (Build.VERSION.SDK_INT >= 30) {
            int type = MODE_CAMERA.equals(wanted) ? ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                    : MODE_MUSIC.equals(wanted) ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    : ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            startForeground(NOTIFICATION, note, type);
        } else if (Build.VERSION.SDK_INT >= 29 && MODE_SCREEN.equals(wanted)) {
            startForeground(NOTIFICATION, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION, note);
        }
    }

    private Notification notification(String wanted) {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openApp = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, SyncService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String what = MODE_CAMERA.equals(wanted) ? "Following the camera"
                : MODE_SCREEN.equals(wanted) ? "Following this phone's screen" : "Following the music";
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(what)
                .setContentText("Works with the phone locked. Stop gives the bulb back.")
                .setContentIntent(openApp)
                .setOngoing(true)
                .setShowWhen(false)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build());
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }

    /** On the work thread: swap whatever is running for the new mode. */
    private void begin(String wanted, MediaProjection projection) {
        endFeeds();
        mode = wanted;
        still = false;
        reference = null;
        lastThumb = null;
        shown = null;
        changedAt = now();
        statusFrom = now();
        looked = 0;
        synchronized (sync) {
            sync.reset();
        }
        try {
            if (MODE_CAMERA.equals(wanted)) {
                camera = new CameraFeed(this, handler, feed);
                camera.start();
            } else if (MODE_SCREEN.equals(wanted)) {
                screen = new ScreenFeed(this, handler, projection, feed);
                screen.start();
            } else {
                listen();
            }
        } catch (Exception e) {
            stopAll(true, "Could not start: " + e.getMessage());
            return;
        }
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    private final CameraFeed.Frames feed = new CameraFeed.Frames() {
        @Override
        public void picture(Pictures.Source upright) {
            looked(upright);
        }

        @Override
        public void problem(String text) {
            stopAll(true, text);
        }
    };

    private void looked(Pictures.Source picture) {
        double now = now();
        boolean isCamera = camera != null;
        if (isCamera && listener != null && now - lastPreview >= 0.2) {
            lastPreview = now;
            preview(picture);
        }
        if (now - lastLooked < pace()) return;
        lastLooked = now;
        double[] area = isCamera ? settings.box : Pictures.content(picture, 24);
        handle(Pictures.shrink(picture, area, Pictures.WIDTH, Pictures.HEIGHT), now);
    }

    private double pace() {
        if (still || hot) return STILL_PACE;
        return settings.saver ? SAVER_PACE : PACE;
    }

    private void handle(int[] thumb, double now) {
        Settings s = settings;
        synchronized (sync) {
            if (s != applied) {
                if (applied == null || !String.valueOf(s.ip).equals(String.valueOf(applied.ip))) sync.reset();
                sync.whiteOnly = s.whiteOnly;
                sync.calibration = s.calibration;
                applied = s;
            }
            lastThumb = thumb;
            int[] print = Pictures.fingerprint(thumb, Pictures.WIDTH, Pictures.HEIGHT);
            if (Pictures.change(print, reference) > CHANGED) {
                reference = print;
                changedAt = now;
            }
            boolean nowStill = now - changedAt > STILL_AFTER;
            if (nowStill != still) {
                still = nowStill;
                updateCameraPace();
            }
            int[] colour = sync.handle(thumb);
            if (colour != null) shown = colour;
        }
        looked++;
    }

    private void updateCameraPace() {
        if (camera != null) camera.setSlow(still || hot || settings.saver);
    }

    private void preview(Pictures.Source picture) {
        int w = picture.width(), h = picture.height();
        double scale = Math.min(1, 240.0 / Math.max(w, h));
        int pw = Math.max(1, (int) (w * scale)), ph = Math.max(1, (int) (h * scale));
        int[] pixels = new int[pw * ph];
        for (int y = 0; y < ph; y++) {
            int sy = Math.min(h - 1, (int) (y / scale));
            for (int x = 0; x < pw; x++) {
                pixels[y * pw + x] = 0xff000000 | picture.rgb(Math.min(w - 1, (int) (x / scale)), sy);
            }
        }
        Bitmap bitmap = Bitmap.createBitmap(pixels, pw, ph, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.JPEG, 60, jpeg);
        bitmap.recycle();
        Listener l = listener;
        if (l != null) l.preview("data:image/jpeg;base64," + Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP));
    }

    /** Music mode: about 32 ms of sound at a time, loudness only. */
    private void listen() {
        final int rate = 16000;
        int minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        final AudioRecord record;
        try {
            record = new AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(minimum, 8192));
        } catch (SecurityException e) {
            throw new IllegalStateException("microphone permission is missing.");
        }
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            record.release();
            throw new IllegalStateException("the microphone is busy or blocked.");
        }
        listening = true;
        microphone = new Thread(() -> {
            short[] block = new short[512];
            try {
                record.startRecording();
                while (listening) {
                    int n = record.read(block, 0, block.length);
                    if (n <= 0) {
                        if (n < 0) break;
                        continue;
                    }
                    double now = now();
                    int[] colour = music.feed(block, n, now);
                    synchronized (sync) {
                        Settings s = settings;
                        if (s != applied) {
                            if (applied == null || !String.valueOf(s.ip).equals(String.valueOf(applied.ip))) sync.reset();
                            sync.whiteOnly = s.whiteOnly;
                            applied = s;
                        }
                        sync.show(colour);
                        shown = colour;
                    }
                    looked++;
                }
            } catch (RuntimeException e) {
                handler.post(() -> stopAll(true, "The microphone stopped: " + e.getMessage()));
            } finally {
                try {
                    record.stop();
                } catch (RuntimeException ignored) {
                    // Never started.
                }
                record.release();
            }
        }, "light-camera-music");
        microphone.start();
    }

    /** Once a second: tell the page how it is going, and check the phone's temperature. */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            double now = now();
            double span = Math.max(0.001, now - statusFrom);
            rate = String.valueOf(Math.round(looked / span * 10) / 10.0);
            looked = 0;
            statusFrom = now;

            boolean nowHot = false;
            if (Build.VERSION.SDK_INT >= 29) {
                PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
                nowHot = power.getCurrentThermalStatus() >= PowerManager.THERMAL_STATUS_SEVERE;
            }
            if (nowHot != hot) {
                hot = nowHot;
                updateCameraPace();
            }
            if (camera != null) updateCameraPace();
            // A still screen sends no pictures; look at the last one again so
            // a lost UDP packet is still made up for.
            if (screen != null && lastThumb != null && now - lastLooked > 1.5) handle(lastThumb, now);

            Listener l = listener;
            if (l != null) l.status(statusJson());
            handler.postDelayed(this, 1000);
        }
    };

    private String statusJson() {
        try {
            JSONObject j = new JSONObject();
            j.put("running", mode != null);
            j.put("mode", mode == null ? "" : mode);
            j.put("rate", rate);
            j.put("still", still);
            j.put("hot", hot);
            j.put("problem", lastProblem);
            j.put("colour", shown == null ? "" : Core.hex(shown));
            j.put("off", sync.off);
            j.put("camera", camera == null ? "" : camera.description());
            j.put("beats", music.beats());
            j.put("settings", settings.json);
            return j.toString();
        } catch (Exception e) {
            return idleStatus();
        }
    }

    private void sendToBulb(String params) {
        String ip = settings.ip;
        if (ip != null) Wiz.send(ip, "{\"method\":\"setPilot\",\"params\":" + params + "}");
    }

    private void endFeeds() {
        if (camera != null) camera.stop();
        if (screen != null) screen.stop();
        listening = false;
        if (microphone != null) {
            try {
                microphone.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        camera = null;
        screen = null;
        microphone = null;
    }

    /** Stop everything; give the bulb back as it was before if asked. */
    private void stopAll(final boolean giveBack, final String problem) {
        lastProblem = problem == null ? "" : problem;
        handler.removeCallbacks(tick);
        handler.post(() -> {
            endFeeds();
            mode = null;
            Settings s = settings;
            if (giveBack && s.ip != null && s.restore != null) {
                // Waits for the bulb to confirm, up to about a second and a half.
                Wiz.request(s.ip, "{\"method\":\"setPilot\",\"params\":" + s.restore + "}", 500, 3);
            }
            if (wake.isHeld()) wake.release();
            if (wifi.isHeld()) wifi.release();
            running = null;
            Listener l = listener;
            if (l != null) l.status(idleStatus());
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
            else stopForeground(true);
            stopSelf();
        });
    }

    @Override
    public void onConfigurationChanged(Configuration changed) {
        super.onConfigurationChanged(changed);
        handler.post(() -> {
            if (screen != null) screen.turned();
        });
    }

    @Override
    public void onDestroy() {
        handler.post(this::endFeeds);
        thread.quitSafely();
        if (wake.isHeld()) wake.release();
        if (wifi.isHeld()) wifi.release();
        if (running == this) running = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static double now() {
        return SystemClock.elapsedRealtime() / 1000.0;
    }
}
