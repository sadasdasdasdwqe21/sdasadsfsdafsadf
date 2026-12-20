package app.sitestamp;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ContentUris;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentSender;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.ThumbnailUtils;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Takes the stamp off pictures SiteStamp stamped: the version without the stamp goes back
 * into the gallery, and the stamped one is deleted (or kept, if asked).
 *
 * This works for pictures stamped by version 1.3 or newer, because those keep a copy
 * without the stamp (or remember the gallery item they were made from). A stamp drawn into
 * a picture cannot be wiped off the pixels themselves.
 */
public final class RemoveStampActivity extends Activity {

    private static final int REQ_DELETE = 21;

    /** One stamped item and what can be done with it. */
    private static final class Row {
        StampLog.Entry entry;
        boolean stampedThere;
        boolean originalThere;
        boolean cleanThere;

        boolean removable() {
            return !StampLog.PENDING.equals(entry.status) && (cleanThere || originalThere);
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService thumbs = Executors.newFixedThreadPool(2);
    private final List<Row> rows = new ArrayList<>();
    private final Set<String> chosen = new HashSet<>();
    /** When opened from the gallery's Share button: only these gallery numbers. */
    private Set<Long> sharedIds;

    private FrameLayout content;
    private ListView list;
    private Adapter adapter;
    private TextView countView, goButton;

    @Override
    protected void onCreate(Bundle state) {
        Ui.applyTheme(this);
        super.onCreate(state);
        Ui.applyBars(this);
        sharedIds = sharedIds(getIntent());

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);
        int pad = Ui.dp(this, 16);
        TextView title = Ui.text(this, "Remove a stamp", 21, Ui.TEXT, true);
        title.setPadding(pad, Ui.dp(this, 14), pad, Ui.dp(this, 4));
        root.addView(title, Ui.fill());
        TextView hint = Ui.text(this, "Choose stamped photos or videos. The version without the "
                + "stamp goes back into the gallery, in DCIM/" + Gallery.CLEAN_ALBUM + ".", 13,
                Ui.DIM, false);
        hint.setPadding(pad, 0, pad, Ui.dp(this, 10));
        root.addView(hint, Ui.fill());

        content = new FrameLayout(this);
        list = new ListView(this);
        list.setDivider(new android.graphics.drawable.ColorDrawable(0));
        list.setDividerHeight(Ui.dp(this, 8));
        list.setSelector(new android.graphics.drawable.ColorDrawable(0));
        list.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), Ui.dp(this, 14));
        list.setClipToPadding(false);
        TextView foot = Ui.text(this, "Pictures stamped before version 1.3, or while \"Keep a "
                + "copy without the stamp\" was off in Settings, have no copy without the "
                + "stamp, so they do not show here.", 12, Ui.DIM, false);
        foot.setPadding(Ui.dp(this, 4), Ui.dp(this, 12), Ui.dp(this, 4), Ui.dp(this, 4));
        list.addFooterView(foot, null, false);
        adapter = new Adapter();
        list.setAdapter(adapter);
        content.addView(list, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                0, 1f));

        LinearLayout bar = Ui.row(this);
        bar.setBackgroundColor(Ui.PANEL);
        bar.setPadding(pad, Ui.dp(this, 10), pad, Ui.dp(this, 10));
        countView = Ui.text(this, "Loading\u2026", 15, Ui.TEXT, true);
        bar.addView(countView, Ui.weight());
        goButton = Ui.button(this, "Remove stamp", true);
        goButton.setPadding(Ui.dp(this, 20), Ui.dp(this, 11), Ui.dp(this, 20), Ui.dp(this, 11));
        goButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirm();
            }
        });
        bar.addView(goButton);
        root.addView(bar, Ui.fill());
        setContentView(root);
        load();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        worker.shutdown();
        thumbs.shutdownNow();
        main.removeCallbacksAndMessages(null);
    }

    private void load() {
        worker.execute(new Runnable() {
            @Override
            public void run() {
                final List<Row> found = new ArrayList<>();
                for (StampLog.Entry e : StampLog.all(getApplicationContext())) {
                    if (StampLog.REMOVED.equals(e.status)) continue;
                    Row r = new Row();
                    r.entry = e;
                    r.stampedThere = Gallery.exists(getApplicationContext(), e.stamped);
                    r.originalThere = Gallery.exists(getApplicationContext(), e.original);
                    r.cleanThere = e.hasClean();
                    if (!r.stampedThere && !r.cleanThere && !StampLog.PENDING.equals(e.status)) {
                        // Nothing left to work with: the stamped picture was deleted too.
                        StampLog.remove(getApplicationContext(), e.id);
                        continue;
                    }
                    if (sharedIds != null && !sharedIds.contains(idOf(e.stamped))) continue;
                    found.add(r);
                }
                Collections.sort(found, new Comparator<Row>() {
                    @Override
                    public int compare(Row a, Row b) {
                        return Long.compare(b.entry.createdMs, a.entry.createdMs);
                    }
                });
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        rows.clear();
                        rows.addAll(found);
                        chosen.clear();
                        if (sharedIds != null) {
                            for (Row r : rows) {
                                if (r.removable()) chosen.add(r.entry.id);
                            }
                        }
                        adapter.notifyDataSetChanged();
                        updateCount();
                        if (rows.isEmpty()) showEmpty();
                    }
                });
            }
        });
    }

    private void showEmpty() {
        String text = sharedIds != null
                ? "SiteStamp has no copy without the stamp for what you shared. It keeps one "
                + "only for pictures it stamped from version 1.3 on, with \"Keep a copy without "
                + "the stamp\" on in Settings."
                : "Nothing to remove yet. Pictures you stamp from now on will show here, as long "
                + "as \"Keep a copy without the stamp\" stays on in Settings.";
        TextView t = Ui.text(this, text, 15, Ui.DIM, false);
        t.setGravity(Gravity.CENTER);
        int p = Ui.dp(this, 28);
        t.setPadding(p, p, p, p);
        content.addView(t, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        list.setVisibility(View.GONE);
    }

    private void updateCount() {
        int n = chosen.size();
        countView.setText(n == 0 ? "Tap the ones to change" : n + " chosen");
        goButton.setEnabled(n > 0);
        goButton.setAlpha(n > 0 ? 1f : 0.45f);
    }

    // ---- The list ----

    private final class Adapter extends BaseAdapter {
        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Object getItem(int i) {
            return rows.get(i);
        }

        @Override
        public long getItemId(int i) {
            return i;
        }

        @Override
        public View getView(int position, View view, ViewGroup parent) {
            Line line = view instanceof Line ? (Line) view : new Line();
            final Row r = rows.get(position);
            line.bind(r);
            line.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (!r.removable()) return;
                    if (!chosen.remove(r.entry.id)) chosen.add(r.entry.id);
                    ((Line) v).bind(r);
                    updateCount();
                }
            });
            return line;
        }
    }

    private final class Line extends LinearLayout {
        final ImageView image = new ImageView(RemoveStampActivity.this);
        final TextView name = Ui.text(RemoveStampActivity.this, "", 15, Ui.TEXT, true);
        final TextView when = Ui.text(RemoveStampActivity.this, "", 13, Ui.DIM, false);
        final TextView what = Ui.text(RemoveStampActivity.this, "", 13, Ui.DIM, false);
        final TextView tick = Ui.text(RemoveStampActivity.this, "", 14, 0xFF1A1300, true);
        String boundId;

        Line() {
            super(RemoveStampActivity.this);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setBackground(Ui.round(Ui.PANEL, Ui.dp(RemoveStampActivity.this, 12)));
            int p = Ui.dp(RemoveStampActivity.this, 10);
            setPadding(p, p, p, p);
            setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            int s = Ui.dp(RemoveStampActivity.this, 64);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackground(Ui.round(Ui.PANEL_HI, Ui.dp(RemoveStampActivity.this, 8)));
            image.setClipToOutline(true);
            addView(image, new LayoutParams(s, s));
            LinearLayout col = Ui.column(RemoveStampActivity.this);
            col.setPadding(Ui.dp(RemoveStampActivity.this, 12), 0, Ui.dp(RemoveStampActivity.this, 8),
                    0);
            col.addView(name);
            col.addView(when);
            col.addView(what);
            addView(col, Ui.weight());
            int t = Ui.dp(RemoveStampActivity.this, 26);
            tick.setGravity(Gravity.CENTER);
            addView(tick, new LayoutParams(t, t));
        }

        void bind(Row r) {
            StampLog.Entry e = r.entry;
            name.setText((e.video ? "Video  \u00B7  " : "Photo  \u00B7  ")
                    + (e.project == null || StampText.blank(e.project.name) ? "No project name"
                    : e.project.name));
            when.setText(StampText.date(0, e.timeMs, TimeZone.getDefault()));
            boolean can = r.removable();
            if (StampLog.PENDING.equals(e.status)) {
                what.setText("The stamp is still being added");
                what.setTextColor(Ui.DIM);
            } else if (!can) {
                what.setText("No copy without the stamp was kept");
                what.setTextColor(Ui.DIM);
            } else if (!r.stampedThere) {
                what.setText("Stamped one already deleted: the clean one can be put back");
                what.setTextColor(Ui.ACCENT_TEXT);
            } else {
                what.setText(r.originalThere ? "Original is still in your gallery"
                        : "Clean copy kept");
                what.setTextColor(Ui.GREEN);
            }
            setAlpha(can ? 1f : 0.55f);
            boolean on = chosen.contains(e.id);
            if (on) {
                tick.setText("\u2713");
                tick.setBackground(Ui.round(Ui.ACCENT, Ui.dp(RemoveStampActivity.this, 13)));
            } else {
                tick.setText("");
                android.graphics.drawable.GradientDrawable ring = Ui.round(0,
                        Ui.dp(RemoveStampActivity.this, 13));
                ring.setStroke(Ui.dp(RemoveStampActivity.this, 2), can ? Ui.DIM : 0);
                tick.setBackground(ring);
            }
            if (!e.id.equals(boundId)) {
                boundId = e.id;
                thumb(r, image);
            }
        }
    }

    private void thumb(final Row r, final ImageView into) {
        final String id = r.entry.id;
        into.setTag(id);
        into.setImageDrawable(null);
        thumbs.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap b = null;
                Size size = new Size(200, 200);
                try {
                    if (r.stampedThere) {
                        b = getContentResolver().loadThumbnail(Uri.parse(r.entry.stamped), size,
                                null);
                    } else if (r.cleanThere && r.entry.video) {
                        b = ThumbnailUtils.createVideoThumbnail(r.entry.cleanFile(), size, null);
                    } else if (r.cleanThere) {
                        BitmapFactory.Options o = new BitmapFactory.Options();
                        o.inSampleSize = 16;
                        b = BitmapFactory.decodeFile(r.entry.clean, o);
                    }
                } catch (Exception | OutOfMemoryError ignored) {
                }
                final Bitmap done = b;
                if (done == null) return;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (id.equals(into.getTag())) into.setImageBitmap(done);
                    }
                });
            }
        });
    }

    // ---- Removing ----

    private void confirm() {
        final List<Row> picked = new ArrayList<>();
        for (Row r : rows) {
            if (chosen.contains(r.entry.id) && r.removable()) picked.add(r);
        }
        if (picked.isEmpty()) return;
        String n = picked.size() == 1 ? "1 item" : picked.size() + " items";
        new AlertDialog.Builder(this)
                .setTitle("Remove the stamp from " + n + "?")
                .setMessage("The version without the stamp goes back into the gallery (in DCIM/"
                        + Gallery.CLEAN_ALBUM + "), unless the original is still there. The "
                        + "stamped version is deleted, or you can keep both.")
                .setPositiveButton("Remove stamp", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        run(picked, true);
                    }
                })
                .setNeutralButton("Keep both", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        run(picked, false);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void run(final List<Row> picked, final boolean deleteStamped) {
        goButton.setEnabled(false);
        countView.setText("Working\u2026");
        worker.execute(new Runnable() {
            @Override
            public void run() {
                int restored = 0, kept = 0, failed = 0;
                final List<Uri> mustAsk = new ArrayList<>();
                for (Row r : picked) {
                    StampLog.Entry e = r.entry;
                    try {
                        if (r.originalThere) {
                            // The gallery still has the picture without the stamp.
                            kept++;
                        } else if (r.cleanThere) {
                            Gallery.put(getApplicationContext(), e.cleanFile(), e.video,
                                    Gallery.cleanPath(e.project),
                                    Gallery.fileName(e.project, e.timeMs, e.cleanFile()), e.timeMs);
                            restored++;
                        } else {
                            failed++;
                            continue;
                        }
                        if (deleteStamped && r.stampedThere && !delete(Uri.parse(e.stamped))) {
                            mustAsk.add(Uri.parse(e.stamped));
                        }
                        File clean = e.cleanFile();
                        if (clean != null) {
                            //noinspection ResultOfMethodCallIgnored
                            clean.delete();
                        }
                        StampLog.remove(getApplicationContext(), e.id);
                    } catch (Exception ex) {
                        failed++;
                    }
                }
                final int a = restored, b = kept, c = failed;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        done(a, b, c, mustAsk);
                    }
                });
            }
        });
    }

    /** Deletes a stamped picture SiteStamp made. @return false when Android must ask first */
    private boolean delete(Uri uri) {
        try {
            getContentResolver().delete(uri, null, null);
            return true;
        } catch (SecurityException e) {
            return false;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private void done(int restored, int kept, int failed, List<Uri> mustAsk) {
        StringBuilder sb = new StringBuilder();
        if (restored > 0) {
            sb.append(restored == 1 ? "1 put back without the stamp."
                    : restored + " put back without the stamp.");
        }
        if (kept > 0) {
            if (sb.length() > 0) sb.append(" ");
            sb.append(kept == 1 ? "1 original was still in the gallery."
                    : kept + " originals were still in the gallery.");
        }
        if (failed > 0) {
            if (sb.length() > 0) sb.append(" ");
            sb.append(failed).append(" could not be done.");
        }
        Toast.makeText(this, sb.toString(), Toast.LENGTH_LONG).show();
        if (!mustAsk.isEmpty() && Build.VERSION.SDK_INT >= 30) {
            // Android asks before an app deletes gallery items it no longer owns.
            try {
                PendingIntent pi = MediaStore.createDeleteRequest(getContentResolver(), mustAsk);
                startIntentSenderForResult(pi.getIntentSender(), REQ_DELETE, null, 0, 0, 0);
            } catch (IntentSender.SendIntentException | RuntimeException e) {
                Toast.makeText(this, "Delete the stamped versions in the gallery yourself.",
                        Toast.LENGTH_LONG).show();
            }
        } else if (!mustAsk.isEmpty()) {
            Toast.makeText(this, "Delete the stamped versions in the gallery yourself.",
                    Toast.LENGTH_LONG).show();
        }
        if (sharedIds != null && mustAsk.isEmpty()) {
            finish();
            return;
        }
        content.removeAllViews();
        list.setVisibility(View.VISIBLE);
        content.addView(list, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        load();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQ_DELETE && sharedIds != null) finish();
    }

    // ---- Opened from the gallery's Share button ----

    @SuppressWarnings("deprecation")
    private static Set<Long> sharedIds(Intent intent) {
        if (intent == null) return null;
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Object u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u instanceof Uri) uris.add((Uri) u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Uri> l = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (l != null) uris.addAll(l);
        } else {
            return null;
        }
        Set<Long> ids = new HashSet<>();
        for (Uri u : uris) {
            long id = idOf(u == null ? null : u.toString());
            if (id >= 0) ids.add(id);
        }
        return ids;
    }

    /** The gallery number at the end of a link such as content://media/external/images/media/7. */
    private static long idOf(String uri) {
        if (uri == null || uri.isEmpty()) return -1;
        try {
            Uri u = Uri.parse(uri);
            if (!MediaStore.AUTHORITY.equals(u.getAuthority())) return -1;
            return ContentUris.parseId(u);
        } catch (RuntimeException e) {
            return -1;
        }
    }
}
