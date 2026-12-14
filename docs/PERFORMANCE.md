# Performance instrumentation

Everything here is measured on the device that runs it. Nothing is estimated from specifications.

## Where the numbers come from

| Metric | Source | Shown in |
| --- | --- | --- |
| camera FPS | `FpsCounter` fed by analysis-frame arrival | MASTER → Diag, SECONDARY → Capture |
| detection latency | `receivedAtNs - analysisTimestamp` around MediaPipe inference | SECONDARY → Capture, `trackingLatencyMs` |
| phone transmit FPS | observations successfully written to the socket | SECONDARY → Capture |
| uplink volume | observed landmark payload × rate | SECONDARY (kB/s) |
| reconstruction time | `SystemClock.elapsedRealtimeNanos()` around pairing + triangulation + filtering | MASTER → Diag |
| end-to-end latency | recorded primary capture → reconstruction completion, using the common timeline | `PerformanceRecord.endToEndMs` in the dataset |
| network contribution | `endToEnd - (detection + reconstruction)` per frame, recorded per frame | dataset (`performance.network_transmit_ms`) |
| dropped/invalid rates | counts of rejected pairs, invalid geometry, low confidence, occluded, missing | MASTER → Diag, dataset aggregates |
| separation | measured `|Δt|` on the corrected timeline | every frame, UI + dataset |

`PerformanceRecord` (per frame in the dataset):

```jsonc
"performance": { "camera_to_landmarks_ms": 0, "network_transmit_ms": 0,
                 "reconstruction_ms": 0, "end_to_end_ms": 0 }
```

## How to read it

* **Camera FPS** is the analysis-frame rate, which is usually the binding constraint: a 30 fps sensor
  with a 12 ms detector still yields ~30 fps, but a 60 fps sensor with a 20 ms detector yields ~45 fps.
  The number shown is the *achieved* rate, not the requested one.
* **End-to-end latency** is dominated by detection. Landmark packets are ~1 kB, so the network
  contribution is normally 1–5 ms on a healthy LAN; a large `network_transmit_ms` means congestion or
  a stalled socket, not slow reconstruction.
* **Dropped pairs** are frames where the two observations could not be paired within the separation
  limit. They are *not* silently interpolated; the frame is simply absent from the 3D stream.
* **Invalid geometry rate** is the fraction of landmark pairs that were seen by both cameras but
  rejected (residual, ray angle, cheirality, epipolar gate). A high rate usually means a bad
  calibration or a hand at the edge of the working volume.

## Reproducing a measurement

1. Record a session with the hand in the intended working volume.
2. Export it; the per-frame performance block is in the JSON, and `end_to_end_ms` is also a column in
   `_frames.csv`.
3. Compute means/percentiles offline in any spreadsheet — the CSV exists precisely so that no
   in-app statistic has to be trusted on its own.

## What is deliberately not claimed

* No FPS or latency figure in the repository is a measurement of real hardware: CI runners have no
  camera. The final report labels device-dependent performance as unverified.
* The app never extrapolates throughput from resolution or model size.

## Interaction path (v0.4.0)

The virtual environment adds a second measured path, and it is measured the same way: on the machine
that runs it.

| Metric | Source | Shown in |
| --- | --- | --- |
| scene update time (collision + state machines + tool dispatch) | `SystemClock.elapsedRealtimeNanos()` around `VirtualEnvironment.update`, rolling mean and p95 | Scene → Performance |
| camera → press latency | primary capture timestamp on the common timeline → timestamp of the `Press` event | Scene → Performance |
| press → audio buffer | enqueue time in the note call → the moment the audio thread writes the first buffer containing it | Scene → Performance |
| audio buffer duration | `AudioTrack` buffer size ÷ sample rate (the platform floor on output latency) | Scene → Performance |
| render rate | frames actually drawn by the GL surface over a 1 s window | Scene → Performance |
| process memory | JVM heap in use | Scene → Performance |
| process CPU | `/proc/self/stat` user+system ticks over the sample interval | Scene → Performance |

A metric that has no samples shows `—`/“measuring…”, never a zero or a guess. `NaN` means "not measured
yet", and the code never substitutes a made-up default.

### Benchmark harness (logic only)

`core/src/test/.../benchmark/InteractionBenchmark.kt` drives the standard environment with a scripted
five-finger pattern (1200 frames at 16 ms after a 200-frame warm-up) and reports the distribution of the
per-frame update time plus the raw cost of probing every object. It runs in CI on every build; the numbers
below are from run `49270440301` (commit `37bfee6`), printed by the harness itself:

```
jvm        : OpenJDK 64-Bit Server VM 17.0.21.1
os         : Linux amd64
cpus       : 4
objects    : 18 (18 pressable)
frames     : 1200 at 16 ms, 5 fingertips
mean update: 0.126 ms (126 us)
p50 / p95  : 0.091 / 0.131 ms
max update : 6.306 ms (includes JIT/GC outliers)
capacity   : 7966 updates/s on one thread (logic only)
presses    : 150 in 19.2 s
scene probe: 0.0027 ms for 5 fingers x 18 objects
```

Two runs of the same code differ by ~30 % (an earlier run measured 0.095 ms mean and 10 497 updates/s);
a shared CI runner is not a benchmark machine, so treat the figures as order-of-magnitude.

What this does **not** include: camera capture, MediaPipe inference, stereo reconstruction, GL rendering
and audio output. It is the cost of the layer this release added, on a shared CI runner, and nothing more.
Device latencies come from the app's own instrumentation on a real rig and are still pending.
