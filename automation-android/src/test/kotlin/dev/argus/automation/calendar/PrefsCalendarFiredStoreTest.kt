package dev.argus.automation.calendar

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.argus.engine.model.ApprovalFingerprint
import dev.argus.engine.model.AutomationId
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** 0.8.2: da quando una regola calendario è armata, ricordato per revisione approvata e attraverso i riavvii. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrefsCalendarFiredStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val id = AutomationId("meeting")
    private val first = ApprovalFingerprint("a".repeat(64))
    private val second = ApprovalFingerprint("b".repeat(64))

    @Test
    fun `the arming time survives a fresh store and starts again with a new approval or after a stop`() {
        assertEquals(1_000, PrefsCalendarFiredStore(context).trackedSince(id, first, 1_000))
        assertEquals(1_000, PrefsCalendarFiredStore(context).trackedSince(id, first, 5_000))
        assertEquals(6_000, PrefsCalendarFiredStore(context).trackedSince(id, second, 6_000))
        PrefsCalendarFiredStore(context).forget(id)
        assertEquals(7_000, PrefsCalendarFiredStore(context).trackedSince(id, second, 7_000))
    }
}
