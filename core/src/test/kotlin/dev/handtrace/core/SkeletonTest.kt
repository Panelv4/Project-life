package dev.handtrace.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SkeletonTest {
    @Test
    fun landmarkCount() {
        assertEquals(21, Skeleton.ping())
    }
}
