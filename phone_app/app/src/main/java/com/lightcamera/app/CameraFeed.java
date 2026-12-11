package com.lightcamera.app;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.util.Range;
import android.util.Rational;
import android.util.Size;

import java.util.Collections;

/**
 * The back camera, kept as light as it can be: the smallest picture size at
 * or above 320x240 and a low frame rate. Pictures arrive upright through
 * Frames, on the given handler's thread, readable only during the call.
 */
final class CameraFeed {
    interface Frames {
        void picture(Pictures.Source upright);

        void problem(String text);
    }

    private final CameraManager manager;
    private final Handler handler;
    private final Frames frames;

    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private CaptureRequest.Builder request;
    private int rotation;
    private Range<Integer> fast, slow;
    private Range<Integer> compensationRange;
    private Rational compensationStep;
    private boolean slowNow, locked, canLock, closed;
    private int compensation;
    private String description = "";

    CameraFeed(Context context, Handler handler, Frames frames) {
        this.manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        this.handler = handler;
        this.frames = frames;
    }

    /** Picture size and frame rates in use, e.g. "320x240, 15 pictures a second". */
    String description() {
        return description;
    }

    void start() throws CameraAccessException {
        String id = null;
        for (String candidate : manager.getCameraIdList()) {
            Integer facing = manager.getCameraCharacteristics(candidate).get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                id = candidate;
                break;
            }
            if (id == null) id = candidate;
        }
        if (id == null) throw new CameraAccessException(CameraAccessException.CAMERA_ERROR, "No camera found.");
        CameraCharacteristics about = manager.getCameraCharacteristics(id);
        Integer sensor = about.get(CameraCharacteristics.SENSOR_ORIENTATION);
        rotation = sensor == null ? 90 : sensor;

        Size size = smallest(about.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP));
        pickFrameRates(about.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES));
        compensationRange = about.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        compensationStep = about.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        Boolean aeLock = about.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE);
        canLock = aeLock == null || aeLock;
        description = size.getWidth() + "x" + size.getHeight()
                + (fast == null ? "" : ", camera at " + fast.getUpper() + " pictures a second");

        reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
        reader.setOnImageAvailableListener(this::arrived, handler);

        final int[] afModes = about.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        manager.openCamera(id, new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice camera) {
                if (closed) {
                    camera.close();
                    return;
                }
                device = camera;
                try {
                    request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                    request.addTarget(reader.getSurface());
                    request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                    if (contains(afModes, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
                        request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                    }
                    camera.createCaptureSession(Collections.singletonList(reader.getSurface()),
                            new CameraCaptureSession.StateCallback() {
                                @Override
                                public void onConfigured(CameraCaptureSession s) {
                                    if (closed) return;
                                    session = s;
                                    repeat();
                                }

                                @Override
                                public void onConfigureFailed(CameraCaptureSession s) {
                                    frames.problem("The camera could not be set up.");
                                }
                            }, handler);
                } catch (CameraAccessException | IllegalStateException e) {
                    frames.problem("The camera could not be set up: " + e.getMessage());
                }
            }

            @Override
            public void onDisconnected(CameraDevice camera) {
                camera.close();
                device = null;
                if (!closed) frames.problem("Another app took the camera. Tap Start to take it back.");
            }

            @Override
            public void onError(CameraDevice camera, int error) {
                camera.close();
                device = null;
                if (closed) return;
                frames.problem(error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE
                        ? "Another app is using the camera. Close it, then tap Start."
                        : error == ERROR_CAMERA_DISABLED
                        ? "The camera is blocked on this phone (privacy setting or work policy)."
                        : "The camera stopped working (error " + error + ").");
            }
        }, handler);
    }

    void stop() {
        closed = true;
        try {
            if (session != null) session.close();
        } catch (IllegalStateException ignored) {
            // Already closed with the camera.
        }
        if (device != null) device.close();
        if (reader != null) reader.close();
        session = null;
        device = null;
        reader = null;
    }

    /** Fewer pictures a second while the scene is still. Ignored while exposure is locked. */
    void setSlow(boolean slow) {
        if (slow == slowNow) return;
        slowNow = slow;
        if (!locked) repeat();
    }

    /** Freeze (or free) exposure and white balance, so a dark scene stays dark. */
    boolean setLocked(boolean lock) {
        locked = lock && canLock;
        repeat();
        return locked;
    }

    /** Back to automatic exposure with no correction. */
    void resetExposure() {
        compensation = 0;
        setLocked(false);
    }

    /** One step darker. False when it cannot go any darker. */
    boolean darker() {
        if (compensationRange == null || compensation - 1 < compensationRange.getLower()) return false;
        // Steps are usually 1/3 or 1/2 stop: go at least half a stop at a time.
        int steps = 1;
        if (compensationStep != null && compensationStep.doubleValue() > 0) {
            steps = Math.max(1, (int) Math.ceil(0.5 / compensationStep.doubleValue()));
        }
        compensation = Math.max(compensationRange.getLower(), compensation - steps);
        repeat();
        return true;
    }

    private void repeat() {
        if (session == null || request == null) return;
        Range<Integer> rate = slowNow && !locked && slow != null ? slow : fast;
        if (rate != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, rate);
        request.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compensation);
        request.set(CaptureRequest.CONTROL_AE_LOCK, locked);
        request.set(CaptureRequest.CONTROL_AWB_LOCK, locked);
        try {
            session.setRepeatingRequest(request.build(), null, handler);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            frames.problem("The camera stopped: " + e.getMessage());
        }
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
            Image.Plane[] planes = image.getPlanes();
            Pictures.Source source = Pictures.yuv(image.getWidth(), image.getHeight(),
                    planes[0].getBuffer(), planes[0].getRowStride(), planes[0].getPixelStride(),
                    planes[1].getBuffer(), planes[2].getBuffer(), planes[1].getRowStride(), planes[1].getPixelStride());
            frames.picture(Pictures.upright(source, rotation));
        } finally {
            image.close();
        }
    }

    /** The smallest size of at least 320x240, or the biggest there is if all are smaller. */
    private static Size smallest(StreamConfigurationMap map) {
        Size best = null, biggest = null;
        Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
        if (sizes == null || sizes.length == 0) return new Size(640, 480);
        for (Size s : sizes) {
            long area = (long) s.getWidth() * s.getHeight();
            if (biggest == null || area > (long) biggest.getWidth() * biggest.getHeight()) biggest = s;
            if (Math.max(s.getWidth(), s.getHeight()) >= 320 && Math.min(s.getWidth(), s.getHeight()) >= 240
                    && (best == null || area < (long) best.getWidth() * best.getHeight())) {
                best = s;
            }
        }
        return best != null ? best : biggest;
    }

    /**
     * Normal: the slowest steady rate of at least 15 a second. Slow: the
     * slowest the camera offers. Both well below the usual 30.
     */
    private void pickFrameRates(Range<Integer>[] ranges) {
        fast = slow = null;
        if (ranges == null) return;
        for (Range<Integer> r : ranges) {
            if (r.getUpper() >= 15 && (fast == null || r.getUpper() < fast.getUpper()
                    || (r.getUpper().equals(fast.getUpper()) && r.getLower() > fast.getLower()))) {
                fast = r;
            }
            if (slow == null || r.getUpper() < slow.getUpper()
                    || (r.getUpper().equals(slow.getUpper()) && r.getLower() < slow.getLower())) {
                slow = r;
            }
        }
        if (fast == null) fast = slow;
    }

    private static boolean contains(int[] values, int wanted) {
        if (values == null) return false;
        for (int v : values) if (v == wanted) return true;
        return false;
    }
}
