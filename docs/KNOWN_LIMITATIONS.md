# Known limitations (and why)

Written to be read by someone deciding whether HandTrace is fit for their measurement. Every item is
a property of the design or the platform, not a bug being hidden.

## Physics and geometry

1. **Depth accuracy is limited by the baseline.** Depth error ≈ (z² / (f · b)) · σ_px. With a phone
   and a tablet, the achievable baseline is ~15–40 cm, so at 1 m the depth uncertainty is several
   times worse than at 50 cm. The calibration report states the expected uncertainty at 500 mm; the
   same formula applies at other distances.
2. **Two independent clocks.** Clock synchronisation bounds the separation to a few milliseconds at
   best, and consumer Wi-Fi varies. HandTrace reports the bound per frame and rejects pairs beyond
   the configured limit; it cannot make the clocks equal.
3. **Rolling shutter.** Phone and tablet cameras expose the frame line by line, so a fast-moving hand
   is geometrically distorted within a single frame. This is not corrected.
4. **MediaPipe landmark noise dominates.** Triangulation amplifies 2D noise: the same physical point
   wanders by millimetres even when the calibration is perfect. Static stability (experiment A)
   quantifies it per device pair.
5. **Surface markers, not joint centres.** Joint angles are consistent but not clinical goniometry
   (see JOINT_ANGLES.md).
6. **No temporal model.** If a landmark is not observed by both cameras in a matched frame, its 3D
   value is missing for that frame. There is no prediction, no Kalman-informed gap filling, and no
   "last known value" reuse.
7. **Single hand by default**, `numHands` configurable to 2, but the stereo matcher associates by
   handedness and proximity; two hands with the same handedness in view are ambiguous.

## Implementation choices worth knowing

8. **WebSocket over TCP, not UDP.** Simpler and reliable on LAN, at the cost of occasional latency
   spikes when the TCP window fills. Packet sequence numbers detect reordering/duplication after the
   fact.
9. **Only landmarks are transmitted**, never video. This is what makes the phone a sensor rather than
   a camera stream, and it is also why the master cannot re-run detection on the phone's images.
10. **Room + JSONL.** Frames stream to disk as JSONL (crash-tolerant); Room holds only session
    metadata. A killed process loses the frames still in the write buffer, not the file.
11. **Calibration is manual.** No auto-recalibration, no bundle adjustment during capture, no
    detection of a bumped camera. The fingerprint warning catches *configuration* changes only.
12. **Filtering is display/derived data.** Raw measurements are always stored; the filtered
    trajectory is published alongside, never instead.
13. **Emitter orientation.** The stereo world frame is the primary camera's optical frame, so moving
    the tablet changes the world frame. The calibration id is stored with each session to keep that
    traceable.
14. **Model delegate.** MediaPipe runs on CPU by default; GPU delegation is requested and reported
    when available, otherwise the app states `CPU` and performance reflects it.

17. **Stall recovery is proven on the JVM, not on hardware.** `TrackingLifecycle` detects a stopped
    camera, a silent detector and a non-updating UI, and rebuilds them; its transitions and ownership
    rules are covered by 120 randomised sequences plus scenario tests. No real camera or MediaPipe
    session ever stalled (or ran) in the build environment, so the *device-level* behaviour of the
    recovery path is unverified. If the pipeline reports a stalled stage on hardware, read
    [LIFECYCLE.md](LIFECYCLE.md) §7 before assuming the state machine is wrong.
18. **A camera the system refuses to release cannot be recovered by software** (e.g. another app
    holding it). The app then shows the failing stage and retries with backoff instead of pretending to
    track — a deliberate choice over silently freezing.

## Not verified in this build

15. **Physical two-device measurement was not performed.** No camera pair, no printed checkerboard
    and no second device were available in the build environment. Everything that depends on real
    optics (calibration quality, landmark accuracy, latency, FPS, depth uncertainty) is therefore
    reported as *unverified*, not estimated. See the final report for the full A/B/C/D breakdown.
16. **Emulator verification is limited** to installation, screen navigation and non-camera code
    paths: the emulated camera and MediaPipe model are not representative of a physical rig.

## Deliberately not implemented (replaced by a valid alternative)

| Not implemented | Why | Alternative provided |
| --- | --- | --- |
| Video streaming from the phone | bandwidth, and it would duplicate detection on the master instead of using the phone's own detector | landmark-only protocol, documented in PROTOCOL.md |
| Bird's-eye 3D "game engine" scene | not required for measurement, adds dependencies | OpenGL ES 2.0 orbit viewer with axes, depth-tested geometry |
| Automatic extrinsic refinement from hand motion | hand landmarks are not reliable enough to serve as calibration targets | checkerboard-only calibration, with explicit quality report |
| Cloud sync / multi-user sessions | out of scope for a local rig | on-device storage + file export |
| Interpolation of missing landmarks | would fabricate measurements | explicit validity states; missing points are reported as missing |

## Virtual interaction environment (v0.4.0)

13. **Nothing in the interaction layer has been measured on physical devices.** Press accuracy, the
    camera-to-press latency, the audio latency and the ergonomics of the keyboard placement are all
    *measurable* — the app measures them and shows them on the Scene tab — but no device produced a number
    in this environment. See `FINAL_REPORT.md` §9.4 for the procedure and §9.5 for the pending list.
    There is also no screenshot or screen recording, for the same reason: the only picture in the repository,
    `docs/assets/scene-preview.svg`, is **synthetic** — a test projects the real scene geometry with a
    scripted hand pose and labels the image "not a device screenshot" inside the file.
14. **Pads are one-sided.** A plane reports the distance along its normal in front of it; anything more
    than 40 mm behind it is reported as "far away" rather than as a 100 mm-deep press. This is what stops a
    hand on the far side of a keyboard from pressing keys, at the cost of having no interaction with the
    back of a flat object.
15. **One fingertip interacts with one object at a time.** When a fingertip is over a black key and the
    white key behind it, only the nearer surface reacts. The alternative — pressing both — cannot be
    implemented without also double-triggering, so this is a deliberate choice.
16. **Only the primary hand manipulates objects.** Two-handed manipulation (rotate with one hand while
    holding with the other) would need a second independent grab state; it is not implemented.
17. **The keyboard is a rigid assembly.** Keys do not tilt, and the 5 mm visual sink is presentation only:
    it does not feed back into collision or into the note. Velocity comes from penetration depth in the
    engine, not from the rendered position.
18. **Interaction thresholds are engineering choices, not a user study.** 40/55 mm hover, 14/26 mm
    contact, 6/1.5 mm press with 16/60 ms dwells, a 90 ms retrigger guard, a 1300 mm/s speed gate and a
    200 ms tracking-loss grace are all configurable in `InteractionConfig`; they were derived from the
    geometry and from what a real key does, and they will need tuning against a real hand on a real rig.
19. **A fingertip is a point.** There is no model of finger softness or contact patch, so "penetration" is
    an exact geometric quantity in millimetres, not a physical deformation.
20. **The scene lives in the primary camera's frame.** There is no world anchoring or SLAM: if the tablet
    moves, the keyboard moves with it. That is honest for a stationary rig and wrong for a moving one.
21. **Selection is by press or by grab.** There is no pointing gesture and no dwell-to-select.
22. **Interaction thresholds are not part of a recording.** Recorded sessions store measurements, and the
    interaction events are re-derived at replay time from the current settings; replaying with different
    thresholds legitimately produces different presses. (The *raw* recording is unaffected.)
23. **The audio is additive synthesis, not a sampled piano.** Four partials with per-partial decay; it is
    recognisably a struck string, not a Steinway. Device latency depends on the Android audio path and is
    measured at runtime.
24. **The 3D scene view is an orbit camera, not augmented reality.** It shows the measured hand and the
    scene in the same millimetres, from a viewpoint you can move, not overlaid on the camera image.
25. **Multi-hand support is type-level only.** `FingertipId` carries a hand slot and the engine is agnostic,
    but the app feeds only the primary hand, and two hands of the same handedness remain ambiguous in the
    stereo matcher (item 7).

## Single-device (monocular) mode

26. **Monocular depth is estimated, not measured.** One camera cannot observe depth, so the whole hand is
    scaled from an assumed palm size. A 10 % error in the assumed palm width puts the hand 10 % further or
    nearer than it is; distances *within* the hand scale with it, which is why a press (a few millimetres of
    relative motion) still works while absolute placement can be off by several centimetres.
27. **A rotated palm inflates the estimate.** Foreshortening only ever shortens an apparent palm span, and a
    short span implies a far hand. One rotated palm axis is compensated by taking the smaller of the two palm
    estimates; both axes rotated together is not compensable. Measured: +15 % for yaw 45° then pitch 45°,
    +26 % the other way round, +46 % at the worst point of a yaw/pitch grid (near edge-on, where the palm is
    barely visible). Mitigation: keep the palm roughly facing the camera. `MonocularReconstructionTest` asserts this failure rather than
    hiding it.
28. **Without a calibration the intrinsics are assumed.** A 65° horizontal field of view is a guess. It is
    used only in a path that is already labelled approximate, and the Scene tab shows where the intrinsics
    came from, but it is a guess.
29. **Monocular frames are not measurements, and the dataset says so.** Every frame carries
    `reconstructionMode`, and a monocular landmark has no re-projection residual (it is absent, not zero).
    Validation experiments, calibration and clock synchronisation still require two devices.
