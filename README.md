# RoadChatter

CB-radio-style public voice channels for the road. Phones talk directly to each other
(Google Nearby Connections: Bluetooth + Wi-Fi). No server, no accounts, no internet, no cost.

- Channels 1-40. Everyone in range on the same channel auto-connects.
- Push-to-talk (hold the big button). If two people talk at once, they step on each other, like real CB.
- Audio: G.711 mu-law, 8 kHz mono, 64 kbps in 40 ms frames. CB-quality, zero dependencies.
- Android 8.0+ with Google Play Services. Single dependency: `play-services-nearby`.

## Get the APK (pick one)

### A) GitHub (no installs, free)
1. Create a new GitHub repo and upload this whole folder (keep the `.github` folder).
2. Open the repo's **Actions** tab, then **Build APK**. It runs on push, or press **Run workflow**.
3. When it finishes (about 3-5 minutes), download the **RoadChatter-apk** artifact. Unzip it to get the `.apk`.

### B) Android Studio
1. Open this folder in Android Studio and let it sync. There is no Gradle wrapper in the project,
   so if Studio asks which Gradle to use, pick its bundled one or any Gradle 8.9+.
2. **Build > Build Bundle(s) / APK(s) > Build APK(s)**, or run `gradle assembleRelease`.
3. The file lands in `app/build/outputs/apk/release/`.

### C) Command line
Needs JDK 17, the Android SDK (platform 34), and Gradle 8.9+:

    gradle assembleRelease

## Install on a phone
Copy the `.apk` to the phone, open it, and allow "install unknown apps" when asked.
The release build is signed with the debug key, which is fine for sideloading.
Publishing to Google Play would need your own signing key.

## Testing
You need **two Android phones**, both on the same channel, within a few meters at first.
Tap **GO ON AIR** on both, grant the permissions, then hold **HOLD TO TALK** on one.
Test in a moving car after that: real-world range and handoff behave very differently from a desk test.

## Known limits (v0.1)
- Range is roughly 50-100 m between cars. Nearby Connections is not multi-hop, so a channel is a
  cluster of phones that can each reach each other.
- Android only (Nearby Connections doesn't support iOS in a usable way for this).
- No moderation tools yet (local mute/block are the obvious next feature).
- Hold-to-talk uses the on-screen button. A steering-wheel / headset button is the next safety feature.
- Please don't operate it while driving. Use a passenger, a mount with big-button access, or a headset button.
