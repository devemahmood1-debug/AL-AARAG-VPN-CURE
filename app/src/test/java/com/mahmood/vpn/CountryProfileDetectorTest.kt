package com.mahmood.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class CountryProfileDetectorTest {
    private val supported = setOf("NL", "SG", "JP", "US", "CA")

    @Test
    fun detectsExplicitSingaporeServerTag() {
        assertEquals("SG", CountryProfileDetector.detectCountryCode("# SG#1234\n[Interface]", supported))
    }

    @Test
    fun detectsFreeServerTagWithSuffix() {
        assertEquals("NL", CountryProfileDetector.detectCountryCode("# NL-FREE#70\n[Interface]", supported))
    }

    @Test
    fun detectsCountryFromProtonHostname() {
        val config = "[Peer]\nEndpoint = node-nl-123.protonvpn.net:51820\n"
        assertEquals("NL", CountryProfileDetector.detectCountryCode(config, supported))
    }

    @Test
    fun rejectsIpOnlyEndpointWithoutCountryMetadata() {
        val config = "[Peer]\nEndpoint = 203.0.113.10:51820\n"
        assertEquals(null, CountryProfileDetector.detectCountryCode(config, supported))
    }

    @Test
    fun rejectsNonProtonHostname() {
        val config = "[Peer]\nEndpoint = node-sg.example.com:51820\n"
        assertEquals(null, CountryProfileDetector.detectCountryCode(config, supported))
    }

    @Test
    fun rejectsConflictingTagAndHostnameEvidence() {
        val config = "# NL#70\n[Peer]\nEndpoint = node-sg-123.protonvpn.net:51820\n"
        assertEquals(null, CountryProfileDetector.detectCountryCode(config, supported))
    }

    @Test
    fun rejectsAmbiguousMultipleCountryTags() {
        val config = "# NL#70\n# SG#1234\n"
        assertEquals(null, CountryProfileDetector.detectCountryCode(config, supported))
    }

    @Test
    fun ignoresUnsupportedCountryCode() {
        assertEquals(null, CountryProfileDetector.detectCountryCode("# DE#1234\n", supported))
    }
    @Test
    fun rejectsConflictingCountriesAcrossMultiplePeerEndpoints() {
        val config = """
            [Peer]
            Endpoint = node-nl-123.protonvpn.net:51820
            [Peer]
            Endpoint = node-sg-456.protonvpn.net:51820
        """.trimIndent()
        assertEquals(null, CountryProfileDetector.detectCountryCode(config, supported))
    }

    @Test
    fun rejectsPartiallyRecognisedMultiplePeerEndpoints() {
        val config = """
            [Peer]
            Endpoint = node-nl-123.protonvpn.net:51820
            [Peer]
            Endpoint = 203.0.113.10:51820
        """.trimIndent()
        assertEquals(null, CountryProfileDetector.detectCountryCode(config, supported))
    }

    @Test
    fun acceptsMultiplePeerEndpointsWhenAllAgreeOnOneCountry() {
        val config = """
            [Peer]
            Endpoint = node-nl-123.protonvpn.net:51820
            [Peer]
            Endpoint = node-nl-456.protonvpn.net:51820
        """.trimIndent()
        assertEquals("NL", CountryProfileDetector.detectCountryCode(config, supported))
    }

}
