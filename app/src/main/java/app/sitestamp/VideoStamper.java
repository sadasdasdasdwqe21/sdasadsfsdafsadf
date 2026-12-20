package app.sitestamp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.OptIn;
import androidx.media3.common.MediaItem;
import androidx.media3.common.util.Size;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.BitmapOverlay;
import androidx.media3.effect.OverlayEffect;
import androidx.media3.effect.TextureOverlay;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.VideoEncoderSettings;
import android.media.MediaMetadataRetriever;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.EditedMediaItemSequence;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;

import com.google.common.collect.ImmutableList;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Burns the stamp into a video file that already exists, using Android's Media3 video
 * editor. The clock on the stamp runs with the video, starting from when it was recorded.
 * The sound is kept. HDR videos come out in normal colour, because the stamp is drawn
 * in normal colour.
 */
@OptIn(markerClass = UnstableApi.class)
final class VideoStamper {
    private VideoStamper() {}

    /** What to write on the video. */
    static final class Spec {
        StampText.Options options;
        StampRenderer.Style style;
        Project project;
        StampText.Fix fix;
        /** When the video's first frame was recorded. */
        long startMs;
    }

    interface Progress {
        /** Called on the main thread, 0 to 100. */
        void onProgress(int percent);
    }

    /**
     * Stamps {@code input} into {@code output}. Blocks until done, so call it from a
     * background thread.
     *
     * @throws IOException with a short reason when the video could not be stamped or the
     *                     work was stopped
     */
    static void run(Context context, Uri input, File output, Spec spec, final Progress progress,
            AtomicBoolean cancel) throws IOException {
        final Context app = context.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<String> error = new AtomicReference<>();
        final AtomicReference<Transformer> running = new AtomicReference<>();
        //noinspection ResultOfMethodCallIgnored
        output.delete();
        final EditedMediaItem item = new EditedMediaItem.Builder(MediaItem.fromUri(input))
                .setEffects(new Effects(ImmutableList.of(), ImmutableList.of(
                        new OverlayEffect(ImmutableList.<TextureOverlay>of(
                                new StampOverlay(spec))))))
                .build();
        final Composition composition = new Composition.Builder(
                new EditedMediaItemSequence(item))
                .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                .build();
        final String path = output.getAbsolutePath();
        final int bitrate = targetBitrate(app, input);

        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Transformer.Builder tb = new Transformer.Builder(app);
                    if (bitrate > 0) {
                        // Match the original's bitrate, so the stamped video keeps its detail.
                        tb.setEncoderFactory(new DefaultEncoderFactory.Builder(app)
                                .setRequestedVideoEncoderSettings(new VideoEncoderSettings.Builder()
                                        .setBitrate(bitrate).build())
                                .build());
                    }
                    Transformer t = tb
                            .addListener(new Transformer.Listener() {
                                @Override
                                public void onCompleted(Composition c, ExportResult r) {
                                    done.countDown();
                                }

                                @Override
                                public void onError(Composition c, ExportResult r,
                                        ExportException e) {
                                    error.set(describe(e));
                                    done.countDown();
                                }
                            })
                            .build();
                    running.set(t);
                    t.start(composition, path);
                } catch (RuntimeException e) {
                    error.set(e.getMessage() == null ? "the video editor could not start"
                            : e.getMessage());
                    done.countDown();
                }
            }
        });

        final ProgressHolder holder = new ProgressHolder();
        try {
            while (!done.await(500, TimeUnit.MILLISECONDS)) {
                if (cancel != null && cancel.get()) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            Transformer t = running.get();
                            if (t != null) t.cancel();
                        }
                    });
                    error.set("stopped");
                    break;
                }
                if (progress != null) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            Transformer t = running.get();
                            if (t != null && t.getProgress(holder)
                                    == Transformer.PROGRESS_STATE_AVAILABLE) {
                                progress.onProgress(holder.progress);
                            }
                        }
                    });
                }
            }
        } catch (InterruptedException e) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    Transformer t = running.get();
                    if (t != null) t.cancel();
                }
            });
            Thread.currentThread().interrupt();
            error.set("stopped");
        }
        String e = error.get();
        if (e != null || !output.isFile() || output.length() == 0) {
            //noinspection ResultOfMethodCallIgnored
            output.delete();
            throw new IOException(e == null ? "the video editor made no file" : e);
        }
    }

    /** About the original's video bitrate, or 0 when it cannot be read. */
    static int targetBitrate(Context c, Uri input) {
        MediaMetadataRetriever mr = new MediaMetadataRetriever();
        try {
            mr.setDataSource(c, input);
            String b = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE);
            if (b == null) return 0;
            long total = Long.parseLong(b.trim());
            long video = total - 320_000; // Leave out the sound.
            return (int) Math.max(8_000_000L, Math.min(200_000_000L, video * 105 / 100));
        } catch (Exception e) {
            return 0;
        } finally {
            try {
                mr.release();
            } catch (Exception ignored) {
            }
        }
    }

    private static String describe(ExportException e) {
        String name = e.getErrorCodeName();
        if (name != null && name.contains("DECODING_FORMAT_UNSUPPORTED")) {
            return "this phone cannot read this kind of video";
        }
        if (name != null && name.contains("ENCODING_FORMAT_UNSUPPORTED")) {
            return "this phone cannot write a video this size";
        }
        if (name != null && name.contains("IO_")) return "the video file could not be read";
        return "the video editor stopped (" + name + ")";
    }

    /** Draws the stamp over each frame, redrawn once a second so the clock runs. */
    private static final class StampOverlay extends BitmapOverlay {
        private final Spec spec;
        private final StampRenderer renderer = new StampRenderer();
        private final TimeZone zone = TimeZone.getDefault();
        private Bitmap bitmap;
        private int width = 2, height = 2;
        private long drawnSecond = Long.MIN_VALUE;

        StampOverlay(Spec spec) {
            this.spec = spec;
        }

        @Override
        public void configure(Size videoSize) {
            super.configure(videoSize);
            // The overlay is the full size of the (upright) frame, so it lands exactly on it.
            width = Math.max(2, videoSize.getWidth());
            height = Math.max(2, videoSize.getHeight());
            if (bitmap == null || bitmap.getWidth() != width || bitmap.getHeight() != height) {
                bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                drawnSecond = Long.MIN_VALUE;
            }
        }

        @Override
        public Bitmap getBitmap(long presentationTimeUs) {
            if (bitmap == null) {
                bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            }
            long t = spec.startMs + Math.max(0, presentationTimeUs) / 1000;
            long second = Math.floorDiv(t, 1000L);
            if (second != drawnSecond) {
                drawnSecond = second;
                bitmap.eraseColor(0);
                List<StampText.Line> lines = StampText.build(spec.options, spec.project,
                        spec.fix, second * 1000L, zone);
                renderer.draw(new Canvas(bitmap), width, height, null, 0, false, lines,
                        spec.style);
            }
            return bitmap;
        }
    }
}
