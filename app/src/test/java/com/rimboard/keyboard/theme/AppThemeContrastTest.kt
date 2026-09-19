package com.rimboard.keyboard.theme

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The app theme's colour *pairs*, and the rule that they are pairs.
 *
 * `Theme.RimBoard` overrode `colorPrimary` to the RimBoard blue and inherited
 * everything else from Material 3. That left the **label** on every filled
 * button at M3's baseline, which in the dark theme is a dark purple — so the
 * three buttons on the setup screen, the first thing a new install shows, were
 * #381E72 on #1A73E8. Measured off a device screenshot: **2.92:1**, against the
 * 4.5:1 WCAG AA asks for text that size.
 *
 * It survived because nothing here runs a theme. The keyboard's own palette has
 * carried an `accent`/`onAccent` pair since it was written and
 * [com.rimboard.keyboard.theme.KeyboardTheme] treats them as one thing; the
 * *app* theme is XML, where half a pair can be overridden and the other half
 * silently comes from somewhere else.
 *
 * So this reads the resource file rather than a Kotlin object. It is a
 * text-level check and deliberately so: the failure was a missing line in an
 * XML file, and that is exactly what it looks for.
 *
 * **A pair can also hide in a second file, and that is how this check went
 * half-blind.** The home screen moved the app's surfaces into named colours —
 * `<item name="colorSurface">@color/app_background</item>` — with a
 * `values-night` copy giving each one a dark value. Both are better practice
 * than a literal, and the earlier version of this test could not see either:
 * its regex matched only `#RRGGBB`, so a reference was not a declaration it
 * disagreed with, it was a declaration it never knew about. `colorSurface` was
 * claimed without `colorOnSurface` and the "set both or neither" rule below
 * reported nothing — the exact silence it exists to break. References are
 * resolved here now, an unresolvable one fails rather than being skipped, and
 * the night palette is measured as its own mode, which no test covered before.
 *
 * **Proved by mutation rather than by passing**, because a check that reads a
 * file it does not understand passes just as loudly as one that works. Deleting
 * the `colorOnSurface` line fails the pair rule — that is the tree exactly as it
 * stood, and the old test was green on it. Pointing an attribute at a colour
 * that exists nowhere fails `processResources` before any test runs, so that
 * case belongs to aapt and not here. The one this owns is the third: a colour
 * declared in `values-night` and **not** in `values` links cleanly, ships, and
 * resolves to nothing on a phone in light mode. aapt is happy, the app is not,
 * and the reference rule below is what catches it.
 */
class AppThemeContrastTest {

    /** Foreground/background attribute pairs Material resolves together. */
    private val pairs = listOf(
        "colorPrimary" to "colorOnPrimary",
        "colorSecondary" to "colorOnSecondary",
        "colorTertiary" to "colorOnTertiary",
        "colorError" to "colorOnError",
        "colorSurface" to "colorOnSurface",
        "colorPrimaryContainer" to "colorOnPrimaryContainer"
    )

    /** Unit tests run from the module directory; tolerate the project root too. */
    private fun res(): File =
        listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }

    private fun themesXml(): String = File(res(), "values/themes.xml").readText()

    /** `<color name="x">#RRGGBB</color>` in one values directory. */
    private fun palette(dir: String): Map<String, String> {
        val f = File(res(), "$dir/colors.xml")
        if (!f.isFile) return emptyMap()
        return Regex("""<color\s+name="([^"]+)"\s*>\s*(#[0-9A-Fa-f]{6,8})\s*</color>""")
            .findAll(f.readText())
            .associate { it.groupValues[1] to it.groupValues[2] }
    }

    /**
     * The two palettes this one theme resolves against.
     *
     * `Theme.Material3.DayNight` is a single style; its light and dark faces are
     * the same attribute names landing on different `values` folders. A theme
     * written with literals has one face and can be checked once. A theme
     * written with references has two — and the dark one is where Material's
     * baseline purple lived in the first place.
     */
    private fun modes(): List<Pair<String, Map<String, String>>> {
        val light = palette("values")
        return listOf("light" to light, "night" to light + palette("values-night"))
    }

    private val itemRe = Regex(
        """<item\s+name="([^"]+)"\s*>\s*(#[0-9A-Fa-f]{6,8}|@color/([A-Za-z0-9_]+))\s*</item>"""
    )

    /**
     * Every colour `<item>` in the theme, resolved against one mode's palette.
     *
     * An unresolved reference maps to null rather than being dropped. Dropping
     * it is what made this test quiet: a pair that cannot be read is not a pair
     * that is fine, and the reference test below turns it into a failure.
     */
    private fun items(xml: String, palette: Map<String, String>): Map<String, String?> =
        itemRe.findAll(xml).associate { m ->
            val raw = m.groupValues[2]
            m.groupValues[1] to
                if (raw.startsWith("@color/")) palette[m.groupValues[3]] else raw
        }

    /** The colours of one mode, with the unreadable references left out. */
    private fun declared(palette: Map<String, String>): Map<String, String> =
        items(themesXml(), palette).mapNotNull { (k, v) -> v?.let { k to it } }.toMap()

    private fun channels(hex: String): Triple<Int, Int, Int> {
        val h = hex.removePrefix("#").let { if (it.length == 8) it.substring(2) else it }
        return Triple(
            h.substring(0, 2).toInt(16),
            h.substring(2, 4).toInt(16),
            h.substring(4, 6).toInt(16)
        )
    }

    /** WCAG relative luminance. */
    private fun luminance(hex: String): Double {
        val (r, g, b) = channels(hex)
        fun f(v: Int): Double {
            val c = v / 255.0
            return if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * f(r) + 0.7152 * f(g) + 0.0722 * f(b)
    }

    private fun contrast(a: String, b: String): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /**
     * Tokens Material resolves together for a single control.
     *
     * A `SwitchCompat` under a Material 3 theme tints its **track** from
     * `colorPrimaryContainer` and its **thumb** from `colorPrimary`. Overriding
     * only `colorPrimary` therefore did not produce a blue switch: it produced
     * a blue thumb inside M3's baseline purple track, on every settings screen.
     *
     * That is the same fault as the button label and a different attribute, so
     * the rule worth holding is not "declare this one line" but **take a family
     * or leave it** — a half-claimed family is two palettes in one widget.
     */
    private val families = mapOf(
        "colorPrimary" to listOf(
            "colorOnPrimary", "colorPrimaryContainer", "colorOnPrimaryContainer"
        )
    )

    @Test
    fun `every colour reference in the theme resolves in both modes`() {
        val xml = themesXml()
        val missing = mutableListOf<String>()
        for ((mode, palette) in modes()) {
            for ((attr, hex) in items(xml, palette)) {
                if (hex == null) missing += "$mode: $attr names a colour $mode has no value for"
            }
        }
        assertTrue(
            "a theme attribute points at a colour resource this test cannot read, so every " +
                "rule below silently stops applying to it:\n" + missing.joinToString("\n"),
            missing.isEmpty()
        )
    }

    @Test
    fun `the night palette really is a second palette`() {
        // The instrument rather than the theme: if values-night/colors.xml were
        // moved or renamed, `night` would quietly become a second copy of
        // `light`, and the dark face would go unmeasured again while still
        // reporting a pass.
        val night = palette("values-night")
        assertTrue("values-night/colors.xml declares no colours", night.isNotEmpty())
        val light = palette("values")
        val overridden = night.keys.filter { light[it] != null && light[it] != night[it] }
        assertTrue(
            "values-night/colors.xml overrides nothing that values/colors.xml declares, so " +
                "the night mode measured below is the light one under another name",
            overridden.isNotEmpty()
        )
    }

    @Test
    fun `claiming a colour family means claiming all of it`() {
        for ((mode, palette) in modes()) {
            val have = declared(palette)
            val missing = families
                .filterKeys { it in have }
                .mapValues { (_, kin) -> kin.filter { it !in have } }
                .filterValues { it.isNotEmpty() }
            assertTrue(
                "in $mode, Theme.RimBoard declares ${missing.keys} but not " +
                    "${missing.values.flatten()}. Material resolves these together for one " +
                    "control, so the missing ones come from its own baseline palette — which " +
                    "is purple in the dark theme. That is how every settings switch got a " +
                    "purple track around a blue thumb.",
                missing.isEmpty()
            )
        }
    }

    @Test
    fun `overriding a colour also overrides the one written on top of it`() {
        for ((mode, palette) in modes()) {
            val have = declared(palette)
            val split = pairs.filter { (bg, fg) -> bg in have && fg !in have }
            assertTrue(
                "in $mode, Theme.RimBoard sets ${split.joinToString { it.first }} but not " +
                    "${split.joinToString { it.second }}. Material 3 will supply the missing " +
                    "half from its own baseline palette, which is purple in the dark theme — " +
                    "that is how the setup screen shipped with #381E72 lettering on a blue " +
                    "button. Set both or neither.",
                split.isEmpty()
            )
        }
    }

    @Test
    fun `each declared pair is readable`() {
        val report = StringBuilder()
        var worst = Double.MAX_VALUE
        var worstWhere = ""
        for ((mode, palette) in modes()) {
            val have = declared(palette)
            for ((bg, fg) in pairs) {
                val b = have[bg] ?: continue
                val f = have[fg] ?: continue
                val c = contrast(f, b)
                if (c < worst) {
                    worst = c
                    worstWhere = "$mode $fg $f on $bg $b"
                }
                report.append("%-5s %s %s on %s %s = %.2f:1\n".format(mode, fg, f, bg, b, c))
            }
        }
        assertTrue(
            "no colour pair is declared, so this test measures nothing",
            worst < Double.MAX_VALUE
        )
        println(report)
        // 4.5:1 is the WCAG AA bar for text below ~18pt, which button labels are.
        assertTrue(
            "$worstWhere is ${"%.2f".format(worst)}:1, under 4.5:1, and its text will be " +
                "hard to read.\n$report",
            worst >= 4.5
        )
    }

    @Test
    fun `the check would reject the colours that shipped`() {
        // The instrument, verified against the known-bad case rather than
        // trusted. Without this the arithmetic above could be wrong in the
        // safe direction and the test would pass on anything.
        assertTrue(
            "2.92:1 must read as a failure",
            contrast("#381E72", "#1A73E8") < 4.5
        )
        assertTrue(
            "white on the RimBoard blue must read as a pass",
            contrast("#FFFFFF", "#1A73E8") >= 4.5
        )
    }
}
