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
