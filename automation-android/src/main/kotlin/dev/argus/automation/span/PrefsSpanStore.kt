package dev.argus.automation.span

import android.content.Context
import android.content.SharedPreferences
import dev.argus.engine.model.ApprovalFingerprint
import dev.argus.engine.model.ArgusJson
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.SpanRecord
import dev.argus.engine.runtime.ActiveSpan
import dev.argus.engine.runtime.PendingRestore
import dev.argus.engine.runtime.SpanLedger
import dev.argus.engine.runtime.SpanStore
import dev.argus.engine.runtime.lastChangedFirst
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * [SpanStore] su SharedPreferences (nessuna tabella Room), come gli altri `Prefs*StateStore`: per regola
 * l'intervallo in corso, legato all'impronta approvata che l'ha aperto, e l'istante dell'ultima esecuzione
 * delle azioni di fine; per valore quello che un intervallo finito deve ancora rimettere. Ogni operazione legge
 * tutto in uno [SpanLedger] e scrive la differenza in un solo `commit()`: lo stato sopravvive alla morte del
 * processo e al riavvio, mai a metà. Un record che non si legge più (formato rotto) si scarta: non si rimette mai un
 * valore incerto.
 */
class PrefsSpanStore internal constructor(private val prefs: SharedPreferences) : SpanStore {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
    )

    private val lock = Any()
    private val records = ListSerializer(SpanRecord.serializer())

    override suspend fun get(id: AutomationId): ActiveSpan? = synchronized(lock) { readSpan(SPAN_PREFIX + id.value) }

    override suspend fun all(): List<ActiveSpan> = synchronized(lock) { ledger().spans.values.toList() }

    override suspend fun open(id: AutomationId, fingerprint: ApprovalFingerprint, atMillis: Long): ActiveSpan =
        synchronized(lock) {
            val before = ledger()
            val after = before.opened(id, fingerprint, atMillis)
            save(before, after)
            after.spans.getValue(id)
        }

    override suspend fun record(
        id: AutomationId,
        fingerprint: ApprovalFingerprint,
        key: String,
        record: SpanRecord?,
    ): Boolean = synchronized(lock) {
        val before = ledger()
        val after = before.recorded(id, fingerprint, key, record) ?: return@synchronized false
        save(before, after) && after.spans.getValue(id).records.any { it.slot.key == key }
    }

    override suspend fun end(
        id: AutomationId,
        fingerprint: ApprovalFingerprint,
        restore: Boolean,
        atMillis: Long,
    ): List<PendingRestore>? = synchronized(lock) {
        val before = ledger()
        val (after, due) = before.ended(id, fingerprint, restore, atMillis) ?: return@synchronized null
        save(before, after)
        due
    }

    override suspend fun pending(): List<PendingRestore> =
        synchronized(lock) { ledger().pending.values.lastChangedFirst() }

    override suspend fun settle(expected: PendingRestore, updated: PendingRestore?): Boolean = synchronized(lock) {
        val before = ledger()
        val after = before.settled(expected, updated) ?: return@synchronized false
        save(before, after)
    }

    override suspend fun claimExitCooldown(id: AutomationId, atMillis: Long, cooldownMs: Long): Long? =
        synchronized(lock) {
            val key = EXIT_PREFIX + id.value
            val last = if (prefs.contains(key)) prefs.getLong(key, 0L) else null
            if (cooldownMs > 0 && last != null && last <= atMillis && atMillis - last < cooldownMs) {
                return@synchronized if (last > Long.MAX_VALUE - cooldownMs) Long.MAX_VALUE else last + cooldownMs
            }
            prefs.edit().putLong(key, atMillis).commit()
            null
        }

    private fun ledger(): SpanLedger {
        val keys = prefs.all.keys.sorted()
        return SpanLedger(
            spans = keys.filter { it.startsWith(SPAN_PREFIX) }.mapNotNull(::readSpan).associateBy { it.automationId },
            pending = keys.filter { it.startsWith(PENDING_PREFIX) }.mapNotNull(::readPending)
                .associateBy { it.record.slot.key },
        )
    }

    /** Solo ciò che è cambiato, in una scrittura sola. */
    private fun save(before: SpanLedger, after: SpanLedger): Boolean {
        val edit = prefs.edit()
        (before.spans.keys - after.spans.keys).forEach { edit.remove(SPAN_PREFIX + it.value) }
        after.spans.forEach { (id, span) -> if (before.spans[id] != span) edit.putString(SPAN_PREFIX + id.value, encode(span)) }
        (before.pending.keys - after.pending.keys).forEach { edit.remove(PENDING_PREFIX + it) }
        after.pending.forEach { (key, item) ->
            if (before.pending[key] != item) {
                edit.putString(PENDING_PREFIX + key, ArgusJson.encodeToString(PendingRestore.serializer(), item))
            }
        }
        return edit.commit()
    }

    private fun readSpan(key: String): ActiveSpan? = readOrDrop(key) { raw ->
        val stored = ArgusJson.parseToJsonElement(raw).jsonObject
        ActiveSpan(
            automationId = AutomationId(key.removePrefix(SPAN_PREFIX)),
            approvalFingerprint = ApprovalFingerprint(stored.getValue(FINGERPRINT).jsonPrimitive.content),
            startedAtMillis = stored.getValue(STARTED_AT).jsonPrimitive.long,
            records = ArgusJson.decodeFromJsonElement(records, stored.getValue(RECORDS)),
            handled = stored.getValue(HANDLED).jsonArray.mapTo(linkedSetOf()) { it.jsonPrimitive.content },
        )
    }

    private fun readPending(key: String): PendingRestore? = readOrDrop(key) { raw ->
        ArgusJson.decodeFromString(PendingRestore.serializer(), raw)
            .also { require(PENDING_PREFIX + it.record.slot.key == key) }
    }

    private fun <T : Any> readOrDrop(key: String, decode: (String) -> T): T? {
        val raw = prefs.getString(key, null) ?: return null
        val value = runCatching { decode(raw) }.getOrNull()
        if (value == null) prefs.edit().remove(key).commit()
        return value
    }

    private fun encode(span: ActiveSpan): String = buildJsonObject {
        put(FINGERPRINT, span.approvalFingerprint.value)
        put(STARTED_AT, span.startedAtMillis)
        put(RECORDS, ArgusJson.encodeToJsonElement(records, span.records))
        put(HANDLED, JsonArray(span.handled.sorted().map(::JsonPrimitive)))
    }.toString()

    companion object {
        internal const val PREFERENCES_NAME = "argus_spans"
        private const val SPAN_PREFIX = "span."
        private const val PENDING_PREFIX = "pending."
        private const val EXIT_PREFIX = "exit_at."
        private const val FINGERPRINT = "fingerprint"
        private const val STARTED_AT = "startedAtMillis"
        private const val RECORDS = "records"
        private const val HANDLED = "handled"
    }
}
