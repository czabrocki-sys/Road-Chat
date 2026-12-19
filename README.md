# RoadChatter

**Free CB-style voice chat for the road.** Phones talk directly to each other, with no accounts, no internet, no server and no cost. Join a public channel like a CB radio, or make a private room with a password for your group drive.

[![Build](https://github.com/czabrocki-sys/Road-Chat/actions/workflows/build.yml/badge.svg)](https://github.com/czabrocki-sys/Road-Chat/actions/workflows/build.yml)

## Download

### [Download RoadChatter.apk](https://github.com/czabrocki-sys/Road-Chat/releases/latest/download/RoadChatter.apk)

<img src="docs/download-qr.png" alt="QR code for the download link" width="180">

Scan the code with another phone, or tap the link on your Android phone. This link always gives the newest build, and you don't need a GitHub account. Needs **Android 8.0 or newer with Google Play services**.

## Install in 30 seconds

1. **Download** the file with the link above and open it. If Android asks, allow installs from your browser or Files app (this is normal for apps that aren't from the Play Store).
2. Open **RoadChatter** and tap **GO ON AIR**.
3. **Allow the permissions** when asked: Microphone (to talk), Nearby devices and Location (Android requires Location for Bluetooth scanning, and the app never reads or stores where you are), and Notifications (so it keeps running with the screen off).
4. **Updating:** download the new file and open it. It installs over the old one and keeps your settings.

> **One-time note:** early test builds were signed with a different key than current builds. If Android says "App not installed" or "conflicts with an existing package", uninstall RoadChatter once and install again. Updates after that install normally.

## Two ways to talk

| | Public channel | Private room |
|---|---|---|
| Who can join | Anyone in range on the same channel (1-40) | Only people who know the room name **and** password |
| Good for | Meeting strangers, CB-style chaos | Group drives and convoys |
| Range | Phone to phone, roughly 50-100 m | Same, but members **relay** for each other, so the whole group hears everyone even when it's spread out |

### Group drive with a private room

1. **Everyone** installs the same build (old and new builds can't hear each other).
2. Tap **PRIVATE ROOM**, type the same **room name** and **password** (4+ characters) on every phone, and enter your name.
3. Tap **GO ON AIR**. Group members appear in the list.
4. Hold the big button to talk, or tap **LOCK MIC ON** to leave your mic open.

The room name isn't case sensitive, the password is. Rooms are the same for everyone: there's no "owner", so just agree on a name and password before you leave.

**How rooms work:** the password is never sent over the air. When two phones connect, each proves it knows the password with a one-time challenge, and phones that fail are disconnected and shown as *password mismatch*. Each member re-sends voice to the members it's connected to, up to 3 hops, so a car at the back can hear the car at the front through the cars in between. Phones that are all close together skip the relaying.

## What's on the screen

- **ON THE MIC:** who is talking right now, including you.
- **The device list:**
  - green: connected directly to your phone (with a link label LOW, MEDIUM or HIGH)
  - blue: in your room, reached through other members' phones
  - grey: in range, still connecting
  - amber: in range, but the room password didn't match
  - red: talking right now
- **LOCK MIC ON:** keeps your mic live until you release it. Everyone on the channel hears everything in your car while it's on.

## Troubleshooting

| What you see | What to do |
|---|---|
| `Can't scan: MISSING_PERMISSION...` | Allow **Location** for RoadChatter, and make sure Location is switched on in your phone's quick settings. |
| Nobody shows up | Both phones need to be **on air**, on the **same channel or room**, within about 50 m, with Bluetooth and Wi-Fi on, and running the **same build**. |
| *password mismatch* | Re-type the password on the phone that shows it. The password is case sensitive. |
| Audio is laggy or crackly | Check the link label in the list. **LOW** means a slow link, so keep phones closer together. |
| Audio stops when the screen turns off | In Android settings, set RoadChatter's battery usage to **Unrestricted**. |
| "App not installed" when updating | Uninstall RoadChatter once and install the new file. |

## Good to know

- Android only for now. Google does publish an iPhone version of Nearby Connections, but on iPhone it connects over Wi-Fi networks rather than Wi-Fi Direct, so iPhone-to-Android links in a moving car are unproven. An iPhone version is being looked into.
- Range depends on the cars, the road and your phones. Metal bodies and hills cut it down, and you should test in real traffic before relying on it.
- In a private room, relaying needs a chain of phones that can each reach the next. A member who is out of reach of everyone else can't hear or be heard.
- Private rooms are new and haven't been tested on real phones yet. Please report what you see.
- **Don't operate it while driving.** Set it up before you leave, use a passenger, or use a mount with big-button access. A headset-button push-to-talk is the next planned feature.

## For developers

- Kotlin, no AndroidX, two dependencies: `play-services-nearby` and the pure-Java `concentus` Opus codec.
- `Radio.kt` is the whole radio: Nearby discovery and connections, the room password check, relaying, Opus encode/decode, jitter buffers and mixing. `MainActivity.kt` is the single screen, built in code. `KeepAliveService.kt` keeps the app alive in the background.
- Audio is 16 kHz wideband Opus at 24 kbps in 20 ms frames, with one decoder and jitter buffer per speaker.
- **Builds:** every push to `main` runs the **Build APK** workflow and republishes the `latest` release, which is where the download link points. You can also run it by hand from the Actions tab.
- **Signing:** Android only installs an update if it's signed with the same key as the installed app. The workflow creates a key on its first run and keeps it in the GitHub Actions cache (it is not committed to the repo). If the cache is ever cleared, for example after about a week with no builds, the next build gets a new key and phones have to uninstall once.
- **Local build:** needs JDK 17, the Android SDK (platform 34) and Gradle 8.9 or newer. Run `gradle assembleRelease`.
