package dev.argus.automation.health

import dev.argus.engine.runtime.PendingRestore
import dev.argus.engine.runtime.SpanRestoreAlerts

/**
 * 0.8.2: una regola «finché…» è finita e un valore non è tornato com'era. Una sola notifica per tutti, che sparisce
 * quando non c'è più niente da rimettere. Argus ritenta da solo quando torna ciò che manca o quando si apre l'app.
 */
class SpanRestoreNotifier(
    private val store: HealthAlertStore,
    private val notifier: HealthNotifier,
) : SpanRestoreAlerts {
    override suspend fun update(pending: List<PendingRestore>) {
        if (pending.isEmpty() || !store.enabled.value) notifier.clearValuesNotRestored() else notifier.valuesNotRestored(pending.size)
    }
}
