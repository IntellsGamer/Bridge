<div align="center">

<img src="assets/bridge-logo.png" alt="Bridge logo" width="180">

# Bridge

### Fast phone-to-phone file transfer for Android — no account, no cloud, no cables.

**One phone shows a QR code, the other scans it, files move directly.**

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Version](https://img.shields.io/badge/version-2.5.6-orange.svg)](https://github.com/IntellsGamer/Bridge/releases/latest)
[![Latest release](https://img.shields.io/github/v/release/IntellsGamer/Bridge?color=orange)](https://github.com/IntellsGamer/Bridge/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/IntellsGamer/Bridge/total?color=brightgreen)](https://github.com/IntellsGamer/Bridge/releases)
[![CI](https://github.com/IntellsGamer/Bridge/actions/workflows/build.yml/badge.svg)](https://github.com/IntellsGamer/Bridge/actions/workflows/build.yml)
[![Platform](https://img.shields.io/badge/platform-Android-3DDC84.svg)](#download)
[![Built with Kotlin](https://img.shields.io/badge/built%20with-Kotlin-7F52FF.svg)](https://kotlinlang.org/)
[![Stars](https://img.shields.io/github/stars/IntellsGamer/Bridge?style=social)](https://github.com/IntellsGamer/Bridge/stargazers)
[![Forks](https://img.shields.io/github/forks/IntellsGamer/Bridge?style=social)](https://github.com/IntellsGamer/Bridge/forks)
[![Last commit](https://img.shields.io/github/last-commit/IntellsGamer/Bridge)](https://github.com/IntellsGamer/Bridge/commits)
[![Repo size](https://img.shields.io/github/repo-size/IntellsGamer/Bridge)](https://github.com/IntellsGamer/Bridge)
[![Issues](https://img.shields.io/github/issues/IntellsGamer/Bridge)](https://github.com/IntellsGamer/Bridge/issues)
[![Free forever](https://img.shields.io/badge/free-forever-brightgreen.svg)](#download)
[![No account](https://img.shields.io/badge/account-none%2C%20ever-success.svg)](#download)

[Download](#download) · [Features](#features) · [How it works](#how-it-works) · [Security](#security) · [Building](#building) · [License](#license)

</div>

---

Bridge moves files **directly between devices** over a connection the
phones make themselves. Nothing goes through a server, nothing needs
an account, and there is no size limit beyond the storage on the
receiving phone. Pick files, folders, or whole apps, show the QR
code, scan it on the other phone, done.

It speaks to a **Windows companion** too, so phone-to-PC and
PC-to-phone transfers work with the same QR flow.

## Download

<div align="center">

| | |
|---|---|
| **Android (ARM)** | [bridge-2.5.6.apk](https://github.com/IntellsGamer/Bridge/releases/download/v2.5.6/bridge-2.5.6.apk) |
| **Android (x86_64)** | [bridge-2.5.6-x86_64.apk](https://github.com/IntellsGamer/Bridge/releases/download/v2.5.6/bridge-2.5.6-x86_64.apk) |
| **All releases** | [github.com/IntellsGamer/Bridge/releases](https://github.com/IntellsGamer/Bridge/releases) |

</div>

The ARM build covers virtually every Android phone. The x86_64 build
is for x86 Android devices and desktop Android systems. Android 8.0
(API 26) or newer.

## Features

- **Direct transports** — Wi-Fi Direct (5 GHz when both phones
  support it), a local-only hotspot hosted by the sender, or the
  same Wi-Fi network as a fallback. Auto mode picks the fastest
  transport for the phone; Hotspot and Wi-Fi Direct can be pinned.
- **QR pairing** — the QR code carries everything the receiver
  needs to connect, including the session key. A Bluetooth
  handshake can swap addresses when QR scanning is awkward, with an
  explicit Allow/Deny prompt showing the other device first.
- **Sliding window** — up to 3 files download at once (a big file
  over 16 MiB runs with at most one small file beside it), plus 2
  extra slots for files that hit 100% and are checksumming, so the
  next file starts the moment the previous one lands.
- **Verified** — every file carries an xxHash64 checksum in the
  manifest. Downloads stream to a part file, hash as they go, and
  only move into place on a match. Files the receiver already has
  are recognised by size and hash and skipped.
- **Resumable** — acks are per file and partial files keep their
  offset, so a dropped connection pairs again and continues from
  what actually landed, even mid-file.
- **Folders and apps** — whole folder trees keep their structure,
  including nested and non-Latin names. Installed apps can be sent
  as APKs, splits included.
- **Share-sheet intake** — share files to Bridge from any app; they
  are scanned with progress and queued for sending automatically.
- **Storage aware** — the receiver checks free space before and
  during a transfer, keeps a configurable headroom, and can pause
  and resume.
- **Material 3** — native Compose UI, light and dark, splash
  screen, live speed and ETA, per-file progress cards.

## How it works

1. The sender picks files and taps **Show QR to send**. Bridge
   starts a direct connection (hotspot or Wi-Fi Direct) and shows a
   QR code describing it.
2. The receiver scans the QR code, joins the direct connection, and
   pulls the manifest.
3. Files download through the sliding window, each verified by
   checksum before it lands in place.
4. If the connection drops, pair again with a fresh QR scan and the
   transfer resumes where it left off.

## Security

- The QR code (or Bluetooth handshake) carries a random 32-byte
  session key that never travels over the network.
- Every request is authenticated with HMAC-SHA256 over the path,
  query, nonce, and timestamp, with a 120-second window and a
  replay cache. The token never appears in a URL.
- The manifest and file contents are encrypted with AES-GCM, with
  HKDF-derived subkeys and additional data binding each frame to
  its session, file, offset, and direction.
- Received filenames are sanitised and path traversal is rejected
  at every step of the folder walk.
- Nothing is uploaded anywhere. There is no server, no account,
  and no analytics.

## Building

JDK 17 and Gradle 8.7:

```
gradle testReleaseUnitTest assembleRelease
```

Release signing reads credentials from the environment
(`BRIDGE_KEYSTORE_PASSWORD`, `BRIDGE_KEY_ALIAS`,
`BRIDGE_KEY_PASSWORD`) or a gitignored `keystore.properties`, with
the keystore itself at `release.keystore` in the project root.
Without a keystore the release build falls back to debug signing,
which installs fresh but cannot update a properly signed install.
Signing material is never committed.

GitHub Actions builds are manual only (Actions tab, "Build release
APK") and publish both APKs as a release tagged with the app
version. Set the `BRIDGE_KEYSTORE_BASE64` secret (base64 of the
keystore) plus the three password secrets for properly signed CI
releases.

## License

MIT, see [LICENSE](LICENSE).

Version 2.5.6.
