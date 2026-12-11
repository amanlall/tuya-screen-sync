package com.lightcamera.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One screen: the app's page (assets/index.html) in a WebView, plus what a web
 * page cannot do by itself: talk UDP to WiZ bulbs, serve the calibration
 * screen to other devices on the Wi-Fi, and run the sync in the background
 * (SyncService), so it carries on with the phone locked.
 */
public class MainActivity extends Activity {
    private static final String START = "https://appassets.androidplatform.net/assets/index.html";
    private static final int PERMISSIONS = 1, SCREEN = 2;

    private WebView web;
    private PatternServer patterns;
    private WifiManager.MulticastLock multicast;
    private String waitingMode;
    private final ExecutorService requests = Executors.newCachedThreadPool();
    // Colour commands go out in order, one after another.
    private final ExecutorService colours = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        multicast = wifi.createMulticastLock("light-camera");
        multicast.setReferenceCounted(false);

        patterns = new PatternServer(getAssets());
        patterns.start();

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web = new WebView(this);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                // The camera is used by SyncService, never by the page itself.
                request.deny();
            }
        });
        web.addJavascriptInterface(new Bridge(), "Native");
        setContentView(web);
        web.loadUrl(START);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Live status and the camera preview, only while the app is on screen.
        SyncService.listener = new SyncService.Listener() {
            @Override
            public void status(String json) {
                run("window.onService && window.onService(" + json + ")");
            }

            @Override
            public void preview(String jpeg) {
                run("window.onPreview && window.onPreview(" + JSONObject.quote(jpeg) + ")");
            }
        };
        run("window.onService && window.onService(" + SyncService.status() + ")");
    }

    @Override
    protected void onPause() {
        SyncService.listener = null;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        SyncService.listener = null;
        patterns.stop();
        requests.shutdownNow();
        colours.shutdownNow();
        multicast.release();
        web.destroy();
        super.onDestroy();
    }

    private void run(final String script) {
        web.post(() -> web.evaluateJavascript(script, null));
    }

    /** Hands an answer back to the page: window.__native(id, value). */
    private void answer(int id, String value) {
        run("window.__native(" + id + "," + (value == null ? "null" : JSONObject.quote(value)) + ")");
    }

    private void problem(String text) {
        run("window.onProblem && window.onProblem(" + JSONObject.quote(text) + ")");
    }

    /* ------------------------------------------------- starting the sync */

    private boolean granted(String permission) {
        return Build.VERSION.SDK_INT < 23 || checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private static String needs(String mode) {
        if (SyncService.MODE_CAMERA.equals(mode)) return Manifest.permission.CAMERA;
        if (SyncService.MODE_MUSIC.equals(mode)) return Manifest.permission.RECORD_AUDIO;
        return null;
    }

    private void startMode(String mode) {
        List<String> missing = new ArrayList<>();
        String essential = needs(mode);
        if (essential != null && !granted(essential)) missing.add(essential);
        // The "running" notification; Android 13+ asks. Works without it, just hidden.
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!missing.isEmpty()) {
            waitingMode = mode;
            requestPermissions(missing.toArray(new String[0]), PERMISSIONS);
            return;
        }
        launch(mode);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != PERMISSIONS || waitingMode == null) return;
        String mode = waitingMode, essential = needs(mode);
        waitingMode = null;
        if (essential != null && !granted(essential)) {
            problem(SyncService.MODE_CAMERA.equals(mode)
                    ? "Camera permission was refused. Allow it in Android Settings > Apps > Light Camera > Permissions."
                    : "Microphone permission was refused. Allow it in Android Settings > Apps > Light Camera > Permissions.");
            return;
        }
        launch(mode);
    }

    private void launch(String mode) {
        if (SyncService.MODE_SCREEN.equals(mode)) {
            MediaProjectionManager projections = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            startActivityForResult(projections.createScreenCaptureIntent(), SCREEN);
            return;
        }
        service(new Intent(this, SyncService.class).setAction(SyncService.ACTION_START)
                .putExtra(SyncService.EXTRA_MODE, mode));
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != SCREEN) return;
        if (result != RESULT_OK || data == null) {
            problem("Screen sharing was not allowed, so screen mode cannot start.");
            return;
        }
        service(new Intent(this, SyncService.class).setAction(SyncService.ACTION_START)
                .putExtra(SyncService.EXTRA_MODE, SyncService.MODE_SCREEN)
                .putExtra(SyncService.EXTRA_RESULT, result)
                .putExtra(SyncService.EXTRA_DATA, data));
    }

    private void service(Intent intent) {
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
            else startService(intent);
        } catch (RuntimeException e) {
            problem("Android did not allow the background sync to start: " + e.getMessage());
        }
    }

    /* ----------------------------------------------- what the page calls */

    /** What the page can call, as Native.something(...). */
    private class Bridge {
        /** Send one command and wait for the bulb's reply (the whole JSON), or null. */
        @JavascriptInterface
        public void request(final int id, final String ip, final String json,
                            final int timeoutMs, final int tries) {
            requests.execute(() -> answer(id, Wiz.request(ip, json, timeoutMs, tries)));
        }

        /** Send one command without waiting. */
        @JavascriptInterface
        public void send(final String ip, final String json) {
            colours.execute(() -> Wiz.send(ip, json));
        }

        /** Addresses of the WiZ bulbs that answer, as a JSON list. */
        @JavascriptInterface
        public void discover(final int id) {
            requests.execute(() -> {
                // Some phones drop broadcast replies unless this is held.
                multicast.acquire();
                try {
                    List<String> found = Wiz.discover();
                    answer(id, new JSONArray(found).toString());
                } finally {
                    multicast.release();
                }
            });
        }

        /** The colour the calibration screen shows. */
        @JavascriptInterface
        public void setPattern(String colour) {
            patterns.setColour(colour);
        }

        /** Where another device opens the calibration screen, or "" without Wi-Fi. */
        @JavascriptInterface
        public String screenAddress() {
            String ip = Wiz.phoneAddress();
            return ip == null ? "" : "http://" + ip + ":" + patterns.port() + "/";
        }

        /** Milliseconds since the calibration screen last checked in, or -1 if never. */
        @JavascriptInterface
        public long screenSeenAgo() {
            return patterns.seenAgo();
        }

        /** Start following: "camera", "screen" or "music". Answers come through onService. */
        @JavascriptInterface
        public void start(final String mode) {
            runOnUiThread(() -> startMode(mode));
        }

        /** Stop following and give the bulb back as it was. */
        @JavascriptInterface
        public void stop() {
            runOnUiThread(() -> {
                try {
                    startService(new Intent(MainActivity.this, SyncService.class).setAction(SyncService.ACTION_STOP));
                } catch (RuntimeException ignored) {
                    // Not running: nothing to stop.
                }
            });
        }

        /** The bulb, box, calibration and battery saver, as JSON. */
        @JavascriptInterface
        public void configure(String json) {
            SyncService.configure(json);
        }

        @JavascriptInterface
        public String status() {
            return SyncService.status();
        }

        @JavascriptInterface
        public String thumb() {
            return SyncService.thumb();
        }

        @JavascriptInterface
        public void calibrating(boolean on) {
            SyncService.calibrating(on);
        }

        @JavascriptInterface
        public void hold(double seconds) {
            SyncService.hold(seconds);
        }

        /** Answers "locked", "unlockable" or "none" (camera not running). */
        @JavascriptInterface
        public void lockOnWhite(final int id) {
            requests.execute(() -> answer(id, SyncService.lockOnWhite()));
        }

        @JavascriptInterface
        public void unlockCamera() {
            SyncService.unlockCamera();
        }

        /** Keep the screen on (while calibrating) or let it sleep as usual. */
        @JavascriptInterface
        public void keepAwake(final boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        /** Whether Android's battery optimisation leaves the app alone, and the phone's maker. */
        @JavascriptInterface
        public String background() {
            boolean free = true;
            if (Build.VERSION.SDK_INT >= 23) {
                PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
                free = power.isIgnoringBatteryOptimizations(getPackageName());
            }
            try {
                return new JSONObject().put("free", free).put("maker", Build.MANUFACTURER).toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        /** Android's own "let this app run in the background?" question. */
        @JavascriptInterface
        public void allowBackground() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT < 23) return;
                try {
                    startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName())));
                } catch (RuntimeException e) {
                    openAppSettings();
                }
            });
        }

        /** This app's page in Android Settings (battery, permissions). */
        @JavascriptInterface
        public void openSettings() {
            runOnUiThread(MainActivity.this::openAppSettings);
        }
    }

    private void openAppSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException e) {
            problem("Could not open Settings: " + e.getMessage());
        }
    }
}
