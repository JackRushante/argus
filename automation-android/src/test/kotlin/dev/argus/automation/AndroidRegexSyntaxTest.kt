package dev.argus.automation

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Android compila le espressioni regolari con ICU, che rifiuta una graffa sciolta (`}` senza `\\`); la JVM dei test
 * la accetta, quindi un errore così si vede solo sul telefono, con la chiusura dell'app. Qui si leggono i sorgenti di
 * tutti i moduli e si cercano le graffe che non sono né un quantificatore né precedute da `\\`.
 */
class AndroidRegexSyntaxTest {
    @Test
    fun `no pattern of the app has a brace that Android refuses`() {
        val sources = requireNotNull(File("..").listFiles())
            .map { File(it, "src/main") }
            .filter(File::isDirectory)
            .flatMap { root -> root.walkTopDown().filter { it.extension == "kt" } }
        val literals = sources.flatMap { file ->
            CALL.findAll(file.readText()).map { call ->
                // Un pattern lungo può essere scritto come somma di stringhe.
                val pattern = LITERAL.findAll(call.value).joinToString("") { part ->
                    part.groups[1]?.value ?: part.groups[2]!!.value.replace("\\\\", "\\")
                }
                file.name to pattern.replace(TEMPLATE, "1")
            }
        }
        assertTrue(literals.size > 100, "letti solo ${literals.size} pattern: il test non trova più i sorgenti")
        assertEquals(emptyList(), literals.filter { (_, pattern) -> looseBrace(pattern) })
    }

    @Test
    fun `a loose brace is told from a quantifier, a class and an escape`() {
        assertTrue(looseBrace("""(\[0-9]|\\d)\{[4-8](,[4-8]?)?}"""))
        assertTrue(looseBrace("""a{b"""))
        listOf("""(\[0-9]|\\d)\{[4-8](,[4-8]?)?\}""", """[0-9]{4,8}""", """x{2,}""", """[{}]""", """[^]{}]""", """\p{L}+""")
            .forEach { assertEquals(false, looseBrace(it), it) }
    }

    private fun looseBrace(pattern: String): Boolean {
        var i = 0
        var inClass = false
        while (i < pattern.length) {
            val c = pattern[i]
            when {
                c == '\\' -> {
                    val property = pattern.getOrNull(i + 1) in PROPERTY && pattern.getOrNull(i + 2) == '{'
                    i = if (property) pattern.indexOf('}', i) else i + 1
                }
                inClass -> if (c == ']') inClass = false
                c == '[' -> {
                    inClass = true
                    if (pattern.getOrNull(i + 1) == '^') i++
                    if (pattern.getOrNull(i + 1) == ']') i++
                }
                c == '{' -> i += QUANTIFIER.matchAt(pattern, i)?.value?.lastIndex ?: return true
                c == '}' -> return true
            }
            i++
        }
        return false
    }

    private companion object {
        const val STRING = "(?:\"\"\"(.*?)\"\"\"|\"((?:[^\"\\\\]|\\\\.)*)\")"
        val LITERAL = Regex("(?s)$STRING")
        val CALL = Regex("(?s)(?:Regex|Pattern\\.compile)\\(\\s*$STRING(?:\\s*\\+\\s*$STRING)*")
        val TEMPLATE = Regex("\\$(?:\\{[^}]*\\}|[A-Za-z_][A-Za-z0-9_]*)")
        val QUANTIFIER = Regex("\\{[0-9]+(?:,[0-9]*)?\\}")
        val PROPERTY = setOf('p', 'P', 'x', 'u', 'N', 'k')
    }
}
