package com.mahmood.vpn

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

internal data class SpeedTestResult(
    val latencyMs: Double,
    val downloadMbps: Double,
    val uploadMbps: Double,
    val jitterMs: Double,
    val failedProbePercent: Double,
    val successfulProbes: Int,
    val totalProbes: Int
)

internal object SpeedTestClient {
    private const val BASE_URL = "https://mahmood-vpn-speedtest.deve-mahmood1.workers.dev"
    private const val DOWNLOAD_BYTES = 6 * 1024 * 1024
    private const val UPLOAD_BYTES = 2 * 1024 * 1024
    private const val PING_COUNT = 7

    @Throws(IOException::class)
    fun run(): SpeedTestResult {
        val pings = ArrayList<Double>(PING_COUNT)
        var lastProbeError: IOException? = null
        repeat(PING_COUNT) {
            val connection = openConnection("/ping?nonce=" + System.nanoTime(), "GET").apply {
                connectTimeout = 4_000
                readTimeout = 4_000
            }
            val started = System.nanoTime()
            try {
                connection.connect()
                if (connection.responseCode == HttpURLConnection.HTTP_NO_CONTENT) {
                    pings.add((System.nanoTime() - started) / 1_000_000.0)
                }
                // Non-204 responses count as failed probes; they are not called packet loss.
            } catch (error: IOException) {
                // A timeout, connection refusal, DNS failure, or non-204 response
                // is a failed HTTP probe, not proof of ICMP packet loss.
                lastProbeError = error
            } finally {
                connection.disconnect()
            }
        }
        if (pings.isEmpty()) throw IOException("All HTTP latency probes failed", lastProbeError)
        val quality = NetworkQualityMetrics.summarize(pings, PING_COUNT)
        val latency = quality.medianLatencyMs

        val downloadConnection = openConnection(
            "/download?bytes=$DOWNLOAD_BYTES&nonce=" + System.nanoTime(),
            "GET"
        )
        val downloadStarted = System.nanoTime()
        var received = 0
        try {
            downloadConnection.connect()
            if (downloadConnection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("Download test returned HTTP ${downloadConnection.responseCode}")
            }
            downloadConnection.inputStream.use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    received += count
                    if (received > DOWNLOAD_BYTES) throw IOException("Download exceeded requested size")
                }
            }
            if (received != DOWNLOAD_BYTES) throw IOException("Incomplete download measurement")
        } finally {
            downloadConnection.disconnect()
        }
        val downloadElapsedNanos = (System.nanoTime() - downloadStarted).coerceAtLeast(1L)
        val downloadMbps = ThroughputMetrics.megabitsPerSecond(DOWNLOAD_BYTES.toLong(), downloadElapsedNanos)

        val payload = ByteArray(UPLOAD_BYTES)
        var randomState = 0x13579BDF
        for (index in payload.indices) {
            randomState = randomState xor (randomState shl 13)
            randomState = randomState xor (randomState ushr 17)
            randomState = randomState xor (randomState shl 5)
            payload[index] = randomState.toByte()
        }

        val uploadConnection = openConnection("/upload?bytes=$UPLOAD_BYTES", "POST").apply {
            doOutput = true
            setFixedLengthStreamingMode(UPLOAD_BYTES)
            setRequestProperty("Content-Type", "application/octet-stream")
        }
        val uploadStarted = System.nanoTime()
        try {
            uploadConnection.outputStream.use { output ->
                output.write(payload)
                output.flush()
            }
            if (uploadConnection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("Upload test returned HTTP ${uploadConnection.responseCode}")
            }
            uploadConnection.inputStream.use { input ->
                val sink = ByteArray(512)
                while (input.read(sink) >= 0) { /* consume bounded acknowledgement */ }
            }
        } finally {
            uploadConnection.disconnect()
        }
        val uploadElapsedNanos = (System.nanoTime() - uploadStarted).coerceAtLeast(1L)
        val uploadMbps = ThroughputMetrics.megabitsPerSecond(UPLOAD_BYTES.toLong(), uploadElapsedNanos)

        return SpeedTestResult(
            latencyMs = latency,
            downloadMbps = downloadMbps,
            uploadMbps = uploadMbps,
            jitterMs = quality.jitterMs,
            failedProbePercent = quality.failedProbePercent,
            successfulProbes = quality.successfulProbes,
            totalProbes = quality.totalProbes
        )
    }

    private fun openConnection(path: String, method: String): HttpURLConnection {
        return (URL(BASE_URL + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 25_000
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("Cache-Control", "no-store")
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("User-Agent", "MAHMOOD-VPN-Android/1.2.0")
        }
    }
}
