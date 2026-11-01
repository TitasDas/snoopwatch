# SnoopWatch

A small Android app that lists every non-system app on the phone and what each one is
able to see or control: accessibility services, device admin, notification access, VPN
capability, screen recording capability, usage access, overlays, sideloading, hidden
icons, and granted dangerous permissions. It also warns if the screen is being recorded
while the app is open (Android 15+), and flags apps installed since the last accepted
baseline.

On the phone, every scan appends a line to Download/SnoopWatch/history.md and the
"Save report" button writes a dated full report next to it. Open them in My Files, or
point Obsidian mobile at that folder.

It does not and cannot (without root) read other apps' network traffic or see
another app's recording session. Android's own privacy indicators cover live mic/camera.

## What the levels mean

- CRITICAL: an accessibility service is on, or the app owns the device or a profile.
- HIGH: active device admin, notification access, running the active VPN, hidden and
  sideloaded, or a name that matches monitoring software.
- CHECK: can act as a VPN or record the screen, has usage access or overlay, is
  sideloaded, or is new since the baseline.
- ok: only ordinary runtime permissions, listed under "holds".

Tags: NEW (since baseline), known (you marked it), hidden (no launcher icon), disabled,
signed like a preinstalled app (same signing key as a system app, so a Samsung or Google
module rather than a sideload), Work profile.

"Mark as known" moves an app to the bottom and out of the counts, so only surprises
stand out. "Accept as baseline" resets what counts as NEW.

## Boot guard

"Turn guard on" starts a small foreground service that comes back at every boot and
re-checks on each event: app installed or replaced, accessibility or notification access
changed, device admin or owner changed, VPN came up, Bluetooth device paired, account
added or removed. Every change is a notification and a dated line in
Download/SnoopWatch/alerts.md stating the evidence. A scheduled job repeats the check
every 15 minutes in case the service is killed. Allow the app to run unrestricted in
battery settings so One UI does not put it to sleep.

The guard's own notification stays up and names the last thing that made it look, for
example "All quiet. Last check: app updated: X (com.twitter.android)". From 0.7.0 every
check except the quiet 15-minute ones also adds a line to Download/SnoopWatch/guard.tsv
(time, reason, package, label, version, alerts), so app updates and VPN drops leave a
record even when nothing was wrong.

## Evidence and "checks for you"

Every flag carries a "why" with the exact evidence (which system list, setting or
permission produced it). Things no app can verify (accounts, linked PCs, account device
lists, Secure Folder) are listed under "Checks for you" with the reason and a button to
the right place.

Known stalkerware is matched by package name and signing certificate against Echap's
indicator list (see CREDITS.md). Refresh it with `scripts/update-ioc.py` and rebuild.

## Hiding the app

Two ways, depending on what you want:

- **Universal (built in, any launcher):** the "Hide the icon" button removes SnoopWatch
  from the app drawer and home screen on every launcher by disabling its launcher
  activity-alias. The app and the boot guard keep running. Reopen it by opening the phone
  Dialer and typing `*#*#766627#*#*` (766627 spells SNOOP); a registered secret-code
  receiver launches it. Write the code down first, because once hidden the app no longer
  appears in the app-drawer search.
- **Samsung launcher only (stays in the search bar):** One UI's built-in Settings >
  Home screen > Hide apps keeps the app out of the Apps grid but still findable in the
  Finder search bar. This is a launcher setting no app can toggle without root, so set it
  there. On a phone whose home launcher is not the Samsung one, use the universal method.

## Logs and the database

`scripts/snoopwatchdb.py` (on PATH as `snoopwatch-db`) keeps every SnoopWatch log from
every phone in SQLite at `~/.local/share/snoopwatch/snoopwatch.db`, the same way
`lanwatch-db` does for LAN logs.

    snoopwatch-db pull s24          # copies Download/SnoopWatch over adb, snapshots packages, ingests
    snoopwatch-db export vault      # "Phone security/SnoopWatch log": a note plus the viewer page

A pull also records the version, installer, install time and update time of every
package, so `snoopwatch-db updates` can say which app was updated when, even for updates
the guard never logged. Ingest is idempotent and the raw files stay under `raw/`, so
pulling twice is safe and the database can be rebuilt.

On top of the logs sits a layer you grow: a verdict and a note per app (`mine`, `known`,
`watch`, `suspicious`), per alert (`ok`, `explained`, `act`) and per Bluetooth device
(`mine`, `known`, `unknown`).

    snoopwatch-db alerts --open
    snoopwatch-db mark app:com.truecaller known "overlay is for caller ID"
    snoopwatch-db app com.truecaller

The viewer can set verdicts too. They stay in the browser until you click "export
annotations", then `snoopwatch-db apply ~/Downloads/snoopwatch-annotations-<stamp>.json`
and export again. Run `snoopwatch-db -h` for the rest. Never publish the database or an
export: it lists every app on the phone and every paired device.

## Build and install

    ./build.sh
    adb install -r build/snoopwatch.apk

No Gradle. Needs the Android SDK at ~/Android/Sdk (build-tools 36.1.0, platform 36),
Android Studio's bundled JDK at /opt/android-studio/jbr, and the debug keystore at
~/.android/debug.keystore (set KEYSTORE to use another).
