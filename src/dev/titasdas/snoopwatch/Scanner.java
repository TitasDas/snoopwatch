package dev.titasdas.snoopwatch;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.AppOpsManager;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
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
import android.net.Uri;
import android.os.Build;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Inspects every non-system app and reports what each one is able to see or control. */
public final class Scanner {

    public static final int INFO = 0, MEDIUM = 1, HIGH = 2, CRITICAL = 3;

    public static final class Flag {
        public final int severity;
        public final String text, why;
        Flag(int severity, String text, String why) { this.severity = severity; this.text = text; this.why = why; }
    }

    /** Something the app cannot verify itself and wants you to look at, with the reason and a place to look. */
    public static final class ManualCheck {
        public final int severity;
        public final String title, why;
        public final Intent open;
        ManualCheck(int severity, String title, String why, Intent open) { this.severity = severity; this.title = title; this.why = why; this.open = open; }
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
        public final List<ManualCheck> manual = new ArrayList<>();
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
    private Map<String, String> ioc = new HashMap<>();

    public Scanner(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.pm = this.ctx.getPackageManager();
    }

    public Result scan() {
        Result r = new Result();
        ioc = loadIoc();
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
                String inst = Build.VERSION.SDK_INT >= 30
                        ? pm.getInstallSourceInfo(a.pkg).getInstallingPackageName()
                        : pm.getInstallerPackageName(a.pkg);
                a.installer = inst == null ? "unknown" : inst;
                sideloaded = inst == null || !TRUSTED_INSTALLERS.contains(inst);
            } catch (Exception ignored) { }
            if (sideloaded && a.vendorSigned) {
                a.flags.add(new Flag(INFO, "Installed by the phone maker's own tools (Good Lock style module)", "installer is " + a.installer + " but its signing key matches a preinstalled system app"));
            } else if (sideloaded && a.hidden) {
                a.flags.add(new Flag(HIGH, "Not from an app store AND no icon in the app drawer: the classic spyware pattern", "installer is " + a.installer + " (not Play, Galaxy Store, F-Droid or Chrome) and the app has no launcher activity"));
            } else if (sideloaded) {
                a.flags.add(new Flag(MEDIUM, "Not from an app store", "installer recorded by Android is " + a.installer));
            }

            if (accessibility.contains(a.pkg))
                a.flags.add(new Flag(CRITICAL, "Accessibility service ON: can read everything on screen and type for you", "listed in the system's enabled accessibility services"));
            if (admins.contains(a.pkg))
                a.flags.add(new Flag(HIGH, "Active device administrator: can lock, wipe or resist uninstall", "listed in the system's active device admins"));
            if (dpm != null && (dpm.isDeviceOwnerApp(a.pkg) || dpm.isProfileOwnerApp(a.pkg)))
                a.flags.add(new Flag(CRITICAL, "Device/profile owner: full management control of this phone", "the device policy manager names it as owner"));
            if (listeners.contains(a.pkg))
                a.flags.add(new Flag(HIGH, "Notification access ON: reads every notification, including messages", "listed in the system's enabled notification listeners"));
            if (ioc.containsKey(a.pkg))
                a.flags.add(new Flag(CRITICAL, "Known stalkerware: " + ioc.get(a.pkg), "package name is on the Echap stalkerware indicator list"));
            for (String sig : mySigners) if (ioc.containsKey("cert:" + sig))
                a.flags.add(new Flag(CRITICAL, "Signed with a known stalkerware certificate: " + ioc.get("cert:" + sig), "signing certificate hash matches the Echap indicator list"));
            if (SUSPICIOUS_NAME.matcher(a.label.trim()).find())
                a.flags.add(new Flag(HIGH, "Name matches monitoring software or a system-sounding disguise", "label \"" + a.label + "\" matches the suspicious-name pattern"));
            if (r.vpnOwners.contains(a.pkg))
                a.flags.add(new Flag(HIGH, "Running the active VPN right now: all network traffic passes through it", "it owns the network with the VPN transport"));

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
                        for (String[] d : DANGEROUS) if (d[0].equals(p)) a.flags.add(new Flag(INFO, d[1], "permission granted"));
                    }
                }
                if (vpn && !r.vpnOwners.contains(a.pkg))
                    a.flags.add(new Flag(MEDIUM, "Can act as a VPN: would see and route all network traffic while it runs", "declares a VpnService"));
                if (projection) a.flags.add(new Flag(MEDIUM, "Can record or cast the screen after you accept a system prompt", "declares the media-projection foreground service type"));
                if (accDeclared && !accessibility.contains(a.pkg))
                    a.flags.add(new Flag(INFO, "Accessibility service built in (off)", "declares an AccessibilityService that is not enabled"));
                if (adminDeclared && !admins.contains(a.pkg))
                    a.flags.add(new Flag(INFO, "Device admin component built in (inactive)", "declares a DeviceAdminReceiver that is not active"));
                if (listenerDeclared && !listeners.contains(a.pkg))
                    a.flags.add(new Flag(INFO, "Notification listener built in (off)", "declares a NotificationListenerService that is not enabled"));
            }

            if (ops != null) {
                try {
                    if (ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, ai.uid, a.pkg) == AppOpsManager.MODE_ALLOWED)
                        a.flags.add(new Flag(MEDIUM, "Usage access: sees which apps you open and when", "usage-access special permission is allowed"));
                    if (ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, ai.uid, a.pkg) == AppOpsManager.MODE_ALLOWED)
                        a.flags.add(new Flag(MEDIUM, "Draws over other apps: can fake screens or hide things", "display-over-other-apps special permission is allowed"));
                    if (ops.unsafeCheckOpNoThrow("android:request_install_packages", ai.uid, a.pkg) == AppOpsManager.MODE_ALLOWED)
                        a.flags.add(new Flag(MEDIUM, "Allowed to install other apps", "install-unknown-apps special permission is allowed"));
                } catch (SecurityException e) {
                    r.appOpsReadable = false;
                }
            }
            r.apps.add(a);
        }

        addOtherProfiles(r, trusted);
        deviceChecks(r, accessibility);
        manualChecks(r);

        if (r.firstRun) prefs.edit().putStringSet("pkgs", seen).apply();

        Collections.sort(r.apps, (x, y) -> {
            if (x.trusted != y.trusted) return x.trusted ? 1 : -1;
            int d = y.severity() - x.severity();
            return d != 0 ? d : x.label.compareToIgnoreCase(y.label);
        });
        return r;
    }


    private void deviceChecks(Result r, Set<String> accessibility) {
        if (!accessibility.isEmpty()) {
            List<String> l = new ArrayList<>(accessibility); Collections.sort(l);
            r.device.add(new Flag(CRITICAL, "Accessibility services enabled: " + String.join(", ", l), "system setting enabled_accessibility_services"));
        }
        if (r.deviceManaged) r.device.add(new Flag(CRITICAL, "This phone has a device owner (fully managed)", "device policy manager reports a device owner"));
        if (r.vpnActive) {
            Set<String> trusted = ctx.getSharedPreferences("baseline", Context.MODE_PRIVATE).getStringSet("trusted", Collections.emptySet());
            String who = r.vpnOwners.isEmpty() ? "owner not visible to this app" : String.join(", ", r.vpnOwners);
            boolean expected = !r.vpnOwners.isEmpty() && trusted.containsAll(r.vpnOwners);
            r.device.add(new Flag(expected ? INFO : MEDIUM, "A VPN is active (" + who + ")" + (expected ? ", run by an app you marked as known" : ". Whoever runs it sees all traffic. Mark the app as known if this is your VPN."),
                    "a network with the VPN transport exists; Android does not let apps read the always-on VPN setting, so 'known' is used instead"));
        }
        if ("1".equals(global("adb_enabled")))
            r.device.add(new Flag(MEDIUM, "USB debugging is ON", "global setting adb_enabled=1. Anyone with a cable and your unlocked phone can install apps and pull data. Turn it off when the laptop is not in use."));
        if ("1".equals(secure("install_non_market_apps")))
            r.device.add(new Flag(INFO, "Legacy unknown-sources setting is on (no effect since Android 8; installs are allowed per app now)", "secure setting install_non_market_apps=1"));
        // Settings Amnesty's Mobile Verification Toolkit treats as signs of tampering when switched off.
        String[][] mvt = {
                {"package_verifier_user_consent", "Google Play Protect is switched off"},
                {"verifier_verify_adb_installs", "Apps installed over USB are not verified by Play Protect"},
                {"upload_apk_enable", "Play Protect may not send unknown apps for checking"},
                {"package_verifier_enable", "App verification is disabled"},
        };
        for (String[] k : mvt) {
            String v = global(k[0]);
            if (v != null && (v.equals("0") || v.equals("-1")))
                r.device.add(new Flag(MEDIUM, k[1], "global setting " + k[0] + "=" + v + " (safe value is 1)"));
        }
        if (!r.appOpsReadable) r.device.add(new Flag(INFO, "Usage-access and overlay checks were blocked by the system on this build", "AppOps denied the query"));
    }

    private void manualChecks(Result r) {
        r.manual.add(new ManualCheck(HIGH, "Accounts signed in on this phone",
                "Android does not let an app list other apps' accounts, so I cannot see them. A stranger's Google or Samsung account on the phone can sync contacts, photos, location and Find Hub to them. Make sure every account is yours.",
                new Intent(Settings.ACTION_SYNC_SETTINGS)));
        if (installedAndEnabled("com.microsoft.appmanager"))
            r.manual.add(new ManualCheck(MEDIUM, "Link to Windows is present",
                    "It can mirror notifications, photos, calls and the screen to a PC. I cannot list which PCs are linked. Open it and remove any PC that is not yours.",
                    pm.getLaunchIntentForPackage("com.microsoft.appmanager")));
        List<String> bonded = bondedDevices();
        r.manual.add(new ManualCheck(bonded == null ? MEDIUM : INFO,
                bonded == null ? "Bluetooth pairings (cannot list right now)" : "Bluetooth pairings: " + bonded.size() + " device(s)",
                bonded == null ? "Either Bluetooth is off or the permission is missing (turn the guard on to grant it). When available I list the paired devices and alert on new pairings."
                        : "Paired: " + String.join(", ", bonded) + ". A paired device you do not recognise can receive audio and notifications. Remove any you do not own.",
                new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
        r.manual.add(new ManualCheck(INFO, "Work profile and Secure Folder contents",
                "I can only read app names inside the work profile, and nothing inside Secure Folder. Open Shelter and Secure Folder and check their app lists yourself.",
                pm.getLaunchIntentForPackage("net.typeblog.shelter")));
        r.manual.add(new ManualCheck(MEDIUM, "Devices signed into your Google account",
                "Someone with your Google password can read mail, photos, location history and locate the phone from another device without touching this phone. Not visible to any app. Review the device list and turn on 2-step verification.",
                new Intent(Intent.ACTION_VIEW, Uri.parse("https://myaccount.google.com/device-activity"))));
        r.manual.add(new ManualCheck(MEDIUM, "Devices signed into your Samsung account",
                "Samsung Find and SmartThings Find can locate and ring this phone from any device on the account. Not visible to any app.",
                new Intent(Intent.ACTION_VIEW, Uri.parse("https://account.samsung.com/membership/devices"))));
        Intent pp = new Intent().setClassName("com.google.android.gms", "com.google.android.gms.security.settings.VerifyAppsSettingsActivity");
        r.manual.add(new ManualCheck(INFO, "Google Play Protect",
                "Google's own scanner knows malware signatures I do not. Make sure it is on and run a scan.",
                pp.resolveActivity(pm) != null ? pp : new Intent(Settings.ACTION_SECURITY_SETTINGS)));
        r.manual.add(new ManualCheck(INFO, "Samsung Auto Blocker",
                "Blocks sideloading and USB commands at the system level, which closes the two channels most spyware uses to get in. Trade-off: with 'Block commands via USB' on, adb from the laptop stops working. Settings > Security and privacy > Auto Blocker.",
                new Intent(Settings.ACTION_SECURITY_SETTINGS)));
        r.manual.add(new ManualCheck(INFO, "Apps that look for specific other apps",
                "An app can declare a short list of packages it wants to detect (banking apps do this for malware checks) without the 'see all apps' permission. That list is inside each APK and not readable here.",
                null));
    }

    private String secure(String key) {
        try { return Settings.Secure.getString(ctx.getContentResolver(), key); } catch (SecurityException e) { return null; }
    }

    private String global(String key) {
        try { return Settings.Global.getString(ctx.getContentResolver(), key); } catch (SecurityException e) { return null; }
    }

    private boolean installedAndEnabled(String pkg) {
        try { return pm.getApplicationInfo(pkg, 0).enabled; } catch (Exception e) { return false; }
    }

    private List<String> bondedDevices() {
        try {
            if (ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return null;
            BluetoothManager bm = ctx.getSystemService(BluetoothManager.class);
            BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
            if (ad == null || !ad.isEnabled()) return null;
            List<String> out = new ArrayList<>();
            for (BluetoothDevice d : ad.getBondedDevices()) out.add(d.getName() == null ? d.getAddress() : d.getName());
            Collections.sort(out);
            return out;
        } catch (Exception e) { return null; }
    }

    private Map<String, String> loadIoc() {
        Map<String, String> m = new HashMap<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(ctx.getResources().openRawResource(R.raw.stalkerware)))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("#") || line.trim().isEmpty()) continue;
                int tab = line.indexOf('\t');
                if (tab < 0) continue;
                m.put(line.substring(0, tab).trim(), line.substring(tab + 1).trim());
            }
        } catch (Exception ignored) { }
        return m;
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
            for (Signature s : sigs) {
                for (String algo : new String[]{"SHA-256", "SHA-1"}) {
                    byte[] d = MessageDigest.getInstance(algo).digest(s.toByteArray());
                    StringBuilder b = new StringBuilder();
                    for (byte x : d) b.append(String.format("%02x", x));
                    out.add(b.toString());
                }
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
                a.flags.add(new Flag(INFO, "Separate profile: permissions cannot be read from here", "Android isolates profiles from each other"));
                if (ioc.containsKey(a.pkg))
                    a.flags.add(new Flag(CRITICAL, "Known stalkerware: " + ioc.get(a.pkg), "package name is on the Echap stalkerware indicator list"));
                if (SUSPICIOUS_NAME.matcher(a.label.trim()).find())
                    a.flags.add(new Flag(HIGH, "Name matches monitoring software or a system-sounding disguise", "label \"" + a.label + "\" matches the suspicious-name pattern"));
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
