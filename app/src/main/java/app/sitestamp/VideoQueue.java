package app.sitestamp;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Adds the stamp to videos recorded with the camera, one at a time, after recording.
 *
 * The camera records the video without the stamp into the app's own storage (that is the
 * copy kept for "Remove stamp"); this then writes the stamped video into the gallery.
 * Waiting videos are written down in {@link StampLog}, so if the app closes first, the
 * stamp is added the next time the camera opens.
 */
final class VideoQueue {
    private VideoQueue() {}

    interface Listener {
        void onVideoProgress(int percent, int waiting);

        void onVideoDone(Uri stamped, String message, int waiting);
    }

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<String> QUEUED = new HashSet<>();
    private static Listener listener;

    static void setListener(Listener l) {
        listener = l;
    }

    static synchronized int waiting() {
        return QUEUED.size();
    }

    /** Starts every video still waiting for its stamp that is not already being done. */
    static void resumePending(Context c) {
        for (StampLog.Entry e : StampLog.all(c)) {
            if (e.video && StampLog.PENDING.equals(e.status)) enqueue(c, e.id);
        }
    }

    static void enqueue(Context context, final String id) {
        final Context app = context.getApplicationContext();
        synchronized (VideoQueue.class) {
            if (!QUEUED.add(id)) return;
        }
        WORKER.execute(new Runnable() {
            @Override
            public void run() {
                Uri result = null;
                String message = "";
                try {
                    StampLog.Entry e = StampLog.find(app, id);
                    if (e != null && StampLog.PENDING.equals(e.status)) {
                        result = process(app, e);
                        if (result == null) {
                            message = "The stamp could not be added to the video. It was saved "
                                    + "without the stamp in DCIM/" + Gallery.CLEAN_ALBUM + ".";
                        }
                    }
                } finally {
                    final int left;
                    synchronized (VideoQueue.class) {
                        QUEUED.remove(id);
                        left = QUEUED.size();
                    }
                    final Uri done = result;
                    final String m = message;
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            if (listener != null) listener.onVideoDone(done, m, left);
                        }
                    });
                }
            }
        });
    }

    /** @return the stamped video in the gallery, or null when it could not be stamped */
    private static Uri process(Context app, StampLog.Entry e) {
        File clean = e.cleanFile();
        if (clean == null || !clean.isFile() || clean.length() == 0) {
            StampLog.remove(app, e.id);
            return null;
        }
        Prefs prefs = new Prefs(app);
        VideoStamper.Spec spec = new VideoStamper.Spec();
        spec.options = prefs.options();
        spec.style = prefs.style();
        spec.project = e.project;
        spec.fix = e.fix();
        spec.startMs = e.timeMs;
        File out = new File(app.getCacheDir(), "stamping_" + e.id + ".mp4");
        try {
            VideoStamper.run(app, Uri.fromFile(clean), out, spec, new VideoStamper.Progress() {
                @Override
                public void onProgress(int percent) {
                    if (listener != null) listener.onVideoProgress(percent, waiting());
                }
            }, null);
            Uri uri = Gallery.put(app, out, true, PhotoSaver.relativePath(e.project),
                    Gallery.fileName(e.project, e.timeMs, true), e.timeMs);
            e.stamped = uri.toString();
            e.status = StampLog.DONE;
            e.message = "";
            if (prefs.getB(Prefs.KEEP_CLEAN, true)) {
                StampLog.put(app, e);
            } else {
                // Recorded clean only because 8K needs it; no copy was asked for.
                //noinspection ResultOfMethodCallIgnored
                clean.delete();
                StampLog.remove(app, e.id);
            }
            return uri;
        } catch (IOException | RuntimeException ex) {
            // Keep the footage: put the video in the gallery without the stamp.
            try {
                Gallery.put(app, clean, true, Gallery.cleanPath(e.project),
                        Gallery.fileName(e.project, e.timeMs, true), e.timeMs);
                //noinspection ResultOfMethodCallIgnored
                clean.delete();
                StampLog.remove(app, e.id);
            } catch (IOException | RuntimeException again) {
                // Left waiting; the next start tries again.
            }
            return null;
        } finally {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
        }
    }
}
