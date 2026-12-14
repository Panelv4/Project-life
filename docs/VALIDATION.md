# Validation protocol and experiments

The validation mode runs on a **recorded session** — the numbers it prints come from data the user
actually captured on that device pair. Nothing is simulated, and an experiment that a recording
cannot support says so instead of inventing a value.

Run it from Home → Validation, or offline through `ValidationStudies` (pure JVM, no Android
dependency).

## Experiments

### A — Static stability (`ValidationStudies.staticStability`)

Hold the hand still for ~20 s.

Reports per landmark: sample count, mean position, standard deviation per axis, total standard
deviation and maximum deviation from the mean; and per session: mean and worst standard deviation,
the worst landmark, and the mean number of valid landmarks per frame.

Interpretation: this is the noise floor of the whole pipeline (detector + calibration + clock +
triangulation) under static conditions. A landmark whose 3D position jitters by 10 mm while the hand
is still is a landmark no downstream kinematics should trust.

### B — Known distances (`ValidationStudies.knownDistances`)

Place two landmarks on a rigid object of calliper-measured length and enter the distance.

Reports each pair's reference, measured mean, absolute error and relative error, plus mean absolute
error, RMS error and mean relative error over the pairs.

Interpretation: this is the only experiment that tests **metric** correctness rather than precision.
It needs a physical reference; without one, the report states that no data exists.

### C — Articulation range (`ValidationStudies.articulation`)

Perform full finger flexion and extension.

Reports min/max/range per joint with sample counts. It documents what the rig can actually observe
(the measurable range) rather than claiming agreement with goniometry.

### D — Rotation consistency (`ValidationStudies.rotationConsistency`)

Rotate the hand while keeping the finger pose constant.

Reports mean/std/coefficient of variation of rigid inter-landmark distances during rotation, plus the
maximum pair-distance error. Finger bone lengths must not change when the hand rotates; if they do,
the calibration or the pairing is wrong.

### E — Repeatability (`ValidationStudies.repeatability`)

Record the same motion three times as separate sessions and compare resampled fingertip
trajectories. The in-app runner reports that repeated runs are required rather than faking a number;
the function is used by the automated tests with synthetic-but-known trajectories.

### F — Occlusion (`ValidationStudies.occlusion`)

Occlude one camera deliberately (or use a session where a landmark left one field of view).

Reports counts and fractions of measured/occluded/missing landmarks and how many occluded landmarks
were **wrongly** reported as measured. That last number must be 0; it is the direct test of the "never
fabricate 3D" rule.

### G — Timestamp separation impact (`ValidationStudies.separationImpact`)

Bins frames by measured `|Δt|` (2 ms default) and reports, per bin: frame count, mean valid landmarks,
mean reprojection error, invalid-geometry fraction.

Interpretation: motion error grows with separation. This is what justifies the 20 ms hard limit and
the 10 ms warning threshold, and it lets an operator see the cost of a bad clock sync.

## Reporting rules used throughout

* No number is presented as a physical-validation result unless it was measured on physical devices.
* Experiments that need hardware the CI runner does not have are marked as unverified in the final
  report, not estimated.
* Automated tests use `SyntheticStereo`, which generates a known 3D hand and projects it through a
  known rig; those tests validate the *implementation* (does triangulation recover the ground
  truth?), not the *hardware*.
