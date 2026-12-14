package dev.argus.automation.triggers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.argus.engine.model.IntentTriggerPolicy

/**
 * Un intent atteso da una regola armata `intent_received`: l'[action] e, se la regola lo legge, il nome
 * dell'extra ([extraKey]). Il filtro `extraMatch` non serve alla sorgente: lo applica il matcher.
 */
data class IntentWatch(val action: String, val extraKey: String?)

/** Quel che la sorgente consegna al motore per un intent arrivato: un evento per ogni extra chiesto. */
data class IntentDelivery(val action: String, val extraKey: String?, val text: String?)

/**
 * Il testo di un extra, o `null`. Il valore lo legge [read] (`intent.extras?.get(key)`): un pacchetto malformato
 * di un'altra app può lanciare qualunque eccezione e non deve mai far cadere il servizio, quindi vale come
 * extra assente. Solo i tipi di [IntentTriggerPolicy.extraText] diventano testo.
 */
internal fun intentExtraText(read: () -> Any?): String? = try {
    IntentTriggerPolicy.extraText(read())
} catch (_: Exception) {
    null
}

/**
 * Freno alle raffiche: al più [maxPerWindow] intent per azione ogni [windowMillis]; il resto si scarta senza
 * lasciare traccia. Un'app che spara broadcast in continuazione non deve intasare il motore (ogni scatto
 * scrive un claim e il Log); il cooldown della regola resta il limite scelto dall'utente.
 */
class IntentFloodGuard(
    private val maxPerWindow: Int = MAX_PER_WINDOW,
    private val windowMillis: Long = WINDOW_MILLIS,
) {
    private val seen = HashMap<String, ArrayDeque<Long>>()

    @Synchronized
    fun allow(action: String, atMillis: Long): Boolean {
        val times = seen.getOrPut(action) { ArrayDeque() }
        // Un orologio che torna indietro non deve bloccare la finestra per sempre.
        while (times.isNotEmpty() && (atMillis - times.first() >= windowMillis || times.first() > atMillis)) {
            times.removeFirst()
        }
        if (times.size >= maxPerWindow) return false
        times.addLast(atMillis)
        return true
    }

    /** Tiene in memoria solo le azioni ancora osservate. */
    @Synchronized
    fun retainOnly(actions: Set<String>) {
        seen.keys.retainAll(actions)
    }

    companion object {
        const val MAX_PER_WINDOW = 20
        const val WINDOW_MILLIS = 10_000L
    }
}

/**
 * Decide cosa consegnare per un intent arrivato al receiver della sentinella. Un intent la cui azione non è
 * fra quelle delle regole armate non produce nulla; altrimenti un evento per ogni nome di extra (o nessuno)
 * che quelle regole hanno chiesto, col testo già limitato e reso stringa.
 */
class IntentEventRouter(
    private val watches: () -> Set<IntentWatch>,
    private val guard: IntentFloodGuard = IntentFloodGuard(),
) {
    /** [readExtra] legge UN extra per nome (già protetta: vedi [intentExtraText]). */
    fun route(action: String?, atMillis: Long, readExtra: (String) -> String?): List<IntentDelivery> {
        if (action == null) return emptyList()
        val current = watches()
        val relevant = current.filter { it.action == action }
        if (relevant.isEmpty()) return emptyList()
        guard.retainOnly(current.mapTo(HashSet()) { it.action })
        if (!guard.allow(action, atMillis)) return emptyList()
        return relevant.map { it.extraKey }.distinct().map { key ->
            IntentDelivery(action, key, key?.let(readExtra))
        }
    }
}

/** Il receiver dinamico, ESPORTATO: chi invia è un'altra app. Registrazione e consegna stanno nella sorgente. */
internal class IntentBroadcastReceiver(
    private val router: IntentEventRouter,
    private val nowMillis: () -> Long,
    private val deliver: (IntentDelivery, Long) -> Unit,
) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val at = nowMillis()
        val deliveries = try {
            router.route(intent.action, at) { key -> intentExtraText { extra(intent, key) } }
        } catch (_: Exception) {
            emptyList()
        }
        deliveries.forEach { deliver(it, at) }
    }

    @Suppress("DEPRECATION") // La forma tipata richiede la classe: qui il tipo lo decide chi invia.
    private fun extra(intent: Intent, key: String): Any? = intent.extras?.get(key)
}
