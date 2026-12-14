# HandTrace v0.1 — final engineering report

Scope: a two-device Android stereo hand motion-capture system (MASTER tablet + SECONDARY phone over
local Wi-Fi), delivered as buildable software in this repository, with documentation, tests and a CI
pipeline that produces an installable APK.

This report separates **what was verified automatically**, **what was verified on an emulator**,
**what was verified on physical hardware**, and **what was implemented but not verified**, and it
states plainly where verification was impossible in this environment.

---

## 0. Where the software stands

| Item | Value |
| --- | --- |
| Modules | `:core` (pure Kotlin/JVM engine), `:app` (Android application) |
| Kotlin / AGP / Gradle | 2.0.21 / 8.7.3 / 8.11.1, JDK 17 |
| SDK | compileSdk 35, targetSdk 35, minSdk 26 |
| Automated tests | 130 (126 in `:core`, 4 in `:app`), all passing |
| CI workflow | `.github/workflows/android-build.yml` |
| Latest green run | GitHub Actions run `49235274633` (commit `7a12d9c`) |
| Build outputs | `app/build/outputs/apk/debug/app-debug.apk` (uploaded as `HandTrace-debug.apk`), release APK built with the debug signing config |
| Bundled model | `app/src/main/assets/hand_landmarker.task`, 7,819,105 B, sha256 `fbc2a30080c3c557093b5ddfc334698132eb341044ccee322ccf8bcf3607cde1` |

Pipeline of the CI job (all steps green): checkout → JDK 17 → Gradle 8.11.1 → `:core:test`
` :app:testDebugUnitTest` `:app:assembleDebug` (run together with `--continue` so every compiler and
test problem surfaces in one run) → APK existence/non-empty check + sha256 → `:app:assembleRelease`
→ upload `HandTrace-debug.apk` and the test reports. A failure step posts filtered diagnostics to a
tracking issue; that channel is what drove the fixes listed in §5.

---

## A. Implemented and verified automatically

Everything below is exercised by tests that run on plain JVM in CI, or by the build itself.

### A1. Build, packaging, release configuration
* Debug and release variants configure and assemble; the debug APK is verified non-empty by the
  workflow and uploaded as an artifact.
* The MediaPipe model ships inside the APK as an uncompressed asset (no download at runtime).
* KSP/Room annotation processing, Compose compiler and kotlinx-serialization all compile in CI.

### A2. Mathematics (`core/math`)
* `Vec2`/`Vec3`/`Mat3` algebra, cross/dot/normalization, rotations via Rodrigues, SVD-based helpers,
  Jacobi eigen-decomposition, condition/orthonormality diagnostics.
* Verified: vector arithmetic, matrix inverse/transpose/determinant, orthonormality error, pose
  composition and inverse round-trips, eigenvalue recovery, skew matrices.

### A3. Camera geometry and triangulation (`core/geometry`)
* Pinhole intrinsics with skew, distortion model with forward/inverse iteration, pixel↔normalized
  round-trips, field of view, camera pose ↔ projection matrix.
* Triangulation solved in inhomogeneous form (`(uP₃ − P₁)·X = 0` for both cameras, normal equations),
  with cheirality, ray-angle, conditioning, depth-range and reprojection gates; epipolar Sampson
  distance for correspondence validation.
* Verified: exact correspondences recover ground truth to < 1e-6 mm; 0.5 px noise stays within a few
  millimetres; co-located cameras are rejected as degenerate; a deliberately mismatched
  correspondence is rejected by the reprojection gate; Sampson distance is zero for true
  correspondences and large for a wrong one; the ray angle matches the analytic value
  (30.9638° for a 300 mm baseline at 500 mm depth).

### A4. Calibration models and validation (`core/calibration`)
* Checkerboard target geometry, intrinsic/extrinsic/rectification models, quality grades, issue
  severities with remediation text, expected depth uncertainty at 500 mm, configuration-change
  warnings.
* Verified: report grading, minimum-view/pair enforcement, issue generation, and that a bundle
  exposes consistent projection matrices and poses.

### A5. Clock synchronisation (`core/sync`)
* Four-timestamp exchanges, RTT/2 + drift uncertainty bound, best-sample offset selection, drift
  model, `CommonTimeline` mapping of remote capture times.
* Verified: offset recovery within 2 ms from 15 noisy samples (including a 42 s clock offset),
  rejection of corrupt (reply-before-receive) and impossible round trips, timeline conversion,
  not-synchronised state handling.

### A6. Pairing (`core/matching`)
* Capture-time pairing with separation thresholds, handedness and epipolar gates, explicit rejection
  reasons.
* Verified: successful pairing, separation rejection, staleness, out-of-order submissions, and
  counters.

### A7. Stereo reconstruction (`core/reconstruction`)
* Per-landmark validity states (VALID, LOW_CONFIDENCE, OCCLUDED, TEMPORARILY_MISSING,
  INVALID_GEOMETRY, TEMPORALLY_MISMATCHED), per-camera reprojection residuals, ray angles,
  hand frame construction.
* Verified: a synthetic hand is reconstructed with 21/21 valid landmarks; an occluded landmark is
  never given a 3D value; a landmark seen by both cameras but weak in one is LOW_CONFIDENCE (not
  mislabelled as occluded); a camera that saw nothing at all yields 21 TEMPORARILY_MISSING; the hand
  frame is orthonormal, right-handed, anchored at the wrist, with the little finger on +x.

### A8. Filtering (`core/filter`)
* One Euro, exponential and constant-velocity Kalman filters, gap-aware, raw output preserved.
* Verified: smoothing reduces jitter, filters reset across gaps, raw and filtered results stay
  separate.

### A9. Kinematics (`core/kinematics`)
* Joint angles (FLEXION and INTER_BONE_VECTOR conventions), angular velocity, landmark velocities and
  speeds, fingertip trajectories, wrist orientation, hand span and palm width.
* Verified: a straight finger measures 0° flexion (180° in the vector convention); a 90° change over
  100 ms yields 900 deg/s; velocities are not invented across gaps; fingertips and hand metrics are
  produced.

### A10. Protocol (`core/protocol`)
* Versioned snake_case JSON schema, class discriminator, per-sender sequence guard, semantic
  validation (coordinate ranges, duplicate landmark ids, roles, schema version, message size).
* Verified: round-trips for every packet type, rejection of wrong schema versions, unknown types,
  malformed JSON, invalid roles, out-of-range coordinates and duplicate landmarks; documented field
  names are actually present in the encoded JSON.

### A11. Recording and export (`core/recording`)
* Dataset schema v1 (metadata + frames), JSONL frame codec, JSON and three CSV writers, re-import
  round trip.
* Verified: JSON round trip preserves raw observations and derived data; CSV headers/rows contain one
  row per frame, per landmark and per joint; missing landmarks appear as explicit rows; special
  characters are escaped; files are written to disk.

### A12. Validation studies (`core/validation`)
* Experiments A–G computed from recorded frames, plus trajectory resampling.
* Verified: stability statistics, known-distance error reporting, articulation ranges, rigid-body
  coefficient of variation, repeatability (and its "needs two runs" path), occlusion accounting
  including the "wrongly reported as measured" count, and contiguous separation bins.

### A13. End-to-end (synthetic integration test)
* `SyntheticPipelineTest` runs a full synthetic two-camera rig: clock synchronisation → pairing →
  triangulation → kinematics → dataset mapping → export → validation, over 20 frames with pixel noise
  and distortion in both cameras.
* Verified: ≥ 18 valid landmarks per frame, sub-3 mm mean and < 12 mm max 3D error, 20/20 pairs,
  export and validation on real pipeline output.

### A14. Application-layer logic that is unit tested
* `PlaybackMapper` (recording → renderer) is a pure function and is tested: raw mode draws only
  measured landmarks, filtered mode uses the recorded filtered trajectory, unknown states degrade to
  "missing" rather than "valid", and the replay description reports the recorded separation and
  reliability.

### A15. Application code health
* The whole `:app` module compiles in CI (CameraX, MediaPipe, OpenCV, WebSocket, Room, Compose,
  OpenGL ES all wired and type-checked).
* No `TODO`/`FIXME`/placeholder markers remain in the sources (checked in the final tree).

---

## B. Verified on an emulator

**Nothing in this category.** No Android SDK, emulator image or hardware acceleration was available
in the environment where this was built (local Gradle builds and SDK installs are impossible here;
only the GitHub Actions runner has the SDK, and it has no emulator). Therefore:

* No screen was rendered on a device or emulator.
* No runtime path (camera, MediaPipe, OpenCV calibration, WebSocket, Room, OpenGL) has been executed.

The APK does build, but "it installs and the screens look right" is **not** verified and is not
claimed. §D lists exactly what an emulator run would and would not prove.

---

## C. Verified on physical devices

**Nothing in this category.** No second device, no camera pair and no printed checkerboard were
available.

Consequently, the following are **not** claimed anywhere in this repository:

* that two-device capture was ever performed,
* that a calibration was ever solved on real images,
* any measured accuracy, latency, frame rate, sync bound or depth uncertainty from real hardware,
* any statement about how the app behaves on a real Wi-Fi link.

Every number that appears in the app, in the docs and in this report is either (a) produced by the
deterministic synthetic rig in tests, or (b) labelled as unverified/absent.

---

## D. Implemented but not verified (needs hardware)

| Area | Implemented | Why unverified |
| --- | --- | --- |
| CameraX capture, capture timestamps, orientation, analysis image access | Yes | needs a camera |
| MediaPipe Hand Landmarker (21 landmarks, confidence, handedness, delegate fallback GPU→CPU) | Yes | needs a device + the model at runtime |
| Checkerboard detection and OpenCV intrinsic/stereo solve, rectification | Yes | needs a printed board and two cameras |
| WebSocket server/client, reconnection, status stream | Yes | needs two devices on one LAN |
| Clock-offset estimation over a real network | Yes | needs two real clocks and a real link |
| Live OpenGL ES rendering, orbit/zoom | Yes | needs a GL context |
| Room persistence, JSONL recording, file exports on device | Yes | needs app storage |
| Performance counters (FPS, latencies, throughput) | Yes | values are only meaningful on hardware |
| Validation experiments A–G on real recordings | Yes | needs real recordings |

### How to verify on hardware (checklist)

1. Install `HandTrace-debug.apk` on both devices; start MASTER on the tablet.
2. Confirm the server reports a listening address; connect the phone by discovery or manual IP.
3. Check the clock-sync bound settles to a few milliseconds and stays there.
4. Calibrate with a printed 9×6 board: ≥ 8 views per camera, ≥ 6 simultaneous pairs; record the grade,
   baseline, RMS values and expected depth uncertainty.
5. Hold the hand still for 20 s and run validation experiment A; compare with a calliper measurement
   (experiment B).
6. Record, export, and check the JSON/CSV files open in a spreadsheet and contain the raw 2D
   observations.
7. Only then fill in performance and accuracy numbers — per device pair.

---

## 5. Defects found and fixed during development (evidence that the pipeline was exercised)

Every item below was found by an automated build/test failure and fixed in code, not by assertion:

1. **Triangulation rejected exact correspondences** — the conditioning gate used the smallest singular
   value of the DLT, which is *supposed* to vanish; replaced with a proper normal-matrix ratio, and
   the solver moved to inhomogeneous form so exact data is recovered to machine precision.
2. **Sampson distance used a transposed convention** (x₁ᵀ F x₂ instead of x₂ᵀ F x₁) — epipolar
   validation was meaningless; fixed and now verified numerically.
3. **Wire/dataset schema was camelCase** while the documented schema is snake_case — fixed with an
   explicit naming strategy, verified by tests that assert the encoded field names.
4. **"Detected weakly" was mislabelled as "occluded"** — presence and usability are now separate, so a
   landmark seen by both cameras with low confidence in one is LOW_CONFIDENCE, not an occlusion.
5. **A camera that saw nothing produced per-landmark "occluded"** — now the frame reports that the
   camera lost tracking and marks the landmarks temporarily missing without inventing a reason.
6. **The wrist was attributed to the thumb** in `Finger.ofLandmark` — fixed.
7. **Separation bins skipped empty ranges**, hiding where no data existed — bins are now contiguous.
8. **Corrupt clock exchanges were accepted** — the sample type and the synchroniser now reject
   reply-before-receive and negative round trips.
9. **OpenCV `Mat.put(vararg)` and `Mat.isEmpty()` misuse**, `ByteBuffer.order(...)` resolution,
   Float/Double mix-ups, primitive-array `mapNotNull`, `Mat3` missing operators, and a server property
   shadowed by Java-WebSocket's inherited `getConnections()` — all compile-time failures surfaced by
   CI and fixed at the source.
10. **Two test fixtures were themselves wrong** (a hand too close to the lens so fingertips fell
    outside the frame; a 33° ray angle where the geometry gives 30.96°) — corrected, with the
    reasoning recorded in the code.

---

## 6. Deliberate scope decisions (and the alternatives used)

| Requirement | Decision | Why |
| --- | --- | --- |
| Phone participates in capture | Landmarks streamed, not video | 1 kB/frame vs. megabytes; the phone keeps its own detector instead of duplicating inference on the tablet |
| 3D visualisation | OpenGL ES 2.0 orbit viewer (bones, joints, axes, validity colouring), drag/pinch | Sufficient and dependency-free; a scene graph would not add measurement value |
| Discovery | UDP broadcast probe **plus** manual IP | Broadcast is often blocked on managed Wi-Fi; manual entry is always available |
| Missing data | Explicit validity states, no interpolation, no last-known-value reuse | Fabricating coordinates is the one thing a measurement tool must never do |
| Smoothing | One Euro / exponential / Kalman applied after reconstruction, stored beside raw data | Filtering is a display/analysis concern; the measurement record stays intact |
| Validation | Experiments computed from user recordings; absence reported as absence | Simulated "validation results" would be worthless |

---

## 7. Reproduction

```bash
gradle :core:test :app:testDebugUnitTest :app:assembleDebug   # what CI runs
gradle :app:assembleRelease                                    # debug-signed release build
```

Artifacts: `app/build/outputs/apk/debug/app-debug.apk` (CI: `HandTrace-debug.apk`),
`app/build/outputs/apk/release/app-release.apk`, test reports under `core/build/reports/tests/` and
`app/build/reports/tests/`.

Documentation: `docs/ARCHITECTURE.md`, `docs/COORDINATE_SYSTEMS.md`, `docs/CALIBRATION.md`,
`docs/PROTOCOL.md`, `docs/DATASET_FORMAT.md`, `docs/JOINT_ANGLES.md`, `docs/VALIDATION.md`,
`docs/PERFORMANCE.md`, `docs/DEVICE_SETUP.md`, `docs/KNOWN_LIMITATIONS.md`.

---

## 8. Bottom line

HandTrace v0.1 is a complete, compiling, unit-tested implementation of a two-device stereo hand
capture pipeline: real calibration math, real triangulation with honest per-landmark validity, real
clock synchronisation, a real recording/export format, a real UI for every screen in the brief, and a
CI pipeline that builds and verifies the APK.

What it is **not** is hardware-validated. No camera ever produced a frame in this environment, so no
accuracy, latency or calibration-quality figure in this repository is a physical measurement, and the
app's own validation mode exists precisely so that whoever runs it on real devices can produce those
numbers honestly.
