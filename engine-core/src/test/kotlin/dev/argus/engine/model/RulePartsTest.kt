@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.argus.engine.model

import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.elementDescriptors
import kotlinx.serialization.descriptors.elementNames
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * La visita unica della regola ([sections], [allTriggers], [allActions], [allActionsDeep]) non dimentica nessuna
 * parte. I percorsi attesi vengono dalla forma serializzata dei tipi, non da un elenco scritto a mano: una parte
 * nuova con un trigger o delle azioni (o un nuovo contenitore di azioni) fa fallire questo test finché non è
 * aggiunta qui sotto E visitata dalla funzione.
 */
class RulePartsTest {
    private val triggerName = Trigger.serializer().descriptor.serialName
    private val actionName = Action.serializer().descriptor.serialName

    private fun marker(name: String): Action = Action.CopyText(name)

    private val triggers: Map<String, Trigger> = mapOf(
        "trigger" to Trigger.Screen(ScreenEvent.ON),
        "exit.trigger" to Trigger.Screen(ScreenEvent.OFF),
    )
    private val actions: Map<String, Action> = mapOf(
        "actions" to marker("actions"),
        "exit.actions" to marker("exit.actions"),
    )

    private val draft = AutomationDraft(
        name = "all parts",
        trigger = triggers.getValue("trigger"),
        actions = listOf(actions.getValue("actions")),
        confirm = ConfirmSpec(),
        exit = ExitSpec(
            trigger = triggers.getValue("exit.trigger"),
            actions = listOf(actions.getValue("exit.actions")),
        ),
    )

    private fun rule(draft: AutomationDraft) = Automation(
        id = AutomationId("parts"),
        name = draft.name,
        createdBy = CreatedBy.USER,
        status = AutomationStatus.PENDING_APPROVAL,
        trigger = draft.trigger,
        actions = draft.actions,
        confirm = draft.confirm,
        exit = draft.exit,
    )

    @Test
    fun `every place that holds a trigger or an action is known here`() {
        for (descriptor in listOf(AutomationDraft.serializer().descriptor, Automation.serializer().descriptor)) {
            assertEquals(triggers.keys, pathsTo(descriptor, triggerName), descriptor.serialName)
            assertEquals(actions.keys, pathsTo(descriptor, actionName), descriptor.serialName)
        }
    }

    @Test
    fun `the visit returns every trigger and every action`() {
        assertEquals(triggers.values.toList(), draft.allTriggers)
        assertEquals(actions.values.toList(), draft.allActions)
        assertEquals(actions.values.toList(), draft.allActionsDeep)
        assertEquals(triggers.values.toList(), rule(draft).allTriggers)
        assertEquals(actions.values.toList(), rule(draft).allActions)
        assertEquals(actions.values.toList(), rule(draft).allActionsDeep)
        assertEquals(listOf(RulePart.START, RulePart.CONFIRM, RulePart.EXIT), draft.sections.map { it.part })
        assertEquals(draft.sections, rule(draft).sections)
    }

    @Test
    fun `a plain rule has only its start`() {
        val plain = draft.copy(confirm = null, exit = null)
        assertEquals(listOf(RuleSection(RulePart.START, plain.trigger, plain.actions)), plain.sections)
    }

    @Test
    fun `nested actions are visited at every depth, container first`() {
        val containers: Map<String, Action> = mapOf(
            "if.then" to Action.If(ALWAYS, then = listOf(marker("leaf"))),
            "if.orElse" to Action.If(ALWAYS, then = emptyList(), orElse = listOf(marker("leaf"))),
            "while.body" to Action.While(ALWAYS, body = listOf(marker("leaf")), maxIterations = 1),
        )
        val known = Action.serializer().descriptor.subclasses()
            .flatMapTo(linkedSetOf()) { type -> pathsTo(type, actionName).map { "${type.serialName}.$it" } }
        assertEquals(containers.keys, known)

        for ((path, container) in containers) {
            assertEquals(listOf(container, marker("leaf")), listOf(container).flattened(), path)
            val outer = Action.If(ALWAYS, then = listOf(container))
            val nested = draft.copy(exit = draft.exit!!.copy(actions = listOf(outer)))
            assertEquals(
                listOf(actions.getValue("actions"), outer, container, marker("leaf")),
                nested.allActionsDeep,
                path,
            )
        }
    }

    @Test
    fun `rewriting reaches every trigger and every action`() {
        val nested = draft.copy(
            actions = listOf(Action.If(ALWAYS, then = listOf(marker("a")), orElse = listOf(marker("b")))),
            exit = draft.exit!!.copy(actions = listOf(Action.While(ALWAYS, body = listOf(marker("c")), maxIterations = 2))),
        )
        val rewritten = nested.rewriteParts(
            onTrigger = { (it as Trigger.Screen).copy(event = ScreenEvent.UNLOCKED) },
            onAction = { if (it is Action.CopyText) it.copy(text = "${it.text}!") else it },
        )
        assertEquals(List(2) { Trigger.Screen(ScreenEvent.UNLOCKED) }, rewritten.allTriggers)
        assertEquals(
            listOf("a!", "b!", "c!"),
            rewritten.allActionsDeep.filterIsInstance<Action.CopyText>().map { it.text },
        )
        assertEquals(nested, nested.rewriteParts())
    }

    /** I percorsi (nomi dei campi) che da [root] arrivano a un valore del tipo sigillato [target]. */
    private fun pathsTo(root: SerialDescriptor, target: String): Set<String> {
        val found = linkedSetOf<String>()
        fun visit(descriptor: SerialDescriptor, path: List<String>, open: Set<String>) {
            val name = descriptor.serialName.removeSuffix("?")
            if (path.isNotEmpty() && name == target) {
                found += path.joinToString(".")
                return
            }
            // Trigger e azioni si visitano a parte; un tipo ricorsivo (condizioni) si apre una volta sola.
            if (path.isNotEmpty() && (name == triggerName || name == actionName)) return
            if (name in open) return
            val names = descriptor.elementNames.toList()
            descriptor.elementDescriptors.forEachIndexed { index, element ->
                val label = names[index].takeIf { descriptor.kind == kotlinx.serialization.descriptors.StructureKind.CLASS }
                visit(element, if (label == null) path else path + label, open + name)
            }
        }
        visit(root, emptyList(), emptySet())
        return found
    }

    private fun SerialDescriptor.subclasses(): List<SerialDescriptor> {
        check(kind == PolymorphicKind.SEALED)
        return elementDescriptors.toList()[1].elementDescriptors.toList()
    }

    private companion object {
        val ALWAYS = Condition.BooleanLiteral(true)
    }
}
