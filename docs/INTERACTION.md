# Virtual interaction: spaces, touches, presses and objects

This document describes the interaction layer that turns a reconstructed hand into contact with virtual
objects: the coordinate space it lives in, the state machine that decides what a "press" is, how a fingertip
keeps its identity, how objects are grabbed, and how the piano is built on top of all of it.

Everything below is implemented in `:core` and unit-tested without a device; the parts that can only be
verified with two cameras and a speaker are listed at the end as pending physical validation.

---

![Synthetic scene preview](assets/scene-preview.svg)

*Not a screenshot: the image above is projected from the real key/panel geometry by `ScenePreviewTest`, with
a scripted hand pose. It exists because no screenshot can be taken in this environment
(KNOWN_LIMITATIONS §13); run `./gradlew :core:test --tests '*ScenePreviewTest*'` to regenerate it.*

## 1. The environment frame (layer 4)

The stereo reconstructor works in **camera-1 optical coordinates**: X right, Y down, Z forward, millimetres,
origin at the primary camera. That is the right frame for geometry, but it is a poor frame for a person
standing in front of the screen, because "up" is −Y and depth increases away from the camera.

The environment frame is therefore:

```
x_env =  x_cam
y_env = −y_cam      (Y points up)
z_env =  z_cam      (Z points away from the primary camera)
```

Millimetres, origin at the primary camera's optical centre. It is a *pure reflection* (`det = −1`), so:

* **distances and lengths are unchanged** — a 10 mm press is 10 mm in both frames;
* **positions convert with the same formula in both directions** (`EnvironmentFrame.fromCamera` ==
  `toCamera`);
* **rotations convert by conjugating the quaternion** (`w, −x, y, −z`), which is the reflection acting on
  the rotation: a rotation of θ about axis **a** becomes a rotation of −θ about the mirrored axis. Mirroring
  the basis *vectors* instead would flip handedness and turn a right hand into a left one, which is why the
  bridge builds the rotation in camera space and then converts it.

Objects live in this frame with a `Transform`: position, orientation (quaternion) and **uniform** scale. The
scale is uniform on purpose: non-uniform scale makes surface normals and penetration depths ambiguous under
rotation, and every resize gesture would have to special-case shear.

## 2. Collision (layer 5/6)

Collision is analytic — three shapes cover the whole environment, no meshes and no broad phase:

| shape | use | signed distance |
|---|---|---|
| `Plane` | piano keys, buttons, pads | `localZ` (positive in front) |
| `Box` | grabbable solids | exact box SDF, negative inside |
| `Sphere` | markers, handles | `‖p‖ − r` |

A probe returns the signed distance, the world normal, the closest surface point and the **footprint
margin** (how far inside the object's face the projection lands). The margin is what makes a key a
rectangle and not an infinite plane: a fingertip 5 mm in front of a key but 2 mm past its right edge is
*not* over it.

Pads are **one-sided**: anything more than 40 mm behind the surface reports as "far away" instead of a
100 mm-deep press. A hand on the far side of a keyboard is not touching it.

`Scene.near(point, radius)` rejects objects by bounding radius and then probes exactly, returning hits
sorted by distance; `Scene.nearest` is the same with a single result. A scene with 18 key objects costs a
few microseconds per fingertip (see the benchmark in `FINAL_REPORT.md` §9.3).

## 3. Fingertips: identity, smoothing, loss (layer 5)

`FingertipId(hand, finger)` is **anatomical**. It is created once per hand slot and never reassigned, so the
same fingertip that was measuring the index finger keeps that identity through occlusions, and a press can
never migrate to another finger.

`FingertipRegistry` turns measurements into interaction samples:

* **jitter damping** — a movement smaller than 2 mm moves the smoothed point by 15 % of the measurement, so
  a hovering fingertip does not flicker across a threshold;
* **speed-adaptive smoothing** — faster motion is followed exactly (α → 1), so a real press is not lagged;
* **glitch rejection** — a jump implying more than 4 m/s between frames is discarded, not integrated;
* **loss** — after 110 ms without a measurement the fingertip is reported as *not visible*. Its position is
  never extrapolated;
* **recovery** — when it comes back, the filter is reset rather than interpolated across the gap (a
  re-appearing fingertip can legitimately be 10 cm away).

## 4. Press state machine (layer 5)

One independent state machine exists per `(fingertip, object)` pair:

```
IDLE ──hover-enter──► HOVER ──contact dwell──► CONTACT ──press dwell──► PRESSED ──lift──► RELEASED
  ▲                    │                          │                        │                 │
  └────────────────────┴──── exit hysteresis ─────┴────────────────────────┴─────────────────┘
                                   any active state ──► LOST_TRACKING ──► release
```

Thresholds (all in millimetres, all configurable in `InteractionConfig`):

| decision | in | out |
|---|---|---|
| hover | ≤ 40 mm | > 55 mm |
| contact | ≤ 14 mm for 16 ms | > 26 mm |
| press | penetration ≥ 6 mm for 60 ms | penetration ≤ 1.5 mm |
| re-press | 90 ms after the previous press | — |
| intent | fingertip slower than 1300 mm/s | — |
| tracking loss | — | forced release after 200 ms |

Where the numbers come from: every threshold above is a **default in code** — `InteractionConfig` for
the state machine, `Fingertips.Config` for the 2 mm jitter radius, the 110 ms loss timeout and the 4 m/s
glitch limit. They were chosen to be conservative for a ~30 fps stereo rig, not fitted to measured data:
no device produced a number in this environment (KNOWN_LIMITATIONS §13, §19). They are `data class`
parameters, so a rig can retune them without touching logic — and the benchmark in `FINAL_REPORT.md` §9.3
re-runs unchanged, because it feeds the engine synthetic frames.

These rules are what separate an intentional press from tracking noise:

* **hysteresis** (enter/exit pairs) stops a fingertip that is hovering on a threshold from chattering;
* **dwell times** mean a single noisy frame can never become a contact or a press;
* **the speed gate** means a swipe through a keyboard plays nothing, which is what a real keyboard does too;
* **one object per fingertip** means a black key cannot also trigger the white key behind it: when a
  fingertip is over both, the nearer surface wins, and a finger that is already pressing something keeps
  pressing it;
* **no duplicate presses**: a press can only fire from `CONTACT`, so a held finger produces exactly one press
  and needs a release plus the retrigger window before it can fire again;
* **tracking loss cannot leave a note down**: a press survives 200 ms of occlusion (a briefly hidden finger
  must not cut a chord), then the engine emits a release with reason `TRACKING_LOST`. A fingertip that
  re-appears still inside a surface has to lift clear before it can press again.

Every transition is reported as an event (`HoverEnter`, `ContactBegin`, `Press`, `Release`, `ContactEnd`,
`HoverExit`) with its timestamp and position. Consumers — instruments, buttons, the UI — only ever react to
events; they never read the state machine.

## 5. Multi-finger behaviour

Because state is per `(fingertip, object)`, ten fingers can be in ten different states with no shared
bookkeeping:

* five fingers can press five keys, in any order, at any time;
* releasing one finger touches no other finger's state (the test suite asserts exactly this);
* two fingers on the *same* key are tracked separately: the note stays down until the last holder lifts;
* losing one fingertip force-releases only that fingertip's presses.

## 6. Manipulation (layer 7)

`ManipulationController` grabs a **grabbable** object when a pinch is closed within 22 mm of its surface:

* **no jump on grab** — the scene is not modified on the frame of the grab at all;
* **the grabbed point stays under the hand** — the point is stored in the object's own frame at grab time and
  every later frame re-solves the transform so that point is under the current pinch midpoint;
* **rotation** comes from the incremental hand orientation delta (deadzone 2.5°, clamped to 12°/frame),
  applied about the held point;
* **resize** comes from the incremental pinch-opening ratio (deadzone 6 %, clamped to 18 %/frame), also about
  the held point, with uniform scale limits;
* **sub-deadzone motion cannot accumulate** — the reference is only advanced when a change was applied;
* **release** happens on opening the pinch (> 72 mm), on a single-frame tracking jump (> 70 mm), or when
  tracking is lost; the object stays exactly where it was left;
* **constraints** — optional world bounds, scale limits and a minimum centre-to-centre spacing that pushes
  objects apart, so two solids can never be dragged into each other.

Only the primary hand manipulates. That is a deliberate limitation, documented in KNOWN_LIMITATIONS: a
second independent grab state would be needed for two-handed manipulation.

## 7. The piano (instrument on top of the engine)

`PianoLayout` builds a keyboard as a rigid assembly: keys in the keyboard's local frame, the whole thing
positioned and rotated by one transform (local +Z is the direction the player pushes; the default
orientation faces the primary camera).

* **geometry**: 8 white keys (C4…C5) and 5 black keys by default, configurable width, length, gap, octave
  count and placement;
* **note assignment**: white keys get equal slots, black keys are placed between them, raised toward the top
  edge — and physically 6 mm in front of the white plane, which is what makes an ambiguous touch resolve to
  the black key;
* **audio**: each key press emits a note with a velocity derived from penetration depth (6 mm = light,
  22 mm+ = firm); `PianoSynth` gives every strike its own voice, so repeated notes overlap correctly and
  each release stops its own voice;
* **visual depression**: a pressed key sinks 5 mm along its own normal, driven by the same state that made
  the sound.

`PianoTool` is a `VirtualTool`: it owns its objects and converts `Press`/`Release` events into notes. It has
no reference to the engine, the camera or Android.

## 8. Extensibility: adding objects without touching the engine

A tool is `(objects, handler)`. `VirtualEnvironment.install(tool)` registers the objects in the scene and
routes events for those object ids back to the tool. The interaction engine, the collision code and the
manipulation controller never change. The control panel that toggles overlays and resets the scene is built
exactly the same way as the piano, and the test suite includes a third, test-only tool to prove the
contract.

## 9. Layer mapping

| layer | where | notes |
|---|---|---|
| 1 camera acquisition | `:app camera` | unchanged |
| 2 hand tracking | `:app tracking` (MediaPipe) | unchanged |
| 3 stereo reconstruction | `:core reconstruction` | unchanged |
| 4 coordinate transformation | `:core math/Transforms`, `:core scene/EnvironmentFrame` | camera → environment |
| 5 spatial interaction | `:core interaction` | fingertips, press engine |
| 6 collision | `:core scene` | analytic probes |
| 7 manipulation | `:core manipulation` | grab/move/rotate/resize |
| 8 rendering | `:app visualization` | GL primitives, no scene logic |
| 9 audio | `:core audio` (synthesis) + `:app audio` (AudioTrack) | |
| 10 recording/replay | `:core recording` + `:app recording` | unchanged |

## 10. What is not verified yet

These need the two physical devices and are reported as pending in `FINAL_REPORT.md`:

* absolute interaction accuracy in millimetres at real working distances;
* camera-to-press latency as a user perceives it (the code measures it; no device has run it here);
* audio latency through a real speaker/headphone path;
* phone/camera placement ergonomics for the keyboard (the default puts it 550 mm in front of the tablet);
* behaviour with a real 30–60 fps MediaPipe stream, including multi-second occlusions.

## 11. Single-device mode (monocular)

Everything above assumes two calibrated cameras. One tablet should also be enough to try the environment,
so there is a second reconstruction path that needs exactly one camera and no network.

**What it does.** The only dimensional quantity a single camera cannot observe is depth. A known palm
size fixes the *scale* of the whole hand:

```
span_norm   = ‖ n(index MCP) − n(pinky MCP) ‖        # n = undistorted normalised image point
scale_mm    = 85 mm / span_norm                       # distance to the palm plane
point_i     = scale_mm · (n_x, n_y, 1)                # every landmark on its own ray
```

Two palm axes are measured — width (index MCP ↔ pinky MCP, 85 mm) and length (wrist ↔ middle MCP, 95 mm) —
and the **smaller** implied scale is used. Foreshortening can only shorten an apparent span, and a shorter
span implies a *larger* scale, so rotation always inflates an estimate and the smaller of the two is the
least biased. The estimate is smoothed with an exponential filter (weight 0.35) and re-acquired outright
after a gap longer than 400 ms or a jump larger than 35 %, which is what keeps a re-appearing hand from
being dragged across the room.

**What it costs.** The palm prior is a prior: a hand 10 % wider than assumed is placed 10 % too far away,
and every distance *inside* the hand is scaled by the same factor. That is why a press still works — it is
a relative motion of a few millimetres — while the hand's absolute distance can be wrong by 5 cm or more.
A hand rotated about *both* axes has no escape hatch: yaw 45° then pitch 45° measures +15 %, the other
order +26 %, and a grid of yaw/pitch up to 90° peaks at +46 % near edge-on, where the palm is barely
visible anyway. Nothing in the image reveals that inflation, which is exactly why the mode label travels
with every frame. These numbers are measured, not guessed: `MonocularReconstructionTest` asserts the good
cases *and* the two-axis case.

**How the app refuses to confuse it with a measurement.**

| surface | stereo | single-device |
|---|---|---|
| `HandReconstruction.mode` | `STEREO` | `MONOCULAR`, `estimatedScaleMm` filled in |
| reliability | `GOOD`/`WARNING` | `NOT_PAIRED` (there is no pair) |
| per-landmark re-projection residual | measured in both cameras | **absent** (`NaN`) — a residual against the camera that produced the input is 0 by construction and would prove nothing |
| recorded frame | `reconstructionMode: "STEREO"` | `"MONOCULAR"` + `estimatedScaleMm` |
| Scene tab | pair reliability | "depth is estimated from a palm-size prior" + live palm distance |

**Intrinsics.** A ray needs a focal length. If a calibration exists on the tablet, its primary intrinsics
are used. If not, the mode falls back to a pinhole model from an assumed horizontal field of view (65° by
default) and *says so* on the Scene tab, because that assumption feeds the same depth estimate.

**Turning it on.** Scene → *Single-device mode* → *run without the second device*. The second
phone is then not needed at all: no server, no clock model, no pairing, no calibration.
