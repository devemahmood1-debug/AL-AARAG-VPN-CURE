package com.mahmood.vpn

import java.io.IOException
import java.util.Locale

/** Lossless editor for the [Interface] section of a wg-quick profile. */
internal object WireGuardProfileEditor {
    fun update(
        configText: String,
        includedApplications: Set<String>? = null,
        excludedApplications: Set<String>? = null,
        mtu: Int? = null,
        updateMtu: Boolean = false
    ): String {
        if (includedApplications != null && excludedApplications != null &&
            includedApplications.isNotEmpty() && excludedApplications.isNotEmpty()) {
            throw IOException("Included and excluded application rules are mutually exclusive")
        }
        includedApplications?.let(::validatePackageNames)
        excludedApplications?.let(::validatePackageNames)
        val updateApplications = includedApplications != null || excludedApplications != null
        val lines = configText.replace("\r\n", "\n").replace('\r', '\n').split('\n').toMutableList()
        val interfaceStart = lines.indexOfFirst { it.trim().equals("[Interface]", ignoreCase = true) }
        if (interfaceStart < 0) throw IOException("Missing [Interface] section")
        val nextSection = (interfaceStart + 1 until lines.size).firstOrNull {
            lines[it].trim().startsWith("[") && lines[it].trim().endsWith("]")
        } ?: lines.size
        val block = lines.subList(interfaceStart + 1, nextSection).toMutableList()
        block.removeAll { line ->
            val key = line.substringBefore('=', "").trim().lowercase(Locale.ROOT)
            (updateApplications && (key == "includedapplications" || key == "excludedapplications")) ||
                (updateMtu && key == "mtu")
        }
        val additions = ArrayList<String>()
        includedApplications?.let { apps ->
            if (apps.isNotEmpty()) additions.add("IncludedApplications = " + apps.sorted().joinToString(", "))
        }
        excludedApplications?.let { apps ->
            if (apps.isNotEmpty()) additions.add("ExcludedApplications = " + apps.sorted().joinToString(", "))
        }
        if (updateMtu && mtu != null) {
            if (mtu !in 576..9000) throw IOException("MTU must be between 576 and 9000")
            additions.add("MTU = $mtu")
        }
        block.addAll(additions)
        val rebuilt = lines.take(interfaceStart + 1) + block + lines.drop(nextSection)
        val result = rebuilt.joinToString("\n").trimEnd() + "\n"
        if (result.toByteArray(Charsets.UTF_8).size > 256 * 1024) throw IOException("Profile exceeds 256 KiB")
        return result
    }

    private fun validatePackageNames(applications: Set<String>) {
        val packageName = Regex("^[A-Za-z_][A-Za-z0-9_]*(?:\\\\.[A-Za-z_][A-Za-z0-9_]*)+$")
        if (applications.any { !packageName.matches(it) }) {
            throw IOException("Invalid Android application package name")
        }
    }
}
