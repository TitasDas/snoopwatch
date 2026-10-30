#!/usr/bin/env python3
"""Bulk permission audit of every third-party app on the connected phone.

Collects `dumpsys package` and `appops get` for each app, plus usage stats, then prints
a markdown matrix: app, last used, granted runtime permissions, notable install-time
powers, and special access (usage access, overlay). Only reads from the phone.

    perm-audit.py                 collect from the phone and print markdown
    perm-audit.py --dir DIR       parse a directory of previously pulled dumps
    perm-audit.py --json FILE     also write the parsed data as JSON
"""
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

SDK = Path(os.environ.get("ANDROID_SDK_ROOT", Path.home() / "Android/Sdk"))
ADB = str(SDK / "platform-tools/adb")

# runtime (user-grantable) permissions worth showing, with short names
RUNTIME = {
    "CAMERA": "camera", "RECORD_AUDIO": "mic",
    "ACCESS_FINE_LOCATION": "location", "ACCESS_COARSE_LOCATION": "coarse loc",
    "ACCESS_BACKGROUND_LOCATION": "bg location",
    "READ_CONTACTS": "contacts", "WRITE_CONTACTS": "write contacts",
    "READ_CALL_LOG": "call log", "WRITE_CALL_LOG": "write call log",
    "READ_PHONE_STATE": "phone state", "READ_PHONE_NUMBERS": "phone number", "CALL_PHONE": "call",
    "ANSWER_PHONE_CALLS": "answer calls", "READ_SMS": "read SMS", "RECEIVE_SMS": "receive SMS",
    "SEND_SMS": "send SMS", "READ_CALENDAR": "calendar", "WRITE_CALENDAR": "write calendar",
    "BODY_SENSORS": "body sensors", "ACTIVITY_RECOGNITION": "activity",
    "READ_MEDIA_IMAGES": "photos", "READ_MEDIA_VIDEO": "videos", "READ_MEDIA_AUDIO": "audio files",
    "READ_MEDIA_VISUAL_USER_SELECTED": "selected photos",
    "READ_EXTERNAL_STORAGE": "storage(read)", "WRITE_EXTERNAL_STORAGE": "storage(write)",
    "BLUETOOTH_CONNECT": "bluetooth", "BLUETOOTH_SCAN": "bt scan", "NEARBY_WIFI_DEVICES": "nearby wifi",
    "ACCESS_LOCAL_NETWORK": "local network", "POST_NOTIFICATIONS": "notifications",
}
# install-time or signature powers worth showing
INSTALL = {
    "QUERY_ALL_PACKAGES": "sees all apps", "REQUEST_INSTALL_PACKAGES": "can install apps",
    "MANAGE_EXTERNAL_STORAGE": "all files", "SYSTEM_ALERT_WINDOW": "overlay(declared)",
    "PACKAGE_USAGE_STATS": "usage(declared)", "BIND_VPN_SERVICE": "VPN",
    "FOREGROUND_SERVICE_MEDIA_PROJECTION": "screen record", "BIND_ACCESSIBILITY_SERVICE": "accessibility svc",
    "BIND_DEVICE_ADMIN": "device admin", "BIND_NOTIFICATION_LISTENER_SERVICE": "notif listener",
    "RECEIVE_BOOT_COMPLETED": "starts at boot", "USE_FULL_SCREEN_INTENT": "full-screen alerts",
    "SCHEDULE_EXACT_ALARM": "exact alarms",
}


def sh(*args):
    return subprocess.run([ADB, "shell", *args], capture_output=True, text=True).stdout


def collect(dest: Path):
    dest.mkdir(parents=True, exist_ok=True)
    sh("sh", "-c", "rm -rf /data/local/tmp/audit; mkdir -p /data/local/tmp/audit; "
       "for p in $(pm list packages -3 2>/dev/null | sed 's/package://'); do "
       "dumpsys package $p > /data/local/tmp/audit/$p.txt; appops get $p > /data/local/tmp/audit/$p.ops 2>/dev/null; done")
    subprocess.run([ADB, "pull", "/data/local/tmp/audit", str(dest)], capture_output=True)
    sh("rm", "-rf", "/data/local/tmp/audit")
    (dest / "usagestats.txt").write_text(sh("dumpsys", "usagestats"))
    return dest / "audit"


def parse_pkg(text: str):
    info = {"label": "", "version": "", "installer": "", "first": "", "updated": "",
            "runtime": [], "install": [], "denied": []}
    m = re.search(r"versionName=(\S+)", text); info["version"] = m.group(1) if m else ""
    m = re.search(r"installerPackageName=(\S+)", text); info["installer"] = m.group(1) if m else ""
    m = re.search(r"firstInstallTime=(2\d{3}-\S+)", text); info["first"] = m.group(1)[:10] if m else ""
    m = re.search(r"lastUpdateTime=(2\d{3}-\S+)", text); info["updated"] = m.group(1)[:10] if m else ""
    # user 0 runtime block: starts after "User 0:" and "runtime permissions:" up to a blank or next "User"
    u0 = re.search(r"User 0:.*?runtime permissions:\n(.*?)(?:\n\s*\n|\n\s+User \d+:|\Z)", text, re.S)
    if u0:
        for perm, granted in re.findall(r"android\.permission\.(\w+): granted=(true|false)", u0.group(1)):
            if perm in RUNTIME:
                (info["runtime"] if granted == "true" else info["denied"]).append(RUNTIME[perm])
    for perm, name in INSTALL.items():
        if re.search(r"android\.permission\." + perm + r"\b", text):
            info["install"].append(name)
    return info


def parse_ops(text: str):
    out = []
    for line in text.splitlines():
        if line.startswith("GET_USAGE_STATS: allow"): out.append("USAGE ACCESS")
        if line.startswith("SYSTEM_ALERT_WINDOW: allow"): out.append("OVERLAY")
        if line.startswith("MANAGE_EXTERNAL_STORAGE: allow"): out.append("ALL FILES")
        if line.startswith("REQUEST_INSTALL_PACKAGES: allow"): out.append("INSTALLS APPS")
        if line.startswith("SCHEDULE_EXACT_ALARM: allow"): pass
    return out


def parse_usage(text: str):
    last = {}
    for pkg, t in re.findall(r'package=(\S+) totalTimeUsed="[^"]*" lastTimeUsed="([^"]+)"', text):
        if t.startswith("1970"): continue
        if t > last.get(pkg, ""): last[pkg] = t
    for t, pkg in re.findall(r'time="([^"]+)" type=(?:ACTIVITY_RESUMED|MOVE_TO_FOREGROUND) package=(\S+)', text):
        if t > last.get(pkg, ""): last[pkg] = t
    return {k: v[:10] for k, v in last.items()}


def main():
    args = sys.argv[1:]
    json_out = None
    if "--json" in args:
        json_out = Path(args[args.index("--json") + 1])
    if "--dir" in args:
        d = Path(args[args.index("--dir") + 1])
        usage_file = next((c / "usagestats.txt" for c in (d, d.parent, d.parent.parent) if (c / "usagestats.txt").exists()), d / "usagestats.txt")
    else:
        tmp = Path(tempfile.mkdtemp(prefix="perm-audit-"))
        d = collect(tmp)
        usage_file = tmp / "usagestats.txt"
    usage = parse_usage(usage_file.read_text(errors="replace")) if usage_file.exists() else {}
    rows = {}
    for f in sorted(d.glob("*.txt")):
        pkg = f.stem
        info = parse_pkg(f.read_text(errors="replace"))
        ops = f.with_suffix(".ops")
        info["special"] = parse_ops(ops.read_text(errors="replace")) if ops.exists() else []
        info["last_used"] = usage.get(pkg, "")
        rows[pkg] = info
    if json_out:
        json_out.write_text(json.dumps(rows, indent=1))
    print("| Package | Last used | Granted runtime | Special access | Declared powers | Denied |")
    print("|---|---|---|---|---|---|")
    for pkg, i in rows.items():
        print(f"| `{pkg}` | {i['last_used'] or '?'} | {', '.join(i['runtime'])} | {', '.join(i['special'])} | "
              f"{', '.join(i['install'])} | {', '.join(i['denied'])} |")


if __name__ == "__main__":
    main()
