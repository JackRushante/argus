package dev.argus.automation.connectivity

import dev.argus.automation.triggers.DeviceEventDemand
import dev.argus.automation.triggers.DeviceEventSource
import dev.argus.automation.triggers.IntentWatch
import dev.argus.automation.triggers.deviceEventSource
import dev.argus.engine.model.Action
import dev.argus.engine.model.ApprovalFingerprint
import dev.argus.engine.model.Automation
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.AutomationStatus
import dev.argus.engine.model.CreatedBy
import dev.argus.engine.model.ExitSpec
import dev.argus.engine.model.ScreenEvent
import dev.argus.engine.model.Trigger
import dev.argus.engine.runtime.AutomationStore
import dev.argus.engine.runtime.FireClaimRequest
import dev.argus.engine.runtime.FireClaimResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 0.8: le regole `intent_received` accendono la sentinella e dicono quali intent aspettare. */
class IntentDemandTest {
    private val ping = "com.example.watch.PING"
    private val other = "com.example.watch.OTHER"

    @Test
    fun `an intent trigger maps to the intent source`() {
        assertEquals(DeviceEventSource.INTENT, Trigger.IntentReceived(ping).deviceEventSource())
        assertEquals(DeviceEventSource.INTENT, Trigger.IntentReceived(ping, "msg", "ok").deviceEventSource())
    }

    @Test
    fun `armed intent rules turn the sentinel on and publish the source and the watched intents`() = runTest {
        val backend = RecordingBackend()
        val demand = DeviceEventDemand()
        val plain = rule("plain", Trigger.IntentReceived(ping))
        val withKey = rule("key", Trigger.IntentReceived(ping, "msg", "ok"))
        val another = rule("another", Trigger.IntentReceived(other, "n"))

        val report = ConnectivitySentinelCoordinator(
            RulesStore(listOf(plain, withKey, another)),
            backend,
            deviceEvents = demand,
        ).reconcile()

        assertTrue(report.active)
        assertEquals(1, backend.startCalls)
        assertEquals(setOf(DeviceEventSource.INTENT), demand.sources.value)
        assertEquals(
            setOf(IntentWatch(ping, null), IntentWatch(ping, "msg"), IntentWatch(other, "n")),
            demand.intentWatches.value,
        )
    }

    @Test
    fun `a disabled or unapproved rule is not watched, and the end trigger of a span is`() = runTest {
        val demand = DeviceEventDemand()
        val disabled = rule("disabled", Trigger.IntentReceived(ping)).copy(enabled = false)
        val review = rule("review", Trigger.IntentReceived(other)).copy(status = AutomationStatus.NEEDS_REVIEW)
        val span = rule("span", Trigger.Screen(ScreenEvent.ON))
            .copy(exit = ExitSpec(Trigger.IntentReceived("com.example.watch.END"), actions = listOf(Action.Vibrate(1))))

        ConnectivitySentinelCoordinator(
            RulesStore(listOf(disabled, review, span)),
            RecordingBackend(),
            deviceEvents = demand,
        ).reconcile()

        assertEquals(setOf(IntentWatch("com.example.watch.END", null)), demand.intentWatches.value)
        assertEquals(setOf(DeviceEventSource.SCREEN, DeviceEventSource.INTENT), demand.sources.value)
    }

    @Test
    fun `the watched intents follow the rules and the source goes away with the last one`() = runTest {
        val demand = DeviceEventDemand()
        val store = RulesStore(listOf(rule("a", Trigger.IntentReceived(ping))))
        val coordinator = ConnectivitySentinelCoordinator(store, RecordingBackend(), deviceEvents = demand)

        coordinator.reconcile()
        assertEquals(setOf(IntentWatch(ping, null)), demand.intentWatches.value)

        store.rules = listOf(rule("a", Trigger.IntentReceived(ping)), rule("b", Trigger.IntentReceived(other, "k")))
        coordinator.reconcile()
        assertEquals(setOf(IntentWatch(ping, null), IntentWatch(other, "k")), demand.intentWatches.value)

        store.rules = emptyList()
        coordinator.reconcile()
        assertTrue(demand.intentWatches.value.isEmpty())
        assertTrue(demand.sources.value.isEmpty())
    }

    private fun rule(id: String, trigger: Trigger) = Automation(
        id = AutomationId(id),
        name = id,
        createdBy = CreatedBy.USER,
        status = AutomationStatus.ARMED,
        trigger = trigger,
        actions = listOf(Action.ShowNotification("Argus", id)),
        enabled = true,
        approvalFingerprint = ApprovalFingerprint("a".repeat(64)),
    )

    private class RecordingBackend : ConnectivitySentinelBackend {
        var startCalls = 0
        override suspend fun start(): Boolean {
            startCalls += 1
            return true
        }

        override suspend fun stop(): Boolean = true
    }

    private class RulesStore(var rules: List<Automation>) : AutomationStore {
        override suspend fun get(id: AutomationId): Automation? = rules.singleOrNull { it.id == id }
        override suspend fun all(): List<Automation> = rules
        override fun observeAll(): Flow<List<Automation>> = flowOf(rules)
        override suspend fun armed(): List<Automation> = rules.filter {
            it.status == AutomationStatus.ARMED && it.enabled
        }
        override suspend fun delete(id: AutomationId) = Unit
        override suspend fun disable(id: AutomationId) = Unit
        override suspend fun disableIfApproved(id: AutomationId, fingerprint: ApprovalFingerprint) = false
        override suspend fun enableIfApproved(id: AutomationId, fingerprint: ApprovalFingerprint) = false
        override suspend fun markNeedsReview(id: AutomationId) = Unit
        override suspend fun markNeedsReviewIfApproved(id: AutomationId, fingerprint: ApprovalFingerprint) = false
        override suspend fun claimFire(request: FireClaimRequest): FireClaimResult = FireClaimResult.NotEligible
        override suspend fun recordFired(id: AutomationId, atMillis: Long) = Unit
        override suspend fun lastFiredAt(id: AutomationId): Long? = null
    }
}
