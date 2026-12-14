package dev.argus.automation.triggers

import dev.argus.engine.model.ModeKind
import dev.argus.engine.model.Trigger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Sorgenti di eventi di sistema (0.4.1) che la sentinella in primo piano registra SOLO se una
 * regola armata le usa. Il Wi-Fi e l'alimentazione restano gestiti a parte, come prima.
 */
enum class DeviceEventSource {
    SCREEN,
    BATTERY,
    AUDIO_OUTPUT,
    MODE_DND,
    MODE_RINGER,
    MEDIA,

    /** 0.5.1: app aperta/chiusa, letta da `UsageStatsManager` (serve l'accesso ai dati di utilizzo). */
    APP_EVENT,

    /** 0.8: tempo d'uso di oggi di un'app, dagli stessi eventi di utilizzo, solo a schermo acceso. */
    APP_USAGE,

    /** 0.8: intent in broadcast inviati da altre app, un solo receiver per le azioni delle regole armate. */
    INTENT,
}

/** La sorgente di cui ha bisogno il trigger, o `null` se il trigger non passa dalla sentinella. */
fun Trigger.deviceEventSource(): DeviceEventSource? = when (this) {
    is Trigger.Screen -> DeviceEventSource.SCREEN
    is Trigger.Battery -> DeviceEventSource.BATTERY
    is Trigger.AudioOutput -> DeviceEventSource.AUDIO_OUTPUT
    is Trigger.ModeChanged -> when (what) {
        ModeKind.DND -> DeviceEventSource.MODE_DND
        ModeKind.RINGER -> DeviceEventSource.MODE_RINGER
    }
    is Trigger.Media -> DeviceEventSource.MEDIA
    is Trigger.AppEvent -> DeviceEventSource.APP_EVENT
    // 0.8 scaffold: nessuna sorgente della sentinella finché il trigger è spento. Se il trigger passa
    // dalla sentinella, chi lo implementa aggiunge qui la sua DeviceEventSource.
    is Trigger.AppUsage -> DeviceEventSource.APP_USAGE
    is Trigger.UserModeChanged -> null
    is Trigger.NfcTag -> null
    is Trigger.IntentReceived -> DeviceEventSource.INTENT
    else -> null
}

/**
 * Insieme delle sorgenti richieste dalle regole armate. Lo scrive il coordinator della sentinella
 * a ogni reconcile; lo legge il servizio, che registra e rimuove i receiver di conseguenza (anche
 * a servizio già acceso per il Wi-Fi). Un solo valore, sempre l'insieme corrente.
 */
class DeviceEventDemand {
    private val required = MutableStateFlow<Set<DeviceEventSource>>(emptySet())
    private val apps = MutableStateFlow<Set<String>>(emptySet())
    private val usage = MutableStateFlow<List<AppUsageWatch>>(emptyList())
    private val intents = MutableStateFlow<Set<IntentWatch>>(emptySet())

    val sources: StateFlow<Set<DeviceEventSource>> = required.asStateFlow()

    /**
     * Package delle app che una regola armata `app_event` osserva (0.5.1). La lettura degli eventi di
     * utilizzo segue tutte le app per tenere lo stato, ma consegna al motore solo queste.
     */
    val appPackages: StateFlow<Set<String>> = apps.asStateFlow()

    /** 0.8: le regole armate `app_usage` (app e soglia), lette a ogni controllo del tempo d'uso. */
    val appUsage: StateFlow<List<AppUsageWatch>> = usage.asStateFlow()

    /**
     * 0.8: gli intent (azione ed eventuale extra) che le regole armate `intent_received` aspettano. Il servizio
     * registra UN receiver per le loro azioni e lo riregistra quando l'insieme cambia.
     */
    val intentWatches: StateFlow<Set<IntentWatch>> = intents.asStateFlow()

    fun updateIntentWatches(watches: Set<IntentWatch>) {
        intents.value = watches.toSet()
    }

    fun updateAppUsage(watches: List<AppUsageWatch>) {
        usage.value = watches.toList()
    }

    fun update(sources: Set<DeviceEventSource>) {
        required.value = sources.toSet()
    }

    fun updateAppPackages(packages: Set<String>) {
        apps.value = packages.toSet()
    }
}
