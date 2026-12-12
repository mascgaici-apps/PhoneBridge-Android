# PhoneBridge Android

PhoneBridge is a deliberately simple Android companion for foldable-phone workflows and Android-to-Android rescue control.

## Fixed-folded Z Flip display-state path

For a Z Flip with its inner panel removed, the fixed-folded profile can ask Samsung's
device-state service for the supported concurrent state (prefer
`CONCURRENT_INNER_DEFAULT`, with a name-based fallback). The state identifier is read
from `cmd device_state print-states` at runtime; no model-specific numeric ID is assumed.
PhoneBridge then starts its existing main-display mirror on the Flex Window. A shell-side
keep-alive checks the wake/unlock state and reapplies the concurrent state after Samsung
cancels it on screen-off; it avoids fighting the Samsung camera's own cover preview. When the
state is restored it reopens the cover mirror host. The cover mirror UI includes a recovery
action that stops keep-alive and clears both runtime and base-state overrides.
A device restart also clears these volatile overrides.

This is an experimental vendor/system path, not a guarantee that every One UI build exposes
the same state or permits the hidden SurfaceControl mirror API. The app reports the system's
response and does not claim success unless the requested state is confirmed by
`cmd device_state print-state`. This approach was informed by the MIT-licensed
[flip-ctl project](https://github.com/RakinRkz/flip-ctl), which documents the Z Flip 5
device-state mechanism; PhoneBridge uses its own Java implementation.

## Product navigation: exactly three top-level features

The home screen must show only these three entries. All related controls, permissions, diagnostics, and advanced settings belong inside the appropriate feature. Do not add more top-level menu items.

### 1. Dual-phone control / shared screen

Connect two Android phones so one can view and control the other.

Subsections:
- Device discovery, pairing, and controller/target role selection.
- Target screen sharing and remote touch/navigation.
- Broken-inner-screen rescue workflow.
- Secure session, permissions, reconnect, and connection diagnostics.

### 2. Inner/cover display projection and touch

Keep all inner-to-cover display and cover-screen input workflows together.

Subsections:
- Project the inner display to the cover display.
- Cover-display operation when the inner panel is unusable or absent.
- Direct cover-screen touch operation and calibration.
- Use the cover display as a touchpad to control the inner-screen workflow.
- Tap, drag, scroll, gestures, and sensitivity.

### 3. Screen operating mode

This feature is the single home for fold-state and screen-mode selection.

Subsections:
- Dual-screen mode.
- Inner-screen-only mode.
- Cover-screen-only mode.
- Manual and fold-state-aware automatic switching.
- Display parameters such as resolution, density, and refresh-rate information.
- An explicit fixed-folded / inner-panel-removed device profile for a Galaxy Z Flip5 that has been physically modified and glued shut; this profile must not depend on hinge movement or an available inner panel.

## Navigation principles

- Exactly three main-screen entries; do not create separate main entries for touchpad, projection, fold state, permissions, or diagnostics.
- Use concise sub-pages within the relevant feature; avoid deep navigation and redundant screens.
- Prefer a clear, usable workflow over a large list of nonfunctional switches.
- Clearly label capabilities that are device-dependent or still under development.

## Engineering principles

- Kotlin + AndroidX; separate UI, device capabilities, transport, screen capture, and input handling.
- Detect actual device capabilities; do not assume all foldables expose the same APIs.
- Secure phone pairing with authentication, encrypted transport, replay-resistant sessions, and explicit user consent.
- A normal third-party app cannot silently capture a screen or inject arbitrary system-wide touch input. Screen capture generally requires user-approved MediaProjection on the target device. Arbitrary input injection may require ADB/shell privileges, a privileged/system app, or device-specific capabilities.
- Do not claim a workflow is supported until the required Android permissions and device-side setup are implemented and tested.

## Current implementation status

The current branch contains the Android project baseline, exactly three feature entries, in-module capability/diagnostic screens, local-network PhoneBridge service discovery (NSD), authenticated P-256 pairing, an AES-256-GCM transport, a Samsung Flex Window App Widget entry point, a guided cover-screen setup page, and a persistent fixed-folded/no-inner-panel profile. Screen sharing uses a user-approved MediaProjection foreground service, H.264 encoding, chunked encrypted frame transport, and a remote viewer; remote input uses the explicitly enabled Accessibility service. The device profile does not itself unlock Samsung cover-screen routing. Dual-phone pairing now includes a 256-bit random pairing secret (five-minute validity, five-attempt limit, one successful pairing), ephemeral P-256 ECDH, HMAC transcript authentication, and an AES-256-GCM framed socket channel with strict sequence checks. The client UI supports manual IP, port, and pairing-secret entry. Discovery banner probes are bounded to a small worker pool and queue, and their workers are shut down when scanning stops. The encrypted channel carries H.264 configuration/frame packets, heartbeat messages, and remote gesture/global-action commands. Remote control remains dependent on the user enabling the Accessibility service on the controlled phone. A first Z Flip-specific cover mirror path now uses a Shizuku shell UserService to mirror logical display 0 into a SurfaceView on a detected secondary near-square/Flex display, preferring display names that identify a cover panel and retaining display 1 as a device-specific fallback. It maps cover taps, swipes, and long presses back to display-0 coordinates; the dual-phone viewer now sends bounded two-to-five-pointer sampled gesture paths (up to 32 points per pointer) through Accessibility GestureDescription, preserving basic curved paths instead of only start/end straight lines. This remains a replayed gesture approximation rather than continuous low-latency pointer streaming. The viewer also has an explicit text-send control; the target Accessibility service writes only to the currently focused, editable, enabled, non-password field, with strict character/byte limits. It does not read the target clipboard, and fields that reject ACTION_SET_TEXT may not accept remote text. A separate explicit button can send the controller phone's plain-text clipboard to the target clipboard (one way only); it reads clipboard text only from the foreground viewer after the user taps the button, and does not implement automatic or bidirectional clipboard monitoring. This depends on Samsung display IDs and hidden system interfaces, requires Shizuku to be running and approved, and is not yet verified on a physically removed inner panel. An initial secondary-display DeX-style launcher shell now lists launchable apps and can request that compatible apps open on a detected external display. This is not native Samsung DeX, and freeform/windowed behavior remains controlled by One UI / Android; automatic orientation-specific desktop behavior and full system display routing remain separate work. The Shizuku UserService now has a versioned destroy hook so service replacement can release mirror surfaces and stop its keep-alive worker cleanly. Both the mirror host and screen-mode controller use the same UserService version and tag.

A dedicated screen-mode controller now requests the One UI states exposed by the device for dual, inner-only, and cover-only operation; the automatic option clears PhoneBridge overrides and returns fold-state control to One UI. The inner-only action is disabled when the fixed-folded / inner-panel-removed profile is enabled. The cover touch mapper now shares a pure, unit-tested aspect-fit transform and clamps swipe endpoints to the mirrored image bounds. The current cover touch path uses absolute coordinate mapping for taps, swipes, and long presses; it is not a relative mouse-pointer implementation.

The inner-to-cover projection entry now offers two explicit choices: mirror the native logical-display-0 system image, or launch the PhoneBridge DeX-style desktop Activity directly on a detected Flex Window display. The desktop uses the cover display's own dimensions and density rather than stretching the inner-screen aspect ratio. Cover-display detection prefers explicit Flex/cover names and otherwise accepts only a smaller compact secondary display while excluding obvious HDMI/USB/wireless outputs. This Activity-on-cover path is still subject to Samsung's secondary-display launch policy; it does not guarantee that every third-party app can open or run as a full desktop window on the cover panel.

## Milestones

- [x] Establish Android Gradle project structure and CI workflow.
- [x] Define three top-level modules and consolidate related submenus.
- [x] Add the first local-network service-discovery layer for dual-phone workflows.
- [x] Implement explicit high-entropy pairing with ephemeral ECDH and transcript authentication.
- [x] Add an AES-256-GCM framed socket channel with ordered, replay-resistant message sequencing.
- [x] Connect the encrypted session to screen-video streaming and remote-input commands (device-side permission and end-to-end validation remain pending).
- [x] Add the user-approved MediaProjection foreground capture session and frame-drain pipeline.
- [x] Encode captured frames, split access units into bounded chunks, and stream them to the paired phone (real-device quality and reconnect validation remain pending).
- [ ] Complete and validate inner-to-cover projection and cover-screen/touchpad interaction on a physically inner-panel-removed Z Flip5.
- [x] Add an initial Shizuku-authorized SurfaceControl mirror host, aspect-fit rendering, secondary cover-display selection, and mapped tap/swipe/long-press, initial bounded multi-touch gesture dispatch, and navigation-key forwarding (device validation still pending).
- [x] Add manual dual/inner/cover mode requests when One UI exposes matching states, plus a reset that returns folding control to One UI. App-managed hinge automation remains device-dependent and is not claimed.
- [x] Add initial read-only device diagnostics and the MediaProjection consent entry point inside the relevant modules.
- [x] Add a Samsung Flex Window widget shortcut for the Galaxy Z Flip5 cover screen.
- [x] Add explicit one-way plain-text clipboard transfer with Android clipboard-policy compliance (no automatic or bidirectional clipboard monitoring).
- [ ] Complete guided permission recovery, secure pairing, and end-to-end diagnostics.
- [ ] Validate supported workflows on real devices and deliver a test APK only after a successful build.


## Latest peer-connection hardening

- The host now processes incoming pairing handshakes through a bounded executor (two active workers and an eight-socket queue); excess LAN connection attempts are rejected instead of spawning an unbounded thread per socket. Accepted sockets are closed during host shutdown.
- The client now uses a connection-generation guard so a late handshake cannot replace a session after the user has disconnected or a newer attempt has taken ownership. A closed active session clears the matching client references without disturbing a replacement session.
- Disconnect now closes an in-flight handshake socket as well as the active session, so cancellation does not wait for the pairing socket timeout.
- Commits: `6e7054e` (bounded host handshakes and reconnect race guard), `317bdb9` (cancel pending client handshakes).
- Reconnection remains constrained by the host's five-minute pairing-code lifetime and five actual pairing-attempt limit; LAN discovery probes do not consume those attempts.
