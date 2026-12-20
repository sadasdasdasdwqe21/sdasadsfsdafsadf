package app.sitestamp;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.TimeZone;

/** Reading when a photo was taken, and how far to shrink very large photos. Plain Java. */
final class PhotoInfo {
    private PhotoInfo() {}

    /** Photos above this many pixels are shrunk by halves before the stamp is drawn. */
    static final long MAX_PIXELS = 210_000_000L;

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

    /**
     * Reads the position a phone writes into a video, such as "+02.5164+032.9175/" or
     * "-02.5164+032.9175+1140.000/" (the ISO 6709 form).
     *
     * @return {lat, lon}, or null when there is no usable position
     */
    static double[] iso6709(String text) {
        if (text == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([+-]\\d+(?:\\.\\d+)?)([+-]\\d+(?:\\.\\d+)?)")
                .matcher(text.trim());
        if (!m.find()) return null;
        try {
            double[] ll = {Double.parseDouble(m.group(1)), Double.parseDouble(m.group(2))};
            return usablePosition(ll) ? ll : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Reads the date a phone writes into a video, such as "20261110T120322.000Z" (always UTC)
     * or "20261110T120322".
     *
     * @return the time in milliseconds, or -1 when it is missing or empty
     */
    static long videoTime(String text) {
        if (text == null) return -1;
        String t = text.trim();
        if (t.length() < 15 || t.startsWith("1904") || t.startsWith("1970")
                || t.startsWith("0000")) {
            return -1;
        }
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US);
        f.setLenient(false);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        try {
            return f.parse(t.substring(0, 15)).getTime();
        } catch (ParseException e) {
            return -1;
        }
    }

    /** "0:45", "12:03", "1:02:09" */
    static String duration(long ms) {
        long s = Math.max(0, ms) / 1000;
        long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        return h > 0 ? String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
                : String.format(Locale.US, "%d:%02d", m, sec);
    }

    /** "850 KB", "12.4 MB", "3.1 GB" */
    static String bytes(long n) {
        if (n < 1024 * 1024) return Math.max(0, n / 1024) + " KB";
        if (n < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", n / 1048576.0);
        return String.format(Locale.US, "%.1f GB", n / 1073741824.0);
    }
}
