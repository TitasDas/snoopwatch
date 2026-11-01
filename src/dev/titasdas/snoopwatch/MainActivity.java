package dev.titasdas.snoopwatch;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public class MainActivity extends Activity {

    private ScrollView scroller;
    private LinearLayout root;
    private TextView banner;
    private Scanner scanner;
    private Consumer<Integer> recordingCallback;
    private boolean beingRecorded, showKnown, autosaveDone, scanning;
    private String query = "";
    private boolean keepScroll;
    private final Runnable filterTask = this::runFilter;

    private void runFilter() { if (last != null) { keepScroll = true; render(last); } }
    private Scanner.Result last;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Lock.isSet(this)) { showLock(); return; }
        buildUi();
    }

    private void showLock() {
        android.widget.LinearLayout col = new android.widget.LinearLayout(this);
        col.setOrientation(android.widget.LinearLayout.VERTICAL);
        col.setGravity(android.view.Gravity.CENTER);
        int pad = dp(28);
        col.setPadding(pad, pad, pad, pad);
        TextView title = new TextView(this);
        title.setText("Enter PIN");
        title.setTextSize(22);
        title.setPadding(0, 0, 0, dp(18));
        final android.widget.EditText in = new android.widget.EditText(this);
        in.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        in.setHint("PIN");
        final TextView err = new TextView(this);
        err.setTextColor(0xFFB00020);
        android.widget.Button go = new android.widget.Button(this);
        go.setText("Unlock");
        go.setOnClickListener(v -> {
            if (Lock.check(this, in.getText().toString())) { buildUi(); }
            else { err.setText("Wrong PIN"); in.setText(""); }
        });
        col.addView(title); col.addView(in); col.addView(go); col.addView(err);
        setContentView(col);
    }

    private void buildUi() {
        scanner = new Scanner(this);

        scroller = new ScrollView(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFocusableInTouchMode(true);
        root.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        int p = dp(16);
        root.setPadding(p, p, p, p);
        scroller.addView(root);
        setContentView(scroller);

        banner = new TextView(this);
        banner.setVisibility(View.GONE);
        banner.setTextColor(Color.WHITE);
        banner.setBackgroundColor(0xFFB00020);
        banner.setPadding(p, dp(12), p, dp(12));
        banner.setTypeface(Typeface.DEFAULT_BOLD);
        banner.setText("SCREEN IS BEING RECORDED OR SHARED RIGHT NOW");

        rescan();
    }

    @Override protected void onStart() {
        super.onStart();
        if (root == null) return;
        if (Build.VERSION.SDK_INT >= 35) {
            WindowManager wm = getSystemService(WindowManager.class);
            recordingCallback = state -> runOnUiThread(() -> {
                beingRecorded = state == WindowManager.SCREEN_RECORDING_STATE_VISIBLE;
                banner.setVisibility(beingRecorded ? View.VISIBLE : View.GONE);
            });
            try {
                int state = wm.addScreenRecordingCallback(worker, recordingCallback);
                recordingCallback.accept(state);
            } catch (Exception e) { recordingCallback = null; }
        }
    }

    @Override protected void onStop() {
        super.onStop();
        if (Build.VERSION.SDK_INT >= 35 && recordingCallback != null) {
            try { getSystemService(WindowManager.class).removeScreenRecordingCallback(recordingCallback); } catch (Exception ignored) { }
        }
    }

    private void rescan() {
        if (scanning) return;
        scanning = true;
        root.removeAllViews();
        root.addView(text("Scanning…", 16, false));
        worker.execute(() -> {
            Scanner.Result r;
            try { r = scanner.scan(); }
            catch (Exception e) {
                android.util.Log.e("SnoopWatch", "scan failed", e);
                ui.post(() -> { scanning = false; root.removeAllViews(); root.addView(text("Scan failed: " + e, 14, false)); });
                return;
            }
            try { Report.appendHistory(this, r); } catch (Exception e) { android.util.Log.e("SnoopWatch", "history write failed", e); }
            ui.post(() -> { scanning = false; try { render(r); } catch (Exception e) { android.util.Log.e("SnoopWatch", "render failed", e); } });
        });
    }

    private void showSetPin() {
        android.widget.LinearLayout col = new android.widget.LinearLayout(this);
        col.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = dp(16);
        col.setPadding(pad, pad, pad, pad);
        final EditText a = new EditText(this);
        a.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        a.setHint("New PIN (4-12 digits)");
        final EditText b = new EditText(this);
        b.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        b.setHint("Repeat PIN");
        col.addView(a);
        col.addView(b);
        android.app.AlertDialog.Builder d = new android.app.AlertDialog.Builder(this);
        d.setTitle("App PIN").setView(col);
        d.setPositiveButton("Save", (dlg, w) -> {
            String p1 = a.getText().toString(), p2 = b.getText().toString();
            if (p1.length() >= 4 && p1.equals(p2)) { Lock.set(this, p1); rescan(); }
        });
        d.setNeutralButton("Remove", (dlg, w) -> { Lock.set(this, null); rescan(); });
        d.setNegativeButton("Cancel", null);
        d.show();
    }

    private void render(Scanner.Result r) {
        last = r;
        root.removeAllViews();
        root.addView(banner);
        banner.setVisibility(beingRecorded ? View.VISIBLE : View.GONE);

        Button pinBtn = new Button(this);
        pinBtn.setText(Lock.isSet(this) ? "Change app PIN" : "Set app PIN");
        pinBtn.setOnClickListener(v -> showSetPin());
        root.addView(pinBtn);

        int crit = 0, high = 0, check = 0, fresh = 0, known = 0;
        for (Scanner.AppReport a : r.apps) {
            if (a.trusted) { known++; continue; }
            int s = a.severity();
            if (s == Scanner.CRITICAL) crit++; else if (s == Scanner.HIGH) high++; else if (s == Scanner.MEDIUM) check++;
            if (a.isNew) fresh++;
        }
        root.addView(text("SnoopWatch", 24, true));
        String summary = r.scanned + " third-party apps scanned.  " + crit + " critical, " + high + " high, " + check + " to check"
                + (known > 0 ? ", " + known + " marked known." : ".");
        if (r.firstRun) summary += "\nFirst run: this app set is now the baseline. New installs will be flagged next time.";
        else if (fresh > 0) summary += "\n" + fresh + " app(s) installed since the baseline.";
        root.addView(text(summary, 14, false));

        EditText search = new EditText(this);
        search.setHint("Search apps by name or package");
        search.setText(query);
        search.setSingleLine(true);
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        search.setSelection(query.length());
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            public void onTextChanged(CharSequence c, int a, int b, int d) {}
            public void afterTextChanged(Editable e) {
                query = e.toString();
                ui.removeCallbacks(filterTask);
                ui.postDelayed(filterTask, 180);
            }
        });
        root.addView(search);
        if (!query.trim().isEmpty()) search.requestFocus();

        root.addView(text("What this can and cannot see", 13, true));
        root.addView(text("Without root, no app can read another app's network packets or watch it record the screen. "
                + "What it CAN do: list every app that holds the power to do those things, and warn if the screen is being recorded while SnoopWatch is open. "
                + "Android's own green dot (top right) is the live microphone/camera indicator.\n\n"
                + "Every scan adds a line to Download/SnoopWatch/history.md on this phone. Save report writes the full list there too. "
                + "Tap an app to open its settings. Mark apps you recognise as known so only surprises stand out.", 12, false));

        for (Scanner.Flag f : r.device) root.addView(card(f.severity, Scanner.severityName(f.severity) + "  " + f.text, "why: " + f.why, null));

        root.addView(text("Checks for you (things no app can verify)", 13, true));
        root.addView(text("Each one says why I cannot check it and where to look. Tap Open to go there.", 12, false));
        for (Scanner.ManualCheck m : r.manual) {
            View c = card(m.severity, m.title, m.why, null);
            if (m.open != null) {
                Button b = button("Open", () -> { try { startActivity(m.open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); } catch (Exception e) { Toast.makeText(this, "Could not open that page on this phone", Toast.LENGTH_SHORT).show(); } });
                b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                ((LinearLayout) c).addView(b);
            }
            root.addView(c);
        }

        root.addView(text("Boot guard", 13, true));
        root.addView(text(Guard.status(this), 12, false));
        LinearLayout guardRow = new LinearLayout(this);
        guardRow.setOrientation(LinearLayout.HORIZONTAL);
        guardRow.addView(button(Guard.enabled(this) ? "Turn guard off" : "Turn guard on", this::toggleGuard));
        if (Guard.enabled(this)) guardRow.addView(button("Check now", () -> worker.execute(() -> { int n = Guard.check(this, "manual"); ui.post(() -> { Toast.makeText(this, n + " alert(s)", Toast.LENGTH_SHORT).show(); rescan(); }); })));
        root.addView(guardRow);

        root.addView(text("Hide from the app drawer", 13, true));
        boolean hidden = Hide.isHidden(this);
        root.addView(text(hidden
                ? "The icon is hidden. Reopen SnoopWatch any time: open the phone's Dialer and type *#*#" + Hide.CODE + "#*#* (that spells SNOOP). It opens straight away. The guard keeps running while hidden."
                : "This removes the SnoopWatch icon from the app drawer and home screen on every launcher. "
                + "To reopen it afterwards, open the Dialer and type *#*#" + Hide.CODE + "#*#*. Write that code down first. "
                + "The background guard keeps running either way.", 12, false));
        LinearLayout hideRow = new LinearLayout(this);
        hideRow.setOrientation(LinearLayout.HORIZONTAL);
        hideRow.addView(button(hidden ? "Show the icon again" : "Hide the icon", () -> {
            boolean nowHide = !Hide.isHidden(this);
            Hide.setHidden(this, nowHide);
            Toast.makeText(this, nowHide ? "Icon hidden. Reopen with *#*#" + Hide.CODE + "#*#* in the Dialer." : "Icon shown again.", Toast.LENGTH_LONG).show();
            rescan();
        }));
        hideRow.addView(button("Test the dial code", () -> { try { startActivity(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode("*#*#" + Hide.CODE + "#*#*")))); } catch (Exception e) { Toast.makeText(this, "No dialer found", Toast.LENGTH_SHORT).show(); } }));
        root.addView(hideRow);

        root.addView(text("Settings pages worth checking", 13, true));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(button("Accessibility", () -> open(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        row.addView(button("Notif. access", () -> open(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        row.addView(button("Usage access", () -> open(Settings.ACTION_USAGE_ACCESS_SETTINGS)));
        row.addView(button("VPN", () -> open(Settings.ACTION_VPN_SETTINGS)));
        row.addView(button("Overlay", () -> open(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)));
        row.addView(button("Device admins", () -> open(Settings.ACTION_SECURITY_SETTINGS)));
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.addView(row);
        root.addView(hs);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.addView(button("Rescan", this::rescan));
        actions.addView(button("Accept as baseline", () -> { scanner.acceptBaseline(); rescan(); }));
        actions.addView(button("Save report", this::saveReport));
        HorizontalScrollView hs2 = new HorizontalScrollView(this);
        hs2.addView(actions);
        root.addView(hs2);

        root.addView(text("Apps, most capable first", 13, true));

        String q = query.trim().toLowerCase(java.util.Locale.ROOT);
        int shown = 0;
        boolean knownHeaderShown = false;
        for (Scanner.AppReport a : r.apps) {
            if (!q.isEmpty() && !(a.label.toLowerCase(java.util.Locale.ROOT).contains(q) || a.pkg.toLowerCase(java.util.Locale.ROOT).contains(q)))
                continue;
            if (q.isEmpty()) {
                if (a.trusted && !knownHeaderShown) {
                    knownHeaderShown = true;
                    Button toggle = button((showKnown ? "Hide " : "Show ") + known + " known app(s)", () -> { showKnown = !showKnown; render(last); });
                    root.addView(toggle);
                }
                if (a.trusted && !showKnown) continue;
            }
            shown++;

            StringBuilder head = new StringBuilder(Scanner.severityName(a.severity())).append("  ").append(a.label);
            List<String> tags = a.tags();
            if (!tags.isEmpty()) head.append("  [").append(TextUtils.join("] [", tags)).append("]");

            StringBuilder body = new StringBuilder(a.pkg).append("\nfrom: ").append(a.installer);
            if (!a.installed.isEmpty()) body.append("   installed ").append(a.installed).append(", updated ").append(a.updated);
            List<String> info = new ArrayList<>();
            for (Scanner.Flag f : a.flags) {
                if (f.severity == Scanner.INFO) info.add(f.text);
                else body.append("\n• ").append(f.text).append("\n    why: ").append(f.why);
            }
            if (!info.isEmpty()) body.append("\nholds: ").append(TextUtils.join(", ", info));

            View c = card(a.trusted ? Scanner.INFO : a.severity(), head.toString(), body.toString(), a.profile == null ? a.pkg : null);
            if (a.severity() >= Scanner.MEDIUM || a.trusted) {
                String key = a.profile == null ? a.pkg : "profile:" + a.pkg;
                Button b = button(a.trusted ? "Forget" : "Mark as known", () -> { scanner.setTrusted(key, !a.trusted); rescan(); });
                b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                ((LinearLayout) c).addView(b);
            }
            root.addView(c);
        }
        if (shown == 0) root.addView(text(q.isEmpty() ? "No apps." : "No app matches \"" + query + "\".", 13, false));
        if (keepScroll) keepScroll = false; else scroller.post(() -> scroller.scrollTo(0, 0));
        if (!autosaveDone && getIntent().getBooleanExtra("autosave", false)) { autosaveDone = true; saveReport(); }
        if (!autosaveDone && getIntent().getBooleanExtra("guard", false)) { autosaveDone = true; Guard.setEnabled(this, true); }
    }

    private void toggleGuard() {
        if (Guard.enabled(this)) { Guard.setEnabled(this, false); rescan(); return; }
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            need.add(android.Manifest.permission.POST_NOTIFICATIONS);
        if (checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            need.add(android.Manifest.permission.BLUETOOTH_CONNECT);
        if (!need.isEmpty()) { requestPermissions(need.toArray(new String[0]), 42); return; }
        enableGuard();
    }

    private void enableGuard() {
        Guard.setEnabled(this, true);
        android.os.PowerManager pm = getSystemService(android.os.PowerManager.class);
        if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
            try {
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
                Toast.makeText(this, "Allow SnoopWatch to run unrestricted so Samsung does not put the guard to sleep", Toast.LENGTH_LONG).show();
            } catch (Exception ignored) { }
        }
        rescan();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == 42) enableGuard();
    }

    private void saveReport() {
        if (last == null) return;
        try {
            String path = Report.saveReport(this, last);
            Toast.makeText(this, "Saved to " + path, Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "Save failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void open(String action) {
        try { startActivity(new Intent(action)); }
        catch (Exception e) { Toast.makeText(this, "That settings page is not available on this phone", Toast.LENGTH_SHORT).show(); }
    }

    private View card(int severity, String head, String body, String pkgToOpen) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        int p = dp(12);
        c.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        c.setLayoutParams(lp);
        int bg;
        switch (severity) {
            case Scanner.CRITICAL: bg = 0x33D32F2F; break;
            case Scanner.HIGH: bg = 0x33F57C00; break;
            case Scanner.MEDIUM: bg = 0x33FBC02D; break;
            default: bg = 0x1A808080;
        }
        c.setBackgroundColor(bg);
        c.addView(text(head, 15, true));
        if (body != null) c.addView(text(body, 12, false));
        if (pkgToOpen != null) {
            c.setClickable(true);
            c.setOnClickListener(v -> {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkgToOpen));
                try { startActivity(i); } catch (Exception ignored) { }
            });
        }
        return c;
    }

    private Button button(String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private TextView text(String s, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        if (bold) { t.setTypeface(Typeface.DEFAULT_BOLD); t.setPadding(0, dp(12), 0, dp(4)); }
        return t;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
