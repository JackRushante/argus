package dev.argus.brain

import kotlin.test.Test
import kotlin.test.assertTrue

/** 0.8 `intent_received`: il compilatore la propone per «quando l'app/orologio X invia l'intent Y», nella forma che l'app arma. */
class AgentMessageSupportIntent08Test {
    private val prompt = AgentMessageSupport.compileSystemText()
    private val flat = prompt.replace(Regex("\\s+"), " ")

    @Test
    fun `the schema line carries the three fields`() {
        assertTrue(
            "{\"type\":\"intent_received\", \"action\":string, \"extraKey\":string|null, \"extraMatch\":string|null}" in prompt,
        )
    }

    @Test
    fun `the model learns when to use it and what the action is`() {
        assertTrue("when app/watch X sends intent/broadcast Y" in flat)
        assertTrue("Gadgetbridge" in flat && "Bangle.js" in flat)
        assertTrue("the EXACT string the other app sends" in flat)
        assertTrue("android.* and com.android.* are refused" in flat)
        // Il valore da usare o filtrare va in extraKey.
        assertTrue("the name of ONE extra of that intent" in flat)
        assertTrue("trigger_payload var with field \"TEXT\"" in flat)
    }

    @Test
    fun `shell and macros are never allowed after it and the trigger is listed by its type name`() {
        assertTrue("never with intent_received (any app can send that broadcast)" in flat)
        assertTrue("the trigger can never start run_shell or ui_steps" in flat)
        assertTrue("\"user_mode_changed\", \"intent_received\"" in flat)
    }
}
