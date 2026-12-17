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
per-frame update time plus the raw cost of probing every object. It runs in CI on every build and prints
its numbers to the job log, the artifact and a comment on issue #1. Three runs of the same code:

| run | commit | mean | p50 / p95 | worst frame | capacity |
|---|---|---|---|---|---|
| `49268809989` | `1672c82` | 0.095 ms | 0.037 / 0.075 ms | 7.12 ms | 10 497 updates/s |
| `49270440301` | `37bfee6` | 0.126 ms | 0.091 / 0.131 ms | 6.31 ms | 7 966 updates/s |
| `49271333692` | `7b864ef` | 0.179 ms | 0.070 / 0.175 ms | 8.06 ms | 5 594 updates/s |

Scene probing (5 fingers × 18 objects) costs ~0.002 ms per frame. The worst frame is a JIT/GC outlier, not
a typical frame.

The same code spans 0.095–0.179 ms mean across these runs: a shared CI runner is not a benchmark machine,
so treat the mean as an order-of-magnitude figure and never as a specification.

What this does **not** include: camera capture, MediaPipe inference, stereo reconstruction, GL rendering
and audio output. It is the cost of the layer this release added, on a shared CI runner, and nothing more.
Device latencies come from the app's own instrumentation on a real rig and are still pending.
