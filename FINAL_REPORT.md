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
| Automated tests | 154 (150 in `:core`, 4 in `:app`), all passing |
| CI workflow | `.github/workflows/android-build.yml` |
| Latest green run | GitHub Actions run `49259720647` (commit `2669ec7`) |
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

### A15. Pipeline lifecycle (state machine, ownership, recovery)
* `TrackingLifecycle` is a pure-Kotlin state machine; its transitions, resource ownership and recovery
  behaviour are proven by 24 JVM tests (154 in total), including **120 randomised lifecycle sequences**
  (2 400+ actions) that assert ownership invariants after every action and require every sequence to
  reach verified live tracking again. Details in §8 and `docs/LIFECYCLE.md`.

### A16. Application code health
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

This is also why the frozen-virtual-hand fix (§8) is reported as *plausibly fixed, not device-verified*:
its mechanisms are visible in the platform-facing code paths and its recovery logic is proven on the
JVM, but no camera, MediaPipe graph or CameraX session was ever run here.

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
| Lifecycle stall detection and automatic recovery (camera rebind, tracker rebuild, staged verification) | Yes | needs a real camera/MediaPipe session to stall |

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
7. Lifecycle: enter/leave calibration 20× while moving the board, switch tabs while tracking,
   background the app for 5 minutes and return, drop Wi-Fi and restore it. The pipeline card must never
   show a stalled stage without a recovery attempt in Diagnostics, and the hand must resume by itself.
8. Only then fill in performance and accuracy numbers — per device pair.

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
10. **Three lifecycle defects found while fixing the frozen-hand bug** (details in §8): a late
    MediaPipe/tracker error after `stop()` re-armed the hand tracker on a stopped device; the recovery
    stage was overwritten by the *current* missing stage, so the UI misreported what had failed; and
    the camera frame timestamp accessor clashed with its backing field. All three were caught by the
    new tests and the app compile in CI, not by inspection.
11. **Two test fixtures were themselves wrong** (a hand too close to the lens so fingertips fell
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
`docs/PERFORMANCE.md`, `docs/DEVICE_SETUP.md`, `docs/LIFECYCLE.md`, `docs/KNOWN_LIMITATIONS.md`.

---

## 8. Lifecycle reliability work package (frozen virtual hand)

Reported symptom: after entering and leaving calibration the reconstructed hand could stop moving and
never resume until the app was restarted. This section states what was found, what was changed, what
is proven by automation, and what is explicitly **not** proven here.

### 8.1 Confirmed mechanisms (why the hand could freeze *permanently*)

The defect was not a single missing line. The audit produced three independent mechanisms that each
end in "frames keep arriving, nothing is ever displayed again", plus the absence of any supervision
that could notice it:

| # | Mechanism | Why it was permanent |
| --- | --- | --- |
| 1 | **Non-monotonic MediaPipe timestamps.** `FrameTimestamps` labels a capture time as sensor hardware when the HAL exposes one and otherwise falls back to frame-receipt time. When that source flips (or restarts across a camera rebind), the value handed to `detectAsync` goes backwards. MediaPipe then rejects *every* later timestamp for the lifetime of that graph: frames are consumed, no result is produced, and only a newly built landmarker recovers — i.e. an app restart. | The graph was never rebuilt; the only trace was one log line per frame. |
| 2 | **Camera binding churn / executor lifetime.** `attachPreview()` rebound the camera every time the preview composable was recreated (each tab switch, and once per calibration visit), and `unbind()` shut the analysis executor down while the `ImageAnalysis` use case could still dispatch to it. A task rejected by a shut-down executor never closes its `ImageProxy`; with `STRATEGY_KEEP_ONLY_LATEST` that stalls frame delivery for good. | Binding requests had no generation guard, and a dead analyser was never replaced. |
| 3 | **No liveness supervision.** `cameraRunning` was set when a bind *request* was issued, not when frames arrived. Nothing checked that the detector produced results or that the UI received them, so `state.latest` simply stayed on the last reconstruction. | A stall was indistinguishable from a still hand. |

Calibration contributed the trigger conditions for all three: it stops consuming tracker frames (so the
tracker sits idle while timestamps keep advancing), it shares the same camera session while the UI
swaps previews and screens, and leaving it re-enters tracking without verifying anything.

### 8.2 Architecture: before and after

**Before** — one `Mode { IDLE, TRACKING, CALIBRATION }` field in the master's state, read by the frame
callback, plus independent booleans (`cameraRunning`, `calibrationMode`, `modelDelegate`) mutated by
whichever code path needed them, with resources created/destroyed ad hoc.

**After** — `dev.handtrace.core.lifecycle.TrackingLifecycle`, a pure-Kotlin state machine (no Android
types, every method takes the monotonic time, so it is fully JVM-testable):

* states: `INITIALIZING`, `LIVE_TRACKING`, `CALIBRATION_PREPARATION`, `CALIBRATION_CAPTURE`,
  `CALIBRATION_PROCESSING`, `CALIBRATION_COMPLETE`, `TRACKING_RECOVERY`, `ERROR`;
* the state *derives* the single frame consumer, so a frame can never be given to both the tracker and
  the board detector, and during a hand-over it is given to neither;
* resources are owned through `LifecycleCommand`s (`BIND_CAMERA`, `UNBIND_CAMERA`, `START_TRACKER`,
  `RESTART_TRACKER`, `STOP_TRACKER`, calibration collection, peer notifications, `RESET_PIPELINE`) with
  duplicate suppression, so a repeated recovery cannot stack two bindings or two landmarkers;
* a watchdog (100 ms monitoring cadence, no correctness sleeps) detects *camera frames*, *detector
  results* and *UI dispatch* separately, drives a bounded recovery, and names the stage that is still
  failing; exhausted recovery ends in `ERROR` with that stage attached and auto-retries every 2 s;
* background/foreground pause and re-arm the watchdog, so a system-released camera session is detected
  and rebuilt without user action;
* `enterCalibration()` is refused from `ERROR`, and every exit path (complete, cancel, failed solve,
  solve timeout, camera death during capture) returns through verification instead of a flag flip.

Both the MASTER and SECONDARY controllers use it; `State.mode` is now derived from the lifecycle
snapshot, and the UI shows the state, the age of the last frame/detector result/UI update, and — when
unhealthy — the exact failing stage with a "Rebuild pipeline" button.

### 8.3 Files changed

| File | Change |
| --- | --- |
| `core/.../lifecycle/TrackingLifecycle.kt` | **new** — state machine, commands, staged verification, watchdog, bounded retries, transition log, durable last outcome |
| `app/.../camera/CameraController.kt` | generation-guarded idempotent binding; preview re-attach without restarting the session; analyzer cleared before session release and executor retired after; analysis works without a preview; frame liveness measured on the analysis thread |
| `app/.../tracking/MediaPipeHandTracker.kt` | strictly increasing submitted timestamp (rewinds repaired and counted; the observation keeps the true capture timestamp); repeated `detectAsync` failures escalated instead of logged |
| `app/.../master/MasterController.kt` | lifecycle wiring, command executor, watchdog, sink-based frame routing, late-result rejection, calibration entry/exit through the machine, durable outcomes, peer-link diagnosis |
| `app/.../secondary/SecondaryController.kt` | same machine, same guarantees on the phone (it can freeze identically) |
| `app/.../ui/Components.kt`, `MasterScreen.kt`, `SecondaryScreen.kt`, `CalibrationScreen.kt`, `AppHost.kt` | pipeline health card + recover button; cached `PreviewView`; explicit "no reconstruction" state; foreground/background bridge |
| `core/src/test/.../lifecycle/` | **new** test suites (below) |
| `docs/LIFECYCLE.md` | **new** — states, transition table, watchdog, recovery, field diagnosis |

### 8.4 Regression tests added (all passing in CI)

| Suite | Content |
| --- | --- |
| `TrackingLifecycleTest` (21 tests) | duplicate start; **50 enter/exit calibration cycles**; cancel; incomplete capture; failed solve; solve timeout → `ERROR` → recovery; camera stall → rebind; detector stall (frames but no observations) → tracker rebuild **without** rebinding the camera; UI-dispatch stall; recovery exhaustion naming the stage; failed camera bind as a lifecycle event; background/foreground; phone disconnect/reconnect; camera death during calibration; frame-consumer exclusivity; manual recovery from **every** stage; calibration refused from `ERROR`; invalid events ignored; shutdown releases every resource; transition log contiguity |
| `TrackingLifecycleSequenceTest` (3 tests) | **120 seeded random sequences** (2 400+ actions: start/tick/frames/enter/capture/solve/fail/cancel/camera failure/tracker failure/peer connect+disconnect/background/foreground/recover/shutdown/silent stall) asserting ownership invariants after *every* action and requiring each sequence to reach verified live tracking again; 200 rapid calibration toggles; 60-step alternating camera/detector failure loop |

Suite totals: **154 automated tests (150 `:core`, 4 `:app`)**, all green in run `49259720647` at commit
`2669ec7`. The randomised sequences caught two real defects that the scenario tests did not (a failure
event resurrecting resources on a stopped pipeline; the recovery stage misreporting), which is the
point of having them.

### 8.5 What is *not* verified (read this before trusting the fix)

* **No physical Android hardware was available in this environment.** The reported symptom was not
  reproduced on a device here, and no camera, MediaPipe or CameraX behaviour was exercised at runtime.
  The mechanisms in §8.1 are established by reading the platform-facing code paths (`FrameTimestamps`
  could return two different clocks; `CameraController` did shut the executor down while the use case
  was still bound; MediaPipe's live-stream graphs do reject non-monotonic timestamps) and the fixes are
  proven only at the level of the state machine and the compile.
* Therefore: the frozen-hand issue must be considered **plausibly fixed, not device-verified**. Section C
  of this report stays empty for exactly this reason.
* The hardware checklist in §D applies, with these additions: enter/exit calibration 20× while walking
  around the board; switch tabs while tracking; background the app for 5 minutes and return; disable
  Wi-Fi mid-session and re-enable it; and confirm the pipeline card never shows a stalled stage without
  a recovery attempt in the log. `docs/LIFECYCLE.md` §7 explains how to read a stall if one occurs.

### 8.6 Remaining known risks

1. Recovery cannot repair a camera that the OS refuses to hand out (another app holding it): the UI
   will show `camera frames` and keep retrying with backoff instead of pretending to track.
2. MediaPipe itself remains a black box: a graph that stops producing results is detected (no results
   for 900 ms) and rebuilt, but the underlying cause on a given device is only visible in its own logs.
3. The watchdog uses monotonic time only. A device whose `elapsedRealtime` jumps (rare) would produce
   one spurious recovery, which is bounded and self-healing.

---

## 9. Bottom line

HandTrace v0.1 is a complete, compiling, unit-tested implementation of a two-device stereo hand
capture pipeline: real calibration math, real triangulation with honest per-landmark validity, real
clock synchronisation, a real recording/export format, a real UI for every screen in the brief, and a
CI pipeline that builds and verifies the APK.

What it is **not** is hardware-validated. No camera ever produced a frame in this environment, so no
accuracy, latency or calibration-quality figure in this repository is a physical measurement, and the
app's own validation mode exists precisely so that whoever runs it on real devices can produce those
numbers honestly.
