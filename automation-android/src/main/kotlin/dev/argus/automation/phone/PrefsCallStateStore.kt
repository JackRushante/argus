package dev.argus.automation.phone

import android.content.Context
import dev.argus.engine.model.PhoneEvent
import dev.argus.engine.model.SimSlotPolicy
import dev.argus.engine.runtime.TriggerEnvelope
import dev.argus.engine.runtime.TriggerEvent
import dev.argus.engine.runtime.TriggerEventId

/**
 * Lo stato chiamata sopravvive alla morte del processo (i receiver manifest rinascono a freddo):
 * SharedPreferences con commit sincrono. Il numero dello snapshot viene rimosso a IDLE; se il
 * dispatch CALL_ENDED è ancora pending, una copia bounded resta nello storage privato fino al
 * completamento/recovery, così il filtro non cambia dopo process death.
 */
class PrefsCallStateStore(context: Context) : CallStateStore {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun last(): CallStateSnapshot? = runCatching {
        val state = requireNotNull(prefs.getString(KEY_LAST_STATE, null))
        require(state in VALID_STATES)
        val number = readBoundedNumber(KEY_NUMBER)
        val atMillis = prefs.getLong(KEY_TRANSITION_AT, 0L)
        require(atMillis >= 0)
        CallStateSnapshot(
            state = state,
            number = number,
            sim = readSim(KEY_SIM),
            heldNumber = readBoundedNumber(KEY_HELD_NUMBER),
            heldSim = readSim(KEY_HELD_SIM),
            // Le installazioni P2 precedenti non avevano timestamp: 0 le rende stale al primo
            // evento moderno, evitando un CALL_ENDED spurio dopo upgrade/reboot.
            transitionAtMillis = atMillis,
        )
    }.getOrNull()

    override fun pending(): TriggerEnvelope? = readPending(HEAD)

    override fun record(snapshot: CallStateSnapshot, pending: TriggerEnvelope?, next: TriggerEnvelope?) {
        require(snapshot.state in VALID_STATES) { "phone_state_invalid" }
        require(snapshot.transitionAtMillis >= 0) { "phone_transition_time_invalid" }
        require(snapshot.number.isBoundedNumber()) { "phone_number_invalid" }
        require(snapshot.sim.isValidSim()) { "phone_sim_invalid" }
        require(snapshot.heldNumber.isBoundedNumber() && snapshot.heldSim.isValidSim()) { "phone_held_call_invalid" }
        require(next == null || pending != null) { "phone_pending_next_without_head" }
        val pendingEvent = pending?.let { validPending(it, snapshot) }
        val nextEvent = next?.let { validPending(it, snapshot) }
        val persisted = prefs.edit()
            .putString(KEY_LAST_STATE, snapshot.state)
            .putLong(KEY_TRANSITION_AT, snapshot.transitionAtMillis)
            .apply {
                if (snapshot.number == null) remove(KEY_NUMBER) else putString(KEY_NUMBER, snapshot.number)
                val sim = snapshot.sim
                if (sim == null) remove(KEY_SIM) else putInt(KEY_SIM, sim)
                if (snapshot.heldNumber == null) remove(KEY_HELD_NUMBER) else putString(KEY_HELD_NUMBER, snapshot.heldNumber)
                val heldSim = snapshot.heldSim
                if (heldSim == null) remove(KEY_HELD_SIM) else putInt(KEY_HELD_SIM, heldSim)
                if (pending == null || pendingEvent == null) {
                    removePending(HEAD)
                } else {
                    putPending(HEAD, pending, pendingEvent)
                }
                if (next == null || nextEvent == null) {
                    removePending(NEXT)
                } else {
                    putPending(NEXT, next, nextEvent)
                }
            }
            .commit()
        check(persisted) { "phone_state_persist_failed" }
    }

    /** Completa la testa della coda; il successivo (MISSED_CALL dopo CALL_ENDED) prende il suo posto. */
    override fun complete(eventId: String) {
        require(prefs.getString(HEAD.id, null) == eventId) { "phone_pending_stale" }
        val next = readPending(NEXT)
        val nextEvent = next?.event as? TriggerEvent.PhoneStateChanged
        check(
            prefs.edit().apply {
                removePending(HEAD)
                removePending(NEXT)
                if (next != null && nextEvent != null) putPending(HEAD, next, nextEvent)
            }.commit(),
        ) { "phone_state_persist_failed" }
    }

    private fun validPending(
        envelope: TriggerEnvelope,
        snapshot: CallStateSnapshot,
    ): TriggerEvent.PhoneStateChanged {
        require(envelope.id.value.matches(EVENT_ID_PATTERN)) { "phone_pending_id_invalid" }
        return requireNotNull(envelope.event as? TriggerEvent.PhoneStateChanged)
            .also { event ->
                require(event.smsText == null && event.event != PhoneEvent.SMS_RECEIVED) {
                    "phone_pending_event_invalid"
                }
                require(event.number.isBoundedNumber()) { "phone_pending_number_invalid" }
                require(event.sim.isValidSim()) { "phone_pending_sim_invalid" }
                require(
                    (event.event == PhoneEvent.INCOMING_CALL && snapshot.state == "RINGING") ||
                        (
                            (event.event == PhoneEvent.CALL_ENDED || event.event == PhoneEvent.MISSED_CALL) &&
                                snapshot.state == "IDLE"
                            ),
                ) { "phone_pending_snapshot_mismatch" }
            }
    }

    private fun readPending(slot: PendingSlot): TriggerEnvelope? = runCatching {
        val id = requireNotNull(prefs.getString(slot.id, null))
        require(id.matches(EVENT_ID_PATTERN))
        val event = PhoneEvent.valueOf(requireNotNull(prefs.getString(slot.event, null)))
        require(
            event == PhoneEvent.INCOMING_CALL || event == PhoneEvent.CALL_ENDED ||
                event == PhoneEvent.MISSED_CALL,
        )
        val number = readBoundedNumber(slot.number)
        TriggerEnvelope(
            TriggerEventId(id),
            TriggerEvent.PhoneStateChanged(event, number, smsText = null, sim = readSim(slot.sim)),
        )
    }.getOrNull()

    private fun android.content.SharedPreferences.Editor.putPending(
        slot: PendingSlot,
        envelope: TriggerEnvelope,
        event: TriggerEvent.PhoneStateChanged,
    ) {
        putString(slot.id, envelope.id.value)
        putString(slot.event, event.event.name)
        if (event.number == null) remove(slot.number) else putString(slot.number, event.number)
        val sim = event.sim
        if (sim == null) remove(slot.sim) else putInt(slot.sim, sim)
    }

    private fun android.content.SharedPreferences.Editor.removePending(slot: PendingSlot) {
        remove(slot.id)
        remove(slot.event)
        remove(slot.number)
        remove(slot.sim)
    }

    /** Chiavi di uno slot della coda pending: la testa usa le chiavi storiche (compatibilità). */
    private class PendingSlot(val id: String, val event: String, val number: String, val sim: String)

    private fun readBoundedNumber(storageKey: String): String? {
        val value = prefs.getString(storageKey, null) ?: return null
        require(value.isBoundedNumber())
        return value
    }

    private fun Int?.isValidSim(): Boolean = this == null || SimSlotPolicy.validSlot(this)

    /** Slot SIM salvato (1|2); assente o fuori intervallo = ignoto, mai un valore inventato. */
    private fun readSim(storageKey: String): Int? =
        prefs.getInt(storageKey, 0).takeIf(SimSlotPolicy::validSlot)

    private fun String?.isBoundedNumber(): Boolean =
        this == null || (length <= MAX_NUMBER_CHARS && none(Char::isISOControl))

    private companion object {
        const val PREFS_NAME = "argus_phone_state"
        const val KEY_LAST_STATE = "last_call_state"
        const val KEY_NUMBER = "last_call_number"
        const val KEY_TRANSITION_AT = "last_call_transition_at"
        const val KEY_PENDING_ID = "pending_call_event_id"
        const val KEY_PENDING_EVENT = "pending_call_event"
        const val KEY_PENDING_NUMBER = "pending_call_number"
        const val KEY_SIM = "last_call_sim"
        const val KEY_HELD_NUMBER = "held_call_number"
        const val KEY_HELD_SIM = "held_call_sim"
        const val KEY_PENDING_SIM = "pending_call_sim"
        private val HEAD = PendingSlot(KEY_PENDING_ID, KEY_PENDING_EVENT, KEY_PENDING_NUMBER, KEY_PENDING_SIM)
        private val NEXT = PendingSlot(
            "next_call_event_id",
            "next_call_event",
            "next_call_number",
            "next_call_sim",
        )
        val VALID_STATES = setOf("RINGING", "OFFHOOK", "IDLE")
        val EVENT_ID_PATTERN = Regex("^phone:[0-9a-f]{64}$")
        const val MAX_NUMBER_CHARS = 32
    }
}
