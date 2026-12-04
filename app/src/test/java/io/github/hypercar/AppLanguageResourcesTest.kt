package io.github.hypercar

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element

class AppLanguageResourcesTest {
    private val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
    private val argument = Regex("""%(\d+)\$[.\d]*([dfs])""")

    private fun strings(folder: String): Map<String, List<String>> = buildMap {
        val files = res.resolve(folder).listFiles { file -> file.extension == "xml" }.orEmpty()
        for (file in files) {
            val strings = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(file).getElementsByTagName("string")
            for (i in 0 until strings.length) {
                val string = strings.item(i) as Element
                if (string.getAttribute("translatable") == "false") continue
                val args = argument.findAll(string.textContent).map { it.value }.sorted().toList()
                check(put(string.getAttribute("name"), args) == null) { "Duplicate string in $folder: $string" }
            }
        }
    }

    @Test fun simplifiedChineseCoversEnglishResourcesAndPreservesFormatArguments() {
        val english = strings("values")
        val chinese = strings("values-b+zh+Hans")
        assertEquals(english.keys, chinese.keys)
        for ((key, args) in english) assertEquals(key, args, chinese[key])
    }
}
