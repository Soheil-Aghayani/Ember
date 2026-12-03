<div align="center">

<img src="design/brand/ember-logo.png" alt="Ember logo" width="140"/>

# Ember

**A free, open-source VPN client for Windows and Android that connects through the servers in your subscription, tests them and helps you pick one.**

![Windows](https://img.shields.io/badge/Windows-212121?style=for-the-badge&logo=windows&logoColor=white)
![Rust](https://img.shields.io/badge/Rust-212121?style=for-the-badge&logo=rust&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-212121?style=for-the-badge&logo=kotlin&logoColor=white)
![Flutter](https://img.shields.io/badge/Flutter-212121?style=for-the-badge&logo=flutter&logoColor=white)
![License](https://img.shields.io/badge/License_MIT-212121?style=for-the-badge)

</div>

> [!WARNING]
> **Ember is an early, experimental project.** The Windows whole-device mode changes your routes and firewall rules and has only been tested by its author. Builds are not code-signed yet. Do not rely on it where your safety depends on it.

> [!NOTE]
> Ember does not provide servers. You bring a subscription link from a provider you trust; Ember reads it and connects through its servers. Your provider's terms apply.

<br>

## What it does

You paste a subscription link (`https://…/sub/…`). Ember downloads the server list, shows your data use and days left when the panel reports them, measures the delay and download speed of every server, sorts the list from fastest to slowest and connects through the server you pick. The servers run in [Xray-core](https://github.com/XTLS/Xray-core): VLESS (including REALITY), VMess, Trojan and Shadowsocks links.

### Firefox VPN account tunnel

An experimental, unofficial Firefox VPN account tunnel is being developed for Windows, Android phone and Android TV. It is separate from Ember's subscription servers and Firefox's browser-only VPN; using a full-device tunnel requires an account eligible for Mozilla's device-wide service. The Android branch can optionally retry only Guardian status/authorization calls through the shared relay after HTTP 451. Windows uses the separately licensed Arman VPN core and its TUN service behind Ember's Rust UI; a private relay can carry its Mozilla control-plane requests. The shared Worker remains Guardian-only and is never used for Firefox Account credentials. A private relay can see forwarded Firefox Account request data, including login material and tokens; VPN browsing traffic does not pass through either relay. Windows supports email/password sign-in, email and authenticator codes, unblock codes, and CAPTCHA images, but not Arman's embedded browser sign-in for Google/Apple-only accounts. Neither platform path has been verified with a real Firefox Account and live tunnel, and the feature is not in the published Windows or Android releases.

### Target devices

| Device | Status | Notes |
|---|---|---|
| Windows PC | Native Rust app 2.0.4 portable release; local Firefox VPN branch is experimental | Windows 10/11, 64-bit. Whole-device mode is experimental. The portable ZIP includes the tunnel runtime; the executable has no publicly trusted code-signing certificate. |
| Android phone | Android 2.7.7 arm64 APK | Android 8.0 or newer. The local branch adds experimental Firefox VPN account/relay support; published 2.7.7 does not include it. Physical phone VPN and QR behavior remain unverified. |
| Android TV | Android 2.7.7 shared APK; forced TV preview checked on API 34 emulator | Shared Flutter UI adapts for TV and the local branch also adds experimental Firefox VPN account/relay support. D-pad navigation was checked in preview; physical Sony BRAVIA BF1 behavior and VPN remain unverified. |

| Windows | |
|---|---|
| Add subscription links, refresh them, see usage and days left | yes |
| Servers sorted by measured speed, with delay and speed per server | yes |
| Protect the whole device (Wintun adapter) | yes, experimental |
| Kill switch (block traffic if the tunnel drops) | yes |
| Proxy-only mode (SOCKS5 and HTTP on your computer) | yes |
| Reconnect after sleep or network change | yes |
| Connect automatically on networks you do not trust | yes |
| Addresses that skip the VPN (websites or IP ranges) | yes |
| Tray icon, start with Windows, speed test through the tunnel | yes |
| English and Persian (right-to-left), light and dark theme | yes |
| Experimental Firefox Account tunnel through Mozilla Guardian | local Windows branch; not in the public release |

<br>

## Download

The shared app catalogue at `https://app.agseyl.ir/` hosts downloads for multiple apps. The signed 2.7.7 arm64 APK is published in GitHub Releases; the catalogue download follows when its release overlay is deployed. Physical phone and Sony BRAVIA validation remain pending.

- **Windows:** the native Rust 2.0.4 portable ZIP includes its runtime resources and is unsigned by a public code-signing authority. Whole-device networking remains experimental and was not exercised for this release.
- **Android phone and TV:** the signed arm64 APK, version 2.7.7, is available in GitHub Releases. The phone and Leanback TV launcher entries share the same package. Physical phone VPN/QR behavior and Sony BRAVIA BF1 launcher/VPN behavior remain unverified.
- Emulator checks covered phone UI launch/navigation and TV preview layout/D-pad navigation; no VPN tunnel was started. The API 34 TV-named AVD lacks `FEATURE_LEANBACK`, so the release APK's automatic TV layout selection remains unverified. The app checks the shared update feed on launch and every six hours while open; it cannot notify a closed app.

See [`desktop/README.md`](desktop/README.md) for how the Windows modes work, the administrator prompt, troubleshooting and how to undo the kill switch.

<br>

## How to use

1. Get a subscription link from your VPN provider.
2. Install Ember, open **Servers**, press **Add link** and paste it.
3. Press **Test speed**, click the fastest server and press **Connect** on Home.
4. Whole-device mode is on by default and protects every app. Windows asks for administrator permission when you connect.

<br>

## Project layout

| Folder | Contents |
|---|---|
| `android/` | Android phone and TV host: Kotlin Activity bridge, VPN service, platform APIs, resources, and Android build configuration |
| `flutter/` | Flutter phone/TV UI, native-channel client, app assets, and add-to-app module |
| `desktop/` | Earlier Windows desktop app: Kotlin/Compose UI, resources, and installer packaging |
| `ember-rs/` | Current Windows Rust/Slint preview app and installer packaging |
| `core/` | Platform-neutral JVM logic shared by the Windows Firefox VPN sidecar and Android/TV account branch, plus shared network helpers |
| `helper/` | Native Rust helper for Windows whole-device tunnel setup |
| `design/` | Design tokens, brand assets, store graphics, and third-party notices |
| `tools/` | Repository utilities, asset converters, and local release-candidate packaging |
| `docs/` | Architecture map, platform status, and contributor documentation |
| `.github/` | Repository metadata and workflow definitions |
| Root Gradle files | Shared build configuration and module inclusion |

Generated `.gradle/`, `.kotlin/`, and module `build/` folders are build output/cache areas, not source. Read [`docs/PROJECT_MAP.md`](docs/PROJECT_MAP.md) for ownership boundaries and the Sony TV compatibility gate.

Design: warm neutrals with orange and violet accents, Inter typeface, Solar icons, round country flags. Source of truth: [`design/tokens.json`](design/tokens.json); Flutter screen styles are centralized in `flutter/lib/ember_ui.dart`.

<br>

## Build

Windows (on a Windows PC): Rust (`cargo`) and [Inno Setup 6](https://jrsoftware.org/isinfo.php). The current native preview is built and staged separately from the older Kotlin desktop app.

```powershell
# Build and test the current native Windows app and helper.
Set-Location ember-rs
cargo test --workspace
cargo build --release -p ember-ui
cargo build --release --manifest-path ..\helper\Cargo.toml

# Stage with the resources from an existing Ember install, then compile the installer.
powershell -File installer\stage.ps1 -Resources 'C:\Program Files\Ember\app\resources' -Out .\stage
& 'D:\Programming\tools\InnoSetup\ISCC.exe' /DVersion=2.0.4 `
  "/DSourceDir=$PWD\stage" "/DOutputDir=$PWD\Output" installer\ember-rs.iss
```

The Android host now uses Flutter 3.50 with Dart 3.14, Android SDK 36, Gradle 9.5.0, AGP 9.3.1, CMake 3.22.1, and NDK `26.1.10909125`. The Flutter engine also requests NDK `28.2.13676358`. The Gradle wrapper pins version 9.5.0 and verifies the official distribution checksum.

Fetch Flutter dependencies and build the phone APK:

```powershell
Set-Location flutter
flutter pub get
Set-Location ..
.\gradlew.bat :android:assembleDebug
```

Build the debug-only TV layout with `.\gradlew.bat :android:assembleDebug -PtvPreview`; it uses the `.tvpreview` package suffix. Both builds write `android/build/outputs/apk/debug/android-debug.apk`, so save the first APK before building the other variant. These are local debug packages, not release artifacts.

The signed Android release script uses the root Gradle wrapper and verifies the APK signature. It has not yet been run against the Flutter port; signing requires the Android keystore kept outside the repository. For a local, versioned candidate bundle across PC, phone and TV, see [`docs/RELEASING.md`](docs/RELEASING.md).

The helper's unit tests run with `cargo test --manifest-path helper/Cargo.toml`.

<br>

## Contributing

Issues and pull requests are welcome. Coding agents and new contributors should read [`AGENTS.md`](AGENTS.md) first.

<br>

## Credits and licence

Ember is a fork of [FoxyVPN](https://github.com/Vauth/FoxyVPN) by Vauth, redesigned and extended with a shared core, a Windows app and a new look. It is released under the **MIT** licence; see [LICENSE](LICENSE).

- [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel): tun2socks engine
- [Wintun](https://www.wintun.net/): Windows virtual network adapter
- [Xray-core](https://github.com/XTLS/Xray-core) (MPL 2.0): runs the servers of a subscription link on Windows; downloaded at build time and checked against a pinned SHA-256
- [sing-box](https://github.com/SagerNet/sing-box) (GPL-3.0-or-later): optional per-app routing in the Windows build; [v1.14.4 source](https://github.com/SagerNet/sing-box/releases/tag/v1.14.4)
- [Arman VPN](https://github.com/armanlife/arman-vpn-client/tree/v1.0.21) (GPL-3.0): separate Firefox Account core and Windows TUN service used by the local experimental Windows account-VPN path; source and notices are staged in the installer.
- [Conscrypt](https://github.com/google/conscrypt): TLS with ALPN on Android
- [Solar icon set](https://www.figma.com/community/file/1166831539721848736) by 480 Design (CC BY 4.0): icons
- [circle-flags](https://github.com/HatScripts/circle-flags) (MIT): country flags
- [Inter](https://rsms.me/inter/) (SIL OFL 1.1): typeface
