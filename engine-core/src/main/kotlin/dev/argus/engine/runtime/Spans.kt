package dev.argus.engine.runtime

import dev.argus.engine.model.ApprovalFingerprint
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.SpanRecord
import dev.argus.engine.model.SpanSlot
import dev.argus.engine.model.SpanValue
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/** 0.8: a quale parte di una regola-intervallo appartiene uno scatto. Le regole normali hanno solo [START]. */
enum class SpanPhase { START, EXIT }

/**
 * Una regola-intervallo in corso: è cominciata con la revisione approvata [approvalFingerprint] e non è ancora
 * finita. [records] sono i valori di prima, in ordine di registrazione (la fine li rimette al contrario);
 * [handled] sono le chiavi già viste, registrate o illeggibili: una chiave vista non si registra più.
 */
data class ActiveSpan(
    val automationId: AutomationId,
    val approvalFingerprint: ApprovalFingerprint,
    val startedAtMillis: Long,
    val records: List<SpanRecord> = emptyList(),
    val handled: Set<String> = emptySet(),
)

/**
 * Un valore da rimettere di un intervallo già finito. Ci resta finché non è tornato davvero com'era: un
 * ripristino fallito (Shizuku spento, permesso tolto, processo morto a metà) si ritenta, non si dimentica.
 */
@Serializable
data class PendingRestore(
    /** La regola che aveva cambiato il valore: può non esistere più. */
    val automationId: AutomationId,
    val approvalFingerprint: ApprovalFingerprint,
    val record: SpanRecord,
    val sinceMillis: Long,
    /**
     * Il valore che il telefono aveva quando il ripristino è fallito, null se non si è letto o se non è ancora
     * fallito. Se poi il telefono ne ha un altro, qualcuno l'ha cambiato nel frattempo: vince quello.
     */
    val left: SpanValue? = null,
    /** Tentativi falliti per un errore del telefono; una capacità che manca non conta. */
    val failures: Int = 0,
)

/**
 * Gli intervalli in corso e i valori ancora da rimettere, con le regole con cui un valore passa di mano. Puro: lo
 * usano sia lo store in memoria sia quello persistito, che scrive il risultato in un colpo solo.
 *
 * Due intervalli possono cambiare lo stesso valore. Chi arriva dopo registra come «prima» il valore messo dall'altro,
 * quindi i valori di base formano una pila: finisce quello in cima e torna il valore dell'intervallo sotto, ancora in
 * corso; finisce uno sotto e il suo valore di base passa a quello sopra, senza toccare il telefono. Così il valore di
 * base torna solo quando finisce l'ultimo.
 */
data class SpanLedger(
    val spans: Map<AutomationId, ActiveSpan> = emptyMap(),
    /** Per chiave del valore ([SpanSlot.key]): un valore ha una sola base da rimettere. */
    val pending: Map<String, PendingRestore> = emptyMap(),
) {
    fun opened(id: AutomationId, fingerprint: ApprovalFingerprint, atMillis: Long): SpanLedger =
        if (id in spans) this else copy(spans = spans + (id to ActiveSpan(id, fingerprint, atMillis)))

    /**
     * [record] (o la sola [key] vista, se null) nell'intervallo di [fingerprint]; null se non c'è niente da
     * registrare. Se quel valore aspettava ancora di essere rimesso, il «prima» vero è quello che aspettava, non
     * quello letto adesso: passa a questo intervallo.
     */
    fun recorded(id: AutomationId, fingerprint: ApprovalFingerprint, key: String, record: SpanRecord?): SpanLedger? {
        val current = spans[id]?.takeIf { it.approvalFingerprint == fingerprint } ?: return null
        if (key in current.handled) return null
        val base = pending[key]?.record ?: record
        return copy(
            spans = spans + (
                id to current.copy(
                    records = if (base == null) current.records else current.records + base.copy(order = nextOrder()),
                    handled = current.handled + key,
                )
                ),
            pending = pending - key,
        )
    }

    /**
     * Chiude l'intervallo di [fingerprint] e restituisce i valori che ora tocca rimettere, dall'ultimo cambiato al
     * primo; null se non è in corso. Con [restore] false si chiude e basta.
     */
    fun ended(
        id: AutomationId,
        fingerprint: ApprovalFingerprint,
        restore: Boolean,
        atMillis: Long,
    ): Pair<SpanLedger, List<PendingRestore>>? {
        val ending = spans[id]?.takeIf { it.approvalFingerprint == fingerprint } ?: return null
        val open = (spans - id).toMutableMap()
        if (!restore) return copy(spans = open) to emptyList()
        val due = mutableListOf<PendingRestore>()
        for (record in ending.records.asReversed()) {
            val key = record.slot.key
            val above = open.values.filter { key in it.handled && it.isAbove(ending, key) }
                .minWithOrNull { a, b -> if (a.isAbove(b, key)) 1 else -1 }
            if (above == null) {
                due += PendingRestore(id, fingerprint, record, atMillis)
            } else {
                open[above.automationId] = above.copy(
                    records = if (above.records.any { it.slot.key == key }) {
                        above.records.map { if (it.slot.key == key) it.copy(value = record.value, order = record.order) else it }
                    } else {
                        above.records + record
                    },
                )
            }
        }
        return copy(spans = open, pending = pending + due.associateBy { it.record.slot.key }) to due
    }

    /** [expected] diventa [updated] (null = rimesso o lasciato perdere); null se nel frattempo è passato di mano. */
    fun settled(expected: PendingRestore, updated: PendingRestore?): SpanLedger? {
        val key = expected.record.slot.key
        if (pending[key] != expected) return null
        return copy(pending = if (updated == null) pending - key else pending + (key to updated))
    }

    private fun nextOrder(): Long =
        1 + maxOf(
            spans.values.maxOfOrNull { span -> span.records.maxOfOrNull { it.order } ?: 0 } ?: 0,
            pending.values.maxOfOrNull { it.record.order } ?: 0,
        )

    /** Questo intervallo ha toccato [key] dopo [other]. Senza un ordine registrato (0.8.1) vale l'ora d'inizio. */
    private fun ActiveSpan.isAbove(other: ActiveSpan, key: String): Boolean {
        val mine = orderOf(key)
        val its = other.orderOf(key)
        return if (mine > 0 && its > 0) {
            mine > its
        } else {
            compareValuesBy(this, other, { it.startedAtMillis }, { it.automationId.value }) > 0
        }
    }

    private fun ActiveSpan.orderOf(key: String): Long = records.firstOrNull { it.slot.key == key }?.order ?: 0
}

/**
 * Stato persistito delle regole-intervallo (Android: preferenze, come gli altri `Prefs*StateStore`). Sopravvive
 * alla morte del processo e al riavvio. Ogni scrittura è atomica; le regole sono quelle di [SpanLedger].
 */
interface SpanStore {
    suspend fun get(id: AutomationId): ActiveSpan?
    suspend fun all(): List<ActiveSpan>

    /** Apre l'intervallo se non ce n'è uno per [id]; ritorna quello aperto (nuovo o già in corso, anche stantio). */
    suspend fun open(id: AutomationId, fingerprint: ApprovalFingerprint, atMillis: Long): ActiveSpan

    /**
     * Registra [record] se l'intervallo di [fingerprint] è aperto e la sua chiave non è ancora stata vista. Con
     * [record] null segna la chiave [key] come vista senza valore (non leggibile). false = nessun valore registrato.
     */
    suspend fun record(id: AutomationId, fingerprint: ApprovalFingerprint, key: String, record: SpanRecord?): Boolean

    /**
     * Chiude l'intervallo se è ancora quello di [fingerprint] e restituisce i valori da rimettere, nell'ordine; null
     * se non è in corso. I valori restano fra quelli in attesa ([pending]) finché [settle] non li toglie: se il
     * processo muore a metà si rimettono poi.
     */
    suspend fun end(
        id: AutomationId,
        fingerprint: ApprovalFingerprint,
        restore: Boolean,
        atMillis: Long,
    ): List<PendingRestore>?

    /** I valori di intervalli finiti ancora da rimettere, dall'ultimo cambiato al primo. */
    suspend fun pending(): List<PendingRestore>

    /** Aggiorna [expected] (null = non è più da rimettere). false se nel frattempo è cambiato o passato di mano. */
    suspend fun settle(expected: PendingRestore, updated: PendingRestore?): Boolean

    /**
     * Pausa propria delle azioni di fine (separata da quella dell'inizio): null se le azioni di fine possono
     * partire adesso (e l'istante resta registrato), altrimenti l'istante da cui potranno.
     */
    suspend fun claimExitCooldown(id: AutomationId, atMillis: Long, cooldownMs: Long): Long?
}

/** In memoria: test e caller senza Android. Stessa semantica della versione persistita. */
class MemorySpanStore : SpanStore {
    private val mutex = Mutex()
    private var ledger = SpanLedger()
    private val lastExit = mutableMapOf<AutomationId, Long>()

    override suspend fun get(id: AutomationId): ActiveSpan? = mutex.withLock { ledger.spans[id] }

    override suspend fun all(): List<ActiveSpan> = mutex.withLock { ledger.spans.values.toList() }

    override suspend fun open(id: AutomationId, fingerprint: ApprovalFingerprint, atMillis: Long): ActiveSpan =
        mutex.withLock {
            ledger = ledger.opened(id, fingerprint, atMillis)
            ledger.spans.getValue(id)
        }

    override suspend fun record(
        id: AutomationId,
        fingerprint: ApprovalFingerprint,
        key: String,
        record: SpanRecord?,
    ): Boolean = mutex.withLock {
        ledger = ledger.recorded(id, fingerprint, key, record) ?: return@withLock false
        ledger.spans.getValue(id).records.any { it.slot.key == key }
    }

    override suspend fun end(
        id: AutomationId,
        fingerprint: ApprovalFingerprint,
        restore: Boolean,
        atMillis: Long,
    ): List<PendingRestore>? = mutex.withLock {
        val (updated, due) = ledger.ended(id, fingerprint, restore, atMillis) ?: return@withLock null
        ledger = updated
        due
    }

    override suspend fun pending(): List<PendingRestore> = mutex.withLock { ledger.pending.values.lastChangedFirst() }

    override suspend fun settle(expected: PendingRestore, updated: PendingRestore?): Boolean = mutex.withLock {
        ledger = ledger.settled(expected, updated) ?: return@withLock false
        true
    }

    override suspend fun claimExitCooldown(id: AutomationId, atMillis: Long, cooldownMs: Long): Long? =
        mutex.withLock {
            val last = lastExit[id]
            // Un istante nel futuro (orologio tornato indietro) è una pausa già scaduta, come nel claim Room.
            if (cooldownMs > 0 && last != null && last <= atMillis && atMillis - last < cooldownMs) {
                return@withLock if (last > Long.MAX_VALUE - cooldownMs) Long.MAX_VALUE else last + cooldownMs
            }
            lastExit[id] = atMillis
            null
        }
}

/** L'ordine in cui si rimettono i valori: il contrario di quello in cui sono stati cambiati. */
fun Collection<PendingRestore>.lastChangedFirst(): List<PendingRestore> =
    sortedWith(compareByDescending<PendingRestore> { it.record.order }.thenBy { it.record.slot.key })

/** Chi avvisa l'utente quando un valore non è tornato com'era. */
fun interface SpanRestoreAlerts {
    /** [pending] sono TUTTI i valori ancora da rimettere dopo un tentativo; vuoto = nessun avviso da mostrare. */
    suspend fun update(pending: List<PendingRestore>)

    companion object {
        val NONE = SpanRestoreAlerts { }
    }
}

/**
 * Porta verso il telefono per gli intervalli: legge il valore che un'azione sta per cambiare e rimette i due valori
 * che un'azione tipata non sa scrivere («nessuna modalità» e la luminosità grezza). Un valore che non si legge è null: mai un default.
 */
interface SpanDevice {
    suspend fun read(slot: SpanSlot): SpanValue?
    suspend fun clearUserMode(context: FireContext): ActionResult

    /** La luminosità com'era, nel valore grezzo del telefono: la percentuale di `set_brightness` non li copre tutti. */
    suspend fun restoreBrightness(raw: Int, auto: Boolean): ActionResult = ActionResult.Failure(SpanCodes.RESTORE_FAILED)

    companion object {
        /** Nessun telefono: niente si legge, quindi niente si registra (e la fine non rimette nulla). */
        val UNAVAILABLE: SpanDevice = object : SpanDevice {
            override suspend fun read(slot: SpanSlot): SpanValue? = null
            override suspend fun clearUserMode(context: FireContext): ActionResult =
                ActionResult.Failure(SpanCodes.RESTORE_FAILED)
        }
    }
}

/** Codici chiusi degli intervalli (Log e journal). */
object SpanCodes {
    /** Uno scatto di fine: le azioni di fine e il ripristino sono andati (audit FIRED). */
    const val EXIT = "span_exit"

    /** Un valore che l'inizio stava per cambiare non si è potuto leggere: alla fine non si rimette. */
    const val VALUE_UNREADABLE = "span_value_unreadable"

    /** Un valore registrato non si è potuto rimettere (permesso, Shizuku, errore del telefono). */
    const val RESTORE_FAILED = "span_restore_failed"

    /** La capacità che serve a rimettere il valore manca: quel valore non si rimette, gli altri sì. */
    const val RESTORE_CAPABILITY_UNAVAILABLE = "span_restore_capability_unavailable"

    /** La regola è stata spenta, cancellata, modificata o messa da rivedere mentre era in corso: rimessi i valori. */
    const val RESTORED_RULE_CHANGED = "span_restored_rule_changed"

    /** La fine è arrivata nella pausa delle azioni di fine: valori rimessi, azioni di fine saltate. */
    const val EXIT_ACTIONS_COOLDOWN = "span_exit_actions_cooldown"
}
