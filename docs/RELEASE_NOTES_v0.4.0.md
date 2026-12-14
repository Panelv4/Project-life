# HandTrace v0.4.0 — virtual interaction environment

Release notes for the "complete platform advancement" milestone. Everything here is implemented,
compiling and covered by automated tests; the parts that need two physical devices are marked as such.

## What is new

### A. Spatial coordinate layer (v0.2.0)

* `:core math/Transforms` — quaternions and rigid transforms (position, orientation, uniform scale) with
  pivot rotation/scaling and rigid parent/child composition.
* `:core scene/EnvironmentFrame` — one documented environment frame: the primary camera's optical frame
  mirrored to Y-up, millimetres, origin at the camera. Distances and lengths are unchanged by the
  conversion; orientations are converted by conjugating the rotation so handedness is preserved.
* `:core scene/SceneObject` — objects carry a transform, analytic geometry, a colour and **capabilities**
  (pressable / grabbable / selectable). `Scene` is the registry (register, update, remove, revision,
  `near`, `nearest`).
* Multiple objects work simultaneously: the scene has no limit and the interaction engine evaluates each
  fingertip against the nearest candidates.

### B. Touch detection (v0.2.1)

* Analytic collision for three shapes — plane (keys, pads, buttons), box and sphere — returning signed
  distance, world normal, surface point and **footprint margin** (so a key is a rectangle, not an
  infinite plane).
* `:core interaction/FingertipRegistry` — per-finger identity, jitter damping, speed-adaptive smoothing,
  glitch rejection, loss after 110 ms and recovery without interpolation.
* A fingertip is only a candidate for an object whose *face* it is actually over; tracking loss can never
  produce a contact.

### C. Press / release engine (v0.2.2)

* State machine per `(fingertip, object)`: `IDLE → HOVER → CONTACT → PRESSED → RELEASED`, plus
  `LOST_TRACKING`.
* Hysteresis on every threshold, dwell times for contact (16 ms) and press (60 ms), a 90 ms retrigger
  guard, a speed gate (a swipe is not a press) and a 200 ms tracking-loss grace before a forced release.
* Configurable thresholds (`InteractionConfig`); every transition is an event (`HoverEnter`,
  `ContactBegin`, `Press`, `Release`, `ContactEnd`, `HoverExit`) that objects receive.

### D. Virtual piano (v0.2.3)

* `PianoLayout` — 8 white keys (C4…C5) and 5 black keys by default; configurable width, length, gap,
  octaves, MIDI start and placement. Black keys sit 6 mm in front of the white plane so an ambiguous touch
  resolves to the black key.
* `PianoTool` — turns `Press`/`Release` events into notes with depth-derived velocity; a key held by two
  fingers stays down until the last one lifts.
* `:core audio/PianoSynth` — additive struck-string voices with per-partial decay, polyphony with voice
  stealing, per-note release, thread-safe.
* `:app audio/AndroidAudioEngine` — AudioTrack output thread with measured buffer duration and
  enqueue-to-write latency.

### E. Multi-finger operation (v0.2.4)

* State is per `(fingertip, object)`: five fingers can touch five different objects, releasing one never
  affects another, and a fingertip that is briefly lost keeps its identity.
* One fingertip interacts with one object at a time (physically true, and what stops double-triggering).

### F. Object manipulation (v0.3.0)

* `:core manipulation/ManipulationController` — grab on pinch, move, rotate from the hand's orientation
  delta, resize from the pinch opening.
* The grabbed point stays under the hand: no jump on grab, no snap back on release.
* Deadzones and per-frame clamps on rotation and resize; optional world bounds, scale limits and minimum
  spacing between solids.

### G. Complete environment (v0.4.0)

* `:core environment/VirtualEnvironment` — owns the scene, the fingertip registry, the interaction engine,
  the manipulation controller and the installed tools. Pure logic, no Android.
* `VirtualTool` contract: a tool is `(objects, event handler)`. Installing one requires no engine change —
  the piano, the control panel and the test-only third tool all use the same contract.
* `VirtualEnvironment` releases everything when tracking stops: no note, press or grab can get stuck.
* Android: Scene tab (default) with the 3D scene, live keyboard strip, per-finger interaction indicators,
  tracking confidence, measured performance metrics, landmark/axes/confidence toggles and a link to the
  recorder. The virtual control panel toggles the same settings with a fingertip.

## Architecture

The ten layers required by the brief are separated and documented in
[INTERACTION.md](INTERACTION.md#9-layer-mapping): camera acquisition, hand tracking, stereo reconstruction,
coordinate transformation, spatial interaction, collision, manipulation, rendering, audio, recording. The
interaction engine has no reference to the piano; the piano has no reference to the engine (it consumes
events).

## Testing

* Core test suites added: transforms, scene probes, fingertip identity/smoothing/loss, the full press state
  machine (including jitter, swipes, hysteresis, tracking loss, re-press), the piano (layout, notes,
  polyphony, multi-finger, tracking loss), manipulation (no jump, follow, rotate, resize, constraints),
  the environment (panel commands, selection, grab, deterministic replay) and the audio synthesiser
  (measured pitch, envelope, polyphony, voice stealing).
* All pre-existing tests are unchanged and still green. No test was weakened or removed.
* A measurement harness (`InteractionBenchmark`) prints the real cost of the interaction path on the
  machine that runs it; see `FINAL_REPORT.md` §9.3.

## Known limitations added in this release

See [KNOWN_LIMITATIONS.md](KNOWN_LIMITATIONS.md) §13 for the full list, including: plane objects are
one-sided, only the primary hand manipulates, the keyboard is a rigid assembly (no per-key depth), and no
interaction accuracy or latency has been measured on physical devices yet.

## Upgrade notes

* No wire-protocol, dataset-format or calibration changes: existing recordings and calibrations remain
  valid.
* Settings gain three persisted display toggles (`showLandmarks`, `showSceneAxes`, `showConfidence`).
* The MASTER screen now opens on the new **Scene** tab; the previous 3D view is unchanged under **3D**.

## Single-device mode

The environment no longer needs two devices. With *Single-device mode* on, one tablet runs the camera,
the tracker, the interaction engine, the scene and the audio by itself — no second phone, no network, no
stereo calibration.

- `MonocularReconstructor` recovers scale from the palm span (85 mm wide / 95 mm long priors, smaller of
  the two estimates, exponentially smoothed, re-acquired after a gap or a jump).
- Every frame it produces is labelled `MONOCULAR`, reports `NOT_PAIRED`, carries no per-landmark
  re-projection residual, and records `reconstructionMode` + `estimatedScaleMm` in the dataset.
- Intrinsics come from a calibration on the tablet when one exists, otherwise from an assumed 65°
  horizontal field of view — and the Scene tab says which.
- The honest cost: absolute hand distance can be wrong by several centimetres, and a palm rotated about
  both axes inflates the estimate (measured +15 % to +46 % depending on the pose). A press is a relative motion and survives that; a centimetre-perfect
  world position does not. See `INTERACTION.md` §11 and `KNOWN_LIMITATIONS` §26–29.
