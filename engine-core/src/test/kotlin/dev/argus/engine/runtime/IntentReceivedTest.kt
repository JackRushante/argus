package dev.argus.engine.runtime

import dev.argus.engine.device.DeviceEventParser
import dev.argus.engine.dryrun.DryRunEvents
import dev.argus.engine.dryrun.DryRunField
import dev.argus.engine.dryrun.DryRunSample
import dev.argus.engine.model.Action
import dev.argus.engine.model.ApprovalFingerprints
import dev.argus.engine.model.Automation
import dev.argus.engine.model.AutomationDraft
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.AutomationStatus
import dev.argus.engine.model.CapabilityIds
import dev.argus.engine.model.CapabilityRequirements
import dev.argus.engine.model.Condition
import dev.argus.engine.model.ConfidentialityLabel
import dev.argus.engine.model.CreatedBy
import dev.argus.engine.model.ExitSpec
import dev.argus.engine.model.FeatureGate
import dev.argus.engine.model.FeatureGates
import dev.argus.engine.model.IntegrityLabel
import dev.argus.engine.model.IntentTriggerPolicy
import dev.argus.engine.model.Trigger
import dev.argus.engine.model.TriggerField
import dev.argus.engine.model.UiStep
import dev.argus.engine.model.ValueProvenance
import dev.argus.engine.model.VarBinding
import dev.argus.engine.model.integrity
import dev.argus.engine.model.provenance
import dev.argus.engine.safety.DraftValidator
import dev.argus.engine.safety.Severity
import dev.argus.engine.safety.StaticShellSafety
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `intent_received` (issue #45): un'altra app (per esempio Gadgetbridge per un orologio Bangle.js) invia un
 * broadcast e la regola scatta. Validatore, matcher, codec, sicurezza della shell, prova a secco e lettura
 * dell'extra.
 */
class IntentReceivedTest {
    private val validator = DraftValidator(setOf("whatsapp_reply"))
    private val action = "com.example.watch.PING"

    private fun draft(trigger: Trigger, actions: List<Action> = listOf(Action.Vibrate(100)), vars: List<VarBinding> = emptyList()) =
        AutomationDraft(name = "intent", trigger = trigger, actions = actions, vars = vars)

    private fun errors(d: AutomationDraft): List<String> =
        validator.validate(d, emptySet()).filter { it.severity == Severity.ERROR }.map { it.code }

    private fun errors(trigger: Trigger) = errors(draft(trigger))

    // --- gate, wire e capability ---------------------------------------------------------------------

    @Test
    fun `the gate is on and the wire name is intent_received`() {
        assertTrue(FeatureGate.TRIGGER_INTENT_RECEIVED.enabled)
        assertEquals("intent_received", FeatureGate.TRIGGER_INTENT_RECEIVED.wireName)
        assertEquals(FeatureGate.TRIGGER_INTENT_RECEIVED, FeatureGates.of(Trigger.IntentReceived(action)))
        assertEquals(emptyList(), FeatureGates.disabledIn(draft(Trigger.IntentReceived(action))))
        val json = Json { encodeDefaults = true; classDiscriminator = "type" }
        val encoded = json.encodeToString(Trigger.serializer(), Trigger.IntentReceived(action, "msg", "ok"))
        assertTrue("\"type\":\"intent_received\"" in encoded, encoded)
        assertEquals(Trigger.IntentReceived(action, "msg", "ok"), json.decodeFromString(Trigger.serializer(), encoded))
    }

    @Test
    fun `every field of the trigger is part of the approved fingerprint`() {
        fun fp(trigger: Trigger) = ApprovalFingerprints.of(signed(trigger, Action.Vibrate(1)))
        val base = fp(Trigger.IntentReceived(action, "msg", "ok"))
        assertEquals(base, fp(Trigger.IntentReceived(action, "msg", "ok")))
        assertNotEquals(base, fp(Trigger.IntentReceived("$action.2", "msg", "ok")))
        assertNotEquals(base, fp(Trigger.IntentReceived(action, "other", "ok")))
        assertNotEquals(base, fp(Trigger.IntentReceived(action, "msg", "no")))
        assertNotEquals(base, fp(Trigger.IntentReceived(action, "msg")))
    }

    @Test
    fun `the rule needs only the intent capability`() {
        assertEquals(
            setOf(CapabilityIds.TRIGGER_INTENT_RECEIVED),
            CapabilityRequirements.derive(Trigger.IntentReceived(action), emptyList()),
        )
    }

    // --- validatore --------------------------------------------------------------------------------

    @Test
    fun `good actions pass`() {
        listOf(
            "com.example.watch.PING",
            "a.b",
            "gadgetbridge.bangle_js.button",
            "Org.Example_1.X9",
            "x.".repeat(99) + "y",
        ).forEach { assertEquals(emptyList(), errors(Trigger.IntentReceived(it)), it) }
        assertEquals(200, ("a." + "b".repeat(198)).length)
        assertEquals(emptyList(), errors(Trigger.IntentReceived("a." + "b".repeat(198))))
    }

    @Test
    fun `malformed actions are refused`() {
        listOf(
            "",
            " ",
            "nodots",
            "com.example.ping now",
            "com.example.ping-now",
            "com.example.ping/x",
            "com.example.pingè",
            "com.example.\n",
            "a." + "b".repeat(199),
        ).forEach { assertEquals(listOf("intent_action_invalid"), errors(Trigger.IntentReceived(it)), "'$it'") }
    }

    @Test
    fun `system actions are refused`() {
        listOf(
            "android.intent.action.BOOT_COMPLETED",
            "android.provider.Telephony.SMS_RECEIVED",
            "com.android.vending.INSTALL",
            "ANDROID.intent.action.X",
            "Com.Android.settings.FOO",
        ).forEach { assertEquals(listOf("intent_action_system"), errors(Trigger.IntentReceived(it)), it) }
        // Solo il prefisso: un'app che si chiama androidx o com.androidish non è di sistema.
        assertEquals(emptyList(), errors(Trigger.IntentReceived("androidx.watch.PING")))
        assertEquals(emptyList(), errors(Trigger.IntentReceived("com.androidish.PING")))
    }

    @Test
    fun `the extra key follows the same charset with 1 to 100 characters`() {
        assertEquals(emptyList(), errors(Trigger.IntentReceived(action, "msg")))
        assertEquals(emptyList(), errors(Trigger.IntentReceived(action, "my.key_2")))
        assertEquals(emptyList(), errors(Trigger.IntentReceived(action, "k".repeat(100))))
        listOf("", "a b", "k".repeat(101), "k-1", "ké").forEach {
            assertEquals(listOf("intent_extra_key_invalid"), errors(Trigger.IntentReceived(action, it)), "'$it'")
        }
    }

    @Test
    fun `the text filter needs an extra key`() {
        assertEquals(emptyList(), errors(Trigger.IntentReceived(action, "msg", "ok")))
        assertEquals(listOf("intent_extra_match_invalid"), errors(Trigger.IntentReceived(action, null, "ok")))
        assertEquals(listOf("intent_extra_match_invalid"), errors(Trigger.IntentReceived(action, "msg", "  ")))
        assertEquals(listOf("intent_extra_match_invalid"), errors(Trigger.IntentReceived(action, "msg", "x".repeat(4_001))))
    }

    @Test
    fun `the payload text exists only with an extra key and is tainted external data`() {
        val text = VarBinding.TriggerPayload("v", TriggerField.TEXT, confidentiality = ConfidentialityLabel.PRIVATE)
        assertEquals(
            emptyList(),
            errors(draft(Trigger.IntentReceived(action, "msg"), listOf(Action.ShowNotification("Argus", "\${v}")), listOf(text))),
        )
        assertEquals(
            listOf("var_trigger_payload_unsupported"),
            errors(draft(Trigger.IntentReceived(action), listOf(Action.ShowNotification("Argus", "\${v}")), listOf(text))),
        )
        assertEquals(IntegrityLabel.TAINTED, text.integrity)
        assertEquals(setOf(ValueProvenance.INTENT), text.provenance(Trigger.IntentReceived(action, "msg")))
    }

    @Test
    fun `the number title and sender fields are not offered`() {
        listOf(TriggerField.NUMBER, TriggerField.TITLE, TriggerField.SENDER).forEach { field ->
            val binding = VarBinding.TriggerPayload("v", field, confidentiality = ConfidentialityLabel.PRIVATE)
            assertTrue(
                errors(draft(Trigger.IntentReceived(action, "msg"), listOf(Action.ShowNotification("Argus", "\${v}")), listOf(binding))).isNotEmpty(),
                "$field",
            )
        }
    }

    // --- matcher -----------------------------------------------------------------------------------

    @Test
    fun `the matcher compares the action exactly`() {
        val matcher = TriggerMatcher()
        assertTrue(matcher.matches(Trigger.IntentReceived(action), TriggerEvent.IntentReceived(action)))
        assertFalse(matcher.matches(Trigger.IntentReceived(action), TriggerEvent.IntentReceived(action.lowercase())))
        assertFalse(matcher.matches(Trigger.IntentReceived(action), TriggerEvent.IntentReceived("$action.2")))
        assertFalse(matcher.matches(Trigger.IntentReceived(action), TriggerEvent.UserModeChanged("casa", null)))
        assertFalse(matcher.matches(Trigger.UserModeChanged(), TriggerEvent.IntentReceived(action)))
    }

    @Test
    fun `the matcher pairs a rule only with the event read from its own extra`() {
        val matcher = TriggerMatcher()
        val onA = Trigger.IntentReceived(action, "a", "ok")
        assertTrue(matcher.matches(onA, TriggerEvent.IntentReceived(action, "ok", "a")))
        // Il testo di un altro extra non arriva a una regola che ne aspettava un altro.
        assertFalse(matcher.matches(onA, TriggerEvent.IntentReceived(action, "ok", "b")))
        assertFalse(matcher.matches(onA, TriggerEvent.IntentReceived(action, "ok", null)))
        // Una regola senza extra non riceve l'evento dell'extra di un'altra.
        assertTrue(matcher.matches(Trigger.IntentReceived(action), TriggerEvent.IntentReceived(action)))
        assertFalse(matcher.matches(Trigger.IntentReceived(action), TriggerEvent.IntentReceived(action, "ok", "a")))
    }

    @Test
    fun `the text filter is a case-insensitive contains and fails closed without text`() {
        val matcher = TriggerMatcher()
        val trigger = Trigger.IntentReceived(action, "msg", "Aiuto")
        assertTrue(matcher.matches(trigger, TriggerEvent.IntentReceived(action, "mi serve AIUTO ora", "msg")))
        assertTrue(matcher.matches(trigger, TriggerEvent.IntentReceived(action, "aiuto", "msg")))
        assertFalse(matcher.matches(trigger, TriggerEvent.IntentReceived(action, "tutto bene", "msg")))
        assertFalse(matcher.matches(trigger, TriggerEvent.IntentReceived(action, null, "msg")))
        // Senza filtro il testo non conta, assente o no.
        assertTrue(matcher.matches(Trigger.IntentReceived(action, "msg"), TriggerEvent.IntentReceived(action, null, "msg")))
        assertTrue(matcher.matches(Trigger.IntentReceived(action, "msg"), TriggerEvent.IntentReceived(action, "x", "msg")))
    }

    // --- evento e codec ----------------------------------------------------------------------------

    @Test
    fun `the event never prints its text`() {
        val printed = TriggerEvent.IntentReceived(action, "segretissimo").toString()
        assertFalse("segretissimo" in printed, printed)
        assertTrue(action in printed)
        assertEquals("IntentReceived(action=$action, extraKey=null, text=null)", TriggerEvent.IntentReceived(action).toString())
    }

    @Test
    fun `the envelope codec round trips with and without text and refuses a missing action`() {
        listOf(
            TriggerEvent.IntentReceived(action, "ciao", "msg"),
            TriggerEvent.IntentReceived(action, null, "msg"),
            TriggerEvent.IntentReceived(action),
        ).forEach { event ->
            val envelope = TriggerEnvelope(TriggerEventId("e"), event)
            assertEquals(envelope, TriggerEnvelopeCodec.decode(TriggerEnvelopeCodec.encode(envelope)))
        }
        assertNull(TriggerEnvelopeCodec.decode("""{"id":"e","event":{"type":"intent","text":"x"}}"""))
        assertNull(TriggerEnvelopeCodec.decode("""{"id":"e","event":{"type":"intent","action":5}}"""))
        assertEquals(
            TriggerEvent.IntentReceived(action),
            TriggerEnvelopeCodec.decode("""{"id":"e","event":{"type":"intent","action":"$action"}}""")?.event,
        )
    }

    @Test
    fun `the parser builds a stable envelope and refuses invalid or system actions`() {
        val parser = DeviceEventParser()
        val first = assertNotNull(parser.intentReceived(action, "msg", "ciao", 1_000))
        assertEquals(TriggerEvent.IntentReceived(action, "ciao", "msg"), first.event)
        assertEquals(first.id, parser.intentReceived(action, "msg", "ciao", 1_000)?.id)
        assertNotEquals(first.id, parser.intentReceived(action, "msg", "ciao", 1_001)?.id)
        assertNotEquals(first.id, parser.intentReceived(action, "msg", "altro", 1_000)?.id)
        assertNotEquals(first.id, parser.intentReceived(action, "msg", null, 1_000)?.id)
        assertNotEquals(first.id, parser.intentReceived(action, "other", "ciao", 1_000)?.id)
        assertNotEquals(first.id, parser.intentReceived(action, null, null, 1_000)?.id)
        assertFalse("ciao" in first.id.value)
        assertNull(parser.intentReceived("android.intent.action.X", null, null, 1))
        assertNull(parser.intentReceived("nodots", null, null, 1))
        assertNull(parser.intentReceived("", null, null, 1))
        assertNull(parser.intentReceived(action, "bad key", null, 1))
    }

    // --- sicurezza della shell ---------------------------------------------------------------------

    @Test
    fun `the trigger and its event are never shell-trusted`() {
        listOf(Trigger.IntentReceived(action), Trigger.IntentReceived(action, "msg", "ok")).forEach { trigger ->
            assertFalse(StaticShellSafety.allows(trigger, setOf("chat-1")), "$trigger")
            assertFalse(StaticShellSafety.allows(trigger, TriggerEvent.IntentReceived(action, "ok"), setOf("chat-1")))
        }
        assertFalse(StaticShellSafety.allows(TriggerEvent.IntentReceived(action), setOf("chat-1")))
    }

    private val shell = Action.RunShell("echo ciao")
    private val macro = Action.UiSteps("com.example.shop", listOf(UiStep.Click(text = "OK")))

    @Test
    fun `the validator refuses shell and macros under an intent, also nested and in the exit`() {
        assertTrue("shell_external_trigger" in errors(draft(Trigger.IntentReceived(action), listOf(shell))))
        assertTrue("ui_steps_external_trigger" in errors(draft(Trigger.IntentReceived(action), listOf(macro))))
        val nested = Action.If(Condition.BooleanLiteral(true), then = listOf(shell))
        assertTrue("shell_external_trigger" in errors(draft(Trigger.IntentReceived(action), listOf(nested))))
        val withExit = AutomationDraft(
            name = "span",
            trigger = Trigger.Time(cron = "0 8 * * *", tz = "UTC"),
            actions = listOf(Action.Vibrate(1)),
            exit = ExitSpec(Trigger.IntentReceived(action), actions = listOf(shell)),
        )
        assertTrue("shell_external_trigger" in errors(withExit), "${errors(withExit)}")
    }

    private fun signed(trigger: Trigger, vararg actions: Action): Automation {
        val value = Automation(
            id = AutomationId("i1"),
            name = "intent",
            createdBy = CreatedBy.LLM,
            status = AutomationStatus.ARMED,
            trigger = trigger,
            actions = actions.toList(),
        )
        return value.copy(approvalFingerprint = ApprovalFingerprints.of(value))
    }

    @Test
    fun `a stored rule tampered into shell or macro is blocked at fire time and sent to review`() = runTest {
        val policy = RevalidatingFirePolicy(
            FirePolicySnapshotProvider {
                FirePolicySnapshot(
                    setOf("whatsapp_reply", "state.read"),
                    setOf(CapabilityIds.TRIGGER_INTENT_RECEIVED, ActionCapabilities.RUN_SHELL, ActionCapabilities.UI_STEPS),
                    emptySet(),
                )
            },
        )
        listOf(shell to "shell_external_trigger", macro to "ui_steps_external_trigger").forEach { (tampered, code) ->
            val block = assertIs<FirePolicyDecision.Block>(
                policy.evaluate(signed(Trigger.IntentReceived(action), tampered), TriggerEvent.IntentReceived(action)),
            )
            assertEquals(code, block.code)
            assertTrue(block.needsReview)
        }
    }

    // --- prova a secco -----------------------------------------------------------------------------

    private fun armed(trigger: Trigger) = signed(trigger, Action.Vibrate(1))

    @Test
    fun `the dry run asks for the text only when the rule reads an extra`() {
        assertEquals(emptyList(), DryRunEvents.fields(Trigger.IntentReceived(action)))
        assertEquals(listOf(DryRunField.TEXT), DryRunEvents.fields(Trigger.IntentReceived(action, "msg")))
        assertEquals("ok", DryRunEvents.defaults(Trigger.IntentReceived(action, "msg", "ok")).text)
    }

    @Test
    fun `the dry run event carries the action and the sample text and matches`() {
        listOf(
            Trigger.IntentReceived(action),
            Trigger.IntentReceived(action, "msg"),
            Trigger.IntentReceived(action, "msg", "ok"),
        ).forEach { trigger ->
            val event = DryRunEvents.event(armed(trigger), trigger, SpanPhase.START, DryRunEvents.defaults(trigger))
            assertEquals(action, assertIs<TriggerEvent.IntentReceived>(event).action)
            assertTrue(TriggerMatcher().matches(trigger, event), "$trigger")
        }
        val withText = Trigger.IntentReceived(action, "msg")
        val event = DryRunEvents.event(armed(withText), withText, SpanPhase.START, DryRunSample(text = "ciao"))
        assertEquals("ciao", assertIs<TriggerEvent.IntentReceived>(event).text)
        // Senza extra il testo digitato non entra nell'evento.
        val plain = Trigger.IntentReceived(action)
        assertNull(assertIs<TriggerEvent.IntentReceived>(
            DryRunEvents.event(armed(plain), plain, SpanPhase.START, DryRunSample(text = "ciao")),
        ).text)
    }

    // --- valore verso le azioni --------------------------------------------------------------------

    @Test
    fun `the extra text reaches the actions as tainted intent data and absent text has no payload`() = runTest {
        val trigger = Trigger.IntentReceived(action, "msg")
        val binding = VarBinding.TriggerPayload("v", TriggerField.TEXT, confidentiality = ConfidentialityLabel.PRIVATE)
        suspend fun run(event: TriggerEvent): Pair<Boolean, List<ResolvedProgramAction>> {
            val seen = mutableListOf<ResolvedProgramAction>()
            val interpreter = ProgramInterpreter(
                runner = ProgramActionRunner { resolved, _ ->
                    seen += resolved
                    ProgramActionResult(ActionResult.Success)
                },
                stateProvider = { DeviceState() },
                conditionEvaluator = ConditionEvaluator(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC)),
                pause = {},
            )
            val completed = interpreter.execute(
                trigger,
                event,
                listOf(binding),
                listOf(Action.ShowNotification("Orologio", "Dice: \${v}")),
            ).completed
            return completed to seen
        }

        val (done, seen) = run(TriggerEvent.IntentReceived(action, "ciao", "msg"))
        assertTrue(done)
        assertEquals("Dice: ciao", assertIs<Action.ShowNotification>(seen.single().action).text)
        assertEquals(IntegrityLabel.TAINTED, seen.single().inputIntegrity)

        val (doneWithout, seenWithout) = run(TriggerEvent.IntentReceived(action, null, "msg"))
        assertFalse(doneWithout)
        assertEquals(emptyList(), seenWithout)
    }

    // --- lettura dell'extra ------------------------------------------------------------------------

    @Test
    fun `an extra value becomes text for the supported types only`() {
        assertEquals("ciao", IntentTriggerPolicy.extraText("ciao"))
        assertEquals("", IntentTriggerPolicy.extraText(""))
        assertEquals("42", IntentTriggerPolicy.extraText(42))
        assertEquals("9000000000", IntentTriggerPolicy.extraText(9_000_000_000L))
        assertEquals("true", IntentTriggerPolicy.extraText(true))
        assertEquals("1.5", IntentTriggerPolicy.extraText(1.5))
        assertEquals("2.5", IntentTriggerPolicy.extraText(2.5f))
        listOf<Any?>(null, byteArrayOf(1), intArrayOf(1), listOf("a"), mapOf("a" to 1), 1.toByte(), 'c', StringBuilder("x"))
            .forEach { assertNull(IntentTriggerPolicy.extraText(it), "$it") }
    }

    @Test
    fun `an extra over the runtime value cap is treated as absent`() {
        val cap = VarScope.MAX_RUNTIME_VALUE_CHARS
        assertEquals(cap, IntentTriggerPolicy.extraText("x".repeat(cap))?.length)
        assertNull(IntentTriggerPolicy.extraText("x".repeat(cap + 1)))
    }
}
