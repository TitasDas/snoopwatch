package dev.titasdas.snoopwatch;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.TextUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Writes scan results as markdown into Downloads/SnoopWatch so they are visible in any file manager. */
public final class Report {

    public static final String FOLDER = "SnoopWatch";
    private static final String RELATIVE = Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER + "/";

    public static String markdown(Scanner.Result r) {
        String now = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date());
        StringBuilder b = new StringBuilder();
        b.append("# SnoopWatch report ").append(now).append("\n\n");
        b.append(Build.MODEL).append(", Android ").append(Build.VERSION.RELEASE).append(". ")
         .append(r.scanned).append(" third-party apps scanned.\n\n");
        b.append("## Device\n\n");
        if (r.device.isEmpty()) b.append("- No device-level alerts\n");
        for (Scanner.Flag f : r.device) b.append("- ").append(Scanner.severityName(f.severity)).append(": ").append(f.text).append(" (why: ").append(f.why).append(")\n");
        b.append("\n## Checks for you (not verifiable by an app)\n\n");
        for (Scanner.ManualCheck m : r.manual) b.append("- ").append(Scanner.severityName(m.severity)).append(": ").append(m.title).append(". ").append(m.why).append("\n");
        b.append("\n## Apps\n\n| Level | App | Tags | Package | From | Installed | Updated | Flags | Holds |\n|---|---|---|---|---|---|---|---|---|\n");
        for (Scanner.AppReport a : r.apps) {
            List<String> flags = new ArrayList<>(), holds = new ArrayList<>();
            for (Scanner.Flag f : a.flags) { if (f.severity == Scanner.INFO) holds.add(f.text); else flags.add(f.text + " (why: " + f.why + ")"); }
            b.append("| ").append(Scanner.severityName(a.severity()))
             .append(" | ").append(a.label)
             .append(" | ").append(TextUtils.join(", ", a.tags()))
             .append(" | `").append(a.pkg).append("` | ").append(a.installer)
             .append(" | ").append(a.installed).append(" | ").append(a.updated)
             .append(" | ").append(TextUtils.join("; ", flags))
             .append(" | ").append(TextUtils.join(", ", holds)).append(" |\n");
        }
        return b.toString();
    }

    public static String historyLine(Scanner.Result r) {
        int crit = 0, high = 0, check = 0, fresh = 0;
        for (Scanner.AppReport a : r.apps) {
            if (a.trusted) continue;
            int s = a.severity();
            if (s == Scanner.CRITICAL) crit++; else if (s == Scanner.HIGH) high++; else if (s == Scanner.MEDIUM) check++;
            if (a.isNew) fresh++;
        }
        String now = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date());
        return "- " + now + ": " + r.scanned + " apps, " + crit + " critical, " + high + " high, " + check + " check"
                + (fresh > 0 ? ", " + fresh + " new since baseline" : "")
                + (r.vpnActive ? ", VPN active" : "") + "\n";
    }

    /** Saves a dated full report. Returns the user-visible path. */
    public static String saveReport(Context ctx, Scanner.Result r) throws IOException {
        String name = "snoopwatch-" + new SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.ROOT).format(new Date()) + ".md";
        Uri existing = find(ctx.getContentResolver(), name);
        Uri target = existing != null ? existing : create(ctx.getContentResolver(), name);
        try (OutputStream out = ctx.getContentResolver().openOutputStream(target, "wt")) {
            if (out == null) throw new IOException("could not open " + name);
            out.write(markdown(r).getBytes(StandardCharsets.UTF_8));
        }
        return "Download/" + FOLDER + "/" + name;
    }

    /** Appends one summary line to history.md, creating it on first use. */
    public static String appendHistory(Context ctx, Scanner.Result r) throws IOException {
        appendFile(ctx, "history.md", "# SnoopWatch scan history\n\nOne line per scan. Full reports are saved next to this file with \"Save report\".\n\n", historyLine(r));
        return "Download/" + FOLDER + "/history.md";
    }

    /** Appends text to a file in Download/SnoopWatch, writing the header first if the file is new. */
    public static void appendFile(Context ctx, String name, String headerIfNew, String text) throws IOException {
        ContentResolver cr = ctx.getContentResolver();
        Uri existing = find(cr, name);
        if (existing == null) existing = findCopy(cr, name);
        String content = text;
        if (existing != null) {
            try (InputStream in = cr.openInputStream(existing)) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192]; int n;
                while (in != null && (n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
                content = buf.toString("UTF-8") + text;
            }
        } else if (headerIfNew != null) {
            content = headerIfNew + text;
        }
        Uri target = existing != null ? existing : create(cr, name);
        try (OutputStream out = cr.openOutputStream(target, "wt")) {
            if (out == null) throw new IOException("could not open " + name);
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static Uri create(ContentResolver cr, String name) throws IOException {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, name);
        // MediaStore appends the extension it expects for the MIME type, so a .tsv saved as markdown becomes "guard.tsv.md"
        v.put(MediaStore.Downloads.MIME_TYPE, name.endsWith(".tsv") ? "text/tab-separated-values" : "text/markdown");
        v.put(MediaStore.Downloads.RELATIVE_PATH, RELATIVE);
        Uri target = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (target == null) throw new IOException("could not create " + name);
        return target;
    }

    private static Uri find(ContentResolver cr, String name) {
        String[] proj = {MediaStore.Downloads._ID};
        try (Cursor c = cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj,
                MediaStore.Downloads.DISPLAY_NAME + "=? AND " + MediaStore.Downloads.RELATIVE_PATH + "=?",
                new String[]{name, RELATIVE}, null)) {
            if (c != null && c.moveToFirst())
                return ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0));
        }
        return null;
    }

    /**
     * After a reinstall, Android 10 hides files the old install created, so MediaStore saves the next
     * one as "history (1).md". Returns the newest such copy this install can see, so appends keep
     * going into one file instead of making a new copy every time.
     */
    private static Uri findCopy(ContentResolver cr, String name) {
        int dot = name.lastIndexOf('.');
        String like = dot < 0 ? name + " (%)" : name.substring(0, dot) + " (%)" + name.substring(dot);
        String[] proj = {MediaStore.Downloads._ID};
        try (Cursor c = cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj,
                MediaStore.Downloads.DISPLAY_NAME + " LIKE ? AND " + MediaStore.Downloads.RELATIVE_PATH + "=?",
                new String[]{like, RELATIVE}, MediaStore.Downloads.DATE_ADDED + " DESC")) {
            if (c != null && c.moveToFirst())
                return ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0));
        }
        return null;
    }
}
