package com.mahmood.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualityMetricsTest {
    @Test
    fun calculatesMedianJitterAndZeroProbeFailure() {
        val result = NetworkQualityMetrics.summarize(listOf(10.0, 20.0, 35.0), 3)

        assertEquals(20.0, result.medianLatencyMs, 0.0001)
        assertEquals(12.5, result.jitterMs, 0.0001)
        assertEquals(0.0, result.failedProbePercent, 0.0001)
        assertEquals(3, result.successfulProbes)
        assertEquals(3, result.totalProbes)
    }

    @Test
    fun usesAverageOfMiddleSamplesForEvenMedian() {
        val result = NetworkQualityMetrics.summarize(listOf(8.0, 20.0, 12.0, 30.0), 5)

        assertEquals(16.0, result.medianLatencyMs, 0.0001)
        assertEquals(20.0, result.failedProbePercent, 0.0001)
    }

    @Test
    fun calculatesJitterFromSampleOrderRatherThanSortedValues() {
        val result = NetworkQualityMetrics.summarize(listOf(10.0, 30.0, 20.0), 3)

        assertEquals(15.0, result.jitterMs, 0.0001)
    }

    @Test
    fun reportsFailedHttpProbePercentage() {
        val result = NetworkQualityMetrics.summarize(listOf(10.0, 12.0, 14.0, 16.0, 18.0), 7)

        assertEquals(28.571428, result.failedProbePercent, 0.0001)
        assertEquals(5, result.successfulProbes)
    }

    @Test
    fun oneSuccessfulProbeHasZeroMeasuredJitter() {
        val result = NetworkQualityMetrics.summarize(listOf(17.0), 1)

        assertEquals(0.0, result.jitterMs, 0.0001)
        assertEquals(0.0, result.failedProbePercent, 0.0001)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNoSuccessfulProbes() {
        NetworkQualityMetrics.summarize(emptyList(), 7)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidLatencyValues() {
        NetworkQualityMetrics.summarize(listOf(10.0, Double.NaN), 2)
    }

    @Test
    fun noSplitTunnelRulesRouteEveryPackage() {
        assertTrue(SplitTunnelRouting.isApplicationRouted("com.mahmood.vpn", emptySet(), emptySet()) == true)
    }

    @Test
    fun includeModeRoutesOnlyListedPackages() {
        val included = setOf("com.example.browser")

        assertTrue(SplitTunnelRouting.isApplicationRouted("com.example.browser", included, emptySet()) == true)
        assertFalse(SplitTunnelRouting.isApplicationRouted("com.mahmood.vpn", included, emptySet()) == true)
    }

    @Test
    fun excludeModeRoutesEveryPackageExceptListedOnes() {
        val excluded = setOf("com.example.game")

        assertFalse(SplitTunnelRouting.isApplicationRouted("com.example.game", emptySet(), excluded) == true)
        assertTrue(SplitTunnelRouting.isApplicationRouted("com.mahmood.vpn", emptySet(), excluded) == true)
    }

    @Test
    fun conflictingSplitTunnelRulesAreUnknown() {
        assertNull(
            SplitTunnelRouting.isApplicationRouted(
                "com.mahmood.vpn",
                setOf("com.example.browser"),
                setOf("com.example.game")
            )
        )
    }

    @Test
    fun blankPackageNameIsUnknown() {
        assertNull(SplitTunnelRouting.isApplicationRouted(" ", emptySet(), emptySet()))
    }
}
