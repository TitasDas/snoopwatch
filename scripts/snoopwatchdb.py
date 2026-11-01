#!/usr/bin/env python3
"""snoopwatch-db: the long-term store for SnoopWatch logs from every phone.

SQLite at ~/.local/share/snoopwatch/snoopwatch.db (override with SNOOPWATCH_DB). It keeps what the
phone writes to Download/SnoopWatch (alerts.md, guard.tsv from 0.7.0, history.md, saved reports)
plus a package snapshot taken over adb on every pull (version, installer, install and update time of
every package), from which installs, updates and removals are derived. Ingest is idempotent (file
hash and row uniqueness) and raw copies stay under raw/<source>/<stamp>/, so the database can always
be rebuilt. On top sits a curated layer that grows over time: marks, a verdict plus a note, on apps
(app:<pkg>), alerts (alert:<key>) and Bluetooth devices (bt:<MAC>).

  snoopwatch-db pull [s24] [-s SERIAL]           # adb pull + package snapshot + ingest
  snoopwatch-db ingest s24 DIR_OR_FILE...        # re-ingest raw copies or files from elsewhere
  snoopwatch-db source add s9 --model SM-G960U --serial 0123456789abcdef
  snoopwatch-db alerts [--open] [--source s24] [--level HIGH]
  snoopwatch-db updates [--days 7] [--source s24] [--system]   # installs, updates, removals
  snoopwatch-db checks [--days 7]                # guard.tsv: what made the guard look, and when
  snoopwatch-db app com.truecaller               # everything known about one app
  snoopwatch-db mark app:com.truecaller known "overlay is for caller ID"
  snoopwatch-db mark alert:3f2a9c1b04 explained "Bluetooth was off; old pairings"
  snoopwatch-db note bt:00:11:22:33:44:55 "my AirPods"
  snoopwatch-db apply annotations.json           # what the viewer exported
  snoopwatch-db export vault [--dir "<vault folder>"] [--label "..."]   # note + viewer
  snoopwatch-db export viewer --out page.html [--label "..."]
  snoopwatch-db export json --out data.json
  snoopwatch-db stats
"""
import argparse, hashlib, json, os, re, sqlite3, subprocess, sys, time
from datetime import datetime

DB = os.environ.get("SNOOPWATCH_DB", os.path.expanduser("~/.local/share/snoopwatch/snoopwatch.db"))
RAW = os.path.join(os.path.dirname(DB), "raw")
HERE = os.path.dirname(os.path.realpath(__file__))
LABELS = os.path.join(HERE, "..", "state", "labels.tsv")  # vault-log.py's label cache
ADB = os.path.join(os.environ.get("ANDROID_SDK_ROOT", os.path.expanduser("~/Android/Sdk")), "platform-tools", "adb")
VAULT = os.path.join(os.environ.get("VAULT", os.path.expanduser("~/Documents/Obsidian Vault")), "Phone security", "SnoopWatch log")
PHONE_DIR = "/sdcard/Download/SnoopWatch"
VERDICTS = {"app": ("mine", "known", "watch", "suspicious"), "alert": ("ok", "explained", "act"), "bt": ("mine", "known", "unknown")}
GUARD_KINDS = {"app updated": "updated", "app installed": "installed", "app removed": "removed"}

SCHEMA = """
CREATE TABLE IF NOT EXISTS sources(id INTEGER PRIMARY KEY, name TEXT UNIQUE NOT NULL, model TEXT, serial TEXT, notes TEXT, created_at INTEGER);
CREATE TABLE IF NOT EXISTS imports(id INTEGER PRIMARY KEY, source_id INTEGER NOT NULL, filename TEXT, sha256 TEXT UNIQUE, imported_at INTEGER, rows INTEGER);
CREATE TABLE IF NOT EXISTS alerts(id INTEGER PRIMARY KEY, key TEXT UNIQUE NOT NULL, source_id INTEGER NOT NULL, ts INTEGER NOT NULL, level TEXT NOT NULL, kind TEXT, text TEXT NOT NULL, label TEXT, pkg TEXT, mac TEXT);
CREATE TABLE IF NOT EXISTS checks(source_id INTEGER NOT NULL, ts INTEGER NOT NULL, reason TEXT NOT NULL, pkg TEXT NOT NULL DEFAULT '', label TEXT, version TEXT, alerts INTEGER, UNIQUE(source_id, ts, reason, pkg));
CREATE TABLE IF NOT EXISTS scans(source_id INTEGER NOT NULL, ts INTEGER NOT NULL, apps INTEGER, critical INTEGER, high INTEGER, checks INTEGER, vpn INTEGER, UNIQUE(source_id, ts));
CREATE TABLE IF NOT EXISTS reports(id INTEGER PRIMARY KEY, source_id INTEGER NOT NULL, ts INTEGER NOT NULL, filename TEXT, summary TEXT, UNIQUE(source_id, ts));
CREATE TABLE IF NOT EXISTS report_items(report_id INTEGER NOT NULL, section TEXT, level TEXT, text TEXT);
CREATE TABLE IF NOT EXISTS report_apps(report_id INTEGER NOT NULL, level TEXT, label TEXT, pkg TEXT NOT NULL, profile TEXT NOT NULL DEFAULT '', tags TEXT, installer TEXT, installed TEXT, updated TEXT, flags TEXT, holds TEXT, PRIMARY KEY(report_id, pkg, profile));
CREATE TABLE IF NOT EXISTS snapshots(id INTEGER PRIMARY KEY, source_id INTEGER NOT NULL, ts INTEGER NOT NULL, UNIQUE(source_id, ts));
CREATE TABLE IF NOT EXISTS packages(snapshot_id INTEGER NOT NULL, pkg TEXT NOT NULL, version TEXT, version_code INTEGER, installer TEXT, first_install INTEGER, last_update INTEGER, system INTEGER, users TEXT, PRIMARY KEY(snapshot_id, pkg));
CREATE TABLE IF NOT EXISTS package_events(source_id INTEGER NOT NULL, ts INTEGER NOT NULL, pkg TEXT NOT NULL, kind TEXT NOT NULL, version TEXT, prev_version TEXT, installer TEXT, system INTEGER, exact INTEGER NOT NULL DEFAULT 1, UNIQUE(source_id, pkg, kind, ts));
CREATE TABLE IF NOT EXISTS labels(pkg TEXT PRIMARY KEY, label TEXT);
CREATE TABLE IF NOT EXISTS marks(key TEXT PRIMARY KEY, verdict TEXT, note TEXT, updated_at INTEGER);
CREATE INDEX IF NOT EXISTS events_ts ON package_events(ts);
CREATE INDEX IF NOT EXISTS alerts_pkg ON alerts(pkg);
"""

def db():
    os.makedirs(os.path.dirname(DB), exist_ok=True)
    c = sqlite3.connect(DB); c.row_factory = sqlite3.Row; c.executescript(SCHEMA); return c

def now(): return int(time.time())
def epoch(s, f="%Y-%m-%d %H:%M"): return int(datetime.strptime(s, f).timestamp())
def fmt(ts, f="%Y-%m-%d %H:%M"): return datetime.fromtimestamp(ts).strftime(f) if ts else "-"
def norm_level(s): s = s.upper(); return "INFO" if s in ("OK", "INFO") else s
def dt(s):
    try: ts = epoch(s, "%Y-%m-%d %H:%M:%S")
    except ValueError: return None
    return ts if ts > 86400 * 366 else None  # 1970 means "never" for that user

def ensure_source(c, name, model=None, serial=None, notes=None):
    r = c.execute("SELECT id FROM sources WHERE name=?", (name,)).fetchone()
    if r:
        c.execute("UPDATE sources SET model=COALESCE(?,model), serial=COALESCE(?,serial), notes=COALESCE(?,notes) WHERE id=?", (model, serial, notes, r["id"])); return r["id"]
    return c.execute("INSERT INTO sources(name, model, serial, notes, created_at) VALUES(?,?,?,?,?)", (name, model, serial, notes, now())).lastrowid

def add_event(c, sid, ts, pkg, kind, version=None, prev=None, installer=None, system=None, exact=1):
    """One install/update/removal. Android, the guard and alerts.md report the same event a few seconds or a minute apart, so merge within 2 minutes."""
    near = c.execute("SELECT rowid FROM package_events WHERE source_id=? AND pkg=? AND kind=? AND ABS(ts-?)<=120", (sid, pkg, kind, ts)).fetchone()
    if near:
        c.execute("UPDATE package_events SET version=COALESCE(version,?), prev_version=COALESCE(prev_version,?), installer=COALESCE(installer,?), system=COALESCE(system,?) WHERE rowid=?", (version, prev, installer, system, near[0])); return 0
    c.execute("INSERT INTO package_events(source_id, ts, pkg, kind, version, prev_version, installer, system, exact) VALUES(?,?,?,?,?,?,?,?,?)", (sid, ts, pkg, kind, version, prev, installer, system, exact)); return 1

# ---------------- parsers (one per file the phone writes) ----------------
ALERT = re.compile(r"^- (\d{4}-\d\d-\d\d \d\d:\d\d) (CRITICAL|HIGH|CHECK|info|ok): (.*)$")
SCAN = re.compile(r"^- (\d{4}-\d\d-\d\d \d\d:\d\d): (\d+) apps, (\d+) critical, (\d+) high, (\d+) check")
MAC = r"[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}"
WORK = re.compile(r" \(Work profile\)$")

def classify(text):
    """(kind, label, pkg, mac) for an alerts.md line, matching the sentences Guard.java writes."""
    m = re.match(r"New app installed: (.+?) \(([\w.]+)\) from", text)
    if m: return "installed", m[1], m[2], None
    m = re.match(r"app removed: (.+?) \(([\w.]+)\)$", text)
    if m: return "removed", m[1], m[2], None
    m = re.match(rf"New Bluetooth device paired: (.*) ({MAC})$", text)
    if m: return "bt", m[1], None, m[2].upper()
    m = re.match(r"A VPN run by ([\w.]+) took over", text)
    if m: return "vpn", None, m[1], None
    if text.startswith("An account was added or removed"): return "account", None, None, None
    m = re.match(r"(.+?) gained: ", text)
    if m: return "gained", m[1], None, None
    return "device", None, None, None

def ingest_alerts(c, sid, source, name, text):
    n = 0
    for line in text.splitlines():
        m = ALERT.match(line)
        if not m: continue
        body = m[3].strip(); kind, label, pkg, mac = classify(body)
        key = hashlib.sha1(f"{source}|{m[1]}|{body}".encode()).hexdigest()[:10]
        n += c.execute("INSERT OR IGNORE INTO alerts(key, source_id, ts, level, kind, text, label, pkg, mac) VALUES(?,?,?,?,?,?,?,?,?)",
                       (key, sid, epoch(m[1]), norm_level(m[2]), kind, body, label, pkg, mac)).rowcount
        if kind in ("installed", "removed"):
            c.execute("INSERT OR IGNORE INTO labels VALUES(?,?)", (pkg, label)); add_event(c, sid, epoch(m[1]), pkg, kind)
    return n

def ingest_guard(c, sid, source, name, text):
    n = 0
    for line in text.splitlines():
        f = line.split("\t")
        if len(f) < 6: continue
        try: ts, alerts = epoch(f[0], "%Y-%m-%d %H:%M:%S"), int(f[5] or 0)
        except ValueError: continue  # header
        reason, pkg, label, version = f[1], f[2], f[3], f[4] or None
        n += c.execute("INSERT OR IGNORE INTO checks VALUES(?,?,?,?,?,?,?)", (sid, ts, reason, pkg, label or None, version, alerts)).rowcount
        if pkg and label: c.execute("INSERT OR REPLACE INTO labels VALUES(?,?)", (pkg, label))
        if pkg and reason in GUARD_KINDS: add_event(c, sid, ts, pkg, GUARD_KINDS[reason], version)
    return n

def ingest_history(c, sid, source, name, text):
    n = 0
    for line in text.splitlines():
        m = SCAN.match(line)
        if m: n += c.execute("INSERT OR IGNORE INTO scans VALUES(?,?,?,?,?,?,?)", (sid, epoch(m[1]), int(m[2]), int(m[3]), int(m[4]), int(m[5]), int("VPN active" in line))).rowcount
    return n

def ingest_report(c, sid, source, name, text):
    m = re.match(r"# SnoopWatch report (\d{4}-\d\d-\d\d \d\d:\d\d)", text)
    if not m: return 0
    lines = text.splitlines()
    cur = c.execute("INSERT OR IGNORE INTO reports(source_id, ts, filename, summary) VALUES(?,?,?,?)", (sid, epoch(m[1]), name, lines[2] if len(lines) > 2 else ""))
    if not cur.rowcount: return 0
    rid, section, cols, n = cur.lastrowid, None, None, 0
    for line in lines:
        if line.startswith("## "):
            section = "device" if "Device" in line else "checks" if "Checks" in line else "apps" if "Apps" in line else None; continue
        if section in ("device", "checks"):
            mm = re.match(r"- (CRITICAL|HIGH|CHECK|ok|info): (.*)", line)
            if mm: c.execute("INSERT INTO report_items VALUES(?,?,?,?)", (rid, section, norm_level(mm[1]), mm[2])); n += 1
        elif section == "apps" and line.startswith("|"):
            # The columns changed between versions (0.1: Level App Package From Flags Holds; later Tags, Installed, Updated), so map by header.
            cells = [x.strip() for x in line.strip().strip("|").split("|")]
            if cells[0] == "Level": cols = [h.lower() for h in cells]; continue
            if not cols or cells[0].startswith("---"): continue
            row = dict(zip(cols, cells)); pkg = row.get("package", "").strip("`")
            if not pkg: continue
            label, tags = row.get("app", ""), row.get("tags", "")
            profile = "work" if "Work profile" in tags or label.endswith(" (Work profile)") else ""
            label = WORK.sub("", label)
            c.execute("INSERT OR IGNORE INTO report_apps VALUES(?,?,?,?,?,?,?,?,?,?,?)", (rid, norm_level(row.get("level", "")), label, pkg, profile, tags,
                      row.get("from"), row.get("installed"), row.get("updated"), row.get("flags"), row.get("holds")))
            if not profile: c.execute("INSERT OR REPLACE INTO labels VALUES(?,?)", (pkg, label))
            n += 1
    return n

def ingest_packages(c, sid, source, name, text):
    lines = text.splitlines()
    m = re.match(r"#snapshot\t(.+)", lines[0]) if lines else None
    if not m: return 0
    ts = epoch(m[1], "%Y-%m-%d %H:%M:%S")
    cur = c.execute("INSERT OR IGNORE INTO snapshots(source_id, ts) VALUES(?,?)", (sid, ts))
    if not cur.rowcount: return 0
    snap = cur.lastrowid
    prev = c.execute("SELECT id, ts FROM snapshots WHERE source_id=? AND ts<? ORDER BY ts DESC LIMIT 1", (sid, ts)).fetchone()
    before = {r["pkg"]: r for r in c.execute("SELECT * FROM packages WHERE snapshot_id=?", (prev["id"],))} if prev else {}
    seen, n = set(), 0
    for line in lines[2:]:
        f = line.split("\t")
        if len(f) < 8: continue
        pkg, version, code, installer, first, updated, system, users = f[:8]
        installer = None if installer in ("", "null") else installer
        first_ts, upd_ts, system = dt(first), dt(updated), int(system or 0)
        c.execute("INSERT OR REPLACE INTO packages VALUES(?,?,?,?,?,?,?,?,?)", (snap, pkg, version, int(code or 0), installer, first_ts, upd_ts, system, users)); n += 1
        if not users: continue  # present on the system image but not installed for anyone
        seen.add(pkg); old = before.get(pkg)
        if first_ts: add_event(c, sid, first_ts, pkg, "installed", None, None, installer, system)
        if upd_ts and (not first_ts or upd_ts - first_ts > 120):
            add_event(c, sid, upd_ts, pkg, "updated", version, old["version"] if old and old["version"] != version else None, installer, system)
    for pkg, old in before.items():
        gone = old["users"] and pkg not in seen
        known = c.execute("SELECT 1 FROM package_events WHERE source_id=? AND pkg=? AND kind='removed' AND ts BETWEEN ? AND ?", (sid, pkg, prev["ts"], ts)).fetchone()
        if gone and not known: add_event(c, sid, ts, pkg, "removed", old["version"], None, old["installer"], old["system"], exact=0)
    return n

PARSERS = {"alerts": ingest_alerts, "guard": ingest_guard, "history": ingest_history, "report": ingest_report, "packages": ingest_packages}

def file_kind(name):
    name = re.sub(r" \(\d+\)(?=\.\w+$)", "", name)  # after a reinstall the phone may write "history (1).md"
    if name == "alerts.md": return "alerts"
    if name == "history.md": return "history"
    if name == "guard.tsv": return "guard"
    if re.match(r"packages.*\.tsv$", name): return "packages"
    if re.match(r"snoopwatch-.*\.md$", name): return "report"

def ingest(c, source, paths):
    sid = ensure_source(c, source)
    if os.path.exists(LABELS):
        for line in open(LABELS, encoding="utf-8"):
            k, _, v = line.rstrip("\n").partition("\t")
            if k and v: c.execute("INSERT OR IGNORE INTO labels VALUES(?,?)", (k, WORK.sub("", v)))
    files = []
    for p in paths: files += sorted(os.path.join(p, f) for f in os.listdir(p)) if os.path.isdir(p) else [p]
    # snapshots first so the events from logs merge into rows that already know installer and version
    files.sort(key=lambda f: file_kind(os.path.basename(f)) != "packages")
    for f in files:
        kind = file_kind(os.path.basename(f))
        if not kind: continue
        data = open(f, "rb").read(); sha = hashlib.sha256(data).hexdigest()
        if c.execute("SELECT 1 FROM imports WHERE sha256=?", (sha,)).fetchone(): continue
        n = PARSERS[kind](c, sid, source, os.path.basename(f), data.decode("utf-8", "replace"))
        c.execute("INSERT INTO imports(source_id, filename, sha256, imported_at, rows) VALUES(?,?,?,?,?)", (sid, f, sha, now(), n))
        print(f"  {os.path.basename(f)}: {n} new rows")
    c.execute("UPDATE alerts SET pkg=(SELECT pkg FROM labels WHERE labels.label=alerts.label) WHERE pkg IS NULL AND kind='gained'")
    c.commit()

# ---------------- adb ----------------
def package_snapshot(adb):
    """Every package with version, installer, install and update time, and the users it is installed for (0 = owner, others = work profile, Secure Folder)."""
    out = subprocess.run(adb + ["shell", "dumpsys", "package", "packages"], capture_output=True, text=True).stdout
    rows, cur, user = [], None, None
    for line in out.splitlines():
        if line.startswith("Hidden system packages:"): break  # factory copies of updated system apps
        m = re.match(r"  Package \[([^\]]+)\]", line)
        if m: cur = dict(pkg=m[1], version="", code="", installer="", first="", updated="", system="0", users=[]); rows.append(cur); user = None; continue
        if cur is None: continue
        s = line.strip()
        um = re.match(r"User (\d+): .*?installed=(true|false)", s)
        if um:
            user = um[1]
            if um[2] == "true": cur["users"].append(user)
            continue
        k, _, v = s.partition("=")
        if k == "versionCode": cur["code"] = v.split()[0]
        elif k == "versionName" and not cur["version"]: cur["version"] = v
        elif k == "installerPackageName": cur["installer"] = v
        elif k == "lastUpdateTime": cur["updated"] = v
        elif k == "firstInstallTime" and user in (None, "0") and not cur["first"]: cur["first"] = v  # per package on Android 10, per user later
        elif k in ("flags", "pkgFlags") and " SYSTEM " in v: cur["system"] = "1"
    head = f"#snapshot\t{datetime.now():%Y-%m-%d %H:%M:%S}\npackage\tversion\tversion_code\tinstaller\tfirst_install\tlast_update\tsystem\tusers\n"
    return head + "".join("\t".join([r["pkg"], r["version"], r["code"], r["installer"], r["first"], r["updated"], r["system"], ",".join(r["users"])]) + "\n" for r in rows)

def pull(c, source=None, serial=None):
    if not serial and source:
        r = c.execute("SELECT serial FROM sources WHERE name=?", (source,)).fetchone(); serial = r["serial"] if r else None
    up = [l.split()[0] for l in subprocess.run([ADB, "devices"], capture_output=True, text=True).stdout.splitlines()[1:] if l.strip().endswith("\tdevice")]
    if serial and serial not in up: sys.exit(f"{serial} is not connected (connected: {', '.join(up) or 'none'})")
    if not serial:
        if len(up) != 1: sys.exit(f"need exactly one adb device, found {len(up)}; pass -s SERIAL")
        serial = up[0]
    adb = [ADB, "-s", serial]
    model = subprocess.run(adb + ["shell", "getprop", "ro.product.model"], capture_output=True, text=True).stdout.strip()
    if not source:
        r = c.execute("SELECT name FROM sources WHERE serial=?", (serial,)).fetchone(); source = r["name"] if r else model.lower()
    ensure_source(c, source, model, serial)
    dest = os.path.join(RAW, source, datetime.now().strftime("%Y%m%d-%H%M%S")); os.makedirs(dest)
    r = subprocess.run(adb + ["pull", PHONE_DIR + "/.", dest], capture_output=True, text=True)
    if r.returncode: print(f"  nothing in {PHONE_DIR} yet: {r.stderr.strip()[:160]}")
    with open(os.path.join(dest, "packages.tsv"), "w", encoding="utf-8") as f: f.write(package_snapshot(adb))
    print(f"pulled {model} ({serial}) -> {dest}")
    ingest(c, source, [dest])

# ---------------- curated layer ----------------
def set_mark(c, key, verdict=None, note=None):
    kind, sep, ident = key.partition(":")
    if kind not in VERDICTS or not sep or not ident: sys.exit(f"key must look like app:<pkg>, alert:<key> or bt:<MAC>, got {key!r}")
    if verdict and verdict not in VERDICTS[kind]: sys.exit(f"{kind} verdicts: {', '.join(VERDICTS[kind])}")
    if kind == "bt": key = "bt:" + ident.upper()
    if kind == "alert" and not c.execute("SELECT 1 FROM alerts WHERE key=?", (ident,)).fetchone(): print(f"warning: no alert with key {ident} (yet)")
    c.execute("INSERT INTO marks(key, verdict, note, updated_at) VALUES(?,?,?,?) ON CONFLICT(key) DO UPDATE SET verdict=COALESCE(excluded.verdict, verdict), note=COALESCE(excluded.note, note), updated_at=excluded.updated_at",
              (key, verdict, note, now()))

def apply_annotations(c, path):
    """Viewer export: {"marks": {key: {"verdict": v, "note": text}}}"""
    marks = json.load(open(path)).get("marks", {})
    for k, m in marks.items(): set_mark(c, k, m.get("verdict") or None, m.get("note"))
    c.commit(); print(f"applied {len(marks)} marks")

# ---------------- reading ----------------
def labels(c): return {r[0]: r[1] for r in c.execute("SELECT pkg, label FROM labels WHERE label IS NOT NULL AND label<>''")}

def bt_devices(c):
    rows = c.execute("SELECT a.mac, a.label name, MIN(a.ts) first, s.name src, s.id source_id FROM alerts a JOIN sources s ON s.id=a.source_id WHERE a.kind='bt' GROUP BY a.mac, s.id ORDER BY first")
    return [dict(r) for r in rows]

def cmd_alerts(c, open_only=False, source=None, level=None):
    q, a = "SELECT al.*, s.name src, m.verdict, m.note FROM alerts al JOIN sources s ON s.id=al.source_id LEFT JOIN marks m ON m.key='alert:'||al.key WHERE 1=1", []
    if open_only: q += " AND m.verdict IS NULL AND al.level IN ('CRITICAL','HIGH','CHECK')"
    if source: q += " AND s.name=?"; a.append(source)
    if level: q += " AND al.level=?"; a.append(level.upper())
    for r in c.execute(q + " ORDER BY al.ts", a):
        print(f"{'[' + (r['verdict'] or 'open') + ']':11} {r['key']} {fmt(r['ts'])} {r['src']} {r['level']:5} {r['text'][:170]}" + (f"\n{'':23}note: {r['note']}" if r["note"] else ""))

def cmd_updates(c, days=7, source=None, system=False):
    q, a = "SELECT e.*, s.name src FROM package_events e JOIN sources s ON s.id=e.source_id WHERE e.ts>=?", [now() - days * 86400]
    if not system: q += " AND COALESCE(e.system,0)=0"
    if source: q += " AND s.name=?"; a.append(source)
    L = labels(c)
    for r in c.execute(q + " ORDER BY e.ts", a):
        ver = (r["version"] or "") + (f" (was {r['prev_version']})" if r["prev_version"] else "")
        print(f"{fmt(r['ts'])} {r['src']:5} {r['kind']:9} {L.get(r['pkg'], r['pkg'])} ({r['pkg']}) {ver}" + (f" via {r['installer']}" if r["installer"] else "") + ("" if r["exact"] else " [noticed at pull]"))

def cmd_checks(c, days=7):
    for r in c.execute("SELECT k.*, s.name src FROM checks k JOIN sources s ON s.id=k.source_id WHERE k.ts>=? ORDER BY k.ts", (now() - days * 86400,)):
        print(f"{fmt(r['ts'], '%Y-%m-%d %H:%M:%S')} {r['src']:5} {r['reason']}" + (f": {r['label'] or ''} ({r['pkg']}) {r['version'] or ''}" if r["pkg"] else "") + (f"  -> {r['alerts']} alert(s)" if r["alerts"] else ""))

def cmd_app(c, pkg):
    L = labels(c); m = c.execute("SELECT * FROM marks WHERE key=?", ("app:" + pkg,)).fetchone()
    print(f"== {L.get(pkg, pkg)} ({pkg})" + (f"  [{m['verdict'] or '-'}] {m['note'] or ''}" if m else ""))
    for r in c.execute("SELECT s.name src, sn.ts snap, p.* FROM packages p JOIN snapshots sn ON sn.id=p.snapshot_id JOIN sources s ON s.id=sn.source_id WHERE p.pkg=? AND sn.ts=(SELECT MAX(ts) FROM snapshots WHERE source_id=sn.source_id)", (pkg,)):
        print(f"package  {r['src']}: {r['version']} via {r['installer'] or 'unknown'}, installed {fmt(r['first_install'])}, updated {fmt(r['last_update'])}, users {r['users'] or 'none'}{', system' if r['system'] else ''} (snapshot {fmt(r['snap'])})")
    for r in c.execute("SELECT s.name src, r.ts, ra.* FROM report_apps ra JOIN reports r ON r.id=ra.report_id JOIN sources s ON s.id=r.source_id WHERE ra.pkg=? ORDER BY r.ts", (pkg,)):
        print(f"report   {fmt(r['ts'])} {r['src']}{' work profile' if r['profile'] else ''} {r['level']}: {r['flags'] or '-'}" + (f" | holds {r['holds']}" if r["holds"] else ""))
    for r in c.execute("SELECT al.*, mk.verdict FROM alerts al LEFT JOIN marks mk ON mk.key='alert:'||al.key WHERE al.pkg=? ORDER BY al.ts", (pkg,)):
        print(f"alert    {fmt(r['ts'])} {r['level']} [{r['verdict'] or 'open'}] {r['key']}: {r['text'][:150]}")
    for r in c.execute("SELECT * FROM package_events WHERE pkg=? ORDER BY ts", (pkg,)):
        print(f"event    {fmt(r['ts'])} {r['kind']} {r['version'] or ''}" + (f" (was {r['prev_version']})" if r["prev_version"] else ""))
    for r in c.execute("SELECT * FROM checks WHERE pkg=? ORDER BY ts", (pkg,)):
        print(f"check    {fmt(r['ts'], '%Y-%m-%d %H:%M:%S')} {r['reason']} {r['version'] or ''}")

def cmd_stats(c):
    for t in ("sources", "imports", "alerts", "checks", "scans", "reports", "snapshots", "package_events", "marks"):
        print(f"{t:15} {c.execute(f'SELECT COUNT(*) FROM {t}').fetchone()[0]}")
    n = c.execute("SELECT COUNT(*) FROM alerts al LEFT JOIN marks m ON m.key='alert:'||al.key WHERE m.verdict IS NULL AND al.level IN ('CRITICAL','HIGH','CHECK')").fetchone()[0]
    print(f"{'open alerts':15} {n}")
    for r in c.execute("SELECT s.name, MAX(i.imported_at) t FROM imports i JOIN sources s ON s.id=i.source_id GROUP BY s.name"): print(f"last ingest     {r['name']}: {fmt(r['t'])}")

# ---------------- exports ----------------
def export_json(c, label=""):
    q = lambda sql, *a: [dict(r) for r in c.execute(sql, a)]
    snaps = q("SELECT id, source_id, ts FROM snapshots sn WHERE ts=(SELECT MAX(ts) FROM snapshots WHERE source_id=sn.source_id)")
    packages = []
    for s in snaps: packages += [[s["source_id"], r["pkg"], r["version"], r["installer"], r["first_install"], r["last_update"], r["system"], r["users"]] for r in c.execute("SELECT * FROM packages WHERE snapshot_id=?", (s["id"],))]
    reports = q("SELECT id, source_id, ts, filename, summary FROM reports ORDER BY ts")
    for r in reports:
        r["items"] = q("SELECT section, level, text FROM report_items WHERE report_id=?", r["id"])
        r["apps"] = q("SELECT level, label, pkg, profile, tags, installer, flags, holds FROM report_apps WHERE report_id=?", r["id"])
    return dict(label=label, exported_at=now(),
                sources=q("SELECT id, name, model, serial FROM sources"), snapshots=snaps,
                alerts=q("SELECT key, source_id, ts, level, kind, text, label, pkg, mac FROM alerts ORDER BY ts"),
                checks=q("SELECT source_id, ts, reason, pkg, label, version, alerts FROM checks ORDER BY ts"),
                scans=q("SELECT source_id, ts, apps, critical, high, checks, vpn FROM scans ORDER BY ts"),
                reports=reports, packages=packages,
                events=[[r["source_id"], r["ts"], r["pkg"], r["kind"], r["version"], r["prev_version"], r["installer"], r["system"], r["exact"]] for r in c.execute("SELECT * FROM package_events ORDER BY ts")],
                labels=labels(c), bt=bt_devices(c),
                marks={r["key"]: dict(verdict=r["verdict"], note=r["note"], updated_at=r["updated_at"]) for r in c.execute("SELECT * FROM marks")})

def export_viewer(c, out, label=""):
    tpl = open(os.path.join(HERE, "snoopwatch-viewer.html"), encoding="utf-8").read()
    html = tpl.replace("__SNOOPWATCH_DATA__", json.dumps(export_json(c, label)).replace("</", "<\\/"), 1)
    if label: html = html.replace("<title>SnoopWatch log</title>", f"<title>SnoopWatch log · {label}</title>", 1)
    open(out, "w", encoding="utf-8").write(html); print(f"wrote {out}")

def export_vault(c, outdir, label=""):
    os.makedirs(outdir, exist_ok=True)
    L, marks = labels(c), {r["key"]: r for r in c.execute("SELECT * FROM marks")}
    app = lambda p: f"{L.get(p, p)} (`{p}`)" if p else "-"
    cell = lambda s: (s or "-").replace("|", "/").replace("\n", " ")
    out = [f"# SnoopWatch log{' - ' + label if label else ''}\n",
           f"Built from the snoopwatch database ({DB}) on {fmt(now())}. Every export rewrites this file, so change verdicts and notes with `snoopwatch-db mark` / `note`, or in [the viewer](snoopwatch-viewer.html).\n",
           "## Sources\n", "| Source | Model | Serial | Last pull | Package snapshot |\n|---|---|---|---|---|"]
    for s in c.execute("SELECT s.*, (SELECT MAX(imported_at) FROM imports WHERE source_id=s.id) pulled, (SELECT MAX(ts) FROM snapshots WHERE source_id=s.id) snap FROM sources s"):
        out.append(f"| {s['name']} | {s['model'] or '-'} | {s['serial'] or '-'} | {fmt(s['pulled'])} | {fmt(s['snap'])} |")
    rows = list(c.execute("SELECT al.*, s.name src FROM alerts al JOIN sources s ON s.id=al.source_id ORDER BY al.ts"))
    openr = [r for r in rows if r["level"] != "INFO" and not (marks.get("alert:" + r["key"]) and marks["alert:" + r["key"]]["verdict"])]
    out += ["\n## Open alerts\n", "Alerts with no verdict yet. Mark each one `ok`, `explained` or `act`.\n"]
    out += [f"- {fmt(r['ts'])} {r['src']} **{r['level']}** {r['text']} (`alert:{r['key']}`)" for r in openr] or ["- none"]
    out += ["\n## All alerts\n", "| When | Source | Level | Alert | Verdict | Note |\n|---|---|---|---|---|---|"]
    for r in rows:
        m = marks.get("alert:" + r["key"])
        out.append(f"| {fmt(r['ts'])} | {r['src']} | {r['level']} | {cell(r['text'])} | {m['verdict'] if m and m['verdict'] else '-'} | {cell(m['note'] if m else None)} |")
    out += ["\n## App installs, updates and removals (last 30 days, third-party)\n", "| When | Source | Event | App | Version | Installer |\n|---|---|---|---|---|---|"]
    for r in c.execute("SELECT e.*, s.name src FROM package_events e JOIN sources s ON s.id=e.source_id WHERE e.ts>=? AND COALESCE(e.system,0)=0 ORDER BY e.ts", (now() - 30 * 86400,)):
        out.append(f"| {fmt(r['ts'])}{'' if r['exact'] else ' (noticed)'} | {r['src']} | {r['kind']} | {app(r['pkg'])} | {r['version'] or '-'}{' (was ' + r['prev_version'] + ')' if r['prev_version'] else ''} | {r['installer'] or '-'} |")
    out += ["\n## Bluetooth devices\n", "Every pairing the guard has reported. Mark each one `mine`, `known` or `unknown`.\n", "| Device | MAC | First reported | Source | Verdict | Note |\n|---|---|---|---|---|---|"]
    for b in bt_devices(c):
        m = marks.get("bt:" + b["mac"])
        out.append(f"| {cell(b['name'])} | {b['mac']} | {fmt(b['first'])} | {b['src']} | {m['verdict'] if m and m['verdict'] else '-'} | {cell(m['note'] if m else None)} |")
    out += ["\n## App verdicts\n", "| App | Verdict | Note |\n|---|---|---|"]
    out += [f"| {app(k[4:])} | {m['verdict'] or '-'} | {cell(m['note'])} |" for k, m in sorted(marks.items()) if k.startswith("app:")] or ["| - | - | - |"]
    out += ["\n## Scans\n", "| When | Source | Apps | Critical | High | Check | VPN |\n|---|---|---|---|---|---|---|"]
    out += [f"| {fmt(r['ts'])} | {r['src']} | {r['apps']} | {r['critical']} | {r['high']} | {r['checks']} | {'on' if r['vpn'] else '-'} |" for r in c.execute("SELECT sc.*, s.name src FROM scans sc JOIN sources s ON s.id=sc.source_id ORDER BY sc.ts")]
    note = os.path.join(outdir, "SnoopWatch log.md")
    open(note, "w", encoding="utf-8").write("\n".join(out) + "\n"); print(f"wrote {note}")
    export_viewer(c, os.path.join(outdir, "snoopwatch-viewer.html"), label)

def main():
    p = argparse.ArgumentParser(prog="snoopwatch-db", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sp = p.add_subparsers(dest="cmd", required=True)
    x = sp.add_parser("pull"); x.add_argument("source", nargs="?"); x.add_argument("-s", "--serial")
    x = sp.add_parser("ingest"); x.add_argument("source"); x.add_argument("paths", nargs="+")
    x = sp.add_parser("source"); x.add_argument("action", choices=["add"]); x.add_argument("name"); x.add_argument("--model"); x.add_argument("--serial"); x.add_argument("--notes")
    x = sp.add_parser("alerts"); x.add_argument("--open", action="store_true"); x.add_argument("--source"); x.add_argument("--level")
    x = sp.add_parser("updates"); x.add_argument("--days", type=int, default=7); x.add_argument("--source"); x.add_argument("--system", action="store_true")
    x = sp.add_parser("checks"); x.add_argument("--days", type=int, default=7)
    x = sp.add_parser("app"); x.add_argument("pkg")
    x = sp.add_parser("mark"); x.add_argument("key"); x.add_argument("verdict"); x.add_argument("note", nargs="?")
    x = sp.add_parser("note"); x.add_argument("key"); x.add_argument("text")
    x = sp.add_parser("apply"); x.add_argument("path")
    x = sp.add_parser("export"); x.add_argument("what", choices=["json", "viewer", "vault"]); x.add_argument("--out"); x.add_argument("--dir"); x.add_argument("--label", default="")
    sp.add_parser("stats")
    a = p.parse_args(); c = db()
    if a.cmd == "pull": pull(c, a.source, a.serial)
    elif a.cmd == "ingest": print(f"ingest -> {a.source}"); ingest(c, a.source, a.paths)
    elif a.cmd == "source": ensure_source(c, a.name, a.model, a.serial, a.notes); c.commit()
    elif a.cmd == "alerts": cmd_alerts(c, a.open, a.source, a.level)
    elif a.cmd == "updates": cmd_updates(c, a.days, a.source, a.system)
    elif a.cmd == "checks": cmd_checks(c, a.days)
    elif a.cmd == "app": cmd_app(c, a.pkg)
    elif a.cmd == "mark": set_mark(c, a.key, a.verdict, a.note); c.commit()
    elif a.cmd == "note": set_mark(c, a.key, None, a.text); c.commit()
    elif a.cmd == "apply": apply_annotations(c, a.path)
    elif a.cmd == "stats": cmd_stats(c)
    elif a.what == "json":
        payload = json.dumps(export_json(c, a.label), indent=1)
        (open(a.out, "w").write(payload) and print(f"wrote {a.out}")) if a.out else print(payload)
    elif a.what == "viewer": export_viewer(c, a.out or "snoopwatch-viewer.html", a.label)
    else: export_vault(c, a.dir or VAULT, a.label)

if __name__ == "__main__":
    main()
