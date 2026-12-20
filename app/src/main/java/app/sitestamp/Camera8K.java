package app.sitestamp;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.location.Location;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Range;
import android.view.Surface;
import android.view.TextureView;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Records 8K video with the phone's own camera interface (Camera2 and MediaRecorder),
 * for phones that offer 8K to apps. The normal camera library tops out at 4K.
 *
 * The video is recorded without the stamp; the screen shows the stamp on top, and the
 * stamp is added to the file straight after, like other clean recordings.
 */
final class Camera8K {

    interface Host {
        void on8kReady();

        void on8kError(String message);
    }

    private final Activity activity;
    private final TextureView view;
    private final Host host;
    private final CameraCaps caps;
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler bg;

    private boolean open;
    private CameraDevice device;
    private CameraCaptureSession session;
    private Surface previewSurface;
    private MediaRecorder recorder;
    private File file;
    private CameraRig.RecordCallback callback;
    private volatile boolean recording;
    private volatile boolean torch;
    private volatile float zoom = 1f;
    private long startedAt;
    private int openTries;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!recording || callback == null) return;
            callback.onProgress((SystemClock.elapsedRealtime() - startedAt) * 1_000_000L);
            main.postDelayed(this, 500);
        }
    };

    Camera8K(Activity activity, TextureView view, Host host, CameraCaps caps) {
        this.activity = activity;
        this.view = view;
        this.host = host;
        this.caps = caps;
        view.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                if (open && device == null) openDevice();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                final Handler h = bg;
                if (h != null) {
                    h.post(new Runnable() {
                        @Override
                        public void run() {
                            if (previewSurface != null) {
                                previewSurface.release();
                                previewSurface = null;
                            }
                        }
                    });
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });
    }

    boolean isOpen() {
        return open;
    }

    boolean isRecording() {
        return recording;
    }

    void open() {
        if (open) return;
        open = true;
        openTries = 0;
        thread = new HandlerThread("camera-8k");
        thread.start();
        bg = new Handler(thread.getLooper());
        if (view.isAvailable()) openDevice();
    }

    @SuppressLint("MissingPermission")
    private void openDevice() {
        final Handler h = bg;
        if (h == null) return;
        h.post(new Runnable() {
            @Override
            public void run() {
                if (!open || device != null) return;
                try {
                    if (activity.checkSelfPermission(Manifest.permission.CAMERA)
                            != PackageManager.PERMISSION_GRANTED) {
                        fail("The camera is not allowed.");
                        return;
                    }
                    CameraManager cm = (CameraManager) activity.getSystemService(
                            Context.CAMERA_SERVICE);
                    cm.openCamera(caps.backId, new CameraDevice.StateCallback() {
                        @Override
                        public void onOpened(CameraDevice d) {
                            if (!open) {
                                d.close();
                                return;
                            }
                            device = d;
                            startPreview();
                        }

                        @Override
                        public void onDisconnected(CameraDevice d) {
                            d.close();
                            device = null;
                        }

                        @Override
                        public void onError(CameraDevice d, int error) {
                            d.close();
                            device = null;
                            retryOrFail("The camera stopped (error " + error + ").");
                        }
                    }, h);
                } catch (CameraAccessException | RuntimeException e) {
                    retryOrFail("The camera could not be opened for 8K.");
                }
            }
        });
    }

    /** The normal camera may still be letting go of the camera: try again shortly. */
    private void retryOrFail(String message) {
        final Handler h = bg;
        if (open && h != null && openTries++ < 3) {
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (open && device == null) openDevice();
                }
            }, 700);
            return;
        }
        fail(message);
    }

    private Surface preview() {
        if (previewSurface == null) {
            SurfaceTexture st = view.getSurfaceTexture();
            if (st == null) return null;
            st.setDefaultBufferSize(caps.previewSize.getWidth(), caps.previewSize.getHeight());
            previewSurface = new Surface(st);
        }
        return previewSurface;
    }

    /** On the camera thread. */
    private void startPreview() {
        Surface p = preview();
        if (device == null || p == null) return;
        createSession(Collections.singletonList(p), false);
    }

    @SuppressWarnings("deprecation")
    private void createSession(List<Surface> outputs, final boolean forRecording) {
        try {
            if (session != null) {
                session.close();
                session = null;
            }
            device.createCaptureSession(outputs, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (device == null) return;
                    session = s;
                    try {
                        repeat();
                        if (forRecording) {
                            recorder.start();
                            recording = true;
                            startedAt = SystemClock.elapsedRealtime();
                            main.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (callback != null) callback.onStarted();
                                    main.post(ticker);
                                }
                            });
                        } else {
                            main.post(new Runnable() {
                                @Override
                                public void run() {
                                    host.on8kReady();
                                }
                            });
                        }
                    } catch (Exception e) {
                        if (forRecording) {
                            recordingFailed("8K recording could not start on this phone.");
                        } else {
                            fail("The 8K preview could not start.");
                        }
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    if (forRecording) {
                        recordingFailed("This phone would not record 8K for SiteStamp.");
                    } else {
                        fail("The 8K preview could not start.");
                    }
                }
            }, bg);
        } catch (CameraAccessException | RuntimeException e) {
            if (forRecording) {
                recordingFailed("8K recording could not start.");
            } else {
                fail("The 8K preview could not start.");
            }
        }
    }

    /** Sends the ongoing request: preview, plus the recorder while recording. */
    private void repeat() throws CameraAccessException {
        if (session == null || device == null) return;
        boolean rec = recorder != null;
        CaptureRequest.Builder b = device.createCaptureRequest(
                rec ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
        Surface p = preview();
        if (p != null) b.addTarget(p);
        if (rec) b.addTarget(recorder.getSurface());
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        Range<Integer> fps = caps.fpsRangeFor(caps.eightKFps);
        if (fps != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
        if (caps.hasFlash) {
            b.set(CaptureRequest.FLASH_MODE, torch ? CaptureRequest.FLASH_MODE_TORCH
                    : CaptureRequest.FLASH_MODE_OFF);
        }
        if (Build.VERSION.SDK_INT >= 30 && caps.zoomRange != null) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
        }
        session.setRepeatingRequest(b.build(), null, bg);
    }

    void setTorch(boolean on) {
        torch = on;
        refresh();
    }

    /** @return the new zoom, or 0 when zoom is not available */
    float zoomBy(float factor) {
        if (caps.zoomRange == null || Build.VERSION.SDK_INT < 30) return 0;
        zoom = Math.max(caps.zoomRange.getLower(),
                Math.min(Math.min(10f, caps.zoomRange.getUpper()), zoom * factor));
        refresh();
        return zoom;
    }

    private void refresh() {
        if (bg == null) return;
        bg.post(new Runnable() {
            @Override
            public void run() {
                try {
                    repeat();
                } catch (Exception ignored) {
                }
            }
        });
    }

    // ---- Recording ----

    /** @param deviceDegrees how far the phone is turned clockwise from upright */
    void startRecording(final File target, final Location location, final boolean audio,
            final int deviceDegrees, final CameraRig.RecordCallback cb) {
        if (bg == null || recording || recorder != null) return;
        callback = cb;
        file = target;
        bg.post(new Runnable() {
            @Override
            public void run() {
                if (device == null) {
                    recordingFailed("The camera is not ready yet.");
                    return;
                }
                try {
                    recorder = makeRecorder(target, location, audio, deviceDegrees);
                    Surface p = preview();
                    createSession(p == null ? Collections.singletonList(recorder.getSurface())
                            : Arrays.asList(p, recorder.getSurface()), true);
                } catch (Exception e) {
                    recordingFailed("8K recording could not start: " + e.getMessage());
                }
            }
        });
    }

    @SuppressWarnings("deprecation")
    private MediaRecorder makeRecorder(File target, Location location, boolean audio,
            int deviceDegrees) throws java.io.IOException {
        MediaRecorder r = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(activity)
                : new MediaRecorder();
        boolean sound = audio && activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        if (sound) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        r.setOutputFile(target.getAbsolutePath());
        int fps = caps.eightKFps;
        boolean hevc = MediaFormat.MIMETYPE_VIDEO_HEVC.equals(caps.eightKMime);
        // About what Samsung's own camera uses for 8K; H.264 needs more for the same detail.
        r.setVideoEncodingBitRate((hevc ? 80 : 120) * 1_000_000 * fps / 30);
        r.setVideoFrameRate(fps);
        r.setVideoSize(caps.eightKSize.getWidth(), caps.eightKSize.getHeight());
        r.setVideoEncoder(hevc ? MediaRecorder.VideoEncoder.HEVC : MediaRecorder.VideoEncoder.H264);
        if (sound) {
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            r.setAudioSamplingRate(48000);
            r.setAudioChannels(2);
            r.setAudioEncodingBitRate(256_000);
        }
        r.setOrientationHint((caps.sensorOrientation + deviceDegrees) % 360);
        if (location != null) {
            r.setLocation((float) location.getLatitude(), (float) location.getLongitude());
        }
        r.prepare();
        return r;
    }

    void stopRecording() {
        if (bg == null) return;
        bg.post(new Runnable() {
            @Override
            public void run() {
                stopNow();
            }
        });
    }

    /** On the camera thread. */
    private void stopNow() {
        if (recorder == null) return;
        boolean wasRecording = recording;
        recording = false;
        boolean ok = wasRecording;
        try {
            if (session != null) session.stopRepeating();
        } catch (Exception ignored) {
        }
        try {
            if (wasRecording) recorder.stop();
        } catch (RuntimeException e) {
            ok = false; // Stopped before any frame was written.
        }
        try {
            recorder.release();
        } catch (RuntimeException ignored) {
        }
        recorder = null;
        final boolean saved = ok;
        final File f = file;
        final CameraRig.RecordCallback cb = callback;
        main.post(new Runnable() {
            @Override
            public void run() {
                main.removeCallbacks(ticker);
                if (cb != null) {
                    cb.onFinished(f == null ? null : Uri.fromFile(f), !saved,
                            saved ? "" : "The video was too short to save.");
                }
            }
        });
        if (open && device != null) startPreview();
    }

    private void recordingFailed(final String message) {
        recording = false;
        if (recorder != null) {
            try {
                recorder.release();
            } catch (RuntimeException ignored) {
            }
            recorder = null;
        }
        final CameraRig.RecordCallback cb = callback;
        main.post(new Runnable() {
            @Override
            public void run() {
                if (cb != null) cb.onFinished(null, true, message);
            }
        });
        if (open && device != null) startPreview();
    }

    private void fail(final String message) {
        main.post(new Runnable() {
            @Override
            public void run() {
                host.on8kError(message);
            }
        });
    }

    /** Stops any recording (keeping what was recorded) and closes the camera. */
    void close() {
        if (!open) return;
        open = false;
        final HandlerThread t = thread;
        final Handler h = bg;
        thread = null;
        bg = null;
        if (h == null) return;
        h.post(new Runnable() {
            @Override
            public void run() {
                stopNow();
                if (session != null) {
                    try {
                        session.close();
                    } catch (RuntimeException ignored) {
                    }
                    session = null;
                }
                if (device != null) {
                    device.close();
                    device = null;
                }
                if (previewSurface != null) {
                    previewSurface.release();
                    previewSurface = null;
                }
                t.quitSafely();
            }
        });
    }
}
