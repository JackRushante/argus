package dev.argus.automation

import dev.argus.engine.runtime.SpanPhase
import dev.argus.engine.model.ExitSpec
import dev.argus.engine.model.Action
import dev.argus.engine.model.ApprovalFingerprints
import dev.argus.engine.model.Automation
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.AutomationStatus
import dev.argus.engine.model.ApprovalFingerprint
import dev.argus.engine.model.CreatedBy
import dev.argus.engine.model.SolarEvent
import dev.argus.engine.model.SolarSpec
import dev.argus.engine.model.TimePrecision
import dev.argus.engine.model.Trigger
import dev.argus.engine.runtime.AuditEvent
import dev.argus.engine.runtime.AuditKind
import dev.argus.engine.runtime.AuditSink
import dev.argus.engine.runtime.AutomationStore
import dev.argus.engine.runtime.FireClaimRequest
import dev.argus.engine.runtime.FireClaimResult
import dev.argus.engine.runtime.SolarSchedule
import dev.argus.engine.runtime.TriggerEnvelope
import dev.argus.engine.runtime.TriggerEvent
import dev.argus.engine.runtime.TriggerEventId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TimeAlarmCoordinatorTest {
    private val now = Instant.parse("2026-07-13T20:00:30Z")

    @Test
    fun `reconcile persists inexact fallback when exact access is unavailable`() = runTest {
        val automation = automation(
            Trigger.Time(
                at = "2026-07-13T22:00",
                tz = "UTC",
                precision = TimePrecision.EXACT,
            ),
        )
        val store = FakeAutomationStore(automation)
        val state = FakeTimeAlarmStateStore()
        val backend = FakeTimeAlarmBackend(exactAllowed = false)
        val coordinator = coordinator(store, state, backend)

        val report = coordinator.reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(automation.id), report.scheduled)
        assertEquals(ScheduledAlarmMode.INEXACT, state.get(automation.id)?.scheduledMode)
        assertEquals(TimePrecision.EXACT, state.get(automation.id)?.requestedPrecision)
        assertEquals(Instant.parse("2026-07-13T22:00:00Z").toEpochMilli(), state.get(automation.id)?.eventAtMillis)
    }

    @Test
    fun `permission grant upgrades a persisted fallback to exact`() = runTest {
        val automation = automation(
            Trigger.Time(
                at = "2026-07-13T22:00",
                tz = "UTC",
                precision = TimePrecision.EXACT,
            ),
        )
        val store = FakeAutomationStore(automation)
        val state = FakeTimeAlarmStateStore()
        val backend = FakeTimeAlarmBackend(exactAllowed = false)
        val coordinator = coordinator(store, state, backend)
        coordinator.reconcile(ReconcileReason.APP_START)

        backend.exactAllowed = true
        val report = coordinator.reconcile(ReconcileReason.EXACT_ALARM_PERMISSION_CHANGED)

        assertEquals(listOf(automation.id), report.scheduled)
        assertEquals(ScheduledAlarmMode.EXACT, state.get(automation.id)?.scheduledMode)
        assertEquals(emptyList(), backend.cancelled)
    }

    @Test
    fun `boot recreates a future OS registration even when Room already has it`() = runTest {
        val automation = automation(Trigger.Time(at = "2026-07-13T22:00", tz = "UTC"))
        val dueAt = Instant.parse("2026-07-13T22:00:00Z").toEpochMilli()
        val state = FakeTimeAlarmStateStore(record(automation, dueAt))
        val backend = FakeTimeAlarmBackend()

        val report = coordinator(FakeAutomationStore(automation), state, backend)
            .reconcile(ReconcileReason.BOOT)

        assertEquals(listOf(automation.id), report.scheduled)
        assertEquals(emptyList(), backend.cancelled)
        assertEquals(listOf(dueAt), backend.scheduled.map { it.eventAtMillis })
    }

    @Test
    fun `failed replacement keeps the previous registration recoverable`() = runTest {
        val old = automation(Trigger.Time(at = "2026-07-13T22:00", tz = "UTC"))
        val current = automation(Trigger.Time(at = "2026-07-13T23:00", tz = "UTC"))
        val oldAt = Instant.parse("2026-07-13T22:00:00Z").toEpochMilli()
        val previous = record(old, oldAt)
        val state = FakeTimeAlarmStateStore(previous)
        val backend = FakeTimeAlarmBackend(failSchedules = true)

        val report = coordinator(FakeAutomationStore(current), state, backend)
            .reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(current.id), report.failed)
        assertEquals(previous, state.get(current.id))
        assertEquals(emptyList(), backend.cancelled)
    }

    @Test
    fun `Room failure after OS replacement restores previous registration`() = runTest {
        val old = automation(Trigger.Time(at = "2026-07-13T22:00", tz = "UTC"))
        val current = automation(Trigger.Time(at = "2026-07-13T23:00", tz = "UTC"))
        val oldAt = Instant.parse("2026-07-13T22:00:00Z").toEpochMilli()
        val previous = record(old, oldAt)
        val state = FakeTimeAlarmStateStore(previous, failUpserts = true)
        val backend = FakeTimeAlarmBackend()

        val report = coordinator(FakeAutomationStore(current), state, backend)
            .reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(current.id), report.failed)
        assertEquals(previous, state.get(current.id))
        assertEquals(
            listOf(
                Instant.parse("2026-07-13T23:00:00Z").toEpochMilli(),
                oldAt,
            ),
            backend.scheduled.map { it.eventAtMillis },
        )
    }

    @Test
    fun `stale persisted registrations are cancelled`() = runTest {
        val store = FakeAutomationStore()
        val state = FakeTimeAlarmStateStore(
            ScheduledTimeAlarm(
                automationId = AutomationId("deleted"),
                approvalFingerprint = ApprovalFingerprint("0".repeat(64)),
                eventAtMillis = now.plusSeconds(60).toEpochMilli(),
                wakeAtMillis = now.plusSeconds(60).toEpochMilli(),
                requestedPrecision = TimePrecision.FLEXIBLE,
                scheduledMode = ScheduledAlarmMode.INEXACT,
                updatedAtMillis = now.toEpochMilli(),
            ),
        )
        val backend = FakeTimeAlarmBackend()

        val report = coordinator(store, state, backend).reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(AutomationId("deleted")), report.cancelled)
        assertNull(state.get(AutomationId("deleted")))
        assertEquals(listOf(AutomationId("deleted")), backend.cancelled)
    }

    @Test
    fun `alarm delivery uses a stable event id and schedules the next cron occurrence`() = runTest {
        val automation = automation(Trigger.Time(cron = "1 20 * * *", tz = "UTC"))
        val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
        val state = FakeTimeAlarmStateStore(
            ScheduledTimeAlarm(
                automationId = automation.id,
                approvalFingerprint = requireNotNull(automation.approvalFingerprint),
                eventAtMillis = dueAt,
                wakeAtMillis = dueAt,
                requestedPrecision = TimePrecision.FLEXIBLE,
                scheduledMode = ScheduledAlarmMode.INEXACT,
                updatedAtMillis = dueAt,
            ),
        )
        val dispatched = mutableListOf<TriggerEnvelope>()
        val coordinator = TimeAlarmCoordinator(
            store = FakeAutomationStore(automation),
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { dispatched += it },
            now = { now },
        )

        assertIs<AlarmDeliveryResult.Delivered>(
            coordinator.onAlarm(automation.id, requireNotNull(automation.approvalFingerprint), dueAt),
        )

        assertEquals(
            "time:${requireNotNull(automation.approvalFingerprint).value}:$dueAt",
            dispatched.single().id.value,
        )
        assertEquals(
            TriggerEvent.TimeFired(automation.id, requireNotNull(automation.approvalFingerprint)),
            dispatched.single().event,
        )
        assertEquals(
            Instant.parse("2026-07-13T20:01:00Z").toEpochMilli(),
            state.get(automation.id)?.eventAtMillis,
        )
    }

    @Test
    fun `one shot is disabled only after successful delivery`() = runTest {
        val automation = automation(Trigger.Time(at = "2026-07-13T20:00", tz = "UTC"))
        val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
        val store = FakeAutomationStore(automation)
        val state = FakeTimeAlarmStateStore(record(automation, dueAt))
        val oneShotConsumptions = ProcessOneShotConsumptionRegistry()
        val coordinator = TimeAlarmCoordinator(
            store = store,
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { },
            now = { now },
            oneShotConsumptions = oneShotConsumptions,
        )

        assertIs<AlarmDeliveryResult.Delivered>(
            coordinator.onAlarm(automation.id, requireNotNull(automation.approvalFingerprint), dueAt),
        )

        assertEquals(AutomationStatus.DISABLED, store.get(automation.id)?.status)
        assertNull(state.get(automation.id))
        assertTrue(
            oneShotConsumptions.wasAutoConsumed(
                TriggerEventId("time:${automation.approvalFingerprint!!.value}:$dueAt"),
            ),
        )
    }

    @Test
    fun `one shot delivery cannot disable a newer approved revision`() = runTest {
        val old = automation(Trigger.Time(at = "2026-07-13T20:00", tz = "UTC"))
        val unsignedNew = old.copy(
            name = "revised",
            actions = listOf(Action.ShowNotification("Argus", "new revision")),
            approvalFingerprint = null,
        )
        val revised = unsignedNew.copy(approvalFingerprint = ApprovalFingerprints.of(unsignedNew))
        val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
        val store = FakeAutomationStore(old)
        val state = FakeTimeAlarmStateStore(record(old, dueAt))
        val coordinator = TimeAlarmCoordinator(
            store = store,
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { store.replace(revised) },
            now = { now },
        )

        assertIs<AlarmDeliveryResult.Delivered>(
            coordinator.onAlarm(old.id, requireNotNull(old.approvalFingerprint), dueAt),
        )

        assertEquals(revised, store.get(old.id))
        assertEquals(AutomationStatus.ARMED, store.get(old.id)?.status)
    }

    @Test
    fun `revision arriving during conditional disable is rescheduled`() = runTest {
        val old = automation(Trigger.Time(at = "2026-07-13T20:00", tz = "UTC"))
        val unsignedNew = old.copy(
            name = "future revision",
            trigger = Trigger.Time(at = "2026-07-13T22:00", tz = "UTC"),
            approvalFingerprint = null,
        )
        val revised = unsignedNew.copy(approvalFingerprint = ApprovalFingerprints.of(unsignedNew))
        val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
        val store = FakeAutomationStore(old).apply {
            beforeConditionalDisable = { replace(revised) }
        }
        val state = FakeTimeAlarmStateStore(record(old, dueAt))
        val backend = FakeTimeAlarmBackend()

        val result = coordinator(store, state, backend).onAlarm(
            old.id,
            requireNotNull(old.approvalFingerprint),
            dueAt,
        )

        assertIs<AlarmDeliveryResult.Delivered>(result)
        assertEquals(revised.approvalFingerprint, state.get(revised.id)?.approvalFingerprint)
        assertEquals(
            Instant.parse("2026-07-13T22:00:00Z").toEpochMilli(),
            state.get(revised.id)?.eventAtMillis,
        )
    }

    @Test
    fun `failed delivery keeps the due record for recovery with the same event id`() = runTest {
        val automation = automation(Trigger.Time(at = "2026-07-13T20:00", tz = "UTC"))
        val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
        val store = FakeAutomationStore(automation)
        val state = FakeTimeAlarmStateStore(record(automation, dueAt))
        var fail = true
        val dispatched = mutableListOf<String>()
        val coordinator = TimeAlarmCoordinator(
            store = store,
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher {
                dispatched += it.id.value
                if (fail) error("process died")
            },
            now = { now },
        )

        assertIs<AlarmDeliveryResult.Failed>(
            coordinator.onAlarm(automation.id, requireNotNull(automation.approvalFingerprint), dueAt),
        )
        assertEquals(dueAt, state.get(automation.id)?.eventAtMillis)
        fail = false
        val report = coordinator.reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(automation.id), report.recovered)
        val eventId = "time:${requireNotNull(automation.approvalFingerprint).value}:$dueAt"
        assertEquals(listOf(eventId, eventId), dispatched)
        assertEquals(AutomationStatus.DISABLED, store.get(automation.id)?.status)
    }

    @Test
    fun `failed recurring reschedule keeps due record and reports recovery needed`() = runTest {
        val automation = automation(Trigger.Time(cron = "1 20 * * *", tz = "UTC"))
        val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
        val previous = record(automation, dueAt)
        val state = FakeTimeAlarmStateStore(previous)
        val backend = FakeTimeAlarmBackend(failSchedules = true)
        val coordinator = coordinator(FakeAutomationStore(automation), state, backend)

        assertEquals(
            AlarmDeliveryResult.Failed("reschedule_failed"),
            coordinator.onAlarm(
                automation.id,
                requireNotNull(automation.approvalFingerprint),
                dueAt,
            ),
        )
        assertEquals(previous, state.get(automation.id))
    }

    @Test
    fun `stale redelivery is ignored`() = runTest {
        val automation = automation(Trigger.Time(cron = "1 20 * * *", tz = "UTC"))
        val current = now.plusSeconds(60).toEpochMilli()
        val state = FakeTimeAlarmStateStore(record(automation, current))

        val result = coordinator(
            FakeAutomationStore(automation),
            state,
            FakeTimeAlarmBackend(),
        ).onAlarm(
            automation.id,
            requireNotNull(automation.approvalFingerprint),
            current - 60_000,
        )

        assertIs<AlarmDeliveryResult.Ignored>(result)
        assertEquals(current, state.get(automation.id)?.eventAtMillis)
    }

    @Test
    fun `old pending intent cannot fire a new approval at the same timestamp`() = runTest {
        val old = automation(Trigger.Time(at = "2026-07-13T22:00", tz = "UTC"))
        val unsignedCurrent = old.copy(
            actions = listOf(Action.ShowNotification("Argus", "edited")),
            approvalFingerprint = null,
        )
        val current = unsignedCurrent.copy(
            approvalFingerprint = ApprovalFingerprints.of(unsignedCurrent),
        )
        val dueAt = Instant.parse("2026-07-13T22:00:00Z").toEpochMilli()
        val state = FakeTimeAlarmStateStore(record(current, dueAt))
        val dispatched = mutableListOf<TriggerEnvelope>()
        val coordinator = TimeAlarmCoordinator(
            store = FakeAutomationStore(current),
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { dispatched += it },
            now = { now },
        )

        val result = coordinator.onAlarm(
            current.id,
            requireNotNull(old.approvalFingerprint),
            dueAt,
        )

        assertIs<AlarmDeliveryResult.Ignored>(result)
        assertEquals(emptyList(), dispatched)
        assertEquals(current.approvalFingerprint, state.get(current.id)?.approvalFingerprint)
    }

    @Test
    fun `valid OS alarm without Room record is delivered after process death`() = runTest {
        val automation = automation(Trigger.Time(at = "2026-07-13T20:00", tz = "UTC"))
        val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
        val store = FakeAutomationStore(automation)
        val dispatched = mutableListOf<TriggerEnvelope>()
        val coordinator = TimeAlarmCoordinator(
            store = store,
            state = FakeTimeAlarmStateStore(),
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { dispatched += it },
            now = { now },
        )

        val result = coordinator.onAlarm(
            automation.id,
            requireNotNull(automation.approvalFingerprint),
            dueAt,
        )

        assertIs<AlarmDeliveryResult.Delivered>(result)
        assertEquals(1, dispatched.size)
        assertEquals(AutomationStatus.DISABLED, store.get(automation.id)?.status)
    }

    @Test
    fun `missing Room record is recreated before a failed dispatch`() = runTest {
        val automation = automation(Trigger.Time(at = "2026-07-13T20:00", tz = "UTC"))
        val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
        val state = FakeTimeAlarmStateStore()
        val coordinator = TimeAlarmCoordinator(
            store = FakeAutomationStore(automation),
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { error("process died") },
            now = { now },
        )

        val result = coordinator.onAlarm(
            automation.id,
            requireNotNull(automation.approvalFingerprint),
            dueAt,
        )

        assertIs<AlarmDeliveryResult.Failed>(result)
        assertEquals(dueAt, state.get(automation.id)?.eventAtMillis)
    }

    @Test
    fun `expired edit cancels the old future registration`() = runTest {
        val old = automation(Trigger.Time(at = "2026-07-13T22:00", tz = "UTC"))
        val current = automation(Trigger.Time(at = "2026-07-13T19:00", tz = "UTC"))
        val oldAt = Instant.parse("2026-07-13T22:00:00Z").toEpochMilli()
        val state = FakeTimeAlarmStateStore(record(old, oldAt))
        val backend = FakeTimeAlarmBackend()
        val store = FakeAutomationStore(current)

        val report = coordinator(store, state, backend).reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(current.id), report.cancelled)
        assertEquals(listOf(current.id), backend.cancelled)
        assertNull(state.get(current.id))
        assertEquals(AutomationStatus.DISABLED, store.get(current.id)?.status)
    }

    @Test
    fun `expired one-shot reconcile records SCHEDULING_FAILED expired`() = runTest {
        val automation = automation(Trigger.Time(at = "2026-07-13T19:00", tz = "UTC"))
        val store = FakeAutomationStore(automation)
        val state = FakeTimeAlarmStateStore()
        val audit = ScheduleAuditRecorder()
        val coordinator = TimeAlarmCoordinator(
            store = store,
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { },
            now = { now },
            audit = audit,
        )

        coordinator.reconcile(ReconcileReason.APP_START)

        assertEquals(AutomationStatus.DISABLED, store.get(automation.id)?.status)
        val event = audit.events.single { it.kind == AuditKind.SCHEDULING_FAILED }
        assertEquals("expired", event.detail)
        assertEquals(automation.id, event.automationId)
        // Lifecycle: la sparizione dalla lista armate resta tracciata come disable esplicito.
        val disabled = audit.events.single { it.kind == AuditKind.RULE_DISABLED }
        assertEquals("expired", disabled.detail)
        assertEquals(automation.id, disabled.automationId)
    }

    @Test
    fun `one-shot delivery records RULE_DISABLED one_shot_consumed`() = runTest {
        val automation = automation(Trigger.Time(at = "2026-07-13T20:00", tz = "UTC"))
        val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
        val store = FakeAutomationStore(automation)
        val state = FakeTimeAlarmStateStore(record(automation, dueAt))
        val audit = ScheduleAuditRecorder()
        val coordinator = TimeAlarmCoordinator(
            store = store,
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { },
            now = { now },
            audit = audit,
        )

        assertIs<AlarmDeliveryResult.Delivered>(
            coordinator.onAlarm(automation.id, requireNotNull(automation.approvalFingerprint), dueAt),
        )

        assertEquals(AutomationStatus.DISABLED, store.get(automation.id)?.status)
        val event = audit.events.single { it.kind == AuditKind.RULE_DISABLED }
        assertEquals("one_shot_consumed", event.detail)
        assertEquals(automation.id, event.automationId)
    }

    @Test
    fun `planner failure quarantines the rule and records RULE_NEEDS_REVIEW planner_failed`() = runTest {
        // Timezone invalida: TimeSpecs.nextFire lancia e il coordinator quarantena la revisione.
        val automation = automation(Trigger.Time(at = "2026-07-13T22:00", tz = "Mars/Olympus"))
        val store = FakeAutomationStore(automation)
        val audit = ScheduleAuditRecorder()
        val coordinator = TimeAlarmCoordinator(
            store = store,
            state = FakeTimeAlarmStateStore(),
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { },
            now = { now },
            audit = audit,
        )

        val report = coordinator.reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(automation.id), report.failed)
        assertEquals(AutomationStatus.NEEDS_REVIEW, store.get(automation.id)?.status)
        val event = audit.events.single { it.kind == AuditKind.RULE_NEEDS_REVIEW }
        assertEquals("planner_failed", event.detail)
        assertEquals(automation.id, event.automationId)
    }

    @Test
    fun `backend schedule failure records SCHEDULING_FAILED scheduling_failed`() = runTest {
        val automation = automation(Trigger.Time(at = "2026-07-13T22:00", tz = "UTC"))
        val store = FakeAutomationStore(automation)
        val state = FakeTimeAlarmStateStore()
        val audit = ScheduleAuditRecorder()
        val coordinator = TimeAlarmCoordinator(
            store = store,
            state = state,
            backend = FakeTimeAlarmBackend(failSchedules = true),
            dispatcher = TimeEventDispatcher { },
            now = { now },
            audit = audit,
        )

        val report = coordinator.reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(automation.id), report.failed)
        val event = audit.events.single { it.kind == AuditKind.SCHEDULING_FAILED }
        assertEquals("scheduling_failed", event.detail)
    }

    // --- Trigger.Time.afterMs: ritardo relativo one-shot, ancora congelata e ri-armabile ---

    @Test
    fun `relative afterMs anchors on first reconcile and stays frozen across later reconciles`() = runTest {
        val start = Instant.parse("2026-07-13T20:00:00Z")
        var clock = start
        val automation = automation(Trigger.Time(afterMs = 120_000, tz = "UTC"))
        val state = FakeTimeAlarmStateStore()
        val backend = FakeTimeAlarmBackend()
        val coordinator = TimeAlarmCoordinator(
            store = FakeAutomationStore(automation),
            state = state,
            backend = backend,
            dispatcher = TimeEventDispatcher { },
            now = { clock },
        )

        // 1° reconcile: ancora = now + afterMs, persistita e schedulata una sola volta.
        val anchor = start.plusMillis(120_000).toEpochMilli()
        val first = coordinator.reconcile(ReconcileReason.APP_START)
        assertEquals(listOf(automation.id), first.scheduled)
        assertEquals(anchor, state.get(automation.id)?.eventAtMillis)
        assertEquals(1, backend.scheduled.size)

        // now avanza: senza il freeze l'ancora slitterebbe a now+afterMs. Deve restare congelata.
        clock = start.plusSeconds(30)
        val second = coordinator.reconcile(ReconcileReason.CAPABILITY_CHANGED)
        assertEquals(emptyList(), second.scheduled) // UNCHANGED, nessuna nuova schedule
        assertEquals(anchor, state.get(automation.id)?.eventAtMillis)
        assertEquals(1, backend.scheduled.size) // il backend NON è stato richiamato

        // All'avvio la sveglia si ri-registra sempre (B17), ma sulla STESSA ancora congelata.
        clock = start.plusSeconds(60)
        val third = coordinator.reconcile(ReconcileReason.APP_START)
        assertEquals(listOf(automation.id), third.scheduled)
        assertEquals(anchor, state.get(automation.id)?.eventAtMillis)
        assertEquals(listOf(anchor, anchor), backend.scheduled.map { it.eventAtMillis })
    }

    // --- B17: dopo un arresto forzato le sveglie si ricreano ----------------------------------

    @Test
    fun `app start re-registers every armed time rule even when Room already has the record`() = runTest {
        val first = automation(Trigger.Time(at = "2026-07-13T22:00", tz = "UTC"), "a1")
        val second = automation(Trigger.Time(cron = "0 23 * * *", tz = "UTC"), "a2")
        val firstAt = Instant.parse("2026-07-13T22:00:00Z").toEpochMilli()
        val secondAt = Instant.parse("2026-07-13T23:00:00Z").toEpochMilli()
        // Stato persistito identico a ciò che il planner calcolerebbe: prima era UNCHANGED.
        val state = FakeTimeAlarmStateStore(record(first, firstAt), record(second, secondAt))
        val backend = FakeTimeAlarmBackend()

        val report = coordinator(FakeAutomationStore(first, second), state, backend)
            .reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(first.id, second.id), report.scheduled)
        assertEquals(
            listOf(first.id to firstAt, second.id to secondAt),
            backend.scheduled.map { it.automationId to it.eventAtMillis },
        )
        assertEquals(emptyList(), backend.cancelled)
    }

    // --- B37: cambio d'ora, le occorrenze perse si recuperano ---------------------------------

    @Test
    fun `time change right after boot recovers the occurrence missed while the phone was off`() = runTest {
        var clock = Instant.parse("2026-07-14T08:55:00Z")
        val automation = automation(Trigger.Time(cron = "0 9 * * *", tz = "UTC"))
        val dueAt = Instant.parse("2026-07-14T09:00:00Z").toEpochMilli()
        val nextAt = Instant.parse("2026-07-15T09:00:00Z").toEpochMilli()
        val state = FakeTimeAlarmStateStore(record(automation, dueAt))
        val backend = FakeTimeAlarmBackend()
        val dispatched = mutableListOf<TriggerEnvelope>()
        val coordinator = TimeAlarmCoordinator(
            store = FakeAutomationStore(automation),
            state = state,
            backend = backend,
            dispatcher = TimeEventDispatcher { dispatched += it },
            now = { clock },
        )

        // Boot alle 8:55: l'occorrenza delle 9:00 non è ancora dovuta, si riprogramma soltanto.
        coordinator.reconcile(ReconcileReason.BOOT)
        assertEquals(emptyList(), dispatched)
        assertEquals(dueAt, state.get(automation.id)?.eventAtMillis)

        // L'orario di rete porta l'orologio alle 10:00: l'occorrenza delle 9:00 è dovuta.
        clock = Instant.parse("2026-07-14T10:00:00Z")
        val report = coordinator.reconcile(ReconcileReason.TIME_CHANGED)

        assertEquals(listOf(automation.id), report.recovered)
        assertEquals(emptyList(), report.cancelled)
        assertEquals(
            listOf("time:${requireNotNull(automation.approvalFingerprint).value}:$dueAt"),
            dispatched.map { it.id.value },
        )
        assertEquals(nextAt, state.get(automation.id)?.eventAtMillis)
        assertEquals(nextAt, backend.scheduled.last().eventAtMillis)

        // Un secondo cambio d'ora non riconsegna la stessa occorrenza.
        coordinator.reconcile(ReconcileReason.TIME_CHANGED)
        assertEquals(1, dispatched.size)
    }

    @Test
    fun `timezone change recovers a due record like a time change`() = runTest {
        val automation = automation(Trigger.Time(cron = "0 9 * * *", tz = "UTC"))
        val dueAt = now.minusSeconds(3_600).toEpochMilli()
        val state = FakeTimeAlarmStateStore(record(automation, dueAt))
        val dispatched = mutableListOf<TriggerEnvelope>()
        val coordinator = TimeAlarmCoordinator(
            store = FakeAutomationStore(automation),
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { dispatched += it },
            now = { now },
        )

        val report = coordinator.reconcile(ReconcileReason.TIMEZONE_CHANGED)

        assertEquals(listOf(automation.id), report.recovered)
        assertEquals(emptyList(), report.cancelled)
        assertEquals(
            listOf("time:${requireNotNull(automation.approvalFingerprint).value}:$dueAt"),
            dispatched.map { it.id.value },
        )
    }

    @Test
    fun `relative afterMs one shot is disabled after delivery like at`() = runTest {
        val automation = automation(Trigger.Time(afterMs = 120_000, tz = "UTC"))
        val dueAt = now.plusSeconds(30).toEpochMilli()
        val store = FakeAutomationStore(automation)
        val state = FakeTimeAlarmStateStore(record(automation, dueAt))
        val coordinator = coordinator(store, state, FakeTimeAlarmBackend())

        assertIs<AlarmDeliveryResult.Delivered>(
            coordinator.onAlarm(automation.id, requireNotNull(automation.approvalFingerprint), dueAt),
        )

        assertEquals(AutomationStatus.DISABLED, store.get(automation.id)?.status)
        assertNull(state.get(automation.id))
    }

    @Test
    fun `re-armed relative rule gets a fresh anchor after the previous one fired`() = runTest {
        var clock = Instant.parse("2026-07-13T20:00:00Z")
        val armed = automation(Trigger.Time(afterMs = 120_000, tz = "UTC"))
        val store = FakeAutomationStore(armed)
        val state = FakeTimeAlarmStateStore()
        val coordinator = TimeAlarmCoordinator(
            store = store,
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { },
            now = { clock },
        )

        coordinator.reconcile(ReconcileReason.APP_START)
        val firstAnchor = clock.plusMillis(120_000).toEpochMilli()
        assertEquals(firstAnchor, state.get(armed.id)?.eventAtMillis)

        // Lo scatto one-shot disabilita la regola e cancella il record persistito.
        clock = clock.plusMillis(120_000)
        assertIs<AlarmDeliveryResult.Delivered>(
            coordinator.onAlarm(armed.id, requireNotNull(armed.approvalFingerprint), firstAnchor),
        )
        assertNull(state.get(armed.id))
        assertEquals(AutomationStatus.DISABLED, store.get(armed.id)?.status)

        // Ri-arm: stessa regola tornata ARMED (fingerprint invariato), clock avanzato.
        store.replace(armed.copy(status = AutomationStatus.ARMED, enabled = true))
        clock = clock.plusSeconds(300)
        coordinator.reconcile(ReconcileReason.APP_START)
        val secondAnchor = clock.plusMillis(120_000).toEpochMilli()
        assertEquals(secondAnchor, state.get(armed.id)?.eventAtMillis)
        assertNotEquals(firstAnchor, secondAnchor)
    }

    // --- B1 (0.7.2): una revisione nuova non eredita l'ancora della vecchia -------------------

    @Test
    fun `edited relative rule gets a fresh anchor instead of the old revision's one`() = runTest {
        val old = automation(Trigger.Time(afterMs = 600_000, tz = "UTC"))
        val edited = automation(Trigger.Time(afterMs = 3 * 3_600_000L, tz = "UTC"))
        val oldAnchor = now.plusSeconds(300).toEpochMilli()
        val state = FakeTimeAlarmStateStore(record(old, oldAnchor))
        val backend = FakeTimeAlarmBackend()

        val report = coordinator(FakeAutomationStore(edited), state, backend)
            .reconcile(ReconcileReason.CAPABILITY_CHANGED)

        val fresh = now.plusMillis(3 * 3_600_000L).toEpochMilli()
        assertEquals(listOf(edited.id), report.scheduled)
        assertEquals(fresh, state.get(edited.id)?.eventAtMillis)
        assertEquals(edited.approvalFingerprint, state.get(edited.id)?.approvalFingerprint)
        assertEquals(fresh, backend.scheduled.single().eventAtMillis)
    }

    @Test
    fun `edited relative rule with a past old anchor does not fire at once`() = runTest {
        val old = automation(Trigger.Time(afterMs = 600_000, tz = "UTC"))
        val edited = automation(Trigger.Time(afterMs = 3 * 3_600_000L, tz = "UTC"))
        val oldAnchor = now.minusSeconds(60).toEpochMilli()
        val store = FakeAutomationStore(edited)
        val state = FakeTimeAlarmStateStore(record(old, oldAnchor))
        val dispatched = mutableListOf<TriggerEnvelope>()
        val coordinator = TimeAlarmCoordinator(
            store = store,
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { dispatched += it },
            now = { now },
        )

        coordinator.reconcile(ReconcileReason.APP_START)
        // Anche la vecchia sveglia del sistema, se arriva, non consegna nulla.
        coordinator.onAlarm(old.id, fingerprint(old), oldAnchor)

        assertEquals(emptyList(), dispatched)
        assertEquals(AutomationStatus.ARMED, store.get(edited.id)?.status)
        assertEquals(now.plusMillis(3 * 3_600_000L).toEpochMilli(), state.get(edited.id)?.eventAtMillis)
    }

    @Test
    fun `edited at rule with a past old occurrence is rescheduled without firing`() = runTest {
        val old = automation(Trigger.Time(at = "2026-07-13T19:00", tz = "UTC"))
        val edited = automation(Trigger.Time(at = "2026-07-13T23:00", tz = "UTC"))
        val oldAt = Instant.parse("2026-07-13T19:00:00Z").toEpochMilli()
        val state = FakeTimeAlarmStateStore(record(old, oldAt))
        val dispatched = mutableListOf<TriggerEnvelope>()
        val coordinator = TimeAlarmCoordinator(
            store = FakeAutomationStore(edited),
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { dispatched += it },
            now = { now },
        )

        coordinator.reconcile(ReconcileReason.APP_START)

        assertEquals(emptyList(), dispatched)
        assertEquals(
            Instant.parse("2026-07-13T23:00:00Z").toEpochMilli(),
            state.get(edited.id)?.eventAtMillis,
        )
    }

    @Test
    fun `re-enable after a deferred disable cleanup does not recover the old anchor`() = runTest {
        var clock = now
        val armed = automation(Trigger.Time(afterMs = 600_000, tz = "UTC"))
        val store = FakeAutomationStore(armed)
        val state = FakeTimeAlarmStateStore()
        val dispatched = mutableListOf<TriggerEnvelope>()
        val coordinator = TimeAlarmCoordinator(
            store = store,
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { dispatched += it },
            now = { clock },
        )
        coordinator.reconcile(ReconcileReason.APP_START)
        val firstAnchor = clock.plusMillis(600_000).toEpochMilli()

        // Disable: Room non riesce a cancellare il record (pulizia rinviata).
        store.disable(armed.id)
        state.failDeletes = true
        runCatching { coordinator.reconcile(ReconcileReason.CAPABILITY_CHANGED) }
        state.failDeletes = false
        assertEquals(firstAnchor, state.get(armed.id)?.eventAtMillis)

        // Riattivata dopo la vecchia ancora: non scatta subito, riparte da adesso.
        clock = clock.plusSeconds(1_200)
        store.replace(armed)
        val report = coordinator.reconcile(ReconcileReason.CAPABILITY_CHANGED)

        assertEquals(emptyList(), dispatched)
        assertEquals(emptyList(), report.recovered)
        assertEquals(clock.plusMillis(600_000).toEpochMilli(), state.get(armed.id)?.eventAtMillis)
        assertEquals(AutomationStatus.ARMED, store.get(armed.id)?.status)
    }

    // --- 0.7.2: sveglia di riserva per la revoca di «Sveglie e promemoria» -------------------

    @Test
    fun `an inexact watchdog follows the earliest future exact alarm`() = runTest {
        val soon = automation(Trigger.Time(at = "2026-07-13T21:00", tz = "UTC", precision = TimePrecision.EXACT), "soon")
        val later = automation(Trigger.Time(at = "2026-07-13T23:00", tz = "UTC", precision = TimePrecision.EXACT), "later")
        val flexible = automation(Trigger.Time(at = "2026-07-13T20:30", tz = "UTC"), "flex")
        val store = FakeAutomationStore(soon, later, flexible)
        val state = FakeTimeAlarmStateStore()
        val backend = FakeTimeAlarmBackend(exactAllowed = true)
        val coordinator = coordinator(store, state, backend)

        coordinator.reconcile(ReconcileReason.APP_START)
        val soonAt = Instant.parse("2026-07-13T21:00:00Z").toEpochMilli()
        // La FLEXIBLE (20:30) è già inexact e sopravvive alla revoca: non conta.
        assertEquals(listOf<Long?>(soonAt + 120_000), backend.watchdogs)

        // Un reconcile senza cambiamenti non riprogramma la riserva.
        coordinator.reconcile(ReconcileReason.CAPABILITY_CHANGED)
        assertEquals(1, backend.watchdogs.size)

        // Consumata la prima, la riserva passa alla successiva; senza exact viene tolta.
        coordinator.onAlarm(soon.id, fingerprint(soon), soonAt)
        assertEquals(Instant.parse("2026-07-13T23:00:00Z").toEpochMilli() + 120_000, backend.watchdogs.last())
        store.disable(later.id)
        coordinator.reconcile(ReconcileReason.CAPABILITY_CHANGED)
        assertNull(backend.watchdogs.last())
    }

    @Test
    fun `without exact access there is no watchdog`() = runTest {
        val rule = automation(Trigger.Time(at = "2026-07-13T21:00", tz = "UTC", precision = TimePrecision.EXACT))
        val backend = FakeTimeAlarmBackend(exactAllowed = false)

        coordinator(FakeAutomationStore(rule), FakeTimeAlarmStateStore(), backend)
            .reconcile(ReconcileReason.APP_START)

        assertEquals(listOf<Long?>(null), backend.watchdogs)
    }

    @Test
    fun `relative afterMs schedules exact by default when permitted`() = runTest {
        // Campo (2026-07-17): un "tra 3 minuti" INEXACT è scattato con +2m33s di batching OEM.
        // Un ritardo relativo esplicito è puntuale per natura: il runtime lo tratta come EXACT
        // anche con precision FLEXIBLE nel trigger (politica di scheduling, fingerprint invariato).
        val automation = automation(Trigger.Time(afterMs = 180_000, tz = "UTC"))
        val state = FakeTimeAlarmStateStore()
        val backend = FakeTimeAlarmBackend(exactAllowed = true)

        val report = coordinator(FakeAutomationStore(automation), state, backend)
            .reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(automation.id), report.scheduled)
        assertEquals(TimePrecision.EXACT, state.get(automation.id)?.requestedPrecision)
        assertEquals(ScheduledAlarmMode.EXACT, state.get(automation.id)?.scheduledMode)
        assertEquals(now.plusMillis(180_000).toEpochMilli(), state.get(automation.id)?.eventAtMillis)
    }

    @Test
    fun `relative afterMs falls back to inexact without exact permission`() = runTest {
        val automation = automation(Trigger.Time(afterMs = 180_000, tz = "UTC"))
        val state = FakeTimeAlarmStateStore()
        val backend = FakeTimeAlarmBackend(exactAllowed = false)

        val report = coordinator(FakeAutomationStore(automation), state, backend)
            .reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(automation.id), report.scheduled)
        assertEquals(ScheduledAlarmMode.INEXACT, state.get(automation.id)?.scheduledMode)
    }

    @Test
    fun `relative afterMs due record is recovered and delivered on reconcile`() = runTest {
        val automation = automation(Trigger.Time(afterMs = 120_000, tz = "UTC"))
        val dueAt = now.minusSeconds(60).toEpochMilli() // ancora già scaduta
        val store = FakeAutomationStore(automation)
        val state = FakeTimeAlarmStateStore(record(automation, dueAt))
        val dispatched = mutableListOf<TriggerEnvelope>()
        val coordinator = TimeAlarmCoordinator(
            store = store,
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher { dispatched += it },
            now = { now },
        )

        val report = coordinator.reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(automation.id), report.recovered)
        assertEquals(1, dispatched.size)
        assertEquals(AutomationStatus.DISABLED, store.get(automation.id)?.status)
    }

    // --- B3: il dispatch gira FUORI dal lock dello scheduler ---------------------------------

    @Test
    fun `dispatch in flight does not block reconcile or the alarm of another rule`() = runTest {
        val slow = automation(Trigger.Time(cron = "1 20 * * *", tz = "UTC"), "slow")
        val other = automation(Trigger.Time(cron = "5 20 * * *", tz = "UTC"), "other")
        val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
        val state = FakeTimeAlarmStateStore(record(slow, dueAt), record(other, dueAt))
        val gate = DispatchGate(blockedAutomation = slow.id)
        val coordinator = gatedCoordinator(FakeAutomationStore(slow, other), state, gate)

        val running = async { coordinator.onAlarm(slow.id, fingerprint(slow), dueAt) }
        gate.entered.await()

        // Un'altra regola e una reconcile completano mentre `slow` sta ancora eseguendo.
        assertIs<AlarmDeliveryResult.Delivered>(
            withTimeout(1_000) { coordinator.onAlarm(other.id, fingerprint(other), dueAt) },
        )
        val report = withTimeout(1_000) { coordinator.reconcile(ReconcileReason.APP_START) }

        // Il record resta DOVUTO (sicurezza in caso di crash) ma reconcile non lo recupera né lo
        // riconsegna: nessuna doppia consegna.
        assertEquals(dueAt, state.get(slow.id)?.eventAtMillis)
        assertEquals(emptyList(), report.recovered)
        assertEquals(emptyList(), report.cancelled)
        assertEquals(emptyList(), report.failed)
        assertEquals(1, gate.dispatchedFor(slow).size)

        gate.release.complete(Unit)
        assertIs<AlarmDeliveryResult.Delivered>(running.await())
        assertEquals(
            Instant.parse("2026-07-13T20:01:00Z").toEpochMilli(),
            state.get(slow.id)?.eventAtMillis,
        )
        assertEquals(1, gate.dispatchedFor(slow).size, "una sola consegna per la regola lenta")
    }

    @Test
    fun `a second alarm for a rule already in flight is ignored`() = runTest {
        val slow = automation(Trigger.Time(cron = "1 20 * * *", tz = "UTC"), "slow")
        val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
        val state = FakeTimeAlarmStateStore(record(slow, dueAt))
        val gate = DispatchGate(blockedAutomation = slow.id)
        val coordinator = gatedCoordinator(FakeAutomationStore(slow), state, gate)

        val running = async { coordinator.onAlarm(slow.id, fingerprint(slow), dueAt) }
        gate.entered.await()
        val duplicate = withTimeout(1_000) {
            coordinator.onAlarm(slow.id, fingerprint(slow), dueAt)
        }

        assertIs<AlarmDeliveryResult.Ignored>(duplicate)
        assertEquals(1, gate.dispatched.size)
        gate.release.complete(Unit)
        assertIs<AlarmDeliveryResult.Delivered>(running.await())
        assertEquals(1, gate.dispatched.size)
    }

    @Test
    fun `reconcile recovering a due record does not hold the lock during its dispatch`() = runTest {
        val slow = automation(Trigger.Time(cron = "1 20 * * *", tz = "UTC"), "slow")
        val other = automation(Trigger.Time(cron = "5 20 * * *", tz = "UTC"), "other")
        val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
        val otherAt = Instant.parse("2026-07-13T20:05:00Z").toEpochMilli()
        val state = FakeTimeAlarmStateStore(record(slow, dueAt), record(other, otherAt))
        val gate = DispatchGate(blockedAutomation = slow.id)
        val coordinator = gatedCoordinator(FakeAutomationStore(slow, other), state, gate)

        val reconciling = async { coordinator.reconcile(ReconcileReason.APP_START) }
        gate.entered.await()

        assertIs<AlarmDeliveryResult.Delivered>(
            withTimeout(1_000) { coordinator.onAlarm(other.id, fingerprint(other), otherAt) },
        )
        assertEquals(dueAt, state.get(slow.id)?.eventAtMillis)

        gate.release.complete(Unit)
        val report = reconciling.await()
        assertTrue(slow.id in report.recovered)
        assertEquals(
            Instant.parse("2026-07-13T20:01:00Z").toEpochMilli(),
            state.get(slow.id)?.eventAtMillis,
        )
    }

    @Test
    fun `rule disabled or deleted while dispatching is cancelled and forgotten at the end`() = runTest {
        for (removal in listOf("disable", "delete")) {
            val slow = automation(Trigger.Time(cron = "1 20 * * *", tz = "UTC"), "slow")
            val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
            val store = FakeAutomationStore(slow)
            val state = FakeTimeAlarmStateStore(record(slow, dueAt))
            val backend = FakeTimeAlarmBackend()
            val gate = DispatchGate(blockedAutomation = slow.id)
            val coordinator = gatedCoordinator(store, state, gate, backend)

            val running = async { coordinator.onAlarm(slow.id, fingerprint(slow), dueAt) }
            gate.entered.await()
            if (removal == "disable") store.disable(slow.id) else store.delete(slow.id)

            // Durante il dispatch la reconcile NON tocca il record in volo.
            val report = withTimeout(1_000) { coordinator.reconcile(ReconcileReason.CAPABILITY_CHANGED) }
            assertEquals(emptyList(), report.cancelled, removal)
            assertEquals(dueAt, state.get(slow.id)?.eventAtMillis, removal)

            gate.release.complete(Unit)
            assertIs<AlarmDeliveryResult.Delivered>(running.await(), removal)
            assertNull(state.get(slow.id), removal)
            assertTrue(slow.id in backend.cancelled, removal)
        }
    }

    @Test
    fun `cancelled dispatch releases the in-flight marker and the record stays due for recovery`() = runTest {
        val slow = automation(Trigger.Time(cron = "1 20 * * *", tz = "UTC"), "slow")
        val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
        val state = FakeTimeAlarmStateStore(record(slow, dueAt))
        val gate = DispatchGate(blockedAutomation = slow.id, blockOnlyFirstCall = true)
        val coordinator = gatedCoordinator(FakeAutomationStore(slow), state, gate)

        val running = launch { coordinator.onAlarm(slow.id, fingerprint(slow), dueAt) }
        gate.entered.await()
        running.cancelAndJoin()

        assertEquals(dueAt, state.get(slow.id)?.eventAtMillis)
        val report = withTimeout(1_000) { coordinator.reconcile(ReconcileReason.APP_START) }
        assertEquals(listOf(slow.id), report.recovered)
        assertEquals(2, gate.dispatched.size)
        assertEquals(gate.dispatched[0], gate.dispatched[1], "stesso event id alla ripetizione")
    }

    @Test
    fun `failed dispatch releases the in-flight marker`() = runTest {
        val slow = automation(Trigger.Time(cron = "1 20 * * *", tz = "UTC"), "slow")
        val dueAt = Instant.parse("2026-07-13T20:00:00Z").toEpochMilli()
        val state = FakeTimeAlarmStateStore(record(slow, dueAt))
        var fail = true
        val dispatched = mutableListOf<String>()
        val coordinator = TimeAlarmCoordinator(
            store = FakeAutomationStore(slow),
            state = state,
            backend = FakeTimeAlarmBackend(),
            dispatcher = TimeEventDispatcher {
                dispatched += it.id.value
                if (fail) error("boom")
            },
            now = { now },
        )

        assertEquals(
            AlarmDeliveryResult.Failed("dispatch_failed"),
            coordinator.onAlarm(slow.id, fingerprint(slow), dueAt),
        )
        assertEquals(dueAt, state.get(slow.id)?.eventAtMillis)
        fail = false
        val report = coordinator.reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(slow.id), report.recovered)
        assertEquals(2, dispatched.size)
    }

    private fun fingerprint(automation: Automation): ApprovalFingerprint =
        requireNotNull(automation.approvalFingerprint)

    private fun gatedCoordinator(
        store: FakeAutomationStore,
        state: FakeTimeAlarmStateStore,
        gate: DispatchGate,
        backend: FakeTimeAlarmBackend = FakeTimeAlarmBackend(),
    ) = TimeAlarmCoordinator(
        store = store,
        state = state,
        backend = backend,
        dispatcher = TimeEventDispatcher { gate.dispatch(it) },
        now = { now },
    )

    // --- Trigger.Time.solar: alba e tramonto (0.4.1) ---

    private val romeSunset = Trigger.Time(
        tz = "Europe/Rome",
        solar = SolarSpec(SolarEvent.SUNSET, -30, lat = 41.9, lng = 12.5),
    )
    // --- 0.8: next_alarm -------------------------------------------------------------------------

    private fun nextAlarmRule(offsetMinutes: Int, id: String = "na"): Automation {
        val unsigned = Automation(
            id = AutomationId(id),
            name = "prima della sveglia",
            createdBy = CreatedBy.USER,
            status = AutomationStatus.ARMED,
            trigger = Trigger.NextAlarm(offsetMinutes),
            actions = listOf(Action.ShowNotification("Argus", "sveglia")),
            enabled = true,
        )
        return unsigned.copy(approvalFingerprint = ApprovalFingerprints.of(unsigned))
    }

    private fun nextAlarmCoordinator(
        store: FakeAutomationStore,
        state: FakeTimeAlarmStateStore,
        alarmAt: () -> Long?,
        clock: () -> Instant = { now },
        backend: FakeTimeAlarmBackend = FakeTimeAlarmBackend(),
        audit: AuditSink = ScheduleAuditRecorder(),
        dispatcher: TimeEventDispatcher = TimeEventDispatcher { },
    ) = TimeAlarmCoordinator(
        store = store,
        state = state,
        backend = backend,
        dispatcher = dispatcher,
        now = clock,
        audit = audit,
        nextAlarmAt = alarmAt,
    )

    @Test
    fun `next alarm is planned offset minutes before the phone alarm, exact when allowed`() = runTest {
        val rule = nextAlarmRule(30)
        val alarm = now.plus(Duration.ofHours(8)).toEpochMilli()
        val state = FakeTimeAlarmStateStore()
        val backend = FakeTimeAlarmBackend()

        val report = nextAlarmCoordinator(FakeAutomationStore(rule), state, { alarm }, backend = backend)
            .reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(rule.id), report.scheduled)
        assertEquals(alarm - 30 * 60_000L, state.get(rule.id)?.eventAtMillis)
        assertEquals(TimePrecision.EXACT, state.get(rule.id)?.requestedPrecision)
        assertEquals(ScheduledAlarmMode.EXACT, state.get(rule.id)?.scheduledMode)
    }

    @Test
    fun `without an alarm the rule waits quietly and follows the alarm when it changes`() = runTest {
        val rule = nextAlarmRule(15)
        val state = FakeTimeAlarmStateStore()
        val audit = ScheduleAuditRecorder()
        val store = FakeAutomationStore(rule)
        var alarm: Long? = null
        val coordinator = nextAlarmCoordinator(store, state, { alarm }, audit = audit)

        val idle = coordinator.reconcile(ReconcileReason.APP_START)
        assertEquals(emptyList(), idle.scheduled)
        assertEquals(emptyList(), idle.failed)
        assertNull(state.get(rule.id))
        assertEquals(emptyList(), audit.events.map { it.detail }, "nessuna sveglia non è un guasto")
        assertEquals(AutomationStatus.ARMED, store.get(rule.id)?.status)

        alarm = now.plus(Duration.ofHours(2)).toEpochMilli()
        coordinator.reconcile(ReconcileReason.NEXT_ALARM_CHANGED)
        assertEquals(alarm!! - 15 * 60_000L, state.get(rule.id)?.eventAtMillis)

        // L'utente toglie la sveglia: il record se ne va, la regola resta armata.
        alarm = null
        coordinator.reconcile(ReconcileReason.NEXT_ALARM_CHANGED)
        assertNull(state.get(rule.id))
        assertEquals(AutomationStatus.ARMED, store.get(rule.id)?.status)
    }

    @Test
    fun `an alarm closer than the offset is skipped, not fired late`() = runTest {
        val rule = nextAlarmRule(60)
        val state = FakeTimeAlarmStateStore()
        val alarm = now.plus(Duration.ofMinutes(20)).toEpochMilli()
        nextAlarmCoordinator(FakeAutomationStore(rule), state, { alarm }).reconcile(ReconcileReason.NEXT_ALARM_CHANGED)
        assertNull(state.get(rule.id))
    }

    @Test
    fun `each alarm instance fires once with its own event id`() = runTest {
        val rule = nextAlarmRule(10)
        val fingerprint = requireNotNull(rule.approvalFingerprint)
        val alarm = Instant.parse("2026-07-14T06:30:00Z").toEpochMilli()
        val dueAt = alarm - 10 * 60_000L
        var clock = Instant.ofEpochMilli(dueAt)
        val dispatched = mutableListOf<TriggerEnvelope>()
        val state = FakeTimeAlarmStateStore(record(rule, dueAt))
        val coordinator = nextAlarmCoordinator(
            FakeAutomationStore(rule),
            state,
            { alarm },
            clock = { clock },
            dispatcher = TimeEventDispatcher { dispatched += it },
        )

        assertIs<AlarmDeliveryResult.Delivered>(coordinator.onAlarm(rule.id, fingerprint, dueAt))
        assertEquals("next_alarm:${fingerprint.value}:$dueAt", dispatched.single().id.value)
        assertEquals(TriggerEvent.NextAlarmFired(rule.id, fingerprint), dispatched.single().event)
        // La stessa sveglia non si ripianifica: nessun secondo scatto per questa istanza.
        assertNull(state.get(rule.id))
        clock = clock.plusSeconds(60)
        coordinator.reconcile(ReconcileReason.NEXT_ALARM_CHANGED)
        assertNull(state.get(rule.id))
        assertEquals(1, dispatched.size)
    }

    @Test
    fun `a due instance is recovered after a restart only until its alarm has rung`() = runTest {
        val rule = nextAlarmRule(30)
        val alarm = Instant.parse("2026-07-14T07:00:00Z").toEpochMilli()
        val dueAt = alarm - 30 * 60_000L
        val dispatched = mutableListOf<TriggerEnvelope>()

        val soon = FakeTimeAlarmStateStore(record(rule, dueAt))
        nextAlarmCoordinator(
            FakeAutomationStore(rule),
            soon,
            { alarm },
            clock = { Instant.ofEpochMilli(dueAt + 5 * 60_000L) },
            dispatcher = TimeEventDispatcher { dispatched += it },
        ).reconcile(ReconcileReason.APP_START)
        assertEquals(1, dispatched.size)

        val late = FakeTimeAlarmStateStore(record(rule, dueAt))
        nextAlarmCoordinator(
            FakeAutomationStore(rule),
            late,
            { null },
            clock = { Instant.ofEpochMilli(alarm + 3 * 60 * 60_000L) },
            dispatcher = TimeEventDispatcher { dispatched += it },
        ).reconcile(ReconcileReason.BOOT)
        assertEquals(1, dispatched.size, "la sveglia è suonata da ore: niente recupero")
        assertNull(late.get(rule.id))
    }

    @Test
    fun `the next alarm changed broadcast reconciles`() {
        assertEquals(
            ReconcileReason.NEXT_ALARM_CHANGED,
            reconcileReason(android.app.AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED),
        )
    }

    private val tromsoSunrise = Trigger.Time(
        tz = "Europe/Oslo",
        solar = SolarSpec(SolarEvent.SUNRISE, 0, lat = 69.6, lng = 19.0),
    )

    private fun coordinatorAt(
        store: FakeAutomationStore,
        state: FakeTimeAlarmStateStore,
        backend: FakeTimeAlarmBackend = FakeTimeAlarmBackend(),
        audit: AuditSink = ScheduleAuditRecorder(),
        dispatcher: TimeEventDispatcher = TimeEventDispatcher { },
        clock: () -> Instant,
    ) = TimeAlarmCoordinator(
        store = store,
        state = state,
        backend = backend,
        dispatcher = dispatcher,
        now = clock,
        audit = audit,
    )

    @Test
    fun `a solar rule is armed at the next sunset plus its offset with the requested precision`() = runTest {
        val clock = Instant.parse("2026-07-13T12:00:00Z")
        listOf(TimePrecision.EXACT to ScheduledAlarmMode.EXACT, TimePrecision.FLEXIBLE to ScheduledAlarmMode.INEXACT)
            .forEach { (precision, mode) ->
                val automation = automation(romeSunset.copy(precision = precision))
                val state = FakeTimeAlarmStateStore()
                val backend = FakeTimeAlarmBackend()

                val report = coordinatorAt(FakeAutomationStore(automation), state, backend) { clock }
                    .reconcile(ReconcileReason.APP_START)

                assertEquals(listOf(automation.id), report.scheduled)
                val expected = SolarSchedule.nextFire(automation.trigger as Trigger.Time, clock)!!
                assertEquals(expected.toEpochMilli(), state.get(automation.id)?.eventAtMillis)
                assertEquals(precision, state.get(automation.id)?.requestedPrecision)
                assertEquals(mode, state.get(automation.id)?.scheduledMode)
                // Roma, 13 luglio: tramonto verso le 20:40 locali, meno 30 minuti.
                val local = expected.atZone(ZoneId.of("Europe/Rome"))
                assertEquals(20, local.hour)
                assertTrue(local.minute in 0..25, "orario locale $local")
            }
    }

    @Test
    fun `after the sunset fires the rule is rescheduled for the next day with a stable event id`() = runTest {
        val automation = automation(romeSunset)
        val trigger = automation.trigger as Trigger.Time
        val eventAt = SolarSchedule.nextFire(trigger, Instant.parse("2026-07-13T12:00:00Z"))!!
        val state = FakeTimeAlarmStateStore(record(automation, eventAt.toEpochMilli()))
        val dispatched = mutableListOf<TriggerEnvelope>()
        val coordinator = coordinatorAt(
            FakeAutomationStore(automation),
            state,
            dispatcher = TimeEventDispatcher { dispatched += it },
        ) { eventAt.plusSeconds(5) }

        assertIs<AlarmDeliveryResult.Delivered>(
            coordinator.onAlarm(automation.id, requireNotNull(automation.approvalFingerprint), eventAt.toEpochMilli()),
        )

        assertEquals(
            "time:${requireNotNull(automation.approvalFingerprint).value}:${eventAt.toEpochMilli()}",
            dispatched.single().id.value,
        )
        val next = Instant.ofEpochMilli(requireNotNull(state.get(automation.id)).eventAtMillis)
        assertEquals(SolarSchedule.nextFire(trigger, eventAt), next)
        val gap = Duration.between(eventAt, next)
        assertTrue(gap >= Duration.ofHours(23) && gap <= Duration.ofHours(25), "dal tramonto al successivo: $gap")
        // Un secondo allarme per lo stesso istante non consegna di nuovo.
        assertIs<AlarmDeliveryResult.Ignored>(
            coordinator.onAlarm(automation.id, requireNotNull(automation.approvalFingerprint), eventAt.toEpochMilli()),
        )
        assertEquals(1, dispatched.size)
    }

    @Test
    fun `the change of the clock moves the wall time of the next sunset and not the chain`() = runTest {
        val automation = automation(romeSunset.copy(solar = romeSunset.solar!!.copy(offsetMinutes = 0)))
        val trigger = automation.trigger as Trigger.Time
        val zone = ZoneId.of("Europe/Rome")
        // 28 marzo 2026, ora solare: tramonto alle 18:31. La notte si passa all'ora legale.
        val before = SolarSchedule.nextFire(trigger, Instant.parse("2026-03-28T12:00:00Z"))!!
        assertEquals(18, before.atZone(zone).hour)
        val state = FakeTimeAlarmStateStore(record(automation, before.toEpochMilli()))
        val coordinator = coordinatorAt(FakeAutomationStore(automation), state) { before.plusSeconds(5) }

        assertIs<AlarmDeliveryResult.Delivered>(
            coordinator.onAlarm(automation.id, requireNotNull(automation.approvalFingerprint), before.toEpochMilli()),
        )

        val next = Instant.ofEpochMilli(requireNotNull(state.get(automation.id)).eventAtMillis)
        val after = next.atZone(zone)
        assertEquals(29, after.dayOfMonth)
        assertEquals(19, after.hour)
        assertTrue(after.minute in 30..34, "tramonto del 29 marzo: $after")
        val gap = Duration.between(before, next)
        assertTrue(gap >= Duration.ofHours(23) && gap <= Duration.ofHours(25), "tra i due tramonti: $gap")
    }

    @Test
    fun `a polar night rechecks every 24 hours without delivering and without sliding`() = runTest {
        val automation = automation(tromsoSunrise)
        var clock = Instant.parse("2026-12-21T11:00:00Z")
        val state = FakeTimeAlarmStateStore()
        val dispatched = mutableListOf<TriggerEnvelope>()
        val coordinator = coordinatorAt(
            FakeAutomationStore(automation),
            state,
            dispatcher = TimeEventDispatcher { dispatched += it },
        ) { clock }

        val report = coordinator.reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(automation.id), report.scheduled)
        val recheckAt = clock.plus(Duration.ofHours(24))
        assertEquals(recheckAt.toEpochMilli(), state.get(automation.id)?.eventAtMillis)

        // Un altro reconcile un'ora dopo non fa slittare il ricontrollo già programmato.
        clock = clock.plusSeconds(3_600)
        coordinator.reconcile(ReconcileReason.EXACT_ALARM_PERMISSION_CHANGED)
        assertEquals(recheckAt.toEpochMilli(), state.get(automation.id)?.eventAtMillis)

        // Il ricontrollo suona: niente alle azioni, e il giorno dopo si ricontrolla ancora.
        clock = recheckAt.plusSeconds(5)
        assertIs<AlarmDeliveryResult.Ignored>(
            coordinator.onAlarm(automation.id, requireNotNull(automation.approvalFingerprint), recheckAt.toEpochMilli()),
        )
        assertEquals(emptyList(), dispatched)
        assertEquals(clock.plus(Duration.ofHours(24)).toEpochMilli(), state.get(automation.id)?.eventAtMillis)
    }

    @Test
    fun `a due recheck found at boot schedules the first sunrise instead of firing the rule`() = runTest {
        val automation = automation(tromsoSunrise)
        // Due giorni prima del primo sole dell'anno a Tromso: ora l'alba rientra nei due giorni cercati.
        val zone = ZoneId.of("Europe/Oslo")
        val solar = tromsoSunrise.solar!!
        val firstDay = generateSequence(LocalDate.parse("2027-01-01")) { it.plusDays(1) }
            .first { SolarSchedule.eventsOn(solar.event, solar.lat!!, solar.lng!!, zone, it).isNotEmpty() }
        val clock = firstDay.minusDays(2).atTime(12, 0).atZone(zone).toInstant()
        val staleRecheck = clock.minus(Duration.ofHours(25))
        val state = FakeTimeAlarmStateStore(record(automation, staleRecheck.toEpochMilli()))
        val dispatched = mutableListOf<TriggerEnvelope>()

        val report = coordinatorAt(
            FakeAutomationStore(automation),
            state,
            dispatcher = TimeEventDispatcher { dispatched += it },
        ) { clock }.reconcile(ReconcileReason.BOOT)

        assertEquals(emptyList(), dispatched)
        assertEquals(emptyList(), report.recovered)
        val first = SolarSchedule.nextFire(automation.trigger as Trigger.Time, clock)
        assertTrue(first != null, "il sole torna entro due giorni")
        assertEquals(first!!.toEpochMilli(), state.get(automation.id)?.eventAtMillis)
        assertTrue(SolarSchedule.isFireInstant(automation.trigger as Trigger.Time, first.toEpochMilli()))
    }

    @Test
    fun `a solar rule that missed its sunset while the phone was off is recovered once`() = runTest {
        val automation = automation(romeSunset)
        val trigger = automation.trigger as Trigger.Time
        val missed = SolarSchedule.nextFire(trigger, Instant.parse("2026-07-13T12:00:00Z"))!!
        val clock = missed.plusSeconds(600)
        val state = FakeTimeAlarmStateStore(record(automation, missed.toEpochMilli()))
        val dispatched = mutableListOf<TriggerEnvelope>()

        val report = coordinatorAt(
            FakeAutomationStore(automation),
            state,
            dispatcher = TimeEventDispatcher { dispatched += it },
        ) { clock }.reconcile(ReconcileReason.BOOT)

        assertEquals(listOf(automation.id), report.recovered)
        assertEquals(
            "time:${requireNotNull(automation.approvalFingerprint).value}:${missed.toEpochMilli()}",
            dispatched.single().id.value,
        )
        assertEquals(SolarSchedule.nextFire(trigger, clock)!!.toEpochMilli(), state.get(automation.id)?.eventAtMillis)
    }

    @Test
    fun `a solar rule without a frozen position is quarantined and never scheduled`() = runTest {
        val automation = automation(
            Trigger.Time(tz = "Europe/Rome", solar = SolarSpec(SolarEvent.SUNSET, -30)),
        )
        val store = FakeAutomationStore(automation)
        val state = FakeTimeAlarmStateStore()
        val backend = FakeTimeAlarmBackend()
        val audit = ScheduleAuditRecorder()

        val report = coordinatorAt(store, state, backend, audit) { now }.reconcile(ReconcileReason.APP_START)

        assertEquals(listOf(automation.id), report.failed)
        assertEquals(AutomationStatus.NEEDS_REVIEW, store.get(automation.id)?.status)
        assertEquals(emptyList(), backend.scheduled)
        assertNull(state.get(automation.id))
        assertEquals("planner_failed", audit.events.single { it.kind == AuditKind.RULE_NEEDS_REVIEW }.detail)
    }

    @Test
    fun `the planner treats a solar rule as recurring with the declared precision`() {
        val automation = automation(romeSunset)
        val clock = Instant.parse("2026-07-13T12:00:00Z")

        val registration = requireNotNull(TimeAlarmPlanner.next(automation, clock))

        assertEquals(TimePrecision.FLEXIBLE, registration.requestedPrecision)
        assertEquals(SolarSchedule.nextFire(romeSunset, clock)!!.toEpochMilli(), registration.eventAtMillis)
    }

    @Test
    fun `a span plans its start and its end with two coordinators that never see each other`() = runTest {
        // Dalle 22 alle 7 (UTC): inizio con il coordinatore di sempre, fine con quello della fase EXIT.
        val unsigned = automation(Trigger.Time(cron = "0 22 * * *", tz = "UTC")).copy(
            exit = dev.argus.engine.model.ExitSpec(Trigger.Time(cron = "0 7 * * *", tz = "UTC")),
            approvalFingerprint = null,
        )
        val span = unsigned.copy(approvalFingerprint = ApprovalFingerprints.of(unsigned))
        val fingerprint = requireNotNull(span.approvalFingerprint)
        val store = FakeAutomationStore(span)
        val startState = FakeTimeAlarmStateStore()
        val exitState = FakeTimeAlarmStateStore()
        val dispatched = mutableListOf<TriggerEnvelope>()
        val start = TimeAlarmCoordinator(store, startState, FakeTimeAlarmBackend(), TimeEventDispatcher { dispatched += it }, { now })
        val exit = TimeAlarmCoordinator(
            store, exitState, FakeTimeAlarmBackend(), TimeEventDispatcher { dispatched += it }, { now },
            phase = dev.argus.engine.runtime.SpanPhase.EXIT,
        )
        val runtime = CoordinatorTimeAlarmRuntime(start, exit)

        val report = runtime.reconcile(ReconcileReason.APP_START)
        assertEquals(listOf(span.id), report.scheduled)
        val startAt = Instant.parse("2026-07-13T22:00:00Z").toEpochMilli()
        val endAt = Instant.parse("2026-07-14T07:00:00Z").toEpochMilli()
        assertEquals(startAt, startState.get(span.id)?.eventAtMillis)
        assertEquals(endAt, exitState.get(span.id)?.eventAtMillis)

        // La sveglia di fine porta la sua fase e un id suo; quella d'inizio resta com'era.
        assertIs<AlarmDeliveryResult.Delivered>(
            runtime.onAlarm(span.id, fingerprint, endAt, dev.argus.engine.runtime.SpanPhase.EXIT),
        )
        assertEquals("time-exit:${fingerprint.value}:$endAt", dispatched.single().id.value)
        assertEquals(
            TriggerEvent.TimeFired(span.id, fingerprint, dev.argus.engine.runtime.SpanPhase.EXIT),
            dispatched.single().event,
        )
        assertEquals(startAt, startState.get(span.id)?.eventAtMillis, "la fine non tocca la sveglia d'inizio")

        assertIs<AlarmDeliveryResult.Delivered>(runtime.onAlarm(span.id, fingerprint, startAt, dev.argus.engine.runtime.SpanPhase.START))
        assertEquals("time:${fingerprint.value}:$startAt", dispatched.last().id.value)
        assertEquals(TriggerEvent.TimeFired(span.id, fingerprint), dispatched.last().event)

        // Una regola senza fine non ha mai una sveglia di fine.
        val plain = automation(Trigger.Time(cron = "0 9 * * *", tz = "UTC"), id = "plain")
        val onlyStart = TimeAlarmCoordinator(
            FakeAutomationStore(plain), FakeTimeAlarmStateStore(), FakeTimeAlarmBackend(), TimeEventDispatcher { }, { now },
            phase = dev.argus.engine.runtime.SpanPhase.EXIT,
        )
        assertTrue(onlyStart.reconcile(ReconcileReason.APP_START).scheduled.isEmpty())
    }

    // --- 0.8.2 (AM-2): recuperi di una regola-intervallo ---

    private fun spanRule(start: Trigger.Time, end: Trigger): Automation {
        val unsigned = automation(start).copy(exit = ExitSpec(end), approvalFingerprint = null)
        return unsigned.copy(approvalFingerprint = ApprovalFingerprints.of(unsigned))
    }

    private fun utc(text: String) = Instant.parse(text).toEpochMilli()

    /** I due coordinatori veri all'accensione, coi recuperi in background eseguiti nell'ordine in cui arrivano. */
    private inner class Boot(
        val rule: Automation,
        startDue: String?,
        endDue: String?,
        val at: String,
        nextAlarm: Long? = null,
        reversed: Boolean = false,
    ) {
        val events = mutableListOf<String>()
        val startState = FakeTimeAlarmStateStore(*listOfNotNull(startDue?.let { record(rule, utc(it)) }).toTypedArray())
        val exitState = FakeTimeAlarmStateStore(*listOfNotNull(endDue?.let { record(rule, utc(it)) }).toTypedArray())
        private val background = mutableListOf<suspend () -> Unit>()
        private val launcher = RecoveryLauncher { background += it }
        private val order = reversed
        private val dispatcher = TimeEventDispatcher { envelope ->
            val phase = when (val event = envelope.event) {
                is TriggerEvent.TimeFired -> event.spanPhase
                is TriggerEvent.NextAlarmFired -> event.spanPhase
                else -> null
            }
            events += "$phase ${Instant.ofEpochMilli(envelope.id.value.substringAfterLast(':').toLong())}"
        }
        val exit = TimeAlarmCoordinator(
            FakeAutomationStore(rule), exitState, FakeTimeAlarmBackend(), dispatcher, { Instant.parse(at) },
            recoveryLauncher = launcher, nextAlarmAt = { nextAlarm }, phase = SpanPhase.EXIT,
        )
        val start = TimeAlarmCoordinator(
            FakeAutomationStore(rule), startState, FakeTimeAlarmBackend(), dispatcher, { Instant.parse(at) },
            recoveryLauncher = launcher, exits = exit,
        )

        suspend fun run(): List<String> {
            CoordinatorTimeAlarmRuntime(start, exit).reconcile(ReconcileReason.BOOT)
            (if (order) background.reversed() else background.toList()).forEach { it() }
            return events
        }
    }

    private val at23 = Trigger.Time(cron = "0 23 * * *", tz = "UTC")
    private val at7 = Trigger.Time(cron = "0 7 * * *", tz = "UTC")

    @Test
    fun `a night rule missed as a whole does not start in the morning`() = runTest {
        for (reversed in listOf(false, true)) {
            val boot = Boot(spanRule(at23, at7), "2026-07-13T23:00:00Z", "2026-07-14T07:00:00Z", "2026-07-14T08:00:00Z", reversed = reversed)
            assertEquals(emptyList(), boot.run().filter { it.startsWith("START") })
            assertEquals(utc("2026-07-14T23:00:00Z"), boot.startState.get(boot.rule.id)?.eventAtMillis)
            assertEquals(utc("2026-07-15T07:00:00Z"), boot.exitState.get(boot.rule.id)?.eventAtMillis)
        }
    }

    @Test
    fun `a missed start still in its span is recovered`() = runTest {
        val boot = Boot(spanRule(at23, at7), "2026-07-13T23:00:00Z", "2026-07-14T07:00:00Z", "2026-07-14T02:00:00Z")
        assertEquals(listOf("START 2026-07-13T23:00:00Z"), boot.run())
    }

    @Test
    fun `the end of the span before comes first, whatever the order of the recoveries`() = runTest {
        for (reversed in listOf(false, true)) {
            // Intervallo aperto il 13 sera; spento dalle 2 alle 23:30 del 14: dovute la fine delle 7 e l'inizio delle 23.
            val boot = Boot(spanRule(at23, at7), "2026-07-14T23:00:00Z", "2026-07-14T07:00:00Z", "2026-07-14T23:30:00Z", reversed = reversed)
            assertEquals(listOf("EXIT 2026-07-14T07:00:00Z", "START 2026-07-14T23:00:00Z"), boot.run())
        }
    }

    @Test
    fun `after days switched off only the span of tonight starts`() = runTest {
        val boot = Boot(spanRule(at23, at7), "2026-07-11T23:00:00Z", "2026-07-12T07:00:00Z", "2026-07-14T23:30:00Z")
        assertEquals(listOf("EXIT 2026-07-12T07:00:00Z", "START 2026-07-14T23:00:00Z"), boot.run())
    }

    @Test
    fun `a span until the alarm does not start after the alarm rang, and its late end always arrives`() = runTest {
        for (reversed in listOf(false, true)) {
            val boot = Boot(
                spanRule(at23, Trigger.NextAlarm(0)), "2026-07-13T23:00:00Z", "2026-07-14T06:30:00Z", "2026-07-14T09:00:00Z",
                nextAlarm = utc("2026-07-15T06:30:00Z"), reversed = reversed,
            )
            // La fine ha più di 10 minuti di ritardo ma si consegna lo stesso: chiude un intervallo aperto prima.
            assertEquals(listOf("EXIT 2026-07-14T06:30:00Z"), boot.run())
            assertEquals(utc("2026-07-15T06:30:00Z"), boot.exitState.get(boot.rule.id)?.eventAtMillis)
        }
    }

    @Test
    fun `an alarm of the start delivered after its end is skipped too`() = runTest {
        val rule = spanRule(at23, at7)
        val boot = Boot(rule, "2026-07-13T23:00:00Z", "2026-07-14T07:00:00Z", "2026-07-14T07:20:00Z")
        val result = boot.start.onAlarm(rule.id, requireNotNull(rule.approvalFingerprint), utc("2026-07-13T23:00:00Z"))
        assertEquals(AlarmDeliveryResult.Ignored, result)
        assertEquals(listOf("EXIT 2026-07-14T07:00:00Z"), boot.events)
        assertEquals(utc("2026-07-14T23:00:00Z"), boot.startState.get(rule.id)?.eventAtMillis)
    }

    private fun coordinator(
        store: FakeAutomationStore,
        state: FakeTimeAlarmStateStore,
        backend: FakeTimeAlarmBackend,
    ) = TimeAlarmCoordinator(
        store = store,
        state = state,
        backend = backend,
        dispatcher = TimeEventDispatcher { },
        now = { now },
    )

    private fun automation(trigger: Trigger.Time, id: String = "a1"): Automation {
        val unsigned = Automation(
            id = AutomationId(id),
            name = "test",
            createdBy = CreatedBy.USER,
            status = AutomationStatus.ARMED,
            trigger = trigger,
            actions = listOf(Action.ShowNotification("Argus", "test")),
            enabled = true,
        )
        return unsigned.copy(approvalFingerprint = ApprovalFingerprints.of(unsigned))
    }

    private fun record(automation: Automation, at: Long) = ScheduledTimeAlarm(
        automationId = automation.id,
        approvalFingerprint = requireNotNull(automation.approvalFingerprint),
        eventAtMillis = at,
        wakeAtMillis = at,
        requestedPrecision = TimePrecision.FLEXIBLE,
        scheduledMode = ScheduledAlarmMode.INEXACT,
        updatedAtMillis = at,
    )
}

private class DispatchGate(
    private val blockedAutomation: AutomationId,
    private val blockOnlyFirstCall: Boolean = false,
) {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val dispatched = mutableListOf<String>()
    private var blockedOnce = false

    suspend fun dispatch(envelope: TriggerEnvelope) {
        dispatched += envelope.id.value
        val target = (envelope.event as TriggerEvent.TimeFired).automationId
        if (target != blockedAutomation) return
        if (blockOnlyFirstCall && blockedOnce) return
        blockedOnce = true
        entered.complete(Unit)
        release.await()
    }

    fun dispatchedFor(automation: Automation): List<String> =
        dispatched.filter { requireNotNull(automation.approvalFingerprint).value in it }
}

private class ScheduleAuditRecorder : AuditSink {
    val events = mutableListOf<AuditEvent>()
    override suspend fun record(e: AuditEvent) { events += e }
}

private class FakeTimeAlarmBackend(
    var exactAllowed: Boolean = true,
    var failSchedules: Boolean = false,
) : TimeAlarmBackend {
    val scheduled = mutableListOf<TimeAlarmRegistration>()
    val cancelled = mutableListOf<AutomationId>()

    override fun canScheduleExact(): Boolean = exactAllowed

    override fun schedule(registration: TimeAlarmRegistration): ScheduledAlarmMode {
        if (failSchedules) error("forced schedule failure")
        scheduled += registration
        return if (registration.requestedPrecision == TimePrecision.EXACT && exactAllowed) {
            ScheduledAlarmMode.EXACT
        } else {
            ScheduledAlarmMode.INEXACT
        }
    }

    override fun cancel(automationId: AutomationId) {
        cancelled += automationId
    }

    val watchdogs = mutableListOf<Long?>()

    override fun syncWatchdog(atMillis: Long?) {
        watchdogs += atMillis
    }
}

private class FakeTimeAlarmStateStore(
    vararg initial: ScheduledTimeAlarm,
    private val failUpserts: Boolean = false,
) : TimeAlarmStateStore {
    private val values = initial.associateByTo(linkedMapOf()) { it.automationId }
    var failDeletes = false

    override suspend fun get(automationId: AutomationId): ScheduledTimeAlarm? = values[automationId]
    override suspend fun all(): List<ScheduledTimeAlarm> = values.values.toList()
    override suspend fun upsert(alarm: ScheduledTimeAlarm) {
        if (failUpserts) error("forced upsert failure")
        values[alarm.automationId] = alarm
    }
    override suspend fun delete(automationId: AutomationId) {
        if (failDeletes) error("forced delete failure")
        values.remove(automationId)
    }
}

private class FakeAutomationStore(vararg initial: Automation) : AutomationStore {
    private val values = MutableStateFlow(initial.associateBy { it.id })
    var beforeConditionalDisable: (() -> Unit)? = null

    override suspend fun get(id: AutomationId): Automation? = values.value[id]
    override suspend fun all(): List<Automation> = values.value.values.toList()
    override fun observeAll(): Flow<List<Automation>> = MutableStateFlow(values.value.values.toList())
    override suspend fun armed(): List<Automation> = values.value.values.filter {
        it.status == AutomationStatus.ARMED && it.enabled
    }
    override suspend fun delete(id: AutomationId) { values.value -= id }
    override suspend fun disable(id: AutomationId) {
        values.value[id]?.let { values.value += id to it.copy(status = AutomationStatus.DISABLED, enabled = false) }
    }
    override suspend fun disableIfApproved(
        id: AutomationId,
        fingerprint: ApprovalFingerprint,
    ): Boolean {
        beforeConditionalDisable?.also { beforeConditionalDisable = null }?.invoke()
        val current = values.value[id] ?: return false
        if (current.status != AutomationStatus.ARMED || !current.enabled ||
            current.approvalFingerprint != fingerprint ||
            current.approvalFingerprint != ApprovalFingerprints.of(current)
        ) return false
        values.value += id to current.copy(status = AutomationStatus.DISABLED, enabled = false)
        return true
    }
    override suspend fun enableIfApproved(
        id: AutomationId,
        fingerprint: ApprovalFingerprint,
    ): Boolean = false
    override suspend fun markNeedsReview(id: AutomationId) {
        values.value[id]?.let {
            values.value += id to it.copy(status = AutomationStatus.NEEDS_REVIEW, enabled = false)
        }
    }
    override suspend fun markNeedsReviewIfApproved(
        id: AutomationId,
        fingerprint: ApprovalFingerprint,
    ): Boolean {
        val current = values.value[id] ?: return false
        if (current.status != AutomationStatus.ARMED || !current.enabled ||
            current.approvalFingerprint != fingerprint ||
            current.approvalFingerprint != ApprovalFingerprints.of(current)
        ) return false
        values.value += id to current.copy(status = AutomationStatus.NEEDS_REVIEW, enabled = false)
        return true
    }
    override suspend fun claimFire(request: FireClaimRequest): FireClaimResult = FireClaimResult.Claimed
    override suspend fun recordFired(id: AutomationId, atMillis: Long) = Unit
    override suspend fun lastFiredAt(id: AutomationId): Long? = null

    fun replace(automation: Automation) {
        values.value += automation.id to automation
    }
}
