package dev.titasdas.snoopwatch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The always-on watcher. Takes a snapshot of what every app can do, diffs it against the
 * last snapshot, and raises a notification plus a line in Download/SnoopWatch/alerts.md
 * for every change that matters. Called at boot, on system events, and every 15 minutes.
 */
public final class Guard {

    public static final String CH_ALERTS = "alerts", CH_GUARD = "guard";
    public static final int JOB_ID = 7001, FGS_ID = 7002;
    private static final String PREFS = "guard";

    public static boolean enabled(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", false);
    }

    public static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("enabled", on).apply();
        if (on) { scheduleJob(c); startService(c); }
        else { stopService(c); ((JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE)).cancel(JOB_ID); }
    }

    public static String status(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!p.getBoolean("enabled", false)) return "Boot guard is OFF. Turn it on to be alerted when something changes while you are not looking.";
        String last = p.getString("last_check", "never");
        int n = p.getInt("alert_count", 0);
        String lastAlert = p.getString("last_alert", "");
        return "Boot guard is ON. Last check " + last + ". " + n + " alert(s) so far."
                + (lastAlert.isEmpty() ? "" : "\nLast alert: " + lastAlert);
    }

    public static void startService(Context c) {
        Intent i = new Intent(c, GuardService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Exception ignored) { /* background start not allowed right now; the job will retry */ }
    }

    public static void stopService(Context c) {
        c.stopService(new Intent(c, GuardService.class));
    }

    public static void scheduleJob(Context c) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(c, CheckJob.class))
                .setPeriodic(15 * 60 * 1000L)
                .setPersisted(true)
                .build();
        js.schedule(job);
    }

    public static void ensureChannels(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CH_ALERTS) == null) {
            NotificationChannel a = new NotificationChannel(CH_ALERTS, "SnoopWatch alerts", NotificationManager.IMPORTANCE_HIGH);
            a.setDescription("Something on the phone gained the power to spy");
            nm.createNotificationChannel(a);
        }
        if (nm.getNotificationChannel(CH_GUARD) == null) {
            NotificationChannel g = new NotificationChannel(CH_GUARD, "SnoopWatch guard", NotificationManager.IMPORTANCE_MIN);
            g.setDescription("Shows that the guard is running");
            nm.createNotificationChannel(g);
        }
    }

    public static Notification guardNotification(Context c, String text) {
        ensureChannels(c);
        return new Notification.Builder(c, CH_GUARD)
                .setSmallIcon(R.drawable.ic_stat_snoopwatch)
                .setColor(c.getColor(R.color.brand))
                .setContentTitle("SnoopWatch guard")
                .setContentText(text)
                .setContentIntent(openApp(c))
                .setOngoing(true)
                .build();
    }

    private static PendingIntent openApp(Context c) {
        Intent i = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(c, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Raise one alert: notification, alerts.md line, and counters. Public so the service can report events it sees directly. */
    public static void alert(Context c, int severity, String text) {
        ensureChannels(c);
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date());
        String line = "- " + stamp + " " + Scanner.severityName(severity) + ": " + text;
        try { Report.appendFile(c, "alerts.md", "# SnoopWatch alerts\n\nEvery change the boot guard noticed.\n\n", line + "\n"); } catch (Exception ignored) { }
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int n = p.getInt("alert_count", 0) + 1;
        p.edit().putInt("alert_count", n).putString("last_alert", stamp + " " + text).apply();
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && Build.VERSION.SDK_INT >= 33) return;
        Notification note = new Notification.Builder(c, CH_ALERTS)
                .setSmallIcon(R.drawable.ic_stat_snoopwatch)
                .setColor(c.getColor(R.color.brand))
                .setContentTitle("SnoopWatch: " + Scanner.severityName(severity))
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openApp(c))
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_ALARM)
                .build();
        nm.notify(1000 + (n % 500), note);
    }

    /**
     * Scan, diff against the stored snapshot, alert on changes, store the new snapshot.
     * Returns the number of alerts raised. Safe to call from any thread.
     */
    public static int check(Context c, String reason) { return check(c, reason, null); }

    /** As check(c, reason), for a check caused by one app (pkg) being installed, updated or removed. */
    public static synchronized int check(Context c, String reason, String pkg) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Scanner.Result r;
        try { r = new Scanner(c).scan(); } catch (Exception e) { android.util.Log.e("SnoopWatch", "guard scan failed", e); return 0; }

        JSONObject now = snapshot(c, r);
        String prevRaw = p.getString("snapshot", null);
        int alerts = 0;
        if (prevRaw != null) {
            try {
                JSONObject prev = new JSONObject(prevRaw);
                // Bluetooth off reports no pairings; keep the last list so turning it back on is not "new".
                if (!now.has("bt") && prev.has("bt")) now.put("bt", prev.get("bt"));
                alerts = diff(c, prev, now, r);
            } catch (Exception ignored) { }
        }
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date());
        p.edit().putString("snapshot", now.toString()).putString("last_check", stamp + " (" + reason + (pkg == null ? "" : " " + pkg) + ")").apply();
        if (alerts > 0 || !reason.equals("15 min check")) logCheck(c, reason, pkg, prevRaw, alerts);
        return alerts;
    }

    /** "Label (pkg)", falling back to the label in the last snapshot for an app that is already gone. */
    public static String label(Context c, String pkg) {
        try {
            PackageManager pm = c.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)) + " (" + pkg + ")";
        } catch (Exception ignored) { }
        try {
            String raw = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("snapshot", null);
            JSONObject o = raw == null ? null : new JSONObject(raw).getJSONObject("apps").optJSONObject(pkg);
            if (o != null) return o.optString("label", pkg) + " (" + pkg + ")";
        } catch (Exception ignored) { }
        return pkg;
    }

    /**
     * One line per check in Download/SnoopWatch/guard.tsv (time, reason, package, label, version,
     * alerts), skipping quiet scheduled checks, so app updates and VPN drops leave a record.
     */
    private static void logCheck(Context c, String reason, String pkg, String prevRaw, int alerts) {
        String label = "", version = "";
        if (pkg != null) {
            try {
                PackageManager pm = c.getPackageManager();
                label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
                version = pm.getPackageInfo(pkg, 0).versionName;
            } catch (Exception ignored) { }
            if (label.isEmpty() && prevRaw != null) {
                try { label = new JSONObject(prevRaw).getJSONObject("apps").getJSONObject(pkg).optString("label", ""); } catch (Exception ignored) { }
            }
        }
        String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date()) + "\t" + reason + "\t"
                + (pkg == null ? "" : pkg) + "\t" + label.replaceAll("[\\t\\n]", " ") + "\t" + (version == null ? "" : version) + "\t" + alerts + "\n";
        try { Report.appendFile(c, "guard.tsv", "time\treason\tpackage\tlabel\tversion\talerts\n", line); } catch (Exception ignored) { }
    }

    private static JSONObject snapshot(Context c, Scanner.Result r) {
        JSONObject apps = new JSONObject();
        try {
            for (Scanner.AppReport a : r.apps) {
                if (a.profile != null) continue;
                JSONObject o = new JSONObject();
                o.put("label", a.label);
                o.put("installer", a.installer);
                o.put("hidden", a.hidden);
                JSONArray flags = new JSONArray();
                for (Scanner.Flag f : a.flags) if (f.severity >= Scanner.MEDIUM) flags.put(f.severity + "|" + f.text + " (why: " + f.why + ")");
                o.put("flags", flags);
                apps.put(a.pkg, o);
            }
        } catch (Exception ignored) { }
        JSONObject s = new JSONObject();
        try {
            s.put("apps", apps);
            JSONArray dev = new JSONArray();
            for (Scanner.Flag f : r.device) dev.put(f.severity + "|" + f.text + " (why: " + f.why + ")");
            s.put("device", dev);
            s.put("vpn", new JSONArray(new ArrayList<>(r.vpnOwners)));
            Set<String> bt = bondedDevices(c);
            if (bt != null) s.put("bt", new JSONArray(new ArrayList<>(bt)));
        } catch (Exception ignored) { }
        return s;
    }

    private static int diff(Context c, JSONObject prev, JSONObject now, Scanner.Result r) throws Exception {
        int n = 0;
        JSONObject pa = prev.getJSONObject("apps"), na = now.getJSONObject("apps");
        for (Iterator<String> it = na.keys(); it.hasNext(); ) {
            String pkg = it.next();
            JSONObject o = na.getJSONObject(pkg);
            String label = o.optString("label", pkg);
            Set<String> newFlags = toSet(o.getJSONArray("flags"));
            if (!pa.has(pkg)) {
                boolean sideloaded = !o.optString("installer").matches("com.android.vending|com.sec.android.app.samsungapps|org.fdroid.fdroid|com.samsung.android.app.updatecenter|com.android.chrome");
                int sev = sideloaded ? Scanner.HIGH : Scanner.MEDIUM;
                alert(c, sev, "New app installed: " + label + " (" + pkg + ") from " + o.optString("installer")
                        + (o.optBoolean("hidden") ? ", with no icon in the app drawer" : "")
                        + (newFlags.isEmpty() ? "" : ". Powers: " + TextUtils.join("; ", strip(newFlags))));
                n++;
                continue;
            }
            Set<String> oldFlags = toSet(pa.getJSONObject(pkg).getJSONArray("flags"));
            for (String f : newFlags) {
                if (oldFlags.contains(f)) continue;
                int sev = Integer.parseInt(f.substring(0, f.indexOf('|')));
                alert(c, sev, label + " gained: " + f.substring(f.indexOf('|') + 1));
                n++;
            }
        }
        for (Iterator<String> it = pa.keys(); it.hasNext(); ) {
            String pkg = it.next();
            if (!na.has(pkg)) {
                try { Report.appendFile(c, "alerts.md", null, "- " + stamp() + " info: app removed: " + pa.getJSONObject(pkg).optString("label", pkg) + " (" + pkg + ")\n"); } catch (Exception ignored) { }
            }
        }
        Set<String> oldDev = toSet(prev.getJSONArray("device")), newDev = toSet(now.getJSONArray("device"));
        for (String d : newDev) if (!oldDev.contains(d)) {
            int sev = Integer.parseInt(d.substring(0, d.indexOf('|')));
            if (sev >= Scanner.HIGH) { alert(c, sev, d.substring(d.indexOf('|') + 1)); n++; }
        }
        Set<String> oldVpn = toSet(prev.getJSONArray("vpn")), newVpn = toSet(now.getJSONArray("vpn"));
        Set<String> trusted = c.getSharedPreferences("baseline", Context.MODE_PRIVATE).getStringSet("trusted", new HashSet<>());
        for (String v : newVpn) if (!oldVpn.contains(v) && !trusted.contains(v)) {
            alert(c, Scanner.HIGH, "A VPN run by " + v + " took over all network traffic. If this is your VPN, mark the app as known in SnoopWatch.");
            n++;
        }
        JSONArray pb = prev.optJSONArray("bt"), nb = now.optJSONArray("bt");
        if (pb != null && nb != null) {
            // Entries are "name MAC"; compare by MAC so a renamed device is not a new pairing.
            Set<String> oldMacs = new HashSet<>();
            for (String b : toSet(pb)) oldMacs.add(b.substring(b.lastIndexOf(' ') + 1));
            for (String b : toSet(nb)) if (!oldMacs.contains(b.substring(b.lastIndexOf(' ') + 1))) { alert(c, Scanner.MEDIUM, "New Bluetooth device paired: " + b); n++; }
        }
        return n;
    }

    /** Paired devices as "name MAC", or null when they cannot be read: no permission, or Bluetooth off (which reports none). */
    private static Set<String> bondedDevices(Context c) {
        try {
            if (c.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return null;
            BluetoothManager bm = c.getSystemService(BluetoothManager.class);
            BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
            if (ad == null || !ad.isEnabled()) return null;
            Set<String> out = new HashSet<>();
            for (BluetoothDevice d : ad.getBondedDevices()) out.add((d.getName() == null ? "unnamed" : d.getName()) + " " + d.getAddress());
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private static Set<String> toSet(JSONArray a) throws Exception {
        Set<String> s = new HashSet<>();
        for (int i = 0; i < a.length(); i++) s.add(a.getString(i));
        return s;
    }

    private static List<String> strip(Set<String> flags) {
        List<String> out = new ArrayList<>();
        for (String f : flags) out.add(f.substring(f.indexOf('|') + 1));
        return out;
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date());
    }
}
