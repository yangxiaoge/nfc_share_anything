# TapShare (碰传)

[简体中文](README.md) | **English**

An Android tap-to-share application built with **Native NFC (HCE + ReaderMode) + Wi-Fi Direct (5GHz preferred) + Duplex Socket Streaming**, requiring **no root and no system signature**. Any device running the app acts as both receiver and sender: tap the backs of two phones together for ~0.2s to establish a high-speed P2P link, separate the phones, and freely exchange text, links, images, videos, arbitrary files, and installed APKs bidirectionally.

> **Credits**
> * **UI/UX Design**: Designed with **ChatGPT**
> * **Engineering & Code**: Developed with **Antigravity** (Kotlin + XML)

---

## 📱 Screenshots

| Sender (Live Progress & Speed) | Receiver (Live Progress & Save) |
| :---: | :---: |
| <img src="docs/screenshots/sender_transferring.jpg" width="280" alt="Sender Screenshot" /> | <img src="docs/screenshots/receiver_transferring.png" width="280" alt="Receiver Screenshot" /> |

---

## ✨ Key Features

1. **Standard App Signature Only (No Root / No System Signature)**
   * Built purely on official Android public APIs (no dependency on the deprecated/removed Android Beam).
2. **Automatic Dual-Role Switching & Full-Duplex Session**
   * **Idle Receiver by Default**: Runs `HostApduService` (HCE) in standby so the device is always ready to be tapped.
   * **Auto ReaderMode on Send**: Creates a Wi-Fi Direct group and enables `NfcAdapter.enableReaderMode` when sending or tapping to connect, while `ForegroundDispatch` suppresses unwanted system NFC chooser dialogs.
   * **Bidirectional Transfer**: Once connected, both devices can send text and files back and forth within the same session without tapping again.
3. **Share Anything**
   * **Text & Links**: Type or paste from clipboard, with one-tap copy and URL detection.
   * **Any File / Media**: Multi-file SAF picker plus full-MIME system share sheet integration (`ACTION_SEND` / `ACTION_SEND_MULTIPLE` for `text/*`, `image/*`, `video/*`, `audio/*`, `application/*`, `*/*`).
   * **Installed App (APK) Extraction**: Lists user-installed apps and streams their `base.apk`; received APKs can be installed via `FileProvider` or deleted together with local storage files.
4. **High-Speed Transfer Optimization**
   * Requests `GROUP_OWNER_BAND_5GHZ` on Android 10+ when creating the Wi-Fi Direct group (automatically falling back to the default band if unsupported).
   * Uses `256KB` chunks, `512KB` socket buffers, and a `Mutex`-synchronized binary frame protocol with real-time speed & progress reporting.
5. **Modern Material 3 UI & Edge-to-Edge Support**
   * Native Material 3 components and adaptive vector icons supporting Android 8.0 through Android 15+ (`minSdk 26` / `targetSdk 35`) with full Edge-to-Edge system bar insets handling.

---

## 🛠️ Architecture

```text
[Sender ReaderMode] ──(0.2s APDU: SSID / Passphrase / IP / Port / Token)──▶ [Receiver HCE Service]
         │                                                                          │
         ▼                                                                          ▼
[Wi-Fi Direct GO (5GHz pref.)] ◀═══════(Android 10+ Direct Connect)═══════ [Wi-Fi Direct GC]
         │                                                                          │
         └────────────────────▶ [Duplex Binary-Frame Socket Stream] ◀───────────────┘
```

---

## 🚀 Build Instructions

1. Clone the repository:
   ```bash
   git clone https://github.com/yangxiaoge/nfc_share_anything.git
   ```
2. Configure `local.properties` (ignored by `.gitignore`; falls back to debug signing if omitted):
   ```properties
   sdk.dir=/path/to/Android/sdk
   # Optional release signing:
   # sign.storeFile=/path/to/release.jks
   # sign.storePassword=...
   # sign.keyAlias=...
   # sign.keyPassword=...
   ```
3. Build Release APK:
   ```bash
   ./gradlew assembleRelease
   ```

---

## ⚖️ License, Copyright & Disclaimer

* **License**: Released under the [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE) (MIT-style permissive terms for everyone except Anthropic, PBC and its affiliates).
* **AI Collaboration Notice**: UI design concepts were assisted by **ChatGPT**, and application code was developed with **Antigravity**. All source files and vector assets in this repository are open-sourced under MITNC-1.0.
* **Compliance & Usage Notice**: The APK extraction and file-sharing features are intended strictly for personal device migration, development testing, and technical learning. **Users must comply with all applicable copyright laws and third-party app licenses and must not use this tool for unauthorized software distribution.**
* **Disclaimer**: Provided "AS IS" without warranty of any kind.
