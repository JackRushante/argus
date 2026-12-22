package dev.argus.engine.runtime

import dev.argus.engine.model.CalendarPhase
import dev.argus.engine.model.Trigger

/**
 * Un momento in cui una regola `calendar_event` deve scattare: inizio o fine di un'istanza, spostati
 * dell'offset. [key] identifica l'istanza e la fase (id evento + inizio + fase) per la deduplica: ogni
 * istanza scatta una sola volta per fase, anche se l'orologio torna indietro o la sveglia si ripete.
 */
data class CalendarOccurrence(
    val eventId: Long,
    val beginMillis: Long,
    val phase: CalendarPhase,
    val fireAtMillis: Long,
    /** Il titolo dell'evento, per il payload `TITLE`. Dato esterno: mai nei log. */
    val title: String?,
) {
    val key: String get() = "$eventId:$beginMillis:${phase.name}"

    override fun toString(): String = "CalendarOccurrence(key=$key, fireAt=$fireAtMillis)"
}

/** Il piano di una regola calendario a un certo momento ([CalendarTriggerPlanner.plan]). */
data class CalendarPlan(
    /** Da consegnare adesso, in quest'ordine. */
    val due: List<CalendarOccurrence>,
    /** Fini passate che non si consegnano (un'altra riunione è in corso, o ne vale una sola): già viste. */
    val passed: List<CalendarOccurrence>,
    val next: CalendarOccurrence?,
)

/** Pianificazione deterministica del trigger `calendar_event` sulle istanze lette dal calendario. */
object CalendarTriggerPlanner {
    /** Quanto avanti si cerca la prossima istanza. */
    const val LOOKAHEAD_MILLIS: Long = 7L * 24 * 60 * 60 * 1_000

    /**
     * Ritardo massimo con cui una sveglia può ancora far scattare la sua istanza (le sveglie inesatte e
     * il risparmio energetico la spostano). Oltre, l'istanza si salta.
     */
    const val LATE_GRACE_MILLIS: Long = 30L * 60 * 1_000

    /** Quanto indietro si cerca la fine di un intervallo ancora aperto (telefono spento a lungo). */
    const val OPEN_SPAN_LOOKBACK_MILLIS: Long = 31L * 24 * 60 * 60 * 1_000

    /** Una sveglia arrivata appena prima del suo istante conta come puntuale. */
    const val EARLY_TOLERANCE_MILLIS: Long = 2_000

    /** Limite dell'offset, uguale a quello del validator. */
    const val MAX_OFFSET_MINUTES: Int = 120

    private const val MINUTE_MILLIS = 60_000L

    /**
     * Intervallo di istanze da leggere: ogni istanza il cui inizio o fine spostati possono servire. Con un intervallo
     * aperto da [openSinceMillis] si guarda indietro fin lì, perché la sua fine può essere passata da tempo.
     */
    fun queryWindow(nowMillis: Long, openSinceMillis: Long? = null): Pair<Long, Long> {
        val margin = MAX_OFFSET_MINUTES * MINUTE_MILLIS
        val from = minOf(nowMillis - LATE_GRACE_MILLIS, openSinceMillis ?: nowMillis)
            .coerceAtLeast(nowMillis - OPEN_SPAN_LOOKBACK_MILLIS)
        return (from - margin) to (nowMillis + LOOKAHEAD_MILLIS + margin)
    }

    /**
     * Che cosa una regola deve consegnare adesso, in ordine, e il prossimo momento futuro.
     *
     * [start] ed [end] sono i suoi trigger di calendario (inizio e, per una regola-intervallo, fine); [fired] le
     * istanze già scattate; [trackedSinceMillis] da quando la regola è armata (ciò che è successo prima non è suo);
     * [openSinceMillis] da quando il suo intervallo è in corso, null se non lo è.
     *
     * - Una fine con l'intervallo aperto si consegna a qualunque ritardo: senza, il telefono resta cambiato.
     * - «Durante le riunioni» (inizio START e fine END con gli stessi filtri) finisce quando non c'è più nessuna
     *   riunione in corso: la fine di una non vale se un'altra è in corso, e una riunione cancellata o spostata mentre
     *   era in corso è finita. Una riunione già finita non fa partire niente.
     * - Alla stessa ora viene prima ciò che accade alla fine di un evento, poi ciò che accade all'inizio.
     */
    fun plan(
        start: Trigger.CalendarEvent?,
        end: Trigger.CalendarEvent?,
        instances: List<CalendarInstance>,
        nowMillis: Long,
        fired: Set<String>,
        trackedSinceMillis: Long,
        openSinceMillis: Long?,
    ): CalendarPlan {
        val from = maxOf(nowMillis - LATE_GRACE_MILLIS, minOf(trackedSinceMillis, nowMillis))
        val until = nowMillis + EARLY_TOLERANCE_MILLIS
        val meetings = if (start != null && end != null && duringMeetings(start, end)) meetings(start, end, instances) else null
        val inProgress = meetings.orEmpty().any { it.startMillis <= until && it.endMillis > until }

        fun arrived(trigger: Trigger.CalendarEvent, since: Long) = occurrences(trigger, instances)
            .filter { it.key !in fired && it.fireAtMillis in since..until }

        val starts = start?.let { arrived(it, from) }.orEmpty().filter { occurrence ->
            meetings == null || meetings.any { it.startKey == occurrence.key && it.endMillis > until }
        }
        val ended = end?.let { arrived(it, openSinceMillis ?: from) }.orEmpty()
        val ends = when {
            meetings == null || end == null -> ended
            inProgress -> emptyList()
            // Più riunioni finite insieme sono una fine sola: l'ultima.
            ended.isNotEmpty() -> ended.takeLast(1)
            openSinceMillis == null -> emptyList()
            else -> listOf(CalendarOccurrence(NO_EVENT, openSinceMillis, end.phase, nowMillis, title = null))
                .filter { it.key !in fired }
        }
        return CalendarPlan(
            due = (starts + ends).distinctBy { it.key }
                .sortedWith(compareBy({ it.fireAtMillis }, { it.phase != CalendarPhase.END }, { it.key })),
            passed = ended.filter { it !in ends },
            next = listOfNotNull(start, end).mapNotNull { next(it, instances, nowMillis, fired) }
                .minByOrNull { it.fireAtMillis },
        )
    }

    private class Meeting(val startKey: String, val startMillis: Long, val endMillis: Long)

    private fun duringMeetings(start: Trigger.CalendarEvent, end: Trigger.CalendarEvent): Boolean =
        start.phase == CalendarPhase.START && end.phase == CalendarPhase.END &&
            start.titleMatch == end.titleMatch && start.calendar == end.calendar

    /** Ogni riunione che combacia, con i suoi momenti già spostati degli offset. */
    private fun meetings(start: Trigger.CalendarEvent, end: Trigger.CalendarEvent, instances: List<CalendarInstance>): List<Meeting> {
        fun CalendarOccurrence.instance() = eventId to beginMillis
        val ends = occurrences(end, instances).associateBy { it.instance() }
        return occurrences(start, instances).map { Meeting(it.key, it.fireAtMillis, ends.getValue(it.instance()).fireAtMillis) }
    }

    /** Id di una fine senza evento: quello che la faceva finire non c'è più. */
    private const val NO_EVENT = 0L

    /** Ogni istanza che conta e combacia coi filtri, con il suo istante di scatto, in ordine. */
    fun occurrences(trigger: Trigger.CalendarEvent, instances: List<CalendarInstance>): List<CalendarOccurrence> =
        instances.asSequence()
            .filter { CalendarMatching.matches(it, trigger.titleMatch, trigger.calendar) }
            .map { instance ->
                val anchor = when (trigger.phase) {
                    CalendarPhase.START -> instance.beginMillis
                    CalendarPhase.END -> instance.endMillis
                }
                CalendarOccurrence(
                    eventId = instance.eventId,
                    beginMillis = instance.beginMillis,
                    phase = trigger.phase,
                    fireAtMillis = anchor + trigger.offsetMinutes * MINUTE_MILLIS,
                    title = instance.title,
                )
            }
            .distinctBy { it.key }
            .sortedWith(compareBy({ it.fireAtMillis }, { it.key }))
            .toList()

    /** La prossima istanza futura entro [LOOKAHEAD_MILLIS], non ancora scattata; null = nessuna. */
    fun next(
        trigger: Trigger.CalendarEvent,
        instances: List<CalendarInstance>,
        nowMillis: Long,
        fired: Set<String>,
    ): CalendarOccurrence? = occurrences(trigger, instances).firstOrNull { occurrence ->
        occurrence.key !in fired &&
            occurrence.fireAtMillis > nowMillis + EARLY_TOLERANCE_MILLIS &&
            occurrence.fireAtMillis <= nowMillis + LOOKAHEAD_MILLIS
    }
}
