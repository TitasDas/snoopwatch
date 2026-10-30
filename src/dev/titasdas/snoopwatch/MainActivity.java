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
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.Executors;
import java.util.function.Consumer;

public class MainActivity extends Activity {

    private LinearLayout root;
    private TextView banner;
    private Scanner scanner;
    private Consumer<Integer> recordingCallback;
    private boolean beingRecorded;
    private Scanner.Result last;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        scanner = new Scanner(this);

        ScrollView sv = new ScrollView(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFocusableInTouchMode(true);
        root.setDescendantFocusability(android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        int p = dp(16);
        root.setPadding(p, p, p, p);
        sv.addView(root);
        setContentView(sv);

        banner = new TextView(this);
        banner.setVisibility(View.GONE);
        banner.setTextColor(Color.WHITE);
        banner.setBackgroundColor(0xFFB00020);
        banner.setPadding(p, dp(12), p, dp(12));
        banner.setTypeface(Typeface.DEFAULT_BOLD);
        banner.setText("SCREEN IS BEING RECORDED OR SHARED RIGHT NOW");

        rescan();
    }

    private boolean autosaveDone;

    @Override protected void onStart() {
        super.onStart();
        if (Build.VERSION.SDK_INT >= 35) {
            WindowManager wm = getSystemService(WindowManager.class);
            recordingCallback = state -> runOnUiThread(() -> {
                beingRecorded = state == WindowManager.SCREEN_RECORDING_STATE_VISIBLE;
                banner.setVisibility(beingRecorded ? View.VISIBLE : View.GONE);
            });
            try {
                int state = wm.addScreenRecordingCallback(Executors.newSingleThreadExecutor(), recordingCallback);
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
        root.removeAllViews();
        TextView t = text("Scanning…", 16, false);
        root.addView(t);
        Executors.newSingleThreadExecutor().execute(() -> {
            Scanner.Result r = scanner.scan();
            new Handler(Looper.getMainLooper()).post(() -> render(r));
        });
    }

    private void render(Scanner.Result r) {
        last = r;
        Executors.newSingleThreadExecutor().execute(() -> {
            try { Report.appendHistory(this, r); } catch (Exception ignored) { }
        });
        root.removeAllViews();
        root.addView(banner);
        banner.setVisibility(beingRecorded ? View.VISIBLE : View.GONE);

        int crit = 0, high = 0, check = 0, fresh = 0;
        for (Scanner.AppReport a : r.apps) {
            int s = a.severity();
            if (s == Scanner.CRITICAL) crit++; else if (s == Scanner.HIGH) high++; else if (s == Scanner.MEDIUM) check++;
            if (a.isNew) fresh++;
        }
        TextView title = text("SnoopWatch", 24, true);
        root.addView(title);
        String summary = r.scanned + " third-party apps scanned.  " + crit + " critical, " + high + " high, " + check + " to check.";
        if (r.firstRun) summary += "\nFirst run: this app set is now the baseline. New installs will be flagged next time.";
        else if (fresh > 0) summary += "\n" + fresh + " app(s) installed since the baseline.";
        root.addView(text(summary, 14, false));

        root.addView(text("What this can and cannot see", 13, true));
        root.addView(text("Without root, no app can read another app's network packets or watch it record the screen. "
                + "What it CAN do: list every app that holds the power to do those things, and tell you if the screen is being recorded while SnoopWatch is open. "
                + "Android's own green dot (top right) is the live microphone/camera indicator.\n\n"
                + "Every scan adds a line to Download/SnoopWatch/history.md on this phone. Save report writes the full list there too.", 12, false));

        for (Scanner.Flag f : r.device) root.addView(card(f.severity, Scanner.severityName(f.severity) + "  " + f.text, null, null));

        root.addView(text("Settings pages worth checking", 13, true));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(button("Accessibility", Settings.ACTION_ACCESSIBILITY_SETTINGS));
        row.addView(button("Notif. access", Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
        row.addView(button("Usage access", Settings.ACTION_USAGE_ACCESS_SETTINGS));
        row.addView(button("VPN", Settings.ACTION_VPN_SETTINGS));
        row.addView(button("Overlay", Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
        row.addView(button("Device admins", Settings.ACTION_SECURITY_SETTINGS));
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.addView(row);
        root.addView(hs);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button rescanBtn = new Button(this); rescanBtn.setText("Rescan"); rescanBtn.setOnClickListener(v -> rescan());
        Button baseBtn = new Button(this); baseBtn.setText("Accept as baseline");
        baseBtn.setOnClickListener(v -> { scanner.acceptBaseline(); rescan(); });
        Button saveBtn = new Button(this); saveBtn.setText("Save report");
        saveBtn.setOnClickListener(v -> saveReport());
        actions.addView(rescanBtn); actions.addView(baseBtn); actions.addView(saveBtn);
        root.addView(actions);

        root.addView(text("Apps, most capable first (tap to open its settings)", 13, true));
        for (Scanner.AppReport a : r.apps) {
            StringBuilder head = new StringBuilder();
            head.append(Scanner.severityName(a.severity())).append("  ").append(a.label);
            if (a.isNew) head.append("  [NEW]");
            if (a.profile != null) head.append("  [").append(a.profile).append("]");
            StringBuilder body = new StringBuilder(a.pkg).append("\nfrom: ").append(a.installer);
            java.util.List<String> info = new java.util.ArrayList<>();
            for (Scanner.Flag f : a.flags) {
                if (f.severity == Scanner.INFO) info.add(f.text); else body.append("\n• ").append(f.text);
            }
            if (!info.isEmpty()) body.append("\nholds: ").append(TextUtils.join(", ", info));
            root.addView(card(a.severity(), head.toString(), body.toString(), a.profile == null ? a.pkg : null));
        }
        View parent = (View) root.getParent();
        parent.post(() -> parent.scrollTo(0, 0));
        if (!autosaveDone && getIntent().getBooleanExtra("autosave", false)) { autosaveDone = true; saveReport(); }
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
        TextView h = text(head, 15, true);
        c.addView(h);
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

    private Button button(String label, String action) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(v -> { try { startActivity(new Intent(action)); } catch (Exception ignored) { } });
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
