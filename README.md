# Fermata

[![Download](https://img.shields.io/github/v/release/AndreyPavlenko/Fermata?include_prereleases&label=Download&logo=github&style=for-the-badge)](https://github.com/AndreyPavlenko/Fermata/releases)
[![Donate](https://img.shields.io/badge/Donate-PayPal-0070ba?style=for-the-badge&logo=paypal&logoColor=white)](https://www.paypal.com/donate/?hosted_button_id=NP5Q3YDSCJ98N)

Fermata is a free, open source media player for Android, Android TV, Android Auto, Linux and Windows. It plays local files, network shares, IPTV and web media.

> [!WARNING]
> Watching video on the car screen is intended only for when the car is parked. While the car is moving, passengers may still use this feature, provided that it does not distract the driver. Watching video while driving is dangerous and may be illegal. The driver is fully responsible for how the app is used in the car.

> [!WARNING]
> Beware of scam sites such as `fermata-auto . com`. Fermata is free; download it only from [GitHub](https://github.com/AndreyPavlenko/Fermata/releases).

> [!NOTE]
> Fermata 3 is a new application, not an update of Fermata 2. It installs alongside the old version and does not import its settings or playlists.

## Features

- **Library:** local folders and SMB shares, playlists, search.
- **Playback:** audio and video with selectable tracks, subtitles, playback speed and audio delay. Track and subtitle preferences can be set per folder or file.
- **TV:** M3U, Xtream Codes and [iptv-org](https://github.com/iptv-org/iptv) sources, with an XMLTV program guide and catch-up.
- **Subtitles:** on-device generation from speech (Whisper or Parakeet) and translation.
- **Chromecast:** casting with transcoding when needed.
- **Browser:** tabs, bookmarks and an ad blocker.
- **Downloads:** save media and record live streams, optionally with subtitles burned into the video.
- **AI assistant:** text and voice control of the app, using a local model or the Gemini API.
- **Felex:** a vocabulary tutor based on your own dictionaries.
- **Android Auto:** the full app on the car screen and speed camera alerts. Separate apps mirror the phone screen.

Speech and AI models are downloaded on first use.

## Installation

Download the file for your platform from the [releases page](https://github.com/AndreyPavlenko/Fermata/releases):

| Platform | File |
| --- | --- |
| Android 11+, phone, TV or tablet | `Fermata-<version>-arm64-v8a.apk` |
| Linux x86_64 | `Fermata-<version>.flatpak` |
| Windows x86_64 | `Fermata-<version>.msi` |
| Android Auto companion (optional) | `FermataCompanion-<version>.apk` |
| Android Auto screen mirror (optional) | `FermataMirror-<version>.apk` |
| Android Auto screen mirror, full screen (optional) | `FermataMirrorFS-<version>.apk` |

To install the Linux package:

```bash
flatpak install --user Fermata-<version>.flatpak
flatpak run me.aap.fermata
```

### Android Auto

> [!IMPORTANT]
> Android Auto shows only the apps installed from Google Play, so Fermata may be missing from the car launcher, especially on Android 14 and newer.

On the first start, tap **Set up**, or open **Settings > Addons > Android Auto install** on the phone, and follow the steps to reinstall Fermata. If it is still not visible in the car, use one of the following solutions. Each requires its developer mode to be enabled:

| Solution | Requirements |
| --- | --- |
| [aa-proxy-wireless](https://github.com/AndreyPavlenko/aa-proxy-wireless) | Runs on the phone, no extra hardware. Android 13+ (`arm64-v8a`) and a head unit with wireless Android Auto. |
| [aa-proxy-rs](https://github.com/aa-proxy/aa-proxy-rs) | A separate device, such as a Raspberry Pi. MITM mode must be enabled too. |
| [AAWireless](https://www.aawireless.io/) | A commercial wireless adapter. |

Fermata Companion shows Fermata in full screen mode in the car. It requires the main app. Android Auto deactivates the companion while driving, leaving only audio. aa-proxy-wireless and aa-proxy-rs can work around this.

Fermata itself does not mirror the phone screen. Two separate apps do, and they can be installed side by side:

- **Fermata Mirror** also works while driving, but not in full screen mode. Choose this one if unsure.
- **FS Fermata Mirror** uses the full screen. Like the companion, it is deactivated by Android Auto while driving.

Once Fermata is visible in Android Auto, install the companion and mirror apps from **Settings > Addons > Android Auto install**. If installed any other way, they may be missing from the car launcher.

## Addons

Addons integrate websites and media services into Fermata. They are maintained in a separate repository, [FermataAddons](https://github.com/AndreyPavlenko/FermataAddons), which also documents how to write your own.

To install one, open **Settings > Addons > Get more addons**. Under **Advanced**, you can also add other repositories, or install an addon from a file or URL. Addons run scripts on the sites they list, so install only those you trust.

## Building

Requirements:

- JDK 21, Git, Python 3 and CMake
- [rustup](https://rustup.rs) with Rust 1.94.0
- For Android: a Linux host and the Android SDK

The first build downloads and compiles GStreamer and other native dependencies, so it takes a long time and a lot of disk space.

```bash
git clone https://github.com/AndreyPavlenko/Fermata.git
cd Fermata
rustup toolchain install 1.94.0
export RUSTUP_TOOLCHAIN=1.94.0
```

On Debian or Ubuntu, install the remaining host packages with:

```bash
sudo sh depends/install_depends.sh
```

On Windows, you also need Visual Studio with the C++ tools, the Vulkan SDK, NASM, winflexbison and pkg-config. See the [Windows workflow](.github/workflows/windows.yml) for the exact setup.

### Optional modules

All native modules are built by default. Pass `-Pdisable=<name>[,<name>...]` to exclude some of them from an Android or desktop build:

- `piper`: Piper text-to-speech. Android and Windows keep the system voices, Linux has no other provider.
- `parakeet`: Parakeet speech recognition. Whisper remains available.
- `smb`: SMB network shares.
- `vulkan`: GPU acceleration of the local AI models.

### Android

Set `ANDROID_HOME` to the SDK directory and install the required packages. The platform and NDK versions are `android-compileSdk` and `android-ndk` in [libs.versions.toml](gradle/libs.versions.toml).

```bash
sdkmanager "cmake;3.22.1" "platforms;android-<compileSdk>" "ndk;<ndk>"
```

To sign the APK, add the key to `local.properties`. Without it, release APKs are unsigned.

```properties
storeFile=/path/to/keystore.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Build the app and, optionally, the companion and both mirror apps (the mirror apps do not need Piper):

```bash
./gradlew :androidApp:assembleRelease -Prelease -PABI=arm64-v8a
./gradlew :androidAppCompanion:assembleRelease -Prelease
./gradlew :androidMirrorApp:assembleRelease -Prelease -Pdisable=piper
```

The APKs are written to `build/release/<module>/outputs/apk/release`. The mirror APKs go to `build/release/androidMirrorApp/outputs/apk/auto/release` and `.../fs/release`. `bundleRelease` builds an app bundle without Android Auto support.

### Desktop

```bash
# Run from source
./gradlew :desktopApp:run

# Linux: application directory
./gradlew :desktopApp:createReleaseDistributable -Prelease

# Windows: MSI installer
./gradlew :desktopApp:packageReleaseMsi -Prelease
```

The results are written to `build/release/desktopApp/compose/binaries/main-release`. To package the Linux build as a Flatpak, see the [Linux workflow](.github/workflows/linux.yml).

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for the pull request requirements and how to report issues.

## Donation

If you like Fermata, please consider supporting its development:

[![Donate with PayPal](https://img.shields.io/badge/Donate-PayPal-0070BA?style=for-the-badge&logo=paypal&logoColor=white)](https://www.paypal.com/donate/?hosted_button_id=NP5Q3YDSCJ98N)

## License

Fermata is licensed under the [GNU General Public License v3.0 or later](LICENSE). See the [third-party notices](THIRD_PARTY_NOTICES.md) for the bundled components and their source code, and [their licenses](THIRD_PARTY_LICENSES.txt). The app shows all of them in **Settings > Licenses**.
