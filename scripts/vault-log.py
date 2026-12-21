#!/usr/bin/env python3
"""Pull the third-party app inventory from the connected phone and log it in the Obsidian vault.

Writes two notes under "<vault>/Phone security/":
  App inventory.md   current list (overwritten each run)
  Audit log.md       dated entry appended each run: added / removed apps and device-state changes
                     (skipped with --inventory-only)

App labels come from the APKs (pulled once and cached in state/labels.tsv). State lives in state/, not build/, because build.sh wipes build/.
"""
import json
import os
import re
import subprocess
import sys
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SDK = Path(os.environ.get("ANDROID_SDK_ROOT", Path.home() / "Android/Sdk"))
_ADB_BIN = str(SDK / "platform-tools/adb")
SERIAL = os.environ.get("ANDROID_SERIAL")
if "-s" in sys.argv:
    SERIAL = sys.argv[sys.argv.index("-s") + 1]
ADB = _ADB_BIN  # kept for subprocess calls below; serial is added in _adb()


def _adb():
    return [_ADB_BIN] + (["-s", SERIAL] if SERIAL else [])
AAPT2 = str(SDK / "build-tools/36.1.0/aapt2")
VAULT = Path(os.environ.get("VAULT", Path.home() / "Documents/Obsidian Vault")) / "Phone security"
CACHE = HERE / "state/labels.tsv"  # shared across devices; package names map to the same labels
STATE = HERE / "state/last-inventory.json"

TRUSTED = {
    "com.android.vending": "Play Store",
    "com.sec.android.app.samsungapps": "Galaxy Store",
    "org.fdroid.fdroid": "F-Droid",
    "com.samsung.android.app.updatecenter": "Samsung update",
    "com.android.chrome": "Chrome (web app)",
    "com.google.android.packageinstaller": "manual install",
}
CAPS = {
    "android.permission.RECORD_AUDIO": "mic",
    "android.permission.CAMERA": "camera",
    "android.permission.ACCESS_FINE_LOCATION": "location",
    "android.permission.ACCESS_BACKGROUND_LOCATION": "bg location",
    "android.permission.READ_SMS": "read SMS",
    "android.permission.RECEIVE_SMS": "receive SMS",
    "android.permission.READ_CALL_LOG": "call log",
    "android.permission.READ_CONTACTS": "contacts",
    "android.permission.READ_PHONE_STATE": "phone state",
    "android.permission.SYSTEM_ALERT_WINDOW": "overlay",
    "android.permission.PACKAGE_USAGE_STATS": "usage access",
    "android.permission.QUERY_ALL_PACKAGES": "sees all installed apps",
}
DECLARED = {
    "android.permission.BIND_VPN_SERVICE": "VPN",
    "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION": "screen record",
    "android.permission.BIND_ACCESSIBILITY_SERVICE": "accessibility svc",
    "android.permission.BIND_DEVICE_ADMIN": "device admin",
    "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE": "notif listener",
}


def sh(*args, check=True):
    return subprocess.run([*_adb(), "shell", *args], capture_output=True, text=True, check=check).stdout


def pkg_list():
    out = {}
    for line in sh("pm", "list", "packages", "-3", "-i").splitlines():
        m = re.match(r"package:(\S+)\s+installer=(\S+)", line)
        if m:
            out[m.group(1)] = None if m.group(2) == "null" else m.group(2)
    return out


def dump(pkg):
    d = sh("dumpsys", "package", pkg, check=False)
    info = {"first": "", "updated": "", "version": "", "granted": [], "declared": []}
    m = re.search(r"firstInstallTime=(\S+ \S+)", d)
    if m:
        info["first"] = m.group(1)[:10]
    m = re.search(r"lastUpdateTime=(\S+ \S+)", d)
    if m:
        info["updated"] = m.group(1)[:10]
    m = re.search(r"versionName=(\S+)", d)
    if m:
        info["version"] = m.group(1)
    for perm, name in CAPS.items():
        if re.search(re.escape(perm) + r": granted=true", d):
            info["granted"].append(name)
    for perm, name in DECLARED.items():
        if perm in d:
            info["declared"].append(name)
    return info


def labels(pkgs):
    cache = {}
    if CACHE.exists():
        for line in CACHE.read_text().splitlines():
            k, _, v = line.partition("\t")
            cache[k] = v
    CACHE.parent.mkdir(parents=True, exist_ok=True)
    tmp = HERE / "state/apk-tmp.apk"
    for p in pkgs:
        if p in cache:
            continue
        path = sh("pm", "path", p, check=False).splitlines()
        label = ""
        if path:
            subprocess.run([*_adb(), "pull", path[0].replace("package:", ""), str(tmp)], capture_output=True)
            bad = subprocess.run([AAPT2, "dump", "badging", str(tmp)], capture_output=True, text=True).stdout
            m = re.search(r"application-label:'([^']*)'", bad)
            label = m.group(1) if m else ""
        cache[p] = label
        with CACHE.open("a") as f:
            f.write(f"{p}\t{label}\n")
    tmp.unlink(missing_ok=True)
    return cache


def device_state():
    acc = sh("settings", "get", "secure", "enabled_accessibility_services").strip()
    nl = sh("settings", "get", "secure", "enabled_notification_listeners").strip()
    owners = sh("dpm", "list-owners", check=False).strip()
    admins = re.findall(r"^\s{4}(\S+/\S+):\s*$", sh("dumpsys", "device_policy", check=False), re.M)
    vpn = sh("settings", "get", "global", "always_on_vpn_app").strip()
    return {
        "accessibility": sorted(c for c in acc.split(":") if c and c != "null"),
        "notif_listeners": sorted({c.split("/")[0] for c in nl.split(":") if "/" in c}),
        "owners": owners,
        "admins": sorted(set(admins)),
        "always_on_vpn": vpn if vpn != "null" else "",
    }


def main():
    serial = subprocess.run([*_adb(), "get-serialno"], capture_output=True, text=True).stdout.strip()
    model = sh("getprop", "ro.product.model").strip()
    # The primary phone keeps the plain note names; others get the model as a suffix.
    # Its serial is read from ~/.config/snoopwatch/primary-serial, so it stays out of the repo.
    global STATE
    primary_file = Path.home() / ".config/snoopwatch/primary-serial"
    primary = primary_file.read_text().strip() if primary_file.exists() else ""
    suffix = "" if serial == primary else f" - {model}"
    inv_name, log_name = f"App inventory{suffix}.md", f"Audit log{suffix}.md"
    STATE = STATE.parent / (f"last-inventory{suffix}.json".replace(" ", "_"))
    android = sh("getprop", "ro.build.version.release").strip()
    pkgs = pkg_list()
    lab = labels(sorted(pkgs))
    rows = []
    for p in sorted(pkgs, key=lambda x: (lab.get(x) or x).lower()):
        i = dump(p)
        rows.append({"pkg": p, "label": lab.get(p) or "", "installer": pkgs[p], **i})
    state = device_state()
    today = datetime.now().strftime("%Y-%m-%d")

    VAULT.mkdir(parents=True, exist_ok=True)
    inv = [f"# App inventory{suffix}", "",
           f"Phone: {model} ({serial}), Android {android}. Generated {today} by `snoopwatch/scripts/vault-log.py`.",
           f"Third-party apps: {len(rows)}. See [[Apps explained]] for the odd-looking ones and [[{log_name[:-3]}]] for changes over time.", "",
           "## Device state", "",
           f"- Accessibility services enabled: {', '.join(state['accessibility']) or 'none'}",
           f"- Notification listeners: {', '.join(state['notif_listeners']) or 'none'}",
           f"- Device admins: {', '.join(state['admins']) or 'none'}",
           f"- Profile/device owners: {'; '.join(state['owners'].splitlines()) or 'none'}",
           f"- Always-on VPN: {state['always_on_vpn'] or 'none'}", "",
           "## Apps", "",
           "| App | Package | From | Installed | Updated | Can do (declared) | Holds (granted) |",
           "|---|---|---|---|---|---|---|"]
    for r in rows:
        src = TRUSTED.get(r["installer"], r["installer"] or "**unknown**")
        inv.append(f"| {r['label'] or '*(no label)*'} | `{r['pkg']}` | {src} | {r['first']} | {r['updated']} | "
                   f"{', '.join(r['declared'])} | {', '.join(r['granted'])} |")
    (VAULT / inv_name).write_text("\n".join(inv) + "\n")

    if "--inventory-only" in sys.argv:
        print(f"wrote {VAULT / inv_name} ({len(rows)} apps)")
        return
    prev = json.loads(STATE.read_text()) if STATE.exists() else None
    entry = [f"## {today}", ""]
    if prev is None:
        entry.append(f"First inventory: {len(rows)} third-party apps recorded. Baseline for future diffs.")
    else:
        old, new = set(prev["pkgs"]), set(pkgs)
        added = sorted(new - old)
        removed = sorted(old - new)
        changed = [k for k in state if state[k] != prev["state"].get(k)]
        if not (added or removed or changed):
            entry.append("No change.")
        for p in added:
            r = next(x for x in rows if x["pkg"] == p)
            entry.append(f"- Added: {r['label']} `{p}` from {TRUSTED.get(r['installer'], r['installer'] or 'unknown')}")
        for p in removed:
            entry.append(f"- Removed: {prev['labels'].get(p, '')} `{p}`")
        for k in changed:
            entry.append(f"- Device state changed: {k}: {prev['state'].get(k)} -> {state[k]}")
    log = VAULT / log_name
    if not log.exists():
        log.write_text(f"# Audit log{suffix}\n\nOne entry per run of `snoopwatch/scripts/vault-log.py`. Current list: [[{inv_name[:-3]}]].\n\n")
    with log.open("a") as f:
        f.write("\n".join(entry) + "\n\n")
    STATE.write_text(json.dumps({"pkgs": sorted(pkgs), "labels": {p: lab.get(p, "") for p in pkgs}, "state": state}, indent=1))
    print(f"wrote {VAULT / inv_name} ({len(rows)} apps) and appended to {log}")


if __name__ == "__main__":
    sys.exit(main())
