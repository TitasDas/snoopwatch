<p align="center"><img src="docs/logo/logo.svg" width="72" height="72" alt="The SnoopWatch logo"></p>

# SnoopWatch

A small Android app that lists every non-system app on the phone and what each one is able to see or control.

![SnoopWatch in six steps: it checks the phone, lists the things no app can verify, runs a boot guard, shows each app with its reasons and saves a dated report](docs/screenshots/overview.gif)

<p>
  <img src="docs/screenshots/scan-summary.png" width="240" alt="Top of the page with the counts, the scan buttons and the first checks on the phone itself">
  <img src="docs/screenshots/checks-for-you.png" width="240" alt="The checks no app can make for you, each with a severity marker and an Open button">
  <img src="docs/screenshots/boot-guard.png" width="240" alt="Boot guard turned on, with the app PIN section below">
</p>

<p>
  <img src="docs/screenshots/app-list.png" width="240" alt="The end of the page: settings pages, the search box and one app with its reasons">
  <img src="docs/screenshots/summary-dark.png" width="240" alt="Top of the page in the dark theme">
</p>

The screenshots come from the Android emulator with one sideloaded app on it, so the app list is short.

## What you get

For each app, SnoopWatch checks:

- accessibility services
- device admin
- notification access
- VPN capability
- screen recording capability
- usage access
- overlays
- sideloading
- hidden icons
- granted dangerous permissions

It also warns if the screen is being recorded while the app is open (Android 15+). Apps installed since the last accepted baseline are flagged.

On the phone, every scan appends a line to Download/SnoopWatch/history.md. The "Save report" button writes a dated full report next to it. Open them in My Files, or point Obsidian mobile at that folder.

It does not and cannot (without root) read other apps' network traffic or see another app's recording session. Android's own privacy indicators cover live mic/camera.

## Install

There is no store listing and no prebuilt download. You build it from source. The build is a shell script and does not use Gradle.

1. Have the Android SDK at `~/Android/Sdk` with build-tools 36.1.0 and platform 36.
2. Have Android Studio's bundled JDK at `/opt/android-studio/jbr`.
3. Have the debug keystore at `~/.android/debug.keystore`, or set `KEYSTORE` to use another.
4. Build:

   ```
   ./build.sh
   ```

5. Connect the phone with USB debugging on and install:

   ```
   adb install -r build/snoopwatch.apk
   ```

6. Open SnoopWatch. The first scan becomes the baseline, and new installs are flagged from the next scan on.

## What the levels mean

- CRITICAL: an accessibility service is on, or the app owns the device or a profile.
- HIGH: one of these is true.
  - active device admin
  - notification access
  - running the active VPN
  - hidden and sideloaded
  - a name that matches monitoring software
- CHECK: one of these is true.
  - can act as a VPN or record the screen
  - has usage access or overlay
  - is sideloaded
  - is new since the baseline
- ok: only ordinary runtime permissions, listed under "holds".

Tags:

- NEW: installed since the baseline.
- known: you marked it.
- hidden: no launcher icon.
- disabled.
- signed like a preinstalled app: same signing key as a system app, so a Samsung or Google module and not a sideload.
- Work profile.

"Mark as known" moves an app to the bottom and out of the counts, so only surprises stand out. "Accept as baseline" resets what counts as NEW.

## Boot guard

"Turn guard on" starts a small foreground service that comes back at every boot. It re-checks on each of these events:

- app installed or replaced
- accessibility or notification access changed
- device admin or owner changed
- VPN came up
- Bluetooth device paired
- account added or removed

Every change is a notification and a dated line in Download/SnoopWatch/alerts.md stating the evidence. A scheduled job repeats the check every 15 minutes in case the service is killed. Allow the app to run unrestricted in battery settings so One UI does not put it to sleep.

The guard's own notification stays up and names the last thing that made it look, for example "All quiet. Last check: app updated: X (com.twitter.android)".

From 0.7.0 every check except the quiet 15-minute ones also adds a line to Download/SnoopWatch/guard.tsv. The columns are `time, reason, package, label, version, alerts`. App updates and VPN drops leave a record this way even when nothing was wrong.

## Evidence and "checks for you"

Every flag carries a "why" with the exact evidence. That is whichever of these produced the flag:

- a system list
- a setting
- a permission

Some things no app can verify:

- accounts
- linked PCs
- account device lists
- Secure Folder

These are listed under "Checks for you" with the reason and a button to the right place.

Known stalkerware is matched by package name and signing certificate against Echap's indicator list (see CREDITS.md). Refresh it with `scripts/update-ioc.py` and rebuild.

## Hiding the app

There are two ways, depending on what you want.

**Universal (built in, any launcher).** The "Hide the icon" button removes SnoopWatch from the app drawer and home screen on every launcher by disabling its launcher activity-alias. The app and the boot guard keep running. Reopen it by opening the phone Dialer and typing `*#*#766627#*#*` (766627 spells SNOOP). A registered secret-code receiver launches it. Write the code down first, because once hidden the app no longer appears in the app-drawer search.

**Samsung launcher only (stays in the search bar).** One UI's built-in Settings > Home screen > Hide apps keeps the app out of the Apps grid but still findable in the Finder search bar. This is a launcher setting no app can toggle without root, so set it there. On a phone whose home launcher is not the Samsung one, use the universal method.

## Logs and the database

`scripts/snoopwatchdb.py` (on PATH as `snoopwatch-db`) keeps every SnoopWatch log from every phone in SQLite at `~/.local/share/snoopwatch/snoopwatch.db`, the same way `lanwatch-db` does for LAN logs.

```
snoopwatch-db pull s24          # copies Download/SnoopWatch over adb, snapshots packages, ingests
snoopwatch-db export vault      # "Phone security/SnoopWatch log": a note plus the viewer page
```

A pull also records these for every package:

- version
- installer
- install time
- update time

With that, `snoopwatch-db updates` can say which app was updated when, even for updates the guard never logged. Ingest is idempotent and the raw files stay under `raw/`, so pulling twice is safe and the database can be rebuilt.

On top of the logs sits a layer you grow, a verdict and a note for each of these:

- per app: `mine`, `known`, `watch`, `suspicious`
- per alert: `ok`, `explained`, `act`
- per Bluetooth device: `mine`, `known`, `unknown`

```
snoopwatch-db alerts --open
snoopwatch-db mark app:com.truecaller known "overlay is for caller ID"
snoopwatch-db app com.truecaller
```

The viewer can set verdicts too. They stay in the browser until you click "export annotations". Then run `snoopwatch-db apply ~/Downloads/snoopwatch-annotations-<stamp>.json` and export again. Run `snoopwatch-db -h` for the rest.

Never publish the database or an export. It lists every app on the phone and every paired device.
