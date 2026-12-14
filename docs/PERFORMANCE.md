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
