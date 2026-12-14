package dev.argus.automation.triggers

import dev.argus.engine.runtime.VarScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 0.8 `intent_received`: lettura dell'extra, instradamento degli intent arrivati e freno alle raffiche. */
class IntentTriggerTest {
    private val ping = "com.example.watch.PING"

    // --- lettura dell'extra ---------------------------------------------------------------------

    @Test
    fun `supported extra types become text`() {
        assertEquals("ciao", intentExtraText { "ciao" })
        assertEquals("7", intentExtraText { 7 })
        assertEquals("70000000000", intentExtraText { 70_000_000_000L })
        assertEquals("false", intentExtraText { false })
        assertEquals("0.25", intentExtraText { 0.25 })
        assertEquals("1.5", intentExtraText { 1.5f })
    }

    @Test
    fun `unsupported types and a missing extra are absent`() {
        assertNull(intentExtraText { null })
        assertNull(intentExtraText { byteArrayOf(1, 2) })
        assertNull(intentExtraText { arrayOf("a") })
        assertNull(intentExtraText { arrayListOf("a") })
        assertNull(intentExtraText { mapOf("a" to "b") })
        assertNull(intentExtraText { 'c' })
    }

    @Test
    fun `a value over the runtime cap is absent`() {
        val cap = VarScope.MAX_RUNTIME_VALUE_CHARS
        assertEquals(cap, intentExtraText { "x".repeat(cap) }?.length)
        assertNull(intentExtraText { "x".repeat(cap + 1) })
    }

    @Test
    fun `a bad parcel never throws`() {
        assertNull(intentExtraText { throw RuntimeException("Parcelable encountered ClassNotFoundException") })
        assertNull(intentExtraText { throw ClassCastException() })
        assertNull(intentExtraText { throw IllegalStateException() })
    }

    // --- instradamento --------------------------------------------------------------------------

    private fun router(vararg watches: IntentWatch, guard: IntentFloodGuard = IntentFloodGuard()) =
        IntentEventRouter({ watches.toSet() }, guard)

    @Test
    fun `an action nobody watches is ignored and its extras are never read`() {
        val read = mutableListOf<String>()
        val result = router(IntentWatch(ping, "msg")).route("com.example.other", 1_000) { read += it; "x" }
        assertEquals(emptyList(), result)
        assertEquals(emptyList(), read)
        assertEquals(emptyList(), router(IntentWatch(ping, "msg")).route(null, 1_000) { "x" })
        assertEquals(emptyList(), router().route(ping, 1_000) { "x" })
    }

    @Test
    fun `a watched action without an extra delivers one event with no text`() {
        val read = mutableListOf<String>()
        val result = router(IntentWatch(ping, null)).route(ping, 1_000) { read += it; "x" }
        assertEquals(listOf(IntentDelivery(ping, null, null)), result)
        assertEquals(emptyList(), read)
    }

    @Test
    fun `each requested extra is read once and delivered as its own event`() {
        val values = mapOf("a" to "uno", "b" to null)
        val read = mutableListOf<String>()
        val result = router(
            IntentWatch(ping, "a"),
            IntentWatch(ping, "b"),
            IntentWatch(ping, null),
            IntentWatch("com.example.other", "z"),
        ).route(ping, 1_000) { read += it; values[it] }
        assertEquals(
            setOf(IntentDelivery(ping, "a", "uno"), IntentDelivery(ping, "b", null), IntentDelivery(ping, null, null)),
            result.toSet(),
        )
        assertEquals(3, result.size)
        assertEquals(listOf("a", "b"), read.sorted())
    }

    @Test
    fun `two rules reading the same extra share one event`() {
        val result = router(IntentWatch(ping, "a"), IntentWatch(ping, "a")).route(ping, 1_000) { "v" }
        assertEquals(listOf(IntentDelivery(ping, "a", "v")), result)
    }

    // --- freno alle raffiche --------------------------------------------------------------------

    @Test
    fun `a flood is cut after the window limit and resumes in the next window`() {
        val guard = IntentFloodGuard(maxPerWindow = 3, windowMillis = 1_000)
        val router = router(IntentWatch(ping, null), guard = guard)
        val accepted = (0 until 10).count { router.route(ping, 100L + it, { null }).isNotEmpty() }
        assertEquals(3, accepted)
        assertTrue(router.route(ping, 1_200, { null }).isNotEmpty())
    }

    @Test
    fun `the limit is per action and a clock that goes back does not freeze it`() {
        val guard = IntentFloodGuard(maxPerWindow = 1, windowMillis = 1_000)
        assertTrue(guard.allow(ping, 5_000))
        assertTrue(guard.allow("com.example.other", 5_000))
        assertTrue(!guard.allow(ping, 5_100))
        assertTrue(guard.allow(ping, 100))
    }

    @Test
    fun `the guard forgets actions that are no longer watched`() {
        val guard = IntentFloodGuard(maxPerWindow = 1, windowMillis = 60_000)
        assertTrue(guard.allow(ping, 1_000))
        guard.retainOnly(emptySet())
        assertTrue(guard.allow(ping, 1_001))
    }
}
