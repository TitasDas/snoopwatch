package dev.titasdas.snoopwatch;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;

/** Hides or shows the launcher icon by toggling the .Launcher activity-alias. */
public final class Hide {
    private static final String ALIAS = "dev.titasdas.snoopwatch.Launcher";
    public static final String CODE = "766627";

    public static boolean isHidden(Context c) {
        ComponentName cn = new ComponentName(c, ALIAS);
        int state = c.getPackageManager().getComponentEnabledSetting(cn);
        return state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
    }

    public static void setHidden(Context c, boolean hidden) {
        ComponentName cn = new ComponentName(c, ALIAS);
        int state = hidden ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                           : PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        c.getPackageManager().setComponentEnabledSetting(cn, state, PackageManager.DONT_KILL_APP);
    }
}
