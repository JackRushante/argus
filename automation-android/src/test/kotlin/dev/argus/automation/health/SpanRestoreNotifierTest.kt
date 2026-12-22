package dev.argus.automation.health

import dev.argus.engine.model.ApprovalFingerprint
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.SpanRecord
import dev.argus.engine.model.SpanSlot
import dev.argus.engine.model.SpanValue
import dev.argus.engine.runtime.PendingRestore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** 0.8.2: un avviso solo per tutti i valori non tornati, tolto quando sono tornati o se gli avvisi sono spenti. */
class SpanRestoreNotifierTest {
    private fun waiting(slot: SpanSlot) = PendingRestore(
        AutomationId("r1"),
        ApprovalFingerprint("a".repeat(64)),
        SpanRecord(slot, SpanValue.Flag(true)),
        sinceMillis = 1_000,
    )

    @Test
    fun `one alert counts the values still to put back and goes away with the last`() = runTest {
        val shown = RecordingHealthNotifier()
        val notifier = SpanRestoreNotifier(FakeHealthAlertStore(), shown)
        notifier.update(listOf(waiting(SpanSlot.Wifi), waiting(SpanSlot.Nfc)))
        notifier.update(listOf(waiting(SpanSlot.Wifi)))
        notifier.update(emptyList())
        assertEquals(listOf(2, 1, null), shown.notRestored)
    }

    @Test
    fun `with health alerts off nothing is shown`() = runTest {
        val shown = RecordingHealthNotifier()
        SpanRestoreNotifier(FakeHealthAlertStore(enabled = false), shown).update(listOf(waiting(SpanSlot.Wifi)))
        assertEquals(listOf<Int?>(null), shown.notRestored)
    }
}
