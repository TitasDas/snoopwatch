package dev.titasdas.snoopwatch;

import android.content.Context;
import android.content.SharedPreferences;
import java.security.MessageDigest;

/** In-app PIN lock, independent of the phone's own lock. Stores only a salted SHA-256 hash. */
public final class Lock {
    private Lock() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("snoopwatch", Context.MODE_PRIVATE);
    }

    public static boolean isSet(Context c) { return prefs(c).getString("pin", null) != null; }

    private static String hash(String pin) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(("snoopwatch:" + pin).getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return pin;
        }
    }

    public static void set(Context c, String pin) {
        if (pin == null) prefs(c).edit().remove("pin").apply();
        else prefs(c).edit().putString("pin", hash(pin)).apply();
    }

    public static boolean check(Context c, String pin) {
        String h = prefs(c).getString("pin", null);
        return h != null && h.equals(hash(pin));
    }
}
