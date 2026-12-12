# ShareBridge

An independent Android-to-Android file transfer app. Pick files on one phone, confirm on the other, watch real progress, and get a verified result — all on the local network, no cloud relay.

ShareBridge is not affiliated with, and does not speak the wire protocol of, any third-party transfer tool. It has its own control and data plane.

## What it does

- **Send / Receive roles.** Start a session, discover the peer over UDP broadcast, connect over TCP.
- **Parallel range transfers.** Each file is split into byte ranges served by multiple connections, so a single large file can saturate the link. Connection count is configurable (auto, or a fixed 2/4/6/8/12).
- **`transferTo()` fast path.** Data moves kernel-side (`FileChannel.transferTo`) when the platform supports it; userspace copy is used only as a fallback and is reported separately, so you can see which path actually ran.
- **SHA-256 verification.** Hashes are computed while streaming. Very large files skip the pre-transfer hash pass and are verified from the bytes actually delivered, so a 100 GB package does not stall on a full read before it starts moving.
- **Live progress.** Current file name, bytes done / total, percentage, instantaneous speed, and a segmented bar per connection.
- **Explicit consent.** Nothing is written to disk until the receiving side confirms the session.
- **Self-test.** A loopback transfer you can size yourself (fixed steps or any custom MB value) that streams synthetic data through the real TCP path and compares every byte, without filling your storage.

## Where received files go

Resolution order, highest first:

1. A directory chosen **for this transfer only** on the confirmation screen.
2. A **global custom directory** set in Settings.
3. The default: `Download/ShareBridge`.

On Android 11+ the app asks for "All files access" so it can write to a user-chosen folder directly. Without that permission it still works: files are staged in the app-specific external directory and then exported through `MediaStore` to the requested destination.

## Build

The build is deliberately small and offline — `javac` + `aapt2` + `d8` + `zipalign` + `apksigner`, no Gradle, no network fetch.

```sh
sh tools/build.sh
```

Requirements:

- A JDK (`javac`) and the Android build-tools `aapt2`, `d8`, `zipalign`, `apksigner`.
- Platform `android.jar` files, pointed to by `SDK`. `tools/build.sh` defaults to `/data/work/sdkdl` and expects Android 11 and Android 35 platform jars there; adjust `SDK`, `FRAMEWORK`, `JAR`, and `BT` for your own SDK layout.

Output: `build/apk/ShareBridge.apk`.

The signing keystore is created on first build at `.keys/release.jks` and is **not** committed. Set `KS_PASS` / `KEY_PASS` to override the local development password.

## Layout

```
app/src/main/java/com/sharebridge/app/
  MainActivity.java     UI: home, settings, receive confirmation, transfer view
  TransferEngine.java   control channel, range server/client, progress accounting
  LineChannel.java      length-prefixed UTF-8 line framing over a socket
  SelfTest.java         loopback transfer + byte-for-byte comparison
  Storage.java          save-path resolution, MediaStore export, permission checks
  Source.java           file picking
  Fmt.java              byte/speed formatting and network address discovery
  Theme.java, Ui.java, ChoiceRow.java, DialView.java, SegmentBar.java
tools/build.sh          one-shot offline APK build
```

## Limits worth stating

- Transfer speed has only been measured on a local **loopback** self-test. Those numbers say nothing about Wi-Fi throughput between two phones.
- The app is Android-only on both ends. There is no desktop or iOS counterpart, and no compatibility layer for Scene or any other tool's private protocol.
- Interrupted sessions are not resumable across app restarts.

## License

ShareBridge is free software: you can redistribute it and/or modify it under
the terms of the **GNU General Public License, version 3 or later** (GPL-3.0-or-later),
as published by the Free Software Foundation.

This program is distributed in the hope that it will be useful, but **without
any warranty**; without even the implied warranty of merchantability or fitness
for a particular purpose. See the [GNU General Public License](LICENSE) for
more details.

Because ShareBridge links against Android platform classes, it is distributed
under GPL-3.0 with the usual Android app conventions. If you ship a modified
version, you must make the corresponding source available under the same terms.