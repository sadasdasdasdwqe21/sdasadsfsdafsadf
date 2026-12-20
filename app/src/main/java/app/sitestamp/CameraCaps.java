package app.sitestamp;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;
import android.util.Range;
import android.util.Size;

import java.util.Locale;

/**
 * What the phone's back camera lets an app like SiteStamp use, read straight from Android.
 * Phone makers may keep some modes (such as 200 MP photos) for their own camera app;
 * this reports what is really offered to other apps.
 */
final class CameraCaps {

    String backId;
    int sensorOrientation = 90;
    /** Largest photo apps can take, counting the slower high-resolution sizes. */
    Size photoMax;
    /** Full pixel count of the sensor, as the phone describes it (for information). */
    Size sensorMax;
    boolean hasFlash;
    Range<Float> zoomRange;
    Range<Integer>[] fpsRanges;
    boolean uhd;
    /** 8K video offered to apps, with an encoder that can write it. */
    boolean eightK;
    Size eightKSize;
    int eightKFps;
    String eightKMime;
    Size previewSize = new Size(1920, 1080);

    private static CameraCaps cached;

    static synchronized CameraCaps get(Context c) {
        if (cached == null) cached = read(c.getApplicationContext());
        return cached;
    }

    private static CameraCaps read(Context c) {
        CameraCaps caps = new CameraCaps();
        try {
            CameraManager cm = (CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return caps;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                caps.backId = id;
                Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
                if (so != null) caps.sensorOrientation = so;
                Boolean fl = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                caps.hasFlash = fl != null && fl;
                if (Build.VERSION.SDK_INT >= 30) {
                    caps.zoomRange = ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                }
                caps.fpsRanges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                caps.sensorMax = sensorSize(ch);
                StreamConfigurationMap map = ch.get(
                        CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map != null) {
                    caps.photoMax = largest(map.getOutputSizes(ImageFormat.JPEG),
                            map.getHighResolutionOutputSizes(ImageFormat.JPEG));
                    readVideo(caps, map);
                    Size pv = bestPreview(map.getOutputSizes(SurfaceTexture.class));
                    if (pv != null) caps.previewSize = pv;
                }
                break; // The first back camera is the main one.
            }
        } catch (Exception ignored) {
            // Leaves what was found; the app falls back to the normal camera.
        }
        return caps;
    }

    private static Size sensorSize(CameraCharacteristics ch) {
        Size s = null;
        if (Build.VERSION.SDK_INT >= 31) {
            s = ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION);
        }
        if (s == null) s = ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        return s;
    }

    private static void readVideo(CameraCaps caps, StreamConfigurationMap map) {
        Size[] sizes = map.getOutputSizes(MediaRecorder.class);
        if (sizes == null) return;
        Size best8k = null;
        for (Size s : sizes) {
            int w = Math.max(s.getWidth(), s.getHeight()), h = Math.min(s.getWidth(), s.getHeight());
            if (w >= 3840 && h >= 2160) caps.uhd = true;
            if (w >= 7680 && h >= 4320 && w * 9 == h * 16) {
                if (best8k == null || (long) s.getWidth() * s.getHeight()
                        < (long) best8k.getWidth() * best8k.getHeight()) {
                    best8k = s; // The plain 7680 x 4320 size, not a larger one.
                }
            }
        }
        if (best8k == null) return;
        long minFrame = map.getOutputMinFrameDuration(MediaRecorder.class, best8k);
        int fps = minFrame > 0 ? (int) Math.min(30, 1_000_000_000L / minFrame) : 30;
        if (fps < 24) return;
        fps = fps >= 30 ? 30 : 24;
        String mime = encoderFor(best8k, fps);
        if (mime == null && fps == 30) {
            fps = 24;
            mime = encoderFor(best8k, fps);
        }
        if (mime == null) return;
        caps.eightK = true;
        caps.eightKSize = best8k;
        caps.eightKFps = fps;
        caps.eightKMime = mime;
    }

    /** HEVC if an encoder can write this size, else H.264, else null. */
    private static String encoderFor(Size s, int fps) {
        String[] mimes = {MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC};
        MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
        for (String mime : mimes) {
            for (MediaCodecInfo info : infos) {
                if (!info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (!type.equalsIgnoreCase(mime)) continue;
                    try {
                        MediaCodecInfo.VideoCapabilities vc =
                                info.getCapabilitiesForType(type).getVideoCapabilities();
                        if (vc != null && vc.areSizeAndRateSupported(s.getWidth(), s.getHeight(),
                                fps)) {
                            return mime;
                        }
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }
        return null;
    }

    private static Size largest(Size[]... lists) {
        Size best = null;
        for (Size[] list : lists) {
            if (list == null) continue;
            for (Size s : list) {
                if (best == null || (long) s.getWidth() * s.getHeight()
                        > (long) best.getWidth() * best.getHeight()) {
                    best = s;
                }
            }
        }
        return best;
    }

    /** The biggest 16:9 preview size up to 1920 x 1080. */
    private static Size bestPreview(Size[] sizes) {
        Size best = null;
        if (sizes == null) return null;
        for (Size s : sizes) {
            if (s.getWidth() * 9 != s.getHeight() * 16) continue;
            if (s.getWidth() > 1920) continue;
            if (best == null || s.getWidth() > best.getWidth()) best = s;
        }
        return best;
    }

    /** Frame rate range to ask the camera for, at the 8K frame rate. */
    Range<Integer> fpsRangeFor(int fps) {
        if (fpsRanges == null) return null;
        Range<Integer> best = null;
        for (Range<Integer> r : fpsRanges) {
            if (r.getUpper() != fps) continue;
            if (best == null || r.getLower() > best.getLower()) best = r;
        }
        return best;
    }

    static String megapixels(Size s) {
        if (s == null) return "?";
        double mp = (double) s.getWidth() * s.getHeight() / 1_000_000.0;
        return mp >= 10 ? Math.round(mp) + " MP" : String.format(Locale.US, "%.1f MP", mp);
    }
}
