# Pipeline lifecycle and recovery

This document describes how a HandTrace device owns its camera, hand tracker, board detector,
reconstruction pipeline and peer link — and how it recovers when one of them stops. It exists because
the reconstructed hand used to freeze permanently (until the app was restarted) after entering or
leaving calibration, and because "the hand is not moving" had no diagnosis attached to it.

## 1. The problem this replaces

Each controller used to hold an ad-hoc `Mode { IDLE, TRACKING, CALIBRATION }` flag next to a set of
independent booleans (`cameraRunning`, `calibrationMode`, `modelDelegate`). Frames were routed by
reading that flag from a `StateFlow`, resources were created and destroyed by whichever code path
happened to need them, and nothing ever verified that the pipeline was still producing data.

Three independent mechanisms could leave the display frozen while the app looked healthy:

| Mechanism | Why it froze permanently |
| --- | --- |
| **Non-monotonic MediaPipe timestamps** | `FrameTimestamps` falls back to frame-receipt time when the HAL exposes no sensor timestamp. When the source flips (or restarts across a rebind), the timestamp handed to `detectAsync` goes backwards. MediaPipe rejects every later timestamp for the lifetime of that graph: frames are consumed, no result is ever produced, and only a new landmarker recovers it — i.e. restarting the app. |
| **Camera binding churn** | `attachPreview()` rebound the camera every time the preview composable was recreated (each tab switch), and `unbind()` shut the analysis executor down while the `ImageAnalysis` use case could still dispatch to it. A task rejected by a shut-down executor never closes its `ImageProxy`; CameraX then stops delivering frames forever. |
| **No liveness supervision** | Nothing checked that frames arrive, that the detector produced a result, or that the UI received one. `cameraRunning` stayed `true` and the last reconstruction stayed on screen. |

Each fix is described in section 5; the state machine in section 3 is what makes the remaining ones
detectable and recoverable.

## 2. States

`dev.handtrace.core.lifecycle.TrackingLifecycle` is a pure-Kotlin state machine (no Android types) whose
methods all take the current monotonic time, so every transition is testable on the JVM.

| State | Meaning | Frame consumer |
| --- | --- | --- |
| `INITIALIZING` | Not started, or fully stopped. Every resource released. | none |
| `LIVE_TRACKING` | Camera bound, tracker fed, observations reaching the UI. | hand tracker |
| `CALIBRATION_PREPARATION` | Calibration requested; the frame consumer is being handed over. | none (deliberately) |
| `CALIBRATION_CAPTURE` | Board views are being detected. | checkerboard detector |
| `CALIBRATION_PROCESSING` | A solve is running; no frames are analysed. | none |
| `CALIBRATION_COMPLETE` | The session ended; tracking is about to resume. | none |
| `TRACKING_RECOVERY` | The live pipeline is re-armed and being verified stage by stage. | hand tracker |
| `ERROR` | Recovery exhausted. `stage` names exactly what failed. | none |

Exactly one frame consumer exists at any moment, and it is derived from the state — a frame can never
be given to both the tracker and the board detector, and during a hand-over it is given to neither
(the frame is still reported as a camera heartbeat so the watchdog keeps its ground truth).

## 3. Transitions

| From | Event | To |
| --- | --- | --- |
| `INITIALIZING` | `start()` | `LIVE_TRACKING` (issues `RESET_PIPELINE`, `START_TRACKER`, `BIND_CAMERA`) |
| any running | `shutdown()` | `INITIALIZING` (releases every resource) |
| `LIVE_TRACKING`, `TRACKING_RECOVERY` | `enterCalibration()` | `CALIBRATION_PREPARATION` |
| `CALIBRATION_PREPARATION` | `calibrationCaptureReady()` or preparation timeout | `CALIBRATION_CAPTURE` |
| `CALIBRATION_CAPTURE`, `CALIBRATION_PREPARATION` | `beginCalibrationProcessing()` | `CALIBRATION_PROCESSING` |
| `CALIBRATION_PROCESSING` | `finishCalibrationStep(returnToCapture = true)` | `CALIBRATION_CAPTURE` |
| `CALIBRATION_PROCESSING` | processing timeout | `ERROR` (`CALIBRATION_PROCESSING`) |
| `CALIBRATION_*` | `finishCalibration(ok = true/false)` | `CALIBRATION_COMPLETE` → `TRACKING_RECOVERY` |
| `CALIBRATION_*` | `cancelCalibration()` | `TRACKING_RECOVERY` |
| `LIVE_TRACKING` | stall detected (see §4) | `TRACKING_RECOVERY` |
| `CALIBRATION_*` | camera or detector failure | `TRACKING_RECOVERY` (collection and peer capture stopped) |
| `TRACKING_RECOVERY` | all three verification stages pass | `LIVE_TRACKING` |
| `TRACKING_RECOVERY` | verification deadline, attempts left | `TRACKING_RECOVERY` (retry, re-arming only what failed) |
| `TRACKING_RECOVERY` | verification deadline, attempts exhausted | `ERROR` |
| `ERROR` | `recover()` or automatic retry | `TRACKING_RECOVERY` |
| `ERROR` | `enterCalibration()` | **refused** — calibration must not hide a broken pipeline |

Invalid events are ignored and counted (`ignoredEventCount`); they never throw and never mutate
resources.

## 4. Watchdog and staged recovery

A monitor loop ticks the machine every 100 ms while the app is in the foreground. The tick interval is a
monitoring cadence, not a correctness delay: every decision is derived from timestamps already recorded
by the analysis thread, so nothing waits for a sleep to become true.

| Observed | Stage reported | Recovery action |
| --- | --- | --- |
| no frame for 500 ms | `CAMERA_FRAMES` | unbind and rebind the camera, restart the tracker |
| frames, but no detector result for 900 ms | `DETECTOR_OBSERVATIONS` | restart the tracker (camera untouched) |
| results, but no UI update for 1500 ms | `UI_DISPATCH` | restart the tracker, reset the pipeline |
| solve does not finish in 25 s | `CALIBRATION_PROCESSING` | `ERROR` with that stage |

A recovery is only declared finished when all three stages are proven *in order*:
camera frames arriving → detector producing results (a "no hand" result counts — it proves the
detector ran) → those results reaching the UI state. Until then the UI shows which stage is missing.
After two failed attempts the machine settles in `ERROR` with the failing stage attached, and retries
automatically every 2 s; nothing is ever displayed as "live" while the pipeline is `ERROR`.

Backgrounding the app pauses the watchdog (`onSuspend`) so the machine does not fight the system, which
releases the camera session itself. Returning to the foreground (`onResume`) re-arms a verification
window: if frames do not resume, the same camera recovery runs without any user action.

## 5. What was changed

* **`core/lifecycle/TrackingLifecycle.kt`** (new): the state machine, transition log, resource-owning
  commands with duplicate suppression, staged verification, watchdog and bounded retries.
* **`app/camera/CameraController.kt`**: binding requests carry a generation number, so an older
  callback can never unbind a newer session; `unbind()` clears the analyzer *before* releasing the
  session and retires the executor *after* it; a preview re-attach only re-points the surface
  provider; analysis runs with or without a preview; frame liveness (`frameCount`, `frameAgeMs`) is
  measured on the analysis thread.
* **`app/tracking/MediaPipeHandTracker.kt`**: the timestamp handed to `detectAsync` is strictly
  increasing by construction (rewinds are repaired and counted, the observation keeps the true capture
  timestamp); repeated `detectAsync` failures are escalated instead of logged per frame.
* **`app/master/MasterController.kt`**, **`app/secondary/SecondaryController.kt`**: the `mode` flag is
  gone — `State.mode` is derived from the lifecycle snapshot. Resources are only touched by executing
  lifecycle commands, on a single guarded path, and both controllers share the same behaviour.
  Late tracker results that belong to a frame consumed before a mode switch are dropped instead of
  entering the reconstruction pipeline.
* **`app/ui/*`**: one cached `PreviewView` per controller (tab switches no longer restart the camera);
  a pipeline card showing state, frame/observation/UI ages and — when unhealthy — the exact failing
  stage with a "Rebuild pipeline" button; the 3D tab says when there is no reconstruction instead of
  presenting a frozen hand.
* **`app/ui/AppHost.kt`**: foreground/background is wired to `onAppForeground` / `onAppBackground`.

## 6. Tests

`core/src/test/kotlin/dev/handtrace/core/lifecycle/`:

* `TrackingLifecycleTest` — 19 scenario tests: duplicate start, 50 enter/exit calibration cycles,
  cancel, incomplete capture, failed solve, solve timeout, camera stall, detector stall, UI stall,
  recovery exhaustion naming the stage, failed camera bind, background/foreground, phone
  disconnect/reconnect, camera death during calibration, frame-consumer exclusivity, manual recovery
  from every stage, refused calibration from `ERROR`, ignored invalid events, shutdown resource
  release, transition-log contiguity.
* `TrackingLifecycleSequenceTest` — 120 seeded random sequences (2 400+ actions) that assert the
  ownership invariants after *every* action (one camera binding at most, one landmarker, collection
  only while calibrating, no resource alive after shutdown, contiguous transitions, one frame
  consumer) and that every sequence reaches verified live tracking again; plus 200 rapid calibration
  toggles and an alternating camera/detector failure loop.

These tests prove the state machine and the ownership rules. They do **not** prove behaviour on
physical camera hardware: see [KNOWN_LIMITATIONS.md](KNOWN_LIMITATIONS.md) and the D section of
[../FINAL_REPORT.md](../FINAL_REPORT.md).

## 7. Diagnosing a frozen hand in the field

1. Open **MASTER → Track → Pipeline**. The card shows the state, and the age of the last camera frame,
   detector result and UI update.
2. If the stage is `camera frames`, the camera session is dead (another app, thermal shutdown, HAL
   failure): press *Rebuild pipeline* — it re-binds without restarting the app.
3. If the stage is `hand detector`, frames arrive but MediaPipe returns nothing; the tracker has been
   rebuilt automatically, and *Diagnostics* shows how many capture-clock rewinds were repaired.
4. If the stage is `UI dispatch`, the observations exist but never reach the state; *Rebuild pipeline*
   resets the pipeline and re-verifies.
5. If the pipeline is healthy but no 3D appears, the problem is the peer or the calibration, not the
   local pipeline: the peer pill and the pipeline message say which.
