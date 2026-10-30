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

## Evidence and "checks for you"

Every flag carries a "why" with the exact evidence (which system list, setting or
permission produced it). Things no app can verify (accounts, linked PCs, account device
lists, Secure Folder) are listed under "Checks for you" with the reason and a button to
the right place.

Known stalkerware is matched by package name and signing certificate against Echap's
indicator list (see CREDITS.md). Refresh it with `scripts/update-ioc.py` and rebuild.

## Build and install

    ./build.sh
    adb install -r build/snoopwatch.apk

No Gradle. Needs the Android SDK at ~/Android/Sdk (build-tools 36.1.0, platform 36),
Android Studio's bundled JDK at /opt/android-studio/jbr, and the debug keystore at
~/.android/debug.keystore (set KEYSTORE to use another).
