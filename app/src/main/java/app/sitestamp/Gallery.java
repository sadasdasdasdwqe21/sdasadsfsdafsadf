package app.sitestamp;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.TimeZone;

/** Putting files into the phone's gallery, and checking or deleting them. */
final class Gallery {
    private Gallery() {}

    /**
     * The folder for pictures without a stamp: label-free copies put back by "Remove stamp",
     * and videos whose stamp could not be added. It is not under DCIM/SiteStamp, so those
     * pictures show up when picking gallery items to stamp.
     */
    static final String CLEAN_ALBUM = "SiteStamp Originals";

    static String cleanPath(Project p) {
        return Environment.DIRECTORY_DCIM + "/" + CLEAN_ALBUM + "/" + Names.folder(p);
    }

    /**
     * Copies a file into the gallery.
     *
     * @param video      true for a video, false for a JPEG photo
     * @param folder     relative folder such as DCIM/SiteStamp/Zonal Office
     * @param name       file name with its ending
     * @param takenMs    when the picture was taken
     */
    static Uri put(Context c, File source, boolean video, String folder, String name,
            long takenMs) throws IOException {
        ContentResolver cr = c.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, video ? "video/mp4"
                : source.getName().endsWith(".heic") ? "image/heic" : "image/jpeg");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
        v.put(MediaStore.MediaColumns.DATE_TAKEN, takenMs);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri collection = video
                ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                : MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri uri = cr.insert(collection, v);
        if (uri == null) throw new IOException("The gallery did not accept the file");
        try {
            try (OutputStream os = cr.openOutputStream(uri);
                    InputStream in = new FileInputStream(source)) {
                if (os == null) throw new IOException("Could not open the gallery file");
                copy(in, os);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, done, null, null);
            return uri;
        } catch (IOException | RuntimeException e) {
            try {
                cr.delete(uri, null, null);
            } catch (RuntimeException ignored) {
            }
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("Could not save the file", e);
        }
    }

    static String fileName(Project p, long timeMs, boolean video) {
        return Names.file(p, timeMs, TimeZone.getDefault(), video ? "mp4" : "jpg");
    }

    /** The name for putting a kept copy back, with the same ending as the copy. */
    static String fileName(Project p, long timeMs, File copy) {
        String n = copy.getName();
        int dot = n.lastIndexOf('.');
        String ext = dot > 0 ? n.substring(dot + 1) : "jpg";
        return Names.file(p, timeMs, TimeZone.getDefault(), ext);
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[256 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    static void copy(InputStream in, File to) throws IOException {
        try (OutputStream out = new java.io.FileOutputStream(to)) {
            copy(in, out);
        }
    }

    /** True when the gallery still has this item. */
    static boolean exists(Context c, String uriText) {
        if (uriText == null || uriText.isEmpty()) return false;
        try (Cursor cur = c.getContentResolver().query(Uri.parse(uriText),
                new String[] {MediaStore.MediaColumns._ID}, null, null, null)) {
            return cur != null && cur.moveToFirst();
        } catch (RuntimeException e) {
            return false;
        }
    }
}
