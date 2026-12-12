# SoundRoute

Android app that sends each app's audio to the output you pick, for example:

- **Spotify → Bluetooth headset "Buds Pro"**: whenever that headset is connected, Spotify plays there.
- **YouTube → Phone speaker**: plays out loud while everything else stays on your earphones.

It works like Samsung's "Separate app sound", but on any Android 10+ phone, using
[Shizuku](https://shizuku.rikka.app/) to get the needed audio-routing permission without root.

## Install
1. Download `SoundRoute.apk` from the latest [Release](../../releases/latest) and install it (allow "install unknown apps").
2. Install **Shizuku** from Google Play, and start it (Wireless debugging method, see the Shizuku app's guide).
3. Open SoundRoute → **Grant Shizuku access** → **+ Add rule**.

After a reboot, start Shizuku again and open SoundRoute once.

## Limits
- Android only plays to one Bluetooth headset at a time. A rule for headset A takes effect while A is the connected/active headset.
- If the chosen device isn't connected, the app plays through the normal output.
- Phone calls are not affected.
