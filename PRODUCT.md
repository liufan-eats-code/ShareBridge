# Product

<!-- impeccable:product-schema 1 -->

## Platform
android

## Stack
Java 8, native Android `View` hierarchy (no Compose, no Gradle); offline build via `javac` + `aapt2` + `d8` + `zipalign` + `apksigner`.

## Users
A person moving selected files between two Android devices, often during device setup or when sharing large files locally.

## Product Purpose
Build an independent Android app that makes the already familiar fast local-transfer flow easier to discover and operate: select files or folders, start a session, approve the connecting device, confirm the receiving device, see reliable progress, and verify completion. Optional Root mode (locally enabled only) can send unreadable paths and install received files into a preset directory.

## Positioning
The product is an easier-to-open, more approachable front end for a high-speed local transfer experience. Its first implementation must remain independent of Scene's private daemon/control protocol unless lawful, technically feasible integration is later established. Approximately 100 MB/s is an aspirational best-case target only; not a verified result or universal promise.

## Operating Context
Two nearby Android devices. Transfer may occur over an existing Wi-Fi LAN or an offline direct connection. Users choose files/folders through Android's system picker (or type a local path in Root mode), the sender explicitly approves the connecting device, and the receiver explicitly confirms incoming transfers.

## Capabilities and Constraints
First milestone: Android-to-Android file transfer with sender/receiver roles, peer/session confirmation, progress, cancellation, and integrity verification. App data should not require cloud storage. Scene's installed APK contains a UI and a private ARM64 `scene-daemon` binary; static analysis verified the UI-to-daemon control calls but did not recover daemon source, file-transfer wire protocol, data-plane encryption, or public API. Do not copy obfuscated/recompiled third-party code or bind an independent app to private Scene RPC without a separate authorization/compatibility assessment. Open-source references are advisory only and must be verified against their source and license. Remain within Android permission, storage, background-execution, and hotspot APIs.

## Evidence on Hand
- Scene static-analysis review, decompiled output, and third-party binaries are kept in a **local-only** `references/` folder that is excluded from this repository (redistribution rights were never established). Public clone has no access to them.
- No true transfer-rate measurements between two devices. No verified interop result with Scene.

## Product Principles
- Make the fast path obvious: Send, Receive, and current session state.
- Do not ask users to configure networking unless the system requires it.
- Confirm who and what will be received before writing files.
- Report measured transfer and verification status honestly.
- Keep private-network transfer local; no cloud relay in the first milestone.

## Accessibility & Inclusion
Use native Android interaction patterns, touch targets at least 48 dp, scalable text, screen-reader labels, and clear non-color-only transfer/error states.