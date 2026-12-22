package dev.argus.nfc

import dev.argus.engine.model.Action
import dev.argus.engine.model.Automation
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.AutomationStatus
import dev.argus.engine.model.CreatedBy
import dev.argus.engine.model.ExitSpec
import dev.argus.engine.model.Trigger
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NfcTagComponentGateTest {
    private val time = Trigger.Time(cron = "0 8 * * *", tz = "Europe/Rome")
    private val tag = Trigger.NfcTag(tagId = "04:A1:B2:C3")

    private fun rule(trigger: Trigger, status: AutomationStatus, exit: ExitSpec? = null) = Automation(
        AutomationId("r"),
        "r",
        CreatedBy.USER,
        status,
        trigger,
        listOf(Action.ShowNotification("a", "b")),
        exit = exit,
    )

    @Test
    fun `only an armed rule with a tag turns the NFC entry on`() {
        assertFalse(needsNfcTags(listOf(rule(time, AutomationStatus.ARMED))))
        assertFalse(needsNfcTags(listOf(rule(tag, AutomationStatus.DISABLED))))
        assertTrue(needsNfcTags(listOf(rule(tag, AutomationStatus.ARMED))))
        assertTrue(needsNfcTags(listOf(rule(time, AutomationStatus.ARMED, ExitSpec(trigger = tag)))))
    }
}
