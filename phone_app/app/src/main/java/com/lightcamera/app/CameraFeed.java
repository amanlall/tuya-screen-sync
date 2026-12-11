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
 * The back camera, tuned for the least delay at the least cost: a small
 * picture (the smallest at or above 320x240; the colour is worked out on a
 * 64x36 thumbnail, so more pixels would add work, not accuracy), a steady 30
 * pictures a second, and none of the camera's slow clean-up steps that hold
 * pictures back. Pictures arrive upright through Frames, on the given
 * handler's thread, readable only during the call.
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
    private Range<Integer> rate;
    private Range<Integer> compensationRange;
    private Rational compensationStep;
    private boolean locked, canLock, closed;
    private int compensation;
    private String description = "";

    CameraFeed(Context context, Handler handler, Frames frames) {
        this.manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        this.handler = handler;
        this.frames = frames;
    }

    /** Picture size and frame rate in use, e.g. "320x240, 30 pictures a second". */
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
        rate = pickFrameRate(about.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES));
        compensationRange = about.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        compensationStep = about.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        Boolean aeLock = about.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE);
        canLock = aeLock == null || aeLock;
        description = size.getWidth() + "x" + size.getHeight()
                + (rate == null ? "" : ", " + rate.getUpper() + " pictures a second");

        reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
        reader.setOnImageAvailableListener(this::arrived, handler);

        final int[] afModes = about.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        final int[] noiseModes = about.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES);
        final int[] edgeModes = about.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES);
        final int[] stabilisation = about.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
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
                    // Slow, high-quality noise cleaning can blend several pictures
                    // together, which shows a change late. The fast kind is plenty
                    // once 64x36 pixels are averaged.
                    if (contains(noiseModes, CaptureRequest.NOISE_REDUCTION_MODE_FAST)) {
                        request.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST);
                    }
                    // Sharpening only adds work: the picture is averaged anyway.
                    if (contains(edgeModes, CaptureRequest.EDGE_MODE_OFF)) {
                        request.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF);
                    }
                    // Stabilisation holds pictures back to smooth shake; the phone is propped up.
                    if (contains(stabilisation, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)) {
                        request.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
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
     * A steady 30 a second if the camera offers it (30-30), else the steadiest
     * range up to 30. A steady rate also keeps each exposure short, so a dark
     * scene is not held for longer. Faster than 30 only costs battery.
     */
    static Range<Integer> pickFrameRate(Range<Integer>[] ranges) {
        Range<Integer> best = null;
        if (ranges == null) return null;
        for (Range<Integer> r : ranges) {
            if (r.getUpper() > 30) continue;
            if (best == null || r.getUpper() > best.getUpper()
                    || (r.getUpper().equals(best.getUpper()) && r.getLower() > best.getLower())) {
                best = r;
            }
        }
        if (best != null) return best;
        for (Range<Integer> r : ranges) {
            if (best == null || r.getUpper() < best.getUpper()) best = r;
        }
        return best;
    }

    private static boolean contains(int[] values, int wanted) {
        if (values == null) return false;
        for (int v : values) if (v == wanted) return true;
        return false;
    }
}
