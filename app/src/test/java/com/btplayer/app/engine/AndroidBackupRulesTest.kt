package com.btplayer.app.engine

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

class AndroidBackupRulesTest {
    private val main = listOf(File("app/src/main"), File("src/main")).first { it.isDirectory }
    private val domains = setOf(
        "root", "database", "file", "sharedpref", "external",
        "device_root", "device_database", "device_file", "device_sharedpref",
    )

    private fun root(path: String): Element = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }.newDocumentBuilder().parse(main.resolve(path)).documentElement

    private fun Element.children(): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

    fun manifestDisablesBackupAndReferencesBothPolicies() {
        val android = "http://schemas.android.com/apk/res/android"
        val app = root("AndroidManifest.xml").children().single { it.tagName == "application" }
        assertEquals("false", app.getAttributeNS(android, "allowBackup"))
        assertEquals("@xml/backup_rules", app.getAttributeNS(android, "fullBackupContent"))
        assertEquals("@xml/data_extraction_rules", app.getAttributeNS(android, "dataExtractionRules"))
        check(!app.hasAttributeNS(android, "backupAgent"))
    }

    private fun checkExclusions(section: Element) {
        val excluded = section.children().map {
            assertEquals("exclude", it.tagName)
            assertEquals(".", it.getAttribute("path"))
            it.getAttribute("domain")
        }
        check(excluded.toSet() == domains && excluded.size == domains.size) {
            "Incomplete or duplicate exclusions in ${section.tagName}: $excluded"
        }
    }

    fun legacyBackupExcludesAllAppData() {
        val legacy = root("res/xml/backup_rules.xml")
        assertEquals("full-backup-content", legacy.tagName)
        checkExclusions(legacy)
    }

    fun cloudBackupAndDeviceTransferIndependentlyExcludeAllAppData() {
        val modern = root("res/xml/data_extraction_rules.xml")
        assertEquals("data-extraction-rules", modern.tagName)
        val channels = modern.children()
        assertEquals(listOf("cloud-backup", "device-transfer"), channels.map { it.tagName }.sorted())
        channels.forEach(::checkExclusions)
    }
}
