package com.lightcamera.app;

import android.content.Context;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.util.DisplayMetrics;
import android.view.WindowManager;

/**
 * This phone's own screen, copied at a tiny size (192 pixels on the long
 * side) with Android's screen sharing. No camera. Android only delivers a
 * picture when something on the screen changes, so a still screen costs
 * almost nothing.
 */
final class ScreenFeed {
    private static final int LONG_SIDE = 192;

    private final Context context;
    private final Handler handler;
    private final MediaProjection projection;
    private final CameraFeed.Frames frames;
    private VirtualDisplay display;
    private ImageReader reader;
    private int width, height;
    private boolean stopping;

    ScreenFeed(Context context, Handler handler, MediaProjection projection, CameraFeed.Frames frames) {
        this.context = context;
        this.handler = handler;
        this.projection = projection;
        this.frames = frames;
    }

    void start() {
        // Android 14 and later insist on this before the screen is shared.
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                if (!stopping) frames.problem("Screen sharing was stopped.");
            }
        }, handler);
        measure();
        reader = newReader();
        display = projection.createVirtualDisplay("light-camera", width, height, 120,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, handler);
    }

    /** The phone turned between upright and sideways: match the new shape. */
    void turned() {
        if (display == null) return;
        int oldWidth = width, oldHeight = height;
        measure();
        if (width == oldWidth && height == oldHeight) return;
        ImageReader old = reader;
        reader = newReader();
        display.resize(width, height, 120);
        display.setSurface(reader.getSurface());
        old.close();
    }

    void stop() {
        stopping = true;
        if (display != null) display.release();
        if (reader != null) reader.close();
        display = null;
        reader = null;
        projection.stop();
    }

    private void measure() {
        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager windows = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        windows.getDefaultDisplay().getRealMetrics(metrics);
        int w = Math.max(1, metrics.widthPixels), h = Math.max(1, metrics.heightPixels);
        double scale = LONG_SIDE / (double) Math.max(w, h);
        width = Math.max(2, (int) Math.round(w * scale) & ~1);
        height = Math.max(2, (int) Math.round(h * scale) & ~1);
    }

    private ImageReader newReader() {
        ImageReader r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        r.setOnImageAvailableListener(this::arrived, handler);
        return r;
    }

    private void arrived(ImageReader from) {
        Image image;
        try {
            image = from.acquireLatestImage();
        } catch (IllegalStateException e) {
            return;
        }
        if (image == null) return;
        try {
            Image.Plane plane = image.getPlanes()[0];
            frames.picture(Pictures.rgba(image.getWidth(), image.getHeight(),
                    plane.getBuffer(), plane.getRowStride(), plane.getPixelStride()));
        } finally {
            image.close();
        }
    }
}
