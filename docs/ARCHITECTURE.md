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
| `scene` | `EnvironmentFrame` (camera → Y-up environment millimetres), analytic collision (`Plane`/`Box`/`Sphere`) with signed distance and footprint margin, `SceneObject` with capabilities, `Scene` registry (see [INTERACTION.md](INTERACTION.md)) |
| `interaction` | `FingertipId`/`FingertipRegistry` (identity, jitter damping, loss/recovery), `InteractionEngine` (IDLE→HOVER→CONTACT→PRESSED→RELEASED plus LOST_TRACKING), `HandPose` |
| `manipulation` | `ManipulationController`: grab/move/rotate/resize that keeps the grabbed point under the hand, with deadzones, rate limits and constraints |
| `piano` | `PianoLayout` + `PianoTool`: keyboard geometry, note assignment, press/release → note events |
| `audio` | `PianoSynth`: additive struck-string voices, polyphony with voice stealing, per-note release (no Android types) |
| `environment` | `VirtualEnvironment` (scene + engine + manipulation + tools), `VirtualTool` contract, control panel tool, clocks |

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
| `visualization` | OpenGL ES 2.0 renderer (bones, joints, axes, **scene quads and lines**), orbit/zoom view, Compose wrapper, measured render rate |
| `audio` | `AndroidAudioEngine`: AudioTrack output thread for the `:core` synthesiser, measured buffer and enqueue latency |
| `environment` | `EnvironmentBridge`: camera → environment conversion, hand pose, drives the environment, audio feed, scene → render primitives, measured metrics |
| `ui` | Compose screens: Home, MASTER (**Scene**/Track/3D/Diag/Record), SECONDARY, Calibration, Sessions, Settings, Validation, Docs |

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
                                                                       ├─► HandRenderer (OpenGL ES)
                                                                       │
                                                                       └─► EnvironmentBridge ─► VirtualEnvironment
                                                                                 │                 │  │
                                                                                 │                 │  └─► tools (piano, panel, …)
                                                                                 │                 └─► InteractionEngine + Scene
                                                                                 ├─► AndroidAudioEngine ─► PianoSynth ─► AudioTrack
                                                                                 └─► SceneRender ─► HandRenderer (scene quads/lines)
```

The ten layers of the platform are listed with their exact locations in
[INTERACTION.md §9](INTERACTION.md). The important property is that `:core` stays Android-free all the way
up to the piano and the environment: the only Android additions are the audio device, the GL drawing and the
coordinate *conversion* call site.

Threading:

* CameraX analysis runs on its own executor; the tracker is single-threaded (LIVE_STREAM callback).
* The WebSocket library owns its threads; `ReconstructionPipeline` is `@Synchronized` at its entry
  points so master frames and phone observations can meet safely.
* UI reads `StateFlow`s; nothing in the measurement path touches Compose.
* The environment is updated on the measurement thread that publishes `Output`; the audio thread only ever
  calls the (synchronised) synthesiser; the renderer receives immutable primitive lists.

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
* **Interaction is a state machine on measured points, not a heuristic on pixels** — the press engine only
  ever sees millimetres from the reconstructor, which is why the whole interaction layer can be tested
  without a camera and why a tool cannot fabricate a touch.
* **Tools own their objects; the engine owns the rules** — adding a piano key, a button or a new instrument
  never touches the interaction or collision code.

### Single-device path

`MonocularReconstructor` sits beside `StereoReconstructor` and produces the same `HandReconstruction`
type, in the same camera-optical frame, carrying `mode = MONOCULAR`. Nothing downstream branches on the
mode except the places that must not lie about it (the Scene tab, the recorded frame, the dataset CSV).
`ReconstructionPipeline.submitMonocular` reuses the filter, joint angles and motion analyser unchanged,
which is the point: the environment cannot tell a monocular frame from a stereo one except by its mode.
