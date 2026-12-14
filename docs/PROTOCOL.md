# Wire protocol (v1)

Transport: WebSocket over plain TCP on the local network (`ws://<tablet>:45870/` by default).
Payload: one JSON object per WebSocket text message. The tablet (MASTER) is always the server; the
phone (SECONDARY) is always the client and initiates the connection.

Video is **never** transmitted. Only landmark observations (≈1 kB per frame), calibration corners,
timing packets and status.

## Envelope

```json
{
  "type": "observation",
  "schema_version": 1,
  "sequence": 1234,
  "device_id": "ht-8f3a1c02",
  "sent_at_ns": 8123456789012
}
```

* `schema_version` — protocol version (currently `1`). A packet with a different version is rejected
  with a diagnostic message; the connection is not silently half-used.
* `sequence` — strictly increasing per sender. A packet that does not increase both sequence and
  `sent_at_ns` is dropped as a duplicate/reordering artefact (`SequenceGuard`), and the drop is
  counted.
* `device_id` — stable per install, also stored in every recording.

## Message types

| Type | Direction | Purpose |
| --- | --- | --- |
| `hello` | client → server | device name, app/Android version, camera label, analysis image size, requested protocol version |
| `hello_ack` | server → client | accepted version, server name, server monotonic clock sample |
| `time_sync_request` | client → server | four-timestamp exchange (t0 client send) |
| `time_sync_response` | server → client | t1 server receive, t2 server send; client computes offset/RTT at t3 |
| `time_sync_report` | server → client | current offset, RTT, uncertainty and sample count |
| `observation` | client → server | all 21 landmarks with confidence, handedness, image dims, frame id, capture timestamp |
| `status` | client → server | capture/transmit FPS, detection latency, hand present, bytes/s, dropped frames |
| `calibration_frame` | client → server | checkerboard corners for one frame |
| `calibration_command` | server → client | `capture` / `idle`, plus board geometry |
| `ack` | both | optional acknowledgement for control packets |
| `ping` / `pong` | both | liveness |

## Clock synchronisation

The client repeatedly runs the four-timestamp exchange:

```
t0 = client send (client clock)
t1 = server receive (server clock)
t2 = server send    (server clock)
t3 = client receive (client clock)

RTT        = (t3 - t0) - (t2 - t1)
offset_est = ((t1 - t0) + (t2 - t3)) / 2
```

Samples are collected over several rounds; the reported offset is taken from the best (lowest-RTT)
sample region rather than a naive average, and the uncertainty bound is `max(RTT)/2` plus a drift
allowance derived from the sample spread. The model is published to the UI and to the recording.

**The client never puts arrival time on the wire as capture time.** The capture timestamp comes from
the camera; the offset only translates it onto the tablet timeline. If synchronisation has not
converged, the master marks frames as `TEMPORALLY_MISMATCHED` instead of pretending the pairing is
valid.

## Reconnection

* The client keeps its last server address and retries with backoff while the user stays in
  SECONDARY mode; each attempt and each failure is surfaced in diagnostics.
* The server accepts a new connection, resets the per-device sequence state for that device, and
  re-negotiates the clock model. Frames recorded before and after a reconnect share the same
  session and are labelled with the sync state of their moment.
* A sequence regression larger than the catch-up window is treated as a peer restart, not as a
  fatal protocol error.

## Failure handling

| Situation | Behaviour |
| --- | --- |
| Handshake timeout | client retries; the reason is reported |
| Version mismatch | rejected with an explicit "this build speaks N" message |
| Malformed JSON | dropped, counted, reported |
| Socket closed | client retries if the user is still in SECONDARY mode |
| Peer silent > timeout | status is shown as stale; no fake "connected" state |
