package app.sitestamp;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.location.Address;
import android.location.Geocoder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.exifinterface.media.ExifInterface;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.io.File;
import android.media.MediaMetadataRetriever;

/**
 * Adds the stamp to photos that are already in the gallery.
 *
 * Step 1: pick photos from a grid. Step 2: check what each photo will get, mainly which
 * project, found from the GPS position saved inside the photo. Step 3: stamped copies are
 * saved under DCIM/SiteStamp/(project). The original photos are left as they are.
 *
 * The grid reads the gallery directly instead of using Android's photo picker, because the
 * picker removes the GPS position from photos, and the position is what finds the project.
 */
public final class StampPhotosActivity extends Activity {

    /** Open on videos instead of photos. */
    static final String EXTRA_VIDEOS = "videos";

    private static final int REQ_MEDIA = 11;
    private static final String AUTO = "auto";
    private static final String NONE = "none";
    private static final String KEY_SITE_POS = "gallery_site_position";
    private static final String KEY_BATCH = "gallery_project_choice";

    private static final int STATE_GRID = 0;
    private static final int STATE_REVIEW = 1;
    private static final int STATE_WORK = 2;
    private static final int STATE_DONE = 3;

    /** One photo in the gallery. */
    private static final class Item {
        long id = -1;
        Uri uri;
        long taken;
        long modified;
        long bucketId;
        String bucket = "";
        boolean video;
        long durationMs;
    }

    /** One photo picked for stamping, with what was read from it. */
    private static final class Job {
        Item item;
        boolean read;
        boolean hasGps;
        double lat, lon;
        boolean hasAlt;
        double alt;
        long time;
        boolean timeKnown;
        /** Null follows the choice for all photos; otherwise AUTO, NONE or a project id. */
        String override;
        Project found;
        double foundM;
        String result;
    }

    private Prefs prefs;
    private ProjectStore store;
    private List<Project> projects = new ArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final ExecutorService thumbs = Executors.newFixedThreadPool(3);
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private LruCache<Long, Bitmap> cache;

    private int state = STATE_GRID;
    private final List<Item> all = new ArrayList<>();
    private final List<Item> shown = new ArrayList<>();
    private final Map<Long, String> buckets = new LinkedHashMap<>();
    private long bucketFilter = Long.MIN_VALUE;
    private final Set<Long> selected = new HashSet<>();
    private final List<Item> selectedOrder = new ArrayList<>();
    private final List<Job> jobs = new ArrayList<>();
    private String batchChoice = AUTO;
    private boolean fromShare;
    /** The grid shows videos instead of photos. */
    private boolean videos;
    private final AtomicBoolean cancel = new AtomicBoolean();

    private FrameLayout content;
    private TextView titleView, albumChip, selectAll, countView, nextButton;
    private LinearLayout gridBar;
    private GridView grid;
    private GridAdapter gridAdapter;
    private ReviewAdapter reviewAdapter;
    private int cellPx;

    // ------------------------------------------------------------------ set-up

    @Override
    protected void onCreate(Bundle state) {
        Ui.applyTheme(this);
        super.onCreate(state);
        Ui.applyBars(this);
        prefs = new Prefs(this);
        store = new ProjectStore(this);
        projects = store.load();
        batchChoice = prefs.getS(KEY_BATCH, AUTO);
        if (!AUTO.equals(batchChoice) && !NONE.equals(batchChoice) && find(batchChoice) == null) {
            batchChoice = AUTO;
        }
        int mem = (int) Math.min(Runtime.getRuntime().maxMemory() / 8, 48L * 1024 * 1024);
        cache = new LruCache<Long, Bitmap>(mem) {
            @Override
            protected int sizeOf(Long key, Bitmap b) {
                return b.getByteCount();
            }
        };
        cellPx = getResources().getDisplayMetrics().widthPixels / 4;

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);
        LinearLayout head = Ui.row(this);
        int pad = Ui.dp(this, 16);
        head.setPadding(pad, Ui.dp(this, 14), pad, Ui.dp(this, 10));
        titleView = Ui.text(this, "Add stamp to photos", 21, Ui.TEXT, true);
        head.addView(titleView, Ui.weight());
        root.addView(head, Ui.fill());
        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                0, 1f));
        setContentView(root);

        videos = getIntent().getBooleanExtra(EXTRA_VIDEOS, false);
        List<Uri> shared = sharedUris(getIntent());
        if (!shared.isEmpty()) {
            fromShare = true;
            for (Uri u : shared) {
                Item it = new Item();
                it.uri = u;
                it.id = mediaId(u);
                String type = null;
                try {
                    type = getContentResolver().getType(u);
                } catch (RuntimeException ignored) {
                }
                it.video = type != null && type.startsWith("video/");
                selectedOrder.add(it);
            }
            if (!hasMediaAccess()) {
                // Not needed to read shared photos, but it lets the app see their location.
                requestPermissions(mediaPermissions(), REQ_MEDIA);
            }
            showReview();
        } else if (hasMediaAccess()) {
            showGrid();
        } else {
            showAsk();
            requestPermissions(mediaPermissions(), REQ_MEDIA);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        List<Project> fresh = store.load();
        if (fresh.size() != projects.size()) {
            projects = fresh;
            if (state == STATE_REVIEW) readJobs();
        }
        if (state == STATE_GRID && all.isEmpty() && hasMediaAccess()) showGrid();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        cancel.set(true);
        loader.shutdownNow();
        thumbs.shutdownNow();
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if ((state == STATE_REVIEW || state == STATE_DONE) && !fromShare) {
            if (state == STATE_DONE) resetSelection();
            showGrid();
        } else if (state == STATE_WORK) {
            new AlertDialog.Builder(this)
                    .setMessage("Stop adding stamps? Photos already done are kept.")
                    .setPositiveButton("Stop", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int w) {
                            cancel.set(true);
                        }
                    })
                    .setNegativeButton("Carry on", null)
                    .show();
        } else {
            super.onBackPressed();
        }
    }

    // ------------------------------------------------------------------ permissions

    private static String[] mediaPermissions() {
        if (Build.VERSION.SDK_INT >= 34) {
            return new String[] {"android.permission.READ_MEDIA_IMAGES",
                    "android.permission.READ_MEDIA_VIDEO",
                    "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
                    Manifest.permission.ACCESS_MEDIA_LOCATION};
        }
        if (Build.VERSION.SDK_INT >= 33) {
            return new String[] {"android.permission.READ_MEDIA_IMAGES",
                    "android.permission.READ_MEDIA_VIDEO",
                    Manifest.permission.ACCESS_MEDIA_LOCATION};
        }
        return new String[] {Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.ACCESS_MEDIA_LOCATION};
    }

    private boolean granted(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean fullAccess() {
        return Build.VERSION.SDK_INT >= 33 ? granted(videos
                ? "android.permission.READ_MEDIA_VIDEO" : "android.permission.READ_MEDIA_IMAGES")
                : granted(Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    /** Android 14 and newer let people allow only some photos. */
    private boolean partialAccess() {
        return Build.VERSION.SDK_INT >= 34 && !fullAccess()
                && granted("android.permission.READ_MEDIA_VISUAL_USER_SELECTED");
    }

    private boolean hasMediaAccess() {
        return fullAccess() || partialAccess();
    }

    private boolean locationAccess() {
        return granted(Manifest.permission.ACCESS_MEDIA_LOCATION);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code != REQ_MEDIA) return;
        if (state == STATE_REVIEW) {
            readJobs();
        } else if (hasMediaAccess()) {
            all.clear();
            showGrid();
        } else {
            showAsk();
        }
    }

    private void openAppSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        } catch (ActivityNotFoundException ignored) {
        }
    }

    private void showAsk() {
        content.removeAllViews();
        LinearLayout box = Ui.column(this);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = Ui.dp(this, 28);
        box.setPadding(pad, pad, pad, pad);
        TextView t = Ui.text(this, "To add the stamp to photos and videos you already have, "
                + "SiteStamp needs to see them and the location saved inside them. The location "
                + "is what tells it which project each one belongs to.", 15, Ui.TEXT, false);
        t.setGravity(Gravity.CENTER);
        box.addView(t, Ui.fill());
        TextView b = Ui.button(this, "Allow access to photos", true);
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean canAsk = false;
                for (String p : mediaPermissions()) {
                    if (shouldShowRequestPermissionRationale(p)) canAsk = true;
                }
                if (canAsk || !prefs.getB("asked_media", false)) {
                    prefs.setB("asked_media", true);
                    requestPermissions(mediaPermissions(), REQ_MEDIA);
                } else {
                    openAppSettings();
                }
            }
        });
        box.addView(b, Ui.margins(Ui.fill(), 0, Ui.dp(this, 20), 0, 0));
        content.addView(box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        prefs.setB("asked_media", true);
    }

    // ------------------------------------------------------------------ step 1: the grid

    private void showGrid() {
        state = STATE_GRID;
        titleView.setText(videos ? "Add stamp to videos" : "Add stamp to photos");
        content.removeAllViews();
        LinearLayout col = Ui.column(this);

        LinearLayout bar = Ui.row(this);
        int pad = Ui.dp(this, 12);
        bar.setPadding(pad, 0, pad, Ui.dp(this, 8));
        albumChip = Ui.text(this, "All photos  ▾", 14, Ui.TEXT, true);
        albumChip.setBackground(Ui.round(Ui.PANEL_HI, Ui.dp(this, 16)));
        albumChip.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        albumChip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                chooseAlbum();
            }
        });
        bar.addView(albumChip);
        View gap = new View(this);
        bar.addView(gap, new LinearLayout.LayoutParams(0, 1, 1f));
        selectAll = Ui.text(this, "Select all", 14, Ui.ACCENT_TEXT, true);
        selectAll.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 8));
        selectAll.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleAllShown();
            }
        });
        bar.addView(selectAll);
        col.addView(bar, Ui.fill());

        if (partialAccess()) {
            TextView note = Ui.text(this, "You allowed only some photos. Tap here to choose more.",
                    13, Ui.ACCENT_TEXT, false);
            note.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), Ui.dp(this, 8));
            note.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    requestPermissions(mediaPermissions(), REQ_MEDIA);
                }
            });
            col.addView(note, Ui.fill());
        }
        if (!locationAccess()) {
            TextView note = Ui.text(this, "Photo locations are hidden from SiteStamp, so it "
                    + "cannot find the project by itself. Tap here to allow it.", 13,
                    Ui.ACCENT_TEXT, false);
            note.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), Ui.dp(this, 8));
            note.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (shouldShowRequestPermissionRationale(
                            Manifest.permission.ACCESS_MEDIA_LOCATION)) {
                        requestPermissions(mediaPermissions(), REQ_MEDIA);
                    } else {
                        openAppSettings();
                    }
                }
            });
            col.addView(note, Ui.fill());
        }

        grid = new GridView(this);
        grid.setNumColumns(4);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        int sp = Ui.dp(this, 2);
        grid.setHorizontalSpacing(sp);
        grid.setVerticalSpacing(sp);
        grid.setSelector(new android.graphics.drawable.ColorDrawable(0));
        gridAdapter = new GridAdapter();
        grid.setAdapter(gridAdapter);
        col.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                0, 1f));

        gridBar = Ui.row(this);
        gridBar.setBackgroundColor(Ui.PANEL);
        gridBar.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 10));
        countView = Ui.text(this, "", 15, Ui.TEXT, true);
        gridBar.addView(countView, Ui.weight());
        nextButton = Ui.button(this, "Next", true);
        nextButton.setPadding(Ui.dp(this, 26), Ui.dp(this, 11), Ui.dp(this, 26), Ui.dp(this, 11));
        nextButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!selectedOrder.isEmpty()) showReview();
            }
        });
        gridBar.addView(nextButton);
        col.addView(gridBar, Ui.fill());

        content.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        updateCount();
        if (all.isEmpty()) {
            loadGallery();
        } else {
            applyFilter();
        }
    }

    private void loadGallery() {
        countView.setText("Loading photos…");
        final ContentResolver cr = getContentResolver();
        loader.execute(new Runnable() {
            @Override
            public void run() {
                final List<Item> found = new ArrayList<>();
                Uri collection = videos
                        ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                        : MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL);
                String[] cols = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.BUCKET_ID,
                        MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
                        MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED,
                        videos ? MediaStore.MediaColumns.DURATION
                                : MediaStore.MediaColumns.DATE_ADDED};
                // Photos SiteStamp made already carry a stamp, so they are left out.
                String where = "(" + MediaStore.MediaColumns.RELATIVE_PATH + " IS NULL OR "
                        + MediaStore.MediaColumns.RELATIVE_PATH + " NOT LIKE ?)";
                String[] args = {"%DCIM/" + PhotoSaver.ALBUM + "/%"};
                String order = MediaStore.MediaColumns.DATE_TAKEN + " DESC, "
                        + MediaStore.MediaColumns.DATE_MODIFIED + " DESC";
                try (Cursor c = cr.query(collection, cols, where, args, order)) {
                    if (c != null) {
                        while (c.moveToNext()) {
                            Item it = new Item();
                            it.id = c.getLong(0);
                            it.bucketId = c.isNull(1) ? 0 : c.getLong(1);
                            it.bucket = c.isNull(2) ? "Other" : c.getString(2);
                            it.taken = c.isNull(3) ? 0 : c.getLong(3);
                            it.modified = c.isNull(4) ? 0 : c.getLong(4) * 1000L;
                            it.video = videos;
                            it.durationMs = !videos || c.isNull(5) ? 0 : c.getLong(5);
                            it.uri = ContentUris.withAppendedId(collection, it.id);
                            found.add(it);
                        }
                    }
                } catch (RuntimeException ignored) {
                    // Shown below as an empty gallery.
                }
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        all.clear();
                        all.addAll(found);
                        buckets.clear();
                        Map<Long, Integer> counts = new HashMap<>();
                        for (Item it : all) {
                            if (!buckets.containsKey(it.bucketId)) buckets.put(it.bucketId, it.bucket);
                            Integer n = counts.get(it.bucketId);
                            counts.put(it.bucketId, n == null ? 1 : n + 1);
                        }
                        bucketCounts = counts;
                        if (state == STATE_GRID) applyFilter();
                    }
                });
            }
        });
    }

    private Map<Long, Integer> bucketCounts = new HashMap<>();

    private void applyFilter() {
        shown.clear();
        for (Item it : all) {
            if (bucketFilter == Long.MIN_VALUE || it.bucketId == bucketFilter) shown.add(it);
        }
        String name = bucketFilter == Long.MIN_VALUE ? "All photos" : buckets.get(bucketFilter);
        albumChip.setText((name == null ? "Album" : name) + "  ▾");
        gridAdapter.notifyDataSetChanged();
        updateCount();
    }

    private void chooseAlbum() {
        final List<Long> ids = new ArrayList<>();
        List<String> names = new ArrayList<>();
        ids.add(Long.MIN_VALUE);
        names.add("All photos  (" + all.size() + ")");
        for (Map.Entry<Long, String> e : buckets.entrySet()) {
            ids.add(e.getKey());
            Integer n = bucketCounts.get(e.getKey());
            names.add(e.getValue() + "  (" + (n == null ? 0 : n) + ")");
        }
        new AlertDialog.Builder(this)
                .setTitle("Album")
                .setSingleChoiceItems(names.toArray(new String[0]),
                        Math.max(0, ids.indexOf(bucketFilter)),
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which) {
                                d.dismiss();
                                bucketFilter = ids.get(which);
                                applyFilter();
                                grid.setSelection(0);
                            }
                        })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void toggle(Item it) {
        if (selected.remove(it.id)) {
            for (int i = 0; i < selectedOrder.size(); i++) {
                if (selectedOrder.get(i).id == it.id) {
                    selectedOrder.remove(i);
                    break;
                }
            }
        } else {
            selected.add(it.id);
            selectedOrder.add(it);
        }
        updateCount();
    }

    private void toggleAllShown() {
        boolean allIn = !shown.isEmpty();
        for (Item it : shown) {
            if (!selected.contains(it.id)) {
                allIn = false;
                break;
            }
        }
        if (allIn) {
            for (Item it : shown) {
                if (selected.contains(it.id)) toggle(it);
            }
        } else {
            for (Item it : shown) {
                if (!selected.contains(it.id)) toggle(it);
            }
        }
        gridAdapter.notifyDataSetChanged();
    }

    private void updateCount() {
        if (countView == null || state != STATE_GRID) return;
        int n = selectedOrder.size();
        if (all.isEmpty() && n == 0) {
            countView.setText(hasMediaAccess() ? "No photos found" : "");
        } else {
            countView.setText(n == 0 ? "Tap photos to choose them"
                    : n + (n == 1 ? " photo chosen" : " photos chosen"));
        }
        nextButton.setEnabled(n > 0);
        nextButton.setAlpha(n > 0 ? 1f : 0.45f);
        boolean allIn = !shown.isEmpty();
        for (Item it : shown) {
            if (!selected.contains(it.id)) {
                allIn = false;
                break;
            }
        }
        selectAll.setText(allIn ? "Clear" : "Select all");
    }

    private final class GridAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return shown.size();
        }

        @Override
        public Object getItem(int i) {
            return shown.get(i);
        }

        @Override
        public long getItemId(int i) {
            return shown.get(i).id;
        }

        @Override
        public View getView(int position, View view, ViewGroup parent) {
            Cell cell = view instanceof Cell ? (Cell) view : new Cell();
            final Item it = shown.get(position);
            cell.bind(it);
            cell.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggle(it);
                    ((Cell) v).bind(it);
                }
            });
            return cell;
        }
    }

    /** A square photo in the grid, with a tick when chosen. */
    private final class Cell extends FrameLayout {
        final ImageView image = new ImageView(StampPhotosActivity.this);
        final TextView tick = Ui.text(StampPhotosActivity.this, "", 14, 0xFF1A1300, true);
        final TextView length = Ui.text(StampPhotosActivity.this, "", 11, 0xFFFFFFFF, true);
        long boundId = -2;

        Cell() {
            super(StampPhotosActivity.this);
            setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    cellPx));
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackgroundColor(Ui.PANEL_HI);
            addView(image, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            int s = Ui.dp(StampPhotosActivity.this, 24);
            tick.setGravity(Gravity.CENTER);
            LayoutParams lp = new LayoutParams(s, s, Gravity.TOP | Gravity.END);
            int m = Ui.dp(StampPhotosActivity.this, 6);
            lp.setMargins(m, m, m, m);
            addView(tick, lp);
            int q = Ui.dp(StampPhotosActivity.this, 5);
            length.setBackground(Ui.round(0x99000000, Ui.dp(StampPhotosActivity.this, 6)));
            length.setPadding(q, q / 5, q, q / 5);
            LayoutParams llp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.START);
            llp.setMargins(m, m, m, m);
            addView(length, llp);
        }

        @Override
        protected void onMeasure(int w, int h) {
            super.onMeasure(w, w);
        }

        void bind(Item it) {
            length.setVisibility(it.video ? VISIBLE : GONE);
            length.setText("\u25B6 " + PhotoInfo.duration(it.durationMs));
            boolean on = selected.contains(it.id);
            image.setAlpha(on ? 0.62f : 1f);
            if (on) {
                tick.setText("✓");
                tick.setBackground(Ui.round(Ui.ACCENT, Ui.dp(StampPhotosActivity.this, 12)));
            } else {
                tick.setText("");
                android.graphics.drawable.GradientDrawable ring = Ui.round(0x33000000,
                        Ui.dp(StampPhotosActivity.this, 12));
                ring.setStroke(Ui.dp(StampPhotosActivity.this, 2), 0xEEFFFFFF);
                tick.setBackground(ring);
            }
            if (boundId == it.id) return;
            boundId = it.id;
            loadThumb(it, image);
        }
    }

    private void loadThumb(final Item it, final ImageView into) {
        final long key = it.id >= 0 ? it.id : it.uri.hashCode();
        into.setTag(key);
        Bitmap b = cache.get(key);
        if (b != null) {
            into.setImageBitmap(b);
            return;
        }
        into.setImageDrawable(null);
        final int px = Math.max(160, Math.min(320, cellPx));
        thumbs.execute(new Runnable() {
            @Override
            public void run() {
                Object tag = into.getTag();
                if (!(tag instanceof Long) || (Long) tag != key) return;
                Bitmap t = null;
                try {
                    t = getContentResolver().loadThumbnail(it.uri, new Size(px, px), null);
                } catch (Exception | OutOfMemoryError ignored) {
                }
                if (t == null) return;
                final Bitmap done = t;
                cache.put(key, done);
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        Object now = into.getTag();
                        if (now instanceof Long && (Long) now == key) into.setImageBitmap(done);
                    }
                });
            }
        });
    }

    // ------------------------------------------------------------------ step 2: review

    private void showReview() {
        state = STATE_REVIEW;
        titleView.setText(selectedOrder.size() == 1 ? "1 item"
                : selectedOrder.size() + " items");
        jobs.clear();
        for (Item it : selectedOrder) {
            Job j = new Job();
            j.item = it;
            jobs.add(j);
        }
        content.removeAllViews();
        LinearLayout col = Ui.column(this);

        ListView list = new ListView(this);
        list.setDivider(new android.graphics.drawable.ColorDrawable(0));
        list.setDividerHeight(Ui.dp(this, 8));
        list.setSelector(new android.graphics.drawable.ColorDrawable(0));
        int pad = Ui.dp(this, 14);
        list.setPadding(pad, 0, pad, pad);
        list.setClipToPadding(false);
        list.addHeaderView(reviewHeader(), null, false);
        reviewAdapter = new ReviewAdapter();
        list.setAdapter(reviewAdapter);
        col.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0,
                1f));

        LinearLayout bar = Ui.column(this);
        bar.setBackgroundColor(Ui.PANEL);
        bar.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 12));
        TextView go = Ui.button(this, jobs.size() == 1 ? "Add stamp to 1 item"
                : "Add stamp to " + jobs.size() + " items", true);
        go.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startWork();
            }
        });
        bar.addView(go, Ui.fill());
        col.addView(bar, Ui.fill());
        content.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        readJobs();
    }

    private TextView batchSub, posSub;
    private Switch sitePosSwitch;

    private View reviewHeader() {
        LinearLayout h = Ui.column(this);
        h.setPadding(0, 0, 0, Ui.dp(this, 4));

        LinearLayout row = settingRow(h);
        batchSub = rowLabels(row, "Project name on the stamp", "");
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                chooseProject(null);
            }
        });

        LinearLayout row2 = settingRow(h);
        rowLabels(row2, "Photos with no location in them",
                "Use the chosen site's position on the stamp");
        sitePosSwitch = new Switch(this);
        sitePosSwitch.setChecked(prefs.getB(KEY_SITE_POS, false));
        sitePosSwitch.setClickable(false);
        row2.addView(sitePosSwitch);
        row2.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean on = !sitePosSwitch.isChecked();
                sitePosSwitch.setChecked(on);
                prefs.setB(KEY_SITE_POS, on);
                reviewAdapter.notifyDataSetChanged();
            }
        });

        LinearLayout row3 = settingRow(h);
        posSub = rowLabels(row3, "Where the stamp goes", Prefs.PLACE_NAMES[prefs.place()]);
        row3.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                new AlertDialog.Builder(StampPhotosActivity.this)
                        .setTitle("Where the stamp goes")
                        .setSingleChoiceItems(Prefs.PLACE_NAMES, prefs.place(),
                                new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface d, int which) {
                                        d.dismiss();
                                        prefs.setI(Prefs.PLACE9, which);
                                        posSub.setText(Prefs.PLACE_NAMES[which]);
                                    }
                                })
                        .setNegativeButton("Cancel", null)
                        .show();
            }
        });

        TextView note = Ui.text(this, "The text size, colour and which lines show come from "
                + "Settings. Your original photos stay as they are; the stamped copies are saved "
                + "in DCIM/SiteStamp, in each project's folder. Tap a photo below to give it a "
                + "different project.", 13, Ui.DIM, false);
        h.addView(note, Ui.margins(Ui.fill(), Ui.dp(this, 2), Ui.dp(this, 6), Ui.dp(this, 2),
                Ui.dp(this, 8)));
        updateBatchLabel();
        return h;
    }

    private LinearLayout settingRow(LinearLayout into) {
        LinearLayout row = Ui.row(this);
        row.setBackground(Ui.round(Ui.PANEL, Ui.dp(this, 12)));
        int p = Ui.dp(this, 14);
        row.setPadding(p, Ui.dp(this, 11), p, Ui.dp(this, 11));
        row.setMinimumHeight(Ui.dp(this, 56));
        into.addView(row, Ui.margins(Ui.fill(), 0, 0, 0, Ui.dp(this, 6)));
        return row;
    }

    private TextView rowLabels(LinearLayout row, String title, String sub) {
        LinearLayout col = Ui.column(this);
        col.addView(Ui.text(this, title, 15, Ui.TEXT, false));
        TextView s = Ui.text(this, sub, 13, Ui.ACCENT_TEXT, false);
        col.addView(s);
        row.addView(col, Ui.weight());
        return s;
    }

    private void updateBatchLabel() {
        if (batchSub == null) return;
        batchSub.setText(choiceName(batchChoice, true));
    }

    private String choiceName(String choice, boolean forAll) {
        if (AUTO.equals(choice)) {
            return forAll ? "Automatic: found from each photo's location"
                    : "Automatic from its location";
        }
        if (NONE.equals(choice)) return "No project name";
        Project p = find(choice);
        return p == null ? "No project name" : p.name;
    }

    /** @param job the photo to change, or null to change the choice for all photos */
    private void chooseProject(final Job job) {
        final List<String> ids = new ArrayList<>();
        List<String> names = new ArrayList<>();
        if (job != null) {
            ids.add("");
            names.add("Same as all photos (" + choiceName(batchChoice, false) + ")");
        }
        ids.add(AUTO);
        names.add("Automatic: from the photo's location");
        for (Project p : projects) {
            ids.add(p.id);
            names.add(p.name);
        }
        ids.add(NONE);
        names.add("No project name");
        String current = job == null ? batchChoice : job.override == null ? "" : job.override;
        new AlertDialog.Builder(this)
                .setTitle(job == null ? "Project name for all photos" : "Project for this photo")
                .setSingleChoiceItems(names.toArray(new String[0]),
                        Math.max(0, ids.indexOf(current)),
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which) {
                                d.dismiss();
                                String id = ids.get(which);
                                if (job == null) {
                                    batchChoice = id;
                                    prefs.setS(KEY_BATCH, id);
                                    updateBatchLabel();
                                } else {
                                    job.override = id.isEmpty() ? null : id;
                                }
                                reviewAdapter.notifyDataSetChanged();
                            }
                        })
                .setNegativeButton("Cancel", null)
                .show();
        if (projects.isEmpty()) {
            Toast.makeText(this, "No sites are saved yet. Add them with the pin icon on the "
                    + "camera screen.", Toast.LENGTH_LONG).show();
        }
    }

    private Project find(String id) {
        for (Project p : projects) {
            if (p.id.equals(id)) return p;
        }
        return null;
    }

    /** The project a photo will get, after its own choice and the choice for all photos. */
    private Project projectFor(Job j) {
        String c = j.override != null ? j.override : batchChoice;
        if (AUTO.equals(c)) return j.found;
        if (NONE.equals(c)) return null;
        return find(c);
    }

    private boolean isAutomatic(Job j) {
        return AUTO.equals(j.override != null ? j.override : batchChoice);
    }

    /** Reads the date and position inside each picked photo, in the background. */
    private void readJobs() {
        final List<Job> list = new ArrayList<>(jobs);
        final List<Project> sites = new ArrayList<>(projects);
        loader.execute(new Runnable() {
            @Override
            public void run() {
                SiteMatcher matcher = new SiteMatcher();
                for (final Job j : list) {
                    readPhoto(j);
                    if (j.hasGps) {
                        matcher.reset();
                        SiteMatcher.Result r = matcher.update(sites, j.lat, j.lon);
                        j.found = r.project;
                        j.foundM = r.distanceM;
                    } else {
                        j.found = null;
                    }
                    j.read = true;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (reviewAdapter != null) reviewAdapter.notifyDataSetChanged();
                        }
                    });
                }
            }
        });
    }

    /** Opens the photo itself, asking for the version with its location kept when allowed. */
    private ParcelFileDescriptor openPhoto(Uri uri) throws IOException {
        ContentResolver cr = getContentResolver();
        if (locationAccess() && MediaStore.AUTHORITY.equals(uri.getAuthority())) {
            try {
                ParcelFileDescriptor fd = cr.openFileDescriptor(
                        MediaStore.setRequireOriginal(uri), "r");
                if (fd != null) return fd;
            } catch (SecurityException | UnsupportedOperationException
                    | IllegalArgumentException | IOException ignored) {
                // Fall back to the normal copy, which has the location removed.
            }
        }
        ParcelFileDescriptor fd = cr.openFileDescriptor(uri, "r");
        if (fd == null) throw new IOException("The photo could not be opened");
        return fd;
    }

    private void readPhoto(Job j) {
        if (j.item.video) {
            readVideo(j);
            return;
        }
        Item it = j.item;
        long exifTime = -1;
        try (ParcelFileDescriptor fd = openPhoto(it.uri)) {
            ExifInterface ex = new ExifInterface(fd.getFileDescriptor());
            double[] ll = ex.getLatLong();
            if (PhotoInfo.usablePosition(ll)) {
                j.hasGps = true;
                j.lat = ll[0];
                j.lon = ll[1];
                double alt = ex.getAltitude(Double.NaN);
                j.hasAlt = !Double.isNaN(alt);
                j.alt = j.hasAlt ? alt : 0;
            }
            exifTime = PhotoInfo.exifTime(
                    ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
                    ex.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL),
                    TimeZone.getDefault());
        } catch (Exception ignored) {
            // No details: the photo is still stamped, with what is known.
        }
        if (it.taken <= 0 && it.modified <= 0) fillDatesFromStore(it);
        if (it.taken > 0) {
            j.time = it.taken;
            j.timeKnown = true;
        } else if (exifTime > 0) {
            j.time = exifTime;
            j.timeKnown = true;
        } else if (it.modified > 0) {
            j.time = it.modified;
            j.timeKnown = true;
        } else {
            j.time = System.currentTimeMillis();
            j.timeKnown = false;
        }
    }

    /** Reads a video's own position, date and length. */
    private void readVideo(Job j) {
        Item it = j.item;
        long videoTime = -1;
        MediaMetadataRetriever mr = new MediaMetadataRetriever();
        try (ParcelFileDescriptor fd = openPhoto(it.uri)) {
            mr.setDataSource(fd.getFileDescriptor());
            double[] ll = PhotoInfo.iso6709(
                    mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION));
            if (ll != null) {
                j.hasGps = true;
                j.lat = ll[0];
                j.lon = ll[1];
            }
            videoTime = PhotoInfo.videoTime(
                    mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE));
            String d = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (d != null && it.durationMs <= 0) it.durationMs = Long.parseLong(d.trim());
        } catch (Exception ignored) {
            // No details: the video is still stamped, with what is known.
        } finally {
            try {
                mr.release();
            } catch (Exception ignored) {
            }
        }
        if (it.taken <= 0 && it.modified <= 0) fillDatesFromStore(it);
        if (videoTime > 0) {
            j.time = videoTime;
            j.timeKnown = true;
        } else if (it.taken > 0) {
            j.time = it.taken;
            j.timeKnown = true;
        } else if (it.modified > 0) {
            j.time = it.modified;
            j.timeKnown = true;
        } else {
            j.time = System.currentTimeMillis();
            j.timeKnown = false;
        }
    }

    /** For shared photos: ask the gallery when the photo was taken. */
    private void fillDatesFromStore(Item it) {
        String[] cols = {MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED};
        try (Cursor c = getContentResolver().query(it.uri, cols, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int t = c.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN);
                int m = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED);
                if (t >= 0 && !c.isNull(t)) it.taken = c.getLong(t);
                if (m >= 0 && !c.isNull(m)) it.modified = c.getLong(m) * 1000L;
            }
        } catch (RuntimeException ignored) {
        }
    }

    private final class ReviewAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return jobs.size();
        }

        @Override
        public Object getItem(int i) {
            return jobs.get(i);
        }

        @Override
        public long getItemId(int i) {
            return i;
        }

        @Override
        public View getView(int position, View view, ViewGroup parent) {
            Row row = view instanceof Row ? (Row) view : new Row();
            final Job j = jobs.get(position);
            row.bind(j);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (state == STATE_REVIEW) chooseProject(j);
                }
            });
            return row;
        }
    }

    /** One photo in the review list: a thumbnail and what its stamp will say. */
    private final class Row extends LinearLayout {
        final ImageView image = new ImageView(StampPhotosActivity.this);
        final TextView project = Ui.text(StampPhotosActivity.this, "", 15, Ui.TEXT, true);
        final TextView when = Ui.text(StampPhotosActivity.this, "", 13, Ui.DIM, false);
        final TextView where = Ui.text(StampPhotosActivity.this, "", 13, Ui.DIM, false);

        Row() {
            super(StampPhotosActivity.this);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setBackground(Ui.round(Ui.PANEL, Ui.dp(StampPhotosActivity.this, 12)));
            int p = Ui.dp(StampPhotosActivity.this, 10);
            setPadding(p, p, p, p);
            setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            int s = Ui.dp(StampPhotosActivity.this, 64);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackground(Ui.round(Ui.PANEL_HI, Ui.dp(StampPhotosActivity.this, 8)));
            image.setClipToOutline(true);
            addView(image, new LayoutParams(s, s));
            LinearLayout col = Ui.column(StampPhotosActivity.this);
            col.setPadding(Ui.dp(StampPhotosActivity.this, 12), 0, 0, 0);
            col.addView(project);
            col.addView(when);
            col.addView(where);
            addView(col, Ui.weight());
        }

        void bind(Job j) {
            loadThumb(j.item, image);
            if (!j.read) {
                project.setText("Reading the photo…");
                project.setTextColor(Ui.DIM);
                when.setText("");
                where.setText("");
                return;
            }
            Project p = projectFor(j);
            boolean auto = isAutomatic(j);
            if (j.result != null) {
                project.setText(j.result);
                project.setTextColor(j.result.startsWith("Saved") ? Ui.GREEN : Ui.RED);
            } else if (p != null) {
                project.setText(p.name + (auto ? "" : "  ·  chosen"));
                project.setTextColor(auto ? Ui.GREEN : Ui.ACCENT_TEXT);
            } else if (auto && !j.hasGps) {
                project.setText("No project name: no location saved in it");
                project.setTextColor(Ui.ACCENT_TEXT);
            } else if (auto) {
                project.setText("No project name: not taken on a saved site");
                project.setTextColor(Ui.DIM);
            } else {
                project.setText("No project name");
                project.setTextColor(Ui.DIM);
            }
            String date = StampText.date(prefs.getI(Prefs.DATE_PATTERN, 0), j.time,
                    TimeZone.getDefault());
            String kind = j.item.video ? "Video " + PhotoInfo.duration(j.item.durationMs)
                    + "  \u00B7  " : "";
            when.setText(kind + (j.timeKnown ? date : date + "  (no date found: now is used)"));
            if (j.hasGps) {
                String d = auto && p != null ? "  ·  " + Geo.distanceLabel(j.foundM)
                        + " from the site centre" : "";
                where.setText(Geo.decimal(j.lat, j.lon) + d);
            } else if (p != null && prefs.getB(KEY_SITE_POS, false)) {
                where.setText("Site position: " + Geo.decimal(p.lat, p.lon));
            } else {
                where.setText("No location saved in it");
            }
        }
    }

    // ------------------------------------------------------------------ step 3: stamping

    private TextView workText;
    private ProgressBar workBar;
    private TextView workButton;

    private void startWork() {
        for (Job j : jobs) {
            if (!j.read) {
                Toast.makeText(this, "Still reading them. One moment.",
                        Toast.LENGTH_SHORT).show();
                return;
            }
        }
        state = STATE_WORK;
        cancel.set(false);
        content.removeAllViews();
        LinearLayout box = Ui.column(this);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = Ui.dp(this, 28);
        box.setPadding(pad, pad, pad, pad);
        workText = Ui.text(this, "Starting…", 16, Ui.TEXT, true);
        workText.setGravity(Gravity.CENTER);
        box.addView(workText, Ui.fill());
        workBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        workBar.setMax(jobs.size());
        box.addView(workBar, Ui.margins(Ui.fill(), 0, Ui.dp(this, 18), 0, Ui.dp(this, 18)));
        workButton = Ui.button(this, "Stop", false);
        workButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cancel.set(true);
                workButton.setEnabled(false);
                workButton.setText("Stopping…");
            }
        });
        box.addView(workButton, Ui.fill());
        content.addView(box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // Everything the background work needs is fixed now, so changes later cannot mix in.
        final List<Job> list = new ArrayList<>(jobs);
        final List<Project> chosen = new ArrayList<>();
        for (Job j : list) chosen.add(projectFor(j) == null ? null : projectFor(j).copy());
        final StampText.Options options = prefs.options();
        final StampRenderer.Style style = prefs.style();
        final boolean sitePos = prefs.getB(KEY_SITE_POS, false);
        worker.execute(new Runnable() {
            @Override
            public void run() {
                stampAll(list, chosen, options, style, sitePos);
            }
        });
    }

    private void stampAll(List<Job> list, List<Project> chosen, StampText.Options options,
            StampRenderer.Style style, boolean sitePos) {
        Map<String, String> addresses = new HashMap<>();
        int ok = 0, failed = 0, i = 0;
        for (; i < list.size() && !cancel.get(); i++) {
            final int n = i + 1;
            final int total = list.size();
            main.post(new Runnable() {
                @Override
                public void run() {
                    workText.setText("Adding the stamp to item " + n + " of " + total + "\u2026");
                    workBar.setProgress(n - 1);
                }
            });
            Job j = list.get(i);
            Project p = chosen.get(i);
            try {
                if (j.item.video) {
                    stampVideo(j, p, options, style, sitePos, addresses, n, total);
                } else {
                    stampOne(j, p, options, style, sitePos, addresses);
                }
                j.result = "Saved in " + Names.folder(p);
                ok++;
            } catch (Exception | OutOfMemoryError e) {
                String why = e.getMessage();
                j.result = e instanceof OutOfMemoryError
                        ? "Not stamped: too large for the phone's memory"
                        : j.item.video && why != null ? "Not stamped: " + why
                        : "Not stamped: it could not be read";
                failed++;
            }
        }
        final int done = ok, bad = failed, skipped = list.size() - i;
        main.post(new Runnable() {
            @Override
            public void run() {
                finishWork(done, bad, skipped);
            }
        });
    }

    private void stampOne(Job j, Project p, StampText.Options options,
            StampRenderer.Style style, boolean sitePos, Map<String, String> addresses)
            throws IOException {
        StampText.Fix fix = new StampText.Fix();
        if (j.hasGps) {
            fix.has = true;
            fix.lat = j.lat;
            fix.lon = j.lon;
            fix.hasAlt = j.hasAlt;
            fix.alt = j.alt;
        } else if (p != null && sitePos) {
            fix.has = true;
            fix.lat = p.lat;
            fix.lon = p.lon;
        }
        if (fix.has && options.showAddress) fix.address = address(fix.lat, fix.lon, addresses);

        PhotoSaver.Request r = new PhotoSaver.Request();
        byte[] bytes;
        int width, height;
        try (ParcelFileDescriptor fd = openPhoto(j.item.uri)) {
            ExifInterface ex = new ExifInterface(fd.getFileDescriptor());
            r.original = ex;
            r.rotation = ex.getRotationDegrees();
            r.flip = ex.isFlipped();
        }
        bytes = readAll(j.item.uri);
        final byte[] originalBytes = bytes;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        width = bounds.outWidth;
        height = bounds.outHeight;
        if (width <= 0 || height <= 0) throw new IOException("Not a picture this phone can read");

        r.jpeg = bytes;
        r.startSample = PhotoInfo.sampleFor(width, height);
        r.lines = StampText.build(options, p, fix, j.time, TimeZone.getDefault());
        r.style = style;
        r.fix = j.hasGps ? fix : null;
        r.project = p;
        r.timeMs = j.time;
        Uri stamped = PhotoSaver.save(getApplicationContext(), r);
        File clean = prefs.getB(Prefs.KEEP_CLEAN, true)
                ? StampLog.keepBytes(getApplicationContext(), originalBytes, false) : null;
        log(j, p, fix, stamped, clean);
    }

    /** Writes down what was stamped, so the stamp can be removed later. */
    private void log(Job j, Project p, StampText.Fix fix, Uri stamped, File clean) {
        StampLog.Entry e = new StampLog.Entry();
        e.video = j.item.video;
        e.stamped = stamped.toString();
        e.clean = clean == null ? "" : clean.getAbsolutePath();
        e.original = j.item.uri.toString();
        e.project = p;
        e.timeMs = j.time;
        if (j.hasGps) e.setFix(fix);
        StampLog.put(getApplicationContext(), e);
    }

    private void stampVideo(Job j, Project p, StampText.Options options,
            StampRenderer.Style style, boolean sitePos, Map<String, String> addresses,
            final int n, final int total) throws IOException {
        StampText.Fix fix = new StampText.Fix();
        if (j.hasGps) {
            fix.has = true;
            fix.lat = j.lat;
            fix.lon = j.lon;
        } else if (p != null && sitePos) {
            fix.has = true;
            fix.lat = p.lat;
            fix.lon = p.lon;
        }
        if (fix.has && options.showAddress) fix.address = address(fix.lat, fix.lon, addresses);
        VideoStamper.Spec spec = new VideoStamper.Spec();
        spec.options = options;
        spec.style = style;
        spec.project = p;
        spec.fix = fix;
        spec.startMs = j.time;
        File out = new File(getCacheDir(), "stamping_gallery_" + System.nanoTime() + ".mp4");
        try {
            VideoStamper.run(this, j.item.uri, out, spec, new VideoStamper.Progress() {
                @Override
                public void onProgress(int percent) {
                    if (workText != null && state == STATE_WORK) {
                        workText.setText("Adding the stamp to video " + n + " of " + total
                                + "\u2026  " + percent + "%");
                    }
                }
            }, cancel);
            Uri stamped = Gallery.put(getApplicationContext(), out, true,
                    PhotoSaver.relativePath(p), Gallery.fileName(p, j.time, true), j.time);
            File clean = null;
            if (prefs.getB(Prefs.KEEP_CLEAN, true)) {
                // Read through the original, so the kept copy still has its location.
                try (ParcelFileDescriptor fd = openPhoto(j.item.uri);
                        InputStream in = new java.io.FileInputStream(fd.getFileDescriptor())) {
                    clean = StampLog.keepStream(getApplicationContext(), in, true);
                }
            }
            log(j, p, fix, stamped, clean);
        } finally {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
        }
    }

    private byte[] readAll(Uri uri) throws IOException {
        try (ParcelFileDescriptor fd = openPhoto(uri);
                InputStream in = new java.io.FileInputStream(fd.getFileDescriptor())) {
            if (in == null) throw new IOException("The photo could not be opened");
            ByteArrayOutputStream out = new ByteArrayOutputStream(4 * 1024 * 1024);
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    /** Street address for a position, looked up once per area of about 200 m. */
    private String address(double lat, double lon, Map<String, String> cache) {
        String key = Math.round(lat * 500) + "," + Math.round(lon * 500);
        if (cache.containsKey(key)) return cache.get(key);
        String found = "";
        if (Geocoder.isPresent()) {
            try {
                @SuppressWarnings("deprecation")
                List<Address> list = new Geocoder(this, Locale.getDefault())
                        .getFromLocation(lat, lon, 1);
                if (list != null && !list.isEmpty()) found = LocationTracker.format(list.get(0));
            } catch (Exception ignored) {
                // No internet: the stamp has no address line.
            }
        }
        cache.put(key, found);
        return found;
    }

    private void finishWork(int ok, int failed, int skipped) {
        if (isFinishing() || isDestroyed()) return;
        workBar.setProgress(ok + failed);
        StringBuilder sb = new StringBuilder();
        sb.append(ok == 1 ? "1 item stamped." : ok + " items stamped.");
        if (failed > 0) sb.append("\n").append(failed).append(failed == 1
                ? " item could not be stamped." : " items could not be stamped.");
        if (skipped > 0) sb.append("\n").append(skipped).append(" not done (stopped).");
        sb.append("\n\nThe copies are in the gallery under DCIM/SiteStamp, in each project's "
                + "folder. Your originals have not been changed. To take a stamp off again, use "
                + "Remove a stamp (picture icon on the camera screen).");
        workText.setText(sb.toString());
        workButton.setEnabled(true);
        workButton.setText(fromShare ? "Done" : "Stamp more");
        workButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (fromShare) {
                    finish();
                    return;
                }
                resetSelection();
                showGrid();
            }
        });
        state = STATE_DONE;
        if (failed > 0) {
            // Show which ones failed.
            LinearLayout box = (LinearLayout) workText.getParent();
            TextView list = Ui.button(this, "See which ones failed", false);
            list.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showResults();
                }
            });
            box.addView(list, Ui.margins(Ui.fill(), 0, Ui.dp(this, 10), 0, 0));
        }
    }

    private void resetSelection() {
        selected.clear();
        selectedOrder.clear();
        jobs.clear();
    }

    private void showResults() {
        content.removeAllViews();
        ListView list = new ListView(this);
        list.setDivider(new android.graphics.drawable.ColorDrawable(0));
        list.setDividerHeight(Ui.dp(this, 8));
        int pad = Ui.dp(this, 14);
        list.setPadding(pad, 0, pad, pad);
        list.setAdapter(reviewAdapter);
        content.addView(list, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        state = STATE_DONE;
    }

    // ------------------------------------------------------------------ shared photos

    @SuppressWarnings("deprecation")
    private static List<Uri> sharedUris(Intent intent) {
        List<Uri> out = new ArrayList<>();
        if (intent == null) return out;
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            Object u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u instanceof Uri) out.add((Uri) u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) {
                for (Uri u : list) {
                    if (u != null) out.add(u);
                }
            }
        }
        return out;
    }

    /** The gallery number in a link such as content://media/external/images/media/123. */
    private static long mediaId(Uri u) {
        if (!MediaStore.AUTHORITY.equals(u.getAuthority())) return -1;
        try {
            return ContentUris.parseId(u);
        } catch (RuntimeException e) {
            return -1;
        }
    }
}
