package dev.argus.automation

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.argus.device.ForegroundAppSource
import dev.argus.device.StateReader
import dev.argus.device.ParametricStateReader
import dev.argus.device.PublicStateReader
import dev.argus.automation.calendar.CalendarTriggerRuntime
import dev.argus.automation.calendar.NoopCalendarTriggerRuntime
import dev.argus.automation.context.DeviceFactsReader
import dev.argus.automation.connectivity.ConnectivityEventDispatcher
import dev.argus.automation.connectivity.ConnectivityTriggerRuntime
import dev.argus.automation.connectivity.NoopConnectivityTriggerRuntime
import dev.argus.automation.geofence.GeofenceEventDispatcher
import dev.argus.automation.geofence.GeofenceTriggerRuntime
import dev.argus.automation.geofence.NoopGeofenceTriggerRuntime
import dev.argus.automation.foreground.ReceiverWorkLauncher
import dev.argus.automation.power.ExecutionWakeLock
import dev.argus.automation.sensor.NoopSensorTriggerRuntime
import dev.argus.automation.sensor.SensorEventDispatcher
import dev.argus.automation.sensor.SensorTriggerRuntime
import dev.argus.engine.model.ConnMedium
import dev.argus.engine.model.Automation
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.AutomationStatus
import dev.argus.engine.model.ApprovalFingerprint
import dev.argus.engine.model.CapabilityIds
import dev.argus.engine.model.CapabilityRequirements
import dev.argus.engine.model.StoredValue
import dev.argus.engine.model.UserModeSnapshot
import dev.argus.engine.runtime.StoredValueStore
import dev.argus.engine.runtime.UserModeStore
import dev.argus.engine.model.Trigger
import dev.argus.engine.runtime.AuditEvent
import dev.argus.engine.runtime.AuditKind
import dev.argus.engine.runtime.AuditSink
import dev.argus.engine.runtime.AutomationStore
import dev.argus.engine.runtime.DeviceFacts
import dev.argus.engine.runtime.DeviceState
import dev.argus.engine.runtime.Engine
import dev.argus.engine.runtime.NoopAuditSink
import dev.argus.engine.runtime.FireContext
import dev.argus.engine.runtime.FirePolicySnapshotProvider
import dev.argus.engine.runtime.GeoPoint
import dev.argus.engine.runtime.StateReadRequest
import dev.argus.engine.runtime.TriggerEnvelope
import dev.argus.engine.runtime.TriggerEvent
import dev.argus.engine.runtime.TriggerEventId
import dev.argus.shizuku.ShizukuGateway
import dev.argus.shizuku.ShizukuGatewayStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import kotlin.coroutines.resume

/** Legge lo snapshot solo quando l'Engine trova una regola che ne ha davvero bisogno. */
fun interface DeviceStateSnapshotProvider {
    suspend fun current(): DeviceState

    /** Compatibilità per fake/client v1: la produzione override per evitare la lettura globale. */
    suspend fun current(request: StateReadRequest): DeviceState = request.project(current())
}

/**
 * Compone lo stato del device per l'Engine, leggendo solo ciò che la richiesta chiede.
 *
 * Le 8 chiavi di [dev.argus.engine.model.StateKeys] si leggono prima con le API pubbliche di Android
 * ([PublicStateReader]: nessun processo, nessun privilegio), con o senza Shizuku. Lo shell Shizuku
 * resta per ciò che le API pubbliche non danno: l'app in primo piano, i lettori parametrici e le
 * chiavi che il lettore pubblico non ha saputo leggere (per esempio il Bluetooth senza il permesso
 * `BLUETOOTH_CONNECT`). Una chiave che nessuno dei due legge resta assente: mai un valore inventato.
 */
class LazyDeviceStateProvider(
    private val reader: StateReader,
    private val shizukuStatus: () -> ShizukuGatewayStatus,
    private val location: CurrentLocationProvider,
    private val parametricReader: ParametricStateReader? = null,
    private val publicReader: PublicStateReader? = null,
    /**
     * 0.5.0: uno shell privilegiato è disponibile (Shizuku autorizzato o root verificato). `null` =
     * come prima, conta solo `shizukuStatus`.
     */
    private val privilegedReady: (() -> Boolean)? = null,
    /**
     * 0.5.0: app in primo piano da `UsageStatsManager` (permesso permanente). Si usa SOLO quando
     * nessun backend privilegiato è disponibile: con Shizuku attivo il comportamento non cambia.
     */
    private val usageForeground: ForegroundAppSource? = null,
    /** 0.8: connessioni, cuffie e calendario delle condizioni di contesto; null = mai leggibili. */
    private val factsReader: DeviceFactsReader? = null,
    /** 0.8: valori conservati e modalità. `null` = assenti, quindi UNKNOWN (fallisce chiuso). */
    private val persistentState: PersistentStateReader? = null,
) : DeviceStateSnapshotProvider {
    constructor(
        reader: StateReader,
        shizuku: ShizukuGateway,
        location: CurrentLocationProvider,
        parametricReader: ParametricStateReader,
        publicReader: PublicStateReader? = null,
        privilegedReady: (() -> Boolean)? = null,
        usageForeground: ForegroundAppSource? = null,
        factsReader: DeviceFactsReader? = null,
        persistentState: PersistentStateReader? = null,
    ) : this(
        reader,
        shizuku::status,
        location,
        parametricReader,
        publicReader,
        privilegedReady,
        usageForeground,
        factsReader,
        persistentState,
    )

    override suspend fun current(): DeviceState = current(StateReadRequest.LEGACY_GENERATIVE)

    override suspend fun current(request: StateReadRequest): DeviceState {
        if (request.isEmpty) return DeviceState()
        val publicValues = readPublic(request.keys)
        // Solo ciò che le API pubbliche non hanno dato passa dallo shell, e solo con Shizuku autorizzato.
        val privilegedKeys = request.keys - publicValues.keys
        val needsPrivilegedState = privilegedKeys.isNotEmpty() || request.includeForegroundApp ||
            request.queries.isNotEmpty()
        val authorized = needsPrivilegedState && runCatching {
            privilegedReady?.invoke() ?: (shizukuStatus() == ShizukuGatewayStatus.AUTHORIZED)
        }.getOrDefault(false)
        val privilegedRead = if (authorized && (privilegedKeys.isNotEmpty() || request.includeForegroundApp)) {
            try {
                reader.read(privilegedKeys, request.includeForegroundApp)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                DeviceState()
            }
        } else {
            DeviceState()
        }
        // 0.5.0: senza backend privilegiato l'app in primo piano si legge da UsageStatsManager, se il
        // permesso è stato concesso; se non c'è risposta resta assente (UNKNOWN, fallisce chiuso).
        val privileged = if (request.includeForegroundApp && !authorized) {
            val usagePackage = try {
                usageForeground?.current()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
            if (usagePackage != null) privilegedRead.copy(foregroundApp = usagePackage) else privilegedRead
        } else {
            privilegedRead
        }
        val queryValues = if (authorized && request.queries.isNotEmpty()) {
            try {
                parametricReader?.read(request.queries).orEmpty()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                emptyMap()
            }
        } else {
            emptyMap()
        }
        val point = if (request.includeLocation) {
            try {
                location.current()?.takeIf(DeviceLocation::valid)?.let {
                    GeoPoint(it.latitude, it.longitude)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        // 0.8: API pubbliche, senza Shizuku; ciò che non si legge resta null (UNKNOWN).
        val facts = if (request.facts.isNotEmpty()) {
            try {
                factsReader?.read(request.facts) ?: DeviceFacts()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                DeviceFacts()
            }
        } else {
            DeviceFacts()
        }
        return request.project(
            privileged.copy(
                values = publicValues + privileged.values,
                location = point,
                queryValues = queryValues,
                facts = facts,
                stored = persistentState?.stored(request.storedKeys).orEmpty(),
                userMode = if (request.includeUserMode) persistentState?.userMode() else null,
            ),
        )
    }

    /** Lettura pubblica delle sole chiavi richieste; qualunque errore equivale a «non leggibile». */
    private fun readPublic(keys: Set<String>): Map<String, String> {
        val publicReader = publicReader ?: return emptyMap()
        if (keys.isEmpty()) return emptyMap()
        return try {
            publicReader.read(keys)
        } catch (_: Exception) {
            emptyMap()
        }
    }
}

/**
 * 0.8: lettura di valori conservati e modalità per lo snapshot dell'Engine. Un errore del database equivale a
 * «non leggibile»: valore assente, quindi UNKNOWN, mai un default.
 */
class PersistentStateReader(
    private val stored: StoredValueStore,
    private val modes: UserModeStore,
) {
    suspend fun stored(keys: Set<String>): Map<String, StoredValue> {
        if (keys.isEmpty()) return emptyMap()
        return try {
            stored.read(keys)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emptyMap()
        }
    }

    suspend fun userMode(): UserModeSnapshot? = try {
        modes.snapshot()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }
}

/**
 * Cornice comune di ogni dispatch verso l'Engine. Il dispatch esegue l'intero programma della
 * regola, anche con attese di ore, quindi:
 * - gira dentro [ExecutionWakeLock.holding] (B19): a schermo spento il processore non dorme finché
 *   la regola lavora; le attese lunghe rilasciano la propria quota ([WakeAwarePause]);
 * - conta i dispatch in corso, così la pulizia periodica non parte mentre un programma lungo è
 *   ancora in esecuzione (la manutenzione marcherebbe come interrotta un'esecuzione viva);
 * - a fine dispatch chiama [onDispatchEnd] (la pulizia periodica, B28), che non deve bloccarlo.
 */
class DispatchFrame(
    private val wakeLock: ExecutionWakeLock = ExecutionWakeLock.NONE,
    private val onDispatchEnd: () -> Unit = {},
) {
    private val inFlight = java.util.concurrent.atomic.AtomicInteger()

    /** `true` se nessun dispatch è in corso nel processo. */
    val idle: Boolean
        get() = inFlight.get() == 0

    suspend fun <T> run(block: suspend () -> T): T {
        inFlight.incrementAndGet()
        try {
            return wakeLock.holding(block)
        } finally {
            inFlight.decrementAndGet()
            try {
                onDispatchEnd()
            } catch (_: RuntimeException) {
                // La pulizia periodica non deve mai cambiare l'esito di un dispatch.
            }
        }
    }

    companion object {
        val NONE = DispatchFrame()
    }
}

class EngineTimeEventDispatcher(
    private val engine: Engine,
    private val state: LazyDeviceStateProvider,
    private val frame: DispatchFrame = DispatchFrame.NONE,
) : TimeEventDispatcher {
    override suspend fun dispatch(envelope: TriggerEnvelope) {
        frame.run { engine.onTrigger(envelope) { request -> state.current(request) } }
    }
}

/** Dispatcher del trigger immediato: fira on-arm, senza scheduling OS. Mirror di [TimeEventDispatcher]. */
fun interface ImmediateEventDispatcher {
    suspend fun dispatch(envelope: TriggerEnvelope)
}

class EngineImmediateEventDispatcher(
    private val engine: Engine,
    private val state: LazyDeviceStateProvider,
    private val frame: DispatchFrame = DispatchFrame.NONE,
) : ImmediateEventDispatcher {
    override suspend fun dispatch(envelope: TriggerEnvelope) {
        frame.run { engine.onTrigger(envelope) { request -> state.current(request) } }
    }
}

fun interface NotificationEventDispatcher {
    suspend fun dispatch(envelope: TriggerEnvelope)
}

class EngineNotificationEventDispatcher(
    private val engine: Engine,
    private val state: DeviceStateSnapshotProvider,
    private val frame: DispatchFrame = DispatchFrame.NONE,
) : NotificationEventDispatcher {
    override suspend fun dispatch(envelope: TriggerEnvelope) {
        frame.run { engine.onTrigger(envelope) { request -> state.current(request) } }
    }
}

/** Stesso pattern per la telefonia (P2-2): l'engine matcha, deduplica e decide da solo. */
class EnginePhoneEventDispatcher(
    private val engine: Engine,
    private val state: DeviceStateSnapshotProvider,
    private val frame: DispatchFrame = DispatchFrame.NONE,
) : dev.argus.automation.phone.PhoneEventDispatcher {
    override suspend fun dispatch(envelope: TriggerEnvelope) {
        frame.run { engine.onTrigger(envelope) { request -> state.current(request) } }
    }
}

class EngineConnectivityEventDispatcher(
    private val engine: Engine,
    private val state: DeviceStateSnapshotProvider,
    private val frame: DispatchFrame = DispatchFrame.NONE,
) : ConnectivityEventDispatcher {
    override suspend fun dispatch(envelope: TriggerEnvelope) {
        frame.run { engine.onTrigger(envelope) { request -> state.current(request) } }
    }
}

class EngineGeofenceEventDispatcher(
    private val engine: Engine,
    private val state: DeviceStateSnapshotProvider,
    private val frame: DispatchFrame = DispatchFrame.NONE,
) : GeofenceEventDispatcher {
    override suspend fun dispatch(envelope: TriggerEnvelope) {
        frame.run { engine.onTrigger(envelope) { request -> state.current(request) } }
    }
}

class EngineSensorEventDispatcher(
    private val engine: Engine,
    private val state: DeviceStateSnapshotProvider,
    private val frame: DispatchFrame = DispatchFrame.NONE,
) : SensorEventDispatcher {
    override suspend fun dispatch(envelope: TriggerEnvelope) {
        frame.run { engine.onTrigger(envelope) { request -> state.current(request) } }
    }
}

/**
 * Registrar per-trigger senza service persistente: Time registra presso AlarmManager tramite il
 * coordinator; Notification non ha una registrazione OS per-rule e richiede soltanto il grant
 * globale del listener più lo snapshot persistito ARMED. Ogni altro trigger resta fail-closed.
 */
class AndroidArmedAutomationRegistrar(
    private val coordinator: TimeAlarmCoordinator,
    private val store: AutomationStore,
    private val snapshots: FirePolicySnapshotProvider,
    private val connectivity: ConnectivityTriggerRuntime = NoopConnectivityTriggerRuntime,
    private val geofence: GeofenceTriggerRuntime = NoopGeofenceTriggerRuntime,
    private val sensor: SensorTriggerRuntime = NoopSensorTriggerRuntime,
    // Il trigger immediato non registra nulla presso l'OS: fira on-arm dispatchando subito al motore.
    private val immediateDispatcher: ImmediateEventDispatcher = ImmediateEventDispatcher { },
    // Clock iniettabile per un id univoco per-arm (un RE-ARM ri-fira, niente dedup permanente).
    private val now: () -> java.time.Instant = java.time.Instant::now,
    private val audit: AuditSink = NoopAuditSink,
    private val oneShotConsumptions: OneShotConsumptionRegistry = NoopOneShotConsumptionRegistry,
    /** Production: sgancia il fire immediato dalla coroutine UI e ne possiede la durata via FGS. */
    private val foregroundLauncher: ReceiverWorkLauncher? = null,
    /** 0.8: sveglie per regola del trigger `calendar_event`. */
    private val calendar: CalendarTriggerRuntime = NoopCalendarTriggerRuntime,
    /** 0.8: le sveglie di fine delle regole-intervallo (orario o prossima sveglia come trigger di fine). */
    private val exitTimeAlarms: TimeAlarmCoordinator? = null,
    /** 0.8: before the coordinator may recover a due alarm, what the rules did before the first unlock is in the Log. */
    private val beforeTimeReconcile: suspend () -> Unit = {},
) : ArmedAutomationRegistrar {
    /**
     * 0.8: una regola-intervallo è armata solo se anche la sua FINE è registrata: un intervallo che non può finire
     * lascerebbe i valori cambiati. Il trigger di fine non è mai immediato né manuale (validator).
     */
    override suspend fun register(automation: Automation): Boolean {
        if (!register(automation, automation.trigger)) return false
        val end = automation.exit?.trigger ?: return true
        return when (end) {
            is Trigger.Immediate, is Trigger.Manual -> false
            else -> register(automation, end)
        }
    }

    private suspend fun register(automation: Automation, trigger: Trigger): Boolean = when (trigger) {
        is Trigger.Time -> registerTime(automation)
        is Trigger.Immediate -> registerImmediate(automation)
        is Trigger.Notification -> registerNotification(automation)
        // I receiver manifest sono sempre attivi: la registrazione OS è il grant runtime
        // stesso, verificato qui con la capability granulare dell'evento (sms vs call).
        is Trigger.PhoneState -> registerBroadcastBacked(automation, trigger)
        is Trigger.Connectivity -> registerConnectivity(automation, trigger)
        is Trigger.Geofence -> registerGeofence(automation, trigger)
        is Trigger.Sensor -> registerSensor(automation, trigger)
        // 0.4.1: eventi di sistema senza Shizuku, registrati dalla sentinella condivisa.
        is Trigger.Screen, is Trigger.Battery, is Trigger.AudioOutput, is Trigger.ModeChanged,
        is Trigger.Media,
        // 0.5.1: app aperta/chiusa, letta dalla sentinella condivisa (serve l'accesso ai dati di utilizzo).
        is Trigger.AppEvent,
        -> registerDeviceEvent(automation, trigger)
        // 0.4.1: avvio manuale. Nessuna registrazione OS: parte solo da un gesto dell'utente. Basta che
        // la capability sia pubblicata e che la regola sia davvero armata nello store.
        is Trigger.Manual -> registerBroadcastBacked(automation, trigger)
        // 0.8 scaffold: nessuna sorgente ancora (il validator li rifiuta con not_available_yet). Chi
        // implementa un trigger registra qui la sua sorgente al posto di `false`.
        is Trigger.CalendarEvent -> registerCalendar(automation, trigger)

        // 0.8: il tag arriva dal trampolino NFC (receiver del sistema, sempre attivo): basta che la capability
        // sia pubblicata (telefono con NFC) e che la regola sia armata. Niente da tenere acceso.
        is Trigger.NfcTag -> registerBroadcastBacked(automation, trigger)

        // 0.8: la prossima sveglia passa dallo stesso coordinatore delle regole a orario.
        is Trigger.NextAlarm -> registerTime(automation)

        // 0.8: tempo d'uso di un'app, letto dalla sentinella condivisa come app_event.
        is Trigger.AppUsage -> registerDeviceEvent(automation, trigger)

        // 0.8: la sorgente è UserModeSwitcher (schermata, riquadro, widget, set_user_mode): nessuna
        // registrazione OS, come l'avvio manuale.
        is Trigger.UserModeChanged -> registerBroadcastBacked(automation, trigger)

        // 0.8: l'intent di un'altra app arriva al receiver dinamico della sentinella condivisa.
        is Trigger.IntentReceived -> registerDeviceEvent(automation, trigger)
    }

    /** Orari e prossima sveglia: i due coordinatori (inizio e fine) si riallineano insieme. */
    private suspend fun registerTime(automation: Automation): Boolean = try {
        beforeTimeReconcile()
        val report = coordinator.reconcile(ReconcileReason.CAPABILITY_CHANGED)
        val exitReport = exitTimeAlarms?.reconcile(ReconcileReason.CAPABILITY_CHANGED)
        val persisted = store.get(automation.id)
        automation.id !in report.failed && automation.id !in exitReport?.failed.orEmpty() &&
            persisted?.status == AutomationStatus.ARMED && persisted.enabled
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        false
    }

    /**
     * Trigger immediato: nessuna registrazione OS. All'arm dispatcha subito un [TriggerEvent.ImmediateFired]
     * al motore (che esegue le azioni), poi consuma la regola one-shot disabilitandola come un time
     * one-shot dopo il fire. L'id include il timestamp corrente così un RE-ARM ri-fira senza dedup.
     */
    private suspend fun registerImmediate(automation: Automation): Boolean {
        return try {
            val fingerprint = automation.approvalFingerprint ?: return false
            val persisted = store.get(automation.id)
            if (persisted?.status != AutomationStatus.ARMED || !persisted.enabled) return false
            val envelope = TriggerEnvelope(
                id = TriggerEventId("immediate:${fingerprint.value}:${now().toEpochMilli()}"),
                event = TriggerEvent.ImmediateFired(automation.id, fingerprint),
            )
            val launcher = foregroundLauncher
            if (launcher == null) {
                // Percorso sincrono conservato per test/fake e caller non Android.
                dispatchAndConsumeImmediate(automation, fingerprint, envelope)
            } else {
                launcher.launch("immediate", automation.id) {
                    try {
                        dispatchAndConsumeImmediate(automation, fingerprint, envelope)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        // Il register è già tornato: rendere visibile il guasto senza rieseguire
                        // automaticamente un one-shot di cui non conosciamo l'esito.
                        recordLifecycle(automation.id, AuditKind.ERROR, "immediate_dispatch_failed")
                    }
                }
            }
            true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun dispatchAndConsumeImmediate(
        automation: Automation,
        fingerprint: ApprovalFingerprint,
        envelope: TriggerEnvelope,
    ) {
        immediateDispatcher.dispatch(envelope)
        // Consuma la regola one-shot solo dopo il completamento reale del programma.
        val attempt = oneShotConsumptions.begin(envelope.id)
        var consumed = false
        try {
            consumed = store.disableIfApproved(automation.id, fingerprint)
        } finally {
            attempt.complete(consumed)
        }
        if (consumed) {
            recordLifecycle(automation.id, AuditKind.RULE_DISABLED, "one_shot_consumed")
        }
    }

    private suspend fun registerNotification(automation: Automation): Boolean = try {
        val snapshot = snapshots.current()
        val persisted = store.get(automation.id)
        CapabilityIds.TRIGGER_NOTIFICATION in snapshot.availableCapabilities &&
            persisted?.status == AutomationStatus.ARMED && persisted.enabled
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        false
    }

    private suspend fun registerBroadcastBacked(automation: Automation, trigger: Trigger): Boolean = try {
        val snapshot = snapshots.current()
        val persisted = store.get(automation.id)
        val required = CapabilityRequirements.derive(trigger, emptyList())
        required.all { it in snapshot.availableCapabilities } &&
            persisted?.status == AutomationStatus.ARMED && persisted.enabled
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        false
    }

    private suspend fun registerConnectivity(automation: Automation, trigger: Trigger.Connectivity): Boolean {
        if (!registerBroadcastBacked(automation, trigger)) return false
        val medium = trigger.medium
        if (medium == ConnMedium.BT) return true
        return try {
            val report = connectivity.reconcile()
            report.active && automation.id in report.requiredBy && automation.id !in report.failed
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Schermo, batteria, uscita audio, modalità, riproduzione: stessa strada del Wi-Fi. La capability
     * del trigger deve essere pubblicata, poi il reconcile della sentinella accende il servizio e
     * registra la sorgente. Armata solo se la sentinella è davvero attiva.
     */
    private suspend fun registerDeviceEvent(automation: Automation, trigger: Trigger): Boolean {
        if (!registerBroadcastBacked(automation, trigger)) return false
        return try {
            val report = connectivity.reconcile()
            report.active && automation.id in report.requiredBy && automation.id !in report.failed
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun registerGeofence(automation: Automation, trigger: Trigger): Boolean {
        if (!registerBroadcastBacked(automation, trigger)) return false
        return try {
            val report = geofence.reconcile(recreateOsRegistrations = false)
            automation.id in report.requiredBy && automation.id !in report.failed
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun registerSensor(automation: Automation, trigger: Trigger): Boolean {
        // Il pre-check verifica la capability granulare `trigger.sensor.<kind>`, pubblicata dal
        // probe solo quando hardware, grant e backend collegato coincidono.
        if (!registerBroadcastBacked(automation, trigger)) return false
        return try {
            val report = sensor.reconcile()
            automation.id in report.requiredBy &&
                automation.id !in report.needsReview &&
                automation.id !in report.failed
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 0.8, calendario: capability pubblicata (permesso `READ_CALENDAR`), poi il reconcile legge il
     * calendario e programma la prossima istanza. Armata solo se il calendario si è letto davvero.
     */
    private suspend fun registerCalendar(automation: Automation, trigger: Trigger): Boolean {
        if (!registerBroadcastBacked(automation, trigger)) return false
        return try {
            val report = calendar.reconcile()
            automation.id in report.requiredBy && automation.id !in report.failed
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun recordLifecycle(
        automationId: AutomationId,
        kind: AuditKind,
        reason: String,
    ) {
        try {
            audit.record(
                AuditEvent(
                    automationId,
                    kind,
                    now().toEpochMilli(),
                    detail = reason,
                ),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Il logging non deve cambiare l'esito della registrazione.
        }
    }
}

/** Posizione one-shot, senza cache e senza inventare coordinate in assenza di grant/provider. */
class FrameworkCurrentLocationProvider(context: Context) : CurrentLocationProvider {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(LocationManager::class.java)
    private val directExecutor = Executor(Runnable::run)

    override suspend fun current(): DeviceLocation? = withTimeoutOrNull(LOCATION_TIMEOUT_MILLIS) {
        val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = granted(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (!fine && !coarse) return@withTimeoutOrNull null
        val provider = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                manager.hasProvider(LocationManager.FUSED_PROVIDER) &&
                manager.isProviderEnabled(LocationManager.FUSED_PROVIDER) ->
                LocationManager.FUSED_PROVIDER
            manager.hasProviderCompat(LocationManager.NETWORK_PROVIDER) &&
                manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ->
                LocationManager.NETWORK_PROVIDER
            fine && manager.hasProviderCompat(LocationManager.GPS_PROVIDER) &&
                manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ->
                LocationManager.GPS_PROVIDER
            else -> return@withTimeoutOrNull null
        }
        suspendCancellableCoroutine { continuation ->
            val cancellation = android.os.CancellationSignal()
            continuation.invokeOnCancellation { cancellation.cancel() }
            try {
                manager.getCurrentLocation(provider, cancellation, directExecutor) { location ->
                    if (continuation.isActive) {
                        continuation.resume(
                            location?.let {
                                DeviceLocation(
                                    latitude = it.latitude,
                                    longitude = it.longitude,
                                    horizontalAccuracyMeters = it.accuracy
                                        .takeIf { accuracy ->
                                            it.hasAccuracy() && accuracy.isFinite() && accuracy >= 0f
                                        }
                                        ?.toDouble(),
                                    ageMillis = (
                                        SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos
                                        ).coerceAtLeast(0L) / 1_000_000L,
                                )
                            }
                                ?.takeIf(DeviceLocation::valid),
                        )
                    }
                }
            } catch (error: SecurityException) {
                if (continuation.isActive) continuation.resume(null)
            } catch (error: RuntimeException) {
                if (continuation.isActive) continuation.resume(null)
            }
        }
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    private fun LocationManager.hasProviderCompat(provider: String): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hasProvider(provider)
        } else {
            provider in allProviders
        }

    private companion object {
        const val LOCATION_TIMEOUT_MILLIS = 15_000L
    }
}

/**
 * Id della notifica, unico per esecuzione E azione (B24). `executionId.hashCode()` da solo faceva
 * sovrascrivere fra loro le notifiche della stessa regola: due `show_notification`, oppure una
 * normale e una generata dall'AI, ne mostravano una sola e senza suono (`setOnlyAlertOnce`). Il
 * percorso dell'azione (`1`, `2`, `3.then.1`, `4.while[2].1`…) le distingue: anche un'azione
 * `invoke_llm` che notifica ha un percorso proprio. La stessa azione nello stesso ciclo, alla stessa
 * iterazione, ripubblica lo stesso id.
 */
internal fun notificationId(context: FireContext): Int =
    "${context.executionId.value}#${context.actionPath}".hashCode()

class AndroidAutomationNotifier(context: Context) : AutomationNotifier {
    private val appContext = context.applicationContext
    private val manager = NotificationManagerCompat.from(appContext)

    init {
        ensureChannel()
    }

    fun ensureChannel() {
        appContext.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                appContext.getString(R.string.argus_automation_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = appContext.getString(
                    R.string.argus_automation_channel_description,
                )
            },
        )
    }

    override suspend fun show(title: String, text: String, context: FireContext) {
        check(canPost()) { "notification_permission_unavailable" }
        val contentIntent = appContext.packageManager
            .getLaunchIntentForPackage(appContext.packageName)
            ?.let { intent ->
                PendingIntent.getActivity(
                    appContext,
                    0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
        val safeTitle = title.take(MAX_TITLE_CHARS)
        val safeText = text.take(MAX_TEXT_CHARS)
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_argus_notification)
            .setContentTitle(safeTitle)
            .setContentText(safeText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(safeText))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(contentIntent)
            .build()
        try {
            manager.notify(notificationId(context), notification)
        } catch (error: SecurityException) {
            throw IllegalStateException("notification_permission_unavailable", error)
        }
    }

    private fun canPost(): Boolean = (
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        ) && manager.areNotificationsEnabled()

    private companion object {
        const val CHANNEL_ID = "argus_automations"
        const val MAX_TITLE_CHARS = 160
        const val MAX_TEXT_CHARS = 4_096
    }
}
