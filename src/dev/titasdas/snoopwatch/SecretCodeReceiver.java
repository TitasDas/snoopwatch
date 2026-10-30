package dev.titasdas.snoopwatch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Opens SnoopWatch when the user dials *#*#766627#*#* (766627 = SNOOP), used to reopen it after hiding. */
public class SecretCodeReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent intent) {
        Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { c.startActivity(open); } catch (Exception ignored) { }
    }
}
