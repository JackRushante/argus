// TriggerEvent.kt
package dev.argus.engine.runtime
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.ApprovalFingerprint
import dev.argus.engine.model.AppEventKind
import dev.argus.engine.model.AudioOutputKind
import dev.argus.engine.model.CalendarPhase
import dev.argus.engine.model.ConnMedium
import dev.argus.engine.model.ConnState
import dev.argus.engine.model.MediaPlayState
import dev.argus.engine.model.ModeKind
import dev.argus.engine.model.PhoneEvent
import dev.argus.engine.model.ScreenEvent
import dev.argus.engine.model.SensorKind
import dev.argus.engine.model.Transition

sealed interface TriggerEvent {
    /** Eventi registrati presso l'OS: restano legati alla versione approvata che li ha creati. */
    sealed interface Registered : TriggerEvent {
        val automationId: AutomationId
        val approvalFingerprint: ApprovalFingerprint

        /**
         * 0.8 (regole-intervallo): la parte della regola per cui la sorgente ha programmato l'evento, quando il
         * tipo dell'evento da solo non la dice (una sveglia d'inizio e una di fine sono entrambe [TimeFired]).
         * null = la decide il matcher (transizione del geofence, fase del calendario, tipo di sensore).
         */
        val spanPhase: SpanPhase? get() = null
    }

    /** Trigger schedulati per-automazione: portano l'id. */
    data class TimeFired(
        override val automationId: AutomationId,
        override val approvalFingerprint: ApprovalFingerprint,
        /** 0.8: la sveglia d'inizio o quella di fine di una regola-intervallo. */
        override val spanPhase: SpanPhase = SpanPhase.START,
    ) : Registered

    /** Fire una-tantum all'arm della regola immediate: mirror esatto di [TimeFired], porta l'id
     *  e il fingerprint approvato così il match e la revalidazione seguono lo stesso percorso. */
    data class ImmediateFired(
        override val automationId: AutomationId,
        override val approvalFingerprint: ApprovalFingerprint,
    ) : Registered

    data class GeofenceTransitioned(
        override val automationId: AutomationId,
        val transition: Transition,
        override val approvalFingerprint: ApprovalFingerprint,
    ) : Registered

    /** Evento già ridotto a transizione approvata: nessun sample o counter raw attraversa il core. */
    data class SensorChanged(
        override val automationId: AutomationId,
        val kind: SensorKind,
        override val approvalFingerprint: ApprovalFingerprint,
    ) : Registered
    /** Trigger broadcast: nessun id, richiedono match sullo spec. */
    data class NotificationPosted(
        val pkg: String,
        val conversationId: String? = null,   // chiave stabile estratta dalla notifica (E15)
        val sender: String? = null,           // display name
        val title: String? = null,
        val text: String? = null,
        /** null = metadata non determinabile. Le policy di reply devono trattarlo come non autorizzato. */
        val isGroup: Boolean? = null,
        /** Chiave della StatusBarNotification: l'executor la usa per recuperare il RemoteInput
         *  al momento della reply (P1). Senza, WhatsAppReply non è eseguibile. */
        val notificationKey: String? = null,
    ) : TriggerEvent
    data class PhoneStateChanged(
        val event: PhoneEvent,
        val number: String?,
        /** Testo SMS VOLATILE: vive in RAM per la durata del dispatch (serve all'azione
         *  clipboard P2-3). MAI persistito, MAI loggato, MAI in chiaro nell'event id. */
        val smsText: String? = null,
        /**
         * Slot SIM 1|2 da cui arriva l'evento (0.4.1), `null` = non determinabile. Una regola con
         * filtro `sim` NON scatta se qui è null (fail-closed).
         */
        val sim: Int? = null,
    ) : TriggerEvent
    data class ConnectivityChanged(val medium: ConnMedium, val state: ConnState, val name: String?) : TriggerEvent

    // --- 0.4.1: trigger senza Shizuku. Nessun dato personale: solo valori di sistema ridotti. ---

    data class ScreenChanged(val event: ScreenEvent) : TriggerEvent

    /** Cambio di livello batteria: il matcher decide se la soglia è stata ATTRAVERSATA. */
    data class BatteryLevelChanged(val previous: Int, val current: Int) : TriggerEvent

    /** [kind] è WIRED o BLUETOOTH (mai ANY): ANY esiste solo come filtro del trigger. */
    data class AudioOutputChanged(val kind: AudioOutputKind, val state: ConnState) : TriggerEvent

    /** [to] e [from] usano i valori di `StateKeys`; [from] null = valore precedente non noto. */
    data class DeviceModeChanged(val what: ModeKind, val to: String, val from: String?) : TriggerEvent

    data class MediaPlaybackChanged(val state: MediaPlayState) : TriggerEvent

    // --- 0.4.1: avvio manuale. ---

    /**
     * L'utente ha invocato la regola a mano. Come [TimeFired] porta id e impronta approvata, così il
     * motore verifica che la regola esista, sia armata e sia ancora quella approvata; il matcher lo
     * accetta SOLO su un trigger `manual`.
     */
    data class ManualFired(
        override val automationId: AutomationId,
        override val approvalFingerprint: ApprovalFingerprint,
    ) : Registered

    // --- 0.5.1: app aperta/chiusa. Solo il package e la direzione, nessun altro dato dell'app. ---

    /** [pkg] è passata in primo piano ([AppEventKind.OPENED]) o lo ha lasciato ([AppEventKind.CLOSED]). */
    data class AppForegroundChanged(val pkg: String, val event: AppEventKind) : TriggerEvent

    // --- 0.8 scaffold: eventi dei trigger nuovi. Nessuna sorgente li produce finché il trigger è spento. ---

    /**
     * Inizio o fine (spostati dell'offset approvato) di un evento di calendario che combacia coi filtri
     * della regola: lo programma la sorgente per la regola, come una sveglia, quindi porta id e impronta.
     * Il calendario dell'evento non entra nel core; il [title] sì, solo in RAM, per il payload `TITLE`
     * della regola (dato esterno, TAINTED: un invito lo scrive un altro). Mai nei log.
     */
    data class CalendarEventFired(
        override val automationId: AutomationId,
        val phase: CalendarPhase,
        override val approvalFingerprint: ApprovalFingerprint,
        val title: String? = null,
    ) : Registered {
        override fun toString(): String =
            "CalendarEventFired(automationId=$automationId, phase=$phase, " +
                "approvalFingerprint=$approvalFingerprint, title=${title?.let { "<redacted>" }})"
    }

    /**
     * Un tag NFC letto dal telefono. [tagId] vive solo in RAM per il match: mai persistito né loggato.
     *
     * [verified] = la scansione viene provatamente dal servizio NFC di sistema (Android 15+: uid del chiamante
     * iniziale dell'activity dei tag). Quell'activity è esportata: qualunque app può avviarla con un id
     * inventato, quindi una scansione non verificata non preme mai l'interruttore della shell né delle macro
     * sullo schermo (vedi `StaticShellSafety`). Il default è il caso peggiore.
     */
    data class NfcTagScanned(val tagId: String, val verified: Boolean = false) : TriggerEvent {
        override fun toString(): String = "NfcTagScanned(tagId=<redacted>, verified=$verified)"
    }

    /** L'istante «offset minuti prima della prossima sveglia» della regola: programmato per regola. */
    data class NextAlarmFired(
        override val automationId: AutomationId,
        override val approvalFingerprint: ApprovalFingerprint,
        /** 0.8: come [TimeFired.spanPhase]. */
        override val spanPhase: SpanPhase = SpanPhase.START,
    ) : Registered

    /**
     * Il tempo in primo piano di oggi di [pkg], in minuti, è passato da [previousMinutes] a [currentMinutes]:
     * il matcher decide se la soglia della regola è stata attraversata. [phase] = vale solo per le regole che la usano
     * come inizio o solo per quelle che la usano come fine (0.8.2: una fine arriva anche per un intervallo aperto a
     * soglia già superata); null = per tutte.
     */
    data class AppUsageChanged(
        val pkg: String,
        val previousMinutes: Int,
        val currentMinutes: Int,
        val phase: SpanPhase? = null,
    ) : TriggerEvent

    /**
     * La modalità utente è passata da [from] (null = nessuna o ignota) a [to] (null = nessuna: vale solo come fine
     * di un intervallo, mai come inizio di una regola). [chained] = il cambio l'ha
     * fatto una regola scattata a sua volta da un cambio di modalità: nessuna regola `user_mode_changed`
     * lo riceve (il [TriggerMatcher] lo rifiuta), così due regole non si rimbalzano la modalità all'infinito.
     */
    data class UserModeChanged(val to: String?, val from: String?, val chained: Boolean = false) : TriggerEvent

    /**
     * Un'altra app ha inviato in broadcast l'intent [action]. [text] è il valore dell'extra [extraKey], già reso
     * testo e limitato; null = nessun extra, tipo non supportato o troppo lungo. La sorgente consegna UN evento
     * per ogni nome di extra che le regole armate sulla stessa azione hanno chiesto (e uno senza nome per le
     * regole che non ne leggono): il matcher accoppia la regola all'evento con lo stesso [extraKey], così il
     * testo di un extra non arriva mai a una regola che ne aspettava un altro. Chiunque sul telefono può
     * inviare il broadcast: [text] è un dato esterno (UNTRUSTED) e non entra mai in un `toString()` (quindi
     * nei log).
     */
    data class IntentReceived(
        val action: String,
        val text: String? = null,
        val extraKey: String? = null,
    ) : TriggerEvent {
        override fun toString(): String =
            "IntentReceived(action=$action, extraKey=$extraKey, text=${text?.let { "<redacted>" }})"
    }
}
