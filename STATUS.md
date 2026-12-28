# Slopper — Project Status

**Repo source of truth for phase/milestone detail:** `.planning/STATE.md` (v1.1 complete — AGP-9 toolchain).
This file tracks the current working session state on top of that.

## Current work: v0.3.1 (2026-12-28)

- versionName `0.3.1`, versionCode 9. Contains #97 (landscape), #98 (connection editor, server scan),
  #99 (double-tap Play), #100 (shuffle repeats).
- **Signing:** first build with the permanent release key (cert SHA-256 `BA:B9:12:EE…EE:1F:1E`), kept outside
  the repo in `~/slopper-release-key/`. The debug key that signed 0.3.0 is lost, so 0.3.0 users must uninstall once.
- **Release flow:** as below, but signed through `keystore.properties` instead of the debug key.

## Previous: first public GitHub Release, v0.3.0 (2026-10-25)

- **Versioning (decided):** SemVer `MAJOR.MINOR.PATCH`, tag `vX.Y.Z`; 0.x = pre-stable. versionCode +1 per APK.
  This release: versionName `0.3.0`, versionCode 8. The old `v1.0` tag is the *planning milestone*, not an app
  version. Left in place, but it sorts above v0.x tags.
- **Changelog:** `CHANGELOG.md` (Keep a Changelog style). Add a section for every release.
- **Release flow:** build `:app:assembleRelease` locally (signed with this machine's debug key), stage in
  `/home/yun/slopper-releases/vX.Y.Z/` with `SHA256SUMS.txt`, then
  `gh release create vX.Y.Z <assets> --notes-file …`. `release.yml` no longer attaches its debug-variant
  APK to releases.
- **Not done at the time:** a real release signing key (added in 0.3.1) and CI-built releases (see TODO.md).

## Previous: GitHub PR cleanup (2026-10-21)

Done — 0 open PRs. #80 merged (`1f14727`) on user's call without device testing; #68 closed (contained in #80).
#80 + #81 still need an on-device check (see TODO.md).

## Previous work: filter date/time pickers (2026-10-01)

- **Ask:** every typed date/time field in the filters gets a picker so nothing has to be typed.
- **Found:** exactly one typed surface exists — Stash criteria editor (`feature/library/.../StashCriteriaSection.kt`):
  `SceneFilterInput.Date` ("YYYY-MM-DD") and `SceneFilterInput.Timestamp` ("YYYY-MM-DD HH:MM"), incl. the
  second "To" field for Between/NotBetween. Everything else (release-date rail in FilterSheet, DetailScreen)
  is bucket-based or read-only.
- **Change:** `CriterionField` wraps each value field with a trailing calendar icon → M3 `DatePickerDialog`
  (Timestamps add a `TimePicker` step, 24h) writing `YYYY-MM-DD[ HH:MM]` — same format `SceneFilterMapper`
  sends to GraphQL. Typing still works alongside the picker.
- **Also fixed (pre-existing, committed master detekt failures blocking the module gate):**
  unused `accent` in FilterSheet.kt; `String.format` locale + `singleOrNull` in SearchOverlay.kt.

## Environment notes

- Android SDK was missing on this box; installed at `~/Android/Sdk` (cmdline-tools 12.0, platform android-36,
  build-tools 36.0.0). Run builds with `ANDROID_HOME=$HOME/Android/Sdk` (no `local.properties` committed).
- No device/emulator attached → picker verified by compile + detekt/ktlint + JVM tests, not visually.
