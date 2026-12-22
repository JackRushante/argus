package dev.argus.automation.connectivity

import dev.argus.automation.triggers.DeviceEventDemand
import dev.argus.automation.triggers.AppUsageWatch
import dev.argus.automation.triggers.IntentWatch
import dev.argus.automation.triggers.deviceEventSource
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.ConnMedium
import dev.argus.engine.model.Trigger
import dev.argus.engine.model.listenedTrigger
import dev.argus.engine.model.listenedTriggers
import dev.argus.engine.runtime.AuditEvent
import dev.argus.engine.runtime.AuditKind
import dev.argus.engine.runtime.AuditSink
import dev.argus.engine.runtime.AutomationStore
import dev.argus.engine.runtime.NoopAuditSink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ConnectivityReconcileReport(
    val requiredBy: List<AutomationId>,
    val active: Boolean,
    val failed: List<AutomationId> = emptyList(),
    val cleanupSucceeded: Boolean = true,
)

fun interface ConnectivityTriggerRuntime {
    suspend fun reconcile(): ConnectivityReconcileReport
}

object NoopConnectivityTriggerRuntime : ConnectivityTriggerRuntime {
    override suspend fun reconcile() = ConnectivityReconcileReport(emptyList(), active = false)
}

interface ConnectivitySentinelBackend {
    suspend fun start(): Boolean
    suspend fun stop(): Boolean
}

/**
 * Avviso all'utente quando il servizio in primo piano non può partire (Android 12+ lo nega se
 * l'app è in background): le regole Wi-Fi e alimentazione restano ferme fino alla riapertura
 * dell'app. [show] e [clear] sono idempotenti.
 */
interface ForegroundDeniedNotice {
    fun show()
    fun clear()
}

object NoopForegroundDeniedNotice : ForegroundDeniedNotice {
    override fun show() = Unit
    override fun clear() = Unit
}

/** Motivo del Log per le regole connettività ferme perché il servizio è stato negato (B20). */
internal const val FOREGROUND_SERVICE_DENIED_REASON = "foreground_service_denied"

/**
 * Accende un'unica sentinella condivisa solo per i medium non manifest-safe: Wi-Fi e POWER, e dalla
 * 0.4.1 per i trigger di sistema senza Shizuku (schermo, batteria, uscita audio, modalità,
 * riproduzione), la cui domanda viene pubblicata in [deviceEvents] a ogni reconcile.
 *
 * Se la sentinella non parte (`start()` falso) le regole restano spente: lo si dice in due modi,
 * UNA volta per episodio e non a ogni tentativo. Un audit `SCHEDULING_FAILED` per ogni regola
 * connettività armata e una notifica «apri Argus per riattivarle». L'episodio finisce quando la
 * sentinella riparte (o non serve più): la notifica viene rimossa. Il riavvio dal primo piano c'è
 * già, perché `onForeground` riconcilia.
 */
class ConnectivitySentinelCoordinator(
    private val store: AutomationStore,
    private val backend: ConnectivitySentinelBackend,
    private val audit: AuditSink = NoopAuditSink,
    private val notice: ForegroundDeniedNotice = NoopForegroundDeniedNotice,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val deviceEvents: DeviceEventDemand = DeviceEventDemand(),
) : ConnectivityTriggerRuntime {
    private val mutex = Mutex()

    /** Regole già tracciate nell'episodio di rifiuto in corso; vuoto fuori da un episodio. */
    private val auditedInEpisode = mutableSetOf<AutomationId>()
    private var noticeShown = false

    override suspend fun reconcile(): ConnectivityReconcileReport = mutex.withLock {
        val armed = store.armed()
        // Prima di avviare il servizio: alla creazione legge già la domanda corrente.
        // Prima dei package: chi registra la sorgente app legge già l'insieme aggiornato.
        // 0.8: ogni sorgente ascolta anche i trigger di fine delle regole-intervallo.
        deviceEvents.updateAppPackages(
            armed.flatMapTo(linkedSetOf()) { rule -> rule.listenedTriggers.mapNotNull { (it as? Trigger.AppEvent)?.pkg } },
        )
        // 0.8: regole app_usage con la loro impronta (il giorno dello scatto è legato alla revisione). Una regola ha
        // al più un app_usage, d'inizio o di fine (validator).
        deviceEvents.updateAppUsage(
            armed.mapNotNull { automation ->
                val trigger = automation.listenedTrigger<Trigger.AppUsage>() ?: return@mapNotNull null
                val fingerprint = automation.approvalFingerprint ?: return@mapNotNull null
                AppUsageWatch(automation.id, fingerprint, trigger.pkg, trigger.minutes, ends = automation.trigger !is Trigger.AppUsage)
            },
        )
        // 0.8: gli intent attesi, prima delle sorgenti: chi registra il receiver legge già l'insieme aggiornato.
        deviceEvents.updateIntentWatches(
            armed.flatMapTo(linkedSetOf()) { rule ->
                rule.listenedTriggers.filterIsInstance<Trigger.IntentReceived>().map { IntentWatch(it.action, it.extraKey) }
            },
        )
        deviceEvents.update(
            armed.flatMapTo(linkedSetOf()) { rule -> rule.listenedTriggers.mapNotNull { it.deviceEventSource() } },
        )
        val required = armed
            .filter { automation ->
                automation.listenedTriggers.any { trigger ->
                    val medium = (trigger as? Trigger.Connectivity)?.medium
                    medium == ConnMedium.WIFI || medium == ConnMedium.POWER || trigger.deviceEventSource() != null
                }
            }
            .map { it.id }
            .sortedBy { it.value }

        if (required.isEmpty()) {
            val stopped = backend.stop()
            endEpisode()
            return@withLock ConnectivityReconcileReport(
                requiredBy = emptyList(),
                active = !stopped,
                cleanupSucceeded = stopped,
            )
        }

        val started = backend.start()
        if (started) {
            endEpisode()
        } else {
            reportDenied(required)
        }
        ConnectivityReconcileReport(
            requiredBy = required,
            active = started,
            failed = if (started) emptyList() else required,
        )
    }

    private fun endEpisode() {
        auditedInEpisode.clear()
        noticeShown = false
        // Sempre, anche senza un episodio in memoria: la notifica può venire da un processo
        // precedente e non deve restare appesa dopo che il servizio è ripartito.
        try {
            notice.clear()
        } catch (_: RuntimeException) {
            // La notifica non deve cambiare l'esito del reconcile.
        }
    }

    private suspend fun reportDenied(required: List<AutomationId>) {
        required.filter { it !in auditedInEpisode }.forEach { id ->
            recordDenied(id)
            auditedInEpisode += id
        }
        if (!noticeShown) {
            noticeShown = true
            try {
                notice.show()
            } catch (_: RuntimeException) {
                // Un avviso non mostrabile non cambia l'esito: il Log resta la traccia.
            }
        }
    }

    private suspend fun recordDenied(id: AutomationId) {
        try {
            audit.record(
                AuditEvent(
                    id,
                    AuditKind.SCHEDULING_FAILED,
                    nowMillis(),
                    detail = FOREGROUND_SERVICE_DENIED_REASON,
                ),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Il Log non deve cambiare l'esito del reconcile.
        }
    }
}
