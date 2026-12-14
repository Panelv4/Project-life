# Calibration

HandTrace needs two things before it can report 3D: intrinsics for **each** camera, and the rigid
transformation between them. Both come from a printed checkerboard and OpenCV's calibration
routines (`calibrateCamera`, `stereoCalibrate`, `stereoRectify`), called through the OpenCV Android
package.

## 1. The board

Settings → Checkerboard:

| Field | Meaning |
| --- | --- |
| Columns / rows | number of **inner** corners, i.e. OpenCV `patternSize` (a 10×7-square board is 9×6) |
| Square size | edge length in millimetres; this is the metric scale of the entire rig |

Print at 100 % scale and measure one square with callipers. A 1 % error in the square size becomes
a 1 % error in every 3D distance, and it will not show up in the reprojection error.

The target is fully configurable; the board geometry used for a calibration is stored in the
bundle, and a mismatch with the current settings produces a warning rather than silent reuse.

## 2. Collecting views

MASTER → Calibrate → *Start collecting* puts the rig in calibration mode. The tablet detects the
board on its own frames and tells the phone to switch from hand tracking to board detection
(`calibration_command` packet). Each side keeps its own views; when both sides have seen the board
within 60 ms the pair is stored as a stereo pair.

Recommended:

1. 8–20 views per camera, covering the corners of the image, 30–45° tilts, and 40–150 cm distance.
2. 6–20 simultaneous pairs for the stereo solve (more is better: `RECOMMENDED_STEREO_PAIRS = 12`).
3. Keep the board still for a moment at each pose — motion blur destroys corner accuracy.
4. Do not move either device between intrinsics and stereo capture.

## 3. Solving

* **Solve intrinsics** runs `calibrateCamera` per camera over the collected views.
* **Solve stereo** runs `stereoCalibrate` on the paired views, keeps the primary camera as the
  reference frame, and derives rectification. The resulting bundle is stored and activated
  immediately.

Quality gates (see `CalibrationValidator`): minimum 8 views / 6 pairs, RMS reprojection per camera,
stereo RMS, rotation orthonormality, mean distortion magnitude, and an estimated depth uncertainty
at 500 mm derived from `baseline`, focal length and an assumed 1 px correspondence error.

Grades are heuristic thresholds (`EXCELLENT`, `GOOD`, `ACCEPTABLE`, `POOR`, `UNUSABLE`) and are
guidance, not a guarantee.

## 4. What invalidates a calibration

The bundle stores a camera fingerprint per side: `cameraId | width x height | rotation`. Activating
a bundle whose fingerprint disagrees with the running camera configuration raises a visible warning
— intrinsics depend on resolution, lens and crop, so reuse would be wrong.

You must recalibrate if you:

* change the analysis resolution or the lens (front/back),
* move either device relative to the other,
* change the board size or the printed board.

## 5. Persistence

Calibrations are written to `filesDir/calibrations/<id>.json`. The active id is stored in
SharedPreferences. Bundles can be listed, activated and deleted from the calibration screen; the
full JSON is included with each recording as a calibration summary and the id is stored in the
session index.

## 6. If calibration fails

| Symptom | Likely cause |
| --- | --- |
| "Only N simultaneous board pairs" | the two cameras do not see the board at the same time — move it into the overlap |
| high stereo RMS | board motion blur, or the two devices were bumped between capture and solve |
| inconsistent intrinsics | too few tilts; capture views with the board at 30–45° to the optical axis |
| depth uncertainty > 30 mm @ 500 mm | short baseline and/or long focal length; increase separation or accept shallower working volume |
