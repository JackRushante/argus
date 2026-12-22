package dev.argus.engine.runtime

import dev.argus.engine.model.CalendarPhase
import dev.argus.engine.model.Trigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CalendarTriggerPlannerTest {
    private val minute = 60_000L
    private val now = 1_800_000_000_000L

    private fun instance(
        id: Long,
        begin: Long,
        end: Long = begin + 30 * minute,
        title: String? = "Riunione",
        calendar: String? = "Lavoro",
        allDay: Boolean = false,
        declined: Boolean = false,
        free: Boolean = false,
    ) = CalendarInstance(id, begin, end, title, calendar, allDay, declined, free, canceled = false)

    @Test
    fun `next start is the earliest future instance shifted by the offset`() {
        val trigger = Trigger.CalendarEvent(CalendarPhase.START, offsetMinutes = -10)
        val instances = listOf(
            instance(2, now + 60 * minute),
            instance(1, now + 30 * minute),
            // Già iniziato: il suo inizio è passato.
            instance(3, now - 5 * minute),
        )
        val next = assertNotNullOccurrence(CalendarTriggerPlanner.next(trigger, instances, now, emptySet()))
        assertEquals(1, next.eventId)
        assertEquals(now + 20 * minute, next.fireAtMillis)
        assertEquals(CalendarPhase.START, next.phase)
        assertEquals("1:${now + 30 * minute}:START", next.key)
        assertEquals("Riunione", next.title)
    }

    @Test
    fun `end phase uses the end of the instance`() {
        val trigger = Trigger.CalendarEvent(CalendarPhase.END, offsetMinutes = 5)
        val next = assertNotNullOccurrence(
            CalendarTriggerPlanner.next(trigger, listOf(instance(1, now - 10 * minute, now + 10 * minute)), now, emptySet()),
        )
        assertEquals(now + 15 * minute, next.fireAtMillis)
    }

    @Test
    fun `filters and exclusions are the same as calendar_busy`() {
        val trigger = Trigger.CalendarEvent(CalendarPhase.START, titleMatch = "riunione", calendar = "LAVORO")
        val instances = listOf(
            instance(1, now + minute, allDay = true),
            instance(2, now + 2 * minute, declined = true),
            instance(3, now + 3 * minute, free = true),
            instance(4, now + 4 * minute, title = "Palestra"),
            instance(5, now + 5 * minute, calendar = "Casa"),
            instance(6, now + 6 * minute),
        )
        assertEquals(6, CalendarTriggerPlanner.next(trigger, instances, now, emptySet())?.eventId)
    }

    @Test
    fun `fired instances are skipped and nothing beyond the look-ahead is planned`() {
        val trigger = Trigger.CalendarEvent(CalendarPhase.START)
        val first = instance(1, now + minute)
        val firedKey = CalendarTriggerPlanner.occurrences(trigger, listOf(first)).single().key
        val far = instance(2, now + CalendarTriggerPlanner.LOOKAHEAD_MILLIS + minute)
        assertNull(CalendarTriggerPlanner.next(trigger, listOf(first, far), now, setOf(firedKey)))
    }

    @Test
    fun `due instances are those whose time has come within the grace, not yet fired`() {
        val trigger = Trigger.CalendarEvent(CalendarPhase.START)
        val onTime = instance(1, now)
        val late = instance(2, now - CalendarTriggerPlanner.LATE_GRACE_MILLIS + minute)
        val tooLate = instance(3, now - CalendarTriggerPlanner.LATE_GRACE_MILLIS - minute)
        val future = instance(4, now + 5 * minute)
        val due = plan(listOf(onTime, late, tooLate, future), end = null).due
        assertEquals(listOf(2L, 1L), due.map { it.eventId })
        val firedKey = due.first().key
        assertEquals(listOf(1L), plan(listOf(onTime, late), end = null, fired = setOf(firedKey)).due.map { it.eventId })
        // Ciò che è dovuto non è anche «il prossimo».
        assertEquals(4, CalendarTriggerPlanner.next(trigger, listOf(onTime, future), now, emptySet())?.eventId)
    }

    @Test
    fun `two instances of the same recurring event are distinct`() {
        val trigger = Trigger.CalendarEvent(CalendarPhase.START)
        val keys = CalendarTriggerPlanner.occurrences(trigger, listOf(instance(7, now), instance(7, now + 86_400_000L)))
            .map { it.key }
        assertEquals(2, keys.toSet().size)
    }

    @Test
    fun `the query window covers every instance whose shifted start or end can fall in the look-ahead`() {
        val (from, to) = CalendarTriggerPlanner.queryWindow(now)
        assertTrue(from <= now - CalendarTriggerPlanner.LATE_GRACE_MILLIS - CalendarTriggerPlanner.MAX_OFFSET_MINUTES * minute)
        assertTrue(to >= now + CalendarTriggerPlanner.LOOKAHEAD_MILLIS + CalendarTriggerPlanner.MAX_OFFSET_MINUTES * minute)
    }

    // --- 0.8.2: il piano di una regola ---

    private val during = Trigger.CalendarEvent(CalendarPhase.START)
    private val over = Trigger.CalendarEvent(CalendarPhase.END)

    private fun plan(
        instances: List<CalendarInstance>,
        at: Long = now,
        start: Trigger.CalendarEvent? = during,
        end: Trigger.CalendarEvent? = over,
        fired: Set<String> = emptySet(),
        tracked: Long = now - 100 * 60 * minute,
        open: Long? = null,
    ) = CalendarTriggerPlanner.plan(start, end, instances, at, fired, tracked, open)

    private fun List<CalendarOccurrence>.text() = map { "${it.phase} ${it.eventId}" }

    @Test
    fun `the end of a meeting does not count while another one is on`() {
        val first = instance(1, now - 60 * minute, now)
        val backToBack = instance(2, now, now + 60 * minute)
        val overlapping = instance(3, now - 10 * minute, now + 10 * minute)
        val open = now - 60 * minute
        assertEquals(listOf("START 2"), plan(listOf(first, backToBack), open = open).due.text())
        assertEquals(listOf("END 1"), plan(listOf(first, backToBack), open = open).passed.text())
        assertEquals(emptyList(), plan(listOf(first, overlapping), open = open, fired = setOf("3:${overlapping.beginMillis}:START")).due.text())
        // Finite tutte: una fine sola, l'ultima.
        val both = plan(listOf(first, overlapping), at = now + 10 * minute, open = open, fired = setOf("3:${overlapping.beginMillis}:START"))
        assertEquals(listOf("END 3"), both.due.text())
        assertEquals(listOf("END 1"), both.passed.text())
    }

    @Test
    fun `meetings of other titles do not keep the span going`() {
        val standUp = Trigger.CalendarEvent(CalendarPhase.START, titleMatch = "stand-up")
        val instances = listOf(
            instance(1, now - 15 * minute, now, title = "Stand-up"),
            instance(2, now, now + 60 * minute, title = "Pranzo"),
        )
        val plan = plan(instances, start = standUp, end = standUp.copy(phase = CalendarPhase.END), open = now - 15 * minute)
        assertEquals(listOf("END 1"), plan.due.text())
    }

    @Test
    fun `at the same time the end of an event comes before the start of the next`() {
        val instances = listOf(instance(1, now - 60 * minute, now), instance(2, now, now + 60 * minute))
        // Filtri diversi: non è «durante le riunioni», contano i singoli eventi.
        val end = over.copy(calendar = "Lavoro")
        assertEquals(listOf("END 1", "START 2"), plan(instances, end = end, open = now - 60 * minute).due.text())
        // «Fra una riunione e l'altra»: la pausa comincia alla fine e finisce all'inizio dopo, qui subito.
        assertEquals(listOf("END 1", "START 2"), plan(instances, start = over, end = during).due.text())
    }

    @Test
    fun `an open span ends at any delay, and when its meeting is gone or moved`() {
        val open = now - 3 * 24 * 60 * minute
        val old = instance(1, open, open + 60 * minute)
        assertEquals(listOf("END 1"), plan(listOf(old), open = open).due.text())
        assertEquals(emptyList(), plan(listOf(old)).due.text())

        val gone = plan(emptyList(), open = now - 20 * minute)
        assertEquals(CalendarPhase.END, gone.due.single().phase)
        assertEquals(now, gone.due.single().fireAtMillis)
        assertNull(gone.due.single().title)
        assertEquals(1, plan(listOf(instance(1, now + 60 * minute)), open = now - 20 * minute).due.size)
        // Una volta sola, e mai se la riunione è ancora in corso.
        assertEquals(emptyList(), plan(emptyList(), open = now - 20 * minute, fired = setOf(gone.due.single().key)).due)
        val still = instance(1, now - 20 * minute, now + 10 * minute)
        assertEquals(emptyList(), plan(listOf(still), open = now - 20 * minute, fired = setOf("1:${still.beginMillis}:START")).due)
    }

    @Test
    fun `an end before the span began is not its end`() {
        val instances = listOf(instance(1, now - 60 * minute, now - 20 * minute))
        assertEquals(emptyList(), plan(instances, start = null, open = now - 10 * minute).due)
    }

    @Test
    fun `a meeting already over starts nothing, and nothing from before the rule was armed counts`() {
        val short = instance(1, now - 20 * minute, now - 5 * minute)
        assertEquals(listOf("END 1"), plan(listOf(short)).due.text())
        val running = instance(2, now - 20 * minute, now + 40 * minute)
        assertEquals(listOf("START 2"), plan(listOf(running)).due.text())
        assertEquals(emptyList(), plan(listOf(running), tracked = now - 10 * minute).due)
        // Orologio tornato indietro: la regola non resta sorda fino a quell'ora.
        val starting = instance(3, now, now + 40 * minute)
        assertEquals(listOf("START 3"), plan(listOf(starting), tracked = now + 60 * minute).due.text())
    }

    @Test
    fun `the query window reaches back to the start of an open span, up to a month`() {
        val open = now - 3 * 24 * 60 * minute
        assertTrue(CalendarTriggerPlanner.queryWindow(now, open).first <= open - CalendarTriggerPlanner.MAX_OFFSET_MINUTES * minute)
        assertEquals(CalendarTriggerPlanner.queryWindow(now).second, CalendarTriggerPlanner.queryWindow(now, open).second)
        assertTrue(CalendarTriggerPlanner.queryWindow(now, 0).first >= now - 32L * 24 * 60 * minute)
    }

    @Test
    fun `an occurrence never prints its title`() {
        val occurrence = CalendarTriggerPlanner.occurrences(Trigger.CalendarEvent(CalendarPhase.START), listOf(instance(1, now)))
            .single()
        assertTrue("Riunione" !in occurrence.toString())
    }

    private fun assertNotNullOccurrence(value: CalendarOccurrence?): CalendarOccurrence {
        kotlin.test.assertNotNull(value)
        return value
    }
}
