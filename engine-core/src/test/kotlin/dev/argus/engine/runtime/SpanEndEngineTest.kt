package dev.argus.engine.runtime

import dev.argus.engine.model.Action
import dev.argus.engine.model.ApprovalFingerprints
import dev.argus.engine.model.Automation
import dev.argus.engine.model.AutomationDraft
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.AutomationSchema
import dev.argus.engine.model.AutomationStatus
import dev.argus.engine.model.ConfirmSpec
import dev.argus.engine.model.ConnMedium
import dev.argus.engine.model.ConnState
import dev.argus.engine.model.CreatedBy
import dev.argus.engine.model.DndMode
import dev.argus.engine.model.ExitSpec
import dev.argus.engine.model.ScreenEvent
import dev.argus.engine.model.SpanSlot
import dev.argus.engine.model.SpanValue
import dev.argus.engine.model.Trigger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 0.8.2: la fine di un intervallo rimette SEMPRE i valori. In pausa, quando un'azione di fine non può partire,
 * quando un altro intervallo tiene lo stesso valore, quando il ripristino fallisce (si ritenta) e quando arriva
 * mentre l'inizio sta ancora girando o aspetta una risposta.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SpanEndEngineTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-22T10:00:00Z"), ZoneOffset.UTC)

    private fun car(state: ConnState) = Trigger.Connectivity(ConnMedium.BT, state, "Auto")
    private fun carEvent(state: ConnState) = TriggerEvent.ConnectivityChanged(ConnMedium.BT, state, "Auto")
    private fun wifi(state: ConnState) = Trigger.Connectivity(ConnMedium.WIFI, state, "Casa")
    private fun wifiEvent(state: ConnState) = TriggerEvent.ConnectivityChanged(ConnMedium.WIFI, state, "Casa")

    private fun rule(
        id: String = "a",
        actions: List<Action> = listOf(Action.SetDnd(DndMode.PRIORITY)),
        trigger: Trigger = car(ConnState.CONNECTED),
        exit: ExitSpec = ExitSpec(car(ConnState.DISCONNECTED)),
        confirm: ConfirmSpec? = null,
    ): Automation {
        val draft = AutomationDraft(id, trigger, actions, confirm = confirm, exit = exit)
        val unsigned = Automation(
            AutomationId(id), id, CreatedBy.USER, AutomationStatus.ARMED, trigger, actions,
            confirm = confirm,
            exit = exit,
            schemaVersion = AutomationSchema.versionFor(draft),
        )
        return unsigned.copy(approvalFingerprint = ApprovalFingerprints.of(unsigned))
    }

    private class Phone : SpanDevice {
        val values = mutableMapOf<SpanSlot, SpanValue?>(
            SpanSlot.Dnd to SpanValue.Dnd(DndMode.OFF),
            SpanSlot.Wifi to SpanValue.Flag(true),
            SpanSlot.UserMode to SpanValue.Mode(null),
        )

        override suspend fun restoreBrightness(raw: Int, auto: Boolean): ActionResult {
            values[SpanSlot.Brightness] = SpanValue.Brightness(100, auto, raw)
            return ActionResult.Success
        }

        override suspend fun read(slot: SpanSlot): SpanValue? = values[slot]
        override suspend fun clearUserMode(context: FireContext): ActionResult = ActionResult.Success

        val dnd get() = (values[SpanSlot.Dnd] as SpanValue.Dnd).mode
        val wifi get() = (values[SpanSlot.Wifi] as SpanValue.Flag).on
    }

    private inner class Rig(vararg rules: Automation, val spans: SpanStore = MemorySpanStore(), confirmations: ConfirmationGate = ConfirmationGate.UNAVAILABLE) {
        val phone = Phone()
        val executed = mutableListOf<Action>()
        val audit = FakeAuditSink()
        val journal = FakeExecutionJournal()
        val store = FakeAutomationStore(rules.toList())

        /** Un'azione dei tipi elencati fallisce per un errore del telefono. */
        val failing = mutableSetOf<String>()

        /** Tipi che ora non hanno la capacità che serve per rimetterli. */
        val missing = mutableSetOf<String>()

        /** Quanti valori restano da rimettere, a ogni avviso. */
        val alerts = mutableListOf<Int>()
        var pausedWith: String? = null
        var exitPolicy: FirePolicyDecision = FirePolicyDecision.Allow
        var pause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) }
        var onExecute: suspend (Action) -> Unit = {}
        var clockMillis = 1_000L

        val engine = Engine(
            store = store,
            executor = ActionExecutor { action, _ ->
                onExecute(action)
                executed += action
                if (action::class.simpleName in failing) return@ActionExecutor ActionResult.Failure("forced")
                when (action) {
                    is Action.SetDnd -> phone.values[SpanSlot.Dnd] = SpanValue.Dnd(action.mode)
                    is Action.SetWifi -> phone.values[SpanSlot.Wifi] = SpanValue.Flag(action.on)
                    else -> Unit
                }
                ActionResult.Success
            },
            evaluator = ConditionEvaluator(clock),
            matcher = TriggerMatcher(),
            firePolicy = object : FirePolicy {
                override suspend fun evaluate(automation: Automation, event: TriggerEvent) = FirePolicyDecision.Allow
                override suspend fun evaluate(automation: Automation, event: TriggerEvent, phase: SpanPhase) =
                    if (phase == SpanPhase.EXIT) exitPolicy else FirePolicyDecision.Allow
                override suspend fun evaluateRestore(action: Action) = if (action::class.simpleName in missing) {
                    FirePolicyDecision.Block(SpanCodes.RESTORE_CAPABILITY_UNAVAILABLE, needsReview = false)
                } else {
                    FirePolicyDecision.Allow
                }
            },
            audit = audit,
            journal = journal,
            pause = { pause(it) },
            firingPause = object : AutomationPause {
                override fun isPaused() = pausedWith != null
                override suspend fun pauseCodeFor(automationId: AutomationId) = pausedWith
            },
            confirmations = confirmations,
            spans = spans,
            spanDevice = phone,
            restoreAlerts = { alerts += it.size },
            now = { clockMillis },
        )

        private var events = 0
        suspend fun fire(event: TriggerEvent): List<Engine.FireOutcome> =
            engine.onTrigger(TriggerEnvelope(TriggerEventId("e:${events++}"), event)) { DeviceState() }
    }

    // --- AM-6: la pausa non tiene aperto un intervallo ---

    @Test
    fun `a pause lets a started span put its values back and skips only its end actions`() = runTest {
        for (code in listOf(PauseCodes.PAUSED, PauseCodes.GROUP_PAUSED)) {
            val rule = rule(exit = ExitSpec(car(ConnState.DISCONNECTED), actions = listOf(Action.Vibrate(50))))
            val rig = Rig(rule)
            rig.fire(carEvent(ConnState.CONNECTED))
            assertEquals(DndMode.PRIORITY, rig.phone.dnd)

            rig.pausedWith = code
            rig.fire(carEvent(ConnState.DISCONNECTED))

            assertEquals(DndMode.OFF, rig.phone.dnd)
            assertNull(rig.spans.get(rule.id))
            assertTrue(rig.executed.none { it is Action.Vibrate }, "in pausa le azioni di fine non partono")
            assertTrue(rig.audit.events.any { it.kind == AuditKind.BLOCKED_POLICY && it.detail == code })
            // La pausa vale ancora per l'inizio.
            rig.fire(carEvent(ConnState.CONNECTED))
            assertEquals(DndMode.OFF, rig.phone.dnd)
            assertNull(rig.spans.get(rule.id))
        }
    }

    @Test
    fun `an end action that cannot run does not keep the values changed`() = runTest {
        val rule = rule(exit = ExitSpec(car(ConnState.DISCONNECTED), actions = listOf(Action.SetNfc(false))))
        val rig = Rig(rule)
        rig.fire(carEvent(ConnState.CONNECTED))
        rig.exitPolicy = FirePolicyDecision.Block("capability_unavailable", needsReview = false)
        rig.fire(carEvent(ConnState.DISCONNECTED))

        assertEquals(DndMode.OFF, rig.phone.dnd)
        assertNull(rig.spans.get(rule.id))
        assertTrue(rig.executed.none { it is Action.SetNfc })
        assertTrue(rig.audit.events.any { it.kind == AuditKind.BLOCKED_POLICY && it.detail == "capability_unavailable" })
    }

    // --- AM-7: due intervalli sullo stesso valore ---

    private fun overlapping() = rule("a") to rule(
        id = "b",
        trigger = wifi(ConnState.CONNECTED),
        exit = ExitSpec(wifi(ConnState.DISCONNECTED)),
    )

    @Test
    fun `the first of two overlapping spans to end leaves the value to the other, the last puts back the original`() = runTest {
        val (a, b) = overlapping()
        val rig = Rig(a, b)
        rig.fire(carEvent(ConnState.CONNECTED))
        rig.fire(wifiEvent(ConnState.CONNECTED))

        rig.fire(carEvent(ConnState.DISCONNECTED))
        assertEquals(DndMode.PRIORITY, rig.phone.dnd, "B è ancora in corso")
        assertNull(rig.spans.get(a.id))

        rig.fire(wifiEvent(ConnState.DISCONNECTED))
        assertEquals(DndMode.OFF, rig.phone.dnd)
        assertTrue(rig.spans.all().isEmpty())
        assertTrue(rig.spans.pending().isEmpty())
    }

    @Test
    fun `an inner span gives the value back to the outer one`() = runTest {
        val a = rule("a")
        val b = rule(
            id = "b",
            actions = listOf(Action.SetDnd(DndMode.TOTAL)),
            trigger = wifi(ConnState.CONNECTED),
            exit = ExitSpec(wifi(ConnState.DISCONNECTED)),
        )
        val rig = Rig(a, b)
        rig.fire(carEvent(ConnState.CONNECTED))
        rig.fire(wifiEvent(ConnState.CONNECTED))
        rig.fire(wifiEvent(ConnState.DISCONNECTED))
        assertEquals(DndMode.PRIORITY, rig.phone.dnd)
        rig.fire(carEvent(ConnState.DISCONNECTED))
        assertEquals(DndMode.OFF, rig.phone.dnd)
    }

    @Test
    fun `three stacked spans ending in any order always finish on the original value`() = runTest {
        fun spanRule(id: String, mode: DndMode) = rule(
            id = id,
            actions = listOf(Action.SetDnd(mode)),
            trigger = Trigger.Connectivity(ConnMedium.BT, ConnState.CONNECTED, id),
            exit = ExitSpec(Trigger.Connectivity(ConnMedium.BT, ConnState.DISCONNECTED, id)),
        )
        val ids = listOf("a", "b", "c")
        val orders = listOf(
            listOf(0, 1, 2), listOf(0, 2, 1), listOf(1, 0, 2), listOf(1, 2, 0), listOf(2, 0, 1), listOf(2, 1, 0),
        )
        for (order in orders) {
            val rig = Rig(spanRule("a", DndMode.PRIORITY), spanRule("b", DndMode.TOTAL), spanRule("c", DndMode.PRIORITY))
            ids.forEach { rig.fire(TriggerEvent.ConnectivityChanged(ConnMedium.BT, ConnState.CONNECTED, it)) }
            order.forEach { rig.fire(TriggerEvent.ConnectivityChanged(ConnMedium.BT, ConnState.DISCONNECTED, ids[it])) }
            assertEquals(DndMode.OFF, rig.phone.dnd, "ordine $order")
        }
    }

    @Test
    fun `switching off one of two overlapping rules keeps the other's value`() = runTest {
        val (a, b) = overlapping()
        val rig = Rig(a, b)
        rig.fire(carEvent(ConnState.CONNECTED))
        rig.fire(wifiEvent(ConnState.CONNECTED))
        rig.store.disable(a.id)
        rig.engine.reconcileSpans()
        assertEquals(DndMode.PRIORITY, rig.phone.dnd)
        rig.fire(wifiEvent(ConnState.DISCONNECTED))
        assertEquals(DndMode.OFF, rig.phone.dnd)
    }

    // --- AM-3: un ripristino fallito si ritenta ---

    private val wifiOff = listOf(Action.SetWifi(false))

    @Test
    fun `a value that could not be put back is put back when the capability returns`() = runTest {
        val rule = rule(actions = wifiOff)
        val rig = Rig(rule)
        rig.fire(carEvent(ConnState.CONNECTED))
        rig.missing += "SetWifi"
        val outcome = rig.fire(carEvent(ConnState.DISCONNECTED)).single()
        assertEquals(listOf<ActionResult>(ActionResult.Failure(SpanCodes.RESTORE_CAPABILITY_UNAVAILABLE)), outcome.results)
        assertNull(rig.spans.get(rule.id), "l'intervallo è finito")
        assertEquals(false, rig.phone.wifi)

        // Manca ancora: resta in attesa, quante volte serve.
        repeat(20) { rig.engine.reconcileSpans() }
        assertEquals(false, rig.phone.wifi)

        rig.missing.clear()
        rig.engine.reconcileSpans()
        assertEquals(true, rig.phone.wifi)
        assertTrue(rig.spans.pending().isEmpty())
    }

    @Test
    fun `a rule that starts again before the retry keeps the original value`() = runTest {
        val rule = rule(actions = wifiOff)
        val rig = Rig(rule)
        rig.fire(carEvent(ConnState.CONNECTED))
        rig.missing += "SetWifi"
        rig.fire(carEvent(ConnState.DISCONNECTED))

        rig.fire(carEvent(ConnState.CONNECTED))
        assertEquals(SpanValue.Flag(true), rig.spans.get(rule.id)?.records?.single()?.value)
        rig.missing.clear()
        rig.engine.reconcileSpans()
        assertEquals(false, rig.phone.wifi, "l'intervallo nuovo è in corso: niente torna adesso")
        rig.fire(carEvent(ConnState.DISCONNECTED))
        assertEquals(true, rig.phone.wifi)
    }

    @Test
    fun `a value somebody changed after the end is left alone`() = runTest {
        val rule = rule()
        val rig = Rig(rule)
        rig.fire(carEvent(ConnState.CONNECTED))
        rig.missing += "SetDnd"
        rig.fire(carEvent(ConnState.DISCONNECTED))
        rig.phone.values[SpanSlot.Dnd] = SpanValue.Dnd(DndMode.TOTAL)
        rig.missing.clear()
        rig.engine.reconcileSpans()
        assertEquals(DndMode.TOTAL, rig.phone.dnd)
        assertTrue(rig.spans.pending().isEmpty())
    }

    @Test
    fun `automatic brightness moving by itself is not somebody changing it`() = runTest {
        val rule = rule(actions = listOf(Action.SetBrightness(auto = true)))
        val rig = Rig(rule)
        rig.phone.values[SpanSlot.Brightness] = SpanValue.Brightness(100, auto = false, raw = 2_047)
        rig.onExecute = { rig.phone.values[SpanSlot.Brightness] = SpanValue.Brightness(20, auto = true, raw = 50) }
        rig.fire(carEvent(ConnState.CONNECTED))
        rig.missing += "SetBrightness"
        rig.fire(carEvent(ConnState.DISCONNECTED))
        assertEquals(1, rig.alerts.last())

        rig.phone.values[SpanSlot.Brightness] = SpanValue.Brightness(60, auto = true, raw = 150)
        rig.engine.reconcileSpans()
        assertEquals(1, rig.alerts.size, "un giro senza novità non ripete l'avviso")
        rig.missing.clear()
        rig.engine.reconcileSpans()
        assertEquals(SpanValue.Brightness(100, auto = false, raw = 2_047), rig.phone.values[SpanSlot.Brightness])
        assertEquals(listOf(1, 0), rig.alerts)
    }

    @Test
    fun `a phone error is retried a few times, then the Log says it once and it stops`() = runTest {
        val rule = rule(actions = wifiOff)
        val rig = Rig(rule)
        rig.fire(carEvent(ConnState.CONNECTED))
        rig.failing += "SetWifi"
        rig.fire(carEvent(ConnState.DISCONNECTED))
        rig.executed.clear()
        repeat(20) { rig.engine.reconcileSpans() }
        assertEquals(Engine.MAX_RESTORE_FAILURES - 1, rig.executed.size)
        assertEquals(1, rig.audit.events.count { it.kind == AuditKind.ERROR && it.detail == SpanCodes.RESTORE_FAILED })
        assertTrue(rig.spans.pending().isEmpty())
    }

    @Test
    fun `the values of a rule switched off without the capability come back later too`() = runTest {
        val rule = rule(actions = wifiOff)
        val rig = Rig(rule)
        rig.fire(carEvent(ConnState.CONNECTED))
        rig.missing += "SetWifi"
        rig.store.delete(rule.id)
        rig.engine.reconcileSpans()
        assertEquals(false, rig.phone.wifi)
        rig.missing.clear()
        rig.engine.reconcileSpans()
        assertEquals(true, rig.phone.wifi)
    }

    // --- AM-8: niente comincia o continua dopo la fine ---

    @Test
    fun `an end that arrives while the start program waits stops the rest of it`() = runTest {
        val rule = rule(actions = listOf(Action.SetDnd(DndMode.PRIORITY), Action.Wait(60_000), Action.SetWifi(false)))
        val rig = Rig(rule)
        val start = launch { rig.fire(carEvent(ConnState.CONNECTED)) }
        advanceTimeBy(1_000)
        assertEquals(DndMode.PRIORITY, rig.phone.dnd)

        rig.fire(carEvent(ConnState.DISCONNECTED))
        advanceUntilIdle()

        assertTrue(start.isCompleted)
        assertEquals(DndMode.OFF, rig.phone.dnd)
        assertEquals(true, rig.phone.wifi, "il resto del programma d'inizio non è partito")
        assertNull(rig.spans.get(rule.id))
        assertEquals(ExecutionStatus.CANCELLED, rig.journal.completions.last { it.status != ExecutionStatus.SUCCEEDED }.status)
    }

    @Test
    fun `an end during a slow action of a plain rule stops the actions after it`() = runTest {
        val rule = rule(actions = listOf(Action.Speak("ciao"), Action.SetDnd(DndMode.PRIORITY)))
        val rig = Rig(rule)
        val spoken = CompletableDeferred<Unit>()
        rig.onExecute = { if (it is Action.Speak) spoken.await() }
        val start = launch { rig.fire(carEvent(ConnState.CONNECTED)) }
        runCurrent()
        assertNotNull(rig.spans.get(rule.id))

        rig.fire(carEvent(ConnState.DISCONNECTED))
        spoken.complete(Unit)
        start.join()
        assertEquals(DndMode.OFF, rig.phone.dnd)
        assertTrue(rig.executed.none { it is Action.SetDnd })
    }

    @Test
    fun `the end waits for the value being changed right now, then puts it back`() = runTest {
        val rule = rule()
        val rig = Rig(rule)
        val slow = CompletableDeferred<Unit>()
        rig.onExecute = { if (it == Action.SetDnd(DndMode.PRIORITY)) slow.await() }
        val start = launch { rig.fire(carEvent(ConnState.CONNECTED)) }
        runCurrent()
        val end = launch { rig.fire(carEvent(ConnState.DISCONNECTED)) }
        runCurrent()
        slow.complete(Unit)
        start.join()
        end.join()
        assertEquals(DndMode.OFF, rig.phone.dnd)
        assertNull(rig.spans.get(rule.id))
    }

    @Test
    fun `the end closes the questions of the start, even when the span never began`() = runTest {
        val ended = mutableListOf<AutomationId>()
        val gate = object : ConfirmationGate {
            override suspend fun request(request: ConfirmationRequest) = ConfirmationRequestResult.REQUESTED
            override suspend fun spanEnded(automationId: AutomationId) {
                ended += automationId
            }
        }
        val asking = rule("a", confirm = ConfirmSpec())
        val plain = rule("b", actions = wifiOff)
        val rig = Rig(asking, plain, confirmations = gate)
        rig.fire(carEvent(ConnState.CONNECTED))
        assertNull(rig.spans.get(asking.id), "aspetta la conferma")
        rig.fire(carEvent(ConnState.DISCONNECTED))
        assertEquals(listOf(asking.id), ended)
    }

    @Test
    fun `an answer after the end does not open the span again`() = runTest {
        val ask = Action.Ask("Silenzio?", listOf("Sì", "No"), "answer", timeoutMs = 60_000)
        val rule = rule(actions = listOf(ask, Action.SetDnd(DndMode.PRIORITY)))
        val rig = Rig(rule)
        val resumed = ResumedQuestion(
            questionId = "b".repeat(32),
            automationId = rule.id,
            approvalFingerprint = requireNotNull(rule.approvalFingerprint),
            envelope = TriggerEnvelope(TriggerEventId("on:1"), carEvent(ConnState.CONNECTED)),
            continuation = ProgramContinuation(ActionPath("1"), emptyMap(), emptyMap(), 0, clock.millis()),
            outcome = QuestionOutcome.Answered("Sì"),
        )
        // Nessun intervallo in corso: la fine è arrivata mentre il processo non c'era o la domanda era aperta.
        assertNull(rig.engine.onQuestionResumed(resumed) { DeviceState() })
        assertEquals(DndMode.OFF, rig.phone.dnd)
        assertNull(rig.spans.get(rule.id))
        assertEquals(ProgramInterpreter.ASK_RESUME_STALE, rig.audit.events.last().detail)
    }

    // --- AM-18: tornare a «nessuna modalità» ---

    @Test
    fun `leaving every mode ends a span that ends on any mode change, and starts nothing`() = runTest {
        val spanRule = rule("a", exit = ExitSpec(Trigger.UserModeChanged()))
        val onMode = rule("b", actions = wifiOff, trigger = Trigger.UserModeChanged(), exit = ExitSpec(Trigger.Screen(ScreenEvent.OFF)))
        val named = rule(
            "c",
            trigger = wifi(ConnState.CONNECTED),
            actions = wifiOff,
            exit = ExitSpec(Trigger.UserModeChanged("Casa")),
        )
        val rig = Rig(spanRule, onMode, named)
        rig.fire(carEvent(ConnState.CONNECTED))
        rig.fire(wifiEvent(ConnState.CONNECTED))

        rig.fire(TriggerEvent.UserModeChanged(null, "Casa"))
        assertEquals(DndMode.OFF, rig.phone.dnd)
        assertNull(rig.spans.get(spanRule.id))
        assertNull(rig.spans.get(onMode.id), "nessuna regola parte da «nessuna modalità»")
        assertNotNull(rig.spans.get(named.id), "chi aspetta una modalità precisa continua ad aspettarla")
    }
}
