package dev.argus.engine.model

/** Le parti di una regola: l'inizio (o l'unica parte), la conferma chiesta prima di eseguire e la fine. */
enum class RulePart { START, CONFIRM, EXIT }

/** Una parte della regola con il trigger che la avvia e le sue azioni di primo livello. */
data class RuleSection(val part: RulePart, val trigger: Trigger?, val actions: List<Action>)

/**
 * La visita unica di una regola: chi deve guardare «tutti i trigger» o «tutte le azioni» passa da qui e non da
 * `trigger`/`actions`, che sono solo l'inizio. Una parte nuova della regola si aggiunge in questa funzione e in
 * [rewriteParts]; `RulePartsTest` fallisce finché manca.
 */
private fun sectionsOf(
    trigger: Trigger,
    actions: List<Action>,
    confirm: ConfirmSpec?,
    exit: ExitSpec?,
): List<RuleSection> = buildList {
    add(RuleSection(RulePart.START, trigger, actions))
    // La conferma non ha trigger né azioni proprie: c'è perché chi confronta o mostra la regola la veda.
    if (confirm != null) add(RuleSection(RulePart.CONFIRM, trigger = null, actions = emptyList()))
    if (exit != null) add(RuleSection(RulePart.EXIT, exit.trigger, exit.actions))
}

val Automation.sections: List<RuleSection>
    get() = sectionsOf(trigger, actions, confirm, exit)

val AutomationDraft.sections: List<RuleSection>
    get() = sectionsOf(trigger, actions, confirm, exit)

/** Tutti i trigger della regola: il suo e, per una regola-intervallo, quello di fine. */
val Automation.allTriggers: List<Trigger>
    get() = sections.mapNotNull { it.trigger }

val AutomationDraft.allTriggers: List<Trigger>
    get() = sections.mapNotNull { it.trigger }

/** Tutte le azioni di primo livello: quelle d'inizio e quelle di fine. Per if/while vedi [allActionsDeep]. */
val Automation.allActions: List<Action>
    get() = sections.flatMap { it.actions }

val AutomationDraft.allActions: List<Action>
    get() = sections.flatMap { it.actions }

/** Come [allActions], più ogni azione dentro if/while a qualunque profondità. */
val Automation.allActionsDeep: List<Action>
    get() = allActions.flattened()

val AutomationDraft.allActionsDeep: List<Action>
    get() = allActions.flattened()

/** Ogni azione dell'elenco e quelle annidate, nell'ordine in cui si leggono (il contenitore prima del contenuto). */
fun List<Action>.flattened(): List<Action> = buildList {
    val pending = ArrayDeque(this@flattened)
    while (pending.isNotEmpty()) {
        val action = pending.removeFirst()
        add(action)
        pending.addAll(0, action.children())
    }
}

private fun Action.children(): List<Action> = when (this) {
    is Action.If -> then + orElse
    is Action.While -> body
    else -> emptyList()
}

/**
 * La stessa visita per riscrivere una bozza: [onTrigger] su ogni trigger e [onAction] su ogni azione, anche dentro
 * if/while (prima il contenuto, poi il contenitore). Il resto della bozza non cambia.
 */
fun AutomationDraft.rewriteParts(
    onTrigger: (Trigger) -> Trigger = { it },
    onAction: (Action) -> Action = { it },
): AutomationDraft {
    fun rewrite(items: List<Action>): List<Action> = items.map { action ->
        onAction(
            when (action) {
                is Action.If -> action.copy(then = rewrite(action.then), orElse = rewrite(action.orElse))
                is Action.While -> action.copy(body = rewrite(action.body))
                else -> action
            },
        )
    }
    return copy(
        trigger = onTrigger(trigger),
        actions = rewrite(actions),
        exit = exit?.let { it.copy(trigger = onTrigger(it.trigger), actions = rewrite(it.actions)) },
    )
}
