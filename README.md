# ShareBridge

An independent Android-to-Android file transfer app. Pick files on one phone, confirm on the other, watch real progress, and get a verified result — all on the local network, no cloud relay.

ShareBridge is not affiliated with, and does not speak the wire protocol of, any third-party transfer tool. It has its own control and data plane.

## What it does

- **Send / Receive roles.** Start a session, discover the peer over UDP broadcast (sender beacons plus receiver probes, so broadcast-filtering routers still work), connect over TCP. Or skip discovery entirely: the sender waiting screen shows a **QR code** (sender IPs, port, pairing code, and in Direct mode the hotspot SSID/password) and the receiver's **扫码连接** scans it and connects directly - sender approval still applies and the session token is never in the QR code.
- **Picked-files window.** The send screen's 待发送 list lives in a fixed-height window (capped at ~320dp / 42% of screen height, shrinking to content when few) that scrolls independently inside the page; rows render in batches as you scroll, so thousands of picked files neither stretch the page nor stall it, and removing one keeps the window's scroll position.
- **Folders.** Pick whole folders (SAF tree or a local/Root path): relative paths, empty directories and modification times are preserved, duplicate names are renamed (`name (2).ext`) instead of overwriting.
- **System media.** The send screen has **系统录音** and a merged **照片与视频** entry backed by MediaStore (newest first, paged 500 per kind at a time, search, multi-select with count/total size, thumbnails, durations for audio/video). Photos and videos share one list, interleaved by time (videos carry a ▶ badge + duration), with a 全部 / 照片 / 视频 filter on top; the two MediaStore collections are queried separately and merged, so paging stays exact and a denied kind is never queried. Recordings are matched from recorder directories (`Recordings/`, MIUI/HyperOS `MIUI/sound_recorder`, `Sounds/Recordings`, call-recording folders); if none match, the picker falls back to all audio and says so. Permissions: recordings ask only `READ_MEDIA_AUDIO`; the merged picker asks `READ_MEDIA_IMAGES` + `READ_MEDIA_VIDEO` together on Android 13+ (including Android 14 partial photo/video access) — if one is denied it still opens showing only the granted kind, with an on-screen notice and a 补充授权 re-request, and only a double denial lands on the explanation page (retry / system settings / plain file picker); `READ_EXTERNAL_STORAGE` before Android 13. Tapping a row toggles selection; tapping a thumbnail or the 预览 button opens a **full-screen preview** limited to the loaded list: photos decode sampled to screen size off the UI thread (EXIF rotation applied) with pinch zoom, drag pan and double-tap zoom; videos play in a `VideoView` with play/pause, a seek bar and current/total time, released on leave. Swipe or use ‹ › to move between items, and the current item can be checked/unchecked in the preview, synced back to the list. Readable files keep the sendfile path; scoped-storage items stream through their content Uri.
- **Sender approval (protocol v2).** The UDP beacon carries no pairing code. When a device connects, the sender must approve it on screen before the manifest is sent; range requests then need a per-session 128-bit token and must come from the approved device's IP. A manual 6-digit code is still available for the no-discovery case, with lockout after 5 wrong tries.
- **Parallel range transfers.** Each file is split into byte ranges served by multiple connections, so a single large file can saturate the link. Connection count is configurable (auto, or a fixed 2/4/6/8/12).
- **`transferTo()` fast path.** Data moves kernel-side (`FileChannel.transferTo`) when the platform supports it; userspace copy is used only as a fallback and is reported separately, so you can see which path actually ran.
- **SHA-256 verification.** Hashes are computed while streaming. Very large files skip the pre-transfer hash pass and are verified from the bytes actually delivered, so a 100 GB package does not stall on a full read before it starts moving.
- **Live progress.** Current file name, bytes done / total, percentage, instantaneous speed, and a segmented bar per connection.
- **Remote files after connecting （远程文件）.** Once the sender approves the device, both sides can browse each other's directories MT-manager-FTP style from the transfer/result screen - breadcrumbs, search, multi-select download (parallel ranges), upload files/folders into the peer's current directory - with no per-item confirmation, because approval already happened. A connect-only session (no picked files) is available on the send screen. Scope follows the privilege level each user picked before connecting: normal reads shared storage and writes only `Download/ShareBridge`; ADB is the shell scope minus app-internal data; Root is the whole device. Uploads never overwrite (`name (2).ext`), there is no remote delete/rename, every remote operation is logged, and Settings → 允许远程访问 (default on) can refuse inbound access entirely (outbound browsing to the peer is unaffected). The session stays up after the transfer finishes until either side ends it.
- **Explicit consent, both ways.** The sender approves the connecting device, and nothing is written to disk until the receiving side confirms the manifest.
- **Self-test.** A loopback transfer you can size yourself (fixed steps or any custom MB value) that streams synthetic data through the real TCP path and compares every byte, without filling your storage.
- **Diagnostics log.** A rolling 512 KB log (one rotated backup) under the app's private files directory, also mirrored to logcat, with a crash handler that records the uncaught exception before the app exits. Settings → 运行日志 lets you view, export, share or clear it; the export is a timestamped `.txt` with a version/device header, shared read-only through a single-directory provider. Pairing codes, session tokens, passphrases and hotspot passwords are redacted before they are written, so a log can be handed over without leaking a session.

## Privilege modes (opt-in, local only)

Sending and receiving each have an independent privilege mode - **普通 (normal) / ADB / Root** - chosen on the send screen, receive screen, or in Settings, and remembered. The ADB shell source is a separate device-level choice (Settings → ADB 来源, also in every ADB status card): **内置无线调试 (built-in wireless debugging)** or **外置 Shizuku (external Shizuku app)**, remembered across send/receive; switching closes the old source's shell pool. Privilege is never required and never remotely triggerable: only the local user can enable it, and a LAN peer cannot specify paths or commands. Privileged files are **direct-read with zero staging**: enumeration is metadata-only (`find`+`stat`), readable files keep the sendfile fast path, and unreadable ones stream from a resident privileged shell (`dd` range reads) straight into the socket - no copies in app storage, so sending a 10 GB game needs no free space on the sender. The only in-memory extra is the app-bundle `meta.json`.

| Capability | 普通 Normal | ADB | Root |
|---|---|---|---|
| Send files/folders (picker) | yes | yes | yes |
| Privileged browser + manual paths | no | shell-readable scope | whole phone |
| App transfer includes | APK (+ readable external dirs) | APK + obb + Android/data + media | + internal-data + user-de |
| Force-stop app before/after | no | yes | yes |
| Receive: install app bundle | system installer confirmation, per app | silent `pm install`, per app | silent `pm install`, per app |
| Receive: place data dirs right after install | obb/external/media placed directly **iff** "all files access" granted (internal never; unplaced bundle saved + path reported) | obb/external/media placed directly (internal kept in staging, reported) | all placed directly, with `chown`/`restorecon` |
| Preset Root receive directory | no | no | yes |

- **ADB source: built-in wireless debugging** (Android 11+), no Shizuku or computer needed: pair once with the 6-digit code from *Settings → Developer options → Wireless debugging → Pair device with pairing code* (the pairing port is auto-discovered via mDNS; split-screen helps), then one-tap reconnect whenever wireless debugging is on (connect port auto-discovered). It only ever talks to the local adbd at 127.0.0.1; the RSA identity stays in app-private storage and the pairing code is never stored. Based on [libadb-android](https://github.com/MuntashirAkon/libadb-android) 3.1.1 + spake2-android 2.2.1, vendored under `libs/` (see `libs/LICENSES.txt`; Bouncy Castle is trimmed to the 293 classes libadb references). Android < 11 has no wireless debugging and reports the built-in source unsupported.
- **ADB source: external Shizuku.** With the source switched to 外置 Shizuku， ShareBridge asks the Shizuku app for permission and spawns its resident shells through it (status card shows 未安装 / 未运行 / 未授权 / 已授权 with uid, plus 请求授权 / 打开 Shizuku / 切回内置 actions; an unready Shizuku fails with guidance, never a silent downgrade). Identity follows how Shizuku was started: uid 2000 (via ADB) is the usual shell level, while **uid 0 (Shizuku via Root) unlocks Root-level capabilities inside ADB mode** - whole-phone browser, internal-data/user-de in app transfer, `chown`/`restorecon` on restore - and the UI says so wherever it applies. Based on the official Shizuku API 13.0.0 (`dev.rikka.shizuku:api` + `:provider`, Apache-2.0), vendored under `libs/`; 13.0.0 is pinned because 13.1 removed `Shizuku.newProcess` from the client API, which the resident-shell pool needs (the Shizuku server still serves it).
- **Root mode** uses resident `su` shells. Root receive: in Settings, request Root authorization, enable "允许 Root 接收" and preset a destination directory (e.g. `/data/local/tmp/ShareBridge`) — pick it with the Root browser ("浏览选择") or type it manually; it only applies when receive mode is Root. Receives land in app staging first; after a verified transfer they are installed with `su` into the preset directory, with a clear `Root 接收 → <dir>` warning on the confirmation screen.
- **One-tap app transfer.** Pick installed apps from the custom picker (search by name/package, system apps behind a toggle, multi-select). Each app becomes a `ShareBridgeApp/<pkg>/` bundle of sources: `meta.json` (in memory), `apk/` (base + split APKs), and the data directories the send mode may include — `obb/` (`/storage/emulated/0/Android/obb/<pkg>`), `external-data/` (`/storage/emulated/0/Android/data/<pkg>`), `internal-data/` (`/data/user/0/<pkg>`), plus `user-de/` (`/data/user_de/0/<pkg>`) and `media/` (`/storage/emulated/0/Android/media/<pkg>`) when present. Cache (`cache`/`code_cache`) is excluded unless "包含缓存" is on; the internal `lib` symlink farm is never included (the installer recreates it); apps are force-stopped first when the mode allows, so databases are consistent. On the receiver the confirmation screen detects the bundle, shows which data directories it carries, and warns up front (with one-tap mode switching / all-files-access grant) when the current receive level cannot place some of them - e.g. internal data in normal/ADB mode. The install-and-place toggle is on by default. Placement is strictly per app: install this app's APK first (`pm install` / `install-multiple`, or the system installer in normal mode), immediately put its data directories into their real positions (`obb` → `Android/obb/<pkg>`, `external-data` → `Android/data/<pkg>`, `media` → `Android/media/<pkg>`, `internal-data` → `/data/user/0/<pkg>`, `user-de` → `/data/user_de/0/<pkg>`), then move to the next app; an install failure skips that app's data placement without affecting the others. Root / Shizuku-uid0 places everything (with `chown`/`restorecon`); ADB shell places the external dirs; normal mode places the external dirs with plain file IO **only when "all files access" is granted** (scoped storage may still refuse some writes - failures are verified per file and reported, never faked), and can never place internal data. Existing data is backed up first to `/storage/emulated/0/ShareBridgeBackup/<pkg>-<timestamp>/`. The final report lists, per app, which directories were placed where and which were not (with reasons); anything not placed keeps the bundle tree in staging or the save destination and its path is reported. **Risks:** restoring overwrites the same app's existing data on the receiver; some apps bind data to the device (keystore-backed encryption, device IDs) and may still require signing in again after a restore.

## Transport modes: LAN / Direct hotspot

Sending and receiving each have an independent transport mode (remembered):
**LAN** (both on the same Wi-Fi, via the router) or **Direct** (sender
creates a Wi-Fi hotspot, receiver joins it). The wire protocol, approval
and verification are identical; only the link differs. Direct is usually
much faster because the link is dedicated - no router hop, no sharing the
channel with the rest of the home network, and the sender can prefer the
5GHz band. It costs the sender its Wi-Fi connection while the hotspot is
up (turn Bluetooth off and keep the phones close for full speed), and the
receiver has no internet while joined to the hotspot.

- **Sender, Root/ADB:** hotspot via `cmd wifi start-lohs/start-softap`.
  Band (auto/2.4/5/6GHz) and security (WPA2 / WPA3-transition; 6GHz
  forces WPA3) are selectable and degrade automatically on failure
  (tethered hotspot, then WPA2, then any band), finally falling back to
  the public local-only hotspot API.
- **Custom SSID/passphrase.** Editable on the send screen's Direct config
  or in Settings → Direct 热点 - one pair of values, one set of keys
  (`direct_custom_ssid` / `direct_custom_pass`), applied by every send
  entry (normal send, connect-only remote files, AI `start_share`). Empty
  means a random `ShareBridge-XXXX` SSID and 10-char passphrase each time;
  SSID 1-32 UTF-8 bytes, passphrase 8-63 printable ASCII, validated
  inline. The waiting screen states whether the running hotspot actually
  used them: a system local-only fallback and an Android 8-9 system-named
  P2P group both ignore custom values, and say so. Channel width
  (20/40/80/160MHz) has no `cmd wifi` knob - the picker records a
  preference, the framework / driver decides the actual width from band
  and channel.
- **Sender, normal:** Wi-Fi Direct group first - on Android 10+ the
  group is named `DIRECT-SB-XXXX` and the 5GHz group-owner band is
  requested (`WifiP2pConfig.Builder.setGroupOperatingBand`); the
  system may still grant 2.4GHz, so the actual operating frequency is
  read back (`WifiP2pGroup.getFrequency()`, Android 11+) and shown,
  never assumed. A custom SSID gets the mandatory `DIRECT-` prefix
  (shown on the send screen; letters/digits/`-`/`_` only), and a custom
  passphrase is used as-is. Android 8-9 creates a system-named group
  (band system-chosen, custom credentials do not apply). If group
  creation fails (busy, unsupported, a residual group that survives one
  remove-and-retry), it falls back to the public
  `startLocalOnlyHotspot` API and says so on screen - that fallback is
  system-named, so custom credentials do not apply there either, which
  the waiting screen states explicitly. Needs
  the nearby-devices (Android 13+) or fine-location permission, Wi-Fi
  on, and (for the local-hotspot fallback) location services on.
- **Receiver (Android 10+):** enter the name/passphrase shown on the
  sender (remembered, clearable). A `DIRECT-` name is joined as a
  Wi-Fi Direct group first (`WifiP2pManager.connect`; the group owner
  is the sender), falling back to `WifiNetworkSpecifier` +
  `requestNetwork` (confirm the system join dialog; the process binds
  to that network) when the P2P join fails. Other names use the
  specifier directly (the manifest declares
  `CHANGE_NETWORK_STATE`, which `requestNetwork` /
  `bindProcessToNetwork` require on current Android; join failures are
  reported in plain language with a manual-join + LAN fallback).
  Discovery uses the sender's broadcast beacon
  plus unicast probes to the gateway/group-owner IP (broadcast is not
  always forwarded on P2P/hotspot subnets; the sender answers probes
  with the same public beacon). It then connects automatically
  (sender approval still applies); if nothing is discovered, manual
  pairing with the gateway/owner IP + code is offered. The group /
  binding is released when the transfer ends or is cancelled.
  Android < 10: join the hotspot manually, then receive in LAN mode.
- The hotspot is stopped when the share finishes, is cancelled, or the
  activity is destroyed; a residual hotspot (random
  `ShareBridge-XXXX` or the custom SSID) from a killed process is
  detected on the send screen (privileged tiers) with a one-tap close.

## Scene 测试 (experimental, Scene FastShare benchmark)

A separate home-screen section that mirrors Scene FastShare's defaults
so the two can be A/B-tested on real devices. It does not change the
normal send/receive defaults, and a Scene session is mutually exclusive
with a normal session. Pairing approval (protocol v2) and post-connection
remote file access work exactly as usual.

| Parameter | Scene value (default here) |
|---|---|
| Mode | Direct hotspot |
| Band | 5GHz (privileged: `cmd wifi -b 5`; normal: P2P requests 5GHz) |
| Bandwidth | Auto / 20 / 40 / 80 / 160MHz, pushed as far as the platform allows (below) |
| Security | WPA2 |
| Passphrase （暗号） | 4-10 chars, same on both ends; hotspot password derived/padded when under 8 chars, shown on screen |
| Concurrency | 8 receiver workers pulling, long connections reused per chunk stream |
| Data | No compression, direct write, preallocation, large buffers, no mid-transfer fsync |
| Verification | Size + SHA-256, digested while receiving, compared at the end |
| Diff | Only differences move: same name + size + SHA-256 is skipped |
| Resume | `.part` chunk bitmap; reconnect fetches only missing chunks |
| Destination | `Downloads/ShareBridge` |
| Keep-alive | Foreground service + WakeLock + Wi-Fi low-latency lock; leaving the screen keeps transferring |

One-tap app transfer lives in the section too: the same app picker
(icon/name/package/version, search, user/system toggle, multi-select,
cache off and force-stop on by default) fills the pending list with
app bundles (base + split APKs, obb, external/internal data, user-de
and media when present, gated by the send tier), and the Scene session
carries them. The sender announces each bundle in the manifest
(`APP` line: package, versionCode, label, data dirs), so the receiver
shows a per-app diff decision before accepting: not installed ->
install + restore; older -> update; same version with data ->
file-level diff only (identical files hash-skipped in a stable
staging dir, `.part` resume applies); same version without data ->
skipped wholesale; an opt-in toggle skips same-version apps entirely.
After transfer the receiver installs each app and immediately restores
its data directories and symlinks (backup first, restorecon on the
root tier; normal tier confirms in the system installer and places
external dirs with all-files access), all inside the section state
machine （校验差异 / 传输 / 安装 / 还原 / 完成）, and the report gains
app counts (installed / failed / restored / partial / skipped).

Sending reuses the normal pending-send list; receiving joins the hotspot
derived from the passphrase (SSID/password are deterministic, so both
ends only need the 暗号）. The 暗号 input sits at the top of both the
send and receive cards (synced, persisted, with a live character count
and derived hotspot preview); the receive card's SSID field is optional
and normally left empty. Stages use Scene's copy (`starting_ap`
「DFS 信道扫描中…」, verifying 「正在校验文件差异…」) with a 1-second
refresh, and the result page reports total size, elapsed time,
average/peak speed, cumulative-average speed at 10%/50%/90%, the actual
band/channel/bandwidth when readable (stated as unreadable when not),
workers, skipped/resumed bytes, and a one-tap copyable text report.

Honest limits: `cmd wifi` has no channel-width knob. Privileged tiers
first try the hidden `SoftApConfiguration` (explicit channel + width) by
reflection, then `cmd wifi -b 5 -f <DFS freq>` channel requests; when
either is refused the UI/report says the width fell back to the system
instead of pretending it was forced. The normal tier cannot pick a
channel/width at all (5GHz P2P request only). There is no root daemon:
the foreground service + locks approximate Scene's execution
environment, they do not equal it.

## AI assistant (optional, bring your own interface)

A floating ball (draggable, edge-snapping, can be turned off in Settings)
opens a compact chat window on every screen. It talks to an
**OpenAI-compatible** `/chat/completions` endpoint that you configure in
Settings → AI 助手 (Base URL, API key, model, temperature; streaming replies
- Base URL 填域名（如 `https://api.example.com`）、带 `/v1` 的地址或完整 `…/v1/chat/completions` 都可以，App 会自动拼出实际请求地址并在设置里预览；连接测试会真发一条最小对话验证回复。
when the provider supports them, connection test included). The 拉取模型
button next to the model field fetches `GET {base}/models` from your endpoint
and lets you search and tap a model instead of typing its name; manual entry
still works when a provider does not expose `/models`. The key is
encrypted with an AndroidKeyStore AES-GCM key on Android 6+ and only ever
shown masked; it is never logged.

Quick actions: find a file to send by description (the AI ranks a local
metadata index — names/types/sizes/dates/directories only, never file
contents — and you tap to add candidates to the pending list), analyze the
recent log, diagnose connection/speed problems, tidy the pending list, and
recommend LAN vs Direct. Anything local (file index, log, status summary)
is shown for confirmation before it is sent to your endpoint.

The AI can also use tools bounded by the current privilege level
(normal / ADB / Root): read-only tools (list directories, file info,
pending list, transfer status, recent log, installed apps) run directly
and are shown in the window; action tools (add/remove pending items,
switch mode/transport, start/cancel a share, run a shell command) always
wait for your tap on a confirmation card, with dangerous commands flagged
in red. Normal mode cannot read `/data/data` through the AI, and shell is
unavailable below ADB. Every tool call is logged (never the API key).
Interfaces without function-calling support fall back to a structured
text tool protocol.

Chat history is stored on-device and kept until you clear it manually
(max 400 messages / ~2 MB, oldest trimmed). When the estimated context
passes the threshold chosen in Settings (8k/16k/32k tokens, or off),
older turns are automatically summarized by your model before sending;
the local record is not deleted. Recordings can be preview-played from
the recordings picker, the pending list, and the media preview page.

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

- A JDK (`javac`/`keytool`, via `JAVA_HOME` or `PATH`) and the Android build-tools `aapt2`, `d8`, `zipalign`, `apksigner`.
- An Android platform `android.jar`. Point `SDK` at an SDK root (stock layout `platforms/android-35` + `build-tools/<ver>`, or a flat layout with `android-35/android.jar` + build-tools in `android-15/`), or override `JAR`, `FRAMEWORK`, `BT`, `AAPT2`, `ZIPALIGN` individually.

Host-side protocol tests (desktop JVM, loopback):

```sh
ANDROID_JAR=/path/to/android.jar sh tools/run-host-tests.sh
```

Output: `build/apk/ShareBridge.apk`.

The signing keystore is created on first build at `.keys/release.jks` and is **not** committed. Set `KS_PASS` / `KEY_PASS` to override the local development password.

## Layout

```
app/src/main/java/com/sharebridge/app/
  MainActivity.java     UI: home, settings, receive confirmation, transfer view
  TransferEngine.java   protocol v2: approval, token, manifest, range server/client
  FolderExpander.java   folder (File/SAF tree) expansion to relative-path sources
  PrivilegeMode.java    normal / ADB / Root modes + capability matrix
  TransportMode.java    LAN / Direct hotspot transport selection
  DirectConfig.java     Direct pure logic: credentials, cmd-wifi ladder
  DirectHotspot.java    hotspot start/stop + receiver join/bind
  PrivShell.java        privileged shell abstraction: dd frame + enumeration
  ShellPool.java        resident shell pool (exec markers, range streams)
  RootPrivShell.java    Root channels (su processes)
  AdbPrivShell.java     ADB channels (built-in wireless debugging streams)
  AdbShellManager.java  wireless ADB pairing/connect/mDNS (libadb-android)
  AdbCertGen.java       self-signed cert for the ADB identity (hand DER)
  RootShell.java        opt-in su probe/quote for Root mode
  RootBrowser.java      privileged directory listing for the browser
  AppBundle.java        app enumeration (zero staging) + install-then-restore
  LineChannel.java      length-prefixed UTF-8 line framing over a socket
  SelfTest.java         loopback transfer + byte-for-byte comparison
  Storage.java          save-path resolution, MediaStore export, permission checks
  MediaLibrary.java     media-picker pure logic: permissions, merge order, preview nav
  ZoomImageView.java    preview photo surface: pinch/drag/double-tap zoom, swipe
  AiAssistant.java      floating-ball AI chat window, tools, history
  AiTools.java          AI tool definitions, permission gates, text fallback
  AiHistory.java        chat history persistence + context compression
  AudioPreview.java     singleton recording preview player
  AiClient.java         OpenAI-compatible client (streaming, pure-logic parsing)
  AiKeyStore.java       AI settings; API key in AndroidKeyStore AES-GCM
  Source.java           file picking
  Fmt.java              byte/speed formatting and network address discovery
  Theme.java, Ui.java, ChoiceRow.java, DialView.java, SegmentBar.java
tools/build.sh          one-shot offline APK build
```

## Limits worth stating

- Transfer speed has only been measured on a local **loopback** self-test. Those numbers say nothing about Wi-Fi throughput between two phones.
- The app is Android-only on both ends. There is no desktop or iOS counterpart, and no compatibility layer for Scene or any other tool's private protocol.
- Interrupted sessions are not resumable across app restarts.
- **Transport is plaintext TCP.** Approval + token stop casual LAN peers from pulling files, but anyone who can sniff the network can read the token and the file contents. Encryption (TLS with fingerprint pairing) is on the roadmap; until then, treat the LAN as trusted.
- Protocol v2 is **not compatible with v1** (0.1.0): both devices need 0.2.0+. See [docs/protocol.md](docs/protocol.md) and [ROADMAP.md](ROADMAP.md).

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