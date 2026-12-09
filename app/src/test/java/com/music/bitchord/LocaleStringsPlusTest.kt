package com.music.bitchord

import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * BitChord+ keeps its own strings in strings_plus.xml, apart from upstream's
 * strings.xml (see LocaleStringsTest). The Chinese catalogues are the ones the
 * fork maintains, so they must cover every fork key; other languages fall back
 * to English.
 */
class LocaleStringsPlusTest {

    private val resDir: File by lazy {
        val root = File(".").canonicalFile
        if (File(root, "app/src/main/res").exists()) File(root, "app/src/main/res") else File(root, "src/main/res")
    }

    private fun keys(file: File): Set<String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val out = mutableSetOf<String>()
        for (tag in listOf("string", "plurals", "string-array")) {
            val nodes = doc.getElementsByTagName(tag)
            for (i in 0 until nodes.length) {
                val element = nodes.item(i) as Element
                if (element.getAttribute("translatable") == "false") continue
                out += element.getAttribute("name")
            }
        }
        return out
    }

    @Test
    fun chineseCataloguesCoverEveryForkString() {
        val base = keys(File(resDir, "values/strings_plus.xml"))
        for (dir in listOf("values-zh-rTW", "values-zh-rHK", "values-b+zh+Hant", "values-zh")) {
            val missing = base - keys(File(resDir, "$dir/strings_plus.xml"))
            assertTrue("$dir/strings_plus.xml is missing $missing", missing.isEmpty())
        }
    }
}
