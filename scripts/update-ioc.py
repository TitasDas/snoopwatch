#!/usr/bin/env python3
"""Refresh res/raw/stalkerware.txt from Echap's stalkerware-indicators repository.

Downloads ioc.yaml and watchware.yaml, extracts package names and SHA-256 signing
certificates, and writes them as tab-separated lines the app loads at scan time.
Run it, then rebuild the APK.
"""
import re
import sys
import urllib.request
from datetime import date
from pathlib import Path

BASE = "https://raw.githubusercontent.com/AssoEchap/stalkerware-indicators/master/"
OUT = Path(__file__).resolve().parent.parent / "res/raw/stalkerware.txt"


def fetch(name):
    with urllib.request.urlopen(BASE + name, timeout=60) as r:
        return r.read().decode("utf-8", "replace")


def main():
    lines, seen = [], set()
    for f, kind in (("ioc.yaml", "stalkerware"), ("watchware.yaml", "watchware")):
        text = fetch(f)
        for block in re.split(r"\n(?=- name:)", text):
            m = re.match(r"- name:\s*(.+)", block.strip())
            if not m:
                continue
            name = m.group(1).strip().strip("\"'")
            pk = re.search(r"\n\s*packages:\s*\n((?:\s+- .*\n)+)", block)
            if pk:
                for x in pk.group(1).splitlines():
                    p = x.strip()[2:].strip().strip("\"'")
                    if p:
                        lines.append(f"{p}\t{name} ({kind})")
            ce = re.search(r"\n\s*certificates:\s*\n((?:\s+- .*\n)+)", block)
            if ce:
                for x in ce.group(1).splitlines():
                    c = x.strip()[2:].strip().strip("\"'").lower().replace(":", "")
                    if re.fullmatch(r"[0-9a-f]{40}|[0-9a-f]{64}", c):
                        lines.append(f"cert:{c}\t{name} ({kind})")
    uniq = [l for l in lines if not (l in seen or seen.add(l))]
    hdr = (f"# Generated from https://github.com/AssoEchap/stalkerware-indicators (ioc.yaml + watchware.yaml), fetched {date.today()}.\n"
           "# Format: package<TAB>name, or cert:<sha1 or sha256 of signing cert><TAB>name. Regenerate with scripts/update-ioc.py.\n")
    OUT.write_text(hdr + "\n".join(uniq) + "\n")
    print(f"wrote {OUT} ({len(uniq)} indicators)")


if __name__ == "__main__":
    sys.exit(main())
