# Dataset format (schema v1)

A recording is stored three ways, all derived from the same in-memory `SessionDataset`:

1. **JSONL while recording** — `filesDir/sessions/<id>.jsonl`, one `FrameRecord` per line, appended as
   frames arrive. Cheap, crash-tolerant, keeps memory flat.
2. **Canonical JSON** — `handtrace-exports/<name>.json`, the full `SessionDataset`
   (`metadata` + `frames`). This is the archival form.
3. **CSV** — `_frames.csv`, `_landmarks.csv`, `_joints.csv`, for spreadsheets and pandas.

Exports are written to the app-specific external directory
(`Android/data/dev.handtrace.app/files/handtrace-exports`) and the exact path is shown in the app.
No conversion tool is required.

## Metadata

```jsonc
{
  "schema_version": 1,
  "session_id": "s-2026-12-14T10-11-12-3f2a",
  "name": "pinch sequence",
  "description": "free text from the recording screen",
  "app_version": "0.1.0",
  "created_at_epoch_ms": 0, "started_at_epoch_ms": 0, "stopped_at_epoch_ms": 0,
  "primary_device_id": "ht-…", "secondary_device_id": "ht-…",
  "coordinate_system": "stereo_world_primary_camera_optical_frame",
  "units": "millimetres", "angle_units": "degrees",
  "calibration_id": "cal-…",                 // null when recording without a calibration
  "calibration": { "baseline_mm": 0, "grade": "good", "primary_rms_px": 0, "…": 0 },
  "clock_sync": { "offset_ns": 0, "round_trip_ns": 0, "uncertainty_ns": 0, "samples": 0 },
  "filter": { "mode": "ONE_EURO", "one_euro": { … } },
  "reconstruction_policy": { "min_confidence": 0, "max_reprojection_px": 0, "…": 0 },
  "frame_count": 0, "frames_with_measurements": 0, "total_landmark_measurements": 0,
  "dropped_for_timing": 0,
  "notes": ["human-readable warnings that applied during the session"]
}
```

The calibration, clock-sync state, filter settings and thresholds are recorded **with** the data:
a dataset can be interpreted, and its claims checked, years later.

## Frame record

```jsonc
{
  "frame_index": 0,
  "timestamp_ns": 0,               // common (tablet) timeline
  "secondary_timestamp_ns": 0,     // phone capture mapped onto the common timeline
  "separation_ns": 0,
  "sync_uncertainty_ns": 0,
  "reliability": "good",           // good | warning | unreliable | not_paired
  "primary":  { "device_id": "…", "frame_id": 0, "capture_timestamp_ns": 0,
                "timestamp_source": "CAMERA", "common_timeline_ns": 0,
                "image_width": 1280, "image_height": 720, "rotation_degrees": 0,
                "handedness": "RIGHT", "handedness_score": 0.0,
                "landmarks": [ { "id": 0, "x": 0.0, "y": 0.0, "confidence": 0.0 } ] },
  "secondary": { "…same shape…" },
  "landmarks": [                   // one entry per landmark, always 21
    { "id": 0, "name": "wrist", "state": "valid",
      "x_mm": 0, "y_mm": 0, "z_mm": 0, "confidence": 0.0,
      "reprojection_px1": 0, "reprojection_px2": 0, "ray_angle_deg": 0, "note": "" }
  ],
  "filtered": [ { "id": 0, "x_mm": 0, "y_mm": 0, "z_mm": 0 } ],
  "joints":   [ { "finger": "INDEX", "joint": "PIP", "vertex_landmark_id": 6,
                  "angle_deg": 0, "kind": "FLEXION", "validity": "valid",
                  "angular_velocity_deg_s": 0 } ],
  "velocities": [ { "id": 0, "x": 0, "y": 0, "z": 0, "speed_mm_s": 0 } ],
  "wrist_speed_mm_per_sec": 0, "mean_fingertip_speed_mm_per_sec": 0,
  "wrist_orientation_deg": [roll, pitch, yaw],
  "hand_span_mm": 0, "palm_width_mm": 0,
  "hand_frame": { "origin_mm": [...], "x_axis": [...], "y_axis": [...], "z_axis": [...], "support_points": 3 },
  "valid_landmark_count": 0,
  "notes": [],
  "performance": { "camera_to_landmarks_ms": 0, "network_transmit_ms": 0,
                   "reconstruction_ms": 0, "end_to_end_ms": 0 }
}
```

Key properties:

* **Raw 2D observations from both cameras are preserved verbatim**, so every 3D value can be
  recomputed offline with different thresholds or filters.
* **`landmarks` always has 21 entries.** A landmark without a metric value has a state and `null`
  millimetre coordinates — never a fabricated one.
* `filtered` is a *separate* trajectory. Raw values are never overwritten.
* Every NaN-producing field is `null` in JSON (special floats are disabled in the serialiser), so no
  consumer has to understand `NaN` literals.
* `state` values: `valid`, `low_confidence`, `occluded`, `temporarily_missing`,
  `invalid_geometry`, `temporally_mismatched`.

## CSV columns

* **frames**: `frame_index, timestamp_ns, secondary_timestamp_ns, separation_ns, sync_uncertainty_ns,
  reliability, valid_landmarks, occluded, low_confidence, invalid_geometry, missing, temporal_mismatch,
  mean_reprojection_px, mean_confidence, wrist_speed_mm_s, mean_fingertip_speed_mm_s, hand_span_mm,
  palm_width_mm, wrist_roll_deg, wrist_pitch_deg, wrist_yaw_deg, primary_frame_id, secondary_frame_id,
  primary_capture_ns, secondary_capture_ns, end_to_end_ms`
* **landmarks**: `frame_index, timestamp_ns, landmark_id, landmark_name, state, x_mm, y_mm, z_mm,
  confidence, reprojection_px_primary, reprojection_px_secondary, ray_angle_deg, p2d_primary_x,
  p2d_primary_y, p2d_primary_conf, p2d_secondary_x, p2d_secondary_y, p2d_secondary_conf,
  filtered_x_mm, filtered_y_mm, filtered_z_mm, velocity_x_mm_s, velocity_y_mm_s, velocity_z_mm_s,
  speed_mm_s, note`
* **joints**: `frame_index, timestamp_ns, finger, joint, vertex_landmark_id, angle_deg, available,
  convention, angular_velocity_deg_s`

Empty cells mean "no value", exactly like `null` in the JSON.

## Reading a dataset

```kotlin
val dataset = DatasetExporter.fromJson(File("session.json").readText())
dataset.frames.first().landmarks.filter { it.isValid }
```

The core module has no Android dependency, so the same parser works in a JVM notebook.

### Reconstruction mode (added for single-device mode)

| field | where | meaning |
|---|---|---|
| `reconstructionMode` | frame JSON | `"STEREO"` (default, omitted when encoding defaults) or `"MONOCULAR"` |
| `estimatedScaleMm` | frame JSON | palm-plane distance the monocular prior settled on; absent for stereo frames |
| `reconstruction_mode` | `frames.csv` | the same value as a column, after `end_to_end_ms` |
| `estimated_scale_mm` | `frames.csv` | the same number, empty for stereo frames |

A `MONOCULAR` frame's millimetre values are **estimates** scaled from a palm-size prior, not triangulated
measurements. The mode travels with every frame so that no dataset, spreadsheet or downstream script can
mistake one for the other. See `INTERACTION.md` §11.
