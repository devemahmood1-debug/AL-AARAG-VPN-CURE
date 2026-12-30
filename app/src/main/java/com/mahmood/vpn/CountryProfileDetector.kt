package com.mahmood.vpn

import java.util.Locale

/**
 * Conservative, local-only country hint parser for Proton WireGuard profiles.
 * Returns a country code only when the available explicit metadata is consistent.
 */
internal object CountryProfileDetector {
    fun detectCountryCode(rawText: String, supportedCountryCodes: Set<String>): String? {
        val supported = supportedCountryCodes
            .map { it.uppercase(Locale.ROOT) }
            .filter { it.matches(Regex("^[A-Z]{2}$")) }
            .toSet()
        if (supported.isEmpty()) return null

        val taggedCodes = Regex(
            "(?m)^\\s*#\\s*([A-Z]{2})(?:-[A-Z0-9]+)?#\\d+\\s*$"
        ).findAll(rawText)
            .map { it.groupValues[1].uppercase(Locale.ROOT) }
            .filter { it in supported }
            .toSet()

        val endpoints = Regex(
            "(?im)^\\s*Endpoint\\s*=\\s*([^\\s#]+)"
        ).findAll(rawText).mapNotNull { it.groupValues.getOrNull(1) }.toList()
        val endpointMatches = endpoints.map { detectHostnameCountry(it, supported) }
        val endpointCodes = endpointMatches.filterNotNull().toSet()

        // Multiple peers must agree. A recognised endpoint mixed with an unknown
        // endpoint is ambiguous; repeated endpoints in the same country are valid.
        if (endpointMatches.size > 1 &&
            (endpointMatches.any { it == null } || endpointCodes.size > 1)
        ) {
            return null
        }

        val evidence = taggedCodes + endpointCodes
        return evidence.singleOrNull()
    }

    private fun detectHostnameCountry(endpoint: String, supported: Set<String>): String? {
        val authority = endpoint.substringBefore('#').trim()
        if (authority.isEmpty() || authority.startsWith("[")) return null
        if (authority.count { it == ':' } > 1) return null
        val host = if (':' in authority) authority.substringBeforeLast(':') else authority
        val normalizedHost = host.trimEnd('.').lowercase(Locale.ROOT)
        if (!normalizedHost.endsWith(".protonvpn.net")) return null

        val serverLabels = normalizedHost.removeSuffix(".protonvpn.net").split('.')
        val countryPattern = Regex(
            "(?:^|-)(${supported.joinToString("|") { Regex.escape(it.lowercase(Locale.ROOT)) }})(?:-|$)",
            RegexOption.IGNORE_CASE
        )
        val matches = serverLabels.flatMap { label ->
            countryPattern.findAll(label).map { it.groupValues[1].uppercase(Locale.ROOT) }.toList()
        }.toSet()
        return matches.singleOrNull()
    }
}
