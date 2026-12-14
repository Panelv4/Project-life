# Joint angles, velocities and what they mean

## What is computed

For each finger the reconstruction provides three angles, each from the three reconstructed 3D
points that surround the joint (e.g. index MCP = MCP, PIP, DIP):

* **MCP**, **PIP**, **DIP** per finger, plus a wrist-related angle between the palm plane and the
  middle-finger metacarpal.

Two equivalent conventions are supported and labelled per value:

* `INTER_BONE_VECTOR` — the angle between the two bone vectors leaving the vertex: **180° = straight**.
* `FLEXION` — `180° - INTER_BONE_VECTOR`: **0° = straight**, grows as the finger bends.

The app currently emits `FLEXION` values. The convention is written into the dataset
(`JointAngleRecord.kind`), never implied.

## What they are not

MediaPipe landmarks are **surface markers**: they sit on the skin, not at joint centres. Therefore:

* The measured angle depends slightly on hand thickness and on where the marker lands.
* A "0°" reading does not mean a perfectly straight anatomical joint; it means the three markers
  are collinear within the reconstruction noise.
* Angles are not clinical goniometry and must not be compared against clinical norms without an
  additional marker-to-joint-centre model.

What *is* defensible: repeatability. The same marker geometry, measured under the same conditions,
yields consistent angles, which is what the validation experiments (experiment C) report.

## Derived quantities

| Quantity | Definition | Unit |
| --- | --- | --- |
| angular velocity | finite difference of the joint angle between consecutive reconstructions, divided by the corrected time difference | deg/s |
| landmark velocity | `(p_t - p_{t-1}) / dt` for landmarks valid in both frames | mm/s |
| wrist orientation | roll / pitch / yaw of the hand frame relative to the stereo world frame | deg |
| fingertip trajectory | time series of the 4 tip landmarks | mm |
| hand span | wrist → middle fingertip distance | mm |
| palm width | index MCP → pinky MCP distance | mm |

Velocities are only computed when the *same* landmark was valid in both frames. There is no
interpolation across gaps: a missing landmark simply has no velocity for that frame.

## Filtering and angles

Joint angles are computed from **raw** reconstructed points. The filtered trajectory is filtered
after reconstruction and published separately (`filtered` in the dataset, "Filtered" mode in the
3D view), so smoothing can never contaminate the measurement record. A filter that produced
impossible angles would be visible as a discrepancy between the raw and filtered joint angles in
the same frame.
