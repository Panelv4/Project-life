# HandTrace v0.4.0 — two-device stereo hand motion capture and virtual interaction

HandTrace turns two ordinary Android devices into a stereo hand-capture rig. A tablet (MASTER) hosts
a WebSocket server, runs its own camera, receives hand landmarks from a phone (SECONDARY), pairs the
two observations on a common timeline, triangulates 3D positions from a real stereo calibration, and
records, visualises and exports the result.

On top of that measurement system it now runs a **virtual interaction environment**: the reconstructed
fingertips are placed in a metric scene, collide with virtual objects, drive a press/release state machine
and play a virtual piano — all from real stereo measurements, never from a simulated hand.

The guiding rule: **only report what two calibrated cameras actually saw.** No fabricated 3D points,
no monocular depth passed off as metric, no "arrival time" pretending to be a capture timestamp, no
simulated measurements presented as results, and no interaction that did not come from a measured
fingertip.

## What it does

* CameraX capture on both devices with camera timestamps and orientation handling.
* MediaPipe Hand Landmarker on each device (21 landmarks, per-landmark confidence, handedness).
* Versioned WebSocket protocol with sequence numbers, validation, reconnection and diagnostics.
* Clock-offset estimation by repeated four-timestamp exchanges; corrected common timeline; per-frame
  separation and uncertainty bound; pairs beyond the separation threshold are rejected.
* Checkerboard intrinsic calibration per camera + stereo extrinsics with reprojection errors,
  projection matrices, rectification, quality grades, persistence and configuration-change warnings.
* Triangulation from calibrated projection matrices with per-landmark validity states
  (`VALID`, `LOW_CONFIDENCE`, `OCCLUDED`, `TEMPORARILY_MISSING`, `INVALID_GEOMETRY`,
  `TEMPORALLY_MISMATCHED`) and per-point reprojection residuals.
* Joint angles (from reconstructed 3D points), angular velocity, velocities, fingertip trajectories,
  wrist orientation, hand span; One Euro / exponential / Kalman filtering that never overwrites raw
  data.
* Live OpenGL ES 3D view (raw or filtered), orbit/zoom, axes, per-landmark validity.
* Session record/pause/resume/stop with naming and description, replay, export to JSON + CSV.
* Performance instrumentation and a validation mode with experiments A–G computed from real
  recordings.
* **Virtual interaction environment (v0.4.0)**: metric scene (position/orientation/scale, analytic
  collision), per-fingertip press engine with hysteresis, dwell times and tracking-loss handling, an
* **Single-device mode (v0.4.0)**: the same environment runs on one tablet — no second phone, no
  network, no calibration — with depth estimated from a palm-size prior and every coordinate labelled
  `MONOCULAR` so it can never be read as a measurement.
  8-key virtual piano with polyphonic audio, grab/move/rotate/resize of solid objects, and a Scene tab
  that shows the hand, the scene, the live key state, tracking confidence and measured latencies.
* Full Compose UI usable on phone and tablet.

The scene geometry is drawn — synthetically, from the shipped coordinates, not from a device — in
[docs/assets/scene-preview.svg](docs/assets/scene-preview.svg).

See [docs/INTERACTION.md](docs/INTERACTION.md) for the interaction layer and
[docs/RELEASE_NOTES_v0.4.0.md](docs/RELEASE_NOTES_v0.4.0.md) for what this milestone added.

## Repository layout

```
core/    pure Kotlin/JVM: math, geometry, calibration models, sync, pairing, triangulation,
         filtering, kinematics, protocol, datasets, validation, synthetic ground truth
app/     Android: CameraX, MediaPipe, OpenCV calibration, WebSocket transport, Room, Compose UI,
         OpenGL ES renderer, controllers for MASTER / SECONDARY roles
docs/    coordinate systems, calibration, protocol, dataset format, validation, device setup,
         known limitations, architecture, performance
```

## Build

```bash
gradle :core:test          # unit tests (pure JVM)
gradle :app:assembleDebug  # debug APK
gradle :app:assembleRelease
```

Requirements: JDK 17, Android SDK 35 (compileSdk/targetSdk 35, minSdk 26). CI
(`.github/workflows/android-build.yml`) runs the tests, builds both APKs, verifies that
`app/build/outputs/apk/debug/app-debug.apk` is non-empty, and uploads it as `HandTrace-debug.apk`.

Bundled assets: `app/src/main/assets/hand_landmarker.task` (MediaPipe hand landmarker, 7.8 MB,
sha256 `fbc2a30080c3c557093b5ddfc334698132eb341044ccee322ccf8bcf3607cde1`).

## Using it

1. Install the APK on both devices.
2. MASTER (tablet): Home → MASTER mode → Calibrate: set the board, capture views, solve intrinsics,
   solve stereo. Check the grade, baseline and expected depth uncertainty.
3. SECONDARY (phone): Home → SECONDARY mode → Discover or type the tablet IP → Connect. Wait for the
   clock-sync bound to settle.
4. MASTER → Track/3D to see live measurements; Record to capture a session; Sessions to replay and
   export; Validation to run experiments on what you recorded.

Details: [docs/DEVICE_SETUP.md](docs/DEVICE_SETUP.md).

## Documents

| Document | Contents |
| --- | --- |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | module boundaries, data flow, threading, design rationale |
| [docs/LIFECYCLE.md](docs/LIFECYCLE.md) | pipeline state machine, resource ownership, stall detection, recovery |
| [docs/COORDINATE_SYSTEMS.md](docs/COORDINATE_SYSTEMS.md) | image / camera / stereo world / hand frames, units, time |
| [docs/CALIBRATION.md](docs/CALIBRATION.md) | board, collection, solve, quality gates, invalidation |
| [docs/PROTOCOL.md](docs/PROTOCOL.md) | packet schema, clock sync, reconnection, failure handling |
| [docs/DATASET_FORMAT.md](docs/DATASET_FORMAT.md) | JSON/CSV schema v1, field meanings |
| [docs/JOINT_ANGLES.md](docs/JOINT_ANGLES.md) | angle conventions, what they are not, derived quantities |
| [docs/VALIDATION.md](docs/VALIDATION.md) | experiments A–G and how to produce usable data |
| [docs/PERFORMANCE.md](docs/PERFORMANCE.md) | what is measured, where it is shown, how to read it |
| [docs/KNOWN_LIMITATIONS.md](docs/KNOWN_LIMITATIONS.md) | physics limits, implementation choices, unverified areas |
| [FINAL_REPORT.md](FINAL_REPORT.md) | engineering report with verification categories A–D |

## Honest status

This build was developed and verified automatically (unit tests + CI build) and partially on an
emulator. **No physical two-device measurement was performed** — no second device, camera pair or
printed checkerboard was available in the build environment. See
[FINAL_REPORT.md](FINAL_REPORT.md) for exactly which claims are verified, which are not, and why.

## Licence / provenance

Application code written for this project. MediaPipe Tasks (`com.google.mediapipe:tasks-vision`) and
the hand landmarker model, OpenCV (`org.opencv:opencv`), Java-WebSocket, CameraX, Room and Jetpack
Compose are used under their respective licences.
