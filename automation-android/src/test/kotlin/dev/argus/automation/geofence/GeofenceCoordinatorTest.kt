package dev.argus.automation.geofence

import dev.argus.engine.model.Action
import dev.argus.engine.model.ApprovalFingerprint
import dev.argus.engine.model.ApprovalFingerprints
import dev.argus.engine.model.Automation
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.AutomationStatus
import dev.argus.engine.model.CreatedBy
import dev.argus.engine.model.Transition
import dev.argus.engine.model.Trigger
import dev.argus.engine.runtime.AutomationStore
import dev.argus.engine.runtime.FireClaimRequest
import dev.argus.engine.runtime.FireClaimResult
import dev.argus.automation.DeviceLocation
import dev.argus.automation.CurrentLocationProvider
import dev.argus.automation.RecoveryLauncher
import dev.argus.engine.runtime.TriggerEnvelope
import dev.argus.engine.runtime.TriggerEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class GeofenceCoordinatorTest {
    @Test
    fun `new armed rule is prepared registered and activated`() = runTest {
        val rule = rule("home")
        val state = MemoryGeofenceStateStore()
        val backend = RecordingBackend()

        val report = GeofenceCoordinator(RulesStore(listOf(rule)), state, backend).reconcile()

        assertEquals(listOf(rule.id), report.registered)
        assertEquals(listOf(rule.id), report.requiredBy)
        assertEquals(listOf(rule.id), backend.registered.map { it.automationId })
        assertTrue(requireNotNull(state.get(rule.id)).active)
    }

    @Test
    fun `process recovery recreates OS registration and preserves transition sequence`() = runTest {
        val rule = rule("recover")
        val fingerprint = requireNotNull(rule.approvalFingerprint)
        val state = MemoryGeofenceStateStore().apply {
            prepare(GeofenceRegistration.from(rule))
            activate(rule.id, fingerprint)
            beginTransition(rule.id, fingerprint, Transition.ENTER)!!.also {
                completeTransition(rule.id, fingerprint, it.sequence)
            }
        }
        val backend = RecordingBackend()

        val report = GeofenceCoordinator(RulesStore(listOf(rule)), state, backend)
            .reconcile(recreateOsRegistrations = true)

        assertEquals(listOf(rule.id), backend.unregistered)
        assertEquals(listOf(rule.id), report.registered)
        val recovered = requireNotNull(state.get(rule.id))
        assertEquals(Transition.ENTER, recovered.lastTransition)
        assertEquals(1, recovered.sequence)
        assertTrue(recovered.active)
    }

    @Test
    fun `process recovery detects an exit missed while the process was unavailable`() = runTest {
        val rule = rule("missed-exit")
        val fingerprint = requireNotNull(rule.approvalFingerprint)
        val state = MemoryGeofenceStateStore().apply {
            prepare(GeofenceRegistration.from(rule))
            activate(rule.id, fingerprint)
            beginTransition(rule.id, fingerprint, Transition.ENTER)!!.also {
                completeTransition(rule.id, fingerprint, it.sequence)
            }
        }
        val envelopes = mutableListOf<TriggerEnvelope>()
        val ingress = GeofenceEventIngress(state, GeofenceEventDispatcher { envelopes += it })
        val current = CurrentLocationProvider { DeviceLocation(46.0, 10.0) }

        val report = GeofenceCoordinator(
            RulesStore(listOf(rule)),
            state,
            RecordingBackend(),
            current,
            ingress,
        ).reconcile(recreateOsRegistrations = true)

        assertEquals(listOf(rule.id), report.recovered)
        assertEquals(Transition.EXIT, requireNotNull(state.get(rule.id)).lastTransition)
        assertEquals(1, envelopes.size)
    }

    @Test
    fun `process recovery does not invent a transition inside the boundary hysteresis`() = runTest {
        val rule = rule("boundary")
        val fingerprint = requireNotNull(rule.approvalFingerprint)
        val state = MemoryGeofenceStateStore().apply {
            prepare(GeofenceRegistration.from(rule))
            activate(rule.id, fingerprint)
            beginTransition(rule.id, fingerprint, Transition.ENTER)!!.also {
                completeTransition(rule.id, fingerprint, it.sequence)
            }
        }
        val envelopes = mutableListOf<TriggerEnvelope>()
        val ingress = GeofenceEventIngress(state, GeofenceEventDispatcher { envelopes += it })
        // ~160 m dal centro con raggio 150 m: fuori nominalmente, ma entro i 25 m di guardia.
        val current = CurrentLocationProvider { DeviceLocation(45.00144, 9.0) }

        val report = GeofenceCoordinator(
            RulesStore(listOf(rule)),
            state,
            RecordingBackend(),
            current,
            ingress,
        ).reconcile(recreateOsRegistrations = true)

        assertEquals(emptyList(), report.recovered)
        assertEquals(emptyList(), envelopes)
        assertEquals(Transition.ENTER, requireNotNull(state.get(rule.id)).lastTransition)
    }

    /**
     * Bug B22: al riavvio la posizione non si legge (al chiuso, senza GPS), l'uscita avvenuta con
     * il telefono spento non viene registrata, e lo stato resta «dentro». Il rientro a casa
     * veniva poi scambiato per un doppione e scartato. Ora lo stato diventa sconosciuto.
     */
    @Test
    fun `reboot with an unreadable position forgets the last state so the return home is delivered`() = runTest {
        val rule = rule("home")
        val fingerprint = requireNotNull(rule.approvalFingerprint)
        val state = persistedState(rule, Transition.ENTER)
        val envelopes = mutableListOf<TriggerEnvelope>()
        val ingress = GeofenceEventIngress(state, GeofenceEventDispatcher { envelopes += it })

        val report = GeofenceCoordinator(
            RulesStore(listOf(rule)),
            state,
            RecordingBackend(),
            CurrentLocationProvider { null },
            ingress,
        ).reconcile(recreateOsRegistrations = true)

        assertEquals(listOf(rule.id), report.markedUnknown)
        assertNull(requireNotNull(state.get(rule.id)).lastTransition)
        assertEquals(emptyList(), report.recovered)
        assertEquals(emptyList(), envelopes)

        // Piu' tardi il framework segnala il rientro: da sconosciuto non e' un doppione.
        assertTrue(ingress.onTransition(rule.id, fingerprint, Transition.ENTER))
        assertEquals(1, envelopes.size)
        assertEquals(Transition.ENTER, requireNotNull(state.get(rule.id)).lastTransition)
    }

    // --- AM-10 (0.8.2): i recuperi non tengono occupato il coordinatore --------------------------

    /** Un recupero lungo (la regola ha un'attesa) non blocca chi accende o spegne un'altra regola. */
    @Test
    fun `a slow recovery does not hold up the next reconcile`() = runTest {
        val left = rule("left")
        val half = rule("half")
        val halfPrint = requireNotNull(half.approvalFingerprint)
        val state = MemoryGeofenceStateStore()
        listOf(left, half).forEach {
            state.prepare(GeofenceRegistration.from(it))
            state.activate(it.id, requireNotNull(it.approvalFingerprint))
            state.beginTransition(it.id, it.approvalFingerprint!!, Transition.ENTER)
        }
        state.completeTransition(left.id, left.approvalFingerprint!!, 1)
        val finish = CompletableDeferred<Unit>()
        val delivered = mutableListOf<Pair<String, Transition>>()
        val ingress = GeofenceEventIngress(state, GeofenceEventDispatcher {
            val event = it.event as TriggerEvent.GeofenceTransitioned
            delivered += event.automationId.value to event.transition
            finish.await()
        })
        val rules = mutableListOf(left, half)
        val coordinator = GeofenceCoordinator(
            RulesStore(rules),
            state,
            RecordingBackend(),
            // Fuori da entrambe le aree: l'uscita di `left` è andata persa, quella di `half` pure ma dopo l'ingresso.
            CurrentLocationProvider { DeviceLocation(46.0, 10.0) },
            ingress,
            recoveryLauncher = RecoveryLauncher { block -> launch { block() } },
        )

        val report = withTimeout(1_000) { coordinator.reconcile(recreateOsRegistrations = true) }
        assertEquals(setOf(left.id, half.id), report.recovered.toSet())
        runCurrent()
        assertEquals(setOf("left" to Transition.EXIT, "half" to Transition.ENTER), delivered.toSet())
        withTimeout(1_000) { coordinator.reconcile() }

        finish.complete(Unit)
        advanceUntilIdle()
        // Ogni regola nel suo ordine: prima il bordo rimasto a metà, poi quello perso.
        assertEquals("half" to Transition.EXIT, delivered.last())
        assertEquals(3, delivered.size)
        assertEquals(Transition.EXIT, requireNotNull(state.get(half.id)).lastTransition)
        assertEquals(halfPrint, requireNotNull(state.get(half.id)).approvalFingerprint)
    }

    /** Il bordo lasciato a metà si consegna, ma dopo un riavvio con posizione ignota lo stato resta sconosciuto. */
    @Test
    fun `a half delivered edge is delivered and then forgotten when the position is unknown`() = runTest {
        val rule = rule("home")
        val state = MemoryGeofenceStateStore().apply {
            prepare(GeofenceRegistration.from(rule))
            activate(rule.id, rule.approvalFingerprint!!)
            beginTransition(rule.id, rule.approvalFingerprint!!, Transition.ENTER)
        }
        val envelopes = mutableListOf<TriggerEnvelope>()
        val report = GeofenceCoordinator(
            RulesStore(listOf(rule)),
            state,
            RecordingBackend(),
            CurrentLocationProvider { null },
            GeofenceEventIngress(state, GeofenceEventDispatcher { envelopes += it }),
        ).reconcile(recreateOsRegistrations = true)
        assertEquals(listOf(rule.id), report.recovered)
        assertEquals(listOf(rule.id), report.markedUnknown)
        assertEquals(1, envelopes.size)
        assertNull(requireNotNull(state.get(rule.id)).lastTransition)
    }

    // --- B8 (0.7.2): un riavvio del solo processo non dimentica lo stato ------------------------

    @Test
    fun `a plain process restart keeps the known state even with an unreadable position`() = runTest {
        val rule = rule("home")
        val fingerprint = requireNotNull(rule.approvalFingerprint)
        val state = persistedState(rule, Transition.ENTER)
        val envelopes = mutableListOf<TriggerEnvelope>()
        val ingress = GeofenceEventIngress(state, GeofenceEventDispatcher { envelopes += it })
        var reads = 0
        val continuity = FakeContinuity(lapsed = false)

        val report = GeofenceCoordinator(
            RulesStore(listOf(rule)),
            state,
            RecordingBackend(),
            CurrentLocationProvider { reads += 1; null },
            ingress,
            continuity,
        ).reconcile(recreateOsRegistrations = true)

        assertEquals(listOf(rule.id), report.registered, "la registrazione OS si ricrea comunque")
        assertEquals(emptyList(), report.markedUnknown)
        assertEquals(0, reads, "nessuna lettura di posizione: i bordi non sono andati persi")
        // L'ENTER iniziale della ri-registrazione resta un doppione: «arrivato a casa» non riscatta.
        assertFalse(ingress.onTransition(rule.id, fingerprint, Transition.ENTER))
        assertEquals(emptyList(), envelopes)
    }

    @Test
    fun `after a reboot the state is forgotten once and continuity is restored`() = runTest {
        val rule = rule("home")
        val state = persistedState(rule, Transition.ENTER)
        val continuity = FakeContinuity(lapsed = true)
        val coordinator = GeofenceCoordinator(
            RulesStore(listOf(rule)),
            state,
            RecordingBackend(),
            CurrentLocationProvider { null },
            GeofenceEventIngress(state, GeofenceEventDispatcher { }),
            continuity,
        )

        assertEquals(listOf(rule.id), coordinator.reconcile(recreateOsRegistrations = true).markedUnknown)
        assertEquals(1, continuity.marks)

        // Un secondo reconcile di ricreazione nello stesso avvio (BOOT dopo APP_START) non ridimentica.
        state.beginTransition(rule.id, requireNotNull(rule.approvalFingerprint), Transition.ENTER)!!.also {
            state.completeTransition(rule.id, requireNotNull(rule.approvalFingerprint), it.sequence)
        }
        assertEquals(emptyList(), coordinator.reconcile(recreateOsRegistrations = true).markedUnknown)
        assertEquals(Transition.ENTER, requireNotNull(state.get(rule.id)).lastTransition)
    }

    @Test
    fun `a failed registration keeps continuity lapsed for the next start`() = runTest {
        val rule = rule("home")
        val continuity = FakeContinuity(lapsed = true)

        GeofenceCoordinator(
            RulesStore(listOf(rule)),
            persistedState(rule, Transition.ENTER),
            RecordingBackend(failRegister = true),
            CurrentLocationProvider { null },
            null,
            continuity,
        ).reconcile(recreateOsRegistrations = true)

        assertEquals(0, continuity.marks)
        assertTrue(continuity.lapsed)
    }

    @Test
    fun `with a known inside state a repeated enter stays a duplicate`() = runTest {
        // Controprova del dedup: con lo stato noto «dentro» un secondo ENTER viene scartato.
        val rule = rule("home")
        val fingerprint = requireNotNull(rule.approvalFingerprint)
        val state = persistedState(rule, Transition.ENTER)
        val envelopes = mutableListOf<TriggerEnvelope>()
        val ingress = GeofenceEventIngress(state, GeofenceEventDispatcher { envelopes += it })

        assertFalse(ingress.onTransition(rule.id, fingerprint, Transition.ENTER))
        assertEquals(emptyList(), envelopes)
    }

    @Test
    fun `reboot forgets the known state also when the position provider fails or is invalid`() = runTest {
        val failing = CurrentLocationProvider { error("location unavailable") }
        val invalid = CurrentLocationProvider { DeviceLocation(0.0, 0.0) }
        listOf(failing, invalid).forEachIndexed { index, provider ->
            val rule = rule("home-$index")
            val state = persistedState(rule, Transition.EXIT)

            val report = GeofenceCoordinator(
                RulesStore(listOf(rule)),
                state,
                RecordingBackend(),
                provider,
                GeofenceEventIngress(state, GeofenceEventDispatcher { }),
            ).reconcile(recreateOsRegistrations = true)

            assertEquals(listOf(rule.id), report.markedUnknown)
            assertNull(requireNotNull(state.get(rule.id)).lastTransition)
        }
    }

    @Test
    fun `a readable position keeps the known state`() = runTest {
        val rule = rule("home")
        val state = persistedState(rule, Transition.ENTER)
        // A pochi metri dal centro: coerente con «dentro», nessun bordo da recuperare.
        val current = CurrentLocationProvider { DeviceLocation(45.0001, 9.0) }

        val report = GeofenceCoordinator(
            RulesStore(listOf(rule)),
            state,
            RecordingBackend(),
            current,
            GeofenceEventIngress(state, GeofenceEventDispatcher { }),
        ).reconcile(recreateOsRegistrations = true)

        assertEquals(emptyList(), report.markedUnknown)
        assertEquals(Transition.ENTER, requireNotNull(state.get(rule.id)).lastTransition)
    }

    @Test
    fun `an ordinary reconcile never reads the position nor forgets the state`() = runTest {
        val rule = rule("home")
        val state = persistedState(rule, Transition.ENTER)
        var reads = 0
        val current = CurrentLocationProvider { reads += 1; null }

        val report = GeofenceCoordinator(
            RulesStore(listOf(rule)),
            state,
            RecordingBackend(),
            current,
            GeofenceEventIngress(state, GeofenceEventDispatcher { }),
        ).reconcile(recreateOsRegistrations = false)

        assertEquals(0, reads)
        assertEquals(emptyList(), report.markedUnknown)
        assertEquals(Transition.ENTER, requireNotNull(state.get(rule.id)).lastTransition)
    }

    @Test
    fun `a rule that never had a known state is not touched and wakes no position read`() = runTest {
        val rule = rule("fresh")
        var reads = 0
        val current = CurrentLocationProvider { reads += 1; null }
        val state = MemoryGeofenceStateStore()

        val report = GeofenceCoordinator(
            RulesStore(listOf(rule)),
            state,
            RecordingBackend(),
            current,
            GeofenceEventIngress(state, GeofenceEventDispatcher { }),
        ).reconcile(recreateOsRegistrations = true)

        assertEquals(0, reads)
        assertEquals(emptyList(), report.markedUnknown)
    }

    @Test
    fun `forgetting the state keeps the transition sequence so event ids stay unique`() = runTest {
        val rule = rule("home")
        val fingerprint = requireNotNull(rule.approvalFingerprint)
        val state = persistedState(rule, Transition.ENTER)
        val sequenceBefore = requireNotNull(state.get(rule.id)).sequence

        state.markUnknown(rule.id, fingerprint)

        val after = requireNotNull(state.get(rule.id))
        assertNull(after.lastTransition)
        assertEquals(sequenceBefore, after.sequence)
        // Revisione diversa: nessun effetto.
        persistedState(rule, Transition.ENTER).let { other ->
            other.markUnknown(rule.id, ApprovalFingerprint("9".repeat(64)))
            assertEquals(Transition.ENTER, requireNotNull(other.get(rule.id)).lastTransition)
        }
    }

    private fun persistedState(rule: Automation, transition: Transition): MemoryGeofenceStateStore {
        val fingerprint = requireNotNull(rule.approvalFingerprint)
        return MemoryGeofenceStateStore().apply {
            prepare(GeofenceRegistration.from(rule))
            activate(rule.id, fingerprint)
            beginTransition(rule.id, fingerprint, transition)!!.also {
                completeTransition(rule.id, fingerprint, it.sequence)
            }
        }
    }

    @Test
    fun `disable or delete unregisters every known stale rule`() = runTest {
        val stale = rule("stale")
        val state = MemoryGeofenceStateStore().apply {
            prepare(GeofenceRegistration.from(stale))
            activate(stale.id, requireNotNull(stale.approvalFingerprint))
        }
        val backend = RecordingBackend()

        val report = GeofenceCoordinator(RulesStore(emptyList()), state, backend).reconcile()

        assertEquals(listOf(stale.id), report.unregistered)
        assertEquals(emptySet(), state.knownIds())
        assertTrue(report.cleanupSucceeded)
    }

    @Test
    fun `bootstrap without a known geofence state never wakes the location provider`() = runTest {
        var locationReads = 0
        val current = CurrentLocationProvider {
            locationReads += 1
            DeviceLocation(45.0, 9.0)
        }
        val ingress = GeofenceEventIngress(MemoryGeofenceStateStore(), GeofenceEventDispatcher { })

        GeofenceCoordinator(
            RulesStore(emptyList()),
            MemoryGeofenceStateStore(),
            RecordingBackend(),
            current,
            ingress,
        ).reconcile(recreateOsRegistrations = true)

        assertEquals(0, locationReads)
    }

    @Test
    fun `a dwell area registers like the others and a backend failure stays fail closed and recoverable`() = runTest {
        // 0.8: DWELL è un'area normale per il sistema; l'attesa la gestisce l'ingress.
        val dwell = rule("dwell", Transition.DWELL)
        val normal = rule("normal")
        val state = MemoryGeofenceStateStore()
        val failedBackend = RecordingBackend(failRegister = true)

        val report = GeofenceCoordinator(
            RulesStore(listOf(dwell, normal)),
            state,
            failedBackend,
        ).reconcile()

        assertEquals(setOf(dwell.id, normal.id), report.failed.toSet())
        assertFalse(requireNotNull(state.get(normal.id)).active)
        assertFalse(requireNotNull(state.get(dwell.id)).active)
        assertEquals(listOf(dwell.id, normal.id), failedBackend.registered.map { it.automationId })
    }

    @Test
    fun `cancellation from backend is never converted into ordinary registration failure`() = runTest {
        val rule = rule("cancel")
        val backend = object : GeofenceBackend {
            override fun register(registration: GeofenceRegistration) {
                throw CancellationException("stop")
            }

            override fun unregister(automationId: AutomationId) = Unit
        }

        assertFailsWith<CancellationException> {
            GeofenceCoordinator(RulesStore(listOf(rule)), MemoryGeofenceStateStore(), backend)
                .reconcile()
        }
    }

    private fun rule(id: String, transition: Transition = Transition.EXIT): Automation {
        val unsigned = Automation(
            id = AutomationId(id),
            name = id,
            createdBy = CreatedBy.USER,
            status = AutomationStatus.ARMED,
            enabled = true,
            trigger = Trigger.Geofence(45.0, 9.0, 150.0, transition),
            actions = listOf(Action.SetWifi(false)),
        )
        return unsigned.copy(approvalFingerprint = ApprovalFingerprints.of(unsigned))
    }
}

private class FakeContinuity(var lapsed: Boolean) : GeofenceContinuity {
    var marks = 0
    override fun registrationsMayHaveLapsed(): Boolean = lapsed
    override fun markRegistered() {
        marks += 1
        lapsed = false
    }
}

private class RecordingBackend(
    private val failRegister: Boolean = false,
) : GeofenceBackend {
    val registered = mutableListOf<GeofenceRegistration>()
    val unregistered = mutableListOf<AutomationId>()

    override fun register(registration: GeofenceRegistration) {
        registered += registration
        if (failRegister) error("register failed")
    }

    override fun unregister(automationId: AutomationId) {
        unregistered += automationId
    }
}

private class RulesStore(private val rules: List<Automation>) : AutomationStore {
    override suspend fun get(id: AutomationId): Automation? = rules.firstOrNull { it.id == id }
    override suspend fun all(): List<Automation> = rules
    override fun observeAll(): Flow<List<Automation>> = flowOf(rules)
    override suspend fun armed(): List<Automation> = rules.filter {
        it.status == AutomationStatus.ARMED && it.enabled
    }
    override suspend fun delete(id: AutomationId) = Unit
    override suspend fun disable(id: AutomationId) = Unit
    override suspend fun disableIfApproved(id: AutomationId, fingerprint: ApprovalFingerprint) = false
    override suspend fun enableIfApproved(id: AutomationId, fingerprint: ApprovalFingerprint) = false
    override suspend fun markNeedsReview(id: AutomationId) = Unit
    override suspend fun markNeedsReviewIfApproved(
        id: AutomationId,
        fingerprint: ApprovalFingerprint,
    ) = false
    override suspend fun claimFire(request: FireClaimRequest): FireClaimResult =
        FireClaimResult.NotEligible
    override suspend fun recordFired(id: AutomationId, atMillis: Long) = Unit
    override suspend fun lastFiredAt(id: AutomationId): Long? = null
}
