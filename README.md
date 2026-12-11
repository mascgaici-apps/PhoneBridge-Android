# PhoneBridge Android

PhoneBridge is an Android utility for foldable-phone display workflows and Android-to-Android rescue control.

## Product navigation

The app uses six consolidated top-level modules. Concrete operations and settings belong in their module's sub-pages; technical implementation details must not become separate top-level menu entries.

1. **Dual-phone control** — pair two Android devices, switch controller/target roles, stream the target display, send touch and navigation input, reconnect safely, and support rescue scenarios where the target's inner display is unusable.
2. **Inner-screen to cover-screen projection** — project the inner display to the cover display, with a dedicated no-usable-inner-panel mode that preserves the same workflow.
3. **Cover-screen touchpad** — independent touchpad with pointer movement, tap, drag, scrolling, and gesture settings.
4. **Fold-state control** — fold/unfold-aware display behavior and user-configurable modes.
5. **Display parameters** — resolution, density (DPI), refresh-rate information and supported adjustments.
6. **Permissions and diagnostics** — guided permission setup, device capability checks, connection diagnostics, and troubleshooting.

## Engineering principles

- Kotlin + AndroidX; keep UI, device capabilities, transport, and input injection separated.
- Prefer explicit capability detection and graceful fallbacks over device-model assumptions.
- Treat remote-control pairing as a security boundary: authenticated pairing, encrypted transport, replay-resistant sessions, and explicit user consent.
- Never claim that remote input or screen capture works without the required Android privileges and device-side setup. Android accessibility, MediaProjection, and shell-level input have different permission models.
- Build and test incrementally. Do not publish a release APK until CI, installation, and the critical two-device workflows have been validated.

## Current repository state

This repository was empty when initialized. The implementation is being established from a clean baseline; historical branch and pull-request references are not present in this repository.

## Planned milestones

- [ ] Establish reproducible Android Gradle build and CI.
- [ ] Implement the six-module navigation shell and capability/permission diagnostics.
- [ ] Implement secure device pairing, role switching, session lifecycle, and reconnect.
- [ ] Integrate a viable screen-capture/encoding and remote-input transport for supported Android configurations.
- [ ] Implement cover-screen projection and touchpad workflows with device capability checks.
- [ ] Add fold-state and display-parameter support where the device exposes the required APIs.
- [ ] Run automated checks and real-device validation before test APK delivery.

## Important Android platform constraints

A normal third-party Android app cannot silently capture another device's screen or inject arbitrary system-wide touch input. Screen capture generally requires a user-approved MediaProjection session on the target device. Arbitrary input injection may require ADB/shell privileges, a privileged/system app, or device-specific capabilities. The app must guide users through a feasible setup rather than imply that installing the app alone bypasses these restrictions.
