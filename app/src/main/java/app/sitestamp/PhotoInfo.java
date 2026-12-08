package app.sitestamp;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.TimeZone;

/** Reading when a photo was taken, and how far to shrink very large photos. Plain Java. */
final class PhotoInfo {
    private PhotoInfo() {}

    /** Photos above this many pixels are shrunk by halves before the stamp is drawn. */
    static final long MAX_PIXELS = 52_000_000L;

    /**
     * Reads the camera's own date, such as "2026:11:10 15:03:22", with its offset from UTC
     * such as "+03:00" when the camera wrote one.
     *
     * @return the time in milliseconds, or -1 when the text is missing or not a date
     */
    static long exifTime(String dateTime, String offset, TimeZone fallback) {
        if (dateTime == null) return -1;
        String d = dateTime.trim();
        if (d.length() < 19 || d.startsWith("0000")) return -1;
        d = d.substring(0, 19);
        SimpleDateFormat f = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US);
        f.setLenient(false);
        TimeZone tz = fallback;
        if (offset != null) {
            String o = offset.trim();
            if (o.matches("[+-]\\d{2}:\\d{2}")) tz = TimeZone.getTimeZone("GMT" + o);
        }
        f.setTimeZone(tz);
        try {
            return f.parse(d).getTime();
        } catch (ParseException e) {
            return -1;
        }
    }

    /** True when a position read from a photo is real, not empty or zero. */
    static boolean usablePosition(double[] latLon) {
        if (latLon == null || latLon.length < 2) return false;
        double lat = latLon[0], lon = latLon[1];
        if (Double.isNaN(lat) || Double.isNaN(lon)) return false;
        if (Math.abs(lat) < 1e-7 && Math.abs(lon) < 1e-7) return false;
        return lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180;
    }

    /** The smallest halving step (1, 2, 4, ...) that brings the photo under MAX_PIXELS. */
    static int sampleFor(int width, int height) {
        if (width <= 0 || height <= 0) return 1;
        int s = 1;
        while ((long) (width / s) * (height / s) > MAX_PIXELS && s < 64) s *= 2;
        return s;
    }
}
