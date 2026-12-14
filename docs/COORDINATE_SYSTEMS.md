# Coordinate systems, units and conventions

Everything in HandTrace is expressed in one of four frames. Mixing them up is the fastest way to
produce plausible-looking nonsense, so each one is defined explicitly here and named explicitly in
the dataset.

## 1. Image frame (2D, per camera)

* Analysis image = the camera image after rotation to `Surface.ROTATION_0`.
* Landmark coordinates are **normalized image coordinates**: `x = u / width`, `y = v / height`,
  origin at the top-left corner, origin of the analysis image, range nominally `[0, 1]`.
  MediaPipe reports x/y in this form directly.
* `imageWidth`, `imageHeight` and `rotationDegrees` are stored **with every observation**, so the
  mapping back to pixels (`u = x * width`) never depends on current app settings.
* Pixels are converted with the calibrated intrinsics; the detector's coordinates are undistorted
  before triangulation, so no radial distortion survives into the 3D stage.

## 2. Camera frame (3D, metres in OpenCV terms, millimetres in HandTrace)

HandTrace uses **millimetres** for every metric length, so calibration object points, camera
translations and triangulated points share one scale (the checkerboard square size).

OpenCV camera convention is kept, because that is what `calibrateCamera`/`stereoCalibrate` return:

* `x` right, `y` down, `z` forward along the optical axis.
* A point `X_cam` projects as `x_img = K [R|t] X_world`.

## 3. Stereo world frame

The stereo world frame **is the primary (tablet) camera optical frame at calibration time**
(`P2 = K2 [R|t]`, `P1 = K1 [I|0]`). Consequences:

* The primary camera pose is the identity; all 3D points are in tablet-camera coordinates.
* `z` is always the depth in front of the tablet, so "closer to the tablet" means smaller `z`.
* Because the frame is attached to a camera, a rigidly re-mounted tablet with a new calibration
  produces a different world frame. The dataset records the calibration id, so two recordings are
  only directly comparable when they share a calibration.

## 4. Hand frame (per frame, derived)

Built from the reconstructed points (never from 2D-only landmarks):

* origin = wrist (landmark 0)
* `x` = towards the little finger
* `y` = towards the fingertips (wrist → middle MCP)
* `z` = palm normal, right-handed (`x × y = z`)
* minimum 3 support points; if the required landmarks are not valid the hand frame is `null` and
  joint angles are reported as unavailable rather than guessed.

## 5. Time

* `captureTimestampNs` comes from the camera (`ImageInfo.getTimestamp()`), falling back to the
  frame-receipt time; the source is recorded as `FRAME_RECEIPT_MONOTONIC` when that fallback is used.
* The **common timeline** is the tablet's `SystemClock.elapsedRealtimeNanos()` base. Phone timestamps
  are corrected by the estimated clock offset; arrival time is never used as capture time.
* Every frame stores its separation (`|t_primary - t_secondary|`) and the clock-sync uncertainty
  bound; both travel with the data.
* Units: nanoseconds for timestamps and separations, milliseconds in the UI.

## 6. Angles

Handedness is decided by MediaPipe and reported per observation; the phone's front camera flips it
(as does the mirrored preview). Angles are degrees. Two conventions exist and are labelled in the
dataset — see [JOINT_ANGLES.md](JOINT_ANGLES.md).

## 7. Symbols used in the UI and dataset

| Symbol | Meaning |
| --- | --- |
| `separation` | absolute difference of the two corrected capture timestamps |
| `sync uncertainty` | max RTT/2 plus the drift bound; a *bound*, not a standard deviation |
| `reprojection px` | residual in the image after projecting the triangulated point back |
| `ray angle` | angle between the two viewing rays; small angles make depth poorly conditioned |
| `baseline` | distance between the two camera centres, from the stereo calibration |
