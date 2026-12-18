# ShareBridge roadmap

Principles: local-first, no cloud relay; Root capabilities are only ever
enabled explicitly by the local user — a LAN peer can never specify a
Root path or command.

## Done

### 0.3.0 — in-app diagnostics log

- `AppLog`: rolling 512 KB file log under `filesDir/logs` with one rotated
  backup, thread-safe append flushed per line, logcat mirror, and a crash
  handler that records the uncaught exception before the app dies.
- Secrets never reach the log: pairing codes, session tokens, passphrases,
  hotspot passwords and long hex strings are redacted before the line is
  written, with prose about wrong codes left readable.
- Settings → 运行日志: size, view, export, share, clear.
- Export produces a timestamped `.txt` with a version/device header and
  shares it through `LogFileProvider` — read-only, scoped to one cache
  directory, path traversal rejected — instead of a broad FileProvider.
- Transfer, pairing, privilege and Direct-hotspot paths are instrumented
  so a failure can be diagnosed after the fact.
- `AppLogTest` covers line format, redaction, rotation, merged read-back
  and clearing (28 checks).

### 0.2.0 — folders, sender approval, Root mode
 — folders, sender approval, Root mode

- Protocol v2: beacon carries no pairing code; sender approves the
  connecting device; 128-bit session token bound to the approved IP;
  manual-code lockout. (Not compatible with 0.1.0.)
- Folder transfer: SAF tree / local path expansion, relative paths,
  empty directories, mtimes, duplicate-name renaming; MediaStore export
  keeps sub-directory structure.
- Root mode (opt-in): send unreadable paths via `su` staging; receive
  into app staging and `su`-install into a locally preset directory.
- Robustness: SecureRandom codes, manifest validation, socket timeouts,
  portable `tools/build.sh`, host-side loopback tests.

### 0.1.0 — first release

- Android-to-Android LAN transfer, parallel range streams,
  `transferTo()` fast path, SHA-256 verification, custom save paths.

### Direct hotspot transport

- LAN / Direct transport selection (send/recv independent): sender
  hotspot via `cmd wifi` (Root/ADB, band/security selectable, automatic
  degradation) or public LocalOnlyHotspot (normal); receiver joins via
  WifiNetworkSpecifier, binds the process, auto-connects on beacon.
  Multi-interface beacon broadcast covers the hotspot subnet.

## Scene 测试 (experimental benchmark section)

- Mirrors Scene FastShare defaults for real-device A/B tests: Direct
  hotspot, 5GHz, bandwidth Auto/20/40/80/160 (hidden SoftApConfiguration
  attempt, then `cmd wifi -b 5 -f` DFS channel requests, honest fallback
  when width cannot be forced), WPA2, 4-10 char passphrase with derived
  hotspot password, 8 receiver workers on long connections, no
  compression, size + SHA-256 (streaming digest), diff-only skip,
  `.part` bitmap resume, `Downloads/ShareBridge`, foreground service +
  WakeLock + Wi-Fi low-latency lock, Scene stage copy, and a copyable
  result report (average/peak speed, 10%/50%/90% cumulative averages,
  actual link facts when readable, skipped/resumed bytes).
- One-tap app transfer inside the section: same picker and bundle as
  normal mode, carried by the Scene session; manifest `APP` lines give
  a per-app diff decision at confirm time (install / update / file-
  level data diff / same-version skip, opt-in wholesale skip), stable
  staging for diff + resume, install-then-restore inside the section
  state machine, app outcome folded into the test report.
- Follow-ups if it proves out: promote the winning defaults (Direct +
  5GHz, foreground keep-alive, connection reuse, diff/resume) into the
  normal send/receive paths; root-daemon data plane remains the large
  architectural step, deliberately last.

## Next, roughly in priority order

### P0 — transfer core

- **Resume + task queue**: chunk scheduling + bitmap sidecar, recover
  across restarts; multiple tasks queue up with pause / resume / cancel /
  retry, and failed files re-send individually. Also improves load
  balancing between range workers. (Scene 测试 section already has
  `.part` bitmap resume; normal mode + queue still pending.)
- **Foreground service + notification**: transfers survive backgrounding,
  with progress and a cancel action. (Scene 测试 section already runs
  under a foreground service with WakeLock + Wi-Fi low-latency lock;
  normal mode still pending.)
- **Conflict policy + space pre-check**: skip / overwrite / keep-both for
  existing files, and verify free space before receiving.
- **Crash recovery**: interrupted transfers resume or clean up `.part`
  state deterministically after a process kill.

### P1 — migration & sharing

- **App migration pre-check**: before migrating, mark which apps move
  cleanly and which will likely need re-login; signature and Android
  version compatibility checks; post-migration comparison report.
- **Complete phone-swap flow**: scan → inventory → pre-check → transfer
  → migration report, as one guided sequence.
- **System share-sheet integration**: ShareBridge appears in the system
  share menu from gallery / file managers.
- **Transfer history**: past transfers listed, re-send in one tap.
- **Clipboard & text transfer**: quick text/link/clipboard exchange.

### P2 — file management & multi-device

- **Remote file management**: rename / move / copy on the peer,
  duplicate-file detection, remote preview.
- **Two-way folder sync**: keep a folder pair in sync both directions
  with conflict handling.
- **Multi-device center**: connect 3-5 devices at once, distribute from
  one to many, manage all tasks in one place.
- **Network performance monitor**: band, link rate and throughput shown
  live during transfer.

### P3 — platform & polish

- **Cross-platform clients**: Windows first, then Linux/macOS, for
  phone↔computer transfer.
- **Low-battery / thermal protection**: pause or throttle transfers
  when the device is hot or nearly out of battery.
- **Accessibility** and **multi-language** UI.
- **Real-device automated tests** for the core connect/transfer paths.
