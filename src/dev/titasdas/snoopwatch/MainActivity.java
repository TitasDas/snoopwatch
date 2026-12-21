package dev.titasdas.snoopwatch;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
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

    private Ui ui;
    private LinearLayout frame;
    private ScrollView scroller;
    private LinearLayout root;
    private TextView banner;
    private Scanner scanner;
    private Consumer<Integer> recordingCallback;
    private boolean beingRecorded, showKnown, showAbout, autosaveDone, scanning;
    private String query = "";
    private boolean keepScroll;
    private int restoreY = -1;
    private final Runnable filterTask = this::runFilter;

    private void runFilter() { if (last != null) { keepScroll = true; render(last); } }
    private Scanner.Result last;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ui = new Ui(this);
        if (Lock.isSet(this)) { showLock(); return; }
        buildUi();
    }

    /** The theme follows the system. Colours are read again so a switch to dark or light shows at once. */
    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        ui = new Ui(this);
        if (root == null) { if (Lock.isSet(this)) showLock(); return; }
        int y = scroller.getScrollY();
        buildFrame();
        if (last != null) { restoreY = y; render(last); }
    }

    /** Dark status and navigation bar icons on the light theme, light ones on the dark theme. */
    private void applyBars() {
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        Window w = getWindow();
        w.setBackgroundDrawable(new ColorDrawable(ui.bg));
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController ctl = w.getInsetsController();
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            if (ctl != null) ctl.setSystemBarsAppearance(night ? 0 : mask, mask);
        } else {
            View d = w.getDecorView();
            int mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            int flags = d.getSystemUiVisibility();
            d.setSystemUiVisibility(night ? (flags & ~mask) : (flags | mask));
        }
        if (Build.VERSION.SDK_INT < 35) { w.setStatusBarColor(ui.bg); w.setNavigationBarColor(ui.bg); }
    }

    /**
     * Keep content clear of the status bar, the navigation bar and the keyboard.
     * From Android 15 the app draws edge to edge, so without this the top of the
     * page slides under the status bar.
     */
    private void fitSystemBars(View outer, View scrolling) {
        outer.setOnApplyWindowInsetsListener((v, in) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                android.graphics.Insets ime = in.getInsets(WindowInsets.Type.ime());
                l = bars.left; t = bars.top; r = bars.right; b = Math.max(bars.bottom, ime.bottom);
            } else {
                l = in.getSystemWindowInsetLeft(); t = in.getSystemWindowInsetTop();
                r = in.getSystemWindowInsetRight(); b = in.getSystemWindowInsetBottom();
            }
            v.setPadding(l, t, r, scrolling == null ? b : 0);
            if (scrolling != null) scrolling.setPadding(0, 0, 0, b);
            return in;
        });
        outer.requestApplyInsets();
    }

    private void showLock() {
        LinearLayout col = ui.column();
        col.setGravity(Gravity.CENTER);
        col.setBackgroundColor(ui.bg);
        int pad = ui.dp(32);
        LinearLayout inner = ui.column();
        inner.setGravity(Gravity.CENTER_HORIZONTAL);
        inner.setPadding(pad, pad, pad, pad);
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_mark);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        TextView title = ui.medium("Enter PIN", Ui.TITLE, ui.text);
        title.setGravity(Gravity.CENTER);
        final EditText in = pinField("PIN");
        final TextView err = ui.text("", Ui.BODY, ui.fg(Scanner.CRITICAL));
        err.setGravity(Gravity.CENTER);
        Button go = ui.button("Unlock", Ui.PRIMARY, () -> {
            if (Lock.check(this, in.getText().toString())) { buildUi(); }
            else { err.setText("Wrong PIN"); in.setText(""); }
        });
        inner.addView(mark, new LinearLayout.LayoutParams(ui.dp(64), ui.dp(64)));
        inner.addView(title, ui.gap(16));
        inner.addView(in, ui.gap(16));
        inner.addView(go, ui.gap(12));
        inner.addView(err, ui.gap(8));
        col.addView(inner, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(col);
        applyBars();
        fitSystemBars(col, null);
    }

    private void buildUi() {
        scanner = new Scanner(this);
        buildFrame();
        rescan();
    }

    /** The fixed parts: a title bar that stays put and the scrolling page under it. */
    private void buildFrame() {
        frame = ui.column();
        frame.setBackgroundColor(ui.bg);

        LinearLayout bar = ui.row();
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12));
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_mark);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        bar.addView(mark, new LinearLayout.LayoutParams(ui.dp(32), ui.dp(32)));
        TextView name = ui.medium("SnoopWatch", Ui.TITLE, ui.text);
        name.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        name.setAccessibilityHeading(true);
        LinearLayout.LayoutParams nlp = ui.wrap();
        nlp.leftMargin = ui.dp(12);
        bar.addView(name, nlp);
        frame.addView(bar);
        View rule = new View(this);
        rule.setBackgroundColor(ui.hairline);
        frame.addView(rule, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(1)));

        scroller = new ScrollView(this);
        scroller.setClipToPadding(false);
        root = ui.column();
        root.setFocusableInTouchMode(true);
        root.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        root.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(24));
        scroller.addView(root);
        frame.addView(scroller, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(frame);
        applyBars();
        fitSystemBars(frame, scroller);

        banner = ui.medium("SCREEN IS BEING RECORDED OR SHARED RIGHT NOW", Ui.BODY, ui.onPrimary);
        banner.setVisibility(View.GONE);
        banner.setBackground(ui.shape(getColor(R.color.critical), 0, 16));
        banner.setTextColor(ui.surface);
        banner.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12));
        banner.setLayoutParams(ui.gap(4));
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
        if (last == null) {
            root.removeAllViews();
            root.addView(ui.text("Scanning…", Ui.HEADING, ui.muted), ui.gap(8));
        } else {
            // keep the last result on screen, dimmed, until the new one is ready
            root.setAlpha(0.5f);
        }
        worker.execute(() -> {
            Scanner.Result r;
            try { r = scanner.scan(); }
            catch (Exception e) {
                android.util.Log.e("SnoopWatch", "scan failed", e);
                handler.post(() -> { scanning = false; root.setAlpha(1f); root.removeAllViews(); root.addView(ui.text("Scan failed: " + e, Ui.BODY, ui.text), ui.gap(8)); });
                return;
            }
            try { Report.appendHistory(this, r); } catch (Exception e) { android.util.Log.e("SnoopWatch", "history write failed", e); }
            handler.post(() -> { scanning = false; root.setAlpha(1f); try { render(r); } catch (Exception e) { android.util.Log.e("SnoopWatch", "render failed", e); } });
        });
    }

    /** Rescan after a change made further down the page, and come back to the same place. */
    private void rescanInPlace() {
        restoreY = scroller.getScrollY();
        rescan();
    }

    private EditText field(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        e.setTextColor(ui.text);
        e.setHintTextColor(ui.muted);
        e.setBackground(ui.shape(ui.surface, ui.outline, 12));
        e.setMinHeight(ui.dp(48));
        e.setMinimumHeight(ui.dp(48));
        e.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12));
        return e;
    }

    /** A PIN field. Setting a password input type switches the font to monospace, so put it back. */
    private EditText pinField(String hint) {
        EditText e = field(hint);
        e.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        e.setTypeface(Typeface.DEFAULT);
        return e;
    }

    private void showSetPin() {
        LinearLayout col = ui.column();
        col.setPadding(ui.dp(24), ui.dp(8), ui.dp(24), 0);
        final EditText a = pinField("New PIN (4-12 digits)");
        final EditText b = pinField("Repeat PIN");
        col.addView(a, ui.gap(8));
        col.addView(b, ui.gap(12));
        android.app.AlertDialog.Builder d = new android.app.AlertDialog.Builder(this);
        d.setTitle("App PIN").setView(col);
        d.setPositiveButton("Save", (dlg, w) -> {
            String p1 = a.getText().toString(), p2 = b.getText().toString();
            if (p1.length() >= 4 && p1.equals(p2)) { Lock.set(this, p1); rescanInPlace(); }
        });
        d.setNeutralButton("Remove", (dlg, w) -> { Lock.set(this, null); rescanInPlace(); });
        d.setNegativeButton("Cancel", null);
        d.show();
    }

    private void render(Scanner.Result r) {
        last = r;
        root.removeAllViews();
        root.addView(banner);
        banner.setVisibility(beingRecorded ? View.VISIBLE : View.GONE);

        int crit = 0, high = 0, check = 0, fresh = 0, known = 0;
        for (Scanner.AppReport a : r.apps) {
            if (a.trusted) { known++; continue; }
            int s = a.severity();
            if (s == Scanner.CRITICAL) crit++; else if (s == Scanner.HIGH) high++; else if (s == Scanner.MEDIUM) check++;
            if (a.isNew) fresh++;
        }

        // SUMMARY: what was scanned, the counts, and the scan-level actions
        LinearLayout summary = ui.card();
        summary.setLayoutParams(ui.gap(4));
        summary.addView(ui.medium(r.scanned + (r.scanned == 1 ? " third-party app scanned" : " third-party apps scanned"), Ui.HEADING, ui.text));
        LinearLayout counts = ui.row();
        counts.setLayoutParams(ui.gap(12));
        counts.addView(count(crit, "critical", Scanner.CRITICAL), cell());
        counts.addView(divider());
        counts.addView(count(high, "high", Scanner.HIGH), cell());
        counts.addView(divider());
        counts.addView(count(check, "to check", Scanner.MEDIUM), cell());
        counts.addView(divider());
        counts.addView(count(known, "known", Scanner.INFO), cell());
        summary.addView(counts);
        String note = null;
        if (r.firstRun) note = "First run: this app set is now the baseline. New installs will be flagged next time.";
        else if (fresh > 0) note = fresh + " app(s) installed since the baseline.";
        if (note != null) summary.addView(ui.text(note, Ui.SMALL, ui.muted), ui.gap(12));
        summary.addView(ui.buttons(
                ui.button("Rescan", Ui.PRIMARY, this::rescan),
                ui.button("Save report", Ui.SECONDARY, this::saveReport)));
        Button baseline = ui.button("Accept as baseline", Ui.QUIET, () -> { scanner.acceptBaseline(); rescan(); });
        summary.addView(baseline, ui.gap(4));
        summary.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(4));
        root.addView(summary);

        // ABOUT: folded away until asked for
        LinearLayout about = ui.card();
        about.setPadding(ui.dp(16), ui.dp(4), ui.dp(8), ui.dp(showAbout ? 16 : 4));
        LinearLayout aboutHead = ui.row();
        aboutHead.setGravity(Gravity.CENTER_VERTICAL);
        aboutHead.setMinimumHeight(ui.dp(48));
        aboutHead.addView(ui.medium("What this can and cannot see", Ui.BODY, ui.text), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        aboutHead.addView(ui.button(showAbout ? "Hide" : "Show", Ui.QUIET, () -> { showAbout = !showAbout; keepScroll = true; render(last); }));
        about.addView(aboutHead);
        if (showAbout) {
            TextView body = ui.text("Without root, no app can read another app's network packets or watch it record the screen. "
                    + "What it CAN do: list every app that holds the power to do those things, and warn if the screen is being recorded while SnoopWatch is open. "
                    + "Android's own green dot (top right) is the live microphone/camera indicator.\n\n"
                    + "Every scan adds a line to Download/SnoopWatch/history.md on this phone. Save report writes the full list there too. "
                    + "Tap an app to open its settings. Mark apps you recognise as known so only surprises stand out.", Ui.BODY, ui.muted);
            body.setPadding(0, 0, ui.dp(8), 0);
            about.addView(body);
        }
        root.addView(about);

        // THIS PHONE: device-level settings
        root.addView(ui.section("This phone"));
        for (Scanner.Flag f : r.device) root.addView(card(f.severity, f.text, "Why: " + f.why, false));

        root.addView(ui.section("Checks for you (things no app can verify)"));
        root.addView(ui.text("Each one says why I cannot check it and where to look. Tap Open to go there.", Ui.BODY, ui.muted), ui.gap(4));
        for (Scanner.ManualCheck m : r.manual) {
            LinearLayout c = card(m.severity, m.title, m.why, true);
            if (m.open != null) {
                Button b = ui.button("Open", Ui.SECONDARY, () -> { try { startActivity(m.open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); } catch (Exception e) { Toast.makeText(this, "Could not open that page on this phone", Toast.LENGTH_SHORT).show(); } });
                b.setContentDescription("Open: " + m.title);
                c.addView(b, ui.wrap(12));
            }
            root.addView(c);
        }

        // BOOT GUARD
        root.addView(ui.section("Boot guard"));
        boolean guardOn = Guard.enabled(this);
        LinearLayout guard = ui.card();
        LinearLayout guardHead = ui.row();
        guardHead.setGravity(Gravity.CENTER_VERTICAL);
        guardHead.addView(ui.icon(guardOn ? R.drawable.ic_status_ok : R.drawable.ic_status_idle, guardOn ? ui.fg(Scanner.INFO) : ui.muted, 20));
        TextView guardState = ui.pill(guardOn ? "On" : "Off", guardOn ? ui.fg(Scanner.INFO) : ui.muted, guardOn ? ui.tint(Scanner.INFO) : ui.surfaceAlt);
        LinearLayout.LayoutParams gsp = ui.wrap();
        gsp.leftMargin = ui.dp(8);
        guardHead.addView(guardState, gsp);
        guard.addView(guardHead);
        guard.addView(ui.text(Guard.status(this), Ui.BODY, ui.text), ui.gap(8));
        Button toggle = ui.button(guardOn ? "Turn guard off" : "Turn guard on", guardOn ? Ui.SECONDARY : Ui.PRIMARY, this::toggleGuard);
        if (guardOn) guard.addView(ui.buttons(toggle, ui.button("Check now", Ui.SECONDARY, () -> worker.execute(() -> { int n = Guard.check(this, "manual"); handler.post(() -> { Toast.makeText(this, n + " alert(s)", Toast.LENGTH_SHORT).show(); rescanInPlace(); }); }))));
        else guard.addView(ui.buttons(toggle));
        root.addView(guard);

        // APP PIN
        root.addView(ui.section("App PIN"));
        LinearLayout pin = ui.card();
        pin.addView(ui.text(Lock.isSet(this) ? "A PIN is asked for every time SnoopWatch opens." : "No PIN is set. Anyone who opens SnoopWatch can read this page.", Ui.BODY, ui.text));
        pin.addView(ui.buttons(ui.button(Lock.isSet(this) ? "Change app PIN" : "Set app PIN", Ui.SECONDARY, this::showSetPin)));
        root.addView(pin);

        // HIDE
        root.addView(ui.section("Hide from the app drawer"));
        boolean hidden = Hide.isHidden(this);
        LinearLayout hide = ui.card();
        hide.addView(ui.text(hidden
                ? "The icon is hidden. Reopen SnoopWatch any time: open the phone's Dialer and type *#*#" + Hide.CODE + "#*#* (that spells SNOOP). It opens straight away. The guard keeps running while hidden."
                : "This removes the SnoopWatch icon from the app drawer and home screen on every launcher. "
                + "To reopen it afterwards, open the Dialer and type *#*#" + Hide.CODE + "#*#*. Write that code down first. "
                + "The background guard keeps running either way.", Ui.BODY, ui.text));
        hide.addView(ui.buttons(
                ui.button(hidden ? "Show the icon again" : "Hide the icon", Ui.SECONDARY, () -> {
                    boolean nowHide = !Hide.isHidden(this);
                    Hide.setHidden(this, nowHide);
                    Toast.makeText(this, nowHide ? "Icon hidden. Reopen with *#*#" + Hide.CODE + "#*#* in the Dialer." : "Icon shown again.", Toast.LENGTH_LONG).show();
                    rescanInPlace();
                }),
                ui.button("Test the dial code", Ui.SECONDARY, () -> { try { startActivity(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode("*#*#" + Hide.CODE + "#*#*")))); } catch (Exception e) { Toast.makeText(this, "No dialer found", Toast.LENGTH_SHORT).show(); } })));
        root.addView(hide);

        // SETTINGS PAGES
        root.addView(ui.section("Settings pages worth checking"));
        FlowLayout pages = new FlowLayout(this, ui.dp(8));
        pages.setLayoutParams(ui.gap(12));
        pages.addView(ui.button("Accessibility", Ui.SECONDARY, () -> open(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        pages.addView(ui.button("Notif. access", Ui.SECONDARY, () -> open(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        pages.addView(ui.button("Usage access", Ui.SECONDARY, () -> open(Settings.ACTION_USAGE_ACCESS_SETTINGS)));
        pages.addView(ui.button("VPN", Ui.SECONDARY, () -> open(Settings.ACTION_VPN_SETTINGS)));
        pages.addView(ui.button("Overlay", Ui.SECONDARY, () -> open(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)));
        pages.addView(ui.button("Device admins", Ui.SECONDARY, () -> open(Settings.ACTION_SECURITY_SETTINGS)));
        root.addView(pages);

        // APPS
        root.addView(ui.section("Apps, most capable first"));

        EditText search = field("Search apps by name or package");
        search.setText(query);
        search.setSelection(query.length());
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            public void onTextChanged(CharSequence c, int a, int b, int d) {}
            public void afterTextChanged(Editable e) {
                query = e.toString();
                handler.removeCallbacks(filterTask);
                handler.postDelayed(filterTask, 180);
            }
        });
        root.addView(search, ui.gap(12));
        if (!query.trim().isEmpty()) search.requestFocus();

        String q = query.trim().toLowerCase(java.util.Locale.ROOT);
        int shown = 0;
        boolean knownHeaderShown = false;
        for (Scanner.AppReport a : r.apps) {
            if (!q.isEmpty() && !(a.label.toLowerCase(java.util.Locale.ROOT).contains(q) || a.pkg.toLowerCase(java.util.Locale.ROOT).contains(q)))
                continue;
            if (q.isEmpty()) {
                if (a.trusted && !knownHeaderShown) {
                    knownHeaderShown = true;
                    Button toggleKnown = ui.button((showKnown ? "Hide " : "Show ") + known + " known app(s)", Ui.QUIET, () -> { showKnown = !showKnown; keepScroll = true; render(last); });
                    root.addView(toggleKnown, ui.wrap(8));
                }
                if (a.trusted && !showKnown) continue;
            }
            shown++;
            root.addView(appCard(a));
        }
        if (shown == 0) root.addView(ui.text(q.isEmpty() ? "No apps." : "No app matches \"" + query + "\".", Ui.BODY, ui.muted), ui.gap(12));
        if (restoreY >= 0) { final int y = restoreY; restoreY = -1; keepScroll = false; scroller.post(() -> scroller.scrollTo(0, y)); }
        else if (keepScroll) keepScroll = false;
        else scroller.post(() -> scroller.scrollTo(0, 0));
        if (!autosaveDone && getIntent().getBooleanExtra("autosave", false)) { autosaveDone = true; saveReport(); }
        if (!autosaveDone && getIntent().getBooleanExtra("guard", false)) { autosaveDone = true; Guard.setEnabled(this, true); }
    }

    /** One number in the summary: the severity shape, the count and its label. */
    private View count(int n, String label, int severity) {
        LinearLayout col = ui.column();
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        int color = n > 0 ? ui.fg(severity) : ui.muted;
        LinearLayout top = ui.row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(ui.icon(Ui.icon(severity), color, 16));
        TextView num = ui.medium(String.valueOf(n), Ui.NUMBER, n > 0 ? ui.fg(severity) : ui.text);
        LinearLayout.LayoutParams nlp = ui.wrap();
        nlp.leftMargin = ui.dp(6);
        top.addView(num, nlp);
        col.addView(top, ui.wrap());
        TextView l = ui.text(label, Ui.LABEL, ui.muted);
        l.setGravity(Gravity.CENTER);
        col.addView(l);
        col.setContentDescription(n + " " + label);
        return col;
    }

    private LinearLayout.LayoutParams cell() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(ui.hairline);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ui.dp(1), ViewGroup.LayoutParams.MATCH_PARENT);
        lp.topMargin = ui.dp(4);
        lp.bottomMargin = ui.dp(4);
        v.setLayoutParams(lp);
        return v;
    }

    private LinearLayout appCard(Scanner.AppReport a) {
        int severity = a.trusted ? Scanner.INFO : a.severity();
        LinearLayout c = ui.card();
        String pkgToOpen = a.profile == null ? a.pkg : null;
        if (pkgToOpen != null) {
            c.setBackground(ui.pressable(ui.surface, ui.hairline, 16));
            c.setClickable(true);
            c.setOnClickListener(v -> {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkgToOpen));
                try { startActivity(i); } catch (Exception ignored) { }
            });
        }

        FlowLayout head = new FlowLayout(this, ui.dp(8));
        head.addView(ui.severity(severity));
        for (String tag : a.tags()) head.addView(ui.pill(tag, ui.muted, ui.surfaceAlt));
        c.addView(head);

        c.addView(ui.medium(a.label, Ui.HEADING, ui.text), ui.gap(8));
        TextView pkg = ui.text(a.pkg, Ui.LABEL, ui.muted);
        pkg.setTypeface(Typeface.MONOSPACE);
        c.addView(pkg, ui.gap(2));
        String from = "from: " + a.installer;
        if (!a.installed.isEmpty()) from += "   installed " + a.installed + ", updated " + a.updated;
        c.addView(ui.text(from, Ui.SMALL, ui.muted), ui.gap(4));

        List<String> info = new ArrayList<>();
        for (Scanner.Flag f : a.flags) {
            if (f.severity == Scanner.INFO) { info.add(f.text); continue; }
            LinearLayout line = ui.row();
            line.setLayoutParams(ui.gap(12));
            ImageView dot = ui.icon(Ui.icon(f.severity), ui.fg(f.severity), 18);
            ((LinearLayout.LayoutParams) dot.getLayoutParams()).topMargin = ui.dp(1);
            line.addView(dot);
            LinearLayout words = ui.column();
            words.addView(ui.text(f.text, Ui.BODY, ui.text));
            words.addView(ui.text("Why: " + f.why, Ui.SMALL, ui.muted), ui.gap(2));
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            wlp.leftMargin = ui.dp(10);
            line.addView(words, wlp);
            c.addView(line);
        }
        if (!info.isEmpty()) c.addView(ui.text("holds: " + android.text.TextUtils.join(", ", info), Ui.SMALL, ui.muted), ui.gap(12));

        if (a.severity() >= Scanner.MEDIUM || a.trusted) {
            String key = a.profile == null ? a.pkg : "profile:" + a.pkg;
            Button b = ui.button(a.trusted ? "Forget" : "Mark as known", Ui.SECONDARY, () -> { scanner.setTrusted(key, !a.trusted); rescanInPlace(); });
            c.addView(b, ui.wrap(12));
        }
        return c;
    }

    private void toggleGuard() {
        if (Guard.enabled(this)) { Guard.setEnabled(this, false); rescanInPlace(); return; }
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
        rescanInPlace();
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

    /**
     * A check: the severity marker on top, then what was found and why it matters.
     * A check the app cannot make has nothing to report as OK, so its lowest level reads as a note.
     */
    private LinearLayout card(int severity, String head, String body, boolean manual) {
        LinearLayout c = ui.card();
        c.addView(manual && severity <= Scanner.INFO ? ui.note() : ui.severity(severity));
        c.addView(ui.medium(head, Ui.HEADING, ui.text), ui.gap(8));
        if (body != null) c.addView(ui.text(body, Ui.BODY, ui.muted), ui.gap(4));
        return c;
    }
}
