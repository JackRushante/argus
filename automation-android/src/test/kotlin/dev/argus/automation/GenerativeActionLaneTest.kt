package dev.argus.automation

import dev.argus.automation.connectivity.ConnectivitySentinelBackend
import dev.argus.automation.foreground.SharedForegroundSentinel
import dev.argus.automation.notification.NotificationReplyDelivery
import dev.argus.automation.power.ExecutionWakeLock
import dev.argus.automation.power.PowerLock
import dev.argus.automation.notification.NotificationReplyGateway
import dev.argus.automation.notification.ReplyBurst
import dev.argus.automation.notification.BurstMessage
import dev.argus.automation.notification.ReplyBurstSource
import dev.argus.engine.model.ConnState
import dev.argus.engine.model.ConnMedium
import dev.argus.engine.model.DndMode
import dev.argus.engine.runtime.SpanPhase
import dev.argus.engine.model.ExitSpec
import dev.argus.engine.brain.ActResult
import dev.argus.engine.brain.Brain
import dev.argus.engine.brain.CapabilityManifest
import dev.argus.engine.brain.CompileResult
import dev.argus.engine.model.Action
import dev.argus.engine.model.ApprovedStateContext
import dev.argus.engine.model.ApprovalFingerprints
import dev.argus.engine.model.Automation
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.AutomationStatus
import dev.argus.engine.model.CreatedBy
import dev.argus.engine.model.ConfidentialityLabel
import dev.argus.engine.model.GenerativeDeliverMode
import dev.argus.engine.model.IntegrityLabel
import dev.argus.engine.model.StateQuery
import dev.argus.engine.model.StateQueryPolicy
import dev.argus.engine.model.StateValueType
import dev.argus.engine.model.Trigger
import dev.argus.engine.model.ValueProvenance
import dev.argus.engine.model.VarType
import dev.argus.engine.model.VarValue
import dev.argus.engine.runtime.ActionJournalOutcome
import dev.argus.engine.runtime.ActionPath
import dev.argus.engine.runtime.ActionResolution
import dev.argus.engine.runtime.AutomationStore
import dev.argus.engine.runtime.RuntimeDataBinding
import dev.argus.engine.runtime.TaintAwareInterpolator
import dev.argus.engine.runtime.VarScope
import dev.argus.engine.runtime.DeviceState
import dev.argus.engine.runtime.ExecutionId
import dev.argus.engine.runtime.ExecutionStatus
import dev.argus.engine.runtime.FireClaimRequest
import dev.argus.engine.runtime.FireClaimResult
import dev.argus.engine.runtime.FireContext
import dev.argus.engine.runtime.FirePolicy
import dev.argus.engine.runtime.FirePolicyDecision
import dev.argus.engine.runtime.SubmittedActionCompletion
import dev.argus.engine.runtime.SubmittedActionJournal
import dev.argus.engine.runtime.SubmittedActionState
import dev.argus.engine.runtime.TriggerEvent
import dev.argus.engine.runtime.TriggerEventId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class GenerativeActionLaneTest {
    @Test
    fun `worker waits for submitted handshake then sends and completes exactly once`() = runTest {
        val fixture = fixture()

        assertTrue(fixture.lane.trySubmit(fixture.context, fixture.action))
        runCurrent()
        assertEquals(0, fixture.brain.calls)
        assertEquals(0, fixture.gateway.calls)

        fixture.journal.ready()
        runCurrent()

        assertEquals(1, fixture.brain.calls)
        assertEquals(1, fixture.gateway.calls)
        assertEquals(ActionJournalOutcome.SUCCEEDED, fixture.journal.completions.single().outcome)

        assertTrue(fixture.lane.trySubmit(fixture.context, fixture.action))
        runCurrent()
        assertEquals(1, fixture.brain.calls, "una redelivery terminale non può reinviare")
    }

    @Test
    fun `two messages five seconds apart produce one generation and one reply with both texts`() = runTest {
        val bursts = FakeBurstSource().apply { post("notification:event-1", "ciao") }
        val fixture = fixture(bursts = bursts)

        assertTrue(fixture.lane.trySubmit(fixture.context, fixture.action))
        fixture.journal.ready()
        runCurrent()
        assertEquals(0, fixture.brain.calls, "prima aspetta il silenzio")

        advanceTimeBy(5_000)
        bursts.post("notification:event-2", "sei li?")
        runCurrent()
        // 8 s di silenzio contati dall'ULTIMO messaggio, non dal primo.
        advanceTimeBy(7_999)
        runCurrent()
        assertEquals(0, fixture.brain.calls)

        advanceTimeBy(2)
        runCurrent()

        assertEquals(1, fixture.brain.calls, "una sola chiamata act")
        assertEquals(1, fixture.gateway.calls, "una sola risposta")
        val prompted = fixture.brain.lastContext!!.event as TriggerEvent.NotificationPosted
        assertEquals("ciao\nsei li?", prompted.text)
        assertEquals("Contatto", prompted.sender)
        // La risposta parte dal PRIMO evento (journal, validazione, handle), con dentro gli altri.
        assertEquals(TriggerEventId("notification:event-1"), fixture.brain.lastContext!!.eventId)
        assertEquals(TriggerEventId("notification:event-1"), fixture.gateway.requests.single().eventId)
        assertEquals(ActionJournalOutcome.SUCCEEDED, fixture.journal.completions.single().outcome)
    }

    @Test
    fun `a continuous burst is cut at thirty seconds from the first message`() = runTest {
        val bursts = FakeBurstSource().apply { post("notification:event-1", "uno") }
        val fixture = fixture(bursts = bursts)

        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()
        // Un messaggio ogni 5 s: il silenzio non arriva mai, decide il tetto dei 30 s.
        for (i in 2..6) {
            advanceTimeBy(5_000)
            bursts.post("notification:event-$i", "msg$i")
            runCurrent()
        }
        advanceTimeBy(4_999)
        runCurrent()
        assertEquals(0, fixture.brain.calls)

        advanceTimeBy(2)
        runCurrent()

        assertEquals(1, fixture.brain.calls)
        assertEquals(1, fixture.gateway.calls)
        val prompted = fixture.brain.lastContext!!.event as TriggerEvent.NotificationPosted
        assertEquals("uno\nmsg2\nmsg3\nmsg4\nmsg5\nmsg6", prompted.text)
    }

    @Test
    fun `an event already absorbed into a burst reply is closed without a second reply`() = runTest {
        val bursts = FakeBurstSource().apply {
            post("notification:event-1", "uno")
            post("notification:event-2", "due")
        }
        val fixture = fixture(bursts = bursts)
        val second = fixture.context.copy(
            eventId = TriggerEventId("notification:event-2"),
            executionId = ExecutionId("execution-2"),
        )

        assertTrue(fixture.lane.trySubmit(fixture.context, fixture.action))
        assertTrue(fixture.lane.trySubmit(second, fixture.action))
        fixture.journal.ready("execution-1")
        fixture.journal.ready("execution-2")
        advanceTimeBy(8_001)
        runCurrent()

        // Cooldown assente: l'Engine ha sottoposto anche il secondo messaggio, ma il suo contenuto
        // è già nella risposta alla raffica: niente seconda generazione né seconda reply.
        assertEquals(1, fixture.brain.calls)
        assertEquals(1, fixture.gateway.calls)
        assertEquals(2, fixture.journal.completions.size)
        assertEquals(ActionJournalOutcome.SUCCEEDED, fixture.journal.completions[0].outcome)
        fixture.journal.completions[1].also { completion ->
            assertEquals(ExecutionId("execution-2"), completion.executionId)
            assertEquals(ActionJournalOutcome.SUCCEEDED, completion.outcome)
            assertEquals("coalesced", completion.errorCode)
        }
    }

    @Test
    fun `ten short messages reach the model even when the first left the bounded burst log`() = runTest {
        val bursts = FakeBurstSource().apply { post("notification:event-1", "messaggio") }
        val fixture = fixture(bursts = bursts)

        assertTrue(fixture.lane.trySubmit(fixture.context, fixture.action))
        fixture.journal.ready()
        runCurrent()
        for (i in 2..10) {
            advanceTimeBy(1_000)
            bursts.post("notification:event-$i", "m$i")
            runCurrent()
        }
        advanceTimeBy(8_001)
        runCurrent()

        assertEquals(1, fixture.brain.calls)
        val prompted = fixture.brain.lastContext!!.event as TriggerEvent.NotificationPosted
        // Il log tiene gli ultimi 8 (m3..m10): il primo arriva dall'evento stesso, l'ultimo c'è.
        assertEquals((listOf("messaggio") + (3..10).map { "m$it" }).joinToString("\n"), prompted.text)
        assertEquals(TriggerEventId("notification:event-1"), fixture.gateway.requests.single().eventId)
    }

    @Test
    fun `a second generative action on the same chat is never closed as coalesced`() = runTest {
        val bursts = FakeBurstSource().apply {
            post("notification:event-1", "uno")
            post("notification:event-2", "due")
        }
        val reply = action()
        val otherReply = action().copy(goal = "rispondi in inglese")
        val notify = notificationAction()
        val automation = approvedAutomation(reply).let { base ->
            val unsigned = base.copy(actions = listOf(reply, otherReply, notify), approvalFingerprint = null)
            unsigned.copy(approvalFingerprint = ApprovalFingerprints.of(unsigned))
        }
        val fixture = fixture(action = reply, automation = automation, context = context(automation, reply), bursts = bursts)
        fun second(action: Action, execution: String) = context(automation, action).copy(
            eventId = TriggerEventId("notification:event-2"),
            executionId = ExecutionId(execution),
        )

        assertTrue(fixture.lane.trySubmit(fixture.context, reply))
        // Lo stesso secondo messaggio arriva anche ad altre due azioni AI della chat.
        assertTrue(fixture.lane.trySubmit(second(otherReply, "execution-2"), otherReply))
        assertTrue(fixture.lane.trySubmit(second(notify, "execution-3"), notify))
        fixture.journal.ready("execution-1")
        fixture.journal.ready("execution-2")
        fixture.journal.ready("execution-3")
        advanceTimeBy(20_000)
        runCurrent()

        // La raffica è accorpata solo per l'azione che ha risposto: le altre generano davvero.
        assertEquals(3, fixture.brain.calls)
        assertTrue(fixture.journal.completions.none { it.errorCode == "coalesced" })
        assertEquals(1, fixture.notifier.calls.size)
    }

    @Test
    fun `a failed generation leaves the other messages of the burst unanswered not coalesced`() = runTest {
        val bursts = FakeBurstSource().apply {
            post("notification:event-1", "uno")
            post("notification:event-2", "due")
        }
        var attempt = 0
        val fixture = fixture(
            bursts = bursts,
            act = {
                attempt += 1
                if (attempt == 1) ActResult(null, "brain_failed") else ActResult("risposta", null)
            },
        )
        val second = fixture.context.copy(
            eventId = TriggerEventId("notification:event-2"),
            executionId = ExecutionId("execution-2"),
        )

        assertTrue(fixture.lane.trySubmit(fixture.context, fixture.action))
        assertTrue(fixture.lane.trySubmit(second, fixture.action))
        fixture.journal.ready("execution-1")
        fixture.journal.ready("execution-2")
        advanceTimeBy(20_000)
        runCurrent()

        assertEquals(2, fixture.brain.calls, "il secondo messaggio non ha avuto risposta: si genera")
        assertEquals(
            listOf(ActionJournalOutcome.FAILED, ActionJournalOutcome.SUCCEEDED),
            fixture.journal.completions.map { it.outcome },
        )
        assertEquals(listOf("brain_failed", null), fixture.journal.completions.map { it.errorCode })
        assertEquals(1, fixture.gateway.calls)
    }

    @Test
    fun `a rule changed while waiting for the burst never reaches the model`() = runTest {
        val bursts = FakeBurstSource().apply { post("notification:event-1", "ciao") }
        val fixture = fixture(bursts = bursts)

        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()
        fixture.store.current = null
        advanceTimeBy(8_001)
        runCurrent()

        assertEquals(0, fixture.brain.calls)
        assertEquals(0, fixture.gateway.calls)
        fixture.journal.completions.single().also { completion ->
            assertEquals(ActionJournalOutcome.FAILED, completion.outcome)
            assertEquals("rule_missing", completion.errorCode)
        }
    }

    @Test
    fun `groups and non reply sinks never wait for a burst`() = runTest {
        val bursts = FakeBurstSource().apply { post("notification:event-1", "ciao") }
        val group = TriggerEvent.NotificationPosted(
            pkg = "com.whatsapp",
            conversationId = CONVERSATION_ID,
            sender = "Contatto",
            text = "messaggio",
            isGroup = true,
            notificationKey = "sbn:1",
        )
        val action = action()
        val automation = approvedAutomation(action)
        val fixture = fixture(
            action = action,
            automation = automation,
            context = context(automation, action, event = group),
            bursts = bursts,
            // Un gruppo non supera la policy reale; qui conta solo che la lane non attenda.
        )

        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(1, fixture.brain.calls, "nessuna attesa per un evento non 1:1")
    }

    @Test
    fun `policy revoke while brain is running blocks final send`() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fixture = fixture(
            act = {
                started.complete(Unit)
                release.await()
                ActResult("risposta", null)
            },
        )
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()
        assertTrue(started.isCompleted)

        fixture.policy.decision = FirePolicyDecision.Block(
            code = "reply_event_unverified",
            needsReview = false,
        )
        release.complete(Unit)
        runCurrent()

        assertEquals(0, fixture.gateway.calls)
        fixture.journal.completions.single().also { completion ->
            assertEquals(ActionJournalOutcome.FAILED, completion.outcome)
            assertEquals("reply_event_unverified", completion.errorCode)
        }
    }

    @Test
    fun `rule edit or deletion while brain is running blocks final send`() = runTest {
        for (delete in listOf(false, true)) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val fixture = fixture(
                act = {
                    started.complete(Unit)
                    release.await()
                    ActResult("risposta", null)
                },
            )
            fixture.lane.trySubmit(fixture.context, fixture.action)
            fixture.journal.ready()
            runCurrent()
            assertTrue(started.isCompleted)

            fixture.store.current = if (delete) {
                null
            } else {
                approvedAutomation(fixture.action.copy(goal = "goal modificato"))
            }
            release.complete(Unit)
            runCurrent()

            assertEquals(0, fixture.gateway.calls)
            assertEquals(
                if (delete) "rule_missing" else "approval_changed",
                fixture.journal.completions.single().errorCode,
            )
        }
    }

    @Test
    fun `consumed one-shot immediate rule still completes despite being disabled`() = runTest {
        // Race #60: il trigger immediate si DISABILITA appena dispatchato (ArmedAutomationRegistrar
        // consuma il one-shot). L'azione generativa era già accodata quando la regola era armata:
        // fingerprint+azione invariati → deve COMPLETARE, non "rule_inactive".
        val action = notificationAction(allowedTools = listOf("web.search"))
        val armed = approvedAutomation(action, Trigger.Immediate)
        val consumed = armed.copy(status = AutomationStatus.DISABLED, enabled = false)
        val event = TriggerEvent.ImmediateFired(armed.id, requireNotNull(armed.approvalFingerprint))
        val fireContext = context(armed, action, event = event)
        val fixture = fixture(
            action = action,
            automation = consumed,
            context = fireContext,
            oneShotConsumptions = autoConsumedRegistry(fireContext.eventId),
        )
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(1, fixture.brain.calls)
        assertEquals(1, fixture.notifier.calls.size)
        assertEquals(ActionJournalOutcome.SUCCEEDED, fixture.journal.completions.single().outcome)
    }

    @Test
    fun `consumed one-shot time-at rule still completes despite being disabled`() = runTest {
        val action = notificationAction(allowedTools = listOf("web.search"))
        val armed = approvedAutomation(action, Trigger.Time(at = "2026-07-15T08:00", tz = "Europe/Rome"))
        val consumed = armed.copy(status = AutomationStatus.DISABLED, enabled = false)
        val event = TriggerEvent.TimeFired(armed.id, requireNotNull(armed.approvalFingerprint))
        val fireContext = context(armed, action, event = event)
        val fixture = fixture(
            action = action,
            automation = consumed,
            context = fireContext,
            oneShotConsumptions = autoConsumedRegistry(fireContext.eventId),
        )
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(1, fixture.brain.calls)
        assertEquals(1, fixture.notifier.calls.size)
        assertEquals(ActionJournalOutcome.SUCCEEDED, fixture.journal.completions.single().outcome)
    }

    @Test
    fun `consumed one-shot relative afterMs rule still completes despite being disabled`() = runTest {
        // afterMs è one-shot come at: il dispatch lo disabilita, ma l'azione generativa già accodata
        // (fingerprint+azione invariati) DEVE completare, non "rule_inactive".
        val action = notificationAction(allowedTools = listOf("web.search"))
        val armed = approvedAutomation(action, Trigger.Time(afterMs = 120_000, tz = "Europe/Rome"))
        val consumed = armed.copy(status = AutomationStatus.DISABLED, enabled = false)
        val event = TriggerEvent.TimeFired(armed.id, requireNotNull(armed.approvalFingerprint))
        val fireContext = context(armed, action, event = event)
        val fixture = fixture(
            action = action,
            automation = consumed,
            context = fireContext,
            oneShotConsumptions = autoConsumedRegistry(fireContext.eventId),
        )
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(1, fixture.brain.calls)
        assertEquals(1, fixture.notifier.calls.size)
        assertEquals(ActionJournalOutcome.SUCCEEDED, fixture.journal.completions.single().outcome)
    }

    @Test
    fun `manually disabled one-shot is inactive even when fingerprint and action are unchanged`() = runTest {
        val action = notificationAction(allowedTools = listOf("web.search"))
        val armed = approvedAutomation(action, Trigger.Immediate)
        val disabledByUser = armed.copy(status = AutomationStatus.DISABLED, enabled = false)
        val event = TriggerEvent.ImmediateFired(armed.id, requireNotNull(armed.approvalFingerprint))
        val fixture = fixture(
            action = action,
            automation = disabledByUser,
            context = context(armed, action, event = event),
        )

        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(0, fixture.brain.calls)
        assertTrue(fixture.notifier.calls.isEmpty())
        assertEquals("rule_inactive", fixture.journal.completions.single().errorCode)
    }

    @Test
    fun `disabled recurring cron rule stays inactive`() = runTest {
        // Una ricorrente (time con cron, senza at) DISABILITATA dall'utente resta "rule_inactive":
        // la tolleranza vale solo per i one-shot consumati, mai per le regole spente a mano.
        val action = notificationAction(allowedTools = listOf("web.search"))
        val armed = approvedAutomation(action, Trigger.Time(cron = "0 8 * * *", tz = "Europe/Rome"))
        val disabled = armed.copy(status = AutomationStatus.DISABLED, enabled = false)
        val event = TriggerEvent.TimeFired(armed.id, requireNotNull(armed.approvalFingerprint))
        val fixture = fixture(
            action = action,
            automation = disabled,
            context = context(armed, action, event = event),
        )
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(0, fixture.brain.calls)
        assertTrue(fixture.notifier.calls.isEmpty())
        fixture.journal.completions.single().also { completion ->
            assertEquals(ActionJournalOutcome.FAILED, completion.outcome)
            assertEquals("rule_inactive", completion.errorCode)
        }
    }

    @Test
    fun `consumed one-shot with changed fingerprint still fails as approval changed`() = runTest {
        // La tolleranza one-shot NON bypassa il fingerprint: un edit non ri-approvato (qui il nome)
        // rende current.approvalFingerprint != of(current) → "approval_changed", mai consegna.
        val action = notificationAction(allowedTools = listOf("web.search"))
        val armed = approvedAutomation(action, Trigger.Immediate)
        val edited = armed.copy(
            name = "Rinominata",
            status = AutomationStatus.DISABLED,
            enabled = false,
        )
        val event = TriggerEvent.ImmediateFired(armed.id, requireNotNull(armed.approvalFingerprint))
        val fixture = fixture(
            action = action,
            automation = edited,
            context = context(armed, action, event = event),
        )
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(0, fixture.brain.calls)
        assertTrue(fixture.notifier.calls.isEmpty())
        assertEquals("approval_changed", fixture.journal.completions.single().errorCode)
    }

    @Test
    fun `deleted one-shot rule fails as rule missing`() = runTest {
        val action = notificationAction(allowedTools = listOf("web.search"))
        val armed = approvedAutomation(action, Trigger.Immediate)
        val event = TriggerEvent.ImmediateFired(armed.id, requireNotNull(armed.approvalFingerprint))
        val fixture = fixture(
            action = action,
            automation = armed,
            context = context(armed, action, event = event),
        )
        fixture.store.current = null
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(0, fixture.brain.calls)
        assertTrue(fixture.notifier.calls.isEmpty())
        assertEquals("rule_missing", fixture.journal.completions.single().errorCode)
    }

    @Test
    fun `queue is bounded while the single consumer waits for journal`() = runTest {
        val fixture = fixture(capacity = 1)

        assertTrue(fixture.lane.trySubmit(fixture.context, fixture.action))
        runCurrent()
        assertTrue(fixture.lane.trySubmit(fixture.context, fixture.action))
        assertFalse(fixture.lane.trySubmit(fixture.context, fixture.action))
        assertEquals(0, fixture.brain.calls)
    }

    @Test
    fun `expired channel becomes deferred only after sink confirms durable storage`() = runTest {
        var deferredText: String? = null
        val fixture = fixture(
            delivery = NotificationReplyDelivery.Failed("channel_expired"),
            deferred = DeferredReplySink { _, text ->
                deferredText = text
                true
            },
        )
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals("risposta", deferredText)
        fixture.journal.completions.single().also { completion ->
            assertEquals(ActionJournalOutcome.DEFERRED, completion.outcome)
            assertEquals("channel_expired", completion.errorCode)
        }
    }

    @Test
    fun `unavailable reply channel is defer eligible like an expired pending intent`() = runTest {
        // Remove/update della notifica o registry perso durante la latenza Hermes: è il caso E13
        // più comune e deve offrire la stessa consegna manuale del canale scaduto.
        var deferredText: String? = null
        val fixture = fixture(
            delivery = NotificationReplyDelivery.Failed("reply_channel_unavailable"),
            deferred = DeferredReplySink { _, text ->
                deferredText = text
                true
            },
        )
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals("risposta", deferredText)
        fixture.journal.completions.single().also { completion ->
            assertEquals(ActionJournalOutcome.DEFERRED, completion.outcome)
            assertEquals("reply_channel_unavailable", completion.errorCode)
        }
    }

    @Test
    fun `defer ineligible failures and failed sink storage stay failed`() = runTest {
        val untrusted = fixture(
            delivery = NotificationReplyDelivery.Failed("reply_package_untrusted"),
            deferred = DeferredReplySink { _, _ -> true },
        )
        untrusted.lane.trySubmit(untrusted.context, untrusted.action)
        untrusted.journal.ready()
        runCurrent()
        untrusted.journal.completions.single().also { completion ->
            assertEquals(ActionJournalOutcome.FAILED, completion.outcome)
            assertEquals("reply_package_untrusted", completion.errorCode)
        }

        val sinkDown = fixture(
            delivery = NotificationReplyDelivery.Failed("reply_channel_unavailable"),
            deferred = DeferredReplySink { _, _ -> false },
        )
        sinkDown.lane.trySubmit(sinkDown.context, sinkDown.action)
        sinkDown.journal.ready()
        runCurrent()
        sinkDown.journal.completions.single().also { completion ->
            assertEquals(ActionJournalOutcome.FAILED, completion.outcome)
            assertEquals("reply_channel_unavailable", completion.errorCode)
        }
    }

    @Test
    fun `unsupported generative contract fails before contacting brain`() = runTest {
        val invalid = action().copy(allowedTools = listOf("state.read"))
        val fixture = fixture(action = invalid, automation = approvedAutomation(invalid))
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(0, fixture.brain.calls)
        assertEquals("action_contract_invalid", fixture.journal.completions.single().errorCode)
    }

    @Test
    fun `optional web search tool is an accepted generative contract`() = runTest {
        // Fase 1 web tool: allowedTools = [reply, web.search] deve passare validContract e arrivare
        // al brain, esattamente come il profilo reply-only.
        val webAction = action().copy(allowedTools = listOf("whatsapp_reply", "web.search"))
        val fixture = fixture(action = webAction, automation = approvedAutomation(webAction))
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(1, fixture.brain.calls)
        assertEquals(1, fixture.gateway.calls)
        assertEquals(ActionJournalOutcome.SUCCEEDED, fixture.journal.completions.single().outcome)
    }

    @Test
    fun `brain timeout fails without touching reply channel`() = runTest {
        val timed = action().copy(timeoutMs = 1_000)
        val fixture = fixture(
            action = timed,
            automation = approvedAutomation(timed),
            act = { awaitCancellation() },
        )
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()
        advanceTimeBy(1_001)
        runCurrent()

        assertEquals(0, fixture.gateway.calls)
        assertEquals("act_timeout", fixture.journal.completions.single().errorCode)
    }

    @Test
    fun `v2 lane freezes and submits only an available explicitly approved query`() = runTest {
        val query = StateQuery.DumpsysField("battery", "voltage")
        val action = Action.InvokeLlmV2(
            goal = "rispondi considerando il voltaggio",
            stateContext = listOf(
                ApprovedStateContext(
                    query = query,
                    valueType = StateValueType.NUMBER,
                    policyVersion = StateQueryPolicy.VERSION,
                    integrity = IntegrityLabel.CLEAN,
                    confidentiality = ConfidentialityLabel.SECRET,
                ),
            ),
            allowedTools = listOf("whatsapp_reply"),
            replyTargetSender = true,
            timeoutMs = 60_000,
        )
        val automation = approvedAutomation(action)
        val store = MutableAutomationStore(automation)
        val journal = FakeSubmittedJournal()
        val brain = FakeBrain { ActResult("risposta v2", null) }
        val gateway = FakeReplyGateway(NotificationReplyDelivery.Sent)
        val context = context(
            automation,
            action,
            DeviceState(queryValues = mapOf(query.canonicalId to "4200")),
        )
        val lane = AndroidGenerativeLane(
            scope = backgroundScope,
            journal = journal,
            automations = store,
            firePolicy = MutableFirePolicy(),
            brain = brain,
            replies = gateway,
            deferredReplies = DeferredReplySink { _, _ -> false },
            notifier = RecordingNotifier(),
        )

        assertTrue(lane.trySubmit(context, action))
        journal.ready()
        runCurrent()

        assertEquals(1, brain.calls)
        assertEquals(action, brain.lastV2)
        assertEquals(1, gateway.calls)
        assertEquals(ActionJournalOutcome.SUCCEEDED, journal.completions.single().outcome)
    }

    @Test
    fun `budget hard block risolve la completion come soppressione budget`() = runTest {
        val fixture = fixture(act = { ActResult(null, "budget_exceeded") })
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(0, fixture.gateway.calls)
        fixture.journal.completions.single().also { completion ->
            assertEquals(ActionJournalOutcome.FAILED, completion.outcome)
            assertEquals("budget_exceeded", completion.errorCode)
            assertEquals(ExecutionStatus.SUPPRESSED_BUDGET, completion.suppressedStatus)
        }
    }

    @Test
    fun `local notification deliver posts the generated text and never touches the reply channel`() = runTest {
        val action = notificationAction()
        val fixture = fixture(action = action, automation = approvedAutomation(action))
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(1, fixture.brain.calls)
        assertEquals(0, fixture.gateway.calls, "il sink notifica non usa il canale reply")
        fixture.notifier.calls.single().also { shown ->
            assertEquals("Cambio EUR/USD", shown.title)
            assertEquals("risposta", shown.text)
            assertEquals(fixture.context.executionId, shown.context.executionId)
        }
        assertEquals(ActionJournalOutcome.SUCCEEDED, fixture.journal.completions.single().outcome)
    }

    @Test
    fun `local notification deliver fires from a non notification trigger`() = runTest {
        // A differenza del reply (che esige TriggerEvent.NotificationPosted) il sink notifica posta
        // il testo da un trigger qualsiasi: è il caso reale "tra 2 min mandami il cambio euro/usd".
        val action = notificationAction(allowedTools = listOf("web.search"))
        val automation = approvedAutomation(action)
        val timeContext = context(
            automation,
            action,
            event = TriggerEvent.TimeFired(
                automation.id,
                requireNotNull(automation.approvalFingerprint),
            ),
        )
        val fixture = fixture(action = action, automation = automation, context = timeContext)
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(1, fixture.brain.calls)
        assertEquals(0, fixture.gateway.calls)
        assertEquals(1, fixture.notifier.calls.size)
        assertEquals("risposta", fixture.notifier.calls.single().text)
        assertEquals(ActionJournalOutcome.SUCCEEDED, fixture.journal.completions.single().outcome)
    }

    /** AI-3 / AS-4: un'azione AI fra quelle di fine si cerca nella fine, con la policy della fine. */
    @Test
    fun `an AI action among the end actions of a span is delivered`() = runTest {
        val action = notificationAction()
        val automation = endingWith(action)
        val fixture = fixture(action = action, automation = automation, context = endContext(automation))
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals("risposta", fixture.notifier.calls.single().text)
        assertEquals(ActionJournalOutcome.SUCCEEDED, fixture.journal.completions.single().outcome)
        assertEquals(setOf(SpanPhase.EXIT), fixture.policy.phases.toSet())
    }

    @Test
    fun `an AI capture among the end actions of a span answers too`() = runTest {
        val action = captureOnlyAction()
        val automation = endingWith(action)
        val context = endContext(automation)
        val fixture = fixture(action = action, automation = automation, context = context)
        assertEquals("risposta", fixture.lane.submitAndAwait(context, action, emptyList()).text)
        assertEquals(setOf(SpanPhase.EXIT), fixture.policy.phases.toSet())
    }

    @Test
    fun `an end action is never taken for a start action at the same place`() = runTest {
        val action = notificationAction()
        val automation = endingWith(action)
        val fixture = fixture(action = action, automation = automation, context = endContext(automation).copy(phase = SpanPhase.START))
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()
        assertEquals("action_changed", fixture.journal.completions.single().errorCode)
        assertEquals(0, fixture.brain.calls)
    }

    @Test
    fun `local notification deliver fails when the notifier throws`() = runTest {
        val action = notificationAction()
        val fixture = fixture(
            action = action,
            automation = approvedAutomation(action),
            notifier = RecordingNotifier(onShow = { error("notification_permission_unavailable") }),
        )
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(0, fixture.gateway.calls)
        assertTrue(fixture.notifier.calls.isEmpty())
        fixture.journal.completions.single().also { completion ->
            assertEquals(ActionJournalOutcome.FAILED, completion.outcome)
            assertEquals("notify_failed", completion.errorCode)
        }
    }

    @Test
    fun `local notification deliver rejects a whatsapp reply tool before contacting brain`() = runTest {
        // isNotificationToolset vieta whatsapp_reply: il contratto è invalido e la lane non chiama il
        // brain né posta nulla (specchia validateInvokeLlmNotificationDeliver).
        val action = notificationAction(allowedTools = listOf("whatsapp_reply"))
        val fixture = fixture(action = action, automation = approvedAutomation(action))
        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(0, fixture.brain.calls)
        assertEquals(0, fixture.gateway.calls)
        assertTrue(fixture.notifier.calls.isEmpty())
        assertEquals("action_contract_invalid", fixture.journal.completions.single().errorCode)
    }

    // --- P4-D2 slice 2: canale RISOLTO (capture sincrona via submitAndAwait) -------------------

    /**
     * INJECTION + revalidazione felice: un valore runtime TAINTED che entra nel goal generativo finisce
     * SOLO nel canale runtimeData (mai nel goal, che porta il solo marker opaco). Che la capture
     * RIESCA prova anche che l'azione interpolata (coi marker) NON fa scattare un falso action_changed:
     * la revalidazione confronta il TEMPLATE approvato, non l'azione risolta.
     */
    @Test
    fun `resolved capture routes the tainted value only through runtimeData and captures`() = runTest {
        val cap = resolvedCapture()
        val fixture = fixture(
            action = cap.template,
            automation = cap.automation,
            context = cap.context,
            act = { ActResult("testo catturato", null) },
        )

        val result = fixture.lane.submitAndAwait(cap.context, cap.interpolated, cap.runtimeData)

        assertEquals("testo catturato", result.text)
        assertEquals(1, fixture.brain.resolvedCalls)
        assertEquals(0, fixture.brain.calls, "la capture NON deve passare da act/actV2")
        assertFalse(
            fixture.brain.lastResolvedGoal!!.contains(SENTINEL),
            "il valore TAINTED non deve mai comparire nel goal (prompt di sistema)",
        )
        assertTrue(fixture.brain.lastResolvedGoal!!.contains("{{ARGUS_RUNTIME_DATA_1}}"))
        assertEquals(SENTINEL, fixture.brain.lastResolvedRuntimeData.single().value.text)
    }

    @Test
    fun `p4 synchronous notification delivery uses act v1 when runtime data is empty`() = runTest {
        val action = notificationAction()
        val automation = approvedAutomation(action)
        val event = TriggerEvent.ImmediateFired(
            automation.id,
            requireNotNull(automation.approvalFingerprint),
        )
        val fixture = fixture(
            action = action,
            automation = automation,
            context = context(automation, action, event = event),
        )

        val result = fixture.lane.submitAndAwait(fixture.context, action, emptyList())

        assertEquals("risposta", result.text)
        assertEquals(1, fixture.brain.calls)
        assertEquals(0, fixture.brain.resolvedCalls)
        assertEquals("Cambio EUR/USD", fixture.notifier.calls.single().title)
        assertEquals("risposta", fixture.notifier.calls.single().text)
    }

    @Test
    fun `explicit capture only returns text without touching a delivery sink`() = runTest {
        val action = captureOnlyAction()
        val automation = approvedAutomation(
            action,
            Trigger.Time(cron = "0 8 * * *", tz = "Europe/Rome"),
        )
        val event = TriggerEvent.TimeFired(
            automationId = automation.id,
            approvalFingerprint = requireNotNull(automation.approvalFingerprint),
        )
        val fixture = fixture(
            action = action,
            automation = automation,
            context = context(automation, action, event = event),
        )

        val result = fixture.lane.submitAndAwait(fixture.context, action, emptyList())

        assertEquals("risposta", result.text)
        assertEquals(1, fixture.brain.calls)
        assertEquals(0, fixture.gateway.calls)
        assertTrue(fixture.notifier.calls.isEmpty())
    }

    // --- 0.8 invoke_llm.output: risposta vincolata, ricontrollata, un solo nuovo tentativo ----------

    private suspend fun kotlinx.coroutines.test.TestScope.constrained(
        spec: dev.argus.engine.model.OutputSpec,
        answers: List<String>,
    ): Pair<ActResult, FakeBrain> {
        val action = captureOnlyAction().copy(output = spec)
        val automation = approvedAutomation(action, Trigger.Time(cron = "0 8 * * *", tz = "Europe/Rome"))
        val event = TriggerEvent.TimeFired(automation.id, requireNotNull(automation.approvalFingerprint))
        val queue = ArrayDeque(answers)
        val fixture = fixture(
            action = action,
            automation = automation,
            context = context(automation, action, event = event),
            act = { ActResult(queue.removeFirst(), null) },
        )
        return fixture.lane.submitAndAwait(fixture.context, action, emptyList()) to fixture.brain
    }

    @Test
    fun `a constrained answer is normalised and the shape instruction reaches the model`() = runTest {
        val (result, brain) = constrained(
            dev.argus.engine.model.OutputSpec(dev.argus.engine.model.OutputKind.BOOLEAN),
            listOf(" yes\n"),
        )

        assertEquals("true", result.text)
        assertEquals(1, brain.calls)
        assertTrue(brain.lastGoal.orEmpty().endsWith("Answer with exactly yes or no and nothing else."))
    }

    @Test
    fun `free text gets one retry, then a closed failure`() = runTest {
        val spec = dev.argus.engine.model.OutputSpec(dev.argus.engine.model.OutputKind.NUMBER, min = 1, max = 5)
        val (retried, retriedBrain) = constrained(spec, listOf("about four", "4"))
        assertEquals("4", retried.text)
        assertEquals(2, retriedBrain.calls)

        val (failed, failedBrain) = constrained(spec, listOf("about four", "9"))
        assertEquals(null, failed.text)
        assertEquals(dev.argus.engine.model.LlmOutputPolicy.OUTPUT_INVALID, failed.metaError)
        assertEquals(2, failedBrain.calls)
    }

    /** Il binding runtime non espone mai il valore RAW in toString (nessun leak nei log/journal). */
    @Test
    fun `resolved runtime binding redacts the value in toString`() = runTest {
        val cap = resolvedCapture()
        assertFalse(cap.runtimeData.single().toString().contains(SENTINEL))
    }

    /** Budget: un budget_exceeded da actResolved sopprime la capture (nessun testo, nessun falso ok). */
    @Test
    fun `resolved capture is suppressed by a budget block`() = runTest {
        val cap = resolvedCapture()
        val fixture = fixture(
            action = cap.template,
            automation = cap.automation,
            context = cap.context,
            act = { ActResult(null, "budget_exceeded") },
        )

        val result = fixture.lane.submitAndAwait(cap.context, cap.interpolated, cap.runtimeData)

        assertEquals(null, result.text)
        assertEquals("budget_exceeded", result.metaError)
    }

    /** Revalidazione: un edit non ri-approvato DURANTE la latenza LLM sopprime la capture. */
    @Test
    fun `resolved capture rejects a rule edited while the model runs`() = runTest {
        val cap = resolvedCapture()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fixture = fixture(
            action = cap.template,
            automation = cap.automation,
            context = cap.context,
            act = {
                started.complete(Unit)
                release.await()
                ActResult("testo catturato", null)
            },
        )

        val awaited = async { fixture.lane.submitAndAwait(cap.context, cap.interpolated, cap.runtimeData) }
        runCurrent()
        assertTrue(started.isCompleted)
        // Edit non ri-approvato (nome cambiato): fingerprint memorizzato invariato ma != of(current).
        fixture.store.current = cap.automation.copy(name = "Rinominata")
        release.complete(Unit)
        val result = awaited.await()

        assertEquals(null, result.text)
        assertEquals("approval_changed", result.metaError)
    }

    /** Cancellazione (delete): la regola sparisce mentre il modello gira → nessun falso successo. */
    @Test
    fun `resolved capture is suppressed when the rule is deleted mid-flight`() = runTest {
        val cap = resolvedCapture()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fixture = fixture(
            action = cap.template,
            automation = cap.automation,
            context = cap.context,
            act = {
                started.complete(Unit)
                release.await()
                ActResult("testo catturato", null)
            },
        )

        val awaited = async { fixture.lane.submitAndAwait(cap.context, cap.interpolated, cap.runtimeData) }
        runCurrent()
        assertTrue(started.isCompleted)
        fixture.store.current = null
        release.complete(Unit)
        val result = awaited.await()

        assertEquals(null, result.text)
        assertEquals("rule_missing", result.metaError)
    }

    /** Cancellazione del CHIAMANTE mentre la lane attende il modello: nessun valore osservato. */
    @Test
    fun `cancelling the caller yields no captured value`() = runTest {
        val cap = resolvedCapture()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fixture = fixture(
            action = cap.template,
            automation = cap.automation,
            context = cap.context,
            act = {
                started.complete(Unit)
                release.await()
                ActResult("non deve trapelare", null)
            },
        )

        val awaited = async { fixture.lane.submitAndAwait(cap.context, cap.interpolated, cap.runtimeData) }
        runCurrent()
        assertTrue(started.isCompleted)
        awaited.cancel()
        release.complete(Unit)
        runCurrent()

        assertTrue(awaited.isCancelled)
    }

    // --- B18/B19: un'elaborazione AI non viene congelata a metà ----------------------------------

    @Test
    fun `an elaboration holds the wakelock and the foreground lease around the model call`() = runTest {
        val events = mutableListOf<String>()
        val fixture = fixture(
            sentinel = recordingSentinel(events),
            wakeLock = recordingWakeLock(events),
            act = {
                events += "brain"
                ActResult("risposta", null)
            },
        )

        assertTrue(fixture.lane.trySubmit(fixture.context, fixture.action))
        fixture.journal.ready()
        runCurrent()

        assertEquals(listOf("wake", "lease", "brain", "unlease", "unwake"), events)
        assertEquals(1, fixture.gateway.calls)
    }

    @Test
    fun `the lease and the wakelock are released when the model call fails`() = runTest {
        val events = mutableListOf<String>()
        val fixture = fixture(
            sentinel = recordingSentinel(events),
            wakeLock = recordingWakeLock(events),
            act = {
                events += "brain"
                error("forced model failure")
            },
        )

        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(listOf("wake", "lease", "brain", "unlease", "unwake"), events)
        assertEquals(ActionJournalOutcome.FAILED, fixture.journal.completions.single().outcome)
    }

    @Test
    fun `the lease and the wakelock are released when the lane is cancelled mid call`() = runTest {
        val events = mutableListOf<String>()
        val fixture = fixture(
            sentinel = recordingSentinel(events),
            wakeLock = recordingWakeLock(events),
            act = {
                events += "brain"
                awaitCancellation()
            },
        )

        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()
        assertEquals(listOf("wake", "lease", "brain"), events)

        backgroundScope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        runCurrent()

        assertEquals(listOf("wake", "lease", "brain", "unlease", "unwake"), events)
    }

    @Test
    fun `a denied lease does not stop the elaboration`() = runTest {
        val events = mutableListOf<String>()
        val fixture = fixture(
            sentinel = recordingSentinel(events, startResult = false),
            wakeLock = recordingWakeLock(events),
            act = {
                events += "brain"
                ActResult("risposta", null)
            },
        )

        fixture.lane.trySubmit(fixture.context, fixture.action)
        fixture.journal.ready()
        runCurrent()

        assertEquals(listOf("wake", "lease", "brain", "unwake"), events)
        assertEquals(1, fixture.gateway.calls)
        assertEquals(ActionJournalOutcome.SUCCEEDED, fixture.journal.completions.single().outcome)
    }

    private fun recordingSentinel(
        events: MutableList<String>,
        startResult: Boolean = true,
    ): SharedForegroundSentinel = SharedForegroundSentinel(
        object : ConnectivitySentinelBackend {
            override suspend fun start(): Boolean {
                events += "lease"
                return startResult
            }

            override suspend fun stop(): Boolean {
                events += "unlease"
                return true
            }
        },
    )

    private fun recordingWakeLock(events: MutableList<String>): ExecutionWakeLock = ExecutionWakeLock(
        object : PowerLock {
            override fun acquire(timeoutMillis: Long) {
                events += "wake"
            }

            override fun release() {
                events += "unwake"
            }
        },
    )

    private fun kotlinx.coroutines.test.TestScope.fixture(
        action: Action.InvokeLlm = action(),
        automation: Automation = approvedAutomation(action),
        capacity: Int = 8,
        delivery: NotificationReplyDelivery = NotificationReplyDelivery.Sent,
        deferred: DeferredReplySink = DeferredReplySink { _, _ -> false },
        notifier: RecordingNotifier = RecordingNotifier(),
        context: FireContext = context(automation, action),
        act: suspend () -> ActResult = { ActResult("risposta", null) },
        oneShotConsumptions: OneShotConsumptionRegistry = NoopOneShotConsumptionRegistry,
        bursts: ReplyBurstSource? = null,
        sentinel: SharedForegroundSentinel? = null,
        wakeLock: ExecutionWakeLock = ExecutionWakeLock.NONE,
    ): Fixture {
        val store = MutableAutomationStore(automation)
        val journal = FakeSubmittedJournal()
        val brain = FakeBrain(act)
        val gateway = FakeReplyGateway(delivery)
        val policy = MutableFirePolicy()
        val lane = AndroidGenerativeLane(
            scope = backgroundScope,
            journal = journal,
            automations = store,
            firePolicy = policy,
            brain = brain,
            replies = gateway,
            deferredReplies = deferred,
            notifier = notifier,
            oneShotConsumptions = oneShotConsumptions,
            capacity = capacity,
            submissionHandshakeTimeoutMillis = 5_000,
            nowMillis = { 2_000L },
            replyBursts = bursts,
            wakeLock = wakeLock,
            sentinel = sentinel,
        )
        return Fixture(lane, action, context, store, journal, brain, gateway, policy, notifier)
    }

    private fun autoConsumedRegistry(eventId: TriggerEventId): OneShotConsumptionRegistry =
        ProcessOneShotConsumptionRegistry().also { registry ->
            registry.begin(eventId).complete(consumed = true)
        }

    private data class Fixture(
        val lane: AndroidGenerativeLane,
        val action: Action.InvokeLlm,
        val context: FireContext,
        val store: MutableAutomationStore,
        val journal: FakeSubmittedJournal,
        val brain: FakeBrain,
        val gateway: FakeReplyGateway,
        val policy: MutableFirePolicy,
        val notifier: RecordingNotifier,
    )

    private class FakeSubmittedJournal : SubmittedActionJournal {
        val state = MutableStateFlow<SubmittedActionState?>(
            SubmittedActionState(ExecutionStatus.RUNNING, null),
        )
        private val others = mutableMapOf<String, MutableStateFlow<SubmittedActionState?>>()
        val completions = mutableListOf<SubmittedActionCompletion>()

        /** Lo stato dell'esecuzione: "execution-1" è `state`, le altre nascono RUNNING. */
        private fun stateOf(executionId: String): MutableStateFlow<SubmittedActionState?> =
            if (executionId == "execution-1") {
                state
            } else {
                others.getOrPut(executionId) {
                    MutableStateFlow(SubmittedActionState(ExecutionStatus.RUNNING, null))
                }
            }

        fun ready(executionId: String = "execution-1") {
            stateOf(executionId).value = SubmittedActionState(
                ExecutionStatus.SUBMITTED,
                ActionJournalOutcome.SUBMITTED,
            )
        }

        override fun observeSubmission(
            executionId: ExecutionId,
            actionIndex: Int,
        ): Flow<SubmittedActionState?> = stateOf(executionId.value)

        override suspend fun resolveSubmitted(completion: SubmittedActionCompletion): Boolean {
            val state = stateOf(completion.executionId.value)
            if (state.value?.ready != true) return false
            completions += completion
            val status = when (completion.outcome) {
                ActionJournalOutcome.SUCCEEDED -> ExecutionStatus.SUCCEEDED
                ActionJournalOutcome.FAILED -> ExecutionStatus.FAILED
                ActionJournalOutcome.DEFERRED -> ExecutionStatus.DEFERRED
                ActionJournalOutcome.SUBMITTED -> error("completion ancora submitted")
            }
            state.value = SubmittedActionState(status, completion.outcome)
            return true
        }
    }

    private class FakeBrain(
        private val actResult: suspend () -> ActResult,
    ) : Brain {
        var calls = 0
        var lastContext: FireContext? = null
        var lastGoal: String? = null
        var lastV2: Action.InvokeLlmV2? = null
        var resolvedCalls = 0
        var lastResolvedGoal: String? = null
        var lastResolvedRuntimeData: List<RuntimeDataBinding> = emptyList()

        override suspend fun compile(
            nl: String,
            manifest: CapabilityManifest,
            state: DeviceState,
        ): CompileResult = error("non usato")

        override suspend fun act(
            context: FireContext,
            goal: String,
            contextSources: List<String>,
            allowedTools: List<String>,
        ): ActResult {
            calls++
            lastContext = context
            lastGoal = goal
            return actResult()
        }

        override suspend fun actV2(
            context: FireContext,
            action: Action.InvokeLlmV2,
        ): ActResult {
            calls++
            lastContext = context
            lastV2 = action
            return actResult()
        }

        override suspend fun actResolved(
            context: FireContext,
            goal: String,
            contextSources: List<String>,
            allowedTools: List<String>,
            runtimeData: List<RuntimeDataBinding>,
        ): ActResult {
            resolvedCalls++
            lastResolvedGoal = goal
            lastResolvedRuntimeData = runtimeData
            return actResult()
        }
    }

    private class FakeReplyGateway(
        private val delivery: NotificationReplyDelivery,
    ) : NotificationReplyGateway {
        var calls = 0
        val requests = mutableListOf<dev.argus.automation.notification.NotificationReplyRequest>()

        override fun send(
            request: dev.argus.automation.notification.NotificationReplyRequest,
        ): NotificationReplyDelivery {
            calls++
            requests += request
            return delivery
        }
    }

    /**
     * Sorgente di raffica finta: il test pubblica i messaggi nei momenti voluti del tempo virtuale.
     * Come il registry reale tiene solo gli ultimi [capacity] messaggi e, se il primo evento ne è
     * uscito, restituisce tutti quelli rimasti.
     */
    private class FakeBurstSource(private val capacity: Int = 8) : ReplyBurstSource {
        private val messages = mutableListOf<BurstMessage>()
        private val version = MutableStateFlow(0)

        fun post(eventId: String, text: String) {
            messages += BurstMessage(TriggerEventId(eventId), text)
            while (messages.size > capacity) messages.removeAt(0)
            version.value += 1
        }

        override fun burst(
            notificationKey: String,
            conversationId: String,
            firstEventId: TriggerEventId,
        ): ReplyBurst? {
            if (messages.isEmpty()) return null
            val start = messages.indexOfFirst { it.eventId == firstEventId }.coerceAtLeast(0)
            return ReplyBurst(messages.subList(start, messages.size).toList())
        }

        override suspend fun awaitNewMessage(
            notificationKey: String,
            conversationId: String,
            seenEventId: TriggerEventId,
        ): TriggerEventId = version.map { messages.lastOrNull()?.eventId }
            .first { it != null && it != seenEventId }!!
    }

    private class MutableFirePolicy : FirePolicy {
        var decision: FirePolicyDecision = FirePolicyDecision.Allow
        val phases = mutableListOf<SpanPhase>()
        override suspend fun evaluate(automation: Automation, event: TriggerEvent) = decision
        override suspend fun evaluate(automation: Automation, event: TriggerEvent, phase: SpanPhase): FirePolicyDecision {
            phases += phase
            return decision
        }
    }

    /** Notifier fake che registra ogni show; se `onShow` è impostato, lo lancia PRIMA di registrare
     *  (simula un permesso notifiche revocato → IllegalStateException del notifier reale). */
    private class RecordingNotifier(
        private val onShow: (() -> Unit)? = null,
    ) : AutomationNotifier {
        data class Shown(val title: String, val text: String, val context: FireContext)

        val calls = mutableListOf<Shown>()

        override suspend fun show(title: String, text: String, context: FireContext) {
            onShow?.invoke()
            calls += Shown(title, text, context)
        }
    }

    private class MutableAutomationStore(var current: Automation?) : AutomationStore {
        override suspend fun get(id: AutomationId): Automation? = current?.takeIf { it.id == id }
        override suspend fun all(): List<Automation> = listOfNotNull(current)
        override fun observeAll(): Flow<List<Automation>> = flowOf(listOfNotNull(current))
        override suspend fun armed(): List<Automation> = listOfNotNull(current).filter {
            it.status == AutomationStatus.ARMED && it.enabled
        }

        override suspend fun delete(id: AutomationId) { current = null }
        override suspend fun disable(id: AutomationId) {
            current = current?.copy(status = AutomationStatus.DISABLED, enabled = false)
        }

        override suspend fun disableIfApproved(
            id: AutomationId,
            fingerprint: dev.argus.engine.model.ApprovalFingerprint,
        ): Boolean = false

        override suspend fun enableIfApproved(
            id: AutomationId,
            fingerprint: dev.argus.engine.model.ApprovalFingerprint,
        ): Boolean = false

        override suspend fun markNeedsReview(id: AutomationId) = Unit
        override suspend fun markNeedsReviewIfApproved(
            id: AutomationId,
            fingerprint: dev.argus.engine.model.ApprovalFingerprint,
        ): Boolean = false

        override suspend fun claimFire(request: FireClaimRequest): FireClaimResult =
            error("non usato")

        override suspend fun recordFired(id: AutomationId, atMillis: Long) = Unit
        override suspend fun lastFiredAt(id: AutomationId): Long? = null
    }

    private data class ResolvedCapture(
        val template: Action.InvokeLlm,
        val interpolated: Action.InvokeLlm,
        val runtimeData: List<RuntimeDataBinding>,
        val automation: Automation,
        val context: FireContext,
    )

    private companion object {
        const val CONVERSATION_ID = "shortcut:com.whatsapp:hash"
        const val SENTINEL = "INJECT_SENTINEL_XYZ"

        /**
         * Costruisce, tramite il VERO [TaintAwareInterpolator], una foglia generativa CAPTURE con un
         * dato TAINTED nel goal: il template porta `\${secret}`, l'azione interpolata il solo marker
         * `{{ARGUS_RUNTIME_DATA_1}}` e il binding il valore RAW [SENTINEL]. È il contratto che l'executor
         * passa a `submitAndAwait` in P4-D2. Mai fabbricare un binding a mano (ctor internal).
         */
        fun resolvedCapture(): ResolvedCapture {
            val template = Action.InvokeLlm(
                goal = "Rispondi usando \${secret}",
                contextSources = listOf("notification"),
                allowedTools = listOf("whatsapp_reply"),
                replyTargetSender = true,
                timeoutMs = 60_000,
                captureAs = "reply",
            )
            val scope = VarScope(
                mapOf(
                    "secret" to VarValue(
                        text = SENTINEL,
                        type = VarType.TEXT,
                        integrity = IntegrityLabel.TAINTED,
                        confidentiality = ConfidentialityLabel.PRIVATE,
                        provenance = setOf(ValueProvenance.NOTIFICATION),
                    ),
                ),
            )
            val resolution = TaintAwareInterpolator().resolve(template, scope)
            check(resolution is ActionResolution.Resolved) { "atteso Resolved, ottenuto $resolution" }
            val interpolated = resolution.value.action as Action.InvokeLlm
            val automation = approvedAutomation(template)
            return ResolvedCapture(
                template = template,
                interpolated = interpolated,
                runtimeData = resolution.value.runtimeData,
                automation = automation,
                context = context(automation, template),
            )
        }

        fun action() = Action.InvokeLlm(
            goal = "rispondi",
            contextSources = listOf("notification"),
            allowedTools = listOf("whatsapp_reply"),
            replyTargetSender = true,
            timeoutMs = 60_000,
        )

        fun notificationAction(
            allowedTools: List<String> = emptyList(),
            contextSources: List<String> = emptyList(),
            notificationTitle: String? = "Cambio EUR/USD",
        ) = Action.InvokeLlm(
            goal = "genera il cambio euro verso usd",
            contextSources = contextSources,
            allowedTools = allowedTools,
            replyTargetSender = false,
            timeoutMs = 60_000,
            deliver = GenerativeDeliverMode.LOCAL_NOTIFICATION,
            notificationTitle = notificationTitle,
        )

        fun captureOnlyAction() = Action.InvokeLlm(
            goal = "summarize",
            contextSources = emptyList(),
            allowedTools = emptyList(),
            replyTargetSender = false,
            timeoutMs = 60_000,
            deliver = GenerativeDeliverMode.CAPTURE_ONLY,
            captureAs = "summary",
        )

        fun approvedAutomation(
            action: Action,
            trigger: Trigger = Trigger.Notification(
                pkg = "com.whatsapp",
                conversationId = CONVERSATION_ID,
                isGroup = false,
            ),
        ): Automation {
            val unsigned = Automation(
                id = AutomationId("automation-1"),
                name = "Reply",
                createdBy = CreatedBy.USER,
                status = AutomationStatus.ARMED,
                trigger = trigger,
                actions = listOf(action),
                enabled = true,
                cooldownMs = 60_000,
            )
            return unsigned.copy(approvalFingerprint = ApprovalFingerprints.of(unsigned))
        }

        /** Una regola-intervallo che all'inizio mette «Non disturbare» e alla fine esegue [action]. */
        fun endingWith(action: Action): Automation {
            val unsigned = approvedAutomation(
                Action.SetDnd(DndMode.PRIORITY),
                trigger = Trigger.Connectivity(ConnMedium.WIFI, ConnState.CONNECTED),
            ).copy(
                approvalFingerprint = null,
                exit = ExitSpec(Trigger.Connectivity(ConnMedium.WIFI, ConnState.DISCONNECTED), actions = listOf(action)),
            )
            return unsigned.copy(approvalFingerprint = ApprovalFingerprints.of(unsigned))
        }

        fun endContext(automation: Automation): FireContext = context(
            automation,
            requireNotNull(automation.exit).actions.single(),
            event = TriggerEvent.ConnectivityChanged(ConnMedium.WIFI, ConnState.DISCONNECTED, null),
        ).copy(phase = SpanPhase.EXIT)

        fun context(
            automation: Automation,
            action: Action,
            state: DeviceState = DeviceState(),
            event: TriggerEvent = TriggerEvent.NotificationPosted(
                pkg = "com.whatsapp",
                conversationId = CONVERSATION_ID,
                sender = "Contatto",
                text = "messaggio",
                isGroup = false,
                notificationKey = "sbn:1",
            ),
        ): FireContext = FireContext(
            event = event,
            state = state,
            automationId = automation.id,
            approvalFingerprint = requireNotNull(automation.approvalFingerprint),
            eventId = TriggerEventId("notification:event-1"),
            executionId = ExecutionId("execution-1"),
            actionIndex = automation.actions.indexOf(action).coerceAtLeast(0),
        )
    }
}
