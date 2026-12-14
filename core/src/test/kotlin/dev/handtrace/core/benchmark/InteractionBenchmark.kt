package dev.handtrace.core.benchmark

import dev.handtrace.core.environment.EnvironmentInput
import dev.handtrace.core.environment.VirtualEnvironment
import dev.handtrace.core.interaction.FingertipId
import dev.handtrace.core.interaction.HandPose
import dev.handtrace.core.interaction.InteractionEvent
import dev.handtrace.core.math.Quaternion
import dev.handtrace.core.math.Vec3
import dev.handtrace.core.model.Finger
import dev.handtrace.core.piano.PianoTool
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Measurement harness for the interaction path (requirement: an honest benchmark, no invented numbers).
 *
 * What this measures, precisely:
 *
 *  * **scene probe cost** — analytic collision of every fingertip against every object, i.e. the work the
 *    engine does per frame;
 *  * **state machine + tool dispatch cost** — a full [VirtualEnvironment.update] including the fingertip
 *    filter, the interaction engine, tool callbacks and scene lookups.
 *
 * What it does **not** measure: camera capture, MediaPipe inference, stereo reconstruction, GL rendering or
 * audio output — those need the physical devices and are reported as pending physical validation. The
 * numbers printed here are the ones quoted in the performance report, and they are produced on the machine
 * that runs the test (a CI runner), never typed in by hand.
 */
class InteractionBenchmark {

    private val fingers = listOf(
        FingertipId(0, Finger.THUMB),
        FingertipId(0, Finger.INDEX),
        FingertipId(0, Finger.MIDDLE),
        FingertipId(0, Finger.RING),
        FingertipId(0, Finger.PINKY),
    )

    private fun environment(): Pair<VirtualEnvironment, PianoTool> {
        val environment = VirtualEnvironment()
        val piano = PianoTool()
        environment.install(piano)
        environment.install(dev.handtrace.core.environment.ControlPanelTool())
        return environment to piano
    }

    /** Scripted five-finger pattern over the keyboard: approach, press, hold, lift. */
    private fun fingerPosition(index: Int, frame: Int): Vec3 {
        val keyX = -126.0 + index * 36.0
        val phase = ((frame + index * 7) % 40) / 40.0
        val z = when {
            phase < 0.25 -> 520.0
            phase < 0.45 -> 520.0 + (phase - 0.25) / 0.20 * 42.0
            phase < 0.70 -> 562.0
            else -> 562.0 - (phase - 0.70) / 0.30 * 42.0
        }
        return Vec3(keyX, 0.0, z)
    }

    @Test
    fun `interaction path benchmark`() {
        val (environment, piano) = environment()
        val frames = 1200
        val stepMs = 16L
        val samples = LongArray(frames)
        var presses = 0
        var nowMs = 0L

        // Warm up the JIT so the first frames do not dominate the statistics.
        repeat(200) { frame ->
            nowMs += stepMs
            environment.update(input(frame), nowMs)
        }

        for (frame in 0 until frames) {
            nowMs += stepMs
            val startedAt = System.nanoTime()
            val result = environment.update(input(frame), nowMs)
            samples[frame] = System.nanoTime() - startedAt
            presses += result.events.count { it is InteractionEvent.Press }
        }

        samples.sort()
        // Samples are nanoseconds; everything printed below is milliseconds.
        val meanNs = samples.average()
        val meanMs = meanNs / 1e6
        val p50Ms = samples[samples.size / 2] / 1e6
        val p95Ms = samples[(samples.size * 95) / 100] / 1e6
        val maxMs = samples.last() / 1e6
        val sceneProbe = measureSceneProbe(environment)

        val report = buildString {
            appendLine()
            appendLine("=== interaction benchmark (logic only, measured on this machine) ===")
            appendLine("jvm        : ${System.getProperty("java.vm.name")} ${System.getProperty("java.version")}")
            appendLine("os         : ${System.getProperty("os.name")} ${System.getProperty("os.arch")}")
            appendLine("cpus       : ${Runtime.getRuntime().availableProcessors()}")
            appendLine("objects    : ${environment.scene.size} (${environment.scene.pressable().size} pressable)")
            appendLine("frames     : $frames at $stepMs ms, 5 fingertips")
            appendLine("mean update: ${"%.3f".format(Locale.ROOT, meanMs)} ms  (${"%.0f".format(Locale.ROOT, meanNs / 1000.0)} us)")
            appendLine("p50 / p95  : ${"%.3f".format(Locale.ROOT, p50Ms)} / ${"%.3f".format(Locale.ROOT, p95Ms)} ms")
            appendLine("max update : ${"%.3f".format(Locale.ROOT, maxMs)} ms (includes JIT/GC outliers)")
            appendLine("capacity   : ${"%.0f".format(Locale.ROOT, 1e9 / meanNs)} updates/s on one thread (logic only)")
            appendLine("presses    : $presses in ${frames * stepMs / 1000.0} s")
            appendLine("scene probe: ${"%.4f".format(Locale.ROOT, sceneProbe)} ms for 5 fingers x ${environment.scene.size} objects")
            appendLine("note       : camera, inference, reconstruction, GL and audio are NOT included;")
            appendLine("             those are pending physical-device validation.")
            append("===========================================================================")
        }
        println(report)
        writeReport(report)

        // The assertion is deliberately loose: it catches algorithmic regressions (an accidental
        // per-frame allocation storm or an O(n²) probe), not machine noise.
        assertTrue("mean update $meanMs ms should stay far below one frame budget", meanMs < 8.0)
        assertTrue("the pattern actually played notes", presses > 40)
        assertTrue(piano.objects().isNotEmpty())
    }

    /**
     * Publishes the measurement to `build/reports/interaction-benchmark.txt` so CI can attach it to the
     * performance report verbatim. A missing directory (plain JVM run outside Gradle) is not an error.
     */
    private fun writeReport(report: String) {
        runCatching {
            val file = java.io.File("build/reports/interaction-benchmark.txt")
            file.parentFile?.mkdirs()
            file.writeText(report)
        }
    }

    private fun input(frame: Int): EnvironmentInput {
        val fingertips = HashMap<FingertipId, Vec3>(5)
        fingers.forEachIndexed { index, finger -> fingertips[finger] = fingerPosition(index, frame) }
        val pose = HandPose(
            palmCentre = Vec3(-54.0, -40.0, 600.0),
            orientation = Quaternion.IDENTITY,
            pinchMidpoint = Vec3(-54.0, -40.0, 570.0),
            pinchDistanceMm = 40.0,
            pinchClosed = true,
            fingerSpreadMm = 90.0,
            velocityMmPerSec = 100.0,
        )
        return EnvironmentInput(fingertipsMm = fingertips, handPoses = listOf(pose), trackingOk = true)
    }

    /** Cost of the collision queries alone: 5 fingertips against every object. */
    private fun measureSceneProbe(environment: VirtualEnvironment): Double {
        val objects = environment.scene.all()
        val iterations = 20_000
        val startedAt = System.nanoTime()
        var sink = 0.0
        repeat(iterations) { i ->
            val point = Vec3(-126.0 + (i % 8) * 36.0, 0.0, 540.0 + (i % 20))
            for (obj in objects) sink += obj.probe(point).signedDistanceMm
        }
        val elapsedNs = System.nanoTime() - startedAt
        assertTrue("probe results are used", sink.isFinite())
        return elapsedNs / 1e6 / iterations
    }

    @Test
    fun `scene probe cost for one fingertip against every object`() {
        val (environment, _) = environment()
        val objects = environment.scene.all()
        val iterations = 50_000
        val startedAt = System.nanoTime()
        var hits = 0
        repeat(iterations) {
            val point = Vec3(-54.0, 0.0, 545.0)
            for (obj in objects) {
                if (obj.probe(point).signedDistanceMm <= 40.0) hits++
            }
        }
        val perQuery = (System.nanoTime() - startedAt) / 1e6 / iterations
        println("scene probe: %.4f ms per fingertip per %d objects, %d hits".format(Locale.ROOT, perQuery, objects.size, hits))
        assertTrue("probing the whole scene must stay far inside a frame budget", perQuery < 1.0)
    }
}
