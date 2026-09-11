package com.rimboard.keyboard.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A preset is the look and nothing else, and the list saying which keys those
 * are has to stay honest.
 *
 * [BackupDoc.PRESET_KEYS] is written out rather than derived from
 * `prefs_theme.xml`. Deriving it would keep the two in step automatically right
 * up until the regex stopped matching, and then presets would quietly start
 * dropping a setting with nothing failing. So the list is explicit and this
 * compares it against the screen: a look setting added and not filed here is a
 * build failure rather than a silent omission.
 *
 * The other half is the dangerous one. `BackupDoc.keysToRemove` deletes every
 * preference the incoming file does not carry -- correct for a backup, which
 * promises to replace your settings, and catastrophic for a preset, which
 * carries a dozen keys and would take the languages, the learned-word settings
 * and the dictionaries with it. The two documents differ by one field, so the
 * refusal is tested in both directions.
 */
class PresetKeysTest {

    private fun res(rel: String): String {
        for (p in listOf("src/main/res/$rel", "app/src/main/res/$rel")) {
            val f = File(p)
            if (f.isFile) return f.readText()
        }
        throw AssertionError("$rel not found from ${File(".").absolutePath}")
    }

    private fun lookScreenKeys(): List<String> =
        Regex("""android:key="([^"]+)"""")
            .findAll(res("xml/prefs_theme.xml"))
            .map { it.groupValues[1] }
            .toList()

    @Test
    fun `every setting on the look screen is carried or deliberately not`() {
        val onScreen = lookScreenKeys()
        assertTrue("no keys found; the scan has come away from the file",
            onScreen.size > 10)
        val unaccounted = onScreen.filter {
            it !in BackupDoc.PRESET_KEYS && it !in BackupDoc.PRESET_EXCLUDED
        }
        assertEquals(
            "these are on Look and feel and a preset neither carries nor " +
                "declines them, so sharing a look would silently drop them: " +
                unaccounted,
            emptyList<String>(), unaccounted
        )
    }

    @Test
    fun `nothing is both carried and declined`() {
        val both = BackupDoc.PRESET_KEYS intersect BackupDoc.PRESET_EXCLUDED
        assertEquals(emptySet<String>(), both)
    }

    @Test
    fun `a preset carries only look settings`() {
        val all = mapOf<String, Any?>(
            "theme" to "ocean",
            "key_borders" to true,
            // Everything below is somebody's own data or their install's, and
            // must not travel in something meant to be shared.
            "languages" to setOf("en", "tr"),
            "learn_words" to false,
            "contact_names" to true,
            "net_mode" to "on"
        )
        val settings = BackupDoc.presetSettings(all)
        assertNotNull(settings.optJSONObject("theme"))
        assertNotNull(settings.optJSONObject("key_borders"))
        for (leaked in listOf("languages", "learn_words", "contact_names", "net_mode")) {
            assertNull(
                "a preset is meant to be shareable, and this carries $leaked",
                settings.optJSONObject(leaked)
            )
        }
    }

    @Test
    fun `the restore path refuses a preset`() {
        val preset = JSONObject()
            .put("app", "RimBoard")
            .put("format", BackupDoc.FORMAT)
            .put("kind", BackupDoc.KIND_PRESET)
        val why = BackupDoc.refuse(preset)
        assertNotNull(
            "a preset accepted as a backup runs keysToRemove against a dozen " +
                "keys, which deletes everything else the user has set",
            why
        )
    }

    @Test
    fun `the preset path accepts a backup`() {
        // A backup holds every preset key among its own, and lifting the look
        // out of one is a reasonable thing to want. Only the other direction
        // destroys anything.
        val backup = JSONObject()
            .put("app", "RimBoard")
            .put("format", BackupDoc.FORMAT)
        assertNull(BackupDoc.refusePreset(backup))
        assertNull(BackupDoc.refuse(backup))
    }

    @Test
    fun `a file from another app is refused either way`() {
        val alien = JSONObject().put("app", "SomeoneElse").put("format", 1)
        assertNotNull(BackupDoc.refuse(alien))
        assertNotNull(BackupDoc.refusePreset(alien))
    }
}
