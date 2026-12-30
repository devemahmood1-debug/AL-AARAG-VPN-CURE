package com.mahmood.vpn

import android.content.Context
import org.json.JSONObject

/**
 * Stores only non-secret performance measurements. No WireGuard keys or config text
 * are written here. A recommendation is available only for recent measurements
 * made on the same access-network transport as the current device connection.
 */
internal data class CountryBenchmark(
    val countryCode: String,
    val countryName: String,
    val latencyMs: Double,
    val downloadMbps: Double,
    val uploadMbps: Double,
    val measuredAtMs: Long,
    val networkType: String,
    val jitterMs: Double? = null,
    val failedProbePercent: Double? = null,
    val successfulProbes: Int? = null
)

internal object CountryBenchmarkStore {
    private const val PREFS = "mahmood_vpn_country_benchmarks_v1"
    private const val MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L

    @Synchronized
    fun save(context: Context, benchmark: CountryBenchmark) {
        require(benchmark.countryCode.matches(Regex("[A-Z]{2}")))
        require(benchmark.countryName.isNotBlank())
        require(benchmark.latencyMs.isFinite() && benchmark.latencyMs > 0.0)
        require(benchmark.downloadMbps.isFinite() && benchmark.downloadMbps > 0.0)
        require(benchmark.uploadMbps.isFinite() && benchmark.uploadMbps > 0.0)
        require(benchmark.networkType in setOf("wifi", "mobile", "ethernet", "other"))

        val hasQualityMetrics = benchmark.jitterMs != null ||
            benchmark.failedProbePercent != null || benchmark.successfulProbes != null
        if (hasQualityMetrics) {
            require(benchmark.jitterMs?.let { it.isFinite() && it >= 0.0 } == true)
            require(benchmark.failedProbePercent?.let { it.isFinite() && it in 0.0..100.0 } == true)
            require(benchmark.successfulProbes?.let { it in 1..7 } == true)
        }

        val json = JSONObject()
            .put("countryCode", benchmark.countryCode)
            .put("countryName", benchmark.countryName.take(48))
            .put("latencyMs", benchmark.latencyMs)
            .put("downloadMbps", benchmark.downloadMbps)
            .put("uploadMbps", benchmark.uploadMbps)
            .put("measuredAtMs", benchmark.measuredAtMs)
            .put("networkType", benchmark.networkType)

        benchmark.jitterMs?.let { json.put("jitterMs", it) }
        benchmark.failedProbePercent?.let { json.put("failedProbePercent", it) }
        benchmark.successfulProbes?.let { json.put("successfulProbes", it) }

        check(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("country_${benchmark.countryCode}_${benchmark.networkType}", json.toString())
            .commit()) { "Unable to save country benchmark" }
    }

    @Synchronized
    fun forCountry(context: Context, countryCode: String, networkType: String): CountryBenchmark? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("country_${countryCode}_${networkType}", null) ?: return null
        return runCatching { parse(JSONObject(raw)) }.getOrNull()
            ?.takeIf { isUsable(it, networkType) }
    }

    @Synchronized
    fun recent(context: Context, networkType: String): List<CountryBenchmark> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.all.values.mapNotNull { raw ->
            val jsonText = raw as? String ?: return@mapNotNull null
            runCatching { parse(JSONObject(jsonText)) }.getOrNull()
        }.filter { isUsable(it, networkType) }
            .sortedByDescending { it.measuredAtMs }
    }

    @Synchronized
    fun best(context: Context, networkType: String): CountryBenchmark? {
        val results = recent(context, networkType).filter { benchmark ->
            benchmark.jitterMs != null &&
                benchmark.failedProbePercent != null &&
                benchmark.successfulProbes != null
        }
        // Legacy measurements without quality samples remain readable but cannot
        // participate in a quality-aware recommendation.
        if (results.map { it.countryCode }.distinct().size < 2) return null
        return results.sortedWith(
            compareBy<CountryBenchmark> { it.failedProbePercent ?: Double.POSITIVE_INFINITY }
                .thenBy { it.jitterMs ?: Double.POSITIVE_INFINITY }
                .thenBy { it.latencyMs }
                .thenByDescending { it.downloadMbps }
                .thenByDescending { it.uploadMbps }
        ).firstOrNull()
    }

    private fun isUsable(value: CountryBenchmark, networkType: String): Boolean {
        val age = System.currentTimeMillis() - value.measuredAtMs
        return value.networkType == networkType &&
            value.networkType in setOf("wifi", "mobile", "ethernet", "other") &&
            age in 0..MAX_AGE_MS &&
            value.latencyMs.isFinite() && value.latencyMs > 0.0 &&
            value.downloadMbps.isFinite() && value.downloadMbps > 0.0 &&
            value.uploadMbps.isFinite() && value.uploadMbps > 0.0 &&
            qualityMetricsAreValid(value)
    }

    private fun qualityMetricsAreValid(value: CountryBenchmark): Boolean {
        val hasAny = value.jitterMs != null ||
            value.failedProbePercent != null || value.successfulProbes != null
        if (!hasAny) return true // Backward-compatible legacy record.
        return value.jitterMs?.let { it.isFinite() && it >= 0.0 } == true &&
            value.failedProbePercent?.let { it.isFinite() && it in 0.0..100.0 } == true &&
            value.successfulProbes?.let { it in 1..7 } == true
    }

    private fun parse(json: JSONObject): CountryBenchmark = CountryBenchmark(
        countryCode = json.getString("countryCode"),
        countryName = json.getString("countryName"),
        latencyMs = json.getDouble("latencyMs"),
        downloadMbps = json.getDouble("downloadMbps"),
        uploadMbps = json.getDouble("uploadMbps"),
        measuredAtMs = json.getLong("measuredAtMs"),
        networkType = json.getString("networkType"),
        jitterMs = json.takeIf { it.has("jitterMs") }?.getDouble("jitterMs"),
        failedProbePercent = json.takeIf { it.has("failedProbePercent") }?.getDouble("failedProbePercent"),
        successfulProbes = json.takeIf { it.has("successfulProbes") }?.getInt("successfulProbes")
    )
}
