package dev.handtrace.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class ClockSynchronizerTest {

    /**
     * Simulates one NTP-style exchange. The "true" relationship is server = client + offset,
     * with asymmetric delays that the estimator must tolerate.
     */
    private fun sample(
        t0Client: Long,
        trueOffsetNs: Long,
        outboundDelayNs: Long,
        returnDelayNs: Long,
        serverProcessingNs: Long = 200_000L,
    ): ClockSample {
        val t1 = t0Client + outboundDelayNs + trueOffsetNs
        val t2 = t1 + serverProcessingNs
        val t3 = t2 - trueOffsetNs + returnDelayNs
        return ClockSample(t0ClientNs = t0Client, t1ServerNs = t1, t2ServerNs = t2, t3ClientNs = t3)
    }

    @Test
    fun sampleArithmetic() {
        val s = ClockSample(t0ClientNs = 1_000, t1ServerNs = 5_100, t2ServerNs = 5_200, t3ClientNs = 1_300)
        assertEquals(100, s.serverProcessingNs)
        assertEquals(200, s.roundTripNs)
        assertEquals(4_000, s.offsetNs)
        assertEquals(1_150, s.midpointClientNs)
    }

    @Test
    fun estimatesConstantOffsetWithinBound() {
        val sync = ClockSynchronizer()
        val trueOffset = 8_000_000_000L // 8 s: the two monotonic clocks share no origin
        for (i in 0 until 20) {
            sync.addSample(sample(t0Client = i * 100_000_000L, trueOffsetNs = trueOffset, outboundDelayNs = 1_500_000, returnDelayNs = 2_100_000))
        }
        val model = sync.estimate(nowClientNs = 2_000_000_000L)
        assertNotNull(model)
        val error = abs(model!!.offsetNs - trueOffset)
        assertTrue("offset error $error ns", error < 400_000L)
        assertTrue(model.uncertaintyNs >= 300_000L)
        assertTrue(model.offsetNs in (trueOffset - 1_000_000)..(trueOffset + 1_000_000))
    }

    @Test
    fun skipsHighLatencyOutliers() {
        val sync = ClockSynchronizer()
        val trueOffset = 1_234_000L
        for (i in 0 until 10) {
            sync.addSample(sample(i * 50_000_000L, trueOffset, 500_000, 500_000))
        }
        // A single congested exchange with 40 ms of queuing delay would bias a naive average.
        sync.addSample(sample(600_000_000L, trueOffset, 20_000_000, 20_000_000))
        val model = sync.estimate(nowClientNs = 700_000_000L)!!
        assertTrue("offset was pulled by the outlier: ${model.offsetNs}", abs(model.offsetNs - trueOffset) < 200_000L)
    }

    @Test
    fun tracksClockSkew() {
        val sync = ClockSynchronizer()
        // The server clock runs 100 ppm fast relative to the client.
        val skewPpm = 100.0
        val t0Base = 0L
        for (i in 0 until 40) {
            val t0 = t0Base + i * 250_000_000L
            val offset = 2_000_000L + (skewPpm * 1e-6 * t0).toLong()
            sync.addSample(sample(t0, offset, 800_000, 900_000))
        }
        val nowClient = 12_000_000_000L
        val model = sync.estimate(nowClient)!!
        val expectedOffset = 2_000_000L + (skewPpm * 1e-6 * nowClient).toLong()
        val error = abs(model.offsetNs - expectedOffset)
        assertTrue("skew not tracked, error $error ns (skew ${model.skewPpm} ppm)", error < 1_500_000L)
        assertTrue("skew estimate ${model.skewPpm} ppm", abs(model.skewPpm - skewPpm) < 25.0)
        // Converting a client timestamp must land close to the true server time.
        val clientTs = nowClient
        val serverTs = model.serverFromClient(clientTs)
        assertTrue(abs(serverTs - (clientTs + expectedOffset)) < 2_000_000L)
    }

    @Test
    fun singleSampleFallsBackToNtpEstimate() {
        val sync = ClockSynchronizer()
        val trueOffset = -3_000_000L
        sync.addSample(sample(0L, trueOffset, 2_000_000, 2_000_000))
        val model = sync.estimate(nowClientNs = 100_000_000L)!!
        assertEquals(1, model.sampleCount)
        assertEquals(trueOffset, model.offsetNs)
        assertEquals(2_000_000L, model.uncertaintyNs)
    }

    @Test
    fun noSamplesMeansNoModel() {
        assertNull(ClockSynchronizer().estimate(nowClientNs = 1L))
    }

    @Test
    fun negativeRoundTripSamplesAreRejected() {
        val sync = ClockSynchronizer()
        // Server reply time earlier than receive time implies a corrupt exchange.
        // An exchange whose server reply precedes its receive time cannot even be represented.
        val corruption = runCatching {
            ClockSample(t0ClientNs = 100, t1ServerNs = 500, t2ServerNs = 100, t3ClientNs = 200)
        }
        assertTrue("corrupt exchange was accepted", corruption.isFailure)
        // A round trip shorter than the server's own processing delay is physically impossible.
        val impossible = ClockSample(t0ClientNs = 0, t1ServerNs = 0, t2ServerNs = 10_000, t3ClientNs = 1_000)
        assertTrue(impossible.roundTripNs < 0)
        assertTrue(!sync.addSample(impossible))
        assertNull(sync.estimate(nowClientNs = 1_000))
    }

    @Test
    fun commonTimelineConvertsRemoteCaptureTime() {
        val sync = ClockSynchronizer()
        val trueOffset = 5_000_000L
        for (i in 0 until 10) {
            sync.addSample(sample(i * 100_000_000L, trueOffset, 1_000_000, 1_000_000))
        }
        val model = sync.estimate(nowClientNs = 1_100_000_000L)
        val timeline = CommonTimeline()
        timeline.updateModel("phone", model)
        assertTrue(timeline.isSynchronized("phone"))
        val remoteCapture = 1_000_000_000L
        val corrected = timeline.toLocal("phone", remoteCapture)!!
        assertEquals(remoteCapture + trueOffset, corrected.localTimestampNs)
        assertTrue(corrected.uncertaintyNs in 500_000L..2_000_000L)
        assertNull(timeline.toLocal("unknown-device", remoteCapture))
    }

    @Test
    fun uncertaintyGrowsWithRoundTripTime() {
        val fast = ClockSynchronizer()
        val slow = ClockSynchronizer()
        for (i in 0 until 10) {
            fast.addSample(sample(i * 100_000_000L, 0L, 500_000, 500_000))
            slow.addSample(sample(i * 100_000_000L, 0L, 15_000_000, 15_000_000))
        }
        val fastModel = fast.estimate(1_000_000_000L)!!
        val slowModel = slow.estimate(1_000_000_000L)!!
        assertTrue(fastModel.uncertaintyNs < slowModel.uncertaintyNs)
        assertTrue(slowModel.uncertaintyNs >= 15_000_000L)
    }

    @Test
    fun staleModelIsFlagged() {
        val sync = ClockSynchronizer()
        for (i in 0 until 6) sync.addSample(sample(i * 10_000_000L, 0L, 500_000, 500_000))
        val model = sync.estimate(nowClientNs = 60_000_000L)!!
        assertTrue(model.isStale(nowClientNs = 5_000_000_000L, maxAgeNs = 1_000_000_000L))
        assertTrue(!model.isStale(nowClientNs = 100_000_000L, maxAgeNs = 1_000_000_000L))
    }

    @Test
    fun randomDelaysStayWithinReportedBound() {
        val rnd = Random(3)
        val sync = ClockSynchronizer()
        val trueOffset = 12_345_678L
        var maxError = 0L
        for (i in 0 until 60) {
            val t0 = i * 50_000_000L
            val out = rnd.nextLong(300_000, 4_000_000)
            val back = rnd.nextLong(300_000, 4_000_000)
            sync.addSample(sample(t0, trueOffset, out, back))
            val model = sync.estimate(t0) ?: continue
            val error = abs(model.offsetNs - trueOffset)
            maxError = maxOf(maxError, error)
            assertTrue("error $error exceeds reported bound ${model.uncertaintyNs}", error <= model.uncertaintyNs + 1_000_000L)
        }
        assertTrue("max error $maxError ns", maxError < 3_000_000L)
    }
}
