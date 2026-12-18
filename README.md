# Bridge

Fast phone-to-phone file transfer for Android. No account, no
cloud, no cables: one phone shows a QR code, the other scans it,
and files move directly between the devices.

## How it works

- **Transports:** Wi-Fi Direct (5 GHz when both phones support
  it), a local-only hotspot hosted by the sender, or the same
  Wi-Fi network as a fallback. A Bluetooth handshake can swap
  addresses when QR scanning is awkward.
- **Sliding window:** up to 3 files download at once (a big file
  over 16 MiB runs with at most one small file beside it), plus
  2 extra slots for files that hit 100% and are checksumming, so
  the next file starts the moment the previous one lands.
- **Verified:** every file carries an xxHash64 checksum in the
  manifest. Downloads stream to a part file, hash as they go,
  and only move into place on a match. Files the receiver
  already has are recognised by size and hash and skipped.
- **Resumable:** acks are per file, so a dropped connection
  pairs again and continues from what actually landed.
- **Windows companion:** the same protocol speaks to the Bridge
  for Windows app, so phone-to-PC and PC-to-phone work too.

## Building

JDK 17 and Gradle 8.7:

```
gradle testReleaseUnitTest assembleRelease
```

Release signing reads credentials from the environment
(`BRIDGE_KEYSTORE_PASSWORD`, `BRIDGE_KEY_ALIAS`,
`BRIDGE_KEY_PASSWORD`) or a gitignored `keystore.properties`,
with the keystore itself at `release.keystore` in the project
root. Without a keystore the release build falls back to debug
signing, which installs fresh but cannot update a properly
signed install. Signing material is never committed.

GitHub Actions builds are manual only (Actions tab, "Build
release APK") and publish the APK as a release tagged with the
app version. Set the `BRIDGE_KEYSTORE_BASE64` secret (base64 of
the keystore) plus the three password secrets for properly
signed CI releases.

## License

MIT, see [LICENSE](LICENSE).
