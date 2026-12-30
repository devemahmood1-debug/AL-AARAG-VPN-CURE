package com.mahmood.vpn

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

/** User-triggered resolver observation using dnsleak.dev's documented public API. */
internal object DnsLeakTester {
    data class Resolver(val ip: String, val operator: String?, val countryCode: String?)
    data class Report(val verdict: String, val detail: String, val resolvers: List<Resolver>)

    fun run(): Report {
        val start = requestJson("https://dnsleak.dev/api/new")
        val testId = start.optString("testId")
        val names = start.optJSONArray("hostnames") ?: throw IOException("DNS test returned no probe names")
        if (testId.isBlank() || names.length() !in 1..32) throw IOException("Invalid DNS test session")
        for (i in 0 until names.length()) {
            val host = names.optString(i)
            if (!host.endsWith(".t.dnsleak.dev") || host.length > 180) continue
            try { InetAddress.getAllByName(host) } catch (_: Exception) {
                // Some probe names intentionally have no A record.
            }
        }
        var result = JSONObject()
        for (attempt in 0 until 5) {
            Thread.sleep(if (attempt == 0) 1200L else 1000L)
            result = requestJson("https://dnsleak.dev/api/result/$testId")
            val arr = result.optJSONArray("resolvers")
            if (arr != null && arr.length() > 0) break
        }
        val observed = ArrayList<Resolver>()
        val resolverArray = result.optJSONArray("resolvers")
        if (resolverArray != null) for (i in 0 until resolverArray.length()) {
            val item = resolverArray.optJSONObject(i) ?: continue
            val ip = item.optString("ip")
            if (ip.isNotBlank()) observed.add(Resolver(
                ip,
                item.optString("operator").takeIf { it.isNotBlank() && it != "null" },
                item.optString("countryCode").takeIf { it.isNotBlank() && it != "null" }
            ))
        }
        val verdict = result.optJSONObject("verdict")
        val status = verdict?.optString("status")?.takeIf { it.isNotBlank() } ?: "inconclusive"
        val detail = verdict?.optString("detail")?.takeIf { it.isNotBlank() }
            ?: "Observed ${observed.size} resolver(s); compare them with your expected VPN DNS provider."
        return Report(status, detail, observed)
    }

    private fun requestJson(address: String): JSONObject {
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.connectTimeout = 7000
        connection.readTimeout = 7000
        connection.requestMethod = "GET"
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("Cache-Control", "no-store")
        return try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IOException("DNS test service returned HTTP $code")
            if (body.length > 256 * 1024) throw IOException("DNS test response is too large")
            JSONObject(body)
        } finally { connection.disconnect() }
    }
}
