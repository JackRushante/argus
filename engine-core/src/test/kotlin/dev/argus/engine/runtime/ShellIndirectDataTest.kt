package dev.argus.engine.runtime

import dev.argus.engine.model.Action
import dev.argus.engine.model.ConfidentialityLabel
import dev.argus.engine.model.IntegrityLabel
import dev.argus.engine.model.ValueProvenance
import dev.argus.engine.model.VarType
import dev.argus.engine.model.VarValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * AS-5, AS-6, AS-10 (0.8.2): un dato esterno ostile che arriva a un'espressione, a un'altra shell o a una query passando
 * da funzioni, parametri, alias, variabili assegnate dopo, programmi che ne lanciano altri. `<x>` è il segnaposto.
 */
class ShellIndirectDataTest {
    private val hostile = "a[\$(id)]"

    /** Il comando risolto, o il codice con cui l'azione è bloccata. */
    private fun resolve(template: String, value: String = hostile): String {
        val scope = VarScope(
            mapOf(
                "x" to VarValue(
                    value, VarType.TEXT, IntegrityLabel.TAINTED, ConfidentialityLabel.PRIVATE, setOf(ValueProvenance.SMS),
                ),
            ),
        )
        return when (val result = TaintAwareInterpolator().resolve(Action.RunShell(template.replace("<x>", "\${x}")), scope)) {
            is ActionResolution.Blocked -> result.code
            is ActionResolution.Resolved -> (result.value.action as Action.RunShell).cmd
        }
    }

    private fun assertCodes(code: String, templates: List<String>) =
        assertEquals(templates.associateWith { code }, templates.associateWith { resolve(it) })

    private val indirect = listOf(
        "f() { [ \"\$1\" -gt 20 ] && echo hi; }; f <x>",
        "f() { eval \"echo \$1\"; }; f <x>",
        "set -- <x>; [ \"\$1\" -gt 5 ]",
        "set -- <x>; eval \"echo \$1\"",
        "set -- <x>; echo \"\$((\$1+1))\"",
        "chk() { [ \"\$v\" -gt 5 ]; }; v=<x>; chk",
        "while true; do [ \"\$v\" -gt 5 ] && break; v=<x>; done",
        "echo <x> | while read; do [ \"\$REPLY\" -gt 5 ]; done",
        "alias a=<x>; a",
    )

    @Test
    fun `functions, positional parameters, aliases and later assignments take only a whole number`() {
        assertCodes("shell_numeric_context", indirect)
        assertCodes(
            "shell_numeric_context",
            listOf(
                "function f { [ \"\$1\" -gt 20 ]; }; f <x>",
                "f ( ) { echo \"\$@\"; }\nf <x>",
                "set <x>; let \"y=\$1\"",
                "set -e -- <x>; echo \$1",
                "echo <x> > /sdcard/a; y=\$(date); f() { echo \"\$1\"; }; f \"\$y\"",
                // La catena si scopre solo rileggendo: b riceve il dato dopo che a lo ha copiato.
                "while true; do [ \"\$a\" -gt 5 ] && break; a=\$b; b=<x>; done",
            ),
        )
        // Un numero intero resta ammesso.
        assertEquals("f() { [ \"\$1\" -gt 20 ] && echo hi; }; f 42", resolve(indirect.first(), "42"))
    }

    @Test
    fun `a program that launches a shell, or an unknown one, never takes external data`() {
        assertCodes(
            "shell_quote_context",
            listOf(
                "ionice -c 3 sh -c \"echo <x>\"",
                "nc -l -p 1 sh -c \"echo <x>\"",
                "taskset 3 sh -c \"echo <x>\"",
                "chrt -f 1 sh -c \"echo <x>\"",
                "runcon u:r:shell:s0 /system/bin/sh -c \"echo <x>\"",
                "logwrapper sh -c \"echo <x>\"",
                "stdbuf -oL mksh -c \"echo <x>\"",
                "strace -f sh -c \"echo <x>\"",
                "ionice -c 3 \$SHELL -c \"echo <x>\"",
                "ionice python3 -c \"print('<x>')\"",
                "echo <x> | ionice -c 3 sh",
                "echo <x> | \$(which sh)",
                "echo <x> | `which sh`",
                "echo <x> \$(date) | sh",
                "echo <x> \$(date) | nice /system/bin/sh -s",
            ),
        )
    }

    /** Già rifiutati prima della 0.8.2: devono restarlo, con lo stesso codice. */
    @Test
    fun `what was already refused stays refused`() {
        assertCodes("shell_numeric_context", listOf("[ <x> -gt 20 ]", "v=<x>; [ \$v -gt 20 ]", "[[ <x> -gt 5 ]]"))
        assertCodes("shell_quote_context", listOf("sh -c \"echo <x>\"", "nice -n 5 sh -c \"echo <x>\""))
    }

    /** AS-10: per il database la condizione è codice. */
    @Test
    fun `the where of content takes only a whole number`() {
        val where = "content query --uri content://sms --where \"number='<x>'\""
        val injection = "' OR '1'='1"
        assertEquals("shell_numeric_context", resolve(where, injection))
        assertEquals("shell_numeric_context", resolve("n=<x>; content delete --uri content://sms --where \"_id=\$n\"", "1 OR 1=1"))
        assertEquals("shell_numeric_context", resolve("cmd content query --uri content://sms --where \"_id=<x>\"", "1 OR 1=1"))
        assertEquals("content query --uri content://sms --where \"number='3331234567'\"", resolve(where, "3331234567"))
        // Fuori dalla condizione il dato resta un argomento.
        assertEquals(
            "content insert --uri content://sms --bind body:s:'$injection'".replace(injection, injection.replace("'", "'\\''")),
            resolve("content insert --uri content://sms --bind body:s:<x>", injection),
        )
    }

    @Test
    fun `ordinary commands keep working with any text`() {
        listOf(
            "echo Luce su <x>",
            "log -t sh <x>",
            "am broadcast -a a.b --es who su --es text <x>",
            "set -e; echo <x>",
            "set -eo pipefail; echo <x> >> /sdcard/log",
            "echo <x> | while read; do echo \"\$REPLY\"; done",
            "cat /sdcard/f | awk '{print \$1}' > /sdcard/g; echo <x>",
            "echo <x> >> /sdcard/log; date | awk '{print \$1}'",
            "echo <x>; n=\$(ls | wc -l); echo \"\$n\"",
            "echo <x> \$(cat /sdcard/f | awk '{print \$1}')",
            "v=<x>; echo \"\$v\"",
            "[ \"\$a\" -gt 5 ]; v=<x>; echo \"\$v\"",
            "case <x> in a) echo a;; *) echo b;; esac",
            "( cd /sdcard && echo <x> )",
            "ls /sdcard/*.@(jpg|png); echo <x>",
        ).forEach { template ->
            val resolved = resolve(template)
            assertTrue("'a[\$(id)]'" in resolved || "\"a[\\$(id)]\"" in resolved, "$template -> $resolved")
        }
    }
}
