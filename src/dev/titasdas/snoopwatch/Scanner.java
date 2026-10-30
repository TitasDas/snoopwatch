package dev.titasdas.snoopwatch;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.AppOpsManager;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.InstallSourceInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.pm.Signature;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;

import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Inspects every non-system app and reports what each one is able to see or control. */
public final class Scanner {

    public static final int INFO = 0, MEDIUM = 1, HIGH = 2, CRITICAL = 3;

    public static final class Flag {
        public final int severity;
        public final String text;
        Flag(int severity, String text) { this.severity = severity; this.text = text; }
    }

    public static final class AppReport {
        public String pkg, label, installer = "unknown", profile = null, installed = "", updated = "";
        public boolean isNew, hidden, disabled, trusted, vendorSigned;
        public final List<Flag> flags = new ArrayList<>();
        public int severity() {
            int s = INFO;
            for (Flag f : flags) s = Math.max(s, f.severity);
            if (isNew && s < MEDIUM) s = MEDIUM;
            return s;
        }
        public List<String> tags() {
            List<String> t = new ArrayList<>();
            if (isNew) t.add("NEW");
            if (trusted) t.add("known");
            if (hidden) t.add("hidden");
            if (disabled) t.add("disabled");
            if (vendorSigned) t.add("signed like a preinstalled app");
            if (profile != null) t.add(profile);
            return t;
        }
    }

    public static final class Result {
        public final List<AppReport> apps = new ArrayList<>();
        public final List<Flag> device = new ArrayList<>();
        public boolean vpnActive, deviceManaged, firstRun, appOpsReadable = true;
        public int scanned;
        public Set<String> vpnOwners = new HashSet<>();
    }

    private static final Set<String> TRUSTED_INSTALLERS = new HashSet<>(Arrays.asList(
            "com.android.vending", "com.sec.android.app.samsungapps", "org.fdroid.fdroid",
            "com.samsung.android.app.updatecenter", "com.android.chrome"));

    private static final Pattern SUSPICIOUS_NAME = Pattern.compile(
            "(?i)(\\bspy|stalk|stealth|keylog|cerberus|hoverwatch|flexispy|xnspy|spyic|spyzie|cocospy|"
          + "truthspy|mobistealth|ikeymonitor|mobile ?tracker|phone ?tracker|parental control|"
          + "^system ?(service|update|sync)s?$|^sync ?services?$|^device ?health$|^update ?service$|^wi-?fi ?service$|^settings$)");

    private static final Set<String> KNOWN_MONITORING_PKGS = new HashSet<>(Arrays.asList(
            "com.lsdroid.cerberus"));

    private static final String[][] DANGEROUS = {
            {"android.permission.RECORD_AUDIO", "Microphone"},
            {"android.permission.CAMERA", "Camera"},
            {"android.permission.ACCESS_FINE_LOCATION", "Precise location"},
            {"android.permission.ACCESS_BACKGROUND_LOCATION", "Location in background"},
            {"android.permission.READ_SMS", "Read SMS"},
            {"android.permission.RECEIVE_SMS", "Intercept incoming SMS"},
            {"android.permission.READ_CALL_LOG", "Call log"},
            {"android.permission.READ_CONTACTS", "Contacts"},
            {"android.permission.READ_PHONE_STATE", "Phone state / number"},
            {"android.permission.READ_CALENDAR", "Calendar"},
            {"android.permission.BODY_SENSORS", "Body sensors"},
            {"android.permission.QUERY_ALL_PACKAGES", "List of every app you have installed"},
    };

    private final Context ctx;
    private final PackageManager pm;
    private final SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);

    public Scanner(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.pm = this.ctx.getPackageManager();
    }

    public Result scan() {
        Result r = new Result();
        Set<String> accessibility = enabledAccessibilityPackages();
        Set<String> listeners = enabledNotificationListeners();
        Set<String> admins = activeAdminPackages();
        DevicePolicyManager dpm = (DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
        AppOpsManager ops = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
        findVpn(r);

        SharedPreferences prefs = ctx.getSharedPreferences("baseline", Context.MODE_PRIVATE);
        Set<String> known = prefs.getStringSet("pkgs", null);
        Set<String> trusted = prefs.getStringSet("trusted", Collections.emptySet());
        r.firstRun = known == null;
        Set<String> seen = new HashSet<>();

        List<ApplicationInfo> all = pm.getInstalledApplications(0);
        Set<String> systemSigners = new HashSet<>();
        if (dpm != null) for (ApplicationInfo ai : all) if (dpm.isDeviceOwnerApp(ai.packageName)) r.deviceManaged = true;
        for (ApplicationInfo ai : all)
            if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) systemSigners.addAll(signers(ai.packageName));

        for (ApplicationInfo ai : all) {
            boolean system = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            if (system || ai.packageName.equals(ctx.getPackageName())) continue;
            r.scanned++;
            seen.add(ai.packageName);

            AppReport a = new AppReport();
            a.pkg = ai.packageName;
            a.label = String.valueOf(pm.getApplicationLabel(ai));
            a.isNew = known != null && !known.contains(a.pkg);
            a.trusted = trusted.contains(a.pkg);
            a.hidden = pm.getLaunchIntentForPackage(a.pkg) == null;
            a.disabled = !ai.enabled;
            Set<String> mySigners = signers(a.pkg);
            for (String s : mySigners) if (systemSigners.contains(s)) a.vendorSigned = true;

            boolean sideloaded = false;
            try {
                InstallSourceInfo src = pm.getInstallSourceInfo(a.pkg);
                String inst = src.getInstallingPackageName();
                a.installer = inst == null ? "unknown" : inst;
                sideloaded = inst == null || !TRUSTED_INSTALLERS.contains(inst);
            } catch (PackageManager.NameNotFoundException ignored) { }
            if (sideloaded && a.vendorSigned) {
                a.flags.add(new Flag(INFO, "Signed with the same key as a preinstalled app, so installed by the maker's own tools (Good Lock style)"));
            } else if (sideloaded && a.hidden) {
                a.flags.add(new Flag(HIGH, "Not from an app store AND no icon in the app drawer: the classic spyware pattern"));
            } else if (sideloaded) {
                a.flags.add(new Flag(MEDIUM, "Not from an app store (installer: " + a.installer + ")"));
            }

            if (accessibility.contains(a.pkg))
                a.flags.add(new Flag(CRITICAL, "Accessibility service ON: can read everything on screen and type for you"));
            if (admins.contains(a.pkg))
                a.flags.add(new Flag(HIGH, "Active device administrator: can lock, wipe or resist uninstall"));
            if (dpm != null && (dpm.isDeviceOwnerApp(a.pkg) || dpm.isProfileOwnerApp(a.pkg)))
                a.flags.add(new Flag(CRITICAL, "Device/profile owner: full management control of this phone"));
            if (listeners.contains(a.pkg))
                a.flags.add(new Flag(HIGH, "Notification access ON: reads every notification, including messages"));
            if (KNOWN_MONITORING_PKGS.contains(a.pkg) || SUSPICIOUS_NAME.matcher(a.label.trim()).find())
                a.flags.add(new Flag(HIGH, "Name matches known monitoring or disguised software"));
            if (r.vpnOwners.contains(a.pkg))
                a.flags.add(new Flag(HIGH, "Running the active VPN right now: all network traffic passes through it"));

            PackageInfo pi = null;
            try {
                pi = pm.getPackageInfo(a.pkg, PackageManager.GET_PERMISSIONS
                        | PackageManager.GET_SERVICES | PackageManager.GET_RECEIVERS);
            } catch (Exception ignored) { }

            if (pi != null) {
                a.installed = day.format(new Date(pi.firstInstallTime));
                a.updated = day.format(new Date(pi.lastUpdateTime));
                boolean vpn = false, projection = false, accDeclared = false, adminDeclared = false, listenerDeclared = false;
                if (pi.services != null) for (ServiceInfo si : pi.services) {
                    if ("android.permission.BIND_VPN_SERVICE".equals(si.permission)) vpn = true;
                    if ("android.permission.BIND_ACCESSIBILITY_SERVICE".equals(si.permission)) accDeclared = true;
                    if ("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE".equals(si.permission)) listenerDeclared = true;
                    if ((si.getForegroundServiceType() & ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) != 0) projection = true;
                }
                if (pi.receivers != null) for (ActivityInfo ri : pi.receivers)
                    if ("android.permission.BIND_DEVICE_ADMIN".equals(ri.permission)) adminDeclared = true;
                if (pi.requestedPermissions != null && pi.requestedPermissionsFlags != null) {
                    for (int i = 0; i < pi.requestedPermissions.length; i++) {
                        String p = pi.requestedPermissions[i];
                        boolean granted = (pi.requestedPermissionsFlags[i] & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0;
                        if ("android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION".equals(p)) projection = true;
                        if (!granted) continue;
                        for (String[] d : DANGEROUS) if (d[0].equals(p)) a.flags.add(new Flag(INFO, d[1]));
                    }
                }
                if (vpn && !r.vpnOwners.contains(a.pkg))
                    a.flags.add(new Flag(MEDIUM, "Can act as a VPN: would see and route all network traffic while it runs"));
                if (projection) a.flags.add(new Flag(MEDIUM, "Can record or cast the screen after you accept a system prompt"));
                if (accDeclared && !accessibility.contains(a.pkg))
                    a.flags.add(new Flag(INFO, "Accessibility service built in (off)"));
                if (adminDeclared && !admins.contains(a.pkg))
                    a.flags.add(new Flag(INFO, "Device admin component built in (inactive)"));
                if (listenerDeclared && !listeners.contains(a.pkg))
                    a.flags.add(new Flag(INFO, "Notification listener built in (off)"));
            }

            if (ops != null) {
                try {
                    if (ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, ai.uid, a.pkg) == AppOpsManager.MODE_ALLOWED)
                        a.flags.add(new Flag(MEDIUM, "Usage access: sees which apps you open and when"));
                    if (ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, ai.uid, a.pkg) == AppOpsManager.MODE_ALLOWED)
                        a.flags.add(new Flag(MEDIUM, "Draws over other apps: can fake screens or hide things"));
                } catch (SecurityException e) {
                    r.appOpsReadable = false;
                }
            }
            r.apps.add(a);
        }

        addOtherProfiles(r, trusted);

        if (!accessibility.isEmpty()) {
            List<String> l = new ArrayList<>(accessibility); Collections.sort(l);
            r.device.add(new Flag(CRITICAL, "Accessibility services enabled: " + String.join(", ", l)));
        }
        if (r.deviceManaged) r.device.add(new Flag(CRITICAL, "This phone has a device owner (fully managed)"));
        if (r.vpnActive) {
            String who = r.vpnOwners.isEmpty() ? "owner not visible to this app" : String.join(", ", r.vpnOwners);
            r.device.add(new Flag(MEDIUM, "A VPN is active (" + who + "). Whoever runs it sees all traffic."));
        }
        if (!r.appOpsReadable) r.device.add(new Flag(INFO, "Usage-access and overlay checks were blocked by the system on this build"));

        if (r.firstRun) prefs.edit().putStringSet("pkgs", seen).apply();

        Collections.sort(r.apps, (x, y) -> {
            if (x.trusted != y.trusted) return x.trusted ? 1 : -1;
            int d = y.severity() - x.severity();
            return d != 0 ? d : x.label.compareToIgnoreCase(y.label);
        });
        return r;
    }

    /** Record the current app set as the baseline, so later scans only flag what changed. */
    public void acceptBaseline() {
        Set<String> seen = new HashSet<>();
        for (ApplicationInfo ai : pm.getInstalledApplications(0))
            if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) == 0) seen.add(ai.packageName);
        ctx.getSharedPreferences("baseline", Context.MODE_PRIVATE).edit().putStringSet("pkgs", seen).apply();
    }

    /** Mark or unmark an app as known, so it sorts last and leaves the alert counts. */
    public void setTrusted(String pkg, boolean trusted) {
        SharedPreferences prefs = ctx.getSharedPreferences("baseline", Context.MODE_PRIVATE);
        Set<String> t = new HashSet<>(prefs.getStringSet("trusted", Collections.emptySet()));
        if (trusted) t.add(pkg); else t.remove(pkg);
        prefs.edit().putStringSet("trusted", t).apply();
    }

    private Set<String> signers(String pkg) {
        Set<String> out = new HashSet<>();
        try {
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
            if (pi.signingInfo == null) return out;
            Signature[] sigs = pi.signingInfo.getApkContentsSigners();
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Signature s : sigs) {
                byte[] d = md.digest(s.toByteArray());
                StringBuilder b = new StringBuilder();
                for (byte x : d) b.append(String.format("%02x", x));
                out.add(b.toString());
            }
        } catch (Exception ignored) { }
        return out;
    }

    private void findVpn(Result r) {
        ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        List<Network> nets = new ArrayList<>(Arrays.asList(cm.getAllNetworks()));
        Network active = cm.getActiveNetwork();
        if (active != null && !nets.contains(active)) nets.add(active);
        for (Network n : nets) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
            r.vpnActive = true;
            int uid = nc.getOwnerUid();
            if (uid > 0) {
                String[] pkgs = pm.getPackagesForUid(uid);
                if (pkgs != null) r.vpnOwners.addAll(Arrays.asList(pkgs));
            }
        }
    }

    private void addOtherProfiles(Result r, Set<String> trusted) {
        LauncherApps la = (LauncherApps) ctx.getSystemService(Context.LAUNCHER_APPS_SERVICE);
        if (la == null) return;
        UserHandle me = Process.myUserHandle();
        for (UserHandle u : la.getProfiles()) {
            if (u.equals(me)) continue;
            List<LauncherActivityInfo> acts;
            try { acts = la.getActivityList(null, u); } catch (SecurityException e) { continue; }
            Set<String> done = new HashSet<>();
            for (LauncherActivityInfo lai : acts) {
                ApplicationInfo ai = lai.getApplicationInfo();
                if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0 || !done.add(ai.packageName)) continue;
                AppReport a = new AppReport();
                a.pkg = ai.packageName;
                a.label = String.valueOf(lai.getLabel());
                a.profile = "Work profile";
                a.installer = "n/a";
                a.trusted = trusted.contains("profile:" + a.pkg);
                a.flags.add(new Flag(INFO, "Separate profile: permissions cannot be read from here"));
                if (SUSPICIOUS_NAME.matcher(a.label.trim()).find())
                    a.flags.add(new Flag(HIGH, "Name matches known monitoring or disguised software"));
                r.apps.add(a);
            }
        }
    }

    private Set<String> enabledAccessibilityPackages() {
        Set<String> s = new HashSet<>();
        AccessibilityManager am = (AccessibilityManager) ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
        if (am != null) {
            for (AccessibilityServiceInfo i : am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
                if (i.getResolveInfo() != null && i.getResolveInfo().serviceInfo != null)
                    s.add(i.getResolveInfo().serviceInfo.packageName);
            }
        }
        addComponents(s, Settings.Secure.getString(ctx.getContentResolver(), "enabled_accessibility_services"));
        return s;
    }

    private Set<String> enabledNotificationListeners() {
        Set<String> s = new HashSet<>();
        addComponents(s, Settings.Secure.getString(ctx.getContentResolver(), "enabled_notification_listeners"));
        return s;
    }

    private static void addComponents(Set<String> out, String raw) {
        if (raw == null) return;
        for (String c : raw.split(":")) {
            ComponentName cn = ComponentName.unflattenFromString(c.trim());
            if (cn != null) out.add(cn.getPackageName());
            else if (c.contains("/")) out.add(c.substring(0, c.indexOf('/')));
        }
    }

    private Set<String> activeAdminPackages() {
        Set<String> s = new HashSet<>();
        DevicePolicyManager dpm = (DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
        if (dpm != null && dpm.getActiveAdmins() != null)
            for (ComponentName cn : dpm.getActiveAdmins()) s.add(cn.getPackageName());
        return s;
    }

    public static String severityName(int s) {
        switch (s) {
            case CRITICAL: return "CRITICAL";
            case HIGH: return "HIGH";
            case MEDIUM: return "CHECK";
            default: return "ok";
        }
    }
}
