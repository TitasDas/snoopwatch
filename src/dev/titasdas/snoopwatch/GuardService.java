package dev.titasdas.snoopwatch;

import android.accounts.AccountManager;
import android.app.Service;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.database.ContentObserver;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Foreground service that listens for the events that matter and runs Guard.check on each. */
public class GuardService extends Service {

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private BroadcastReceiver receiver;
    private ContentObserver observer;
    private ConnectivityManager.NetworkCallback vpnCallback;

    @Override public void onCreate() {
        super.onCreate();
        startForeground(Guard.FGS_ID, Guard.guardNotification(this, "Watching for new apps, new powers and VPN or pairing changes"),
                Build.VERSION.SDK_INT >= 34 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : 0);

        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                String a = i.getAction() == null ? "" : i.getAction();
                if (a.equals(AccountManager.LOGIN_ACCOUNTS_CHANGED_ACTION)) {
                    Guard.alert(c, Scanner.HIGH, "An account was added or removed on this phone. Open Settings > Accounts and backup > Manage accounts and make sure every account is yours.");
                } else if (a.equals(BluetoothDevice.ACTION_BOND_STATE_CHANGED)) {
                    int state = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
                    if (state == BluetoothDevice.BOND_BONDED) run("bluetooth pairing");
                } else if (i.getData() != null && "package".equals(i.getData().getScheme())) {
                    // An update arrives as REMOVED, ADDED, REPLACED; one check on REPLACED is enough.
                    if (i.getBooleanExtra(Intent.EXTRA_REPLACING, false) && !a.equals(Intent.ACTION_PACKAGE_REPLACED)) return;
                    String what = a.equals(Intent.ACTION_PACKAGE_REPLACED) ? "app updated" : a.equals(Intent.ACTION_PACKAGE_ADDED) ? "app installed" : "app removed";
                    run(what, i.getData().getSchemeSpecificPart());
                } else {
                    run(a.substring(a.lastIndexOf('.') + 1).toLowerCase());
                }
            }
        };
        IntentFilter pkgs = new IntentFilter();
        pkgs.addAction(Intent.ACTION_PACKAGE_ADDED);
        pkgs.addAction(Intent.ACTION_PACKAGE_REPLACED);
        pkgs.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pkgs.addDataScheme("package");
        IntentFilter misc = new IntentFilter();
        misc.addAction(AccountManager.LOGIN_ACCOUNTS_CHANGED_ACTION);
        misc.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        misc.addAction("android.app.action.DEVICE_OWNER_CHANGED");
        misc.addAction("android.app.action.DEVICE_ADMIN_ENABLED");
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, pkgs, Context.RECEIVER_NOT_EXPORTED);
            registerReceiver(receiver, misc, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(receiver, pkgs);
            registerReceiver(receiver, misc);
        }

        observer = new ContentObserver(ui) {
            @Override public void onChange(boolean selfChange) { run("settings change"); }
        };
        for (String key : new String[]{"enabled_accessibility_services", "enabled_notification_listeners", "always_on_vpn_app"})
            getContentResolver().registerContentObserver(Settings.Secure.getUriFor(key), false, observer);

        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        vpnCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) { run("vpn up"); }
            @Override public void onLost(Network network) { run("vpn down"); }
        };
        try {
            cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), vpnCallback);
        } catch (Exception ignored) { }

        run("guard start");
    }

    private void run(String reason) { run(reason, null); }

    private void run(String reason, String pkg) {
        worker.execute(() -> {
            String what = pkg == null ? reason : reason + ": " + Guard.label(this, pkg);
            int n = Guard.check(this, reason, pkg);
            String text = n == 0 ? "All quiet. Last check: " + what : n + " alert(s) raised. Last check: " + what;
            ui.post(() -> {
                try { getSystemService(android.app.NotificationManager.class).notify(Guard.FGS_ID, Guard.guardNotification(this, text)); } catch (Exception ignored) { }
            });
        });
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override public void onDestroy() {
        try { unregisterReceiver(receiver); } catch (Exception ignored) { }
        try { getContentResolver().unregisterContentObserver(observer); } catch (Exception ignored) { }
        try { getSystemService(ConnectivityManager.class).unregisterNetworkCallback(vpnCallback); } catch (Exception ignored) { }
        worker.shutdown();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
