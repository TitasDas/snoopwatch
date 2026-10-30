package dev.titasdas.snoopwatch;

import android.accounts.AccountManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts the guard at boot and after the app updates; also catches the few system broadcasts delivered without a running service. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        if (!Guard.enabled(c)) return;
        String a = i.getAction() == null ? "" : i.getAction();
        if (a.equals(AccountManager.LOGIN_ACCOUNTS_CHANGED_ACTION)) {
            Guard.alert(c, Scanner.HIGH, "An account was added or removed on this phone. Open Settings > Accounts and backup > Manage accounts and make sure every account is yours.");
        }
        Guard.scheduleJob(c);
        Guard.startService(c);
        if (a.equals(Intent.ACTION_BOOT_COMPLETED)) {
            final android.content.BroadcastReceiver.PendingResult pr = goAsync();
            new Thread(() -> { try { Guard.check(c, "boot"); } finally { pr.finish(); } }).start();
        }
    }
}
