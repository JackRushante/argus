package dev.argus.engine.model

import java.util.IdentityHashMap

/**
 * Package d'app nominati da una regola (0.7.0): servono all'avviso «app non installata» e al tasto
 * «Cambia app» dell'approvazione. Logica pura sul modello, nessun accesso al telefono.
 *
 * I package SOSTITUIBILI sono quelli letterali e ben formati ([AppPackagePolicy]) di: trigger `app_event`,
 * `launch_app`, `app_control`, `app_permission` e `ui_steps.pkg`. Ognuno ha uno [Ref.slot], il suo numero
 * d'ordine in una visita deterministica: prima il trigger, poi le azioni in profondità (`then` prima di
 * `orElse`, poi il corpo di `while`), poi nello stesso ordine trigger e azioni della fine ([ExitSpec]). Un package che non è un nome valido (per esempio un segnaposto
 * `${var}`) non ha slot: la UI non può cambiarlo e il controllo di installazione lo ignora.
 *
 * Il package del trigger `notification` non si cambia (è legato alla conversazione), ma l'app deve esistere:
 * entra solo in [packagesToCheck].
 */
object AppPackages {
    enum class Kind { APP_EVENT, LAUNCH_APP, APP_CONTROL, APP_PERMISSION, UI_STEPS, APP_USAGE }

    /** Package sostituibile nominato dal trigger: `app_event` e (0.8) `app_usage`. */
    private fun triggerPackage(trigger: Trigger): Pair<Kind, String>? = when (trigger) {
        is Trigger.AppEvent -> Kind.APP_EVENT to trigger.pkg
        is Trigger.AppUsage -> Kind.APP_USAGE to trigger.pkg
        else -> null
    }

    data class Ref(val slot: Int, val kind: Kind, val pkg: String)

    /** Oltre questa profondità l'albero non viene visitato: il validatore lo rifiuta comunque. */
    private const val MAX_DEPTH = 32

    private class Entry(val ref: Ref, val action: Action?)

    /** Package sostituibili della regola, nell'ordine degli slot (0, 1, 2, ...). */
    fun refs(trigger: Trigger, actions: List<Action>, exit: ExitSpec? = null): List<Ref> =
        entries(trigger, actions, exit).map { it.ref }

    /**
     * Slot di ogni AZIONE che nomina un package, per IDENTITÀ dell'istanza (due azioni uguali hanno slot
     * diversi). Il trigger, se nomina un package, ha lo slot 0 e non compare qui.
     */
    fun slotsByAction(trigger: Trigger, actions: List<Action>, exit: ExitSpec? = null): Map<Action, Int> {
        val map = IdentityHashMap<Action, Int>()
        entries(trigger, actions, exit).forEach { entry -> entry.action?.let { map[it] = entry.ref.slot } }
        return map
    }

    /** Slot del trigger `app_event` (o `app_usage`) se nomina un package valido, altrimenti null. */
    fun triggerSlot(trigger: Trigger): Int? =
        if (triggerPackage(trigger)?.second?.let(AppPackagePolicy::valid) == true) 0 else null

    /**
     * Tutti i package che devono esistere sul telefono perché la regola funzioni, senza doppioni e
     * nell'ordine di comparsa: i sostituibili più quello del trigger `notification`.
     */
    fun packagesToCheck(trigger: Trigger, actions: List<Action>, exit: ExitSpec? = null): List<String> {
        val all = ArrayList<String>()
        for (listened in listOfNotNull(trigger, exit?.trigger)) {
            if (listened is Trigger.Notification && AppPackagePolicy.valid(listened.pkg)) all += listened.pkg
        }
        refs(trigger, actions, exit).forEach { all += it.pkg }
        return all.distinct()
    }

    /** Trigger e azioni dopo la sostituzione. */
    data class Replaced(val trigger: Trigger, val actions: List<Action>, val exit: ExitSpec? = null)

    /**
     * Sostituisce il package dello [slot] con [newPackage]. Null se lo slot non esiste o se il nuovo nome
     * non è un package valido. Tutto il resto della regola resta identico.
     */
    fun replace(
        trigger: Trigger,
        actions: List<Action>,
        slot: Int,
        newPackage: String,
        exit: ExitSpec? = null,
    ): Replaced? {
        if (!AppPackagePolicy.valid(newPackage)) return null
        if (refs(trigger, actions, exit).none { it.slot == slot }) return null
        var counter = 0
        fun next(): Int = counter++
        fun rebuildTrigger(old: Trigger): Trigger = if (triggerSlot(old) != null && next() == slot) {
            when (old) {
                is Trigger.AppEvent -> old.copy(pkg = newPackage)
                is Trigger.AppUsage -> old.copy(pkg = newPackage)
                else -> old
            }
        } else {
            old
        }

        fun rebuild(list: List<Action>, depth: Int): List<Action> {
            if (depth > MAX_DEPTH) return list
            return list.map { action ->
                when (action) {
                    is Action.LaunchApp ->
                        if (AppPackagePolicy.valid(action.pkg) && next() == slot) action.copy(pkg = newPackage) else action
                    is Action.AppControl ->
                        if (AppPackagePolicy.valid(action.pkg) && next() == slot) action.copy(pkg = newPackage) else action
                    is Action.AppPermission ->
                        if (AppPackagePolicy.valid(action.pkg) && next() == slot) action.copy(pkg = newPackage) else action
                    is Action.UiSteps -> {
                        val pkg = action.pkg
                        if (pkg != null && AppPackagePolicy.valid(pkg) && next() == slot) {
                            action.copy(pkg = newPackage)
                        } else {
                            action
                        }
                    }
                    is Action.If -> {
                        val then = rebuild(action.then, depth + 1)
                        val orElse = rebuild(action.orElse, depth + 1)
                        action.copy(then = then, orElse = orElse)
                    }
                    is Action.While -> action.copy(body = rebuild(action.body, depth + 1))
                    else -> action
                }
            }
        }

        // L'ordine delle chiamate è quello degli slot: inizio, poi fine.
        val newTrigger = rebuildTrigger(trigger)
        val newActions = rebuild(actions, 0)
        val newExit = exit?.let {
            val end = rebuildTrigger(it.trigger)
            it.copy(trigger = end, actions = rebuild(it.actions, 0))
        }
        return Replaced(newTrigger, newActions, newExit)
    }

    private fun entries(trigger: Trigger, actions: List<Action>, exit: ExitSpec?): List<Entry> {
        val out = ArrayList<Entry>()
        fun add(kind: Kind, pkg: String?, action: Action?) {
            if (pkg != null && AppPackagePolicy.valid(pkg)) out += Entry(Ref(out.size, kind, pkg), action)
        }
        triggerPackage(trigger)?.let { (kind, pkg) -> add(kind, pkg, null) }

        fun walk(list: List<Action>, depth: Int) {
            if (depth > MAX_DEPTH) return
            for (action in list) {
                when (action) {
                    is Action.LaunchApp -> add(Kind.LAUNCH_APP, action.pkg, action)
                    is Action.AppControl -> add(Kind.APP_CONTROL, action.pkg, action)
                    is Action.AppPermission -> add(Kind.APP_PERMISSION, action.pkg, action)
                    is Action.UiSteps -> add(Kind.UI_STEPS, action.pkg, action)
                    is Action.If -> {
                        walk(action.then, depth + 1)
                        walk(action.orElse, depth + 1)
                    }
                    is Action.While -> walk(action.body, depth + 1)
                    else -> Unit
                }
            }
        }
        walk(actions, 0)
        if (exit != null) {
            triggerPackage(exit.trigger)?.let { (kind, pkg) -> add(kind, pkg, null) }
            walk(exit.actions, 0)
        }
        return out
    }
}
