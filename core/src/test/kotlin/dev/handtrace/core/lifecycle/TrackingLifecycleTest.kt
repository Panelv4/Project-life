package dev.handtrace.core.lifecycle

import dev.handtrace.core.lifecycle.TrackingLifecycle.LifecycleCommand as Cmd
import dev.handtrace.core.lifecycle.TrackingLifecycle.FrameSink
import dev.handtrace.core.lifecycle.TrackingLifecycle.RecoveryStage
import dev.handtrace.core.lifecycle.TrackingLifecycle.TrackingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM harness that stands in for the Android side: it executes the lifecycle's commands against fake
 * camera / landmarker / calibration resources and checks the ownership invariants after every step.
 */
class FakeRig(
    config: TrackingLifecycle.Config = TrackingLifecycle.Config(),
    startAtMs: Long = 1_000L,
) {
    val lifecycle = TrackingLifecycle(config)
    var now: Long = startAtMs

    // Fake devices -------------------------------------------------------------
    var bindAttempts = 0
    var unbindCount = 0
    var cameraUp = false
    var trackerStarts = 0
    var trackerStops = 0
    var trackerUp = false
    var collecting = false
    var peerCapturing = false
    var pipelineResets = 0
    var bindShouldFail = false
    var trackerStartShouldFail = false

    val executed = ArrayList<Cmd>()
    val violations = ArrayList<String>()

    /** Per-frame record of who consumed the frame: "tracker", "checkerboard" or "dropped". */
    val frameConsumers = ArrayList<String>()

    fun execute() {
        for (command in lifecycle.takeCommands()) {
            executed.add(command)
            when (command) {
                Cmd.BIND_CAMERA -> {
                    bindAttempts++
                    if (bindShouldFail) {
                        lifecycle.onCommandResult(command, false, now, "camera in use")
                    } else {
                        cameraUp = true
                        lifecycle.onCommandResult(command, true, now)
                    }
                }
                Cmd.UNBIND_CAMERA -> {
                    unbindCount++
                    cameraUp = false
                }
                Cmd.START_TRACKER -> {
                    trackerStarts++
                    trackerUp = if (trackerStartShouldFail) {
                        lifecycle.onCommandResult(command, false, now, "landmarker unavailable")
                        false
                    } else {
                        lifecycle.onCommandResult(command, true, now)
                        true
                    }
                }
                Cmd.RESTART_TRACKER -> {
                    trackerStops++
                    trackerStarts++
                    trackerUp = !trackerStartShouldFail
                    if (trackerStartShouldFail) {
                        lifecycle.onCommandResult(Cmd.START_TRACKER, false, now, "landmarker unavailable")
                    }
                }
                Cmd.STOP_TRACKER -> {
                    trackerStops++
                    trackerUp = false
                }
                Cmd.START_CALIBRATION_COLLECTION -> collecting = true
                Cmd.STOP_CALIBRATION_COLLECTION -> collecting = false
                Cmd.NOTIFY_PEER_CAPTURE -> peerCapturing = true
                Cmd.NOTIFY_PEER_IDLE -> peerCapturing = false
                Cmd.RESET_PIPELINE -> pipelineResets++
            }
        }
        checkInvariants()
    }

    fun checkInvariants() {
        if (bindAttempts - unbindCount > 1) violations += "more than one camera binding at $now"
        if (lifecycle.resources.cameraBound != cameraUp && lifecycle.peekCommands().isEmpty()) {
            // Only meaningful when no command is queued: resources must mirror reality.
            violations += "camera state mismatch (machine=${lifecycle.resources.cameraBound}, device=$cameraUp) at $now"
        }
        if (collecting && !lifecycle.isCalibrating) {
            violations += "collecting board views while in ${lifecycle.state} at $now"
        }
        if (lifecycle.frameSink == FrameSink.CHECKERBOARD && !collecting) {
            violations += "checkerboard sink without an active collection session at $now"
        }
        if (collecting && lifecycle.frameSink == FrameSink.TRACKER) {
            violations += "board collection alive while frames go to the tracker at $now"
        }
        if (!lifecycle.running && (cameraUp || trackerUp || collecting || peerCapturing)) {
            violations += "resources alive after shutdown at $now"
        }
    }

    // Driving ------------------------------------------------------------------
    fun advance(ms: Long) {
        now += ms
    }

    fun start(): Boolean {
        val started = lifecycle.start(now)
        execute()
        return started
    }

    fun tick(steps: Int = 1, stepMs: Long = 100L) {
        repeat(steps) {
            advance(stepMs)
            lifecycle.tick(now)
            execute()
        }
    }

    /**
     * One analysis frame, routed exactly the way the controller routes it — and preceded by the
     * watchdog tick the controller's monitor runs independently (every 100 ms; 33 ms here, which is
     * a stricter cadence than the app and therefore a stronger test).
     */
    fun frame(withObservation: Boolean = true, withUiDispatch: Boolean = true) {
        advance(33)
        lifecycle.tick(now)
        execute()
        val sink = lifecycle.frameSink
        when (sink) {
            FrameSink.TRACKER -> {
                frameConsumers += "tracker"
                lifecycle.onFrame(now)
                if (withObservation) {
                    lifecycle.onObservation(now)
                    if (withUiDispatch) lifecycle.onUiDispatch(now)
                }
            }
            FrameSink.CHECKERBOARD -> {
                frameConsumers += "checkerboard"
                lifecycle.onFrame(now)
            }
            FrameSink.NONE -> {
                frameConsumers += "dropped"
                lifecycle.onFrame(now)
            }
        }
        execute()
    }

    fun frames(count: Int, withObservation: Boolean = true, withUiDispatch: Boolean = true) {
        repeat(count) { frame(withObservation, withUiDispatch) }
    }

    /** A fully healthy second of tracking. */
    fun healthyFrames(count: Int = 12) = frames(count)

    fun commandCount(command: Cmd): Int = executed.count { it == command }
}

/** Convenience: drive the rig until the lifecycle leaves the given state or the budget runs out. */
private fun FakeRig.driveUntilHealthy(maxSteps: Int = 120): Boolean {
    repeat(maxSteps) {
        if (lifecycle.state == TrackingState.LIVE_TRACKING) return true
        tick()
        if (lifecycle.state == TrackingState.TRACKING_RECOVERY) healthyFrames(1)
    }
    return lifecycle.state == TrackingState.LIVE_TRACKING
}

class TrackingLifecycleTest {

    @Test
    fun startBindsCameraAndTrackerExactlyOnce() {
        val rig = FakeRig()
        assertTrue(rig.start())
        assertEquals(TrackingState.LIVE_TRACKING, rig.lifecycle.state)
        assertEquals("one camera binding", 1, rig.bindAttempts)
        assertEquals("one landmarker", 1, rig.trackerStarts)
        assertTrue(rig.cameraUp && rig.trackerUp)
        assertEquals(FrameSink.TRACKER, rig.lifecycle.frameSink)
        assertTrue(rig.violations.joinToString(), rig.violations.isEmpty())
    }

    @Test
    fun duplicateStartNeverRebindsAnything() {
        val rig = FakeRig()
        rig.start()
        assertEquals(1, rig.bindAttempts)
        repeat(5) { assertFalse(rig.lifecycle.start(rig.now)) }
        rig.execute()
        assertEquals("duplicate start must not rebind the camera", 1, rig.bindAttempts)
        assertEquals("duplicate start must not recreate the landmarker", 1, rig.trackerStarts)
        assertEquals(5, rig.lifecycle.duplicateStarts)
    }

    @Test
    fun exitCalibrationAlwaysRestoresLiveTracking() {
        // 50 enter/exit cycles: the regression this class exists for.
        val rig = FakeRig()
        rig.start()
        rig.healthyFrames()
        repeat(50) { cycle ->
            assertTrue("cycle $cycle enter", rig.lifecycle.enterCalibration(rig.now))
            rig.execute()
            assertEquals(TrackingState.CALIBRATION_PREPARATION, rig.lifecycle.state)
            assertEquals("no double consumption while switching", FrameSink.NONE, rig.lifecycle.frameSink)

            rig.advance(50)
            rig.lifecycle.calibrationCaptureReady(rig.now)
            rig.execute()
            assertEquals(TrackingState.CALIBRATION_CAPTURE, rig.lifecycle.state)
            repeat(3) {
                rig.frame()
                assertEquals("frames must reach the board detector", "checkerboard", rig.frameConsumers.last())
            }

            rig.lifecycle.finishCalibration(rig.now, succeeded = true, detail = "cycle $cycle")
            rig.execute()
            assertEquals(TrackingState.TRACKING_RECOVERY, rig.lifecycle.state)

            rig.healthyFrames(6)
            assertEquals("cycle $cycle did not recover", TrackingState.LIVE_TRACKING, rig.lifecycle.state)
            assertEquals(RecoveryStage.NONE, rig.lifecycle.stage)
            assertEquals("calibration must not rebind the camera", 1, rig.bindAttempts)
            assertTrue(rig.cameraUp && rig.trackerUp)
        }
        assertTrue(rig.violations.joinToString(), rig.violations.isEmpty())
        assertTrue(rig.lifecycle.history.count { it.to == TrackingState.LIVE_TRACKING } >= 50)
    }

    @Test
    fun cancelledCalibrationReturnsToTracking() {
        val rig = FakeRig()
        rig.start()
        rig.healthyFrames()
        rig.lifecycle.enterCalibration(rig.now)
        rig.execute()
        rig.advance(20)
        rig.lifecycle.calibrationCaptureReady(rig.now)
        rig.execute()
        assertTrue(rig.collecting)

        assertTrue(rig.lifecycle.cancelCalibration(rig.now, "user cancelled"))
        rig.execute()
        assertFalse("board collection must stop on cancel", rig.collecting)
        assertFalse("phone must be told to stop capturing", rig.peerCapturing)
        assertTrue("cancel must restore tracking, state=${rig.lifecycle.state}", rig.driveUntilHealthy())
        assertEquals("cancel must not touch the camera binding", 1, rig.bindAttempts)
        assertTrue(rig.violations.joinToString(), rig.violations.isEmpty())
    }

    @Test
    fun incompleteCalibrationStillResumesTracking() {
        val rig = FakeRig()
        rig.start()
        rig.healthyFrames()
        rig.lifecycle.enterCalibration(rig.now)
        rig.execute()
        rig.advance(10)
        rig.lifecycle.calibrationCaptureReady(rig.now)
        rig.execute()
        rig.frame() // one lone board view
        rig.lifecycle.finishCalibration(rig.now, succeeded = false, detail = "only 1 of 8 required views")
        rig.execute()
        assertTrue(rig.driveUntilHealthy())
        assertTrue(
            "the calibration outcome must survive recovery: '${rig.lifecycle.lastOutcome}'",
            rig.lifecycle.lastOutcome.contains("1 of 8"),
        )
        assertTrue(rig.violations.joinToString(), rig.violations.isEmpty())
    }

    @Test
    fun calibrationProcessingFailureDoesNotStrandThePipeline() {
        val rig = FakeRig()
        rig.start()
        rig.healthyFrames()
        rig.lifecycle.enterCalibration(rig.now)
        rig.execute()
        rig.advance(10)
        rig.lifecycle.calibrationCaptureReady(rig.now)
        rig.execute()
        rig.frame()
        assertTrue(rig.lifecycle.beginCalibrationProcessing(rig.now))
        rig.execute()
        assertEquals(TrackingState.CALIBRATION_PROCESSING, rig.lifecycle.state)
        assertEquals(FrameSink.NONE, rig.lifecycle.frameSink)

        rig.advance(400)
        rig.lifecycle.finishCalibration(rig.now, succeeded = false, detail = "solve failed: degenerate geometry")
        rig.execute()
        assertTrue("state=${rig.lifecycle.state}", rig.driveUntilHealthy())
        assertTrue(
            "the solve failure must stay visible after recovery: '${rig.lifecycle.lastOutcome}'",
            rig.lifecycle.lastOutcome.contains("degenerate"),
        )
    }

    @Test
    fun processingTimeoutEndsInErrorAndRecovers() {
        val config = TrackingLifecycle.Config(calibrationProcessingTimeoutMs = 1_000, errorRetryDelayMs = 500)
        val rig = FakeRig(config)
        rig.start()
        rig.healthyFrames()
        rig.lifecycle.enterCalibration(rig.now)
        rig.execute()
        rig.advance(10)
        rig.lifecycle.calibrationCaptureReady(rig.now)
        rig.execute()
        rig.lifecycle.beginCalibrationProcessing(rig.now)
        rig.execute()

        rig.tick(steps = 12, stepMs = 100)
        assertEquals(TrackingState.ERROR, rig.lifecycle.state)
        assertEquals(RecoveryStage.CALIBRATION_PROCESSING, rig.lifecycle.stage)
        assertTrue(rig.lifecycle.message, rig.lifecycle.message.contains("did not finish"))

        rig.tick(steps = 6, stepMs = 100)
        assertTrue("automatic retry must leave ERROR, state=${rig.lifecycle.state}", rig.driveUntilHealthy())
    }

    @Test
    fun cameraStallIsDetectedAndRebinds() {
        val rig = FakeRig()
        rig.start()
        rig.healthyFrames()
        val bindsBefore = rig.bindAttempts

        // Frames stop: 1.5 s of nothing (device went to sleep, session released, surface lost…).
        rig.tick(steps = 15, stepMs = 100)
        assertEquals(TrackingState.TRACKING_RECOVERY, rig.lifecycle.state)
        assertEquals(RecoveryStage.CAMERA_FRAMES, rig.lifecycle.stage)
        assertFalse(rig.lifecycle.mayFeedCheckerboard)
        assertEquals("recovery must rebind the camera", bindsBefore + 1, rig.bindAttempts)
        assertTrue("recovery must re-arm the tracker", rig.trackerUp)

        rig.healthyFrames()
        assertEquals(
            "recovery must complete once frames flow",
            TrackingState.LIVE_TRACKING,
            rig.lifecycle.state,
        )
        assertTrue(rig.violations.joinToString(), rig.violations.isEmpty())
    }

    @Test
    fun detectorStallIsDetectedWithoutRebindingTheCamera() {
        val rig = FakeRig()
        rig.start()
        rig.healthyFrames()
        val bindsBefore = rig.bindAttempts
        val startsBefore = rig.trackerStarts

        // Frames keep arriving, the detector produces nothing: the exact "frozen hand" symptom.
        rig.frames(40, withObservation = false, withUiDispatch = false)
        assertEquals(TrackingState.TRACKING_RECOVERY, rig.lifecycle.state)
        assertEquals(RecoveryStage.DETECTOR_OBSERVATIONS, rig.lifecycle.stage)
        assertEquals("the landmarker must be recreated", startsBefore + 1, rig.trackerStarts)
        assertEquals("a detector stall must not rebind the camera", bindsBefore, rig.bindAttempts)

        rig.healthyFrames()
        assertEquals(TrackingState.LIVE_TRACKING, rig.lifecycle.state)
    }

    @Test
    fun uiStallIsDetectedAndNamed() {
        val rig = FakeRig()
        rig.start()
        rig.healthyFrames()
        rig.frames(60, withObservation = true, withUiDispatch = false)
        assertEquals(TrackingState.TRACKING_RECOVERY, rig.lifecycle.state)
        assertEquals(RecoveryStage.UI_DISPATCH, rig.lifecycle.stage)
        rig.healthyFrames()
        assertEquals(TrackingState.LIVE_TRACKING, rig.lifecycle.state)
    }

    @Test
    fun recoveryFailureEndsInErrorNamingTheStage() {
        val config = TrackingLifecycle.Config(recoveryTimeoutMs = 300, maxRecoveryAttempts = 2, errorRetryDelayMs = 100_000)
        val rig = FakeRig(config)
        rig.start()
        rig.healthyFrames()

        // Frames never come back.
        rig.tick(steps = 40, stepMs = 100)
        assertEquals(TrackingState.ERROR, rig.lifecycle.state)
        assertEquals(RecoveryStage.CAMERA_FRAMES, rig.lifecycle.stage)
        assertTrue(rig.lifecycle.message, rig.lifecycle.message.contains("recovery failed"))
        assertTrue(rig.lifecycle.snapshot(rig.now).lastFrameAgeMs > 1_000)
        // The failure is never silent: the stage is exposed for the UI.
        assertEquals(RecoveryStage.CAMERA_FRAMES, rig.lifecycle.snapshot(rig.now).stage)
    }

    @Test
    fun failedCameraBindIsALifecycleEvent() {
        val rig = FakeRig()
        rig.start()
        rig.healthyFrames()
        rig.bindShouldFail = true
        rig.tick(steps = 20, stepMs = 100)
        assertEquals(RecoveryStage.CAMERA_FRAMES, rig.lifecycle.stage)
        assertTrue(rig.lifecycle.message, rig.lifecycle.message.contains("camera"))
        // Once the camera is free again, recovery succeeds without restarting the app.
        rig.bindShouldFail = false
        assertTrue(rig.lifecycle.recover(rig.now, "camera released"))
        rig.execute()
        assertTrue("state=${rig.lifecycle.state}", rig.driveUntilHealthy(maxSteps = 300))
        assertTrue(rig.cameraUp)
    }

    @Test
    fun backgroundAndForegroundReArmTheWatchdog() {
        val rig = FakeRig()
        rig.start()
        rig.healthyFrames()

        // In the background the watchdog must not fight the system (no spurious recovery).
        rig.lifecycle.onSuspend(rig.now)
        rig.tick(steps = 100, stepMs = 100)
        assertEquals(TrackingState.LIVE_TRACKING, rig.lifecycle.state)
        assertTrue(rig.lifecycle.suspended)

        // Coming back: if the camera session is gone, recovery is triggered without any user action.
        rig.lifecycle.onResume(rig.now)
        rig.tick(steps = 12, stepMs = 100)
        assertEquals(TrackingState.TRACKING_RECOVERY, rig.lifecycle.state)
        rig.healthyFrames()
        assertEquals(TrackingState.LIVE_TRACKING, rig.lifecycle.state)
        assertTrue(rig.violations.joinToString(), rig.violations.isEmpty())
    }

    @Test
    fun phoneDisconnectKeepsLocalPipelineHealthyAndSaysSo() {
        val rig = FakeRig()
        rig.start()
        rig.lifecycle.onPeerLinkChanged(true, rig.now)
        rig.healthyFrames()

        rig.lifecycle.onPeerLinkChanged(false, rig.now)
        // Framing continues locally: no recovery storm.
        rig.healthyFrames(10)
        assertEquals(TrackingState.LIVE_TRACKING, rig.lifecycle.state)
        assertTrue(rig.lifecycle.message, rig.lifecycle.message.contains("phone disconnected"))

        rig.lifecycle.onPeerLinkChanged(true, rig.now)
        rig.healthyFrames(10)
        assertEquals(TrackingState.LIVE_TRACKING, rig.lifecycle.state)
    }

    @Test
    fun cameraFailureDuringCalibrationAbortsItInsteadOfFreezing() {
        val rig = FakeRig()
        rig.start()
        rig.healthyFrames()
        rig.lifecycle.enterCalibration(rig.now)
        rig.execute()
        rig.advance(10)
        rig.lifecycle.calibrationCaptureReady(rig.now)
        rig.execute()
        assertTrue(rig.collecting)

        rig.tick(steps = 12, stepMs = 100) // no frames while collecting
        assertFalse("collection must stop when the camera dies", rig.collecting)
        assertFalse("the phone must be told to stop capturing", rig.peerCapturing)
        assertEquals(TrackingState.TRACKING_RECOVERY, rig.lifecycle.state)
        assertEquals(RecoveryStage.CAMERA_FRAMES, rig.lifecycle.stage)

        rig.healthyFrames()
        assertEquals(TrackingState.LIVE_TRACKING, rig.lifecycle.state)
        assertTrue(rig.violations.joinToString(), rig.violations.isEmpty())
    }

    @Test
    fun framesAreNeverConsumedByBothPipelines() {
        val rig = FakeRig()
        rig.start()
        rig.healthyFrames(3)
        rig.lifecycle.enterCalibration(rig.now)
        rig.execute()
        repeat(5) { rig.frame() }        // preparation: nobody consumes
        rig.lifecycle.calibrationCaptureReady(rig.now)
        rig.execute()
        repeat(5) { rig.frame() }        // capture: checkerboard only
        rig.lifecycle.finishCalibration(rig.now, succeeded = true)
        rig.execute()
        repeat(5) { rig.frame() }        // recovery: tracker only

        val consumers = rig.frameConsumers
        assertEquals(listOf("tracker"), consumers.subList(0, 3).distinct())
        assertEquals("preparation must not feed anyone", listOf("dropped"), consumers.subList(3, 8).distinct())
        assertEquals(listOf("checkerboard"), consumers.subList(8, 13).distinct())
        assertEquals(listOf("tracker"), consumers.subList(13, 18).distinct())
    }

    @Test
    fun recoveryWorksFromEveryStage() {
        for (stage in RecoveryStage.entries) {
            val rig = FakeRig(TrackingLifecycle.Config(errorRetryDelayMs = 60_000))
            rig.start()
            rig.healthyFrames()
            when (stage) {
                RecoveryStage.NONE -> Unit
                RecoveryStage.CAMERA_FRAMES -> rig.lifecycle.onCameraFailure(rig.now, "test")
                RecoveryStage.DETECTOR_OBSERVATIONS -> rig.lifecycle.onTrackerFailure(rig.now, "test")
                RecoveryStage.UI_DISPATCH -> {
                    rig.frames(60, withObservation = true, withUiDispatch = false)
                }
                RecoveryStage.CALIBRATION_PROCESSING -> {
                    rig.lifecycle.enterCalibration(rig.now)
                    rig.execute()
                    rig.advance(10)
                    rig.lifecycle.calibrationCaptureReady(rig.now)
                    rig.execute()
                    rig.lifecycle.beginCalibrationProcessing(rig.now)
                    rig.execute()
                    rig.tick(steps = 300, stepMs = 100)
                }
            }
            rig.execute()
            assertTrue("recover() must be accepted from $stage", rig.lifecycle.recover(rig.now, "manual"))
            rig.execute()
            assertTrue(
                "manual recovery from ${stage} did not reach live tracking (state=${rig.lifecycle.state}, stage=${rig.lifecycle.stage})",
                rig.driveUntilHealthy(maxSteps = 400),
            )
            assertTrue("$stage: ${rig.violations.joinToString()}", rig.violations.isEmpty())
        }
    }

    @Test
    fun calibrationCannotBeEnteredFromError() {
        val rig = FakeRig(TrackingLifecycle.Config(recoveryTimeoutMs = 200, maxRecoveryAttempts = 1, errorRetryDelayMs = 60_000))
        rig.start()
        rig.healthyFrames()
        rig.tick(steps = 40, stepMs = 100)
        assertEquals(TrackingState.ERROR, rig.lifecycle.state)
        assertFalse("calibration from ERROR would hide the failure", rig.lifecycle.enterCalibration(rig.now))
        rig.execute()
        assertFalse(rig.collecting)
    }

    @Test
    fun invalidTransitionsAreIgnoredAndCounted() {
        val rig = FakeRig()
        rig.start()
        rig.healthyFrames()
        rig.lifecycle.calibrationCaptureReady(rig.now)      // not in preparation
        rig.lifecycle.finishCalibration(rig.now, true)      // not calibrating
        rig.lifecycle.cancelCalibration(rig.now)            // not calibrating
        rig.execute()
        assertTrue(rig.lifecycle.ignoredEventCount >= 3)
        assertEquals(TrackingState.LIVE_TRACKING, rig.lifecycle.state)
        assertEquals(1, rig.bindAttempts)
    }

    @Test
    fun shutdownReleasesEveryResource() {
        val rig = FakeRig()
        rig.start()
        rig.healthyFrames()
        rig.lifecycle.enterCalibration(rig.now)
        rig.execute()
        rig.advance(10)
        rig.lifecycle.calibrationCaptureReady(rig.now)
        rig.execute()
        assertTrue(rig.collecting && rig.peerCapturing)

        rig.lifecycle.shutdown(rig.now)
        rig.execute()
        assertFalse("camera must be unbound", rig.cameraUp)
        assertFalse("landmarker must be closed", rig.trackerUp)
        assertFalse("collection must stop", rig.collecting)
        assertFalse("phone must be released", rig.peerCapturing)
        assertEquals(TrackingState.INITIALIZING, rig.lifecycle.state)
        assertFalse(rig.lifecycle.running)
        assertTrue(rig.lifecycle.takeCommands().isEmpty())

        // Shutdown twice is a no-op, and restarting afterwards works from a clean slate.
        rig.lifecycle.shutdown(rig.now)
        rig.execute()
        assertTrue(rig.violations.joinToString(), rig.violations.isEmpty())
        assertTrue(rig.start())
        assertEquals("restart binds the camera once more", 2, rig.bindAttempts)
        assertTrue(rig.cameraUp && rig.trackerUp)
    }

    @Test
    fun historyIsAContiguousLogOfRealTransitions() {
        val rig = FakeRig()
        rig.start()
        rig.healthyFrames()
        rig.lifecycle.enterCalibration(rig.now)
        rig.execute()
        rig.advance(10)
        rig.lifecycle.calibrationCaptureReady(rig.now)
        rig.execute()
        rig.lifecycle.cancelCalibration(rig.now)
        rig.execute()
        rig.healthyFrames()

        val history = rig.lifecycle.history
        assertTrue(history.size >= 5)
        for (i in 1 until history.size) {
            assertEquals("transition $i is not contiguous", history[i - 1].to, history[i].from)
        }
        assertEquals(TrackingState.INITIALIZING, history.first().from)
        assertEquals(TrackingState.LIVE_TRACKING, history.last().to)
        assertTrue(history.all { it.atMs >= 0 })
    }
}
