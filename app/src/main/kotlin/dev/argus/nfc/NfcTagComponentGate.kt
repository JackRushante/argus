package dev.argus.nfc

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.argus.automation.di.ApplicationScope
import dev.argus.engine.model.Automation
import dev.argus.engine.model.AutomationStatus
import dev.argus.engine.model.Trigger
import dev.argus.engine.model.allTriggers
import dev.argus.engine.runtime.AutomationStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

/** Vero se una regola armata aspetta un tag NFC, all'inizio o alla fine. */
internal fun needsNfcTags(rules: List<Automation>): Boolean = rules.any { rule ->
    rule.status == AutomationStatus.ARMED && rule.allTriggers.any { it is Trigger.NfcTag }
}

/**
 * [NfcTagActivity] è spenta di serie, così Argus non si propone per i tag di chi non ha regole NFC: la accende
 * solo una regola NFC armata. La lettura del tag in approvazione usa il reader mode e non passa da lì.
 */
class NfcTagComponentGate @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: AutomationStore,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val started = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            store.observeAll()
                .map(::needsNfcTags)
                .distinctUntilChanged()
                .collect { needed -> runCatching { apply(needed) } }
        }
    }

    private fun apply(enabled: Boolean) {
        context.packageManager.setComponentEnabledSetting(
            ComponentName(context, NfcTagActivity::class.java),
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            PackageManager.DONT_KILL_APP,
        )
    }
}
