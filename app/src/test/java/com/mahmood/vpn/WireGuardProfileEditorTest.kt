package com.mahmood.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class WireGuardProfileEditorTest {
    private val source = """
        # top-level comment
        [Interface]
        PrivateKey = test-private-key
        Address = 10.0.0.2/32
        DNS = 1.1.1.1
        # preserve this comment
        [Peer]
        PublicKey = test-public-key
        Endpoint = example.invalid:51820
        AllowedIPs = 0.0.0.0/0, ::/0
    """.trimIndent() + "\n"

    @Test
    fun addsIncludeRuleOnlyToInterfaceSection() {
        val result = WireGuardProfileEditor.update(source, includedApplications = setOf("com.example.alpha", "com.example.beta"))
        assertTrue(result.contains("IncludedApplications = com.example.alpha, com.example.beta"))
        assertTrue(result.contains("PublicKey = test-public-key"))
        assertTrue(result.contains("Endpoint = example.invalid:51820"))
        assertTrue(result.contains("# preserve this comment"))
        assertFalse(result.substringAfter("[Peer]").contains("IncludedApplications"))
    }

    @Test
    fun replacesPreviousSplitTunnelDirectiveWithoutDuplicates() {
        val configured = source.replace("DNS = 1.1.1.1", "DNS = 1.1.1.1\nIncludedApplications = com.old.app")
        val result = WireGuardProfileEditor.update(configured, includedApplications = setOf("com.new.app"))
        assertEquals(1, Regex("(?im)^\\s*IncludedApplications\\s*=").findAll(result).count())
        assertTrue(result.contains("IncludedApplications = com.new.app"))
        assertFalse(result.contains("com.old.app"))
    }

    @Test
    fun emptyIncludeSetRemovesOldIncludeDirective() {
        val configured = source.replace("DNS = 1.1.1.1", "DNS = 1.1.1.1\nIncludedApplications = com.old.app")
        val result = WireGuardProfileEditor.update(configured, includedApplications = emptySet())
        assertFalse(result.contains("IncludedApplications"))
        assertTrue(result.contains("DNS = 1.1.1.1"))
    }

    @Test
    fun rejectsPackageNameConfigInjection() {
        try {
            WireGuardProfileEditor.update(source, includedApplications = setOf("com.good.app,\\nDNS = attacker.invalid"))
            throw AssertionError("Expected IOException")
        } catch (_: IOException) { }
    }

    @Test
    fun rejectsSimultaneousNonEmptyIncludeAndExcludeRules() {
        try {
            WireGuardProfileEditor.update(source, includedApplications = setOf("com.example.one"), excludedApplications = setOf("com.example.two"))
            throw AssertionError("Expected IOException")
        } catch (_: IOException) { }
    }

    @Test
    fun mtuUpdateReplacesOnlyInterfaceMtu() {
        val configured = source.replace("DNS = 1.1.1.1", "DNS = 1.1.1.1\nMTU = 1280\nIncludedApplications = com.example.app")
        val result = WireGuardProfileEditor.update(configured, mtu = 1420, updateMtu = true)
        assertEquals(1, Regex("(?im)^\\s*MTU\\s*=").findAll(result).count())
        assertTrue(result.contains("MTU = 1420"))
        assertTrue(result.contains("IncludedApplications = com.example.app"))
    }

    @Test
    fun rejectsOutOfRangeMtu() {
        try {
            WireGuardProfileEditor.update(source, mtu = 100, updateMtu = true)
            throw AssertionError("Expected IOException")
        } catch (_: IOException) { }
    }

    @Test
    fun rejectsProfileWithoutInterfaceSection() {
        try {
            WireGuardProfileEditor.update("[Peer]\nPublicKey = abc\n")
            throw AssertionError("Expected IOException")
        } catch (_: IOException) { }
    }

    @Test
    fun normalizesLineEndingsAndRetainsPeerData() {
        val windows = source.replace("\n", "\r\n")
        val result = WireGuardProfileEditor.update(windows, mtu = 1360, updateMtu = true)
        assertFalse(result.contains("\r"))
        assertTrue(result.contains("[Peer]\nPublicKey = test-public-key"))
        assertTrue(result.endsWith("\n"))
    }
}
