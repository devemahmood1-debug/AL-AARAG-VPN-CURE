package com.mahmood.vpn

import kotlin.math.abs

/**
 * HTTP probe quality metrics. These describe application-layer probe results,
 * not ICMP packet loss or a guarantee about every network flow.
 */
internal data class ProbeQualitySummary(
    val medianLatencyMs: Double,
    val jitterMs: Double,
    val failedProbePercent: Double,
    val successfulProbes: Int,
    val totalProbes: Int
)

internal object NetworkQualityMetrics {
    fun summarize(successfulLatenciesMs: List<Double>, totalProbes: Int): ProbeQualitySummary {
        require(totalProbes > 0) { "Total probes must be positive" }
        require(successfulLatenciesMs.size <= totalProbes) { "Successful probes exceed total probes" }
        require(successfulLatenciesMs.isNotEmpty()) { "At least one probe must succeed" }
        require(successfulLatenciesMs.all { it.isFinite() && it > 0.0 }) {
            "Probe latency values must be finite and positive"
        }

        val sorted = successfulLatenciesMs.sorted()
        val middle = sorted.size / 2
        val median = if (sorted.size % 2 == 1) {
            sorted[middle]
        } else {
            (sorted[middle - 1] + sorted[middle]) / 2.0
        }

        // Mean absolute change between sequential successful HTTP probe samples.
        val jitter = successfulLatenciesMs.zipWithNext { previous, current ->
            abs(current - previous)
        }.average().takeIf { it.isFinite() } ?: 0.0

        val failedPercent = (totalProbes - successfulLatenciesMs.size) * 100.0 / totalProbes
        return ProbeQualitySummary(
            medianLatencyMs = median,
            jitterMs = jitter,
            failedProbePercent = failedPercent,
            successfulProbes = successfulLatenciesMs.size,
            totalProbes = totalProbes
        )
    }
}

/**
 * Returns true when this package is routed by the current WireGuard app rules,
 * false when it is explicitly excluded, and null for invalid/ambiguous rules.
 * A null result must never be treated as proof that traffic traverses the VPN.
 */
internal object SplitTunnelRouting {
    fun isApplicationRouted(
        packageName: String,
        includedApplications: Set<String>,
        excludedApplications: Set<String>
    ): Boolean? {
        if (packageName.isBlank()) return null
        if (includedApplications.isNotEmpty() && excludedApplications.isNotEmpty()) return null

        return when {
            includedApplications.isNotEmpty() -> packageName in includedApplications
            excludedApplications.isNotEmpty() -> packageName !in excludedApplications
            else -> true
        }
    }
}


/**
 * Pure quality-aware country ranking. Legacy entries and weak/invalid probe
 * samples remain visible as historical measurements but cannot win a ranking.
 */
internal object CountryBenchmarkRanking {
    private const val HTTP_PROBE_COUNT = 7

    fun isEligible(value: CountryBenchmark): Boolean =
        value.countryCode.matches(Regex("[A-Z]{2}")) &&
            value.latencyMs.isFinite() && value.latencyMs > 0.0 &&
            value.downloadMbps.isFinite() && value.downloadMbps > 0.0 &&
            value.uploadMbps.isFinite() && value.uploadMbps > 0.0 &&
            value.jitterMs?.let { it.isFinite() && it >= 0.0 } == true &&
            value.failedProbePercent?.let { it.isFinite() && it in 0.0..100.0 } == true &&
            value.successfulProbes?.let { it in 5..HTTP_PROBE_COUNT } == true &&
            isConsistentFailureRate(value)

    fun best(benchmarks: List<CountryBenchmark>): CountryBenchmark? {
        val eligible = benchmarks.filter(::isEligible)
        if (eligible.map { it.countryCode }.distinct().size < 2) return null

        return eligible.sortedWith(
            compareBy<CountryBenchmark> { it.failedProbePercent ?: Double.POSITIVE_INFINITY }
                .thenBy { it.jitterMs ?: Double.POSITIVE_INFINITY }
                .thenBy { it.latencyMs }
                .thenByDescending { it.downloadMbps }
                .thenByDescending { it.uploadMbps }
        ).firstOrNull()
    }

    private fun isConsistentFailureRate(value: CountryBenchmark): Boolean {
        val successful = value.successfulProbes ?: return false
        val failure = value.failedProbePercent ?: return false
        val expected = (HTTP_PROBE_COUNT - successful) * 100.0 / HTTP_PROBE_COUNT
        return kotlin.math.abs(failure - expected) < 0.001
    }
}


/** Converts transferred bytes over elapsed nanoseconds to decimal megabits/second. */
internal object ThroughputMetrics {
    fun megabitsPerSecond(byteCount: Long, elapsedNanos: Long): Double {
        require(byteCount > 0L) { "Transferred byte count must be positive" }
        require(elapsedNanos > 0L) { "Elapsed time must be positive" }
        return byteCount.toDouble() * 8_000.0 / elapsedNanos.toDouble()
    }
}
