# Architecture

Two modules, one direction of dependency:

```
:core   pure Kotlin/JVM — no Android types at all
:app    Android: CameraX, MediaPipe, OpenCV, WebSocket transport, Compose UI, OpenGL ES, Room
```

`:core` holds the science and the data model; `:app` holds the platform plumbing and the UI. The
reconstruction engine therefore runs in plain JVM unit tests (and could run on a desktop or in a
notebook) — nothing in the measurement path depends on the Android UI.

## :core

| Package | Contents |
| --- | --- |
| `math` | `Vec2`, `Vec3`, `Mat3`, rotations (Rodrigues, quaternion-free SVD-free paths), Jacobi eigen-solver for SVD, least squares |
| `geometry` | `CameraModel` (intrinsics + distortion), `CameraPose`, `ProjectionMatrix`, triangulation with cheirality/residual checks |
| `model` | 21-landmark `HandTopology` (bones, tips, fingers), observations, reconstructions, validity states |
| `calibration` | checkerboard target, intrinsic/extrinsic/rectification models, bundle, validator with grades and issues |
| `sync` | `ClockSynchronizer` (four-timestamp rounds, best-sample offset, RTT/2 + drift bound), `ClockModel`, `CommonTimeline` |
| `matching` | `StereoPairer`: capture-time based pairing, separation gate, handedness check, epipolar gate |
| `reconstruction` | `StereoReconstructor`: per-landmark triangulation from calibrated projection matrices, per-landmark validity |
| `filter` | One Euro, exponential, constant-velocity Kalman; `HandMotionFilter` per landmark, gap aware |
| `kinematics` | joint angles (two conventions), angular velocity, velocities, fingertip trajectories, hand frame/motion |
| `protocol` | packet schema (v1), JSON codec with version enforcement, sequence guard |
| `recording` | `SessionDataset` (schema v1), `DatasetExporter` (JSON + 3 CSVs), JSONL frame codec |
| `diagnostics` | `FpsCounter`, `RollingStat`, latency histograms |
| `synthetic` | `SyntheticStereo`: ground-truth hand + rig + projection, used by tests to check the pipeline recovers known geometry |
| `validation` | experiments A–G over recorded frames |
| `lifecycle` | `TrackingLifecycle`: the pipeline state machine, resource-owning commands, staged recovery and watchdog shared by both roles (see [LIFECYCLE.md](LIFECYCLE.md)) |

## :app

| Package | Contents |
| --- | --- |
| `camera` | CameraX binding, analysis image access, capture timestamps and orientation |
| `tracking` | `MediaPipeHandTracker`: Hand Landmarker in LIVE_STREAM mode, RGBA conversion, delegate reporting, handedness correction |
| `networking` | `MasterServer` (Java-WebSocket), `SecondaryClient` (reconnect + clock sync), `DeviceDiscovery` (UDP beacon, optional) |
| `calibration` | `CheckerboardDetector` (OpenCV), `CalibrationEngine` (calibrateCamera/stereoCalibrate/stereoRectify), `CalibrationStorage` |
| `reconstruction` | `ReconstructionPipeline`: thread-safe façade that pairs, triangulates, filters, computes kinematics, emits `Output` |
| `master` | `MasterController` (server + own camera + pipeline + recording), `CalibrationCoordinator` |
| `secondary` | `SecondaryController` (own camera + tracker + transmission + calibration mode) |
| `data` | Room database (session index), `SessionRepository` (frames, dataset rebuild, export) |
| `recording` | `SessionRecorder` (start/pause/resume/stop, JSONL append, metadata, auto export) |
| `visualization` | OpenGL ES 2.0 renderer (bones, joints, axes), orbit/zoom view, Compose wrapper |
| `ui` | Compose screens: Home, MASTER (Track/3D/Diag/Record), SECONDARY, Calibration, Sessions, Settings, Validation, Docs |

Camera binding, the MediaPipe landmarker, the checkerboard detector, the reconstruction pipeline and
the peer capture notifications are **owned by exactly one object per role** and are only touched by
executing lifecycle commands. No screen, button or callback allocates or releases them directly; that
is what makes duplicate pipelines and concurrent mode switches impossible rather than unlikely
([LIFECYCLE.md](LIFECYCLE.md)).

## Data flow

```
tablet camera ──► MediaPipeHandTracker ─┐
                                        ├─► ReconstructionPipeline ──► Output
phone camera ──► MediaPipeHandTracker ──┘        │                    │
        │                                        │                    ├─► SessionRecorder ─► JSONL ─► export
        └─► WebSocket (obs + clock sync) ────────┘                    ├─► Compose UI (2D overlays, tables)
                                                                       └─► HandRenderer (OpenGL ES)
```

Threading:

* CameraX analysis runs on its own executor; the tracker is single-threaded (LIVE_STREAM callback).
* The WebSocket library owns its threads; `ReconstructionPipeline` is `@Synchronized` at its entry
  points so master frames and phone observations can meet safely.
* UI reads `StateFlow`s; nothing in the measurement path touches Compose.

## Why these choices

* **Landmarks, not video, over the wire** — the phone is a sensor. 1 kB/frame at 30 fps is trivial
  compared to video, and it avoids duplicating detection on the tablet.
* **Calibration in OpenCV, not hand-rolled** — `calibrateCamera`/`stereoCalibrate` are the reference
  implementations for a reason; the app's job is to collect good views and to be honest about the
  result.
* **Explicit validity states** — the model has no path that produces a coordinate without two
  observations. The type system (`point: Vec3?`) enforces it at the API level.
* **Raw and filtered kept apart** — filtering is a display/post-processing concern; the measurement
  record must remain the measurement record.
