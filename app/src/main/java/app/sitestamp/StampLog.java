package app.sitestamp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import androidx.exifinterface.media.ExifInterface;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * A record of every picture SiteStamp has stamped, kept in the app's own storage.
 *
 * For each one it keeps a copy without the stamp (when that setting is on), or remembers
 * the gallery item it was made from. That is what lets "Remove stamp" give back the
 * picture without the label later. It also holds videos still waiting for their stamp, so
 * a video recorded just before the app closed still gets stamped the next time it opens.
 */
final class StampLog {
    private StampLog() {}

    static final String PENDING = "pending";
    static final String DONE = "done";
    static final String FAILED = "failed";
    static final String REMOVED = "removed";

    static final class Entry {
        String id = "";
        boolean video;
        String status = DONE;
        /** The stamped picture in the gallery. */
        String stamped = "";
        /** The copy without the stamp in the app's own storage, or empty. */
        String clean = "";
        /** The gallery item it was made from, when it came from the gallery. */
        String original = "";
        Project project;
        long timeMs;
        long createdMs;
        // Position for a video still waiting for its stamp.
        boolean hasGps;
        double lat, lon;
        boolean hasAlt;
        double alt;
        String address = "";
        String message = "";

        File cleanFile() {
            return clean.isEmpty() ? null : new File(clean);
        }

        boolean hasClean() {
            File f = cleanFile();
            return f != null && f.isFile() && f.length() > 0;
        }

        StampText.Fix fix() {
            StampText.Fix f = new StampText.Fix();
            f.has = hasGps;
            f.lat = lat;
            f.lon = lon;
            f.hasAlt = hasAlt;
            f.alt = alt;
            f.address = address == null ? "" : address;
            return f;
        }

        void setFix(StampText.Fix f) {
            if (f == null) return;
            hasGps = f.has;
            lat = f.lat;
            lon = f.lon;
            hasAlt = f.hasAlt;
            alt = f.alt;
            address = f.address == null ? "" : f.address;
        }
    }

    private static final Object LOCK = new Object();
    private static List<Entry> cache;

    static File cleanDir(Context c) {
        File base = c.getExternalFilesDir(null);
        if (base == null) base = c.getFilesDir();
        File d = new File(base, "unstamped");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    static File newCleanFile(Context c, boolean video) {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        return new File(cleanDir(c), (video ? "VID_" : "IMG_") + stamp + "_"
                + ProjectStore.newId() + (video ? ".mp4" : ".jpg"));
    }

    private static File file(Context c) {
        return new File(c.getFilesDir(), "stamp_log.json");
    }

    static List<Entry> all(Context c) {
        synchronized (LOCK) {
            if (cache == null) cache = read(c);
            List<Entry> out = new ArrayList<>(cache);
            return out;
        }
    }

    static Entry find(Context c, String id) {
        for (Entry e : all(c)) {
            if (e.id.equals(id)) return e;
        }
        return null;
    }

    /** Adds or replaces an entry and saves the list. */
    static void put(Context c, Entry e) {
        synchronized (LOCK) {
            if (cache == null) cache = read(c);
            if (e.id.isEmpty()) e.id = ProjectStore.newId();
            if (e.createdMs == 0) e.createdMs = System.currentTimeMillis();
            boolean replaced = false;
            for (int i = 0; i < cache.size(); i++) {
                if (cache.get(i).id.equals(e.id)) {
                    cache.set(i, e);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) cache.add(e);
            write(c, cache);
        }
    }

    static void remove(Context c, String id) {
        synchronized (LOCK) {
            if (cache == null) cache = read(c);
            for (int i = 0; i < cache.size(); i++) {
                if (cache.get(i).id.equals(id)) {
                    cache.remove(i);
                    break;
                }
            }
            write(c, cache);
        }
    }

    /** Space used by the copies without the stamp: {bytes, files}. */
    static long[] cleanUsage(Context c) {
        long bytes = 0, files = 0;
        File[] list = cleanDir(c).listFiles();
        if (list != null) {
            for (File f : list) {
                if (f.isFile()) {
                    bytes += f.length();
                    files++;
                }
            }
        }
        return new long[] {bytes, files};
    }

    /**
     * Deletes the copies without the stamp, except those of videos still waiting for their
     * stamp. After this, stamps already added can only be removed where the gallery still
     * has the picture they were made from.
     */
    static void deleteCleanCopies(Context c) {
        synchronized (LOCK) {
            if (cache == null) cache = read(c);
            List<String> keep = new ArrayList<>();
            for (Entry e : cache) {
                if (PENDING.equals(e.status) && !e.clean.isEmpty()) keep.add(e.clean);
            }
            File[] list = cleanDir(c).listFiles();
            if (list != null) {
                for (File f : list) {
                    if (!keep.contains(f.getAbsolutePath())) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            }
            for (Entry e : cache) {
                if (!PENDING.equals(e.status)) e.clean = "";
            }
            write(c, cache);
        }
    }

    // ---- Copies without the stamp ----

    /**
     * Keeps the camera's own picture, without the stamp, with its position and time
     * written into it, so it can be put back or stamped again later.
     *
     * @return the file, or null when it could not be kept
     */
    static File keepCameraPhoto(Context c, byte[] jpeg, Bitmap bitmap, int rotation,
            StampText.Fix fix, long timeMs) {
        File f = newCleanFile(c, false);
        try {
            if (jpeg != null) {
                try (OutputStream out = new FileOutputStream(f)) {
                    out.write(jpeg);
                }
            } else if (bitmap != null && !bitmap.isRecycled()) {
                try (OutputStream out = new FileOutputStream(f)) {
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                        throw new IOException("compress");
                    }
                }
            } else {
                return null;
            }
            ExifInterface ex = new ExifInterface(f.getAbsolutePath());
            String when = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)
                    .format(new Date(timeMs));
            ex.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, when);
            ex.setAttribute(ExifInterface.TAG_DATETIME, when);
            int r = ((rotation % 360) + 360) % 360;
            String orientation = r == 90 ? "6" : r == 180 ? "3" : r == 270 ? "8" : "1";
            ex.setAttribute(ExifInterface.TAG_ORIENTATION, orientation);
            if (fix != null && fix.has) {
                ex.setLatLong(fix.lat, fix.lon);
                if (fix.hasAlt) ex.setAltitude(fix.alt);
            }
            ex.saveAttributes();
            return f;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            return null;
        }
    }

    /** Keeps the bytes of a gallery photo as they are. */
    static File keepBytes(Context c, byte[] bytes, boolean video) {
        File f = newCleanFile(c, video);
        if (!video && isHeif(bytes)) {
            // Keep the real type, so the gallery shows it correctly when it is put back.
            f = new File(f.getParentFile(), f.getName().replace(".jpg", ".heic"));
        }
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(bytes);
            return f;
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            return null;
        }
    }

    /** True for HEIC/HEIF photos, which start with an "ftyp" box naming heic, heix or mif1. */
    static boolean isHeif(byte[] b) {
        if (b == null || b.length < 12) return false;
        if (b[4] != 'f' || b[5] != 't' || b[6] != 'y' || b[7] != 'p') return false;
        String brand = new String(b, 8, 4, java.nio.charset.StandardCharsets.US_ASCII);
        return brand.startsWith("hei") || brand.startsWith("hev") || brand.equals("mif1")
                || brand.equals("msf1");
    }

    /** Keeps a copy of a file or stream. */
    static File keepStream(Context c, InputStream in, boolean video) {
        File f = newCleanFile(c, video);
        try {
            Gallery.copy(in, f);
            return f;
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            return null;
        }
    }

    /** True when a saved copy is a picture this phone can read. */
    static boolean readablePhoto(File f) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = new FileInputStream(f)) {
            BitmapFactory.decodeStream(in, null, o);
        } catch (IOException e) {
            return false;
        }
        return o.outWidth > 0;
    }

    // ---- Saving the list ----

    private static List<Entry> read(Context c) {
        List<Entry> out = new ArrayList<>();
        File f = file(c);
        if (!f.isFile()) return out;
        try (InputStream in = new FileInputStream(f)) {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            Gallery.copy(in, b);
            JSONArray arr = new JSONArray(b.toString("UTF-8"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Entry e = new Entry();
                e.id = o.optString("id", "");
                e.video = o.optBoolean("video", false);
                e.status = o.optString("status", DONE);
                e.stamped = o.optString("stamped", "");
                e.clean = o.optString("clean", "");
                e.original = o.optString("original", "");
                e.timeMs = o.optLong("time", 0);
                e.createdMs = o.optLong("created", 0);
                e.hasGps = o.optBoolean("gps", false);
                e.lat = o.optDouble("lat", 0);
                e.lon = o.optDouble("lon", 0);
                e.hasAlt = o.optBoolean("hasAlt", false);
                e.alt = o.optDouble("alt", 0);
                e.address = o.optString("address", "");
                e.message = o.optString("message", "");
                JSONObject p = o.optJSONObject("project");
                if (p != null) {
                    Project pr = new Project();
                    pr.id = p.optString("id", "");
                    pr.name = p.optString("name", "");
                    pr.company = p.optString("company", "");
                    pr.place = p.optString("place", "");
                    pr.lat = p.optDouble("lat", 0);
                    pr.lon = p.optDouble("lon", 0);
                    pr.radiusM = p.optDouble("radius", 150);
                    e.project = pr;
                }
                if (!e.id.isEmpty()) out.add(e);
            }
        } catch (IOException | JSONException ignored) {
            // A damaged list reads as empty rather than stopping the app.
        }
        return out;
    }

    private static void write(Context c, List<Entry> list) {
        JSONArray arr = new JSONArray();
        try {
            for (Entry e : list) {
                JSONObject o = new JSONObject();
                o.put("id", e.id);
                o.put("video", e.video);
                o.put("status", e.status);
                o.put("stamped", e.stamped);
                o.put("clean", e.clean);
                o.put("original", e.original);
                o.put("time", e.timeMs);
                o.put("created", e.createdMs);
                o.put("gps", e.hasGps);
                o.put("lat", e.lat);
                o.put("lon", e.lon);
                o.put("hasAlt", e.hasAlt);
                o.put("alt", e.alt);
                o.put("address", e.address);
                o.put("message", e.message);
                if (e.project != null) {
                    JSONObject p = new JSONObject();
                    p.put("id", e.project.id);
                    p.put("name", e.project.name);
                    p.put("company", e.project.company);
                    p.put("place", e.project.place);
                    p.put("lat", e.project.lat);
                    p.put("lon", e.project.lon);
                    p.put("radius", e.project.radiusM);
                    o.put("project", p);
                }
                arr.put(o);
            }
        } catch (JSONException ignored) {
            return;
        }
        File target = file(c);
        File tmp = new File(target.getAbsolutePath() + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(arr.toString().getBytes("UTF-8"));
        } catch (IOException e) {
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(target);
    }
}
