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


class CountryBenchmarkRankingTest {
    private fun sample(
        code: String,
        failure: Double,
        jitter: Double,
        latency: Double,
        download: Double,
        successes: Int = 7
    ) = CountryBenchmark(
        countryCode = code,
        countryName = code,
        latencyMs = latency,
        downloadMbps = download,
        uploadMbps = download / 2.0,
        measuredAtMs = 1L,
        networkType = "wifi",
        jitterMs = jitter,
        failedProbePercent = failure,
        successfulProbes = successes
    )

    @Test
    fun requiresAtLeastTwoDistinctCountries() {
        assertNull(
            CountryBenchmarkRanking.best(
                listOf(
                    sample("DE", 0.0, 1.0, 20.0, 100.0),
                    sample("DE", 0.0, 2.0, 15.0, 120.0)
                )
            )
        )
    }

    @Test
    fun legacyRecordsDoNotEnterQualityRanking() {
        val legacy = CountryBenchmark(
            countryCode = "DE",
            countryName = "Germany",
            latencyMs = 20.0,
            downloadMbps = 999.0,
            uploadMbps = 500.0,
            measuredAtMs = 1L,
            networkType = "wifi"
        )

        assertNull(CountryBenchmarkRanking.best(listOf(legacy, sample("NL", 0.0, 1.0, 30.0, 40.0))))
    }

    @Test
    fun ranksProbeFailureBeforeJitterLatencyAndThroughput() {
        val lowFailure = sample("DE", 0.0, 30.0, 100.0, 10.0)
        val lowJitter = sample("NL", 14.2857142857, 1.0, 10.0, 999.0, successes = 6)

        assertEquals("DE", CountryBenchmarkRanking.best(listOf(lowJitter, lowFailure))?.countryCode)
    }

    @Test
    fun ranksJitterBeforeLatencyAndThroughputWhenFailureTies() {
        val lowJitter = sample("DE", 0.0, 2.0, 100.0, 10.0)
        val fastButUnstable = sample("NL", 0.0, 8.0, 1.0, 999.0)

        assertEquals("DE", CountryBenchmarkRanking.best(listOf(fastButUnstable, lowJitter))?.countryCode)
    }

    @Test
    fun prefersFasterDownloadWhenQualityAndLatencyTie() {
        val slower = sample("DE", 0.0, 2.0, 20.0, 40.0)
        val faster = sample("NL", 0.0, 2.0, 20.0, 80.0)

        assertEquals("NL", CountryBenchmarkRanking.best(listOf(slower, faster))?.countryCode)
    }

    @Test
    fun rejectsWeakProbeSampleFromRanking() {
        val weak = sample("DE", 28.5714285714, 2.0, 20.0, 100.0, successes = 5)
            .copy(successfulProbes = 4, failedProbePercent = 42.8571428571)
        val strong = sample("NL", 0.0, 1.0, 20.0, 100.0)

        assertNull(CountryBenchmarkRanking.best(listOf(weak, strong)))
    }

    @Test
    fun rejectsInconsistentFailurePercentage() {
        val inconsistent = sample("DE", 20.0, 1.0, 20.0, 100.0, successes = 7)
        val other = sample("NL", 0.0, 1.0, 20.0, 100.0)

        assertNull(CountryBenchmarkRanking.best(listOf(inconsistent, other)))
    }
}


class ThroughputMetricsTest {
    @Test
    fun convertsSixMebibytesInThreeSecondsToDecimalMbps() {
        val rate = ThroughputMetrics.megabitsPerSecond(6L * 1024L * 1024L, 3_000_000_000L)

        assertEquals(16.777216, rate, 0.000001)
    }

    @Test
    fun convertsTwoMebibytesInOneSecondToDecimalMbps() {
        val rate = ThroughputMetrics.megabitsPerSecond(2L * 1024L * 1024L, 1_000_000_000L)

        assertEquals(16.777216, rate, 0.000001)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsZeroTransferSize() {
        ThroughputMetrics.megabitsPerSecond(0L, 1_000_000_000L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsZeroElapsedTime() {
        ThroughputMetrics.megabitsPerSecond(1_000L, 0L)
    }
}
