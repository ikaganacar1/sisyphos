package net.sisyphos.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

/** Chats and endpoint addresses must not leave the phone by backup or by device-to-device transfer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupRulesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** section tag -> excluded domains, and whether anything is included. */
    private fun rules(resId: Int): Pair<Map<String, Set<String>>, Boolean> {
        val excluded = mutableMapOf<String, MutableSet<String>>()
        var included = false
        var section = ""
        val parser = context.resources.getXml(resId)
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG) continue
            when (parser.name) {
                "cloud-backup", "device-transfer", "full-backup-content" -> section = parser.name
                "exclude" -> excluded.getOrPut(section) { mutableSetOf() } += parser.getAttributeValue(null, "domain")
                "include" -> included = true
            }
        }
        return excluded to included
    }

    private fun xml(name: String) = context.resources.getIdentifier(name, "xml", context.packageName).also {
        assertTrue("res/xml/$name.xml is missing", it != 0)
    }

    @Test
    fun theManifestPointsAtRulesThatExcludeEverything() {
        // Gradle runs unit tests in the module directory; ApplicationInfo does not expose these attributes.
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("""android:dataExtractionRules="@xml/data_extraction_rules""""))
        assertTrue(manifest.contains("""android:fullBackupContent="@xml/backup_rules""""))
        assertTrue(manifest.contains("""android:allowBackup="false""""))
        val domains = setOf("root", "file", "database", "sharedpref", "external")
        val (extraction, included) = rules(xml("data_extraction_rules"))
        assertFalse(included)
        assertEquals(setOf("cloud-backup", "device-transfer"), extraction.keys)
        for (section in extraction.values) assertTrue(section.containsAll(domains))
        val (full, fullIncluded) = rules(xml("backup_rules"))
        assertFalse(fullIncluded)
        assertTrue(full.getValue("full-backup-content").containsAll(domains))
    }
}
