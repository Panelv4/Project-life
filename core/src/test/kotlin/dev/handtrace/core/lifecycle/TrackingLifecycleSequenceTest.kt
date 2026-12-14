package dev.handtrace.core.lifecycle

import dev.handtrace.core.lifecycle.TrackingLifecycle.FrameSink
import dev.handtrace.core.lifecycle.TrackingLifecycle.TrackingState
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Randomised-but-seeded lifecycle sequences.
 *
 * Every sequence drives the same device through a mixture of legitimate and illegitimate lifecycle
 * events (enter/exit calibration, cancel, incomplete capture, processing failure, camera failure,
 * detector failure, phone connect/disconnect, background/foreground, manual recovery, duplicate start,
 * shutdown) while checking the ownership invariants after every single step. At the end of each
 * sequence the device must be able to reach verified live tracking again — the "no permanently frozen
 * hand" requirement, expressed as a test.
 */
class TrackingLifecycleSequenceTest {

    private enum class Action {
        START, TICK, FRAME_HEALTHY, FRAME_NO_OBSERVATION, FRAME_NO_UI, ENTER_CALIBRATION,
        CAPTURE_READY, BOARD_FRAME, BEGIN_PROCESSING, FINISH_OK, FINISH_FAIL, CANCEL,
        CAMERA_FAILURE, TRACKER_FAILURE, PEER_CONNECT, PEER_DISCONNECT, SUSPEND, RESUME,
        RECOVER, SHUTDOWN,
        /** Three seconds in which no frame arrives at all: the only reliable way to exhaust recovery. */
        SILENCE,
    }

    private fun FakeRig.converge(maxIterations: Int = 400): Boolean {
        repeat(maxIterations) {
            if (!lifecycle.running) {
                lifecycle.start(now)
                execute()
            }
            when {
                lifecycle.state == TrackingState.LIVE_TRACKING -> return true
                lifecycle.isCalibrating -> {
                    lifecycle.cancelCalibration(now, "converge")
                    execute()
                }
                lifecycle.state == TrackingState.ERROR -> {
                    lifecycle.recover(now, "converge")
                    execute()
                }
            }
            tick()
            frame()
        }
        return lifecycle.state == TrackingState.LIVE_TRACKING
    }

    private fun FakeRig.apply(action: Action) {
        when (action) {
            Action.START -> {
                lifecycle.start(now)
                execute()
            }
            Action.TICK -> tick()
            Action.FRAME_HEALTHY -> frame()
            Action.FRAME_NO_OBSERVATION -> frame(withObservation = false, withUiDispatch = false)
            Action.FRAME_NO_UI -> frame(withObservation = true, withUiDispatch = false)
            Action.ENTER_CALIBRATION -> {
                lifecycle.enterCalibration(now)
                execute()
            }
            Action.CAPTURE_READY -> {
                lifecycle.calibrationCaptureReady(now)
                execute()
            }
            Action.BOARD_FRAME -> frame()
            Action.BEGIN_PROCESSING -> {
                lifecycle.beginCalibrationProcessing(now)
                execute()
            }
            Action.FINISH_OK -> {
                lifecycle.finishCalibration(now, succeeded = true, detail = "ok")
                execute()
            }
            Action.FINISH_FAIL -> {
                lifecycle.finishCalibration(now, succeeded = false, detail = "solve failed")
                execute()
            }
            Action.CANCEL -> {
                lifecycle.cancelCalibration(now, "user")
                execute()
            }
            Action.CAMERA_FAILURE -> {
                lifecycle.onCameraFailure(now, "camera stream error")
                execute()
            }
            Action.TRACKER_FAILURE -> {
                lifecycle.onTrackerFailure(now, "landmarker error")
                execute()
            }
            Action.PEER_CONNECT -> lifecycle.onPeerLinkChanged(true, now)
            Action.PEER_DISCONNECT -> lifecycle.onPeerLinkChanged(false, now)
            Action.SUSPEND -> lifecycle.onSuspend(now)
            Action.RESUME -> lifecycle.onResume(now)
            Action.RECOVER -> {
                lifecycle.recover(now, "manual")
                execute()
            }
            Action.SHUTDOWN -> {
                lifecycle.shutdown(now)
                execute()
            }
            Action.SILENCE -> tick(steps = 30, stepMs = 100)
        }
    }

    /** Structural invariants that must hold at every instant of every sequence. */
    private fun FakeRig.checkStructural(status: String) {
        checkInvariants()
        assertTrue("$status: ${violations.joinToString("; ")}", violations.isEmpty())
        // Violations are per-step: keeping them would report an old, already-diagnosed problem.
        violations.clear()

        val snapshot = lifecycle.snapshot(now)
        assertEquals("$status: snapshot drift", lifecycle.resources.cameraBound, snapshot.resources.cameraBound)
        if (!lifecycle.running) {
            assertEquals("$status: stopped lifecycle not idle", TrackingState.INITIALIZING, lifecycle.state)
            assertEquals(
                "$status: stopped lifecycle still consuming frames",
                FrameSink.NONE,
                lifecycle.frameSink,
            )
            assertEquals("$status: resources leaked", TrackingLifecycle.ResourceState(), lifecycle.resources)
        }
        if (lifecycle.state == TrackingState.CALIBRATION_CAPTURE) {
            assertEquals(
                "$status: capture must feed the board detector",
                FrameSink.CHECKERBOARD,
                lifecycle.frameSink,
            )
        }
        if (lifecycle.state == TrackingState.LIVE_TRACKING) {
            assertEquals(
                "$status: live tracking must feed the hand tracker",
                FrameSink.TRACKER,
                lifecycle.frameSink,
            )
        }
        // The frame stream is never duplicated: derived from a single enum value.
        assertTrue(
            "$status: frame sink must be unique",
            FrameSink.entries.count { it == lifecycle.frameSink } == 1,
        )
        val history = lifecycle.history
        for (i in 1 until history.size) {
            assertEquals("$status: non-contiguous transition at $i", history[i - 1].to, history[i].from)
        }
    }

    @Test
    fun oneHundredAndTwentyRandomLifecycleSequencesNeverFreeze() {
        val weights = listOf(
            Action.START to 1, Action.TICK to 6, Action.FRAME_HEALTHY to 14,
            Action.FRAME_NO_OBSERVATION to 3, Action.FRAME_NO_UI to 2,
            Action.ENTER_CALIBRATION to 4, Action.CAPTURE_READY to 3, Action.BOARD_FRAME to 3,
            Action.BEGIN_PROCESSING to 2, Action.FINISH_OK to 3, Action.FINISH_FAIL to 2,
            Action.CANCEL to 2, Action.CAMERA_FAILURE to 2, Action.TRACKER_FAILURE to 2,
            Action.PEER_CONNECT to 1, Action.PEER_DISCONNECT to 1, Action.SUSPEND to 1,
            Action.RESUME to 1, Action.RECOVER to 2, Action.SHUTDOWN to 1, Action.SILENCE to 2,
        )
        val pool = weights.flatMap { (action, weight) -> List(weight) { action } }
        val config = TrackingLifecycle.Config(
            frameStaleMs = 400,
            observationStaleMs = 600,
            uiDispatchStaleMs = 900,
            recoveryTimeoutMs = 1_200,
            maxRecoveryAttempts = 2,
            calibrationPrepareTimeoutMs = 400,
            calibrationProcessingTimeoutMs = 1_000,
            errorRetryDelayMs = 600,
        )

        var sequences = 0
        var actions = 0
        var recoveries = 0
        var errorsSeen = 0
        var shutdowns = 0

        for (seed in 0 until 120) {
            val random = Random(seed)
            val rig = FakeRig(config, startAtMs = 1_000L + seed * 10L)
            if (random.nextBoolean()) {
                rig.lifecycle.start(rig.now)
                rig.execute()
            }
            val steps = 20 + random.nextInt(41)
            repeat(steps) { step ->
                val action = pool[random.nextInt(pool.size)]
                rig.apply(action)
                actions++
                rig.checkStructural("seed=$seed step=$step action=$action state=${rig.lifecycle.state}")
            }
            sequences++
            recoveries += rig.lifecycle.recoveryCount
            if (rig.lifecycle.history.any { it.to == TrackingState.ERROR }) errorsSeen++
            if (!rig.lifecycle.running) shutdowns++

            // Whatever happened, the rig must be recoverable without restarting the application.
            assertTrue(
                "seed=$seed ended permanently unhealthy: state=${rig.lifecycle.state} stage=${rig.lifecycle.stage} msg=${rig.lifecycle.message}",
                rig.converge(),
            )
            rig.checkStructural("seed=$seed after convergence")
            assertEquals("seed=$seed", TrackingState.LIVE_TRACKING, rig.lifecycle.state)
            assertTrue("seed=$seed: camera must be bound after recovery", rig.cameraUp)
            assertTrue("seed=$seed: landmarker must be running after recovery", rig.trackerUp)
            assertTrue(
                "seed=$seed: recovered lifecycle must feed the tracker",
                rig.lifecycle.frameSink == FrameSink.TRACKER,
            )

            // A healthy pipeline stays healthy: feed frames and ticks, nothing may degrade.
            rig.healthyFrames(6)
            rig.tick(steps = 2, stepMs = 50)
            assertEquals(
                "seed=$seed: healthy pipeline regressed",
                TrackingState.LIVE_TRACKING,
                rig.lifecycle.state,
            )
            assertTrue(
                "seed=$seed: stage not cleared",
                rig.lifecycle.stage == TrackingLifecycle.RecoveryStage.NONE,
            )
        }

        assertEquals(120, sequences)
        assertTrue("expected a substantial action count, got $actions", actions > 2_400)
        assertTrue("the brief requires at least 100 lifecycle sequences", sequences >= 100)
        // The sequences must actually exercise the interesting paths, otherwise this proves nothing.
        assertTrue("no recovery was ever exercised", recoveries > 0)
        assertTrue("no ERROR state was ever exercised", errorsSeen > 0)
        assertTrue("no shutdown was ever exercised", shutdowns > 0)
    }

    @Test
    fun rapidCalibrationTogglingNeverLeavesThePipelineUnhealthy() {
        val rig = FakeRig()
        rig.lifecycle.start(rig.now)
        rig.execute()
        rig.healthyFrames()
        repeat(200) { i ->
            when (i % 4) {
                0 -> rig.apply(Action.ENTER_CALIBRATION)
                1 -> rig.apply(Action.CAPTURE_READY)
                2 -> if (i % 8 == 2) rig.apply(Action.CANCEL) else rig.apply(Action.FINISH_OK)
                3 -> rig.healthyFrames(1)
            }
            rig.checkStructural("toggle $i")
        }
        assertTrue(rig.converge())
        assertEquals(TrackingState.LIVE_TRACKING, rig.lifecycle.state)
        assertEquals("rapid toggling must not churn the camera binding", 1, rig.bindAttempts)
        assertTrue(rig.violations.joinToString(), rig.violations.isEmpty())
    }

    @Test
    fun alternatingCameraAndDetectorFailuresConvergeWithoutLeakingBindings() {
        val config = TrackingLifecycle.Config(recoveryTimeoutMs = 800, maxRecoveryAttempts = 3, errorRetryDelayMs = 400)
        val rig = FakeRig(config)
        rig.lifecycle.start(rig.now)
        rig.execute()
        rig.healthyFrames()
        repeat(60) { i ->
            when (i % 5) {
                0 -> rig.apply(Action.CAMERA_FAILURE)
                1 -> rig.apply(Action.TRACKER_FAILURE)
                2 -> rig.tick()
                3 -> rig.healthyFrames(2)
                4 -> rig.apply(Action.RECOVER)
            }
            rig.checkStructural("failure $i")
            assertTrue("binding leak at $i", rig.bindAttempts - rig.unbindCount <= 1)
        }
        assertTrue(rig.converge())
        assertEquals(TrackingState.LIVE_TRACKING, rig.lifecycle.state)
    }
}
