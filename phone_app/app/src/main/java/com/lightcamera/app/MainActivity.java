package com.lightcamera.app;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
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

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One screen: the app's page (assets/index.html) in a WebView, plus what a web
 * page cannot do by itself: talk UDP to WiZ bulbs and serve the calibration
 * screen to other devices on the Wi-Fi.
 */
public class MainActivity extends Activity {
    private static final String START = "https://appassets.androidplatform.net/assets/index.html";
    private static final int CAMERA_REQUEST = 1;

    private WebView web;
    private PermissionRequest waitingForCamera;
    private PatternServer patterns;
    private WifiManager.MulticastLock multicast;
    private final ExecutorService requests = Executors.newCachedThreadPool();
    // Colour commands go out in order, one after another.
    private final ExecutorService colours = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        // The phone films the screen for as long as the app is open.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        multicast = wifi.createMulticastLock("light-camera");
        multicast.setReferenceCounted(false);

        patterns = new PatternServer(getAssets());
        patterns.start();

        // An https address for the bundled page, so the camera is allowed.
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web = new WebView(this);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> askForCamera(request));
            }
        });
        web.addJavascriptInterface(new Bridge(), "Native");
        setContentView(web);
        web.loadUrl(START);
    }

    private void askForCamera(PermissionRequest request) {
        boolean wantsCamera = false;
        for (String resource : request.getResources()) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) wantsCamera = true;
        }
        if (!wantsCamera) {
            request.deny();
        } else if (Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            request.grant(new String[] {PermissionRequest.RESOURCE_VIDEO_CAPTURE});
        } else {
            waitingForCamera = request;
            requestPermissions(new String[] {Manifest.permission.CAMERA}, CAMERA_REQUEST);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != CAMERA_REQUEST || waitingForCamera == null) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            waitingForCamera.grant(new String[] {PermissionRequest.RESOURCE_VIDEO_CAPTURE});
        } else {
            waitingForCamera.deny();
        }
        waitingForCamera = null;
    }

    @Override
    protected void onDestroy() {
        patterns.stop();
        requests.shutdownNow();
        colours.shutdownNow();
        multicast.release();
        web.destroy();
        super.onDestroy();
    }

    /** Hands an answer back to the page: window.__native(id, value). */
    private void answer(int id, String value) {
        final String script = "window.__native(" + id + ","
                + (value == null ? "null" : JSONObject.quote(value)) + ")";
        web.post(() -> web.evaluateJavascript(script, null));
    }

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
    }
}
