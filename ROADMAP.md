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

## Next, roughly in priority order

- **Resume**: chunk scheduling + bitmap sidecar, recover across restarts;
  also improves load balancing between range workers.
- **Foreground service + notification**: transfers survive backgrounding,
  with progress and a cancel action.
- **Encryption & identity**: TLS with self-signed certificate fingerprint
  pairing (or Noise), so a sniffing LAN peer cannot read tokens/content
  or impersonate a device.
- **Conflict policy**: skip / overwrite / keep-both for existing files,
  plus free-space pre-check before receiving.
- **Root direct-read send**: a root helper serving ranges directly,
  avoiding the staging copy for very large trees.
- **Quick share**: clipboard/text/link, transfer history, QR pairing.
- **CI**: GitHub Actions building the APK and running host tests.
