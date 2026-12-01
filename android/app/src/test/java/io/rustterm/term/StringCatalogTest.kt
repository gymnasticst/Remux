package io.rustterm.term

import io.rustterm.terminal.L10n
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards the resource catalog: every English literal passed to `tr("…")` must
 * exist in values/strings.xml and values-ru/strings.xml, so a changed UI text
 * cannot silently lose its translation.
 */
class StringCatalogTest {
    private val module: File = listOf(File("."), File("android/app"), File("app"))
        .first { File(it, "src/main/java").isDirectory }

    @Test
    fun everyUiLiteralHasAnEntryInBothCatalogs() {
        val english = catalog(File(module, "src/main/res/values/strings.xml"))
        val russian = catalog(File(module, "src/main/res/values-ru/strings.xml"))
        val missingEn = mutableListOf<String>()
        val missingRu = mutableListOf<String>()
        for (literal in uiLiterals()) {
            val key = L10n.key(literal)
            if (key !in english) missingEn += "\"$literal\" -> $key"
            if (key !in russian) missingRu += "\"$literal\" -> $key"
        }
        assertTrue("Missing in values/strings.xml: $missingEn", missingEn.isEmpty())
        assertTrue("Missing in values-ru/strings.xml: $missingRu", missingRu.isEmpty())
    }

    @Test
    fun catalogsHaveTheSameKeysAndNoEmptyValues() {
        val english = catalog(File(module, "src/main/res/values/strings.xml"))
        val russian = catalog(File(module, "src/main/res/values-ru/strings.xml"))
        assertEquals(english.keys, russian.keys)
        assertTrue(english.values.none { it.isBlank() })
        assertTrue(russian.values.none { it.isBlank() })
    }

    @Test
    fun questionMarksGetADistinctKey() {
        assertEquals("s_reset_all_settings", L10n.key("Reset all settings"))
        assertEquals("s_reset_all_settings_q", L10n.key("Reset all settings?"))
        assertEquals("s_find_in_scrollback", L10n.key("Find in scrollback…"))
    }

    private fun uiLiterals(): Set<String> {
        val root = File(module, "src/main/java")
        val tr = Regex("""\btr\(\s*"((?:[^"\\]|\\.)*)"\s*\)""")
        val l10n = Regex("""L10n\.t\(\s*[^,]+,\s*"((?:[^"\\]|\\.)*)"\s*\)""")
        val found = HashSet<String>()
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val text = file.readText()
            (tr.findAll(text) + l10n.findAll(text)).forEach { found += unescape(it.groupValues[1]) }
        }
        return found
    }

    private fun unescape(s: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                out.append(
                    when (s[i + 1]) {
                        'n' -> '\n'
                        't' -> '\t'
                        '"' -> '"'
                        '\'' -> '\''
                        '\\' -> '\\'
                        else -> s[i + 1]
                    }
                )
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private fun catalog(file: File): Map<String, String> {
        val entry = Regex("""<string name="([^"]+)">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
        return entry.findAll(file.readText()).associate { it.groupValues[1] to it.groupValues[2] }
    }
}
