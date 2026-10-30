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

## Build and install

    ./build.sh
    adb install -r build/snoopwatch.apk

No Gradle. Needs the Android SDK at ~/Android/Sdk (build-tools 36.1.0, platform 36),
Android Studio's bundled JDK at /opt/android-studio/jbr, and the debug keystore at
~/.android/debug.keystore (set KEYSTORE to use another).
