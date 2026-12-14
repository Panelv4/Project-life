# Device setup

## Requirements

* Two Android devices (API 26 / Android 8.0 or newer): a tablet for MASTER, a phone for SECONDARY.
* Both on the **same** Wi-Fi network. Client isolation / guest networks block the WebSocket link and
  the UDP discovery probe; in that case use manual IP entry (and if that fails too, the network is
  the problem, not the app).
* No internet access is required at runtime. MediaPipe's `hand_landmarker.task` model is bundled in
  the APK (7.8 MB) and OpenCV is bundled as an AAR — nothing is downloaded when the app starts.

## Building and installing

```bash
# build (debug)
./gradlew :app:assembleDebug        # CI: gradle :app:assembleDebug

# install on each device
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The CI workflow (`.github/workflows/android-build.yml`) builds and tests on every push and uploads
`HandTrace-debug.apk` as an artifact. That APK is the same one produced locally.

## Physical rig

1. Mount the tablet and the phone rigidly, ideally on the same bar, with the phone 20–40° off the
   tablet's optical axis. Depth accuracy comes from the **baseline** (camera separation) and the
   convergence angle; a 20 cm baseline gives usable hand measurement at 40–70 cm.
2. Both cameras must see the same volume. Check by watching the two 2D preview overlays on the
   MASTER screen: the hand has to be inside both frames for a 3D measurement to exist.
3. Avoid direct sunlight and flickering lights; both hurt landmark confidence.
4. Lock exposure/focus behaviour is device dependent — the app requests 30 fps capture and does not
   fight the camera's own auto-exposure.

## Roles

**MASTER (tablet)**

* hosts the WebSocket server (default port 45870, shown on screen with the LAN address),
* runs hand tracking on its own camera,
* runs stereo reconstruction, filtering, kinematics, recording and all 3D visualisation,
* drives the phone's calibration mode remotely.

**SECONDARY (phone)**

* runs hand tracking locally and streams landmark observations (~1 kB/frame),
* performs the clock-synchronisation exchange,
* switches to checkerboard detection on request during calibration,
* shows its own capture/transmit rates and sync bound so the operator can see whether the link is
  healthy.

## First run checklist

1. MASTER → Calibrate → set the board geometry in Settings → capture views → solve intrinsics →
   solve stereo. Confirm the grade and baseline.
2. SECONDARY → Discover (or type the IP) → Connect. Wait until the sync bound is small (a few ms).
3. MASTER → Track: both 2D overlays should show the same hand, and "valid landmarks" should be > 0.
4. MASTER → 3D: the hand should appear rigid, roughly at the right size (compare the reported hand
   span with a ruler: palmar length is typically 90–110 mm for adults).
5. Record a short session, export, and confirm the JSON/CSV files exist.

## Troubleshooting

| Problem | Check |
| --- | --- |
| Phone cannot connect | same subnet? AP isolation? firewall? port changed in Settings? |
| Discovery finds nothing | broadcast blocked — type the IP manually |
| Sync samples stay at 0 | the WebSocket is up but the sync exchange is being dropped; check diagnostics |
| "no 3D measurements" | calibration not active, or the hand is only in one camera |
| Valid landmarks very low | cameras mounted too far apart or too close; hand outside the overlap |
| Everything drifts after a bump | recalibrate; the app cannot detect a mechanical shift on its own |
| App shows "camera error" | another app holds the camera, or the device denies CAMERA permission |
