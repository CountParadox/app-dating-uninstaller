package com.appcull.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.AppOpsManager;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * App Cull: swipe through the user-installed apps (left = remove, right = keep),
 * review the remove list, then uninstall them one after another.
 */
public class MainActivity extends Activity {

    private static final int REQ_UNINSTALL = 1;
    private static final String KEEP = "keep";
    private static final String REMOVE = "remove";
    private static final int BG = 0xFF121212, CARD = 0xFF1E1E1E, GREEN = 0xFF2E7D32, RED = 0xFFC62828,
            GREY = 0xFF424242, TEXT = 0xFFFFFFFF, DIM = 0xFFB0B0B0;

    static class AppItem {
        String pkg, label, installer;
        long size, firstInstall, lastUpdate, lastUsed; // lastUsed: 0 = none recorded
    }

    private SharedPreferences prefs;      // package -> "keep" / "remove"
    private PackageManager pm;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<AppItem> all = new ArrayList<>();
    private final List<AppItem> queue = new ArrayList<>();   // undecided, index 0 is the current card
    private final List<AppItem> history = new ArrayList<>(); // decided this session, for undo
    private FrameLayout root;
    private boolean usageGranted, loaded, onSummary, removing;

    // swipe screen
    private TextView status;
    private FrameLayout cardHolder;

    // removal run
    private List<AppItem> runList;
    private int runIndex, runRemoved, runSkipped, runBackupFailed;
    private boolean runBackup, runStop;
    private TextView runText;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("decisions", MODE_PRIVATE);
        pm = getPackageManager();
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((v, i) -> {
            Insets in = i.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(in.left, in.top, in.right, in.bottom);
            return i;
        });
        setContentView(root);
        loadApps();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Coming back from Settings after granting usage access: reload to pick up last-used dates.
        if (loaded && !removing && hasUsageAccess() != usageGranted) loadApps();
    }

    @Override
    public void onBackPressed() {
        if (onSummary && !removing && !queue.isEmpty()) showSwipe();
        else super.onBackPressed();
    }

    // ---------------------------------------------------------------- loading

    private void loadApps() {
        loaded = false;
        onSummary = false;
        root.removeAllViews();
        LinearLayout box = column();
        box.setGravity(Gravity.CENTER);
        box.addView(new ProgressBar(this));
        box.addView(text("Reading installed apps…", 16, DIM, false));
        root.addView(box, match());
        usageGranted = hasUsageAccess();
        new Thread(() -> {
            final List<AppItem> found = readApps();
            ui.post(() -> {
                all.clear();
                all.addAll(found);
                queue.clear();
                history.clear();
                SharedPreferences.Editor ed = prefs.edit();
                Map<String, ?> saved = prefs.getAll();
                Map<String, Boolean> present = new HashMap<>();
                for (AppItem a : all) {
                    present.put(a.pkg, true);
                    if (!saved.containsKey(a.pkg)) queue.add(a);
                }
                for (String k : saved.keySet()) if (!present.containsKey(k)) ed.remove(k); // uninstalled since
                ed.apply();
                loaded = true;
                if (queue.isEmpty()) showSummary(); else showSwipe();
            });
        }).start();
    }

    private List<AppItem> readApps() {
        Map<String, Long> used = new HashMap<>();
        if (usageGranted) {
            UsageStatsManager usm = getSystemService(UsageStatsManager.class);
            Map<String, UsageStats> stats = usm.queryAndAggregateUsageStats(0, System.currentTimeMillis());
            for (Map.Entry<String, UsageStats> e : stats.entrySet()) used.put(e.getKey(), e.getValue().getLastTimeUsed());
        }
        List<AppItem> out = new ArrayList<>();
        for (PackageInfo pi : pm.getInstalledPackages(0)) {
            ApplicationInfo ai = pi.applicationInfo;
            if (ai == null || (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) continue; // user-installed only
            if (pi.packageName.equals(getPackageName())) continue;
            AppItem a = new AppItem();
            a.pkg = pi.packageName;
            CharSequence l = ai.loadLabel(pm);
            a.label = l == null ? a.pkg : l.toString();
            a.firstInstall = pi.firstInstallTime;
            a.lastUpdate = pi.lastUpdateTime;
            a.size = apkSize(ai);
            Long u = used.get(a.pkg);
            // Usage timestamps before 2001 mean "never" (the system reports the epoch).
            a.lastUsed = (u == null || u < 1000000000000L) ? 0 : u;
            a.installer = installerName(a.pkg);
            out.add(a);
        }
        if (usageGranted) {
            // Least recently used first: the likeliest removals come up early.
            Collections.sort(out, (x, y) -> x.lastUsed != y.lastUsed
                    ? Long.compare(x.lastUsed, y.lastUsed) : x.label.compareToIgnoreCase(y.label));
        } else {
            Collections.sort(out, (x, y) -> x.label.compareToIgnoreCase(y.label));
        }
        return out;
    }

    private static List<String> apkPaths(ApplicationInfo ai) {
        List<String> p = new ArrayList<>();
        if (ai.sourceDir != null) p.add(ai.sourceDir);
        if (ai.splitSourceDirs != null) Collections.addAll(p, ai.splitSourceDirs);
        return p;
    }

    private static long apkSize(ApplicationInfo ai) {
        long s = 0;
        for (String p : apkPaths(ai)) s += new File(p).length();
        return s;
    }

    private String installerName(String pkg) {
        String src = null;
        try { src = pm.getInstallSourceInfo(pkg).getInstallingPackageName(); } catch (Exception ignored) { }
        if (src == null) return "Sideloaded or unknown";
        if (src.equals("com.android.vending")) return "Play Store";
        try { return pm.getApplicationLabel(pm.getApplicationInfo(src, 0)).toString(); } catch (Exception e) { return src; }
    }

    private boolean hasUsageAccess() {
        AppOpsManager ao = getSystemService(AppOpsManager.class);
        return ao.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), getPackageName())
                == AppOpsManager.MODE_ALLOWED;
    }

    private boolean isInstalled(String pkg) {
        try { pm.getPackageInfo(pkg, 0); return true; } catch (PackageManager.NameNotFoundException e) { return false; }
    }

    private int count(String decision) {
        int n = 0;
        for (AppItem a : all) if (decision.equals(prefs.getString(a.pkg, null))) n++;
        return n;
    }

    // ---------------------------------------------------------------- swipe screen

    private void showSwipe() {
        onSummary = false;
        root.removeAllViews();
        LinearLayout col = column();

        LinearLayout top = row();
        status = text("", 14, DIM, false);
        top.addView(status, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        top.addView(button("Summary", GREY, v -> showSummary()));
        col.addView(top);

        cardHolder = new FrameLayout(this);
        col.addView(cardHolder, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        if (!usageGranted) {
            Button b = button("Show when each app was last used", GREY,
                    v -> startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)));
            col.addView(b, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        LinearLayout bottom = row();
        bottom.addView(button("✕ Remove", RED, v -> fling(false)), weight());
        bottom.addView(button("Undo", GREY, v -> undo()), weight());
        bottom.addView(button("Keep ✓", GREEN, v -> fling(true)), weight());
        col.addView(bottom);

        root.addView(col, match());
        bindCard();
    }

    private void bindCard() {
        status.setText(queue.size() + " left  ·  " + count(KEEP) + " keep  ·  " + count(REMOVE) + " remove");
        cardHolder.removeAllViews();
        if (queue.isEmpty()) { showSummary(); return; }
        final AppItem a = queue.get(0);

        final FrameLayout card = new FrameLayout(this);
        card.setBackground(rounded(CARD, 24));
        LinearLayout in = column();
        in.setGravity(Gravity.CENTER_HORIZONTAL);
        in.setPadding(dp(20), dp(28), dp(20), dp(20));

        ImageView icon = new ImageView(this);
        try { icon.setImageDrawable(pm.getApplicationIcon(a.pkg)); } catch (Exception ignored) { }
        in.addView(icon, new LinearLayout.LayoutParams(dp(96), dp(96)));

        TextView name = text(a.label, 24, TEXT, true);
        name.setGravity(Gravity.CENTER);
        name.setPadding(0, dp(14), 0, 0);
        in.addView(name);
        TextView pkg = text(a.pkg, 12, DIM, false);
        pkg.setGravity(Gravity.CENTER);
        pkg.setPadding(0, dp(2), 0, dp(18));
        in.addView(pkg);

        long now = System.currentTimeMillis();
        DateFormat df = DateFormat.getDateInstance(DateFormat.MEDIUM);
        if (usageGranted) {
            in.addView(fact("Last used", a.lastUsed == 0 ? "No use on record"
                    : DateUtils.getRelativeTimeSpanString(a.lastUsed, now, DateUtils.DAY_IN_MILLIS).toString()));
        }
        in.addView(fact("Installed", df.format(new Date(a.firstInstall))));
        in.addView(fact("Updated", df.format(new Date(a.lastUpdate))));
        in.addView(fact("APK size", Formatter.formatShortFileSize(this, a.size)));
        in.addView(fact("From", a.installer));
        final Intent launch = pm.getLaunchIntentForPackage(a.pkg);
        if (launch == null) in.addView(fact("Note", "No launcher icon (add-on or plugin)"));

        View gap = new View(this);
        in.addView(gap, new LinearLayout.LayoutParams(1, 0, 1));

        LinearLayout acts = row();
        if (launch != null) {
            acts.addView(button("Open it", GREY, v -> { try { startActivity(launch); } catch (Exception ignored) { } }), weight());
        }
        acts.addView(button("App info", GREY, v -> startActivity(new Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.pkg)))), weight());
        in.addView(acts);
        card.addView(in, match());

        final TextView stamp = text("", 30, TEXT, true);
        stamp.setAlpha(0);
        stamp.setPadding(dp(14), dp(6), dp(14), dp(6));
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        sp.topMargin = dp(10);
        card.addView(stamp, sp);

        card.setOnTouchListener(new View.OnTouchListener() {
            float startX;
            @Override public boolean onTouch(View v, MotionEvent e) {
                float dx = e.getRawX() - startX;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = e.getRawX();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        v.setTranslationX(dx);
                        v.setRotation(dx / 40f);
                        stamp.setText(dx > 0 ? "KEEP" : "REMOVE");
                        stamp.setBackground(rounded(dx > 0 ? GREEN : RED, 10));
                        stamp.setAlpha(Math.min(1f, Math.abs(dx) / (v.getWidth() / 4f)));
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (Math.abs(dx) > v.getWidth() / 4f) fling(dx > 0);
                        else {
                            v.animate().translationX(0).rotation(0).setDuration(150).start();
                            stamp.setAlpha(0);
                        }
                        return true;
                }
                return false;
            }
        });

        FrameLayout.LayoutParams lp = match();
        lp.setMargins(dp(16), dp(8), dp(16), dp(12));
        cardHolder.addView(card, lp);
    }

    private void fling(final boolean keep) {
        if (queue.isEmpty() || cardHolder.getChildCount() == 0) return;
        View card = cardHolder.getChildAt(0);
        card.setOnTouchListener(null);
        float w = Math.max(card.getWidth(), dp(300)) * 1.5f;
        card.animate().translationX(keep ? w : -w).rotation(keep ? 20 : -20).setDuration(180)
                .withEndAction(() -> decide(keep)).start();
    }

    private void decide(boolean keep) {
        if (queue.isEmpty()) return;
        AppItem a = queue.remove(0);
        prefs.edit().putString(a.pkg, keep ? KEEP : REMOVE).apply();
        history.add(a);
        bindCard();
    }

    private void undo() {
        if (history.isEmpty()) return;
        AppItem a = history.remove(history.size() - 1);
        prefs.edit().remove(a.pkg).apply();
        queue.add(0, a);
        bindCard();
    }

    // ---------------------------------------------------------------- summary screen

    private void showSummary() {
        onSummary = true;
        root.removeAllViews();
        final List<AppItem> marked = new ArrayList<>();
        for (AppItem a : all) if (REMOVE.equals(prefs.getString(a.pkg, null))) marked.add(a);
        final Map<String, Boolean> checked = new HashMap<>();
        for (AppItem a : marked) checked.put(a.pkg, true);

        LinearLayout col = column();
        col.setPadding(dp(16), dp(8), dp(16), dp(8));
        col.addView(text("Summary", 26, TEXT, true));
        final TextView head = text("", 14, DIM, false);
        head.setPadding(0, dp(4), 0, dp(8));
        col.addView(head);

        final Button go = button("", RED, null);
        final Runnable refresh = () -> {
            int n = 0; long size = 0;
            for (AppItem a : marked) if (Boolean.TRUE.equals(checked.get(a.pkg))) { n++; size += a.size; }
            head.setText(count(KEEP) + " to keep  ·  " + n + " to remove (" + Formatter.formatShortFileSize(this, size)
                    + " of APKs)" + (queue.isEmpty() ? "" : "  ·  " + queue.size() + " not yet reviewed")
                    + "\nUntick anything you want to keep after all.");
            go.setText("Remove " + n + " app" + (n == 1 ? "" : "s"));
            go.setEnabled(n > 0);
            go.setAlpha(n > 0 ? 1f : 0.4f);
        };

        ListView list = new ListView(this);
        list.setDividerHeight(0);
        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return marked.size(); }
            @Override public Object getItem(int i) { return marked.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View old, ViewGroup parent) {
                final AppItem a = marked.get(i);
                LinearLayout r = row();
                r.setGravity(Gravity.CENTER_VERTICAL);
                r.setPadding(0, dp(6), 0, dp(6));
                ImageView ic = new ImageView(MainActivity.this);
                try { ic.setImageDrawable(pm.getApplicationIcon(a.pkg)); } catch (Exception ignored) { }
                r.addView(ic, new LinearLayout.LayoutParams(dp(40), dp(40)));
                LinearLayout t = column();
                t.setPadding(dp(12), 0, dp(8), 0);
                t.addView(text(a.label, 16, TEXT, false));
                t.addView(text(Formatter.formatShortFileSize(MainActivity.this, a.size) + "  ·  " + a.pkg, 11, DIM, false));
                r.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                final CheckBox cb = new CheckBox(MainActivity.this);
                cb.setChecked(Boolean.TRUE.equals(checked.get(a.pkg)));
                cb.setOnClickListener(v -> { checked.put(a.pkg, cb.isChecked()); refresh.run(); });
                r.addView(cb);
                return r;
            }
        });
        if (marked.isEmpty()) {
            TextView none = text("Nothing is marked for removal.", 16, DIM, false);
            none.setGravity(Gravity.CENTER);
            col.addView(none, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        } else {
            col.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        }

        final CheckBox backup = new CheckBox(this);
        backup.setText("Save each app's APK to Download/AppCull first");
        backup.setTextColor(TEXT);
        backup.setChecked(prefs.getBoolean("#backup", true));
        col.addView(backup);

        go.setOnClickListener(v -> {
            final List<AppItem> run = new ArrayList<>();
            SharedPreferences.Editor ed = prefs.edit();
            for (AppItem a : marked) {
                if (Boolean.TRUE.equals(checked.get(a.pkg))) run.add(a); else ed.putString(a.pkg, KEEP);
            }
            ed.putBoolean("#backup", backup.isChecked()).apply();
            new AlertDialog.Builder(this)
                    .setTitle("Remove " + run.size() + " app" + (run.size() == 1 ? "" : "s") + "?")
                    .setMessage("Android will ask you to confirm each one. App data is deleted with the app"
                            + (backup.isChecked() ? "; only the APK is saved." : " and no APK is saved."))
                    .setPositiveButton("Start", (d, w) -> startRun(run, backup.isChecked()))
                    .setNegativeButton("Cancel", null).show();
        });
        col.addView(go, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout bottom = row();
        if (!queue.isEmpty()) bottom.addView(button("Back to swiping", GREY, v -> showSwipe()), weight());
        bottom.addView(button("Start over", GREY, v -> new AlertDialog.Builder(this)
                .setTitle("Clear every keep and remove choice?")
                .setPositiveButton("Clear", (d, w) -> {
                    boolean bk = prefs.getBoolean("#backup", true);
                    prefs.edit().clear().putBoolean("#backup", bk).apply();
                    loadApps();
                })
                .setNegativeButton("Cancel", null).show()), weight());
        col.addView(bottom);

        root.addView(col, match());
        refresh.run();
    }

    // ---------------------------------------------------------------- removal run

    private void startRun(List<AppItem> run, boolean backup) {
        removing = true;
        runList = run;
        runBackup = backup;
        runIndex = runRemoved = runSkipped = runBackupFailed = 0;
        runStop = false;
        root.removeAllViews();
        LinearLayout col = column();
        col.setGravity(Gravity.CENTER);
        col.setPadding(dp(24), dp(24), dp(24), dp(24));
        col.addView(new ProgressBar(this));
        runText = text("", 16, TEXT, false);
        runText.setGravity(Gravity.CENTER);
        runText.setPadding(0, dp(16), 0, dp(16));
        col.addView(runText);
        col.addView(button("Stop after this one", GREY, v -> runStop = true));
        root.addView(col, match());
        runStep();
    }

    private void runStep() {
        if (runStop || runIndex >= runList.size()) { finishRun(); return; }
        final AppItem a = runList.get(runIndex);
        String pos = (runIndex + 1) + " of " + runList.size() + "\n" + a.label;
        if (!runBackup) { runText.setText("Removing " + pos); askUninstall(a); return; }
        runText.setText("Saving APK " + pos);
        new Thread(() -> {
            final boolean ok = backupApk(a);
            ui.post(() -> {
                if (ok) { runText.setText("Removing " + (runIndex + 1) + " of " + runList.size() + "\n" + a.label); askUninstall(a); }
                else { runBackupFailed++; runIndex++; runStep(); } // never remove what could not be saved
            });
        }).start();
    }

    @SuppressWarnings("deprecation")
    private void askUninstall(AppItem a) {
        Intent i = new Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.parse("package:" + a.pkg));
        i.putExtra(Intent.EXTRA_RETURN_RESULT, true);
        try { startActivityForResult(i, REQ_UNINSTALL); }
        catch (Exception e) { runSkipped++; runIndex++; runStep(); }
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req == REQ_UNINSTALL && removing && runList != null && runIndex < runList.size()) checkGone(0);
    }

    /** The uninstall can finish a moment after the system dialog closes, so look a few times. */
    private void checkGone(final int tries) {
        AppItem a = runList.get(runIndex);
        if (!isInstalled(a.pkg)) {
            prefs.edit().remove(a.pkg).apply();
            runRemoved++; runIndex++; runStep();
        } else if (tries < 4) {
            ui.postDelayed(() -> checkGone(tries + 1), 350);
        } else {
            runSkipped++; runIndex++; runStep(); // cancelled: stays marked for removal
        }
    }

    private boolean backupApk(AppItem a) {
        try {
            ApplicationInfo ai = pm.getApplicationInfo(a.pkg, 0);
            ContentResolver cr = getContentResolver();
            for (String path : apkPaths(ai)) {
                File f = new File(path);
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, f.getName());
                cv.put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive");
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AppCull/" + a.pkg);
                cv.put(MediaStore.Downloads.IS_PENDING, 1);
                Uri u = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (u == null) return false;
                long copied = 0;
                try (InputStream in = new FileInputStream(f); OutputStream out = cr.openOutputStream(u)) {
                    if (out == null) return false;
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); copied += n; }
                }
                if (copied != f.length()) { cr.delete(u, null, null); return false; }
                cv.clear();
                cv.put(MediaStore.Downloads.IS_PENDING, 0);
                cr.update(u, cv, null, null);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void finishRun() {
        removing = false;
        int notReached = runList.size() - runIndex;
        root.removeAllViews();
        LinearLayout col = column();
        col.setGravity(Gravity.CENTER);
        col.setPadding(dp(24), dp(24), dp(24), dp(24));
        col.addView(text("Done", 26, TEXT, true));
        StringBuilder s = new StringBuilder();
        s.append(runRemoved).append(" removed");
        if (runSkipped > 0) s.append("\n").append(runSkipped).append(" not removed (cancelled or blocked)");
        if (runBackupFailed > 0) s.append("\n").append(runBackupFailed).append(" left alone because the APK could not be saved");
        if (notReached > 0) s.append("\n").append(notReached).append(" not reached (stopped)");
        if (runBackup && runRemoved > 0) s.append("\n\nAPKs are in Download/AppCull");
        TextView t = text(s.toString(), 16, DIM, false);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(12), 0, dp(20));
        col.addView(t);
        col.addView(button("Back to the list", GREEN, v -> loadApps()));
        root.addView(col, match());
    }

    // ---------------------------------------------------------------- view helpers

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private LinearLayout.LayoutParams weight() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        return lp;
    }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setPadding(dp(8), dp(4), dp(8), dp(4));
        return l;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private View fact(String k, String v) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setPadding(0, dp(4), 0, dp(4));
        r.addView(text(k, 14, DIM, false), new LinearLayout.LayoutParams(dp(90), ViewGroup.LayoutParams.WRAP_CONTENT));
        r.addView(text(v, 14, TEXT, false), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        r.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return r;
    }

    private Button button(String s, int color, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setBackgroundTintList(ColorStateList.valueOf(color));
        if (l != null) b.setOnClickListener(l);
        return b;
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }
}
